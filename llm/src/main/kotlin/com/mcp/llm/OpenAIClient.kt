package com.mcp.llm

import com.mcp.core.llm.BackendType
import com.mcp.core.llm.TransientFailures
import com.mcp.LogStore
import com.mcp.deepseek.MessageEvent
import com.mcp.toolbox.ToolCompiler
import com.mcp.toolbox.parseToolArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

// ── kotlinx JsonElement → org.json 零字符串转换（2026-12 OOM 修复）──
// 以前 ToolCompiler.toOpenAi(tools).toString() + JSONArray(json)：整份工具 schema
// 先序列化成一个超大 String，再重新解析成 JSONArray，中间要同时持有 JsonArray +
// String + JSONArray 三份大对象（4.7MB 的分配峰值，堆只剩 1MB 时直接 OOM）。
// 这里逐节点直接构造 org.json 对象，不再产生中间整串。
internal fun JsonElement.toOrgJson(): Any =
    when (this) {
        is JsonObject -> JSONObject().also { o ->
            for ((k, v) in this) o.put(k, v.toOrgJson())
        }
        is JsonArray -> JSONArray().also { a ->
            for (v in this) a.put(v.toOrgJson())
        }
        is JsonNull -> JSONObject.NULL
        is JsonPrimitive -> {
            if (isString) content
            else {
                booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
            }
        }
    }

/**
 * OpenAI 兼容协议客户端（零依赖：HttpURLConnection + org.json）。
 *
 * 借助可配置的 [OpenAIClientConfig.baseUrl] 与 [OpenAIClientConfig.apiKey]，
 * 同一实现即可覆盖 OpenAI / Azure OpenAI / Ollama / vLLM / LM Studio / Groq /
 * OpenRouter / 任意" OpenAI 兼容" 本地或云端推理服务（"其他模型调用协议"）。
 *
 * 协议要点：
 *  - 请求 POST `{baseUrl}`（baseUrl 为用户填写的**完整**请求地址，原样使用，不做路径拼接），
 *    body 为 OpenAI chat 格式
 *    （messages / model / stream / temperature / max_tokens / enable_thinking / tools）。
 *  - 响应为标准 SSE：`data: {json}\n\n` 多帧，最后 `data: [DONE]` 结束。
 *  - 思考过程（reasoning_content，DeepSeek/OpenRouter 等扩展字段）→ [MessageEvent.Thinking]。
 *  - 正式回复（delta.content）→ [MessageEvent.Content]。
 *  - 工具调用（delta.tool_calls，按 index 分片流式到达）→ 累积后发出 [MessageEvent.ToolCall]。
 *  - 流结束后发出 [MessageEvent.Done]（思考 + 内容），由上层决定是否自动续聊。
 */
data class OpenAIClientConfig(
    /** API Key；本地服务（如 Ollama）可留空（不发 Authorization 头）。 */
    val apiKey: String = "",
    /** 兼容服务基址，例如 "https://api.openai.com/v1" 或 "http://localhost:11434/v1"。 */
    val baseUrl: String = "https://api.openai.com/v1",
    /** 模型名（覆盖 [LLMConfig.model] 的兜底）。 */
    val model: String = "gpt-4o",
    val temperature: Double = 0.7,
    val maxTokens: Int = 4096,
    /** 单请求读取超时（毫秒），本地大模型可能生成较慢，默认放宽到 5 分钟。 */
    val readTimeoutMs: Int = 300_000,
    /**
     * 跳过 TLS 证书校验（信任任意服务端证书）。仅用于自签/内网 CA 的 OpenAI 兼容服务
     * （如局域网 vLLM、带 https 反向代理的 Ollama、公司内网网关），此时服务端证书不在
     * 系统/内置 CA 信任链中，会报 CERTIFICATE_UNKNOWN。
     * 注意：该选项会关闭证书校验，仅建议在可信内网环境开启。
     */
    val insecureSkipVerify: Boolean = false,
    /** 思考强度（reasoning_effort）：4 个档位 low / medium / high / xhigh，默认 high。
     * 开不开思考不由这里决定——由请求配置的 thinkingEnabled（聊天页「深度思考」开关）决定，
     * 关闭时是否下发 "none" 由 [ReasoningEffort.plan] 按端点判定（本字段只存档位，不含 none）。 */
    val reasoningEffort: String = "high",
    /**
     * 是否发送 cache_control 扩展字段（默认关，语义见 [LLMConfig.promptCacheEnabled]）。
     *
     * ⚠️ 它**不开关缓存**：DeepSeek / OpenAI 的前缀缓存由上游自动做，看响应里的
     * `prompt_cache_hit_tokens` / `cached_tokens` 即知命中，与请求参数无关。
     * 本字段只决定要不要多发一个 OpenAI Chat 格式里不存在的字段。
     */
    val promptCacheEnabled: Boolean = false,
    /**
     * 上游间歇不可用时，**本客户端内部**最多尝试几次。
     *
     * 由设置页「Agent 运行参数 → 最大重试次数」注入（见 LLMClientFactory）。
     * 之前这里硬编码 3，导致设置页改成 1 后仍显示「已重试 3 次」。
     */
    val maxAttempts: Int = 3,
    /** 设置页「重试间隔(秒)」换算出的毫秒；内部退避以它为准。 */
    val retryIntervalMs: Long = 3000L,
    /**
     * 改走 OpenAI **Responses API**（`/v1/responses`）。
     *
     * 由档案级开关 [com.mcp.deepseek.OpenAIProfileConfig.useResponsesApi] 注入。
     * 只影响传输层：请求体构造与 SSE 事件解析换成 Responses 的形状，
     * 对上层（ChatBridge）产出的 [MessageEvent] 序列完全一致——
     * 这样思考/工具/用量三条链路都不用各自分叉。
     */
    val useResponsesApi: Boolean = false,
    /**
     * 是否允许本档案上传文档到 `POST {baseUrl}/files`。
     *
     * 由档案级开关 [com.mcp.deepseek.OpenAIProfileConfig.enableFilesUpload] 注入，**默认关**。
     *
     * 为什么必须显式开关：`/files` 是独立于对话协议之外的服务端点，只有官方 OpenAI 与部分
     * 兼容网关实现它（Ollama / vLLM 等通常没有）。开关关掉时：
     *   · 图片完全不受影响——Chat 走 `image_url`（URL / data-URL），Responses 走
     *     `input_image.image_url`，两条都是被规范保证的路，不依赖上传端点；
     *   · 文档不可用：调用方据此给出明确错误，而不是把文档悄悄降级成纯文本注入。
     * 开启后上传失败**不做任何降级**——网关的 404 会原样冒出来，让"这个网关不支持 Files"
     * 成为用户可见的事实，而不是被 base64 回退掩盖的静默行为。
     */
    val enableFilesUpload: Boolean = false,
)

/** 流式 tool_calls 累积器：OpenAI 把一次调用按 index 切成多个 delta 片段。 */
private class ToolCallAccum {
    var id: String = ""
    var type: String = "function"
    var name: String = ""
    val arguments = StringBuilder()
}

/**
 * [streamOnce] 的执行结果，供 [sendMessage] 决策是否触发重试。
 * - [Ok]                   ：请求正常结束（含已发出的 Error，如业务错误帧 / 空响应）。
 * - [HttpError]            ：服务端返回了可读的 HTTP 错误状态码（4xx/5xx）。
 * - [Handshake]            ：建连 / TLS 握手失败（多为 https 连到明文 HTTP 服务），可回退 http 重试。
 * - [RetryWithoutStream]   ：启用了 stream 但服务端拒绝（通常 400），需同 URL 改用非流式重试。
 */
private sealed interface StreamOutcome {
    /**
     * 请求正常结束。
     *
     * @param promptTokens 上游上报的输入 token 数；-1 = 未上报。
     * @param cacheHitTokens 命中前缀缓存的输入 token 数；-1 = 未上报（**不是** 0 命中）。
     *
     * 带着这两个值走，是为了让重试循环能判「这次成功其实是一次缓存整单未命中」。
     * 那种响应状态码 200、内容也正常，唯独 `cacheHit == 0` —— 上游把请求路由到了
     * 没有该前缀副本的分片，整单重算。真机实测（session c821c77c）：
     * 同一份请求体（MD5 相同）前后两次 99.6% → 0.0% → 99.7%。
     * 不判它就白白多付一次全价输入，且这种损失在流水里看着像「我们自己弄坏了前缀」。
     */
    data class Ok(
        val promptTokens: Int = -1,
        val cacheHitTokens: Int = -1,
    ) : StreamOutcome
    data class HttpError(
        val code: Int,
        val message: String,
        /** 服务端 Retry-After 头解析出的等待毫秒数（秒值或 HTTP-date）；无则 null。 */
        val retryAfterMs: Long? = null
    ) : StreamOutcome
    data class Handshake(val ex: Throwable) : StreamOutcome
    object RetryWithoutStream : StreamOutcome

    /**
     * 上游瞬时故障被网关包在 **HTTP 200 的 SSE error 帧**里返回。
     *
     * 实测 opencode.ai/zen 会返回
     * `Streaming response failed: [502] Upstream error from Nvidia: Service temporarily overloaded`
     * （8 次请求撞到 3 次）。这类响应状态码是 200，若不单独成类、`streamOnce` 会照常返回 [Ok]，
     * 上层重试循环当成成功直接 break —— 一次都不重试。
     */
    data class StreamError(val message: String) : StreamOutcome
}

