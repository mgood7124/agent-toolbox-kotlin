package com.mcp.llm

import com.mcp.deepseek.MessageEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 按官方 Responses API 文档校对的协议契约。
 *
 * 与 [ResponsesApiTest] 的分工：那个钉「翻译没漏」，这个钉「字段形状与枚举值跟文档逐字一致」——
 * 形状错了不会崩，只会被上游 400 或者静默丢掉信息（例如思考关不掉、usage 全是 0）。
 */
class ResponsesApiSpecTest {

    private fun build(
        messages: List<ChatMessage> = listOf(ChatMessage(role = "user", content = "hi")),
        thinking: Boolean = false,
        effort: String = "high",
        tools: List<com.mcp.toolbox.ToolDef>? = null,
        maxTokens: Int = 0,
    ) = ResponsesApi.buildBody(
        model = "deepseek-flash",
        messages = messages,
        tools = tools,
        temperature = 1.0,
        maxOutputTokens = maxTokens,
        stream = true,
        thinkingEnabled = thinking,
        reasoningEffort = effort,
    )

    // ── reasoning.effort 枚举（文档：none / low / high / max） ─────────────

    @Test
    fun `关闭思考必须显式发 none`() {
        // 文档明确：不传时用模型默认（默认开启）。所以「关思考」只能是显式 none。
        val body = build(thinking = false)
        assertEquals("none", body.getJSONObject("reasoning").getString("effort"))
    }

    @Test
    fun `本地四档映射到 Responses 枚举`() {
        assertEquals("low", ResponsesApi.toResponseEffort("low"))
        assertEquals("medium→high", "high", ResponsesApi.toResponseEffort("medium"))
        assertEquals("high", ResponsesApi.toResponseEffort("high"))
        assertEquals("xhigh→max", "max", ResponsesApi.toResponseEffort("xhigh"))
    }

    @Test
    fun `映射结果永远落在文档枚举内`() {
        val allowed = setOf("none", "low", "high", "max")
        for (v in listOf("low", "medium", "high", "xhigh", "max", "minimal", "", "瞎写的")) {
            assertTrue("$v → 越界", ResponsesApi.toResponseEffort(v) in allowed)
        }
    }

    @Test
    fun `开启思考时把映射结果发出去`() {
        val body = build(thinking = true, effort = "xhigh")
        assertEquals("max", body.getJSONObject("reasoning").getString("effort"))
    }

    // ── 请求体字段名（文档：input / instructions / max_output_tokens） ────

    @Test
    fun `使用 Responses 的字段名而不是 Chat Completions 的`() {
        val body = build(maxTokens = 512)
        assertTrue("必须带 input", body.has("input"))
        assertTrue(body.has("max_output_tokens"))
        assertFalse("不许出现 messages", body.has("messages"))
        assertFalse("不许出现 max_tokens", body.has("max_tokens"))
        assertFalse(body.has("reasoning_effort"))
    }

    @Test
    fun `传入会话键时写 prompt_cache_key 用于跨重启缓存路由`() {
        val body = ResponsesApi.buildBody(
            model = "deepseek-flash",
            messages = listOf(ChatMessage(role = "user", content = "hi")),
            tools = null,
            temperature = 1.0,
            maxOutputTokens = 0,
            stream = true,
            thinkingEnabled = false,
            reasoningEffort = "high",
            promptCacheKey = "oa-session-123",
        )
        assertEquals("oa-session-123", body.getString("prompt_cache_key"))
        assertFalse("未传会话键时不能凭空生成一个每次请求都变的键", build().has("prompt_cache_key"))

        val longKey = "s".repeat(96)
        assertEquals(
            "超长会话键要截到 64 字符（OpenAI 口径），避免严格网关 400",
            64,
            ResponsesApi.buildBody(
                model = "deepseek-flash",
                messages = listOf(ChatMessage(role = "user", content = "hi")),
                tools = null,
                temperature = 1.0,
                maxOutputTokens = 0,
                stream = true,
                thinkingEnabled = false,
                reasoningEffort = "high",
                promptCacheKey = longKey,
            ).getString("prompt_cache_key").length,
        )
    }

