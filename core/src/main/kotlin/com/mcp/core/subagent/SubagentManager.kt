package com.mcp.core.subagent

import com.mcp.LogStore
import com.mcp.core.session.AgentInbox
import com.mcp.core.session.AgentInboxState
import com.mcp.core.session.InboxMessage
import com.mcp.core.session.InboxTarget
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.SessionHeader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 任务正文指纹：在途去重的唯一判据（压掉空白、截前 240 字）。
 *
 * 为什么要压空白：模型每次生成的正文换行/缩进都不一样，不压的话同一件事会被当成两件，
 * 去重形同虚设。截断则是因为子 Agent 的任务是长提示词，尾部那点措辞差异不该影响判同。
 *
 * 放顶层而不是塞进类里：它是**纯函数**，与任何一个管理器实例无关，
 * 单测可以直接调，不必先造一个带工厂与生命周期的壳（AGENTS.md §7.5）。
 */
internal fun promptKey(prompt: String): String =
    prompt.replace(Regex("\\s+"), " ").trim().take(240)

// ── 接缝（本仓新增，替代上游的 ctx.agents.create/resume）────────────────────

/**
 * 一个子 Agent 的运行时句柄（照抄上游 `Agent` 的运行期表面）。
 *
 * **接缝的边界照抄上游**：管理器拥有身份、组合、投递、冷恢复与释放的全过程，
 * 后端只负责「让这个子会话跑起来」。句柄暴露的都是**已发生的事实**，
 * 不给后端任何能绕开管理器判断的入口。
 *
 * 三条纪律与上游一一对应：
 * - [wake] / [isIdle] / [awaitIdle] = `agent.wakeDriver()` / `agent.status` / `agent.whenIdle()`。
 *   **没有它们，结算观察器就没有「子 Agent 干完了」这个信号**——子 Agent 跑完不会
 *   自己去通知父会话，观察器必须能等到它静止。
 * - [claimInbox] = `agent.inbox.claim()`：**驱动在轮次边界自己认领输入**，
 *   不是管理器推给它。上游的整个 parked 机制就建立在「驱动自己来取」上。
 * - [dispose] 只释放资源，不负责结算——结算归管理器。
 */
interface SubagentAgentHandle {
    /** 子会话 id。 */
    val sessionId: String

    /** 当前子会话头。 */
    suspend fun header(): SessionHeader

    /** 本地子会话自己的事件（已配平）。 */
    suspend fun events(): List<SessionEvent>

    /** 追加一条事件；返回落盘后的 seq。 */
    suspend fun append(type: String, data: JsonObject): Long

    /** 收件箱（持久化的两条 FIFO）。 */
    suspend fun inbox(): AgentInbox

    /** 收件箱当前状态（只读）。 */
    suspend fun inboxState(): AgentInboxState

    /** 认领这一步该处理的输入。 */
    suspend fun claimInbox(target: InboxTarget): List<InboxMessage>

    /** 取消当前轮；[keepInbox] 为 true 时保留未认领的输入。 */
    suspend fun cancel(keepInbox: Boolean)

    /** 等到静止（照抄上游 `agent.whenIdle()`）。可重复 await。 */
    suspend fun awaitIdle()

    /** 现在是否静止（照抄上游 `agent.status === 'idle'`）。 */
    fun isIdle(): Boolean

    /**
     * 叫醒驱动（照抄上游 `agent.wakeDriver()`）。
     *
     * 投递必须经由它：闲置的子 Agent 收到消息后要**自己开新一轮**，
     * 直接往收件箱里塞一条只会让它「收得到、跑不起来」。
     */
    fun wake()

    /** 释放句柄；幂等。 */
    suspend fun dispose()

    /** 本次运行交卷的结构化结果；没要求或没交卷则 null。 */
    suspend fun structuredResult(): JsonObject?

    /**
     * 本次运行的量化遥测（AGENTS.md §4.7）。
     *
     * **未知就整项省略**：把「上游没返回 usage」写成 0，等于告诉主控
     * 「这次委派几乎没花钱」，结论正好反过来。
     */
    suspend fun telemetry(): SubagentTelemetry?

    /** 是否仍在运行期里活着。 */
    suspend fun isLive(): Boolean
}

/**
 * 「创建一个子 Agent」的能力。
 *
 * 恢复与新建分成两个方法（上游用 `create === undefined` 分流）：
 * 不靠「有没有传这个字段」来分流，那种写法在 Kotlin 里很容易变成默认路径。
 */
interface SubagentAgentFactory {

    /** 新建一个子会话。 */
    suspend fun create(request: SubagentAgentCreateRequest): SubagentAgentHandle

    /**
     * 恢复一个已落盘的子会话（照抄上游 `ctx.agents.resume`）。
     *
     * 与 [create] 的差别只有一处：**日志已在盘上，不得重新物化**。
     * 组合、路由与恢复后的新一轮运行都由调用方给定——
     * 恢复出来的不是「同一个对象的延续」，而是「同一份日志的又一次驻留」。
     */
    suspend fun resume(request: SubagentAgentResumeRequest): SubagentAgentHandle

    /**
     * 冷读一个已落盘的子会话，**只给事实、不给句柄**（照抄上游 @BT@query.observeSession@BT@）。
     *
     * 为什么要单独一步：恢复所需的组合与路由是从描述符里折出来的，
     * 而描述符要先读到日志才知道。合成一步就得「先开一个不知道配什么的句柄，
     * 读完再扔掉重开」——两次打开同一份日志，谁也不知道哪一份是活的。
     */
    suspend fun read(sessionId: String): SubagentResumeView
}

/** 冷读一个子会话得到的事实（不持有任何运行期资源）。 */
data class SubagentResumeView(
    val header: SessionHeader,
    /** 已配平的事件（冷读补出来的合成事件不在其中）。 */
    val events: List<SessionEvent>,
)

