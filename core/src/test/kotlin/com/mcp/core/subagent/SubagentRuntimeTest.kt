package com.mcp.core.subagent

import com.mcp.core.session.AgentInbox
import com.mcp.core.session.AgentInboxState
import com.mcp.core.session.InboxMessage
import com.mcp.core.session.InboxTarget
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionHeader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行时注册表与**启动前能力位校验**的契约（照抄
 * packages/subagent/subagent/src/index.ts）。
 *
 * 这一层存在的唯一理由：**不支持的请求必须在子 Agent 被创建之前失败**。
 */
class SubagentRuntimeTest {

    private class FakeProvider(
        override val name: String,
        override val capabilities: SubagentCapabilities = SubagentCapabilities(),
        override val inheritsParentContext: Boolean = false,
        local: Boolean = true,
    ) : LocalSubagentProvider {
        private val localMark = local
        override suspend fun start(request: ResolvedSubagentStartRequest): SubagentRun =
            throw SubagentError("本测试不启动外部后端", SubagentError.NO_PROVIDER)

        override suspend fun prepareContinuable(request: ContinuableCreateRequest): ContinuableCreateSpec {
            if (!localMark) {
                throw SubagentError("不是本地后端", SubagentError.UNSUPPORTED_CAPABILITY)
            }
            return ContinuableCreateSpec(seed = null)
        }
    }

    /** 既是 provider 又声明本地能力（用于能力位全开的用例）。 */
    private class FullProvider(override val name: String = "spawn") :
        LocalSubagentProvider {
        override val capabilities = SubagentCapabilities(true, true, true, true)
        override val inheritsParentContext = false
        override suspend fun prepareContinuable(request: ContinuableCreateRequest) = ContinuableCreateSpec()
    }