class OpenAIClient(
    private val config: OpenAIClientConfig
) : LLMClient {

    /**
     * 思考字段的运行时降级档位（配合 [ReasoningEffort.plan] 的 forceUniversal / suppressAll）：
     *
     *  0 = 按端点专属写法下发（默认）
     *  1 = 端点写法被拒 → 退到最通用的顶层标量 reasoning_effort（「关」= none）
     *  2 = 连通用写法也被拒 → 任何思考字段都不发
     *
     * 只在服务端明确报「不认识这个取值」时前进，只前进不后退（换档案 / 重建客户端即重置）。
     * 为什么要有第 1 级：跨供应商实测下来没有一个字段能通吃所有模型，但
     * reasoning_effort:<none> 覆盖面最广——端点专属写法被拒时先退到它，比直接放弃更可能关掉思考。
     */
    @Volatile
    private var effortFallbackStage: Int = 0

    override val backendType: BackendType = BackendType.OPENAI

    /** Token 看板明细用：抓取本轮原始 HTTP 报文（请求体 + 各 SSE 响应帧）。null 表示不采集。 */
    override var rawCapture: RawCapture? = null

    companion object {
        /** 信任任意服务端证书的 SSLSocketFactory（insecureSkipVerify 开关启用时使用）。 */
        /**
         * 文档上传的读取超时。
         *
         * 与推理的 [OpenAIClientConfig.readTimeoutMs] 分开：上传是"把整份文件推上去"，
         * 官方文档给的上限是 100 MiB / 120 秒（Documents 类），移动网络下还要更宽。
         * 用推理的超时值会让大文档在传输中被判超时。
         */
        private const val FILE_UPLOAD_TIMEOUT_MS = 300_000

        private val INSECURE_SOCKET_FACTORY: SSLSocketFactory by lazy {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
                .socketFactory
        }

        /** 跳过主机名校验（与 INSECURE_SOCKET_FACTORY 配套使用）。 */
        private val INSECURE_HOSTNAME_VERIFIER: HostnameVerifier by lazy {
            HostnameVerifier { _, _ -> true }
        }
    }

    /**
     * 本请求实际使用的 baseUrl：请求级覆盖优先，否则用客户端配置。
     *
     * 为什么必须按请求取：窗口可以选别的供应商的模型，而客户端是按全局 active
     * profile 构造的。只覆盖 model 不覆盖 baseUrl，就会「模型是 A 家的、请求打到
     * B 家网关」，上游直接报 Model xxx isn't included in ...。
     */
    private fun effectiveBaseUrl(request: LLMRequest?): String {
        val override = request?.config?.baseUrlOverride
        return if (!override.isNullOrBlank()) override else config.baseUrl
    }

    /**
     * 把本轮文档逐份 `POST {base}/files` 换成 file_id。
     *
     * **只在档案开关打开时才会被调用**——网关是否实现 /files 是外部契约，
     * 开关关闭时 Chat 侧图片照样走 `image_url`、Responses 侧照样走 `input_image.image_url`，
     * 不受影响；文档则明确不可用（调用方会拿到开关状态自己决定报错文案）。
     *
     * 上传失败一律**抛出**，不返回 null、不跳过该文件：静默少传一份文档会让模型答非所问，
     * 而用户看到的是"发出去了"。网关不实现 /files 时它的 404 会原样出现在错误文案里，
     * 而那正是用户需要知道的事实（"这个网关不支持 Files 上传"），不该被 base64 降级盖住。
     *
     * @return 与 [paths] 同序的 file_id 列表
     */
    private fun uploadDocuments(request: LLMRequest, paths: List<String>): List<String> {
        if (paths.isEmpty()) return emptyList()
        val apiKey = request.config.apiKeyOverride?.takeIf { it.isNotBlank() } ?: config.apiKey
        val endpoint = ResponsesApi.filesEndpointOf(effectiveBaseUrl(request))
        return paths.map { path ->
            val f = File(path)
            // ① 优先复用上一次的 file_id（见 FileIdCache 的 KDoc）：每传一次就是新 id，
            //    而历史里那条消息的字节因此每轮都变，它后面的整段对话都失去前缀缓存。
            //    键是「路径 + 大小 + 修改时间」——同一路径换了内容必须重传，否则模型读旧版。
            val cached = FileIdCache.get(path, f)
            if (cached != null) {
                FileIdCache.noteReuse(cached)
                LogStore.i("OPENAI", "文档复用已上传 id（第 ${cached.reuseCount} 次复用）${f.name} id=${cached.fileId}")
                return@map cached.fileId
            }
            val id = uploadOneDocument(endpoint, apiKey, f)
            FileIdCache.put(path, f, id)
            id
        }
    }

    /**
     * 上传单个文件，返回 Files API 的 `id`（形如 `file-abc123`）。
     *
     * 请求形状依据 openapi.yaml v2.3.0 `CreateFileRequest`（47964）：
     * `multipart/form-data`，必填 `file` 与 `purpose`，响应 `FileObject{id, object, bytes, ...}`。
     * DeepSeek 的 OpenAI 兼容 /files 同样是这个形状（其文档亦如此），所以一份实现覆盖两边。
     */
    private fun uploadOneDocument(endpoint: String, apiKey: String, file: File): String {
        if (!file.isFile) throw OpenAIException(-1, "文档不存在或不是普通文件：${file.name}")
        if (file.length() == 0L) throw OpenAIException(-1, "文档为空：${file.name}")

        val boundary = "----mcpFiles" + System.nanoTime().toString(16)
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            if (config.insecureSkipVerify && conn is HttpsURLConnection) {
                conn.sslSocketFactory = INSECURE_SOCKET_FACTORY
                conn.hostnameVerifier = INSECURE_HOSTNAME_VERIFIER
            }
            conn.requestMethod = "POST"
            // 大文件上传远慢于推理：连接与读取都按"分钟级"给，不能用推理的超时值。
            conn.connectTimeout = 30_000
            conn.readTimeout = FILE_UPLOAD_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "mcp/1.0")
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.doOutput = true

            conn.outputStream.use { os ->
                // 字段顺序按官方文档：文档要求 purpose 放在 file **之前**（OpenAI 文档原文，
                // "上传文档时，purpose 须放在 file 字段之前"）。顺序写反在部分网关会被判成
                // "unknown purpose" 而不是给出明确提示。
                val purposePart = buildString {
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"purpose\"\r\n\r\n")
                    append(ResponsesApi.DOCUMENT_PURPOSE).append("\r\n")
                }.toByteArray(Charsets.UTF_8)
                os.write(purposePart)

                // filename 走纯 ASCII：中文/引号/反斜杠会让部分解析器读成空文件名。
                val asciiName = asciiSafeFilename(file.name)
                val filePartHeader = buildString {
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"file\"; filename=\"")
                    append(asciiName).append("\"\r\n")
                    append("Content-Type: application/octet-stream\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                os.write(filePartHeader)
                file.inputStream().use { it.copyTo(os) }
                os.write("\r\n".toByteArray(Charsets.UTF_8))
                os.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            val text = if (code in 200..299) conn.inputStream.bufferedReader().readText()
                       else conn.errorStream?.bufferedReader()?.readText()
            if (code !in 200..299) {
                throw OpenAIException(
                    code,
                    "文档上传失败（HTTP $code）：${file.name}。" +
                        "/files 可能是该网关未实现的端点——本档案的「Files 上传」开关可关闭，" +
                        "关闭后文档不再走上传通道。上游响应：${redactUploadBody(text)}",
                )
            }
            val id = parseFileObjectId(text)
            if (id.isBlank()) {
                throw OpenAIException(-1, "文档上传响应缺少 id：${file.name} 响应=${redactUploadBody(text)}")
            }
            return id
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 服务端说「这个 file_id 不在我这儿了」时的**显式恢复**：失效缓存 → 重传 → 重建请求。
     *
     * 复用的是乐观的（[FileIdCache]），所以必须有一条能走通、且**有日志、有上限**的失败回退：
     *  1. 从服务端错误文本里认出是哪个 id（认不出就全部重传，代价是几份文件，仍好过直接失败）；
     *  2. 清掉这些 id 的缓存映射；
     *  3. 重新上传，并把新 id 写回**同一批消息**（历史里那条也一起更新 —— 会话缓冲是跨轮
     *     累积的，只改本轮会让下一轮又拿到旧的失效 id）；
     *  4. 返回重建后的请求，交给重试循环再发一次。
     *
     * 返回 null 表示「恢复不了」（这份请求根本没有文档 / 重传失败）：调用方按原错误报给用户。
     * 重传本身抛出时**不吞异常**——「文件没了」正是用户必须知道的事实。
     */
    private fun refreshStaleFileIds(request: LLMRequest, serverMessage: String): LLMRequest? {
        // 哪些消息带文档：只有它们需要重建。路径给我们缓存键，id 给我们命中范围。
        val docMessages = request.messages.filter { !it.documentPaths.isNullOrEmpty() }
        if (docMessages.isEmpty()) return null
        val mentioned = docMessages
            .flatMap { it.documentFileIds.orEmpty() }
            .filter { it.isNotBlank() && serverMessage.contains(it) }
        if (mentioned.isEmpty()) {
            // 服务端只说「某个文件不存在」但没带 id：不能瞎猜是哪一份，全部重传一遍。
            docMessages.forEach { m -> m.documentPaths.orEmpty().forEach { FileIdCache.invalidate(it) } }
        } else {
            mentioned.forEach { FileIdCache.invalidateByFileId(it) }
        }
        // 重传：uploadDocuments 会重新查缓存（已失效 → 真上传），并把新 id 写回缓存。
        val paths = docMessages.flatMap { it.documentPaths.orEmpty() }.distinct()
        val freshIds = uploadDocuments(request, paths)
        if (freshIds.size != paths.size) return null
        val byPath = paths.zip(freshIds).toMap()
        var changed = 0
        val rebuilt = request.copy(
            messages = request.messages.map msg@ { m ->
                val ps = m.documentPaths
                if (ps.isNullOrEmpty()) return@msg m
                // 任何一份路径都查不到新 id（理论上不会发生）：整条消息保持原样，
                // 由渲染侧按缺失报错，绝不静默少发一份文档。
                val ids = ps.map { byPath[it] ?: return@msg m }
                // 已经有同一份 id 的消息不必再动（避免无谓的对象拷贝）。
                if (ids == m.documentFileIds) m else {
                    changed++
                    m.copy(documentFileIds = ids)
                }
            }
        )
        LogStore.i("OPENAI", "file_id 失效恢复：重传 ${paths.size} 份文档，改写 $changed 条消息")
        // 把新 id 交回会话层：请求里的消息只是本轮副本，不写回去的话下一轮 seed 出来的
        // 还是旧 id —— 又失效、又拿到另一个新 id，历史里那条消息的字节每轮都变，
        // 前缀缓存永远命中不了（这正是这次要解决的原始问题）。
        val notify = request.messages.firstNotNullOfOrNull { it.onStaleDocumentIds }
        runCatching { notify?.invoke(byPath) }
            .onFailure { LogStore.w("OPENAI", "回写 file_id 失败（不影响本轮请求）：${it.message}") }
        return rebuilt
    }

    /** 从 `POST /files` 的响应里取 `id`。缺字段时返回空串，由调用方**抛出**而不是忽略。 */
    private fun parseFileObjectId(body: String?): String {
        if (body.isNullOrBlank()) return ""
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return ""
        return o.optString("id", "")
    }

    /** 上传响应的日志裁剪：只留可读片段，避免把整份 base64/二进制回显打进日志。 */
    private fun redactUploadBody(body: String?): String {
        if (body.isNullOrBlank()) return "(empty)"
        return if (body.length <= 300) body else body.take(300) + "…"
    }

    /**
     * 文件名归一化到纯 ASCII（保留 `.ext`）。
     *
     * multipart 的 `filename=` 是**原始字节**塞进头部的：中文、引号、反斜杠在部分网关的
     * 解析器里会被读成空文件名，于是请求虽然发出、服务端却报 "empty filename"。
     * 这里把非 ASCII 与非安全字符统一换成 `_`；结果为空时退回固定名（不能留空，
     * 空 filename 正是那个报错的触发条件）。
     */
    private fun asciiSafeFilename(name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0 && dot < name.length - 1) name.substring(dot) else ""
        fun clean(s: String) = s.map { ch ->
            if (ch.code in 32..126 && ch != '"' && ch != '\\' && ch != '/' && ch != '\r' && ch != '\n') ch else '_'
        }.joinToString("").trim('_')
        val cleanBase = clean(base).ifEmpty { "document" }
        val cleanExt = if (ext.isNotEmpty()) clean(ext) else ""
        return cleanBase + cleanExt
    }

    /**
     * 上一轮出现过「缓存整单未命中」时置位：下一轮**轮转端点**，而不是本轮重发。
     *
     * ## 为什么不能在本轮重发
     *
     * 判定只能在 [StreamOutcome.Ok] 分支做，而 `Ok` 的语义是「流已完整结束、内容已全部
     * 交给上层」—— 那时 `MessageEvent.Done` 都发出去了。任何重发都会让上层收到第二份
     * 完整内容，而 ChatBridge 的 `is MessageEvent.Content ->` 是纯追加、没有防重：
     *
     * ```kotlin
     * val newContent = (existing ?: "") + event.delta   // 没有「这是重发」的判断
     * ```
     *
     * 上一版正是「本轮重发 2 次」，只因为无人察觉 `Ok` 在流末尾，才从未暴露成正文翻倍。
     *
     * ## 换成「下一轮轮转端点」
     *
     * 成本为零（同一个主机名换个顺序），收益是不连续踩同一个分片。
     * 真机数据（session c821c77c）：这类事件占该会话全部未命中的 64.5%，是最大头。
     *
     * 由 [sendMessage] 入口消费一次后清零 —— 放在判定处清会让「一次 miss 触发本轮
     * 所有重试都轮转」，反而失去意义。
     */
    @Volatile
    private var forceEndpointRotationOnNextTurn: Boolean = false

    override suspend fun isAuthenticated(): Boolean {
        // OpenAI 兼容服务即便无 key（Ollama）也算"可调用"；这里仅做非空兜底。
        return effectiveBaseUrl(null).isNotBlank()
    }

    override suspend fun sendMessage(request: LLMRequest): Flow<MessageEvent> = channelFlow {
        // 消费「上一轮缓存整单未命中」标志：本轮把端点轮转一位，绕开那个没有前缀副本的分片。
        //
        // 在这里消费（而不是在判定处清）：判定发生在**上一轮**的 Ok 分支，那时本轮还没开始；
        // 本轮读一次后立刻清，保证「一次 miss 只影响下一次请求」，不会连锁。
        val rotateEndpoints = forceEndpointRotationOnNextTurn
        if (rotateEndpoints) {
            forceEndpointRotationOnNextTurn = false
            LogStore.i("CACHE", "上一轮缓存整单未命中 → 本轮轮转端点重试")
        }
        // ── 文档附件：先换 file_id，再进消息渲染 ──
        // 放在 channelFlow 最前面、且是**唯一的**上传点：渲染函数是同步的、看不到 baseUrl/
        // apiKey/开关，上传只能在这里做。
        // 开关关闭但请求里确实带了文档 → 直接失败。不静默丢弃（模型会答非所问）、
        // 也不偷偷降级成纯文本注入（那样 PDF 的版式/图片全丢，用户却以为发的是原件）。
        val effectiveRequest =
            if (request.documentPaths.isEmpty()) request
            else {
                if (!config.enableFilesUpload) {
                    channel.send(
                        MessageEvent.Error(
                            OpenAIException(
                                -1,
                                "当前档案未开启「Files 上传」，无法发送文档附件" +
                                    "（${request.documentPaths.size} 个）。请在档案设置里开启，" +
                                    "或移除文档后重发。图片不受影响。",
                            ),
                        ),
                    )
                    return@channelFlow
                }
                val ids = uploadDocuments(request, request.documentPaths)
                LogStore.i("OPENAI", "文档上传完成 数量=${ids.size} 端点=${ResponsesApi.filesEndpointOf(effectiveBaseUrl(request))}")
                // 回填必须**按条**做：请求级 documentPaths 与「哪条消息携带它」是两回事。
                // 早先的写法把整份 ids 灌给每条带 documentPaths 的消息，于是 [历史里的旧文档, 本轮文档]
                // 会被拼成 [本轮 id, 本轮 id]——同一份文件在两条消息里各引用一次，模型看到两份。
                // 这里把 ids 按顺序切片：每条消息吃掉自己那一段（多余/不足都由渲染侧报错，不静默截断）。
                var cursor = 0
                request.copy(
                    messages = request.messages.map { m ->
                        val n = m.documentPaths?.size ?: 0
                        if (n == 0) m else {
                            val slice = ids.subList(cursor.coerceAtMost(ids.size), (cursor + n).coerceAtMost(ids.size))
                            cursor += n
                            m.copy(documentFileIds = slice)
                        }
                    },
                )
            }
        val raw = effectiveBaseUrl(effectiveRequest).trim().trimEnd('/')
        // 用户填写的即完整请求地址，原样使用（不做任何路径拼接）。
        // scheme 容错只有**一个方向**：填 https 但服务端只讲明文 HTTP（本地服务）→ 握手失败后回退 http 重试。
        val base = normalizeScheme(raw)
        // ⚠️ 用户填 http 就**只**用 http，不做「先升级 https 试试」的猜测。
        //
        // 旧实现在「http + 公网域名」时会先试 https://，失败再回退 http://。问题在于
        // 「用 https 连一个只会说明文 HTTP 的服务」会抛 `Unable to parse TLS packet header`，
        // 而回退候选只在 `lastUpstreamError == null` 时才会被尝试 —— 这类握手异常恰好
        // 走的是「直接判死」分支，于是根本没回退，用户看到的就是这句 TLS 报错，
        // 而他的 baseUrl 明明填的是 http。用户填的协议是**事实**，不该被猜测覆盖。
        //
        // 反向容错**只给本机/内网**（localhost、回环、私有网段）：那里才常见
        // 「填了 https、服务端只讲明文」；公网域名（含公网裸 IP）不回退，见 openAIEndpointsFor。
        val endpointsRaw = openAIEndpointsFor(base)
        // 端点轮转：上一轮出现过「缓存整单未命中」时，把列表轮转一位再试。
        //
        // 为什么需要：上游是多节点分片缓存，个别节点没有该前缀的副本，请求落到那里
        // 就整单重算（状态码仍是 200，只有 usage.cached_tokens 暴露真相）。
        // 真机实测（session c821c77c）：同一份请求体前后两轮 99.9% → 3% → 99.9%，
        // 这类事件占该会话全部未命中的 64.5%。
        //
        // 轮转的成本是零（同一个主机名换个顺序），收益是不连续踩同一个坑。
        //
        // 标志已在 sendMessage 入口处读入 [rotateEndpoints] 并清零，这里只按它决定顺序 ——
        // 这样「一次 miss 只影响下一次请求」，本轮内的多次重试拿到的仍是同一份顺序。
        val endpoints = if (rotateEndpoints && endpointsRaw.size > 1) {
            endpointsRaw.drop(1) + endpointsRaw.take(1)
        } else {
            endpointsRaw
        }

        // 请求级重试：应对上游间歇不可用（网关 5xx / "Endpoint is unavailable"）。
        // 仅对"上游不可达"类错误重试（指数退避）；参数/认证等致命错误（4xx）不重试。
        // 每次尝试：流式优先，流式失败（拒绝或上游挂）→ 回退非流式保底。
        // 以设置页为准：不再硬编码 3。Agent 运行参数已归一化到 1..20，这里再兜底一次。
        val MAX_ATTEMPTS = config.maxAttempts.coerceIn(1, 20)
        var attempt = 0
        var streamed = false
        var fatalMessage: String? = null
        var lastUpstreamError: String? = null
        // 最近一次带 Retry-After 指示的等待毫秒数，作为退避下界（T1）。
        var lastRetryAfterMs: Long? = null
        // 429 限流时透传给外层的状态码（外层据此复用设置页「限流重试」）。
        var rateLimitCode: Int? = null
        // 当前这次尝试实际发出去的消息（可能因 file_id 失效而重传文档后重建）。
        // 非文档请求时它就是 effectiveRequest，零额外开销：下面的分支只在
        // 「服务端明确说某个 file_id 不存在」时才会替换它。
        var attemptRequest = effectiveRequest
        // 因 file_id 失效而重新上传的次数：只允许一次。
        //
        // 为什么只给一次机会：复用是「乐观」的——缓存里的 id 可能早已被服务端清掉。
        // 这种时候重新上传一次即可恢复；而若重传后仍然报同一个错，问题就不在过期
        // （可能是文件本身被拒、purpose 不对、模型不支持该类型），再传一遍只是白烧流量，
        // 必须把服务端原文交给用户（见 docs/prefix-cache.md ⑧ 的「显式失败回退」）。
        var docRetried = false
        // 上一轮出现过「缓存整单未命中」时置位：下一轮**换端点**，而不是本轮重发。
        //
        // ## 为什么是「下一轮换」而不是「本轮重发」
        //
        // 判定这件事只能在 [StreamOutcome.Ok] 分支做，而 `Ok` 的语义是「流已完整结束、
        // 内容已全部交给上层」。那时 `MessageEvent.Done` 都发出去了，任何重发都会让上层
        // 收到第二份完整内容 —— 上层的 Content 处理是纯追加（见 ChatBridge 的
        // `is MessageEvent.Content ->` 分支），没有防重。
        //
        // 上一版正是「本轮重发 2 次」，只是因为无人察觉 `Ok` 在流末尾，才从未暴露。
        // 真要重发，必须做到「重发前撤回已输出的内容」，而那需要一套 ContentReplace 协议，
        // 代价远大于收益。
        //
        // 最后一次真正发出去的端点：失败文案要照实报「哪个接口、哪个地址」，
        // 不能一律印「chat/completions 失败」（走 Responses 时那句话是假的，
        // 真机上就出现过「日志说 chat/completions 失败、实际请求的是 /responses」的误导）。
        var lastEndpoint: String? = null
        retry@ while (attempt < MAX_ATTEMPTS) {
            attempt++
            var endpointStreamed = false
            // 「本尝试作废、换下一次尝试」的专用出口：用于 file_id 失效后重建请求。
            // 不能复用 continue——它在 for 里只跳到下一个端点，而失效与端点无关。
            retrySlots@ for ((ei, endpoint) in endpoints.withIndex()) {
                lastEndpoint = endpoint
                val first = streamOnce(this, attemptRequest, endpoint, useStream = true)
                // 仅上游间歇不可用（5xx / 网关过载）时回退非流式保底；其余错误保持原样交后续分类。
                val outcome = when (first) {
                    StreamOutcome.RetryWithoutStream -> streamOnce(this, attemptRequest, endpoint, useStream = false)
                    is StreamOutcome.HttpError -> if (classifyHttpError(first.code, first.message) == HttpErrorClass.UPSTREAM)
                        streamOnce(this, attemptRequest, endpoint, useStream = false) else first
                    else -> first
                }
                when (outcome) {
                    is StreamOutcome.Ok -> {
                        // 缓存低命中的「假成功」：状态码 200、内容正常，但前缀基本没被复用。
                        //
                        // 判据三合一：
                        //  · cacheHitTokens >= 0（-1 = 上游没上报，不判）
                        //  · promptTokens >= 50_000（小请求本来就可能全 miss）
                        //  · 命中不到一半（`hit * 2 < prompt`）—— 命中量是块粒度的，
                        //    实测只出现 0 / 1536 / 10240 / 10752，所以「不到一半」等价于「基本没命中」
                        //
                        // ⚠️ 别把判据改回 `cacheHitTokens == 0`：真机那些几乎全 miss 的轮次报的是
                        // 10240（一个块）而不是 0，`== 0` 一次都不会触发（上一版就是这么失效的）。
                        //
                        // ⚠️⚠️ 这里**绝不能重发**。
                        //
                        // 本分支的语义是「流已经完整结束、内容已经全部发给上层」—— `Ok` 只在
                        // [streamOnce] 正常收尾时返回，那时 Done 事件都已经发出去了。此时再
                        // `continue@retrySlots` 会**从头发第二遍**，而上层的 Content 处理是纯追加：
                        //
                        // ```kotlin
                        // is MessageEvent.Content -> {
                        //     val newContent = (existing ?: "") + event.delta   // 没有防重
                        //     StreamTaskManager.updateContent(streamSid, newContent)
                        // }
                        // ```
                        //
                        // 结果是用户看到两份一模一样的回复。上一版就是这么写的（重发 2 次），
                        // 只是因为漏看「Ok 在流末尾」而从未暴露出来 —— 流水里也查不到任何重发记录。
                        //
                        // 正确做法：本轮认了，只记一笔，让**下一轮**换端点。
                        // 换端点由 [forceEndpointRotationOnNextTurn] 承担，不影响本轮已输出的内容。
                        val cacheMiss = outcome.cacheHitTokens >= 0 &&
                            outcome.promptTokens >= 50_000 &&
                            outcome.cacheHitTokens * 2 < outcome.promptTokens
                        if (cacheMiss) {
                            forceEndpointRotationOnNextTurn = true
                            LogStore.w(
                                "CACHE",
                                "本轮缓存整单未命中（prompt=${outcome.promptTokens} " +
                                    "hit=${outcome.cacheHitTokens} rate=" +
                                    String.format(java.util.Locale.US, "%.1f%%",
                                        100.0 * outcome.cacheHitTokens / outcome.promptTokens) +
                                    "）—— 已输出，不重发；下一轮换端点"
                            )
                        }
                        endpointStreamed = true
                        break
                    }
                    is StreamOutcome.HttpError -> when (classifyHttpError(outcome.code, outcome.message)) {
                        HttpErrorClass.FATAL -> {
                            // 先试「file_id 失效」这条专用恢复路径：它是 4xx（因此是 FATAL），
                            // 但重试一次是有意义的——失效的 id 换成新上传的 id 后请求就合法了。
                            // 只有在真的恢复了（重新上传 + 重建请求成功）时才继续循环，
                            // 否则按原样判死，绝不把别的 400 也拖进重试（见 FileIdCache 的 KDoc）。
                            if (!docRetried && FileIdCache.isStaleFileIdError(outcome.message)) {
                                val rebuilt = refreshStaleFileIds(effectiveRequest, outcome.message)
                                if (rebuilt != null) {
                                    docRetried = true
                                    attemptRequest = rebuilt
                                    LogStore.w("OPENAI", "服务端报告 file_id 失效，已重新上传文档并重试一次：${outcome.message.take(160)}")
                                    break@retrySlots
                                }
                            }
                            fatalMessage = outcome.message
                            break@retry
                        }
                        HttpErrorClass.RATE_LIMIT -> {
                            // 429 限流：不在内层用硬编码退避重试，透传状态码给外层复用设置页「限流重试」。
                            rateLimitCode = outcome.code
                            fatalMessage = outcome.message
                            break@retry
                        }
                        HttpErrorClass.UPSTREAM -> {
                            // 服务端明确要求等待且超过上限 → 放弃重试（对齐 dsh maxDelayMs）。
                            if (outcome.retryAfterMs != null && outcome.retryAfterMs > MAX_RETRY_AFTER_MS) {
                                fatalMessage = "服务端要求等待 ${outcome.retryAfterMs / 1000}s（超过 ${MAX_RETRY_AFTER_MS / 1000}s 上限），停止重试：${outcome.message}"
                                break@retry
                            }
                            lastUpstreamError = outcome.message
                            outcome.retryAfterMs?.let { lastRetryAfterMs = maxOf(lastRetryAfterMs ?: 0, it) }
                            if (ei < endpoints.lastIndex) {
                                LogStore.w("OPENAI", "端点不可用（${outcome.code}），尝试下一候选: $endpoint")
                                continue
                            }
                        }
                    }
                    is StreamOutcome.Handshake -> {
                        // ⚠️ 先换候选端点，再把文案摆出来。
                        // 旧实现把「判死 + 弹文案」写在 `lastUpstreamError == null` 分支里，
                        // 而第一跳 https 握手必然失败、lastUpstreamError 必然为空 —— 于是
                        // endpoints 里那个 http:// 回退候选**一次都没被尝试过**，
                        // 用户看到的是「这个地址只支持 http，请把 https 改成 http 后重试」——
                        // 代码自己就能做的事，却要用户手改配置。
                        val hsMsg = outcome.ex.message ?: ""
                        if (ei < endpoints.lastIndex) {
                            LogStore.w("OPENAI", "端点握手失败（$endpoint），尝试下一候选: $hsMsg")
                            continue
                        }
                        fatalMessage = openAIHandshakeErrorMessage(base, endpoints, hsMsg, config.insecureSkipVerify)
                        LogStore.e("OPENAI", "OpenAIClient 异常（endpoint=$endpoint）: $fatalMessage")
                        break@retry
                    }
                    is StreamOutcome.StreamError -> {
                        // 配额耗尽立即放弃；否则按上游瞬时故障逻辑（换端点 / 退避）。
                        if (isQuotaExceeded(outcome.message)) {
                            fatalMessage = outcome.message
                            break@retry
                        }
                        if (isUpstreamUnavailable(0, outcome.message)) {
                            lastUpstreamError = outcome.message
                            if (ei < endpoints.lastIndex) {
                                LogStore.w("OPENAI", "流内上游瞬时故障，尝试下一候选: $endpoint")
                                continue
                            }
                        } else {
                            fatalMessage = outcome.message
                            break@retry
                        }
                    }
                    StreamOutcome.RetryWithoutStream -> Unit
                }
            }
            if (endpointStreamed) { streamed = true; break@retry }
            if (fatalMessage != null) break@retry
            if (attempt < MAX_ATTEMPTS) {
                // 退避 = max(设置页重试间隔, 服务端 Retry-After)。
                //
                // 之前用二次曲线 attempt²*800ms，与设置页「重试间隔(秒)」无关，
                // 用户设 1 秒实际可能等 3.2 秒；现在完全以设置页为准，
                // 只在服务端明确给了 Retry-After 时服从更长的那个。
                val backoffMs = maxOf(config.retryIntervalMs, lastRetryAfterMs ?: 0L)
                LogStore.w("OPENAI", "上游间歇不可用（尝试 $attempt/$MAX_ATTEMPTS），${backoffMs}ms 后重试: ${lastUpstreamError ?: ""}")
                delay(backoffMs)
            }
        }

        // 仅在未成功时统一上报一次错误（避免与 streamOnce 内部错误事件重复）。
        if (!streamed) {
            val err = fatalMessage ?: lastUpstreamError
            // 照实报「哪个接口」：走 Responses 时这里过去也印「chat/completions 失败」，
            // 真机上被当成「同时请求了两个 URL」的证据，排查方向直接跑偏。
            val apiName = if (config.useResponsesApi) "responses" else "chat/completions"
            val where = lastEndpoint?.let { "（端点 $it）" } ?: ""
            if (fatalMessage != null) {
                LogStore.e("OPENAI", "$apiName 失败$where: $err")
                send(MessageEvent.Error(OpenAIException(rateLimitCode ?: -1, err ?: "未知错误")))
            } else {
                LogStore.e("OPENAI", "$apiName 失败$where（上游持续不可用，重试 $MAX_ATTEMPTS 次）: ${err ?: ""}")
                send(MessageEvent.Error(OpenAIException(-1,
                    "请求失败，已重试 $MAX_ATTEMPTS 次仍失败。${err?.let { "（$it）" } ?: ""}" +
                    "建议稍后重试，或在网关侧为该模型配置更稳定的上游。")))
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 规范化 baseUrl 的 scheme：
     *  - 已带 http:// 或 https:// → 原样保留（用户填写的即完整请求地址，原样使用）。
     *  - 仅填了 host:port/path（如 10.0.0.2:11434/v1/chat/completions）→ 默认补 http://，
     *    避免 "unknown protocol" 解析失败。
     */
    private fun normalizeScheme(raw: String): String {
        val s = raw.trim()
        return if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            s
        } else {
            "http://$s"
        }
    }

    /**
     * 判断这次失败是否属于「上游间歇不可用」，可安全重试。
     *
     * ## 为什么改成委托 [TransientFailures]
     *
     * 这里原本自带一份关键词表，与子 Agent 循环、兼容接口各写一份。
     * 三份表的关键词不一致，最典型的一条：**这里没有 `unexpected end of stream`**，
     * 而兼容接口有。于是同一个「连接被提前关闭」，走兼容接口能自愈、走主链路直接报错 ——
     * 用户看到的是「同样的网络抖动，有时好有时坏」。
     *
     * 现在判定只有一处（[TransientFailures]），这里保留方法名与签名，
     * 只是把实现换成委托：调用点不必改，语义也不会再各自漂移。
     */
    private fun isUpstreamUnavailable(code: Int, msg: String): Boolean =
        TransientFailures.isRetryable(msg, code)

    /**
     * 配额/余额耗尽（不可重试，立即放弃）。对齐 dsh error.ts `isQuotaExceededError`：
     * 余额没了还重试只在退避上空耗，且对用户无意义。
     *
     * 与 dsh 一致，优先级高于 429 限流判定（dsh httpErrorCode 先查配额再查 429）。
     * 用小写子串匹配近似 dsh 的"词边界"正则，足够覆盖常见英文文案（insufficient quota /
     * quota exceeded / out of credits / balance depleted …）。
     */
    private fun isQuotaExceeded(detail: String): Boolean {
        val m = detail.lowercase()
        return m.contains("insufficient quota") || m.contains("insufficient balance") || m.contains("insufficient credits")
            || m.contains("quota exceeded") || m.contains("quota exhausted") || m.contains("quota reached")
            || m.contains("usage limit exceeded") || m.contains("usage limit exhausted") || m.contains("usage limit reached")
            || m.contains("exceeded your quota") || m.contains("exceeded the quota") || m.contains("exceeded current quota")
            // OpenAI 官方原文是 "You exceeded your current quota"，与上面几条差一个 current，
            // 漏掉它的后果是：配额耗尽被当成 429 限流 → 进入退避重试 → 余额已空的情况下
            // 白等满retry_max 次才失败。
            || m.contains("exceeded your current quota")
            || m.contains("balance exhausted") || m.contains("balance depleted")
            || m.contains("credits exhausted") || m.contains("credits depleted")
            || m.contains("out of credits") || m.contains("out of budget")
    }

    /** HTTP 错误的最终分类（决定重试策略）。 */
    private enum class HttpErrorClass { FATAL, RATE_LIMIT, UPSTREAM }

    /**
     * 把 HTTP 错误归类：
     *  - [HttpErrorClass.FATAL]       ：4xx 参数/认证、上下文溢出、配额耗尽等，重试无意义。
     *  - [HttpErrorClass.RATE_LIMIT]  ：429 或明确 rate-limit 文案，可重试且应尊重服务端退避（T1）。
     *  - [HttpErrorClass.UPSTREAM]    ：5xx / 网关过载文案，瞬时可重试（换端点 / 退避）。
     *
     * 配额耗尽优先于 429 判定（对齐 dsh httpErrorCode 的次序）。
     */
    private fun classifyHttpError(code: Int, msg: String): HttpErrorClass {
        if (isQuotaExceeded(msg)) return HttpErrorClass.FATAL
        val m = msg.lowercase()
        if (code == 429 || m.contains("rate limit") || m.contains("too many requests")) {
            return HttpErrorClass.RATE_LIMIT
        }
        // ⚠️ 必须排在 isUpstreamUnavailable 之前：网关常把上游 400 包在
        // "Upstream request failed: [invalid_request_error] invalid request"这样的句子里
        // （实测子 Agent 的 fork 上下文回放了 tools 数组里没有定义的 tool_call 就是这个错），
        // 而 isUpstreamUnavailable 按 "upstream request failed" 子串判定 —— 顺序反了会把
        // 一个**确定性**的 400 判成可重试的 UPSTREAM，白等3 次退避（约 15s）后还抛出
        // 「建议在网关侧为该模型配置更稳定的上游」，把排查方向彻底带偏（它其实是请求本身不合法）。
        if (isInvalidRequest(code, m)) return HttpErrorClass.FATAL
        if (isUpstreamUnavailable(code, msg)) return HttpErrorClass.UPSTREAM
        return HttpErrorClass.FATAL
    }

    /**
     * 确定性的请求级错误：重试多少次都是同一个结果，必须立刻失败并把真实原因透出。
     *
     * 判据是错误**类型**（invalid_request_error / unsupported_parameter 等），不是状态码 ——
     * 网关把上游 400 包进 5xx 或自定义文案里是常态，只看 code 会漏。
     */
    private fun isInvalidRequest(code: Int, lowerMsg: String): Boolean {
        if (code == 400 || code == 404 || code == 405 || code == 422) return true
        return lowerMsg.contains("invalid_request_error") ||
            lowerMsg.contains("invalid_request") ||
            lowerMsg.contains("unsupported_parameter") ||
            lowerMsg.contains("unknown parameter") ||
            // 上下文超窗是请求侧的确定性问题，重试只会再超一次
            lowerMsg.contains("context_length_exceeded") ||
            lowerMsg.contains("maximum context length")
    }

    /** Retry-After 上限：服务端要求等待超过该值（默认 60s）时放弃重试（对齐 dsh maxDelayMs）。 */
    private val MAX_RETRY_AFTER_MS = 60_000L

    /**
     * 解析服务端 `Retry-After` 头，对齐 dsh adapter.ts `providerRetryAfterMs`：
     *  - 纯数字 → 秒数；
     *  - HTTP-date（如 `Wed, 21 Oct 2026 07:28:00 GMT`）→ 距现在的毫秒差。
     * 无法解析或 ≤0 时返回 null。
     */
    private fun parseRetryAfter(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val v = value.trim()
        if (v.matches(Regex("^\\d+$"))) {
            val secs = v.toLongOrNull() ?: return null
            return if (secs > 0) secs * 1000 else null
        }
        // HTTP-date（RFC 1123）：EEE, dd MMM yyyy HH:mm:ss z
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US)
        fmt.isLenient = false
        val date = runCatching { fmt.parse(v) }.getOrNull() ?: return null
        val delay = date.time - System.currentTimeMillis()
        return if (delay > 0) delay else null
    }

    /**
     * 把 OpenAI 兼容的 usage 对象映射为 [MessageEvent.Usage]（双轨计量扩展）。
     * 解析顺序：先取 prompt/completion/total，再抽 reasoning_tokens 与 cache hit tokens。
     *
     * **缓存的三个规范位置**（各家写法不同，按顺序取第一个存在的）：
     *  1. `prompt_tokens_details.cached_tokens` —— OpenAI 官方口径；
     *  2. `prompt_cache_hit_tokens` —— DeepSeek 官方口径（其文档明确它表示「缓存命中的输入 token」）；
     *  3. 顶层 `cached_tokens` —— 部分聚合网关直接平铺在这里。
     *
     * 没有 `prompt_cache_miss_tokens` 这一项就不必存：miss = prompt_tokens − hit，
     * 两个来源算出的都是一个数，独立存反而可能和 prompt_tokens 对不上（见 docs/prefix-cache.md ⑤）。
     */
    private fun parseUsage(u: JSONObject): MessageEvent.Usage {
        val prompt = u.optInt("prompt_tokens", -1)
        val completion = u.optInt("completion_tokens", 0)
        val total = u.optInt("total_tokens", if (prompt >= 0) prompt + completion else 0)
        val reasoningTokens = u.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens", -1) ?: -1
        // 三处规范位置依次尝试（见 parseUsage KDoc）：OpenAI 的 details → DeepSeek 的顶层 hit → 网关平铺。
        // 用 -1 而非 0 表示「上游没说」：0 是「真的一 token 都没命中」，两者在观测上含义相反。
        val cacheReadTokens = parseCacheReadTokens(u)
        return MessageEvent.Usage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = total,
            reasoningTokens = reasoningTokens,
            cacheReadTokens = cacheReadTokens
        )
    }

    /**
     * 单次请求（含流式 / 非流式两种响应形态）。通过 [useStream] 控制是否请求 SSE 分片流。
     * 响应形态自动识别：
     *  - 首行以 `{` 开头 → 单条 `chat.completion` JSON（非流式），直接解析。
     *  - 否则按 SSE `data:` 帧解析（流式）。
     * 事件（Thinking/Content/ToolCall/Done/Error）通过 [channel] 实时发出。
     */
    private suspend fun streamOnce(
        channel: SendChannel<MessageEvent>,
        request: LLMRequest,
        baseUrl: String,
        useStream: Boolean
    ): StreamOutcome {
        // 3xx 重定向循环：307/308 保留 POST + body 原样重发到 Location；
        // 301/302/303 同样手动跟随（POST 在部分实现上会转 GET，这里保持 POST 语义）。
        // 最多跟随 5 跳，防止重定向环。
        var currentUrl = baseUrl
        var conn: HttpURLConnection? = null
        var hops = 0
        // 本次请求的 usage 快照（供返回 [StreamOutcome.Ok] 时带上，重试循环据此判缓存未命中）。
        // 只在收到 Usage 事件时写；-1 表示上游没上报。
        var lastPromptTokens = -1
        var lastCacheHitTokens = -1
        // 本次请求所属的 Job：openConnection 的回调不是挂起上下文，取消钩子要在这里挂。
        val callJob = currentCoroutineContext()[Job]
        while (hops < 5) {
            hops++
            conn = try {
                // onCreated 在建连瞬间就注册「取消即断连」：写请求体与等响应头都是阻塞 socket 操作，
                // 钩子晚一步注册，这两段就完全停不下来（用户报的形态）。
                openConnection(request, currentUrl, useStream) { created ->
                    callJob?.invokeOnCompletion { cause ->
                        if (cause is CancellationException) runCatching { created.disconnect() }
                    }
                    // 与会话绑定的第二道断连通道（见 ActiveStreamConnections）。
                    // 上面那条协程钩子在 ChatBridge 里**永远不触发**：整段起流跑在
                    // withContext(NonCancellable) 里，Job 不会完成。停止时只剩这条通道能
                    // 真正断开 socket，否则 readLine() 会一直阻塞到服务端自己收尾。
                    ActiveStreamConnections.register(request.config.sessionId, created)
                }
            } catch (e: Exception) {
                return StreamOutcome.Handshake(e)
            }

            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                runCatching { conn.disconnect() }
                return StreamOutcome.Handshake(e)
            }
            if (code in 300..399 && code != 304) {
                // 重定向：取 Location，解析为完整 URL（相对路径拼接当前 origin），重开连接
                val loc = conn.getHeaderField("Location")
                runCatching { conn.disconnect() }
                ActiveStreamConnections.unregister(request.config.sessionId, conn)
                if (loc.isNullOrBlank()) {
                    return StreamOutcome.HttpError(code, "HTTP $code 重定向缺少 Location")
                }
                val next = try {
                    URL(URL(currentUrl), loc).toString()
                } catch (e: Exception) {
                    return StreamOutcome.HttpError(code, "HTTP $code 重定向 Location 无效: $loc")
                }
                LogStore.w("OPENAI", "HTTP $code 重定向: $currentUrl → $next")
                if (next == currentUrl) return StreamOutcome.HttpError(code, "HTTP $code 重定向环: $currentUrl")
                currentUrl = next
                continue
            }
            if (code !in 200..299) {
                if (code == -1) {
                    // 无可读 HTTP 状态码（多为握手 / 连接失败），交给上层回退逻辑。
                    runCatching { conn.disconnect() }
                    return StreamOutcome.Handshake(IOException("responseCode = -1"))
                }
                if (useStream && code in STREAM_UNSUPPORTED_CODES) {
                    // 服务端拒绝流式参数（如 400），上层会改用非流式重试。
                    runCatching { conn.disconnect() }
                    return StreamOutcome.RetryWithoutStream
                }
                val retryAfterHeader = conn.getHeaderField("Retry-After")
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                conn.disconnect()
                val msg = parseErrorMessage(err) ?: "HTTP $code"
                // 运行时降级：服务端不认 reasoning_effort 的取值（典型是 none）→ 置位并重试。
                // 复用 RetryWithoutStream：上层收到后会立刻用「不带该字段」的请求体重发一次
                //（effortNoneRejected 已置位，openConnection 里就不会再发它），
                // 于是这一轮照样拿得到回复，而不是整轮对话直接失败。
                // 注意：百炼/Qwen、硅基流动的关思考走顶层 enable_thinking=false，不发 reasoning_effort，
                // 因此这条降级只对「真发了 reasoning_effort」的端点生效，不会误伤它们。
                if (code in 400..499 && effortFallbackStage < 2 &&
                    ReasoningEffort.isUnsupportedEffortError(msg)
                ) {
                    effortFallbackStage++
                    LogStore.w(
                        "OPENAI",
                        "服务端不接受当前思考字段（第 ${effortFallbackStage - 1} 级写法），" +
                            "降级到第 $effortFallbackStage 级后重试: $msg",
                    )
                    return StreamOutcome.RetryWithoutStream
                }
                return StreamOutcome.HttpError(code, msg, parseRetryAfter(retryAfterHeader))
            }
            // 2xx：跳出重定向循环，继续读取响应体
            break
        }
        if (conn == null) {
            // 5 跳全部是重定向仍未拿到 2xx
            return StreamOutcome.HttpError(307, "重定向次数过多（5 跳）: $currentUrl")
        }

        // ── 取消即断连 ──
        // 钩子已在 openConnection 的 onCreated 里注册（建连瞬间，早于写 body 与等响应头）。
        // 下面所有 reader.readLine() 都是**阻塞 socket 读**：Job.cancel() 只把协程标记为 cancelled，
        // 不会中断阻塞中的线程，断开底层 socket 才能让它立刻抛 SocketException，
        // 及时冒泡到 streamLLM 的 catch(isStopping) 分支发 stopped 收尾。
        // conn 是 var（重定向循环里被反复重新赋值），需 val 副本才能 smart cast。
        val activeConn = conn

        // ⚠️ 读首行必须在 try 里：inputStream 第一次 read 才会走自动解压层
        // （Android 内置 OkHttp 的 GzipSource.consumeHeader 要读 10 字节 gzip 头），
        // 而「对端声明了 Content-Encoding: gzip、却在 body 传完前关连接」抛出的是**无 message 的
        // 裸 EOFException**（栈帧停在 RealBufferedSource.require:65）。
        // 旧实现的 try 只从下面的 SSE 循环才开始 —— 这个异常原样冒泡出 streamOnce，
        // 绕过了「连接中断 → StreamError → 可重试」的判定，一层重试都不走，
        // 界面上只剩「请求失败（EOFException，位置 RealBufferedSource.java:65）」。
        // 声明为非空 val：try 里只有赋值成功才会走到下面的使用点，
        // 而所有异常分支都 return/throw 了（Kotlin 的 definite assignment 分析认可）。
        val reader: BufferedReader
        // 读取首个非空行用于判定响应形态（单条 JSON vs SSE data: 帧）
        var firstLine: String? = null
        try {
            reader = activeConn.inputStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                // 断连之外的第二道保险：确保取消后不再进入下一次阻塞读。
                currentCoroutineContext().ensureActive()
                val r = reader.readLine() ?: break
                if (r.isNotBlank()) { firstLine = r; break }
            }
        } catch (e: CancellationException) {
            // 停止生成：原样上抛，由 streamLLM 的 isStopping 分支发 stopped 收尾。
            runCatching { activeConn.disconnect() }
            throw e
        } catch (e: Exception) {
            runCatching { activeConn.disconnect() }
            LogStore.e(
                "OPENAI",
                "读取响应首行失败: type=" + e.javaClass.simpleName +
                    " | msg=" + (e.message ?: "无") +
                    " | at=" + (e.stackTrace.firstOrNull()
                        ?.let { it.className + "." + it.methodName + ":" + it.lineNumber } ?: "?"),
            )
            // 归入「传输中断」而不是当场判死：交上层换端点 / 退避重试。
            return StreamOutcome.StreamError(
                "连接中断：服务端在响应完成前关闭了连接（" + e.javaClass.simpleName + "）",
            )
        }
        if (firstLine == null) {
            runCatching { conn.disconnect() }
            // 同理：对端连一行都没回就关连接，属传输中断。
            // 旧实现发完 Error 就 return Ok —— 上层当成成功直接 break，一次都不重试。
            return StreamOutcome.StreamError(
                "连接中断：服务端未返回任何内容就关闭了连接（检查模型名 / baseUrl / 认证）",
            )
        }

        val toolAccum = LinkedHashMap<Int, ToolCallAccum>()
        var thinkingBuf = StringBuilder()
        var contentBuf = StringBuilder()
        // 小米 mimo 开思考时会把思考**同时**写进 reasoning 字段和 content 正文
        //（content 形如 `<think>…</think>\n52`），不剥就显示两遍。见 [ThinkLeakFilter]。
        // 其余端点不需要：商汤等已改为 reasoning:{effort:none}，正文本身干净。
        val thinkLeak =
            if (ReasoningEffort.classify(baseUrl, request.config.model) == ReasoningEffort.Endpoint.MIMO)
                ThinkLeakFilter() else null
        // 流终止原因：stop=正常完成；length=服务端因 max_tokens 上限截断（思考+正文合计超限）。
        var finishReason: String? = null

        // ── Responses API：事件形状与 Chat Completions 完全不同，整体交给专用消费函数 ──
        // 在这里分叉而不是复制一份 streamOnce：3xx 跟随时仍按原样把 baseUrl 交过来，
        // 端点推导在 openConnection 里已按开关处理，这里只关心「怎么读这段响应」。
        if (config.useResponsesApi) {
            val outcome = consumeResponsesStream(channel, reader, activeConn, firstLine)
            runCatching { reader.close() }
            runCatching { activeConn.disconnect() }
            return outcome
        }

        // ── 非流式：整段作为单个 chat.completion JSON 解析 ──
        if (firstLine.trim().startsWith("{")) {
            val buf = StringBuilder(firstLine)
            var l = reader.readLine()
            while (l != null) {
                // 非流式回退路径（服务端返回 400/405/406/415/426/501 时走这里，见
                // STREAM_UNSUPPORTED_CODES）整段读完才发事件，循环体内没有任何挂起点——
                // 不加这行，「停止」在这条路径上彻底失效（非等整个 body 收完或 300s 超时）。
                currentCoroutineContext().ensureActive()
                buf.append(l); l = reader.readLine()
            }
            // 抓取原始响应（非流式：整段单条 JSON）—Token 看板明细「响应」块用
            rawCapture?.onResponseChunk(buf.toString())
            runCatching { emitSingleCompletion(channel, buf.toString(), toolAccum, thinkingBuf, contentBuf, thinkLeak) }
                .onFailure {
                    LogStore.e("OPENAI", "非流式响应解析失败: ${it.message}")
                    channel.send(MessageEvent.Error(OpenAIException(-1, "非流式响应解析失败: ${it.message}")))
                }
            // 非流式分支的 usage 由 emitSingleCompletion 发出，它拿不到外层的局部变量，
            // 这里自己从响应体摘一次（同一个 usage 对象，幂等）。
            runCatching {
                val u = JSONObject(buf.toString()).optJSONObject("usage")
                if (u != null && u.optInt("prompt_tokens", -1) >= 0) {
                    val usage = parseUsage(u)
                    lastPromptTokens = usage.promptTokens
                    lastCacheHitTokens = usage.cacheReadTokens
                }
            }
            runCatching { reader.close() }
            runCatching { conn.disconnect() }
            return StreamOutcome.Ok(lastPromptTokens, lastCacheHitTokens)
        }

        // ── 流式 SSE 解析（首行已是 data: 帧，直接接入循环）──
        val stream = reader
        var anyChunk = false
        try {
            var line = firstLine
            while (line != null) {
                // 取消检查点：两次阻塞读之间唯一能观察到 cancel 的挂起点。
                // 抛出后由下方 catch (CancellationException) 原样上抛（见该分支注释）。
                currentCoroutineContext().ensureActive()
                val trimmed = line.trim()
                if (trimmed.isEmpty()) {
                    line = stream.readLine()
                    continue
                }
                // SSE 注释行（心跳 ': ...'）忽略
                if (trimmed.startsWith(":")) {
                    line = stream.readLine()
                    continue
                }
                val data = when {
                    trimmed.startsWith("data:") -> trimmed.substring(5).trim()
                    // 非 data: 前缀的行（如 event:）忽略
                    else -> { line = stream.readLine(); continue }
                }
                if (data == "[DONE]") {
                    line = stream.readLine()
                    continue
                }
                if (data.isBlank()) { line = stream.readLine(); continue }

                val obj = runCatching { JSONObject(data) }.getOrNull()
                if (obj == null) {
                    LogStore.w("OPENAI", "跳过无法解析的 SSE 数据帧: ${data.take(200)}")
                    line = stream.readLine()
                    continue
                }
                anyChunk = true
                // 抓取原始响应帧（Token 看板明细「响应」块用）；error 帧也是合法 JSON，一并记录。
                rawCapture?.onResponseChunk(data)

                // 业务错误帧（部分服务在 200 内返回 error 字段）。
                //
                // 关键：网关会把**上游瞬时故障**包成 HTTP 200 + SSE error 帧返回
                // （实测：`Streaming response failed: [502] Upstream error from Nvidia:
                // Service temporarily overloaded`，8 次请求撞到 3 次）。
                // 若照旧「发 Error 事件 + continue」，本次 streamOnce 走到末尾仍返回 Ok，
                // 上层重试循环会当成成功直接 break —— 瞬时故障一次都不重试，
                // 用户侧表现就是「聊天窗口请求失败」而工具请求（另走一轮运气）却是好的。
                //
                // 因此按消息判定分流：
                //  - 瞬时故障（502/503/504/overloaded/unavailable…）→ 中止消费，交还可重试 outcome；
                //  - 认证 / 参数类致命错误 → 立即上报，不浪费重试次数与退避等待。
                if (obj.has("error")) {
                    val msg = parseErrorMessage(obj.toString()) ?: "服务返回 error 帧"
                    // 只有「还没吐出任何内容」时才允许重试：一旦已下发过正文/思考/工具调用，
                    // 重跑一轮会把同样的内容再发一遍，UI 出现重复吐字，比报错更糟。
                    val nothingEmitted = contentBuf.isEmpty() && thinkingBuf.isEmpty() && toolAccum.isEmpty()
                    if (nothingEmitted && isUpstreamUnavailable(0, msg)) {
                        LogStore.w("OPENAI", "流内上游瞬时故障（尚无输出），转为可重试: ${msg.take(160)}")
                        return StreamOutcome.StreamError(msg)
                    }
                    channel.send(MessageEvent.Error(OpenAIException(-1, msg)))
                    line = stream.readLine()
                    continue
                }

                // 真实 token 用量（route-priced）：带 usage 的帧通常同时是最后一帧且 choices 为空数组，
                // 因此必须在 choices 判空**之前**解析，否则会被当成空帧整个丢掉。
                // 对齐 deepseek-harness token-meter：用 provider 回传值校准本地启发式估算。
                obj.optJSONObject("usage")?.let { u ->
                    val prompt = u.optInt("prompt_tokens", -1)
                    if (prompt >= 0) {
                        val usage = parseUsage(u)
                        // 记一份到本次请求的局部快照：重试循环要判「这次 Ok 是不是缓存整单未命中」。
                        lastPromptTokens = usage.promptTokens
                        lastCacheHitTokens = usage.cacheReadTokens
                        channel.send(usage)
                    }
                }

                val choices = obj.optJSONArray("choices")
                if (choices == null) {
                    // 无 choices（如 usage 帧）直接跳过
                    line = stream.readLine()
                    continue
                }
                for (i in 0 until choices.length()) {
                    val ch = choices.optJSONObject(i) ?: continue
                    // finish_reason 出现在 choices[i] 层（非 delta）：length=max_tokens 截断，stop=正常
                    ch.optString("finish_reason").takeIf { it.isNotEmpty() }?.let { finishReason = it }
                    val delta = ch.optJSONObject("delta") ?: continue

                    // 思考过程：DeepSeek 系用 reasoning_content；OpenRouter 系用 reasoning
                    // （另附 reasoning_details 数组，内容相同，取其一即可）。
                    // 注意：分阶段输出时另一字段的值为 JSON null
                    //（如推理阶段 content=null、回复阶段 reasoning 字段=null）。
                    // 必须用 opt() 判断是否真实存在且非 null，避免 optString 把 null 当成
                    // 字面字符串 "null" 误发给用户（文档确认的流式标准设计）。
                    val rcRaw = delta.opt("reasoning_content")
                    val rRaw = delta.opt("reasoning")
                    val reasoningRaw = if (rcRaw is String) rcRaw else if (rRaw is String) rRaw else null
                    val reasoning = if (reasoningRaw is String) reasoningRaw else ""
                    if (reasoning.isNotEmpty()) {
                        thinkingBuf.append(reasoning)
                        channel.send(MessageEvent.Thinking(reasoning))
                    }

                    // 正式回复增量（同样需排除 JSON null）
                    val contentRaw = delta.opt("content")
                    val content = if (contentRaw is String) contentRaw else ""
                    if (content.isNotEmpty()) {
                        // mimo 开思考时正文夹带 <think>…</think>，剥掉再发（见 [ThinkLeakFilter]）。
                        val visible = thinkLeak?.feed(content) ?: content
                        if (visible.isNotEmpty()) {
                            contentBuf.append(visible)
                            channel.send(MessageEvent.Content(visible))
                        }
                    }

                    // 工具调用（按 index 分片流式到达，需累积）
                    val tcs = delta.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(j) ?: continue
                            val idx = tc.optInt("index", 0)
                            val acc = toolAccum.getOrPut(idx) { ToolCallAccum() }
                            // 关键：部分网关（如 SenseNova）在 arguments 增量帧里会把 id/type/name
                            // 字段保留但置为空串 ""，因此必须「非空才覆盖」，否则会把首帧已解析出的
                            // 真实 name 覆盖成空串，导致 emitToolCalls 因 name 为空而 skip 整个调用。
                            // 官方 OpenAI 通常直接省略这些字段（不存在），故 has() 判定不会误覆盖；
                            // SenseNova 多发空串字段才暴露此问题。
                            tc.optString("id", "").takeIf { it.isNotEmpty() }?.let { acc.id = it }
                            tc.optString("type", "").takeIf { it.isNotEmpty() }?.let { acc.type = it }
                            val fn = tc.optJSONObject("function")
                            if (fn != null) {
                                fn.optString("name", "").takeIf { it.isNotEmpty() }?.let { acc.name = it }
                                acc.arguments.append(fn.optString("arguments", ""))
                            }
                        }
                    }
                }
                line = stream.readLine()
            }
        } catch (e: CancellationException) {
            // 停止生成（取消 collect 协程）触发：原样上抛，让 finally 关闭 SSE 连接，
            // 取消信号再冒泡到 streamLLM 的 catch(isStopping) 分支发 "stopped" 收尾。
            // 切勿吞掉取消，也勿向已关闭的 channel 发 Error（那只会在 send 时再次抛 CancellationException）。
            throw e
        } catch (e: Exception) {
            val detail = buildList {
                add("type=${e.javaClass.simpleName}")
                e.message?.let { add("msg=$it") }
                e.stackTrace.firstOrNull()?.let { add("at=${it.className}.${it.methodName}:${it.lineNumber}") }
            }.joinToString(" | ")
            LogStore.e("OPENAI", "OpenAIClient 异常: $detail")
            if (contentBuf.isEmpty() && thinkingBuf.isEmpty() && toolAccum.isEmpty()) {
                // 尚未吐出任何内容（口径同下方 SSE error 帧分支的 nothingEmitted）→ 重试
                // 不会重复输出已发送的 delta，可安全重试。
                // ⚠️ 这里绝不能返回 Ok：Ok 会让 sendMessage 的重试循环把本轮当成成功
                // （endpointStreamed=true）直接 break —— 传输中断一次都不会重试，用户只看到
                // 一条裸 EOFException，且下面的「未成功统一上报」也不会触发。
                //
                // 成因判定：EOFException 无 message（日志里缺 msg= 段即为此特征），由
                // okio RealBufferedSource.require 抛出。Android 框架 OkHttp（com.android.okhttp）
                // 里调用 require 的只有自动解压层：GzipSource.consumeHeader() 读 10 字节 gzip
                // 头、BrotliSource 读压缩字节 —— 即对端声明了 Content-Encoding: gzip/br 后在
                // 响应体传完前关闭连接（网关空闲超时 / 上游崩溃 / LB 重置）。
                //   - readTimeout 超时会抛 SocketTimeoutException，故此处必为「对端提前关连接」
                //     而非「客户端等超时」；
                //   - 分块传输截断可排除：ChunkedSource.readChunkLength 用 readByte + 自行
                //     throw EOFException，栈帧会停在 ChunkedSource 而非 RealBufferedSource.require。
                return StreamOutcome.StreamError(
                    "连接中断：服务端在响应完成前关闭了连接（${e.javaClass.simpleName}）"
                )
            }
            // 已交付部分内容：重试会重放已发送的 delta（ChatBridge 把 content 追加进
            // StreamTaskManager.lastContent 并逐段 emit 给前端），表现为回复文本重复，
            // 故接受部分结果。
            //
            // ⚠️ 但**不能**只发一条 Error 了事。旧实现发完 Error 就 return Ok，而 ChatBridge
            // 收到 Error 只发前端 error、**不发 Done** —— 于是这一轮既没有 Done 的定稿落盘，
            // 也没有工具续聊：用户看到的是「正文吐了一半 + 一条红色报错」，这段半截回复
            // 切走再回来就没了，后续追问也缺上下文。
            //
            // 正确做法：把已收到的内容当作本轮结果**正常收尾**（与用户点停止时的定稿同语义），
            // 在正文末尾追加一条可读的说明，再发 Done。这样：
            //   - 半截正文进历史、进上下文；
            //   - 前端走 done 分支正常收尾，不会因为 error 把气泡标红并清掉 currentAi；
            //   - 本轮没有工具调用（有的话早该续聊了），Done 不会触发多余的续聊请求。
            LogStore.w(
                "OPENAI",
                "响应中途中断，按已收到内容收尾: content=${contentBuf.length} thinking=${thinkingBuf.length} " +
                    "toolCalls=${toolAccum.size} cause=${e.javaClass.simpleName}",
            )
            val partialNote =
                "\n\n> ⚠️ 回复在传输中途被中断（${e.message ?: e.javaClass.simpleName}），以上是已收到的部分内容。" +
                    "\n> 可重发一次，或让我接着上次的进度继续。"
            channel.send(MessageEvent.Done(thinkingBuf.toString(), contentBuf.toString() + partialNote, false))
            return StreamOutcome.Ok()
        } finally {
            runCatching { stream.close() }
            runCatching { conn.disconnect() }
            ActiveStreamConnections.unregister(request.config.sessionId, conn)
        }

        if (!anyChunk) {
            channel.send(MessageEvent.Error(OpenAIException(-1, "服务未返回任何内容（检查模型名 / baseUrl / 认证）")))
            return StreamOutcome.Ok()
        }

        // 流结束：把 [ThinkLeakFilter] 还扣着的内容吐出来（模型没夹带思考时它只是普通文字）。
        thinkLeak?.finish()?.takeIf { it.isNotEmpty() }?.let { tail ->
            contentBuf.append(tail)
            channel.send(MessageEvent.Content(tail))
        }
        val droppedCalls = emitToolCalls(channel, toolAccum, finishReason)
        val truncated = finishReason == "length"
        LogStore.i("OPENAI", "流结束, thinking=${thinkingBuf.length} content=${contentBuf.length} toolCalls=${toolAccum.size} droppedTruncated=$droppedCalls finish_reason=${finishReason ?: "?"}")
        // 思考+正文合计被 max_tokens 截断时，把提示并入 content，避免用户看到静默空白；
        // 工具调用参数被截断时同理（emitToolCalls 已跳过残缺调用），优先给出更具体的提示。
        val finalContent = contentBuf.toString()
        val annotatedContent = when {
            droppedCalls > 0 ->
                (if (finalContent.isEmpty()) "" else finalContent + "\n\n") +
                    "> ⚠️ $droppedCalls 个工具调用的参数因超过 max_tokens 输出上限被截断，已跳过执行。\n" +
                    "> 可在设置中调大 max_tokens 后重试，或拆分任务减少单次输出量。"
            truncated -> annotateTruncatedContent(finalContent, thinkingBuf.toString(), "max_tokens")
            else -> finalContent
        }
        // 即使存在工具调用也发 Done —— 上层 handleDone 会检测到 pendingToolJobs 并自动续聊
        channel.send(MessageEvent.Done(thinkingBuf.toString(), annotatedContent, truncated))
        // 把本次 usage 一起带出去：重试循环据此判「这次 Ok 其实是缓存整单未命中」。
        return StreamOutcome.Ok(lastPromptTokens, lastCacheHitTokens)
    }

    /** 解析单条（非流式）chat.completion 响应并发出事件。 */
    private suspend fun emitSingleCompletion(
        channel: SendChannel<MessageEvent>,
        json: String,
        toolAccum: LinkedHashMap<Int, ToolCallAccum>,
        thinkingBuf: StringBuilder,
        contentBuf: StringBuilder,
        thinkLeak: ThinkLeakFilter? = null
    ) {
        val obj = JSONObject(json)
        // 业务错误帧（部分服务在 200 内返回 error 字段）
        if (obj.has("error")) {
            val msg = parseErrorMessage(obj.toString()) ?: "服务返回 error 帧"
            channel.send(MessageEvent.Error(OpenAIException(-1, msg)))
            return
        }
        val choices = obj.optJSONArray("choices") ?: throw IOException("响应缺少 choices 字段")
        // 真实 token 用量（route-priced），语义同流式路径；先于内容事件发出，
        // 让上层在收到 Done 之前就完成启发式估算的校准。
        obj.optJSONObject("usage")?.let { u ->
            val prompt = u.optInt("prompt_tokens", -1)
            if (prompt >= 0) {
                channel.send(parseUsage(u))
            }
        }
        val ch = choices.optJSONObject(0) ?: throw IOException("choices[0] 缺失")
        // finish_reason：length=服务端因 max_tokens 上限截断（与流式路径同一判定）
        val finishReason = (ch.opt("finish_reason") as? String)?.takeIf { it.isNotEmpty() }
        // 非流式下内容在 message 而非 delta
        val message = ch.optJSONObject("message") ?: throw IOException("message 字段缺失")
        // 排除 JSON null：DeepSeek 等模型在分阶段输出时另一字段为 null，
        // optString 会把 null 当成字面 "null" 字符串。
        // 思考过程逐级回退：DeepSeek 系 reasoning_content；OpenRouter 系 reasoning /
        // reasoning_details[{type:"reasoning.text", text}]。
        val reasoning = listOf(
            if (message.isNull("reasoning_content")) "" else message.optString("reasoning_content", ""),
            if (message.isNull("reasoning")) "" else message.optString("reasoning", ""),
            message.optJSONArray("reasoning_details")?.let { arr ->
                buildString {
                    for (i in 0 until arr.length()) {
                        append(arr.optJSONObject(i)?.optString("text", "") ?: "")
                    }
                }
            } ?: ""
        ).firstOrNull { it.isNotEmpty() } ?: ""
        val content = if (message.isNull("content")) "" else message.optString("content", "")
        if (reasoning.isNotEmpty()) {
            thinkingBuf.append(reasoning)
            channel.send(MessageEvent.Thinking(reasoning))
        }
        // mimo 开思考时正文夹带 <think>…</think>，剥掉再发（见 [ThinkLeakFilter]）。
        val visibleContent = (thinkLeak?.feed(content) ?: content) + (thinkLeak?.finish() ?: "")
        if (visibleContent.isNotEmpty()) {
            contentBuf.append(visibleContent)
            channel.send(MessageEvent.Content(visibleContent))
        }
        // 工具调用（非流式为完整对象，无需分片累积）
        val tcs = message.optJSONArray("tool_calls")
        if (tcs != null) {
            for (j in 0 until tcs.length()) {
                val tc = tcs.optJSONObject(j) ?: continue
                val idx = tc.optInt("index", 0)
                val acc = toolAccum.getOrPut(idx) { ToolCallAccum() }
                if (tc.has("id")) acc.id = tc.optString("id", "")
                if (tc.has("type")) acc.type = tc.optString("type", "function")
                val fn = tc.optJSONObject("function")
                if (fn != null) {
                    if (fn.has("name")) acc.name = fn.optString("name", "")
                    acc.arguments.append(fn.optString("arguments", ""))
                }
            }
        }
        emitToolCalls(channel, toolAccum, finishReason)
        val truncatedNonStream = finishReason == "length"
        val nonStreamContent = contentBuf.toString()
        channel.send(
            MessageEvent.Done(
                thinkingBuf.toString(),
                if (truncatedNonStream) {
                    annotateTruncatedContent(nonStreamContent, thinkingBuf.toString(), "max_tokens")
                } else {
                    nonStreamContent
                },
                truncatedNonStream
            )
        )
    }

    /**
     * 发出累积的完整工具调用。
     *
     * @param finishReason 流终止原因；为 "length" 时说明输出被 max_tokens 截断，
     *   此时累积到的 arguments 很可能是半截 JSON——直接下发会进入工具链路并触发
     *   「工具参数解析失败」自愈重试（浪费一轮对话且大概率再次失败），故跳过执行，
     *   返回丢弃数由调用方并入正文提示模型/用户。
     * @return 因截断且参数残缺而被丢弃的工具调用数量。
     */
    private suspend fun emitToolCalls(
        channel: SendChannel<MessageEvent>,
        toolAccum: LinkedHashMap<Int, ToolCallAccum>,
        finishReason: String?
    ): Int {
        var dropped = 0
        for ((_, acc) in toolAccum) {
            if (acc.name.isEmpty()) continue
            val id = acc.id.ifEmpty { "call_${UUID.randomUUID()}" }
            if (finishReason == "length") {
                val argsComplete = runCatching { parseToolArguments(acc.arguments.toString().ifBlank { "{}" }) }.isSuccess
                if (!argsComplete) {
                    dropped++
                    LogStore.w("OPENAI", "工具调用因 max_tokens 截断且参数残缺，已跳过: id=$id name=${acc.name} args=${acc.arguments.length}字符")
                    continue
                }
            }
            LogStore.i("OPENAI", "工具调用: id=$id name=${acc.name} args=${acc.arguments.length}字符")
            channel.send(MessageEvent.ToolCall(id, acc.name, acc.arguments.toString()))
        }
        return dropped
    }

    /**
     * 打开并写入连接。[baseUrl] 为用户填写的完整请求地址（原样使用）；[useStream] 决定是否请求 SSE 分片流。
     *
     * @param onCreated 连接刚建好、**任何阻塞动作之前**回调（用于挂「取消即断连」钩子）。
     *   必须这么早：写请求体（几百 KB 的上下文）本身是阻塞 socket 写，等拿到响应头再注册就晚了 ——
     *   用户在「请求已发出但还没上传完」时点停止，取消信号传不进来，协程仍在阻塞写/读里，
     *   isBusy 迟迟不复位，再发就被「上一条消息尚未完成」挡回。
     */
    /**
     * 消费 Responses API 的响应（SSE 或整段 JSON），翻译成与 Chat Completions 同形的 [MessageEvent]。
     *
     * 为什么单独一个函数：Responses 的 SSE 是**语义化事件**（response.output_text.delta /
     * response.function_call_arguments.delta / response.completed …），与 chat.completion.chunk
     * 的 `choices[].delta` 没有共同结构。硬塞进原循环会让两边都变得难读；
     * 解析规则本身放在 [ResponsesApi.StreamParser]（纯函数、可单测），这里只管 IO 与转发。
     */
    private suspend fun consumeResponsesStream(
        channel: SendChannel<MessageEvent>,
        reader: BufferedReader,
        conn: HttpURLConnection,
        firstLine: String,
    ): StreamOutcome {
        val parser = ResponsesApi.StreamParser()
        var errorText: String? = null

        suspend fun dispatch(events: List<MessageEvent>) {
            for (ev in events) {
                if (ev is MessageEvent.Error) {
                    val msg = (ev.throwable as? OpenAIException)?.message ?: ev.throwable.message
                    if (errorText == null) errorText = msg ?: "Responses API 错误"
                }
                channel.send(ev)
            }
        }

        // ── 非流式：整段一条 JSON ──
        if (firstLine.trim().startsWith("{")) {
            val buf = StringBuilder(firstLine)
            var l = reader.readLine()
            while (l != null) {
                // 与 Chat Completions 的非流式路径同理：这里没有挂起点，
                // 不主动检查取消，「停止」在这条路上会失效到整个 body 读完。
                currentCoroutineContext().ensureActive()
                buf.append(l)
                l = reader.readLine()
            }
            rawCapture?.onResponseChunk(buf.toString())
            val root = runCatching { JSONObject(buf.toString()) }.getOrNull()
                ?: run {
                    channel.send(MessageEvent.Error(OpenAIException(-1, "Responses 响应解析失败")))
                    return StreamOutcome.Ok()
                }
            // 顶层 {"error":{...}} 是 Responses 的错误形状（HTTP 200 也可能出现）。
            val topError = root.optJSONObject("error")
            if (topError != null) {
                val msg = topError.optString("message").ifBlank { "Responses API 返回错误" }
                channel.send(MessageEvent.Error(OpenAIException(0, msg)))
                return StreamOutcome.StreamError(msg)
            }
            runCatching { dispatch(parser.feedNonStream(root)) }
                .onFailure { LogStore.e("RESP", "非流式响应解析失败: " + it.message) }
            channel.send(parser.finish())
            return StreamOutcome.Ok()
        }

        // ── 流式 SSE ──
        // 与 Chat Completions 的差别：SSE 的 `event:` 行只是重复 data 里的 type，
        // 因此只按空行切帧、直接解析 data JSON，不维护 event 名状态。
        val dataBuf = StringBuilder()
        var line: String? = firstLine
        var anyChunk = false
        while (true) {
            // 每帧都检查取消：readLine 是阻塞读，取消后靠 disconnect 让它抛 SocketException。
            currentCoroutineContext().ensureActive()
            val raw = line ?: reader.readLine() ?: break
            line = null
            if (raw.isEmpty()) {
                // 空行 = 一帧结束
                if (dataBuf.isNotEmpty()) {
                    val payload = dataBuf.toString()
                    dataBuf.setLength(0)
                    if (payload != "[DONE]") {
                        rawCapture?.onResponseChunk(payload)
                        val json = runCatching { JSONObject(payload) }.getOrNull()
                        if (json != null) {
                            anyChunk = true
                            runCatching { dispatch(parser.feed(json)) }
                                .onFailure { LogStore.w("RESP", "事件解析失败（已忽略）: " + it.message) }
                        }
                    }
                }
                if (parser.terminal) break
                continue
            }
            if (raw.startsWith("data:")) {
                dataBuf.append(raw.removePrefix("data:").trim())
            }
            // event: / id: / 注释行（:）一律忽略：type 就在 data JSON 里。
        }

        if (!anyChunk && parser.terminal.not()) {
            channel.send(MessageEvent.Error(OpenAIException(-1, "Responses 流未返回任何事件")))
            return StreamOutcome.Ok()
        }
        // 正常收尾：Done 携带本轮累积的思考与正文（与 Chat Completions 路径同语义）。
        channel.send(parser.finish())
        return if (errorText != null) StreamOutcome.StreamError(errorText) else StreamOutcome.Ok()
    }
    private fun openConnection(
        request: LLMRequest,
        baseUrl: String,
        useStream: Boolean,
        onCreated: ((HttpURLConnection) -> Unit)? = null,
    ): HttpURLConnection {
        // 兼容 OpenAI SDK 习惯：baseUrl 通常填 ".../v1"（网关根），此处自动补 /chat/completions；
        // 若已是完整端点（以 /chat/completions 结尾）则不重复拼接。既允许填完整路径，也允许只填网关根。
        var url = baseUrl.trimEnd('/')
        if (config.useResponsesApi) {
            // Responses API：/v1 → /v1/responses；已填 /chat/completions 的档案也能自动改正，
            // 用户不必为了打开开关再回去改 URL。
            url = ResponsesApi.endpointOf(url)
        } else if (!url.endsWith("/chat/completions")) {
            url = "$url/chat/completions"
        }
        val conn = URL(url).openConnection() as HttpURLConnection
        // 取消即断连：先挂钩，再做下面任何阻塞动作（写 body / 等响应头）。
        onCreated?.invoke(conn)
        // 关闭自动重定向：307/308 在 Android 上默认不跟随（保留 POST 方法体），
        // 301/302/303 的跟随行为也因实现而异。统一由 streamOnce 手动按 Location 重试，
        // 保证跨端点、跨协议的 3xx 都能正确处理。
        conn.instanceFollowRedirects = false
        // 跳过证书校验：仅作用于本连接，不影响全局默认 SSL（其他 https 请求仍走正常校验）。
        if (config.insecureSkipVerify && conn is HttpsURLConnection) {
            conn.sslSocketFactory = INSECURE_SOCKET_FACTORY
            conn.hostnameVerifier = INSECURE_HOSTNAME_VERIFIER
        }
        conn.requestMethod = "POST"
        conn.connectTimeout = 15_000
        conn.readTimeout = config.readTimeoutMs
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", if (useStream) "text/event-stream" else "application/json")
        conn.setRequestProperty("User-Agent", "mcp/1.0")
        // OpenCode Go（opencode.ai）要求每次请求都带稳定的会话标识，用于路由与提示缓存；
        // 缺了会直接 400「Request is missing x-opencode-session and cannot be routed efficiently」。
        // Zen 系（sensenova.cn）同样接受此头，与标题路径保持一致。
        // 只看目标网关域名：OpenCode 的协议要求这个头；普通 OpenAI Responses 网关
        // 不使用它，路由/缓存亲和由请求体的标准 `prompt_cache_key` 表达。
        if (isOpenCodeGateway(baseUrl) || isZenGateway(baseUrl)) {
            conn.setRequestProperty("x-opencode-session", openCodeSessionId(request))
        }
        // 与 deepseek-harness/pi-ai 对齐：OpenAI 系网关用稳定的会话亲和头把
        // 同一会话的路由粘在同一个缓存分片上。Responses 发 session_id +
        // x-client-request-id；Chat Completions 额外发 x-session-affinity。
        // 值用 App 的会话 id（跨进程重启不变），不能用每次启动生成的随机值。
        request.config.sessionId?.takeIf { it.isNotBlank() }?.let { affinitySession ->
            conn.setRequestProperty("session_id", affinitySession)
            conn.setRequestProperty("x-client-request-id", affinitySession)
            if (!config.useResponsesApi) {
                conn.setRequestProperty("x-session-affinity", affinitySession)
            }
        }
        val apiKey = request.config.apiKeyOverride?.takeIf { it.isNotBlank() } ?: config.apiKey
        if (apiKey.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
        }

        val model = request.config.model.ifBlank { config.model }
        // max_tokens：请求级覆盖 > 客户端配置（>0 才发送，0/负数视为不限制）。
        val maxTokens = request.config.maxTokens.takeIf { it > 0 } ?: config.maxTokens
        // 思考档位：请求级覆盖 > 客户端（全局档案）配置。
        // 子 Agent 可以点名档位，也能在换模型时刻意要求「不继承上一个模型的档位」——
        // 这两种意图都只能经请求级字段表达，而客户端是按全局档案构造的。
        val effortLevel = request.config.effectiveReasoningEffort(config.reasoningEffort)
        val tools = request.tools
        // Responses API：请求体形状完全不同（input / instructions / 扁平 tools / max_output_tokens），
        // 交给 [ResponsesApi] 单独构造；下面这段 Chat Completions 的构造保持原样不动。
        if (config.useResponsesApi) {
            val responsesBody = ResponsesApi.buildBody(
                model = model,
                messages = request.messages,
                tools = tools,
                temperature = request.config.temperature,
                maxOutputTokens = maxTokens,
                stream = useStream,
                thinkingEnabled = request.config.thinkingEnabled,
                reasoningEffort = effortLevel,
                discardedUpstreamItems = request.discardedUpstreamItems,
                promptCacheKey = request.config.sessionId?.takeIf { it.isNotBlank() }
                    ?.take(PROMPT_CACHE_KEY_MAX_LEN),
            )
            LogStore.i("RESP", "请求 $url stream=$useStream model=$model input=" +
                (responsesBody.optJSONArray("input")?.length() ?: 0) + " tools=" + (tools?.size ?: 0))
            writeBody(conn, responsesBody)
            return conn
        }
        val body = JSONObject().apply {
            put("model", model)
            // Chat Completions 同样支持标准 prompt_cache_key；自定义多节点网关靠它
            // 在 App 重启/新连接后仍把同一会话路由到同一份前缀缓存。
            request.config.sessionId?.takeIf { it.isNotBlank() }?.let {
                put("prompt_cache_key", it.take(PROMPT_CACHE_KEY_MAX_LEN))
            }
            // 两个来源取或：客户端级 / 请求级显式要求时才发 cache_control，默认一个都不发。
            // 注意这**不影响**前缀缓存命中——缓存是上游按内容前缀自动做的，
            // 命中与否只看响应 usage 里的 cached 字段（见 parseUsage）。
            val promptCacheOn = config.promptCacheEnabled || request.config.promptCacheEnabled
            put("messages", buildMessagesJson(request.messages, promptCacheOn, request.config.thinkingEnabled))
            put("stream", useStream)
            // 流式时附带 usage（对齐 DeepSeek/OpenAI 标准；有界会话管理需要 token 计数）。
            // stream_options 仅在 stream=true 时合法，非流式回退不带。
            if (useStream) put("stream_options", JSONObject().apply { put("include_usage", true) })
            put("temperature", request.config.temperature)
            // 输出长度上限：普通/兼容模型（OpenAI 非推理、Ollama、vLLM、SenseNova、OpenRouter 等）
            // 用 max_tokens；OpenAI 官方推理模型（o1/o3/o4/gpt-5 等）在 Chat Completions 下只能用
            // max_completion_tokens，发 max_tokens 会报错，故对此类端点改用标准字段。
            if (maxTokens > 0) {
                if (isOpenAIReasoningModel(baseUrl, model)) put("max_completion_tokens", maxTokens)
                else put("max_tokens", maxTokens)
            }
            // 思考参数全部交给 [ReasoningEffort.plan] 判定（单一事实源，见该文件顶部说明）。
            //
            // 开不开思考**唯一**由聊天页/设置页的「深度思考」开关决定（thinkingEnabled），
            // 这里只负责把它翻译成该端点认识的字段形态。此前这套翻译散在多个私有函数里，
            // 且「关闭时发不发 none」只认 sensenova —— 导致 api.openai.com 上开关完全失效。
            val plan = ReasoningEffort.plan(
                endpoint = ReasoningEffort.classify(baseUrl, model),
                thinkingEnabled = request.config.thinkingEnabled,
                storedLevel = effortLevel,
                // 运行时降级（见 [effortFallbackStage]）：0=端点写法，1=通用标量，2=不发。
                forceUniversal = effortFallbackStage == 1,
                suppressAll = effortFallbackStage >= 2,
            )
            // 统一口径：思考开关一律走 reasoning 对象（见 ReasoningEffort.plan）。
            // 其余字段（thinking / enable_thinking / model.thinking / 顶层 reasoning_effort）
            // 已随「删除供应商特调」一并停用——Plan 里那些字段恒为 null，这里不再下发。
            plan.topLevelEffort?.let { put("reasoning_effort", it) }
            // DeepSeek 官方私有扩展 thinking:{type}；其它端点不发（发了会 400）。
            plan.thinkingType?.let { put("thinking", JSONObject().apply { put("type", it) }) }
            // OpenRouter 标准 reasoning 对象；响应中思考内容在
            // message.reasoning / delta.reasoning（reasoning_details 为同内容的结构化数组）。
            plan.reasoningObjectEffort?.let {
                put("reasoning", JSONObject().apply { put("effort", it) })
            }
            // 百炼/Qwen、硅基流动：非标准顶层布尔开关（Python SDK 里叫 extra_body，
            // HTTP 直调就放请求体顶层）。关思考只认它，不认 reasoning_effort=none。
            plan.enableThinking?.let { put("enable_thinking", it) }
            // 标准 OpenAI response_format：仅显式配置时发送；null 不发送，向后兼容。
            // 当前以 type 字符串驱动（如 "json_object"），即标准形态 response_format:{type:"json_object"}；
            // 带 schema 的 json_schema 完整形态（需额外 json_schema:{name,schema,strict} 体）暂未实现。
            if (!request.config.responseFormat.isNullOrBlank()) {
                put("response_format", JSONObject().apply { put("type", request.config.responseFormat) })
            }
            if (!tools.isNullOrEmpty()) {
                // ToolCompiler.toOpenAi 返回 kotlinx JsonArray，转 org.json 复用同一份工具定义。
                // 转写失败时降级为不带 tools（不阻塞对话）。
                //
                // ⚠️ 这里曾是 OOM 的第二个大头：toOpenAi 造一份 JsonArray，.toString() 造一份
                // 等长 String，JSONArray(String) 再解析回一份 —— 三份同时在堆上（工具 schema
                // 几百 KB 起，PTC 全量时更大）。真机崩溃栈「Failed to allocate a 4718600 byte」
                // 就落在这条链上。
                // 改成：直接序列化成字符串（一份），再解析（一份），中间的 JsonArray 立刻可回收。
                runCatching {
                    ToolCompiler.toOpenAi(tools).toOrgJson() as JSONArray
                }
                    .onSuccess { put("tools", it) }
                    .onFailure { LogStore.w("OPENAI", "工具定义序列化失败，跳过 tools: ${it.message}") }
            }
        }
        LogStore.i("OPENAI", "请求 $url stream=$useStream model=$model messages=${request.messages.size} tools=${tools?.size ?: 0}")
        writeBody(conn, body)
        return conn
    }

    /**
     * 把请求体写进连接。两条协议（Chat Completions / Responses）共用。
     *
     * 请求体只序列化一次。
     *
     * 原来是 body.toString() 调两次（一次给 rawCapture、一次给 toByteArray），
     * 而 body 是含**全部工具 schema** 的完整 JSONObject（OpenAI 路径仍全量带工具，
     * 不像 PTC 走 ToolCatalogIndex 懒加载），几百 KB 的 JSONObject 转字符串要分配
     * 同等大小的 char[]，两份同时存在就是峰值翻倍。
     * 实测崩溃：OutOfMemoryError「Failed to allocate a 4718600 byte」，堆栈就在这行。
     */
    private fun writeBody(conn: HttpURLConnection, body: JSONObject) {
        conn.doOutput = true
        // ⚠️ 不要 body.toString()：40 万 token 的请求体（4.7MB JSON）转字符串要分配
        // 同等大小的 char[]（JSONStringer 的 StringBuilder）+ 一份 String，
        // 再 toByteArray() 又是一份 byte[] —— 三份同时存在，堆只剩 1MB 时直接 OOM
        // （真机 15:08:27 崩溃栈：writeBody → JSONObject.writeTo → StringBuilder.append → Arrays.copyOf）。
        //
        // 改成**流式序列化**：JSONObject 直接写进 OutputStreamWriter（8KB 缓冲逐块编码），
        // 峰值只有一块小缓冲 + 单个字符串的 quote。
        // 同时把 JSON 文本抄进一个 StringBuilder 供 rawCapture（Token 看板）用。
        //
        // ⚠️ 这里**不再设 256K 抄写上限**（2026-12 用户要求「原文存盘」）。
        // 旧的「抄满就停」会让 rawBuffer 成为**半截 JSON**：落盘时解析失败，只能退回硬截断，
        // 于是详情里连「这一轮到底发了什么」都读不全。放开后峰值不变多少 ——
        // 同一份序列化本来就在逐段写出，这里只是不再中途停笔。
        // ⚠️ 不再抄 capture StringBuilder（2026-12 修）：
        // 70 万 token 上下文的请求体 4.7 MB —— 抄进 StringBuilder（4.7 MB char[]）
        // 再 toString()（9.95 MB）→ 真机 16:31 OOM：
        // `Failed to allocate a 9950192 byte allocation`（栈：writeBody → StringBuilder.toString
        // → StringFactory.newStringFromUtf16Bytes）。
        // 现在只把 body 引用交给 rawCapture（onRequestBody），实现方**真正要落盘时**
        // 再流式序列化（JsonStreamWriter）—— 发请求这一刻不再复制大字符串。
        conn.outputStream.use { out ->
            val w = java.io.OutputStreamWriter(out, Charsets.UTF_8)
            writeJsonValue(body, w, StringBuilder(), 0)
            w.flush()
        }
        rawCapture?.onRequestBody(body)
    }

    /**
     * 把 JSONObject / JSONArray 递归写成 JSON 文本，直接进 [w]。
     *
     * 与 `JSONObject.toString()` 的区别：不构造整份大字符串（那要一份 4.7MB 的
     * StringBuilder char[] + 一份 String，峰值翻倍）。这里逐段写，峰值只有一块小缓冲。
     *
     * [capture] / [captureLimit]：顺手抄一份 JSON 文本给 Token 看板（有上限，抄满就停）。
     */
    internal fun writeJsonValue(v: Any?, w: java.io.Writer, capture: StringBuilder, captureLimit: Int) {
        // 实现已抽到 [JsonStreamWriter]（Token 流水落盘也要流式写）；这里保留同名委托，
        // WriteJsonValueTest 仍按老路径调这个方法。
        com.mcp.llm.JsonStreamWriter.write(v, w, capture, captureLimit)
    }

    @Suppress("unused")
    private fun writeJsonValueLegacy(v: Any?, w: java.io.Writer, capture: StringBuilder, captureLimit: Int) {
        fun emit(s: String) {
            w.write(s)
            if (capture.length < captureLimit) {
                val room = captureLimit - capture.length
                // append(CharSequence,start,end) 不建子串：旧实现 substring(0, room) 对
                // 1MB 级字符串每次都会复制一份（堆已紧张时是额外峰值）。
                capture.append(s, 0, if (s.length <= room) s.length else room)
            }
        }
        // 字符串值分块转义写出：旧实现 JSONObject.quote(longString) 会先造一份转义后的
        // 整串（08:53 OOM 的 2.2MB 分配就是它），而请求体里 system prompt / 消息正文 /
        // 工具参数常有百 KB~MB 级字符串。这里直接边转义边写 Writer，峰值只有固定 8KB
        // 缓冲；转义规则与 org.json JSONObject.quote 完全一致（本文件 ToOrgJsonTest 与
        // WriteJsonValueTest 逐字比对其输出）。
        fun writeJsonString(s: String, w: java.io.Writer, capture: StringBuilder, captureLimit: Int) {
            val sb = StringBuilder(256)
            sb.append('"')
            var i = 0
            while (i < s.length) {
                val c = s[i]
                val code = c.code
                when (code) {
                    0x22 -> sb.append('\\').append('"')
                    0x5C -> sb.append('\\').append('\\')
                    0x0A -> sb.append('\\').append('n')
                    0x0D -> sb.append('\\').append('r')
                    0x09 -> sb.append('\\').append('t')
                    0x08 -> sb.append('\\').append('b')
                    0x0C -> sb.append('\\').append('f')
                    in 0..0x1F -> sb.append("\\u00").append("0123456789abcdef"[(code shr 4) and 0xF]).append("0123456789abcdef"[code and 0xF])
                    else -> sb.append(c)
                }
                i++
                if (sb.length >= 8192 || i == s.length) {
                    emit(sb.toString())
                    sb.setLength(0)
                }
            }
            sb.append('"')
            emit(sb.toString())
        }
        when (v) {
            null -> emit("null")
            JSONObject.NULL -> emit("null")
            is JSONObject -> {
                emit("{")
                val keys = v.keys()
                var first = true
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!first) emit(",")
                    first = false
                    emit(JSONObject.quote(k))
                    emit(":")
                    writeJsonValue(v.opt(k), w, capture, captureLimit)
                }
                emit("}")
            }
            is JSONArray -> {
                emit("[")
                for (i in 0 until v.length()) {
                    if (i > 0) emit(",")
                    writeJsonValue(v.opt(i), w, capture, captureLimit)
                }
                emit("]")
            }
            is String -> writeJsonString(v, w, capture, captureLimit)
            is Boolean -> emit(if (v) "true" else "false")
            is Number -> emit(v.toString())
            else -> emit(JSONObject.quote(v.toString()))
        }
    }

    /**
     * 是否为 OpenCode Go 网关（opencode.ai）。
     *
     * 该网关强制要求 x-opencode-session 请求头：缺了直接 400
     * 「Request is missing x-opencode-session and cannot be routed efficiently」。
     * 它用这个 id 做路由亲和与提示缓存，所以必须是**稳定**值——同一会话内不能变。
     */
    private fun isOpenCodeGateway(baseUrl: String): Boolean =
        "opencode.ai" in baseUrl.lowercase()

    /**
     * 是否为 OpenCode Zen 系网关（opencode.ai 之外的 `/v1` 中转，如 token.sensenova.cn）。
     *
     * 这类网关与 OpenCode Go 共用一套「订阅 + 模型白名单」校验（报错文案仍是
     * `Model xxx isn't included in OpenCode Go.`），同样接受 x-opencode-session。
     * 分开判定而不是并进 [isOpenCodeGateway]：那边的注释承诺的是「缺了就 400」的硬约束，
     * 这里只是身份口径，将来按网关各自演进时不必再拆一次。
     */
    private fun isZenGateway(baseUrl: String): Boolean =
        "sensenova.cn" in baseUrl.lowercase()

    /**
     * 本客户端实例的 OpenCode 会话 id：进程内固定，重建客户端才会变。
     *
     * 取值优先级：
     *  1. 请求自带的 sessionId（App 侧会话 id）——最理想，多会话各自命中自己的路由/缓存；
     *  2. 本实例的固定 UUID——拿不到会话 id 时兜底（子 Agent、后台任务等）。
     *
     * 为什么要有兜底：OpenCode 只要求「稳定」，一个客户端一个 id 已满足要求；
     * 多会话共用会略微降低缓存命中率，但不会报错。而**每次请求随机生成**会被判为
     * 会话漂移，路由优化失效——那才是真正要避免的。
     */
    private fun openCodeSessionId(request: LLMRequest): String =
        request.config.sessionId?.takeIf { it.isNotBlank() } ?: fallbackSessionId

    /** 兜底会话 id：每个客户端实例一个，重建即换。 */
    private val fallbackSessionId: String by lazy {
        "agent-toolbox-" + java.util.UUID.randomUUID().toString()
    }

    /**
     * 判断是否为 OpenAI 官方推理模型（o1/o3/o4/gpt-5 等）。
     * 这类模型在 Chat Completions 协议下只能用 [max_completion_tokens]，发 max_tokens 会报错，
     * 故对其实行字段替换。仅匹配官方 host（api.openai.com），避免误伤 OpenRouter / Azure 等网关
     * （它们统一用 max_tokens 并在内部转换）。
     */
    private fun isOpenAIReasoningModel(baseUrl: String, model: String): Boolean {
        val u = baseUrl.lowercase()
        if ("openai.com" !in u) return false
        val m = model.lowercase()
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") ||
               m.startsWith("gpt-5") || m.startsWith("gpt-4.5")
    }

    /** 启用 stream 时，服务端以此类状态码拒绝（多为不支持流式）→ 触发非流式重试。 */
    private val STREAM_UNSUPPORTED_CODES = setOf(400, 405, 406, 415, 426, 501)

    /** 把 [ChatMessage] 列表渲染为 OpenAI messages JSON 数组。 */
    private fun buildMessagesJson(
        messages: List<ChatMessage>,
        promptCacheEnabled: Boolean = false,
        thinkingEnabled: Boolean = false,
    ): JSONArray {
        // 断点收敛：先清掉非 system 消息上的旧标记，再序列化调用方显式指定的那几条。
        // 为什么必须收敛：cache_control 位置敏感，而消息缓冲是长驻内存对象、每轮都在追加——
        // 「打过就留着」会让过期断点逐轮积攒，上游按错误边界缓存/计费且极难察觉。
        // 规则与理由见 CacheBreakpoints.kt（对齐 ZCode provider-request-messages.ts:291-313）。
        // 参数是val 不可重新赋值，所以收敛结果另起一个局部名，后续序列化一律用它。
        val effective = convergeCacheBreakpoints(messages)
        // 日志必须基于**收敛后**的结果：否则数出来的是含过期标记的旧值。
        val markedCount = countCacheBreakpoints(effective)
        if (promptCacheEnabled && markedCount > 0) {
            LogStore.i(
                "OPENAI",
                "prompt cache: 发送 $markedCount 个 cache_control 断点 " +
                    "(roles=" + effective.filter { !it.cacheControl.isNullOrBlank() }
                        .joinToString(",") { it.role } + ")"
            )
        }
        // 出口处统一修一次序列：assistant(tool_calls) 与 tool 消息必须成对，
        // 这是 OpenAI 的硬性要求，且上游只回一句 invalid_request_error 不指出位置。
        // 修复放在**唯一出口**而不是各条拼装路径上：请求形状来自 fork 快照 / 工具结果
        // 回填 / 任务追加多路，出口是它们唯一的公共接缝。
        val repaired = MessageSequenceRepair.repair(effective)
        if (repaired !== effective) {
            val fixes = MessageSequenceRepair.lastApplied
            val head = fixes.take(8).joinToString("; ")
            val more = if (fixes.size > 8) " …(共${fixes.size}处)" else ""
            LogStore.w("OPENAI", "消息序列非法，发送前已修复 ${fixes.size} 处: $head$more")
        }
        val arr = JSONArray()
        for (m in repaired) {
            arr.put(when (m.role) {
                "assistant" -> JSONObject().apply {
                    put("role", "assistant")
                    // 对齐 DeepSeek 官方 wire 规范（types.ts / serialize.ts）：思考或工具调用轮
                    // content 发空串 ""，绝不给 null——部分网关直接拒 null，且 null 一旦写进会话
                    // 日志会被后续每一轮回放，导致整段会话固化报错。
                    put("content", m.content ?: "")
                    // DeepSeek 思考模式 + function calling 的硬性要求：tool-call 轮必须原样回传上一轮
                    // 的 reasoning_content（CoT passback），否则上游拒绝或丢失思考签名。仅在有思考时带。
                    //
                    // ⚠️ **必须同时要求本次请求开着思考**（真机 400 invalid_request_error）：
                    // 消息带 reasoning ≠ 该回传。fork 快照会回放主会话的 thinking（本仓实测某个
                    // 会话 1084 条 assistant 里有 8 条带 thinking），而子 Agent 的请求是
                    // `thinkingEnabled = false`——于是在一个「不思考」的请求里发出 reasoning_content，
                    // 上游当异常字段拒收，且只回一句 invalid request 不指出位置，
                    // 表现为「无论委派什么任务、所有子 Agent 全部失败」。
                    if (thinkingEnabled && !m.reasoning.isNullOrBlank()) put("reasoning_content", m.reasoning)
                    if (!m.toolCalls.isNullOrEmpty()) {
                        val tca = JSONArray()
                        for (tc in m.toolCalls) {
                            // 界面卡片的伪调用跳过：那个名字不是真工具，写进请求等于告诉模型
                            // 「你有个叫 agent_notice 的工具」，它会照着调、被拒、再换个方式试。
                            if (DisplayOnlyToolCalls.isDisplayOnly(tc.id)) continue
                            // arguments 空白补全为 "{}"：模型对无参工具会发空串，
                            // 部分网关报 "function/name/arguments cannot be empty"(400)。
                            //
                            // 空 name 的调用**不能**在这里单独跳过：跳掉 tool_call 却把对应的
                            // tool 消息留在序列里，正是 `An assistant message with 'tool_calls'
                            // must be followed by tool messages` 的直接来源（原实现在此 continue，
                            // 注释说“避免 400”，实际制造 400）。成对剔除统一交给
                            // MessageSequenceRepair 在报文出口处处理。
                            val fnArgs = tc.function.arguments.ifBlank { "{}" }
                            tca.put(JSONObject().apply {
                                put("id", tc.id)
                                put("type", tc.type)
                                put("function", JSONObject().apply {
                                    put("name", tc.function.name)
                                    put("arguments", fnArgs)
                                })
                            })
                        }
                        if (tca.length() > 0) put("tool_calls", tca)
                    }
                }
                "tool" -> JSONObject().apply {
                    // 界面卡片的伪结果：转成普通文本，不冒充工具结果。
                    // 保留它会要求上文存在同名 tool_call，而那条调用在 assistant 分支被跳过了
                    // —— 两者任一单独保留都会让上游判「孤立 tool 输出」整单 400。
                    if (DisplayOnlyToolCalls.isDisplayOnly(m.toolCallId)) {
                        put("role", "user")
                        put("content", DisplayOnlyToolCalls.asNoticeText(m.content))
                    } else {
                        put("role", "tool")
                        // 空工具输出仍需**有内容**（对齐 DeepSeek：空串会被部分网关拒），用占位串。
                        // 注意是「无输出」，不是空串——两者对模型的含义不同：后者像「结果还没生成」。
                        put("content", (m.content ?: "").ifEmpty { "(no output)" })
                        put("tool_call_id", m.toolCallId ?: "")
                    }
                }
                else -> JSONObject().apply {
                    put("role", m.role)
                    // 前缀缓存断点：仅在开关打开且调用方显式标记时序列化。
                    // 字段位置 Anthropic 风格放在消息顶层；OpenAI 官方忽略该字段但会原样拒
                    // 未知 schema，故必须由开关把守（默认关）。
                    if (promptCacheEnabled && !m.cacheControl.isNullOrBlank()) {
                        put(
                            "cache_control",
                            JSONObject().put("type", m.cacheControl)
                        )
                    }
                    // 多模态：imageUrls / documentFileIds 任一非空时，content 渲染为块数组
                    // （OpenAI 多模态消息格式；text 与图片、文档并存，无 text 时只发非文本块）。
                    if (!m.imageUrls.isNullOrEmpty() || !m.documentFileIds.isNullOrEmpty()) {
                        val contentParts = JSONArray()
                        if (!m.content.isNullOrEmpty()) {
                            contentParts.put(JSONObject().apply {
                                put("type", "text")
                                put("text", m.content)
                            })
                        }
                        // ⚠️ 图片一律走 image_url（URL 或 data-URL base64），**不要**"优化"成
                        // file.file_id。依据 openapi.yaml v2.3.0：
                        //   · ChatCompletionRequestMessageContentPartImage（44449）明确 image_url.url
                        //     就是 "Either a URL of the image or the base64 encoded image data"；
                        //   · ChatCompletionRequestMessageContentPartFile（44411）只保证形状
                        //     （required: [type, file]），description 把语义甩给外部指南页，
                        //     **spec 从未承诺 file.file_id 指向图片时会被当作图片理解**。
                        // 一旦改成 file 块，失败形态是"不报 schema 错、模型说看不到图"的静默语义错误，
                        // 比显式 400 难查得多。图片与文档在 Chat 侧的分工由此固定。
                        for (url in m.imageUrls.orEmpty()) {
                            contentParts.put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().put("url", url))
                            })
                        }
                        // 文档：file 块引用 Files API 的 file_id，形状按 spec 44411 ——
                        // file_id 必须嵌在 file 对象里（DeepSeek 那份文档的扁平写法在这里是错的）。
                        m.documentFileIds.orEmpty().forEachIndexed { idx, id ->
                            if (id.isBlank()) {
                                throw OpenAIException(
                                    -1,
                                    "文档附件缺少 file_id（第 " + (idx + 1) + " 个）。" +
                                        "请确认该档案已开启「Files 上传」，且上传成功——" +
                                        "静默丢弃这份文档会让模型答非所问。",
                                )
                            }
                            contentParts.put(JSONObject().apply {
                                put("type", "file")
                                put("file", JSONObject().put("file_id", id))
                            })
                        }
                        put("content", contentParts)
                    } else {
                        put("content", m.content ?: "")
                    }
                }
            })
        }
        return arr
    }

    /** 从错误响应文本/帧中提取可读信息。 */
    private fun parseErrorMessage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            if (o.has("error")) {
                val e = o.get("error")
                when (e) {
                    is JSONObject -> e.optString("message", raw)
                    else -> e.toString()
                }
            } else {
                o.optString("message", raw)
            }
        }.getOrElse { raw.take(500) }
    }
}

