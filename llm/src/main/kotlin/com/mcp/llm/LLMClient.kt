package com.mcp.llm

import com.mcp.core.llm.BackendType
import com.mcp.deepseek.MessageEvent
import com.mcp.toolbox.ToolDef
import kotlinx.coroutines.flow.Flow

/**
 * 统一 LLM 后端类型。
 *
 * - [DEEPSEEK_REVERSE]: DeepSeek Android 逆向协议（服务端会话态，需 token + sessionId）。
 * - [OPENAI]: OpenAI 兼容协议（`/v1/chat/completions`，baseUrl 可配置）。
 *   借助可配置的 [baseUrl] 与 [apiKey]，同一套实现即可覆盖
 *   OpenAI / Azure OpenAI / Ollama / vLLM / LM Studio / Groq / OpenRouter / 本地推理服务
 *   等"其他模型调用协议"。
 */
/**
 * 统一 LLM 客户端接口：屏蔽不同后端的协议差异，
 * 向上层（ChatBridge）提供一致的 [sendMessage] 流式事件 [MessageEvent]。
 */
interface LLMClient {
    /** 发送一次对话请求，返回流式事件。 */
    suspend fun sendMessage(request: LLMRequest): Flow<MessageEvent>

    /**
     * 重新生成某条已有的助手回复，返回流式事件。
     *
     * 两个后端语义不同：
     *  - DeepSeek 逆向协议：服务端有消息树，走专用端点 `POST /chat/regenerate`，
     *    以 [childMessageId]（被重新生成的那条助手消息 id）为锚点，在同一父节点下
     *    新建兄弟分支——这样客户端分支树才能与服务端严格对齐。
     *  - OpenAI 兼容协议：无服务端状态，也没有 regenerate 端点，"重新生成"等价于
     *    把截断到该助手消息之前的上下文再发一次；由上层构造好 [request] 后走
     *    这里的默认实现（即普通 completion）即可，故默认委托给 [sendMessage]。
     *
     * @param childMessageId 被重新生成的助手消息 id（OpenAI 侧忽略）
     */
    suspend fun regenerate(request: LLMRequest, childMessageId: String): Flow<MessageEvent> =
        sendMessage(request)

    /**
     * 编辑某条已发出的用户消息并重新提问，返回流式事件。
     *
     * 两个后端语义不同：
     *  - DeepSeek 逆向协议：走专用端点 `POST /chat/edit_message`，以 [messageId]
     *    （被编辑的用户消息 id）为锚点，在其父节点下新建「新提问 + 新回复」的兄弟分支，
     *    原提问及其子树保留为另一分支。
     *  - OpenAI 兼容协议：无服务端状态，等价于把上下文截断到被编辑消息之前、
     *    再发送新文案；由上层构造好 [request] 后走默认实现即可。
     *
     * @param messageId 被编辑的用户消息 id（OpenAI 侧忽略）
     */
    suspend fun editMessage(request: LLMRequest, messageId: String): Flow<MessageEvent> =
        sendMessage(request)

    /** 是否已具备调用该后端的认证条件。 */
    suspend fun isAuthenticated(): Boolean

    /** 后端类型（用于上层分支构造请求）。 */
    val backendType: BackendType

    /**
     * 流式通信原始报文抓取（Token 看板明细「请求/响应」用）。
     * 调用方在 [sendMessage] 前把回调设到 client 实例；底层在
     *  - [RawCapture.onRequest]：实际发出的完整 POST 请求体（JSON 字符串）
     *  - [RawCapture.onResponseChunk]：每个 SSE `data:` 帧（已剥离前缀的纯 JSON，[DONE] 除外）
     * 回调原始报文；结束后应置 null 避免泄漏。
     * 默认实现返回 null（不采集，零开销）；需采集的后端（OpenAI 兼容）自行 override。
     */
    var rawCapture: RawCapture?
        get() = null
        set(_) {}