    /**
     * 一个会自己开轮的假句柄（照抄 `ReactLoopAgent` 的最简形状）。
     *
     * `wake()` = 「收到输入就认领、干一轮、然后静止」——正是结算观察器要等的那个信号。
     * 少了它，测试里就复现不出「子 Agent 干完了、模型却收不到任何结果」。
     *
     * 两条**必须忠实**的契约（原先这里是 `awaitIdle() = Unit` + 空 `inboxState()`，
     * 于是结算观察器在子 Agent 还没开始跑时就读到「静止 + 空收件箱」，
     * 把活着的子 Agent 判成跑完了——投递与结算的先后完全取决于谁先被调度，是运气不是契约）：
     * 1. [awaitIdle] 要真的等驱动跑完（含「静止期间又来了消息、驱动换了一个」的情形）；
     * 2. [inboxState] 要返回**真实**快照，空对象会让 `hasPending` 永远为假。
     *
     * [gate] 是给测试用的闸门：非 null 时驱动停在第一次轮次之前。
     * 有了它，测试才能把「仍在册、未结算」这个窗口稳定地交到自己手上，
     * 而不是去赌观察器协程和测试线程的执行顺序。
     */
    private class FakeHandle(
        override val sessionId: String,
        private val gate: CompletableDeferred<Unit>? = null,
    ) : SubagentAgentHandle {
        val log = ArrayList<SessionEvent>()
        val inboxState = AgentInbox { }
        var cancelled = false
        var disposed = false
        var turn = 0
        /** 每次被叫醒时跑出来的正文。 */
        var reply: String = "干完了"
        var headerValue = SessionHeader(id = sessionId, createdAt = 0)

        /** `wake()` 被调用的总次数（含因驱动仍在跑而被忽略的那些）。 */
        @Volatile
        var wakeCalls = 0

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        @Volatile
        private var driver: Job? = null

        override suspend fun header(): SessionHeader = headerValue
        override suspend fun events(): List<SessionEvent> = log.toList()
        override suspend fun append(type: String, data: JsonObject): Long {
            val e = com.mcp.core.session.sessionEvent(type, log.size.toLong(), data = data)
            log.add(e)
            return e.seq
        }

        override suspend fun inbox(): AgentInbox = inboxState
        override suspend fun inboxState(): AgentInboxState =
            AgentInboxState(inboxState.nextTurn, inboxState.nextStep)

        override suspend fun claimInbox(target: InboxTarget): List<InboxMessage> = inboxState.claim(target)
        override suspend fun cancel(keepInbox: Boolean) {
            cancelled = true
            driver?.cancel()
        }

        override suspend fun awaitIdle() {
            while (true) {
                val job = driver ?: return
                job.join()
                // 静止期间又来了一条消息 → 驱动已经换了一个，接着等（照抄真实实现）。
                if (driver === job) return
            }
        }

        override fun isIdle(): Boolean = driver?.isCompleted ?: true
        override suspend fun dispose() {
            disposed = true
            driver?.cancel()
        }

        override suspend fun isLive(): Boolean = !disposed
        override suspend fun structuredResult(): JsonObject? = null
        override suspend fun telemetry(): SubagentTelemetry? = null

        /** 叫醒驱动：已有驱动在跑就不重开（照抄真实实现的 `driver.isActive` 判断）。 */
        override fun wake() {
            wakeCalls += 1
            if (disposed) return
            val active = driver
            if (active != null && active.isActive) return
            // LAZY + 先记账再 start：驱动必须在开跑**之前**就被记上，
            // 否则观察器会在「驱动刚起、还没认领输入」的窗口里读到静止。
            val job = scope.launch(start = CoroutineStart.LAZY) { drive() }
            driver = job
            job.start()
        }

        private suspend fun drive() {
            while (runTurn()) { }
            // 收件箱空了，但驱动**还没结束**——这是一个真实存在的窗口：
            // 子 Agent 刚跑完一轮、尚未被结算观察器收尾。
            // 闸门停在这里，测试才能稳定地在这个窗口里投递；
            // 放开之后再复查一次，把此刻进来的一轮跑掉。
            gate?.await()
            while (runTurn()) { }
        }

        /** 驱动一轮：认领 → 记一条 assistant → 记 turn/end → 静止。 */
        private fun runTurn(): Boolean {
            val claimed = inboxState.claim(InboxTarget.NEXT_TURN)
            if (claimed.isEmpty()) return false
            turn += 1
            record(
                com.mcp.core.session.SessionEventTypes.TURN_START,
                buildJsonObject { put("turn", turn) },
            )
            record(
                com.mcp.core.session.SessionEventTypes.ASSISTANT_MESSAGE,
                com.mcp.core.session.SessionCodec.encode(
                    com.mcp.core.session.AssistantMessageData(
                        turn = turn, step = 1,
                        message = com.mcp.core.chat.ChatMessage(isUser = false, content = reply),
                    )
                ),
            )
            record(
                com.mcp.core.session.SessionEventTypes.TURN_END,
                com.mcp.core.session.SessionCodec.encode(
                    com.mcp.core.session.TurnEndData(turn, com.mcp.core.session.Reason("completed")),
                ),
            )
            return true
        }

        private fun record(type: String, data: JsonObject) {
            log.add(com.mcp.core.session.sessionEvent(type, log.size.toLong(), data = data))
        }
    }

    private class FakeFactory(
        private val gate: CompletableDeferred<Unit>? = null,
    ) : SubagentAgentFactory {
        val handles = LinkedHashMap<String, FakeHandle>()
        var resumeCount = 0
        override suspend fun create(request: SubagentAgentCreateRequest): SubagentAgentHandle =
            FakeHandle(request.sessionId, gate).also { handles[request.sessionId] = it }
        override suspend fun resume(request: SubagentAgentResumeRequest): SubagentAgentHandle {
            resumeCount += 1
            return handles.getOrPut(request.sessionId) { FakeHandle(request.sessionId, gate) }
        }
        override suspend fun read(sessionId: String): SubagentResumeView =
            handles[sessionId]?.let {
                SubagentResumeView(it.headerValue, it.events())
            } ?: throw SubagentError(
                "子 Agent 会话 " + sessionId + " 已不在磁盘上，无法恢复",
                SubagentError.NOT_RESUMABLE,
            )
    }

