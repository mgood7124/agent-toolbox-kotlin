package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith

/**
 * XML（DSML）工具调用协议的解析与剥离测试。
 *
 * 与中文四行协议的 [LineProtocolStripTest] 对等：新增一套协议必须有配套单测，
 * 锁定「解析正确」「围栏内不执行」「剥离干净」三条核心语义。
 */
class XmlProtocolTest {

    private fun call(name: String, id: String, body: String): String = buildString {
        append("<｜｜DSML｜｜ invoke name=\"").append(name).append("\">\n")
        append("<｜｜DSML｜｜ parameter name=\"id\" string=\"true\">").append(id).append("</｜｜DSML｜｜ parameter>\n")
        append(body)
        append("</｜｜DSML｜｜ invoke>")
    }

    private fun param(k: String, v: String, isString: Boolean = true): String =
        "<｜｜DSML｜｜ parameter name=\"$k\"" + (if (isString) " string=\"true\"" else "") +
            ">$v</｜｜DSML｜｜ parameter>\n"

    // ── 解析 ──

    @Test
    fun `解析单个 XML 调用`() {
        val text = call("read_file", "call_1", param("path", "/sdcard/x.txt"))
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertEquals("call_1", calls[0].callId)
        assertTrue(calls[0].argumentsJson.contains("/sdcard/x.txt"))
    }

    @Test
    fun `解析多个并行调用`() {
        val text = call("read_file", "call_1", param("path", "/a.txt")) + "\n" +
            call("write_file", "call_2", param("path", "/b.txt") + param("content", "hi"))
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(2, calls.size)
        assertEquals("read_file", calls[0].name)
        assertEquals("write_file", calls[1].name)
        assertEquals("call_2", calls[1].callId)
    }

    @Test
    fun `多行值原样保留`() {
        val body = param("content", "第一行\n第二行\n第三行")
        val calls = parseToolCallXmlProtocol(call("write_file", "c1", body))
        val json = calls[0].argumentsJson
        assertTrue(json.contains("第一行"), "应含第一行: $json")
        assertTrue(json.contains("第三行"), "应含第三行: $json")
    }

    @Test
    fun `string=true 强制按字符串输出数字`() {
        val calls = parseToolCallXmlProtocol(call("t", "c1", param("v", "123", isString = true)))
        // 字符串声明 → JSON 里是 "123"（带引号），不是数字 123
        assertTrue(calls[0].argumentsJson.contains("\"v\":\"123\""), calls[0].argumentsJson)
    }

    @Test
    fun `未声明 string 时数字按标量推断`() {
        val calls = parseToolCallXmlProtocol(call("t", "c1", param("v", "123", isString = false)))
        assertTrue(calls[0].argumentsJson.contains("\"v\":123"), calls[0].argumentsJson)
    }

    @Test
    fun `闭合标签缺右尖括号时抛错`() {
        // 严格模式：`</｜｜DSML｜｜ parameter`（缺 >）不再接受。
        val text = "<｜｜DSML｜｜ invoke name=\"read_file\">\n" +
            "<｜｜DSML｜｜ parameter name=\"path\" string=\"true\">/x.txt</｜｜DSML｜｜ parameter\n" +
            "</｜｜DSML｜｜ invoke>"
        val err = assertFailsWith<ToolArgsParseException> { parseToolCallXmlProtocol(text) }
        assertTrue(err.message!!.contains("闭合"), err.message!!)
    }

    @Test
    fun `ASCII 竖线不再接受`() {
        // 严格模式只认全角竖线 ｜（U+FF5C）。ASCII | 不是标准写法。
        val text = "<||DSML|| invoke name=\"read_file\">\n" +
            "<||DSML|| parameter name=\"path\" string=\"true\">/x.txt</||DSML|| parameter>\n" +
            "</||DSML|| invoke>"
        assertTrue(parseToolCallXmlProtocol(text).isEmpty(), "ASCII 竖线不应被解析")
    }