    /**
     * 停止正在进行的流式生成（Stop 按钮）。best-effort。
     *
     * 两个后端的"停止"语义不同：
     *  - DeepSeek 逆向协议：服务端有会话态，需调用 `POST /chat/stop_stream`
     *    （携带 chat_session_id + response_message_id）让服务端真正中断生成，
     *    见 [com.mcp.deepseek.DeepSeekApi.stopStream] 与 DeepSeekReverseClient 的重写。
     *  - OpenAI 兼容协议：无服务端会话态、也没有 stop 端点；"停止"纯靠客户端断开
     *    SSE 连接实现——由 ChatBridge.stopGeneration() 取消 collect 协程触发，
     *    底层 channelFlow 生产者被取消后其 finally 会 conn.disconnect() 关闭 HTTP 流。
     *    因此该默认空实现对 OpenAI 是正确的（请勿补一个不存在的 stop_stream 调用）。
     *
     * @param token 认证 token
     * @param sessionId 会话 id（DeepSeek 逆向协议的 chat_session_id）
     * @param messageId 当前正在生成消息的 id（response_message_id；OpenAI 侧恒为空）
     */
    suspend fun stopStream(token: String, sessionId: String, messageId: String) {}
}

/** 一次 LLM 调用的请求。 */
data class LLMRequest(
    val messages: List<ChatMessage>,
    val tools: List<ToolDef>? = null,
    val config: LLMConfig,
    /**
     * 跨轮**已作废**的上游条目 id（只有 Responses 后端用得上）。
     *
     * 作废 = 网关判定那版回复不可用（格式坏 / 被重试 / 被删除），它调用过的工具输出
     * 永远不会回来。把这些 id 连同它们的条目一起下发给上游，就是那条
     * `No tool output found for tool call call_xxx`；补一条伪造输出更糟——假结果会进
     * 服务端叙事。所以出站时直接摘掉。默认空 = 对其它后端完全无副作用。
     */
    val discardedUpstreamItems: Set<String> = emptySet(),
    /**
     * 请求携带的文档附件（本地路径，按消息里出现的顺序汇总）。
     *
     * 为什么单独拎出来：文档必须先经 `POST /files` 换成 file_id 才能被引用，而换 id 是
     * 协程里的网络动作。把它放在请求级而不是让调用方自己去上传，是为了让「上传 → 回填 id」
     * 发生在**唯一能看见 baseUrl / apiKey / 开关**的地方（客户端内部），调用方只表达意图。
     * 空 = 本轮没有文档，客户端不会发任何 /files 请求。
     */
    val documentPaths: List<String> = emptyList(),
)

/** 单条对话消息（OpenAI 风格）。 */
data class ChatMessage(
    val role: String,                       // "system" / "user" / "assistant" / "tool"
    val content: String? = null,
    /**
     * 上一轮 assistant 的思考内容（DeepSeek thinking 模式）。回放 tool-call 轮时作为
     * `reasoning_content` 原样发回上游——这是 DeepSeek 思考模式 + function calling 的硬性要求
     * （guides/thinking_mode.md § Tool Calls），缺失会被上游拒绝或丢失思考签名。
     */
    val reasoning: String? = null,
    val name: String? = null,
    val toolCalls: List<ToolCall>? = null,
    val toolCallId: String? = null,
    /**
     * 多模态图片内容（OpenAI 多模态消息格式）。
     * 每项为 `data:image/...;base64,...` 或 http(s) 图片 URL；非空时该消息的
     * `content` 会被渲染成 `[{type:"text",text:...}, {type:"image_url",image_url:{url:...}}, ...]`
     * 数组（text 与 image 并存）。仅 [BackendType.OPENAI] 分支会序列化；DEEPSEEK_REVERSE 忽略。
     */
    val imageUrls: List<String>? = null,
    /**
     * 本轮要作为**文档**交给模型的本地文件绝对路径（PDF / docx / pptx 等）。
     *
     * 与 [imageUrls] 走完全不同的通道：图片在 Chat 侧是 `image_url`（URL 或 data-URL），
     * 文档在两条协议里都只能引用 **Files API 的 file_id**——引用侧形状还不一样
     * （Chat: `{type:file,file:{file_id}}`；Responses: `{type:input_file,file_id}`）。
     * 字节留在这里、id 由客户端在上传成功后回填 [documentFileIds]：上传是**网络动作**，
     * 而渲染消息是同步函数，两者不能混在同一个位置。
     */
    val documentPaths: List<String>? = null,
    /**
     * 与 [documentPaths] **按下标一一对应**的已上传 file_id（`file-...`）。
     *
     * 未开启 Files 上传（档案开关关闭）或尚未上传时为 null。渲染时若下标越界或 id 为空，
     * 一律抛错——**绝不静默丢弃该文档**：丢弃会让模型答非所问，而用户以为文件已经发出去了。
     */
    val documentFileIds: List<String>? = null,
    /**
     * 前缀缓存断点标记（Anthropic 风格 `cache_control: {type:"ephemeral"}`）。
     *
     * 为什么放在消息上而不是全局配置：缓存是**按前缀位置**生效的，provider 只对断点
     * 之前的内容做缓存。同一份 system 里，稳定段与易变段必须各自成条消息、各自带标记，
     * 混在一条里等于整条一起失效（对齐 ChatBridge 的稳定/易变二分）。
     *
     * 默认为 null = 不打任何断点，对不支持该字段的上游完全无副作用（不序列化）。
     */
    val cacheControl: String? = null,
    /**
     * 这条消息派生自哪条**会话历史消息**（本地消息 id）；null = 不是历史派生（system / 附图等旁路条目）。
     *
     * 只在本端使用，出站序列化不读它（见 OpenAIClient 构造报文的分支）：
     * 有了它，「请求里这条 user 对应历史里的哪一条」才可判定 —— 历史里缺的插话能被识别并补落盘，
     * 已经在历史里的则不会被重复追加（旧实现只认「正文像不像」，同一句话重复两次就分不清了）。
     */
    val localId: String? = null,
    /**
     * 服务端判定某些 file_id 已失效、客户端重新上传后拿到的新 id（路径 → id）。
     *
     * 只挂在发起请求的那条消息上（ChatBridge 挂在首条 user 消息上），是给会话层的
     * **写回通道**：请求里的消息只是本轮副本，新 id 不写回去，下一轮 seed 出来还是旧 id ——
     * 又失效、又拿到另一个新 id，历史里那条文档消息的字节每轮都变，前缀缓存永远命中不了。
     * 上传本身仍只发生在 :llm（那里才看得见 baseUrl / apiKey / 开关）。
     */
    val onStaleDocumentIds: ((Map<String, String>) -> Unit)? = null,
)

