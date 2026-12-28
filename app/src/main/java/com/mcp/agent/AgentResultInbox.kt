package com.mcp.agent

import com.mcp.core.chat.PendingMessageSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

    /**
 * 子 Agent 完成的**结果收件箱**：终态结果在此排队，由下一轮请求组装进模型上下文。
 *
 * 为什么要它（对齐 deepseek-harness `docs/subsystems/subagent.zh.md`）：
 * harness 的委派工具**永不阻塞**——每次调用返回 `started subagent <childId>`，
 * 结果由运行时的**完成通知**送回父级模型（`delivery: 'parent'`）；
 * 而程序消费者（workflow / code mode）用 `delivery: 'caller'` 只取结果，并**抑制通知**。
 *
 * 我们此前只有「同步等结果」与「发射后靠模型轮询」两条路：没有通知，模型只能轮询，
 * 于是它宁可选同步——表现为**一个工具调用把整轮卡住、前台转圈**。本收件箱补的就是那一半。
 *
 * 两条消费路径泾渭分明（与 harness 一致）：
 * - `delegate_to_agent`（默认）→ publish，模型下一轮收到通知；
 * - `agent_workflow`（caller）→ **不** publish，由工作流聚合后统一返回，避免重复注入。
 *
 * 进程级、按会话分区：与 [AgentTaskRegistry] 同生命周期理由（后台子 Agent 活过聊天页）。
 */
object AgentResultInbox {

    /**
     * 子 Agent 结果注入**不截断**。
     *
     * 曾经这里有 4000 字上限，理由是「整段塞进 system 会击穿前缀缓存」。
     * 那个理由站不住：
     *
     *   1. 结果进的是**易变段**，本来就在缓存断点之后 —— 截断并不保护前缀；
     *   2. 截断的真实后果是模型拿半截结论当完整结论，而它看不出被截了。
     *      这个错比多花几千 token 难查得多；
     *   3. 用户要的就是「子 Agent 干完的完整交付」，砍一半等于把活白派了。
     *
     * 所以：**原文照发**。长内容由上下文压缩（ContextCompactor）负责，
     * 那是「按轮次整体压缩」，不是「悄悄砍掉一条结果」。
     *
     * 保留这个常量只为兼容旧调用点与测试引用；它不再是上限。
     */
    @Deprecated("结果不再截断；保留常量仅为兼容引用")
    const val MAX_INJECT_CHARS = Int.MAX_VALUE

    /**
     * 注入前只剩一个必要动作：去掉首尾空白。
     *
     * 为什么保留这个函数而不是直接内联：调用点有两处（子 Agent / 后台任务），
     * 留着它可以将来在这里统一加「超长时记一条日志」这类观测，
     * 而不用改两个调用点。**但它不截断任何内容。**
     *
     * @param s 原始文本
     */
    fun prepareForInject(s: String): String = s.trim()

    /**
     * 按会话分区的待注入队列。
     *
     * ⚠️ **必须是 [ConcurrentLinkedQueue]，不能用 ArrayDeque**（真机闪退的根因）：
     * `java.util.ArrayDeque` 明确**不是线程安全的**——它的 `head`/`tail`/`elements` 都是裸字段，
     * 无 volatile 也无同步。而「委派非阻塞」之后**多个子 Agent 会并行完成、并发往同一个会话队列
     * 里addLast**，内部数组指针会被撕裂 → ArrayIndexOutOfBoundsException / ConcurrentModificationException，
     * 表现为随机闪退（且只在并发完成时出现，极难复现）。
     * CLQ 的 addLast/iterator 都是弱一致的 CAS 实现，恰好匹配我们「多写一读」的用法。
     */
    private val inbox = ConcurrentHashMap<String, ConcurrentLinkedQueue<String>>()

    /**
     * 完成通知的旁路监听：入参 (sessionId, taskId, agentName, status, summary)。
     *
     * 为什么要它：通知进易变段只是给**模型**看的——历史里不留痕，用户在界面上看不到、
     * 也不能回看子 Agent 到底产出了什么。:app 层（ChatBridge）注册监听把它落成一张
     * 历史卡片，两条路各司其职：模型读易变段（一次性、不污染缓存前缀），用户读历史。
     * 编排层不反向依赖会话层，所以走监听而不是直接调用。
     */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(String, Int, String, String, String) -> Unit>()

