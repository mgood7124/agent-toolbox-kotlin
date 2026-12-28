package com.mcp.agent.subagent

import com.mcp.agent.AgentOrchestrator
import com.mcp.agent.AgentStopReason
import com.mcp.agent.AgentRunSignal
import com.mcp.agent.AgentTask
import com.mcp.agent.ChildLlmRoute
import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import com.mcp.core.session.AgentInbox
import com.mcp.core.session.AgentInboxState
import com.mcp.core.session.InboxMessage
import com.mcp.core.session.InboxTarget
import com.mcp.core.session.SessionCodec
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.SessionHeader
import com.mcp.core.session.AssistantMessageData
import com.mcp.core.session.InboxSplice
import com.mcp.core.session.SessionObservation
import com.mcp.core.subagent.ChildAgentOptions
import com.mcp.core.subagent.ContinuableCreateRequest
import com.mcp.core.subagent.ContinuableCreateSpec
import com.mcp.core.subagent.LocalSubagentProvider
import com.mcp.core.subagent.StructuredCapture
import com.mcp.core.subagent.SubagentAgentCreateRequest
import com.mcp.core.subagent.SubagentAgentFactory
import com.mcp.core.subagent.SubagentAgentHandle
import com.mcp.core.subagent.SubagentAgentResumeRequest
import com.mcp.core.subagent.SubagentCapabilities
import com.mcp.core.subagent.SubagentComposition
import com.mcp.core.subagent.SubagentError
import com.mcp.core.subagent.SubagentTelemetry
import com.mcp.data.subagent.SubagentSessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `SubagentAgentFactory` 的第一个实现：把现有的 [AgentOrchestrator] 接缝化
 * （照抄 deepseek-harness 的 `subagent-spawn-in-process` + `agent-loop`）。
 *
 * **执行体一行没改**——本类只做三件事：
 * 1. 把接缝的请求翻译成既有编排器要的 [AgentTask]；
 * 2. 跑完之后把 `turn/start` / `user/message` / `assistant/message` / `turn/end`
 *    补写进子会话日志（**没有这些，冷恢复读回来的子会话是空的**）；
 * 3. 把子会话日志与**多轮驱动**暴露成 [SubagentAgentHandle]。
 *
 * 子 Agent 没有角色：AgentType 定义层已下线，这里不再把任何「类型」翻译成执行体的
 * 人格或工具白名单——执行体跑的就是主 Agent 的全套（同提示词、同工具面）。
 *
 * 台账、目录、并发槽、结算通知一概不管——那些已经由
 * `com.mcp.core.subagent.SubagentManager` 接管（AGENTS.md §1.2：单一事实源）。
 *
 * ⚠️ 驱动是**多轮**的（照抄上游 `ReactLoopAgent.kick`）：收件箱里还有活就接着开下一轮，
 * 空了才静止。少这一点，`send_message` 续聊就只是往队列里塞一条没人认领的消息。
 */
class OrchestratorAgentFactory(
    private val orchestrator: AgentOrchestrator,
    private val store: SubagentSessionStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onWarn: (String) -> Unit = {},
) : SubagentAgentFactory {

    override suspend fun create(request: SubagentAgentCreateRequest): SubagentAgentHandle {
        val handle = OrchestratorSubagentHandle(request.sessionId, store, onWarn)
        handle.materialize(request.header)
        handle.prepare(scope, orchestrator, SubagentRunPlan(
            parentSessionId = request.header.parentSession.orEmpty(),
            cwd = request.header.cwd,
            depth = request.depth,
            llmRoute = request.llmRoute,
            outputJson = request.outputSchema != null,
            planOnly = request.planOnly,
        ), request.outputSchema)
        // ⚠️ **这里不启动循环**：上游的子 Agent 也是「创建不跑，收到第一条消息才跑」。
        // 提前启动会让第一次请求早于描述符与首轮输入落盘，恢复出来的是个没有身份的会话。
        return handle
    }

    override suspend fun resume(request: SubagentAgentResumeRequest): SubagentAgentHandle {
        val handle = coldHandle(request.sessionId)
        // 恢复出来的路由**只认请求里给的那些**（管理器从描述符折出来再传进来）：
        // 日志说它是谁就是谁，不给任何默认值兜底。
        handle.prepare(scope, orchestrator, SubagentRunPlan(
            parentSessionId = handle.headerValue().parentSession.orEmpty(),
            cwd = handle.headerValue().cwd,
            depth = request.depth,
            llmRoute = request.llmRoute,
            outputJson = request.outputSchema != null,
            // 只读 plan 模式随描述符落盘，恢复时必须原样还原（否则只读 Critic 会被冷恢复成可写）。
            planOnly = request.planOnly,
        ), request.outputSchema)
        return handle
    }

    override suspend fun read(sessionId: String): com.mcp.core.subagent.SubagentResumeView {
        val obs = store.coldRead(sessionId)
            ?: throw SubagentError(
                "子 Agent 会话 " + sessionId + " 已不在磁盘上，无法恢复",
                SubagentError.NOT_RESUMABLE,
            )
        return com.mcp.core.subagent.SubagentResumeView(obs.header, obs.events)
    }

    /** 冷读一个子会话并把磁盘上的事实接进活视图。 */
    private fun coldHandle(sessionId: String): OrchestratorSubagentHandle {
        val obs = store.coldRead(sessionId)
            ?: throw SubagentError(
                "子 Agent 会话 " + sessionId + " 已不在磁盘上，无法恢复",
                SubagentError.NOT_RESUMABLE,
            )
        return OrchestratorSubagentHandle(sessionId, store, onWarn).apply { adopt(obs) }
    }
}