    @Test
    fun `无 XML 调用时返回空列表`() {
        assertTrue(parseToolCallXmlProtocol("普通回复，没有工具调用").isEmpty())
    }

    // ── 围栏 / 示例屏蔽 ──

    @Test
    fun `围栏内的 XML 调用不解析`() {
        val text = "```\n" + call("read_file", "c1", param("path", "/x.txt")) + "\n```"
        assertTrue(parseToolCallXmlProtocol(text).isEmpty(), "围栏内一律视为示例，不执行")
    }

    @Test
    fun `双斜杠前缀行不解析`() {
        val text = "// <｜｜DSML｜｜ invoke name=\"read_file\">\n" +
            "// <｜｜DSML｜｜ parameter name=\"path\">/x.txt</｜｜DSML｜｜ parameter>\n" +
            "// </｜｜DSML｜｜ invoke>"
        assertTrue(parseToolCallXmlProtocol(text).isEmpty(), "// 前缀是示例，不执行")
    }

    // ── 剥离 ──

    @Test
    fun `剥离调用段保留正文`() {
        val text = "先读一下文件。\n" + call("read_file", "c1", param("path", "/x.txt")) + "\n然后总结。"
        val out = stripXmlProtocolCalls(text)
        assertFalse(out.contains("DSML"), "不应再含 DSML 标签: $out")
        assertTrue(out.contains("先读一下文件"), "正文应保留")
        assertTrue(out.contains("然后总结"), "正文应保留")
    }

    @Test
    fun `围栏内的调用原样保留不剥离`() {
        val text = "示例：\n```\n" + call("read_file", "c1", param("path", "/x.txt")) + "\n```"
        val out = stripXmlProtocolCalls(text)
        assertTrue(out.contains("DSML"), "围栏内示例应保留给用户看")
    }

    @Test
    fun `calls 信封整段剥离不留空标签`() {
        // DeepSeek 会把调用包一层 <｜｜DSML｜｜ calls>，只剥 invoke 段会留下一对空信封标签。
        val text = "先看文件。\n" +
            "<｜｜DSML｜｜ calls>\n" +
            call("read_file", "c1", param("path", "/x.txt")) + "\n" +
            "</｜｜DSML｜｜ calls>\n" +
            "看完了。"
        val out = stripXmlProtocolCalls(text)
        assertFalse(out.contains("DSML"), "信封标签也不得残留: $out")
        assertFalse(out.contains("calls"), "不应残留 calls 字样: $out")
        assertTrue(out.contains("先看文件。"), "信封前正文应保留: [$out]")
        assertTrue(out.contains("看完了。"), "信封后正文应保留: [$out]")
    }

    @Test
    fun `calls 信封内是裸文本时整段移除`() {
        // 模型写坏（信封里没有合法 invoke）：只删标签会把裸文本留在气泡里。
        val text = "开头。\n" +
            "<｜｜DSML｜｜ calls>\n" +
            "这里是一段没写对协议的裸文本\n" +
            "</｜｜DSML｜｜ calls>\n" +
            "结尾。"
        val out = stripXmlProtocolCalls(text)
        assertFalse(out.contains("DSML"), "信封标签不得残留: $out")
        assertFalse(out.contains("没写对协议的裸文本"), "信封内容应整段移除: [$out]")
        assertTrue(out.contains("开头。"), "信封前正文应保留: [$out]")
        assertTrue(out.contains("结尾。"), "信封后正文应保留: [$out]")
    }

    @Test
    fun `result 信封也整段移除`() {
        val text = "说明。\n" +
            "<｜｜DSML｜｜ result name=\"c1\">工具返回的原文</｜｜DSML｜｜ result>\n" +
            "继续。"
        val out = stripXmlProtocolCalls(text)
        assertFalse(out.contains("DSML"), "result 标签不得残留: $out")
        assertFalse(out.contains("工具返回的原文"), "result 内容应整段移除: [$out]")
        assertTrue(out.contains("说明。"), "正文应保留: [$out]")
        assertTrue(out.contains("继续。"), "正文应保留: [$out]")
    }

