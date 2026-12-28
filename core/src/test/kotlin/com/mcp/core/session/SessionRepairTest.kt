package com.mcp.core.session

import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 崩溃尾巴修复的契约（照抄 deepseek-harness
 * packages/core/session/src/repair.ts）。
 *
 * 这一组不变量是**子 Agent 冷恢复的地基**：进程被杀时日志停在 turn 中间是常态，
 * 补不齐就折不出合法转录，恢复无从谈起。
 */
class SessionRepairTest {

    private fun turnStart(seq: Long, turn: Int) = sessionEvent(
        SessionEventTypes.TURN_START, seq, time = 1000,
        data = SessionCodec.encode(TurnStartData(turn)),
    )

    private fun turnEnd(seq: Long, turn: Int, kind: String = "completed") = sessionEvent(
        SessionEventTypes.TURN_END, seq, time = 1000,
        data = SessionCodec.encode(TurnEndData(turn, Reason(kind))),
    )

    private fun assistant(seq: Long, turn: Int, step: Int, toolCallId: String?) = sessionEvent(
        SessionEventTypes.ASSISTANT_MESSAGE, seq, time = 1000,
        data = SessionCodec.encode(
            AssistantMessageData(
                turn = turn,
                step = step,
                message = ChatMessage(
                    isUser = false,
                    content = if (toolCallId == null) "纯文本" else "",
                    toolCall = toolCallId?.let { ToolCallData(id = it, name = "run_bash") },
                ),
            )
        ),
        surfaceOp = "append",
    )

    private fun toolCall(seq: Long, turn: Int, step: Int, callId: String) = sessionEvent(
        SessionEventTypes.TOOL_CALL, seq, time = 1000,
        data = SessionCodec.encode(ToolCallData2(turn, step, callId, "run_bash")),
    )

    private fun toolResult(seq: Long, turn: Int, step: Int, callId: String) = sessionEvent(
        SessionEventTypes.TOOL_RESULT, seq, time = 1000,
        data = SessionCodec.encode(
            ToolResultData(turn, step, callId, ChatMessage(isUser = false, content = "ok"))
        ),
        surfaceOp = "append",
    )

    @Test
    fun `平衡日志不产生任何闭合事件`() {
        val events = listOf(turnStart(0, 1), turnEnd(3, 1))
        assertEquals(emptyList<SessionEvent>(), interruptedTurnClosers(events))
    }

    @Test
    fun `空日志不产生闭合事件`() {
        assertEquals(emptyList<SessionEvent>(), interruptedTurnClosers(emptyList()))
    }

    @Test
    fun `尾部未闭合的 turn 被补上 turn_end`() {
        val events = listOf(turnStart(0, 1))
        val closers = interruptedTurnClosers(events)
        assertEquals(1, closers.size)
        assertEquals(SessionEventTypes.TURN_END, closers[0].type)
        assertEquals(1L, closers[0].seq)
        // 时间戳沿用最后一条真实事件：不凭空造「未来时刻」，保证同一份日志两次读结果相同。
        assertEquals(1000L, closers[0].time)
        val data = SessionCodec.decodeOrNull<TurnEndData>(closers[0].data)
        assertEquals(1, data!!.turn)
        assertEquals("interrupted", data.reason.kind)
    }

    @Test
    fun `已记录开始但没有结果的工具调用补一条错误结果且排在 turn_end 之前`() {
        val events = listOf(
            turnStart(0, 1),
            assistant(2, 1, 1, "call_1"), toolCall(3, 1, 1, "call_1"),
        )
        val closers = interruptedTurnClosers(events)
        // 顺序：工具结果 → turn/end。先关 turn 会让补出来的结果落在边界之外。
        assertEquals(2, closers.size)
        assertEquals(SessionEventTypes.TOOL_RESULT, closers[0].type)
        assertEquals(SessionEventTypes.TURN_END, closers[1].type)
        val data = SessionCodec.decodeOrNull<ToolResultData>(closers[0].data)!!
        assertEquals("call_1", data.callId)
        assertTrue("结果文案必须说明结果未知", data.message.content.contains("结果未知"))
        assertEquals(4L, closers[0].seq)
    }