    private fun runtime(): Pair<SubagentRuntime, FakeFactory> {
        val factory = FakeFactory()
        val manager = SubagentManager(
            factory = factory,
            lifecycle = object : SubagentLifecycleEmitter {
                override fun start(info: SubagentRunInfo, parentSessionId: String) = Unit
                override fun end(info: SubagentRunEndInfo, parentSessionId: String) = Unit
                override fun providerRemoved(provider: String) = Unit
            },
            deliverToParent = { _, _ -> },
        )
        return SubagentRuntime(manager) to factory
    }

    private fun request(
        agentPreset: String? = null,
        agentOptions: ChildAgentOptions? = null,
        outputSchema: JsonObject? = null,
    ) = SubagentStartRequest(
        prompt = "干活",
        parentSessionId = "p1",
        agentPreset = agentPreset,
        agentOptions = agentOptions,
        outputSchema = outputSchema,
    )

    private fun err(fn: () -> Unit): SubagentError? = try {
        fn(); null
    } catch (e: SubagentError) {
        e
    }

    @Test
    fun `注册同名后端被拒`() {
        val (rt, _) = runtime()
        rt.registerProvider(FullProvider("spawn"))
        val e = err { rt.registerProvider(FullProvider("spawn")) }
        assertNotNull(e)
        assertEquals(SubagentError.DUPLICATE_PROVIDER, e!!.code)
    }

    @Test
    fun `本地能力缺失的后端启动时给出可读错误`() = runBlocking {
        val (rt, _) = runtime()
        // 不实现 prepareContinuable 的后端：注册放行（注册期用反射猜在 Kotlin 里不可信——
        // 接口默认方法会出现在 getMethods() 里），但它不能被当成本地后端启动。
        rt.registerProvider(object : SubagentProvider {
            override val name = "bare"
            override val capabilities = SubagentCapabilities()
            override val inheritsParentContext = false
        })
        // 不给深度上限（provider-managed），让它走到外部路径；默认 start() 会抛。
        val e = err {
            runBlocking {
                rt.startActivation(
                    SubagentActivationSpec("bare", "x", request = request(), delivery = SubagentDelivery.PARENT),
                    null,
                )
            }
        }
        assertNotNull(e)
        assertEquals(SubagentError.UNSUPPORTED_CAPABILITY, e!!.code)
        assertTrue("失败信息要指名道姓：" + e.message, e.message!!.contains("bare"))
    }

    @Test
    fun `未注册的后端启动时报可读错误`() = runBlocking {
        val (rt, _) = runtime()
        val e = err {
            runBlocking { rt.startActivation(SubagentActivationSpec("没注册", "x", request = request(), delivery = SubagentDelivery.PARENT), 1) }
        }
        assertNotNull(e)
        assertEquals(SubagentError.NO_PROVIDER, e!!.code)
    }

    @Test
    fun `不支持 agentPreset 的后端在启动前就被拒`() {
        val (rt, _) = runtime()
        rt.registerProvider(FakeProvider("p", SubagentCapabilities(agentPreset = false)))
        val e = err {
            rt.assertCapabilities(rt.provider("p")!!, request(agentPreset = "x"), 1)
        }
        assertNotNull(e)
        assertTrue(e!!.message!!.contains("agent_preset"))
    }

    @Test
    fun `继承父上下文的��端不支持独立预设`() {
        val (rt, _) = runtime()
        rt.registerProvider(
            FakeProvider("f", SubagentCapabilities(agentPreset = true), inheritsParentContext = true),
        )
        val e = err { rt.assertCapabilities(rt.provider("f")!!, request(agentPreset = "x"), 1) }
        assertNotNull(e)
        assertTrue(e!!.message!!.contains("继承父级上下文"))
    }