/** OpenAI 兼容服务异常。 */
class OpenAIException(val httpCode: Int, message: String) : Exception(message)

/**
 * 候选端点列表（纯函数，供单测钉住）。
 *
 * 规则：
 *  - 填 https 且**本机/内网** → 追加 http 回退候选（本地 vLLM 常只讲明文）；
 *  - 填 https 且**公网域名** → 只此一个，绝不回退 http。
 *    回退会把「TLS 握手失败」伪装成「404 找不到」（ai.mikumc.com 12-16 15:50 的真机现场）。
 *  - 填 http → 只用 http（用户填的协议是事实，不猜着升级 https）。
 */
internal fun openAIEndpointsFor(base: String): List<String> = when {
    base.startsWith("https://", ignoreCase = true) && isLocalhostOrLanUrl(base) ->
        listOf(base, "http://" + base.removePrefix("https://"))
    else -> listOf(base)
}

/**
 * 握手失败的最终文案（纯函数，供单测钉住）。
 *
 * 「这个地址只支持 http」是**结论**，必须前提成立：候选列表里确实有过 http 回退
 * 且也试失败了。公网 https 按 [openAIEndpointsFor] 从不回退 http —— 此时收到明文响应
 * 只能说明对端/链路异常，不能反推「服务只支持 http」，否则用户会误以为客户端
 * 偷偷改发了 http（真机现场：https://opencode.ai/inference/go/openai/v1 报
 * `Unable to parse TLS packet header`，文案却写「已自动尝试 …」）。
 */
