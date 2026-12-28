package com.mcp.core.io

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 行索引必须与旧 `String.lines()` 逐行一致（含 CRLF / 孤立 CR / 结尾换行的尾部空行），
 * 才能支撑 content_pattern / expand_blocks 的等价流式化。
 */
class StreamingLineIndexTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(text: String): File = tmp.newFile().also { it.writeText(text, Charsets.UTF_8) }

    @Test
    fun `各种换行与尾部空行都与 lines 一致`() {
        val samples = listOf(
            "a\nb\n",
            "a\r\nb\r\n",
            "a\rb\r",
            "a\n\nb",
            "\n",
            "line1\n中文😀\r\nline3\rline4\n",
        )
        for (text in samples) {
            val idx = StreamingLineIndex.build(file(text))
            val expected = text.lines()
            assertEquals("总行数（${text.replace("\n", "\\n")}）", expected.size, idx.totalLines)
            for (i in expected.indices) {
                assertEquals("第 $i 行", expected[i], idx.readLine(i))
            }
        }
    }

    @Test
    fun `空文件按 read_file 旧语义是 0 行，lines 口径是 1 个空行`() {
        assertTrue(StreamingLineIndex.build(file("")).totalLines == 0)
        val asLines = StreamingLineIndex.build(file(""), emptyAsNoLines = false)
        assertEquals(1, asLines.totalLines)
        assertEquals("", asLines.readLine(0))
    }

    @Test
    fun `构建时的行回调与 lines 一致且不留在索引里`() {
        val text = "a\nb\r\nc\r"
        val seen = ArrayList<String>()
        val idx = StreamingLineIndex.build(file(text)) { _, line -> seen.add(line) }
        assertEquals(text.lines(), seen)
        assertEquals(text.lines().size, idx.totalLines)
    }

    @Test
    fun `块边界上的 CRLF 与孤立 CR 都不能跳过后一块`() {
        val block = 64 * 1024
        val samples = listOf(
            "x".repeat(block - 1) + "\r\ntail",
            "x".repeat(block - 1) + "\rtail",
            "x".repeat(block - 1) + "\r\n" + "y".repeat(block) + "\r\nend",
        )
        for (text in samples) {
            val idx = StreamingLineIndex.build(file(text))
            val expected = text.lines()
            assertEquals("总行数", expected.size, idx.totalLines)
            for (i in expected.indices) {
                assertEquals("第 $i 行", expected[i], idx.readLine(i))
            }
        }
    }

    @Test
    fun `按需读取区间`() {
        val idx = StreamingLineIndex.build(file("1\n2\n3\n4\n"))
        assertEquals(listOf("2", "3"), idx.lines(1, 2))
    }

    @Test
    fun `流式索引（SAF 路径）与 lines 一致`() {
        val samples = listOf("", "a\nb\n", "a\r\nb\rc", "\n", "中文😀\n第二行")
        for (text in samples) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val idx = StreamingLineIndex.buildFromStream({ ByteArrayInputStream(bytes) })
            val expected = text.lines()
            assertEquals("总行数", expected.size, idx.totalLines)
            for (i in expected.indices) assertEquals("第 $i 行", expected[i], idx.readLine(i))
        }
    }
}
