package com.mcp.core.tool

import com.mcp.toolbox.ToolDef

/**
 * 工具分组规则表——**UI 与提示词渲染共用的唯一事实源**。
 *
 * 背景：工具目录已近百个（浏览器 30+、微信 13，构建/依赖/日志/差异各若干），扁平列表既难找、
 * 也难管理——想批量关掉一整类能力（比如浏览器自动化）只能逐个点开关。
 *
 * 这里把「哪些工具属于哪一组」从 UI 里抽出来，做成一张**声明式**规则表：
 *  - 分组结果只依赖工具名，新增工具时补一条规则即可，不用改 UI；
 *  - 未命中任何规则的工具自动落入 [ToolGroups.OTHER_ID]（「其它」）——这是刻意的兜底：
 *    漏配规则的代价是「归到其它组」，而不是「用户在页面上找不到这个工具」。
 *
 * 为什么搬进 `:core`（2026-10）：原先它在 `:app` 且只服务工具页 UI，PTC 提示词的 SDK 段
 * 拿不到分组、只能把三百多个签名平铺成一行一条。搬上来后 [com.mcp.core.prompt.PtcPresentation]
 * 用同一份 [ToolGroups] 决定「哪些工具直接平铺、哪些只出现在目录索引里」，
 * 于是「用户看到的分组」与「模型看到的工具分层」不可能漂移（AGENTS.md §1.2）。
 *
 * 分组**不参与任何权限判定**：组开关最终仍逐项写 [ToolPrefs]，预设白名单仍由
 * `com.mcp.composition.ToolRuntime.setToolsEnabled` 把守。分组只是视图、批量管理入口与提示词分层依据。
 */
data class ToolGroup(
    /** 稳定标识，用于持久化折叠状态（不要用中文名，改名不该丢状态）。 */
    val id: String,
    /** 组标题。 */
    val name: String,
    /** 一句话说明这组工具是干什么的，显示在组标题下方。 */
    val description: String,
    /** 组内工具（保持 ToolCatalog 的原始顺序）。 */
    val tools: List<ToolDef>,
) {
    val size: Int get() = tools.size
}

object ToolGroups {

    /** 兜底组：没命中任何规则的工具都进这里。 */
    const val OTHER_ID = "other"

    /** 教学示例组 id（默认关闭）。 */
    const val EXAMPLE_ID = "example"

    /** 浏览器高级原子组 id（默认关闭）。 */
    const val BROWSER_ADVANCED_ID = "browser_adv"

    /**
     * **默认关闭**的组。
     *
     * 语义：组内工具在用户**从未显式设置过**时默认关闭；用户手动开过/关过的以用户为准
     * （见 [com.mcp.ToolPrefs.isEnabled] 的取值优先级）。
     *
     * 为什么不直接不注册这些工具：用户仍可能需要它们（浏览器精细控制），
     * 「默认关 + 一键开」比「删掉」更符合工具页「目录始终完整」的设计。
     */
    val DEFAULT_OFF_GROUPS: Set<String> = setOf(EXAMPLE_ID, BROWSER_ADVANCED_ID)

    // ── 精确名集合（前缀规则覆盖不到的零散工具）─────────────────────────
    /**
     * 远程执行能力：通过电脑挂载目录读写文件（web_read_file / web_write_file / web_list_dir）。
     *
     * 为什么单独成组：这三个工具操作的是**电脑上的挂载目录**（不是手机本地），
     * 语义上属于「远程执行」，与手机本地的文件操作（file 组）不同。
     */
    private val REMOTE_EXEC = setOf("web_read_file", "web_write_file", "web_list_dir")

    private val BASIC = setOf(
        // web_fetch：抓单个网页正文（HTML 快照 + 可读正文 / DeepSeek Fetch 走同一工具的另一个分支）。
        "http_request", "web_search", "web_fetch", "ask_user",
    )

