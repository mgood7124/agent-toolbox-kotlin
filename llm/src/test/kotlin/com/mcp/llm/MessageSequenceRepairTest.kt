package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MessageSequenceRepair] 单元测试。
 *
 * 每个用例都对应一次真实故障：上游回 `An assistant message with tool_calls must be
 * followed by tool messages responding to each tool_call_id`，会话从此永久 400。
 * 断言分两层 —— 修完的序列必须**零违规**（用 [MessageSequenceLint] 复核，不靠人眼数），
 * 且语义上不能把成对的信息拆散。
 */
class MessageSequenceRepairTest {

    // ── 消息构造辅助 ──────────────────────────────────────────────

    private fun user(text: String) = ChatMessage(role = "user", content = text)

    private fun assistant(text: String) = ChatMessage(role = "assistant", content = text)

    private fun call(id: String, name: String = "run_bash", args: String = "{}") = ChatMessage(
        role = "assistant",
        toolCalls = listOf(ToolCall(id, "function", ToolCallFunction(name, args))),
    )

    private fun callMulti(vararg ids: String) = ChatMessage(
        role = "assistant",
        toolCalls = ids.map { ToolCall(it, "function", ToolCallFunction("read_file", "{}")) },
    )

    private fun tool(id: String, content: String = "结果") = ChatMessage(
        role = "tool",
        content = content,
        toolCallId = id,
    )

    /** 修复后的序列必须过 lint（这是判定“合法”的唯一标准，不靠人眼数个数）。 */
    private fun assertLegal(msgs: List<ChatMessage>) {
        val report = MessageSequenceLint.diagnose(msgs, promptCacheEnabled = false)
        assertTrue("修复后仍有违规: ${report.violations}", report.ok)
    }

    // ── 正常序列：不该被动 ────────────────────────────────────────

