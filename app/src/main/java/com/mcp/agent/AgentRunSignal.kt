package com.mcp.agent

import com.mcp.LogStore
import java.util.concurrent.ConcurrentHashMap
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.asContextElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 子 Agent 运行期的**完成信号与进度信号**（本仓增量，deepseek-harness 无对应物）。
 *
 * 为什么独立于 [AgentOrchestrator]：新接缝（`com.mcp.core.subagent`）已经接管了
 * 身份、目录、并发与结算，这里只保留「模型主动说干完了」这一个能力——
 * 它依赖的是执行中的 `AgentTask` 对象，不是编排器本身。
 *
 * 刻意用裸 ThreadLocal + 显式绑定/解绑：这两个信号只在**一次工具执行**里读，
 * 不跨协程往下传，因此不需要 `asContextElement`（与 AgentDepth 的理由不同）。
 */
object AgentRunSignal {

    private val tl = ThreadLocal<AgentTask?>()

    /** 绑定当前运行的任务；返回旧值供解绑时还原。 */
    fun bind(task: AgentTask): AgentTask? {
        val prev = tl.get()
        tl.set(task)
        return prev
    }

    fun unbind(prev: AgentTask?) {
        tl.set(prev)
    }

    /** 当前执行中的子 Agent 任务；主控链路恒为 null。 */
    fun current(): AgentTask? = tl.get()

    /**
     * 工具事件的落盘口（子会话用）。
     *
     * 子 Agent 的工具是在 [AgentOrchestrator] 里执行的，不经过主聊天那条
     * ChatBridge.executeToolAsync——于是工具卡片**没有任何地方记录**，
     * 用户打开子会话只看到一句「我用了 run_code」，看不到它到底调了什么。
     * 句柄在跑一轮时挂上这个口，把工具调用/结果写成子会话自己的事件。
     */
    /** 工具落盘口的签名。 */
    typealias ToolSink = (callId: String, name: String, arguments: String, result: String) -> Unit

    /**
     * 工具事件的落盘口，**按子 Agent 任务分槽**。
     *
     * 这里原来是一个全局单槽（@Volatile var toolSink），并发下必然串台：两个子 Agent 同层
     * 并发（agent_parallel / agent_workflow 同层）时，后一个把前一个顶掉，各自 finally 又
     * 还原成对方的——工具事件互相写进对方的日志。
     *
     * 现场（23:28 那次）：一个子 Agent 的转录里塞着两个人的 8 条工具调用，另一个**一条都没有**，
     * 看着就像那个子 Agent 谎报了「我调用过工具」；logcat 里它明明调过（轮次日志都在）。
     *
     * 改用按任务 id 分槽后各写各的。查槽靠 current()，而 current() 走 ThreadLocal +
     * asContextElement（见 element），**本来就是每个协程各一份**——同一个对象里它早被证明
     * 可靠（日志里两个任务 id 从不串），不必再引入一套传递机制。
     */
    private val sinks = ConcurrentHashMap<Int, ToolSink>()

    /** 给某次运行挂上它的落盘口。 */
    fun bindSink(task: AgentTask, sink: ToolSink) {
        sinks[task.id] = sink
    }

    /** 该次运行结束：摘掉它的落盘口。 */
    fun unbindSink(task: AgentTask) {
        sinks.remove(task.id)
    }

    /**
     * 记一条工具调用。按**当前协程绑定的任务**查槽；查不到（主控链路）时静默跳过——
     * 那里另有落盘通路。
     */
    fun recordTool(callId: String, name: String, arguments: String, result: String) {
        val t = current() ?: return
        runCatching { sinks[t.id]?.invoke(callId, name, arguments, result) }
    }

    /**
     * 协程上下文元素：把当前任务随执行域下传。
     *
     * ⚠️ 裸 ThreadLocal 在这里**不够**：子 Agent 的工具跑在 [AgentOrchestrator] 派生出的
     * 工具作用域里，会换线程恢复——不挂这个元素，@BT@agent_complete@BT@ 在工具里读到 null，
     * 于是子 Agent「怎么调都交不了卷」（它会如实回报「当前没有正在运行的子 Agent 任务」，
     * 然后反复重试直到放弃）。与 [AgentDepth] 同一个坑。
     */
    fun element() = tl.asContextElement()

    /** 子 Agent 主动声明完成。 */
    fun complete(result: String): String {
        val t = current() ?: return """{"error": "当前没有正在运行的子 Agent 任务，无法完成"}"""
        t.completion = result
        LogStore.i("AGENT", "[" + t.id + "] 子Agent 主动完成任务, 结果长度=" + result.length)
        return """{"ok": true, "info": "任务已完成，结果已回报"}"""
    }