    @Test
    fun `助手请求了但没被记录开始的工具调用用的是另一种文案`() {
        val events = listOf(turnStart(0, 1), assistant(2, 1, 1, "call_x"))
        val closers = interruptedTurnClosers(events)
        val data = SessionCodec.decodeOrNull<ToolResultData>(closers[0].data)!!
        assertTrue("未开始的文案不应说「结果未知」", !data.message.content.contains("结果未知"))
        assertTrue(data.message.content.contains("记录它开始之前"))
    }

    @Test
    fun `已有结果的工具调用不会被重复补`() {
        val events = listOf(
            turnStart(0, 1),
            assistant(2, 1, 1, "call_1"), toolCall(3, 1, 1, "call_1"),
            toolResult(4, 1, 1, "call_1"),
        )
        val closers = interruptedTurnClosers(events)
        assertEquals(1, closers.size)
    }

    @Test
    fun `turn_end 边界清空未决调用`() {
        val events = listOf(
            turnStart(0, 1), assistant(2, 1, 1, "call_1"),
            turnStart(3, 2),
        )
        val closers = interruptedTurnClosers(events)
        // 第 1 轮那条没答的工具调用已被 turn 边界清空：补它等于把上一轮的悬空调用
        // 塞进第 2 轮的转录，模型会看到一个它从没问过的调用。
        assertEquals(1, closers.size)
        assertEquals(SessionEventTypes.TURN_END, closers[0].type)
    }

    @Test
    fun `跨步骤的迟到结果不销账`() {
        val events = listOf(
            turnStart(0, 1), assistant(2, 1, 1, "call_1"),
            toolCall(3, 1, 1, "call_1"),
            // 结果落在另一个 step 上——不能用来证明第 1 步那次调用结束了。
            toolResult(4, 1, 2, "call_1"),
        )
        val closers = interruptedTurnClosers(events)
        assertEquals(SessionEventTypes.TOOL_RESULT, closers[0].type)
    }

    @Test
    fun `fork 成因用另一套文案`() {
        val events = listOf(turnStart(0, 1), assistant(2, 1, 1, "call_1"))
        val interrupted = openTurnClosers(events, OpenTurnCloseCause.INTERRUPTED)
        val forked = openTurnClosers(events, OpenTurnCloseCause.FORKED)
        val a = SessionCodec.decodeOrNull<ToolResultData>(interrupted[0].data)!!.message.content
        val b = SessionCodec.decodeOrNull<ToolResultData>(forked[0].data)!!.message.content
        assertTrue("fork 文案要提到父会话", b.contains("父会话"))
        assertTrue("崩溃文案不要提父会话", !a.contains("父会话"))
        val ri = SessionCodec.decodeOrNull<TurnEndData>(interrupted.last().data)!!
        val rf = SessionCodec.decodeOrNull<TurnEndData>(forked.last().data)!!
        assertEquals("interrupted", ri.reason.kind)
        assertEquals("forked", rf.reason.kind)
    }

    @Test
    fun `结果按助手声明顺序回放`() {
        val events = listOf(
            turnStart(0, 1),
            assistant(2, 1, 1, "call_a"), toolCall(3, 1, 1, "call_a"),
            assistant(4, 1, 1, "call_b"), toolCall(5, 1, 1, "call_b"),
        )
        val closers = interruptedTurnClosers(events)
        val ids = closers
            .filter { it.type == SessionEventTypes.TOOL_RESULT }
            .map { SessionCodec.decodeOrNull<ToolResultData>(it.data)!!.callId }
        assertEquals(listOf("call_a", "call_b"), ids)
    }
}
