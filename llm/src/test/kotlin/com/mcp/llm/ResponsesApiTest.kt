package com.mcp.llm

import com.mcp.deepseek.MessageEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Responses API 的**协议翻译**契约。
 *
 * 为什么值得单测：这套代码的价值全在「把完全不同的协议形状翻译成同一串 MessageEvent」——
 * 翻错了不会崩，只会静默丢消息（思考不显示 / 工具不执行 / 用量不计）。
 * 而它跑在真实网络请求里，联调成本高，所以把翻译规则钉在这里。
 */
class ResponsesApiTest {

    // ── 端点推导 ────────────────────────────────────────────────

    @Test
    fun `端点推导覆盖三种常见写法`() {
        // 只填网关根（最常见）
        assertEquals("https://api.x.com/v1/responses", ResponsesApi.endpointOf("https://api.x.com/v1"))
        // 已经填了 Chat Completions 完整端点：开开关后不该拼出 /chat/completions/responses
        assertEquals(
            "https://api.x.com/v1/responses",
            ResponsesApi.endpointOf("https://api.x.com/v1/chat/completions"),
        )
        // 已经填了 responses 端点：幂等
        assertEquals("https://api.x.com/v1/responses", ResponsesApi.endpointOf("https://api.x.com/v1/responses"))
        // 结尾斜杠不能产生双斜杠
        assertEquals("https://api.x.com/v1/responses", ResponsesApi.endpointOf("https://api.x.com/v1/"))
    }

    // ── 请求体 ──────────────────────────────────────────────────

    private fun userMsg(t: String) = ChatMessage(role = "user", content = t)
    private fun sysMsg(t: String) = ChatMessage(role = "system", content = t)

    private fun body(messages: List<ChatMessage>, tools: List<com.mcp.toolbox.ToolDef>? = null) =
        ResponsesApi.buildBody(
            model = "m",
            messages = messages,
            tools = tools,
            temperature = 0.3,
            maxOutputTokens = 1234,
            stream = true,
            thinkingEnabled = true,
            reasoningEffort = "high",
        )

    @Test
    fun `system 抽到 instructions 不留在 input 里`() {
        val b = body(listOf(sysMsg("你是助手"), userMsg("你好")));
        assertEquals("你是助手", b.getString("instructions"))
        val input = b.getJSONArray("input")
        assertEquals("system 不应再作为 input 条目出现", 1, input.length())
        assertEquals("user", input.getJSONObject(0).getString("role"))
    }

    @Test
    fun `无状态与长度参数用 Responses 的字段名`() {
        val b = body(listOf(userMsg("hi")))
        assertFalse("必须 store=false，否则跨设备续会话会依赖服务端对象", b.getBoolean("store"))
        assertEquals(1234, b.getInt("max_output_tokens"))
        assertFalse("Responses 下没有 max_tokens", b.has("max_tokens"))
        assertFalse("Responses 下没有 messages", b.has("messages"))
    }

    @Test
    fun `思考强度是结构化对象`() {
        val b = body(listOf(userMsg("hi")))
        assertEquals("high", b.getJSONObject("reasoning").getString("effort"))
        assertFalse("Responses 不用顶层 reasoning_effort", b.has("reasoning_effort"))
    }

    @Test
    fun `上轮工具调用与结果变成顶层条目`() {
        val call = ChatMessage(
            role = "assistant",
            content = "",
            toolCalls = listOf(
                ToolCall("call_1", "function", ToolCallFunction("run_bash", "{\"script\":\"ls\"}"))
            ),
        )
        val result = ChatMessage(role = "tool", content = "a.txt", toolCallId = "call_1")
        val input = body(listOf(userMsg("跑一下"), call, result)).getJSONArray("input")

        val fc = (0 until input.length()).map { input.getJSONObject(it) }
            .first { it.optString("type") == "function_call" }
        assertEquals("call_1", fc.getString("call_id"))
        assertEquals("run_bash", fc.getString("name"))
        assertEquals("{\"script\":\"ls\"}", fc.getString("arguments"))

        val out = (0 until input.length()).map { input.getJSONObject(it) }
            .first { it.optString("type") == "function_call_output" }
        assertEquals("必须与上文的 call_id 对上，否则上游 400", "call_1", out.getString("call_id"))
        assertEquals("a.txt", out.getString("output"))
    }

    // ── 流式事件翻译 ────────────────────────────────────────────

    private fun ev(json: String) = JSONObject(json)

    @Test
    fun `正文增量翻译成 Content`() {
        val p = ResponsesApi.StreamParser()
        val e = p.feed(ev("""{"type":"response.output_text.delta","delta":"你好"}"""))
        assertEquals(1, e.size)
        assertEquals("你好", (e[0] as MessageEvent.Content).delta)
        assertEquals("你好", p.finish().content)
    }