/** 创建子 Agent 所需的一切。 */
data class SubagentAgentCreateRequest(
    val sessionId: String,
    val header: SessionHeader,
    /** fork 种子；null = 全新子会话。 */
    val seed: List<SessionEvent>? = null,
    val composition: SubagentComposition? = null,
    /** 首轮要交给子 Agent 的正文。 */
    val initialPrompt: String,
    val depth: Int,
    val maxRounds: Int,
    val timeoutMs: Long,
    val llmRoute: ChildAgentOptions? = null,
    val outputSchema: JsonObject? = null,
    val telemetry: SubagentTelemetry,
    /** 只读计划模式（见 SubagentStartRequest.planOnly）。 */
    val planOnly: Boolean = false,
)

/** 恢复一个已落盘子会话所需的一切（照抄上游 `agents.resume` 的参数面）。 */
data class SubagentAgentResumeRequest(
    val sessionId: String,
    /** 恢复请求携带的路由与组合；日志本身由工厂冷读。 */
    val llmRoute: ChildAgentOptions? = null,
    val composition: SubagentComposition? = null,
    val depth: Int = 0,
    val outputSchema: JsonObject? = null,
    /** 恢复时还原只读 plan 模式（描述符里记着）。 */
    val planOnly: Boolean = false,
)

// ── 激活态 ─────────────────────────────────────────────────────────────────

/**
 * 一次受管的驻留期。
 *
 * `closing` 是**同步发布**的关闭事务（照抄上游）：它一旦被置上，
 * 投递立刻以 `ACTIVATION_CLOSING` 被拒、中断变成 no-op。
 * 先关准入再放句柄，晚到的活就进不来一个正在被释放的 Agent。
 */
class Activation(
    val childId: String,
    val parentSessionId: String,
    val providerName: String,
    /** 人话标签（模型在委派时自取，供 list_agents 辨认）。 */
    val label: String,
    /** 本次是否要求了结构化输出（决定「声明了却没交卷」要不要降级为失败）。 */
    @Volatile var structuredRequested: Boolean = false,
    val resource: ActivationResource,
    val observer: ActivationObserver,
    val delivery: SubagentDelivery,
) {
    /** 并发槽的归还函数。 */
    var releaseSlot: () -> Unit = {}


    /** 本次激活占用的子 Agent 身份（用于精确的释放与授权）。 */
    var ownedChildren: MutableSet<String> = LinkedHashSet()

    /**
     * 是否有过一次被接受的投递（照抄上游 `announced`）。
     *
     * 从未被接受过的驻留期是「调用方被告知它不存在」的那一个——
     * 收尾时不欠父会话一份结算说明。
     */
    @Volatile
    var announced: Boolean = false

    /** 关闭事务；null = 未关闭。**同步发布**，见 KDoc。 */
    @Volatile
    var closing: CompletableDeferred<Unit>? = null

    /** 结算结果。 */
    val result = CompletableDeferred<SubagentResult>()

    /** 本地失败记账。 */
    val failures = LocalFailureLog()

    /** 收件箱变更时重新武装的唤醒令牌。 */
    @Volatile
    var poke: CompletableDeferred<Unit> = CompletableDeferred()

    /** 唤醒结算观察器。 */
    fun wake() {
        val old = poke
        poke = CompletableDeferred()
        old.complete(Unit)
    }

    fun isClosing(): Boolean = closing != null
}

// ── 管理器 ─────────────────────────────────────────────────────────────────

/**
 * 子 Agent 编排管理器（照抄 deepseek-harness
 * packages/subagent/subagent/src/manager.ts）。
 *
 * 它拥有一次子 Agent 驻留期的**全部**决策：物化、公告、结算、释放、
 * 冷恢复与授权。后端只提供「跑起来」的能力。
 *
 * 三条与上游同源的主线：
 * 1. **结算是观察出来的，不是通知出来的**：子 Agent 跑完不会自己说话，
 *    [watchLocalSettlement] 盯着它的静止信号与收件箱，判定 READY 才收尾（:1024）。
 * 2. **收尾只有一个入口**：[close] 记忆化关闭事务，成功、失败、超时、取消
 *    四条路径都经过 [finishDisposal]（:770）。
 * 3. **投递、判定与释放共用一把子锁**（:1030）：判定与收尾之间收件箱可能又变了。
 */