    /**
     * 通知入 Inbox 的接缝（由 ChatBridge 注册）。
     * 为 null 时保持旧行为（收件箱 + 唤醒），便于分阶段上线；
     * 注册后 publish/publishForTask 会把同一条通知投递为带 source 的 PendingMessage。
     */
    @Volatile private var inboxSink: NotificationInboxSink? = null

    /**
     * 注册/反注册 sink（由 ChatBridge 持有；同一时刻进程内只有一个活跃接收端）。
     *
     * 注意：ChatBridge 换实例时会先在构造函数注册新的、再在 destroy() 里置空，
     * 所以**置空必须带上归属**——见 [clearInboxSink] 里对「当前值是否仍是自己」的判定。
     */
    fun setInboxSink(sink: NotificationInboxSink?) { inboxSink = sink }

    /**
     * 由注册方在销毁时调用：只有当前 sink 仍是它自己时才置空。
     *
     * 为什么不能直接 setInboxSink(null)：切页面时旧实例的 destroy() 可能晚于新实例的
     * 构造函数执行，无条件置空会把新实例刚注册的接收端抹掉，
     * 之后后台通知只落旧收件箱、不再进 durable inbox（现象就是「通知又丢了」）。
     */
    fun clearInboxSink(sink: NotificationInboxSink) {
        if (inboxSink === sink) inboxSink = null
    }

    /** 供同包/子包桥接读取当前 sink（不暴露具体 ChatBridge 类型）。 */
    fun inboxSinkOrNull(): NotificationInboxSink? = inboxSink


    fun addListener(l: (String, Int, String, String, String) -> Unit) {
        listeners.add(l)
    }

    /**
     * 反注册监听。
     *
     * 必须与 [addListener] 用**同一个对象**（ChatBridge 把 lambda 存成字段，见
     * `resultInboxListener`）：每次求值的 lambda 字面量都是新对象，removeListener 永远匹配不上，
     * 被销毁的 ChatBridge（连同 Activity/WebView/会话状态）会永久留在静态监听表里，
     * 每开关一次聊天页就多一份——典型的 Activity 级内存泄露。
     */
    fun removeListener(l: (String, Int, String, String, String) -> Unit) {
        listeners.remove(l)
    }

