package com.mcp.agent.subagent

import com.mcp.core.subagent.SubagentLifecycleEmitter
import com.mcp.core.chat.PendingMessageSource
import com.mcp.core.subagent.SubagentRunEndInfo
import com.mcp.core.subagent.SubagentRunInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 生命周期事件的桥：把接缝事件转发给既有的 [com.mcp.agent.AgentLifecycle] 总线。
 */
object AppLifecycleBridge : SubagentLifecycleEmitter {

    override fun start(info: SubagentRunInfo, parentSessionId: String) {
        com.mcp.agent.AgentLifecycle.emit(
            com.mcp.agent.AgentEvent.Start(
                taskId = stableId(info.id),
                parentSessionId = parentSessionId,
                label = info.id,
                agentName = info.provider,
                agentDisplayName = info.provider,
                depth = 0,
                subSessionId = info.id,
            )
        )
    }

    override fun end(info: SubagentRunEndInfo, parentSessionId: String) {
        com.mcp.agent.AgentLifecycle.emit(
            com.mcp.agent.AgentEvent.End(
                taskId = stableId(info.id),
                parentSessionId = parentSessionId,
                label = info.id,
                agentName = info.provider,
                stopReason = mapStop(info.stopReason.wire),
                summary = info.lastAssistantMessage?.lineSequence()?.firstOrNull { it.isNotBlank() }.orEmpty(),
                subSessionId = info.id,
            )
        )
    }

    override fun providerRemoved(provider: String) {
        com.mcp.agent.AgentLifecycle.emit(
            com.mcp.agent.AgentEvent.ProviderRemoved(provider)
        )
    }

    /**
     * 把接缝的终态原因映射回既有的枚举。
     *
     * 不认识的取值一律归 [com.mcp.agent.AgentStopReason.ERROR]——
     * **不猜**：把它映射成「已完成」等于凭空替它编了个结局。
     */
    private fun mapStop(wire: String): com.mcp.agent.AgentStopReason = when (wire) {
        "completed" -> com.mcp.agent.AgentStopReason.COMPLETED
        "aborted" -> com.mcp.agent.AgentStopReason.ABORTED
        "max-tokens" -> com.mcp.agent.AgentStopReason.MAX_TOKENS
        "refusal" -> com.mcp.agent.AgentStopReason.REFUSAL
        "queue-timeout" -> com.mcp.agent.AgentStopReason.QUEUE_TIMEOUT
        "skipped" -> com.mcp.agent.AgentStopReason.SKIPPED
        else -> com.mcp.agent.AgentStopReason.ERROR
    }

    /** 字符串会话 id → 旧事件总线的 Int 键；用稳定散列，保证同一子 Agent 每次都撞同一个键。 */
    private fun stableId(sessionId: String): Int =
        sessionId.hashCode() and 0x7FFFFFFF
}

/** 一条后台回执的可见信息（UI 卡片与面板按它上色/展示，不去解析正文）。 */
data class AgentNoticeInfo(
    /** 谁发出来的：子 Agent 的会话 id，或后台任务的 id。 */
    val originId: String,
    /** 人话标签；空则用 originId。 */
    val label: String,
    /** 终态 wire 值（completed / failed / aborted …）。 */
    val status: String,
    /** 发起方类型：子 Agent / 后台命令行任务。 */
    val kind: String,
    /** 正文里的一句话摘要。 */
    val summary: String,
)

