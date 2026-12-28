package com.mcp.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [normalizeBrokenDsmlTags] 的回归测试。
 *
 * 全部用例都来自 `/v1` 网关的真实日志：DeepSeek 长上下文下，模型反复在**参数闭合标签**
 * 上漏写 `</`，解析器认不出 → 判「无法解析出任何调用」→ 整轮重试 → 模型再写一遍同样
 * 的东西。连续 4 次、每次约 15 万 prompt tokens，最后 502。
 * 那段文本只差两个字符就能解析，就地补比整轮重试便宜三个数量级。
 */
class NormalizeBrokenDsmlTest {

    private val bar = "｜｜"

    /** 真实现场原文：第二个 parameter 的闭合标签缺 `</`。 */
    @Test
    fun `补齐参数闭合标签缺的斜杠后可以正常解析`() {
        val broken = """
            <$bar DSML $bar calls>
            <$bar DSML $bar invoke name="run_code">
            <$bar DSML $bar parameter name="code" string="true">const x = 1;</$bar DSML $bar parameter>
            <$bar DSML $bar parameter name="description" string="true">读文件$bar DSML $bar parameter>
            </$bar DSML $bar invoke>
            </$bar DSML $bar calls>
        """.trimIndent()

        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(broken, notes)
        assertEquals("补齐后必须解析出 1 个调用，实际 notes=$notes", 1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue("code 参数丢了: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("const x = 1;"))
        assertTrue("description 参数丢了: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("读文件"))
    }

    /** 真实现场 v2：文末三层闭合逐级丢字（`｜｜DSML｜｜>` / `<…invoke>` / `<…calls>`）。 */
    @Test
    fun `文末闭合逐级丢字也能修复成可解析`() {
        val broken = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar invoke name=\"run_code\">",
            "<$bar DSML $bar parameter name=\"code\" string=\"true\">const a = 1;</$bar DSML $bar parameter>",
            "<$bar DSML $bar parameter name=\"description\" string=\"true\">Verify repository$bar DSML $bar>",
            "<$bar DSML $bar invoke>",
            "<$bar DSML $bar calls>",
        ).joinToString("\n")

        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(broken, notes)
        assertEquals("必须解析出 1 个调用，实际 notes=$notes", 1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue("code 丢了: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("const a = 1;"))
        assertTrue("description 丢了: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("Verify repository"))
    }

    /** 参数被截断（文末停在 parameter 中间）时**不许**自动闭合 —— 那会把半段代码当完整值执行。 */
    @Test
    fun `参数未闭合时不自动补全`() {
        val broken = "<$bar DSML $bar calls>\n<$bar DSML $bar invoke name=\"t\">\n" +
            "<$bar DSML $bar parameter name=\"code\" string=\"true\">const a = 1;"
        val (fixed, _) = normalizeBrokenDsmlTags(broken)
        assertTrue("不该凭空补出 parameter 闭合: $fixed", !fixed.contains("</$bar DSML $bar parameter>"))
    }

    /** 复合提醒里只有自动修复项时，残差必须为空（否则仍会触发整轮重试）。 */
    @Test
    fun `全自动修复时残差为空`() {
        val note = listOf(
            "【⚠ 工具调用格式提醒】你的上一次调用格式不规范，已自动修正并执行：",
            DSML_AUTO_FIX_MARK + "第 184 行的 `$bar DSML $bar parameter>` 缺开头的 `</`，已按闭合标签补成 `</$bar DSML $bar parameter>`",
            "—— 请在下一次调用中按上述提示改正，避免重复触发。",
        ).joinToString("\n")
        assertEquals(emptyList<String>(), residualSyntaxIssues(note))
    }

    /** 只要还有一处**没修好**的真问题，残差就必须保留它。 */
    @Test
    fun `存在真问题时残差保留`() {
        val note = listOf(
            "【⚠ 工具调用格式提醒】你的上一次调用格式不规范，已自动修正并执行：",
            DSML_AUTO_FIX_MARK + "第 8 行已补 `</`",
            "`invoke` 缺少 name 属性（应写成 `<…invoke name=\"工具名\">`）",
            "—— 请在下一次调用中按上述提示改正，避免重复触发。",
        ).joinToString("\n")
        val residual = residualSyntaxIssues(note)
        assertEquals(1, residual.size)
        assertTrue("应保留真问题: $residual", residual[0].contains("缺少 name 属性"))
    }

    /**
     * 真实现场：模型把参数整体包进单个 `arguments`，且**漏了 invoke 开标签**。
     *
     * 兜底路径原先先按「有没有 code 参数」推断工具名、再展开 arguments 包 ——
     * 展开前 args 里只有 arguments 一个键，推断必然失败，整段被当正文丢掉，
     * 于是调用根本没被识别，客户端只能靠模型再写一遍（或者干脆下发坏的）。
     */
    @Test
    fun `arguments 包裹加漏 invoke 也能识别成 run_code`() {
        val text = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar parameter name=\"arguments\" string=\"false\">" +
                "{\"code\": \"const a = 1;\", \"description\": \"读文件\"}</$bar DSML $bar parameter>",
            "<$bar DSML $bar parameter name=\"description\">读文件</$bar DSML $bar parameter>",
            "</$bar DSML $bar calls>",
        ).joinToString("\n")

        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(text, notes)
        assertEquals("必须识别出 1 个调用，实际 notes=$notes", 1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue("code 丢了: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("const a = 1;"))
        assertTrue(
            "展开 arguments 包必须留痕（否则模型下一轮照旧）: $notes",
            notes.any { it.contains("arguments") },
        )
    }

    /** 包内参数必须按字符串输出：`"true"` / `"123"` 不能被当成类型字面量。 */
    @Test
    fun `arguments 包内参数保持字符串类型`() {
        val text = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar invoke name=\"run_code\">",
            "<$bar DSML $bar parameter name=\"arguments\" string=\"false\">" +
                "{\"code\": \"true\", \"description\": \"123\"}</$bar DSML $bar parameter>",
            "</$bar DSML $bar invoke>",
            "</$bar DSML $bar calls>",
        ).joinToString("\n")

        val calls = parseToolCallXmlProtocol(text, mutableListOf())
        assertEquals(1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("code 必须是字符串字面量: $args", args.contains("\"code\":\"true\""))
        assertTrue("description 必须是字符串字面量: $args", args.contains("\"description\":\"123\""))
    }

    /**
     * 真实现场（09:12）：`arguments` 的值尾部粘上了**下一个键**：
     * `{...", "description": "读取过程数据…"}}` —— 整段 JSON 因此非法，
     * 客户端报 missing required property "code"，看起来像参数丢了。
     */
    @Test
    fun `arguments 值尾部粘连下一个键时能切干净`() {
        val bag = "{\"code\": \"const a = 1;\", \"description\": \"读取过程数据\"}}"
        val text = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar invoke name=\"run_code\">",
            "<$bar DSML $bar parameter name=\"arguments\" string=\"false\">" + bag + "</$bar DSML $bar parameter>",
            "<$bar DSML $bar parameter name=\"description\">读取过程数据</$bar DSML $bar parameter>",
            "</$bar DSML $bar invoke>",
            "</$bar DSML $bar calls>",
        ).joinToString("\n")

        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(text, notes)
        assertEquals("必须解析出 1 个调用，notes=$notes", 1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("code 必须干净地解析出来: $args", args.contains("\"code\":\"const a = 1;\""))
        assertTrue("尾部不该残留多余键: $args", !args.contains("}}"))
        assertTrue("裁剪必须留痕: $notes", notes.any { it.contains("arguments") })
    }

    /** 嵌套两层的 arguments 包也要剥到底（内层是 JSON 对象，不是字符串）。 */
    @Test
    fun `嵌套 arguments 包能剥到底`() {
        val inner = "{\"code\": \"x\", \"description\": \"y\"}"
        val outer = "{\"arguments\": " + inner + "}"
        val text = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar invoke name=\"run_code\">",
            "<$bar DSML $bar parameter name=\"arguments\" string=\"false\">" + outer + "</$bar DSML $bar parameter>",
            "</$bar DSML $bar invoke>",
            "</$bar DSML $bar calls>",
        ).joinToString("\n")

        val calls = parseToolCallXmlProtocol(text, mutableListOf())
        assertEquals(1, calls.size)
        assertTrue("code 必须剥出来: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("\"code\":\"x\""))
    }

    /**
     * 真实现场（09:20）：整条回复就是一个 JSON 对象，外面套着尖括号。
     * `<{"name": "run_code", "arguments": {...}}>` —— 既无 DSML 外壳也无中文四行协议。
     * 旧实现交给简化标签解析，JSON 的键名 name / arguments 被当成标签名，
     * 切出两个假调用，客户端收到一条没有 code 的调用。
     */
    @Test
    fun `裸 JSON 调用能被兜底识别成 run_code`() {
        val text = "<{\"name\": \"run_code\", \"arguments\": {\"code\": \"const a = 1;\", " +
            "\"description\": \"查找SQL脚本\"}}>"
        val calls = parseBareJsonToolCalls(text)
        assertEquals("必须识别出 1 个调用: $calls", 1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue("code 丢了: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("const a = 1;"))
    }

    /** 反过来：JSON 键名不能被简化标签解析当成工具名。 */
    @Test
    fun `JSON 键名不会被当成工具名`() {
        val text = "<{\"name\": \"run_code\", \"arguments\": {\"code\": \"x\"}}>"
        val simple = parseSimpleTagToolCalls(text)
        assertTrue("不该切出假调用: $simple", simple.none { it.name == "name" || it.name == "arguments" })
    }

    /** 正文里恰好出现的 JSON（没有 name/arguments）绝不能被当调用执行。 */
    @Test
    fun `普通 JSON 片段不被误认成调用`() {
        val text = "配置示例：{\"host\": \"localhost\", \"port\": 8080}"
        assertTrue(parseBareJsonToolCalls(text).isEmpty())
    }

    /** JSON 协议解析必须认「裸 JSON 调用」—— 这正是指南要求模型写的形态。 */
    @Test
    fun `JSON 协议解析认裸调用`() {
        val text = "{\"name\": \"run_code\", \"arguments\": {\"code\": \"x\", \"description\": \"y\"}}"
        val calls = parseToolCallJsonProtocol(text)
        assertEquals("指南要求写裸 JSON，解析器就必须认: $calls", 1, calls.size)
        assertEquals("run_code", calls[0].name)
    }

    /** JSON 协议解析也要剥嵌套 arguments 包。 */
    @Test
    fun `JSON 协议解析剥嵌套 arguments 包`() {
        val text = "{\"name\": \"run_code\", \"arguments\": {\"arguments\": {\"code\": \"x\"}}}"
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size)
        assertTrue("code 必须剥出来: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("\"code\":\"x\""))
    }

    /** 尾部多一个闭括号时仍要能切出调用（宽松配对）。 */
    @Test
    fun `JSON 协议解析容忍多余闭括号`() {
        val text = "{\"name\": \"run_code\", \"arguments\": {\"code\": \"x\"}}}"
        val calls = parseToolCallJsonProtocol(text)
        assertEquals("多一个 } 也要能解析: $calls", 1, calls.size)
        assertEquals("run_code", calls[0].name)
    }

    /**
     * 真实现场（12:24）：arguments 的值被写坏成 `true, "code": …, "description": …`
     * —— 开头多一个 `true, `，整体不是合法 JSON，旧实现直接放弃，参数原样下发。
     */
    @Test
    fun `arguments 值被写坏成非完整对象时仍能救回`() {
        val bag = "true, \"code\": \"const a = 1;\", \"description\": \"读文件\"}"
        val text = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar invoke name=\"run_code\">",
            "<$bar DSML $bar parameter name=\"arguments\">" + bag + "</$bar DSML $bar parameter>",
            "<$bar DSML $bar parameter name=\"description\">读文件</$bar DSML $bar parameter>",
            "</$bar DSML $bar invoke>",
            "</$bar DSML $bar calls>",
        ).joinToString("\n")

        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(text, notes)
        assertEquals("必须解析出 1 个调用，notes=$notes", 1, calls.size)
        val args = calls[0].argumentsJson
        assertTrue("code 必须救回来: $args", args.contains("\"code\":\"const a = 1;\""))
        assertTrue("不该残留 true: $args", !args.contains("true"))
    }

    /** 花括号整个丢了也要能救（模型常把外层 {} 忘掉）。 */
    @Test
    fun `arguments 值丢了外层花括号时仍能救回`() {
        val bag = "\"code\": \"x\", \"description\": \"y\""
        val text = listOf(
            "<$bar DSML $bar calls>",
            "<$bar DSML $bar invoke name=\"run_code\">",
            "<$bar DSML $bar parameter name=\"arguments\">" + bag + "</$bar DSML $bar parameter>",
            "</$bar DSML $bar invoke>",
            "</$bar DSML $bar calls>",
        ).joinToString("\n")

        val calls = parseToolCallXmlProtocol(text, mutableListOf())
        assertEquals(1, calls.size)
        assertTrue("code 必须救回来: ${calls[0].argumentsJson}", calls[0].argumentsJson.contains("\"code\":\"x\""))
    }

    @Test
    fun `补齐会留下带标记的说明`() {
        val broken = "<$bar DSML $bar parameter name=\"a\">v$bar DSML $bar parameter>"
        val (fixed, notes) = normalizeBrokenDsmlTags(broken)
        assertTrue("应发生补齐: $fixed", fixed.contains("</$bar DSML $bar parameter>"))
        assertEquals(1, notes.size)
        assertTrue("说明必须带标记: ${notes[0]}", notes[0].startsWith(DSML_AUTO_FIX_MARK))
    }

    /** 合法文本必须一字不动，否则会把正常请求改坏。 */
    @Test
    fun `合法 DSML 原样返回`() {
        val ok = "<$bar DSML $bar calls>\n<$bar DSML $bar invoke name=\"t\">\n" +
            "<$bar DSML $bar parameter name=\"a\">v</$bar DSML $bar parameter>\n" +
            "</$bar DSML $bar invoke>\n</$bar DSML $bar calls>"
        val (fixed, notes) = normalizeBrokenDsmlTags(ok)
        assertEquals("合法文本不该被改", ok, fixed)
        assertTrue("合法文本不该有说明: $notes", notes.isEmpty())
    }

    /** 缺开头 `<` 的开标签也要能补（尾巴带 name=，没有歧义）。 */
    @Test
    fun `补齐开标签缺的尖括号`() {
        val broken = "<$bar DSML $bar calls>\n$bar DSML $bar parameter name=\"a\">v</$bar DSML $bar parameter>\n</$bar DSML $bar calls>"
        val (fixed, _) = normalizeBrokenDsmlTags(broken)
        assertTrue("应补上 <: $fixed", fixed.contains("<$bar DSML $bar parameter name=\"a\">"))
    }

    /** 认不出的标签名一律不动：宁可报错，也不许把正文改成别的东西。 */
    @Test
    fun `标签名不认识时不改动`() {
        val weird = "<$bar DSML $bar foo name=\"a\">v</$bar DSML $bar foo>"
        val (fixed, notes) = normalizeBrokenDsmlTags(weird)
        assertEquals(weird, fixed)
        assertTrue(notes.isEmpty())
    }

    /** 围栏代码块里是在举例写代码，不是协议，绝对不能补。 */
    @Test
    fun `围栏代码块内不处理`() {
        val text = "```\n$bar DSML $bar parameter name=\"a\">v$bar DSML $bar parameter>\n```"
        val (fixed, notes) = normalizeBrokenDsmlTags(text)
        assertEquals(text, fixed)
        assertTrue(notes.isEmpty())
    }

    /** 幂等：补过一次后再跑一遍不应继续改。 */
    @Test
    fun `幂等`() {
        val broken = "<$bar DSML $bar parameter name=\"a\">v$bar DSML $bar parameter>"
        val once = normalizeBrokenDsmlTags(broken).first
        val twice = normalizeBrokenDsmlTags(once).first
        assertEquals(once, twice)
    }
}
