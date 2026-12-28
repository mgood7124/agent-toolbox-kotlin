package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * JSON 工具调用协议（第三套）的解析、剥离与结果回传测试。
 *
 * 与 [LineProtocolStripTest] / [XmlProtocolTest] 对等：新增一套协议必须有配套单测。
 * 这里额外锁死两件 JSON 特有的语义：
 *  1) **判据从严**——本协议没有调用专用前缀，普通 JSON 绝不能被当成调用执行；
 *  2) **示例不执行**——围栏内与行首 // 的调用是给用户看的，不解析也不剥离。
 */
class JsonProtocolTest {

    // ── 解析 ──

    @Test
    fun `解析单个 JSON 调用`() {
        val text = """{"name":"read_file","arguments":{"path":"/sdcard/x.txt"}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertEquals("call_1", calls[0].callId, "未写 id 时应自动生成")
        assertTrue(calls[0].argumentsJson.contains("/sdcard/x.txt"))
    }

    @Test
    fun `解析并行数组且顺序保持`() {
        val text = """[{"name":"run_shell","arguments":{"cmd":"ls -la"}},{"name":"get_time","arguments":{}}]"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(2, calls.size)
        assertEquals("run_shell", calls[0].name)
        assertEquals("get_time", calls[1].name)
        assertEquals("call_1", calls[0].callId)
        assertEquals("call_2", calls[1].callId)
        assertEquals("{}", calls[1].argumentsJson, "无参数工具应为空对象")
    }