/** 一次驻留期里，子 Agent 每轮运行都要用到的那些不变的输入。 */
data class SubagentRunPlan(
    val parentSessionId: String,
    val cwd: String?,
    val depth: Int,
    /** 子 Agent 的自报名（label）；null = 由执行体退回子会话 id 前 8 位。 */
    val label: String? = null,
    val llmRoute: ChildAgentOptions?,
    val outputJson: Boolean,
    /** 只读计划模式：子 Agent 只能探索并提方案，不能改东西。 */
    val planOnly: Boolean = false,
)

/**
 * 一个子会话的运行时句柄（照抄上游 `ReactLoopAgent` 的运行期表面）。
 *
 * 事件列表是**活视图**：`append` 先进内存再落盘，
 * 于是句柄不必每次都把整份日志从磁盘读回来。
 */
class OrchestratorSubagentHandle(
    override val sessionId: String,
    private val store: SubagentSessionStore,
    private val onWarn: (String) -> Unit = {},
) : SubagentAgentHandle {

    private val events = ArrayList<SessionEvent>()
    private var header: SessionHeader = SessionHeader(id = sessionId, createdAt = System.currentTimeMillis())
    private val inboxSink = ArrayList<InboxSplice>()
    private var inboxState = AgentInboxState()

    /** 本次运行的结构化交卷采集器；没要求则 null。 */
    var capture: StructuredCapture? = null

    /** 已落盘的事件条数；冷恢复的输出边界从它之后算。 */
    val eventCount: Long get() = events.size.toLong()

    @Volatile private var disposed = false
    @Volatile private var driver: Job? = null
    @Volatile private var lastTurn: Long = 0
    /** 当前开着的那一轮；null = 没有未闭合的 turn（中断时才知道该不该补 turn/end）。 */
    @Volatile private var openTurn: Long? = null
    @Volatile private var providerSubSessionId: String? = null
    @Volatile private var lastTelemetry: SubagentTelemetry? = null
    @Volatile private var lastDurationMs: Long = -1L
    private var plan: SubagentRunPlan? = null
    private var runner: AgentOrchestrator? = null
    private var scope: CoroutineScope? = null

    // ── 物化 / 冷恢复 ──────────────────────────────────────────────────────

    /**
     * 写入首屏：**只有 header**。
     *
     * 描述符由管理器追加（照抄上游：子 Agent 的身份只写一次，
     * 而且必须写在第一次请求之前）。这里再写一份占位的，冷恢复折出来的
     * 就会是那份占位——恢复出来的子 Agent 丢掉模型、人格与工具范围，
     * 而它看上去一切正常。
     */
    fun materialize(header: SessionHeader) {
        this.header = header
        store.materialize(sessionId, header, emptyList())
    }

    /** 冷恢复：把磁盘上的事实读进活视图。 */
    fun adopt(obs: SessionObservation) {
        header = obs.header
        // 冷读配平会补上合成的闭合事件；它们**不落盘**，所以要滤掉再当作已存事件。
        events.clear()
        events.addAll(obs.events.filter { it.type != SessionEventTypes.TURN_END || it.data.isNotEmpty() })
        lastTurn = obs.events.count { it.type == SessionEventTypes.TURN_START }.toLong()
        inboxState = AgentInboxFoldAdapter.fold(events)
        // ⚠️ 恢复出来的子 Agent 必须续上**同一个上游会话**：
        // 不接回去就等于新建一个空会话，子 Agent 会「忘了自己刚才说过什么」——
        // 而界面上看着一切正常。
        providerSubSessionId = events
            .lastOrNull { it.type == SessionEventTypes.SUBAGENT_PROVIDER }
            ?.data?.get("subSessionId")
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            ?.takeIf { it.isNotEmpty() }
    }

    fun headerValue(): SessionHeader = header

    /** 装上这次驻留期的运行参数（执行体本身一行不改）。 */
    fun prepare(
        scope: CoroutineScope,
        orchestrator: AgentOrchestrator,
        plan: SubagentRunPlan,
        schema: JsonObject?,
    ) {
        this.scope = scope
        this.runner = orchestrator
        this.plan = plan
        capture = schema?.let { StructuredCapture(it) }
    }

    /** 记录子 Agent 的上游会话 id（DeepSeek 逆向用；无状态后端为 null）。 */
    fun recordProviderSession(subSessionId: String?) {
        appendEvent(
            SessionEvent(
                type = SessionEventTypes.SUBAGENT_PROVIDER,
                seq = eventCount,
                time = System.currentTimeMillis(),
                data = buildJsonObject { put("subSessionId", subSessionId ?: "") },
            )
        )
        providerSubSessionId = subSessionId
    }

    /** 冷恢复时取回 DeepSeek 的服务端会话 id。 */
    fun providerSessionId(): String? {
        val ev = events.lastOrNull { it.type == SessionEventTypes.SUBAGENT_PROVIDER } ?: return null
        val v = (ev.data["subSessionId"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        return v?.takeIf { it.isNotEmpty() }
    }

    /**
     * 把子会话自己的转录取出来（OpenAI 冷恢复要拿它当上下文回放）。
     *
     * ## 为什么必须把工具调用也折进来
     *
     * 只折 user / assistant 文本的话，恢复出来的子 Agent 会看到一个「自己从没调用过工具」
     * 的世界 —— 它明明已经读过文件、跑过命令、写过代码，历史里却只有几段自言自语。
     * 后果不是「少一点上下文」，而是它会**把已经做过的事再做一遍**。
     *
     * ## 成对判据
     *
     * 一条工具调用只有在 **call 与 result 都到了** 时才折成消息。
     * 只有 call 没有 result（进程被杀在中间）时直接丢弃：
     * OpenAI 协议里 assistant(tool_calls) 后面必须跟 tool 消息，
     * 缺一条就是 400 invalid_request_error，而这条路径本来就是「崩溃后恢复」，
     * 恰好最容易遇到半截调用。
     */
    fun transcript(): List<ChatMessage> = foldTranscript(events)



    // ── 驱动（照抄 ReactLoopAgent 的 wakeDriver / kick / turn）──────────────

    override fun wake() {
        if (disposed) return
        val s = scope ?: return
        val already = driver
        if (already != null && already.isActive) return
        // LAZY 是有意的：driver 必须在协程开跑**之前**就被记上，
        // 否则结算观察器会在「驱动刚起、还没认领输入」的窗口里读到静止，
        // 把活着的子 Agent 当成跑完了。
        val job = s.launch(start = CoroutineStart.LAZY) { drive() }
        driver = job
        job.start()
    }

    override fun isIdle(): Boolean = driver?.isCompleted ?: true

    override suspend fun awaitIdle() {
        while (true) {
            val job = driver ?: return
            job.join()
            // 静止期间又来了一条消息 → 驱动已经换了一个，接着等。
            if (driver === job) return
        }
    }

    override suspend fun isLive(): Boolean = driver?.isActive == true

    /** 跑到收件箱空为止（照抄上游 `kick`）。 */
    private suspend fun drive() {
        try {
            while (runTurn()) {}
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onWarn("子 Agent " + sessionId + " 运行失败: " + e.message)
        }
    }

    /**
     * 跑一轮（照抄上游 `turn()` 的骨架）。
     *
     * @return 还有没有下一轮（收件箱里仍有活）
     */
    private suspend fun runTurn(): Boolean {
        val claimed = claimInbox(InboxTarget.NEXT_TURN)
        if (claimed.isEmpty()) return false
        val turn = ++lastTurn
        openTurn = turn
        // ⚠️ 历史快照必须在**写本轮事件之前**取。
        //
        // buildTask 要用它当「这个子 Agent 之前说过什么」。若在 appendUser 之后折，
        // 本轮的输入会被当成历史：
        //   · messages 里出现两条一模一样的任务（seed 折一条 + 首轮又 add 一条 task.task）；
        //   · 且 seedMessages 非空会把请求推进「冷恢复」分支，跳过父会话快照继承。
        // 这不是「首次运行才会踩」的边角：只要 events 里已经写进本轮 user 消息就一定发生。
        val historyEvents = synchronized(events) { events.toList() }
        appendTurnStart(turn)
        claimed.forEach { appendUser(turn, it) }
        val plan = this.plan
        val orch = this.runner
        val startedAt = System.currentTimeMillis()
        val task: AgentTask
        val text: String
        try {
            if (plan == null || orch == null) {
                throw SubagentError(
                    "子 Agent " + sessionId + " 没有装配好就被叫醒了（缺运行参数或执行体）",
                    SubagentError.PERSISTENCE_UNAVAILABLE,
                )
            }
            task = buildTask(plan, claimed, historyEvents)
            // 每轮正文都写进子会话日志：一个 turn 里可能跑十几轮，
            // 只在最后落一条的话，冷恢复出来的转录只剩结论、看不到过程。
            task.onRoundOutput = { roundText -> appendAssistant(turn, roundText) }
            // 任务上下文与工具落盘口都**按这个 task.id 分槽**，不再抢同一个全局槽：
            // 并发的子 Agent 各自写各自的日志（曾经互相顶掉，见 AgentRunSignal.sinks 的 KDoc）。
            StructuredOutputContext.enter(task, capture)
            val prevSignal = AgentRunSignal.bind(task)
            // 工具事件落盘口：挂上之后，这一轮里每次工具调用/结果都会写进子会话日志，
            // 打开子会话就能看到真正的工具卡片，而不是一句「我用了 run_code」。
            AgentRunSignal.bindSink(task) { callId, name, args, result ->
                appendEvent(
                    SessionEvent(
                        type = SessionEventTypes.TOOL_CALL,
                        seq = eventCount,
                        time = System.currentTimeMillis(),
                        data = SessionCodec.encode(
                            ToolCallDataOf(callId = callId, name = name, arguments = clipForLog(args, 2000))
                        ),
                        surfaceOp = null,
                    )
                )
                appendEvent(
                    SessionEvent(
                        type = SessionEventTypes.TOOL_RESULT,
                        seq = eventCount,
                        time = System.currentTimeMillis(),
                        data = SessionCodec.encode(
                            ToolResultDataOf(callId = callId, result = clipForLog(result, 4000))
                        ),
                        surfaceOp = null,
                    )
                )
            }
            text = try {
                orch.runSubagentLoop(task)
            } finally {
                AgentRunSignal.unbindSink(task)
                AgentRunSignal.unbind(prevSignal)
                StructuredOutputContext.exit(task)
            }
        } catch (e: CancellationException) {
            appendTurnEnd(turn, "aborted")
            throw e
        } catch (e: Throwable) {
            onWarn("子 Agent " + sessionId + " 运行失败: " + e.message)
            // 失败**也必须**落一条 assistant 消息，否则转录尾部只剩 user。
            // 冷恢复时 transcript() 把事件按序拼成消息数组，尾部连续同角色消息
            // 会被 OpenAI 直接判 invalid_request；下一轮再失败、又追加一条 user，
            // 于是 user 越堆越多，成了正反馈死循环（真机日志：consecutiveSameRole=4）。
            //
            // 用 {"error": ...} 这个既有形态：下方 appendTurnEnd 的 startsWith 判断
            // 正是认它，前端也按普通 assistant 正文渲染它。
            appendAssistant(turn, "{\"error\": " + escapeJsonText("子Agent异常: " + (e.message ?: "未知错误")) + "}")
            appendTurnEnd(turn, "error")
            lastDurationMs = System.currentTimeMillis() - startedAt
            return inboxState.hasPending
        }
        // 耗时在 finally 之外统一回填：成功/失败/取消三条路径都要有，
        // 在分支里各写一份必然漏掉取消那条（AGENTS.md §4.7）。
        lastDurationMs = System.currentTimeMillis() - startedAt
        lastTelemetry = SubagentTelemetry(
            rounds = task.rounds,
            toolUseCount = task.toolUseCount,
            durationMs = lastDurationMs,
            // usage 未知就整项省略（-1），不要谎报 0。
            totalTokens = task.totalTokens,
        )
        recordProviderSession(task.subSessionId)
        appendAssistant(turn, text)
        // 终态写进 turn/end：结算时的 epochStopReason 只认这一条。
        // 「它在问我」必须与「它做完了」分开落 —— 两者正文形态一样（都是 agent 的收尾文本），
        // 只有这里知道区别（task.needsDecision 是 ask_parent 打的标）。
        // 终态原因**只从 task 推导**，不再嗅正文前缀。
        //
        // 旧写法 `text.startsWith("{\"error\"")` 把协议建在措辞上：空闲超时返回的是
        // `lastContent + "—— 空闲超时…"`，不以 `{"error"` 开头，于是被判成 completed；
        // 主控收到「已完成」，而它一行代码都没写。改一处措辞就会静默失效的判据不能用。
        appendTurnEnd(turn, AgentStopReason.of(task).wire)
        return inboxState.hasPending
    }

    /**
     * 把认领到的输入与这次运行的续接点铸成 [AgentTask]。
     *
     * 两条后端各走各的续接方式（与既有执行体一致）：
     * DeepSeek 逆向上游有服务端会话态，复用它；OpenAI 无状态，回放自己的转录。
     */
    private fun buildTask(
        plan: SubagentRunPlan,
        claimed: List<InboxMessage>,
        historyEvents: List<SessionEvent>,
    ): AgentTask {
        val resume = providerSubSessionId?.takeIf { it.isNotBlank() }
        return AgentTask(
            id = sessionId.hashCode().and(0x7FFFFFFF),
            // 子会话的持久身份：它内部调 send_message 时靠这个说「我是谁」。
            sessionId = sessionId,
            task = claimed.joinToString("\n\n") { it.text },
            parentSessionId = plan.parentSessionId,
            startingDirectory = plan.cwd,
            // 没有 AgentType 了，label 是子 Agent 唯一的自报名。接缝没带 label 时
            // 退回子会话 id 前 8 位——与 UI 侧「childId.take(8)」同一口径，日志与列表对得上。
            label = plan.label ?: sessionId.take(8),
            depth = plan.depth,
            // 三样一起折：模型、token 上限、思考档位。此前只折前两样，
            // 模型显式点名 reasoning_effort 时档位在这一步就被丢掉了（表现为「设了但没生效」）。
            llmRoute = plan.llmRoute?.let {
                ChildLlmRoute.parse(it.model, it.maxTokens, it.reasoningEffort)
            },
            outputJson = plan.outputJson,
            planOnly = plan.planOnly,
            resumeSessionId = resume,
            // 无状态后端没有服务端会话可续：把自己说过的话重新摆一遍。
            // 历史 = 本 turn **之前**的事件；折不出消息时给 null，不给空列表。
            //
            // 旧写法 `events.size > 1` 数的是「有没有事件」，而首轮光是
            // descriptor + inbox/spliced + turn/start 就 > 1 —— 于是首次运行也走冷恢复分支。
            // 折成空列表更糟：AgentOrchestrator 判的是 `seedMessages != null`，
            // 空列表也会把请求推进冷恢复路径，跳过父会话快照继承。
            seedMessages = if (resume == null) foldTranscript(historyEvents).ifEmpty { null } else null,
        )
    }

    // ── SubagentAgentHandle ────────────────────────────────────────────────

    override suspend fun header(): SessionHeader = header

    override suspend fun events(): List<SessionEvent> = synchronized(events) { events.toList() }

    override suspend fun append(type: String, data: JsonObject): Long {
        val ev = SessionEvent(type, eventCount, System.currentTimeMillis(), data)
        appendEvent(ev)
        return ev.seq
    }

    private fun appendEvent(ev: SessionEvent) {
        val count = synchronized(events) {
            events.add(ev)
            events.size
        }
        store.appendLine(sessionId, com.mcp.data.subagent.SubagentEventCodec.encodeLine(ev))
        // 落盘之后打一声招呼：页面要实时上屏，此前只能靠 400ms 轮询全量重扫文件。
        // 挂在**唯一写入口**上（§1.2：同一事实只有一处）—— 换任何别的时机都会漏。
        // 无监听者时是空操作（一次 map 查找），不写盘之外没有额外开销。
        SubagentEventBus.notify(sessionId, count)
    }

    override suspend fun inbox(): AgentInbox {
        // 每条 splice 都落一条事件：待投递内容必须活过进程死亡。
        val handle = this
        return AgentInbox(inboxState) { splice ->
            inboxSink.add(splice)
            handle.appendEvent(
                SessionEvent(
                    type = SessionEventTypes.AGENT_INBOX_SPLICED,
                    seq = handle.eventCount,
                    time = System.currentTimeMillis(),
                    data = SessionCodec.encode(splice),
                )
            )
            inboxState = AgentInboxFoldAdapter.apply(inboxState, SessionEvent(
                type = SessionEventTypes.AGENT_INBOX_SPLICED,
                seq = 0,
                data = SessionCodec.encode(splice),
            ))
        }
    }

    override suspend fun inboxState(): AgentInboxState = inboxState

    override suspend fun claimInbox(target: InboxTarget): List<InboxMessage> = inbox().claim(target)

    override suspend fun cancel(keepInbox: Boolean) {
        // keepInbox=true 时**不**清待投递内容：中断只该打断当前这一轮。
        if (!keepInbox) inbox().clear()
        driver?.cancel()
        // 半截的那一轮必须闭合：开着 turn 收尾，日志就永远配不平，
        // 冷恢复会把它当成「崩溃在半轮」来补合成事件。
        openTurn?.let { appendTurnEnd(it, "aborted") }
    }

    override suspend fun dispose() {
        if (disposed) return
        disposed = true
        driver?.cancel()
        // 开着的 turn 必须闭合。
        //
        // 「一个 turn 开了就必须关」是这条日志的**状态机不变量**，不是某条退出路径的补丁：
        // 少了它，日志永远停在一个未闭合的 turn 上（真机现场 9c8e5297：只有 turn/start、
        // 没有 turn/end），冷读要靠 interruptedTurnClosers 补一个**合成**闭合事件兜住。
        // 合成事件是「崩溃恢复」用的，不该拿来掩盖正常 dispose 路径的漏写。
        // 本调用幂等：appendTurnEnd 在 openTurn == null 时直接返回，
        // 所以 cancel() 已经关过的情况下这里什么也不做。
        openTurn?.let { appendTurnEnd(it, "aborted") }
    }

    override suspend fun structuredResult(): JsonObject? = capture?.captured

    override suspend fun telemetry(): SubagentTelemetry? {
        val base = lastTelemetry ?: return null
        return base.copy(
            rounds = if (base.rounds > 0) base.rounds else 1,
            durationMs = if (lastDurationMs >= 0) lastDurationMs else base.durationMs,
        )
    }

    // ── 边界与输出 ──────────────────────────────────────────────────────────

    private fun appendTurnStart(turn: Long) {
        openTurn = turn
        appendEvent(
            SessionEvent(
                SessionEventTypes.TURN_START, eventCount, System.currentTimeMillis(),
                SessionCodec.encode(com.mcp.core.session.TurnStartData(turn.toInt())),
            )
        )
    }

    private fun appendTurnEnd(turn: Long, kind: String) {
        if (openTurn == null) return
        openTurn = null
        appendEvent(
            SessionEvent(
                SessionEventTypes.TURN_END, eventCount, System.currentTimeMillis(),
                SessionCodec.encode(
                    com.mcp.core.session.TurnEndData(turn.toInt(), com.mcp.core.session.Reason(kind)),
                ),
            )
        )
    }

    private fun appendUser(turn: Long, message: InboxMessage) = appendEvent(
        SessionEvent(
            SessionEventTypes.USER_MESSAGE, eventCount, System.currentTimeMillis(),
            SessionCodec.encode(UserMessageData(turn, ChatMessage(isUser = true, content = message.text))),
            surfaceOp = "append",
        )
    )

    /** 最近一次落盘的 assistant 文本与所属轮次：用于「同一段不写两遍」的幂等判断。 */
    private var lastAssistantText: String? = null
    private var lastAssistantTurn: Long = -1L

    private fun appendAssistant(turn: Long, text: String) {
        if (text.isBlank()) return
        // 幂等：每轮回调已经落过这一轮的正文，收尾路径再落一次同样的文本，
        // 就会在同一个 turn 里出现两条一模一样的 assistant 消息 ——
        // 冷恢复时模型会看到「自己把同一句话说两遍」，而用户以为是重复发送 bug。
        // 判据用整段相等（不做前缀比较）：内容真的改过就该各留一条。
        // ⚠️ 判重必须限定在**同一个 turn 内**：不同 turn 输出同一句话（「好的」「继续」）
        // 是完全合法的两次发言，跨 turn 判重会把第二次静默吞掉。
        if (turn == lastAssistantTurn && text == lastAssistantText) return
        lastAssistantTurn = turn
        lastAssistantText = text
        appendEvent(
            SessionEvent(
                SessionEventTypes.ASSISTANT_MESSAGE, eventCount, System.currentTimeMillis(),
                SessionCodec.encode(
                    AssistantMessageData(
                        turn = turn.toInt(), step = 1,
                        message = ChatMessage(isUser = false, content = text),
                    )
                ),
                surfaceOp = "append",
            )
        )
    }

    /**
     * 把文本转义成可安全嵌进 JSON 字符串字面量的内容（不含首尾引号）。
     *
     * 失败原因里常带引号、反斜杠与换行（上游报错原文回灌就是如此），
     * 不转义会让那条 {"error": ...} 变成非法 JSON：页面解析失败、消息反而丢了，
     * 比留着连续 user 更糟。
     *
     * 全部按码点处理，不写反斜杠字面量 —— 少一处转义就少一处自己把自己坑到的机会。
     */
    /**
     * 日志落盘专用的截断：**保头 + 保尾**，中间标出丢了多少。
     *
     * 为什么不能 `text.take(n)`：工具结果的信息密度两头高、中间低 ——
     * 头是结论与定位信息，尾是报错与退出码，中间才是刷屏的正文。
     * 硬截前 N 的结果就是：真机日志里 pow 的 10 条工具结果有 6 条「正好 4000 字符」，
     * 尾部全丢；而尾部恰恰是「命令退出码 / 异常栈最后一行 / 文件末尾」。
     *
     * 按 **code point** 切（不是 UTF-16 code unit）：emoji 与 CJK 扩展区是代理对，
     * `take(n)` 可能把它拦腰切断，产出孤立代理 —— 该字符串再写进 JSON 日志时
     * 会变成非法转义，冷读整篇失败。
     */
    private fun clipForLog(text: String, budget: Int): String {
        val cps = text.codePointCount(0, text.length)
        if (cps <= budget) return text
        // 头尾 3:1 —— 与 ContextCompactor.pruneToolResults 的 4096/1024 同比例，
        // 两处口径一致，读日志的人和被喂给模型的内容看到的是同一个形状。
        val headCp = budget * 3 / 4
        val tailCp = budget - headCp
        val head = text.substring(0, text.offsetByCodePoints(0, headCp))
        val tail = text.substring(text.offsetByCodePoints(text.length, -tailCp))
        val removed = cps - headCp - tailCp
        return head + "\n…[日志截断 " + removed + " 字符]…\n" + tail
    }

    private fun escapeJsonText(raw: String): String {
        val bs = 92.toChar()
        val quote = 34.toChar()
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                bs -> sb.append(bs).append(bs)
                quote -> sb.append(bs).append(quote)
                10.toChar() -> sb.append(bs).append('n')
                13.toChar() -> sb.append(bs).append('r')
                9.toChar() -> sb.append(bs).append('t')
                else -> if (ch.code < 0x20) {
                    sb.append(bs).append('u').append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }
}

/** `user/message` 的载荷。 */
@kotlinx.serialization.Serializable
data class UserMessageData(val turn: Long, val message: ChatMessage)

/** `tool/call` 的载荷（纯日志事件，不进模型历史）。 */
@kotlinx.serialization.Serializable
data class ToolCallDataOf(val callId: String, val name: String, val arguments: String)

/** `tool/result` 的载荷。 */
@kotlinx.serialization.Serializable
data class ToolResultDataOf(val callId: String, val result: String)

/** inbox 折的薄适配：把事件流折回当前状态。 */
object AgentInboxFoldAdapter {
    fun fold(events: List<SessionEvent>): AgentInboxState =
        com.mcp.core.session.AgentInboxFold.fold(events)

    fun apply(state: AgentInboxState, event: SessionEvent): AgentInboxState =
        com.mcp.core.session.AgentInboxFold.apply(state, event)
}

/**
 * **spawn 后端**：全新子 Agent，不继承父会话任何历史（照抄
 * deepseek-harness 的 `subagent-spawn-in-process`）。
 */
class KotlinSubagentProvider(
    override val name: String = "spawn",
) : LocalSubagentProvider {
    override val capabilities = SubagentCapabilities(
        agentOptions = true,
        agentPreset = true,
        outputSchema = true,
        depthLimit = true,
    )
    override val inheritsParentContext = false

    override suspend fun prepareContinuable(request: ContinuableCreateRequest): ContinuableCreateSpec =
        ContinuableCreateSpec(seed = null)
}

/**
 * **fork 后端**：把父会话**已完成轮次**的前缀铺进子会话
 * （照抄 deepseek-harness 的 `subagent-fork-in-process`）。
 *
 * 一次性快照：fork 之后父会话的新轮次不会再进子 Agent。
 */
class ForkSubagentProvider(
    /** 取父会话已完成轮次前缀；由 :app 接上 `SessionStateStore`。 */
    private val forkPrefix: suspend (parentSessionId: String) -> List<SessionEvent>,
    override val name: String = "fork",
) : LocalSubagentProvider {
    // fork 不支持独立预设：它铺的就是父会话的上下文，挂另一个预设会自相矛盾。
    override val capabilities = SubagentCapabilities(
        agentOptions = true,
        agentPreset = false,
        outputSchema = true,
        depthLimit = true,
    )
    override val inheritsParentContext = true

    override suspend fun prepareContinuable(request: ContinuableCreateRequest): ContinuableCreateSpec =
        ContinuableCreateSpec(seed = forkPrefix(request.parentSessionId).takeIf { it.isNotEmpty() })
}

/**
 * 把子会话事件流折成「能喂回 OpenAI 的转录」。
 *
 * 抽成顶层纯函数而不是留在 [OrchestratorSubagentHandle] 里，是为了让它能被 JVM 单测
 * 直接钉住 —— 这段逻辑的每个分支都对应一条会让冷恢复 400 的协议约束，
 * 靠真机试错验证的成本远高于一条断言。
 *
 * **成对判据**：一条工具调用只有在 call 与 result **都到了** 时才折成消息。
 * 只有 call 没有 result（进程被杀在中间）时直接丢弃 —— 这是「崩溃后恢复」路径，
 * 最容易遇到半截调用，而 OpenAI 对「assistant(tool_calls) 后缺 tool 消息」直接 400。
 */
internal fun foldTranscript(events: List<SessionEvent>): List<ChatMessage> {
    val out = ArrayList<ChatMessage>()
    // callId → (名字, 入参)，等待对应的 result 到达
    val awaiting = LinkedHashMap<String, Pair<String, String>>()
    for (e in events) {
        when (e.type) {
            SessionEventTypes.ASSISTANT_MESSAGE ->
                SessionCodec.decodeOrNull<AssistantMessageData>(e.data)?.message?.let { out.add(it) }
            SessionEventTypes.USER_MESSAGE ->
                SessionCodec.decodeOrNull<UserMessageData>(e.data)?.message?.let { out.add(it) }
            SessionEventTypes.TOOL_CALL -> {
                val c = SessionCodec.decodeOrNull<ToolCallDataOf>(e.data) ?: continue
                awaiting[c.callId] = c.name to c.arguments
            }
            SessionEventTypes.TOOL_RESULT -> {
                val r = SessionCodec.decodeOrNull<ToolResultDataOf>(e.data) ?: continue
                val call = awaiting.remove(r.callId) ?: continue
                out.add(
                    ChatMessage(
                        isUser = false,
                        content = "",
                        toolCall = ToolCallData(
                            id = r.callId,
                            name = call.first,
                            arguments = call.second,
                            result = r.result,
                        ),
                    )
                )
            }
        }
    }
    return out
}
