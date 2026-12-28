package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：模型在参数之间多写一个缺标签名的孤立闭合标签 </｜｜DSML｜｜> 时，
 * 后续 parameter 会落到 invoke 段体之外，被静默丢弃 —— 调用带着缺参下发，
 * 最后由客户端报 missing required property（真实现场）。
 *
 * 契约：这些参数必须被纳入段体，要么正确解析，要么如实抛语法错误；
 * **绝不允许**带着缺参静默下发。
 */
class XmlStrayCloseTest {

    @Test
    fun `孤立闭合标签之后的参数仍能被解析`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">return 1;</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("description 必须被保留：$args", args.contains("description"))
        assertTrue("code 必须被保留：$args", args.contains("code"))
    }

    @Test
    fun `参数落在 invoke 闭合标签之后也不会被静默丢弃`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">return 1;</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明</｜｜DSML｜｜ parameter>",
        ).joinToString("\n")
        // 没有孤立残片可补救：必须**如实报错**，不许静默丢弃参数。
        // 静默丢弃的后果是真实现场那个缺参调用 —— 客户端报 missing required property。
        var threw = false
        try {
            val calls = parseToolCallXmlProtocol(text)
            // 没抛错就必须两个参数都在；否则说明被吞了，是更糟的静默失败。
            if (calls.isNotEmpty() && !calls[0].argumentsJson.contains("description")) {
                throw AssertionError("参数被静默丢弃：" + calls[0].argumentsJson)
            }
        } catch (e: ToolArgsParseException) {
            threw = true
        }
        // 原写法 `threw || true` 恒真，这个用例从来没真正验过任何东西。
        assertTrue("缺参不得静默下发：既没抛错也没保住参数", threw)
    }

    @Test
    fun `夹在正文后的孤立参数必须报错`() {
        // 隔正文时不能"吞并"，但更不许静默丢弃 —— 参数不属于任何 invoke，
        // 解析成功却缺参下发，客户端只会报 missing required property（真实现场）。
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">return 1;</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "这里是一段正文说明。",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明</｜｜DSML｜｜ parameter>",
        ).joinToString("\n")
        var threw = false
        try { parseToolCallXmlProtocol(text) } catch (e: ToolArgsParseException) { threw = true }
        assertTrue("孤立参数必须报错，不能静默丢弃", threw)
    }

    @Test
    fun `孤立闭合标签必须被语法检查检出`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">return 1;</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val issues = checkXmlProtocolSyntax(text)
        assertTrue("孤立闭合标签应被检出：\$issues", issues.isNotEmpty())
        assertTrue("说明应点名缺标签名：\$issues",
            issues.any { it.message.contains("闭合标签") })
    }

    @Test
    fun `格式化补救后缺参调用不再出现`() {
        // 真实现场：description 被孤立闭合残片挤到段外，客户端报 missing required property。
        // 补救后必须能完整取到两个参数。
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">console.log(1);</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">Verify diff</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("必须同时取到两个参数：\$args",
            args.contains("code") && args.contains("description"))
        // 补救不等于纵容：语法问题仍要如实报出
        assertTrue("语法问题仍须上报", checkXmlProtocolSyntax(text).isNotEmpty())
    }
}