    @Test
    fun `不支持选模的后端在启动前就被拒`() {
        val (rt, _) = runtime()
        rt.registerProvider(FakeProvider("p", SubagentCapabilities(agentOptions = false)))
        val e = err {
            rt.assertCapabilities(rt.provider("p")!!, request(agentOptions = ChildAgentOptions(model = "x")), null)
        }
        assertNotNull(e)
        assertTrue(e!!.message!!.contains("模型"))
    }

    @Test
    fun `不支持结构化输出的后端在启动前就被拒`() {
        val (rt, _) = runtime()
        rt.registerProvider(FakeProvider("p", SubagentCapabilities(outputSchema = false)))
        val e = err {
            rt.assertCapabilities(
                rt.provider("p")!!,
                request(outputSchema = buildJsonObject { put("type", "object") }),
                null,
            )
        }
        assertNotNull(e)
    }

    @Test
    fun `能力位全开时全部放行`() {
        val (rt, _) = runtime()
        rt.registerProvider(FullProvider())
        rt.assertCapabilities(
            rt.provider("spawn")!!,
            request(
                agentPreset = "x",
                agentOptions = ChildAgentOptions(model = "m"),
                outputSchema = buildJsonObject { put("type", "object") },
            ),
            2,
        )
    }

    @Test
    fun `provider 与 model 必须成对`() {
        val e1 = err { ChildRouteCheck.assertPaired("p", null) }
        assertNotNull(e1)
        val e2 = err { ChildRouteCheck.assertPaired(null, "m") }
        assertNotNull(e2)
        ChildRouteCheck.assertPaired("p", "m")
        ChildRouteCheck.assertPaired(null, null)
    }

    @Test
    fun `输出 schema 必须对象根`() {
        val e = err {
            ChildRouteCheck.assertObjectJsonSchema(buildJsonObject { put("type", "array") })
        }
        assertNotNull(e)
        ChildRouteCheck.assertObjectJsonSchema(buildJsonObject { put("type", "object") })
        ChildRouteCheck.assertObjectJsonSchema(null)
    }

    @Test
    fun `provider-managed 不设深度上限`() {
        val (rt, _) = runtime()
        assertNull(rt.resolveMaxDepth(configured = 3, providerManaged = true))
        assertEquals(3, rt.resolveMaxDepth(configured = 3))
        assertEquals(SubagentDepth.DEFAULT_MAX_DEPTH, rt.resolveMaxDepth(configured = null))
    }

    @Test
    fun `启动后子会话第一条事件是描述符`() = runBlocking {
        // 描述符必须在第一次请求之前落：它是恢复的唯一依据，晚一步就恢复不了。
        val (rt, factory) = runtime()
        rt.registerProvider(FullProvider())
        val started = rt.startActivation(
            SubagentActivationSpec("spawn", "查日志", request = request(), delivery = SubagentDelivery.PARENT),
            1,
        )
        val handle = factory.handles.values.first()
        val first = handle.log.first()
        assertEquals(com.mcp.core.session.SessionEventTypes.SUBAGENT_DESCRIPTOR, first.type)
        assertNull("纯日志事件不得进模型历史", first.surfaceOp)
        assertNotNull(started.messageId)
    }

    @Test
    fun `未知后端名的错误里带上已注册列表`() = runBlocking {
        val (rt, _) = runtime()
        rt.registerProvider(FullProvider("spawn"))
        val e = err {
            runBlocking {
                rt.startActivation(SubagentActivationSpec("typo", "x", request = request(), delivery = SubagentDelivery.PARENT), 1)
            }
        }
        assertNotNull(e)
        assertTrue(e!!.message!!.contains("spawn"))
    }

    @Test
    fun `中断未在册的子 Agent 是接受的空操作`() = runBlocking {
        val (rt, _) = runtime()
        assertTrue(rt.interrupt("不存在", SubagentInterruptAuthority.User("p1")))
    }

