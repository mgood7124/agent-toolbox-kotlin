package com.mcp

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.OpenAIProfileConfig
import com.mcp.deepseek.OpenAIProfileGroup

/**
 * OpenAI 配置列表适配器（**按 API 分组**呈现）。
 *
 * ## 列表结构
 *
 * 扁平化为一行一「条目」，由 [Row] 区分两种 viewType：
 *  - [Row.GroupHeader]：一个 API 分组（同 baseUrl）的折叠头，显示分组名、档案数、重命名入口；
 *  - [Row.Profile]：组内的一个模型档案卡片。
 *
 * 之所以扁平化而不是用「分组嵌套 RecyclerView」：设置页整页是一个 ScrollView，
 * 嵌套可滚动列表要么禁掉子列表滚动（那和扁平列表没区别）、要么处理滑动冲突
 * （nestedScrolling 协商），而这里的数据量（几十个档案）根本不需要回收优化。
 * 扁平列表的另一个好处是滑删的 ItemTouchHelper 直接按行下标工作，不用下钻层级。
 *
 * ## 折叠状态
 *
 * 折叠的是**分组**（[collapsedGroups]），不是单个档案。**默认全部折叠**：
 * 分组多起来之后，全展开会让列表长到需要滚很久才能看到其它 API；
 * 折叠态一屏能并列多个分组，扫一眼就知道自己配了哪些 API。
 *
 * 注意折叠状态在 `submit()` 里按「新出现的分组」补写（见 [syncCollapsedWithGroups]），
 * 不能只靠初始空集：列表每次刷新都是新建实例的话，用户展开过的组会又被收起来。
 *
 * ## 交互
 *
 * - 单击档案行：设为后端当前配置（active）；
 * - 长按档案行：展开/收起该档案的内联编辑器；
 * - 单击分组头：折叠/展开该分组；
 * - 点分组头的「重命名」：改名（写回组内所有档案的 groupName）；
 * - 左右滑动档案行删除，由 SettingsFragment 的 ItemTouchHelper 处理。
 *
 * ## 切换 / 保存档案不重建会话
 *
 * 早先这里持有 `onChanged` 回调，切换或保存档案后一路触发
 * `SessionFragment.reloadSessionsForBackend()`——那是为**切换后端**
 * （DeepSeek 逆向 ↔ OpenAI 兼容，两套协议不兼容）设计的全量拆毁：
 * 清 currentSessionId、`clearAllSessionStates()` 抹掉所有会话的 history
 * 与 openAIMessages、`StreamTaskManager.clearAll()` 取消在跑的流、
 * 拆掉整个 WebView 池。
 *
 * 用在同协议的档案操作上既没必要也有害：
 * - 会话按**后端**隔离（`LocalStore.backendTag(OPENAI) == "oa"`），不按档案，
 *   所有档案共用同一份会话列表，重建后 `loadSessions()` 返回的还是同一批数据；
 * - 配置是**每请求实时读**的（[AuthPrefs.activeProfile] 每次读 SharedPreferences，
 *   [ChatBridge] 的 `compactThreshold()` / `LLMRequest` 也都是现算），
 *   切换档案在下一次请求即自动生效，不需要任何失效通知；
 * - `SessionState` 不缓存任何配置（只有消息缓冲与历史），无陈旧状态需要清理；
 * - 消息缓冲是标准 OpenAI JSON，跨档案（换模型 / base URL）协议兼容，
 *   换模型后压缩阈值变化也由 `compactOpenAIIfNeeded` 在下次请求自愈。
 *
 * 因此回调整个移除，档案操作只更新列表自身的 UI（激活徽标 / 内联编辑器）。
 */