    @Test
    fun `显式 id 优先于自动生成`() {
        val text = """{"id":"my_1","name":"t","arguments":{"a":1}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals("my_1", calls[0].callId)
        assertFalse(calls[0].argumentsJson.contains("my_1"), "id 是信封字段，不能混进 arguments")
    }

    @Test
    fun `arguments 写成 JSON 字符串也能解析`() {
        // 模型照抄 OpenAI function calling 的习惯：arguments 是「JSON 文本」而非对象
        val text = """{"name":"read_file","arguments":"{\"path\":\"/a.txt\"}"}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("/a.txt"))
    }

    @Test
    fun `JSON 类型原样透传不按标量推断`() {
        val text = """{"name":"t","arguments":{"n":10,"b":true,"arr":[1,2]}}"""
        val json = parseToolCallJsonProtocol(text)[0].argumentsJson
        assertTrue(json.contains("\"n\":10"), json)
        assertTrue(json.contains("\"b\":true"), json)
        assertTrue(json.contains("\"arr\":[1,2]"), json)
    }

    // ── 方言容错：模型写出的等价变体 ──
    // 这些形状语义与标准形态完全一致，认不出就会把调用当正文丢掉，
    // 客户端看到 finish_reason=stop 却永远等不到 tool_calls。

    @Test
    fun `parameters 别名等价于 arguments`() {
        // JSON Schema 的习惯叫法：模型常把参数容器写成 parameters
        val text = """{"name":"read_file","parameters":{"path":"/a.txt"}}"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("/a.txt"), calls[0].argumentsJson)
    }

    @Test
    fun `args input params 别名也认`() {
        for (key in listOf("args", "input", "params")) {
            val text = "{\"name\":\"t\",\"" + key + "\":{\"a\":1}}"
            val calls = parseToolCallJsonProtocol(text)
            assertEquals(1, calls.size, "别名 $key 应被识别")
            assertTrue(calls[0].argumentsJson.contains("\"a\":1"), calls[0].argumentsJson)
        }
    }

    @Test
    fun `tool 与 tool_name 作为工具名别名`() {
        val t1 = """{"tool":"read_file","arguments":{"path":"/b.txt"}}"""
        val t2 = """{"tool_name":"read_file","arguments":{"path":"/b.txt"}}"""
        assertEquals("read_file", parseToolCallJsonProtocol(t1)[0].name)
        assertEquals("read_file", parseToolCallJsonProtocol(t2)[0].name)
    }

    @Test
    fun `无参工具省略 arguments 视为空对象`() {
        // 无参工具模型常只写 name；判否会让这条调用凭空消失
        val calls = parseToolCallJsonProtocol("""{"name":"get_time"}""")
        assertEquals(1, calls.size)
        assertEquals("get_time", calls[0].name)
        assertEquals("{}", calls[0].argumentsJson)
    }

    @Test
    fun `arguments 为空串或 null 视为空对象`() {
        assertEquals("{}", parseToolCallJsonProtocol("""{"name":"t","arguments":""}""")[0].argumentsJson)
        assertEquals("{}", parseToolCallJsonProtocol("""{"name":"t","arguments":null}""")[0].argumentsJson)
    }

    // ── 判否：普通 JSON 不被当成调用 ──

    @Test
    fun `普通 JSON 对象与数组都不算调用`() {
        assertTrue(parseToolCallJsonProtocol("""{"foo":"bar","n":1}""").isEmpty())
        assertTrue(parseToolCallJsonProtocol("""[{"a":1},{"b":2}]""").isEmpty())
    }

    @Test
    fun `数组内混入非法元素则整体判否`() {
        val text = """[{"name":"t","arguments":{}},{"a":1}]"""
        assertTrue(parseToolCallJsonProtocol(text).isEmpty(), "混入非法元素不能部分执行")
    }

    @Test
    fun `name 或 arguments 形状不符不算调用`() {
        // 注：省略 arguments 现在**算**调用（无参工具，按空对象），见上方「无参工具省略 arguments」用例。
        assertTrue(parseToolCallJsonProtocol("""{"name":"t","arguments":123}""").isEmpty(), "arguments 非对象")
        assertTrue(parseToolCallJsonProtocol("""{"name":"","arguments":{}}""").isEmpty(), "name 为空")
        assertTrue(parseToolCallJsonProtocol("""{"name":7,"arguments":{}}""").isEmpty(), "name 非字符串")
    }

    @Test
    fun `工具结果信封不算调用`() {
        // tool_results 是我们自己回传结果的形状，不能被解析成新调用（否则自激循环）
        val text = """{"tool_results":[{"id":"call_1","result":{"ok":true}}]}"""
        assertTrue(parseToolCallJsonProtocol(text).isEmpty())
    }

    @Test
    fun `正文夹着普通 JSON 时仍能取到后面的真调用`() {
        val text = "配置是 {\"debug\":true}，我读一下文件\n" +
            "{\"name\":\"read_file\",\"arguments\":{\"path\":\"/a\"}}\n"
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
    }

    // ── 示例不执行 ──

    @Test
    fun `围栏内的调用视为示例不执行`() {
        val text = "说明如下：\n```json\n{\"name\":\"t\",\"arguments\":{}}\n```\n"
        assertTrue(parseToolCallJsonProtocol(text).isEmpty())
    }

    @Test
    fun `行首双斜杠的调用视为示例不执行`() {
        val text = "// {\"name\":\"t\",\"arguments\":{}}"
        assertTrue(parseToolCallJsonProtocol(text).isEmpty())
    }

    // ── 剥离 ──

    @Test
    fun `剥离调用段并保留正文`() {
        val text = "我来读文件\n{\"name\":\"read_file\",\"arguments\":{\"path\":\"/a\"}}\n好了"
        val out = stripJsonProtocolCalls(text)
        assertFalse(out.contains("read_file"), "调用段必须剥离: $out")
        assertTrue(out.contains("我来读文件"))
        assertTrue(out.contains("好了"))
    }

    @Test
    fun `剥离保留围栏内的示例`() {
        val text = "```json\n{\"name\":\"read_file\",\"arguments\":{}}\n```"
        assertEquals(text, stripJsonProtocolCalls(text), "围栏内是示例，含缩进原样保留")
    }

    @Test
    fun `剥离保留行首双斜杠的示例`() {
        val text = "// {\"name\":\"t\",\"arguments\":{}}"
        assertEquals(text, stripJsonProtocolCalls(text), "// 行是示例，原样保留")
    }

    @Test
    fun `普通 JSON 不被剥离`() {
        val text = "配置：{\"debug\":true,\"level\":3}"
        assertEquals(text, stripJsonProtocolCalls(text))
    }

    @Test
    fun `containsJsonProtocolCalls 判定`() {
        assertTrue(containsJsonProtocolCalls("{\"name\":\"t\",\"arguments\":{}}"))
        assertFalse(containsJsonProtocolCalls("普通文本"))
        assertFalse(containsJsonProtocolCalls("{\"debug\":true}"))
    }

    // ── 结果回传 ──

    @Test
    fun `jsonResult 与 parseJsonResults 可逆（JSON 值内嵌）`() {
        val s = ToolMessages.jsonResult("call_1", "{\"ok\":true}")
        assertTrue(s.contains("tool_results"), s)
        assertEquals(listOf("call_1" to "{\"ok\":true}"), ToolMessages.parseJsonResults(s))
    }

    @Test
    fun `jsonResult 非 JSON 原文退化为字符串`() {
        val s = ToolMessages.jsonResult("call_2", "纯文本结果")
        assertEquals(listOf("call_2" to "纯文本结果"), ToolMessages.parseJsonResults(s))
    }

    @Test
    fun `jsonResults 带工具名且顺序与调用一致`() {
        val s = ToolMessages.jsonResults(
            listOf("call_1" to "a", "call_2" to "b"),
            mapOf("call_1" to "read_file", "call_2" to "write_file"),
        )
        assertTrue(s.contains("\"name\":\"read_file\""), s)
        val parsed = ToolMessages.parseJsonResults(s)
        assertEquals(listOf("call_1" to "a", "call_2" to "b"), parsed)
    }

    @Test
    fun `parseResults 与 extractContent 认 JSON 结果信封`() {
        val s = ToolMessages.jsonResult("call_7", "{\"value\":42}")
        assertEquals(listOf("call_7" to "{\"value\":42}"), ToolMessages.parseResults(s))
        assertEquals("{\"value\":42}", ToolMessages.extractContent(s))
    }

    @Test
    fun `parseJsonResults 对残缺信封整体判否`() {
        assertTrue(ToolMessages.parseJsonResults("{\"tool_results\":[]}").let { it == null || it.isEmpty() })
        assertEquals(null, ToolMessages.parseJsonResults("""{"tool_results":[{"result":1}]}"""), "缺 id/name 判否")
        assertEquals(null, ToolMessages.parseJsonResults("""{"a":1}"""))
    }

    // ── 审核发现的回归点 ──

    @Test
    fun `CRLF 文本里剥离不切错位置`() {
        // 掩码用的是「等长替换」+ 下标回原文裁剪；若掩码过程把 \r 吃掉，下标整体左移，
        // 剥离就会切错位置（吃正文或留残渣）。这里锁住 CRLF 下的下标对齐。
        val json = "{\"name\":\"t\",\"arguments\":{}}"
        val crlf = stripJsonProtocolCalls("第一行\r\n$json\r\n第三行")
        val lf = stripJsonProtocolCalls("第一行\n$json\n第三行")
        // 不变量：CRLF 与 LF 的剥离结果必须一致（本仓库的剥离链路本就把换行归一为 LF）。
        // 掩码一旦把 \r 吃掉，下标左移，CRLF 会切错位置而与 LF 结果不同。
        assertEquals(lf, crlf, "CRLF 下标错位")
        assertEquals("第一行\n\n第三行", crlf)
    }

    @Test
    fun `自动生成的 id 不与显式 id 撞车`() {
        // 显式 call_2 + 一个没写 id 的调用：naive 的 out.size+1 会再生成 call_2，
        // 下游「同 id 去重」会把后一个调用静默丢掉（用户看到工具没执行）。
        val text = """[{"id":"call_2","name":"a","arguments":{}},{"name":"b","arguments":{}}]"""
        val calls = parseToolCallJsonProtocol(text)
        assertEquals(2, calls.size)
        assertTrue(calls[0].callId != calls[1].callId, "调用 id 必须两两不同：" + calls.map { it.callId })
    }

    // ── 严格模式：不再修正非法 JSON ──

    @Test
    fun `尾逗号不再被接受`() {
        val text = """{"name":"a","arguments":{},}""".trim()
        assertTrue(parseToolCallJsonProtocol(text).isEmpty(), "尾逗号应判否")
    }

    @Test
    fun `单引号不再被接受`() {
        val text = "{'name':'a','arguments':{}}"
        assertTrue(parseToolCallJsonProtocol(text).isEmpty(), "单引号应判否")
    }

    @Test
    fun `语法检查能定位尾逗号`() {
        val text = """{"name":"a","arguments":{},}""".trim()
        val issues = checkJsonProtocolSyntax(text)
        assertTrue(issues.isNotEmpty(), "应检出问题")
        assertTrue(issues.any { it.contains("逗号") }, issues.toString())
    }

    @Test
    fun `合法 JSON 语法检查无问题`() {
        val text = """{"name":"run_code","arguments":{"code":"return 1;"}}""".trim()
        assertEquals(0, checkJsonProtocolSyntax(text).size)
        assertEquals(1, parseToolCallJsonProtocol(text).size)
    }
}