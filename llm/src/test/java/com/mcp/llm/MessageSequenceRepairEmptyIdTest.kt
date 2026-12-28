package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空 tool_call id 的修复契约。
 *
 * 线上事故（23:24:37）：
 * ```
 * [OPENAI] chat/completions 失败: input[197].tool_calls: duplicate tool call ID null
 * ```
 * 成因：产出的 tool_call 里 `id` 是 null/空。JSON 里两个 null 就是「同一个 id」，
 * 上游于是判定重复并把**整单**拒绝。原先的修复只管「空 name」，空 id 原样留下，
 * 这条坏数据于是每轮重发、会话永久 400。
 *
 * 现在改成「补唯一 id」而不是丢弃：保住调用本身的信息，成对改写 assistant 与 tool 两侧，
 * 且同一轮内确定性生成（跨轮重放值不变，不打掉前缀缓存）。
 */
class MessageSequenceRepairEmptyIdTest {

    private fun assistantWith(calls: List<ToolCall>, content: String? = null) =
        ChatMessage(role = "assistant", content = content, toolCalls = calls)

    private fun toolMsg(id: String?, content: String = "ok") =
        ChatMessage(role = "tool", content = content, toolCallId = id)

    private fun user(text: String = "hi") = ChatMessage(role = "user", content = text)

    private fun call(id: String, name: String = "run_bash") =
        ToolCall(id = id, type = "function", function = ToolCallFunction(name, "{}"))

    @Test
    fun `多条空 id 的 tool_call 会被补成互不相同的 id`() {
        // 三条未配对的空 id 调用：这是「null 撞成同一个 id」的真实形态（并行调用中途被打断）。
        val msgs = listOf(
            user(),
            assistantWith(listOf(call(""), call(""), call(""))),
        )
        val out = MessageSequenceRepair.repair(msgs)
        val ids = out.filter { it.role == "assistant" }
            .flatMap { it.toolCalls ?: emptyList() }
            .map { it.id }
        assertEquals("调用条数同理不变——补 id 不是丢弃", 3, ids.size)
        assertEquals("补出来的 id 必须互不相同，否则上游仍判重复", ids.size, ids.toSet().size)
        val toolIds = out.filter { it.role == "tool" }.map { it.toolCallId }
        assertTrue("补齐后不该再有空 id", ids.none { it.isBlank() } && toolIds.none { it.isNullOrBlank() })
    }

    @Test
    fun `已有 id 不受影响且不与新生成的冲突`() {
        val msgs = listOf(
            user(),
            assistantWith(listOf(call("call_gen_1"), call(""))),
            toolMsg("call_gen_1"),
            toolMsg(""),
        )
        val out = MessageSequenceRepair.repair(msgs)
        val ids = out.filter { it.role == "assistant" }.flatMap { it.toolCalls ?: emptyList() }.map { it.id }
        assertTrue("原有 id 必须原样保留", ids.contains("call_gen_1"))
        assertEquals("不能和已存在的 id 撞车", ids.size, ids.toSet().size)
    }

    @Test
    fun `单个空 id 仍按旧语义丢弃而不是补号`() {
        // 上游报的是 duplicate；孤零零一个 null 不会撞车，丢弃对语义损失最小，
        // 也避免把本该剔掉的半个调用强行留下来。
        val msgs = listOf(user(), assistantWith(listOf(call(""))), toolMsg(""), ChatMessage(role = "assistant", content = "a"))
        val out = MessageSequenceRepair.repair(msgs)
        assertTrue("单条空 id 的调用应被整对剔除", out.none { it.role == "tool" })
        assertTrue("对应的 assistant tool_call 也不该留下", out.none { !it.toolCalls.isNullOrEmpty() })
    }

    @Test
    fun `修复是幂等的`() {
        val msgs = listOf(
            user(),
            assistantWith(listOf(call(""))),
            toolMsg(""),
        )
        val once = MessageSequenceRepair.repair(msgs)
        val twice = MessageSequenceRepair.repair(once)
        assertEquals("第二次不该再改任何东西", once, twice)
    }
}