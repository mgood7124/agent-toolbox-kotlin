package com.mcp.toolbox

import com.mcp.toolbox.examples.calculator
import com.mcp.toolbox.examples.httpRequest
import com.mcp.toolbox.examples.sampleAnnotatedTools
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import com.sun.net.httpserver.HttpServer
import com.mcp.toolbox.examples.scopedHttpClient
import okhttp3.OkHttpClient


class ToolboxTest {

    private fun box() = Toolbox().apply {
        registerAll(calculator())
        sampleAnnotatedTools().forEach { register(it) }
    }

    // ── toolResultIsError：成功结果含 error 字样不得判为失败 ──────────
    // 背景：旧判据是全串 contains("error")，于是 read_file 读到一个含 error 字样的
    // 源码文件、grep 命中一行含 error 的日志，都会被判失败 —— ChatBridge 的重复失败
    // 熔断会把成功记成失败，第三次直接阻止模型再碰该文件。

    @Test
    fun `成功结果正文含 error 字样不得判为失败`() {
        val okText = """{"ok":true,"path":"/a/b.kt","content":"fun f(){ handleError() }"}"""
        assertTrue(!toolResultIsError(okText), "正文提到 error 不等于结果失败：" + okText)
        assertTrue(!toolResultIsError("读取失败？请看 handleError 的实现"), "纯文本提到 error 也不算失败")
    }

    @Test
    fun `真错误信封判为失败`() {
        assertTrue(toolResultIsError("""{"error":"文件不存在"}"""), "标准错误信封应判失败")
        assertTrue(toolResultIsError(errorResult("权限不足")), "errorResult 产出的应判失败")
        assertTrue(toolResultIsError("  {\"error\":\"x\"}"), "前导空白应被容忍")
    }

    @Test
    fun `非错误与非空结果判为成功`() {
        assertTrue(!toolResultIsError("19.0"), "纯标量结果")
        assertTrue(!toolResultIsError(""), "空结果不算失败")
        assertTrue(!toolResultIsError("""{"ok":true}"""), "ok:true 不算失败")
    }

    // ── handler 异常兜底：模型必须拿到「怎么改」，而不是一个类名 ──────────
    // 背景：旧实现是 `e.message ?: e::class.simpleName`，message 为 null 时
    // 模型只看到字面量 NullPointerException。现在按异常类型给不同的下一步。

    private fun boomTool(ex: () -> Throwable) = tool("boom") {
        description = "必定抛异常的测试工具"
        string("x") { description = "任意"; required = false }
        handler { throw ex() }
    }

    @Test
    fun `message 为 null 时不得退化成类名`() = runBlocking {
        val box = Toolbox().apply { register(boomTool { NullPointerException() }) }
        val r = box.dispatch("boom", "{}")
        assertTrue(r.contains("error"), r)
        assertTrue(!r.contains("\"error\":\"NullPointerException"), "不得把类名当错误文案：" + r)
        assertTrue(r.contains("未提供失败原因"), r)
    }

    @Test
    fun `参数类异常引导重发调用`() = runBlocking {
        val box = Toolbox().apply { register(boomTool { IllegalArgumentException("path 不能为空") }) }
        val r = box.dispatch("boom", "{}")
        assertTrue(r.contains("参数不合法"), r)
        assertTrue(r.contains("path 不能为空"), "要保留原始原因：" + r)
    }

    @Test
    fun `权限类异常引导换目录而非重发参数`() = runBlocking {
        val box = Toolbox().apply { register(boomTool { SecurityException("需要存储权限") }) }
        val r = box.dispatch("boom", "{}")
        assertTrue(r.contains("权限拦截"), r)
        assertTrue(r.contains("SAF"), "应给出可操作方向：" + r)
    }

    @Test
    fun `错误信封必须是合法 JSON 且消息被正确转义`() = runBlocking {
        // 消息里带引号、换行、反斜杠 —— 旧的手写模板会产出非法 JSON
        val nasty = "路径 \"C:\\x\" 不存在\n第二行"
        val box = Toolbox().apply { register(boomTool { java.io.FileNotFoundException(nasty) }) }
        val r = box.dispatch("boom", "{}")
        val parsed = Json.parseToJsonElement(r).jsonObject
        assertTrue(parsed.containsKey("error"), r)
        assertTrue(parsed["error"]!!.jsonPrimitive.content.contains("\""), "内容应完整保留：" + r)
    }

    @Test
    fun `calculator evaluates correctly`() = runBlocking {
        val r = box().dispatch("calculator", """{"expression":"(2+3)*4-1"}""")
        assertEquals("19.0", r)
    }

    @Test
    fun `openai definition includes name description and schema`() {
        val defs = ToolCompiler.toOpenAi(box().all())
        assertTrue(defs.size >= 3)
        val calc = defs.first { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content == "calculator" }
        val fn = calc.jsonObject["function"]!!.jsonObject
        assertEquals("calculator", fn["name"]!!.jsonPrimitive.content)
        assertTrue(fn["description"]!!.jsonPrimitive.content.isNotEmpty())
        val params = fn["parameters"]!!.jsonObject
        assertEquals("object", params["type"]!!.jsonPrimitive.content)
        assertTrue(params["properties"]!!.jsonObject.keys.contains("expression"))
        assertTrue(params["required"]!!.jsonArray.contains(kotlinx.serialization.json.JsonPrimitive("expression")))
    }

