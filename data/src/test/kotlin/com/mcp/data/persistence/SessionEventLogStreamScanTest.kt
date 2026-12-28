package com.mcp.data.persistence

import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流式扫描必须与旧的整串扫描逐字段等价；否则读路径的 torn-tail 自愈 / header 识别 /
 * seq 重建会出现「只在文件大时」才暴露的漂移。
 */
class SessionEventLogStreamScanTest {

    private val header =
        """{"type":"session","version":2,"id":"s1","createdAt":100,"tag":"oa"}"""
    private val user1 =
        """{"type":"message","seq":0,"isUser":true,"content":"hi","id":"1"}"""
    private val assistant1 =
        """{"type":"message","seq":1,"isUser":false,"content":"hello","id":"2","parentId":"1"}"""

    private fun same(text: String) {
        val a = SessionEventLog.scan(text)
        val b = SessionEventLog.scanStream(StringReader(text))
        assertEquals(a, b)
    }

    @Test
    fun `正常 JSONL 与整串扫描等价`() {
        same("$header\n$user1\n$assistant1\n")
    }

    @Test
    fun `无尾随换行的完整末行等价`() {
        same("$header\n$user1\n$assistant1")
    }

    @Test
    fun `半截尾行标记 tornTail`() {
        val text = "$header\n$user1\n{\"type\":\"message\",\"content\":\"cut"
        val a = SessionEventLog.scan(text)
        val b = SessionEventLog.scanStream(StringReader(text))
        assertEquals(a, b)
        assertTrue(b.tornTail)
        assertEquals(1, b.events.size)
    }

    @Test
    fun `中间损坏行保留已提交前缀且不算 tornTail`() {
        val text = "$header\n$user1\nnot-json\n$assistant1\n"
        same(text)
        assertFalse(SessionEventLog.scanStream(StringReader(text)).tornTail)
    }

    @Test
    fun `旧 JSON 数组格式仍可读`() {
        same("""[{"isUser":true,"content":"a"},{"isUser":false,"content":"b"}]""")
    }

    @Test
    fun `前导空行和空白不影响事件序`() {
        same("\n\n  $header\n\n$user1\n   \n$assistant1\n")
    }

    @Test
    fun `空文件与纯空白都扫成空`() {
        assertEquals(SessionEventLog.scan(""), SessionEventLog.scanStream(StringReader("")))
        assertEquals(SessionEventLog.scan("  \n\n"), SessionEventLog.scanStream(StringReader("  \n\n")))
    }
}