internal fun openAIHandshakeErrorMessage(
    base: String,
    endpoints: List<String>,
    hsMsg: String,
    insecureSkipVerify: Boolean,
): String {
    val isCertError = hsMsg.contains("CERTIFICATE", ignoreCase = true)
        || hsMsg.contains("SSL", ignoreCase = true)
        || hsMsg.contains("trust", ignoreCase = true)
        || hsMsg.contains("cert chain", ignoreCase = true)
    // 「用 https 去连一个只会说明文 HTTP 的服务」的典型特征：
    // 客户端发出 ClientHello，对端按 HTTP 回一段明文（400 / 405 / 直接关连接），
    // TLS 层读到的不是 TLS 记录头 → `Unable to parse TLS packet header`。
    // 这类**不是**证书问题，开「跳过证书校验」也没用。
    val isPlaintextServer = hsMsg.contains("TLS packet header", ignoreCase = true)
        || hsMsg.contains("plaintext", ignoreCase = true)
        || hsMsg.contains("unexpected message", ignoreCase = true)
    val primaryScheme = base.substringBefore("://", "http").lowercase()
    val triedHttpFallback = primaryScheme == "https" &&
        endpoints.any { it.startsWith("http://", ignoreCase = true) }
    return if (isPlaintextServer && primaryScheme == "https") {
        if (triedHttpFallback) {
            // 本机/内网的 http 回退候选已经试过了（上面 continue 过），所以这里说的是**结论**：
            // 「这个服务只讲明文，自动换 http 也没通」。
            "这个地址只支持 http，不支持 https（服务端返回的是明文，不是 TLS）。" +
                "已自动尝试 " + endpoints.joinToString(" 与 ") + "，均未建立连接；" +
                "请确认 baseUrl 的主机/端口/路径是否正确。原因：$hsMsg"
        } else {
            "TLS 握手失败：对端返回的不是 TLS 数据（$hsMsg）。" +
                "公网域名不会自动改用 http；若同一主机实际只提供 http，请把 baseUrl 的 https:// 改为 http:// 后重试；" +
                "否则请确认主机/端口/路径是否正确。"
        }
    } else if (isCertError && !insecureSkipVerify) {
        "TLS 证书校验失败（$hsMsg）。若服务端使用自签/内网 CA（如局域网 vLLM、公司网关），" +
            "请在 OpenAI 后端设置中开启「跳过证书校验(insecureSkipVerify)」后重试。"
    } else if (insecureSkipVerify) {
        "连接失败（已开启跳过证书校验仍失败）：请确认 baseUrl 可达且协议(http/https)正确。原因：$hsMsg"
    } else {
        "连接失败：请确认 baseUrl 可达且协议(http/https)正确。原因：$hsMsg"
    }
}