    @Test
    fun `system 消息提升为 instructions`() {
        val body = build(
            messages = listOf(
                ChatMessage(role = "system", content = "你是助手"),
                ChatMessage(role = "user", content = "hi"),
            ),
        )
        assertEquals("你是助手", body.getString("instructions"))
        val input = body.getJSONArray("input")
        for (i in 0 until input.length()) {
            val item = input.getJSONObject(i)
            assertFalse("system 不该再出现在 input 里", item.optString("role") == "system")
        }
    }

    // ── 工具：扁平结构（文档：name/parameters 在工具对象顶层） ──────────────

    @Test
    fun `工具定义是扁平结构`() {
        val def = com.mcp.toolbox.tool("run_bash") {
            description = "跑命令"
            string("script") { description = "脚本" }
        }
        val body = build(tools = listOf(def))
        val tools = body.getJSONArray("tools")
        assertEquals(1, tools.length())
        val t = tools.getJSONObject(0)
        assertEquals("function", t.getString("type"))
        assertEquals("run_bash", t.getString("name"))
        assertTrue("name 必须与函数字段同级，不能套 function 对象", t.has("parameters"))
        assertFalse("不许嵌套 function 对象", t.has("function"))
    }

    // ── 流式事件 ──────────────────────────────────────────────

    private fun ev(json: String) = ResponsesApi.StreamParser().let { it to JSONObject(json) }

    @Test
    fun `reasoning item 的明文 content 也被识别`() {
        // 文档：reasoning item 的 content 是 reasoning_text 块（明文），不是 summary。
        val p = ResponsesApi.StreamParser()
        val out = p.feed("""
            {"type":"response.output_item.done","item":{"type":"reasoning","id":"rs_1",
             "content":[{"type":"reasoning_text","text":"先看看有没有这个文件"}]}}
        """.trimIndent().let { org.json.JSONObject(it) })
        assertTrue("reasoning_text 必须被翻译成 Thinking", out.any { it is MessageEvent.Thinking });
    }

    @Test
    fun `reasoning_text 事件增量被识别`() {
        val p = ResponsesApi.StreamParser()
        val out = p.feed(org.json.JSONObject("{\"type\":\"response.reasoning_text.delta\",\"delta\":\"思考中\"}"))
        assertEquals(1, out.size)
        assertTrue(out[0] is MessageEvent.Thinking)
        assertEquals("思考中", (out[0] as MessageEvent.Thinking).delta)
    }

    @Test
    fun `文档里的完整事件序列能走通并给出正确用量`() {
        val p = ResponsesApi.StreamParser()
        p.feed(org.json.JSONObject("{\"type\":\"response.created\"}"))
        p.feed(org.json.JSONObject("{\"type\":\"response.output_item.added\",\"item\":{\"type\":\"message\",\"id\":\"m1\"}}"))
        p.feed(org.json.JSONObject("{\"type\":\"response.content_part.added\",\"part\":{\"type\":\"output_text\",\"text\":\"\"}}"))
        p.feed(org.json.JSONObject("{\"type\":\"response.output_text.delta\",\"delta\":\"Hello\"}"))
        p.feed(org.json.JSONObject("{\"type\":\"response.output_text.done\",\"text\":\"Hello\"}"))
        val last = p.feed(
            org.json.JSONObject(
                "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"usage\":{" +
                    "\"input_tokens\":7,\"input_tokens_details\":{\"cached_tokens\":3}," +
                    "\"output_tokens\":11,\"output_tokens_details\":{\"reasoning_tokens\":4}," +
                    "\"total_tokens\":18}}}",
            ),
        )
        assertTrue("终态必须被标记", p.terminal)
        val usage = last.filterIsInstance<MessageEvent.Usage>().firstOrNull()
        assertTrue("终态必须带 usage", usage != null)
        assertEquals(7, usage!!.promptTokens)
        assertEquals(11, usage.completionTokens)
        assertEquals(18, usage.totalTokens)
        assertEquals("思维链 token 在 output_tokens_details 里", 4, usage.reasoningTokens)
        assertEquals("缓存命中在 input_tokens_details 里", 3, usage.cacheReadTokens)
        val done = p.finish()
        assertEquals("Hello", done.content)
    }

    @Test
    fun `没有 DONE 标记 终态事件即结束`() {
        // 文档明确：最后一个事件是 completed/incomplete/failed，没有 data: [DONE]。
        val p = ResponsesApi.StreamParser()
        p.feed(org.json.JSONObject("{\"type\":\"response.completed\",\"response\":{}}"))
        assertTrue("读到 completed 就该停", p.terminal)
    }
}
