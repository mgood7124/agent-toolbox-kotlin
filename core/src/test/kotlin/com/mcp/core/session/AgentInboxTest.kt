package com.mcp.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 持久 inbox 的契约（照抄 deepseek-harness
 * `packages/core/agent-loop/src/inbox.ts`）。
 *
 * 待投递内容折自日志而非待在内存里：进程被杀时，主控发给子 Agent 的那条纠偏
 * 绝不能凭空消失，而双方都不知道它丢了。
 */
class AgentInboxTest {

    private fun msg(id: String, text: String = "指令") = InboxMessage(id = id, text = text, at = 1000)

    private fun spliceEvent(seq: Long, target: String, start: Int, removed: Int?, inserted: List<InboxMessage>) =
        sessionEvent(
            SessionEventTypes.AGENT_INBOX_SPLICED, seq,
            data = SessionCodec.encode(
                InboxSplice(target, start, removed, inserted)
            ),
        )

    private fun newInbox(): Pair<AgentInbox, MutableList<InboxSplice>> {
        val log = mutableListOf<InboxSplice>()
        return AgentInbox { log.add(it) } to log
    }

    @Test
    fun `空 inbox 没有待投递内容`() {
        val (inbox, _) = newInbox()
        assertFalse(inbox.hasPending)
        assertEquals(emptyList<InboxMessage>(), inbox.nextTurn)
        assertEquals(emptyList<InboxMessage>(), inbox.nextStep)
    }

    @Test
    fun `append 落到队尾并记一条 splice`() {
        val (inbox, log) = newInbox()
        inbox.append(InboxTarget.NEXT_STEP, msg("m1"))
        inbox.append(InboxTarget.NEXT_STEP, msg("m2"))
        assertEquals(listOf("m1", "m2"), inbox.nextStep.map { it.id })
        assertEquals(2, log.size)
        assertEquals(1, log[1].start)
    }

    @Test
    fun `prepend 落到队首`() {
        val (inbox, _) = newInbox()
        inbox.append(InboxTarget.NEXT_TURN, msg("a"))
        inbox.prepend(InboxTarget.NEXT_TURN, msg("b"))
        assertEquals(listOf("b", "a"), inbox.nextTurn.map { it.id })
    }

    @Test
    fun `两条队列各自独立`() {
        val (inbox, _) = newInbox()
        inbox.append(InboxTarget.NEXT_TURN, msg("t"))
        inbox.append(InboxTarget.NEXT_STEP, msg("s"))
        assertEquals(listOf("t"), inbox.nextTurn.map { it.id })
        assertEquals(listOf("s"), inbox.nextStep.map { it.id })
    }

    @Test
    fun `重复 id 拒绝落盘`() {
        val (inbox, log) = newInbox()
        inbox.append(InboxTarget.NEXT_TURN, msg("dup"))
        var threw = false
        try {
            inbox.append(InboxTarget.NEXT_STEP, msg("dup"))
        } catch (e: InboxFoldException) {
            threw = true
            assertTrue(e.message!!.contains("dup"))
        }
        assertTrue("重复 id 必须抛错，不能默默接受", threw)
        assertEquals("抛错后不得留下半条记录", 1, log.size)
    }

    @Test
    fun `claim 先清空 next-step 再按需取一条 next-turn`() {
        val (inbox, _) = newInbox()
        inbox.append(InboxTarget.NEXT_STEP, msg("s1"))
        inbox.append(InboxTarget.NEXT_STEP, msg("s2"))
        inbox.append(InboxTarget.NEXT_TURN, msg("t1"))
        inbox.append(InboxTarget.NEXT_TURN, msg("t2"))
        val claimed = inbox.claim(InboxTarget.NEXT_TURN)
        assertEquals(listOf("s1", "s2", "t1"), claimed.map { it.id })
        assertEquals(listOf("t2"), inbox.nextTurn.map { it.id })
        assertFalse(inbox.nextStep.isNotEmpty())
    }

    @Test
    fun `claim 只取 next-step 时不动 next-turn`() {
        val (inbox, _) = newInbox()
        inbox.append(InboxTarget.NEXT_STEP, msg("s1"))
        inbox.append(InboxTarget.NEXT_TURN, msg("t1"))
        val claimed = inbox.claim(InboxTarget.NEXT_STEP)
        assertEquals(listOf("s1"), claimed.map { it.id })
        assertEquals(listOf("t1"), inbox.nextTurn.map { it.id })
    }

    @Test
    fun `clear 先清 next-step 再清 next-turn`() {
        val (inbox, log) = newInbox()
        inbox.append(InboxTarget.NEXT_TURN, msg("t1"))
        inbox.append(InboxTarget.NEXT_STEP, msg("s1"))
        log.clear()
        inbox.clear()
        assertEquals(2, log.size)
        assertEquals(InboxTarget.NEXT_STEP.wire, log[0].target)
        assertEquals(InboxTarget.NEXT_TURN.wire, log[1].target)
        assertFalse(inbox.hasPending)
    }