    /**
     * 教学示例组：纯演示用的玩具工具（计算器 / 时间 / 字符串长度）。
     *
     * 为什么单独成组并**默认关闭**：它们对模型没有实用价值（LLM 自己会算、自己知道时间），
     * 却实打实地占提示词预算、并让模型在「算一下」这种场景下误选工具。
     *
     * 注意 http_request 与 web_search **不在此列**：它们虽然来自同一个示例包，但是真能力
     * （OpenAI 兼容后端没有服务端搜索，web_search 是唯一的联网途径），默认关掉是净损失。
     */
    private val EXAMPLE = setOf("calculator", "get_current_time", "string_length")

    /**
     * 浏览器**核心**工具：模型日常真正用到的那几个。
     *
     * 浏览器原子工具有 29 个（click/type/hover/press_key/cookies/storage/devtools/…），
     * 全量平铺既吃预算又让模型挑花眼。默认只留核心几个，其余进 [BROWSER_ADVANCED] 组、
     * **默认关闭**（需要精细控制时在工具页一键打开即可，能力不丢）。
     *
     * 保留 screenshot / wait / console / extract 的理由：browser_act 只覆盖
     * navigate/click/type/scroll/extract 五个动作——没有截图就「看不懂界面」，
     * 没有等待就会在页面未就绪时点空，没有 console 就拿不到前端报错。
     */
    private val BROWSER_CORE = setOf(
        "browser_act", "browser_screenshot", "browser_wait", "browser_console",
        "browser_extract", "browser_status", "browser_list_tabs",
        // ↓ 对齐 browser-use 1.0 的核心 helper（见 docs/browser-use-alignment.md）
        // ax_tree：上游首选的元素定位方式（Accessibility.getFullAXTree 的 WebView 版）
        "browser_ax_tree",
        // click_at / fill：对应 click_at_xy / fill_input，按坐标点、按原生 setter 填
        "browser_click_at", "browser_fill",
        // state：一帧给出 URL/视口/滚动位置（page_info 的 WebView 版）
        "browser_state",
        // links：页面链接清单（上游用 js 取，这里给个直达工具）
        "browser_links",
    )
    /**
     * 浏览器高级原子组（默认关闭，见 [DEFAULT_OFF_GROUPS]）。
     *
     * 这些能力上游 browser-use 有 helper，但日常不常用、或需要额外前提
     * （iframe 跨源、文件选择器、Cookie 带请求）。放进默认关的组里，
     * 用户需要时在工具页一键打开即可——与「删掉」的区别是能力不丢。
     */
    private val BROWSER_ADVANCED = setOf(
        "browser_frame", "browser_file_upload", "browser_http_get",
        "browser_events", "browser_handle_dialog", "browser_download",
        "browser_cookies", "browser_storage", "browser_devtools",
        "browser_evaluate", "browser_network", "browser_highlight",
        "browser_hover", "browser_select_option", "browser_press_key",
        "browser_snapshot", "browser_back", "browser_forward", "browser_reload",
        "browser_tabs", "browser_navigate", "browser_click", "browser_type",
        "browser_scroll",
    )
    private val FILE = setOf(
        "read_file", "write_file", "edit_file", "multi_edit", "get_block",
        "delete_file", "delete_range", "list_files", "copy_file", "move_file", "undo_edit",
        // 文件版本历史（列版本 / 恢复到指定版本）——本质是文件操作，语义上属于本组。
        "file_history",
    )
    private val SEARCH = setOf("search_files", "search_replace", "glob", "grep", "search_and_read")
    private val MULTIMODAL = setOf(
        "read_image", "transcribe_audio", "text_to_speech",
    )
    private val TODO = setOf(
        "todo_write", "list_todos", "add_todo", "update_todo", "import_todos", "delete_todo",
    )

