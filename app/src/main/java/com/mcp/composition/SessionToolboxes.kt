package com.mcp.composition

import com.mcp.ToolPrefs
import com.mcp.core.llm.BackendType
import com.mcp.core.prompt.PresetPromptOverride
import com.mcp.core.prompt.toolRepairDialect
import com.mcp.ptc.RUN_CODE_TOOL
import com.mcp.ptc.currentSessionId
import com.mcp.preset.PresetRuntime
import com.mcp.toolbox.Toolbox
import java.util.concurrent.ConcurrentHashMap

/**
 * 会话级 Toolbox：**一个会话一份独立注册表**。
 *
 * 为什么不能继续用「进程唯一 Toolbox + 切预设时全量 unregister/重注册」：
 * 注册表是共享可变状态，B 会话切一次预设就会把 A 会话正在用的工具删掉——
 * A 正在跑的 run_code 里 `tools.xxx` 直接变 `undefined`，报「xxx is not a function」；
 * 同时 A 下一次组包拿到的工具清单也变成了 B 的。多会话并发下这是必现故障，不是边缘情况。
 *
 * 结构：**base**（进程级，注册技能脚本工具 / 远程 MCP 工具的唯一来源）+
 * 每个 sid 一个 **bucket**（按 `ToolPrefs ∩ 本会话预设白名单` 从 base 派生）。
 * base 变动（技能重扫、远程 MCP 工具集变化、工具开关）后调用 [rebuildAll] 让所有 bucket 跟随。
 *
 * 桶内注册的是**同一批 ToolDef 实例**（工具定义是无状态的，handler 只吃参数），
 * 因此按会话隔离的是「可见/可调集合」，不是工具实现本身。
 */
object SessionToolboxes {

    @Volatile private var runtimeRef: ToolRuntime? = null
    private val buckets = ConcurrentHashMap<String, Toolbox>()

    /**
     * 团队模式依赖的**派活类**工具（**只用于开会前的可用性校验，不再据此改工具桶**）。
     *
     * ## 为什么不能再按团队开关增删工具
     *
     * 请求的 token 序列是 `tools + messages`，`tools` 在最前面。缓存按内容前缀匹配：
     * 团队开关一动就补一批工具 / 去掉 `agent_workflow`，`tools` 数组字节立刻变，
     * 它后面的 system 与整段历史全部失去前缀缓存（真机表现：拨一下开关，缓存命中垮一整轮）。
     * 因此工具面只由「预设白名单 ∩ 用户工具开关」决定，与团队开关彻底正交；
     * 团队说明仍挂在易变段（只追加一条短 system 消息）。
     *
     * 那么受限预设（如极简模式）怎么办：它的白名单本来就没有这些工具，
     * 若为了开团队临时塞进来，等于换个方式改 `tools`。现在改为**开团队前校验**
     * （[missingTeamTools]）：缺工具就拒绝并提示切完整模式 / 调整白名单，
     * 而不是偷偷改工具面把整段前缀作废。
     */
    private val TEAM_TOOLS = setOf(
        "subagent", "list_agents", "agent_status",
        "send_message", "interrupt_agent", "wait_agent",
        // 团队共享任务板：没有它，「写范围不重叠 / 依赖排序」只是提示词里的口头约定。
        "team_task_create", "team_task_list", "team_task_get", "team_task_update",
        // 独立评审的裁决入口（plan 模式下 team_task_update 被剔掉，这个留下）。
        "team_review_verdict",
        // 团队群发：模型不必逐个点名就能跟队友主动报备 / 交接 / 求助。
        "team_say", "team_feed",
        // 协同指标（只读，从事件日志汇总）。
        "team_metrics",
    )

    /**
     * 本会话工具桶里缺少的团队工具名（按名字排序）。
     *
     * 只把「用户没主动关掉、但桶里取不到」算作缺失 —— 那必然是预设白名单 / 目录没有；
     * 用户在工具页显式关闭的仍尊重他的选择（此前自动增补也会跳过它们）。
     * 运行时未绑定时返回空（不误拦）。
     */
    fun missingTeamTools(sessionId: String?): List<String> {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return emptyList()
        val rt = runtimeRef ?: return emptyList()
        val box = forSession(sid)
        return TEAM_TOOLS.filter { name ->
            box.get(name) == null && ToolPrefs.isEnabled(rt.context, name)
        }.sorted()
    }