    @Test
    fun `remove 与 replace 按 id 定位`() {
        val (inbox, _) = newInbox()
        inbox.append(InboxTarget.NEXT_STEP, msg("a"))
        inbox.append(InboxTarget.NEXT_STEP, msg("b"))
        assertTrue(inbox.replace("a", msg("a2", "改过的")))
        assertEquals(listOf("a2", "b"), inbox.nextStep.map { it.id })
        assertEquals("改过的", inbox.nextStep[0].text)
        assertTrue(inbox.remove("b"))
        assertEquals(listOf("a2"), inbox.nextStep.map { it.id })
        assertFalse(inbox.remove("不存在"))
        assertFalse(inbox.replace("不存在", msg("x")))
    }

    @Test
    fun `空操作不记 splice`() {
        val (inbox, log) = newInbox()
        assertEquals(emptyList<InboxMessage>(), inbox.splice(InboxTarget.NEXT_STEP, 0, 0, emptyList()))
        assertTrue("删 0 条又插 0 条，等于什么都没发生，不该产生日志", log.isEmpty())
    }

    @Test
    fun `删 0 条时不写 removedCount`() {
        val (inbox, log) = newInbox()
        inbox.append(InboxTarget.NEXT_STEP, msg("a"))
        assertEquals(null, log[0].removedCount)
    }

    @Test
    fun `负 start 从尾部数`() {
        val (inbox, _) = newInbox()
        listOf("a", "b", "c").forEach { inbox.append(InboxTarget.NEXT_TURN, msg(it)) }
        inbox.splice(InboxTarget.NEXT_TURN, -1, 1, emptyList())
        assertEquals(listOf("a", "b"), inbox.nextTurn.map { it.id })
    }

    @Test
    fun `start 超界被截断到队尾`() {
        val (inbox, _) = newInbox()
        listOf("a", "b").forEach { inbox.append(InboxTarget.NEXT_TURN, msg(it)) }
        inbox.splice(InboxTarget.NEXT_TURN, 99, 1, listOf(msg("z")))
        assertEquals(listOf("a", "b", "z"), inbox.nextTurn.map { it.id })
    }

    // ── 折（从日志重建） ─────────────────────────────────────────────────────

    @Test
    fun `折能从 splice 历史重建出当前队列`() {
        val (inbox, _) = newInbox()
        inbox.append(InboxTarget.NEXT_STEP, msg("s1"))
        inbox.append(InboxTarget.NEXT_TURN, msg("t1"))
        inbox.claim(InboxTarget.NEXT_TURN)
        inbox.append(InboxTarget.NEXT_TURN, msg("t2"))

        val log = listOf(
            spliceEvent(0, "next-step", 0, null, listOf(msg("s1"))),
            spliceEvent(1, "next-turn", 0, null, listOf(msg("t1"))),
            spliceEvent(2, "next-step", 0, 1, emptyList()),
            spliceEvent(3, "next-turn", 0, 1, emptyList()),
            spliceEvent(4, "next-turn", 0, null, listOf(msg("t2"))),
        )
        val state = AgentInboxFold.fold(log)
        assertEquals(listOf("t2"), state.nextTurn.map { it.id })
        assertTrue(state.nextStep.isEmpty())
    }

    @Test
    fun `折拒绝越界的 splice`() {
        var threw = false
        try {
            AgentInboxFold.fold(listOf(spliceEvent(0, "next-step", 5, 1, emptyList())))
        } catch (e: InboxFoldException) {
            threw = true
            assertTrue(e.message!!.contains("越界"))
        }
        assertTrue("坏历史必须响亮失败", threw)
    }

    @Test
    fun `折拒绝重复 id`() {
        var threw = false
        try {
            AgentInboxFold.fold(
                listOf(
                    spliceEvent(0, "next-turn", 0, null, listOf(msg("dup"))),
                    spliceEvent(1, "next-step", 0, null, listOf(msg("dup"))),
                )
            )
        } catch (e: InboxFoldException) {
            threw = true
        }
        assertTrue("同一条消息 park 在两条队列上会被消费两次，必须拒", threw)
    }

    @Test
    fun `折忽略非 inbox 事件`() {
        val events = listOf(
            sessionEvent(SessionEventTypes.TURN_START, 0),
            spliceEvent(1, "next-step", 0, null, listOf(msg("s1"))),
        )
        val state = AgentInboxFold.fold(events)
        assertEquals(listOf("s1"), state.nextStep.map { it.id })
    }

    @Test
    fun `折拒绝未知 target`() {
        var threw = false
        try {
            AgentInboxFold.fold(listOf(spliceEvent(0, "next-week", 0, null, emptyList())))
        } catch (e: InboxFoldException) {
            threw = true
        }
        assertTrue(threw)
    }
}