/** 判断地址是否指向本机/内网（localhost、回环、私有网段）。裸 IP 不算 —— 公网 IP 也是公网。 */
internal fun isLocalhostOrLanUrl(url: String): Boolean {
    val host = runCatching { java.net.URL(url).host }.getOrNull()?.lowercase() ?: return false
    if (host == "localhost" || host == "127.0.0.1" || host == "[::1]") return true
    if (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.")) return true
    if (host.startsWith("172.")) {
        val seg = host.removePrefix("172.").substringBefore('.').toIntOrNull()
        if (seg in 16..31) return true
    }
    // ⚠️ 裸 IP 不再算「内网」：公网 IP（如 47.100.106.67）同样是公网。
    // 旧实现把任意裸 IPv4 都当内网，会让公网 IP 也走 http 回退 —— 同一个坑。
    return false
}

/**
 * 从 OpenAI 兼容的 usage 里取「缓存命中 token 数」。
 *
 * 三个规范位置依次尝试：
 *  1. `prompt_tokens_details.cached_tokens` —— OpenAI 官方口径；
 *  2. `prompt_cache_hit_tokens` —— DeepSeek 官方口径；
 *  3. 顶层 `cached_tokens` —— 部分聚合网关平铺在这里。
 *
 * **`prompt_tokens_details` 在、但里面没有 cached_tokens（空对象 `{}`）→ 记 -1（未知）。**
 * 曾把它当「0 命中」记过，但真机数据（oa-29dd552b）对不上：4500 / 4669 两轮的请求
 * 与上一轮有前 257,998 / 258,016 字符（≈8 万 token）逐字节相同，按前缀规则至少该命中
 * 8 万，网关却回了 `{}`；而同样是 seed 的 4563 断在 18,561 字符处照常给了 8,192。
 * → `{}` 不能读成「0 命中」，只能读成「这一轮没给统计」→ 看板显示「—」（未知）。
 *
 * 显式的 `cached_tokens: 0` 仍然算「确实 0 命中」，按 0 记。
 */
internal fun parseCacheReadTokens(u: JSONObject): Int {
    u.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", -1)?.takeIf { it >= 0 }?.let { return it }
    u.optInt("prompt_cache_hit_tokens", -1).takeIf { it >= 0 }?.let { return it }
    u.optInt("cached_tokens", -1).takeIf { it >= 0 }?.let { return it }
    return -1
}