class SubagentManager(
    private val factory: SubagentAgentFactory,
    private val lifecycle: SubagentLifecycleEmitter,
    /** 把结算通知投递给父会话；由 :app 接到既有易失段通路（AGENTS.md §1.3）。 */
    private val deliverToParent: (parentSessionId: String, notice: SettlementNotice) -> Unit,
    private val onWarn: (String) -> Unit = {},
    /**
     * 委派深度上限。
     *
     * 这里**按需读取**（lambda）而不是构造时快照成 Int，理由:
     * 设置页允许用户随时改 `agent_max_depth`，而这个对象是长生命周期的
     *（`ToolRuntime.create` 建一次，活到进程结束）。快照成 Int 的话，
     * 「设置里调到 3」对已在运行的 App 不生效，要重启才行 ——
     * 而工具面那一侧（`AgentDepth.maxDepth`）是每轮现读的，两处又对不上。
     *
     * 默认给 core 的 1（最紧的一档）：没有接入方时宁可挡住，也不要放开。
     */
    private val maxDepthProvider: () -> Int = { SubagentDepth.DEFAULT_MAX_DEPTH },
    private val maxActive: Int = 8,
    /**
     * 这个深度的子 Agent **有没有**给父会话发消息的工具（照抄上游
     * @BT@isAdjacentAgentSendMessageTool(tools.get('send_message', child))@BT@ 的判据）。
     *
     * 为什么要问后端：交回指引是写进子 Agent 首轮任务的**正文**，
     * 让一个压根没有该工具的子 Agent 去调用它，等于教它做一件做不到的事——
     * 它会如实回报「环境不存在 send_message 工具」，然后把结果压在正文里没人收。
     * 由 :app 注入（那里才知道工具面与深度预算），默认照旧给。
     */
    private val childCanMessageParent: (depth: Int) -> Boolean = { true },
) {

    /** 活着的激活态：子会话 id → 激活态。**进程级，永不落盘**（照抄上游）。 */
    /**
     * 两个会话是不是**同一个团队**（同一棵子 Agent 树的根）。
     *
     * 由 :app 接到 TeamRoot（:core 不认会话表）。没接时默认“只有一个会话才算同队”，
     * 等于保持旧行为（兄弟互发仍被拒），不会因为没接线而放宽权限。
     */
    var sameTeam: (String, String) -> Boolean = { a, b -> a == b }

    private val resident = LinkedHashMap<String, Activation>()

    /** 每棵激活树一棵的容量池；根父会话自己不占槽。 */
    private val rootPools = HashMap<String, ActivationPool>()

    /** 每个子 Agent 一把锁：投递、判定与收尾共用（照抄上游 ChildLock）。 */
    private val locks = HashMap<String, ChildLock>()

    /**
     * 结算观察器与关闭事务的执行域（上游是 detached 的 `void (async …)()`）。
     *
     * 用 [SupervisorJob]：一个子 Agent 的收尾失败绝不能带倒别的子 Agent。
     */
    private val watcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 当前在册的子 Agent（可列举）。 */
    fun listResident(): List<Activation> = synchronized(resident) { resident.values.toList() }

    // ── 在途任务去重（同一父会话下，同一段任务正文不许起第二个子 Agent）──

    /** 父会话 id -> (任务正文指纹 -> 子 Agent id)。进程内状态，结算即释放。 */
    private val inflight = ConcurrentHashMap<String, MutableMap<String, String>>()

    /**
     * **已经把终态回报给父会话**的子 Agent。
     *
     * 为什么要这个闩：结算通知会驱动父会话自动续跑一轮，而续跑又以一条 user 消息进父会话。
     * 子 Agent 被用户打开、继续聊几轮之后**会再次结算**，再报一次就再插一条 user ——
     * 攒够了 OpenAI 直接判 invalid_request（真机日志：尾部两条连续 user，consecutiveSameRole=1）。
     *
     * 语义：**一个子会话的终态只回报父会话一次**。之后用户可以随便续聊，
     * 但那些回合是他跟子 Agent 之间的对话，不是子 Agent 在向主控交作业，不必再惊动主控。
     * 父 Agent 自己要结果，agent_status / send_message 都还在。
     *
     * ⚠️ **出册时不要清它**：子 Agent 每跑完一轮就从在册表里摘掉一次（结算即出册），
     * 清了等于下一轮又变回「首次回报」—— 用户续聊一次报一次，正是要治的那个毛病。
     * 它只随进程结束而消失，量级等同子会话目录上限，可以不管。
     *
     * 进程内状态即可：重启后在册表是空的，被续聊的子 Agent 要先重新激活才会再次结算，
     * 那时它是「本进程第一次回报」，闩自然从零开始 —— 不会漏报。
     */
    private val reportedToParent = ConcurrentHashMap.newKeySet<String>()


    /** 子 Agent id -> 父会话 id；释放时据此找回它占的那个指纹。 */
    private val inflightOwner = ConcurrentHashMap<String, String>()

    /**
     * 同一父会话下，**同一段任务正文**是否已有在跑的子 Agent；没有则 null。
     *
     * 为什么需要它：模型拿到一份不中意的结果会**原地再委派一次**，于是用户看到两条长得
     * 一模一样、只是 label 多个「2」的子会话，各自烧一遍 token。现场证据（21:15 那次）：
     * 第一个子 Agent 够不着 bash、只交出半截结果，父控就又起了一个，两个撞同一堵墙。
     *
     * 这里原本靠 AgentOrchestrator 的「同类型去重」拦着，而它随 AgentType 那一层一起下线了。
     * 判据换成**任务正文**——类型没了，正文总还在，而且它才是「同一件事」的真实身份。
     *
     * 刻意**不做**语义相似判断：宁可放过两条措辞相近但确实不同的活，也不误杀。
     */
    fun duplicateInFlight(parentSessionId: String, prompt: String): String? {
        if (parentSessionId.isBlank() || prompt.isBlank()) return null
        return inflight[parentSessionId]?.get(promptKey(prompt))
    }

    private fun registerInflight(parentSessionId: String, prompt: String, childId: String) {
        if (parentSessionId.isBlank() || prompt.isBlank()) return
        val m = inflight.computeIfAbsent(parentSessionId) { ConcurrentHashMap() }
        synchronized(m) { m[promptKey(prompt)] = childId }
        inflightOwner[childId] = parentSessionId
    }

    private fun releaseInflight(childId: String) {
        val parent = inflightOwner.remove(childId) ?: return
        val m = inflight[parent] ?: return
        synchronized(m) { m.entries.removeIf { it.value == childId } }
        if (m.isEmpty()) inflight.remove(parent, m)
    }



    fun getResident(childId: String): Activation? = synchronized(resident) { resident[childId] }

    /**
     * 启动一个子 Agent。
     *
     * 分流判据是**结构性的**：本地后端（[LocalSubagentProvider]）走可续接路径，
     * 其余走一次性外部路径。两条路径拿到的是完全不同的能力，
     * 所以判据不能靠配置项——写错一次就会让「可续接」变成「只能跑一次」。
     */
    suspend fun start(
        provider: SubagentProvider,
        spec: SubagentActivationSpec,
    ): StartedActivation {
        val childDepth = SubagentDepth.resolveChildDepth(spec.request.parentDepth, maxDepthProvider())
        return if (provider is LocalSubagentProvider) {
            startLocal(provider, spec, childDepth)
        } else {
            startExternal(provider, spec, childDepth)
        }
    }

    /** 已启动的一次执行。 */
    class StartedActivation(
        val activation: Activation,
        /** 本地子 Agent 接受首条消息后的 id。 */
        val messageId: String?,
        private val disposer: suspend () -> Unit,
    ) {
        suspend fun result(): SubagentResult = activation.result.await()

        suspend fun dispose() = disposer()
    }

    // ── 本地（可续接）路径 ────────────────────────────────────────────────

    private suspend fun startLocal(
        provider: LocalSubagentProvider,
        spec: SubagentActivationSpec,
        childDepth: Int,
    ): StartedActivation {
        val childId = spec.childId ?: UUID.randomUUID().toString()
        assertChildIdAvailable(childId)
        val pool = rootPool(spec.request.parentSessionId)
        val release = pool.reserve()
        val header = SessionHeader(
            id = childId,
            createdAt = System.currentTimeMillis(),
            parentSession = spec.request.parentSessionId,
            origin = SubagentArchiveAdmission.ORIGIN_SUBAGENT,
            delegationDepth = childDepth,
            cwd = spec.request.cwd,
            isSeeded = false,
        )
        val prepared = provider.prepareContinuable(
            ContinuableCreateRequest(
                cwd = spec.request.cwd ?: "",
                sessionId = childId,
                parentSessionId = spec.request.parentSessionId,
                parentDepth = spec.request.parentDepth,
            )
        )
        val handle = factory.create(
            SubagentAgentCreateRequest(
                sessionId = childId,
                header = header.copy(
                    isSeeded = prepared.seed != null,
                    inheritedEventCount = (prepared.seed?.size ?: 0).toLong(),
                ),
                seed = prepared.seed,
                composition = null,
                initialPrompt = spec.request.prompt,
                depth = childDepth,
                maxRounds = 0,
                timeoutMs = 0,
                llmRoute = spec.request.agentOptions,
                outputSchema = spec.request.outputSchema,
                telemetry = SubagentTelemetry(),
                planOnly = spec.request.planOnly,
            )
        )
        val activation = Activation(
            childId = childId,
            parentSessionId = spec.request.parentSessionId,
            providerName = provider.name,
            label = spec.label,
            resource = ActivationResource.Local(childId, handle, handle.eventsSize()),
            observer = createObserver(provider.name, childId, spec.request.parentSessionId),
            delivery = spec.delivery,
        )
        activation.releaseSlot = release
        activation.structuredRequested = spec.request.outputSchema != null
        try {
            // 顺序是契约（照抄上游 materializeTracked → submitMaterialized）：
            // 描述符 → 发布 → 认领归属 → 发 start 边 → 投递首轮 → 才公告（开结算观察器）。
            // 描述符必须落在第一次请求之前，它是恢复的唯一依据；
            // 观察器必须落在投递之后，否则它会在首轮输入还没进门时就判定「空收件箱 → READY」。
            appendDescriptor(handle, spec.request, provider.name, spec.label)
            publish(activation)
            // 在途登记紧跟 publish：这一刻起它就算「有活儿在干」，重复委派会被 duplicateInFlight 挡。
            registerInflight(spec.request.parentSessionId, spec.request.prompt, childId)
            acquireOwnership(spec.request.parentSessionId, childId)
            activation.observer.start(true)
            val messageId = submit(
                activation,
                // 可续接子 Agent 的首轮任务要明说「结束前先发消息」——
                // 父会话拿不到它的中间过程，不明说它会以为干完活就等于交付。
                // 但**只有真的拿得到那个工具时才说**（见 [childCanMessageParent]）。
                if (childCanMessageParent(childDepth)) {
                    withContinuableReturnGuidance(spec.request.parentSessionId, spec.request.prompt)
                } else {
                    spec.request.prompt
                },
                from = spec.request.parentSessionId,
                target = InboxTarget.NEXT_TURN,
            )
            announce(activation)
            // 回执的 dispose 必须走记忆化的关闭事务（照抄上游 @BT@receipt@BT@）：
            // 直接调 finishDisposal 会与结算观察器抢跑，两边各收尾一次。
            return StartedActivation(activation, messageId) { dispose(activation).await() }
        } catch (e: Throwable) {
            // 发布前的失败**不发任何生命周期边**（照抄上游）。
            rollbackUnpublished(activation, e)
            throw e
        }
    }

    // ── 外部（一次性）路径 ────────────────────────────────────────────────

    private suspend fun startExternal(
        provider: SubagentProvider,
        spec: SubagentActivationSpec,
        childDepth: Int,
    ): StartedActivation {
        val cwd = spec.request.cwd
            ?: throw SubagentError(
                "外部后端 '" + provider.name + "' 必须指定工作目录（它没有可继承的当前目录）",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        val run = provider.start(ResolvedSubagentStartRequest(spec.request, cwd))
        assertChildIdAvailable(run.id)
        val activation = Activation(
            childId = run.id,
            parentSessionId = spec.request.parentSessionId,
            providerName = provider.name,
            label = spec.label,
            resource = ActivationResource.External(run),
            observer = createObserver(provider.name, run.id, spec.request.parentSessionId),
            delivery = spec.delivery,
        )
        activation.releaseSlot = rootPool(spec.request.parentSessionId).reserve()
        publish(activation)
        registerInflight(spec.request.parentSessionId, spec.request.prompt, run.id)
        activation.observer.start(false)
        // 外部后端**不接受后续消息**：start 之后就是一次性执行。
        announce(activation)
        return StartedActivation(activation, messageId = null) { dispose(activation).await() }
    }

    // ── 公共机制 ───────────────────────────────────────────────────────────

    private fun createObserver(provider: String, childId: String, parentSessionId: String) =
        ActivationObserver(lifecycle, provider, childId, parentSessionId)

    private fun assertChildIdAvailable(childId: String) {
        if (synchronized(resident) { resident.containsKey(childId) }) {
            throw SubagentError(
                "子 Agent 会话 id '" + childId + "' 已被占用",
                SubagentError.DUPLICATE_CHILD,
            )
        }
    }

    private fun publish(activation: Activation) {
        synchronized(resident) { resident[activation.childId] = activation }
    }

    /** 一棵激活树的容量池；根父会话自己不占槽，后代共享它。 */
    private fun rootPool(parentSessionId: String): ActivationPool = synchronized(rootPools) {
        rootPools.getOrPut(parentSessionId) { ActivationPool(maxActive) }
    }

    private fun handleOf(activation: Activation): SubagentAgentHandle? =
        (activation.resource as? ActivationResource.Local)?.handle

    private fun requireLocalHandle(activation: Activation): SubagentAgentHandle =
        handleOf(activation)
            ?: throw SubagentError(
                "子 Agent " + activation.childId + " 不是可续接的本地运行，不接受后续消息",
                SubagentError.NOT_CONTINUABLE,
            )

    private suspend fun <T> withChildLock(childId: String, block: suspend () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(childId) { ChildLock() } }
        val held = lock.enter(childId)
        held.previous?.await()
        return try {
            block()
        } finally {
            held.close()
        }
    }

    private suspend fun rollbackUnpublished(activation: Activation, error: Throwable) {
        runCatching {
            when (val r = activation.resource) {
                is ActivationResource.External -> r.run.dispose()
                is ActivationResource.Local -> r.handle.dispose()
            }
        }.onFailure { onWarn("子 Agent " + activation.childId + " 发布前失败，释放时又出错: " + it.message) }
        synchronized(resident) { resident.remove(activation.childId) }
        releaseInflight(activation.childId)
        releaseOwnership(activation.childId)
        activation.releaseSlot()
        activation.result.completeExceptionally(error)
    }

    /**
     * 公告这次驻留期，开始盯结算（照抄上游 `announce`）。
     *
     * 幂等：重复投递到同一个已公告的驻留期不会开出第二个观察器。
     */
    private fun announce(activation: Activation) {
        if (activation.announced) return
        activation.announced = true
        if (activation.resource is ActivationResource.Local) {
            watchLocalSettlement(activation)
        } else {
            val run = (activation.resource as ActivationResource.External).run
            watcherScope.launch {
                runCatching { run.result() }
                    .onFailure { onWarn("子 Agent " + activation.childId + " 的外部运行失败: " + renderThrown(it)) }
                close(activation) { finishDisposal(activation, stop = false) }.await()
            }
        }
    }

    /**
     * 盯本地子 Agent 的自然结算（照抄上游 `watchLocalSettlement`，manager.ts:1024）。
     *
     * 循环：等静止 → 判定 → READY 则收尾，否则等被 wake 叫醒重来。
     * RETRY 分支不可省：判定与收尾之间收件箱可能又变了，
     * 顺序错了会把「还有活没干」判成「干完了」。
     *
     * **这个观察器就是子 Agent 跑完之后唯一会说话的地方**——
     * 循环自己结束不会通知任何人（上游如此），漏了它就表现为
     * 「子 Agent 干完了、模型却收不到任何结果」。
     */
    private fun watchLocalSettlement(activation: Activation) {
        val handle = requireLocalHandle(activation)
        watcherScope.launch {
            while (true) {
                val observation = activation.poke
                handle.awaitIdle()
                if (activation.isClosing()) return@launch
                val readiness = withChildLock(activation.childId) { settlementState(activation, observation) }
                when (readiness) {
                    SettlementState.CLOSED -> return@launch
                    SettlementState.RETRY -> continue
                    SettlementState.WAIT -> {
                        observation.await()
                        continue
                    }
                    SettlementState.READY -> Unit
                }
                // 收尾前再确认一次：判定与收尾之间日志可能又长了（照抄上游的 finalSeq 比对）。
                val finalSeq = handle.eventsSize()
                val closing = withChildLock(activation.childId) {
                    if (settlementState(activation, observation) != SettlementState.READY) {
                        return@withChildLock false
                    }
                    if (handle.eventsSize() != finalSeq) return@withChildLock false
                    close(activation) { finishDisposal(activation, stop = false) }
                    true
                }
                if (closing) return@launch
            }
        }
    }

    /**
     * 判定一个激活态是否已经可以结算（照抄上游 `settlementState`，manager.ts:1081）。
     *
     * 判据全是**真实状态**：关着的先关、未被顶掉的观测才作数、
     * 收了活就还得等——「凭感觉收尾」等于把没干完的活报成干完了。
     */
    private suspend fun settlementState(
        activation: Activation,
        observation: CompletableDeferred<Unit>,
    ): SettlementState {
        if (activation.isClosing()) return SettlementState.CLOSED
        if (activation.poke !== observation) return SettlementState.RETRY
        if (activation.ownedChildren.isNotEmpty()) return SettlementState.WAIT
        val inbox = handleOf(activation)?.inboxState() ?: AgentInboxState()
        if (activation.failures.failure == null && inbox.hasPending) return SettlementState.WAIT
        return SettlementState.READY
    }

    /**
     * 停止并释放一次驻留期（照抄上游 `dispose` → `close`）。
     *
     * [close] 记忆化关闭事务：重复释放共用同一个 promise，
     * 而关闭标记是**同步发布**的——它一置上，投递立刻被拒。
     */
    private fun dispose(activation: Activation): CompletableDeferred<Unit> =
        close(activation) { finishDisposal(activation, stop = true) }

    private fun close(
        activation: Activation,
        release: suspend () -> Unit,
    ): CompletableDeferred<Unit> {
        activation.closing?.let { return it }
        val completion = CompletableDeferred<Unit>()
        activation.closing = completion
        watcherScope.launch {
            try {
                release()
                completion.complete(Unit)
            } catch (e: Throwable) {
                completion.completeExceptionally(e)
            }
        }
        return completion
    }

    /**
     * 收尾（照抄上游 `finishDisposal`，manager.ts:1094）。
     *
     * 三条不可让步的纪律：
     * 1. **清理失败不抹掉已捕获的结果**：通知里带的仍是真实结果（[notifySettlement]），
     *    只有生命周期边与 result promise 变成 error。
     * 2. **先关准入再放句柄**：closing 在进入本函数前就已同步发布。
     * 3. 多处失败**聚合**成一条，而不是只报第一处——只报第一处会让另外几处无从排查。
     */
    private suspend fun finishDisposal(activation: Activation, stop: Boolean) {
        activation.wake()
        val failures = ArrayList<String>()
        var result = SubagentResult("", stopReason = SubagentStopReason.ERROR)

        try {
            when (val r = activation.resource) {
                is ActivationResource.External -> {
                    result = r.run.result()
                }
                is ActivationResource.Local -> {
                    // 停止路径：先中止子 Agent，再等它静止，然后捕获终态。
                    // 这是收尾路径，没有后续投递了，未认领的输入清掉才不会在恢复时凭空多跑一轮。
                    if (stop) {
                        r.handle.cancel(keepInbox = false)
                        runCatching { r.handle.awaitIdle() }.onFailure {
                            failures.add("子 Agent " + activation.childId + " 未能静止: " + renderThrown(it))
                        }
                    }
                    result = captureLocalResult(activation)
                }
            }
        } catch (e: Throwable) {
            failures.add("子 Agent " + activation.childId + " 的收尾失败: " + renderThrown(e))
        }

        try {
            when (val r = activation.resource) {
                is ActivationResource.External -> r.run.dispose()
                is ActivationResource.Local -> r.handle.dispose()
            }
        } catch (e: Throwable) {
            failures.add("子 Agent " + activation.childId + " 的句柄释放失败: " + renderThrown(e))
        }

        synchronized(resident) { resident.remove(activation.childId) }
        releaseInflight(activation.childId)
        releaseOwnership(activation.childId)
        activation.releaseSlot()

        // 纪律 1：通知用**真实结果**，哪怕释放出了岔子。
        notifySettlement(activation, result)
        val terminal = if (failures.isEmpty()) {
            result
        } else {
            SubagentResult("", stopReason = SubagentStopReason.ERROR)
        }
        activation.observer.settle(terminal)
        if (!activation.result.isCompleted) activation.result.complete(result)

        if (failures.isNotEmpty()) {
            onWarn(
                "子 Agent " + activation.childId + " 在 " + failures.size + " 个边界上释放失败: " +
                    failures.joinToString("; "),
            )
        }
    }

    /** 把终态通知投给父会话（照抄上游 `notifySettlement`，manager.ts:1187）。 */
    private fun notifySettlement(activation: Activation, terminal: SubagentResult) {
        // 从未被公告过的（一句消息都没被接受过）不通知；
        // caller 模式的调用方自己消费结果，再通知一遍就是重复注入。
        if (!activation.announced) return
        if (activation.delivery == SubagentDelivery.CALLER) return
        // 同一份终态只回报一次；**新一轮结算是新结果**，必须继续回报。
        //
        // 旧实现按 childId 永久闩住整个子会话：首次任务交卷后，用户用 send_message
        // 追加任务、子 Agent 认真跑完，父会话却收到「此前已回报，本次不重复回报」。
        // 表现正是「派出去有回执，续聊后再派/再问就没回执」，父级只能去翻子会话日志。
        // 真正要防的是同一轮里多个出口重复通知（观察器与中断收尾竞态），闩应落在
        // 单次结算上，而不是一整个可续聊会话上。
        val settledKey = activation.childId + "#" + terminal.output + "#" + terminal.stopReason.wire
        if (!reportedToParent.add(settledKey)) {
            LogStore.i(
                "SUBAGENT",
                "子 Agent " + activation.childId + " 的终态此前已回报父会话，本次不重复回报" +
                    "（用户续聊后的再次结算，childLabel=" + activation.label + "）"
            )
            return
        }
        try {
            val notice = createSettlementMessage(
                activation.childId,
                terminal,
                continuable = activation.resource is ActivationResource.Local,
            ).copy(providerName = activation.providerName, childLabel = activation.label)
            deliverToParent(activation.parentSessionId, notice)
        } catch (e: Throwable) {
            onWarn(
                "子 Agent " + activation.childId + " 的结算通知没能投给父会话: " + renderThrown(e),
            )
        }
    }

    /** 从子会话自己的日志里捕获终态（照抄上游 `captureLocalResult`）。 */
    private suspend fun captureLocalResult(activation: Activation): SubagentResult {
        val local = activation.resource as? ActivationResource.Local
            ?: return SubagentResult("", stopReason = SubagentStopReason.ERROR)
        val events = local.handle.events()
        val own = events.filter { it.seq >= local.outputStart }
        val output = finalAssistantOutput(own) ?: ""
        val structured = local.handle.structuredResult()
        val stopReason = downgradeWhenStructuredMissing(
            // 只有本次运行**真的**被要求过结构化输出，才算「声明了却没交卷」。
            hasStructuredRequest = activation.structuredRequested,
            captured = structured != null,
            stopReason = epochStopReason(own),
        )
        return SubagentResult(
            output = output,
            structured = structured,
            stopReason = stopReason,
            telemetry = local.handle.telemetry(),
        )
    }

    // ── 归属 ───────────────────────────────────────────────────────────────

    /** 把子 Agent 登记进「可续接父会话」的直属子集合；非空会挡住父会话结算。 */
    private fun acquireOwnership(parentSessionId: String, childId: String) {
        val parent = synchronized(resident) { resident[parentSessionId] } ?: return
        if (parent.isClosing()) {
            throw SubagentError(
                "子 Agent 父会话 " + parentSessionId + " 正在结算，新子 Agent 未被接纳",
                SubagentError.ACTIVATION_CLOSING,
            )
        }
        parent.ownedChildren.add(childId)
        parent.wake()
    }

    /** 摘掉一个子 Agent 的归属，并叫醒它的持有者重新判定（照抄上游 `releaseOwnership`）。 */
    private fun releaseOwnership(childId: String) {
        for (candidate in listResident()) {
            if (candidate.ownedChildren.remove(childId)) candidate.wake()
        }
    }

    // ── 中断（授权模型照抄上游）────────────────────────────────────────────

    /**
     * 中断一个子 Agent（照抄上游 `interrupt`，manager.ts:183）。
     *
     * 六步授权检查：
     * 1. 目标不在册 → **接受的空操作**（不是错误：UI 关掉一行不该报错）；
     * 2. 不能中断自己；
     * 3. USER 权限要求目标的父会话就是出示的那个；
     * 4. ANCESTOR 权限要求调用方的会话就是它的父会话；
     * 5. 目标已在关闭事务里 → 空操作；
     * 6. 本地取消带 `keepInbox=true`——未认领的输入不该被这次中断吃掉。
     */
    suspend fun interrupt(childId: String, authority: SubagentInterruptAuthority): Boolean {
        val activation = synchronized(resident) { resident[childId] } ?: return true
        if (activation.childId == authoritySessionId(authority)) {
            throw SubagentError("子 Agent 不能中断自己", SubagentError.UNAUTHORIZED)
        }
        when (authority) {
            is SubagentInterruptAuthority.User -> {
                if (activation.parentSessionId != authority.parentSessionId) {
                    throw SubagentError(
                        "无权中断子 Agent " + childId + "：它不是会话 " + authority.parentSessionId + " 派出去的",
                        SubagentError.UNAUTHORIZED,
                    )
                }
            }
            is SubagentInterruptAuthority.Ancestor -> {
                if (activation.parentSessionId != authority.agentSessionId) {
                    throw SubagentError(
                        "无权中断子 Agent " + childId + "：调用方不是它的父会话",
                        SubagentError.UNAUTHORIZED,
                    )
                }
            }
        }
        if (activation.isClosing()) return true
        when (val r = activation.resource) {
            is ActivationResource.Local -> r.handle.cancel(keepInbox = true)
            is ActivationResource.External -> {
                runCatching { r.run.dispose() }
                // 外部后端只有被 dispose 才会结算，光打断不会自己走到终态。
                dispose(activation)
            }
        }
        return true
    }

    /**
     * **彻底忘掉**一个子 Agent（用户删除它时用）。
     *
     * 与 [interrupt] 的差别是决定性的：中断只停当前那一轮，激活态**还在册**——
     * 收件箱里没认领的输入会让结算判定一直停在 WAIT，于是它永远占着并发槽、
     * 永远出现在列表里。于是「删除」删掉了日志文件，行却从在册表里又冒出来。
     *
     * 这里走的是收尾而不是中断：先关准入（[close] 同步发布），再停、再等静止、
     * 再释放句柄与并发槽。返回它当时是否真的在册。
     */
    suspend fun forget(childId: String): Boolean {
        val activation = synchronized(resident) { resident[childId] } ?: return false
        dispose(activation).await()
        return true
    }

    private fun authoritySessionId(authority: SubagentInterruptAuthority): String = when (authority) {
        is SubagentInterruptAuthority.User -> authority.parentSessionId
        is SubagentInterruptAuthority.Ancestor -> authority.agentSessionId
    }

    // ── 投递 ───────────────────────────────────────────────────────────────

    /**
     * 给子 Agent 发消息（照抄上游 `sendMessage`，manager.ts:543）。
     *
     * 两个方向、两种语义，判据是**身份**而不是参数：
     * - 调用方自己是一个在册可续接子 Agent，且目标是它的父会话 → **子→父**
     *   （[sendToParent]，落到父会话的通知收件箱）；
     * - 否则是**父→子**：在册的走 steer（下一个轮次边界收到），
     *   已结算的走**冷恢复**。
     */
    suspend fun sendMessage(
        senderSessionId: String,
        targetId: String,
        text: String,
        delivery: SubagentDelivery = SubagentDelivery.PARENT,
    ): String {
        val senderActivation = synchronized(resident) { resident[senderSessionId] }
        if (senderActivation != null &&
            senderActivation.resource is ActivationResource.Local &&
            senderActivation.parentSessionId == targetId
        ) {
            return sendToParent(senderActivation, text)
        }
        return deliverToChild(senderSessionId, targetId, text, delivery)
    }

    /** 子 Agent 把消息投给它的父会话（照抄上游 `sendToParent`，manager.ts:1284）。 */
    private fun sendToParent(activation: Activation, text: String): String {
        if (activation.isClosing()) {
            throw SubagentError(
                "子 Agent " + activation.childId + " 正在结算，消息没有被投递",
                SubagentError.ACTIVATION_CLOSING,
            )
        }
        val notice = SettlementNotice(
            text = createAgentMessage(activation.childId, text),
            source = AgentMessageSource(senderSessionId = activation.childId),
        )
        try {
            deliverToParent(activation.parentSessionId, notice)
        } catch (e: Throwable) {
            throw SubagentError(
                "子 Agent " + activation.childId + " 的消息没能投给父会话：" + renderThrown(e),
                SubagentError.PARENT_UNAVAILABLE,
            )
        }
        return "已把消息投递给父 Agent " + activation.parentSessionId + "。"
    }

    /** 父→子投递：在册的 steer 进去，不在册的冷恢复（照抄上游 `deliverToChild`）。 */
    private suspend fun deliverToChild(
        senderSessionId: String,
        childId: String,
        text: String,
        delivery: SubagentDelivery,
    ): String {
        val activation = synchronized(resident) { resident[childId] }
        if (activation == null) {
            coldResume(senderSessionId, childId, text, delivery)
            return "子 Agent " + childId + " 已结算，消息作为新的一次运行投递（同一个子会话）。"
        }
        withChildLock(childId) {
            if (activation.isClosing()) {
                throw SubagentError(
                    "子 Agent " + childId + " 正在结算，不再接受新消息",
                    SubagentError.ACTIVATION_CLOSING,
                )
            }
            val handle = requireLocalHandle(activation)
            handle.inbox().append(
                InboxTarget.NEXT_STEP,
                InboxMessage(id = "msg-" + UUID.randomUUID(), text = text, from = senderSessionId),
            )
            // wake 缺一不可：闲置的子 Agent 不会自己醒过来（照抄上游 deliver 后的 wake）。
            handle.wake()
            activation.wake()
        }
        announce(activation)
        return "已把消息投递给子 Agent " + childId + "（它在下一个轮次边界收到）。"
    }

    /**
     * 冷恢复：把一个已结算的子 Agent 从落盘状态拉回来接着跑（照抄上游 `coldResume`，manager.ts:1329）。
     *
     * 只从**子会话自己那份描述符**重建路由与组合：既不还原旧预算，也不继承父级当前预算。
     * 描述符缺失或不是 continuable → NOT_RESUMABLE，**不猜、不降级成新建**。
     */
    private suspend fun coldResume(
        senderSessionId: String,
        childId: String,
        text: String,
        delivery: SubagentDelivery,
    ) {
        // 顺序照抄上游 coldResume：先冷读事实 → 折描述符 → 校验血缘 → 才恢复句柄。
        // 反过来就是「拿着一个还没验明正身的句柄去恢复」。
        val view = factory.read(childId)
        val header = view.header
        val own = view.events.filter { it.seq >= header.inheritedEventCount }
        val descriptor = foldSubagentDescriptor(own)
        if (descriptor !is SubagentDescriptor.Continuable) {
            throw SubagentError(
                "子 Agent " + childId + " 没有可用于恢复的续接状态（描述符缺失或不是 continuable），请重新委派",
                SubagentError.NOT_RESUMABLE,
            )
        }
        // 权限判据从「必须是我爸」放宽到「同一个团队」。
        //
        // 为什么：只允许父子通信的话，“团队”就只能是主控单点分派的星形：
        // 两个同事发现同一处冲突，只能各自报回去、再由主控转述，信息必然走样。
        // 但边界仍在：**跳队一律拒绝**——不能拿着一个不相干会话的子 Agent 往里塞任务。
        if (!header.parentSession.isNullOrBlank() &&
            header.parentSession != senderSessionId &&
            !sameTeam(senderSessionId, header.parentSession)
        ) {
            throw SubagentError(
                "子 Agent " + childId + " 不在你的团队里，无法给它发消息",
                SubagentError.UNAUTHORIZED,
            )
        }
        // 爸还是原来的爸：兄弟给兄弟发消息时，不能把它的爸改成发送者——
        // 那会让它之后的结算、派活、任务板归属全部挂到错的人身上。
        val parentSessionId = header.parentSession ?: senderSessionId
        val depth = SubagentDepth.delegationDepthOf(header, null)
        val handle = factory.resume(
            SubagentAgentResumeRequest(
                sessionId = childId,
                // 组合与路由**只从描述符来**：恢复出一个模型/路由都不同的子 Agent，
                // 比恢复不出来更糟——它看起来一切正常。
                //
                // 这里不再折 agentType/persona：AgentType 那一层已下线，子 Agent 跑的是
                // 主 Agent 的全套配置，没有「恢复出一个类型不同的子 Agent」这回事。
                composition = SubagentComposition(
                    persona = descriptor.persona,
                    toolFilter = descriptor.toolFilter,
                ),
                planOnly = descriptor.planOnly,
                llmRoute = ChildAgentOptions(
                    provider = descriptor.agentProvider,
                    model = descriptor.agentModel,
                    reasoningEffort = descriptor.agentReasoningEffort,
                ),
                depth = depth,
            )
        )
        val activation = Activation(
            childId = childId,
            parentSessionId = parentSessionId,
            providerName = descriptor.provider,
            label = descriptor.label,
            resource = ActivationResource.Local(childId, handle, handle.eventsSize()),
            observer = createObserver(descriptor.provider, childId, parentSessionId),
            delivery = delivery,
        )
        activation.releaseSlot = rootPool(parentSessionId).reserve()
        publish(activation)
        try {
            acquireOwnership(parentSessionId, childId)
            activation.observer.start(true)
            // 恢复出来的运行**不重写描述符**：它已经在日志里了，再写一条就是两份身份。
            submit(activation, text, from = senderSessionId, target = InboxTarget.NEXT_TURN)
            announce(activation)
        } catch (e: Throwable) {
            rollbackUnpublished(activation, e)
            throw e
        }
    }

    /**
     * 认领一条输入并叫醒驱动（照抄上游 `deliver` + `submitAdmitted` 的合并形态）。
     *
     * 顺序不可换：**先判准入，再落 splice，最后 wake**——
     * 反过来会让一条已经被关闭事务拒收的消息也把驱动叫醒。
     */
    private suspend fun submit(
        activation: Activation,
        text: String,
        from: String,
        target: InboxTarget,
    ): String {
        val handle = requireLocalHandle(activation)
        val id = "msg-" + UUID.randomUUID()
        withChildLock(activation.childId) {
            if (activation.isClosing()) {
                throw SubagentError(
                    "子 Agent " + activation.childId + " 正在结算，这条消息没有被接受",
                    SubagentError.ACTIVATION_CLOSING,
                )
            }
            handle.inbox().append(target, InboxMessage(id = id, text = text, from = from))
            handle.wake()
            activation.wake()
        }
        return id
    }

    /**
     * 追加描述符（照抄上游 startLocal 的 descriptor 快照，manager.ts:394）。
     *
     * **本地路径一律 continuable**：本地后端就是可续接后端，
     * 判据不能挂在「这次要不要结构化输出」上——
     * 挂错了会让普通委派恢复不出来，而那次委派看起来一切正常。
     */
    private suspend fun appendDescriptor(
        handle: SubagentAgentHandle,
        request: SubagentStartRequest,
        providerName: String,
        /** 激活级 label（委派工具的 description / 工作流的步骤 id）——描述符 label 的第二档兜底。 */
        activationLabel: String = "",
    ) {
        val descriptor = SubagentDescriptor.Continuable(
            provider = providerName,
            label = childDisplayLabel(request.label, activationLabel, request.prompt),
            agentProvider = request.agentOptions?.provider,
            agentModel = request.agentOptions?.model,
            agentReasoningEffort = request.agentOptions?.reasoningEffort,
            planOnly = request.planOnly,
            //
            // 刻意**不写** persona：上游的 agentPreset 槽位在本仓已无绑定（AgentType 那一层下线了），
            // 把一个没人施加的 persona 写进恢复依据，冷读方会以为它生效了——
            // 而「多写一个读方不认的字段等于恢复出一个配错了的子 Agent」正是本文件拒收未知键的理由。
        )
        handle.append(SessionEventTypes.SUBAGENT_DESCRIPTOR, snapshotSubagentDescriptor(descriptor))
    }
}