/**
 * 后台回执的**会话收件箱**：一次性消费，模型下一轮自动看到，不必轮询。
 *
 * 为什么先落在这儿、而不是直接调 ChatBridge：新接缝不应该反向依赖会话调度层
 *（AGENTS.md §1.3）。它只管把通知**投递到某个父会话**，
 * 谁来把它拼进模型的易失段、谁在界面上落成卡片，是上层的事。
 *
 * 一次性消费：通知只对「下一轮」有意义，读走即删。
 * 留着会让同一份结果被反复注入，模型于是开始引用自己上一轮说过的话。
 *
 * ⚠️ 投递**同时请求自动续跑**（照抄 [com.mcp.agent.AgentResultInbox.publish] 的同款处理）：
 * harness 是「通知驱动父级生成」——父级 runtime 收到通知就继续跑，用户不用说第二句话。
 * 只把通知投进收件箱的话，「委派不阻塞」只是把阻塞从工具调用挪到了「等用户下一轮」：
 * 用户不再发言，后台任务的结果就永远不出现在对话里，
 * 表现正是「派发成功、子 Agent 干完了、但没有回报」。
 *
 * 收的不只是子 Agent：**后台命令行任务**的完成回执也走同一条路（同样的三件事——
 * 模型看得见、界面有卡片、父会话自己续跑），避免两套并行的通知机制各修一半。
 */
object AppSubagentBridge {

    private val inbox = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()

    /** 旁路监听：给界面落卡片用。参数为（会话 id，可见信息，正文）。 */
    private val listeners = CopyOnWriteArrayList<(String, AgentNoticeInfo, String) -> Unit>()

    fun addListener(l: (String, AgentNoticeInfo, String) -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: (String, AgentNoticeInfo, String) -> Unit) {
        listeners.remove(l)
    }

    /** 投递一条通知，并请求自动续跑。 */
    fun publish(sessionId: String, text: String, info: AgentNoticeInfo? = null) {
        if (sessionId.isBlank()) return
        inbox.computeIfAbsent(sessionId) { CopyOnWriteArrayList() }.add(text)
        // 有卡片（info 非空）时不再入 durable inbox：onBackgroundNoticeCard 已经把同一条内容
        // 落成工具卡片进了历史，模型下一次请求看得到。两条都发就是同一件事出现两遍——
        // 真实记录里能直接看到「任务回报 xxx 已完成」在请求中重复出现（一次卡片、一次用户消息）。
        // info 为空的「子→父普通消息」没有卡片，仍必须走 inbox，否则模型完全收不到。
        if (info == null) {
            com.mcp.agent.AgentResultInbox.inboxSinkOrNull()?.enqueue(
                sessionId, text, PendingMessageSource.AGENT_NOTICE,
                "", "", true
            )
        }
        // ⚠️ 顺序：**先落卡片，再叫醒**。反过来是错的，而且错得很隐蔽。
        //
        // requestWake 是异步的（自己 scope.launch 去抢发送权、跑一整轮生成），
        // 它可能在下一行执行前就把请求发出去了。那一轮拼请求时读的是**当时的**历史，
        // 卡片若还没写进去，模型看到的就是「被告知有回执、回执却不在请求里」——
        // 表现正好是「有卡片、回复只字未提」，或者反过来「回复说处理完了、看不出在处理什么」。
        // ChatBridge.onAgentAutoWake 里那段「回执却不在请求里」的注释说的就是这个问题，
        // 但它当时只能靠内联正文兜底；根因是这里的顺序。
        //
        // 逐个隔离：一个监听者抛异常不能连带影响通知投递，更不能影响子 Agent 的结算。
        if (info != null) {
            for (l in listeners) {
                runCatching { l(sessionId, info, text) }
                    .onFailure {
                        com.mcp.LogStore.w("AGENT", "后台回执落历史失败（已忽略）: " + it.message)
                    }
            }
        }
        // 唤醒失败也不影响本投递——通知已在收件箱里、卡片已在历史里，用户下一轮照样能看到。
        val body = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        com.mcp.agent.AgentAutoWake.requestWake(sessionId, body)
    }

    /** 取走并清空某父会话的全部通知（模型下一轮开始时调用）。 */
    fun drain(sessionId: String): List<String> {
        val list = inbox.remove(sessionId) ?: return emptyList()
        return list.toList()
    }

    /** 会话被删除时清掉它的队列（否则静态 inbox 会按会话 id 永久留条目）。 */
    fun forget(sessionId: String) {
        if (sessionId.isNotBlank()) inbox.remove(sessionId)
    }

    /** 只看不取（UI 观测用）。 */
    fun peek(sessionId: String): List<String> =
        inbox[sessionId]?.toList() ?: emptyList()
}
