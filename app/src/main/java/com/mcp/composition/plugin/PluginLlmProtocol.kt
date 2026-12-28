package com.mcp.composition.plugin
    
    import com.mcp.deepseek.MessageEvent
    import com.mcp.llm.ChatMessage
    import com.mcp.llm.LLMRequest
    import com.mcp.toolbox.ToolDef
    import kotlinx.serialization.json.JsonArray
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.buildJsonArray
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.intOrNull
    import kotlinx.serialization.json.jsonObject
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.put
    
    /**
     * 插件模型流的事件协议：请求编码 + stdout 每行的解码。
     *
     * 单独一个 object 而不是塞进 [PluginLlmClient]，是为了让这套协议**能被纯单测覆盖** ——
     * 不需要 Android Context、不需要起进程，只喂字符串进去看解出什么事件。
     * 协议是最容易写错又最难在真机上定位的一层（写错了只表现为「少了一段正文」）。
     */
    object PluginLlmProtocol {
    
        // ── 请求编码 ────────────────────────────────────────────────────────────
    
        /**
         * 把 [LLMRequest] 编码成插件脚本读的一行 JSON。
         *
         * 只放**插件真正需要**的字段：
         *  - `messages`：role / content / reasoning / name / tool_calls / tool_call_id / image_urls；
         *  - `tools`：name / description / parameters（JSON Schema 原样给，插件自己决定怎么发）；
         *  - `config`：model / temperature / maxTokens / thinkingEnabled / searchEnabled；
         *  - `session`：发起方会话 id（按会话隔离状态的插件要用它）。
         *
         * 刻意**不**放：token 计数内部状态、分支树、上游作废条目 ——
         * 那些是宿主实现细节，放进协议只会让插件作者以为需要处理它们。
         */
        fun encodeRequest(request: LLMRequest, sessionId: String? = null): String {
            val messages = buildJsonArray {
                for (m in request.messages) {
                    add(
                        buildJsonObject {
                            put("role", m.role)
                            m.content?.let { put("content", it) }
                            m.reasoning?.let { put("reasoning", it) }
                            m.name?.let { put("name", it) }
                            m.toolCallId?.let { put("tool_call_id", it) }
                            m.toolCalls?.takeIf { it.isNotEmpty() }?.let { calls ->
                                put(
                                    "tool_calls",
                                    buildJsonArray {
                                        for (c in calls) {
                                            add(
                                                buildJsonObject {
                                                    put("id", c.id)
                                                    put("name", c.function.name)
                                                    put("arguments", c.function.arguments)
                                                },
                                            )
                                        }
                                    },
                                )
                            }
                            m.imageUrls?.takeIf { it.isNotEmpty() }?.let { urls ->
                                put(
                                    "image_urls",
                                    buildJsonArray { urls.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } },
                                )
                            }
                        },
                    )
                }
            }
            val tools = request.tools?.takeIf { it.isNotEmpty() }?.let { list ->
                buildJsonArray {
                    for (t in list) {
                        add(
                            buildJsonObject {
                                put("name", t.name)
                                put("description", t.description)
                                put("parameters", t.inputSchema)
                            },
                        )
                    }
                }
            }
            return buildJsonObject {
                put("v", 1)
                put("messages", messages)
                tools?.let { put("tools", it) }
                put(
                    "config",
                    buildJsonObject {
                        put("model", request.config.model)
                        put("temperature", request.config.temperature)
                        put("maxTokens", request.config.maxTokens)
                        put("thinkingEnabled", request.config.thinkingEnabled)
                        put("searchEnabled", request.config.searchEnabled)
                    },
                )
                sessionId?.takeIf { it.isNotBlank() }?.let { put("session", it) }
            }.toString()
        }
    
        // ── stdout 行解码 ───────────────────────────────────────────────────────
    
        /**
         * 把一行解码成事件；不是事件行（空行 / 日志行 / 写错的 JSON）返回 null。
         *
         * 为什么不抛异常：插件的 `print("debug: ...")` 会混进 stdout，那是它的正常行为，
         * 不该让整轮模型调用失败。调用方负责统计 null 的条数并在日志里记一笔。
         */
        fun decodeLine(line: String): MessageEvent? {
            val text = line.trim()
            if (!text.startsWith("{")) return null
            val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject }
                .getOrNull() ?: return null
            return decodeObject(obj)
        }
    
        /** 已经是 JSON 对象时的解码（单测直接用这个，省一层字符串）。 */
        fun decodeObject(obj: JsonObject): MessageEvent? {
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
            fun str(key: String): String? = obj[key]?.jsonPrimitive?.contentOrNull
            fun int(key: String): Int? = obj[key]?.jsonPrimitive?.intOrNull
            fun bool(key: String): Boolean? =
                obj[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
    
            return when (type) {
                "thinking" -> MessageEvent.Thinking(str("delta").orEmpty())
                "content" -> MessageEvent.Content(str("delta").orEmpty())
                "thinking_replace" -> MessageEvent.ThinkingReplace(str("full").orEmpty())
                "content_replace" -> MessageEvent.ContentReplace(str("full").orEmpty())
                "tool_call" -> {
                    val name = str("name")
                    // 没名字的工具调用是脏数据：塞进历史会让模型看到一个不存在的工具，
                    // 下一轮请求直接被上游拒。宁可丢掉。
                    if (name.isNullOrBlank()) null
                    else MessageEvent.ToolCall(
                        id = str("id").orEmpty(),
                        name = name,
                        arguments = str("arguments") ?: "{}",
                    )
                }
                "usage" -> MessageEvent.Usage(
                    promptTokens = int("prompt") ?: 0,
                    completionTokens = int("completion") ?: 0,
                    totalTokens = int("total") ?: ((int("prompt") ?: 0) + (int("completion") ?: 0)),
                    reasoningTokens = int("reasoning") ?: -1,
                    cacheReadTokens = int("cache_read") ?: -1,
                    // 插件给的是它自己的真实用量，不是宿主的推算值 —— 恒 false。
                    providerUsageOnly = false,
                )
                "message_id" -> MessageEvent.MessageId(
                    id = str("id").orEmpty(),
                    requestId = str("request_id"),
                )
                "done" -> MessageEvent.Done(
                    thinking = str("thinking").orEmpty(),
                    content = str("content").orEmpty(),
                    truncated = bool("truncated") ?: false,
                )
                "error" -> MessageEvent.Error(
                    IllegalStateException(str("message") ?: "插件模型报告了一个未说明的错误"),
                )
                // 不认识的 type：不抛、不猜。调用方计数后记日志。
                else -> null
            }
        }
    }
    