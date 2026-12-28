package com.mcp.llm

import com.mcp.deepseek.parseToolCallFromText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端到端契约：带调用特征的外来标签被判定为调用、不执行，回 __parse_error__；
 * 只提到标签名（无特征）则视为讨论格式，当正文放行。
 */
class ForeignToolCallIntegrationTest {

    @Test
    fun `带 name 的外来标签返回语法错误`() {
        val text = """我来读文件：
<tool_call>
name="read_file">"""
        val calls = parseToolCallFromText(text)
        assertEquals(1, calls.size)
        assertEquals("__parse_error__", calls[0].second)
        assertTrue(calls[0].third.contains("未执行"))
    }

    @Test
    fun `只提到标签名 不阻断`() {
        val text = """`<tool_call>` 不是受支持格式。"""
        assertEquals(0, parseToolCallFromText(text).size)
    }

    @Test
    fun `正常中文四行调用不受影响`() {
        val text = """这是调用
read_file
轮次
call_1
数据
{"path":"/a.txt"}"""
        val calls = parseToolCallFromText(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].second)
    }
}