/**
 * 子会话的**自报名**（描述符 label）取哪一档。
 *
 * 为什么要三档：委派工具有两个描述字段——`description`（必填，3-5 词的任务描述）与
 * `label`（可选，短标签）。**模型经常只填前者**。而描述符原来只读后者，于是它写成空串，
 * 界面兜底成 `childId.take(8)` ——用户看到的是「7f132898」这种会话 id，
 * 「明明传了标题怎么变成一串 id」就是这么来的。
 *
 * 三档依次是：模型自取的短标签 → 激活级描述（description / 工作流的步骤 id）→
 * 首轮任务的首行。**都不该退到会话 id**：那对人没有任何信息量。
 *
 * 单点收口（AGENTS.md §1.2）：`SubagentTools` / `AgentWorkflow` 各自传什么由它们定，
 * 「显示名到底怎么挑」只有这一处判断。
 */
internal fun childDisplayLabel(requestLabel: String?, activationLabel: String, prompt: String): String {
    requestLabel?.takeIf { it.isNotBlank() }?.let { return it }
    activationLabel.takeIf { it.isNotBlank() }?.let { return it }
    return prompt.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60).orEmpty()
}
/** 句柄的当前事件条数（用于取 outputStart）。 */
private suspend fun SubagentAgentHandle.eventsSize(): Long = events().size.toLong()
