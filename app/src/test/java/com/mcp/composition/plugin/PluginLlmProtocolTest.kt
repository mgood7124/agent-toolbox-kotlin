package com.mcp.composition.plugin
    
    import com.mcp.deepseek.MessageEvent
    import com.mcp.llm.ChatMessage
    import com.mcp.llm.LLMConfig
    import com.mcp.llm.LLMRequest
    import com.mcp.llm.ToolCall
    import com.mcp.llm.ToolCallFunction
    import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ToolDef
    import kotlinx.serialization.json.Json
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.jsonArray
    import kotlinx.serialization.json.jsonObject
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.put
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 插件模型流协议（编码请求 / 解码每行事件）。
     *
     * 为什么单独测这一层：协议写错的表现极难在真机上定位 ——
     * 插件打了一个字段名不对的 `content` 行，宿主那边只会「少一段正文」，
     * 没有异常、没有报错，看起来像模型没说话。所以这里把每条分支都钉死。
     */
    class PluginLlmProtocolTest {
    
        // ── 编码 ────────────────────────────────────────────────────────────────
    
        @Test
        fun 请求编码带上消息工具与配置() {
            val request = LLMRequest(
                messages = listOf(
                    ChatMessage(role = "user", content = "你好"),
                    ChatMessage(
                        role = "assistant",
                        content = null,
                        reasoning = "想一想",
                        toolCalls = listOf(
                            ToolCall(id = "c1", function = ToolCallFunction("run_bash", "{\"script\":\"ls\"}")),
                        ),
                    ),
                    ChatMessage(role = "tool", content = "输出", toolCallId = "c1"),
                ),
                tools = listOf(
                    // ToolDef 的 schema 从 parameters 派生（inputSchema 是 lazy 只读属性），
                    // 不能直接塞 JSON —— 那会绕开宿主的参数校验，测出来的东西与线上不一致。
                    ToolDef(
                        name = "run_bash",
                        description = "执行命令",
                        parameters = mapOf("script" to ParamSpec("script", ParamType.STRING, "要执行的脚本")),
                        handler = { "ok" },
                    ),
                ),
                config = LLMConfig(model = "plugin-model", temperature = 0.3, maxTokens = 512),
            )
    
            val json = Json.parseToJsonElement(PluginLlmProtocol.encodeRequest(request, "s-1")).jsonObject
            assertEquals(1, json["v"]!!.jsonPrimitive.content.toInt())
            assertEquals("s-1", json["session"]!!.jsonPrimitive.content)
    
            val messages = json["messages"]!!.jsonArray
            assertEquals(3, messages.size)
            assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
            assertEquals("你好", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
    
            // 工具调用必须摊平成 name / arguments（插件不需要知道宿主的 ToolCallFunction 包装）
            val call = messages[1].jsonObject["tool_calls"]!!.jsonArray[0].jsonObject
            assertEquals("run_bash", call["name"]!!.jsonPrimitive.content)
            assertEquals("{\"script\":\"ls\"}", call["arguments"]!!.jsonPrimitive.content)
            assertEquals("c1", messages[2].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    
            val tool = json["tools"]!!.jsonArray[0].jsonObject
            assertEquals("run_bash", tool["name"]!!.jsonPrimitive.content)
            assertEquals("object", tool["parameters"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    
            val config = json["config"]!!.jsonObject
            assertEquals("plugin-model", config["model"]!!.jsonPrimitive.content)
            assertEquals(512, config["maxTokens"]!!.jsonPrimitive.content.toInt())
        }
    
        @Test
        fun 没有工具时不发空数组() {
            val request = LLMRequest(messages = listOf(ChatMessage("user", "x")), tools = emptyList(), config = LLMConfig())
            val json = Json.parseToJsonElement(PluginLlmProtocol.encodeRequest(request)).jsonObject
            // 空 tools 发出去会让插件以为「这一轮禁用工具」，与「没有工具」是两回事。
            assertNull(json["tools"])
            // 没有会话时也不该出现空串字段。
            assertNull(json["session"])
        }
    
        // ── 解码 ────────────────────────────────────────────────────────────────
    
        @Test
        fun 逐条解码所有事件类型() {
            assertEquals(MessageEvent.Content("a"), PluginLlmProtocol.decodeLine("""{"type":"content","delta":"a"}"""))
            assertEquals(MessageEvent.Thinking("t"), PluginLlmProtocol.decodeLine("""{"type":"thinking","delta":"t"}"""))
            assertEquals(
                MessageEvent.ContentReplace("full"),
                PluginLlmProtocol.decodeLine("""{"type":"content_replace","full":"full"}"""),
            )
            assertEquals(
                MessageEvent.ThinkingReplace("full"),
                PluginLlmProtocol.decodeLine("""{"type":"thinking_replace","full":"full"}"""),
            )
            assertEquals(
                MessageEvent.ToolCall("c1", "run_bash", "{}"),
                PluginLlmProtocol.decodeLine("""{"type":"tool_call","id":"c1","name":"run_bash","arguments":"{}"}"""),
            )
            assertEquals(
                MessageEvent.MessageId("m1", "u1"),
                PluginLlmProtocol.decodeLine("""{"type":"message_id","id":"m1","request_id":"u1"}"""),
            )
            assertEquals(
                MessageEvent.Done("think", "body", true),
                PluginLlmProtocol.decodeLine(
                    """{"type":"done","thinking":"think","content":"body","truncated":true}""",
                ),
            )
            assertTrue(
                PluginLlmProtocol.decodeLine("""{"type":"error","message":"坏了"}""") is MessageEvent.Error,
            )
        }
    
        @Test
        fun 用量缺total时由prompt加completion推出来() {
            val usage = PluginLlmProtocol.decodeLine(
                """{"type":"usage","prompt":10,"completion":5}""",
            ) as MessageEvent.Usage
            assertEquals(10, usage.promptTokens)
            assertEquals(5, usage.completionTokens)
            assertEquals(15, usage.totalTokens)
            // 插件给的是它自己的真实用量，不是宿主推算值。
            assertEquals(false, usage.providerUsageOnly)
            // 未提供的细分字段保持 -1（"没携带"），不能当成 0（"确实是 0"）。
            assertEquals(-1, usage.reasoningTokens)
            assertEquals(-1, usage.cacheReadTokens)
        }
    
        @Test
        fun 非事件行一律忽略而不是抛错() {
            // 插件 print 调试信息是正常行为，不该让整轮调用失败。
            assertNull(PluginLlmProtocol.decodeLine("debug: 正在连接"))
            assertNull(PluginLlmProtocol.decodeLine(""))
            assertNull(PluginLlmProtocol.decodeLine("{ 这不是 JSON"))
            // 认识 JSON 但没有 type：当噪声。
            assertNull(PluginLlmProtocol.decodeLine("""{"delta":"x"}"""))
            // 不认识的 type：不猜，交给调用方计数记日志。
            assertNull(PluginLlmProtocol.decodeLine("""{"type":"future_kind","x":1}"""))
        }
    
        @Test
        fun 没有名字的工具调用被丢掉() {
            // 塞进历史会让模型看到一个不存在的工具，下一轮请求直接被上游拒。
            assertNull(PluginLlmProtocol.decodeLine("""{"type":"tool_call","id":"c1","arguments":"{}"}"""))
            assertNull(PluginLlmProtocol.decodeLine("""{"type":"tool_call","id":"c1","name":"","arguments":"{}"}"""))
        }
    }
    