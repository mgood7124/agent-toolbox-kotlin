package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 真实报文回归：模型直接吐出裸 JSON 调用（无围栏）时必须能解析。 */
class JsonRealPayloadTest {

    @Test
    fun `裸 JSON 调用可解析`() {
        val text = """{"name": "run_code", "arguments": {"code": "const out = [];"}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size, "应解析出 1 个调用，实际=${calls.size}")
        assertEquals("run_code", calls[0].name)
    }

    @Test
    fun `code 内含转义换行的裸 JSON 可解析`() {
        val text = """{"name": "run_code", "arguments": {"code": "const out = [];\nconst g = tools.grep({ pattern: \"a|b\" });"}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size, "应解析出 1 个调用，实际=${calls.size}")
        assertTrue(calls[0].argumentsJson.contains("tools.grep"))
    }

    @Test
    fun `前面带说明文字的裸 JSON 可解析`() {
        val text = "我先查一下用法：\n" + """{"name": "run_code", "arguments": {"code": "return 1;"}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size, "应解析出 1 个调用，实际=${calls.size}")
    }

    @Test
    fun `前面带单反引号时也应能解析`() {
        val text = "调用 `grep` 如下：\n" + """{"name": "run_code", "arguments": {"code": "return 1;"}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size, "应解析出 1 个调用，实际=${calls.size}")
    }
}
