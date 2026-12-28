package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回归：主体调用能解析、尾部残片写坏时，语法检查必须报出来。 */
class XmlBadTagNameTest {

    @Test
    fun `坏标签名被语法检查报出`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\">x</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "<｜｜DSML｜｜ /parameter>",
        ).joinToString("\n")
        assertEquals(1, parseToolCallXmlProtocol(text).size)
        val issues = checkXmlProtocolSyntax(text)
        assertTrue("坏标签名应被检出：$issues", issues.isNotEmpty())
        assertTrue("说明应点名：$issues", issues.any { it.message.contains("标签名不合法") })
    }

    @Test
    fun `合法标签不误报`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\">x</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        assertEquals(0, checkXmlProtocolSyntax(text).size)
    }

    @Test
    fun `围栏内的坏标签不报错`() {
        val text = listOf(
            "```",
            "<｜｜DSML｜｜ /parameter>",
            "```",
        ).joinToString("\n")
        assertEquals(0, checkXmlProtocolSyntax(text).size)
    }
}