    /**
     * 后端类型读取器（组合根注入）：**方言判据的第一维度**。
     *
     * 为什么由组合根注入而不是这里自己读：后端是**用户偏好**（AuthPrefs），
     * 而本对象只管工具注册表；让它自己去碰偏好存储就多了一条隐藏依赖。
     */
    @Volatile private var backendProvider: () -> BackendType = { BackendType.DEEPSEEK_REVERSE }

    /**
     * 组合根在创建运行时后调用一次。
     *
     * @param backendProvider 当前后端类型读取器（见 [backendProvider]）。
     */
    fun bind(runtime: ToolRuntime, backendProvider: () -> BackendType) {
        this.backendProvider = backendProvider
        runtimeRef = runtime
        // base 工具箱（程序内调用 / LiteRT 适配层直接用）也装上方言解析器：
        // 它不经 forSession()，否则那条路径上的回执会退回默认行式。
        applyStyle(runtime.toolbox, null)
        rebuildAll()
    }

    /** 进程级注册表（无会话归属的调用方：微信渠道、工具页手动执行、技能/MCP 注册源）。 */
    fun base(): Toolbox {
        val box = runtimeRef?.toolbox ?: throw IllegalStateException("SessionToolboxes 尚未绑定 ToolRuntime")
        applyStyle(box, null)
        return box
    }

    /** 取本会话的注册表；无 sid 时回退 base。 */
    fun forSession(sessionId: String?): Toolbox {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return base()
        val box = buckets.computeIfAbsent(sid) { build(it) }
        // 每次取用都按**当前**协议刷新方言：用户中途切协议 / 切预设时无需等桶重建。
        applyStyle(box, sid)
        return box
    }

    /**
     * 让「工具调用修复」文本跟随**本会话生效的调用协议**。
     *
     * 方言由**两个维度**决定，缺一不可：
     *  1. **后端**（[backendProvider]）：原生 function calling 后端的 arguments 是 JSON 对象，
     *     旧行式口径（「冒号后写到行尾」「<<< >>> 定界块」）对它就是反向指导 —— 模型照着改只会再错一次。
     *     文本协议后端（DeepSeek 逆向 / Web 自动化）才谈得上三套文本方言。
     *  2. **会话协议风格**（[PresetPromptOverride]）：只对文本协议后端有意义。
     *
     * 合成判据收口在 [com.mcp.core.prompt.toolRepairDialect]，别处不再各写一份。
     *
     * 装的是**解析器**而不是快照：后端可被用户随时切换，快照会过期（切了后端但回执仍是旧方言）。
     */
    private fun applyStyle(box: Toolbox, sessionId: String?) {
        box.dispatchStyleProvider = {
            toolRepairDialect(
                backendProvider(),
                PresetPromptOverride.snapshotFor(sessionId).protocolStyle,
            )
        }
    }

    /** 当前执行所属会话的注册表（工具实现内部用）。 */
    fun current(): Toolbox = forSession(currentSessionId())

    /** 重建单个会话的注册表（该会话切预设后调用）。 */
    fun rebuild(sessionId: String?) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        buckets[sid] = build(sid)
    }

    /** base 变动后让所有会话桶跟随（技能重扫 / MCP 工具集变化 / 工具开关）。 */
    fun rebuildAll() {
        if (runtimeRef == null) return
        buckets.keys.toList().forEach { buckets[it] = build(it) }
    }

    /** 会话关闭时释放其注册表。 */
    fun drop(sessionId: String?) {
        sessionId?.takeIf { it.isNotBlank() }?.let { buckets.remove(it) }
    }

    /** 已建立的会话桶数量（诊断 / 测试用）。 */
    val bucketCount: Int get() = buckets.size

    private fun build(sid: String): Toolbox {
        val rt = runtimeRef ?: return Toolbox()
        val box = Toolbox()
        val preset = PresetRuntime.presetFor(sid)
        // ⚠️ 这里**不许**读团队开关（isTeamMode）：工具集一变，tools 数组字节就变，
        // 整段前缀缓存（system + 历史）随之失效。工具面只由预设 ∩ 用户开关决定；
        // 团队所需工具由 setTeamMode 在开启前校验（见 missingTeamTools）。
        base().all().forEach { def ->
            if (ToolPrefs.isEnabled(rt.context, def.name) && (preset?.allows(def.name) ?: true)) {
                box.register(def)
            }
        }
        // PTC 会话需要 run_code 入口本身（它可能不在白名单里，但模型必须能调它进程序）。
        if (preset?.ptc == true) {
            rt.catalog.get(RUN_CODE_TOOL)?.let { box.register(it) }
        }
        applyStyle(box, sid)
        return box
    }
}