    /**
     * 长期记忆工具组（mind_*）。
     *
     * 为什么前缀是 mind_ 而不是 memory_：memory_* 很容易被读成「内存」，
     * 而这组管的是跨会话的长期记忆（与「待办」并列的另一种自我维护状态）。
     * 前缀 → 分组的映射写在 [groupIdOf] 里，改名要两处一起改。
     */
    private val MEMORY = setOf(
        "mind_save", "mind_search", "mind_list", "mind_get", "mind_forget", "mind_stats",
    )
    /**
     * 会话级目标工具组（goal）：get_goal / create_goal / update_goal。
     *
     * 为什么不并进 agent 组：目标不是「派活给谁」，而是「这个会话要长期做成什么」——
     * 它是模型跨轮自我续跑的授权状态，与子 Agent 委派是两件事（见 GoalTools 的权限模型）。
     * 三个名字都不带前缀，漏登记就会掉进兜底组「其它」。
     */
    private val GOAL = setOf("get_goal", "create_goal", "update_goal")

    /**
     * 插件管理工具组（plugin）：list / inspect / reload / write_plugin_file。
     *
     * 为什么单独成组：这组管的是「第三方 dsh 插件能不能在本机跑、缺什么能力声明」，
     * 与技能市场（装/卸 skill）、MCP 远程（连外部服务器）都不同域。
     * 名字不带统一前缀，漏登记就掉进兜底组「其它」。
     */
    private val PLUGIN = setOf("list_plugins", "inspect_plugin", "reload_plugins", "write_plugin_file")

    private val BUILD_EXTRA = setOf("lint_check", "format_code")
    private val DEP = setOf("list_dependencies", "update_dependency", "suggest_updates")
    private val LOGDIFF = setOf("tail_log", "analyze_log", "diff_files", "merge_files")
    // agent_ 前缀覆盖不到的名字精确登记：委派/工作流/状态/目录/发消息。
    // list_agent_types / list_subagent_types 已随 AgentType 定义层下线，不再登记。
    private val AGENT_EXTRA = setOf(
        "delegate_to_agent", "list_agents", "send_message",
        // 子 Agent 工具面（deepseek-harness 照抄件）：委派入口 / 中止 / 状态 / 结构化交卷。
        // 它们都不带 agent_ 前缀（subagent、interrupt_agent、structured_output），
        // 若不在此登记就会掉进兜底组「其它」，在工具页上与真·杂项混在一起。
        //
        // ask_parent / wait_agent 同理（agent_ 前缀覆盖不到）：
        //   - ask_parent：子 Agent 遇到必须让人拍板的问题时转给主控，属于交卷协议的一部分；
        //   - wait_agent：「我必须先拿到它的结果才能往下走」的唯一表达手段，属于编排。
        "subagent", "interrupt_agent", "structured_output", "ask_parent", "wait_agent",
        "team_say", "team_feed", "team_review_verdict", "team_metrics",
    )

