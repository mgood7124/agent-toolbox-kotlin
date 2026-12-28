package com.mcp.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 投影表、fork 切口线与冷读配平的契约。
 *
 * 三条都是子 Agent 冷恢复能成立的必要条件：
 * 投影是唯一状态来源、继承来的事实不算自己的、崩溃日志读回来必须是平衡的。
 */
class SessionProjectionTest {

    /** 一个只数事件条数的投影。 */
    private class Counter : SessionProjection<List<String>> {
        override val key = "counter"
        override val stateVersion = 1
        override fun init(header: SessionHeader, inheritedEventCount: Long) = mutableListOf<String>()
        override fun apply(state: List<String>, event: SessionEvent): List<String> = state + event.type
    }

    private fun header(inherited: Long = 0) =
        SessionHeader(id = "child-1", createdAt = 1000, inheritedEventCount = inherited)

    private fun ev(seq: Long, type: String = SessionEventTypes.TURN_START) =
        sessionEvent(type, seq, time = 5)

    @Test
    fun `投影按事件流逐条累加`() {
        val table = SessionProjectionTable(listOf(Counter()))
        val states = table.fold(header(), listOf(ev(0), ev(1, SessionEventTypes.TURN_END)))
        assertEquals(
            listOf(SessionEventTypes.TURN_START, SessionEventTypes.TURN_END),
            table.stateOf<List<String>>(states, "counter"),
        )
    }

    @Test
    fun `fork 继承来的事件不进自己的投影`() {
        val table = SessionProjectionTable(listOf(Counter()))
        // 切口线 = 2：前两条是父会话铺过来的
        val events = listOf(ev(0), ev(1), ev(2, SessionEventTypes.TURN_END))
        val states = table.fold(header(inherited = 2), events)
        assertEquals(
            "父会话的事实会以「我自己的孩子」的身份混进列表",
            listOf(SessionEventTypes.TURN_END),
            table.stateOf<List<String>>(states, "counter"),
        )
    }

    @Test
    fun `caresAbout 为假的投影跳过事件`() {
        val selective = object : SessionProjection<Int> {
            override val key = "k"
            override val stateVersion = 1
            override fun init(header: SessionHeader, inheritedEventCount: Long) = 0
            override fun apply(state: Int, event: SessionEvent) = state + 1
            override fun caresAbout(event: SessionEvent) = event.type == SessionEventTypes.TURN_END
        }
        val table = SessionProjectionTable(listOf(selective))
        val states = table.fold(header(), listOf(ev(0), ev(1, SessionEventTypes.TURN_END)))
        assertEquals(1, table.stateOf<Int>(states, "k"))
    }

    @Test
    fun `重复注册投影键直接失败`() {
        var threw = false
        try {
            SessionProjectionTable(listOf(Counter(), Counter()))
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("同名投影会互相覆盖状态，必须在注册时就拒绝", threw)
    }

    @Test
    fun `读取未注册的投影报可读错误`() {
        val table = SessionProjectionTable(listOf(Counter()))
        var msg: String? = null
        try {
            table.stateOf<List<String>>(emptyMap(), "不存在的键")
        } catch (e: IllegalStateException) {
            msg = e.message
        }
        assertTrue("错误信息要指名道姓：" + msg, msg!!.contains("不存在的键"))
    }

    // ── 封闭事件类型表 ──────────────────────────────────────────────────────

    @Test
    fun `封闭表内的类型无需解释成本`() {
        assertNull(unknownEventReason(ev(0, SessionEventTypes.SUBAGENT_DESCRIPTOR)))
    }

    @Test
    fun `封闭表外的类型一律拒绝`() {
        val reason = unknownEventReason(ev(0, "future/thing"))
        assertNotNull(reason)
        assertTrue(reason!!.contains("future/thing"))
        assertTrue(reason.contains("ignorable"))
    }

    @Test
    fun `声明了 ignorable 的未知类型可以放行`() {
        val event = sessionEvent("future/thing", 0, ignorable = true)
        assertNull(unknownEventReason(event))
    }

    // ── 冷读配平 ────────────────────────────────────────────────────────────

    @Test
    fun `冷读补齐崩溃留下的尾部 turn`() {
        val events = listOf(
            sessionEvent(
                SessionEventTypes.TURN_START, 0, time = 7,
                data = SessionCodec.encode(TurnStartData(1)),
            )
        )
        val cold = readColdSessionLog(header(), events)
        assertEquals("尾部闭合事件必须补上", 2, cold.events.size)
        assertEquals(SessionEventTypes.TURN_END, cold.events.last().type)
        assertEquals("时间戳沿用最后一条真实事件", 7L, cold.events.last().time)
    }

    @Test
    fun `平衡的日志冷读后原样返回`() {
        val events = listOf(
            sessionEvent(
                SessionEventTypes.TURN_START, 0, time = 7,
                data = SessionCodec.encode(TurnStartData(1)),
            ),
            sessionEvent(
                SessionEventTypes.TURN_END, 1, time = 7,
                data = SessionCodec.encode(TurnEndData(1, Reason("completed"))),
            ),
        )
        val cold = readColdSessionLog(header(), events)
        assertEquals(2, cold.events.size)
    }

    @Test
    fun `冷读的合成事件不改变原始事件列表`() {
        val events = listOf(
            sessionEvent(
                SessionEventTypes.TURN_START, 0,
                data = SessionCodec.encode(TurnStartData(1)),
            )
        )
        readColdSessionLog(header(), events)
        assertEquals("合成事件只在内存里，绝不回写原始日志", 1, events.size)
    }

    @Test
    fun `观测带上来源与切口线`() {
        val obs = SessionObservation(
            source = SessionObservation.Source.PREPARED,
            header = header(inherited = 3),
            inheritedEventCount = 3,
            events = listOf(ev(3)),
            projections = mapOf("counter" to listOf("x")),
        )
        assertEquals(SessionObservation.Source.PREPARED, obs.source)
        assertEquals(3L, obs.inheritedEventCount)
        assertEquals(3L, obs.lastSeq)
        assertTrue(obs.hasSyntheticClosers)
        obs.close()
    }

    @Test
    fun `观测重复 close 不炸`() {
        var released = 0
        val obs = SessionObservation(
            source = SessionObservation.Source.LIVE,
            header = header(),
            inheritedEventCount = 0,
            events = emptyList(),
            projections = emptyMap(),
            onRelease = { released++ },
        )
        obs.close()
        obs.close()
        assertEquals(1, released)
    }
}