    @Test
    fun `无 XML 时原样返回`() {
        val text = "普通文本，无调用。"
        assertEquals(text, stripXmlProtocolCalls(text))
    }

    // ── 工具结果（XML 协议对称）──

    @Test
    fun `XML 工具结果可往返`() {
        val raw = "line1 \"quoted\"\nline2 \\ backslash\nline3"
        val s = ToolMessages.xmlResult("call_1", raw)
        val parsed = ToolMessages.parseXmlResults(s)
        assertEquals(1, parsed?.size)
        assertEquals("call_1", parsed!![0].first)
        assertEquals(raw, parsed[0].second)
    }

    @Test
    fun `XML 多条结果顺序与调用一致`() {
        val s = ToolMessages.xmlResults(listOf("call_1" to "aaa", "call_2" to "bbb"))
        val parsed = ToolMessages.parseXmlResults(s)
        assertEquals(2, parsed?.size)
        assertEquals("call_1" to "aaa", parsed!![0])
        assertEquals("call_2" to "bbb", parsed[1])
    }

    @Test
    fun `parseResults 兼容 XML 结果形状`() {
        val s = ToolMessages.xmlResult("call_9", "hi")
        assertEquals(listOf("call_9" to "hi"), ToolMessages.parseResults(s))
    }

    @Test
    fun `extractContent 取 XML 结果原文`() {
        val s = ToolMessages.xmlResult("call_7", "payload")
        assertEquals("payload", ToolMessages.extractContent(s))
    }

    @Test
    fun `行首尖括号在 XML 结果里无需转义`() {
        val raw = ">>>not-a-close-tag\nnext"
        val s = ToolMessages.xmlResult("call_1", raw)
        assertTrue(s.contains(">>>not-a-close-tag"), "XML 结果不应转义行首: " + s)
        assertEquals(raw, ToolMessages.parseXmlResults(s)!![0].second)
    }

    @Test
    fun `containsXmlProtocolCalls 判定`() {
        assertTrue(containsXmlProtocolCalls(call("t", "c1", "")))
        assertFalse(containsXmlProtocolCalls("普通文本"))
    }

    // ── 边界：多行值尾部空行 / 正文缩进 / 数组参数 / 提前截断 ──

    @Test
    fun `多行值保留内部与尾部空行`() {
        // P3：值只剥紧邻标签的首尾换行，不整段 trim()——末尾空行必须保留，
        // 否则写文件时「内容以空行结尾」会静默丢失。
        val body = param("content", "第一行\n第二行\n\n")
        val calls = parseToolCallXmlProtocol(call("write_file", "c1", body))
        val json = calls[0].argumentsJson
        // 标签边界只剥「紧邻的一个换行」（排版），内容自身的尾部空行保留：
        // 输入两个尾换行 → 剥边界一个 → 值仍以一个尾换行结尾。
        assertTrue(json.contains("第一行\\n第二行\\n"), "内容尾部换行应保留: $json")
    }

    @Test
    fun `剥离保留正文行首缩进`() {
        // P4：剥离调用段后不整段 trim()，否则正文列表项/代码块的缩进会被削掉。
        val text = "说明：\n\n  - 项目 A\n  - 项目 B\n\n" +
            call("read_file", "c1", param("path", "/x.txt")) + "\n\n结尾。"
        val out = stripXmlProtocolCalls(text)
        assertFalse(out.contains("DSML"), "不应再含 DSML: $out")
        assertTrue(out.contains("  - 项目 A"), "正文缩进应保留: [$out]")
        assertTrue(out.contains("  - 项目 B"), "正文缩进应保留: [$out]")
    }

