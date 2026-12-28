package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlRealWorldCaseTest {
    @Test
    fun `用户现场原文必须解析出 code 与 description`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"arguments\" string=\"false\">{\"code\":\"const a=1;\",\"description\":\"Read test project\"}</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"name\" string=\"true\">run_code</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
        val args = calls[0].argumentsJson
        assertTrue("必须有 code：$args", args.contains("\"code\""))
        assertTrue("必须有 description：$args", args.contains("\"description\""))
        assertFalse("不该有 arguments 包：$args", args.contains("\"arguments\""))
        assertFalse("不该有冗余 name：$args", args.contains("\"name\""))
    }
}