    @Test
    fun `结算通知投给父会话`() = runBlocking {
        val delivered = mutableListOf<String>()
        val factory = FakeFactory()
        val manager = SubagentManager(
            factory = factory,
            lifecycle = object : SubagentLifecycleEmitter {
                override fun start(info: SubagentRunInfo, parentSessionId: String) = Unit
                override fun end(info: SubagentRunEndInfo, parentSessionId: String) = Unit
                override fun providerRemoved(provider: String) = Unit
            },
            deliverToParent = { sid, notice -> delivered.add(sid + ":" + notice.text) },
        )
        val rt = SubagentRuntime(manager)
        rt.registerProvider(FullProvider())
        val started = rt.startActivation(
            SubagentActivationSpec("spawn", "x", request = request(), delivery = SubagentDelivery.PARENT),
            1,
        )
        started.dispose()
        assertEquals(1, delivered.size)
        assertTrue(delivered[0].startsWith("p1:"))
        assertTrue("通知要指名子 Agent", delivered[0].contains("后台子 Agent"))
    }

    @Test
    fun `子 Agent 自己跑完也会结算并把结果投给父会话`() = runBlocking {
        // 这是整条链路最要紧的一条：循环结束**不会**通知任何人，
        // 结算观察器观察到静止 + 空收件箱后必须自己把结果交回去。
        // 少了它，真机上的表现就是「派发成功、子 Agent 干完了、模型收不到任何结果」。
        val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
        val factory = FakeFactory()
        val manager = SubagentManager(
            factory = factory,
            lifecycle = object : SubagentLifecycleEmitter {
                override fun start(info: SubagentRunInfo, parentSessionId: String) = Unit
                override fun end(info: SubagentRunEndInfo, parentSessionId: String) = Unit
                override fun providerRemoved(provider: String) = Unit
            },
            deliverToParent = { sid, notice -> delivered.add(sid + ":" + notice.text) },
        )
        val rt = SubagentRuntime(manager)
        rt.registerProvider(FullProvider())
        rt.startActivation(
            SubagentActivationSpec("spawn", "x", request = request(), delivery = SubagentDelivery.PARENT),
            1,
        )
        withTimeout(5000) {
            while (delivered.isEmpty()) delay(10)
        }
        assertEquals(1, delivered.size)
        assertTrue("通知要指名子 Agent", delivered[0].contains("后台子 Agent"))
        assertTrue("通知要带上子 Agent 真正说出口的正文", delivered[0].contains("干完了"))
        assertTrue("结算后必须离开在册表，否则并发槽永远不归还", manager.listResident().isEmpty())
    }

    @Test
    fun `续聊后的新结算也会回报父会话`() = runBlocking {
        // 回归：同一个子会话第一次回报过之后，又拿到一份新结果；
        // 这轮输出是新结果，必须再次回报。旧实现按 childId 永久闩住，父会话只收到第一份。
        val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
        val factory = FakeFactory()
        val manager = SubagentManager(
            factory = factory,
            lifecycle = object : SubagentLifecycleEmitter {
                override fun start(info: SubagentRunInfo, parentSessionId: String) = Unit
                override fun end(info: SubagentRunEndInfo, parentSessionId: String) = Unit
                override fun providerRemoved(provider: String) = Unit
            },
            deliverToParent = { sid, notice -> delivered.add(sid + ":" + notice.text) },
        )
        val rt = SubagentRuntime(manager)
        rt.registerProvider(FullProvider())
        val started = rt.startActivation(
            SubagentActivationSpec("spawn", "x", request = request(), delivery = SubagentDelivery.PARENT),
            1,
        )
        withTimeout(5000) {
            while (delivered.isEmpty()) delay(10)
        }
        // 直接构造第二次结算：同一个子会话拿到一份新结果后，必须再次回报。
        // 这里用不同的正文模拟“续聊后的新交付”；旧实现按 childId 永久闩住，第二份必丢。
        val terminal = SubagentResult(
            output = "第二轮结论",
            stopReason = SubagentStopReason.COMPLETED,
        )
        val resource = started.activation.resource
        val field = resource.javaClass.getDeclaredField("outputStart")
        field.isAccessible = true
        field.setLong(resource, 0L)
        val method = SubagentManager::class.java.getDeclaredMethod(
            "notifySettlement",
            com.mcp.core.subagent.Activation::class.java,
            SubagentResult::class.java,
        )
        method.isAccessible = true
        method.invoke(manager, started.activation, terminal)
        assertEquals(2, delivered.size)
        assertTrue(delivered[1].contains("第二轮结论"))
    }