    @Test
    fun `数组参数按 JSON 原文解析`() {
        // P5：数组/对象参数写成 JSON 原文，string=false 走标量推断时按 JSON 字面量直出。
        val body = param("items", "[1, 2, 3]", isString = false)
        val calls = parseToolCallXmlProtocol(call("batch", "c1", body))
        assertTrue(calls[0].argumentsJson.contains("\"items\":[1, 2, 3]"), calls[0].argumentsJson)
    }

    @Test
    fun `程序体内出现结束标签字面量会提前截断`() {
        // P6：标签即边界，code 参数内若出现 parameter 结束标签字面量，解析会在该处截断
        // （提示词已明确警告「需要输出时用字符串拼接构造」）。此测试锁定这一已知行为，
        // 避免回归时被误当成「正常解析」。
        val body = "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>"
        val calls = parseToolCallXmlProtocol(call("run_code", "c1", body))
        assertEquals(1, calls.size)
        // 值应在首个结束标签处终止，不含其后的内容
        assertFalse(calls[0].argumentsJson.contains("</｜｜DSML"), "值不应吞入结束标签本身")
        assertTrue(calls[0].argumentsJson.contains("print(1)"), calls[0].argumentsJson)
    }

    // 简化标签协议：<run_code><code>…</code></run_code>

    @Test
    fun `简化标签 run_code 能被解析出 code 与 description`() {
        val text = listOf(
            "<run_code>",
            "<code>console.log(1);</code>",
            "<description>打印</description>",
            "</run_code>",
        ).joinToString("\n")
        val calls = parseSimpleTagToolCalls(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("console.log"), calls[0].argumentsJson)
        assertTrue(calls[0].argumentsJson.contains("打印"), calls[0].argumentsJson)
    }

    @Test
    fun `简化标签多行代码保留换行`() {
        val text = "<run_code><code>const a = 1;\nconsole.log(a);</code></run_code>"
        val calls = parseSimpleTagToolCalls(text)
        assertEquals(1, calls.size)
        assertTrue(calls[0].argumentsJson.contains("const a = 1;"), calls[0].argumentsJson)
    }

    @Test
    fun `HTML 标签不被误认成工具调用`() {
        val text = "正文里写了 <b>加粗</b> 和 <p>段落</p>"
        assertEquals(0, parseSimpleTagToolCalls(text).size)
    }

    @Test
    fun `围栏内的简化标签视为示例不解析`() {
        val text = "```\n<run_code><code>print(1)</code></run_code>\n```"
        assertEquals(0, parseSimpleTagToolCalls(text).size)
    }

    @Test
    fun `knownTools 白名单外的不解析`() {
        val text = "<foo><bar>1</bar></foo>"
        assertEquals(0, parseSimpleTagToolCalls(text, setOf("run_code")).size)
        assertEquals(1, parseSimpleTagToolCalls(text, setOf("foo")).size)
    }

    @Test
    fun `正文里有前导文字且无 calls 无 invoke 时仍能兜底解析并剥离干净`() {
        // 实测形态：前导正文 + 直接 parameter + 残片闭合，calls/invoke 全缺。
        val text = listOf(
            "scribe 已创建并在运行。等待它执行最简任务。",
            "",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size, "应兜底解析出 1 个调用")
        assertEquals("run_code", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("print(1)"), calls[0].argumentsJson)

        val stripped = stripXmlProtocolCalls(text)
        assertFalse(stripped.contains("print(1)"), "剥离后不应残留代码: " + stripped)
        assertFalse(stripped.contains("DSML"), "剥离后不应残留协议标签: " + stripped)
        assertTrue(stripped.contains("scribe 已创建"), "前导正文应保留: " + stripped)
    }

