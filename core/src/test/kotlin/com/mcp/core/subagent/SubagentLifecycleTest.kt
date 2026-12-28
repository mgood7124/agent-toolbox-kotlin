package com.mcp.core.subagent

import com.mcp.core.session.SessionCodec
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.SessionHeader
import com.mcp.core.session.TurnEndData
import com.mcp.core.session.TurnStartData
import com.mcp.core.session.Reason
import com.mcp.core.session.sessionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终态原因推导的契约（照抄 deepseek-harness
 * packages/subagent/subagent/src/lifecycle.ts 的 epochStopReason）。
 *
 * 这一段决定**主控拿到什么结论**。从释放结果倒推原因会把失败的工作报成完成——
 * 那是整套移植里最不能错的一处。
 */
class SubagentLifecycleTest {

    private fun header(depth: Int = 0) =
        SessionHeader(id = "child", createdAt = 0, delegationDepth = depth)

    private fun turnStart(seq: Long, turn: Int = 1) =
        sessionEvent(SessionEventTypes.TURN_START, seq, data = SessionCodec.encode(TurnStartData(turn)))

    private fun turnEnd(seq: Long, kind: String, turn: Int = 1) =
        sessionEvent(
            SessionEventTypes.TURN_END, seq,
            data = SessionCodec.encode(TurnEndData(turn, Reason(kind))),
        )

    @Test
    fun `正常收尾且没有遗留活 就是 completed`() {
        val events = listOf(turnStart(0), turnEnd(1, "completed"))
        assertEquals(SubagentStopReason.COMPLETED, epochStopReason(events))
    }

    @Test
    fun `撞 token 上限 映射成 max-tokens`() {
        val events = listOf(turnStart(0), turnEnd(1, "max-tokens"))
        assertEquals(SubagentStopReason.MAX_TOKENS, epochStopReason(events))
    }

    @Test
    fun `取消映射成 aborted`() {
        assertEquals(
            SubagentStopReason.ABORTED,
            epochStopReason(listOf(turnStart(0), turnEnd(1, "aborted"))),
        )
        assertEquals(
            SubagentStopReason.ABORTED,
            epochStopReason(listOf(turnStart(0), turnEnd(1, "interrupted"))),
        )
    }

    @Test
    fun `传输错误映射成 error`() {
        assertEquals(
            SubagentStopReason.ERROR,
            epochStopReason(listOf(turnStart(0), turnEnd(1, "error"))),
        )
    }

    @Test
    fun `步骤前被拒映射成 refusal 而不是完成`() {
        // blocked 是钩子否决或策略插件拒收——活是被**拒绝**了，不是做完了。
        assertEquals(
            SubagentStopReason.REFUSAL,
            epochStopReason(listOf(turnStart(0), turnEnd(1, "blocked"))),
        )
    }

    @Test
    fun `认不出的原因绝不当作成功`() {
        // 这条最重要：上游在这行留了 v8-ignore，因为它属于「不可列举」的兜底。
        // 若落到 completed，失败的工作会被报成完成。
        assertEquals(
            SubagentStopReason.ERROR,
            epochStopReason(listOf(turnStart(0), turnEnd(1, "某个后端新加的变体"))),
        )
    }

    @Test
    fun `收了活却没让 turn 去跑 映射成 aborted`() {
        val events = listOf(turnStart(0))
        assertTrue(foldConsumedWork(events).droppedUnrun)
        assertEquals(SubagentStopReason.ABORTED, epochStopReason(events))
    }

    @Test
    fun `完全没有 turn 收尾 且无遗留活 也算 completed`() {
        // 空日志：没什么可做的，不该报成失败。
        assertEquals(SubagentStopReason.COMPLETED, epochStopReason(emptyList()))
    }

    @Test
    fun `取最后一条 turn_end 的原因`() {
        val events = listOf(turnStart(0), turnEnd(1, "error"), turnStart(2), turnEnd(3, "completed"))
        assertEquals(SubagentStopReason.COMPLETED, epochStopReason(events))
    }

    @Test
    fun `排队超时映射成 queue-timeout 而不是 error`() {
        // 本仓扩展：它压根没跑，与「跑了但失败」是两回事。
        val events = listOf(turnStart(0), turnEnd(1, "error"))
        assertEquals(SubagentStopReason.QUEUE_TIMEOUT, epochStopReason(events, queueTimeout = true))
    }

