package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 契约：**补救必须记账**。
 *
 * 补救（抹孤立闭合残片、展开 arguments 包）只是兜底，不是「改对了就完事」——
 * 静默修复等于训练模型继续犯错。每次补救都必须产出一条说明，由上层合成
 * __repair_note__ 回喂模型，并且补救后仍要接受格式检查。
 */
class XmlRepairNotesTest {

    @Test
    fun `抹掉孤立闭合残片要记账`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">x();</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val notes = mutableListOf<String>()
        parseToolCallXmlProtocol(text, notes)
        assertTrue("补救必须产出说明：$notes", notes.isNotEmpty())
        // 说明文案随语义变更调整：现在这类残片不再被「抹掉」，而是按栈顶补成
        // 合法闭合标签（`</｜｜DSML｜｜ parameter>`），所以措辞是「缺标签名」。
        assertTrue("说明应点名缺标签名的残片：$notes", notes.any { it.contains("缺标签名") })
    }

    @Test
    fun `展开 arguments 包要记账`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"arguments\" string=\"false\">{\"code\":\"x();\",\"description\":\"d\"}</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(text, notes)
        assertEquals(1, calls.size)
        assertTrue("补救必须产出说明：$notes", notes.isNotEmpty())
        assertTrue("说明应点名 arguments 包：$notes", notes.any { it.contains("arguments") })
    }

    @Test
    fun `格式正确时不产出补救说明`() {
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">x();</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">d</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val notes = mutableListOf<String>()
        parseToolCallXmlProtocol(text, notes)
        assertTrue("合法格式不该有补救说明：$notes", notes.isEmpty())
    }
}