    /**
     * 子 Agent 的执行类工具白名单 —— **已下线，不要再启用**。
     *
     * 它原意是「Router 只派活、Worker 才动手」，但实现方式是把子 Agent 的工具面
     * 砍成一份手挑名单：技能工具、插件工具、记忆、待办、浏览器、MCP 一个都拿不到。
     * 后果不是更安全，而是「父会话能做的事，子 Agent 做不了」。
     *
     * 正确做法照抄 harness 的 applyChildComposition：省略选择时**继承父会话的整套组合**
     * （见 AgentOrchestrator.runAgentInner 取父会话桶）。需要收窄就用 tools.restrict 的语义，
     * 而不是另发明一份名单。
     */
    @Deprecated("子 Agent 改为继承父会话工具面，见 AgentOrchestrator.runAgentInner")
    val WORKER_EXECUTION_TOOLS: Set<String> = emptySet()
    /** 组元数据，列表顺序即页面展示顺序。 */
    private val META: List<Triple<String, String, String>> = listOf(
        Triple("basic", "基础工具", "计算、时间、字符串长度、HTTP 请求、联网搜索、网页抓取、向用户提问"),
        Triple("terminal", "终端与 Shell", "PRoot Debian 里执行命令，含常驻会话与后台任务管理"),
        Triple("remote_exec", "远程执行能力", "通过电脑挂载目录读写文件：读取/写入/列出（web_read_file / web_write_file / web_list_dir）"),
        Triple("async", "异步长任务", "提交不受超时限制的长任务，轮询状态、取日志、取消"),
        Triple("root", "Root 权限", "以 root 直接在 Android 宿主机执行命令（高危）"),
        Triple("todo", "待办事项", "让模型自己维护任务清单，跨轮追踪进度"),
        Triple("goal", "会话目标", "模型自己管理会话级长期目标：读取、创建、续跑/暂停/完成（改目标与续跑需真人授权）"),
        Triple("memory", "记忆", "跨会话的长期记忆：模型可写入/检索用户偏好与项目事实，本地库 + 向量混合召回"),
        Triple("file", "文件操作", "读写编辑、按块定位、删除、复制移动、撤销"),
        Triple("search", "搜索与替换", "按文件名/内容检索、正则匹配、跨文件批量替换"),
        Triple("multimodal", "多模态", "读图理解（OCR / 界面 / 报错截图）、语音转写、文本转语音"),
        Triple("saf", "SAF 存储", "通过系统文件选择器授权访问任意目录，无需存储权限"),
        Triple("sandbox", "沙盒隔离", "把沙盒与宿主隔开；仅经显式授权的宿主目录可暴露进沙盒"),
        Triple("agent", "Agent 编排", "派发子 Agent、声明式多步工作流、团队任务板、查看/中止与子 Agent 交卷协议"),
        Triple("plugin", "插件管理", "查看本机插件、检查能否在手机上跑、补能力声明后重扫，以及直接写插件文件"),
        Triple("build", "构建与质量", "Gradle 构建/测试/依赖树，以及 ktlint/detekt 风格检查"),
        Triple("dependency", "依赖管理", "查看依赖、检查可升级版本、更新版本号"),
        Triple("logdiff", "日志与差异", "看日志尾部、归类错误、文件对比与三方合并"),
        Triple("browser", "浏览器自动化", "内嵌浏览器导航、点击输入、截图、控制台与正文提取（核心动作）"),
        Triple(BROWSER_ADVANCED_ID, "浏览器·原子（高级）", "逐个精细控制的浏览器原子动作：默认关闭，需要时在本页打开"),
        Triple("wechat", "微信", "OpenClaw 微信登录、收发消息、Gateway 运维"),
        Triple("skill", "技能市场", "安装/卸载技能，查看技能元数据与依赖"),
        Triple("batch", "批量执行", "把多个工具调用编排成一次确定性执行"),
        Triple("ptc", "PTC 编程", "run_code 写程序调用其它工具；tool_catalog 按需取工具签名"),
        Triple("mcp", "MCP 远程", "连接远程 MCP 服务器并注册其工具"),
        Triple(EXAMPLE_ID, "教学示例", "演示用的玩具工具（计算器 / 时间 / 字符串长度）：默认关闭，不影响实际能力"),
        Triple(OTHER_ID, "其它", "尚未归类的工具"),
    )

