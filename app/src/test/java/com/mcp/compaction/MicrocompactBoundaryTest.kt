package com.mcp.compaction

import com.mcp.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Microcompact.apply] 的边界安全契约。
 *
 * 现场：压缩刚算完 plan，另一条线程把缓冲重建了（会话切换 / 历史重新播撒 / 摘要提交），
 * 按下标写就抛 `Index 44 out of bounds for length 0`，整轮发送被打断。
 * 压缩是「尽力而为」的优化，不能因为它把发送打断。
 */
class MicrocompactBoundaryTest {

    private fun toolMsg(len: Int, id: String = "c1"): ChatMessage =
        ChatMessage(
            role = "tool",
            content = "spill/s1/$id.txt " + "x".repeat(len),
            toolCallId = id,
        )

    private fun plan(externalized: List<Int>) = Microcompact.Plan(
        triggerTokens = 100,
        projectedTokens = 10,
        externalized = externalized,
        savedTokens = 90,
    )

    @Test
    fun `列表被清空时不抛异常且返回0`() {
        val emptied = mutableListOf<ChatMessage>()
        val replaced = runCatching { Microcompact.apply(emptied, plan(listOf(0, 1, 44))) }
        assertEquals("越界必须被跳过而不是抛异常", 0, replaced.getOrThrow())
        assertTrue("列表应保持为空", emptied.isEmpty())
    }

    @Test
    fun `部分下标失效时其余仍能落位`() {
        val list = mutableListOf(toolMsg(5000))
        val replaced = Microcompact.apply(list, plan(listOf(0, 99)))
        assertEquals("只有下标 0 有效", 1, replaced)
        assertTrue("下标 0 应已换成占位文本", list[0].content!!.contains("结果已外置"))
    }
}
