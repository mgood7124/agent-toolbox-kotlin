package com.mcp.toolbox

import com.mcp.serialization.McpJson
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertContains
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * 工具参数解析健壮性（对应工具调用转义错误治理方案 1/2/3/4）。
 */
class ToolArgsTest {

    // 2) 剥离 ```json 围栏后仍可解析
    @Test
    fun stripsJsonFence() {
        val raw = "```json\n{\"a\": 1, \"b\": \"x\"}\n```"
        val obj = parseToolArguments(raw)
        assertEquals(1, obj["a"]?.jsonPrimitive?.int)
        assertEquals("x", obj["b"]?.jsonPrimitive?.content)
    }

    // 2) 剥离 ~~~ 围栏（模型偶发用波浪线围栏）
    @Test
    fun stripsTildeFence() {
        val raw = "~~~json\n{\"ok\": true}\n~~~"
        val obj = parseToolArguments(raw)
        assertEquals(true, obj["ok"]?.jsonPrimitive?.boolean)
    }

    // 2) 尾随逗号修复（kotlinx lenient 不支持尾逗号，需先修）
    @Test
    fun repairsTrailingComma() {
        val obj = parseToolArguments("{\"a\": 1,}")
        assertEquals(1, obj["a"]?.jsonPrimitive?.int)
        val nested = parseToolArguments("{\"arr\": [1, 2,],}")
        val arr = nested["arr"]?.jsonArray
        assertEquals(2, arr?.size)
    }

    // 1) 尾逗号修复不能误伤字符串内容（正则版会把 y,} 变成 y}）
    @Test
    fun repairsTrailingCommaWithoutTouchingStrings() {
        // 字符串值里以 , 结尾且紧跟 } 的花括号：真实代码片段，绝不能被改
        val code = parseToolArguments("""{"code":"if(x){y,}","list":[1,2,],}""")
        assertEquals("if(x){y,}", code["code"]?.jsonPrimitive?.content)
        assertEquals(2, code["list"]?.jsonArray?.size)

        // 正则字面量 {2,}：误伤后会变成 {2}，语义直接变了
        val re = parseToolArguments("""{"re":"a{2,}","tail":1,}""")
        assertEquals("a{2,}", re["re"]?.jsonPrimitive?.content)
        assertEquals(1, re["tail"]?.jsonPrimitive?.int)

        // 值里出现 ,] 的花括号/方括号组合同样不能被吃
        val bracket = parseToolArguments("""{"s":"x,]y","n":[1,],}""")
        assertEquals("x,]y", bracket["s"]?.jsonPrimitive?.content)
        assertEquals(1, bracket["n"]?.jsonArray?.size)
    }

    // 1) 合法 JSON 必须是幂等的（新修复函数只动结构层逗号）
    @Test
    fun repairIsIdempotentOnValidJson() {
        val src = """{"a":"含,}的字符串","b":[1,2,3],"c":{"d":","}}"""
        val obj = parseToolArguments(src)
        assertEquals("含,}的字符串", obj["a"]?.jsonPrimitive?.content)
        assertEquals(3, obj["b"]?.jsonArray?.size)
        assertEquals(",", obj["c"]?.jsonObject?.get("d")?.jsonPrimitive?.content)
    }

    // 2) 正常合法 JSON 原样解析
    @Test
    fun parsesValidJson() {
        val obj = parseToolArguments("""{"name":"world","n":3}""")
        assertEquals("world", obj["name"]?.jsonPrimitive?.content)
        assertEquals(3, obj["n"]?.jsonPrimitive?.int)
    }

    // 3) 串内未转义双引号属于结构性破损，应抛出自愈异常（而非静默改成错值）
    @Test
    fun brokenEscape_throwsSelfHealException() {
        // Kotlin 字符串值为 {"code":"print("hi")"} —— 内层引号未做 JSON 转义
        assertFailsWith<ToolArgsParseException> {
            parseToolArguments("""{"code":"print("hi")"}""")
        }
    }

    // 3) 破损 JSON 抛出的自愈异常必须回灌 kotlinx 的失败位置（"第 N 个字符附近"），
    // 让模型能精确定位出错字符，而不是只看到通用原因。
    @Test
    fun brokenEscape_surfacesErrorPosition() {
        val ex = assertFailsWith<ToolArgsParseException> {
            parseToolArguments("""{"code":"print("hi")"}""")
        }
        val msg = ex.message ?: ""
        // 必须包含中文位置前缀 "第" 与具体数字位置（由 kotlinx offset 提炼）
        assertContains(msg, "第")
        assertTrue(msg.any { it.isDigit() }, "自愈提示应包含出错字符位置数字，实际: $msg")
    }

    // 3) 缺失逗号等结构性破损同样应回灌位置信息（位置指向出错字符附近，而非 EOF 才算）
    @Test
    fun missingComma_surfacesErrorPosition() {
        val ex = assertFailsWith<ToolArgsParseException> {
            parseToolArguments("""{"a": 1 "b": 2}""")
        }
        val msg = ex.message ?: ""
        assertContains(msg, "第")
        assertTrue(msg.any { it.isDigit() }, "自愈提示应包含出错字符位置数字，实际: $msg")
    }