/** OpenAI function calling 工具调用（流式增量累积后的完整调用）。 */
data class ToolCall(
    val id: String,
    val type: String = "function",
    val function: ToolCallFunction
)

data class ToolCallFunction(
    val name: String,
    val arguments: String
)

/**
 * 调用配置：同时兼顾 DeepSeek 逆向协议与 OpenAI 兼容协议。
 *
 * - DeepSeek 逆向协议使用 [sessionId] + [parentMessageId]（服务端会话态），
 *   并依赖 [thinkingEnabled] / [searchEnabled]。
 * - OpenAI 兼容协议使用 [model] / [temperature] / [maxTokens] / [stream]。
 */
data class LLMConfig(
    val model: String = "gpt-4o",
    val temperature: Double = 0.7,
    val maxTokens: Int = 4096,
    val stream: Boolean = true,
    // —— DeepSeek 逆向协议专用 ——
    val sessionId: String? = null,
    val parentMessageId: String? = null,
    val thinkingEnabled: Boolean = true,
    val searchEnabled: Boolean = false,
    /** DeepSeek 逆向协议的 `ref_file_ids`：本轮引用的已上传文件 id（图片 / 文档等）。 */
    val refFileIds: List<String>? = null,
    /** 标准 OpenAI response_format 的 type 值（如 "json_object"）；null 表示不指定，向后兼容。 */
    val responseFormat: String? = null,
    /**
     * 是否把 [ChatMessage.cacheControl] 序列化进请求报文（仅 OpenAI 兼容分支生效）。
     *
     * ⚠️ **这不是缓存开关**：DeepSeek / OpenAI 等按内容前缀自动做硬盘缓存，
     * 客户端不需要（也无法）用参数开启，命中情况只看响应里的
     * `prompt_cache_hit_tokens` / `cached_tokens`（见 `MessageEvent.Usage.cacheReadTokens`）。
     * 本字段只决定要不要发那个 Anthropic 原生协议的 `cache_control` 扩展字段，
     * 对 OpenAI Chat 消息格式而言它是未知字段（多数上游忽略，个别直接 400）。
     *
     * 默认 false（不发）。历史上由设置页开关控制，那个开关已下线（见 docs/prefix-cache.md③）。
     */
    val promptCacheEnabled: Boolean = false,
    /**
     * 是否只接受 JSON 协议的工具调用（网关 /v1 路径专用）。
     *
     * 网关在 system 里教模型写 name/arguments JSON 对象；若同时保留 DSML / 简化标签 /
     * 文本协议解析，模型照旧写 DSML 也会被当成合法调用正常执行 —— 提示词形同虚设，
     * 客户端拿到的调用格式与宣称的不一致，模型也永远得不到「你写错了」的反馈。
     *
     * true 时 XML 与简化标签分支被跳过，写坏/写错格式的调用会落进协议痕迹检测，
     * 由端点回 502 并附真实语法错误；App 内部路径保持 false（三协议全认）。
     */
    val jsonOnlyToolProtocol: Boolean = false,
    /**
     * 本请求要用的 baseUrl（null = 用客户端配置的）。
     *
     * **必须与 [model] 同源**：窗口可以选别的供应商的模型，而客户端是按全局
     * active profile 构造的。只覆盖 model 不覆盖 baseUrl，就会出现
     * 「模型名是 A 家的、请求却打到 B 家网关」—— 表现为上游报
     * 「Model xxx isn't included in ...」。
     */
    val baseUrlOverride: String? = null,
    /** 本请求要用的 apiKey（null = 用客户端配置的）。与 [baseUrlOverride] 成对使用。 */
    val apiKeyOverride: String? = null,
    /**
     * 本请求要用的思考**强度**（low/medium/high/xhigh）；null = 用客户端配置的档位。
     *
     * 为什么要它：客户端是按全局 active 档案构造的，档位因此也是**全局**的。而子 Agent
     * 可以显式点名一个档位（委派工具的 reasoning_effort），换模型时也可能要求「不要继承
     * 上一个模型的档位」（见 com.mcp.core.subagent.ChildAgent.resolveChildAgentOptions）。
     * 缺这个字段，那两种情况都只能静默用全局值——用户以为设了，其实没生效。
     *
     * 只管**强度**：开不开思考仍由 [thinkingEnabled] 决定，两者正交。
     */
    val reasoningEffortOverride: String? = null,
) {
    /**
     * 本轮实际使用的思考档位：请求级覆盖 > 客户端（全局档案）配置。
     *
     * 抽成方法而不是在两条构造路径上各写一行：Chat Completions 与 Responses 各写一份，
     * 迟早会漂移——「关闭思考只认 sensenova」那次漂移就是这么发生的。
     */
    fun effectiveReasoningEffort(clientDefault: String): String =
        reasoningEffortOverride?.takeIf { it.isNotBlank() } ?: clientDefault
}

