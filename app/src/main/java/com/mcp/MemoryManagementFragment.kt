package com.mcp

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.mcp.core.memory.MemoryHit
import com.mcp.core.memory.MemoryItem
import com.mcp.core.memory.MemoryStore
import com.mcp.deepseek.AuthPrefs
import com.mcp.memory.MemoryEmbedding
import com.mcp.memory.MemoryHub
import com.mcp.memory.MemoryMarkdown
import com.mcp.memory.MemoryPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 记忆管理页（工具页顶部「记忆」按钮进入）。
 *
 * 对标「技能」页的位置：技能是**人工编写**的能力说明，记忆是**会话沉淀**的事实与偏好，
 * 两者都是「给模型的长期上下文」，所以入口并列在同一排按钮里。本页负责四件事：
 *
 *  1. **看**：列表按更新时间倒序，支持关键词/语义检索与作用域筛选；
 *  2. **改**：新建 / 编辑 / 固定 / 停用 / 删除（停用优于删除——可反悔）；
 *  3. **配置**：总开关、是否注入提示词、嵌入模型与端点（详见 [MemoryPrefs]）；
 *  4. **搬运**：Markdown 导入导出（记忆是给人看的，介质也该是人能读的）。
 *
 * 页面自己**不持有记忆数据**：一切读写走 [MemoryHub]，与 mind_* 工具同一份真源。
 * 检索时的排序解释（关键词分 / 向量分）在条目下方小字里给出，便于用户判断「为什么它被召回」。
 */
class MemoryManagementFragment : Fragment(R.layout.fragment_memory_management) {

    // ⚠️ 不用 Fragment 级自建 scope（onDestroyView cancel 后永久死，视图重建后导入/导出/刷新全部静默失效）。
    //    一律用 viewLifecycleOwner.lifecycleScope。

    /** 当前展示的条目（检索态是召回结果顺序，浏览态是更新时间倒序）。 */
    private var shown: List<MemoryItem> = emptyList()

    /** 命中分数（仅检索态有值），key = 条目 id。 */
    private val scoreById = HashMap<String, String>()

    private var adapter: MemoryAdapter? = null

    /**
     * 标签筛选：空 = 不限。
     *
     * 原先是「作用域筛选（全局/项目/会话）」——但本项目只有会话、没有项目实体，
     * 那三个 chip 实际只有「全部」有用，属于假维度。改成按库里**真实存在**的标签筛选：
     * 用户写了什么标签，页面就长什么筛选条，多选即「同时具备这些标签」。
     */
    private val tagFilter = mutableSetOf<String>()

    /** chipGroup 里当前挂着的标签（重建时用来判断是否需要重绘）。 */
    private var renderedTags: List<String> = emptyList()

