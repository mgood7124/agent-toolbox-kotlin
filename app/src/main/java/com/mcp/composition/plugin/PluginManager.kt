package com.mcp.composition.plugin

import android.content.Context
import com.mcp.LogStore
import com.mcp.executeBash
import com.mcp.skill.SkillDefinition
import com.mcp.toolbox.ToolDef
import java.io.File

/**
 * 插件的启用状态持久化（与技能开关同一套偏好存储，避免两处分叉）。
 *
 * ## 默认值是「禁用」
 *
 * dsh 的插件语义是「**只有真人点击才启用**」（plugin-recommendations 的 enable 卡片就是
 * 这条规则的实现）。插件能注册工具、能把内容喂进模型上下文，属于「会改变行为」的安装项，
 * 导入即生效等于让一个下载来的目录直接拿到工具面。因此用户目录插件默认 false，
 * 必须由用户在插件页确认后才置 true。
 *
 * 两个例外：
 *  - **内置插件**（assets 打包、随 APK 签名发布）默认启用，见 [PluginManager.isBuiltin]；
 *  - **老用户升级**：v1 的默认值是 true，直接改默认会让已装插件全部静默失效。
 *    [ensureV2Migration] 在首次扫描时把现存插件按旧默认写一次显式 true，之后照常。
 */
object PluginPrefs {
    private const val PREF_FILE = "plugin_prefs"
    private const val KEY_PREFIX = "plugin_enabled_"

    /** v1（默认启用）→ v2（默认禁用 + 需授权）的迁移标记。 */
    private const val KEY_MIGRATED_V2 = "plugin_prefs_v2_migrated"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun isEnabled(context: Context, pluginId: String, defaultEnabled: Boolean = false): Boolean =
        prefs(context).getBoolean(KEY_PREFIX + pluginId, defaultEnabled)

    fun setEnabled(context: Context, pluginId: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PREFIX + pluginId, enabled).apply()
    }

    fun remove(context: Context, pluginId: String) {
        prefs(context).edit().remove(KEY_PREFIX + pluginId).apply()
    }

    /**
     * 一次性迁移：把升级前已存在的插件按「旧默认启用」落成显式开关。
     *
     * 为什么不在 [isEnabled] 里按「有无记录」判断：那样只能区分「没点过」，
     * 分不出「升级前就装着」和「刚导入」——前者要保留启用，后者要等授权。
     * 用一次性标记把两种时间点分开，逻辑只有一条，且迁移后不再参与判定。
     *
     * @return 本次写入的插件数（仅日志用）
     */
    fun ensureV2Migration(context: Context, liveIds: Collection<String>): Int {
        val p = prefs(context)
        if (p.getBoolean(KEY_MIGRATED_V2, false)) return 0
        val editor = p.edit()
        var n = 0
        for (id in liveIds) {
            if (!p.contains(KEY_PREFIX + id)) {
                editor.putBoolean(KEY_PREFIX + id, true)
                n++
            }
        }
        editor.putBoolean(KEY_MIGRATED_V2, true)
        editor.apply()
        return n
    }

    /** 清理「没有对应插件目录」的开关键（与 SkillPreferences.pruneOrphans 同因）。 */
    fun pruneOrphans(context: Context, liveIds: Set<String>): Int {
        val p = prefs(context)
        val orphans = p.all.keys.filter { k ->
            k.startsWith(KEY_PREFIX) && k.removePrefix(KEY_PREFIX) !in liveIds
        }
        if (orphans.isEmpty()) return 0
        val editor = p.edit()
        orphans.forEach { editor.remove(it) }
        editor.apply()
        return orphans.size
    }
}

/**
 * 插件管理器 —— 扫描、加载、启停、卸载插件，产出可注册的 [ToolDef]。
 *
 * ## 与「技能」和「MCP」的关系
 *
 * 这个类**不重新实现**任何一条已有通道，只做编排：
 *  - dsh 包里的 skills/ 目录 → 交给 [SkillManager] 当普通技能加载（能力与执行通道完全复用）；
 *  - 能力声明里的 script 工具 → 复用 [PluginExecutor]（内部走 executeBash，与技能脚本同一条 PRoot 通道）；
 *  - 能力声明里的 mcp 工具 → 复用 mcp-bridge 的 McpClient；
 *  - 全部注册动作经由 [PluginRegistry]（单一门控与记账点）。
 *
 * ## 扫描来源
 *
 *  1. filesDir/plugins/&lt;id&gt;/          —— 用户导入的插件（SAF 目录导入，见 SkillManagementFragment）
 *  2. assets/plugins/&lt;id&gt;/           —— APK 内置插件（同一格式，只读、始终启用）
 *
 * 两者格式相同；用户目录同名覆盖内置。排序固定为**插件 id 字典序**，理由见 docs/plugin-system.md
 * 「加载顺序」一节：File.listFiles 的返回顺序在 ext4 上通常稳定但不保证，
 * 插件之间的覆盖/冲突判定必须是可复现的。
 */