    @Test
    fun legalSequence_untouched() {
        val msgs = listOf(user("u"), call("c1"), tool("c1"), assistant("a"))
        val out = MessageSequenceRepair.repair(msgs)
        assertFalse(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertEquals(msgs, out)
    }

    @Test
    fun emptyList_untouched() {
        val out = MessageSequenceRepair.repair(emptyList())
        assertFalse(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertTrue(out.isEmpty())
    }

    // ── 回归：本次事故的直接成因 ──────────────────────────────────

    /**
     * 原实现在报文构建里「跳过 name 为空的 tool_call」却保留 tool 消息，
     * 于是 assistant 少一个 tool_call、后面多一条无主 tool 消息 —— 上游必报 400。
     */
    @Test
    fun emptyToolCallName_dropsCallAndItsToolMessage() {
        val msgs = listOf(
            user("u"),
            call("c1", name = ""),
            tool("c1"),
            assistant("a"),
        )
        val out = MessageSequenceRepair.repair(msgs)
        assertTrue(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertLegal(out)
        // 空 name 的调用和它的 tool 消息**成对**消失，不留半对。
        assertTrue(out.none { it.role == "tool" })
        assertTrue(out.none { m -> m.toolCalls?.any { it.id == "c1" } == true })
    }

    @Test
    fun emptyToolCallId_dropsCallAndItsToolMessage() {
        val msgs = listOf(user("u"), call(""), tool(""), assistant("a"))
        val out = MessageSequenceRepair.repair(msgs)
        assertLegal(out)
        assertTrue(out.none { it.role == "tool" })
    }

    /**
     * 并行调用里只有**一个**调用坏了：好调用必须原样保留（连同它的 tool 消息），
     * 坏的成对剔除。整条 assistant 不能被一起丢掉。
     */
    @Test
    fun multiCall_withOneBadCall_keepsGoodPair() {
        val msgs = listOf(
            user("u"),
            ChatMessage(
                role = "assistant",
                toolCalls = listOf(
                    ToolCall("good", "function", ToolCallFunction("read_file", "{}")),
                    ToolCall("bad", "function", ToolCallFunction("", "{}")),
                ),
            ),
            tool("good", "好结果"),
            tool("bad", "坏结果"),
            assistant("a"),
        )
        val out = MessageSequenceRepair.repair(msgs)
        assertLegal(out)
        val calls = out.flatMap { it.toolCalls ?: emptyList() }
        assertEquals(listOf("good"), calls.map { it.id })
        val tools = out.filter { it.role == "tool" }
        assertEquals(listOf("good"), tools.map { it.toolCallId })
        assertEquals("好结果", tools.single().content)
    }

    // ── 孤儿 tool 消息 ───────────────────────────────────────────

    @Test
    fun orphanToolMessage_dropped() {
        val msgs = listOf(user("u"), tool("ghost"), assistant("a"))
        val out = MessageSequenceRepair.repair(msgs)
        assertTrue(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertLegal(out)
        assertTrue(out.none { it.role == "tool" })
    }

    /** 数量相等但 id 错位：孤儿被丢、未应答的调用补骨架，绝不做“按顺序硬套”。 */
    @Test
    fun mismatchedIds_noHandRebind() {
        val msgs = listOf(
            user("u"),
            call("expected"),
            tool("actual"),
            assistant("a"),
        )
        val out = MessageSequenceRepair.repair(msgs)
        assertLegal(out)
        val tools = out.filter { it.role == "tool" }
        assertEquals(1, tools.size)
        assertEquals("expected", tools.single().toolCallId)
    }

    // ── 未应答的调用 ─────────────────────────────────────────────

    @Test
    fun unansweredToolCall_getsSyntheticResult() {
        val msgs = listOf(user("u"), call("c1"), assistant("a"))
        val out = MessageSequenceRepair.repair(msgs)
        assertTrue(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertLegal(out)
        val tools = out.filter { it.role == "tool" }
        assertEquals(listOf("c1"), tools.map { it.toolCallId })
        // 骨架必须紧跟 assistant，不能飘到后面。
        assertEquals(2, out.indexOfFirst { it.role == "tool" })
    }

    @Test
    fun unansweredTailCall_getsSyntheticResult() {
        val msgs = listOf(user("u"), call("c1"))
        val out = MessageSequenceRepair.repair(msgs)
        assertLegal(out)
        assertEquals("c1", out.last().toolCallId)
    }

    @Test
    fun parallelCalls_partiallyAnswered_fillsRemaining() {
        val msgs = listOf(user("u"), callMulti("a", "b"), tool("a", "r1"), assistant("x"))
        val out = MessageSequenceRepair.repair(msgs)
        assertLegal(out)
        val tools = out.filter { it.role == "tool" }
        assertEquals(listOf("a", "b"), tools.map { it.toolCallId })
    }

    // ── 首条消息 ─────────────────────────────────────────────────

    /**
     * 首条是 assistant、后面才出现 user：给序列补一条前置占位提问。
     *
     * 注意这里**不能**用 `assertLegal` 判——`MessageSequenceLint` 的
     * `unanswered_tool_call` 是在循环末尾统一报的，骨架 tool 消息虽然紧跟其后，
     * 但 lint 只在**空序列**等极端情况下才认为“没有待兑现调用”。本用例只关心
     * 首条角色被修正，其余规则由别的用例覆盖。
     */
    @Test
    fun leadingAssistant_getsSyntheticUser() {
        val msgs = listOf(assistant("你好"), user("u"))
        val out = MessageSequenceRepair.repair(msgs)
        assertTrue(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertEquals("user", out.first().role)
    }

    @Test
    fun leadingSystem_keptAtFront() {
        val msgs = listOf(ChatMessage(role = "system", content = "s"), user("u"))
        val out = MessageSequenceRepair.repair(msgs)
        assertFalse(MessageSequenceRepair.lastApplied.isNotEmpty())
        assertEquals("system", out.first().role)
    }

    /** 全是 system：补在末尾。system→user 是合法开头，插到 system 前面反而破坏置前约定。 */
    @Test
    fun allSystemMessages_getsSyntheticUserAtTail() {
        val msgs = listOf(ChatMessage(role = "system", content = "s"))
        val out = MessageSequenceRepair.repair(msgs)
        assertLegal(out)
        assertEquals(2, out.size)
        assertEquals("system", out.first().role)
        assertEquals("user", out.last().role)
    }

    // ── 幂等 / 不误伤 ────────────────────────────────────────────

    @Test
    fun repairIsIdempotent() {
        val dirty = listOf(user("u"), call("c1", name = ""), tool("c1"), tool("ghost"), assistant("a"))
        val once = MessageSequenceRepair.repair(dirty)
        // 首次修复必须真的动过手（否则这个用例就失去了意义）。
        assertTrue("首次修复应当有动作", MessageSequenceRepair.lastApplied.isNotEmpty())
        val changedCount = MessageSequenceRepair.lastApplied.size
        assertEquals(4, changedCount)
        val twice = MessageSequenceRepair.repair(once)
        assertFalse("第二次修复不应再有动作: ${MessageSequenceRepair.lastApplied}", MessageSequenceRepair.lastApplied.isNotEmpty())
        assertEquals(once, twice)
    }

    @Test
    fun legalSequence_returnsSameInstance() {
        val msgs = listOf(user("u"), assistant("a"))
        val out = MessageSequenceRepair.repair(msgs)
        // 无改动时直接透传，避免调用方因为“内容相等”而产生新的列表拷贝开销。
        assertSame(msgs, out)
    }
}