    @Test
    fun `父会话给在册子 Agent 发消息会叫醒它跑下一轮`() = runBlocking {
        // 语义前提：子 Agent 自然跑完就**结算**，结算后一律拒收新消息（见 deliverToChild 的
        // ACTIVATION_CLOSING）。也就是说「已经结算、还想再投一条」在真实语义下本就不成立。
        //
        // 这里用闸门把驱动停在「首轮跑完、尚未结算」那个窗口上，让投递落在在册分支里；
        // 放开闸门后，收件箱里的这条消息必须被下一轮认领。
        // 不按闸门的话，这个用例能否通过全看结算观察器协程与测试线程谁先被调度——
        // 那是运气，不是契约（诊断探针：投递前插 50ms 延迟，turn 就停在 1，观察器早已摘掉在册项）。
        val gate = CompletableDeferred<Unit>()
        val factory = FakeFactory(gate)
        val manager = SubagentManager(
            factory = factory,
            lifecycle = object : SubagentLifecycleEmitter {
                override fun start(info: SubagentRunInfo, parentSessionId: String) = Unit
                override fun end(info: SubagentRunEndInfo, parentSessionId: String) = Unit
                override fun providerRemoved(provider: String) = Unit
            },
            deliverToParent = { _, _ -> },
        )
        val rt = SubagentRuntime(manager)
        rt.registerProvider(FullProvider())
        val started = rt.startActivation(
            SubagentActivationSpec("spawn", "x", request = request(), delivery = SubagentDelivery.CALLER),
            1,
        )
        val handle = factory.handles.values.first()
        assertEquals("闸门没放开时首轮应当已经跑完", 1, handle.turn)
        assertTrue("此时驱动还没结束，子 Agent 仍在册", !handle.isIdle())

        // 在册期间发消息：必须被接收，并经由 wake 让子 Agent 再跑一轮。
        manager.sendMessage("p1", started.activation.childId, "再补一段")

        gate.complete(Unit)
        withTimeout(5000) { handle.awaitIdle() }

        assertEquals("首轮 + 被消息带出来的一轮", 2, handle.turn)
        assertEquals(
            2,
            handle.log.count { it.type == com.mcp.core.session.SessionEventTypes.TURN_START },
        )
        assertTrue(
            "投递必须经由 wake：直接往收件箱塞一条只会让它「收得到、跑不起来」",
            handle.wakeCalls >= 2,
        )
    }

    @Test
    fun `子 Agent 给父会话发消息走通知收件箱`() = runBlocking {
        val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
        val factory = FakeFactory()
        val manager = SubagentManager(
            factory = factory,
            lifecycle = object : SubagentLifecycleEmitter {
                override fun start(info: SubagentRunInfo, parentSessionId: String) = Unit
                override fun end(info: SubagentRunEndInfo, parentSessionId: String) = Unit
                override fun providerRemoved(provider: String) = Unit
            },
            deliverToParent = { sid, notice -> delivered.add(sid + ":" + notice.text) },
        )
        val rt = SubagentRuntime(manager)
        rt.registerProvider(FullProvider())
        val started = rt.startActivation(
            SubagentActivationSpec("spawn", "x", request = request(), delivery = SubagentDelivery.CALLER),
            1,
        )
        val childId = started.activation.childId
        manager.sendMessage(childId, "p1", "结论是这样")
        assertTrue(
            "子→父的消息要带发送方身份，父会话才知道是谁在说话",
            delivered.any { it.startsWith("p1:") && it.contains(childId) && it.contains("结论是这样") },
        )
    }
}