    /**
     * 判定单个工具属于哪一组。
     *
     * 顺序敏感：前缀规则在前，精确名集合在后。例如 run_bash_persistent 必须先被
     * startsWith("run_bash") 命中，否则会掉进兜底组。
     */
    fun groupIdOf(name: String): String = when {
        // 浏览器：核心动作留在 browser 组，其余原子动作进 browser_adv（默认关闭）。
        name in BROWSER_CORE -> "browser"
        name.startsWith("browser_") -> BROWSER_ADVANCED_ID
        name.startsWith("weixin_") -> "wechat"
        name.startsWith("skill_") -> "skill"
        name.startsWith("mcp_") -> "mcp"
        name.startsWith("async_task_") -> "async"
        name.startsWith("saf_") -> "saf"
        name.startsWith("sandbox_mount_") -> "sandbox"
        name.startsWith("gradle_") -> "build"
        name.startsWith("bash_task_") -> "terminal"
        name.startsWith("persistent_bash") -> "terminal"
        name.startsWith("run_bash") -> "terminal"
        name.startsWith("agent_") -> "agent"
        // 团队任务板（照抄 harness team 包）：与派活同属「多 Agent 协作」这一组。
        name.startsWith("team_task_") -> "agent"
        // 记忆库：工具名统一 mind_ 前缀，规则与 META 的 "memory" 组一一对应。
        name.startsWith("mind_") -> "memory"

        name in AGENT_EXTRA -> "agent"
        name in EXAMPLE -> EXAMPLE_ID
        name in REMOTE_EXEC -> "remote_exec"
        name in BASIC -> "basic"
        name in FILE -> "file"
        name in SEARCH -> "search"
        name in MULTIMODAL -> "multimodal"
        name in TODO -> "todo"
        name in MEMORY -> "memory"
        name in BUILD_EXTRA -> "build"
        name in DEP -> "dependency"
        name in GOAL -> "goal"
        name in PLUGIN -> "plugin"
        name in LOGDIFF -> "logdiff"

        name == "run_root" -> "root"
        name == "batch_execute" -> "batch"
        // tool_catalog（名字见 ToolCatalogIndex.CATALOG_TOOL）归 PTC 组：它只在 PTC 模式下
        // 有意义——非 PTC 时模型直接拿到全部签名，根本用不上按需取。
        // 与 run_code 同组是因为它就是 PTC 的配套件（入口 + 取签名），而不是某个能力域的工具。
        // 这里刻意**不复用** ToolCatalogIndex.CATALOG_TOOL 常量：那个常量在 core.prompt，
        // 而 core.prompt 已经依赖本文件，反向引用会成环（AGENTS.md §2.2）。
        // 一致性由 ToolGroupTest 的「常量与规则表同名」断言钉住。
        name == "run_code" || name == "tool_catalog" -> "ptc"
        // 终端环境自检，语义上属于终端而非搜索（catalog 里历史上放在搜索段）
        name == "proot_status" -> "terminal"

        else -> OTHER_ID
    }

    /**
     * 把 [tools] 切分成有序分组。
     *
     * @param includeEmpty 是否保留空组。默认 false（空组不显示，避免页面上一堆空标题）；
     *   传 true 便于单测断言「规则表本身没有写错的组 id」。
     */
    fun group(tools: List<ToolDef>, includeEmpty: Boolean = false): List<ToolGroup> {
        // 一次遍历分桶，保持组内原始顺序
        val buckets = LinkedHashMap<String, MutableList<ToolDef>>()
        for (t in tools) {
            buckets.getOrPut(groupIdOf(t.name)) { mutableListOf() }.add(t)
        }
        val out = ArrayList<ToolGroup>(META.size)
        for ((id, name, desc) in META) {
            val items = buckets[id] ?: continue
            if (items.isEmpty() && !includeEmpty) continue
            out += ToolGroup(id = id, name = name, description = desc, tools = items)
        }
        // 理论上不会走到这里（META 已含 OTHER_ID），但规则表被改动时留个安全网：
        // 宁可多显示一个组，也不能让工具凭空消失。
        buckets[OTHER_ID]?.let { items ->
            if (out.none { it.id == OTHER_ID } && (items.isNotEmpty() || includeEmpty)) {
                out += ToolGroup(OTHER_ID, "其它", "尚未归类的工具", items)
            }
        }
        return out
    }