    // 3) 非对象（如数组/标量）根节点也应抛出自愈异常
    @Test
    fun nonObjectRoot_throwsSelfHealException() {
        assertFailsWith<ToolArgsParseException> {
            parseToolArguments("[1, 2, 3]")
        }
    }

    // 2/3) errorResult 正确转义，错误模板自身不会产出非法 JSON
    @Test
    fun errorResult_isValidEscapedJson() {
        val msg = "参数含 \"引号\" 与\n换行与 \\ 反斜杠"
        val json = errorResult(msg)
        // 回环解析必须成功且内容一致
        val back = McpJson.parseToJsonElement(json).jsonObject["error"]?.jsonPrimitive?.content
        assertEquals(msg, back)
    }

    // 1) strict 模式：toOpenAi 输出 strict:true 且 schema 全必填 + additionalProperties:false（含嵌套）
    @Test
    fun toOpenAi_strictMode_normalizesSchema() {
        val def = ToolDef(
            name = "demo",
            description = "d",
            parameters = mapOf(
                "a" to ParamSpec("a", ParamType.STRING, required = true),
                "b" to ParamSpec("b", ParamType.INTEGER, required = false), // 可选 → strict 下应升级为必填
                "obj" to ParamSpec(
                    "obj", ParamType.OBJECT, required = true,
                    properties = mapOf("x" to ParamSpec("x", ParamType.STRING, required = false))
                )
            ),
            handler = { "ok" }
        )
        val arr = ToolCompiler.toOpenAi(listOf(def), strict = true)
        val fn = (arr as JsonArray)[0].jsonObject["function"]!!.jsonObject
        assertEquals(true, fn["strict"]?.jsonPrimitive?.boolean)

        val params = fn["parameters"]!!.jsonObject
        assertEquals(false, params["additionalProperties"]?.jsonPrimitive?.boolean)
        val req = params["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertContains(req, "a")
        assertContains(req, "b")   // 可选参数在 strict 下被强制必填
        assertContains(req, "obj")

        // 嵌套对象同样规范化
        val objProps = params["properties"]!!.jsonObject["obj"]!!.jsonObject
        assertEquals(false, objProps["additionalProperties"]?.jsonPrimitive?.boolean)
        val objReq = objProps["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertContains(objReq, "x")
    }

    // 1) 默认（非 strict）不附加 strict 字段
    @Test
    fun toOpenAi_default_noStrictFlag() {
        val def = ToolDef("demo", "d", handler = { "ok" })
        val arr = ToolCompiler.toOpenAi(listOf(def))
        val fn = (arr as JsonArray)[0].jsonObject["function"]!!.jsonObject
        assertEquals(null, fn["strict"])
    }

    // ── OpenAI function calling 信封解析（与 DeepSeek 文本路径共用同一实现）──


    // OpenAI function calling 风格：顶层 {"name":...,"arguments":{...}}
    @Test
    fun envelope_openAiFormat_nameArguments() {
        val env = parseToolCallEnvelope(
            """{"name":"run_bash","arguments":{"cmd":"ls -la"}}"""
        )
        assertEquals("run_bash", env?.name)
        assertEquals("ls -la", env?.argumentsJson?.let { parseToolArguments(it) }?.get("cmd")?.jsonPrimitive?.content)
    }

    // OpenAI function calling 风格：{"function":{"name":...,"arguments":{...}}} 包裹
    @Test
    fun envelope_openAiFormat_functionWrapper() {
        val env = parseToolCallEnvelope(
            """{"function":{"name":"read_file","arguments":{"path":"/tmp/a.kt"}}}"""
        )
        assertEquals("read_file", env?.name)
        assertEquals("/tmp/a.kt", env?.argumentsJson?.let { parseToolArguments(it) }?.get("path")?.jsonPrimitive?.content)
    }

    // OpenAI API 风格：arguments 为 JSON 字符串（非对象），需正确还原为对象
    @Test
    fun envelope_openAiFormat_argsAsString() {
        val env = parseToolCallEnvelope(
            """{"name":"echo","arguments":"{\"text\":\"hi\"}"}"""
        )
        assertEquals("echo", env?.name)
        assertEquals("hi", env?.argumentsJson?.let { parseToolArguments(it) }?.get("text")?.jsonPrimitive?.content)
    }

    // ── 中文四行协议（LINE 档现协议）──

    // 四标签独占行、值在下方；「数据」段是完整参数 JSON 对象
    @Test
    fun cnProtocol_basicScalars() {
        val calls = parseToolCallLineProtocol(
            """
            这是调用
            read_file
            轮次
            call_1
            数据
            {"path": "/sdcard/x.txt", "start_line": 10, "end_line": 20, "expand_blocks": true}
            作用
            读取指定行
            """.trimIndent()
        )
        assertEquals(1, calls.size)
        assertEquals("call_1", calls[0].callId)
        assertEquals("read_file", calls[0].name)
        val args = parseToolArguments(calls[0].argumentsJson)
        assertEquals("/sdcard/x.txt", args["path"]?.jsonPrimitive?.content)
        assertEquals(10, args["start_line"]?.jsonPrimitive?.int)
        assertEquals(true, args["expand_blocks"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun cnProtocol_roundAndNoteAreOptional() {
        val calls = parseToolCallLineProtocol(
            """
            这是调用
            read_file
            数据
            {"path": "/x.txt"}
            """.trimIndent()
        )
        assertEquals(1, calls.size)
        assertTrue(calls[0].callId.isEmpty())
        assertEquals("read_file", calls[0].name)
        assertEquals("{\"path\":\"/x.txt\"}", calls[0].argumentsJson)
    }

    @Test
    fun cnProtocol_multipleSections() {
        val text = """
            这是调用
            read_file
            轮次
            call_1
            数据
            {"path":"/a.txt"}
            这是调用
            write_file
            轮次
            call_2
            数据
            {"path":"/b.txt","content":"hello"}
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(2, calls.size)
        assertEquals(listOf("call_1", "call_2"), calls.map { it.callId })
        assertEquals(listOf("read_file", "write_file"), calls.map { it.name })
    }

    @Test
    fun cnProtocol_multilineJsonObject() {
        val text = """
            这是调用
            write_file
            数据
            {
              "path": "/a.txt",
              "content": "第一行\n第二行"
            }
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size)
        val args = parseToolArguments(calls[0].argumentsJson)
        assertEquals("第一行\n第二行", args["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun cnProtocol_runCodeWithEscapedNewline() {
        val text = """
            这是调用
            run_code
            轮次
            call_1
            数据
            {"code":"console.log(\"你好\");\nreturn \"你好\";","description":"打印你好","language":"javascript"}
            作用
            打印你好
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size)
        val args = parseToolArguments(calls[0].argumentsJson)
        assertTrue(args["code"]!!.jsonPrimitive.content.contains("\n"))
        assertEquals("打印你好", args["description"]?.jsonPrimitive?.content)
    }

    @Test
    fun cnProtocol_fencedExampleNotExecuted() {
        val text = """
            示例：
            ```
            这是调用
            read_file
            数据
            {"path":"/demo.txt"}
            ```
        """.trimIndent()
        assertTrue(parseToolCallLineProtocol(text).isEmpty())
        assertTrue(stripLineProtocolCalls(text).contains("这是调用"))
    }

    @Test
    fun cnProtocol_commentPrefixedExampleNotExecuted() {
        val text = "// 这是调用\n// read_file\n// 数据\n// {}"
        assertTrue(parseToolCallLineProtocol(text).isEmpty())
    }

    @Test
    fun cnProtocol_legacyLineSyntaxIsNotRecognized() {
        val legacy = """
            tool_call: run_code
            id: call_1
            code <<<
            return 1;
            >>>
            description: 示例
        """.trimIndent()
        assertTrue(parseToolCallLineProtocol(legacy).isEmpty())
        assertEquals(legacy, stripLineProtocolCalls(legacy))
    }

    @Test
    fun cnProtocol_badDataJsonThrows() {
        val text = "这是调用\nread_file\n数据\n{不是 JSON"
        assertFailsWith<ToolArgsParseException> { parseToolCallLineProtocol(text) }
    }

    @Test
    fun cnProtocol_stripKeepsSurroundingProse() {
        val text = "开头说明\n\n" +
            "这是调用\nread_file\n轮次\ncall_1\n数据\n{\"path\":\"/x.txt\"}\n作用\n读文件" +
            "\n\n结尾总结"
        val out = stripLineProtocolCalls(text)
        assertTrue(out.contains("开头说明"))
        assertTrue(out.contains("结尾总结"))
        assertTrue(!out.contains("这是调用"))
    }

    @Test
    fun cnProtocol_toolListingTeachesDataTagOnly() {
        val def = ToolDef(
            name = "write_file",
            description = "写入文件",
            parameters = mapOf(
                "path" to ParamSpec("path", ParamType.STRING, "文件路径"),
                "content" to ParamSpec("content", ParamType.STRING, "要写入的内容", multiLine = true)
            ),
            handler = { "ok" }
        )
        val listing = ToolCompiler.toProtocolTools(listOf(def))
        assertTrue(
            listing.contains("写进「数据」标签的 JSON 对象"),
            "LINE 档清单应教「数据」标签 JSON 对象，实际: $listing"
        )
        assertFalse(listing.contains("<<<"), "旧行式 <<< 已彻底弃用，实际: $listing")
        assertFalse(listing.contains(">>>"), "旧行式 >>> 已彻底弃用，实际: $listing")
        assertFalse(listing.contains("冒号后写到行尾"), "旧行式值写法已彻底弃用，实际: $listing")
    }
}