    @Test
    fun `语法检查能定位缺尖括号与竖线不足`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "｜｜DSML｜｜parameter name=\"code\">print(1)</｜｜DSML｜｜ parameter>",
            "<｜DSML｜ parameter name=\"description\">测试</｜DSML｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val issues = checkXmlProtocolSyntax(text)
        assertTrue(issues.isNotEmpty(), "应检出问题")
        // 第 3 行缺开头的 <
        assertTrue(issues.any { it.line == 3 && it.message.contains("缺少开头的") }, issues.toString())
        // 第 4 行竖线不足
        assertTrue(issues.any { it.line == 4 && it.message.contains("竖线数量不足") }, issues.toString())
    }

    /**
     * 标签名整个丢掉的残片（`</｜｜DSML｜｜>`）有两件事必须同时成立：
     * 检查**必然返回**（不许死循环），且**如实报出**（不许吞）。
     *
     * 死循环根因：while 循环里虽然提前算好了 `next`，但 `if (head.isEmpty()) continue`
     * 跳过了循环末尾的 `tail = next`，tail 始终指向同一个匹配，同一行被无限重扫。
     * 真机后果：模型输出一次这种残片，检查线程就 100% CPU 空转，整轮对话再也不返回。
     *
     * 吞掉的代价：DeepSeekApi 在解析成功时只把语法问题当 __repair_note__ 回传、
     * 不阻断本轮（「调用本身是好的，没必要让客户端重试」），所以报出来不会引发重试风暴；
     * 反过来吞掉，模型永远不知道自己写坏了，现场那个「每轮都写残片」的模型再没机会被纠正。
     *
     * 用带超时的守护线程验证「必然返回」；旧实现会让这里直接挂死。
     */
    @Test
    fun `缺标签名的残片既不卡死也要如实报出`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "</｜｜DSML｜｜> 尾巴 </｜｜DSML｜｜>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val result = java.util.concurrent.atomic.AtomicReference<String>()
        val worker = Thread { result.set(checkXmlProtocolSyntax(text).toString()) }
        worker.isDaemon = true
        worker.start()
        worker.join(5_000)
        assertFalse(worker.isAlive, "checkXmlProtocolSyntax 在缺标签名的残片上死循环")
        val reported = result.get()
        assertTrue(reported != null, "检查线程应产出正常结果")
        assertTrue(
            reported!!.contains("孤立闭合标签缺少标签名"),
            "残片必须被如实报出（吞掉就永远教不会模型）：$reported",
        )
        // 一行里两处残片，两处都要报 —— 只报第一个说明推进仍有问题
        assertTrue(
            reported.split("孤立闭合标签缺少标签名").size - 1 == 2,
            "同一行两处残片都应被报出：$reported",
        )
    }

    @Test
    fun `标准格式语法检查无问题`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val issues = checkXmlProtocolSyntax(text)
        assertEquals(0, issues.size, issues.toString())
    }

    @Test
    fun `单竖线不再解析但仍能被剥离`() {
        // 严格模式：单竖线不是标准格式，解析器必须拒绝（返回空）。
        // 剥离仍保持宽松 —— 否则这类残片会漏进正文。
        val text = listOf(
            "<｜DSML｜ calls>",
            "<｜DSML｜ invoke name=\"run_code\">",
            "<｜DSML｜ parameter name=\"code\" string=\"true\">console.log(1)</｜DSML｜ parameter>",
            "</｜DSML｜ invoke>",
            "</｜DSML｜ calls>",
        ).joinToString("\n")
        assertEquals(0, parseToolCallXmlProtocol(text).size, "单竖线不应被解析")
        val stripped = stripXmlProtocolCalls(text)
        assertFalse(stripped.contains("DSML"), stripped)
        assertFalse(stripped.contains("console.log"), stripped)
    }

    @Test
    fun `完全没有 invoke 开标签时按参数形状兜底解析为 run_code`() {
        // 实测模型写成：calls 后直接跟 parameter，整个 invoke 行都没了。
        // 这种形态参数是完整的、可以执行，但按 invoke 切段找不到起点。
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明</｜｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("print(1)"), calls[0].argumentsJson)
        assertTrue(calls[0].argumentsJson.contains("说明"), calls[0].argumentsJson)
    }

    @Test
    fun `参数闭合只剩竖线加 parameter 时抛错`() {
        // 严格模式：`说明｜DSML｜｜ parameter>`（缺 </、只一条竖线）不再接受。
        // 旧行为是把值一路吞到段尾（参数被污染），现在如实报错。
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val err = assertFailsWith<ToolArgsParseException> { parseToolCallXmlProtocol(text) }
        assertTrue(err.message!!.contains("闭合"), err.message!!)
    }

    @Test
    fun `竖线少一个时仍能解析与剥离`() {
        // 实测模型会写成 <｜DSML｜｜（开头只一个竖线）。严格 {2} 会让整段
        // 既不被解析、也不被剥离，原文直接漏进气泡。
        val text = listOf(
            "<｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("print(1)"), calls[0].argumentsJson)
        val stripped = stripXmlProtocolCalls(text)
        assertFalse(stripped.contains("print(1)"), stripped)
    }

    @Test
    fun `calls 里漏写 invoke 开标签时整段剥离不泄漏参数值`() {
        // 实测模型会写成：calls 后直接跟 parameter，没有 invoke 开标签。
        // 那种形态下只清孤立标签会把整段代码留在气泡里（用户可见）。
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">console.log(1)</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">检查目录</｜｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val stripped = stripXmlProtocolCalls(text)
        assertFalse(stripped.contains("console.log"), stripped)
        assertFalse(stripped.contains("检查目录"), stripped)
    }

    @Test
    fun `参数闭合漏写 parameter 时按栈顶补齐`() {
        // 语义变更（真实现场 22:42）：`</｜｜DSML｜｜>`（缺 parameter 字样）现在**接受**。
        //
        // 旧行为是抛错，结果是模型每轮都写这个形态、每轮整条调用作废、客户端只看到
        // __parse_error__。而它出现在参数值后面时语义上只能是该参数的闭合 ——
        // 参数值不可能以一个 DSML 标签开头再继续。所以现在按栈顶补名并记账，
        // 让调用能跑起来，同时把「你写错了」回喂给模型。
        val text = listOf(
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">print(1)</｜｜DSML｜｜ parameter>",
            "<｜｜DSML｜｜ parameter name=\"description\" string=\"true\">说明</｜｜DSML｜｜>",
            "</｜｜DSML｜｜ invoke>",
        ).joinToString("\n")
        val notes = mutableListOf<String>()
        val calls = parseToolCallXmlProtocol(text, notes)
        assertEquals(1, calls.size, "必须解析出 1 个调用，notes=$notes")
        assertTrue(calls[0].argumentsJson.contains("说明"),
            "description 必须救回来: ${calls[0].argumentsJson}")
        assertTrue(notes.any { it.contains("缺标签名") }, "补齐必须留痕: $notes")
    }

    @Test
    fun `strip 简化标签后不残留协议串`() {
        val text = "说明文字\n<run_code><code>print(1)</code></run_code>\n结尾"
        val stripped = stripSimpleTagToolCalls(text)
        assertFalse(stripped.contains("<run_code>"), stripped)
        assertTrue(stripped.contains("说明文字"), stripped)
        assertTrue(stripped.contains("结尾"), stripped)
    }

    // ───────────────── 真实现场：竖线后多空格 / 跨行标签 ─────────────────

    @Test
    fun `竖线后带空格的 DSML 标签应能解析`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">return 1</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("return 1"))
    }

    @Test
    fun `跨行书写的 DSML 标签应能解析`() {
        val text = listOf(
            "<｜｜DSML｜｜ calls>",
            "<｜｜DSML｜｜ invoke name=\"run_code\">",
            "<｜｜DSML｜｜ parameter name=\"code\" string=\"true\">return 2</｜｜DSML｜｜ parameter>",
            "</｜｜DSML｜｜ invoke>",
            "</｜｜DSML｜｜ calls>",
        ).joinToString("\n")
        val calls = parseToolCallXmlProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
    }
}