    /**
     * 按工具名分组（[group] 的无依赖版本），返回 (组 id, 组内工具名) 列表。
     *
     * 存在的唯一理由是可测性：[group] 需要真实 ToolDef（进而需要 Context 构造 Toolbox），
     * 而分组规则本身只依赖名字。把规则与 ToolDef 解耦后，单测可以直接喂一串名字断言
     * 「每个工具都落到了预期的组、且没有工具被漏掉」。
     *
     * 与 [group] 共用同一份 [groupIdOf] 与 [META]，不存在两套规则漂移的可能。
     */
    fun groupNames(
        names: List<String>,
        includeEmpty: Boolean = false,
    ): List<Pair<String, List<String>>> {
        val buckets = LinkedHashMap<String, MutableList<String>>()
        for (n in names) buckets.getOrPut(groupIdOf(n)) { mutableListOf() }.add(n)
        val out = ArrayList<Pair<String, List<String>>>(META.size)
        for ((id, _, _) in META) {
            val items = buckets[id] ?: continue
            if (items.isEmpty() && !includeEmpty) continue
            out += id to items
        }
        return out
    }

    /** 全部组 id（供单测校验规则表完整性）。 */
    fun allGroupIds(): List<String> = META.map { it.first }

    /** 组标题（供 UI/单测展示；找不到返回 id 本身）。 */
    fun displayName(id: String): String =
        META.firstOrNull { it.first == id }?.second ?: id

    // ── 提示词分层：哪些工具直接平铺签名，哪些只进目录索引 ──────────────

    /**
     * 技能脚本工具的组 id。
     *
     * 单列一组的原因很实际：技能脚本工具由 [SkillManager] 按 skill.json **动态注册**，
     * rea-skill 一家就是 130 个、全部技能合计 170+，签名平铺会吃掉整个 SDK 段的一半预算。
     * 它们全都可预测地经 `tools.skill_<技能>_<脚本>` 调用，因此统一走 `tool_catalog` 按需取签名。
     */
    const val SKILL_SCRIPTS = "skillScripts"

    /**
     * 核心组：**每次会话都平铺签名**的工具组。
     *
     * 取值标准是「模型几乎每轮都可能要用、且不查目录就会做错事」：
     *  - file / search：读写改文件是主路径，参数猜错代价高（写错文件、覆盖内容）；
     *  - basic：ask_user / http_request / web_search，澄清与取信息的通用手段；
     *  - terminal：run_bash 系列，不平铺会让模型第一反应退回手写 PTY 协议；
     *  - agent：多 Agent 编排入口，签名含必填参数，缺了就无法委派。
     *
     * **刻意不含** browser / wechat / multimodal：这些领域模型知道工具名与大致用途，
     * 参数细节（tab 编号、ref 语义）本来就必须先看页面状态才知道，平铺纯属浪费预算。
     */
    val EAGER_GROUPS: Set<String> = setOf("file", "search", "basic", "terminal", "agent")

    /** 兜底组 id（技能脚本组的 id 不在 META 里，因为 UI 不需要单独展示它们）。 */
    private const val SKILL_PREFIX = "skill_"

    /**
     * 技能脚本工具判定：名字形如 `skill_<技能名>_<脚本名>`（SkillManager.scriptToolName 的格式）。
     *
     * 注意与 [groupIdOf] 的 `startsWith("skill_") -> "skill"` **刻意不冲突**：
     * 那个规则把 `skill_list` / `skill_info` 这类**技能管理工具**放进 UI 的「技能市场」组（合理），
     * 而这里要挑出的是「某个技能的脚本入口」，只能按 `skill_<技能>_` 这一段前缀 + 第三段存在来区分。
     * 两者判据不同是事实：前者按用途分组、后者按调用形态分层。
     */
    fun isSkillScriptTool(name: String): Boolean {
        if (!name.startsWith(SKILL_PREFIX)) return false
        // skill_list / skill_info / skill_install / skill_uninstall：技能管理工具，不是脚本入口。
        val rest = name.substring(SKILL_PREFIX.length)
        if (rest.isEmpty()) return false
        // 脚本入口形如 skill_rea_skill_analyze：去掉「skill_」后仍含 '_'，
        // 而四个管理工具名里没有下划线。用这个区分，避免维护一份管理工具名白名单。
        return '_' in rest
    }