    /**
     * 子 Agent 想问人（转给主控）。
     *
     * 为什么不直接弹窗：子 Agent 跑在后台作用域，它拿不到用户的回答，
     * 而 ChatBridge 那套 ask_user 拦截只在主链路上生效。擅自弹窗会出现「问了也无人送回去」。
     *
     * 所以路径是：问题**投进主控的收件箱**，这一轮就此结束；
     * 主控看到后用 send_message 把决定回给它，它就在同一个子会话里接着跑。
     */
    fun askParent(question: String, options: String): String {
        val t = current() ?: return """{"error": "当前没有正在运行的子 Agent 任务"}"""
        // 显式打标「这是在问人」，而不是靠正文前缀去猜。
        // 结算路径据此把终态归成 AWAITING_DECISION：主控与界面才能分清
        // 「它做完了」与「球在我手里」—— 这两件事此前长得一模一样。
        t.needsDecision = true
        t.progressMessage = question
        t.completion = buildString {
            append("【子 Agent 需要你定一下】")
            append(question)
            if (options.isNotBlank()) append("\n\n可选：").append(options)
            append("\n\n用 send_message 把决定回给它，它会接着做。")
        }
        LogStore.i("AGENT", "[" + t.id + "] 子Agent 向主控提问: " + question)
        return """{"ok": true, "info": "问题已转给主控，本轮就此结束；主控回话后你会接着跑"}"""
    }

    /** 子 Agent 推送进度（不结束任务）。 */
    fun progress(message: String, percent: Int): String {
        val t = current() ?: return """{"error": "当前没有正在运行的子 Agent 任务，无法更新进度"}"""
        val clamped = if (percent in 0..100) percent else -1
        t.progress = clamped
        t.progressMessage = message
        LogStore.i("AGENT", "[" + t.id + "] 子Agent 进度更新: " + clamped + "% - " + message)
        return """{"ok": true, "progress": " + clamped + ", "message": " + message + "}"""
    }
}

/**
 * 【子 Agent 专用】声明当前任务已完成，并回报最终结果。
 *
 * 本仓增量：上游靠`assistant-output.ts` 折最后一条消息交卷，
 * 我们额外给一条显式通道——子 Agent 常常在收尾正文里夹带「我做了什么」，
 * 显式声明能把结论与过程分开。
 */
fun agentCompleteToolNew(): ToolDef = tool("agent_complete") {
    description = "【子Agent专用】声明当前任务已完成，并回报最终结果。调用后你的工作流立即结束，" +
        "结果返回给主控 Agent。完成任务后必须调用本工具，而不是只输出文字。"
    string("result") {
        description = "任务的最终结果（结构化文本，如变更报告 / 调查结论 / 测试报告等）"
        required = true
    }
    handler { args ->
        val result = AgentRunSignal.argText(args["result"])
            ?: return@handler """{"error": "缺少 result 参数"}"""
        AgentRunSignal.complete(result)
    }
}

/** 【子 Agent 专用】推送任务进度（不结束任务）。 */
fun agentProgressToolNew(): ToolDef = tool("agent_progress") {
    description = "【子Agent专用】推送任务进度信息，不结束任务，任务继续执行。在长任务中定期调用，" +
        "让主控 Agent 了解执行进展。"
    string("message") {
        description = "进度描述信息（如 \"已完成 3/10 个文件\"）"
        required = true
    }
    integer("progress") {
        description = "进度百分比（0-100），可选。传 -1 表示无进度"
        required = false
    }
    handler { args ->
        val message = AgentRunSignal.argText(args["message"])
            ?: return@handler """{"error": "缺少 message 参数"}"""
        val percent = (args["progress"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
        // 顺手把进展同步到团队任务板：子 Agent 已经在这里报了一次，
        // 再让它另外调 team_task_update 写一遍同样的话，等于让它付两次钱。
        com.mcp.team.TeamProgressSync.push(message)
        AgentRunSignal.progress(message, percent)
    }
}

/**
 * 【子 Agent 专用】遇到必须让人拍板的问题时，转给主控（`ask_parent`）。
 *
 * 为什么不是 ask_user：ask_user 的应答链路（ChatBridge 弹窗 + submitUserInput）只在**主链路**
 * 上生效。子 Agent 跑在后台作用域里，它调 ask_user 拿到的是一段 {"action":"ask_user"} 的 JSON，
 * 被当成工具结果喂回模型 —— 模型看到的是 JSON，不是人的回答，等于死路。
 *
 * 所以这里的语义是「**提问即交卷**」：把问题作为本次交付交回主控，本轮结束；
 * 主控看到后用 send_message 回话，它在同一个子会话里接着跑。
 */
fun agentAskParentTool(): ToolDef = tool("ask_parent") {
    description = "【子Agent专用】遇到必须让人拍板的问题时，把问题转给主控（而不是自己猜）。" +
        "调用后**本轮结束**，问题作为你的交付交回主控；主控回话后你会在同一个子会话里接着跑。" +
        "什么时候该用：两种做法都说得通、要删东西、要改超出你任务范围的文件、需求本身有歧义。" +
        "什么时候别用：能自己查清的（先去查）、可以按合理假设做且结果可回滚的（做完说明假设即可）。"
    string("question") {
        description = "要问的问题，写清楚你在纠结什么、为什么自己定不了"
        required = true
    }
    string("options") {
        description = "可选项（可选，人话列举，如：A 删掉旧接口 / B 保留并存）"
        required = false
    }
    handler { args ->
        val q = AgentRunSignal.argText(args["question"])?.trim().orEmpty()
        if (q.isEmpty()) return@handler """{"error": "缺少 question 参数"}"""
        val opts = AgentRunSignal.argText(args["options"])?.trim().orEmpty()
        AgentRunSignal.askParent(q, opts)
    }
}

/** 安全取字符串参数；对 JsonArray/JsonObject 不抛异常。 */
internal fun AgentRunSignal.argText(el: kotlinx.serialization.json.JsonElement?): String? {
    if (el == null || el is JsonNull) return null
    val p = el as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
}