    @Test
    fun `inputSchema 与 requiredParams 惰性缓存复用同一实例`() {
        val t = box().get("calculator")!!
        assertSame(t.inputSchema, t.inputSchema)
        assertSame(t.requiredParams, t.requiredParams)
    }

    @Test
    fun `namesJson 缓存且注册注销后失效`() {
        val b = box()
        val j1 = b.namesJson()
        assertSame(j1, b.namesJson())
        b.register(tool("extra") { description = "x" })
        val j2 = b.namesJson()
        assertTrue(j1 !== j2, "注册后应重建缓存")
        assertTrue(j2.contains("extra"), j2)
        b.unregister("extra")
        assertTrue(!b.namesJson().contains("extra"), "注销后缓存应失效")
    }

    @Test
    fun `unknown tool returns error json`() = runBlocking {
        val r = box().dispatch("does_not_exist", "{}")
        assertTrue(r.contains("\"error\""))
    }

    @Test
    fun `annotated tool greets with default`() = runBlocking {
        val r = box().dispatch("greet", """{"name":"World"}""")
        assertEquals("Hello, World!", r)
    }

    @Test
    fun `json param schema omits type to accept any json value`() {
        val t = tool("j") {
            json("payload") { description = "任意 JSON 值" }
        }
        val defs = ToolCompiler.toOpenAi(listOf(t))
        val props = defs.first().jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!.jsonObject
        val payload = props["payload"]!!.jsonObject
        // 关键：json 类型不输出 type 字段，等价于空 schema，模型可传 object/array/string/number/bool
        assertTrue(!payload.containsKey("type"), "json 类型不应输出 type 字段")
        assertTrue(payload["description"]!!.jsonPrimitive.content.contains("任意"))
    }

    /**
     * 回归测试：覆盖用户报告「body 内含未转义嵌套 JSON 导致参数解析失败」的场景。
     * body 现在声明为 json 类型，模型可直接传原始 JSON 对象（无需 \" 转义），
     * 端到端验证该对象能被完整、无二次转义地送达服务端。
     */
    @Test
    fun `http_request body accepts raw json object without escaping`() = runBlocking {
        val received = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/exec") { ex ->
            received.set(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }
        server.start()
        val port = server.address.port
        try {
            val args =
                """{"url":"http://127.0.0.1:$port/exec","method":"POST","body":{"cmd":"strings /a.apk | grep parentMessageId"}}"""
            val r = Toolbox().apply { register(httpRequest()) }.dispatch("http_request", args)
            // 原始 JSON 对象应完整送达，内部未被二次转义
            assertEquals("""{"cmd":"strings /a.apk | grep parentMessageId"}""", received.get())
            assertTrue(r.contains("\"status\":200"))
        } finally {
            server.stop(0)
        }
    }

    /**
     * 回归测试：用户报告 timeout_sec 不起作用。
     * 根因：旧代码只设了 per-call 的 call.timeout()，但 OkHttp 的 per-call 超时与 client 级
     * connect/read/write 超时是「独立看门狗、谁先触发谁生效」；client 默认 readTimeout=20s，
     * 导致 timeout_sec>20 时被静默截断——用户想调大的超时根本不生效。
     */
    @Test
    fun `scopedHttpClient makes timeout_sec authoritative`() {
        // 单测层级：派生 client 的 connect/read/write 超时必须等于传入值，
        // 否则大 timeout_sec 仍会被默认 readTimeout 抢先砍断。
        val base = OkHttpClient() // 默认 readTimeout=10000ms
        val scoped = scopedHttpClient(base, 30)
        assertEquals(30_000, scoped.connectTimeoutMillis)
        assertEquals(30_000, scoped.readTimeoutMillis)
        assertEquals(30_000, scoped.writeTimeoutMillis)
        // 同时验证小超时也生效
        val small = scopedHttpClient(base, 2)
        assertEquals(2_000, small.readTimeoutMillis)
    }

    @Test
    fun `http_request small timeout_sec aborts a slow server`() = runBlocking {
        // 服务端故意睡 2s，但把 timeout_sec 设成 1s —— 必须在 ~1s 内以 error 结束，而非等满 2s。
        val server = HttpServer.create(InetSocketAddress(0), 0)
        var sleptSafely = true
        server.createContext("/slow") { ex ->
            try { Thread.sleep(2000) } catch (_: InterruptedException) { sleptSafely = false }
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }
        server.start()
        val port = server.address.port
        val t0 = System.currentTimeMillis()
        try {
            val args = """{"url":"http://127.0.0.1:$port/slow","timeout_sec":1}"""
            val r = Toolbox().apply { register(httpRequest()) }.dispatch("http_request", args)
            val elapsed = System.currentTimeMillis() - t0
            assertTrue(r.contains("\"error\""), "超时应返回 error，实际: $r")
            assertTrue(elapsed < 1800, "应在 ~1s 内中止，实际耗时 ${elapsed}ms")
        } finally {
            server.stop(0)
        }
    }
}