    /**
     * 投递一条完成通知。[summary] 过长会截断——模型需要知道「完成了什么、能不能取全文」，
     * 不需要把几万 token 原文再搬一遍（完整结果仍在 `agent_status` 里查得到）。
     */
    /**
     * 后台**任务**的回执（async_task_* 那条线）。
     *
     * 与 [publish] 的区别只在标题措辞：这里是「任务回报 xxx」，那边是「子 Agent #n」。
     * 为什么不复用同一份措辞：模型看到一个写着「子 Agent」的条目却对应一个 bash 任务，
     * 会去做 agent_status 之类的动作，白白绕一圈。
     *
     * 投递通路**只有这一条**：入收件箱 + 请求唤醒。早先 ChatBridge 又额外调了一次
     * AppSubagentBridge.publish，于是同一条回执被推两遍（两个收件箱各一条、唤醒两次）。
     */
    fun publishForTask(sessionId: String, taskId: String, label: String, status: String, summary: String) {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return
        val text = prepareForInject(summary)
        val line = buildString {
            append("### 任务回报 ").append(label.ifBlank { taskId })
            append(" — ").append(status)
            append(if (text.isBlank()) "(无正文)" else text)
        }
        inbox.computeIfAbsent(sid) { ConcurrentLinkedQueue() }.add(line)
        // ⚠️ 这里**不再**往 durable inbox 塞一份：任务的回执已经由 onBackgroundNoticeCard
        // 落成一张工具卡片进了历史，模型下一次请求照样看得到它。
        // 两条都走一遍的后果在真实记录里能直接看到：同一条「任务回报 xxx 已完成」
        // 在请求里出现两次（一次 function_call_output、一次 user message），
        // 模型看到同一件事两遍，回答也就跟着重复。
        com.mcp.agent.AgentAutoWake.requestWake(sid, line)
        com.mcp.LogStore.i("TASK", "任务回执已投递 " + taskId + " session=" + sid)
    }
    fun publish(sessionId: String, taskId: Int, agentName: String, status: String, summary: String) {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return
        val text = prepareForInject(summary)
        val line = buildString {
            append("### 子 Agent #").append(taskId).append(' ').append(agentName)
            append(" — ").append(status).append('\n')
            append(if (text.isBlank()) "(无正文)" else text)
        }
        inbox.computeIfAbsent(sid) { ConcurrentLinkedQueue() }.add(line)
        // 阶段 B：同上，子 Agent 通知入 durable inbox。
        inboxSink?.enqueue(sid, line, PendingMessageSource.AGENT_NOTICE, agentName, taskId.toString(), true)
        // 请求自动唤醒：结果不能只躺着等用户下一轮（harness 是通知驱动父级生成）。
        // 唤醒失败也不影响本投递——结果已在收件箱里，用户下一轮照样能看到。
        com.mcp.agent.AgentAutoWake.requestWake(sid, line)
        // 旁路：落进对话历史（用户可见可回看）。逐个隔离——一个监听者抛异常
        // 不能连带影响其它监听者，更不能把子 Agent 的结果投递带崩。
        listeners.forEach { listener ->
            runCatching { listener(sid, taskId, agentName, status, summary) }
                .onFailure { com.mcp.LogStore.w("AGENT", "子 Agent 通知落历史失败（已忽略）: ${it.message}") }
        }
    }

    /**
    * 取走并清空该会话的待注入通知。
     *
     * **一次性消费**：取走即清空，避免同一结果被反复注入（那会在上下文里不断重复同一段，
     * 既浪费 token 又会误导模型以为任务还没完成）。
     */
    fun drain(sessionId: String): String? {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return null
        val q = inbox.remove(sid) ?: return null
        // joinToString 是弱一致迭代：与并发 add 撞上可能漏掉刚到的几条，但不会抛异常——
        // 漏掉的那几条会留在… 其实 remove 已经摘掉了，所以这里必须保证**不抛**：
        // 这次闪退就是「drain 撞上并发写」导致的。宁可少注入一条（模型下轮看不到结果、
        // 仍可用 agent_status 取回），也不能让整条请求崩掉。
        return runCatching { q.joinToString("\n\n") }.getOrNull()
    }

    /** 只看不取（「结果是否已在易失段里」的判据，唤醒措辞要用）。 */
    fun peek(sessionId: String): List<String> = inbox[sessionId]?.toList() ?: emptyList()

    /** 会话被删除时清掉它的内存收件箱：否则这个会话 id 的队列会永久留在静态表里。 */
    fun forget(sessionId: String) {
        if (sessionId.isNotBlank()) inbox.remove(sessionId)
    }

    /** 当前待注入条数（测试/观测用）。 */
    fun pendingCount(sessionId: String): Int = inbox[sessionId]?.size ?: 0

    /**
     * 摘掉**已经内联进某一轮提示词**的那一条回执。
     *
     * 为什么需要它：唤醒体里一旦内联了回执正文，这一段就已经进了模型可见的会话消息；
     * 旁路队列里那条若还留着，之后的消费路径会把它再注入一遍——模型对同一件事回答两次。
     * 所以「内联」与「摘除」必须成对发生，见 [com.mcp.ChatBridge.onAgentAutoWake]。
     *
     * 只摘命中的那**一条**：同一会话可能还有别的回执在等，整队列清空会把它们一起吃掉。
     */
    fun discard(sessionId: String, line: String) {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return
        val q = inbox[sid] ?: return
        // CLQ 的 remove(元素) 是弱一致 CAS：并发写不会抛，命中即摘除。
        runCatching { q.remove(line) }
    }
}