    /**
     * 提示词分层判定：该工具的签名是否应当**直接平铺**进 SDK 段。
     *
     * 平铺条件：属于 [EAGER_GROUPS] 且不是技能脚本入口（技能脚本即便落在同名组也不平铺）。
     * 其余一律只出现在目录索引里，模型用 `tool_catalog` 按组/按名/按关键词取完整签名。
     *
     * @param name 工具名。
     */
/**
     * **会改变外部状态**的工具名（写类）。
     *
     * 用途只有一个：计划模式（只读）下把它们从工具面里剔掉，并在派发层拦住。
     * 这是**黑名单**而不是「只读白名单」——理由：白名单会静默漏掉新工具（新加一个读工具
     * 忘了登记，计划模式下模型就看不到它）；黑名单漏掉的是「本该拦却放过去」的那种，
     * 而派发层还有第二道闸兜着（见 AgentOrchestrator 的 planOnly 判定）。
     *
     * 收录标准：**跑一次就会让磁盘/仓库/外部服务发生变化**。
     * 刻意排除：read_file / list_files / grep / glob / search_files / read_image / get_block
     * / file_history / saf_list_roots / tool_catalog —— 它们只看不改。
     * 注意 run_code 与 run_bash 不在此列（它们本身不是功能性的"写"），
     * 所以它们单独归在 [PLAN_MODE_BLOCKED]。
     */
    val MUTATING_TOOLS: Set<String> = setOf(
        // 文件写
        "write_file", "edit_file", "multi_edit", "delete_file", "delete_range",
        "copy_file", "move_file", "undo_edit", "search_replace",
        // 待办与会话状态
        "todo_write", "add_todo", "update_todo", "delete_todo", "import_todos",
        // 记忆
        "mind_save", "mind_forget",
        // 团队任务板
        "team_task_create", "team_task_update",
        // 代码构建/执行（会落盘产物）
        "gradle_build", "gradle_test", "run_root",
    )

    /** 该工具名是否属于写类（计划模式下要拦）。技能脚本一律当写处理：它内部干什么不可知。 */
    fun isMutatingTool(name: String): Boolean =
        name in MUTATING_TOOLS || isSkillScriptTool(name)
    /**
     * 计划模式下要拦的**通用执行器**。
     *
     * 为什么不并进 [MUTATING_TOOLS]：那个名单的语义是「这个工具**就是**写工具」，
     * 而 run_bash 是通用执行器：读也能读、写也能写（一行 `echo > f` 就改了磁盘）。
     * 混在一起会让「计划模式下连 ls 都不能跑」—— 那不是只读，那是什么也做不成。
     *
     * ⚠️ **run_code 不在此列，也不能在**。PTC 下它是唯一入口（所有工具都在程序内调），
     * 剔它等于让计划态子 Agent 什么都做不了。它的门在**程序内那一层**（gateWithPlanOnly）。
     */
    val PLAN_MODE_BLOCKED: Set<String> = setOf("run_bash")

    /** 该工具名是否在计划模式下要拦（写类 + 通用执行器 + 派活）。 */
    fun isBlockedInPlanMode(name: String): Boolean =
        isMutatingTool(name) || name in PLAN_MODE_BLOCKED || name == "subagent" || name == "agent_workflow"

    fun isEagerForPrompt(name: String): Boolean =
        !isSkillScriptTool(name) &&
            // todo_write 是模型规划的主入口，必须直接看见签名：
            // 藏进「按需工具目录」的后果是模型根本不规划，直接一口气干完再补一句总结。
            // 只平铺它一个；四个细粒度待办工具仍留在目录里，需要时按需取。
            (groupIdOf(name) in EAGER_GROUPS || name == "todo_write")
}
