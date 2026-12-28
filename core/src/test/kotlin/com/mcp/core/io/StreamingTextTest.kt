package com.mcp.core.io

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 大文件流式读取的等价性测试：结果必须与旧「整串读回 + lines()」一致，
 * 但内存只与返回窗口有关。
 */
class StreamingTextTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(text: String): File = tmp.newFile().also { it.writeText(text, Charsets.UTF_8) }

    private fun sha256(text: String): String {
        val d = MessageDigest.getInstance("SHA-256")
        return d.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `sha256Utf8 与整串结果一致`() {
        val samples = listOf(
            "",
            "hello\nworld\n",
            "中文😀多字节\n第二行\r\nend",
            "x".repeat(100_000),
        )
        for (text in samples) {
            assertEquals(sha256(text), StreamingText.sha256Utf8(file(text)))
        }
    }

    @Test
    fun `行窗口与 lines 切片一致`() {
        val text = (1..30).joinToString("\n") { "line-$it" } + "\n"
        val f = file(text)
        val lines = text.lines()
        for ((s, e) in listOf(1 to 1, 5 to 10, 25 to 30, 30 to 30)) {
            val w = StreamingText.readWindow(f, s, e)
            assertEquals(lines.size, w.totalLines)
            assertEquals(lines.subList(s - 1, e), w.lines)
            assertEquals(s, w.startLine)
            assertEquals(e, w.endLine)
        }
    }

    @Test
    fun `end 缺省读到最后一行`() {
        val f = file("a\nb\nc")
        val w = StreamingText.readWindow(f, 2, null)
        assertEquals(listOf("b", "c"), w.lines)
        assertEquals(3, w.totalLines)
    }

    @Test
    fun `start 超过总行数时旧语义回退到最后一行`() {
        val f = file("a\nb\nc")
        val w = StreamingText.readWindow(f, 99, null)
        assertEquals(listOf("c"), w.lines)
        assertEquals(3, w.startLine)
        assertEquals(3, w.endLine)
    }

    @Test
    fun `结尾换行产生的尾部空行与 lines 一致`() {
        val f = file("a\nb\n")
        val w = StreamingText.readWindow(f, 1, null)
        assertEquals(listOf("a", "b", ""), w.lines)
        assertEquals(3, w.totalLines)
    }

    @Test
    fun `空文件按 read_file 旧语义为 0 行`() {
        val w = StreamingText.readWindow(file(""), 1, null)
        assertEquals(0, w.totalLines)
        assertTrue(w.lines.isEmpty())
    }

    @Test
    fun `end 小于 start 时与旧 coerce 语义一致返回一行`() {
        val f = file("a\nb\nc\nd\ne\n")
        val w = StreamingText.readWindow(f, 4, 2)
        assertEquals(listOf("d"), w.lines)
        assertEquals(4, w.startLine)
        assertEquals(4, w.endLine)
    }

    @Test
    fun `head_tail 与旧算法行数一致`() {
        val f = file((1..100).joinToString("\n") { "row-$it" } + "\n")
        val ht = StreamingText.readHeadTail(f, 3, 4)
        assertEquals(101, ht.totalLines)
        assertEquals(listOf("row-1", "row-2", "row-3"), ht.head)
        assertEquals(listOf("row-98", "row-99", "row-100", ""), ht.tail)
        assertEquals(94, ht.folded)
    }

    @Test
    fun `head 与 tail 重叠时不重复计算 folded`() {
        val f = file("a\nb\nc\n")
        val ht = StreamingText.readHeadTail(f, 10, 10)
        assertEquals(4, ht.totalLines)
        assertEquals(4, ht.head.size)
        assertEquals(0, ht.folded)
        assertTrue(ht.tail.isEmpty())
    }

    @Test
    fun `readSplitLf 与 readText 的 split 换行一致`() {
        val samples = listOf("", "\n", "a\n", "a\nb\r\nc\rd", "\r\n")
        for (text in samples) {
            assertEquals(text.split("\n"), StreamingText.readSplitLf(file(text)))
        }
    }

    @Test
    fun `comparePrefix 与旧 firstDiff 循环一致`() {
        val cases = listOf(
            "a\nb\nc\n" to listOf("a", "b", "x"),
            "a\nb\n" to listOf("a", "b", ""),
            "a\nb" to listOf("a", "b", "c"),
            "a\nb\n" to listOf("a"),
        )
        for ((oldText, newLines) in cases) {
            val oldLines = oldText.lines()
            var first = 0
            while (first < oldLines.size && first < newLines.size && oldLines[first] == newLines[first]) first++
            val got = StreamingText.comparePrefix(file(oldText), newLines)
            assertEquals(oldLines.size, got.totalLines)
            assertEquals(first, got.firstDiffLine)
        }
    }

    @Test
    fun `可重复打开输入流的重载与文件版一致`() {
        val text = "a\nb\nc\n"
        val reader: () -> java.io.Reader = { java.io.StringReader(text) }
        assertEquals(4, StreamingText.lineCount(reader))
        assertEquals(listOf("b", "c", ""), StreamingText.readWindow(reader, 2, null, emptyAsNoLines = false).lines)
        val cmp = StreamingText.comparePrefix(reader, listOf("a", "x"))
        assertEquals(4, cmp.totalLines)
        assertEquals(1, cmp.firstDiffLine)
    }

    @Test
    fun `tailLines 与 readLines 的 takeLast 一致`() {
        val samples = listOf(
            "",
            "\n",
            "a\nb\nc\n",
            "a\r\nb\rc\n",
            (1..5000).joinToString("\n") { "line-$it" } + "\n",
            "x".repeat(200_000) + "\ntail",
        )
        for (text in samples) {
            val f = file(text)
            for (n in listOf(1, 2, 5, 1000)) {
                assertEquals(
                    "text=${text.length}, n=$n",
                    f.readLines().takeLast(n),
                    StreamingText.tailLines(f, n),
                )
            }
        }
    }
}