class PluginManager(
    private val context: Context,
    private val registry: PluginRegistry,
    /**
     * 工具注册表。传了就支持 [PluginCapability.hooks]：插件可拦截已有工具的一次调用；
     * 不传（测试 / 无界面场景）时钩子静默跳过，工具注册照旧走 registry。
     */
    private val toolbox: com.mcp.toolbox.Toolbox? = null,
    /** 执行 bash 的通道，由组合根注入（默认 executeBash；测试可换）。 */
    private val bashRunner: (Context, String, Long) -> String = { c, script, timeout ->
        executeBash(c, script, timeoutSeconds = timeout)
    },
) {

    /** 已加载插件：id → bundle。 */
    private val loaded = LinkedHashMap<String, DshBundle>()
    private val loadStates = LinkedHashMap<String, PluginLoadStatus>()
    private val configSources = LinkedHashMap<String, PluginLayer>()
    private val configProvenance = LinkedHashMap<String, List<PluginConfigProvenance>>()
    private val compositionWarnings = LinkedHashMap<String, List<String>>()
    private val contentHashes = LinkedHashMap<String, String>()
    private val previousSources = LinkedHashMap<String, PluginLayer>()
    private val previousProvenance = LinkedHashMap<String, List<PluginConfigProvenance>>()
    private val previousCompositionWarnings = LinkedHashMap<String, List<String>>()
    /**
     * provides 编排器：**每个插件一个**（键为插件 id）。
     *
     * 为什么不能共用一个实例：它内部要保证「一次 activate 对应一份 undo」，
     * 两个插件先后启用时共用实例会互相覆盖撤销句柄（旧实现是实例字段 + 每次清空），
     * 表现为「插件停用了，它换上去的文件后端还留着」。
     * 按插件分桶之后，每个插件的激活/回滚各自独立，重入也能被各自检测到。
     */
    private val providesRegistrars = LinkedHashMap<String, PluginProvidesRegistrar>()

    /** 取（或建）某个插件专用的 provides 编排器。 */
    private fun providesRegistrarFor(id: String): PluginProvidesRegistrar =
        providesRegistrars.getOrPut(id) {
            PluginProvidesRegistrar(
                bashRunner = bashRunner,
                // 流式通道走**宿主自有**实现，不经 Seams.Shell ——
                // 那个键可能被别的插件接管，会让「插件的模型」经由「插件的 shell」执行。
                bashRunnerStream = { c, script, timeout, onLine ->
                    com.mcp.ProotEnvironment.execute(c, script, timeout, onLine)
                    Unit
                },
            )
        }

    fun loadStatus(id: String): PluginLoadStatus = loadStates[id] ?: PluginLoadStatus(PluginLoadState.DISCOVERED)

    /**
     * 构造即完成 v1 → v2 迁移。
     *
     * 为什么不能等到 [discoverAndLoad]：组合根里 `SkillRepository.discover()` 会**先于**
     * 插件扫描，而它按 `PluginPrefs` 判断插件技能是否可见。首次升级启动时 prefs 还是空的，
     * 迁移晚一步就会把老插件的技能正文判成「未启用」——表现为升级后 `/skill` 少了几条，
     * 重启一次才恢复。迁移放在构造里，任何读取启用状态的一方都晚于它。
     */
    init {
        runCatching { PluginPrefs.ensureV2Migration(context, scanPluginIds()) }
            .onFailure { e -> LogStore.w("PLUGIN", "插件开关迁移失败: " + e.message) }
    }

    /** 插件 id → 根目录（脚本 entry 的相对基准）。 */
    private val roots = LinkedHashMap<String, File>()

    /**
     * 当前**已启用**插件的面板声明（插件 id → 面板规格）。
     *
     * 只存声明不存视图：渲染由 UI 层按需拉取（见 PluginExecutor.renderPanel）。
     * 禁用立刻清空，聊天页据此撤掉卡片 —— 面板和工具、钩子共用同一道授权门控。
     */
    private val panelsByPlugin = LinkedHashMap<String, List<PluginUiSpec>>()

    /** 已启用插件的全部面板（顺序：插件字典序 + 声明顺序，保证每次渲染稳定）。 */
    fun activePanels(): List<Pair<String, PluginUiSpec>> =
        panelsByPlugin.entries.flatMap { (id, list) -> list.map { id to it } }

        /** 只看某个插槽的面板（页面入口用它筛自己要画的那一批）。 */
        fun panelsForSlot(slot: String): List<Pair<String, PluginUiSpec>> =
            activePanels().filter { it.second.slot == slot }

    /**
     * **已启用**插件的包信息（只读，给插件前端桥用）。
     *
     * ## 名字必须名副其实
     *
     * 旧实现 `loaded.values.toList()` 返回的是「磁盘上扫描到的全部插件」，**不看启用开关** ——
     * 注释写着「已启用」，代码给的是「已解析」。而 `loaded` 只在 uninstall 时才 remove，
     * 禁用（`setEnabled(id, false)`）不动它。
     *
     * 连锁后果（就是「插件关了 UI 还在」的完整链路）：
     *  1. 禁用插件 → preferences 写 false、工具注销、进程停掉，但 loaded 里仍留着它；
     *  2. `ChatBridge.clientBundles()` 遍历本函数 → 仍把它的包名下发给 WebView；
     *  3. 前端对账（pruneTo）看到这个包名还在清单里 → 判定它**活着** → 不卸载；
     *  4. 已经 eval 进页面的浮窗、槽位、style 原样留着 —— 用户看到「插件关了，界面还在」。
     *
     * 而且 `clientBundleCode()` 也走本函数，禁用后仍能取到代码：前端「补启」分支会把
     * 刚卸掉的插件重新 eval 回来。同一条根因的两个出口，必须在本函数一次堵死。
     *
     * 判据用 [isEnabled]（读持久化开关、内置插件默认开），与列表页 / 技能层同一个真源，
     * 不在这里另写一份 —— 两套判据必然漂移。
     */
    fun enabledBundles(): List<DshBundle> = loaded.values.filter { isEnabled(it.id) }

        /** 插件对外显示的名字：包名末段（`@acme/hello` → `hello`），空则回退 id。 */
        fun displayName(pluginId: String): String =
            pluginId.substringAfterLast('/').ifBlank { pluginId }

    /**
     * 拉一次面板数据并解析成渲染模型（null = 取数或解析失败，调用方显示错误占位）。
     *
     * 这一层负责把「插件 id + 面板 id」翻译成 executor 需要的参数，让 UI 层不必知道
     * 插件目录在哪、impl 怎么解析。live 数据每次都现拉，不缓存：面板本来就该显示当前状态。
     */
    suspend fun loadPanel(pluginId: String, panelId: String, press: PluginUiPress? = null): PluginUiPanel? {
        val (spec, root) = panelTarget(pluginId, panelId) ?: return null
        val servers = loaded[pluginId]?.mcpServers?.associateBy { it.id } ?: emptyMap()
        val impl = PluginImpl.fromJson(spec.impl, servers) ?: return null
        val raw = PluginExecutor.renderPanel(
            context = context,
            pluginId = pluginId,
            panelId = panelId,
            impl = impl,
            pluginRoot = root,
            runBash = { inv, timeout -> bashRunner(context, inv, timeout) },
            press = press,
        ) ?: return null
        return PluginUiParser.parse(raw)
    }

    /** 某插件当前暴露的面板数（插件页展示用）。 */
    fun panelCountFor(pluginId: String): Int = panelsByPlugin[pluginId]?.size ?: 0

    /** 取某块面板的取数方式与插件根目录；面板不存在返回 null。 */
    fun panelTarget(pluginId: String, panelId: String): Pair<PluginUiSpec, File>? {
        val spec = panelsByPlugin[pluginId]?.firstOrNull { it.id == panelId } ?: return null
        val root = roots[pluginId] ?: return null
        return spec to root
    }

    /**
     * 插件 id → 当前挂着的钩子数（详情页展示用）。
     *
     * 只留计数，不留撤销句柄：撤销动作已经挂进 [PluginRegistry] 的插件账本
     * （见 [registerHooks] 里的 `registry.addEffect`），禁用/卸载时随账本一起回放。
     * 以前这里存的是 `MutableList<() -> Unit>` —— 那就是「注册时还得记得注销」的第二份清单，
     * 忘了摘就是「插件已禁用，钩子还在拦截工具」。
     */
    private val hookCounts = LinkedHashMap<String, Int>()

    /** 插件 id → 由该插件注册的工具（用于详情页展示，注册簿里另有一份权威记账）。 */
    private val toolsByPlugin = LinkedHashMap<String, List<ToolDef>>()

    /** 所有已加载插件。 */
    fun allPlugins(): List<DshBundle> = loaded.values.toList()

    /** 按 id 取插件。 */
    fun getPlugin(id: String): DshBundle? = loaded[id]

    /** 当前是否启用（读持久化开关，内置插件默认开）。 */
    fun isEnabled(id: String): Boolean {
        val bundle = loaded[id] ?: return false
        return PluginPrefs.isEnabled(context, bundle.id, isBuiltin(id))
    }

    /**
     * 是否 APK 内置插件。
     *
     * 内置来源由 assets 解包到 `filesDir/plugins/.builtin/<目录>`，因此在磁盘上看起来
     * 和用户导入的一样。这个判据决定两件事：默认启用（随签名发布的可信内容）、
     * 不可卸载（删了下次启动会重新解包，只会让用户困惑）。
     */
    fun isBuiltin(id: String): Boolean = roots[id]?.parentFile?.name == BUILTIN_DIR

    /** 插件来源：`builtin` / `user`，用于列表与详情页展示。 */
    fun sourceOf(id: String): String = if (isBuiltin(id)) "builtin" else "user"

    /**
     * 某个插件**根目录**当前是否启用 —— 供技能层（`PluginSkillScope`）按目录判定。
     *
     * 为什么参数是目录而不是 id：技能扫描发生在插件 discover 之前（组合根先取
     * `skillSources()` 再 `discoverAndLoad()`），那时 `loaded` 还是空的，只能从目录反查。
     * 反查顺序：已加载插件的 roots → 目录里的 package.json → 目录名兜底。
     * 前两条覆盖了「包名 ≠ 目录名」的真实情况（dsh 包 id 是 @scope/name）。
     */
    fun isSkillDirEnabled(pluginDir: File): Boolean {
        val builtin = pluginDir.parentFile?.name == BUILTIN_DIR
        return PluginPrefs.isEnabled(context, idOfDir(pluginDir), builtin)
    }

    /**
     * 由插件**根目录**反查插件 id（包名）。
     *
     * 反查顺序：已加载插件的 roots → 目录里的 package.json → 目录名兜底。
     * 抽成独立函数是为了让「启用判定」与「细粒度开关判定」用**同一个 id 口径** ——
     * 两处各写一遍的话，一处用包名一处用目录名，用户关掉技能后看起来毫无效果。
     */
    private fun idOfDir(pluginDir: File): String {
        loaded.values.firstOrNull { roots[it.id]?.absolutePath == pluginDir.absolutePath }?.id
            ?.let { return it }
        return runCatching {
            File(pluginDir, "package.json").takeIf { it.isFile }
                ?.readText()?.let { DshBundle.fromJsonText(it, pluginDir.name)?.packageName }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: pluginDir.name
    }

    /**
     * 给系统提示词用的插件说明书（无启用插件时返回空串）。
     *
     * 为什么需要：插件工具名就是普通工具名，模型能调但不知道「它从哪来、这组能力
     * 整体是干什么的」。工具 description 只有一行，跨工具的约束（比如某个插件的所有
     * 工具都要求先 init）写不进去。这段按插件聚合，一个插件一行。
     *
     * 只列**已启用且真的注册了东西**的插件：禁用的插件不该在提示词里留下痕迹
     * （否则模型会去调一个不存在的工具）。
     */
    /** 只暴露已启用插件的独立提示词段；核心组合器负责 stable/volatile 分流。 */
        fun promptSections(): List<com.mcp.core.prompt.PluginPromptBinding.Section> =
            loaded.values.filter { isEnabled(it.id) }.flatMap { bundle ->
                // 两条来源合并：
                //  ① 能力声明里的 promptSections（JSON 写的）；
                //  ② dsh 插件**代码里**注册的 ctx.systemPrompt.section（以前这条完全没人取）。
                //
                // ② 的 stable 一律按 false（volatile）处理：它的 text 可能是函数、
                // 也可能读运行时数据，宿主无法保证逐字节稳定。放进易变段最多是缓存命中率低一点，
                // 放进稳定段则会让前缀缓存每轮失效 —— 后者代价大得多。
                val declared = bundle.capabilities.values.flatMap { capability ->
                    capability.promptSections.map { section ->
                        com.mcp.core.prompt.PluginPromptBinding.Section(
                            id = section.id,
                            order = section.order,
                            stable = section.stable,
                            title = section.title,
                            text = section.text,
                        )
                    }
                }
                val fromRuntime = DshRuntime.promptSectionsOf(bundle.id).map { s ->
                    com.mcp.core.prompt.PluginPromptBinding.Section(
                        id = s.name,
                        order = s.order,
                        stable = false,
                        title = s.name,
                        text = s.text,
                    )
                }
                val denied = PluginGranular.disabledOf(context, bundle.id)
                (declared + fromRuntime)
                    // 细粒度开关：提示词段也能单独关掉（关掉后模型看不到这段约定）。
                    // 过滤放在去重**之前**：否则被关掉的那一份仍会占用「首次出现」的位置，
                    // 让另一来源的同正文段被当成重复丢掉 —— 结果是「关了反而整段消失」。
                    .filter { PluginGranular.keyOf(PluginGranular.Kind.PROMPT, it.id) !in denied }
                    // 跨来源按**正文**去重：同一个插件常常两条路注册同一份正文
                    // （能力声明的 promptSections + 代码里的 ctx.systemPrompt.section），
                    // id 不同但 text 一字不差。直拼的后果是这份正文在请求里出现两次：
                    // 多付一份 token 之外，它一变化就会在中间劈开前缀，整段缓存作废
                    // （真机实测 20,969 字符的插件正文被注入两遍）。distinctBy 保留首次
                    // 出现，顺序与遍历顺序一致，同一份插件集渲染出的字节仍逐轮相同。
                    .distinctBy { it.text }
            }

        fun promptSection(): String {
        val rows = mutableListOf<String>()
        // 顺序必须稳定：这段会进 system（DeepSeek 链）或易变段（OpenAI 链），
        // loaded 是扫描/加载序，插件重载或并发装配后可能变 —— 缓存按前缀匹配，
        // 一排顺序抖动就会让整段失效（易变段则会凭空多出一条新消息）。
        for (bundle in loaded.values.sortedBy { it.id }) {
            if (!isEnabled(bundle.id)) continue
            val denied = PluginGranular.disabledOf(context, bundle.id)
            val toolNames = PluginGranular.filterNames(
                registry.toolNamesFor(bundle.id), denied, PluginGranular.Kind.TOOL,
            ).sorted()
            val skills = PluginGranular.filterNames(
                bundle.skillDirs, denied, PluginGranular.Kind.SKILL,
            ).sorted()
            val mcp = PluginGranular.filterNames(
                bundle.mcpServers.map { it.label.ifBlank { it.id } }, denied, PluginGranular.Kind.MCP,
            ).sorted()
            // 插件自带的使用说明：即使没声明任何工具 / 技能 / MCP，只要有它就该露一行 ——
            // 那正是「这组约定本身」有价值的情形（例如一个纯数据插件只靠说明约束用法）。
            val notes = promptNotesOf(bundle)
            if (toolNames.isEmpty() && skills.isEmpty() && mcp.isEmpty() && notes.isEmpty()) continue
            val parts = mutableListOf<String>()
            if (toolNames.isNotEmpty()) parts.add("工具：" + toolNames.joinToString("、"))
            if (skills.isNotEmpty()) parts.add("技能：" + skills.joinToString("、"))
            if (mcp.isNotEmpty()) parts.add("MCP：" + mcp.joinToString("、"))
            val summary = bundle.description.trim().ifBlank { "（未填写说明）" }
            rows.add("- " + bundle.id + "：" + summary + " —— " + parts.joinToString("；"))
            // 说明文字**紧贴在该插件那一行下面**，并缩进两格：
            //  - 贴着走，模型才分得清「这段约定属于哪个插件」（多插件时尤其重要）；
            //  - 缩进让它与下一条插件项在格式上区分开，不会被当成另一个插件。
            if (notes.isNotEmpty()) {
                rows.add(notes.lineSequence().joinToString("\n") { "  " + it })
            }
        }
        if (rows.isEmpty()) return ""
        return "## 已启用的插件\n" +
            "以下能力由本机插件提供（已通过用户授权）。它们是普通工具 / 技能，按需直接使用；" +
            "插件之间可能互相独立，不要假设某个插件的约定适用于另一个。\n\n" +
            rows.joinToString("\n")
    }

    /**
     * 取某个插件在能力声明里写的「使用说明」合集（多模块去重、按声明顺序拼）。
     *
     * 为什么把这么点逻辑单独抽出来：它同时被提示词注入与详情页展示用到，
     * 两处各写一遍必然漂移（详情页显示有、提示词里没有，或反过来）。
     */
    fun promptNotesOf(bundle: DshBundle): String =
        bundle.capabilities.values
            .map { it.prompt.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n\n")
            .trim()

    /**
     * 插件 id → 插件根目录。
     *
     * 必须由管理器给出，**不要用 `filesDir/plugins/<id>` 自己拼**：dsh 包的 id 来自
     * package.json 的 name（如 `@acme/dsh-auto-review`），而目录名通常只是
     * `dsh-auto-review` —— 两者不相等。模型从 list_plugins 拿到的是包名，
     * 按包名拼路径会找不到目录（早期 write_plugin_file 就踩了这个坑）。
     *
     * 内置插件解包后同样是**真目录**（脚本要能执行、能力声明要能列举），但它是 APK 的
     * 只读副本：写进去下次启动会被版本同步覆盖。判断能否写入必须用 [isBuiltin]，
     * **不要用 `isDirectory`** —— 那对内置插件也返回 true。
     */
    fun rootOf(id: String): File? = roots[id]

    /**
     * 当前**已启用**插件的根目录（技能清单快照 `.cache/skills.json` 的落点）。
     *
     * 为什么不直接遍历 [allPlugins] 让调用方自己 filter：`roots` 里装着「扫到但没启用」
     * 的插件，无脑遍历会把快照写进禁用插件的目录 —— 插件页显示已停用，脚本却还能读到一份
     * 「新鲜的」技能清单，排查时会误以为它仍在工作。判断集中在管理器里，调用方不用记这条。
     */
    fun enabledRoots(): List<File> = loaded.keys.filter { isEnabled(it) }.mapNotNull { roots[it] }

    /** 某个插件贡献的工具定义（未启用时为空）。 */
    fun toolsOf(id: String): List<ToolDef> = toolsByPlugin[id] ?: emptyList()

    /**
     * 只扫「有哪些插件 id」—— 供迁移使用，不解析 patch、不构造工具。
     *
     * 与 [discoverAndLoad] 的区别是它容忍一切失败（读坏了就当目录名），
     * 因为迁移只需要一个 id 集合，不该被一个畸形插件拖住。
     */
    private fun scanPluginIds(): List<String> {
        val root = File(context.filesDir, "plugins")
        val dirs = mutableListOf<File>()
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.let { dirs.addAll(it) }
        File(root, BUILTIN_DIR).listFiles()?.filter { it.isDirectory }?.let { dirs.addAll(it) }
        return dirs.map { dir ->
            runCatching {
                File(dir, "package.json").takeIf { it.isFile }?.readText()
                    ?.let { DshBundle.fromJsonText(it, dir.name)?.packageName }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: dir.name
        }
    }

    /**
     * 扫描并加载全部插件。
     *
     * **必须能在主线程调用**（组合根 r1 的既有约束：以前技能依赖安装放在这里导致首启黑屏）。
     * 因此本方法只做文件读取与工具定义构造 —— 不执行任何脚本、不装任何依赖。
     */
    fun discoverAndLoad() {
        performLoad(changedOnly = false)
    }

    private fun performLoad(changedOnly: Boolean) {
        // 账本一起释放：钩子与面板的撤销动作都在里面（见 [registerHooks] / [collectPanels]），
        // 这里不再手写 unregisterHooks。顺序要在「清本地表」之前 —— unregisterAll 会触发
        // 注册表的卸载收尾回调（重建会话桶 / 广播工具清单），那一刻工具面应当是干净的。
        if (!changedOnly) {
            registry.unregisterAll()
            hookCounts.clear()
        }
        previousSources.clear(); previousSources.putAll(configSources)
        previousProvenance.clear(); previousProvenance.putAll(configProvenance)
        previousCompositionWarnings.clear(); previousCompositionWarnings.putAll(compositionWarnings)
        val previousBundles = loaded.toMap()
        val previousStates = loadStates.toMap()
        val previousTools = toolsByPlugin.toMap()
        // 面板表本身也要清：账本里的撤销动作是按插件 id 删表项的，
        // 但 loaded 会被重填，残留的表项属于「上一轮扫描」的旧快照。
        panelsByPlugin.clear()
        loaded.clear()
        roots.clear()
        toolsByPlugin.clear()
        loadStates.clear()
        configSources.clear()
        configProvenance.clear()
        compositionWarnings.clear()
        val previousHashes = contentHashes.toMap()
        contentHashes.clear()
        val changedIds = linkedSetOf<String>()

        val userRoot = File(context.filesDir, "plugins")
        val dirs = mutableListOf<Pair<File, Boolean>>()   // dir to isBuiltin
        // 用户目录（优先级高）。跳过 .builtin（内置解包区）与其它隐藏目录，
        // 否则内置插件会被当作用户插件扫两遍、或把误建的临时目录当插件加载。
        userRoot.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.forEach { dirs.add(it to false) }

        // assets 内置：同名跳过。此前只是把 `File(userRoot, name)` 塞进列表当作占位，
        // 但那个目录并不存在 —— 结果内置插件的 cordis.patch.yml 能经 assets 兜底读到，
        // 能力声明与脚本却全部读不到（capDir.isDirectory 恒 false）。
        // 现在先解包到 .builtin/<name>，之后一切按普通目录走，脚本也能真正执行。
        val assetNames = runCatching { context.assets.list("plugins")?.toList() ?: emptyList() }.getOrNull()
            ?: emptyList()
        for (name in assetNames) {
            if (dirs.any { it.first.name == name }) continue
            val extracted = runCatching { syncBuiltin(name, userRoot) }
                .onFailure { e -> LogStore.w("PLUGIN", "内置插件 " + name + " 解包失败: " + e.message) }
                .getOrNull()
            if (extracted != null) dirs.add(extracted to true)
        }

        // 排序：按目录名（= 默认插件 id）字典序，保证加载与冲突判定可复现。
        dirs.sortBy { it.first.name }

        // 先全部读出来，才能做「老用户升级」的那次迁移（需要知道现存插件的 id）。
        val discovered = dirs.mapNotNull { (dir, builtin) ->
            val scanId = runCatching { File(dir, "package.json").takeIf { it.isFile }?.readText()
                ?.let { DshBundle.fromJsonText(it, dir.name)?.id } }.getOrNull() ?: dir.name
            val scanHash = runCatching { directoryHash(dir, scanId) }.getOrDefault("")
            if (changedOnly && previousHashes[scanId] == scanHash) {
                previousBundles[scanId]?.let { bundle ->
                    contentHashes[scanId] = previousHashes.getValue(scanId)
                    configSources[scanId] = previousSources[scanId] ?: if (builtin) PluginLayer.BUILTIN else PluginLayer.USER
                    previousProvenance[scanId]?.let { configProvenance[scanId] = it }
                    previousCompositionWarnings[scanId]?.let { compositionWarnings[scanId] = it }
                    return@mapNotNull Triple(bundle, dir, builtin)
                }
            }
            val bundle = runCatching { loadOne(dir, builtin) }
                .onFailure { e -> LogStore.w("PLUGIN", "插件目录 " + dir.name + " 加载失败: " + e.message) }
                .getOrNull() ?: return@mapNotNull null
            val hash = runCatching { directoryHash(dir, bundle.id) }.getOrDefault("")
            contentHashes[bundle.id] = hash
            if (previousHashes[bundle.id] != hash) changedIds.add(bundle.id)
            Triple(bundle, dir, builtin)
        }
        changedIds.addAll(previousHashes.keys - contentHashes.keys)
        lastReloadedIds = changedIds
        LogStore.i("PLUGIN", "按内容差异重载插件: " + changedIds.sorted())
        // 已消失的插件（目录被删 / 改名）必须在这里显式释放账本。
        //
        // 为什么不能等下次 unregisterAll：差异重载（changedOnly）刻意**不**清空整个注册表，
        // 只处理变化项。而 discovered 只含「现在还在的插件」，被删掉的那个根本不在循环里，
        // 于是它的工具 / 钩子 / provides 撤销动作一直挂在注册表上 —— 真机现场：
        // 手动删掉插件目录再重扫，文件工具仍报「插件文件系统暂不可用」，
        // 因为那个已不存在的插件还占着 fs 接缝。
        //
        // 顺序在「注册现有插件」之前：先把旧账结掉，避免同名新插件撞上旧构建的残留。
        // 只在差异重载时做：全量重载已经走过 unregisterAll，账本早就空了，
        // 再 unregister 一次虽然幂等，但会多触发一轮卸载收尾（技能重扫 + 协议广播）。
        val vanished = if (changedOnly) previousHashes.keys - contentHashes.keys else emptySet()
        for (goneId in vanished) {
            runCatching { registry.unregister(goneId) }
                .onFailure { e -> LogStore.w("PLUGIN", "已消失插件 " + goneId + " 撤销失败: " + e.message) }
        }
        LogStore.i("PLUGIN", "已消失插件已撤销: " + vanished.sorted())

        val migrated = PluginPrefs.ensureV2Migration(context, discovered.map { it.first.id })
        if (migrated > 0) LogStore.i("PLUGIN", "已迁移 " + migrated + " 个既有插件为显式启用（v1 默认值）")

        var toolCount = 0
        for ((bundle, dir, builtin) in discovered) {
            loaded[bundle.id] = bundle
            roots[bundle.id] = dir
            loadStates[bundle.id] = PluginLoadStatus(PluginLoadState.DISCOVERED)
            if (changedOnly && bundle.id !in changedIds) {
                toolsByPlugin[bundle.id] = previousTools[bundle.id].orEmpty()
                loadStates[bundle.id] = previousStates[bundle.id] ?: loadStates.getValue(bundle.id)
                continue
            }
            if (changedOnly) registry.unregister(bundle.id)
            // 用户目录默认禁用：导入一个目录不等于授权它注册工具（见 PluginPrefs 注释）。
            if (!PluginPrefs.isEnabled(context, bundle.id, builtin)) {
                LogStore.d("PLUGIN", "插件 " + bundle.id + " 未启用（等待用户授权），跳过注册")
                loadStates[bundle.id] = PluginLoadStatus(PluginLoadState.DISABLED)
                continue
            }
            val defs = runCatching { buildTools(bundle, dir) }
                .onFailure { e -> registry.recordError(bundle.id, "构造工具失败: " + (e.message ?: "未知")) }
                .getOrDefault(emptyList())
            toolsByPlugin[bundle.id] = defs
            toolCount += registry.register(bundle.id, defs)
            registerHooks(bundle, dir)
            collectPanels(bundle)
            activateProvides(bundle.id, dir, bundle.capabilities.values.flatMap { it.provides })
            registerPresets(bundle.id, dir, bundle.capabilities.values.flatMap { it.presets })
        }

        val pruned = PluginPrefs.pruneOrphans(context, loaded.keys) +
            PluginGranular.pruneOrphans(context, loaded.keys)
        if (pruned > 0) LogStore.i("PLUGIN", "已清理 " + pruned + " 条无对应插件的开关记录")
        LogStore.i(
            "PLUGIN",
            "插件系统初始化完成：已加载 " + loaded.size + " 个插件，注册 " + toolCount + " 个工具: " + loaded.keys
        )
    }

    /** 重扫（导入 / 删除 / 手动改目录后调用）。 */
    fun reloadAll() {
        reloadChanged()
    }

    fun sourceLayerOf(id: String): PluginLayer = configSources[id] ?: if (isBuiltin(id)) PluginLayer.BUILTIN else PluginLayer.USER

    /**
     * 手动重载只重新激活内容发生变化的插件。Android FileObserver 对 SAF / 部分文件系统
     * 的 CLOSE_WRITE 并不可靠，因此采用任务允许的降级：以整目录 SHA-256 判断变化。
     */
    fun reloadChanged(): Set<String> {
        performLoad(changedOnly = true)
        return lastReloadedIds.toSet()
    }

    @Volatile private var lastReloadedIds: Set<String> = emptySet()

    fun currentComposition(registryErrors: (String) -> String?): String =
        PluginCompositionPreview.render(loaded.values.toList(), configSources, configProvenance,
            compositionWarnings, ::isEnabled, { toolsByPlugin[it]?.size ?: 0 }, registryErrors)

    private fun directoryHash(dir: File, pluginId: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun walk(file: File) {
            if (file.isDirectory) {
                file.listFiles()?.sortedBy { it.name }?.forEach {
                    // 技能清单快照（.cache/）是宿主写的派生数据，generatedAt 每次都不同；
                    // 算进哈希会让该插件被永久判成「内容已变化」，每次 reloadChanged() 都重新激活一遍。
                    if (it.name == PluginSkillSnapshot.CACHE_DIR) return@forEach
                    walk(it)
                }
            } else if (file.isFile) {
                digest.update(file.relativeTo(dir).path.toByteArray())
                file.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
                }
            }
        }
        walk(dir)
        val overlayRoot = File(context.filesDir, "plugins-overlay")
        File(overlayRoot, "cordis.patch.yml").takeIf { it.isFile }?.let { file ->
            digest.update(file.name.toByteArray()); digest.update(file.readBytes())
        }
        overlayRoot.listFiles()?.filter { it.isDirectory && (it.name == pluginId || it.name == dir.name) }
            ?.sortedBy { it.name }?.forEach { walk(it) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 启用/禁用插件：禁用时注销其全部工具，启用时重新构造并注册。 */
    fun setEnabled(id: String, enabled: Boolean): Boolean {
        val bundle = loaded[id] ?: return false
        PluginPrefs.setEnabled(context, id, enabled)
        // 插件自带 skills/ 的开关要跟着插件走。
        //
        // 现状是「两套开关互不知情」：插件启用只写 plugin_enabled_*，技能开关仍是默认 false，
        // 于是用户装了带 23 个技能的红队插件、插件显示已启用，
        // 而 `/skill redteam-active-scan` 直接被拒「该技能已在设置中禁用」。
        // 技术上他能去技能页一个个打开，但那 23 个开关与「启用这个插件」是同一个意图 ——
        // 让用户猜「还要再开 23 个开关」不是设计，是漏接。
        //
        // 方向刻意是**单向**的：
        //  启用插件 → 一并启用它附带的技能（用户的意图是「我要用这个插件」）；
        //  禁用插件 → **不动**技能开关。
        // 后者不动的理由：技能页可以单独关掉某个技能来精细控制，
        // 若禁用插件时把它们的开关全写成 false，用户重新启用插件后
        // 那些「他之前特意关掉的」技能会全部复活，反而更意外。
        // 清掉的那一半由 isSkillDirEnabled 负责 —— 插件禁用后整个 skills 目录不再可见，
        // 技能根本不会出现在清单里，开关值留着也无害（下次启用时仍是用户上次的选择）。
        if (enabled) enableBundledSkills(id)
        if (enabled) {
            val root = roots[id] ?: return false
            val defs = runCatching { buildTools(bundle, root) }.getOrDefault(emptyList())
            toolsByPlugin[id] = defs
            registry.register(id, defs)
            registerHooks(bundle, root)
            collectPanels(bundle)
            activateProvides(id, root, bundle.capabilities.values.flatMap { it.provides })
            registerPresets(id, root, bundle.capabilities.values.flatMap { it.presets })
        } else {
            loadStates[id] = PluginLoadStatus(PluginLoadState.DISABLED)
            // 一次 release 就够：工具、钩子、面板的撤销动作都在同一个账本里
            // （以前这三件事分三处手写，漏一处就留幽灵）。
            registry.unregister(id)
            // dsh 桥的进程不归账本管（一个插件多个工具共用一条进程），要单独停。
            // 不停的话禁用之后 Node 与 PRoot 两层进程还在跑，用户以为「已经关掉了」。
            runCatching { DshRuntime.release(id) }
        }
        LogStore.i("PLUGIN", "插件 " + (if (enabled) "启用" else "禁用") + "：" + id)
        return true
    }

    /**
     * 启用插件时，把它 `skills/` 下的技能一并打开。
     *
     * 只写持久化开关，**不在这里装工具** —— 技能工具的重扫由调用方（ToolRuntime）在
     * 插件拓扑变化后统一执行（见 publishPluginTopology）。这里顺手装一次反而会与那次重扫打架。
     */
    private fun enableBundledSkills(pluginId: String) {
        val root = roots[pluginId] ?: return
        val skillsDir = File(root, "skills")
        if (!skillsDir.isDirectory) return
        val dirs = skillsDir.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.isEmpty()) return
        var n = 0
        for (dir in dirs) {
            // 技能名以 skill.json 的 name 为准，缺失时退回目录名（与 SkillManager 同口径）。
            val name = runCatching { skillNameOf(dir) }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: dir.name
            if (!com.mcp.core.skill.SkillPreferences.isEnabled(context, name)) {
                com.mcp.core.skill.SkillPreferences.setEnabled(context, name, true)
                n++
            }
        }
        if (n > 0) LogStore.i("PLUGIN", "插件 " + pluginId + " 启用时一并打开了 " + n + " 个附带技能")
    }

    /** 读一个技能目录声明的名字（skill.json 的 name），任何异常都返回空串由调用方兜底。 */
    private fun skillNameOf(dir: File): String {
        val f = File(dir, "skill.json")
        if (!f.isFile) return ""
        val json = com.mcp.serialization.McpJson.parseToJsonElement(f.readText())
        val obj = json as? kotlinx.serialization.json.JsonObject ?: return ""
        return (obj["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
    }

    /**
     * 注册插件自带的预设（`presets/<id>.json`，与 assets/presets 同一格式）。
     *
     * 只读 id 列表来自能力声明的 `presets[]`；预设本体是插件目录里的 JSON 文件，直接复用
     * [com.mcp.preset.Preset] 的反序列化 —— 不在一份能力声明里把 Preset 的字段再定义一遍。
     *
     * 三条纪律：
     *  - **强制 `plugin.` 前缀**：预设能改系统提示词与工具白名单，不能允许插件顶掉内建预设。
     *    缺前缀的只跳过并记一条错误，**不阻断插件加载**（越界的一个 id 不值得废掉整包工具）；
     *  - **声明是契约**：文件里的 `id` 只是副本，一律以能力声明里的 id 为准；
     *  - **撤销走账本**：登记到 [PluginRegistry.addEffect]，禁用/卸载时随 [PluginRegistry.unregister]
     *    一起回放。不另写一套撤销逻辑（否则禁用插件后预设还在，用户选中就炸）。
     */
    private fun registerPresets(id: String, root: File, specs: List<String>) {
        if (specs.isEmpty()) return
        val dir = File(root, "presets")
        val prefix = com.mcp.preset.PresetManager.PLUGIN_PREFIX
        val registered = mutableListOf<String>()
        for (raw in specs) {
            val pid = raw.trim()
            if (!pid.startsWith(prefix)) {
                registry.recordError(id, "预设 " + pid + " 缺少 " + prefix + " 前缀，已跳过")
                continue
            }
            val short = pid.removePrefix(prefix)
            // 两种写法都收：presets/plugin.redteam.json 与 presets/redteam.json。
            val file = listOf(File(dir, pid + ".json"), File(dir, short + ".json"))
                .firstOrNull { it.isFile }
            if (file == null) {
                registry.recordError(id, "预设 " + pid + " 缺少文件 presets/" + pid + ".json")
                continue
            }
            val parsed = runCatching {
                com.mcp.serialization.McpJson.decodeFromString<com.mcp.preset.Preset>(file.readText())
            }.getOrNull()
            if (parsed == null) {
                registry.recordError(id, "预设 " + pid + " 的 JSON 解析失败：" + file.name)
                continue
            }
            // canonicalized()：与 loadFromDir 同口径，预设里写的旧工具名归一到当前名字。
            if (com.mcp.preset.PresetManager.registerPlugin(parsed.canonicalized().copy(id = pid))) {
                registered.add(pid)
            }
        }
        if (registered.isEmpty()) return
        val snapshot = registered.toList()
        registry.addEffect(id) {
            for (pid in snapshot) {
                com.mcp.preset.PresetManager.unregister(pid)
                // 用户偏好里若还指着被撤掉的预设，清掉 = 回落默认。
                // 不清的话设置页会继续显示一个已不存在的预设名，点进去什么都选不上。
                // 已打开会话里缓存的 Preset 对象不在这里动（那是 PresetRuntime 的职责，
                // 它每次切换都走 PresetManager.get，取不到即按「全量模式」处理，不会抛）。
                if (com.mcp.preset.PresetPrefs.selected(context) == pid) {
                    com.mcp.preset.PresetPrefs.select(context, null)
                }
            }
        }
        LogStore.i("PLUGIN", "插件 " + id + " 注册 " + snapshot.size + " 个预设: " + snapshot)
    }

    private fun activateProvides(id: String, root: File, specs: List<PluginProvideSpec>) {
        val (status, undo) = providesRegistrarFor(id).activate(context, id, root, specs)
        loadStates[id] = status
        undo?.let { registry.addEffect(id, it) }
        if (status.state == PluginLoadState.FAILED) registry.recordError(id, status.error ?: "provides 注册失败")
    }

    /**
     * 卸载插件：注销工具 + 删插件目录 + 清开关。
     *
     * 内置插件**不可卸载**（返回 false，UI 会退化成「只允许禁用」）：它是 APK 的一部分，
     * 删掉下次启动又会解包出来，只会让用户觉得「卸载没生效」。要让它消失只有禁用。
     *
     * 删除范围严格限制在 `filesDir/plugins/<目录>` 这一层：roots 里只有用户目录满足
     * `parentFile.name == "plugins"`；内置在 `.builtin` 下，已被前置判据挡掉。
     */
    fun uninstall(id: String): Boolean {
        val bundle = loaded[id] ?: return false
        if (isBuiltin(id)) {
            LogStore.w("PLUGIN", "内置插件不可卸载（请改用禁用）：" + id)
            return false
        }
        // 同 [setEnabled]：账本一次释放，工具 / 钩子 / 面板一起撤，不再逐类手写。
        registry.unregister(bundle.id)
        // dsh 插件桥的进程要在卸载时停掉：它不被账本管（一个插件可能注册 6 个工具、共用一条进程），
        // 留着会一直占着 Node 与 PRoot 两层内存，而且下次重装会撞上「上一个进程还占着目录」。
        runCatching { DshRuntime.release(bundle.id) }
        PluginPrefs.remove(context, bundle.id)
        // 细粒度开关一起清：重装是一个新来源，不该继承上一次的逐项选择
        //（与 provides 授权同一个语义，见下面那段注释）。
        PluginGranular.clear(context, bundle.id)
        // 授权随卸载一起清：重装是一个新来源，应当重新征求同意，不能继承上一次的允许。
        // 禁用则**保留**授权（[setEnabled] 里不动它）：用户只是想先关掉，
        // 每次开回来都要再点一遍同意，会把「暂时停用」变成一件很烦的事。
        PluginProvidesGrant.clear(context, bundle.id)
        val root = roots[id]
        if (root != null && root.parentFile?.name == "plugins") {
            runCatching { root.deleteRecursively() }
                .onFailure { e -> LogStore.w("PLUGIN", "删除插件目录失败: " + e.message) }
        }
        loaded.remove(id)
        roots.remove(id)
        toolsByPlugin.remove(id)
        LogStore.i("PLUGIN", "插件已卸载：" + id)
        return true
    }

    // ───────────────────────────── 细粒度开关 ─────────────────────────────

    /**
     * 列出某插件**全部**可单独开关的项（不看当前开关状态，UI 要画完整清单）。
     *
     * 覆盖六类：工具 / 技能 / MCP / 面板 / 钩子 / 提示词段。清单只从**声明**推导，
     * 不读注册结果 —— 关掉的那一项已经不在 Toolbox 里了，从注册表反推就再也列不出来，
     * 用户也就永远打不开它。
     *
     * 顺序固定（按 [PluginGranular.Kind] 声明序、类内按声明序），每次重建 UI 都一样。
     */
    fun granularItems(bundle: DshBundle): List<PluginGranular.Item> {
        val disabledEntryIds = bundle.patch.entries.filter { it.disabledOnAndroid() }.map { it.id }.toSet()
        val out = LinkedHashMap<String, PluginGranular.Item>()
        fun put(kind: PluginGranular.Kind, name: String, detail: String = "") {
            if (name.isBlank()) return
            val key = PluginGranular.keyOf(kind, name)
            if (out.containsKey(key)) return
            out[key] = PluginGranular.Item(kind, name, detail)
        }
        for (cap in bundle.capabilities.values) {
            if (cap.targetId in disabledEntryIds || cap.targetName in disabledEntryIds) continue
            for (spec in cap.tools) put(PluginGranular.Kind.TOOL, PluginRegistry.sanitizeToolName(spec.name))
            for (spec in cap.ui) put(PluginGranular.Kind.PANEL, spec.id) // 面板：id 是唯一标识
            for ((idx, spec) in cap.hooks.withIndex()) {
                put(PluginGranular.Kind.HOOK, spec.stage + "#" + idx, spec.stage)
            }
            for (section in cap.promptSections) put(PluginGranular.Kind.PROMPT, section.id, section.title)
        }
        for (dir in bundle.skillDirs) put(PluginGranular.Kind.SKILL, dir)
        for (server in bundle.mcpServers) put(PluginGranular.Kind.MCP, server.id, server.label.ifBlank { server.id })
        return out.values.toList()
    }

    /** 某插件当前被单独关掉的项数（列表页一行摘要用）。 */
    fun disabledItemCount(pluginId: String): Int = PluginGranular.disabledOf(context, pluginId).size

    // ───────────────────────────── UI 面板 ─────────────────────────────

    /**
     * 收集插件声明的面板（只收声明，不做渲染）。
     *
     * 门控与工具/钩子一致：模块在 Android 上被禁用就整块跳过；impl 无法识别也跳过，
     * 并把原因记进插件详情（`issues` 之外的单条错误），免得用户以为「面板没生效」。
     */
    private fun collectPanels(bundle: DshBundle) {
        val disabledEntryIds = bundle.patch.entries.filter { it.disabledOnAndroid() }.map { it.id }.toSet()
        val servers = bundle.mcpServers.associateBy { it.id }
        val list = mutableListOf<PluginUiSpec>()
        for (cap in bundle.capabilities.values) {
            if (cap.targetId in disabledEntryIds || cap.targetName in disabledEntryIds) continue
            for (spec in cap.ui) {
                if (!PluginGranular.isAllowed(context, bundle.id, PluginGranular.Kind.PANEL, spec.id)) {
                    LogStore.d("PLUGIN", "跳过已单独关闭的面板 " + spec.id + "（插件 " + bundle.id + "）")
                    continue
                }
                val impl = PluginImpl.fromJson(spec.impl, servers)
                if (impl == null) {
                    registry.recordError(bundle.id, "面板 " + spec.id + " 的取数方式无法识别（需 script / mcp / static）")
                    continue
                }
                list.add(spec)
            }
        }
        if (list.isEmpty()) {
            panelsByPlugin.remove(bundle.id)
            return
        }
        val had = panelsByPlugin.containsKey(bundle.id)
        panelsByPlugin[bundle.id] = list
        // 面板也是副作用：撤销动作挂进插件账本，禁用 / 卸载 / 重扫时随 release 一起撤。
        // 以前是三处手写 remove（禁用 / 卸载 / 重扫），漏一处的表现是「插件已禁用，
        // 聊天页还挂着一块取数必失败的空面板」。
        // had 判断防重复登记：启用→禁用→启用每轮回放一次就够了，不必每次收集都挂一条。
        if (!had) registry.addEffect(bundle.id) { panelsByPlugin.remove(bundle.id) }
    }

    // ───────────────────────────── 钩子 ─────────────────────────────


    /**
     * 把插件的能力声明里的 `hooks[]` 挂到 [toolbox] 上。
     *
     * 三处门控与工具注册保持一致（任何一条不满足就不挂）：
     *  1) 没传 toolbox（无界面/测试场景）；
     *  2) 对应模块在 Android 上被判禁用（patch 条目的 !!js 平台判定）；
     *  3) impl 无法识别（kind 不是 script / mcp / static）。
     *
     * 重复调用是安全的：已经挂过就跳过（见下面的 hookCounts 判断），避免热重载时钩子翻倍。
     */
    private fun registerHooks(bundle: DshBundle, root: File) {
        val box = toolbox ?: return
        // 已经挂过就不再挂第二次：钩子是**按次**挂到 toolbox 上的，重复启用会让同一个脚本
        // 在一次工具调用里跑两遍（改写型钩子还会叠着改参数）。
        // 真正的「重挂」只发生在账本被释放之后（禁用→启用、卸载重装、重扫），
        // 那几处都会先把 hookCounts 清掉，所以这里用存在性判断就够。
        if (hookCounts.containsKey(bundle.id)) return
        val disabledEntryIds = bundle.patch.entries.filter { it.disabledOnAndroid() }.map { it.id }.toSet()
        val servers = bundle.mcpServers.associateBy { it.id }
        val undos = mutableListOf<() -> Unit>()
        for (cap in bundle.capabilities.values) {
            if (cap.targetId in disabledEntryIds || cap.targetName in disabledEntryIds) continue
            for ((hookIdx, spec) in cap.hooks.withIndex()) {
                // 钩子按「阶段 + 声明序号」标识：同一阶段可以挂多个，stage 单独不唯一。
                val hookKey = spec.stage + "#" + hookIdx
                if (!PluginGranular.isAllowed(context, bundle.id, PluginGranular.Kind.HOOK, hookKey)) {
                    LogStore.d("PLUGIN", "跳过已单独关闭的钩子 " + hookKey + "（插件 " + bundle.id + "）")
                    continue
                }
                val impl = PluginImpl.fromJson(spec.impl, servers)
                if (impl == null) {
                    registry.recordError(bundle.id, "钩子 " + spec.stage + " 的执行方式无法识别（需 script / mcp / static）")
                    continue
                }
                val hook = runCatching {
                    PluginExecutor.buildHook(
                        context = context,
                        pluginId = bundle.id,
                        spec = spec,
                        impl = impl,
                        pluginRoot = root,
                        runBash = { inv, timeout -> bashRunner(context, inv, timeout) },
                    )
                }.onFailure { e ->
                    registry.recordError(bundle.id, "构造钩子失败: " + (e.message ?: "未知"))
                }.getOrNull() ?: continue
                undos.add(box.addBeforeCallHook(hook))
            }
        }
        if (undos.isNotEmpty()) {
            // 撤销动作直接挂进插件账本：禁用 / 卸载 / 重扫时由 registry.unregister 回放，
            // 不必再维护一份 hookUndos 清单（旧做法就是忘了摘钩子的根源）。
            registry.addEffect(bundle.id) { undos.forEach { runCatching { it() } } }
            hookCounts[bundle.id] = undos.size
            LogStore.i("PLUGIN", "插件 " + bundle.id + " 挂载 " + undos.size + " 个工具调用钩子")
        }
    }


    /** 某插件当前挂着的钩子数（插件详情页展示用）。 */
    fun hookCountFor(pluginId: String): Int = hookCounts[pluginId] ?: 0

    // ───────────────────────────── 加载 ─────────────────────────────

    /** 读一个插件目录，产出 [DshBundle]。任何格式问题都进 issues，不抛。 */
    private fun loadOne(dir: File, builtin: Boolean): DshBundle? {
        val pkgJson = readText(dir, "package.json", builtin)
        val manifest = if (pkgJson != null) {
            DshBundle.fromJsonText(pkgJson, dir.name) ?: return null
        } else {
            // 没有 package.json：也允许「纯 plugin.json」的简化插件包（自写插件不需要 npm 外壳）。
            DshBundle(packageName = dir.name)
        }
        val patchFile = manifest.patchFile.ifBlank { "cordis.patch.yml" }
        val patchText = readText(dir, patchFile.removePrefix("./"), builtin)

        // 能力声明：plugins 目录下的 JSON
        val capTexts = LinkedHashMap<String, String>()
        val capDir = File(dir, "plugins")
        if (capDir.isDirectory) {
            capDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.sortedBy { it.name }
                ?.forEach { f ->
                    runCatching { capTexts[f.name] = f.readText() }
                }
        }

        // 原样 skill 目录：skills/<name>/
        val skillDirs = File(dir, "skills").listFiles()?.filter { it.isDirectory }?.map { it.name }
            ?.sorted() ?: emptyList()

        // mcp.json
        val servers = readText(dir, "mcp.json", builtin)?.let { PluginMcpConfig.parse(it) } ?: emptyList()

        var merged = DshBundle.merge(manifest, patchText, capTexts, skillDirs, servers)
        // 第三层：filesDir/plugins-overlay/<任意目录>/cordis.patch.yml。按条目 id 定位，
        // 后层替换整个 PluginEntry；尤其不能用 config + oldConfig 做逐字段合并。
        val overlayRoot = File(context.filesDir, "plugins-overlay")
        val matchingOverlayDirs = overlayRoot.listFiles()?.filter {
            it.isDirectory && (it.name == dir.name || it.name == merged.id || it.name == manifest.packageName)
        }.orEmpty().sortedBy { it.name }
        val overlayTexts = (listOf(overlayRoot) + matchingOverlayDirs).mapNotNull { dir ->
                File(dir, "cordis.patch.yml").takeIf { it.isFile }?.let { f ->
                    runCatching { f.readText() }.onFailure { e ->
                        registry.recordError(merged.id, "覆盖层 " + dir.name + " 读取失败: " + e.message)
                    }.getOrNull()
                }
            } ?: emptyList()
        if (overlayTexts.isNotEmpty()) {
            val composition = PluginConfigurationTree.resolve(
                listOf((if (builtin) PluginLayer.BUILTIN else PluginLayer.USER) to merged.patch) +
                    overlayTexts.map { PluginLayer.OVERLAY to CordisPatch.parse(it) }
            )
            configProvenance[merged.id] = composition.provenance
            compositionWarnings[merged.id] = composition.warnings
            merged = merged.copy(patch = composition.patch)
        } else {
            configProvenance[merged.id] = merged.patch.entries.map {
                PluginConfigProvenance(it.id, if (builtin) PluginLayer.BUILTIN else PluginLayer.USER, config = it.config)
            }
            compositionWarnings[merged.id] = emptyList()
        }
        configSources[merged.id] = if (overlayTexts.isNotEmpty() && merged.patch.entries.any { e ->
            configProvenance[merged.id]?.firstOrNull { it.entryId == e.id }?.source == PluginLayer.OVERLAY
        }) PluginLayer.OVERLAY else if (builtin) PluginLayer.BUILTIN else PluginLayer.USER
        LogStore.d(
            "PLUGIN",
            "插件已加载: " + merged.id + " entries=" + merged.patch.entries.size +
                " caps=" + merged.capabilities.size + " skills=" + skillDirs.size +
                " builtin=" + builtin
        )
        return merged
    }

    /** 读插件目录里的文本文件。内置插件已解包到 .builtin，这里仍保留 assets 兜底。 */
    private fun readText(dir: File, relative: String, builtin: Boolean): String? {
        val f = File(dir, relative)
        if (f.isFile) return runCatching { f.readText() }.getOrNull()
        if (builtin) {
            val assetPath = "plugins/" + dir.name + "/" + relative
            return runCatching { context.assets.open(assetPath).use { it.bufferedReader().readText() } }
                .getOrNull()
        }
        return null
    }

    /**
     * 把 APK 内置插件解包到 `filesDir/plugins/.builtin/<name>`，返回目录。
     *
     * 必须是「真目录」而不是 assets 虚拟路径：能力声明要按目录列举、脚本要按文件读出来
     * 交给解释器，这两件事都没法对 AssetManager 做。版本没变时跳过（以 package.json 的
     * version 为标记；缺版本号则「已存在就不动」，避免每次启动重写）。
     */
    private fun syncBuiltin(name: String, userRoot: File): File? {
        val target = File(File(userRoot, BUILTIN_DIR), name)
        val version = readAssetText("plugins/" + name + "/package.json")
            ?.let { DshBundle.fromJsonText(it)?.version }
            ?.trim()
            .orEmpty()
        val marker = File(target, MARKER_FILE)
        val synced = if (marker.isFile) runCatching { marker.readText().trim() }.getOrNull() ?: "" else ""
        val hasFiles = target.isDirectory && (target.listFiles()?.any { it.name != MARKER_FILE } == true)
        if (hasFiles && (version.isEmpty() || synced == version)) return target

        if (target.exists()) target.deleteRecursively()
        if (!target.mkdirs() && !target.isDirectory) return null
        val copied = copyAssetDir("plugins/" + name, target)
        if (!copied) {
            target.deleteRecursively()
            return null
        }
        runCatching { marker.writeText(version) }
        LogStore.i("PLUGIN", "已解包内置插件 " + name + "（版本 " + version.ifBlank { "未知" } + "）")
        return target
    }

    /** 递归复制 assets 子目录；返回是否至少写入成功一个文件。 */
    private fun copyAssetDir(assetPath: String, dest: File): Boolean {
        val children = runCatching { context.assets.list(assetPath)?.toList() ?: emptyList() }
            .getOrNull().orEmpty()
        if (children.isEmpty()) {
            // list 为空 = 这是一个文件（AssetManager 的约定）。
            val bytes = runCatching { context.assets.open(assetPath).use { it.readBytes() } }.getOrNull()
                ?: return false
            return runCatching {
                dest.parentFile?.mkdirs()
                dest.outputStream().use { it.write(bytes) }
                true
            }.getOrDefault(false)
        }
        var any = false
        for (child in children) {
            val sub = File(dest, child)
            if (copyAssetDir(assetPath + "/" + child, sub)) any = true
        }
        return any
    }

    private fun readAssetText(path: String): String? = runCatching {
        context.assets.open(path).use { it.bufferedReader().readText() }
    }.getOrNull()

    /**
     * 把一个插件的能力声明全部落成 [ToolDef]。
     *
     * 注意这里的**门控**（三道，缺一不可）：
     *  1. 条目在 patch 里被平台判定为禁用（[CordisPatch.PluginEntry.disabledOnAndroid]）→ 跳过；
     *  2. 条目被判定为不可移植（CLIENT_UI / HOST_MODIFICATION）→ 跳过；
     *  3. 工具开关与预设白名单 → 由 [PluginRegistry.register] 统一处理。
     * 前两道是插件**自身**的可行性，第三道是**用户/预设**的可见性，不能合并（合并后详情页无从解释）。
     */
    private fun buildTools(bundle: DshBundle, root: File): List<ToolDef> {
        val disabledEntryIds = bundle.patch.entries
            .filter { it.disabledOnAndroid() }
            .map { it.id }
            .toSet()
        val servers = bundle.mcpServers.associateBy { it.id }
        val out = mutableListOf<ToolDef>()
        for (cap in bundle.capabilities.values) {
            if (cap.targetId in disabledEntryIds || cap.targetName in disabledEntryIds) {
                LogStore.d("PLUGIN", "跳过禁用模块 " + cap.targetId + " 的能力声明")
                continue
            }
            for (spec in cap.tools) {
                val impl = PluginImpl.fromJson(spec.impl, servers)
                if (impl == null) {
                    registry.recordError(
                        bundle.id,
                        "工具 " + spec.name + " 的执行方式无法识别（impl.kind 需为 script / mcp / static）"
                    )
                    continue
                }
                val name = PluginRegistry.sanitizeToolName(spec.name)
                // 细粒度开关：整插件启用之后，单个工具仍可关（见 PluginGranular）。
                // 放在构造之前：关掉的工具不该执行 build（脚本类会做文件检查，白跑）。
                if (!PluginGranular.isAllowed(context, bundle.id, PluginGranular.Kind.TOOL, name)) {
                    LogStore.d("PLUGIN", "跳过已单独关闭的插件工具 " + name + "（插件 " + bundle.id + "）")
                    continue
                }
                val def = runCatching {
                    PluginExecutor.build(
                        context = context,
                        pluginId = bundle.id,
                        toolName = name,
                        spec = spec,
                        impl = impl,
                        pluginRoot = root,
                        runBash = { inv, timeout -> bashRunner(context, inv, timeout) },
                    )
                }.onFailure { e ->
                    registry.recordError(bundle.id, "构造工具 " + name + " 失败: " + (e.message ?: "未知"))
                }.getOrNull()
                if (def != null) out.add(def)
            }
        }
        // ── 真·dsh 插件：把它的 lib/index.js 交给 Node 垫片跑起来，借用它的工具 ──
        //
        // 与上面那套「能力声明」是**两条独立的路**：能力声明是手写的 JSON（脚本 / MCP / 常量），
        // 这里是原封不动加载真实的 dsh 包。后者失败绝不能连累前者，所以整段包在 runCatching 里，
        // 失败只记日志、返回空。
        //
        // 放在最后：手写能力声明的工具体验更好（签名是我们自己的 DSL），优先注册它。
        if (DshRuntime.isDshModule(root)) {
            // 失败原因写进注册表：用户与模型都能从 list_plugins 看到「为什么 0 个工具」，
            // 而不是只看到一句「已启用、注册工具数 0」。
            registry.clearError(bundle.id)
            out.addAll(
                DshRuntime.toolsFor(
                    context = context,
                    pluginId = bundle.id,
                    root = root,
                    sessionProvider = { com.mcp.ptc.currentSessionId() },
                    onError = { msg -> registry.recordError(bundle.id, msg) },
                ),
            )
        }
        return out
    }

    /**
     * 供 [SkillManager] 使用的技能来源列表 —— **按目录扫描，不看 discoverAndLoad 的结果**。
     *
     * 为什么必须是「按目录、不依赖已加载状态」：组合根的顺序是
     *   1. 建 PluginManager → 2. 取 skillSources() 交给 SkillManager → 3. SkillManager.discoverAndLoad()
     * 也就是技能加载**发生在**插件 discover 之前。这里若读 [loaded]，插件附带的技能会全部漏掉
     * （第一次启动必定漏，第二次才会「莫名好了」——典型的初始化顺序依赖 bug）。
     * 因此直接从 filesDir/plugins/<id>/skills 扫。
     */
    fun skillSources(): List<com.mcp.skill.SkillSource> {
        val userRoot = File(context.filesDir, "plugins")
        val pluginRoots = mutableListOf<File>()
        userRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.let { pluginRoots.addAll(it) }
        // 内置插件也要贡献技能（它们解包在 .builtin 下，是普通目录）。
        File(userRoot, BUILTIN_DIR).listFiles()?.filter { it.isDirectory }?.let { pluginRoots.addAll(it) }
        return pluginRoots.sortedBy { it.name }
            // 禁用插件不贡献技能工具：否则「插件已禁用、脚本还能被模型调」。
            .filter { isSkillDirEnabled(it) }
            .mapNotNull { dir ->
                val skillsDir = File(dir, "skills")
                if (!skillsDir.isDirectory) null
                else PluginSkillSource(
                    id = "plugin:" + dir.name,
                    skillsRoot = skillsDir,
                    // 细粒度开关按**插件 id** 存（不是目录名）：dsh 包的 id 是 @scope/name，
                    // 与目录名不等，用目录名查会永远查不到用户的选择。
                    allowed = { skillDir ->
                        PluginGranular.isAllowed(
                            context, idOfDir(dir), PluginGranular.Kind.SKILL, skillDir,
                        )
                    },
                )
            }
    }

    companion object {
        /** 内置插件的解包目录（位于 filesDir/plugins 下，以点开头避免被用户目录扫描重复收）。 */
        const val BUILTIN_DIR = ".builtin"

        /** 记录内置插件解包时的版本，用于「版本没变就跳过重写」。 */
        private const val MARKER_FILE = ".asset-version"
    }
}

/** mcp.json 解析：支持 {"servers":[{id,url,token}]} 或直接 [ {…} ] 两种写法。 */
object PluginMcpConfig {
    fun parse(text: String): List<PluginMcpServer> {
        val root = runCatching { com.mcp.serialization.McpJson.parseToJsonElement(text) }.getOrNull()
            ?: return emptyList()
        val array = runCatching { root as kotlinx.serialization.json.JsonArray }.getOrNull()
            ?: runCatching {
                (root as kotlinx.serialization.json.JsonObject)["servers"] as kotlinx.serialization.json.JsonArray
            }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<PluginMcpServer>()
        for (el in array) {
            val obj = runCatching { el as kotlinx.serialization.json.JsonObject }.getOrNull() ?: continue
            fun str(k: String): String = runCatching {
                (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
            }.getOrDefault("")
            fun bool(k: String): Boolean = runCatching {
                (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBoolean() ?: false
            }.getOrDefault(false)
            val url = str("url")
            if (url.isBlank()) continue
            out.add(
                PluginMcpServer(
                    id = str("id").ifBlank { url.substringAfterLast('/') },
                    url = url,
                    token = str("token"),
                    trustSelfSigned = bool("trustSelfSigned"),
                    label = str("label"),
                )
            )
        }
        return out
    }
}

/** 供 [PluginManager] 复用的技能定义桥接：把插件 skills/ 目录喂给现有 SkillManager。 */
object PluginSkillBridge {
    /** 从插件附带的 skill.json 构造 [SkillDefinition]（目录名作为技能名兜底）。 */
    fun readDefinition(dir: File): SkillDefinition? {
        val meta = File(dir, "skill.json")
        if (!meta.isFile) {
            return SkillDefinition(name = dir.name, source = "plugin/" + dir.name, dirName = dir.name)
        }
        return runCatching {
            SkillDefinition.fromJsonObject(org.json.JSONObject(meta.readText()))
        }.getOrNull()
    }
}
