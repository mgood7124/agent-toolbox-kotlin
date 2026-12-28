package com.mcp

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import androidx.lifecycle.lifecycleScope
import com.mcp.browser.WebBrowser
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.materialswitch.MaterialSwitch
import com.mcp.deepseek.AuthPrefs
import com.mcp.core.llm.BackendType
import com.mcp.data.LocalStore
import com.mcp.serialization.McpJson
import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.mcp.wechat.OpenClawWeChat
import com.mcp.wechat.WeixinConversationGuide
import com.mcp.toolbox.Toolbox
import com.mcp.wechat.WeixinLlmResponder
import com.mcp.composition.ToolRuntimeHolder
import com.mcp.floatwin.BrowserFloatWindow
import android.widget.ImageView
import kotlin.concurrent.thread
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri

/**
 * 设置页：外观主题 + 重置。
 */
class SettingsFragment : Fragment(R.layout.fragment_settings) {

    /**
     * 数值型设置的兜底落盘入口（由 bindAppPage 注入）。
     * 数值输入改成「文本一变就存」之后，这里再兜一层：离开设置页时也存一次，
     * 覆盖「改了值但没触发失焦就退出」的情况。
     */
    private var flushNumericSettings: (() -> Unit)? = null

    /** 人设档案集合的刷新入口（由 bindAppPage 注入）：导入 / 重置后重建列表 + 运行时快照。 */
    private var refreshPersonaSettings: (() -> Unit)? = null

