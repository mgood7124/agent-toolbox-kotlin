package com.mcp.composition.plugin

import android.content.Context
import com.mcp.LogStore
import com.mcp.ToolPrefs
import com.mcp.core.service.DisposableBag
import com.mcp.preset.PresetRuntime
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.Toolbox

/**
 * 插件工具的门控：工具开关 ∩ 预设白名单。
 *
 * 依据：docs/plugin-refactor/02-seams.md §2.2 —— 消费方只声明「我要什么」，不问「谁给的、怎么给的」。
 *
 * 为什么抽成接口，而不是在注册表里直接调 [ToolPrefs] / [PresetRuntime]：
 *  - 注册表要在 JVM 单测里直接跑（没有 SharedPreferences，也不该为了判一个工具名去起整套
 *    PresetRuntime）；抽出来后测试注入假门控即可，而**产品的判定仍然只有一份实现**（[AndroidPluginToolGate]）；
 *  - 「怎么判」与「判完怎么记账」是两件事。前者随产品策略变（以后可能加插件级总开关），
 *    后者才是本类的全部职责。混在一起时，加一条策略就要动注册与回滚逻辑。
 */
interface PluginToolGate {
    /** 工具总开关（[ToolPrefs]）。 */
    fun toolEnabled(toolName: String): Boolean

    /** 当前预设是否允许（[PresetRuntime.current] 为 null 表示全量模式 = 全允许）。 */
    fun presetAllows(toolName: String): Boolean
}

/** 生产实现：每次现取、不缓存 —— 用户在工具页 / 预设页拨一下开关，下一次判定就得看到。 */
class AndroidPluginToolGate(private val context: Context) : PluginToolGate {
    override fun toolEnabled(toolName: String): Boolean = ToolPrefs.isEnabled(context, toolName)

    override fun presetAllows(toolName: String): Boolean {
        val preset = PresetRuntime.current ?: return true
        return preset.allows(toolName)
    }
}

/**
 * 插件注册表 —— 插件工具**唯一的注册/注销出口**。
 *
 * ## 为什么必须有这一层
 *
 * 仓库里已经有两条「向 Toolbox 贡献工具」的通道：技能脚本（SkillManager）与远程 MCP
 * （McpRemoteRegistry）。再开一条插件通道时，最危险的做法是让它各自往 toolbox 里塞工具：
 *  - 卸载时漏注销 → 模型仍能看到、调用时报 unknown tool；
 *  - 预设白名单（[PresetRuntime]）与工具开关（[ToolPrefs]）需要各自再实现一遍 → 必然漂移；
 *  - 会话桶（[com.mcp.composition.SessionToolboxes]）重建时不知道该跟随谁。
 *
 * 因此这里统一做三件事：
 *  1. **记账**：每个插件一份 [DisposableBag]，注册即 add(撤销动作)，
 *     禁用 / 卸载 / 重扫 = release()（依据 docs/plugin-refactor/01-cordis-kernel.md §1.4、§2.2：
 *     「注册即登记 disposer，卸载即逆序回放」）；
 *  2. **门控**：注册前同时过 [PluginToolGate]（ToolPrefs ∩ 预设白名单），
 *     与技能、MCP 的行为保持一致（单一事实源）；
 *  3. **重建**：本类只管全局 [Toolbox]；会话桶与协议层广播由调用方经 [onDeactivated] 接上。
 *     为什么不放在这里：注册表不知道「现在有哪些会话」，贸然广播会让纯解析测试
 *     依赖整套运行时；把副作用留在编排层，注册表保持可单测。
 *
 * ## 记账为什么换成 DisposableBag（改之前的样子）
 *
 * 旧实现用三个手写 map 记账：registeredByPlugin（已注册工具）、declaredByPlugin（声明过的工具）、
 * loadErrors（错误）。前两个的每一次写入都要求「加注册点时**同时**记得加注销点」——
 * 钩子在 PluginManager 里另有一份 hookUndos，面板靠三处手写 panelsByPlugin.remove。
 * 漏一处就是幽灵工具：插件禁用了，模型那边还在、调用报 unknown tool，用户以为开关没生效。
 * 现在撤销动作只有一条通道（[PluginState.effects]），加注册点不需要再记得注销 ——
 * 补上 add 就自动被 release 回放。
 *
 * 留下的两份「map」都不是副作用，各有理由：
 *  - [loadErrors]：诊断信息（详情页要展示），没有「撤销」可言；
 *  - [PluginState.live]：工具名 → 定义，用于**展示与冲突判定**。
 *    它的撤销不是「遍历这张表逐条删」，而是账本里那条读表的一次性动作，
 *    所以重新注册（预设重扫补回）不需要换账本、也不会顺手把钩子和面板拆掉。
 *
 * ⚠️ 与 McpRemoteRegistry 的差别：那个是「远程服务器」专用且自带网络刷新；这里是
 * 「本地插件包」通用层，不持有网络状态，也不做定时探测。
 */
