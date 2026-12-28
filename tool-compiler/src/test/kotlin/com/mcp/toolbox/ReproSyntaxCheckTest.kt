package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReproSyntaxCheckTest {
    val valid = """{"name":"run_code","arguments":{"code":"x"}}"""
    val bad = """{"name":"run_code","arguments":{"code":"val s = "hi";"}}"""

    @Test
    fun validOk() {
        val i = checkJsonProtocolSyntax(valid)
        println("[REPRO] valid -> " + i)
        assertEquals(0, i.size)
    }

    @Test
    fun badOk() {
        val i = checkJsonProtocolSyntax(bad)
        println("[REPRO] bad -> " + i)
        assertTrue(i.isNotEmpty())
    }

    @Test
    fun codeWithCommentLineParses() {
        val text = """{"name":"run_code","arguments":{"code":"val a = 1\n// note\nval b = 2"}}"""
        val calls = parseToolCallJsonProtocol(text)
        println("[REPRO] comment-line -> " + calls.size)
        assertEquals(1, calls.size)
        assertTrue(checkJsonProtocolSyntax(text).isEmpty())
    }

    @Test
    fun unterminatedStringReportsQuote() {
        val text = """{"name":"run_code","arguments":{"code":"abc\"}"""
        val i = checkJsonProtocolSyntax(text)
        println("[REPRO] unterm -> " + i)
        assertTrue(i.any { it.contains("双引号") })
    }

    /**
     * 真实现场（网关 502）：模型在 JSON 字符串值里写了裸双引号。
     *
     * 整段括号失衡（matchJsonValue 返回 null），旧实现只报「对象没有闭合」，
     * 模型收到的修法与真实错因（引号没转义）对不上，只会照抄重试。
     */
    @Test
    fun unescapedQuoteInsideUnclosedObjectReportsQuote() {
        val text = """{"name": "run_code", "arguments": {"code": "const r = await tools.read({ file_path: "Yg.Ems.WpfApp/Views/Equipment/BakeRecipePage.xaml", limit: 3 });", "description":"Read XAML before overwrite"}}"""
        val i = checkJsonProtocolSyntax(text)
        println("[REPRO] unescaped-in-unclosed -> " + i)
        assertTrue(i.any { it.contains("双引号") }, "必须报引号未转义，而不是笼统的括号缺失：" + i)
        assertTrue(i.any { it.contains("列") }, "应带行列号：" + i)
    }
    /**
     * 真实现场（网关 502，第二次）：模型被截断在未转义引号之后，括号未闭合。
     * 必须仍然报「引号未转义」，不能只说「无法定位」。
     */
    @Test
    fun truncatedAfterUnescapedQuoteStillReportsQuote() {
        val text = """{"name": "run_code", "arguments": {"code": "const r = await tools.read({ file_path: "D:\\GZQ\\ems26024\\Yg.Ems.WpfApp\\Views\\Equipment\\BakeRecipePage.xaml", limit: 5 });\nreturn "read ok, lines=" + r.totalLines;"}"""
        val i = checkJsonProtocolSyntax(text)
        println("[REPRO] truncated -> " + i)
        assertTrue(i.any { it.contains("双引号") }, "应报引号未转义：" + i)
    }

    /**
     * 同一处错因不得重复报两遍（真实现场：文案里同一行列号出现两次）。
     */
    @Test
    fun syntaxIssuesAreDistinct() {
        val text = """{"name": "run_code", "arguments": {"code": "const r = await tools.read({ file_path: "Yg.Ems.WpfApp/Views/Equipment/BakeRecipePage.xaml", limit: 3 });\nreturn "read ok";", "description": "x"}}"""
        val i = checkJsonProtocolSyntax(text)
        println("[REPRO] distinct -> " + i)
        assertTrue(i.isNotEmpty())
        assertEquals(i.size, i.distinct().size)
    }

    /**
     * 合法 JSON（内层引号已正确转义）必须能被解析出 1 条调用。
     *
     * 真实现场（17:02 日志）：模型这次写对了（内层引号带反斜杠），
     * 却仍被当成正文吞掉 —— findJsonCallSpans 先命中了 code 值里的 `{`，
     * matchJsonValue 从字符串中间起算必然失衡，整条调用漏掉。
     */
    @Test
    fun validCallWithNestedBracesInCodeParses() {
        val text = """{"name": "run_code", "arguments": {"code": "const r = await tools.read({ file_path: \"Yg.Ems.WpfApp/Views/Equipment/BakeRecipePage.xaml\", limit: 3 });\nreturn \"read ok, lines=\" + r.totalLines;", "description": "Read XAML before overwrite"}}"""
        val issues = checkJsonProtocolSyntax(text)
        println("[REPRO] nested-brace issues -> " + issues)
        assertEquals(0, issues.size)
        val calls = parseToolCallJsonProtocol(text)
        println("[REPRO] nested-brace calls -> " + calls.size)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
    }

    /**
     * 真实现场（18:49）：code 值里含大量转义引号与 [ ] { } 字面量，
     * 整段 JSON 因某处漏转义而非法。检查器必须给出**具体位置**，
     * 不能回落到「未能定位到具体位置」。
     */
    @Test
    fun longEscapedCodeStillLocatesIssue() {
        val text = """{"name": "run_code", "arguments": {"code": "const lines = [\n  \"using System;\",\n  \"{\",\n  \"    \\"id AS Id,\\"\",\n];", "description": "x"}}"""
        val i = checkJsonProtocolSyntax(text)
        println("[REPRO] long-escaped -> " + i)
        assertTrue(i.isNotEmpty(), "应报出至少一处问题")
        assertTrue(i.none { it.contains("未能定位") }, "不应落到通用文案：" + i)
    }
}
