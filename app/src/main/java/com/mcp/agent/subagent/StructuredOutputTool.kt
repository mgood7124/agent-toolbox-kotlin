package com.mcp.agent.subagent

import com.mcp.agent.AgentRunSignal
import com.mcp.agent.AgentTask
import com.mcp.core.subagent.StructuredCapture
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * structured_output 工具（照抄 deepseek-harness
 * packages/subagent/subagent/src/structured.ts）。
 *
 * **全局注册 + 上下文闸门**，与既有的 agent_complete 同一模式：
 * 工具在主 Toolbox 里只注册一份，handler 通过 [StructuredOutputContext.current]
 * 认出「当前是不是一次结构化输出的子 Agent 运行」。
 *
 * 为什么可以全局注册：没有采集上下文时它只返回一条**可自愈**的错误，
 * 主控看见就会改用正常文本回答——行为退化等于没有，而不是误触发一次交卷。
 */
fun structuredOutputTool(): ToolDef = tool("structured_output") {
    description = "以 JSON 对象回报你的最终答案。只有当本次任务明确要求结构化输出时才调用它。" +
        "参数必须严格符合要求里写明的字段与类型。不要用一段纯文本结束：只有这次工具调用才算你的结果。"
    handler { args ->
        val capture = StructuredOutputContext.current()
            ?: return@handler StructuredOutputContext.asError(
                "当前不是结构化输出运行：请用正常的最终文本回答。"
            )
        val id = StructuredOutputContext.stage(capture, StructuredOutputContext.firstArg(args))
            ?: return@handler StructuredOutputContext.asError(
                StructuredOutputContext.lastStageError ?: "结构化结果校验未通过"
            )
        StructuredOutputContext.pendingCommit(id)
        StructuredOutputContext.asError("")
    }
}

/**
 * 结构化输出的运行期上下文。
 *
 * ⚠️ 这里曾经是一个全局 currentState + 共享 stack。那份 KDoc 写的理由是「结构化采集每次运行
 * 独占一份、不跨会话往下传」—— **这个前提在并发下不成立**：两个子 Agent 同层并发时交错
 * enter/exit，stack 会把 A 的状态还原成 B 的，结构化交卷直接串台。
 * 与工具落盘口（AgentRunSignal.sinks）是同一个坑，一并改成按 task.id 分槽。
 */
object StructuredOutputContext {

    private class State(val capture: StructuredCapture) {
        /** 已暂存待提交的执行 id。 */
        val staged = ArrayList<String>()
    }

    /** 按运行分槽：task id -> 该次运行的采集状态。 */
    private val states = ConcurrentHashMap<Int, State>()

    /**
     * 当前运行的采集器。
     *
     * 身份取自 AgentRunSignal.current()——那是 ThreadLocal + asContextElement，每个协程各一份，
     * 并发子 Agent 天然分得开（同一个对象里的 current() 早就被证明可靠）。
     */
    fun current(): StructuredCapture? =
        AgentRunSignal.current()?.let { states[it.id]?.capture }

    /** 进入一次结构化运行（采集器为 null = 本次运行不带结构化）。 */
    fun enter(task: AgentTask, capture: StructuredCapture?) {
        if (capture == null) states.remove(task.id) else states[task.id] = State(capture)
    }

    /** 退出：摘掉本次运行的槽。 */
    fun exit(task: AgentTask) {
        states.remove(task.id)
    }

    private var counter = 0

    /** 生成一个执行身份（每次调用唯一）。 */
    fun nextExecutionId(): String = "sx-" + (++counter) + "-" + java.util.UUID.randomUUID()

    /** 最近一次暂存失败的文案（供 handler 转成可自愈的工具错误）。 */
    @Volatile
    var lastStageError: String? = null
        private set

    /**
     * 暂存一次交卷尝试。
     *
     * @return 执行 id；null = 校验失败，文案落在 [lastStageError]
     */
    fun stage(capture: StructuredCapture, value: JsonElement): String? {
        val id = nextExecutionId()
        val err = capture.stage(id, value)
        if (err != null) {
            lastStageError = err
            return null
        }
        return id
    }

    /** 本次运行的状态槽；不在结构化运行里则 null。 */
    private fun state(): State? = AgentRunSignal.current()?.let { states[it.id] }

    /** 记下待提交的执行 id。 */
    fun pendingCommit(execId: String) {
        state()?.staged?.add(execId)
    }

    /**
     * 工具执行成功之后提交。
     *
     * 失败的执行**必须**走 [discard]：留下的暂存值不得被下一次执行捡起来，
     * 否则会把一份从未真正发生的结果报给父 Agent——那比不交卷更糟，因为它看起来是真的。
     */
    fun commitAfterSuccess(execId: String): Boolean =
        state()?.capture?.commit(execId) != null

    fun discard(execId: String) {
        state()?.capture?.discard(execId)
    }

    /**
     * 取工具参数。
     *
     * 约定：模型把结果作为**唯一**一个顶层键传（`{"value": {...}}`），
     * 或直接把对象摊平传。后者更常见，所以两种都认。
     */
    fun firstArg(args: Map<String, JsonElement>): JsonElement {
        val v = args["value"]
        if (v is JsonObject) return v
        if (args.size == 1) return args.values.first()
        if (v != null) return v
        return JsonObject(emptyMap())
    }

    /** 工具结果文本；空错误表示成功。 */
    fun asError(message: String): String =
        if (message.isEmpty()) "{\"ok\": true, \"recorded\": true}"
        else "{\"error\": \"" + message.replace("\"", "'") + "\"}"
}