/**
 * 流式通信原始报文抓取回调（见 [LLMClient.rawCapture]）。
 * 由调用方实现并挂到 client 实例，用于把底层真实 HTTP 报文回传给 Token 看板明细。
 */
interface RawCapture {
    /** 实际发出的完整 POST 请求体（JSON 字符串）。 */
    fun onRequest(json: String)
    /** 发送端已有 JSON 时可同步读字段。调用方不修改、不持有 body，旧观察者仍只接收文本。 */
    fun onRequest(json: String, body: org.json.JSONObject) = onRequest(json)

    /**
     * 只传 body（JSONObject 引用），**不传整份 JSON 字符串**。
     *
     * 为什么要有它：70 万 token 上下文的请求体 4.7 MB —— 为了把文本交给 [onRequest]，
     * writeBody 得先把整份 JSON 抄进 StringBuilder（4.7 MB char[]），再 toString()
     * 复制一份（9.95 MB）→ 真机 16:31 OOM：`Failed to allocate a 9950192 byte allocation`
     * （栈：writeBody → StringBuilder.toString → StringFactory.newStringFromUtf16Bytes）。
     *
     * 实现方拿到 body 引用后，可以在**真正要落盘时**再流式序列化（JsonStreamWriter），
     * 不必在发请求的这一刻就复制一份大字符串。
     *
     * 默认实现退回 [onRequest]（老实现不用改）。
     */
    fun onRequestBody(body: org.json.JSONObject) = onRequest(body.toString(), body)

    /** 每个 SSE `data:` 帧（已剥离 `data:` 前缀的纯 JSON 字符串）。 */
    fun onResponseChunk(json: String)
}