    @Test
    fun `思考增量翻译成 Thinking`() {
        val p = ResponsesApi.StreamParser()
        val e = p.feed(ev("""{"type":"response.reasoning_summary_text.delta","delta":"想一想"}"""))
        assertEquals("想一想", (e[0] as MessageEvent.Thinking).delta)
        assertEquals("想一想", p.finish().thinking)
    }

    @Test
    fun `工具参数分片累积到 done 才发一次完整调用`() {
        val p = ResponsesApi.StreamParser()
        p.feed(ev("""{"type":"response.output_item.added","item":{"id":"i1","type":"function_call","call_id":"c1","name":"run_bash"}}"""))
        // 参数分三段到达
        p.feed(ev("""{"type":"response.function_call_arguments.delta","item_id":"i1","delta":"{\"scr"}"""))
        p.feed(ev("""{"type":"response.function_call_arguments.delta","item_id":"i1","delta":"ipt\":"}"""))
        p.feed(ev("""{"type":"response.function_call_arguments.delta","item_id":"i1","delta":"\"ls\"}"}"""))
        val done = p.feed(ev("""{"type":"response.output_item.done","item":{"id":"i1","type":"function_call","call_id":"c1","name":"run_bash","arguments":""}}"""))
        assertEquals("只在 done 时发一次", 1, done.size)
        val tc = done[0] as MessageEvent.ToolCall
        assertEquals("c1", tc.id)
        assertEquals("run_bash", tc.name)
        assertEquals("分片必须拼回完整参数", "{\"script\":\"ls\"}", tc.arguments)
    }

    @Test
    fun `同一工具项重复 done 不会重复下发`() {
        val p = ResponsesApi.StreamParser()
        val item = """{"type":"response.output_item.done","item":{"id":"i1","type":"function_call","call_id":"c1","name":"t","arguments":"{}"}}"""
        assertEquals(1, p.feed(ev(item)).size)
        assertEquals("重复下发会导致同一工具被执行两次", 0, p.feed(ev(item)).size)
    }

    @Test
    fun `usage 字段名映射到统一 Usage`() {
        val p = ResponsesApi.StreamParser()
        val e = p.feed(ev("""{"type":"response.completed","response":{"usage":{"input_tokens":10,"output_tokens":20,"total_tokens":30,"output_tokens_details":{"reasoning_tokens":7},"input_tokens_details":{"cached_tokens":4}}}}"""))
        val u = e.filterIsInstance<MessageEvent.Usage>().single()
        assertEquals(10, u.promptTokens)
        assertEquals(20, u.completionTokens)
        assertEquals(30, u.totalTokens)
        assertEquals(7, u.reasoningTokens)
        assertEquals(4, u.cacheReadTokens)
        assertTrue("completed 应标记终态，消费端据此停止读流", p.terminal)
    }

    @Test
    fun `incomplete 因 max_output_tokens 标记截断`() {
        val p = ResponsesApi.StreamParser()
        p.feed(ev("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"""))
        assertTrue("截断必须传到 Done.truncated，否则上层当成正常结束", p.finish().truncated)
    }

    @Test
    fun `截断时正文追加可见提示而不是静默半截`() {
        val p = ResponsesApi.StreamParser()
        p.feed(ev("""{"type":"response.output_text.delta","delta":"写到一半"}"""))
        p.feed(ev("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"""))
        val done = p.finish()
        assertTrue(done.truncated)
        assertTrue("原有半截正文必须保留：${done.content}", done.content.startsWith("写到一半"))
        assertTrue("必须告知用户被 max_output_tokens 截断：${done.content}", done.content.contains("max_output_tokens"))
        assertTrue("必须说明回答不完整：${done.content}", done.content.contains("回答不完整"))
    }

    @Test
    fun `思考吃光预算时提示是思考过长而非空回答`() {
        val p = ResponsesApi.StreamParser()
        p.feed(ev("""{"type":"response.reasoning_summary_text.delta","delta":"想很久"}"""))
        p.feed(ev("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"""))
        val done = p.finish()
        assertTrue(done.truncated)
        assertTrue("应说明思考过长：${done.content}", done.content.contains("思考内容过长"))
        assertTrue("应说明正文未生成：${done.content}", done.content.contains("正文未能生成"))
    }

    @Test
    fun `失败事件翻译成 Error`() {
        val p = ResponsesApi.StreamParser()
        val e = p.feed(ev("""{"type":"response.failed","response":{"error":{"message":"boom"}}}"""))
        assertTrue(e.single() is MessageEvent.Error)
        assertTrue("终态", p.terminal)
    }

    @Test
    fun `过程噪声不产生事件`() {
        val p = ResponsesApi.StreamParser()
        for (t in listOf("response.created", "response.in_progress", "response.content_part.added", "response.output_text.done")) {
            assertTrue("$t 不该产生事件", p.feed(ev("{\"type\":\"$t\"}")).isEmpty())
        }
    }
}
