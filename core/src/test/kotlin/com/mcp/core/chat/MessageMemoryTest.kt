package com.mcp.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话态字节预算的估算口径：必须单调、把大字段都算进去。
 */
class MessageMemoryTest {

    @Test
    fun `空消息只算固定开销`() {
        val m = ChatMessage(isUser = true)
        assertTrue(MessageMemory.estimate(m) > 0)
        assertEquals(0L, MessageMemory.stringBytes(""))
        assertEquals(0L, MessageMemory.stringBytes(null))
    }

    @Test
    fun `正文按 UTF-16 每字符两字节计`() {
        val short = ChatMessage(isUser = true, content = "abc")
        val long = ChatMessage(isUser = true, content = "abc" + "x".repeat(1_000))
        val delta = MessageMemory.estimate(long) - MessageMemory.estimate(short)
        assertEquals(2_000L, delta)
    }

    @Test
    fun `工具调用的入参与结果都计入`() {
        val plain = ChatMessage(isUser = false, content = "done")
        val withTool = ChatMessage(
            isUser = false,
            content = "done",
            toolCall = ToolCallData(
                id = "call_1",
                name = "read_file",
                arguments = "a".repeat(100),
                result = "b".repeat(10_000),
            ),
        )
        val delta = MessageMemory.estimate(withTool) - MessageMemory.estimate(plain)
        assertTrue("工具结果的大字符串必须计入（delta=$delta）", delta >= 20_000L)
    }

    @Test
    fun `批量估算等于逐条求和`() {
        val list = listOf(
            ChatMessage(isUser = true, content = "hello"),
            ChatMessage(isUser = false, content = "world", thinking = "hmm"),
        )
        assertEquals(list.sumOf { MessageMemory.estimate(it) }, MessageMemory.estimateAll(list))
    }
}
