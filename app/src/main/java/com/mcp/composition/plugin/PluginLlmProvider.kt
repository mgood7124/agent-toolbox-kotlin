package com.mcp.composition.plugin
    
    import com.mcp.LogStore
    import com.mcp.core.llm.BackendType
    import com.mcp.deepseek.MessageEvent
    import com.mcp.llm.LLMClient
    import com.mcp.llm.LLMRequest
    import java.io.File
    import kotlinx.coroutines.Dispatchers
    import kotlinx.coroutines.channels.awaitClose
    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.channelFlow
    import kotlinx.coroutines.launch
    
    /**
     * 把 [LLMClient] 接到插件脚本上 —— 插件可以自己决定「模型从哪来」。
     *
     * ## 这是四个能力里唯一**流式**的一个
     *
     * fs / shell / subprocess 都是「宿主调一次、插件回一个结果」，一次 RPC 就结束。
     * 模型调用不是：一次请求要持续吐出几十到上百个事件（思考、正文、工具调用、用量…）。
     *
     * 硬套成「一次 RPC 拿一个结果」只有两种烂选择：
     *  - 等全部生成完再一次性返回 → 界面卡几分钟，用户看不到任何字在长；
     *  - 让宿主反复轮询 → 每次轮询都是一次解释器启动，代价高得离谱。
     *
     * 所以这里换形态：**脚本跑一次，边跑边往 stdout 打行**。
     *
     * ```text
     * 宿主：请求 JSON 写进 stdin，启动脚本
     * 插件：每产出一个事件，就往 stdout 打一行 JSON，接着跑
     * 宿主：逐行读 stdout，读到一行就当场 emit 一个 MessageEvent
     * ```
     *
     * 把「流式」建在脚本的 stdout 上，而不是建在多次 RPC 上。
     * 协议唯一要求是**一行一个 JSON**（NDJSON）—— 任何语言打印一行都比维持长连接容易。
     *
     * ## 事件行格式（与 MessageEvent 一一对应，不做第二套抽象）
     *
     * ```json
     * {"type":"thinking","delta":"..."}
     * {"type":"content","delta":"..."}
     * {"type":"thinking_replace","full":"..."}
     * {"type":"content_replace","full":"..."}
     * {"type":"tool_call","id":"call_1","name":"run_bash","arguments":"{\"script\":\"ls\"}"}
     * {"type":"usage","prompt":12,"completion":34,"total":46,"reasoning":-1,"cache_read":-1}
     * {"type":"message_id","id":"m-1","request_id":"u-1"}
     * {"type":"done","thinking":"...","content":"...","truncated":false}
     * {"type":"error","message":"..."}
     * ```
     *
     * 不认识的 `type` **静默跳过**，但计数并在流结束时记一条日志 ——
     * 插件把字段名拼错时，表现只是「少了一个事件」，不至于整轮直接失败，而日志又能查。
     *
     * ## 流结束时必须补 done
     *
     * 一行 `done` 都没读到就结束（脚本崩了 / 忘了打），补一条 `Done("", 已收到的正文)`。
     * **绝不能什么都不发就结束**：上层按 done 结算这一轮（落盘、清 busy、排下一条队列），
     * 少了它界面永远停在「生成中」，而且用户没有任何办法退出。
     *
     * ## 为什么不复用 PluginRpcBridge
     *
     * 那座桥的语义是「跑一次脚本、解析 stdout 为一个 JSON 对象」。这里 stdout 是**多行流**，
     * 且要在脚本还没结束时就开始消费。共用桥只能等它跑完，等于放弃流式。
     * 因此本类自己起进程、自己读行，但**构造调用串的方式完全相同**
     * （[PluginExecutor.buildPayloadInvocation] + [PluginExecutor.withSessionEnv]），
     * 插件作者看到的是同一个协议。
     */
    class PluginLlmClient(
        private val pluginId: String,
        private val pluginRoot: File,
        private val impl: PluginImpl.Script,
        /** 起一个进程并逐行回调 stdout；[onLine] 在任意线程调用，实现方不要假设主线程。 */
        private val runStreaming: (String, Long, (String) -> Unit) -> Unit,
    ) : LLMClient {
    
        /**
         * 插件模型挂在哪个后端枚举下。
         *
         * 选 OPENAI 是因为它的**协议语义最接近**：无服务端会话态、无 regenerate 端点、
         * 停止靠客户端断开。插件实现的是「一个 OpenAI 风格的模型端点」，
         * 上层按 OPENAI 分支构造请求即可，不需要为它单开一套分支逻辑
         * （`BackendType` 有 222 处使用，加一个新枚举值等于到处补 when）。
         */
        override val backendType: BackendType = BackendType.OPENAI
    
        /** 认证由插件自己负责（它可能读自己的配置文件 / 环境变量），宿主管不着也不需要管。 */
        override suspend fun isAuthenticated(): Boolean =
            PluginExecutor.readEntry(pluginRoot, impl.entry) != null
    
        override suspend fun sendMessage(request: LLMRequest): Flow<MessageEvent> = channelFlow {
            val script = PluginExecutor.entryFile(pluginRoot, impl.entry)
            if (script == null) {
                send(MessageEvent.Error(IllegalStateException("插件模型脚本不存在或路径越界: " + impl.entry)))
                send(MessageEvent.Done("", ""))
                return@channelFlow
            }
    
            val payload = PluginLlmProtocol.encodeRequest(request)
            val invocation = PluginExecutor.withSessionEnv(
                PluginExecutor.buildPayloadInvocation(impl.interpreter, script.absolutePath, payload, cwd = pluginRoot.absolutePath),
            )
    
            val state = StreamState()
            val worker = launch(Dispatchers.IO) {
                runCatching {
                    runStreaming(invocation, impl.timeoutSeconds) { line ->
                        val event = PluginLlmProtocol.decodeLine(line)
                        if (event == null) {
                            if (line.trim().startsWith("{")) state.unknown++
                            return@runStreaming
                        }
                        state.absorb(event)
                        // trySend：通道可能因为上游取消而关闭，那时丢掉即可（取消就是不要了）。
                        trySend(event)
                    }
                }.onFailure { e ->
                    LogStore.w("PLUGIN", "插件模型流异常: " + pluginId + ": " + e.message)
                    trySend(MessageEvent.Error(e))
                }
                // 收尾：没有 done 就补一个，绝不让上层等不到终态。
                if (!state.sawDone) {
                    if (state.unknown > 0) {
                        LogStore.w(
                            "PLUGIN",
                            "插件模型流有 " + state.unknown + " 行无法解析（已跳过）: " + pluginId,
                        )
                    }
                    trySend(MessageEvent.Done(state.thinking, state.content))
                }
                close()
            }
    
            awaitClose { worker.cancel() }
        }
    
        /** 流式过程中累积的内容，用于「脚本没打 done 时补一条」。 */
        private class StreamState {
            var content: String = ""
            var thinking: String = ""
            var sawDone: Boolean = false
            var unknown: Int = 0
    
            fun absorb(event: MessageEvent) {
                when (event) {
                    is MessageEvent.Content -> content += event.delta
                    is MessageEvent.Thinking -> thinking += event.delta
                    is MessageEvent.ContentReplace -> content = event.full
                    is MessageEvent.ThinkingReplace -> thinking = event.full
                    is MessageEvent.Done -> sawDone = true
                    else -> Unit
                }
            }
        }
    }
    