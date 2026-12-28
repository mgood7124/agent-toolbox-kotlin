package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlNameParamTest {
    @Test
    fun `invoke 内多余的 name 参数不得混进 arguments`() {
        // 真实现场：模型既在 invoke 上写 name="run_code"，又额外写了一个
        // parameter name="name"。后者不是工具参数，混进 arguments 会被 schema 判为多余键，
        // 而真正的 code 还在 arguments 包里 —— 客户端报 missing required property "code"。
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"arguments\" string=\"false\">{\"code\":\"console.log(1);\",\"description\":\"d\"}</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"name\" string=\"true\">run_code</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("必须展开出 code：$args", args.contains("\"code\""))
        assertFalse("多余的 name 参数不该混进 arguments：$args", args.contains("\"name\""))
    }
}