class PluginRegistry(

    /** 全局工具注册表。插件工具只进这一个表（会话桶是它的快照，见 SessionToolboxes）。 */
    private val toolbox: Toolbox,

    /** 门控。生产实现见 [AndroidPluginToolGate]；测试注入假实现。 */
    private val gate: PluginToolGate,
) {

    /**
     * 组合根入口：门控读真实的工具开关与预设白名单。
     *
     * 保留这个二参构造，是为了调用方（[com.mcp.composition.ToolRuntimeFactory]）不必知道门控的存在。
     */
    constructor(context: Context, toolbox: Toolbox) : this(toolbox, AndroidPluginToolGate(context))

    /**
     * 卸载收尾回调（组合根注入）：**本插件的工具已经离开 toolbox 之后**调用，
     * 用来让技能清单、会话桶与协议层跟上。
     *
     * 为什么是可变字段而不是构造参数：回调里要重扫技能（SkillManager），而技能管理器必须
     * 先拿到本注册表（`extraSources` 要读插件 skills 目录）才能建出来 —— 顺序上绕不开，
     * 只能等它建完之后回填。
     *
     * 为什么必须「撤完之后」再调：会话桶是按工具箱**快照**重建的，先广播等于照着旧快照
     * 重建一次、随后再建一次（用户看到闪一下又变回去）。这也是它不能直接塞进
     * [DisposableBag] 的原因 —— bag 是逆序回放，后登记的收尾会**最先**跑。
     */
    var onDeactivated: (String) -> Unit = {}

    /** 插件 id → 该插件当前这一轮激活的全部东西。 */
    private val states = LinkedHashMap<String, PluginState>()

    /** 插件 id → 加载错误（详情页展示）。诊断信息，不是副作用，所以留在这里。 */
    private val loadErrors = LinkedHashMap<String, String>()

    /**
     * 是否正处在「批量注销」里（[unregisterAll]）。
     *
     * 批量注销（重扫前）不逐条触发 [onDeactivated]：调用方（`rescanPlugins`）本来就会在末尾
     * 广播一次，逐条触发会让每个已加载插件的会话桶连着重建 N 次。
     */
    private var releasingAll = false

    /**
     * 该插件当前是否处于**激活态**（有账本）。
     *
     * 编排层用它做「重复启用 = no-op」的 guard：钩子是按次挂到 toolbox 上的，
     * 同一个插件被启用两次就会挂两份，调用时同一个脚本跑两遍（还会把参数改写两次）。
     */
    fun hasState(pluginId: String): Boolean = states.containsKey(pluginId)

    /** 已注册的插件工具总数（诊断用）。 */
    fun registeredCount(): Int = states.values.sumOf { it.live.size }

    /** 某个插件当前注册了几个工具。 */
    fun toolCountFor(pluginId: String): Int = states[pluginId]?.live?.size ?: 0

    /** 某个插件注册了哪些工具名（顺序即注册顺序，便于诊断）。 */
    fun toolNamesFor(pluginId: String): List<String> = states[pluginId]?.live?.keys?.toList() ?: emptyList()

    /** 已注册工具名总表（冲突诊断 / 测试用）。 */
    fun allRegisteredNames(): List<String> = states.values.flatMap { s -> s.live.keys.toList() }

    /** 读取某个插件的加载错误（无则 null）。 */
    fun lastErrorFor(pluginId: String): String? = loadErrors[pluginId]

    /** 记录一次加载失败（不抛，详情页与日志可见）。 */
    fun recordError(pluginId: String, message: String) {
        loadErrors[pluginId] = message
        LogStore.w("PLUGIN", "插件 " + pluginId + " 加载失败：" + message)
    }

    /** 清空错误记录（插件重装成功后调用）。 */
    fun clearError(pluginId: String) {
        loadErrors.remove(pluginId)
    }

    /**
     * 把一条撤销动作挂进某个插件的账本（没有账本就现建一个 —— 只登记了面板 / 钩子、
     * 一个工具都没注册成功的插件也要能撤）。
     *
     *
     * 给 [PluginManager] 这类「也在为插件做副作用」的编排方用：钩子挂进 toolbox、面板声明进内存表，
     * 撤销动作照样只写一份，禁用/卸载时随 [unregister] 一起回放。
     *
     * 顺序：先登记的**后**撤销（逆序）。因此工具（最先登记）永远最后撤，钩子 / 面板这些
     * 依赖工具存在的东西先撤 —— 与构造顺序相反。
     *
     * @throws IllegalStateException 该插件已注销（账本已释放）：说明调用方拿着过期引用，
     *         这份撤销动作永远不会被执行（资源泄漏）。宁可当场炸掉，见 [DisposableBag] 的类注释。
     */
    fun addEffect(pluginId: String, disposer: () -> Unit) {
        stateOf(pluginId).effects.add(disposer)
    }

    /**
     * 注册一个插件的全部工具。
     *
     * 与旧实现的两处差别（都在下面写明，改回去之前请先读）：
     *  - **幂等**：重复注册以本次 defs 为准（重新扫描插件目录不留旧工具）；
     *  - **失败不丢旧**：本次一个都落不成（全部同名冲突）时保留原有注册。
     *    旧实现一上来就 unregister，冲突跳过之后旧工具已经没了 ——
     *    表现为「重扫一次插件，插件工具凭空消失」，而详情页还在报加载错误，
     *    用户只会觉得插件坏了。见 docs/plugin-refactor/01-cordis-kernel.md 表第 19 条。
     *
     * @return 实际注册的工具数（被门控过滤掉的不计）
     */
    fun register(pluginId: String, defs: List<ToolDef>): Int {
        val state = stateOf(pluginId)
        // 先记账再门控：被白名单/开关临时挡掉的工具也要记住，
        // 否则「极简模式启动 → 切回完整模式」时它们永远回不来（见 reregisterAll）。
        state.declared = defs
        return applyTools(state, defs, keepOnConflict = true)
    }

    /**
     * 把已声明的插件工具**重新落回 Toolbox**（不重扫目录、不重建定义）。
     *
     * 为什么必须有它：预设切换 / 刷新工具走 [com.mcp.preset.PresetRuntime.applyToolFilter]，
     * 那一步会先清空整个 Toolbox，然后只补回三类来源 —— catalog 内置工具、技能脚本
     * （rescanSkills）、远程 MCP（reregisterFromCache）—— **插件不在其中**。
     * 于是「启动即应用预设」或用户切一次模式，插件工具就从 Toolbox 里消失：
     * 账上还在（list_plugins 照样报 N 个已注册），模型却调不到（PTC 下 tools.xxx 直接 undefined），
     * 排查极费劲。
     *
     * 门控与 [register] 完全一致，但 keepOnConflict=false：这是「按新的预设/开关重算一遍
     * 可见集合」，旧的必须撤干净 —— 否则白名单收紧之后，越界的工具还留在 Toolbox 里。
     *
     * 不碰钩子与面板：它们在同一条账本里，但工具撤销是**一条**读 [PluginState.live] 的闭包
     * （见 [ensureToolUndo]），所以这里只改表内容、账本不换、钩子与面板原样保留。
     *
     * @return 全部插件当前**在 Toolbox 里的工具总数**（不是本次新增数）——
     *         与旧实现不同：旧实现统计「本次新落进几个」，于是「账上全在、只补回 0 个」
     *         也报 0，日志里看不出到底是没插件还是都已经在。总数口径能直接对上 registeredCount()。
     */
    fun reregisterAll(): Int {
        if (states.isEmpty()) return 0
        for (state in states.values.toList()) {
            if (state.declared.isEmpty()) continue
            applyTools(state, state.declared, keepOnConflict = false)
        }
        val n = registeredCount()
        LogStore.i("PLUGIN", "插件工具重新落回 Toolbox：当前共 " + n + " 个")
        return n
    }

    /**
     * 注销一个插件的全部工具 —— 也就是**释放它的账本**。
     *
     * 声明随之一起丢弃：注销的语义是「这个插件的工具不该再出现」，留着声明会让 [reregisterAll]
     * 在下次预设重扫时把它复活（禁用/卸载后又冒出来）。
     *
     * @return 撤销的工具数
     */
    fun unregister(pluginId: String): Int {
        val state = states.remove(pluginId)
        if (state == null) {
            // 没有账本也要跑收尾：插件可能只登记了面板 / 钩子，或者压根没注册成功，
            // 但「它已经不再生效」这个事实必须让技能清单、会话桶与协议层知道。
            notifyDeactivated(pluginId)
            return 0
        }
        // live 的条数要在 release 之前读：撤销动作里会把表清空。
        val n = state.live.size
        // DisposableBag 在某个 disposer 抛错时会**跑完其余项**再抛聚合异常（见它的类注释）。
        // 这里仍然吞掉：注销是收尾动作，一次失败不能拦住后面的广播。
        runCatching { state.effects.release() }
            .onFailure { e ->
                LogStore.e("PLUGIN", "插件 " + pluginId + " 撤销副作用时出错（其余项已执行）: " + e.message)
            }
        notifyDeactivated(pluginId)
        return n
    }

    /** 注销全部插件工具（重扫前调用）。 */
    fun unregisterAll(): Int {
        if (states.isEmpty()) return 0
        val prev = releasingAll
        releasingAll = true
        try {
            var n = 0
            for (id in states.keys.toList()) n += unregister(id)
            return n
        } finally {
            releasingAll = prev
        }
    }

    // ───────────────────────────── 内部：注册与撤销 ─────────────────────────────

    /**
     * 一个插件**一次激活**留下的全部东西。
     *
     * 生命周期：第一次 [register] / [addEffect] 时建出来，[unregister] 时整体丢弃
     * （账本随之释放；之后再 add 会被 [DisposableBag] 拒绝 —— 这正是我们要的：
     * 拿着已注销插件的 state 继续注册属于编程错误，静默接受只会把泄漏藏起来）。
     */
    private class PluginState(val id: String) {

        /** 撤销动作账本。label 用插件 id，日志里能直接看出是谁没撤干净。 */
        val effects = DisposableBag("plugin:" + id)

        /**
         * 当前**应当在** Toolbox 里的工具（工具名 → 定义）。
         *
         * 它是账本里那条撤销动作的「操作数」：撤销时遍历这张表的**当前**内容去 toolbox 里删，
         * 所以重新注册只要改这张表，不必换账本。同时也是展示层的数据源
         * （详情页、系统提示词里的「工具：a、b」）。
         */
        val live = LinkedHashMap<String, ToolDef>()

        /** 该插件声明过的全部工具（含当时被门控挡掉的），供 [reregisterAll] 用。 */
        var declared: List<ToolDef> = emptyList()

        /** 工具撤销动作是否已装进账本（每份账本只装一条，见 [ensureToolUndo]）。 */
        var toolUndoInstalled = false
    }

    private fun stateOf(pluginId: String): PluginState =
        states.getOrPut(pluginId) { PluginState(pluginId) }

    /**
     * 把某个插件的工具集合切到「本次该生效的那一批」。
     *
     * 三步，顺序不能变：
     *  1. **门控**（工具开关 ∩ 预设白名单）——先算。它是「用户让不让看见」，
     *     不算完就分不清「一个都没成」是被开关挡掉（合法）还是全撞名（异常）；
     *  2. **冲突校验**：同名工具已存在且**不是本插件自己当前的实现** → 跳过并记错误。
     *     不覆盖是刻意的（docs/plugin-system.md §3）：静默覆盖会让「内置工具突然行为变了」，
     *     排查成本极高。校验时把「自己现在占着这个名字」排除掉，否则重新注册会把自己判成冲突；
     *  3. **切换**：先摘旧的、再落新的，最后确保账本里有那条撤销动作。
     *     切换之前不做任何破坏，所以前面任何一步提前返回都不会留下半截状态。
     *
     * @param keepOnConflict 门控放行了、但全部栽在同名冲突上时，是否保留原有注册（见 [register]）
     */
    private fun applyTools(state: PluginState, defs: List<ToolDef>, keepOnConflict: Boolean): Int {
        val gated = ArrayList<ToolDef>(defs.size)
        for (def in defs) {
            val skip = when {
                !gate.toolEnabled(def.name) -> "工具开关关闭"
                !gate.presetAllows(def.name) -> "不在预设白名单内"
                else -> null
            }
            if (skip != null) {
                LogStore.d("PLUGIN", "跳过插件工具 " + def.name + "：" + skip)
                continue
            }
            gated.add(def)
        }

        val plan = LinkedHashMap<String, ToolDef>()
        for (def in gated) {
            val existing = toolbox.get(def.name)
            // 身份判断而不是名字判断：自己上一轮注册的 def 允许被同名新 def 替换（重新注册），
            // 别人的同名工具一律让位。
            if (existing != null && state.live[def.name] !== existing) {
                recordError(state.id, "工具名冲突：" + def.name + " 已被其它来源注册，本插件该项未生效")
                LogStore.w("PLUGIN", "插件 " + state.id + " 的工具名冲突：" + def.name)
                continue
            }
            plan[def.name] = def
        }

        if (keepOnConflict && plan.isEmpty() && gated.isNotEmpty() && state.live.isNotEmpty()) {
            // 声明了东西、门控也放行，却一个都落不成 —— 这是「本次重载失败」，不是「本插件没有工具」。
            // 把旧的面拆掉只会让插件彻底消失，而它其实还能用；下次成功的重载会切过去。
            LogStore.w(
                "PLUGIN",
                "插件 " + state.id + " 本次重载全部同名冲突，保留原有 " + state.live.size + " 个工具不动",
            )
            return 0
        }

        // ── 切换点：从这里才开始做破坏性动作 ──
        for ((name, def) in state.live) {
            if (toolbox.get(name) === def) toolbox.unregister(name)
        }
        state.live.clear()
        for ((name, def) in plan) {
            toolbox.register(def)
            state.live[name] = def
        }
        ensureToolUndo(state)
        return plan.size
    }

    /**
     * 给本插件的账本装一条**工具撤销**动作（每份账本只装一次）。
     *
     * 为什么是一条读表的闭包，而不是「每个工具一条 disposer」：
     *  - [reregisterAll] 每补回一次就得换一代账本，而账本里还有钩子与面板的撤销动作 ——
     *    换账本会把它们一起拆掉（表现为「切一次预设，插件面板和钩子全没了」）；
     *  - 一条闭包读的是 [PluginState.live] 的当前内容，注册多少轮都不用重新登记。
     */
    private fun ensureToolUndo(state: PluginState) {
        if (state.toolUndoInstalled) return
        val undo = {
            for ((name, def) in state.live.toList()) {
                // 身份核对：预设重扫会清空整个 Toolbox，这个名字可能已经被别的来源占用，
                // 按名字硬删会把别人的工具删掉。
                if (toolbox.get(name) === def) toolbox.unregister(name)
            }
            state.live.clear()
        }
        try {
            state.effects.add(undo)
            state.toolUndoInstalled = true
        } catch (e: IllegalStateException) {
            // 账本已释放 = 该插件正在并发注销。刚注册进去的工具没有人会撤，立刻自己撤掉，
            // 而不是把它们留在工具箱里当幽灵（宁可这次注册白做，也不能留下模型能调却没人管的工具）。
            undo()
            LogStore.e("PLUGIN", "插件 " + state.id + " 的账本已释放，本次注册已回滚: " + e.message)
        }
    }

    private fun notifyDeactivated(pluginId: String) {
        if (releasingAll) return
        runCatching { onDeactivated(pluginId) }
            .onFailure { e ->
                LogStore.w("PLUGIN", "插件 " + pluginId + " 的卸载收尾回调失败: " + e.message)
            }
    }

    companion object {
        /**
         * 工具名净化：只保留 [A-Za-z0-9_]，与 MCP 命名约定一致。
         *
         * 为什么不加前缀：插件工具名沿用能力声明里声明的名字（不带 skill_ / remote_ 前缀），
         * 因为它们**本来就是模型可见的正式工具**，加前缀只会让模型多记一层映射。
         * 冲突由 [register] 检测并报告，而不是靠前缀回避 —— 前缀回避的代价是名字不可预测。
         */
        fun sanitizeToolName(raw: String): String {
            val s = raw.trim().replace(Regex("[^A-Za-z0-9_]"), "_")
            if (s.isEmpty()) return "plugin_tool"
            return if (s[0].isDigit()) "p_" + s else s
        }
    }
}