    private val fileImport = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        // SAF 回调可能在视图销毁后才到（用户选完文件前切走了）：
        // viewLifecycleOwner 此时会抛 IllegalStateException（getView() is null），
        // 所以这里用 Fragment 级 lifecycleScope（随 Fragment 销毁取消）。
        if (uri != null) lifecycleScope.launch { importFromUri(uri) }
    }

    private val fileExport = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri: Uri? ->
        // 同上：SAF 回调可能晚于视图销毁。
        if (uri != null) lifecycleScope.launch { exportToUri(uri) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 本页与 MCP / 技能 / 终端页一样是叠加在 nav_host 上的原生子页：不在 MainActivity 的
        // 工具栏白名单里，全局 padding 管不到它，必须自己补安全区（见 NativePageInsets）。
        NativePageInsets.apply(view)
        setupOverviewCollapse(view)

        val ctx = requireContext()

        view.findViewById<MaterialButton>(R.id.btnMemoryBack).setOnClickListener {
            parentFragmentManager.popBackStack()
        }
        // FAB 不是 MaterialButton（两者只共享 View），泛型写错会在 findView 时就抛
        // ClassCastException——这里必须用 FloatingActionButton 显式接。
        view.findViewById<com.google.android.material.floatingactionbutton.FloatingActionButton>(
            R.id.btnMemoryAdd,
        ).setOnClickListener { showEditor(null) }
        view.findViewById<MaterialButton>(R.id.btnMemoryImport).setOnClickListener {
            runCatching { fileImport.launch(arrayOf("text/*", "application/octet-stream")) }
                .onFailure { toast("无法打开文件选择器：" + it.message) }
        }
        view.findViewById<MaterialButton>(R.id.btnMemoryExport).setOnClickListener {
            runCatching { fileExport.launch("memory-" + System.currentTimeMillis() + ".md") }
                .onFailure { toast("无法打开保存对话框：" + it.message) }
        }
        view.findViewById<MaterialButton>(R.id.btnVectorConfig).setOnClickListener { showVectorConfig() }
        view.findViewById<MaterialButton>(R.id.btnVectorRebuild).setOnClickListener { rebuildVectors() }

        // ── 每日回忆：开关 / 模型 / 立即执行 ──
        val switchAuto = view.findViewById<MaterialSwitch>(R.id.switchRecallAuto)
        switchAuto.isChecked = com.mcp.memory.MemoryPrefs.recallAuto(ctx)
        switchAuto.setOnCheckedChangeListener { _, checked ->
                com.mcp.memory.MemoryPrefs.setRecallAuto(ctx, checked)
                renderRecallStatus()
                // 刚打开开关就补一次：用户按下这个开关的意思是「现在开始自动」，
                // 而不是「明天才有用」。冷却期内的重复触发由 Launcher 自己挡住。
                if (checked) {
                    (activity as? com.mcp.MainActivity)
                        ?.let { com.mcp.memory.RecallLauncher.maybeAutoRun(it) }
                }
            }
        view.findViewById<MaterialButton>(R.id.btnRecallModel).setOnClickListener { showRecallModelPicker() }
        // 「立即回忆」= **续跑**：先补欠账（最近一个没总结完的日期），没有才跑今天；已处理过的会话直接跳过。
        // 全部重跑是破坏性操作（当天每一条都要重新烧一遍 token），只放在「过程」弹窗里。
        view.findViewById<MaterialButton>(R.id.btnRecallNow).setOnClickListener {
            runRecall(force = false)
        }
        // 「过程」= 回看落盘的历史过程日志。回忆本身跑在主会话里，过程在聊天窗口可见，
        // 这个弹窗只负责「上次/历次都干了什么」，所以不跟着立即回忆自动弹出。
        view.findViewById<MaterialButton>(R.id.btnRecallLog)?.setOnClickListener { showRecallWorkspace() }
        val switchEnabled = view.findViewById<MaterialSwitch>(R.id.switchMemoryEnabled)
        switchEnabled.isChecked = MemoryPrefs.isEnabled(ctx)
        switchEnabled.setOnCheckedChangeListener { _, checked ->
            MemoryPrefs.setEnabled(ctx, checked)
            renderStats()
        }
        // 「注入到提示词」开关已下线：记忆库开着就注入，不再有第二道总闸。
        // 不想让模型看见某条记忆 → 停用那一条（列表里就能操作），那才是精确的表达。
        // 留着这个开关只会制造「两个开关都开着却没生效」的困惑。
        view.findViewById<View>(R.id.switchMemoryInject)?.let { v ->
            (v.parent as? View)?.visibility = View.GONE
        }

        val etQuery = view.findViewById<TextInputEditText>(R.id.etMemoryQuery)
        etQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                refresh()
                true
            } else false
        }

        renderTagChips()

        val rv = view.findViewById<RecyclerView>(R.id.rvMemories)
        adapter = MemoryAdapter(::onEdit, ::onTogglePin, ::onToggleEnabled, ::onDelete, scoreById)
        rv.adapter = adapter

        MemoryHub.onChanged = memoryChanged

        refresh()
        renderStats()
        renderRecallStatus()
        // 自动回忆不在这里就地跑：统一由 RecallLauncher 调度（打开 App / 回到记忆页时补欠账），
        // 页面只负责显示进度。否则「进一次记忆页跑一次」会和「打开 App 检查」互相打架，
        // 也没法在记忆页还没创建的时候补跑。
    }

    /**
     * 顶部概览（记忆库 + 每日回忆）的手势折叠。
     *
     * 列表滚动引发的收起/展开不需要这里：RecyclerView 的嵌套滚动由 AppBarLayout 的
     * `scroll|enterAlways|snap` 自动处理。但 AppBarLayout 只监听嵌套滚动，手指**直接按在
     * 概览卡片上**上滑时它收不到事件 —— 而用户的本能恰恰是在那块大卡片上划。所以补一层方向判定。
     *
     * 为什么在概览上消费 DOWN：View 不消费 DOWN 就收不到后续 MOVE，方向判定只能看到第一帧。
     * 消费后按钮/开关不受影响 —— 可点击子 View 先于父容器拿到事件，按在它们上面时不会冒泡到这里。
     */
    private fun setupOverviewCollapse(root: View) {
        val appBar = root.findViewById<AppBarLayout>(R.id.memoryAppBar) ?: return
        val overview = root.findViewById<View>(R.id.memoryOverview) ?: return
        val slop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        overview.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var decided = false

            override fun onTouch(v: View, e: MotionEvent): Boolean = when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    decided = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!decided) {
                        val dy = e.rawY - downY
                        val dx = e.rawX - downX
                        // 垂直为主才算折叠手势：横向多半是在拨卡片里的开关，别把它抢走
                        if (abs(dy) > slop && abs(dy) > abs(dx) * 1.5f) {
                            decided = true
                            // dy < 0 = 手指向上 = 收起概览；dy > 0 = 展开
                            appBar.setExpanded(dy > 0, true)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    decided = false
                    true
                }
                else -> false
            }
        })
    }

    override fun onResume() {
        super.onResume()
        // 只有当前显示的记忆页接收进度；页面切走时置空，避免回调打到已销毁的 view。
        com.mcp.memory.RecallLauncher.onTick = recallTick
        // 这里在 Activity 回前台时触发一次（hide/show 切 tab 不会重走 onResume，
        // 所以「在 App 内切回记忆页」并不构成额外触发点——那件事由 Launcher 的冷却兜住，
        // 真正可靠的入口是 MainActivity.onResume）。
        (activity as? com.mcp.MainActivity)?.let { com.mcp.memory.RecallLauncher.maybeAutoRun(it) }
        renderRecallStatus()
        // 页面切走再回来时这一轮可能还在跑：按钮文案要跟真实状态对齐。
        view?.findViewById<MaterialButton>(R.id.btnRecallNow)?.text =
            if (com.mcp.memory.RecallLauncher.running) "停止" else "立即回忆"
    }

    override fun onPause() {
        // 只在当前注册者是自己时清空：Fragment 重建时新实例会先 onResume、旧实例后 onPause，
        // 无条件清空会把新实例的回调抹掉（与 MemoryHub.onChanged 同一类坑）。
        if (com.mcp.memory.RecallLauncher.onTick === recallTick) {
            com.mcp.memory.RecallLauncher.onTick = null
        }
        super.onPause()
    }

    /** 固定的回调实例，用于 onPause 时做身份判断。 */
    private val recallTick: (String) -> Unit = { msg ->
        recallProgress = msg
        // 自动回忆由 App 启动触发，页面打开时按钮必须已经显示「停止」，
        // 否则用户会以为没在跑、再点一次（只会变成停止请求）。
        view?.findViewById<MaterialButton>(R.id.btnRecallNow)?.text = when {
            !com.mcp.memory.RecallLauncher.running -> "立即回忆"
            msg.startsWith("正在停止") -> "正在停止…"
            else -> "停止"
        }
        renderRecallStatus()
    }

    override fun onDestroyView() {
        // 只在当前注册者是自己时清空：Fragment 重建时新实例会先注册、旧实例后销毁，
        // 无条件清空会把新实例的回调抹掉（表现为「工具写了记忆但列表不刷新」）。
        if (MemoryHub.onChanged === memoryChanged) MemoryHub.onChanged = null
        adapter = null
        super.onDestroyView()
    }

    /** 固定的变更回调实例，用于 onDestroyView 时做身份判断。 */
    private val memoryChanged: () -> Unit = {
        // 工具在后台写了记忆：回主线程刷新（onChanged 可能来自任意线程）。
        // 必须先切主线程再取 viewLifecycleOwner —— 该属性在非主线程/视图已销毁时会抛
        // IllegalStateException（getViewLifecycleOwner 要求视图处于 CREATED 之后）。
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (!isAdded) return@post
            val owner = viewLifecycleOwnerOrNull() ?: return@post
            owner.lifecycleScope.launch { refresh() }
        }
    }

    /** 视图存在时返回 viewLifecycleOwner，否则 null（避免 getViewLifecycleOwner 抛异常）。 */
    private fun viewLifecycleOwnerOrNull(): androidx.lifecycle.LifecycleOwner? =
        runCatching { viewLifecycleOwner }.getOrNull()

    // ─────────────────────── 列表与检索 ───────────────────────

    private fun refresh() {
        val v = view ?: return
        // 写/删/启停都会改变标签集合：每次刷新顺带重绘筛选条（内部有「标签没变就不重绘」的短路）。
        renderTagChips()
        val ctx = requireContext()
        val query = v.findViewById<TextInputEditText>(R.id.etMemoryQuery)?.text?.toString()?.trim().orEmpty()
        val rv = v.findViewById<RecyclerView>(R.id.rvMemories)
        val tvEmpty = v.findViewById<View>(R.id.tvMemoryEmpty)
        scoreById.clear()

        if (query.isEmpty()) {
            shown = MemoryHub.all(ctx)
                .filter { tagFilter.all { tag -> it.tags.contains(tag) } }
                .sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt })
            adapter?.submit(shown)
            tvEmpty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            return
        }

        // 检索态：先给「关键词 + 实体」结果（同步、无网络、永远可用），再补一次向量路。
        // 实体路是本次照抄 mem0 multi-signal retrieval 后新增的第二路信号：
        // 查「opencode.ai」这类短标识时，名字精确匹配比 BM25 的模糊分词准得多。
        val allItems = MemoryHub.all(ctx)
        val filtered = allItems.filter { tagFilter.all { t -> it.tags.contains(t) } }
        val keywordHits = MemoryStore.search(
            items = allItems,
            query = query,
            limit = 20,
            tags = tagFilter.toList(),
        )
        val entityHits = MemoryStore.entityHits(filtered, query, limit = 20)
        if (entityHits.isEmpty()) {
            renderHits(keywordHits.map { it.item }, keywordHits)
        } else {
            val fused = MemoryStore.fuseRank(
                keywordHits = keywordHits,
                entityHits = entityHits,
                candidates = (keywordHits.map { it.item } + entityHits.map { it.item }).distinctBy { it.id },
                vectorScore = { 0.0 },
                limit = 20,
            )
            renderHits(fused.map { it.item }, fused)
        }
        tvEmpty.visibility = View.GONE

        // 本地后端永远可用（纯计算），这里不再按 isConfigured 提前 return —— 判据只在 embed() 里。
        viewLifecycleOwner.lifecycleScope.launch {
            // 向量 + 实际池名一起取：neural 未就绪会降级成 hash，用配置值猜池名会全部对不上。
            val q = MemoryEmbedding.embedQueryWithProvider(ctx, query) ?: return@launch
            val hits = withContext(Dispatchers.IO) {
                MemoryHub.search(
                    ctx, query, limit = 20, tags = tagFilter.toList(),
                    queryVector = q.first,
                    vectorProvider = q.second,
                )
            }
            if (isAdded) renderHits(hits.map { it.item }, hits)
        }
    }

    /** 更新列表与「为什么被召回」的分数字。 */
    private fun renderHits(items: List<MemoryItem>, hits: List<MemoryHit>) {
        shown = items
        for (h in hits) {
            val parts = ArrayList<String>()
            if (h.keywordScore > 0.0) parts.add("关键词 " + fmt(h.keywordScore))
            if (h.vectorScore > 0.0) parts.add("向量 " + fmt(h.vectorScore))
            if (parts.isNotEmpty()) scoreById[h.item.id] = parts.joinToString("　")
        }
        adapter?.submit(shown)
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)

    /**
     * 从主题属性取颜色。
     *
     * 为什么不用 ContextCompat.getColor(ctx, R.color.xxx)：本 App 的颜色全部是 **主题属性**
     * （?attr/colorPrimary 这类，深浅色各有一份），没有一个固定的 @color 资源可查；写死色值就
     * 会在另一套主题下变糊。与 MaterialDialogs.themeColor 同一套做法。
     */

    private fun renderStats() {
        val v = view ?: return
        val ctx = requireContext()
        val stats = MemoryHub.stats(ctx)
        val kb = String.format(Locale.US, "%.1f", stats.bytes / 1024.0)
        // 一行说清四个数：总数是「规模」，另外三项是「其中多少真的在生效」。
        // 之前是「全 · 拼一串」，窄屏会折成三行且看不出哪个是主数；现在主数加粗，其余用括号收起。
        v.findViewById<TextView>(R.id.tvMemoryStats).text =
            stats.total.toString() + " 条记忆" +
                "\n其中启用 " + stats.enabled + "　固定 " + stats.pinned +
                "　已向量化 " + stats.embedded + "　" + kb + " KB"

        // 状态行必须**跟着当前后端**说话，且**必须与 embed() 用同一套判据**：
        // 以前这里自己重新推一遍（isRemote / model 空 / endpoint 空），和 embed() 里的判断
        // 是两份代码；任一边改动，就会出现「状态行说本地、日志里却在打远端 404」这种错位。
        // 现在判据只剩 MemoryPrefs.remoteBroken()，两边引用同一处。
        // 另外本地模式下**绝不**显示远端的模型名/端点：那两样此刻根本没参与计算。
        val text = when {
            MemoryPrefs.isNeural(ctx) -> {
                val ready = com.mcp.embed.EmbeddingModelStore.isReady(ctx.applicationContext.filesDir)
                if (ready) {
                    val dim = com.mcp.embed.EmbeddingRuntime.dim
                    "向量：端侧模型 " + com.mcp.embed.EmbeddingModelStore.DEFAULT_LABEL +
                        (if (dim > 0) "（$dim 维）" else "") + "　离线推理，能理解同义改写"
                } else {
                    "向量：端侧模型未下载 → 暂用离线哈希向量（点「配置」下载模型即可启用语义）"
                }
            }
            !MemoryPrefs.isRemote(ctx) ->
                "向量：本地　已在设备上算好（离线，无需配置）　检索以关键词为主"
            MemoryPrefs.isRemote(ctx) && MemoryPrefs.remoteBroken(ctx) ->
                "向量：网关配置不完整（" + MemoryPrefs.brokenReason(ctx) + "）—— 点「配置」补上；" +
                    "此前不会发出任何嵌入请求，记忆仍可关键词检索"
            else -> {
                val endpoints = MemoryPrefs.resolveEndpoint(ctx)
                val model = MemoryPrefs.model(ctx)
                // 远端模式下只显示「模型 + 域名」：整条 URL 又长又没有决策价值。
                "向量：本机网关　" + model + " 　" + com.mcp.memory.ModelPicker.hostLabel(endpoints.orEmpty())
            }
        }
        v.findViewById<TextView>(R.id.tvVectorStatus).text = text
    }

    // ─────────────────────── 标签筛选 ───────────────────────

    /**
     * 按库里**真实存在**的标签重建筛选条。
     *
     * 为什么不用固定的三档 chip（原「全局/项目/会话」）：那是凭空造出来的维度，本项目
     * 没有项目实体，三个里两个永远没人点。标签是用户自己写出来的分类，天生和内容一致。
     *
     * 只在「标签集合变了」时重建：RecyclerView 每次滚动回来都重绘 chip 会闪，而且会丢掉
     * 用户当前的勾选状态（重绘后按 tagFilter 复原，但闪一下仍然难看）。
     */
    private fun renderTagChips() {
        val v = view ?: return
        val ctx = requireContext()
        val chips = v.findViewById<ChipGroup>(R.id.chipMemoryScope) ?: return
        // 只统计启用中的条目：被停用的记忆不会出现在列表里，给它的标签留一个空筛选 chip 只会让人困惑。
        val allTags = MemoryHub.all(ctx)
            .asSequence()
            .filter { it.enabled }
            .flatMap { it.tags.asSequence() }
            .distinct()
            .sorted()
            .toList()
        // 「回忆」固定占一个名额：中文按 Unicode 排在英文之后，标签一多就被 take(24) 挤掉，
        // 而它恰恰是回忆结果的唯一出口（用户选的是「记忆库按回忆标签筛」）。
        val recall = com.mcp.memory.MemoryRecall.RECALL_TAG
        val tags = (listOf(recall).filter { allTags.contains(it) } + allTags.filter { it != recall })
            .take(24)
        if (tags == renderedTags) return
        renderedTags = tags
        // 保留仍然存在的勾选，丢掉已经消失的标签（否则会出现「什么都没勾却筛不到东西」）。
        tagFilter.retainAll(tags.toSet())
        chips.removeAllViews()
        if (tags.isEmpty()) return

        val all = Chip(ctx).apply {
            id = View.generateViewId()
            text = "全部"
            isCheckable = true
            isChecked = tagFilter.isEmpty()
            setOnCheckedChangeListener { _, checked ->
                if (!checked) return@setOnCheckedChangeListener
                tagFilter.clear()
                renderTagChips()
                refresh()
            }
        }
        chips.addView(all)

        for (tag in tags) {
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                text = "#" + tag
                isCheckable = true
                isChecked = tagFilter.contains(tag)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) tagFilter.add(tag) else tagFilter.remove(tag)
                    // 「全部」的勾选态由 tagFilter 是否为空决定，这里同步一下。
                    (chips.getChildAt(0) as? Chip)?.isChecked = tagFilter.isEmpty()
                    refresh()
                }
            }
            chips.addView(chip)
        }
    }

    // ─────────────────────── 编辑 ───────────────────────

    // ─────────────────────── 编辑（傻瓜版） ───────────────────────

    /** 弹窗里选中的「润色用模型」档案；null = 跟随当前激活档案。 */
    private var polishProfileId: String? = null

    /** 标签编辑态：选中的标签集合（点选与新建都往这里加）。 */
    private val editTags = linkedSetOf<String>()

    /**
     * 弹窗里**出现过的标签**（库里已有的 + AI 生成的 + 手输的）。
     *
     * 为什么不能从 editTags 现推：那是「已选中」的集合，取消勾选就从里面删掉了，
     * 标签会直接从列表里消失、再也点不回来。用户实机反馈「取消选中标签就没了」就是这个 bug。
     * 候选集与选中集必须分开存。
     */
    private val visibleTags = linkedSetOf<String>()

    /** 当前弹窗的关闭句柄：正文为空时留在原地，不静默关掉丢内容。 */
    private var closeEditor: (() -> Unit)? = null

    /**
     * 新建 / 编辑记忆。
     *
     * 只让用户回答三件事：**走哪份模型润色、正文写什么、归到哪些标签**。
     * 标题可空（保存时自动生成），重要度与作用域不再出现在界面上——它们是内部字段，
     * 每次都要点一遍只会把「记一条」这件事变重。
     */
    private fun showEditor(existing: MemoryItem?) {
        val ctx = requireContext()
        val root = LayoutInflater.from(ctx).inflate(R.layout.dialog_memory_edit, null)
        // 给滚动区一个「屏幕高度 - 预留」的上限：不设的话 ScrollView 会按内容撑高，
        // 依旧顶到屏幕外（弹窗本身不会替它裁），用户还是看不到底部的标签输入框。
        // 预留 200dp 给标题栏 + 两个按钮 + 状态栏/导航栏。
        runCatching {
            val dm = resources.displayMetrics
            val maxH = (dm.heightPixels - (200 * dm.density).toInt()).coerceAtLeast((260 * dm.density).toInt())
            root.layoutParams = root.layoutParams?.apply { height = maxH }
            root.minimumHeight = 0
        }
        val etTitle = root.findViewById<TextInputEditText>(R.id.etMemoryTitle)
        val etContent = root.findViewById<TextInputEditText>(R.id.etMemoryContent)
        val etTagInput = root.findViewById<TextInputEditText>(R.id.etMemoryTagInput)
        val chipTags = root.findViewById<ChipGroup>(R.id.chipMemoryTagPick)
        val tvModel = root.findViewById<TextView>(R.id.tvMemoryModelPick)
        // 整行 tonal 按钮（布局里带文案，点击时改成「润色中…」），不再是只有图标的圆钮。
        val btnPolish = root.findViewById<MaterialButton>(R.id.btnMemoryAiPolish)

        etTitle.setText(existing?.title.orEmpty())
        etContent.setText(existing?.content.orEmpty())

        // ── 标签：已有标签点选 + 输入框新建（不用记逗号语法） ──
        // 两个集合都要重置：它们是实例字段，不清的话上一条记忆的标签会漏进这一条。
        editTags.clear()
        visibleTags.clear()
        editTags.addAll(existing?.tags.orEmpty())
        editTags.addAll(MemoryStore.extractHashtags(existing?.content.orEmpty()))
        visibleTags.addAll(editTags)

        fun redrawTags() {
            // 候选集 = 库里已有标签 ∪ 本弹窗出现过的标签。
            // 分开存的意义见 visibleTags 的注释：取消勾选只是「不选」，不该把选项本身删掉。
            visibleTags.addAll(MemoryHub.all(ctx).flatMap { it.tags })
            val known = visibleTags.sorted()
            chipTags.removeAllViews()
            for (tag in known) {
                // 选中态**手动画**，不用 Chip 自带的 isChecked 配色：
                // DayNight 主题下 chip 的 checked 底色（secondaryContainer）与未选中（surfaceVariant）
                // 明度只差一档，深色主题里几乎看不出区别 —— 实机反馈「色差不大」就是这个。
                // 这里显式给：选中 = primaryContainer 底色 + primary 描边 + primary 文字 + 前置勾；
                // 未选中 = 透明底色 + outline 细描边 + onSurfaceVariant 文字。三处差异叠加，不会看错。
                val selected = editTags.contains(tag)
                val chip = com.google.android.material.chip.Chip(ctx).apply {
                    id = View.generateViewId()
                    text = "#" + tag
                    isCheckable = true
                    isChecked = selected
                    chipStrokeWidth = dp(1).toFloat()
                    chipStrokeColor = android.content.res.ColorStateList.valueOf(
                        // colorOutline 只在 material 的 R 里有；appcompat 的只有 colorPrimary / colorError 等少数几个。
                        themeAttr(
                            ctx,
                            if (selected) androidx.appcompat.R.attr.colorPrimary
                            else com.google.android.material.R.attr.colorOutline,
                        ),
                    )
                    chipBackgroundColor = android.content.res.ColorStateList.valueOf(
                        if (selected) themeAttr(ctx, com.google.android.material.R.attr.colorPrimaryContainer)
                        else android.graphics.Color.TRANSPARENT,
                    )
                    setTextColor(
                        themeAttr(
                            ctx,
                            if (selected) androidx.appcompat.R.attr.colorPrimary
                            else com.google.android.material.R.attr.colorOnSurfaceVariant,
                        ),
                    )
                    // 勾选标记：选中才显示，位置在文字前，用户不用猜「点了有没有生效」。
                    chipIcon = if (selected) androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_memory_check) else null
                    chipIconSize = dp(14).toFloat()
                    setOnClickListener {
                        if (editTags.contains(tag)) editTags.remove(tag) else editTags.add(tag)
                        redrawTags()
                    }
                }
                chipTags.addView(chip)
            }
        }
        redrawTags()

        fun commitTagInput() {
            val raw = etTagInput.text?.toString().orEmpty()
            val added = raw.split(',', '，', ' ', '#').map { it.trim() }.filter { it.isNotEmpty() }
            if (added.isEmpty()) return
            editTags.addAll(added)
            visibleTags.addAll(added)
            etTagInput.setText("")
            redrawTags()
        }
        etTagInput.setOnEditorActionListener { _, _, _ -> commitTagInput(); true }
        root.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilMemoryTagInput)
            .setEndIconOnClickListener { commitTagInput() }

        // ── 模型：默认跟随当前激活档案，点一下换 ──
        // 文案只说「模型 id」+「来源（档案名或裸域名）」，不再拼 baseUrl ——
        // scheme/www/路径 对「选哪个模型」没有任何决策价值，只会把一行撑成两行。
        val auth = AuthPrefs(ctx)
        val profiles = runCatching { auth.getOpenAIProfiles() }.getOrDefault(emptyList())
        val options = profiles.map {
            com.mcp.memory.ModelPicker.Option(it, com.mcp.memory.ModelPicker.sourceLabel(auth, it))
        }
        fun profileLabel(): String {
            val pick = options.firstOrNull { it.profile.id == polishProfileId }
            return when {
                profiles.isEmpty() -> "润色模型：暂无（先去「设置 → 模型」配一份）"
                pick == null -> "润色模型：跟随当前（" + auth.getOpenAIModel() + "）"
                else -> "润色模型：" + pick.profile.model + " 　" + pick.source
            }
        }
        tvModel.text = profileLabel()
        tvModel.setOnClickListener {
            if (profiles.isEmpty()) {
                toast("还没有模型档案：先去「设置 → 模型」建一份")
                return@setOnClickListener
            }
            com.mcp.memory.ModelPicker.show(
                context = ctx,
                title = "润色用哪个模型",
                options = options,
                selectedId = polishProfileId,
                includeFollow = true,
                followLabel = "跟随当前模型（" + auth.getOpenAIModel() + "）",
            ) { picked ->
                polishProfileId = picked?.id
                tvModel.text = profileLabel()
            }
        }

        // ── AI 润色：正文重写成清晰版本，标题空着就顺带给一个 ──
        btnPolish.setOnClickListener {
            val draft = etContent.text?.toString()?.trim().orEmpty()
            if (draft.isEmpty()) {
                toast("先写点正文，再让 AI 润色")
                return@setOnClickListener
            }
            // 点击后立刻在按钮上给出反馈：只把 isEnabled 置 false 的话，用户看到的是一个
            // 「按下去变灰、什么也没发生」的按钮（要等好几秒才出结果）——实机反馈「按了不清不楚」。
            val originalText = btnPolish.text?.toString().orEmpty()
            btnPolish.isEnabled = false
            btnPolish.text = "润色中…"
            viewLifecycleOwner.lifecycleScope.launch {
                val result = runCatching { com.mcp.memory.MemoryPolish.polish(ctx, draft, polishProfileId) }
                btnPolish.isEnabled = true
                btnPolish.text = originalText
                result.onSuccess { r ->
                    etContent.setText(r.content)
                    // 标题只在用户没写时补：写了标题说明那是他自己要的说法，不该被顶掉。
                    if (etTitle.text?.toString().isNullOrBlank()) etTitle.setText(r.title)
                    editTags.addAll(r.tags)
                    // AI 生成的标签同样要进候选集，否则它一被取消勾选就彻底消失。
                    visibleTags.addAll(r.tags)
                    redrawTags()
                    // 明确告知「做了什么」：正文被替换了、标题补/没补、加了几个标签。
                    val what = buildString {
                        append("已润色")
                        if (!r.title.isBlank() && etTitle.text?.toString().isNullOrBlank().not()) append("（标题已保留）")
                        if (r.tags.isNotEmpty()) append("，新增标签 " + r.tags.size + " 个")
                        append("。不满意可以再按一次")
                    }
                    toast(what)
                }.onFailure { e ->
                    toast("润色失败：" + (e.message ?: "未知错误"))
                }
            }
        }

        fun submit() {
            // 提交前把输入框里还没按回车的标签也收进来，避免「写了却没生效」。
            commitTagInput()
            val content = etContent.text?.toString()?.trim().orEmpty()
            if (content.isEmpty()) {
                toast("正文不能为空")
                return
            }
            val title = etTitle.text?.toString()?.trim().orEmpty()
            viewLifecycleOwner.lifecycleScope.launch { saveEntry(existing, title, content, editTags.toList()) }
            closeEditor?.invoke()
        }

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) "新建记忆" else "编辑记忆")
            .setView(root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        closeEditor = { dialog.dismiss() }
        dialog.show()
        // 先 show 再接管：这样校验失败时可以不关弹窗（setPositiveButton 自带回调必定关闭）。
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            .setOnClickListener { submit() }
    }
    private suspend fun saveEntry(
        existing: MemoryItem?,
        title: String,
        content: String,
        tags: List<String>,
    ) {
        val ctx = requireContext()
        try {
            val saved = withContext(Dispatchers.IO) {
                if (existing == null) {
                    // 分级不再由用户选：一律按「事实」落库（排序权重 1.0 是中性默认值）。
                    val (item, _) = MemoryHub.save(
                        ctx, title.ifBlank { deriveTitle(content) }, content, tags,
                        source = MemoryItem.SOURCE_MANUAL,
                    )
                    item
                } else {
                    // 编辑走 update：保留 id / 创建时间 / 命中计数。
                    // 标题留空时用正文首行兜底（与新建同一条规则），而不是保留旧标题——
                    // 用户清空标题就是在说「按现在的正文重起一个」。
                    MemoryHub.update(ctx, existing.id) {
                        it.copy(
                            title = title.ifBlank { deriveTitle(content) },
                            content = content,
                            tags = MemoryStore.normalizeTags(tags),
                            // 正文变了，旧向量立即作废（embedText 与正文不一致即视为过期）。
                        )
                    }
                }
            }
            refresh()
            renderStats()
            if (saved == null) {
                toast("保存失败：记忆已不存在（可能刚被删除）")
                return
            }
            // 嵌入是尽力而为，而且**不再自己判配置**：
            // 判据只留一份在 MemoryEmbedding.embed() 里（本地永远可用 / remote 缺件直接拦下）。
            // 以前这里多一道 isConfigured()，看起来是保护，实际是两份判据漂移的温床：
            // 编辑已有条目时这条路径被走到、而后台重建那条没有，于是坏配置能从侧门发出去 404。
            when (val res = MemoryEmbedding.embedItem(ctx, saved)) {
                is MemoryEmbedding.Result.Err -> toast("已保存，向量暂缓（" + res.message + "）")
                else -> { refresh(); renderStats() }
            }
        } catch (e: Exception) {
            toast("保存失败：" + (e.message ?: e.toString()))
        }
    }

    // ─────────────────────── 每日回忆 ───────────────────────

    /** 回忆模型选择：与润色共用档案列表，不改当前激活模型。 */
    private fun showRecallModelPicker() {
        val ctx = requireContext()
        val auth = com.mcp.deepseek.AuthPrefs(ctx)
        val profiles = runCatching { auth.getOpenAIProfiles() }.getOrDefault(emptyList())
        if (profiles.isEmpty()) {
            toast("还没有模型档案：先去「设置 → 模型」建一份")
            return
        }
        val options = profiles.map {
            com.mcp.memory.ModelPicker.Option(it, com.mcp.memory.ModelPicker.sourceLabel(auth, it))
        }
        val current = com.mcp.memory.MemoryPrefs.recallProfileId(ctx)
        com.mcp.memory.ModelPicker.show(
            context = ctx,
            title = "回忆用哪个模型",
            options = options,
            selectedId = current,
            includeFollow = true,
            followLabel = "跟随当前模型（" + auth.getOpenAIModel() + "）",
        ) { picked ->
            com.mcp.memory.MemoryPrefs.setRecallProfileId(ctx, picked?.id.orEmpty())
            renderRecallStatus()
        }
    }
    
    /** 回忆状态行：模型 / 今天做到哪 / 最近一次自动补的是哪天。 */
    private fun renderRecallStatus() {
        val v = view ?: return
        val ctx = requireContext()
        val tv = v.findViewById<TextView>(R.id.tvRecallStatus) ?: return
        val auth = com.mcp.deepseek.AuthPrefs(ctx)
        val pid = com.mcp.memory.MemoryPrefs.recallProfileId(ctx)
        val modelLabel = if (pid.isBlank()) "跟随当前（" + auth.getOpenAIModel() + "）"
        else runCatching { auth.getOpenAIProfiles().firstOrNull { it.id == pid }?.model }.getOrNull()
            ?.let { it + "　已指定" } ?: "跟随当前（档案已删除）"

        // 运行中只报进度：这一行每隔一两秒就会被 onProgress 改一次，
        // 每次都去读库（MemoryHub.all）纯属浪费。
        if (com.mcp.memory.RecallLauncher.running && recallProgress.isNotBlank()) {
            tv.text = "模型：" + modelLabel + "\n" + recallProgress
            return
        }

        val all = MemoryHub.all(ctx)
        val today = com.mcp.memory.MemoryRecall.todayLabel()
        val yesterday = com.mcp.memory.MemoryRecall.yesterdayLabel()
        val sb = StringBuilder("模型：").append(modelLabel)
        sb.append('\n').append(recallLine(ctx, all, today, "今天"))
        // 再显示「最近一次非今天的记录」：自动回忆补的是最近一个没总结的日期，
        // 用户隔了几天没打开 App 时那一轮不是昨天，写死「昨天」会指错天。
        // 新用户不该看到「昨天：还没回忆」，所以只在真有记录时才占一行。
        val recent = (1..com.mcp.memory.RecallLauncher.MAX_BACKFILL_DAYS)
            .map { com.mcp.memory.MemoryRecall.dateLabel(it) }.firstOrNull { d ->
            val s = com.mcp.memory.RecallRun.load(ctx, d)
            s.done.isNotEmpty() || s.skipped.isNotEmpty() ||
                all.any { com.mcp.memory.MemoryRecall.isRecallItemOf(it, d) }
        }
        if (recent != null) {
            val label = if (recent == yesterday) "昨天" else recent
            sb.append('\n').append(recallLine(ctx, all, recent, label))
        }
        tv.text = sb
    }

    /** 某一天的回忆进度：「已处理 N 个会话 · 库内 M 条（· 待补 K 个）」。 */
    private fun recallLine(
        ctx: android.content.Context,
        all: List<MemoryItem>,
        date: String,
        label: String,
    ): String {
        val st = com.mcp.memory.RecallRun.load(ctx, date)
        val lib = all.count { com.mcp.memory.MemoryRecall.isRecallItemOf(it, date) }
        if (st.done.isEmpty() && lib == 0) return label + "：还没回忆"
        val sb = StringBuilder(label).append("：已处理 ").append(st.done.size)
            .append(" 个会话　库内 ").append(lib).append(" 条")
        if (st.skipped.isNotEmpty()) sb.append("　待补 ").append(st.skipped.size).append(" 个")
        if (lib == 0 && st.done.isNotEmpty()) sb.append("（模型未写入，可重跑）")
        return sb.toString()
    }

    /** 运行中的一行进度，写进状态行（不算进持久化状态）。 */
    private var recallProgress: String = ""

    /**
     * 立即回忆（手动）：逐个会话「压缩 → 总结 → 落库」，**一次只处理一个**。
     *
     * 调度本身在 [com.mcp.memory.RecallLauncher]：这里只负责「按钮 → 启动/停止」和回显。
     * 手动模式会切到载体会话看过程；自动模式（打开 App 检查）留在后台、不跳页，
     * 每个源会话一个临时载体，跑完由 Launcher 删掉。
     *
     * 默认是**续跑**（force=false）：已处理过的会话跳过，只补没做过的。想重跑当天全部，
     * 走「过程」弹窗里的「重跑这一天」，避免点一下按钮就把当天所有会话重新烧一遍。
     */
    private fun runRecall(force: Boolean, date: String? = null) {
        val btn = view?.findViewById<MaterialButton>(R.id.btnRecallNow) ?: return
        if (com.mcp.memory.RecallLauncher.running) {
            com.mcp.memory.RecallLauncher.requestStop()
            btn.text = "正在停止…"
            return
        }
        val act = activity as? com.mcp.MainActivity ?: return
        val ctx = requireContext()
        // 手动点按钮处理哪一天：有欠账就先补欠账（最近一个没总结完的日期，那部分内容
        // 再也等不到了），否则处理今天 —— 用户按这个按钮通常就是想把今天的聊完。
        val targetDate = date
            ?: com.mcp.memory.RecallLauncher.autoTargetDate(ctx)
                .ifBlank { com.mcp.memory.MemoryRecall.todayLabel() }
        recallProgress = ""
        btn.text = "停止"
        val started = com.mcp.memory.RecallLauncher.launch(
            activity = act,
            date = targetDate,
            force = force,
            jump = true,
        ) { st ->
            view?.findViewById<MaterialButton>(R.id.btnRecallNow)?.text = "立即回忆"
            renderRecallStatus()
            if (st != null && st.done.isEmpty() && st.skipped.isEmpty() && isAdded) {
                toast("「" + targetDate + "」没有可回忆的会话")
            }
        }
        if (!started) {
            btn.text = "立即回忆"
            toast("会话页还没准备好，稍后再试")
        }
    }

    // ─────────────────────── 条目操作 ───────────────────────
    
    private fun onEdit(item: MemoryItem) = showEditor(item)

    private fun onTogglePin(item: MemoryItem) {
        val ctx = requireContext()
        MemoryHub.update(ctx, item.id) { it.copy(pinned = !it.pinned) }
        refresh()
        renderStats()
    }

    private fun onToggleEnabled(item: MemoryItem, enabled: Boolean) {
        val ctx = requireContext()
        MemoryHub.update(ctx, item.id) { it.copy(enabled = enabled) }
        refresh()
        renderStats()
    }

    private fun onDelete(item: MemoryItem) {
        val ctx = requireContext()
        MaterialDialogs.confirmDestructive(
            ctx,
            "删除记忆",
            "「" + item.title + "」将被彻底删除，且不会从会话历史里恢复。要保留内容但暂不参与检索，请改用「启用」开关。",
            "删除",
        ) {
            MemoryHub.delete(ctx, item.id)
            refresh()
            renderStats()
        }
    }

    // ─────────────────────── 向量配置 ───────────────────────

    /**
     * 向量（嵌入）设置 —— 本地优先。
     *
     * 只有两种向量化方式，都在**本机**完成：
     *  - 离线哈希（默认）：零配置、零包体，能解决同族写法；
     *  - 端侧模型：ONNX 推理 bge-small-zh，真语义，模型按需下载 ~24MB。
     * 「本机网关 / 自建 /v1/embeddings」这条通道已整体移除 —— 记忆是本地能力，
     * 不该把用户推去再维护一个服务（历史遗留的 remote 配置仍能读，只是不再出现在 UI 上）。
     */
    private fun showVectorConfig() {
        val ctx = requireContext()
        val root = LayoutInflater.from(ctx).inflate(R.layout.dialog_memory_vector, null)
        // 远端（网关）通道已整体移除：记忆是本地能力，需求也明确「不要网关」。
        // 界面只剩「离线 / 端侧模型」两项，因此这里不再有模型名 / 维度 / Base URL / Key 四组控件。
        val toggle = root.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(
            R.id.toggleMemoryEmbedBackend,
        )
        val btnLocal = root.findViewById<MaterialButton>(R.id.btnEmbedBackendLocal)
        // 端侧模型按钮：两态切换的第二项（见 renderBackend 的说明）。
        val btnNeural = root.findViewById<MaterialButton>(R.id.btnEmbedBackendNeural)
        val tvHint = root.findViewById<TextView>(R.id.tvMemoryEmbedLocalHint)



        /**
         * 按当前后端刷新两个按钮的**外观**。
         *
         * 光靠 MaterialButtonToggleGroup 的 checked 态是不够的：它只改描边深浅，
         * 而本地/远端两个都是 OutlinedButton 时，那种深浅差在实机上几乎看不出来（用户原话「点了跟没点一样」）。
         * 所以这里显式换样式：选中的那个用 FilledButton（实心主色底 + 反色文字），另一个退回 OutlinedButton。
         */
        fun applyBackendLook(filled: Pair<Boolean, Boolean>) {
            fun style(btn: MaterialButton, filled: Boolean) {
                // androidx 的 MaterialButton 没有「运行时换 style」的 API，所以只照抄决定观感的四项：
                // 背景色、描边宽、描边色、文字色。其余（圆角、内边距、水波纹）两套样式本就相同。
                btn.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    // colorPrimary 在 appcompat 的 R 里；material 的 R 没有这个属性名。
                    if (filled) themeAttr(btn.context, androidx.appcompat.R.attr.colorPrimary)
                    else android.graphics.Color.TRANSPARENT,
                )
                btn.strokeWidth = if (filled) 0 else dp(1)
                btn.strokeColor = android.content.res.ColorStateList.valueOf(
                    themeAttr(btn.context, com.google.android.material.R.attr.colorOutline),
                )
                btn.setTextColor(
                    themeAttr(
                        btn.context,
                        if (filled) com.google.android.material.R.attr.colorOnPrimary
                        else com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ),
                )
            }
            style(btnLocal, filled.first)
            style(btnNeural, filled.second)
        }

        // 打开弹窗时先跑一次遗留配置纠正。
        // 注意它**不再**改后端选择：只清掉「remote 但发不出请求」的残留池名并如实告知。
        // 旧版本在这里按模型名启发式把用户默默改成 local，用户以为自己还在用网关 —— 已废弃。
        if (runCatching { MemoryPrefs.migrateLegacyRemote(ctx) }.getOrDefault(false)) {
            toast("检测到网关模式缺少端点，已停用向量计算（记忆仍可关键词检索）；补上端点即恢复")
            refresh()
            renderStats()
        }

        val rowNeural = root.findViewById<View>(R.id.rowMemoryNeuralModel)
        val tvNeuralStatus = root.findViewById<TextView>(R.id.tvMemoryNeuralStatus)
        val btnNeuralDownload = root.findViewById<MaterialButton>(R.id.btnMemoryNeuralDownload)
        val filesDir = ctx.applicationContext.filesDir

        /** 刷新端侧模型这一行的文案与按钮（下载 / 删除 / 已就绪）。 */
        fun renderNeuralRow() {
            val ready = com.mcp.embed.EmbeddingModelStore.isReady(filesDir)
            val mb = String.format(Locale.US, "%.1f", com.mcp.embed.EmbeddingModelStore.sizeOnDisk(filesDir) / 1024.0 / 1024.0)
            if (ready) {
                val dim = com.mcp.embed.EmbeddingRuntime.dim
                tvNeuralStatus.text = "端侧模型已就绪：" + com.mcp.embed.EmbeddingModelStore.DEFAULT_LABEL +
                    (if (dim > 0) "（$dim 维）" else "") + "，占用 " + mb + " MB。完全离线运行"
                btnNeuralDownload.text = "删除模型"
            } else {
                tvNeuralStatus.text = "还没下载端侧模型（约 24MB）。下载后完全离线运行，能理解同义改写"
                btnNeuralDownload.text = "下载模型"
            }
        }

        fun renderBackend() {
            val neural = MemoryPrefs.isNeural(ctx)
            rowNeural.visibility = if (neural) View.VISIBLE else View.GONE
            if (neural) renderNeuralRow()
            // 只剩两种：离线哈希（零配置）与端侧模型（真语义）。说明里各自写清「是/不是什么」。
            tvHint.text = if (neural) {
                "端侧模型：ONNX 在本机推理（" + com.mcp.embed.EmbeddingModelStore.DEFAULT_LABEL + "）。\n" +
                    "真语义：能把「部署」和「上线」拉近；不联网、不上传记忆内容。" +
                    "模型没下载时自动退回离线哈希向量，不会报错。"
            } else {
                "离线哈希向量（" + com.mcp.core.memory.LocalHasher.DIM + " 维），零配置、零延迟。\n" +
                    "它按字/词特征比对，能解决「换个说法搜不到」的大部分情况，但不做同义改写推断；" +
                    "想要语义请切到「端侧模型」。"
            }
            if (neural) btnNeural.isChecked = true else btnLocal.isChecked = true
            applyBackendLook(if (neural) Pair(false, true) else Pair(true, false))
        }
        renderBackend()

        btnLocal.setOnClickListener {
            MemoryPrefs.setBackend(ctx, MemoryPrefs.BACKEND_LOCAL)
            renderBackend()
            renderStats()
        }
        btnNeural.setOnClickListener {
            MemoryPrefs.setBackend(ctx, MemoryPrefs.BACKEND_NEURAL)
            renderBackend()
            renderStats()
        }
        toggle.addOnButtonCheckedListener { _, _, _ -> renderBackend() }

        // 下载 / 删除端侧模型：下载是长任务（24MB），放 IO 并回报进度。
        btnNeuralDownload.setOnClickListener {
            val ready = com.mcp.embed.EmbeddingModelStore.isReady(filesDir)
            if (ready) {
                MaterialDialogs.confirmDestructive(
                    ctx,
                    "删除端侧模型",
                    "删除后语义向量会退回离线哈希向量（记忆与标签不受影响）。下次要用需重新下载约 24MB。",
                    "删除",
                ) {
                    // 对话框确认时用户可能已切走（视图销毁）→ viewLifecycleOwner 会抛。
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { com.mcp.embed.EmbeddingModelStore.clear(filesDir) }
                        com.mcp.embed.EmbeddingRuntime.unload()
                        renderNeuralRow()
                        renderStats()
                        toast("已删除端侧模型")
                    }
                }
            } else {
                btnNeuralDownload.isEnabled = false
                btnNeuralDownload.text = "下载中…"
                // 先捕获 scope：ensure 的进度回调在后台线程，那里读 viewLifecycleOwner 会抛。
                val uiScope = viewLifecycleOwner.lifecycleScope
                uiScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            com.mcp.embed.EmbeddingModelStore.ensure(filesDir) { done, total ->
                                val pct = if (total > 0) (done * 100 / total).toInt() else -1
                                uiScope.launch {
                                    if (pct >= 0) btnNeuralDownload.text = "下载中 $pct%" else btnNeuralDownload.text = "下载中…"
                                }
                            }
                        }
                    }
                    btnNeuralDownload.isEnabled = true
                    res.onSuccess {
                        val loaded = com.mcp.embed.EmbeddingRuntime.ensureLoaded(filesDir)
                        renderNeuralRow()
                        renderStats()
                        toast(if (loaded != null) "模型已就绪，可以点「重建」把已有记忆向量化" else "下载完成但加载失败，请重试或换设备")
                    }.onFailure { e ->
                        renderNeuralRow()
                        // 失败原因可能很长（含每个源的具体错误）：用对话框展示而不是 toast，
                        // 否则两三秒就消失，用户连「哪个源、什么错」都来不及看。
                        MaterialDialogs.alert(
                            ctx,
                            "下载失败",
                            (e.message ?: e.toString()) +
                                "\n\n可以：\n" +
                                "· 换 Wi-Fi 后重试（模型约 24MB）\n" +
                                "· 确认能打开 huggingface.co 或 hf-mirror.com\n" +
                                "· 先继续用「离线」模式（不下载也能正常记与搜）",
                        )
                    }
                }
            }
        }
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle("向量设置")
            .setView(root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .setNeutralButton("清空向量") { _, _ ->
                MemoryHub.clearVectors(ctx)
                renderStats()
                refresh()
            }
            .create()
        dialog.show()
        // 先 show 再接管：本地模式没有必填项，但仍要在保存后跑一次自检并把结果说出来。
        // 先 show 再接管：这样可以在保存前做校验并决定关不关弹窗。
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            // 现在只有两种后端（离线哈希 / 端侧模型），没有需要落盘的端点或密钥：
            // 后端本身在点按钮时就已写进 MemoryPrefs，这里只做「切池后提醒重建」。
            val wasNeural = MemoryPrefs.isNeural(ctx)
            dialog.dismiss()
            renderStats()
            if (wasNeural) {
                val ready = com.mcp.embed.EmbeddingModelStore.isReady(filesDir)
                if (!ready) {
                    toast("端侧模型还没下载：点「下载模型」后可启用语义检索；现在按离线哈希向量工作")
                } else {
                    toast("端侧模型已启用。点「重建」把已有记忆按新模型重算一遍向量")
                }
            } else {
                toast("已保存：向量走离线哈希（无需联网）")
            }
        }
    }
    /**
     * 从当前档案的网关读取模型列表，挑一个当嵌入模型（仅「本机网关」模式需要）。
     *
     * 默认只显示看起来支持嵌入的模型；拉不到列表时给可读原因，并保留手填入口。
     */
    private fun pickEmbeddingModel(etModel: TextInputEditText) {
        val ctx = requireContext()
        val profileId = MemoryPrefs.profileId(ctx).ifBlank { null }
        viewLifecycleOwner.lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                com.mcp.memory.EmbeddingModelCatalog.fetch(ctx, profileId)
            }
            res.onFailure { e ->
                toast("读不到模型列表：" + (e.message ?: e.toString()) + "\n可以直接手填，如 bge-m3 / nomic-embed-text")
            }
            val entries = res.getOrNull() ?: return@launch
            if (entries.isEmpty()) {
                toast("网关没有返回任何模型：请直接手填嵌入模型名")
                return@launch
            }
            showModelList(etModel, entries)
        }
    }

    /** 弹一份模型 id 列表；标题里说清「已经过滤掉对话模型」，否则用户会疑惑自己的模型为什么不在。 */
    private fun showModelList(etModel: TextInputEditText, entries: List<com.mcp.memory.EmbeddingModelCatalog.Entry>) {
        val ctx = requireContext()
        val embeddingOnly = entries.filter { it.embeddingCapable }
        val shown = if (embeddingOnly.isNotEmpty()) embeddingOnly else entries
        val names = shown.map { it.id }
        val title = if (embeddingOnly.isNotEmpty())
            "选嵌入模型（共 " + shown.size + " 个，已过滤对话模型）"
        else "选模型（网关没列出明显的嵌入模型，全部 " + shown.size + " 个）"
        MaterialDialogs.choose(ctx, title, names) { which ->
            etModel.setText(names[which])
            toast("已选 " + names[which] + "；保存后会试一次嵌入")
        }
    }
    private fun rebuildVectors() {
        val ctx = requireContext()
        // 端侧模型要先加载（没下载就直接说清楚，别让用户点了等一个注定失败的进度条）。
        if (MemoryPrefs.isNeural(ctx) &&
            !com.mcp.embed.EmbeddingModelStore.isReady(ctx.applicationContext.filesDir)
        ) {
            toast("端侧模型还没下载：在「配置」里点「下载模型」（约 24MB）后再重建；现在仍按离线哈希向量检索")
            return
        }
        if (!MemoryPrefs.isConfigured(ctx)) {
            toast("先配置嵌入模型与端点（点「配置」）")
            return
        }
        val handle = MaterialDialogs.progress(ctx, "重建向量", "准备中…")
        viewLifecycleOwner.lifecycleScope.launch {
            val (ok, fail, firstErr) = MemoryEmbedding.rebuild(ctx, force = false) { done, total ->
                // 按「条数」更新：update() 是字节口径，传条数会被格式化成 "0 KB / 0 KB"。
                runCatching { handle.updateCount(done, total) }
            }
            handle.dismiss()
            refresh()
            renderStats()
            toast(
                if (fail == 0) "向量重建完成：" + ok + " 条"
                else "成功 " + ok + " 条，失败 " + fail + " 条：" + (firstErr ?: "")
            )
        }
    }

    // ─────────────────────── 导入 / 导出 ───────────────────────

    private suspend fun importFromUri(uri: Uri) {
        val ctx = requireContext()
        try {
            val text = withContext(Dispatchers.IO) {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }
            if (text.isNullOrBlank()) {
                toast("文件为空或无法读取");
                return
            }
            val doc = DocumentFile.fromSingleUri(ctx, uri)?.name ?: "导入的记忆"
            val entries = MemoryMarkdown.parse(text, doc.removeSuffix(".md"))
            if (entries.isEmpty()) {
                toast("没有解析出记忆：文件里需要 `## 标题` 分段，或整篇作为一条");
                return
            }
            val (added, merged) = withContext(Dispatchers.IO) { MemoryHub.importAll(ctx, entries) }
            refresh()
            renderStats()
            toast("导入完成：新增 " + added + " 条，已存在 " + merged + " 条")
        } catch (e: Exception) {
            toast("导入失败：" + (e.message ?: e.toString()))
        }
    }

    private suspend fun exportToUri(uri: Uri) {
        val ctx = requireContext()
        try {
            val md = MemoryMarkdown.export(MemoryHub.all(ctx))
            withContext(Dispatchers.IO) {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(md.toByteArray(Charsets.UTF_8)) }
            }
            toast("已导出 " + MemoryHub.all(ctx).size + " 条记忆")
        } catch (e: Exception) {
            toast("导出失败：" + (e.message ?: e.toString()))
        }
    }

    private fun toast(msg: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }

    // ─────────────────────── 列表适配器 ───────────────────────

    private class MemoryAdapter(
        private val onEdit: (MemoryItem) -> Unit,
        private val onTogglePin: (MemoryItem) -> Unit,
        private val onToggleEnabled: (MemoryItem, Boolean) -> Unit,
        private val onDelete: (MemoryItem) -> Unit,
        private val scoreById: Map<String, String>,
    ) : RecyclerView.Adapter<MemoryAdapter.Holder>() {

        private var items: List<MemoryItem> = emptyList()

        fun submit(list: List<MemoryItem>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_memory, parent, false)
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position], scoreById[items[position].id])
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val tvTitle: TextView = view.findViewById(R.id.tvMemoryTitle)
            private val tvTier: TextView = view.findViewById(R.id.tvMemoryTier)
            private val tvTags: TextView = view.findViewById(R.id.tvMemoryTags)
            private val tvSummary: TextView = view.findViewById(R.id.tvMemorySummary)
            private val tvMeta: TextView = view.findViewById(R.id.tvMemoryMeta)
            private val switchEnabled: MaterialSwitch = view.findViewById(R.id.switchMemoryItem)
            private val ivPin: android.widget.ImageView = view.findViewById(R.id.ivMemoryPin)
            // 三个操作按钮是 ImageView 而不是 MaterialButton：底行要塞下「元信息 + 三个操作」，
            // 带内边距与最小宽度的按钮会把元信息挤成省略号。图标 + 无界水波纹更省地方。
            private val btnPin: android.widget.ImageView = view.findViewById(R.id.btnMemoryPin)
            private val btnEdit: android.widget.ImageView = view.findViewById(R.id.btnMemoryEdit)
            private val btnDelete: android.widget.ImageView = view.findViewById(R.id.btnMemoryDelete)

            private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

            fun bind(item: MemoryItem, score: String?) {
                // 兜底不能用空串：老数据里可能有空标题，卡片会变成一条「没有头的记忆」。
                tvTitle.text = item.title.ifBlank { deriveTitle(item.content) }
                ivPin.visibility = if (item.pinned) View.VISIBLE else View.GONE
                tvTier.text = when (item.tier) {
                    MemoryItem.TIER_EPISODE -> "关键"
                    MemoryItem.TIER_NOTE -> "琐记"
                    else -> "事实"
                }
                tvTags.text = item.tags.joinToString("  ") { "#" + it }
                tvTags.visibility = if (item.tags.isEmpty()) View.GONE else View.VISIBLE
                tvSummary.text = item.summary(200)
                val vec = if (item.vector != null) "向量已建" else "无向量"
                // 不再带作用域前缀：分区已废弃，那一栏永远是同一个值，纯占宽度。
                val base = vec + "　命中 " + item.hitCount + "　" + timeFormat.format(Date(item.updatedAt))
                tvMeta.text = if (score.isNullOrBlank()) base else base + "　" + score

                // ⚠️ 先摘监听再设值：RecyclerView 复用 holder，先 setChecked 会把**上一条**的
                // 状态写进这一条（SkillManagementFragment 里踩过的同一个坑）。
                switchEnabled.setOnCheckedChangeListener(null)
                switchEnabled.isChecked = item.enabled
                switchEnabled.setOnCheckedChangeListener { _, checked ->
                    onToggleEnabled(item, checked)
                }

                // 固定态用 tint 表达，不改文案（图标按钮换字会撑变宽度，整行跟着抖）。
                // attr 引用必须走 androidx 的 R（com.mcp.R 只有应用自有资源，没有主题属性）。
                val pinColor = if (item.pinned) androidx.appcompat.R.attr.colorPrimary
                else com.google.android.material.R.attr.colorOnSurfaceVariant
                btnPin.imageTintList = android.content.res.ColorStateList.valueOf(themeAttr(btnPin.context, pinColor))
                btnPin.setOnClickListener { onTogglePin(item) }
                btnEdit.setOnClickListener { onEdit(item) }
                btnDelete.setOnClickListener { onDelete(item) }
            }
        }
    }

    /**
     * 「过程」弹窗：回看落盘的回忆过程日志。
     *
     * 自动回忆在后台跑、跑完还会删掉临时会话，所以这里是用户唯一能回看「哪个会话被总结、
     * 哪个被跳过、哪个失败」的地方。日志由 [com.mcp.memory.RecallLauncher] 逐轮写。
     */
    private fun showRecallWorkspace() {
        val ctx = requireContext()
        val view = layoutInflater.inflate(R.layout.dialog_recall_workspace, null, false)
        val detail = view.findViewById<TextView>(R.id.tvRecallWorkspaceDetail)
        val log = view.findViewById<TextView>(R.id.tvRecallWorkspaceLog)
        val pid = com.mcp.memory.MemoryPrefs.recallProfileId(ctx)
        val auth = com.mcp.deepseek.AuthPrefs(ctx)
        val model = if (pid.isBlank()) auth.getOpenAIModel()
            else runCatching { auth.getOpenAIProfiles().firstOrNull { it.id == pid }?.model }.getOrNull()
                ?: auth.getOpenAIModel()
        // 优先展示今天；今天没跑过就往前找最近一个有记录的一天（自动回忆可能补的是
        // 前天甚至更早），都没有就退回昨天，至少让「还没跑过」的空态有明确日期。
        val date = (0..com.mcp.memory.RecallLauncher.MAX_BACKFILL_DAYS)
            .map { com.mcp.memory.MemoryRecall.dateLabel(it) }
            .firstOrNull {
                val s = com.mcp.memory.RecallRun.load(ctx, it)
                s.records.isNotEmpty() || s.done.isNotEmpty()
            } ?: com.mcp.memory.MemoryRecall.yesterdayLabel()
        val st = com.mcp.memory.RecallRun.load(ctx, date)
        detail.text = date + "　　回忆模型：" + model +
            "\n已处理 " + st.done.size + " 个会话" +
            (if (st.skipped.isNotEmpty()) "，待补 " + st.skipped.size + " 个" else "")
        // 逐会话的结果比「什么时候发起过」有用得多：用户想知道的是哪个会话被总结了、
        // 哪个因为正在生成被跳过、哪个失败了。没有记录时才退回原始过程日志。
        val records = StringBuilder()
        st.records.forEach { r ->
            records.append(if (r.ok) "已完成　" else "未完成　").append(r.title)
            if (r.note.isNotBlank()) records.append("（").append(r.note).append("）")
            records.append('\n')
        }
        log.text = records.toString().ifBlank {
            com.mcp.memory.RecallProcessLog.read(ctx)
                .ifBlank { "还没有记录。开启自动回忆后，打开 App 会把之前没总结的日期补上。" }
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("回忆过程")
            .setView(view)
            // 「全部重跑」是破坏性操作（当天每条会话都要重新烧一遍 token，且会替换旧结论），
            // 只放在这里，并明确到具体日期 —— 主按钮是续跑，不会误触。
            .setNeutralButton("重跑 " + date) { _, _ ->
                val total = com.mcp.memory.MemoryRecall.daySessionIds(ctx, date).size
                androidx.appcompat.app.AlertDialog.Builder(ctx)
                    .setTitle("重跑 " + date + "？")
                    .setMessage("会把这一天的 " + total + " 个会话全部重新处理一遍，" +
                        "旧结论在新结论落库后替换。比续跑慢，也更费 token。")
                    .setPositiveButton("重跑") { _, _ -> runRecall(force = true, date = date) }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setPositiveButton("关闭", null)
            .show()
    }

}






/**
 * 标题兜底规则（新建与编辑共用）：取正文第一个非空行，截到 40 字。
 *
 * 为什么不用「未命名记忆」：一屏都是「未命名记忆」时列表完全失去辨识度，
 * 而正文首行通常是用户自己写的那句最像标题的话。
 */
private fun deriveTitle(content: String): String {
    val line = content.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val stripped = line.trimStart('#', '-', '*', ' ', '\t')
    return stripped.take(40).ifBlank { "未命名记忆" }
}

/** dp → px。布局里的尺寸单位在这里是运行时算的，绕开一层 res 资源。 */
private fun dp(v: Int): Int =
    (v * android.content.res.Resources.getSystem().displayMetrics.density).toInt()
/** 从主题属性取颜色（深浅色各有一份）；取不到时回落到 Material 的中性前景色。 */
private fun themeAttr(ctx: android.content.Context, attr: Int): Int {
    val tv = android.util.TypedValue()
    if (!ctx.theme.resolveAttribute(attr, tv, true)) return 0xFF49454F.toInt()
    return if (tv.resourceId != 0) androidx.core.content.ContextCompat.getColor(ctx, tv.resourceId) else tv.data
}