class OpenAIProfileAdapter(
    private val context: android.content.Context,
    private val auth: AuthPrefs,
    /** 分组重命名后的回调（设置页借它刷新并提示；重命名不改请求行为，故无副作用）。 */
    private val onGroupRenamed: (() -> Unit)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** 列表里的一行：分组头 或 档案。 */
    sealed class Row {
        data class GroupHeader(val group: OpenAIProfileGroup, val collapsed: Boolean) : Row()
        data class Profile(val profile: OpenAIProfileConfig) : Row()
    }

    /**
     * 拉取模型列表用的协程作用域。
     *
     * 用 SupervisorJob + Main：单个拉取失败不影响其它行；子任务在 Main 上收尾（更新按钮文案、
     * 弹对话框），网络本身在子调用里切到 IO。
     */
    private val fetchScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main
    )

    private var groups: List<OpenAIProfileGroup> = emptyList()
    private val collapsedGroups = mutableSetOf<String>()

    /**
     * 折叠状态。只影响展示，不落盘 —— 但**在同一次页面生命周期内要保留**：
     * 用户展开某组看模型、编辑完保存触发 submit() 刷新，不该把组又收回去。
     */

    var activeId: String? = null
    var expandedId: String? = null

    private var rows: List<Row> = emptyList()

    /** 当前所有档案（供 SettingsFragment 的滑删按行取用）。 */
    val currentProfiles: List<OpenAIProfileConfig> get() = groups.flatMap { it.profiles }

    fun submit(groupList: List<OpenAIProfileGroup>, activeId: String?) {
        this.groups = groupList
        this.activeId = activeId
        syncCollapsedWithGroups()
        rebuildRows()
        notifyDataSetChanged()
    }

    /**
     * 让折叠集合与当前分组集合对齐：
     *  - **新出现的分组**默认折叠（这是「默认折叠」的落点）；
     *  - **已消失的分组**从集合里清掉，避免删了组又重建同名 key 时继承了旧的折叠态；
     *  - 已存在的分组保持用户当前的选择，不被刷新重置。
     */
    private fun syncCollapsedWithGroups() {
        val keys = groups.map { it.key }.toSet()
        collapsedGroups.retainAll(keys)
        collapsedGroups.addAll(keys - collapsedGroups)
    }

    /**
     * 展开指定分组（若当前折叠）。
     *
     * 供「刚新建了配置」这类场景调用：默认折叠意味着新建后用户看到的是收起的组，
     * 会以为没建成功。新东西要让人看见。
     */
    fun expandGroup(groupKey: String) {
        if (collapsedGroups.remove(groupKey)) {
            rebuildRows()
            notifyDataSetChanged()
        }
    }

    /** 由分组列表重建扁平行列表（折叠状态决定组内档案是否出现）。 */
    private fun rebuildRows() {
        val out = ArrayList<Row>()
        for (g in groups) {
            val collapsed = g.key in collapsedGroups
            out.add(Row.GroupHeader(g, collapsed))
            if (!collapsed) {
                for (p in g.profiles) out.add(Row.Profile(p))
            }
        }
        rows = out
    }

    /** 某行是否为档案行；是则返回其档案，否则 null（滑删用）。 */
    fun profileAt(position: Int): OpenAIProfileConfig? =
        (rows.getOrNull(position) as? Row.Profile)?.profile

    /**
     * 某行是否为分组头；是则返回该分组，否则 null（整组滑删用）。
     *
     * 与 [profileAt] 成对：滑删时先问「这行是什么」，再决定删一条还是删一组。
     * 折叠状态会改变行号，所以每次都按 position 现查，不缓存映射。
     */
    fun groupAt(position: Int): OpenAIProfileGroup? =
        (rows.getOrNull(position) as? Row.GroupHeader)?.group

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is Row.GroupHeader -> TYPE_GROUP
        is Row.Profile -> TYPE_PROFILE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_GROUP) {
            GroupVH(inflater.inflate(R.layout.item_openai_group, parent, false))
        } else {
            VH(inflater.inflate(R.layout.item_openai_profile, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.GroupHeader -> (holder as GroupVH).bind(row)
            is Row.Profile -> (holder as VH).bind(row.profile, row.profile.id == activeId, row.profile.id == expandedId)
        }
    }

    /** 分组头：折叠箭头（带旋转动画）+ 名字 + Base URL + 数量徽标 + 重命名图标。 */
    inner class GroupVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val arrow = itemView.findViewById<android.widget.ImageView>(R.id.og_arrow)
        private val tvName = itemView.findViewById<android.widget.TextView>(R.id.og_name)
        private val tvUrl = itemView.findViewById<android.widget.TextView>(R.id.og_url)
        private val tvCount = itemView.findViewById<android.widget.TextView>(R.id.og_count)
        private val btnRename = itemView.findViewById<android.widget.ImageView>(R.id.og_rename)

        fun bind(row: Row.GroupHeader) {
            val g = row.group
            // 箭头旋转而非换字符：▸/▾ 切换是瞬变，旋转是动画，符合「折叠要有动画」
            // M3 Expressive spatial 弹簧：bind 是被复用的，cancel 掉上一条的残留是第一要务
            // （列表滚动时同一个箭头会被不同组反复复用，弹簧不取消就会朝着上一个目标跑）。
            MotionSpring.rotateTo(arrow, if (row.collapsed) -90f else 0f)
            tvName.text = g.name
            tvUrl.text = g.baseUrl.ifBlank { "未设置 Base URL" }
            tvCount.text = g.profiles.size.toString()
            itemView.setOnClickListener { toggleGroup(g.key) }
            // 长按分组卡片 → 直接拉取该 API 的模型列表（原先是一个显式按钮，
            // 但按钮在列表里太占位置、且每组都要一个；长按是零占位的等价入口）。
            itemView.setOnLongClickListener {
                fetchModelsForGroup(g)
                true
            }
            // 改名图标 → 弹菜单，把「重命名」和「获取模型」并列；
            // 长按是快捷方式，菜单是能被发现的正式入口（长按本身没有视觉提示）。
            btnRename.setOnClickListener {
                MaterialDialogs.choose(
                    context = context,
                    title = g.name,
                    items = listOf(
                        context.getString(R.string.settings_group_rename_title),
                        context.getString(R.string.settings_fetch_models),
                    ),
                ) { which ->
                    when (which) {
                        0 -> MaterialDialogs.prompt(
                            context = context,
                            title = context.getString(R.string.settings_group_rename_title),
                            hint = context.getString(R.string.settings_group_hint),
                            value = g.name,
                            confirmText = "确定",
                        ) { name ->
                            auth.renameOpenAIProfileGroup(g.key, name)
                            onGroupRenamed?.invoke()
                        }
                        1 -> fetchModelsForGroup(g)
                    }
                }
            }
        }
    }

    /**
     * 折叠/展开一个分组，并**只通知变化的那个区间**。
     *
     * 为什么不用 notifyDataSetChanged()：整表重刷会让 RecyclerView 放弃 item 动画，
     * 表现为「组内卡片瞬间消失/出现」。用 Range 通知，RecyclerView 会对被插入/移除的
     * 那几行播默认动画（淡入淡出 + 位移），折叠才有「收起来」的感觉。
     *
     * rows 与动画下标必须严格对应：先算出折叠发生在 rows 的哪个位置、影响多少行，
     * 再改 rows、再发通知 —— 顺序反了区间就不准。
     */
    private fun toggleGroup(groupKey: String) {
        val headerIndex = rows.indexOfFirst { it is Row.GroupHeader && it.group.key == groupKey }
        if (headerIndex < 0) return
        val collapsing = groupKey !in collapsedGroups
        val affected = if (collapsing) {
            // 收起：当前紧随其后的连续档案行数（即要移除的区间）
            var n = 0
            var i = headerIndex + 1
            while (i < rows.size && rows[i] is Row.Profile) { n++; i++ }
            n
        } else {
            // 展开：该分组应插入的档案行数
            groups.firstOrNull { it.key == groupKey }?.profiles?.size ?: 0
        }

        if (collapsing) collapsedGroups.add(groupKey) else collapsedGroups.remove(groupKey)
        rebuildRows()

        // 分组头自身重绘（箭头方向），其余行按区间插入/移除
        notifyItemChanged(headerIndex)
        if (affected > 0) {
            if (collapsing) notifyItemRangeRemoved(headerIndex + 1, affected)
            else notifyItemRangeInserted(headerIndex + 1, affected)
        }
    }

    /**
     * 拉取某个分组的模型列表（长按分组卡片触发 / 重命名对话框里的入口）。
     *
     * 参数取该分组**第一个档案**的 Base URL / Key：同组档案本就是按 baseUrl 归并的，
     * 组内这些值理当一致（不一致的档案会被分到别的组）。
     *
     * 成功后弹多选，按用户勾选批量建档，并回调 [onGroupRenamed] 让宿主重取列表
     * （那个回调的实际语义是「列表需要刷新」，重命名只是它最初的用途）。
     */
    fun fetchModelsForGroup(group: OpenAIProfileGroup) {
        val baseUrl = group.baseUrl.trim()
        if (baseUrl.isEmpty()) {
            MaterialDialogs.alert(
                context,
                context.getString(R.string.settings_fetch_models),
                context.getString(R.string.settings_fetch_models_no_base_url),
            )
            return
        }
        // 同组档案的凭据取第一个（组按 baseUrl 归并，key 也应一致）
        val sample = group.profiles.firstOrNull() ?: return
        fetchScope.launch {
            val result = runCatching {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.mcp.llm.OpenAIModels.fetchModelIds(
                        baseUrl = baseUrl,
                        apiKey = sample.apiKey,
                        insecureSkipVerify = sample.insecureSkipVerify,
                    )
                }
            }
            result.onSuccess { ids ->
                // 已存在的模型预勾选：重复拉取时一眼看出哪些导过了
                val existing = group.profiles.map { it.model }.toSet()
                MaterialDialogs.chooseMulti(
                    context = context,
                    title = context.getString(R.string.settings_fetch_models_title),
                    items = ids,
                    preselect = existing,
                ) { picked ->
                    var added = 0
                    for (m in picked) {
                        val before = auth.getOpenAIProfiles().size
                        auth.createOpenAIProfileFrom(
                            model = m,
                            baseUrl = sample.baseUrl,
                            apiKey = sample.apiKey,
                            temperature = sample.temperature,
                            maxOutput = sample.maxOutput,
                            contextWindow = sample.contextWindow,
                            maxInput = sample.maxInput,
                            insecureSkipVerify = sample.insecureSkipVerify,
                            reasoningEffort = sample.reasoningEffort,
                            groupName = auth.groupNameOf(sample),
                        )
                        if (auth.getOpenAIProfiles().size > before) added++
                    }
                    ChatBridge.notifyProfileConfigChanged()
                    // 顺序要紧：onGroupRenamed 会触发宿主的 submit()，而 submit 里的
                    // syncCollapsedWithGroups 会把「新出现的分组」补进折叠集。
                    // 若先 expandGroup 再 submit，展开动作会被随后的同步覆盖掉。
                    onGroupRenamed?.invoke()   // 语义是「列表该刷新了」
                    // 新导入的模型要可见：默认折叠下，导入完却看到收起的组会让人困惑
                    if (added > 0) expandGroup(auth.groupKeyOf(sample))
                    val msg = if (added > 0) {
                        context.getString(R.string.settings_fetch_models_imported, added)
                    } else {
                        context.getString(R.string.settings_fetch_models_all_exist)
                    }
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            }.onFailure { e ->
                MaterialDialogs.alert(
                    context,
                    context.getString(R.string.settings_fetch_models),
                    context.getString(R.string.settings_fetch_models_failed, e.message ?: "未知错误"),
                )
            }
        }
    }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val header = itemView.findViewById<View>(R.id.op_header)
        private val tvModel = itemView.findViewById<android.widget.TextView>(R.id.op_model)
        private val tvSub = itemView.findViewById<android.widget.TextView>(R.id.op_subtitle)
        private val badge = itemView.findViewById<android.widget.TextView>(R.id.op_active_badge)
        private val editor = itemView.findViewById<View>(R.id.op_editor)
        private val etBase = itemView.findViewById<EditText>(R.id.op_et_base_url)
        private val etKey = itemView.findViewById<EditText>(R.id.op_et_api_key)
        private val etModel = itemView.findViewById<EditText>(R.id.op_et_model)
        private val etTemp = itemView.findViewById<EditText>(R.id.op_et_temperature)
        private val etMaxOut = itemView.findViewById<EditText>(R.id.op_et_max_output)
        private val etCtx = itemView.findViewById<EditText>(R.id.op_et_context)
        private val etMaxIn = itemView.findViewById<EditText>(R.id.op_et_max_input)
        private val swInsecure = itemView.findViewById<MaterialSwitch>(R.id.op_sw_insecure)
        private val swResponses = itemView.findViewById<MaterialSwitch>(R.id.op_sw_responses)
        private val swFilesUpload = itemView.findViewById<MaterialSwitch>(R.id.op_sw_files_upload)
        private val rg = itemView.findViewById<MaterialButtonToggleGroup>(R.id.op_reasoning_group)
        private val btnSave = itemView.findViewById<View>(R.id.op_btn_save)

        fun bind(p: OpenAIProfileConfig, isActive: Boolean, isExpanded: Boolean) {
            // 只显示模型名：供应商已经由**分组头**表达（档案按 baseUrl 归组折叠），
            // 每条再重复一遍「商汤/xxx」是冗余，还把行标题撑长。
            tvModel.text = p.model.ifBlank { "(未命名)" }
            // 副标题给 Base URL：同名模型在不同 API 下并存时，这是唯一能分辨的依据。
            // 分组头只写域名，路径差异（/v1 vs /v1beta）还得靠这里。
            tvSub.text = p.baseUrl.ifBlank { "未设置 Base URL" }
            badge.visibility = if (isActive) View.VISIBLE else View.GONE
            editor.visibility = if (isExpanded) View.VISIBLE else View.GONE

            if (isExpanded) {
                etBase.setText(p.baseUrl)
                etKey.setText(p.apiKey)
                etModel.setText(p.model)
                etTemp.setText(p.temperature.toString())
                etMaxOut.setText(p.maxOutput.toString())
                etCtx.setText(p.contextWindow.toString())
                etMaxIn.setText(p.maxInput.toString())
                swInsecure.isChecked = p.insecureSkipVerify
                swResponses.isChecked = p.useResponsesApi
                swFilesUpload.isChecked = p.enableFilesUpload
                rg.check(
                    when (p.reasoningEffort) {
                        "low" -> R.id.op_reasoning_low
                        "medium" -> R.id.op_reasoning_medium
                        "xhigh" -> R.id.op_reasoning_xhigh
                        else -> R.id.op_reasoning_high
                    }
                )
            }
        }

        /** 从 [profileAt] 拿当前行的档案——行下标会随折叠变化，不能缓存。 */
        private fun rowProfile(): OpenAIProfileConfig? =
            bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { profileAt(it) }

        init {
            header.setOnClickListener {
                val p = rowProfile() ?: return@setOnClickListener
                auth.setActiveOpenAIProfileId(p.id)
                activeId = p.id
                notifyItemRangeChanged(0, rows.size)
                // 切换档案（换模型/窗口）后即时刷新聊天页 Token 看板与桌面 Web 徽标
                ChatBridge.notifyProfileConfigChanged()
            }
            header.setOnLongClickListener {
                val p = rowProfile() ?: return@setOnLongClickListener true
                expandedId = if (expandedId == p.id) null else p.id
                notifyItemChanged(bindingAdapterPosition)
                true
            }

            btnSave.setOnClickListener {
                val p = rowProfile() ?: return@setOnClickListener
                val temp = etTemp.text?.toString()?.toDoubleOrNull() ?: p.temperature
                val maxOut = etMaxOut.text?.toString()?.toIntOrNull() ?: p.maxOutput
                val ctx = (etCtx.text?.toString()?.toLongOrNull() ?: 0L)
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val maxIn = (etMaxIn.text?.toString()?.toLongOrNull() ?: 0L)
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                // 4 档：low / medium / high / xhigh（无 max，服务端枚举不认）
                val effort = when (rg.checkedButtonId) {
                    R.id.op_reasoning_low -> "low"
                    R.id.op_reasoning_medium -> "medium"
                    R.id.op_reasoning_xhigh -> "xhigh"
                    else -> "high"
                }
                val updated = p.copy(
                    baseUrl = etBase.text?.toString()?.trim().orEmpty(),
                    apiKey = etKey.text?.toString().orEmpty(),
                    model = (etModel.text?.toString()?.trim().orEmpty()).ifBlank { p.model },
                    temperature = temp.coerceIn(0.0, 2.0),
                    maxOutput = maxOut,
                    contextWindow = ctx,
                    maxInput = maxIn,
                    insecureSkipVerify = swInsecure.isChecked,
                    reasoningEffort = effort,
                    useResponsesApi = swResponses.isChecked,
                    enableFilesUpload = swFilesUpload.isChecked,
                )
                auth.upsertOpenAIProfile(updated)
                // 改了 baseUrl 可能换组、改了模型名会换标题：整表重取一次最稳妥
                onGroupRenamed?.invoke()
                // 编辑档案（可能改了激活档的模型/窗口）后即时重推 tokenConfig
                ChatBridge.notifyProfileConfigChanged()
            }
        }
    }

    companion object {
        private const val TYPE_GROUP = 0
        private const val TYPE_PROFILE = 1
    }
}