    /** 配置文件导入：单选一个 JSON 文件（SAF，无需存储权限）。 */
    private val configImportPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        importConfig(uri)
    }

    /**
         * LiteRT 模型导入：单选一个 .litertlm 文件（SAF，无需存储权限）。
         *
         * 必须作为 Fragment 字段注册——registerForActivityResult 只能在初始化阶段调用，
         * 放进点击回调会在 RESUMED 后注册而抛 IllegalStateException 崩溃。
         */
        private val litertModelPicker = registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            if (uri != null) importLiteRtModel(uri)
        }
    
        /** 导入完成后刷新 LiteRT 配置区字段（由 bindAppPage 注册）。 */
        private var refreshLiteRtFields: (() -> Unit)? = null
    
        /** 把 SAF 选中的 .litertlm 复制到应用私有目录，并持久化路径。 */
        private fun importLiteRtModel(uri: Uri) {
            val ctx = context ?: return
            runCatching {
                val dst = java.io.File(ctx.filesDir, "models").apply { mkdirs() }
                val out = java.io.File(dst, "model.litertlm")
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { input.copyTo(it) }
                } ?: throw IllegalStateException("无法读取所选文件")
                AuthPrefs(ctx).saveLiteRtModelPath(out.absolutePath)
                refreshLiteRtFields?.invoke()
                Toast.makeText(ctx, "模型已导入：${out.absolutePath}", Toast.LENGTH_LONG).show()
            }.onFailure {
                Toast.makeText(ctx, "导入失败：${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    
        override fun onPause() {
            super.onPause()
            // 兜底：离开设置页时把数值设置落盘（不依赖失焦回调）
            flushNumericSettings?.invoke()
            // 人设档案的编辑是「保存按钮」才落盘，失焦不再隐式保存，故此处无需 flush。
        }

        override fun onDestroyView() {
            super.onDestroyView()
            flushNumericSettings = null
            refreshPersonaSettings = null
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 顶栏导航按钮：抽屉模式是汉堡（开抽屉），底栏模式隐藏（底栏自身就是入口）。
        // 原先设置页没有工具栏，切到抽屉模式后这里没有唤出抽屉的入口。
        toolbar = view.findViewById(R.id.settingsToolbar)
        toolbar?.setNavigationOnClickListener { (activity as? MainActivity)?.openNavDrawer() }
        // 主动问一次当前模式：applyNavMode 可能在本视图创建之前就已执行完，
        // 那时 setDrawerMode 找不到 toolbar 会空转，这里补同步。
        (activity as? MainActivity)?.let { drawerMode = it.isDrawerNavMode() }
        applyDrawerIcon()
        bindAppPage(view)
    }

    /** 导航模式是否为抽屉（与 MainActivity 默认一致：底栏）。 */
    private var drawerMode = false
    private var toolbar: com.google.android.material.appbar.MaterialToolbar? = null

    /** 由 MainActivity 在导航模式切换时调用。 */
    fun setDrawerMode(enabled: Boolean) {
        drawerMode = enabled
        applyDrawerIcon()
    }

    private fun applyDrawerIcon() {
        val ctx = context ?: return
        val tb = toolbar ?: return
        tb.navigationIcon = if (drawerMode) {
            androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_menu)
        } else null
    }

    /** 读取 SAF 选中的配置文件并导入（覆盖写回）。 */
    private fun importConfig(uri: Uri) {
        val tvBackupStatus = view?.findViewById<TextView>(R.id.tvBackupStatus)
        tvBackupStatus?.text = "导入中…"
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val json = requireContext().contentResolver.openInputStream(uri)?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                } ?: throw IllegalStateException("无法读取所选文件")
                ConfigBackup.importFromStream(requireContext(), json)
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { summary ->
                    // 导入把整份 prefs 覆盖掉了，必须让编排器重读 —— 否则 Agent 相关设置
                    // 仍是导入前的旧值，用户会以为「导入了但没生效、要重启」。
                    ChatBridge.reloadAgentSettingsEverywhere()
                    // 监视目录与唤醒间隔也是配置的一部分：导入后要立刻按新值重开监视。
                    // 不重开的话，导入时监视本来关着、新配置里开着，它就永远不会启动 ——
                    // 而界面上开关是「开」的，用户只会以为它坏了。
                    runCatching { com.mcp.CodeWatch.startIfConfigured(requireContext()) }
                        .onFailure { com.mcp.LogStore.w("ROUTER", "导入后重启文件监视失败: " + it.message) }
                    // 人设档案同理：持久化值变了，运行时快照、列表、以及**已有会话的
                    // 首条 system** 都要跟着刷新，否则「导入后界面是旧文本、组包还是旧人设」。
                    val importedAuth = AuthPrefs(requireContext())
                    val importedPersona = importedAuth.getPersonaProfiles()
                        .firstOrNull { it.id == importedAuth.getActivePersonaId() }
                    com.mcp.core.prompt.PresetPromptOverride.setCustomPrompts(
                        importedPersona?.systemPrompt ?: "",
                        importedPersona?.agentMd ?: "",
                        importedPersona?.callStyle ?: "",
                        importedPersona?.toolList ?: "",
                        importedPersona?.toolParser ?: "",
                        userContext = importedPersona?.userContext,
                    )
                    com.mcp.ChatBridge.notifyPersonaChanged()
                    refreshPersonaSettings?.invoke()
                    tvBackupStatus?.text = "$summary（Agent 设置已即时生效；外观/主题需重启 App）"
                    Toast.makeText(requireContext(), summary, Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    tvBackupStatus?.text = "导入失败：${e.message?.take(120)}"
                    Toast.makeText(requireContext(), "导入失败：${e.message?.take(80)}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** 软件设置页绑定（外观主题 + 重置）。 */
    /**
     * 新建一个会话并设为 API 转发默认归属会话。
     *
     * 与 Tabs.createNewSession 同源逻辑，但不受会话页 UI 约束：
     *  - DeepSeek 逆向：调远端 createSession 拿服务端 id；
     *  - 其它后端：本地生成「tag-uuid」会话，写入对应命名空间。
     *
     * @param refresh 成功后的回调（刷新归属会话显示）
     */
    private fun createApiForwardSession(refresh: () -> Unit) {
        val ctx = requireContext().applicationContext
        val auth = AuthPrefs(requireContext())
        val backend = auth.getBackend()
        val tag = LocalStore.backendTag(backend)

        if (backend != BackendType.DEEPSEEK_REVERSE) {
            val id = tag + "-" + java.util.UUID.randomUUID()
            val session = com.mcp.core.chat.ChatSession(
                id = id, title = "", pinned = false, updatedAt = 0.0,
                model = auth.getOpenAIModel(),
                contextWindow = auth.getOpenAIContextWindow(),
                maxInput = auth.getOpenAIMaxInput(),
                presetId = com.mcp.preset.PresetRuntime.userPreferredId(ctx)
            )
            val list = LocalStore.loadSessions(ctx, tag).toMutableList()
            list.add(0, session)
            LocalStore.saveSessions(ctx, tag, list)
            ApiForwardPrefs.setSessionId(ctx, id)
            LogStore.i("WEB", "API 转发新建本地会话 id=" + id)
            Toast.makeText(requireContext(), "已新建并绑定会话", Toast.LENGTH_SHORT).show()
            refresh()
            return
        }

        val token = auth.getToken()
        if (token.isNullOrEmpty()) {
            Toast.makeText(requireContext(), "未登录，无法新建会话", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(requireContext(), "正在新建会话…", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val id = com.mcp.deepseek.DeepSeekApi.createSession(token)
                val session = com.mcp.core.chat.ChatSession(
                    id = id, title = "", pinned = false, updatedAt = 0.0,
                    presetId = com.mcp.preset.PresetRuntime.userPreferredId(ctx)
                )
                val list = LocalStore.loadSessions(ctx, tag).toMutableList()
                if (list.none { it.id == id }) list.add(0, session)
                LocalStore.saveSessions(ctx, tag, list)
                ApiForwardPrefs.setSessionId(ctx, id)
                LogStore.i("WEB", "API 转发新建 DeepSeek 会话 id=" + id)
                activity?.runOnUiThread {
                    Toast.makeText(requireContext(), "已新建并绑定会话", Toast.LENGTH_SHORT).show()
                    refresh()
                }
            } catch (e: Exception) {
                val msg = if (e is com.mcp.deepseek.DeepSeekException) "HTTP " + e.httpCode + ": " + e.message else (e.message ?: e.toString())
                LogStore.e("WEB", "API 转发新建会话失败：" + msg)
                activity?.runOnUiThread {
                    Toast.makeText(requireContext(), "新建会话失败：" + msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun bindAppPage(page: View) {
        val activity = requireActivity() as MainActivity
        val prefs = activity.getSharedPreferences(MainActivity.PREF_TAB_MODE, android.content.Context.MODE_PRIVATE)
        // SettingsFragment 自身无 auth 字段（auth 属于 SessionFragment），此处按需构造；
        // AuthPrefs 基于同一份加密存储，写入对 ChatBridge / SessionFragment 可见。
        val auth = AuthPrefs(requireContext())

        // 工具调用去重开关：读当前值 + 切换时持久化
        val swToolDedup = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swToolDedup)
        swToolDedup.isChecked = auth.isToolDedupEnabled()
        swToolDedup.setOnCheckedChangeListener { _, checked -> auth.setToolDedupEnabled(checked) }

        // 「提示词注入明细」卡已整体下线：人格归人设、记忆归记忆库，都不该有总闸。

        // 「前缀缓存断点」开关已**下线**（控件 / 可见性 / 绑定三处同批删除）：
        // 它守的是一个**没有任何字节级效果**的字段。cache_control 只有 Anthropic 原生协议
        // 认；本项目的 OpenAI 兼容路径把消息序列化成 OpenAI Chat 格式，该字段发出去
        // 要么被忽略、要么被拒——真正的缓存由上游按内容前缀自动做，与它无关。
        // 推导过程见 docs/prefix-cache.md③，回归由 OpenAIPrefixCacheTest 兜住。

        // 工具调用协议风格：仅对**文本协议后端**（DeepSeek 逆向 / Web 自动化）有意义。
        // OpenAI 兼容走原生 tools 参数、LiteRT 由适配层自行处理——它们没有「正文里写
        // 调用」这回事，展示这个选项只会误导。判据与 ChatBridge.buildToolResult 同源
        // （com.mcp.core.llm.usesTextToolProtocol），不再各写一份。
        // 对全部预设生效（含极简与 PTC）——协议风格与预设正交，预设声明只作为
        // 「跟随预设」时的取值来源，不再有强制锁定的预设。
        // 控件引用在此声明（供 applyBackendVisibility 闭包捕获，统一控制显隐）；
        // 可见性不在本处直接设置，避免与后端切换时的刷新逻辑各写一份。
        val protocolStyleTitle = page.findViewById<android.widget.TextView>(R.id.tvProtocolStyleTitle)
        val protocolStyleHint = page.findViewById<android.widget.TextView>(R.id.tvProtocolStyleHint)
        val protocolStyleGroup = page.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.protocol_style_group)
        protocolStyleGroup.check(
            when (auth.getProtocolStylePref()) {
                "line" -> R.id.protocol_line
                "xml" -> R.id.protocol_xml
                "json" -> R.id.protocol_json
                else -> R.id.protocol_follow
            }
        )
        protocolStyleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val v = when (checkedId) {
                R.id.protocol_line -> "line"
                R.id.protocol_xml -> "xml"
                R.id.protocol_json -> "json"
                else -> ""
            }
            auth.setProtocolStylePref(v)
            // 立即生效：让预设重新应用（重注入提示词）
            com.mcp.preset.PresetRuntime.apply(
                requireContext(),
                com.mcp.composition.ToolRuntimeHolder.get(requireContext(), auth),
                com.mcp.preset.PresetRuntime.current,
            )
            // 已建立的会话首次解析后会与全局解耦，需显式广播，否则旧会话仍按老风格收发
            com.mcp.ChatBridge.notifyProtocolStyleChanged()
            Toast.makeText(requireContext(), if (v.isEmpty()) "协议风格：跟随预设" else "协议风格：" + v.uppercase(), Toast.LENGTH_SHORT).show()
        }

        // ── 人设档案集合（与运行模式预设解耦）──
        // 多份人设并存，单击切换、长按编辑、左右滑删。激活档案的五段提示词由运行时
        // 按当前激活档案实时取用（PresetRuntime.bootstrap 冷启动恢复、切档即时生效）。
        // 文本原样保存：缩进、空行、围栏都是提示词内容，trim 会改变模型看到的东西。
        val personaProfileList = page.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.persona_profile_list)
        val btnAddPersona = page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_persona)
        personaProfileList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(requireContext())
        personaProfileList.isNestedScrollingEnabled = false

        // 切档 / 保存后：把激活档案五段灌入运行时快照（含所有会话快照刷新）。
        // 只刷新快照还不够：system 是会话首轮一次性产物，已建立的会话不会自动重灌，
        // 必须再通知 ChatBridge 给所有会话打重注入标记，当前会话下一条消息才按新人设组包。
        fun applyActivePersonaToRuntime() {
            val activeId = auth.getActivePersonaId()
            val persona = auth.getPersonaProfiles().firstOrNull { it.id == activeId }
            // 真机可核对：命中=false 说明激活 id 与档案对不上，五段会全空、回落内置模板，
            // 表现为「切了人设但发出去没变」——这类问题在界面上看不出来，只能靠日志定位。
            com.mcp.LogStore.i(
                "PERSONA",
                "激活档案 id=$activeId 命中=${persona != null} " +
                    "system=${persona?.systemPrompt?.length ?: 0} " +
                    "agentMd=${persona?.agentMd?.length ?: 0} " +
                    "callStyle=${persona?.callStyle?.length ?: 0} " +
                    "toolList=${persona?.toolList?.length ?: 0} " +
                    "toolParser=${persona?.toolParser?.length ?: 0} " +
                    "userContext=${persona?.userContext?.length ?: 0}",
            )
            com.mcp.core.prompt.PresetPromptOverride.setCustomPrompts(
                persona?.systemPrompt ?: "",
                persona?.agentMd ?: "",
                persona?.callStyle ?: "",
                persona?.toolList ?: "",
                persona?.toolParser ?: "",
                userContext = persona?.userContext,
            )
            com.mcp.ChatBridge.notifyPersonaChanged()
        }

        // 新建 / 重置人设时，预填「系统提示词 / Agent.md / 调用方式 / 工具列表形式 / 工具解析器」
        // 的真实当前值：让用户直接看到系统当前实际使用的提示词与协议段（非示例模板）。
        // 工具列表只用「正在启用的工具」（与运行时会话工具箱口径一致），避免预填出未启用的工具。
        // 五个字段只作一次性取值载体，用普通局部类即可，无需 data class 的 equals/copy。
        class DefaultPersonaFields(
            val systemPrompt: String,
            val agentMd: String,
            val callStyle: String,
            val toolList: String,
            val toolParser: String,
        )

        fun buildDefaultPersonaFields(): DefaultPersonaFields {
            val appCtx = requireContext().applicationContext
            val composer = com.mcp.core.prompt.SystemPromptComposer(
                appCtx,
                com.mcp.core.skill.SkillRepository(appCtx),
            )
            // 用「正在启用的工具」而非全部工具：过滤口径与运行时注册（ToolRuntimeFactory）
            // 逐条对齐，否则预填出的清单会包含模型根本调不到的工具：
            //   1. ToolPrefs.isEnabled —— 用户在工具页的开关（含分组默认关）；
            //   2. 后端能力门控 —— 弱协议后端下委派工具不注册，预填也不该列。
            // 注意 base() 是**全量**注册表（ToolRuntimeFactory 建的那个 toolbox），
            // 它本身就只装了启用的工具；仍再过一遍 isEnabled 是为了防「运行中切开关」
            // 后 base 尚未重建的窗口期，口径以当前 pref 为准。
            val agentCapable = com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())
            val enabledBox = runCatching {
                Toolbox().apply {
                    com.mcp.composition.SessionToolboxes.base().all().forEach { def ->
                        if (!ToolPrefs.isEnabled(appCtx, def.name)) return@forEach
                        if (!agentCapable && com.mcp.core.llm.AgentCapability.isSubagentTool(def.name)) return@forEach
                        register(def)
                    }
                }
            }.getOrElse { Toolbox() }
            val style = com.mcp.core.prompt.PresetPromptOverride.protocolStyle
            val (callStyle, toolList, toolParser) =
                composer.defaultPersonaProtocolSections(enabledBox, style)
            return DefaultPersonaFields(
                // 取「当前真实生效」的系统提示词 / Agent.md：运行时覆盖（含当前激活人设）优先，
                // 回落设置页全局自定义，再回落 assets 模板——与 composeDeepSeek 实际注入的口径一致。
                systemPrompt = composer.currentSystemPromptRendered(
                    com.mcp.core.prompt.PresetPromptOverride.customSystemPrompt
                ) ?: "",
                agentMd = composer.currentAgentSoulText(
                    com.mcp.core.prompt.PresetPromptOverride.customAgentMd
                ) ?: "",
                callStyle = callStyle,
                toolList = toolList,
                toolParser = toolParser,
            )
        }

        lateinit var refreshPersonaProfiles: () -> Unit
        val personaAdapter = com.mcp.PersonaProfileAdapter(
            requireContext(), auth,
            onActivated = { applyActivePersonaToRuntime() },
            onChanged = { refreshPersonaProfiles() },
            protocolActive = com.mcp.core.llm.usesTextToolProtocol(auth.getBackend()),
        )
        personaProfileList.adapter = personaAdapter

        refreshPersonaProfiles = {
            personaAdapter.submit(auth.getPersonaProfiles(), auth.getActivePersonaId())
        }
        // 供导入 / 重置流程重建列表（fragment 级入口）
        refreshPersonaSettings = { refreshPersonaProfiles() }

        btnAddPersona.setOnClickListener {
            MaterialDialogs.prompt(
                context = requireContext(),
                title = getString(R.string.settings_persona_new_title),
                hint = getString(R.string.settings_persona_new_hint),
                confirmText = "确定",
            ) { name ->
                val f = buildDefaultPersonaFields()
                val p = auth.createPersonaProfile(
                    name,
                    systemPrompt = f.systemPrompt,
                    agentMd = f.agentMd,
                    callStyle = f.callStyle,
                    toolList = f.toolList,
                    toolParser = f.toolParser,
                )
                auth.setActivePersonaId(p.id)
                applyActivePersonaToRuntime()
                refreshPersonaProfiles()
            }
        }

        // 左右滑动删除（与 OpenAI / Web 自动化档案同交互）。
        androidx.recyclerview.widget.ItemTouchHelper(
            object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
                0,
                androidx.recyclerview.widget.ItemTouchHelper.LEFT or androidx.recyclerview.widget.ItemTouchHelper.RIGHT
            ) {
                // 关闭长按拖拽：本列表只用左右滑动删除，不依赖长按拖拽。
                // 否则 ItemTouchHelper 会在 item 上拦截长按来尝试发起拖拽（dragDirs = 0，
                // 本就没实现拖拽排序），吞掉输入框 EditText 的长按，选区手柄弹不出来。
                // 关掉的只是列表层的「长按发起拖拽」：输入框长按、列表行长按展开照常可用。
                override fun isLongPressDragEnabled(): Boolean = false

                override fun onMove(
                    rv: androidx.recyclerview.widget.RecyclerView,
                    vh: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                    target: androidx.recyclerview.widget.RecyclerView.ViewHolder
                ) = false

                override fun onSwiped(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder, dir: Int) {
                    val pos = vh.bindingAdapterPosition
                    val list = personaAdapter.currentList
                    if (pos !in list.indices) { personaAdapter.notifyItemChanged(pos); return }
                    val p = list[pos]
                    MaterialDialogs.confirmDestructive(
                        context = requireContext(),
                        title = "删除人设",
                        message = getString(R.string.settings_persona_delete_confirm, p.name),
                        confirmText = "删除",
                        onCancel = { personaAdapter.notifyItemChanged(pos) },
                    ) {
                        auth.deletePersonaProfile(p.id)
                        applyActivePersonaToRuntime()
                        refreshPersonaProfiles()
                    }
                }
            }
        ).attachToRecyclerView(personaProfileList)

        refreshPersonaProfiles()

        // 微信会话引导：每页展示的会话数（1~10）。写入引导自身的 wx_conv_guide 偏好，
        // WeixinConversationGuide.pageSize() 直接读取，引导代码无需改动。
        val etWeixinGuidePageSize = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etWeixinGuidePageSize)
        val guidePrefs = requireContext().getSharedPreferences(WeixinConversationGuide.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        etWeixinGuidePageSize.setText(guidePrefs.getInt(WeixinConversationGuide.KEY_PAGE_SIZE, WeixinConversationGuide.DEFAULT_PAGE_SIZE).toString())
        etWeixinGuidePageSize.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val n = etWeixinGuidePageSize.text?.toString()?.toIntOrNull() ?: WeixinConversationGuide.DEFAULT_PAGE_SIZE
                guidePrefs.edit().putInt(WeixinConversationGuide.KEY_PAGE_SIZE, n.coerceIn(1, WeixinConversationGuide.MAX_PAGE_SIZE)).apply()
            }
        }

        // 外观主题（跟随系统 / 浅色 / 深色）
        val themeGroup = page.findViewById<MaterialButtonToggleGroup>(R.id.theme_group)
        val currentTheme = prefs.getString(MainActivity.PREF_THEME, MainActivity.THEME_SYSTEM) ?: MainActivity.THEME_SYSTEM
        themeGroup.check(
            when (currentTheme) {
                MainActivity.THEME_LIGHT -> R.id.theme_light
                MainActivity.THEME_DARK -> R.id.theme_dark
                else -> R.id.theme_system
            }
        )
        themeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val theme = when (checkedId) {
                R.id.theme_light -> MainActivity.THEME_LIGHT
                R.id.theme_dark -> MainActivity.THEME_DARK
                else -> MainActivity.THEME_SYSTEM
            }
            // 保存并全局应用（会重建 Activity，当前会话由 SessionFragment 恢复）
            activity.setAppTheme(theme)
        }

        // ── 导航方式（侧滑抽屉 / 底部导航栏）──
        // 与主题切换同样触发 Activity 重建吗？不需要：applyNavMode 只切可见性与抽屉锁，
        // 页面状态由常驻 Fragment 保留，直接调 MainActivity 即可即时生效。
        val navModeGroup = page.findViewById<MaterialButtonToggleGroup>(R.id.nav_mode_group)
        val currentNavMode = prefs.getString(MainActivity.PREF_NAV_MODE, MainActivity.NAV_DRAWER)
            ?: MainActivity.NAV_DRAWER
        navModeGroup.check(
            if (currentNavMode == MainActivity.NAV_DRAWER) R.id.nav_mode_drawer else R.id.nav_mode_bottom
        )
        navModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.nav_mode_bottom) MainActivity.NAV_BOTTOM else MainActivity.NAV_DRAWER
            prefs.edit().putString(MainActivity.PREF_NAV_MODE, mode).apply()
            activity.applyNavMode(mode)
        }

        // ── LLM 后端选择（DeepSeek 逆向 / OpenAI 兼容）──
        val backendGroup = page.findViewById<MaterialButtonToggleGroup>(R.id.backend_group)

        // 重走首次运行初始化向导（后端 / 凭据 / 权限）。force=true：已完成初始化也照常进入。
        page.findViewById<MaterialButton>(R.id.btnReopenSetup).setOnClickListener {
            startActivity(SetupActivity.intent(requireContext(), force = true))
        }
        val openaiConfig = page.findViewById<View>(R.id.openai_config)
            // LiteRT 本地模型配置区（与 deepseek/openai 配置区同构）
            val litertConfig = page.findViewById<View>(R.id.litert_config)
            // 本地模型：引擎二选一（LiteRT / MNN），各对应一个子配置区
            val mnnSubConfig = page.findViewById<View>(R.id.mnn_sub_config)
            val litertSubConfig = page.findViewById<View>(R.id.litert_sub_config)
            val localEngineGroup = page.findViewById<android.widget.RadioGroup>(R.id.local_engine_group)
            val etLitertModel = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.litert_et_model)
            val etLitertTemp = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.litert_et_temp)
        val etLitertMaxTokens = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.litert_et_max_tokens)
            val groupLitertBackend = page.findViewById<android.widget.RadioGroup>(R.id.litert_backend_group)
            // MNN 本地模型字段
            val etMnnModelDir = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.mnn_et_model_dir)
            val etMnnThreads = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.mnn_et_threads)
            val etMnnMaxOutput = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.mnn_et_max_output)

            // MNN 字段初值 + 失焦即存（与 LiteRT 区同款交互）
            etMnnModelDir.setText(auth.getMnnModelDir())
            etMnnModelDir.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) auth.saveMnnModelDir(etMnnModelDir.text?.toString().orEmpty())
            }
            etMnnThreads.setText(auth.getMnnThreads().toString())
            etMnnThreads.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    val v = etMnnThreads.text?.toString()?.trim()?.toIntOrNull() ?: 4
                    auth.saveMnnThreads(v.coerceIn(1, 16))
                }
            }
            etMnnMaxOutput.setText(auth.getMnnMaxOutput().toString())
            etMnnMaxOutput.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    val v = etMnnMaxOutput.text?.toString()?.trim()?.toIntOrNull() ?: 4096
                    auth.saveMnnMaxOutput(v.coerceIn(64, 32768))
                }
            }

            // 引擎选择的回填与监听放在 applyBackendVisibility 定义之后（该闭包需先就位）。
        val deepseekConfig = page.findViewById<View>(R.id.deepseek_config)
        val etDsContextWindow = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.ds_et_context_window)
        val etDsMaxInput = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.ds_et_max_input)
        // ── OpenAI 兼容：多配置档案（文件夹样式列表）──
        val openaiProfileList = page.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.openai_profile_list)
        val btnAddOpenAIProfile = page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_openai_profile)
        openaiProfileList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(requireContext())
        // 切换 / 保存 / 新建 / 删除档案都不重建会话：会话按后端隔离而非档案，
        // 且配置是每请求实时读取的。reloadSessionsForBackend() 只留给「切换后端」
        // 与「清空本地会话」这两个真正让会话失效的场景（见下方各自调用点）。
        // 分组重命名 / 档案保存后统一走这里重取：重命名只改显示名，保存可能改 baseUrl 换组，
        // 两者都必须重建行列表（分组头里的名字与数量都变了）。
        lateinit var refreshOpenAIProfiles: () -> Unit
        val openaiAdapter = com.mcp.OpenAIProfileAdapter(requireContext(), auth) { refreshOpenAIProfiles() }
        openaiProfileList.adapter = openaiAdapter

        refreshOpenAIProfiles = {
            openaiAdapter.submit(auth.getOpenAIProfileGroups(), auth.getActiveOpenAIProfileId())
        }

        // 删除一个「配置文件夹」（= 同一 baseUrl 下的整组档案），带二次确认。
        //
        // 组内可能包含**当前激活档案**：AuthPrefs.deleteOpenAIProfile 已处理 active 回退
        //（全删完则回退到遗留单档键），所以逐个删即可，不需要额外补偿逻辑。
        // 取消时必须 notifyItemChanged 复位，否则滑走的行会停在半滑状态（与单条删除一致）。
        fun deleteOpenAIProfileGroup(group: com.mcp.deepseek.OpenAIProfileGroup, pos: Int) {
            MaterialDialogs.confirmDestructive(
                context = requireContext(),
                title = "删除配置文件夹",
                message = "确定删除「${group.name}」这个配置文件夹吗？" +
                    "其中的 ${group.profiles.size} 个配置（${group.profiles.joinToString("、") { it.model }}）会一并删除。",
                confirmText = "全部删除",
                onConfirm = {
                    // 逐个删：AuthPrefs 没有批量接口，且 deleteOpenAIProfile 内部维护 active 回退，
                    // 绕过它直接改存储会留下指向已删档案的 activeId。
                    for (pr in group.profiles) auth.deleteOpenAIProfile(pr.id)
                    ChatBridge.notifyProfileConfigChanged()
                    refreshOpenAIProfiles()
                },
                onCancel = { openaiAdapter.notifyItemChanged(pos) },
            )
        }

        // 注：「获取模型列表」已移到每个档案卡片展开后的编辑器里（见 OpenAIProfileAdapter）。
        // 原先放在这里只对「当前激活档案」生效，隐含了「必须先激活某个档」的前提；
        // 移到卡片内后，参数（Base URL / Key）就是用户眼前那一份，语义更直接。

        // 新建配置：先填 Base URL / API Key → 可拉取模型多选 → 也可手填模型名。
        // 两条路并存的原因：拉取依赖网络与服务端支持（部分网关不实现 /models），
        // 手填是永远可用的兜底；而拉取能把「知道有哪些模型」这件事交给服务端。
        btnAddOpenAIProfile.setOnClickListener {
            // 预填当前激活档案的 URL / Key：多数场景是「在同一个 API 下再加几个模型」
            val active = auth.getOpenAIProfiles().firstOrNull { it.id == auth.getActiveOpenAIProfileId() }
            MaterialDialogs.newOpenAIProfile(
                context = requireContext(),
                initialBaseUrl = active?.baseUrl.orEmpty(),
                initialApiKey = active?.apiKey.orEmpty(),
                onFetchModels = { baseUrl, apiKey, onResult ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        val r = runCatching {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.mcp.llm.OpenAIModels.fetchModelIds(
                                    baseUrl = baseUrl,
                                    apiKey = apiKey,
                                    insecureSkipVerify = active?.insecureSkipVerify == true,
                                )
                            }
                        }
                        r.onSuccess { onResult(it, null) }
                            .onFailure { onResult(null, it.message) }
                    }
                },
            ) { baseUrl, apiKey, models ->
                // 逐个建档：URL 相同则自动归入同一分组（groupKeyOf 按 baseUrl 归并），
                // Key 用本次填的，不影响该分组下已有档案（createOpenAIProfileFrom 只新增不覆盖）。
                var first: String? = null
                for (m in models) {
                    val pp = auth.createOpenAIProfileFrom(
                        model = m,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        temperature = active?.temperature ?: 0.7,
                        maxOutput = active?.maxOutput ?: 16384,
                        contextWindow = active?.contextWindow ?: 0,
                        maxInput = active?.maxInput ?: 0,
                        insecureSkipVerify = active?.insecureSkipVerify == true,
                        // 默认档走 AuthPrefs 常量，别在这里再硬编码一份 "high"（曾与 LLM 侧的默认值分叉）。
                        reasoningEffort = active?.reasoningEffort ?: AuthPrefs.DEFAULT_OPENAI_REASONING_EFFORT,
                    )
                    if (first == null) first = pp.id
                }
                // 新建后激活第一个：用户刚建的配置就是他想用的
                first?.let { auth.setActiveOpenAIProfileId(it) }
                ChatBridge.notifyProfileConfigChanged()
                // 顺序要紧：refreshOpenAIProfiles() 内部的 submit 会做折叠集同步，
                // 把新分组标为「默认折叠」。expandGroup 必须在它之后执行才不会被覆盖。
                refreshOpenAIProfiles()
                // 默认折叠，但刚建的东西必须可见 —— 否则用户以为没建成功
                auth.getOpenAIProfiles().firstOrNull { it.id == first }
                    ?.let { openaiAdapter.expandGroup(auth.groupKeyOf(it)) }
            }
        }

        val openaiSwipe = androidx.recyclerview.widget.ItemTouchHelper(
            object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
                0,
                androidx.recyclerview.widget.ItemTouchHelper.LEFT or androidx.recyclerview.widget.ItemTouchHelper.RIGHT
            ) {
                // 关闭长按拖拽：openai 列表只用左右滑动删除，不依赖长按拖拽。
                // 否则 ItemTouchHelper 会在 item 上拦截长按来尝试发起拖拽（dragDirs = 0，
                // 本就没实现拖拽排序），吞掉输入框 EditText 的长按，选区手柄弹不出来。
                // 关掉的只是列表层的「长按发起拖拽」：输入框长按、列表行长按展开照常可用。
                override fun isLongPressDragEnabled(): Boolean = false

                override fun onMove(
                    rv: androidx.recyclerview.widget.RecyclerView,
                    vh: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                    target: androidx.recyclerview.widget.RecyclerView.ViewHolder
                ) = false

                /** 档案行与分组头都可滑删：前者删一条配置，后者删整组（= 删掉整个配置文件夹）。 */
                override fun getSwipeDirs(
                    recyclerView: androidx.recyclerview.widget.RecyclerView,
                    viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
                ): Int {
                    val pos = viewHolder.bindingAdapterPosition
                    val swipeable = openaiAdapter.profileAt(pos) != null || openaiAdapter.groupAt(pos) != null
                    return if (swipeable) super.getSwipeDirs(recyclerView, viewHolder) else 0
                }

                override fun onSwiped(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder, dir: Int) {
                    val pos = vh.bindingAdapterPosition
                    // 行下标 → 档案 / 分组：折叠状态会改变行号，不能按「第几个」缓存映射
                    val pp = openaiAdapter.profileAt(pos)
                    if (pp == null) {
                        // 不是档案行，那可能是分组头 → 整组删除（配置文件夹）
                        val group = openaiAdapter.groupAt(pos)
                        if (group == null) { openaiAdapter.notifyItemChanged(pos); return }
                        deleteOpenAIProfileGroup(group, pos)
                        return
                    }
                    MaterialDialogs.confirmDestructive(
                        context = requireContext(),
                        title = "删除配置",
                        message = "确定删除「${pp.model}」这个 OpenAI 配置吗？",
                        confirmText = "删除",
                        onConfirm = {
                            // 删除的是当前激活档案时，AuthPrefs 已把 active 回退到首个剩余档案
                            // （全删完则为 null，配置读取回退到遗留单档键）。会话历史不受影响，
                            // 无需重建——换了个配置，下次请求自然生效。
                            auth.deleteOpenAIProfile(pp.id)
                            ChatBridge.notifyProfileConfigChanged()   // 删除激活档后 active 回退到首个：看板同步刷新
                            refreshOpenAIProfiles()
                        },
                        // 取消（含点外部/返回键）要把滑走的条目复位，否则卡片会停在半滑状态
                        onCancel = { openaiAdapter.notifyItemChanged(pos) },
                    )
                }
            }
        )
        openaiSwipe.attachToRecyclerView(openaiProfileList)

        refreshOpenAIProfiles()



        // 限流重试
        val etRetryMax = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etRetryMax)
        val etRetryInterval = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etRetryInterval)
        val etTaskInterval = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etTaskInterval)
        // 请求超时（秒）：0 = 客户端默认 300 秒。全局一项，不按档案分开——
        // 它描述的是「这条链路有多慢」，与用哪个模型、哪个 Key 无关。
        val etLlmReadTimeout = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etLlmReadTimeout)
        etRetryMax.setText(prefs.getInt("retry_max", 3).toString())
        etRetryInterval.setText(prefs.getFloat("retry_interval_sec", 3f).toString())
        etLlmReadTimeout.setText(auth.getLlmReadTimeoutSec().toString())
        etTaskInterval.setText(prefs.getFloat("task_interval_sec", 3f).toString())

        // 「续聊前等缓存写完」开关（默认开）：关掉则续聊不再补动态等待，
        // 间隔只剩任务执行间隔。开关值写同一份 prefs（PREF_TAB_MODE）。
        val switchCacheWriteGap = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switchCacheWriteGap
        )
        switchCacheWriteGap.isChecked = prefs.getBoolean(com.mcp.ChatBridge.PREF_CACHE_WRITE_GAP, true)
        switchCacheWriteGap.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(com.mcp.ChatBridge.PREF_CACHE_WRITE_GAP, isChecked).apply()
        }

        // Xposed 通道开关：与上面这组参数同轴——官方 DeepSeek App 里的自动工具循环
        // 读的是同一份 retry / 任务间隔 / 最大轮数 / 超时偏好（XposedChannelEngine.runLimits）。
        // 默认开启；关闭后 XposedBridgeProvider 直接返回 stop，模块不再驱动任何发送。
        val switchXposedChannel = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switchXposedChannel
        )
        switchXposedChannel.isChecked = prefs.getBoolean(
            com.mcp.xposed.XposedChannelEngine.PREF_ENABLED, true
        )
        switchXposedChannel.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(com.mcp.xposed.XposedChannelEngine.PREF_ENABLED, isChecked).apply()
        }

        // 「Agent 运行参数」常显，不再按后端隐藏。
        // 这组参数（重试 / 任务间隔 / 最大续聊轮数 / 整体超时）现在是**主会话 + 子会话、
        // 所有后端共用**的运行时代码管控（见 ChatBridge.handleDone 与 core 的 AgentRunLimits），
        // 与「当前后端是否注册了委派工具」无关；按 AgentCapability.supportsSubagent 隐藏会让
        // 非 OpenAI 后端误以为这些旋钮配了不生效。tvAgentSectionHeader / cardAgent 保持布局默认可见。

        val etAgentMaxRounds = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAgentMaxRounds)
        val etAgentTimeout = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAgentTimeout)
        // 并发上限 / 委派深度：这两个键 AgentOrchestrator.refreshSettings() 与
        // AgentDepth.fromPrefs() 一直在读，但此前**没有任何输入框**——只能手改配置文件，
        // 属于「有实现、无入口」的隐性设置。这里补上可见入口。
        val etAgentMaxConcurrent = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAgentMaxConcurrent)
        val etAgentMaxDepth = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAgentMaxDepth)
        etAgentMaxRounds.setText(
            prefs.getInt(
                com.mcp.agent.AgentOrchestrator.PREF_MAX_ROUNDS,
                com.mcp.agent.AgentOrchestrator.MAX_ROUNDS_DEFAULT
            ).toString()
        )
        etAgentTimeout.setText(prefs.getInt("agent_timeout_sec", 180).toString())
        etAgentMaxConcurrent.setText(prefs.getInt("agent_max_concurrent", 4).toString())
        etAgentMaxDepth.setText(
            prefs.getInt("agent_max_depth", com.mcp.agent.AgentDepth.DEFAULT_MAX_DEPTH).toString()
        )

        // Agent 并行开关（默认关闭 → 子 Agent 串行执行）
        val switchAgentParallel = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchAgentParallel)
        switchAgentParallel.isChecked = prefs.getBoolean("agent_parallel", false)
        switchAgentParallel.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("agent_parallel", isChecked).apply()
        }

        // 调度台心跳（Super Agent 主动性）：默认关，打开即启动轮询。
        // 不用 prefs 自己存：RouterPulse 内部有独立偏好文件，避免和这一堆设置键混在一起。
        // 后端不能派活时，「团队自动推进」与「文件变动监视」都是死的：心跳会在第一道闸就停下，
        // 监视也永远叫不醒人。与输入区「团队」菜单项同一取舍：**不显示**，而不是置灰。
        // 留着一个永远不生效的开关，用户打开后发现什么都不会发生，比看不到更糟。
        val teamCapable = runCatching {
            com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())
        }.getOrDefault(false)
        val tvTeamAutoTitle = page.findViewById<android.widget.TextView>(R.id.tvTeamAutoTitle)
        val tvTeamAutoSummary = page.findViewById<android.widget.TextView>(R.id.tvTeamAutoSummary)
        val switchRouterPulse = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchRouterPulse)
        val tvRouterPulseHint = page.findViewById<android.widget.TextView>(R.id.tvRouterPulseHint)
        val tvRouterPulseScope = page.findViewById<android.widget.TextView>(R.id.tvRouterPulseScope)
        val codeWatchBlock = page.findViewById<android.view.View>(R.id.layoutCodeWatch)
        val switchCodeWatch = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchCodeWatch)
        val btnRouterPulseNow = page.findViewById<MaterialButton>(R.id.btnRouterPulseNow)
        // 作用域提示：把「这条总闸到底管着哪几条会话」直接摆出来。
        // 这一段存在的唯一理由是**消除误判**：它是跨会话的，而用户的心智模型必然是
        // 「当前这条会话的开关」，事后看到别的会话冒出新回复只会当成 bug（「窜会话」）。
        // 读盘在 IO 线程；结果到了再贴，贴之前先看视图还在不在。
        fun refreshPulseScope() {
            if (!teamCapable) return
            val view = page.findViewById<android.view.View>(R.id.tvRouterPulseScope) ?: return
            if (!RouterPulse.isEnabled(requireContext())) {
                view.visibility = android.view.View.GONE
                return
            }
            view.visibility = android.view.View.VISIBLE
            tvRouterPulseScope.text = "读取中…"
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val text = runCatching { RouterPulse.summaryNow() }.getOrDefault("")
                withContext(Dispatchers.Main) {
                    // 读盘期间用户可能已经离开设置页 / 又关了总闸。
                    if (!isAdded) return@withContext
                    if (!RouterPulse.isEnabled(requireContext())) {
                        tvRouterPulseScope.visibility = android.view.View.GONE
                    } else {
                        tvRouterPulseScope.text = text
                    }
                }
            }
        }
        if (!teamCapable) {
            // 一起藏：开关、说明、作用域、「现在自检」。
            // 自检按钮也要藏：后端不支持时点下去永远只有一句「当前后端是单线的」，
            // 留着它只会让用户反复点、反复被告知同一件事。
            tvTeamAutoTitle.visibility = android.view.View.GONE
            tvTeamAutoSummary.visibility = android.view.View.GONE
            switchRouterPulse.visibility = android.view.View.GONE
            tvRouterPulseHint.visibility = android.view.View.GONE
            tvRouterPulseScope.visibility = android.view.View.GONE
            btnRouterPulseNow.visibility = android.view.View.GONE
            codeWatchBlock.visibility = android.view.View.GONE
        } else {
            refreshPulseScope()
        }
        switchRouterPulse.isChecked = RouterPulse.isEnabled(requireContext())
        switchRouterPulse.setOnCheckedChangeListener { _, isChecked ->
            RouterPulse.setEnabled(requireContext(), isChecked)
            refreshPulseScope()
        }
        // 「主动找活」：没待办也叫醒它去找事做（默认关，最激进的一档）。
        val switchRouterAutoSeek = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchRouterAutoSeek)
        val tvRouterAutoSeekHint = page.findViewById<android.widget.TextView>(R.id.tvRouterAutoSeekHint)
        if (!teamCapable) {
            switchRouterAutoSeek.visibility = android.view.View.GONE
            tvRouterAutoSeekHint.visibility = android.view.View.GONE
        } else {
            switchRouterAutoSeek.isChecked = RouterPulse.isAutoSeek(requireContext())
            switchRouterAutoSeek.setOnCheckedChangeListener { _, isChecked ->
                RouterPulse.setAutoSeek(requireContext(), isChecked)
            }
        }
        // 「现在自检一次」：不绕过任何闸门，只把下一次扫描提前到现在。
        // ── 文件变动监视（事件驱动）：给目录才生效，空 = 关 ──
        switchCodeWatch.isChecked = CodeWatch.isEnabled(requireContext())
        var suppressCodeWatchToggle = false
        switchCodeWatch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressCodeWatchToggle) return@setOnCheckedChangeListener
            val ctx = requireContext()
            if (isChecked) {
                val savedPath = CodeWatch.watchPath(ctx)
                if (savedPath.isBlank() || !java.io.File(savedPath).isDirectory) {
                    Toast.makeText(
                        ctx,
                        "请先在下面填写存在的监视目录并点「应用」，再打开文件变动监控",
                        Toast.LENGTH_LONG,
                    ).show()
                    suppressCodeWatchToggle = true
                    switchCodeWatch.isChecked = false
                    suppressCodeWatchToggle = false
                    return@setOnCheckedChangeListener
                }
            }
            CodeWatch.setEnabled(ctx, isChecked)
            if (isChecked) {
                val msg = if (RouterPulse.isEnabled(ctx)) "已打开文件变动监控"
                else "已打开文件变动监控；还需打开上方「团队自动推进」总闸才会生效"
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(ctx, "已关闭文件变动监控", Toast.LENGTH_SHORT).show()
            }
        }
        val etCodeWatchPath = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etCodeWatchPath)
        etCodeWatchPath.setText(CodeWatch.watchPath(requireContext()))
        // 唤醒间隔：默认 20 分钟，用户可改。点「应用」时与目录一起生效。
        val etCodeWatchInterval = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etCodeWatchInterval)
        etCodeWatchInterval.setText(CodeWatch.cooldownMinutes(requireContext()).toString())
        page.findViewById<MaterialButton>(R.id.btnCodeWatchApply).setOnClickListener {
            val path = etCodeWatchPath.text?.toString()?.trim().orEmpty()
            if (path.isNotEmpty() && !java.io.File(path).isDirectory) {
                // 目录不存在就当场说：静默接受会让用户以为「在看着」，其实一行都没扫过。
                Toast.makeText(requireContext(), "目录不存在：$path", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            // 间隔取值容错：空/非数字一律按默认值，不因为一个输入框把整个监视关掉。
            val minutes = etCodeWatchInterval.text?.toString()?.trim()?.toIntOrNull()
                ?: CodeWatch.defaultCooldownMinutes()
            CodeWatch.setCooldownMinutes(requireContext(), minutes)
            if (path.isEmpty()) {
                CodeWatch.setWatchPath(requireContext(), "")
                if (switchCodeWatch.isChecked) {
                    suppressCodeWatchToggle = true
                    switchCodeWatch.isChecked = false
                    suppressCodeWatchToggle = false
                }
            } else {
                CodeWatch.setWatchPath(requireContext(), path)
            }
            val monitorSwitchOn = CodeWatch.isEnabled(requireContext())
            val msg = when {
                path.isEmpty() -> "已关闭文件变动监控（目录已清空）"
                !monitorSwitchOn -> "已保存监视目录；打开「文件变动监控」开关后生效"
                !RouterPulse.isEnabled(requireContext()) ->
                    "已保存；打开上方「团队自动推进」总闸后开始监视"
                else -> "已开始监视：$path（最快每 " + CodeWatch.cooldownMinutes(requireContext()) + " 分钟通知一次）"
            }
            Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
        }

        page.findViewById<MaterialButton>(R.id.btnRouterPulseNow).setOnClickListener {
            if (!RouterPulse.isEnabled(requireContext())) {
                Toast.makeText(requireContext(), "先打开上面的开关", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // 自检结果要能指路：只说「没有该叫的」，用户无从判断是配置问题还是没活。
            val (why, _) = RouterPulse.diagnoseNow()
            Toast.makeText(requireContext(), why, Toast.LENGTH_LONG).show()
            // 自检会推进冷却/计数，作用域摘要里「会有 N 条」可能随之变化，顺手刷一次。
            refreshPulseScope()
        }


        // ── 配置导入导出 ──────────────────────────────────────────────
        val tvBackupStatus = page.findViewById<TextView>(R.id.tvBackupStatus)
        page.findViewById<MaterialButton>(R.id.btnConfigExport).setOnClickListener {
            tvBackupStatus.text = "导出中…"
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val result = runCatching { ConfigBackup.exportToDownloads(requireContext()) }
                withContext(Dispatchers.Main) {
                    result.onSuccess { f ->
                        tvBackupStatus.text = "已导出：${f.absolutePath}"
                        Toast.makeText(requireContext(), "配置已导出到 Download", Toast.LENGTH_LONG).show()
                    }.onFailure { e ->
                        tvBackupStatus.text = "导出失败：${e.message?.take(120)}"
                        Toast.makeText(requireContext(), "导出失败：${e.message?.take(80)}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        page.findViewById<MaterialButton>(R.id.btnConfigImport).setOnClickListener {
            // MIME 放开：部分文件管理器给 .json 的 type 是 application/octet-stream。
            configImportPicker.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        // ── Debian 执行环境（解压 / 安装 / 状态；PRoot 与原生 chroot 共用同一 rootfs）────────────────────────
        val tvProotStatus = page.findViewById<TextView>(R.id.tvProotStatus)
        val progressProot = page.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.progressProot)
        val btnProotInstall = page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnProotInstall)

        fun refreshProotStatus() {
            val ready = ProotEnvironment.isReady(requireContext())
            tvProotStatus.text = if (ready) "状态：Debian 执行环境已就绪" else "状态：Debian 执行环境未安装"
            btnProotInstall.isEnabled = !ready
            if (ready) progressProot.visibility = View.GONE
        }

        // 页面重建恢复：存在仍在时效内的【同类】安装任务（页面销毁/重建后回来）时恢复进度并保持按钮禁用，
        // 防止用户误以为未在安装而重复触发；否则按常规刷新状态。
        // 注意：InstallTaskStore 是单槽存储，两种安装共用一个状态位，必须按 type 过滤，
        // 否则装 A 时会把 B 的按钮也禁用。
        InstallTaskStore.getLiveTaskState(requireContext())
            ?.takeIf { it.type == InstallTaskStore.TaskType.PROOT_INSTALL }
            ?.let { st ->
                progressProot.visibility = View.VISIBLE
                progressProot.progress = st.progress
                tvProotStatus.text = "状态：${st.step}"
                btnProotInstall.isEnabled = false
            } ?: run { refreshProotStatus() }

        // 原生 chroot（root 模式）：物理机已 root 时用系统 su 以真 uid=0 启动原生 chroot，
        // guest 直接跑在 Android 内核上（零 proot 损耗）；否则维持普通 App 沙箱、run_bash 退回 PRoot。
        val switchProotRoot = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchProotRoot)
        switchProotRoot.isChecked = HostSu.isRootModeEnabled(requireContext())
        // 不再因 findSu() 为 null 就禁用开关：KernelSU / APatch 是内核级方案，
        // su 通过挂载或 PATH 注入，普通 App 的 File.exists() 常常看不到。
        // 开关保持可点，点开时用 verifySu() 真正执行一次 su -c id 判定。
        // 若已确认过 root，把文案更新为已就绪。
        if (HostSu.hasVerifiedRoot()) {
            switchProotRoot.text = "root 模式（已检测到可用 su，将使用原生 chroot）"
        }
        switchProotRoot.setOnCheckedChangeListener { _, checked ->
            if (checked && !HostSu.verifySu()) {
                switchProotRoot.isChecked = false
                Toast.makeText(requireContext(), "su 不可用或未授权（uid 非 0）", Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }
            HostSu.setRootModeEnabled(requireContext(), checked)
            // 切换后端：root 模式 + 可用 su → 原生 chroot（零损耗）；否则退回 PRoot。
            CapabilityRegistry.selectBackend(requireContext())
            Toast.makeText(
                requireContext(),
                if (checked) "root 模式已开启：run_bash 将以原生 chroot 真 root 运行（零 proot 损耗）"
                else "root 模式已关闭：run_bash 退回 PRoot 沙箱",
                Toast.LENGTH_SHORT
            ).show()
        }

        // 「允许所有 root 命令」：关掉 run_root 逐次弹窗确认（默认关）。
        // 独立于上面的 switchProotRoot：那个决定 run_bash 跑在 PRoot 还是原生 chroot，
        // 这个只决定 run_root 是否还要问用户——两件事语义无关，不该共用一个开关。
        val switchRootAllowAll = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchRootAllowAll)
        switchRootAllowAll.isChecked = RootCommandAuth.isAllowAllEnabled(requireContext())
        switchRootAllowAll.setOnCheckedChangeListener { _, checked ->
            RootCommandAuth.setAllowAllEnabled(requireContext(), checked)
            Toast.makeText(
                requireContext(),
                if (checked) "已允许所有 root 命令：run_root 将直接执行，不再逐次确认"
                else "已恢复逐次确认：每次 run_root 都会弹窗要求你填写执行注解",
                Toast.LENGTH_SHORT,
            ).show()
        }

        btnProotInstall.setOnClickListener {
            btnProotInstall.isEnabled = false
            progressProot.visibility = View.VISIBLE
            progressProot.progress = 0
            tvProotStatus.text = "状态：正在安装 PRoot Debian…"
            // applicationContext 不随 Fragment 销毁失效，协程内持久化调用统一用它
            val appCtx = requireContext().applicationContext
            InstallTaskStore.startTask(appCtx, InstallTaskStore.TaskType.PROOT_INSTALL)
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                val ok = ProotEnvironment.ensureInitialized(requireContext()) { msg ->
                    activity.runOnUiThread {
                        val pct = Regex("(\\d+)%").find(msg)?.groupValues?.get(1)?.toIntOrNull()
                        if (pct != null) {
                            progressProot.progress = pct
                            InstallTaskStore.updateProgress(appCtx, pct, msg.take(80))
                        }
                        tvProotStatus.text = msg
                    }
                }
                progressProot.visibility = View.GONE
                if (ok) {
                    LogStore.i("PROOT", "设置页手动安装 PRoot Debian 环境成功")
                    Toast.makeText(appCtx, "PRoot Debian 环境就绪", Toast.LENGTH_SHORT).show()
                } else {
                    LogStore.w("PROOT", "设置页手动安装 PRoot Debian 环境失败（详见日志页 PROOT 标签）")
                    Toast.makeText(appCtx, "PRoot 安装失败，详见日志", Toast.LENGTH_LONG).show()
                }
                if (ok) InstallTaskStore.finishTask(appCtx)
                else InstallTaskStore.failTask(appCtx, "详见日志页 PROOT 标签")
                refreshProotStatus()
            }
        }

        // 保存单个设置值到 SharedPreferences
        fun saveSettings() {
            // 数值设置的统一落盘：空/非法输入不再用默认值覆盖已存值，
            // 否则「清空重输」的中间态会把用户设好的值（如最大续聊轮数 20）冲回默认 8。
            val ed = prefs.edit()
            etRetryMax.text?.toString()?.trim()?.toIntOrNull()
                ?.let { ed.putInt("retry_max", it.coerceIn(1, 20)) }
            etRetryInterval.text?.toString()?.trim()?.toFloatOrNull()
                ?.let { ed.putFloat("retry_interval_sec", it.coerceIn(0.5f, 30f)) }
            // 0 是合法值（沿用客户端默认 300 秒），所以不能用「空就跳过」以外的夹取把它顶掉。
            // 走 AuthPrefs 写入：它同时是导出/导入的口径，直接写 prefs 会让两条路分叉。
            etLlmReadTimeout.text?.toString()?.trim()?.toIntOrNull()
                ?.let { auth.saveLlmReadTimeoutSec(it) }
            etTaskInterval.text?.toString()?.trim()?.toFloatOrNull()
                ?.let { ed.putFloat("task_interval_sec", it.coerceIn(0f, 30f)) }
            // 不夹取：用户填多少就存多少（此前 coerceIn(1,50) 会把 200 悄悄写成 50）。
            // 空/非法输入不落盘（保持原值），见本函数开头的说明。
            etAgentMaxRounds.text?.toString()?.trim()?.toIntOrNull()
                ?.let { ed.putInt(com.mcp.agent.AgentOrchestrator.PREF_MAX_ROUNDS, it) }
            etAgentTimeout.text?.toString()?.trim()?.toIntOrNull()
                ?.let { ed.putInt("agent_timeout_sec", it.coerceIn(10, 3600)) }
            etAgentMaxConcurrent.text?.toString()?.trim()?.toIntOrNull()
                ?.let { ed.putInt("agent_max_concurrent", it.coerceIn(0, 16)) }
            etAgentMaxDepth.text?.toString()?.trim()?.toIntOrNull()
                ?.let { ed.putInt("agent_max_depth", it.coerceIn(0, com.mcp.agent.AgentDepth.SETTINGS_MAX_DEPTH)) }
            ed.apply()
            // 写完必须让编排器重读：AgentOrchestrator 是长生命周期对象，
            // 只在 init / delegate 前 refreshSettings，这里不通知的话
            // 「值已落盘但 maxRounds 仍是旧值」，表现为「改了不生效」。
            ChatBridge.reloadAgentSettingsEverywhere()
        }

        // 文本一变就落盘。旧实现只挂「失焦」回调，而点页面空白处、按返回键、
        // 进程被回收都不会触发失焦 → 值从没写进 SharedPreferences，
        // 重开设置页又变回默认值（表现为「最大续聊轮数存不住」）。
        val onNumericChanged = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                saveSettings()
            }
        }
        etRetryMax.addTextChangedListener(onNumericChanged)
        etRetryInterval.addTextChangedListener(onNumericChanged)
        etTaskInterval.addTextChangedListener(onNumericChanged)
        etAgentMaxRounds.addTextChangedListener(onNumericChanged)
        etAgentTimeout.addTextChangedListener(onNumericChanged)
        etAgentMaxConcurrent.addTextChangedListener(onNumericChanged)
        etAgentMaxDepth.addTextChangedListener(onNumericChanged)

        // 输入框失焦时保存（兜底，兼容旧行为）
        val onFocusLost = View.OnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveSettings() }
        etRetryMax.onFocusChangeListener = onFocusLost
        etRetryInterval.onFocusChangeListener = onFocusLost
        etTaskInterval.onFocusChangeListener = onFocusLost
        etAgentMaxRounds.onFocusChangeListener = onFocusLost
        etAgentTimeout.onFocusChangeListener = onFocusLost
        etAgentMaxConcurrent.onFocusChangeListener = onFocusLost
        etAgentMaxDepth.onFocusChangeListener = onFocusLost

        // 离开设置页时的兜底落盘入口（onPause 调用）
        flushNumericSettings = { saveSettings() }

        // ── 微信连接（原生直连 + Debian PRoot 官方插件）───────────────────
        val tvWeixinStatus = page.findViewById<TextView>(R.id.tvWeixinStatus)
        val btnWeixinQr = page.findViewById<MaterialButton>(R.id.btnWeixinQr)
        val ivWeixinQr = page.findViewById<ImageView>(R.id.ivWeixinQr)
        val tvWeixinQrHint = page.findViewById<TextView>(R.id.tvWeixinQrHint)
        val btnWeixinInstallProot = page.findViewById<MaterialButton>(R.id.btnWeixinInstallProot)
        val btnWeixinPluginLogin = page.findViewById<MaterialButton>(R.id.btnWeixinPluginLogin)
        val btnWeixinGatewayStart = page.findViewById<MaterialButton>(R.id.btnWeixinGatewayStart)
        val btnWeixinGatewayRestart = page.findViewById<MaterialButton>(R.id.btnWeixinGatewayRestart)
        val swWeixinDmScope = page.findViewById<MaterialSwitch>(R.id.swWeixinDmScope)
        val tvWeixinLoopStatus = page.findViewById<TextView>(R.id.tvWeixinLoopStatus)
        val btnWeixinLoopStart = page.findViewById<MaterialButton>(R.id.btnWeixinLoopStart)
        val btnWeixinLoopStop = page.findViewById<MaterialButton>(R.id.btnWeixinLoopStop)
        val btnWeixinClearAccounts = page.findViewById<MaterialButton>(R.id.btnWeixinClearAccounts)
        // ToggleGroup 仅作视觉容器（3 个操作按钮连成一体共享边框）：
        // 点击后立即清除选中态，避免按钮高亮成"被选中"，保持"操作按钮"语义。
        page.findViewById<MaterialButtonToggleGroup>(R.id.wxLoopGroup)
            .addOnButtonCheckedListener { group, checkedId, _ ->
                if (checkedId != 0) group.clearChecked()
            }
        page.findViewById<MaterialButtonToggleGroup>(R.id.webServerGroup)
            .addOnButtonCheckedListener { group, checkedId, _ ->
                if (checkedId != 0) group.clearChecked()
            }

        // ── Web 访问：启停原生 NanoHTTPD 服务（WebApiServer），提供 chat_desktop.html + REST API + SSE ──
        // 与 ChatBridge 同进程、同后端：浏览器打开 http://<本机IP>:<端口>/web/ 即可操作会话列表与聊天。
        val btnStartWebServer = page.findViewById<MaterialButton>(R.id.btnStartWebServer)
        val btnStopWebServer = page.findViewById<MaterialButton>(R.id.btnStopWebServer)
        val tvServerStatus = page.findViewById<TextView>(R.id.tvServerStatus)
        val etServerPort = page.findViewById<TextInputEditText>(R.id.etServerPort)
        val swServerHttps = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swServerHttps)
        val tvHttpsHint = page.findViewById<TextView>(R.id.tvHttpsHint)
        val btnRegenCert = page.findViewById<MaterialButton>(R.id.btnRegenCert)
        val webCtx = requireContext().applicationContext

        // 首次显示：读上次保存的端口，缺省 8693。
        etServerPort.setText(prefs.getInt("web_server_port", 8693).toString())

        // ── HTTPS 开关：持久化，重启服务生效 ──
        swServerHttps.isChecked = prefs.getBoolean("web_server_https", false)
        fun refreshCertHint() {
            val desc = HttpsCertManager.describe(webCtx)
            tvHttpsHint.text = if (desc == null)
                getString(R.string.settings_server_https_desc)
            else "$desc\n首次使用需在浏览器/客户端信任该自签名证书。"
        }
        refreshCertHint()
        swServerHttps.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("web_server_https", checked).apply()
            Toast.makeText(requireContext(),
                if (checked) "已开启 HTTPS，需重启服务生效" else "已关闭 HTTPS，需重启服务生效",
                Toast.LENGTH_SHORT).show()
        }
        btnRegenCert.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = runCatching { HttpsCertManager.regenerate(webCtx); true }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    refreshCertHint()
                    Toast.makeText(requireContext(),
                        if (ok) "证书已重新生成，重启服务后生效" else "证书生成失败，请查看日志",
                        Toast.LENGTH_SHORT).show()
                }
            }
        }

        /** 从 etServerPort 读当前端口，无效时兜底 8693；同时把值回写到 prefs。 */
        fun currentPort(): Int {
            val port = etServerPort.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, 65535) ?: 8693
            if (prefs.getInt("web_server_port", 8693) != port) {
                prefs.edit().putInt("web_server_port", port).apply()
                etServerPort.setText(port.toString())
            }
            return port
        }

        /** 取本机局域网 IPv4 用于拼接访问地址；失败回退 loopback。 */
        fun localIp(): String = try {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                ?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address }
                ?.hostAddress ?: "127.0.0.1"
        } catch (_: Exception) { "127.0.0.1" }

        fun updateServerUi(running: Boolean, message: String?) {
            val port = currentPort()
            btnStartWebServer.visibility = if (running) View.GONE else View.VISIBLE
            btnStopWebServer.visibility = if (running) View.VISIBLE else View.GONE
            tvServerStatus.visibility = View.VISIBLE
            tvServerStatus.text = buildString {
                append(if (running) "运行中" else "未运行")
                append("（端口 $port）")
                if (!message.isNullOrBlank()) append("\n").append(message)
            }
        }

        btnStartWebServer.setOnClickListener {
            val port = currentPort()
            LogStore.i("WEB", "点击启动 Web 服务器 port=$port")
            btnStartWebServer.isEnabled = false
            tvServerStatus.visibility = View.VISIBLE
            tvServerStatus.text = "正在启动（端口 $port）…"
            val appCtx = webCtx
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val actualPort = WebApiServer.start(appCtx, auth, port, swServerHttps.isChecked)
                    // 服务常驻需要保活：退到后台后仍能被外部访问（服务停掉后自动退出前台）。
                    runCatching { KeepAliveService.refresh(appCtx) }
                    withContext(Dispatchers.Main) {
                        LogStore.i("WEB", "Web 服务器启动成功 port=$actualPort")
                        val scheme = if (swServerHttps.isChecked) "https" else "http"
                        updateServerUi(
                            true,
                            "地址: $scheme://${localIp()}:$actualPort${WebApiServer.ROUTE_PREFIX}/" +
                                // 外部入口一并写在这里：这是「从别处给团队会话派活」的唯一入口，
                                // 藏在源码注释里等于没有。Bearer 取的与 MCP 同一个 token。
                                "\n团队会话入口: POST …:/api/router/say  {\"text\":\"…\"}"
                        )
                        Toast.makeText(requireContext(), "Web 服务器已启动（端口 $actualPort）", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: java.io.IOException) {
                    withContext(Dispatchers.Main) {
                        LogStore.e("WEB", "Web 服务器启动失败：${e.message}")
                        updateServerUi(false, "启动失败：${e.message}")
                        Toast.makeText(requireContext(), "Web 服务器启动失败，看日志页", Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    withContext(Dispatchers.Main) { btnStartWebServer.isEnabled = true }
                }
            }
        }

        btnStopWebServer.setOnClickListener {
            LogStore.i("WEB", "点击停止 Web 服务器")
            lifecycleScope.launch(Dispatchers.IO) {
                WebApiServer.stop()
                runCatching { KeepAliveService.refresh(requireContext().applicationContext) }
                withContext(Dispatchers.Main) {
                    LogStore.i("WEB", "Web 服务器已停止")
                    updateServerUi(false, null)
                    Toast.makeText(requireContext(), "Web 服务器已停止", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // ── API 转发（外部 /v1 调用）独立开关：默认关闭，持久化 ──
        // 与 MCP 总开关解耦：关闭时 /v1/* 返回 404，不影响 /web 桌面页与 /mcp。
        val swApiForward = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swApiForward)
        swApiForward.isChecked = ApiForwardPrefs.isEnabled(webCtx)
        swApiForward.setOnCheckedChangeListener { _, checked ->
            ApiForwardPrefs.setEnabled(webCtx, checked)
            LogStore.i("WEB", "API 转发开关 = $checked")
        }

        // ── 对外暴露的模型名：直接读端点层，跟 /v1/models 返回的 id 同源 ──
        // 外部客户端不知道填什么 model，页面必须写出来，不能让用户去猜或试错。
        val tvApiForwardModel = page.findViewById<android.widget.TextView>(R.id.tvApiForwardModel)
        tvApiForwardModel.text = OpenAICompatEndpoint.modelName(auth)

        // ── 默认归属会话：点行弹列表选择，持久化到 ApiForwardPrefs ──
        val rowApiForwardSession = page.findViewById<android.widget.LinearLayout>(R.id.rowApiForwardSession)
        val tvApiForwardSession = page.findViewById<android.widget.TextView>(R.id.tvApiForwardSession)

        /** 刷新归属会话显示：空 = 未指定；否则显示「标题（短id）」。 */
        fun refreshApiForwardSession() {
            val sid = ApiForwardPrefs.sessionId(webCtx)
            if (sid.isBlank()) {
                tvApiForwardSession.text = getString(R.string.settings_api_forward_session_none)
                return
            }
            val tag = LocalStore.backendTag(auth.getBackend())
            val title = runCatching {
                LocalStore.loadSessions(webCtx, tag).firstOrNull { it.id == sid }?.title
            }.getOrNull()
            val label = if (!title.isNullOrBlank()) title else sid
            val shortId = if (sid.length > 8) sid.take(8) + "…" else sid
            tvApiForwardSession.text = "$label（$shortId）"
        }
        refreshApiForwardSession()

        rowApiForwardSession.setOnClickListener {
            val tag = LocalStore.backendTag(auth.getBackend())
            val sessions = runCatching { LocalStore.loadSessions(webCtx, tag) }.getOrDefault(emptyList())
            // 首项「未指定」+ 次项「＋ 新建会话」+ 既有会话列表
            val labels = ArrayList<String>()
            labels.add(getString(R.string.settings_api_forward_session_none))
            labels.add("＋ 新建会话")
            for (s in sessions) {
                val t = if (s.title.isNotBlank()) s.title else "(未命名)"
                val shortId = if (s.id.length > 8) s.id.take(8) + "…" else s.id
                labels.add("$t（$shortId）")
            }
            MaterialDialogs.choose(
                context = requireContext(),
                title = "选择默认归属会话",
                items = labels,
                onSelect = { idx ->
                    when (idx) {
                        0 -> {
                            ApiForwardPrefs.setSessionId(webCtx, "")
                            refreshApiForwardSession()
                        }
                        1 -> createApiForwardSession(refresh = { refreshApiForwardSession() })
                        else -> {
                            ApiForwardPrefs.setSessionId(webCtx, sessions[idx - 2].id)
                            refreshApiForwardSession()
                        }
                    }
                }
            )
        }

        // 页面进入时恢复状态：WebApiServer 为进程内单例，进程存续期间保持监听。
        if (WebApiServer.isRunning()) {
            updateServerUi(true, "地址: http://${localIp()}:${WebApiServer.currentPort()}${WebApiServer.ROUTE_PREFIX}/")
        }

        // 保活状态展示 + 手动停止：用户能看到「现在为什么在后台跑」，也能一键停掉。
        // 聊天页常驻开关：决定「只要聊天页开着就保活」。缺省开 —— 关掉的那个人
        // 愿意用重载换内存，但绝大多数人要的是「切后台回来还在」。
        val swKeepChatAlive = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swKeepChatAlive)
        swKeepChatAlive.isChecked = KeepAliveService.chatAliveEnabled(webCtx)
        swKeepChatAlive.setOnCheckedChangeListener { _, checked ->
            webCtx.getSharedPreferences(MainActivity.PREF_TAB_MODE, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(KeepAliveService.PREF_KEEP_CHAT_ALIVE, checked).apply()
            // 立即重算一次：关掉要能让服务当场退出，不然用户以为开关没生效。
            runCatching { KeepAliveService.refresh(webCtx) }
            LogStore.i("KEEPALIVE", "聊天页常驻开关 = " + checked)
        }

        val tvKeepAlive = page.findViewById<TextView>(R.id.tvKeepAliveStatus)
        val btnStopKeepAlive = page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStopKeepAlive)
        fun refreshKeepAliveUi() {
            val running = KeepAliveService.isRunning
            tvKeepAlive.text = if (running) {
                "运行中：" + KeepAliveService.lastReason.ifBlank { "后台任务" }
            } else "未运行（有会话生成 / 后台任务 / Web 服务时自动开启）"
            btnStopKeepAlive.visibility = if (running) View.VISIBLE else View.GONE
        }
        refreshKeepAliveUi()
        btnStopKeepAlive.setOnClickListener {
            KeepAliveService.stop(webCtx)
            tvKeepAlive.postDelayed({ refreshKeepAliveUi() }, 300)
        }

        // 微信进度的「当前对话上下文」：工具调用进度回调要用它把标题发回同一个聊天窗口。
        // 由 onIncomingText 每次入站消息时刷新（局部 var，lambda 捕获后可按引用读写）。
        var lastWxAccountId = ""
        var lastWxFromUserId = ""
        var lastWxContextToken: String? = null
        val wxLoop = OpenClawWeChat.WeixinMessageLoop.singleton(requireContext())

        fun refreshWxStatus() {
            val wxBackendLabel = when (auth.getBackend()) {
                BackendType.OPENAI -> "OpenAI Chat Completions"
                BackendType.LITERT -> "LiteRT 本地模型"
                BackendType.MNN -> "MNN 本地模型"
                BackendType.DEEPSEEK_REVERSE -> "DeepSeek 原生会话"
                BackendType.WEB_AUTOMATION -> "Web 自动化（网页版对话框）"
            }
            val native = OpenClawWeChat.listAccounts(requireContext())
            val nativeLine = "原生直连：${native.size} 个账号已登录" +
                (native.firstOrNull()?.let { "，默认=${it.accountId}" } ?: "")
            tvWeixinStatus.text = "$nativeLine\nDebian PRoot 官方插件：可通过下方按钮安装 / 查看状态"
            tvWeixinStatus.append("\n原生 iLink LLM：$wxBackendLabel")
            val running = wxLoop.runningCount()
            val savedRunning = prefs.getBoolean("wx_loop_running", true)
            tvWeixinLoopStatus.text = when {
                native.isEmpty() -> "轮询状态：未启动（没有登录的微信账号）"
                running > 0 -> "轮询状态：已启动 $running / ${native.size} 个账号（重启 App 后会自动恢复）"
                savedRunning -> "轮询状态：未启动（账号已登录，等待 App 重启或点启动按钮）"
                else -> "轮询状态：已停止（重启 App 后不会自动启动）"
            }
        }
        refreshWxStatus()

        btnWeixinLoopStart.setOnClickListener {
            prefs.edit().putBoolean("wx_loop_running", true).apply()
            wxLoop.startAll()
            refreshWxStatus()
            Toast.makeText(requireContext(), "已启动微信轮询，开始接收消息", Toast.LENGTH_SHORT).show()
        }
        btnWeixinLoopStop.setOnClickListener {
            prefs.edit().putBoolean("wx_loop_running", false).apply()
            wxLoop.stopAll()
            refreshWxStatus()
            Toast.makeText(requireContext(), "已停止微信轮询", Toast.LENGTH_SHORT).show()
        }

        // 清空所有已登录账号：先停轮询，再删账号文件，最后刷新 UI。
        btnWeixinClearAccounts.setOnClickListener {
            MaterialDialogs.confirmDestructive(
                context = requireContext(),
                title = "清空已登录账号",
                message = "将删除全部已登录的微信账号记录，且无法恢复。确认继续？",
                confirmText = "清空",
            ) {
                prefs.edit().putBoolean("wx_loop_running", false).apply()
                wxLoop.stopAll()
                OpenClawWeChat.clearAccounts(requireContext())
                refreshWxStatus()
                Toast.makeText(requireContext(), "已清空全部已登录账号", Toast.LENGTH_SHORT).show()
            }
        }

        // App 打开设置页时按上次状态恢复：默认 true（首次安装自动启动），
        // 用户点过「停止轮询」后 wx_loop_running=false，下次重启不再自动启动。
        if (prefs.getBoolean("wx_loop_running", true)) {
            wxLoop.startAll()
        }
        refreshWxStatus()

        // ── 微信入站消息 → Agent → 回推 ──────────────────────────────
        // 方案：消息循环只负责收发，会话与工具续聊统一交给 WeixinLlmResponder，
        // 由它按后端分支处理（DeepSeek 服务端 session / OpenAI function calling）。
        // 微信回复器复用主 Toolbox 的「通用能力」工具，但剔除 weixin_* 渠道运维工具：
        // 收发消息已由 message loop 用代码完成（自己 sendText），LLM 再持有 send_text/get_updates
        // 既冗余又危险（方向易搞反）；登录/扫码/故障排查等运维走设置页 UI 或委派给 CHANNEL 子 Agent。
        val wxAuth = com.mcp.deepseek.AuthPrefs(requireContext())
        val fullToolbox = ToolRuntimeHolder.get(requireContext(), wxAuth).toolbox
        val wxToolbox = Toolbox().apply {
            fullToolbox.all().forEach { if (!it.name.startsWith("weixin_")) register(it) }
        }
        // 原生 iLink 微信的两个 LLM 后端分别走自己的协议：DeepSeek 保留服务端会话，OpenAI 使用 function calling。
        // 工具调用进度：微信是纯文本渠道，用户看不到 App 里的「调用工具: xxx」卡片。
        // 这里把标题直接发到聊天窗口（一行一条），否则跑几十秒的工具链在微信里只有「正在输入…」。
        // 发送失败只记日志，绝不影响工具调用本身。
        // 2026-12 用户要求：**不推工具进度**（微信每条用户消息只有约 10 条 sendmessage 额度，
        // 工具调用多时会把额度用光 → 最终回复被拒 ret=-2 prepare failed）。空实现即不推。
        val wxResponder = WeixinLlmResponder(requireContext(), wxAuth, wxToolbox) { _ -> }
        // App 会话里正在生成的工具调用也要推到微信：注册在 App.onCreate（进程级），
        // 入站上下文由 OpenClawWeChat.handleMessage 每条消息刷新 —— 不依赖设置页存活。
        wxLoop.onIncomingText = { account, fromUserId, ctxToken, rawText, _ ->
            lastWxAccountId = account.accountId
            lastWxFromUserId = fromUserId
            lastWxContextToken = ctxToken
            wxResponder.reply(account.accountId, fromUserId, rawText)
        }

        // 会话隔离开关：原生路径只是个开关（供工具读取）；PRoot 路径写 openclaw config
        swWeixinDmScope.isChecked = prefs.getBoolean("wx_dm_scope", true)
        swWeixinDmScope.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("wx_dm_scope", v).apply()
            if (ProotEnvironment.isReady(requireContext())) {
                viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        val cmd = "openclaw config set session.dmScope " +
                            if (v) "per-account-channel-peer" else "default"
                        executeBash(requireContext(), cmd)
                    }
                }
            }
        }

        // 扫码登录（原生）
        btnWeixinQr.setOnClickListener {
            btnWeixinQr.isEnabled = false
            ivWeixinQr.visibility = View.GONE
            tvWeixinQrHint.visibility = View.VISIBLE
            tvWeixinQrHint.text = "正在获取二维码…"
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val (qrcodeUrl, qrcode) = OpenClawWeChat.loginQrStart(requireContext())
                    // 用 ZXing 把 URL 渲染成二维码 bitmap
                    val size = 600
                    val bitMatrix = QRCodeWriter().encode(qrcodeUrl, BarcodeFormat.QR_CODE, size, size)
                    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
                    for (x in 0 until size) {
                        for (y in 0 until size) {
                            bmp.setPixel(x, y, if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE)
                        }
                    }
                    activity.runOnUiThread {
                        ivWeixinQr.setImageBitmap(bmp)
                        ivWeixinQr.visibility = View.VISIBLE
                        tvWeixinQrHint.setTextIsSelectable(true)
                        tvWeixinQrHint.text = "请用微信扫码，并在手机上确认授权（二维码 2 分钟内有效）\n链接：$qrcodeUrl"
                    }
                    val acc = OpenClawWeChat.loginQrAwait(requireContext(), qrcode, 180)
                    activity.runOnUiThread {
                        ivWeixinQr.visibility = View.GONE
                        if (acc != null) {
                            tvWeixinQrHint.text = "登录成功：${acc.accountId}。下次启动 App 会自动保存账号。"
                            wxLoop.start(acc)   // 登录成功立刻启动轮询，无需重启 App
                            Toast.makeText(requireContext(), "微信连接成功，已启动消息轮询", Toast.LENGTH_SHORT).show()
                        } else {
                            tvWeixinQrHint.text = "二维码已过期或超时，请重新点击「扫码登录」。"
                        }
                        btnWeixinQr.isEnabled = true
                        refreshWxStatus()
                    }
                }.onFailure {
                    activity.runOnUiThread {
                        tvWeixinQrHint.text = "获取二维码失败：${it.message?.take(80)}"
                        btnWeixinQr.isEnabled = true
                    }
                }
            }
        }

        // 安装 Debian PRoot 官方插件
        btnWeixinInstallProot.setOnClickListener {
            btnWeixinInstallProot.isEnabled = false
            btnWeixinInstallProot.text = "安装中…"
            tvWeixinStatus.text = "安装中，详细日志见日志页 (WX_INSTALL 标签)"
            // applicationContext 不随 Fragment 销毁失效，IO 协程内持久化调用统一用它
            val appCtx = requireContext().applicationContext
            InstallTaskStore.startTask(appCtx, InstallTaskStore.TaskType.WX_PLUGIN_INSTALL)

            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val script = OpenClawWeChat.prootInstallScript()

                // 逐行回调：实时写日志页 + 更新进度/步骤
                val onLine: (String) -> Unit = { line ->
                    LogStore.i("WX_INSTALL", line)
                    val pct = Regex("""(\d+)%""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                    if (pct != null && pct in 0..100) {
                        InstallTaskStore.updateProgress(appCtx, pct, line.take(80))
                        activity.runOnUiThread {
                            btnWeixinInstallProot.text = "安装中 $pct%"
                            tvWeixinStatus.text = "安装中 $pct%"
                        }
                    } else if (line.contains("apt-get") || line.contains("npm") || line.contains("openclaw")) {
                        val short = line.take(50)
                        activity.runOnUiThread {
                            btnWeixinInstallProot.text = short
                            tvWeixinStatus.text = short
                        }
                    }
                }

                val result = runCatching {
                    // 安装链路含 apt update / nodejs 22 / build-essential / npm install -g openclaw，
                    // 其中 npm 下载 + node-gyp 编译原生模块常远超默认 300 秒，此处放宽到 30 分钟。
                    executeBash(requireContext(), script, onLine, timeoutSeconds = 1800L)
                }.getOrElse { "安装异常：${it.message}" }

                val finalResult = result
                LogStore.i("WX", "openclaw-weixin PRoot 安装结果尾段: ${finalResult.takeLast(400)}")
                activity.runOnUiThread {
                    btnWeixinInstallProot.isEnabled = true
                    if (finalResult.contains("\"error\"") || finalResult.contains("异常") || finalResult.contains("失败")) {
                        btnWeixinInstallProot.text = "安装失败，点此重试"
                        tvWeixinStatus.text = "安装失败，查看日志页详情"
                        InstallTaskStore.failTask(appCtx, finalResult.take(60))
                    } else if (finalResult.contains("安装完成") || finalResult.contains("openclaw plugins list")) {
                        btnWeixinInstallProot.text = "安装完成"
                        tvWeixinStatus.text = "安装完成，点击「② 启动 Gateway」"
                        InstallTaskStore.finishTask(appCtx)
                    } else {
                        btnWeixinInstallProot.text = "安装完成（查看状态）"
                        tvWeixinStatus.text = "安装完成，查看日志页详情"
                        InstallTaskStore.finishTask(appCtx)
                    }
                    refreshWxStatus()
                }
            }
        }

        // 页面重建恢复：【同类】插件安装任务进行中时保持按钮禁用并显示进度，防止重复触发安装
        // （单槽存储，按 type 过滤，避免误把 PRoot 安装当成插件安装在恢复）
        InstallTaskStore.getLiveTaskState(requireContext())
            ?.takeIf { it.type == InstallTaskStore.TaskType.WX_PLUGIN_INSTALL }
            ?.let { st ->
                btnWeixinInstallProot.isEnabled = false
                btnWeixinInstallProot.text = "安装中 ${st.progress}%"
                tvWeixinStatus.text = "${st.step}（任务跨页面恢复）"
            }

        // 扫码登录（Debian PRoot 官方插件）：复用原生 iLink 二维码流程渲染真实二维码，
        // 登录成功后把凭证按官方插件格式写入 ~/.openclaw/openclaw-weixin/accounts/，
        // 再重启 Gateway 使其加载新账号。这样「已安装但未登录」也能拿到二维码和链接。
        fun launchPluginLogin() {
            btnWeixinPluginLogin.isEnabled = false
            ivWeixinQr.visibility = View.GONE
            tvWeixinQrHint.visibility = View.VISIBLE
            tvWeixinQrHint.setTextIsSelectable(true)
            tvWeixinQrHint.text = "正在获取官方插件登录二维码…"
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val (qrcodeUrl, qrcode) = OpenClawWeChat.loginQrStart(requireContext())
                    val size = 600
                    val bitMatrix = QRCodeWriter().encode(qrcodeUrl, BarcodeFormat.QR_CODE, size, size)
                    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
                    for (x in 0 until size) {
                        for (y in 0 until size) {
                            bmp.setPixel(x, y, if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE)
                        }
                    }
                    activity.runOnUiThread {
                        ivWeixinQr.setImageBitmap(bmp)
                        ivWeixinQr.visibility = View.VISIBLE
                        tvWeixinQrHint.text = "请用微信扫码，并在手机上确认授权（二维码 2 分钟内有效）\n链接：$qrcodeUrl"
                    }
                    val outcome = OpenClawWeChat.loginQrAwaitDetailed(requireContext(), qrcode, 180)
                    // 先收起二维码，再在 IO 线程做收尾。
                    activity.runOnUiThread { ivWeixinQr.visibility = View.GONE }
                    val acc = outcome.account
                    // 注意：savePluginAccount / restartGateway 内部会走 PRoot 的
                    // executeBash → Process.waitFor（阻塞）。必须在当前 IO 线程执行，
                    // 绝不能放进 runOnUiThread，否则主线程被阻塞导致 ANR。
                    val resultText = when {
                        outcome.alreadyBound -> "该微信已绑定到本机 OpenClaw，无需重复登录。"
                        acc == null || outcome.rawBotId.isNullOrBlank() ->
                            "二维码已过期或超时，请重新点击「② 扫码登录」。"
                        else -> {
                            val normalized = OpenClawWeChat.savePluginAccount(
                                requireContext(), outcome.rawBotId, acc.token, outcome.baseUrl, outcome.userId
                            )
                            if (normalized == null) {
                                "登录成功，但写入官方插件账号目录失败，请查看日志页 WX 标签。"
                            } else {
                                runCatching { OpenClawWeChat.restartGateway(requireContext()) }.fold(
                                    onSuccess = { "官方插件登录成功：$normalized，Gateway 已重启。" },
                                    onFailure = { "账号已保存为 $normalized，但 Gateway 重启失败：${it.message?.take(60)}" }
                                )
                            }
                        }
                    }
                    activity.runOnUiThread {
                        tvWeixinQrHint.text = resultText
                        btnWeixinPluginLogin.isEnabled = true
                        refreshWxStatus()
                    }
                }.onFailure {
                    activity.runOnUiThread {
                        tvWeixinQrHint.text = "获取二维码失败：${it.message?.take(80)}"
                        btnWeixinPluginLogin.isEnabled = true
                    }
                }
            }
        }

        btnWeixinPluginLogin.setOnClickListener {
            if (!ProotEnvironment.isReady(requireContext())) {
                Toast.makeText(requireContext(), "请先点「① 安装 PRoot Debian 官方插件」", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            launchPluginLogin()
        }

        // 启动 Gateway（常驻后台进程）。
        // 关键：插件「已安装但未登录」时，直接点启动不会打印二维码/链接。
        // 这里先探测登录状态：未安装→提示先安装；已装未登录→自动弹出扫码登录二维码；
        // 已登录→正常启动 Gateway。
        btnWeixinGatewayStart.setOnClickListener {
            if (!ProotEnvironment.isReady(requireContext())) {
                Toast.makeText(requireContext(), "请先点「① 安装 PRoot Debian 官方插件」", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val state = OpenClawWeChat.pluginLoginState(requireContext())
                when (state) {
                    "not_installed" -> activity.runOnUiThread {
                        Toast.makeText(requireContext(), "官方插件尚未安装，请先点「① 安装 PRoot Debian 官方插件」", Toast.LENGTH_LONG).show()
                    }
                    "not_logged_in" -> activity.runOnUiThread {
                        Toast.makeText(requireContext(), "已安装但未登录，正在生成登录二维码…", Toast.LENGTH_LONG).show()
                        launchPluginLogin()
                    }
                    else -> {
                        val r = runCatching { OpenClawWeChat.startGateway(requireContext()) }
                        activity.runOnUiThread {
                            r.onSuccess { id ->
                                Toast.makeText(
                                    requireContext(),
                                    "Gateway 已后台启动（task=$id）。日志：~/.openclaw/gateway.log",
                                    Toast.LENGTH_LONG
                                ).show()
                            }.onFailure {
                                Toast.makeText(requireContext(), "Gateway 启动失败：${it.message?.take(80)}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        }

        // 重启 Gateway（配置变更时用）
        btnWeixinGatewayRestart.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val r = runCatching { OpenClawWeChat.restartGateway(requireContext()) }
                activity.runOnUiThread {
                    r.onSuccess { id ->
                        Toast.makeText(requireContext(), "Gateway 已重启（task=$id）", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(requireContext(), "Gateway 重启失败：${it.message?.take(80)}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }


        // 语音配置（仅保留 TTS 朗读；语音转文字已移除）
        val swAudioTts = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swAudioTts)
        val swAudioUseSystemTts = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swAudioUseSystemTts)
        val swAudioTtsFilterMarkdown = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swAudioTtsFilterMarkdown)
        val etAudioTtsEndpoint = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAudioTtsEndpoint)
        val etAudioTtsVoice = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAudioTtsVoice)
        val etAudioTtsModel = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAudioTtsModel)
        val etAudioTtsStyle = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAudioTtsStyle)
        val etAudioTtsApiKey = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAudioTtsApiKey)
        val tvAudioTtsKeyHint = page.findViewById<android.widget.TextView>(R.id.tvAudioTtsKeyHint)
        val tvAudioTtsProtocolHint = page.findViewById<android.widget.TextView>(R.id.tvAudioTtsProtocolHint)
        // 两节容器与「为什么这一节消失了」的说明行：按当前形态整体显隐，
        // 而不是逐个控件 setEnabled —— 禁用态的输入框会让人以为「填对了就生效」。
        // 标签也要动态改：音色白名单随协议完全不同（DeepSeek 两个 / MiMo 八个 / OpenAI 不设限），
        // 模型名与风格指令则只有部分协议读（见 AudioTools 的三个分支）。
        val audioCloudSection = page.findViewById<android.view.View>(R.id.audioCloudSection)
        val audioParamsSection = page.findViewById<android.view.View>(R.id.audioParamsSection)
        val tilAudioTtsVoice = page.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilAudioTtsVoice)
        val tilAudioTtsModel = page.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilAudioTtsModel)
        val tilAudioTtsStyle = page.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilAudioTtsStyle)
        val tvAudioTtsOffHint = page.findViewById<android.widget.TextView>(R.id.tvAudioTtsOffHint)

        // ── 联网工具（web_search / web_fetch 的分支选择）──
        //
        // 与「语音合成」共用同一把 DeepSeek Key（同一域名、同一个 sk-...），因此两张卡
        // 的 Key 区块完全同构：一个输入框 + 一行「当前用的是哪把」。
        // 「复用 API 档案 Key」开关已下线——手填优先、没填就扫档案，口径只留一条，
        // 否则「关掉复用但手填为空」这类组合会让用户以为配置了却没生效。
        val swDeepSeekWebTools = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swDeepSeekWebTools)
        val etDeepSeekWebApiKey = page.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etDeepSeekWebApiKey)
        val tvDeepSeekWebKeyHint = page.findViewById<android.widget.TextView>(R.id.tvDeepSeekWebKeyHint)

        fun saveDeepSeekWebSettings() {
            auth.saveDeepSeekWebToolsEnabled(swDeepSeekWebTools.isChecked)
            auth.saveDeepSeekWebApiKey(etDeepSeekWebApiKey.text?.toString() ?: "")
        }

        fun applyDeepSeekWebFields() {
            // 上游开关没开时，下面这些参数都无意义，直接禁用——避免用户以为设了就会生效。
            val on = swDeepSeekWebTools.isChecked
            etDeepSeekWebApiKey.isEnabled = on
            if (!on) {
                tvDeepSeekWebKeyHint.text = getString(R.string.settings_web_deepseek_offline_hint)
                return
            }
            // 明示「解析到的是哪把 Key」：扫档案是多份档案时的隐式行为，不说清会让人以为没生效。
            // 缺 Key 的那句话由 AuthPrefs 统一提供（语音卡用的是同一句）。
            tvDeepSeekWebKeyHint.text = auth.deepSeekApiKeyMissingHint() ?: run {
                val key = auth.resolveDeepSeekWebApiKey().orEmpty()
                val manual = auth.getDeepSeekWebApiKey().trim().isNotEmpty()
                val from = if (manual) "手填 Key" else "API 档案（" + (auth.findDeepSeekProfileForWebTools()?.model ?: "DeepSeek") + "）"
                getString(R.string.settings_audio_tts_key_status, from, key.takeLast(4))
            }
        }

        swDeepSeekWebTools.isChecked = auth.isDeepSeekWebToolsEnabled()
        etDeepSeekWebApiKey.setText(auth.getDeepSeekWebApiKey())
        applyDeepSeekWebFields()

        swDeepSeekWebTools.setOnCheckedChangeListener { _, _ ->
            saveDeepSeekWebSettings()
            applyDeepSeekWebFields()
        }

        // ── 语音配置（仅 TTS）──
        // 通用入口：端点 URL。协议由 host 判定（AuthPrefs.audioTtsProtocolOf），
        // 界面把判定结果实时显示出来，用户不用猜自己填的 URL 会走哪条分支。
        fun saveAudioSettings() {
            auth.saveAudioTtsEnabled(swAudioTts.isChecked)
            auth.saveAudioUseSystemTts(swAudioUseSystemTts.isChecked)
            auth.saveAudioTtsFilterMarkdown(swAudioTtsFilterMarkdown.isChecked)
            auth.saveAudioTtsEndpoint(etAudioTtsEndpoint.text?.toString().orEmpty())
            auth.saveAudioTtsVoice(etAudioTtsVoice.text?.toString().orEmpty())
            auth.saveAudioTtsModel(etAudioTtsModel.text?.toString().orEmpty())
            auth.saveAudioTtsStyle(etAudioTtsStyle.text?.toString().orEmpty())
            auth.saveAudioTtsKey(etAudioTtsApiKey.text?.toString().orEmpty())
        }
        fun applyAudioFieldsEnabled() {
            // 系统 TTS（离线）与云端 TTS（联网）互斥：
            // 勾上「使用系统文字转语音」后不需要 Key/音色/端点这些联网参数，
            // 而且 AudioTools 一条都不会读 —— 所以整节隐藏，而不是留一堆禁用输入框。
            val ttsOn = swAudioTts.isChecked
            val system = ttsOn && swAudioUseSystemTts.isChecked
            val onlineFields = ttsOn && !system

            audioCloudSection.visibility = if (onlineFields) android.view.View.VISIBLE else android.view.View.GONE
            audioParamsSection.visibility = if (onlineFields) android.view.View.VISIBLE else android.view.View.GONE
            etAudioTtsEndpoint.isEnabled = onlineFields
            etAudioTtsApiKey.isEnabled = onlineFields
            etAudioTtsVoice.isEnabled = onlineFields
            etAudioTtsModel.isEnabled = onlineFields
            etAudioTtsStyle.isEnabled = onlineFields
            swAudioTtsFilterMarkdown.isEnabled = onlineFields

            // 关闭态说明：与两个开关同属「输出方式」小节，讲清为什么下面两节不见了。
            // 文案用「朗读未开启」这类陈述，而不是原来的「朗读已关闭，合成参数暂不生效」——
            // 后者写在卡片底部，看不出它在解释谁；现在紧贴开关，可以直接指着说。
            tvAudioTtsOffHint.text = when {
                !ttsOn -> getString(R.string.settings_audio_off_desc)
                system -> getString(R.string.settings_audio_tts_offline_hint)
                else -> ""
            }
            tvAudioTtsOffHint.visibility = if (ttsOn && !system) android.view.View.GONE else android.view.View.VISIBLE
            if (!onlineFields) {
                tvAudioTtsProtocolHint.text = ""
                tvAudioTtsKeyHint.text = ""
                return
            }

            // 协议判定结果（只读展示，不可改——它完全由 URL 决定）
            val protocol = com.mcp.deepseek.AuthPrefs.audioTtsProtocolOf(auth.getAudioTtsEndpoint())

            // ── 标签按协议改：三个协议的可用字段集不一样，用一套通用标签必然误导 ──
            //   DeepSeek 原生：读 voice + filter_markdown，不读 model / style
            //   MiMo chat   ：读 voice + model + style，不读 filter_markdown
            //   OpenAI      ：读 voice + model(=tts-1)，不读 style / filter_markdown
            // 所以「模型名 / 风格指令」在 DeepSeek 分支下直接隐藏，「去 Markdown」只在
            // DeepSeek 分支下出现 —— 这些判据与 AudioTools 的三段 when 一一对应。
            val white = com.mcp.deepseek.AuthPrefs.ttsVoiceWhitelist(protocol)
            val defVoice = com.mcp.deepseek.AuthPrefs.defaultTtsVoiceFor(protocol)
            val isDeepSeekTts = protocol == com.mcp.deepseek.AuthPrefs.TTS_PROTOCOL_DEEPSEEK
            val isMimo = protocol == com.mcp.deepseek.AuthPrefs.TTS_PROTOCOL_MIMO
            tilAudioTtsVoice.hint = if (white.isEmpty()) {
                getString(R.string.settings_audio_voice_free, defVoice)
            } else {
                getString(R.string.settings_audio_voice_whitelist, white.joinToString("/"), defVoice)
            }
            tilAudioTtsModel.visibility = if (isDeepSeekTts) android.view.View.GONE else android.view.View.VISIBLE
            tilAudioTtsModel.hint = if (isMimo) {
                getString(R.string.settings_audio_model_mimo)
            } else {
                getString(R.string.settings_audio_model_openai)
            }
            tilAudioTtsStyle.visibility = if (isMimo) android.view.View.VISIBLE else android.view.View.GONE
            swAudioTtsFilterMarkdown.visibility = if (isDeepSeekTts) android.view.View.VISIBLE else android.view.View.GONE

            // 顺带把音色合法性也报出来：音色是自由文本，而每个协议的音色表完全不同。
            // 填了一个对方不认的名字时，服务端只回 400，界面上看不出是哪个字段错了 ——
            // 这里提前说清楚，并告诉用户实际会发哪个值（工具侧会回退到协议默认）。
            val voiceNow = etAudioTtsVoice.text?.toString().orEmpty()
            val voiceOk = auth.isAudioTtsVoiceValid(protocol, voiceNow)
            tvAudioTtsProtocolHint.text = getString(
                R.string.settings_audio_tts_protocol,
                com.mcp.deepseek.AuthPrefs.ttsProtocolLabel(protocol),
            ) + if (voiceOk) "" else {
                "\n" + getString(
                    R.string.settings_audio_tts_voice_fallback,
                    voiceNow.trim(),
                    defVoice,
                )
            }
            // Key 状态行：手填 / 按域名扫档案 / DeepSeek 回退联网那把，三种来源都点明。
            val key = auth.resolveAudioTtsApiKey().orEmpty()
            tvAudioTtsKeyHint.text = if (key.isBlank()) {
                auth.audioTtsKeyMissingHint()
            } else {
                val manual = auth.getAudioTtsKey().trim().isNotEmpty()
                val from = if (manual) {
                    "手填 Key"
                } else {
                    "API 档案（" + (auth.getAudioTtsEndpoint().ifBlank { "api.deepseek.com" }) + "）"
                }
                getString(R.string.settings_audio_tts_key_status, from, key.takeLast(4))
            }
        }
        swAudioTts.isChecked = auth.isAudioTtsEnabled()
        swAudioUseSystemTts.isChecked = auth.isAudioUseSystemTts()
        swAudioTtsFilterMarkdown.isChecked = auth.isAudioTtsFilterMarkdown()
        etAudioTtsEndpoint.setText(auth.getAudioTtsEndpoint())
        etAudioTtsVoice.setText(auth.getAudioTtsVoice())
        etAudioTtsModel.setText(auth.getAudioTtsModel())
        etAudioTtsStyle.setText(auth.getAudioTtsStyle())
        etAudioTtsApiKey.setText(auth.getAudioTtsKey())
        applyAudioFieldsEnabled()

        val onAudioCheckAudio = android.widget.CompoundButton.OnCheckedChangeListener { _, _ ->
            applyAudioFieldsEnabled()
            saveAudioSettings()
        }
        swAudioTts.setOnCheckedChangeListener(onAudioCheckAudio)
        swAudioUseSystemTts.setOnCheckedChangeListener(onAudioCheckAudio)
        swAudioTtsFilterMarkdown.setOnCheckedChangeListener(onAudioCheckAudio)
        val onFocusLostAudio = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) return@OnFocusChangeListener
            saveAudioSettings()
            // 改端点会改变协议判定与 Key 来源，改完立刻刷新状态行。
            applyAudioFieldsEnabled()
        }
        etAudioTtsEndpoint.onFocusChangeListener = onFocusLostAudio
        etAudioTtsVoice.onFocusChangeListener = onFocusLostAudio
        etAudioTtsModel.onFocusChangeListener = onFocusLostAudio
        etAudioTtsStyle.onFocusChangeListener = onFocusLostAudio

        // 两个面板共用一把 DeepSeek Key（同域名、同一个 sk-...）：任一卡改完，
        // 两卡的状态行都要刷新，否则另一卡还显示旧 Key 的末四位，看着像没生效。
        // 放在语音段末尾：saveAudioSettings / applyAudioFieldsEnabled 都在本段声明，
        // 局部函数按声明顺序可见，监听里才能同时调到两边的函数。
        val onSharedKeyFocusLost = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) return@OnFocusChangeListener
            saveDeepSeekWebSettings()
            saveAudioSettings()
            applyDeepSeekWebFields()
            applyAudioFieldsEnabled()
        }
        etDeepSeekWebApiKey.onFocusChangeListener = onSharedKeyFocusLost
        etAudioTtsApiKey.onFocusChangeListener = onSharedKeyFocusLost





        val webautoConfig = page.findViewById<View>(R.id.webauto_config)

        // ── Web 自动化：多配置档案（与 OpenAI 档案同构）──
        // 改造前这里是一长条 9 个输入框 + 失焦即存：单站点时够用，多站点时无法并存，
        // 且「我现在用的是哪个站点」没有视觉答案。现在改为列表，单击切换、长按编辑。
        val waProfileList = page.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.webauto_profile_list)
        val btnAddWaProfile = page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_webauto_profile)
        waProfileList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(requireContext())
        waProfileList.isNestedScrollingEnabled = false

        // 切换/保存档案后的统一收尾：桌面 UA 是全局开关，必须重新应用一次，
        // 否则用户切到一个 desktopMode=true 的档案后，当前页面仍是移动 UA。
        val onWaProfileChanged: () -> Unit = {
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching { WebBrowser.setDesktopUaMode(auth.getWebAutomationConfig().desktopMode) }
            }
        }
        val waAdapter = com.mcp.WebAutomationProfileAdapter(requireContext(), auth, onWaProfileChanged)
        waProfileList.adapter = waAdapter

        fun refreshWaProfiles() {
            waAdapter.submit(
                auth.getWebAutomationProfiles().toMutableList(),
                auth.getActiveWebAutomationProfileId(),
            )
        }

        btnAddWaProfile.setOnClickListener {
            MaterialDialogs.prompt(
                context = requireContext(),
                title = getString(R.string.settings_webauto_new_profile_title),
                hint = getString(R.string.settings_webauto_new_profile_hint),
                confirmText = "确定",
            ) { name ->
                val p = auth.createWebAutomationProfile(name)
                auth.setActiveWebAutomationProfileId(p.id)
                refreshWaProfiles()
                onWaProfileChanged()
            }
        }

        // 左右滑动删除。OpenAI 档案那套用同一交互，用户学一次即可。
        androidx.recyclerview.widget.ItemTouchHelper(
            object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
                0,
                androidx.recyclerview.widget.ItemTouchHelper.LEFT or androidx.recyclerview.widget.ItemTouchHelper.RIGHT
            ) {
                // 关闭长按拖拽：web 自动化列表只用左右滑动删除，不依赖长按拖拽。
                // 否则 ItemTouchHelper 会在 item 上拦截长按来尝试发起拖拽（dragDirs = 0，
                // 本就没实现拖拽排序），吞掉输入框 EditText 的长按，选区手柄弹不出来。
                // 关掉的只是列表层的「长按发起拖拽」：输入框长按、列表行长按展开照常可用。
                override fun isLongPressDragEnabled(): Boolean = false

                override fun onMove(
                    rv: androidx.recyclerview.widget.RecyclerView,
                    vh: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                    target: androidx.recyclerview.widget.RecyclerView.ViewHolder
                ) = false

                override fun onSwiped(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder, dir: Int) {
                    val pos = vh.bindingAdapterPosition
                    val list = waAdapter.currentList
                    if (pos !in list.indices) { waAdapter.notifyItemChanged(pos); return }
                    val p = list[pos]
                    MaterialDialogs.confirmDestructive(
                        context = requireContext(),
                        title = "删除配置",
                        message = getString(R.string.settings_webauto_delete_confirm, p.name),
                        confirmText = "删除",
                        onCancel = { waAdapter.notifyItemChanged(pos) },
                    ) {
                        auth.deleteWebAutomationProfile(p.id)
                        refreshWaProfiles()
                        onWaProfileChanged()
                    }
                }
            }
        ).attachToRecyclerView(waProfileList)

        // ── LiteRT 本地模型配置：字段回填 + 失焦保存 ──
            fun loadLiteRtFields() {
                etLitertModel.setText(auth.getLiteRtModelPath())
                etLitertTemp.setText(auth.getLiteRtTemperature().toString())
                etLitertMaxTokens.setText(auth.getLiteRtMaxTokens().toString())
                when (auth.getLiteRtBackend()) {
                    "GPU" -> groupLitertBackend.check(R.id.litert_rb_gpu)
                    "NPU" -> groupLitertBackend.check(R.id.litert_rb_npu)
                    else -> groupLitertBackend.check(R.id.litert_rb_cpu)
                }
            }
    
            fun saveLiteRtFields() {
                auth.saveLiteRtModelPath(etLitertModel.text?.toString()?.trim() ?: "")
                auth.saveLiteRtTemperature(
                    etLitertTemp.text?.toString()?.trim()?.toDoubleOrNull() ?: 0.7
                )
                val backendName = when (groupLitertBackend.checkedRadioButtonId) {
                    R.id.litert_rb_gpu -> "GPU"
                    R.id.litert_rb_npu -> "NPU"
                    else -> "CPU"
                }
                // 上下文窗口：低于 512 直接不可用，做下限保护
                    auth.saveLiteRtMaxTokens(
                        (etLitertMaxTokens.text?.toString()?.trim()?.toIntOrNull() ?: 32768)
                            .coerceAtLeast(512)
                    )
                    auth.saveLiteRtBackend(backendName)
            }
    
            loadLiteRtFields()
            etLitertModel.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveLiteRtFields() }
            etLitertTemp.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveLiteRtFields() }
        etLitertMaxTokens.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveLiteRtFields() }
            groupLitertBackend.setOnCheckedChangeListener { _, _ -> saveLiteRtFields() }
    
        
        // 导入模型：走 SAF 选文件，落盘到应用私有目录后持久化路径。
        refreshLiteRtFields = { loadLiteRtFields() }
        page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_litert_import)
            .setOnClickListener { litertModelPicker.launch(arrayOf("*/*")) }

            fun applyBackendVisibility(backend: BackendType) {
                openaiConfig.visibility = if (backend == BackendType.OPENAI) View.VISIBLE else View.GONE
                deepseekConfig.visibility = if (backend == BackendType.DEEPSEEK_REVERSE) View.VISIBLE else View.GONE
                webautoConfig.visibility = if (backend == BackendType.WEB_AUTOMATION) View.VISIBLE else View.GONE
                // 本地模型下再分引擎：MNN 与 LiteRT 都归入「本地模型」后端，
                // 由 local_engine_group 决定展示哪个子区（见下方监听器）。
                val isLocal = backend == BackendType.LITERT || backend == BackendType.MNN
                litertConfig.visibility = if (isLocal) View.VISIBLE else View.GONE
                localEngineGroup.visibility = if (isLocal) View.VISIBLE else View.GONE
                litertSubConfig.visibility = if (backend == BackendType.LITERT) View.VISIBLE else View.GONE
                mnnSubConfig.visibility = if (backend == BackendType.MNN) View.VISIBLE else View.GONE
                // 「工具调用协议风格」只对文本协议后端有意义：OpenAI 走原生 tools 参数、
                // LiteRT 由适配层自行处理，展示该选项只会误导。判据与 ChatBridge 同源。
                val protocolVis = if (com.mcp.core.llm.usesTextToolProtocol(backend)) View.VISIBLE else View.GONE
                protocolStyleTitle.visibility = protocolVis
                protocolStyleHint.visibility = protocolVis
                protocolStyleGroup.visibility = protocolVis
                // 「提示词组成」那张卡已下线（身份段统一由人设表达），这里不再有需要
                // 按后端显隐的提示词卡片；「提示词注入明细」与后端无关，始终可见。
                // 人设协议节（调用方式 / 工具列表形式 / 工具解析器）仅在文本协议后端参与组包：
                // 切到 OpenAI / 本地模型时只显示「仅 DeepSeek/Web 生效」说明卡，输入框一律
                // 保持可编辑、可长按、可复制——「不生效」不该用屏蔽控件来表达。判据与协议
                // 风格显隐同源。
                personaAdapter.setProtocolActive(com.mcp.core.llm.usesTextToolProtocol(backend))
            }

        // 重置设置（全部恢复默认）
        page.findViewById<View>(R.id.btn_reset).setOnClickListener {
            themeGroup.check(R.id.theme_system)
            etRetryMax.setText("3")
            etRetryInterval.setText("3")
            etTaskInterval.setText("3")
            switchCacheWriteGap.isChecked = true
            etAgentMaxRounds.setText(com.mcp.agent.AgentOrchestrator.MAX_ROUNDS_DEFAULT.toString())
            etAgentTimeout.setText("180")
            etAgentMaxConcurrent.setText("4")
            etAgentMaxDepth.setText(com.mcp.agent.AgentDepth.DEFAULT_MAX_DEPTH.toString())
            switchAgentParallel.isChecked = false
            etWeixinGuidePageSize.setText(WeixinConversationGuide.DEFAULT_PAGE_SIZE.toString())
            guidePrefs.edit().putInt(WeixinConversationGuide.KEY_PAGE_SIZE, WeixinConversationGuide.DEFAULT_PAGE_SIZE).apply()
            // 人设档案也属「全部恢复默认」：清掉所有人设、重建一份默认人设并预填当前真实值后激活，
            // 同时把运行时快照清掉并标记已有会话重注入，否则界面空了、旧会话仍用着自定义文本。
            val f = buildDefaultPersonaFields()
            auth.resetPersonaProfiles(
                systemPrompt = f.systemPrompt,
                agentMd = f.agentMd,
                callStyle = f.callStyle,
                toolList = f.toolList,
                toolParser = f.toolParser,
            )
            com.mcp.core.prompt.PresetPromptOverride.setCustomPrompts("", "", "", "", "")
            com.mcp.ChatBridge.notifyPersonaChanged()
            refreshPersonaProfiles()
            // LLM 后端恢复默认（DeepSeek 逆向）+ OpenAI 配置恢复默认
            backendGroup.check(R.id.backend_deepseek)
            auth.resetOpenAIProfiles()
            refreshOpenAIProfiles()
            auth.setBackend(BackendType.DEEPSEEK_REVERSE)
            applyBackendVisibility(BackendType.DEEPSEEK_REVERSE)
            // 语音配置恢复默认（TTS 开启，端点留空 = DeepSeek 原生 TTS）
            swAudioTts.isChecked = true
            swAudioUseSystemTts.isChecked = false
            swAudioTtsFilterMarkdown.isChecked = true
            // 端点清空即回到 DeepSeek 原生分支；音色/模型/风格一并清空，
            // 否则从 MiMo 切回 DeepSeek 会残留「冰糖」这种对方不认的音色名。
            etAudioTtsEndpoint.setText("")
            etAudioTtsVoice.setText("")
            etAudioTtsModel.setText("")
            etAudioTtsStyle.setText("")
            prefs.edit()
                .putString(MainActivity.PREF_THEME, MainActivity.THEME_SYSTEM)
                .putInt("retry_max", 3)
                .putFloat("retry_interval_sec", 3f)
                .putInt(AuthPrefs.PREF_LLM_READ_TIMEOUT_SEC, AuthPrefs.DEFAULT_LLM_READ_TIMEOUT_SEC)
                .putFloat("task_interval_sec", 3f)
                .putBoolean(com.mcp.ChatBridge.PREF_CACHE_WRITE_GAP, true)
                // push_mode 已随「待办注入」一起下线，不再重置它（键留着，读的地方恒 false）。
                .putInt("agent_max_rounds", 8)
                .putInt("agent_timeout_sec", 180)
                .putBoolean("agent_parallel", false)
                // 这两项 AgentOrchestrator.refreshSettings() 也会读，此前重置**漏写**：
                // 重置后并发上限与委派深度仍是用户改过的旧值，而界面上看不到它们，
                // 用户只能感到「重置了但子 Agent 行为没变」。
                .putInt("agent_max_concurrent", 4)
                .putInt("agent_max_depth", com.mcp.agent.AgentDepth.DEFAULT_MAX_DEPTH)
                .apply()

            // Key 不复位：它是联网工具与语音合成共用的同一把 sk-...，
            // 「恢复默认外观与 LLM 设置」不该顺手把用户的 API Key 抹掉（抹了下次联网也失效）。
            etDeepSeekWebApiKey.setText(auth.getDeepSeekWebApiKey())
            etAudioTtsApiKey.setText(auth.getDeepSeekWebApiKey())
            saveAudioSettings()
            applyAudioFieldsEnabled()
            applyDeepSeekWebFields()
            // 重置同样是「prefs 变了」：不通知编排器就会继续按重置前的值跑
            ChatBridge.reloadAgentSettingsEverywhere()
        }



        val currentBackend = auth.getBackend()
        backendGroup.check(
            when (currentBackend) {
                BackendType.OPENAI -> R.id.backend_openai
                BackendType.LITERT -> R.id.backend_litert
                BackendType.MNN -> R.id.backend_litert   // 本地模型共用同一个按钮
                BackendType.WEB_AUTOMATION -> R.id.backend_webauto
                else -> R.id.backend_deepseek
            }
        )
        // Web 自动化：填充档案列表（切换/编辑/删除的交互都在适配器里，见 WebAutomationProfileAdapter）。
        //
        // 这行是**必须**的，而且不能只在「新建/删除」后调用：适配器初始状态是空列表，
        // 不主动灌一次数据的话，冷启动进来永远是「没有配置」，只有点新建才刷出内容——
        // 杀掉进程再进来又变空，看起来就像配置没保存住（实则是从没读过）。
        refreshWaProfiles()



        applyBackendVisibility(currentBackend)

        // 引擎选择：回填当前后端，切换时同时切后端与子区显示。
        // 两个引擎共用 BackendType.LITERT / MNN 两个枚举值，切引擎即切后端。
        // 必须放在 applyBackendVisibility 定义之后——否则引用未声明的局部量。
        localEngineGroup.check(
            if (currentBackend == BackendType.MNN) R.id.local_rb_mnn else R.id.local_rb_litert
        )
        localEngineGroup.setOnCheckedChangeListener { _, checkedId ->
            val target = if (checkedId == R.id.local_rb_mnn) BackendType.MNN else BackendType.LITERT
            if (target == auth.getBackend()) return@setOnCheckedChangeListener
            auth.setBackend(target)
            applyBackendVisibility(target)
        }

        // ── DeepSeek 上下文窗口：加载已存值 ──
        etDsContextWindow.setText(auth.getDeepSeekContextWindow().takeIf { it > 0 }?.toString() ?: "")
        etDsMaxInput.setText(auth.getDeepSeekMaxInput().takeIf { it > 0 }?.toString() ?: "")
        etDsContextWindow.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val v = etDsContextWindow.text?.toString()?.trim()?.toIntOrNull() ?: 0
                auth.saveDeepSeekContextWindow(v)
            }
        }
        etDsMaxInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val v = etDsMaxInput.text?.toString()?.trim()?.toIntOrNull() ?: 0
                auth.saveDeepSeekMaxInput(v)
            }
        }

        backendGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val backend = when (checkedId) {
                R.id.backend_openai -> BackendType.OPENAI
                R.id.backend_litert -> BackendType.LITERT

                R.id.backend_webauto -> BackendType.WEB_AUTOMATION
                else -> BackendType.DEEPSEEK_REVERSE
            }
            // 切走前不需要再「保存字段」了：档案编辑即时落盘（适配器里的保存按钮 / 滑动删除），
            // 这里原本的 saveWebautoConfig() 已随单表单改造一并移除。
            if (backend == auth.getBackend()) return@addOnButtonCheckedListener
            auth.setBackend(backend)
            applyBackendVisibility(backend)
            // 切到 Web 自动化：自动弹出自动化浮窗，让用户看到页面并完成登录。
            // 这是该后端的必要前提——不登录站点，自动化无法工作。
            if (backend == BackendType.WEB_AUTOMATION && !BrowserFloatWindow.isAutomationShowing) {
                (requireActivity() as MainActivity).popOutAutomationWindow()
            }
            // 首次切到 DeepSeek 逆向：强制阅读免责声明（读到底才能关）。
            // 已确认过则不再打断。
            if (backend == BackendType.DEEPSEEK_REVERSE && DisclaimerDialog.needed(auth)) {
                (activity as? androidx.fragment.app.FragmentActivity)?.let { fa ->
                    DisclaimerDialog.show(fa, auth) { /* 已确认，无需额外动作 */ }
                }
            }
            // 切换后端：通知会话列表 Fragment（TAB0）按新后端重新渲染，
            // 并清空其当前会话（避免旧后端的 sessionId 串到新后端）。
            val sessionFrag = requireActivity().supportFragmentManager
                .findFragmentByTag("TAB0") as? SessionFragment
            sessionFrag?.reloadSessionsForBackend()
        }

        // 再点一次「Web 自动化」也能呼出自动化浮窗。
        //
        // MaterialButtonToggleGroup 的监听只在"选中项发生变化"时触发，于是后端本来就已经是
        // Web 自动化时，再点这个按钮毫无反应——用户想重新看到站点页面/补登录，必须先切到别的
        // 后端再切回来（"点 web 不能呼起悬浮窗、非要切换"就是这么来的）。
        // 这里给按钮单独挂点击：只要当前后端是 Web 自动化且浮窗没在显示，就把它呼出来。
        page.findViewById<android.view.View>(R.id.backend_webauto).setOnClickListener {
            if (auth.getBackend() == BackendType.WEB_AUTOMATION && !BrowserFloatWindow.isAutomationShowing) {
                activity.popOutAutomationWindow()
            }
        }

        // 清空 OpenAI 本地会话（仅 oa_ 命名空间：oa_sessions.json / oa_msg_*.json / oa_sess_cur_*.txt / oa_token_flow_*.jsonl）
        // AI 自动命名开关：失焦即存的同款交互（MaterialSwitch 用 setOnCheckedChangeListener）
        val swAutoTitle = page.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swAutoTitle)
        swAutoTitle.isChecked = auth.isAutoTitleEnabled()
        swAutoTitle.setOnCheckedChangeListener { _, checked ->
            auth.saveAutoTitleEnabled(checked)
        }

        val btnClearOpenAISessions = page.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnClearOpenAISessions)
        btnClearOpenAISessions.setOnClickListener {
            MaterialDialogs.confirmDestructive(
                context = requireContext(),
                title = "清空 OpenAI 本地会话",
                message = "将删除全部 OpenAI 本地会话、消息及请求流水（不影响 DeepSeek 逆向会话），此操作不可恢复。",
                confirmText = "清空",
            ) {
                val tag = LocalStore.backendTag(BackendType.OPENAI)
                LocalStore.clearAll(requireContext(), tag)
                val sf = requireActivity().supportFragmentManager
                    .findFragmentByTag("TAB0") as? SessionFragment
                sf?.reloadSessionsForBackend()
                Toast.makeText(requireContext(), "已清空 OpenAI 本地会话", Toast.LENGTH_SHORT).show()
                LogStore.i("NET", "清空 OpenAI 本地会话 (oa_)")
            }
        }




    }

}