    @Test
    fun `start 与 end 成对 且每次驻留期一个新 runId`() {
        val events = mutableListOf<Pair<String, Any>>()
        val bus = SubagentLifecycleBus()
        bus.subscribeAll { events.add(it as Pair<String, Any>) }
        val emit = object : SubagentLifecycleEmitter {
            override fun start(info: SubagentRunInfo, parentSessionId: String) =
                bus.start(info, parentSessionId)
            override fun end(info: SubagentRunEndInfo, parentSessionId: String) =
                bus.end(info, parentSessionId)
            override fun providerRemoved(provider: String) = bus.providerRemoved(provider)
        }
        val o1 = ActivationObserver(emit, "spawn", "c1", "p1")
        val o2 = ActivationObserver(emit, "spawn", "c1", "p1")
        assertTrue("续跑必须是第二个 runId", o1.runId != o2.runId)
        o1.start(true)
        o1.settle(SubagentResult("好了", stopReason = SubagentStopReason.COMPLETED))
        o1.settle(SubagentResult("重复", stopReason = SubagentStopReason.COMPLETED))
        assertEquals(2, events.size)
        assertEquals("subagent/start", events[0].first)
        assertEquals("subagent/end", events[1].first)
        val end = events[1].second as SubagentRunEndInfo
        assertEquals("好了", end.lastAssistantMessage)
        assertEquals(o1.runId, end.runId)
    }

    @Test
    fun `入驻之前失败不发任何边`() {
        val events = mutableListOf<Pair<String, Any>>()
        val bus = SubagentLifecycleBus()
        bus.subscribeAll { events.add(it as Pair<String, Any>) }
        val o = ActivationObserver(bus, "spawn", "c1", "p1")
        o.settle(SubagentResult("", stopReason = SubagentStopReason.ERROR))
        assertEquals("凭空造一条 end 等于报告一段从未发生的生命周期", 0, events.size)
    }

    @Test
    fun `监听者抛异常不影响其余`() {
        val seen = mutableListOf<String>()
        var errors = 0
        val bus = SubagentLifecycleBus { errors++ }
        bus.subscribeAll { throw IllegalStateException("炸了") }
        bus.subscribeAll { seen.add("第二个") }
        bus.start(SubagentRunInfo("r", "spawn", "c", true), "p")
        assertEquals(listOf("第二个"), seen)
        assertEquals(1, errors)
    }

    @Test
    fun `事件按父会话分区`() {
        val seen = mutableListOf<String>()
        val bus = SubagentLifecycleBus()
        bus.subscribe("父A") { seen.add("A") }
        bus.subscribe("父B") { seen.add("B") }
        bus.start(SubagentRunInfo("r", "spawn", "c", true), "父A")
        assertEquals(listOf("A"), seen)
    }

    // ── 深度 ────────────────────────────────────────────────────────────────

    @Test
    fun `深度取落盘值与运行时值的较大者`() {
        // 恢复出来的子 Agent 带着全新运行时选项进来，从 0 数会让它以顶层身份委派。
        assertEquals(2, SubagentDepth.delegationDepthOf(header(2), 0))
        assertEquals(3, SubagentDepth.delegationDepthOf(header(2), 3))
        assertEquals(0, SubagentDepth.delegationDepthOf(null, null))
    }

    @Test
    fun `负深度直接拒绝`() {
        var msg: String? = null
        try {
            SubagentDepth.delegationDepthOf(header(), -1)
        } catch (e: SubagentError) {
            msg = e.message
        }
        assertNotNull(msg)
    }

    @Test
    fun `子深度是父深度加一`() {
        assertEquals(1, SubagentDepth.resolveChildDepth(0, null))
        assertEquals(2, SubagentDepth.resolveChildDepth(1, 2))
    }

    @Test
    fun `越界报 SubagentDepthError`() {
        var caught: SubagentDepthError? = null
        try {
            SubagentDepth.resolveChildDepth(2, 2)
        } catch (e: SubagentDepthError) {
            caught = e
        }
        assertNotNull(caught)
        assertEquals(3, caught!!.attemptedDepth)
        assertEquals(2, caught!!.maxDepth)
    }

    @Test
    fun `到顶时的深度提示要求自己干`() {
        val hint = SubagentDepth.hint(2, 2)
        assertTrue(hint.contains("remaining levels 0"))
        assertTrue(hint.contains("carry out the work directly"))
    }

    @Test
    fun `未到顶时提示里带剩余层数`() {
        val hint = SubagentDepth.hint(0, 2)
        assertTrue(hint.contains("remaining levels 2"))
        assertTrue("没到顶不该命令模型自己干", !hint.contains("carry out the work directly"))
    }
}
