package com.mcp.core.io

import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * grep 的流式内核：行号、上下文窗口（开头/结尾/窗口滚动）、计数、二进制跳过、上限。
 */
class StreamingSearchTest {

    private fun run(
        text: String,
        pattern: String = "hit",
        context: Int = 0,
        max: Int = 0,
        details: Boolean = true,
        binary: Boolean = true,
    ) = StreamingSearch.grep(
        StringReader(text), Regex(pattern), context, max, details, binary
    )

    @Test
    fun `无上下文时逐行命中`() {
        val r = run("a\nhit one\nb\nhit two\nc\n")
        assertEquals(2, r.totalMatches)
        assertEquals(listOf(2, 4), r.matches.map { it.line })
        assertEquals("hit one", r.matches[0].text)
        assertFalse(r.binary)
    }

    @Test
    fun `开头与结尾的上下文按实际行裁剪`() {
        val r = run("hit 1\nl2\nl3\nl4\nhit 5\n", context = 2)
        assertEquals(2, r.matches.size)
        val first = r.matches[0]
        assertEquals(1, first.line)
        assertEquals(1, first.contextStartLine)
        assertEquals(listOf("hit 1", "l2", "l3"), first.context)
        assertEquals(0, first.matchOffset)
        val last = r.matches[1]
        assertEquals(5, last.line)
        assertEquals(3, last.contextStartLine)
        // text.lines() 口径：结尾换行后还有一行空串，块的上下文也包含它。
        assertEquals(listOf("l3", "l4", "hit 5", ""), last.context)
        assertEquals(2, last.matchOffset)
    }

    @Test
    fun `窗口滚动后中间匹配上下文完整`() {
        val lines = (1..10).map { if (it == 5) "hit" else "l$it" }
        val r = run(lines.joinToString("\n") + "\n", context = 2)
        assertEquals(1, r.matches.size)
        val m = r.matches[0]
        assertEquals(5, m.line)
        assertEquals(3, m.contextStartLine)
        assertEquals(listOf("l3", "l4", "hit", "l6", "l7"), m.context)
        assertEquals(2, m.matchOffset)
    }

    @Test
    fun `count 模式只计数不保存正文`() {
        val r = run("hit\nhit\nno\nhit", details = false)
        assertEquals(3, r.totalMatches)
        assertTrue(r.matches.isEmpty())
    }

    @Test
    fun `maxMatches 截断详情但继续计数`() {
        val r = run((1..100).joinToString("\n") { "hit $it" }, max = 3)
        assertEquals(100, r.totalMatches)
        assertEquals(3, r.matches.size)
        assertTrue(r.truncated)
    }

    @Test
    fun `含 NUL 视为二进制`() {
        val r = run("hit\n\u0000binary\n")
        assertTrue(r.binary)
        assertEquals(0, r.totalMatches)
    }

    @Test
    fun `text 模式强制搜索二进制`() {
        val r = run("hit\n\u0000binary\n", binary = false)
        assertFalse(r.binary)
        assertEquals(1, r.totalMatches)
    }
}
