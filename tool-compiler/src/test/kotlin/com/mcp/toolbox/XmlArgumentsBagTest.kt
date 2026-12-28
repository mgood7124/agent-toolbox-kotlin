package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：模型把整个参数包塞进单个 name="arguments" 参数时，
 * run_code 收到的是 arguments、没有 code —— 客户端报 missing required property "code"
 *（真实现场）。契约：这种形态必须被**格式化补救**展开成顶层参数，不得下发残缺调用。
 */
class XmlArgumentsBagTest {

    @Test
    fun `arguments 包被展开成顶层参数`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"arguments\" string=\"false\">{\"code\":\"console.log(1);\",\"description\":\"d\"}</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">Show diff</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("必须展开出 code：$args", args.contains("\"code\""))
        assertFalse("不应再保留 arguments 包：$args", args.contains("\"arguments\""))
    }

    @Test
    fun `只有 arguments 一个参数时也能展开`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"arguments\" string=\"false\">{\"code\":\"x();\",\"description\":\"d\"}</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("必须展开出 code：$args", args.contains("\"code\""))
    }

    @Test
    fun `arguments 不是 JSON 对象时不展开`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"foo\">",
            "<｜｜DSML｜｜ parameter name=\"arguments\" string=\"true\">not-a-json-object</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertTrue("非 JSON 对象应原样保留", calls[0].argumentsJson.contains("\"arguments\""))
    }
}