package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上游 400 duplicate tool call ID 的定点修复契约（真机现场 oa-9089d62f）。 */
class DuplicateToolCallIdsTest {

    private fun assistant(vararg ids: String) = ChatMessage(
        role = "assistant",
        toolCalls = ids.map {
            ToolCall(id = it, type = "function", function = ToolCallFunction(name = "run_code", arguments = "{}"))
        },
    )

    private fun tool(id: String) = ChatMessage(role = "tool", content = "ok", toolCallId = id)

    @Test
    fun `解析上游错误里的目标 id`() {
        assertEquals(
            "call_7a03a639449543448a6b0783",
            DuplicateToolCallIds.targetOf("input[5].tool_calls: duplicate tool call ID call_7a03a639449543448a6b0783"),
        )
        assertNull(DuplicateToolCallIds.targetOf("duplicate tool call ID null"))
        assertNull(DuplicateToolCallIds.targetOf("duplicate tool call ID call_gen_1"))
    }

    @Test
    fun `第二个重复调用与其 tool 结果成对改写`() {
        val messages = listOf(
            ChatMessage(role = "system", content = "sys"),
            ChatMessage(role = "user", content = "hi"),
            assistant("call_dup"),
            tool("call_dup"),
            assistant("call_dup"),
            tool("call_dup"),
        )
        val plan = DuplicateToolCallIds.plan(messages, "call_dup")!!
        assertEquals(1, plan.rewrittenCount)
        val byIndex = plan.replacements.toMap()
        assertEquals("call_gen_1", byIndex[4]!!.toolCalls!!.single().id)
        assertEquals("call_gen_1", byIndex[5]!!.toolCallId)
        // 首份保持原样
        assertEquals("call_dup", messages[2].toolCalls!!.single().id)
        assertEquals("call_dup", messages[3].toolCallId)
    }

    @Test
    fun `同一 assistant 消息里的重复 id 按顺序配对`() {
        val messages = listOf(
            assistant("call_dup", "call_dup"),
            tool("call_dup"),
            tool("call_dup"),
        )
        val plan = DuplicateToolCallIds.plan(messages, "call_dup")!!
        val byIndex = plan.replacements.toMap()
        assertEquals(listOf("call_dup", "call_gen_1"), byIndex[0]!!.toolCalls!!.map { it.id })
        // 第一条 tool 仍认领首份，第二条 tool 认领改写后的新 id
        assertEquals("call_gen_1", byIndex[2]!!.toolCallId)
        assertEquals(null, byIndex[1])
    }

    @Test
    fun `全量去重可修复旧历史里的多组重复 id 且保留配对`() {
        val messages = listOf(
            assistant("call_a", "call_b"),
            tool("call_a"),
            tool("call_b"),
            assistant("call_a"),
            tool("call_a"),
            assistant("call_b"),
            tool("call_b"),
        )
        val fixed = DuplicateToolCallIds.dedupeAll(messages)
        val ids = fixed.flatMap { it.toolCalls?.map { tc -> tc.id } ?: emptyList() }
        assertEquals(ids.size, ids.toSet().size)
        // 两条消息里的 tool 结果各自跟改写后的调用配对
        val assistantCalls = fixed.filter { it.role == "assistant" }.flatMap { it.toolCalls!! }
        val toolIds = fixed.filter { it.role == "tool" }.map { it.toolCallId!! }
        assertEquals(assistantCalls.map { it.id }, toolIds)
        // 无重复输入原样返回同一引用
        val clean = listOf(assistant("call_x"), tool("call_x"))
        assertTrue(DuplicateToolCallIds.dedupeAll(clean) === clean)
    }

    @Test
    fun `无重复或骨架 id 不改写`() {
        val single = listOf(assistant("call_a"), tool("call_a"))
        assertNull(DuplicateToolCallIds.plan(single, "call_a"))
        assertNull(DuplicateToolCallIds.plan(listOf(assistant("call_gen_1"), assistant("call_gen_1")), "call_gen_1"))
        val plan = DuplicateToolCallIds.plan(
            listOf(assistant("call_dup"), assistant("call_dup"), tool("call_gen_1")),
            "call_dup",
        )!!
        // 新 id 跳过已占用的 call_gen_1
        assertTrue(plan.replacements.any { it.second.toolCalls?.single()?.id == "call_gen_2" })
    }
}
