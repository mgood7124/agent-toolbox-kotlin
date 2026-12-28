package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外来调用方言的识别测试。
 *
 * 判据 = 外来标签 + 调用特征（name= / id: / 中文四行标签 / arguments），缺一不可。
 * 上一版只看标签名，模型讨论这个功能本身时每段解释都被打断；收紧后两者才可区分。
 */
class ForeignToolCallTest {

    @Test
    fun `带 name 属性的外来标签被判为调用`() {
        val text = "<tool_call>\nname=\"x\">"
        val issues = detectForeignToolCallSyntax(text)
        assertTrue("应识别：$issues", issues.isNotEmpty())
        assertTrue("行号应为 1：$issues", issues.any { it.line == 1 })
    }

    @Test
    fun `带中文四行标签的外来标签被判为调用`() {
        val text = listOf(
            "<tool_call>",
            "这是调用",
            "read_file",
            "数据",
            "{\"name\":\"read_file\",\"arguments\":{}}",
        ).joinToString("\n")
        assertTrue(detectForeignToolCallSyntax(text).isNotEmpty())
    }

    @Test
    fun `只有标签没有特征 视为讨论格式 不报错`() {
        val text = "`<tool_call>` 不是本环境支持的调用格式。"
        assertEquals(0, detectForeignToolCallSyntax(text).size)
        val text2 = "模型写了 <tool_call> 这种标签，但没带任何参数。"
        assertEquals(0, detectForeignToolCallSyntax(text2).size)
    }

    @Test
    fun `围栏内的调用是示例 不报错`() {
        val text = listOf(
            "```",
            "<tool_call>",
            "name=\"x\">",
            "```",
        ).joinToString("\n")
        assertEquals(0, detectForeignToolCallSyntax(text).size)
    }

    @Test
    fun `行内反引号包裹的标签 不报错`() {
        val text = "`<tool_call> name=x` 是引用"
        assertEquals(0, detectForeignToolCallSyntax(text).size)
    }

    @Test
    fun `漏 DSML 前缀的 invoke 带 name 被识别`() {
        val text = "<invoke name=\"read_file\">"
        val issues = detectForeignToolCallSyntax(text)
        assertTrue(issues.isNotEmpty())
        assertTrue("应提示 DSML：$issues", issues.any { it.message.contains("DSML") })
    }

    @Test
    fun `正常正文与合法 DSML 不误报`() {
        assertEquals(0, detectForeignToolCallSyntax("这段代码用中文四行协议发起调用。").size)
        val dsml = "<｜｜DSML｜｜ invoke name=\"x\"></｜｜DSML｜｜ invoke>"
        assertEquals(0, detectForeignToolCallSyntax(dsml).size)
    }

    @Test
    fun `错误文本说明未执行并列出位置`() {
        val issues = detectForeignToolCallSyntax("<tool_call>\nname=\"x\">")
        val msg = formatForeignToolCallError(issues)
        assertTrue("应说明未执行：$msg", msg.contains("未执行"))
        assertTrue("应列出行号：$msg", msg.contains("第 1 行"))
    }

    @Test
    fun `空文本与无标签文本返回空`() {
        assertEquals(0, detectForeignToolCallSyntax("").size)
        assertEquals(0, detectForeignToolCallSyntax("就是一句话").size)
        assertFalse(containsForeignToolCall("没有标签"))
    }
}
