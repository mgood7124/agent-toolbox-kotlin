package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertTrue

class FallbackLocationTest {

    @Test
    fun prosePrefixThenBrokenJsonStillLocates() {
        val text = """`$"..."` 内插字符串里包含 `@"` 时发生语法冲突。

{"name": "run_code", "arguments": {"code": "const x = "a";", "description": "d"}}"""
        val i = checkJsonProtocolSyntax(text)
        println("[FALLBACK] -> " + i)
        assertTrue(i.isNotEmpty(), "必须报出至少一条问题")
        assertTrue(i.none { it.contains("未能定位") }, "不应是笼统文案")
    }

    @Test
    fun proseInsideStringDoesNotVanish() {
        val text = """说明：把 "标识符" 改掉。
{"name": "run_code", "arguments": {"code": "return "ok";", "description": "d"}}"""
        val i = checkJsonProtocolSyntax(text)
        println("[FALLBACK] balanced -> " + i)
        assertTrue(i.isNotEmpty(), "必须报出至少一条问题")
    }
}
