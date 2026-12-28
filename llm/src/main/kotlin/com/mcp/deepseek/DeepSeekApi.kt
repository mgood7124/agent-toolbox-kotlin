package com.mcp.deepseek

import com.mcp.LogStore
import com.mcp.core.chat.ChatSession
import com.mcp.serialization.McpJson
import com.mcp.toolbox.cleanJsonString
import com.mcp.toolbox.errorResult
import com.mcp.toolbox.parseToolCallLineProtocol
import com.mcp.toolbox.ToolArgsParseException
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * DeepSeek Android 2.1.6 逆向协议封装（零依赖：HttpURLConnection + org.json）。
 *
 * 接口依据仓库 deepseek-android-reverse 的逆向结论：
 *  - 登录      POST /api/v0/users/login            -> data.biz_data.user.token
 *  - 会话列表  GET  /api/v0/chat_session/fetch_page -> data.biz_data.chat_sessions[]
 *  - 新建会话  POST /api/v0/chat_session/create      -> data.biz_data.id
 *  - 加载上下文 GET  /api/v0/chat/history_messages   -> 消息树 + chat_session.current_message_id（续聊 parent 锚点，无需 PoW）
 *  - PoW挑战   POST /api/v0/chat/create_pow_challenge -> data.biz_data.challenge
 *  - 发消息    POST /api/v0/chat/completion          -> text/event-stream（SSE 流式）
 *  - 重新生成  POST /api/v0/chat/regenerate          -> text/event-stream（同构 SSE，按 child_message_id 分叉）
 *  - 编辑重发  POST /api/v0/chat/edit_message        -> text/event-stream（同构 SSE，按 message_id 分叉）
 *
 * 发消息链路（completion + PoW + SSE）已落地：见 [sendMessage] / [createPowChallenge] / [DeepSeekPow]。
 * 三个流式端点共用 [streamChat] 的 PoW + SSE 管线，差异仅在 endpoint 与请求体：
 *  - [sendMessage] 追加新一轮：parent_message_id + prompt
 *  - [regenerate]  换个回复：  child_message_id（作用于**助手**卡片）
 *  - [editMessage] 改问题重问：message_id（作用于**用户**卡片）
 */
data class LoginResult(
    val token: String,
    val userId: String,
    val email: String,
    val mobile: String
)

/** PoW 挑战（来自 /api/v0/chat/create_pow_challenge）。 */
data class PowChallenge(
    val algorithm: String,
    val challenge: String,
    val salt: String,
    val signature: String,
    val difficulty: Int,
    val expireAt: Long,
    val targetPath: String
)

/**
 * completion (SSE) 流式事件。由 [DeepSeekApi.sendMessage] 以 Flow 形式发射，
 * 收集方通常在 lifecycleScope / viewLifecycleOwner.lifecycleScope 上 collect（主线程）。
 */
sealed interface MessageEvent {
    /** PoW 求解进度（tried 已尝试次数，total 为难度上限）。 */
    data class PowProgress(val tried: Int, val total: Int) : MessageEvent
    /** 思考过程增量片段。 */
    data class Thinking(val delta: String) : MessageEvent
    /** 正式回复增量片段。 */
    data class Content(val delta: String) : MessageEvent
    /**
     * 思考区**整段替换**（Web 自动化专用）。
     *
     * 网页站点整段重渲染时，采集到的思考文本不再是旧基准的前缀，增量模型无法
     * 表达「改写」，只能整段覆盖——否则那一轮新增内容丢失，气泡缺字。
     */
    data class ThinkingReplace(val full: String) : MessageEvent
    /** 正文**整段替换**（Web 自动化专用）：理由同 [ThinkingReplace]。 */
    data class ContentReplace(val full: String) : MessageEvent
    /** 服务端下发的助手消息 id（best-effort 提取），用于下一轮 parent_message_id 串联。 */
    /**
 * 助手消息 id。
 *
 * @param requestId **本轮 user 消息 id**（SSE 的 request_message_id）。
 *
 * 逆向协议每轮创建两条消息，但**并不保证 id 相邻**：正常轮次实测是
 * user(3)/assistant(4)、user(5)/assistant(6) 这样连续；一旦走分叉（edit_message 建兄弟分支）
 * 就变成 …18 → 21/22、25/26，跳号。此时用「user = assistant − 1」推算会**指错消息**，
 * 而 edit_message 的锚点正需要**真实**的 user id。服务端本来就把两个 id 都发下来了，
 * 没有理由再推算。
 */
data class MessageId(val id: String, val requestId: String? = null) : MessageEvent
    /** LLM 发起的工具调用（function calling）。 */
    data class ToolCall(val id: String, val name: String, val arguments: String) : MessageEvent
    /**
     * provider 上报的**真实** token 用量（route-priced）。
     *
     * 对齐 deepseek-harness token-meter 的双轨设计：dsh 同时维护
     * `tokens`（provider 回传、按路由计价）与 `heuristicTokens`（本地估算），
     * 并用前者校准后者——纯字符数启发式对中文、代码、JSON 的偏差可达 2 倍以上，
     * 长期不校准会让压缩阈值系统性失真（要么过早压缩，要么直到溢出才恢复）。
     *
     * 仅在响应带 `usage` 字段时发射（流式需 `stream_options.include_usage=true`）；
     * 未提供时上层继续用启发式值，不影响功能。
     */
    data class Usage(
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int,
        /**
         * 推理 token（reasoning_tokens）：OpenAI 兼容网关在
         * `completion_tokens_details.reasoning_tokens` 上报；对齐 dsh translate.ts 的
         * `reasoningTokens`。-1 表示响应未携带该字段（纯文本模型/未启用思考）。
         */
        val reasoningTokens: Int = -1,
        /**
         * 命中前缀缓存的 prompt token（`prompt_tokens_details.cached_tokens` /
         * `prompt_cache_hit_tokens`）：对齐 dsh `cacheReadTokens`。
         * 非零即证明 provider 的暖缓存被复用——直接验证 A1「前缀缓存友好化」是否真命中，
         * 否则字节前缀虽然稳定、却可能因计费口径/路由变化而落空。-1 表示未携带。
         */
        val cacheReadTokens: Int = -1,
        /**
         * 是否**只有 total 是 provider 真实值**、prompt/completion 拆分是本地推算。
         *
         * DeepSeek 逆向 SSE 只回传 `accumulated_token_usage`（总 token 数），
         * 不提供 prompt/completion 拆分。此处 prompt 用本地启发式估算、completion 由
         * `total - prompt` 反推，二者都带噪声。置 true 让上层（ChatBridge）**跳过**
         * `ContextCompactor.calibrate`——用推算值校准 tokenScale 会把噪声灌进压缩阈值，
         * 危害远大于看板数字不精确；看板本身照常展示 total 真实值与估算拆分。
         * OpenAI 兼容后端有完整拆分，恒为 false。
         */
        val providerUsageOnly: Boolean = false,
    ) : MessageEvent

    /**
     * 整段已归并：思考过程 + 正式回复。
     *
     * @param truncated 输出是否被 max_tokens 上限截断（finish_reason == "length"）。
     *   对齐 deepseek-harness `finishError`：`max-tokens` 被当作**失败**而非正常结束
     *   （dsh 原话 "summarization truncated at the token cap (incomplete checkpoint)"）。
     *   调用方据此拒绝残缺结果——尤其是上下文压缩的摘要：装进一个被截断的检查点
     *   会让后续对话永久丢失后半段信息，且不报错。
     *   带默认值，既有的两参数构造点不受影响。
     */
    data class Done(val thinking: String, val content: String, val truncated: Boolean = false) : MessageEvent
    /** 异常（网络/业务/求解）。 */
    data class Error(val throwable: Throwable) : MessageEvent
    /** 自动重试信号（由 close 事件中的 auto_resume=true 触发）。 */
    object AutoRetry : MessageEvent
}

object DeepSeekApi {

    const val BASE = "https://chat.deepseek.com/api/v0"

    /** 时区偏移（秒），对齐 Android 客户端请求头 x-client-timezone-offset（抓包实测 28800）。 */
    private val TZ_OFFSET: String =
        (java.util.TimeZone.getDefault().rawOffset / 1000).toString()

    /**
     * PoW 挑战申请/回填统一使用的 target_path。
     *
     * completion / regenerate / edit_message 三个流式端点共用这一个值——已由
     * edit_message 抓包证实（其 X-DS-PoW-Response 里的 target_path 即为 completion）。
     */
    private const val POW_TARGET_PATH = "/api/v0/chat/completion"

    private const val PLATFORM = "android"

    /**
     * 被伪装的目标客户端版本（x-client-version / User-Agent）。
     *
     * 抓包实测 2.7.5（proxypin_export_2026-11-09.har）：官方客户端所有 API 请求统一
     * `x-client-version: 2.7.5`、`User-Agent: DeepSeek/2.7.5 Android/36`。设备指纹
     * （[DeviceIdGenerator]）走的是 Lds2 算法——「android_id + "_" + BRAND」的 AES 密文，
     * 明文里不含版本号，故不存在「请求头与令牌版本各说各话」的问题
     * （旧版复刻数美 token 时内层 a6 上报过版本，才需要两处同步，现已随该实现一并移除）。
     */
    const val VERSION = "2.7.5"
    private const val BUNDLE_ID = "com.deepseek.chat"
    // 由 VERSION 推导，避免 UA 与 x-client-version 各写一份、改一个漏一个
    private const val USER_AGENT = "DeepSeek/$VERSION Android/36"
    private const val LOCALE = "zh_CN"
    private const val MODEL_TYPE = "default"

    /**
     * multipart part 的 Content-Type 固定为 octet-stream。
     *
     * 抓包实证：官方客户端对 webp 文件发的也是 `application/octet-stream`，
     * 服务端按文件内容魔数判定类型、不看该头。恒发 octet-stream 既贴合实证，
     * 也避免按后缀猜 MIME 时的覆盖不全（bmp/heic/avif 等）。
     */
    private const val PART_CONTENT_TYPE = "application/octet-stream"

    /** 图片上传大小上限（字节）。超过直接拒绝，不进入 PoW 求解（difficulty=144000 的暴力搜索不可回收）。 */
    private const val MAX_IMAGE_BYTES = 10L * 1024 * 1024

    /** 允许上传的图片后缀白名单（小写）。与魔数校验配合使用。 */
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")

    /**
     * 上传接口专用 PoW target_path。
     *
     * 与 [POW_TARGET_PATH] 不同：抓包实证官方客户端为上传单独申请挑战
     * （body: `{"target_path":"/api/v0/file/upload_file"}`），与 completion 的挑战分开。
     */
    private const val POW_TARGET_UPLOAD = "/api/v0/file/upload_file"

    /** 上传尝试次数上限。业务错误（code/biz_code 非 0）不重试，只有瞬时错误才消耗次数。 */
    private const val MAX_UPLOAD_ATTEMPTS = 3

    /**
     * 可重试的瞬时 HTTP 状态码。
     *
     * 429 是限流（PoW 难度升高时的常见副作用）；502/503/504 是网关或上游短暂故障。
     * 其余状态（400/401/403/404/413 等）代表请求本身或凭证有问题，重试只会拖长失败路径。
     */
    private val TRANSIENT_HTTP_CODES = setOf(429, 502, 503, 504)

    /**
     * 统一填充客户端身份头。
     *
     * 口径以 **2.7.5 完整聊天流抓包**（proxypin_export_2026-11-10.har，5 条
     * chat_session/create → create_pow_challenge → chat/completion → stop_stream →
     * history_messages 全部带齐）为准：
     * - `x-rangers-id`：19 位数字 bd_did（如 `7687682698936063242`）。优先读官方 App
     *   的 bd_did（见 [OfficialAppData.officialRangersId]），与官方同设备标识；
     *   读不到（未 root / 未装官方 App）回退本地生成并持久化的 19 位数字（见
     *   [RangersId.get]）。注意 11-09 抓包后段出现过「值为空串」的请求，属该设备
     *   当时的异常态（设备信息未就绪），不作为常态口径。
     * - `x-device-id`：**每个请求都带**（11-10 抓包 5/5 实证；11-09 后段的缺失同上，
     *   是异常态而非门控规则）。值为空时跳过，避免写入空值头。
     * - `x-device-model`：所有请求都带（Build.MODEL），保持恒发。
     */
    private fun HttpURLConnection.applyClientHeaders(token: String? = null) {
        setRequestProperty("x-client-platform", PLATFORM)
        setRequestProperty("x-client-version", VERSION)
        setRequestProperty("x-client-bundle-id", BUNDLE_ID)
        setRequestProperty("x-client-timezone-offset", TZ_OFFSET)
        setRequestProperty("x-client-locale", LOCALE)
        setRequestProperty("x-rangers-id", RangersId.get())
        // x-device-model / x-device-id 每个请求都带（11-10 完整聊天流抓包实证）。
        // 值为空时跳过，避免写入空值头。
        DeviceIdGenerator.deviceModel().takeIf { it.isNotEmpty() }
            ?.let { setRequestProperty("x-device-model", it) }
        DeviceIdGenerator.get().takeIf { it.isNotEmpty() }
            ?.let { setRequestProperty("x-device-id", it) }
        setRequestProperty("User-Agent", USER_AGENT)
        setRequestProperty("Accept", "application/json")
        setRequestProperty("Accept-Charset", "UTF-8")
        // 显式声明接受 gzip：同一后端/WAF（Server: CW）对部分端点返回 Content-Encoding: gzip
        // （HAR 实测 history_messages 即被压缩）。若不声明，服务端可能按默认行为返回未压缩体，
        // 一旦灰度加压缩，readText() 会拿到乱码导致「JSON 解析失败」而真实原因不可见。
        setRequestProperty("Accept-Encoding", "gzip")
        if (!token.isNullOrEmpty()) setRequestProperty("Authorization", "Bearer $token")
    }

    /** 响应是否 gzip 压缩（依据响应头 `Content-Encoding`，不是 Content-Type）。 */
    private fun HttpURLConnection.isGzipped(): Boolean =
        getHeaderField("Content-Encoding")?.contains("gzip", ignoreCase = true) == true

    /** 按响应 `Content-Encoding` 读取并解码响应体，避免 gzip 压缩体被当纯文本解析。 */
    private fun HttpURLConnection.readJsonBody(): String {
        val reader = if (isGzipped()) GZIPInputStream(inputStream).bufferedReader() else inputStream.bufferedReader()
        return reader.use { it.readText() }
    }

    /** 读取错误响应体（同样可能被 gzip 压缩）；失败返回 null。 */
    private fun HttpURLConnection.readErrorBody(): String? = runCatching {
        val es = errorStream ?: return@runCatching null
        val reader = if (isGzipped()) GZIPInputStream(es).bufferedReader() else es.bufferedReader()
        reader.use { it.readText() }
    }.getOrNull()

    /** 日志用：截断响应体，避免把 PoW signature/challenge 等敏感字段完整落盘。 */
    private fun redactBody(text: String, limit: Int = 200): String {
        if (text.length <= limit) return text
        return text.substring(0, limit) + "…(+${text.length - limit} bytes)"
    }

    /**
     * 取 `data.biz_data`；为 null 时抛出**带服务端原因**的异常。
     *
     * 服务端在「密码错误 / 风控拦截 / 需要验证码」等场景会返回 `code=0` 但 `biz_data=null`，
     * 此时直接 `getJSONObject("biz_data")` 只会抛 org.json 的
     * “Value null at biz_data of type JSONObject$1 cannot be converted to JSONObject”，
     * 把真正的原因吞掉——日志里只剩一句看不懂的解析错误，无从排查。
     */
    private fun bizData(resp: JSONObject, what: String): JSONObject {
        val data = resp.optJSONObject("data")
        val biz = data?.optJSONObject("biz_data")
        if (biz != null) return biz
        val reason = sequenceOf(
            resp.optString("msg"),
            resp.optString("biz_msg"),
            data?.optString("biz_msg"),
            data?.optString("msg")
        ).firstOrNull { !it.isNullOrBlank() && it != "null" }
        throw DeepSeekException(
            resp.optInt("code", -1),
            what + "失败：" + (reason ?: "服务端未返回 biz_data") +
                "（body=" + redactBody(resp.toString()) + "）"
        )
    }

    /** 统一请求：返回解析后的 JSON；非 2xx 或业务 code!=0 抛 [DeepSeekException]。 */
    private fun request(
        method: String,
        path: String,
        token: String? = null,
        body: JSONObject? = null
    ): JSONObject {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.applyClientHeaders(token)
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.doOutput = true
                conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(body.toString()) } }
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                throw DeepSeekException(code, conn.readErrorBody() ?: "HTTP $code")
            }
            val text = conn.readJsonBody()

            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                // 附带截断后的响应体：否则「JSON 解析失败」无从排查（典型场景：响应被 gzip 压缩）
                throw DeepSeekException(-1, "JSON 解析失败：${e.message} body=${redactBody(text)}")
            }
            if (root.has("code") && root.optInt("code", 0) != 0) {
                throw DeepSeekException(root.optInt("code", -1), root.optString("msg", "业务返回错误"))
            }
            return root
        } finally {
            // 异常路径也要断开连接，否则 socket 会留在连接池直到 GC
            conn.disconnect()
        }
    }

    /** 手机号 + 密码登录，返回 token。deviceId 为设备指纹，由 [DeviceIdGenerator] 本地生成（见 SessionFragment 登录页）。 */
    fun login(mobile: String, password: String, deviceId: String): LoginResult {
        val body = JSONObject().apply {
            put("mobile", mobile)
            put("area_code", JSONObject.NULL)
            put("password", password)
            put("device_id", deviceId)
            put("os", PLATFORM)
        }
        val resp = request("POST", "/users/login", body = body)
        // 宽松解析：登录被拒（密码错 / 风控 / 需验证码）时服务端给 code=0 + biz_data=null，
        // 强类型取值只会抛 JSON 解析错误，把服务端原话吞掉。
        val biz = bizData(resp, "登录")
        val user = biz.optJSONObject("user")
        val token = user?.optString("token", "")?.takeIf { it.isNotBlank() }
            ?: throw DeepSeekException(
                resp.optInt("code", -1),
                "登录失败：响应中没有 token（body=" + redactBody(resp.toString()) + "）"
            )
        return LoginResult(
            token = token,
            userId = user.optString("id", ""),
            email = user.optString("email", ""),
            mobile = user.optString("mobile_number", "")
        )
    }

    /**
     * 设备绑定校验（无需 PoW）。
     *
     * 2.7.5 抓包实证（proxypin_export_2026-11-09.har）：
     *   POST /api/v0/users/auth_token/check_device
     *   body: {"device_model":"<Build.MODEL>","device_id":"<x-device-id 同值>"}
     *   resp: data.biz_data.rotate = null（无轮换即保持现状）
     * 这是官方启动时把「设备 ↔ 令牌」对账的端点。服务端要求轮换时会返回 rotate 数据——
     * 当前实现读到 rotate 即抛错提示重新登录，避免带着旧指纹继续请求被风控。
     */
    fun checkDevice(token: String) {
        val body = JSONObject().apply {
            put("device_model", DeviceIdGenerator.deviceModel())
            put("device_id", DeviceIdGenerator.get())
        }
        val resp = request("POST", "/users/auth_token/check_device", token = token, body = body)
        val biz = bizData(resp, "设备校验")
        val rotate = biz.opt("rotate")
        if (rotate != null && rotate != JSONObject.NULL) {
            throw DeepSeekException(
                -1,
                "服务端要求轮换设备标识（rotate=$rotate），请重新登录以更新设备指纹"
            )
        }
    }

    /** 拉取会话列表（无需 PoW）。 */
    fun fetchSessions(token: String): List<ChatSession> {
        val resp = request("GET", "/chat_session/fetch_page", token = token)
        val arr: JSONArray = bizData(resp, "拉取会话列表").getJSONArray("chat_sessions")
        val list = ArrayList<ChatSession>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(
                ChatSession(
                    id = o.getString("id"),
                    title = o.optString("title", ""),
                    pinned = o.optBoolean("pinned", false),
                    updatedAt = o.optDouble("updated_at", 0.0)
                )
            )
        }
        return list
    }

    /** 新建会话，返回会话 id（兼容新版扁平 id 与旧版 chat_session.id）。 */
    fun createSession(token: String): String {
        val resp = request("POST", "/chat_session/create", token = token, body = JSONObject())
        val bd = bizData(resp, "新建会话")
        return if (bd.has("id") && !bd.isNull("id")) {
            bd.getString("id")
        } else {
            bd.getJSONObject("chat_session").getString("id")
        }
    }

    /**
     * 停止正在进行的流式生成（Stop 按钮）。
     *
     * 依据抓包：POST /api/v0/chat/stop_stream，body 为
     * `{"chat_session_id":<uuid>,"message_id":<int>}`；message_id 为当前正在生成消息的 id
     * （即 SSE 流中的 response_message_id）。服务端返回 {"code":0,...} 即成功。
     */
    fun stopStream(token: String, chatSessionId: String, messageId: String) {
        val body = JSONObject().apply {
            put("chat_session_id", chatSessionId)
            // message_id 为 u32；无效时传 JSON null（服务端会忽略，等价于无操作）
            put("message_id", messageId.toLongOrNull() ?: JSONObject.NULL)
        }
        request("POST", "/chat/stop_stream", token = token, body = body)
    }

    /**
     * 加载已有会话的上下文（"重新进入会话"时调用，无需 PoW）。
     *
     * 依据 deepseek-android-reverse / 加载上下文_history_messages.md 验证结论：
     *   GET /api/v0/chat/history_messages?chat_session_id=<uuid>&scenario=MANUAL_RELOAD
     *   返回整棵消息树，并带 chat_session.current_message_id ——
     *   它正是下一轮 completion 的 parent_message_id 锚点（填 null 则开新分支、丢失前文）。
     *
     * @return Pair(current_message_id, 消息树)。current_message_id 缺失时为 null（降级为开新分支）。
     */
    data class HistoryMessage(
        val messageId: String,
        val parentId: String?,
        val role: String,
        val thinkingEnabled: Boolean,
        val searchEnabled: Boolean,
        val fragments: List<Pair<String, String>>   // type -> content（REQUEST / THINK / RESPONSE）
    )

    fun getHistoryMessages(
        token: String,
        chatSessionId: String,
        scenario: String = "MANUAL_RELOAD"
    ): Pair<String?, List<HistoryMessage>> {
        val path = "/chat/history_messages" +
            "?chat_session_id=${URLEncoder.encode(chatSessionId, "UTF-8")}" +
            "&scenario=${URLEncoder.encode(scenario, "UTF-8")}"
        val resp = request("GET", path, token = token)
        val bd = bizData(resp, "拉取历史消息")
        // current_message_id 在 data.biz_data.chat_session 下（整数，optString 自然转字符串）
        val curId = runCatching {
            bd.getJSONObject("chat_session").optString("current_message_id", "")
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        val arr = bd.optJSONArray("chat_messages") ?: JSONArray()
        val list = ArrayList<HistoryMessage>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val frags = ArrayList<Pair<String, String>>()
            val fa = o.optJSONArray("fragments") ?: JSONArray()
            for (j in 0 until fa.length()) {
                val f = fa.getJSONObject(j)
                val t = f.optString("type", "")
                val c = f.optString("content", "")
                if (c.isNotEmpty()) frags.add(t to c)
            }
            list.add(
                HistoryMessage(
                    messageId = o.optString("message_id", ""),
                    parentId = if (o.isNull("parent_id")) null else o.optString("parent_id", ""),
                    role = o.optString("role", ""),
                    thinkingEnabled = o.optBoolean("thinking_enabled", false),
                    searchEnabled = o.optBoolean("search_enabled", false),
                    fragments = frags
                )
            )
        }
        LogStore.i("NET", "history_messages: session=$chatSessionId, current_message_id=$curId, messages=${list.size}")
        return curId to list
    }

    // ═══════════════════════════════════════════
    //  发消息：PoW 挑战 -> 求解 -> completion(SSE)
    // ═══════════════════════════════════════════

    /**
     * 拉取 PoW 挑战。
     *
     * target_path 固定为 `/api/v0/chat/completion`，即使随后请求的是 regenerate /
     * edit_message —— 这不是笔误，而是抓包实证：官方客户端对这三个流式端点复用
     * 同一份 completion 挑战（edit_message 请求头 X-DS-PoW-Response 解出的
     * target_path 就是 /api/v0/chat/completion）。按实际路径去申请挑战反而会被拒。
     */
    fun createPowChallenge(
        token: String,
        targetPath: String = POW_TARGET_PATH
    ): PowChallenge {
        val resp = request(
            "POST", "/chat/create_pow_challenge", token = token,
            body = JSONObject().apply { put("target_path", targetPath) }
        )
        val ch = bizData(resp, "申请 PoW 挑战").getJSONObject("challenge")
        return PowChallenge(
            algorithm = ch.optString("algorithm", "DeepSeekHashV1"),
            challenge = ch.getString("challenge"),
            salt = ch.getString("salt"),
            signature = ch.getString("signature"),
            difficulty = ch.getInt("difficulty"),
            expireAt = ch.getLong("expire_at"),
            targetPath = ch.optString("target_path", targetPath)
        )
    }

    /** 把 PoW 结果打包成 X-DS-PoW-Response 头（base64 JSON）。 */
    fun buildPowHeader(ch: PowChallenge, answer: Int): String {
        val obj = JSONObject().apply {
            put("algorithm", ch.algorithm)
            put("challenge", ch.challenge)
            put("salt", ch.salt)
            put("answer", answer)
            put("signature", ch.signature)
            put("target_path", ch.targetPath)
        }
        // 用 android.util.Base64（API 1）而不是 java.util.Base64（API 26）：
        // 本模块 minSdk=24 且未开 desugaring，Android 7.x 上 java.util.Base64 会抛
        // NoClassDefFoundError —— 而这里是 completion 与 upload 求解 PoW 后必经的一步，
        // 挂了就是「7.x 上所有对话请求失败」。
        // NO_WRAP 与 java 的 getEncoder() 输出逐字节一致（不插换行）；
        // X-DS-PoW-Response 是 HTTP 头值，绝不能带换行。
        return android.util.Base64.encodeToString(
            obj.toString().toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
    }

    /**
     * 上传图片，返回 file_id（形如 file-xxxxxxxx-xxxx-...）。
     *
     * 抓包实证（DeepSeek Android 2.4.5，HAR proxypin_export_2026-09-11）：
     *   1. POST /chat/create_pow_challenge  body: {"target_path":"/api/v0/file/upload_file"}
     *   2. POST /file/upload_file  multipart/form-data（单个 file part，无其它字段）
     *      响应：data.biz_data.id = "file-<uuid>"（字段名是 id，不是 file_id）
     *   3. GET  /file/fetch_files?file_ids=<id> 轮询直到 status=="SUCCESS"
     *
     * 与 completion 一样必须先求解 PoW 并作为 X-DS-PoW-Response 头附上。target_path 按服务端
     * 约定填写实际目标端点 [POW_TARGET_UPLOAD]——上传单独申请挑战，不复用 completion 挑战。
     *
     * 已是 suspend，内部切到 Dispatchers.IO，可在任意协程上下文（含主线程）安全调用。
     *
     * @param onProgress PoW 求解进度回调，取值 [0, difficulty]；在调用方协程上下文执行。
     * @return 服务端分配的 file_id，可传给 [waitForFileReady] 与 completion 的 ref_file_ids。
     */
    suspend fun uploadImage(
        token: String,
        file: File,
        onProgress: suspend (Int) -> Unit = {}
    ): String = withContext(Dispatchers.IO) {
        // 校验必须发生在 PoW 之前：difficulty=144000 的暴力搜索一旦启动就不可回收，
        // 传错类型或超大文件白解一次是纯算力浪费。
        validateImageFile(file)

        var ch = createPowChallenge(token, POW_TARGET_UPLOAD)
        onProgress(0)
        var answer = solvePow(ch, onProgress)

        // 传输层重试：PoW 已求解，网络抖动不应导致重新求解——同一 answer 在 expireAt 前持续有效。
        // 业务错误（code/biz_code 非 0、4xx 明确拒绝）不重试，直接抛给调用方。
        var lastErr: Throwable? = null
        for (attempt in 1..MAX_UPLOAD_ATTEMPTS) {
            if (System.currentTimeMillis() >= ch.expireAt && attempt < MAX_UPLOAD_ATTEMPTS) {
                // 挑战过期 → answer 失效，重新申请并重新求解
                onProgress(0)
                ch = createPowChallenge(token, POW_TARGET_UPLOAD)
                answer = solvePow(ch, onProgress)
            }
            try {
                return@withContext doUploadFile(token, ch, answer, file)
            } catch (e: DeepSeekException) {
                if (e.httpCode !in TRANSIENT_HTTP_CODES) throw e
                lastErr = e
            } catch (e: IOException) {
                lastErr = e
            }
        }
        throw DeepSeekException(-1, "上传失败（已重试 $MAX_UPLOAD_ATTEMPTS 次）：${lastErr?.message ?: "未知错误"}")
    }

    /** 求解一次 PoW 挑战；失败抛 [DeepSeekException]。 */
    private suspend fun solvePow(ch: PowChallenge, onProgress: suspend (Int) -> Unit): Int {
        val answer = DeepSeekPow.solveWithProgress(ch.challenge, ch.salt, ch.expireAt, ch.difficulty, onProgress)
        if (answer < 0) {
            // 防御性兜底：服务端从同一 [0, difficulty) 空间生成 challenge，答案必然存在，
            // 正常不应触发。保留是为了避免拿到 -1 拼进 header 后产生更难排查的失败。
            throw DeepSeekException(-1, "PoW 求解失败（difficulty=${ch.difficulty}）")
        }
        return answer
    }

    /** 单次上传尝试：构造 multipart 请求并解析响应，返回 file_id。抛异常由上层决定是否重试。 */
    private fun doUploadFile(
        token: String,
        ch: PowChallenge,
        answer: Int,
        file: File
    ): String {
        val boundary = "----DeepSeekBound${System.nanoTime().toString(16)}"
        val filename = uploadFilename(file.name)
        val fileSize = file.length()

        val conn = URL(BASE + "/file/upload_file").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.applyClientHeaders(token)
            conn.setRequestProperty("x-model-type", MODEL_TYPE)
            conn.setRequestProperty("x-file-size", fileSize.toString())
            conn.setRequestProperty("X-Thinking-Enabled", "0")
            conn.setRequestProperty("X-DS-PoW-Response", buildPowHeader(ch, answer))
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.doOutput = true

            conn.outputStream.use { os ->
                // HAR 抓包实证：官方客户端只发一个 file part，**不带** model_type / file_type 字段。
                // 早前多发的字段让服务端解析失败（返回 biz_msg="empty filename"）。
                // part 头不加引号，与抓包形态一致（RFC 2231 允许两种写法，但此服务端解析器偏保守）。
                val partHeader = buildString {
                    append("--$boundary\r\n")
                    append("Content-Disposition: form-data; name=file; filename=$filename\r\n")
                    append("Content-Type: ").append(PART_CONTENT_TYPE).append("\r\n")
                    append("\r\n")
                }.toByteArray()
                os.write(partHeader)
                file.inputStream().use { inp -> inp.copyTo(os) }
                os.write("\r\n".toByteArray())
                os.write("--$boundary--\r\n".toByteArray())
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                throw DeepSeekException(code, conn.readErrorBody() ?: "HTTP $code")
            }
            val text = conn.readJsonBody()
            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw DeepSeekException(-1, "上传响应 JSON 解析失败：${e.message} body=${redactBody(text)}")
            }
            if (root.optInt("code", 0) != 0) {
                throw DeepSeekException(root.optInt("code", -1), root.optString("msg", "上传业务错误"))
            }
            val data = root.getJSONObject("data")
            if (data.optInt("biz_code", 0) != 0) {
                throw DeepSeekException(
                    data.optInt("biz_code", -1),
                    "上传业务错误 biz_msg=${data.optString("biz_msg", "")} body=${redactBody(text)}"
                )
            }
            // 抓包实证：字段名是 id（形如 file-<uuid>），不是 file_id。
            return bizData(root, "上传").getString("id")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 上传前校验：存在性 + 大小上限 + 后缀白名单 + 内容魔数。
     * 必须在 PoW 求解之前调用（见 [uploadImage] 注释）。
     */
    private fun validateImageFile(file: File) {
        if (!file.isFile) throw DeepSeekException(-1, "文件不存在或不是普通文件：${file.name}")
        val size = file.length()
        if (size == 0L) throw DeepSeekException(-1, "文件为空：${file.name}")
        if (size > MAX_IMAGE_BYTES) {
            throw DeepSeekException(-1, "图片超过 ${MAX_IMAGE_BYTES / (1024 * 1024)}MB 上限：${file.name}（${size} bytes）")
        }
        val ext = file.extension.lowercase()
        if (ext !in IMAGE_EXTENSIONS) {
            throw DeepSeekException(-1, "不支持的图片格式 .$ext：${file.name}")
        }
        if (!hasImageMagicNumber(file, ext)) {
            throw DeepSeekException(-1, "文件内容与扩展名 .$ext 不符（魔数校验失败）：${file.name}")
        }
    }

    /**
     * 读前若干字节判定魔数。按扩展名只校验对应的魔数，避免误拒合法文件
     *（HEIC/HEIF/AVIF 共用 ftyp box，只能判到 ISO-BMFF 家族，无法细分）。
     */
    private fun hasImageMagicNumber(file: File, ext: String): Boolean {
        val probe = ByteArray(24)
        val n = try {
            file.inputStream().use { it.read(probe) }
        } catch (e: IOException) {
            return false
        }
        if (n < 12) return false
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun eq(offset: Int, sig: ByteArray) =
            n >= offset + sig.size && probe.copyOfRange(offset, offset + sig.size).contentEquals(sig)
        return when (ext) {
            "jpg", "jpeg" -> eq(0, hex("FFD8FF"))
            "png" -> eq(0, hex("89504E470D0A1A0A"))
            "gif" -> eq(0, hex("47494638"))                              // GIF87a / GIF89a
            "webp" -> eq(0, hex("52494646")) && eq(8, hex("57454250"))  // RIFF....WEBP
            "bmp" -> eq(0, hex("424D"))
            "heic", "heif", "avif" -> eq(4, hex("66747970"))             // ftyp
            else -> true
        }
    }

    /**
     * 生成上传用的 ASCII 文件名，形态对齐抓包实证：<ascii 原名>_<19 位随机数>.<ext>
     *（官方示例 gradient_7716202239397589772.webp）。
     *
     * 随机后缀保证同轮多张同名图片不互相覆盖；纯 ASCII 避免中文/引号/反斜杠让服务端
     * 解析出空 filename（历史缺陷：biz_msg="empty filename"）。
     */
    private fun uploadFilename(name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0 && dot < name.length - 1) name.substring(dot) else ""
        val cleanBase = asciiSafeFilename(base).ifEmpty { "image" }
        val cleanExt = if (ext.isNotEmpty()) asciiSafeFilename(ext) else ""
        return "${cleanBase}_${random19Digits()}$cleanExt"
    }

    /** 生成 19 位数字随机串；区间 [1e18, 9e18] 内的 Long 恒为 19 位十进制数。 */
    private fun random19Digits(): String {
        val r = java.security.SecureRandom()
        var v: Long
        do {
            v = r.nextLong()
        } while (v !in 1_000_000_000_000_000_000L..9_000_000_000_000_000_000L)
        return v.toString()
    }

    /**
     * 轮询文件解析状态直到 SUCCESS，返回 provider 上报的 token_usage（-1 表示响应未携带）。
     *
     * 依据 HAR 抓包：上传后 status 经历 PENDING → PARSING → SUCCESS，同时 audit_result
     * 从 unknown 变为 pass；服务端把图片转成视觉特征后写入 token_usage
     *（示例：一张 840x840 渐变图约 349 tokens），后续 completion 通过 ref_file_ids 引用
     * 即按该 token 计费。
     *
     * 除 status 外还校验 audit_result：解析成功但审核被拦时若不在这里报，
     * completion 阶段失败会让用户拿到指向「发送消息」的误导性错误。
     *
     * @param timeoutMs  最长等待时间，默认 30s
     * @param intervalMs 轮询间隔，默认 500ms
     * @throws DeepSeekException 超时、状态异常、审核未通过或响应解析失败
     */
    suspend fun waitForFileReady(
        token: String,
        fileId: String,
        timeoutMs: Long = 30_000L,
        intervalMs: Long = 500L
    ): Long = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: String? = null
        while (true) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) {
                // 附带最后一次错误原因：否则真实故障会被 30s 超时掩盖
                throw DeepSeekException(
                    -1,
                    "文件解析超时（${timeoutMs}ms）：$fileId" + (lastError?.let { "，最后一次错误：$it" } ?: "")
                )
            }
            try {
                val resp = request("GET", "/file/fetch_files?file_ids=$fileId", token = token)
                val bd = bizData(resp, "查询文件状态")
                // 兼容两种可能结构：{files:[{...}]} 或 {file:{...}}
                val info = bd.optJSONArray("files")?.optJSONObject(0)
                    ?: bd.optJSONObject("file")
                    ?: bd
                when (info.optString("status", "")) {
                    "SUCCESS" -> {
                        val audit = info.optString("audit_result", "").lowercase()
                        if (audit.isNotEmpty() && audit != "pass" && audit != "unknown") {
                            throw DeepSeekException(-1, "图片未通过内容审核（audit_result=$audit）：$fileId")
                        }
                        return@withContext info.optLong("token_usage", -1)
                    }
                    "ERROR", "FAILED" -> {
                        throw DeepSeekException(-1, "文件解析失败：$fileId")
                    }
                    // PENDING / PARSING / 空 → 继续轮询
                    else -> Unit
                }
            } catch (e: DeepSeekException) {
                // 只放过明确的瞬时错误；其它直接抛，避免被轮询吞掉
                if (e.httpCode in TRANSIENT_HTTP_CODES) {
                    lastError = "HTTP ${e.httpCode} ${e.message}"
                } else {
                    throw e
                }
            } catch (e: IOException) {
                lastError = e.message
            }
            delay(minOf(intervalMs, remain))
        }
        // while 只可能通过 return@withContext 或 throw 退出；补一行仅用于满足返回类型推断
        error("unreachable: 解析循环异常退出")
    }


    /**
     * 把文件名里的非 ASCII 字符替换成 `_`，避免中文/日文/emoji 等进入 HTTP 头后
     * 服务端按 ASCII 解析失败（DeepSeek 抓包实证：服务端返回 biz_msg="empty filename"）。
     * 保留扩展名，供 [uploadFilename] 拼接后缀。
     */
    private fun asciiSafeFilename(name: String): String {
        if (name.none { it.code > 127 }) return name
        fun sanitize(s: String): String = buildString(s.length) {
            for (c in s) append(if (c.code in 0x20..0x7e && c != '"' && c != '\\') c else '_')
        }
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val cleanBase = sanitize(base).ifEmpty { "image" }
        val cleanExt = if (dot > 0 && dot < name.length - 1) sanitize(name.substring(dot)) else ""
        return cleanBase + cleanExt
    }


    /**
     * 发送一条消息并流式接收 SSE 回复。
     *
     * 调用约定：必须在后台线程调用（内部会做网络请求 + PoW 暴力求解，可能耗时数秒）。
     * SSE 采用 path-based 增量格式：
     *   {"p":"response/fragments/-1/content","o":"APPEND","v":"片段"} 设定当前路径并追加
     *   {"v":"片段"} 无 p 时沿用上一路径（APPEND）
     * 思考过程片段 type=THINK，正式回复以 response/content 等叶子路径结尾；
     * 结尾还有 event: title（会话标题）、event: close（收尾）。
     *
     * 请求体口径（2.7.5 抓包 proxypin_export_2026-11-10.har 实证）：除基础字段外
     * 还必须带 `shumei_device_id`（数美 SDK 设备指纹，与登录 body 的 device_id 同源同值）。
     * 该值取自官方 App prefs（见 [OfficialAppData.smDeviceId]）；读不到时不发该字段
     * ——发空串等于自报「伪造客户端」，缺失字段反而更接近普通第三方行为。
     *
     * @param thinkingEnabled 是否开启深度思考；@param searchEnabled 是否开启联网搜索。
     */
    fun sendMessage(
        token: String,
        chatSessionId: String,
        prompt: String,
        thinkingEnabled: Boolean = true,
        searchEnabled: Boolean = false,
        parentMessageId: String? = null,
        refFileIds: List<String>? = null,
        jsonOnlyToolProtocol: Boolean = false
    ): Flow<MessageEvent> {
        // completion 请求体（字段依据 2.7.5 抓包 proxypin_export_2026-11-10.har）
        val body = JSONObject().apply {
            put("chat_session_id", chatSessionId)
            // parent_message_id 服务端期望 u32；无父消息（新建会话）时为 JSON null。
            // 防御：上游可能传入字面量字符串 "null" 或非数字 id，必须归一化，
            // 否则会发出字符串 "null" 触发 HTTP 422 (expected u32)。
            put("parent_message_id", normalizeMessageId(parentMessageId) ?: JSONObject.NULL)
            put("prompt", prompt)
            put("ref_file_ids", refFileIds?.let { ids ->
                JSONArray().apply { ids.forEach { put(it) } }
            } ?: JSONArray())
            put("thinking_enabled", thinkingEnabled)
            put("search_enabled", searchEnabled)
            put("audio_id", JSONObject.NULL)
            put("preempt", false)
            put("model_type", "default")
            put("action", JSONObject.NULL)
            OfficialAppData.smDeviceId().takeIf { it.isNotEmpty() }
                ?.let { put("shumei_device_id", it) }
        }
        return streamChat(
            "/chat/completion",
            token,
            body,
            "prompt长度=${prompt.length}",
            // 父 id 为 null（新会话首轮）视作 0 → 本轮助手 id = 2（用户=1、助手=2）。
            // 服务端不回传 id 时靠它保住续聊链。
            fallbackMessageId = ((normalizeMessageId(parentMessageId) ?: 0L) + 2L)
                .takeIf { it in 1L..UInt.MAX_VALUE.toLong() }?.toString(),
            jsonOnlyToolProtocol = jsonOnlyToolProtocol
        )
    }

    /**
     * 重新生成某条助手回复（真实接口，非「重发 prompt」模拟）。
     *
     * 抓包实证：
     *   POST /api/v0/chat/regenerate
     *   {"chat_session_id":"...","child_message_id":4,
     *    "thinking_enabled":true,"search_enabled":true,"user_options":null}
     *   -> text/event-stream，与 completion 完全同构的 path-based 增量 SSE
     *
     * 关键语义：`child_message_id` 是**被重新生成的那条助手消息 id**，服务端据此
     * 在同一父节点下新建兄弟分支，因此客户端的分支树能与服务端消息树严格对齐；
     * 而旧实现用 completion 重发 prompt，会额外插入一条用户消息，导致分支错位。
     *
     * 调用约定：必须在后台线程调用（内部含 PoW 求解）。
     */
    fun regenerate(
        token: String,
        chatSessionId: String,
        childMessageId: String,
        thinkingEnabled: Boolean = true,
        searchEnabled: Boolean = false
    ): Flow<MessageEvent> {
        val cid = normalizeMessageId(childMessageId)
        if (cid == null) {
            return flow {
                emit(MessageEvent.Error(DeepSeekException(-1, "重新生成失败：无效的 child_message_id=$childMessageId")))
            }
        }
        val body = JSONObject().apply {
            put("chat_session_id", chatSessionId)
            put("child_message_id", cid)
            put("thinking_enabled", thinkingEnabled)
            put("search_enabled", searchEnabled)
            put("user_options", JSONObject.NULL)
        }
        return streamChat("/chat/regenerate", token, body, "regenerate child=$cid")
    }

    /**
     * 编辑并重发某条用户消息（真实接口，非「改文案后当新消息发」模拟）。
     *
     * 抓包实证：
     *   POST /api/v0/chat/edit_message
     *   {"chat_session_id":"...","message_id":6,"prompt":"9994",
     *    "thinking_enabled":true,"search_enabled":true,
     *    "client_stream_id":"20260731-281387280003893c","action":null}
     *   -> text/event-stream，与 completion 完全同构的 path-based 增量 SSE
     *
     * 关键语义：`message_id` 是**被编辑的那条用户消息 id**。服务端在该消息的父节点下
     * 新建一条「用户消息(改后文案) + 助手回复」的兄弟分支，原消息及其子树保留为另一分支。
     * 旧实现把改后文案当普通新消息发，会接在对话末尾而不是原位分叉——树形因此错位。
     *
     * @param messageId 被编辑的用户消息 id
     * @param prompt    编辑后的新文案
     */
    fun editMessage(
        token: String,
        chatSessionId: String,
        messageId: String,
        prompt: String,
        thinkingEnabled: Boolean = true,
        searchEnabled: Boolean = false,
        jsonOnlyToolProtocol: Boolean = false
    ): Flow<MessageEvent> {
        val mid = normalizeMessageId(messageId)
        if (mid == null) {
            return flow {
                emit(MessageEvent.Error(DeepSeekException(-1, "编辑重发失败：无效的 message_id=$messageId")))
            }
        }
        val body = JSONObject().apply {
            put("chat_session_id", chatSessionId)
            put("message_id", mid)
            put("prompt", prompt)
            put("thinking_enabled", thinkingEnabled)
            put("search_enabled", searchEnabled)
            put("client_stream_id", newClientStreamId())
            put("action", JSONObject.NULL)
        }
        return streamChat(
            "/chat/edit_message",
            token,
            body,
            "edit message=$mid prompt长度=${prompt.length}",
            jsonOnlyToolProtocol = jsonOnlyToolProtocol,
        )
    }

    /**
     * 生成 client_stream_id（客户端侧流标识，用于服务端去重/续传）。
     *
     * 抓包样本格式：`20260731-281387280003893c` = 当日日期(yyyyMMdd) + '-' + 16 位小写十六进制。
     *
     * 后段 16 hex 拆为「高 8 位时间 + 低 8 位随机」：
     *  - 高 8 位取当前毫秒时间戳（同一会话内天然单调递增），满足服务端对顺序/去重的潜在校验；
     *  - 低 8 位随机，保证唯一、避免并发/回放碰撞。
     * 整体仍为「日期-16hex」同构结构，与抓包样本格式一致。
     */
    private fun newClientStreamId(): String {
        val date = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date())
        // 高 8 位：毫秒时间戳低 32 位，toString(16) 已无符号，padStart 补到 8 位
        val timePart = (System.currentTimeMillis() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
        // 低 8 位：随机，保证唯一性
        val rnd = java.util.Random()
        val randPart = buildString {
            repeat(8) { append("0123456789abcdef"[rnd.nextInt(16)]) }
        }
        return "$date-$timePart$randPart"
    }

    /** 把可能为 "null"/空串/非数字的 id 归一化为服务端期望的 u32；不合法返回 null。 */
    private fun normalizeMessageId(id: String?): Long? = id
        ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        ?.toLongOrNull()
        ?.takeIf { it in 0..UInt.MAX_VALUE.toLong() }

    /**
     * 是否为合法的服务端消息 id：必须能解析成 1..u32 的正整数。
     *
     * SSE 的 data 帧里带 "id" 字段的并不只有消息——生成/上传的文件同样是
     * {"id":"file-<uuid>", ...}。把文件 id 误认成助手消息 id 会造成三连打击：
     *  1. 下一轮 parent_message_id 被 [normalizeMessageId] 归一化成 null，服务端当成
     *     「开新分支」，历史上下文全丢（表现为「没有加载上下文 / 回复链断裂」）；
     *  2. 前端 assignMessageIds 的 parseInt 得 NaN，消息树的 id / parentId 被打散；
     *  3. 脏值被持久化进会话的 current_message_id，冷启动后继续用错锚点，错误自我延续。
     *
     * 已实证：会话 cda8f167… 的 Chat/ds_sessions.json 里 current_message_id 就是
     * "file-ba62e46c-7852-462e-bf6c-4220c6b5e453"，其后该会话消息日志的 id 链在 14 处
     * 断裂，之后所有消息 id 均为空。
     */
    private fun isMessageId(id: String?): Boolean {
        val n = id?.toLongOrNull() ?: return false
        return n in 1L..UInt.MAX_VALUE.toLong()
    }

    /**
     * completion / regenerate 共用的流式管线：PoW 挑战 -> 求解 -> POST -> SSE 增量解析。
     *
     * 两个接口的响应格式完全同构，唯一差异是 endpoint 与请求体，故此处统一实现，
     * 避免 SSE 解析逻辑出现两份实现而漂移。
     *
     * @param endpoint 相对路径，如 "/chat/completion"、"/chat/regenerate"
     * @param body     已构造好的请求体
     * @param logHint  日志里用于区分来源的简短说明
     * @param fallbackMessageId 服务端未回传消息 id 时的推导值（仅 completion 有意义）。
     *   DeepSeek 每轮固定新建「用户(+1) + 助手(+1)」两条，故本轮助手 id = 父 id + 2；
     *   regenerate / edit_message 是分支语义、id 不可推导，传 null 表示不兜底。
     */
    private fun streamChat(
        endpoint: String,
        token: String,
        body: JSONObject,
        logHint: String,
        fallbackMessageId: String? = null,
        /** 只接受 JSON 协议的工具调用（网关 /v1 专用）。 */
        jsonOnlyToolProtocol: Boolean = false
    ): Flow<MessageEvent> = channelFlow<MessageEvent> {
        // 1) 取 PoW 挑战（三个流式端点共用 completion 的 target_path，见 POW_TARGET_PATH）
        val ch = createPowChallenge(token)

        // 2) 求解（纯 Kotlin，后台 IO 线程，带进度回调）
        val answer = DeepSeekPow.solveWithProgress(
            ch.challenge, ch.salt, ch.expireAt, ch.difficulty
        ) { tried -> send(MessageEvent.PowProgress(tried, ch.difficulty)) }
        if (answer < 0) {
            send(MessageEvent.Error(DeepSeekException(-1, "PoW 求解失败（difficulty=${ch.difficulty}）")))
            return@channelFlow
        }
        val powHeader = buildPowHeader(ch, answer)

        // 3) 发起请求
        val bodyStr = body.toString()
        LogStore.i("SSE", "POST $endpoint 请求体($logHint): ${bodyStr.take(4000)}")

            val conn = URL(BASE + endpoint).openConnection() as HttpURLConnection
            // 取消即断连：下方 reader.readLine() 是阻塞 socket 读，Job.cancel() 不会中断它，
            // 取消信号要等「下一个 SSE chunk 到达」才被观察到（最坏 = readTimeout 300s）——
            // 用户侧表现就是「点停止后按钮很久才反转」。disconnect() 关掉底层 socket 后，
            // 阻塞读立刻抛 IOException，及时冒泡到 ChatBridge 的 catch(isStopping) 发 stopped。
            // 必须注册在「开始读」之前，否则 cancel 发生在读完之后就白挂了。
            currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) runCatching { conn.disconnect() }
            }
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 300_000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("x-client-platform", PLATFORM)
            conn.setRequestProperty("x-client-version", VERSION)
            conn.setRequestProperty("x-client-locale", LOCALE)
            // 2.7.5 口径：x-rangers-id 恒为空串；x-device-id 不随 completion 发送
            // （官方只随设备类端点带），x-device-model 恒带。
            conn.setRequestProperty("x-rangers-id", "")
            DeviceIdGenerator.deviceModel().takeIf { it.isNotEmpty() }
                ?.let { conn.setRequestProperty("x-device-model", it) }
            conn.setRequestProperty("x-client-bundle-id", BUNDLE_ID)
            conn.setRequestProperty("x-client-timezone-offset", TZ_OFFSET)
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("X-DS-PoW-Response", powHeader)
            conn.doOutput = true
            conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(bodyStr) } }

            // 直接读输入流，不用 responseCode（避免部分 Android 版本提前消费 SSE 缓冲区）
            val httpStream: java.io.InputStream
            try {
                httpStream = conn.inputStream
                LogStore.d("SSE", "<<< HTTP 响应流已打开, 开始读取 SSE")
            } catch (e: Exception) {
                val code = runCatching { conn.responseCode }.getOrDefault(-1)
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                conn.disconnect()
                send(MessageEvent.Error(DeepSeekException(code, err ?: "HTTP $code")))
                return@channelFlow
            }

            // 4) 流式解析 SSE —— SSEPatcher + iter_sse_events + render
            //   - 每条 data: 当作 path-based 增量 patch {"p":路径,"o":操作,"v":值}
            //   - SSEPatcher 还原嵌套响应树（response 根 → fragments → 各 fragment）
            //   - 收集器有状态：缺 p 复用上一条 path，缺 o 复用上一条 op（缺省 APPEND）
            //   - 末端再用 render() 按客户端顺序归并出「思考过程 + 正式回复」
            val patcher = SSEPatcher()
            // 助手 id 与用户 id 分槽记录：混用一个变量会被后到的事件覆盖（先拿到助手 6、
            // 又被用户 5 覆盖回去），续聊锚点就指向了用户消息，下一轮 parent_message_id 偏一格。
            var capturedRespId: String? = null
            var capturedReqId: String? = null
            var prevThink = ""
            var prevContent = ""

            // 把已分帧的单个 SSE 事件（eventName, data 文本）喂给 patcher，并实时发射增量
            suspend fun handleEvent(eventName: String?, dataStr: String) {
                if (dataStr.isBlank()) return
                if (dataStr.trim() == "[DONE]") return
                val d = runCatching { JSONObject(dataStr) }.getOrNull() ?: return

                // 处理 hint 事件（错误提示、限流等）
                if (eventName == "hint" && d.optString("type") == "error") {
                    val errMsg = d.optString("content", "未知错误")
                    val reason = d.optString("finish_reason", "")
                    LogStore.e("SSE", "hint 错误: $errMsg (reason=$reason)")
                    // 错误响应的 message_id 无效，清除以防被当作 parentMessageId
                    capturedRespId = null
                    capturedReqId = null
                    send(MessageEvent.Error(DeepSeekException(0, "$errMsg${if (reason.isNotEmpty()) " ($reason)" else ""}")))
                    return
                }

                // 处理 close 事件（服务端请求关闭连接，可能携带重试策略）
                // 注意：这里【不能】立即 send(Done/AutoRetry) 结束事件流！
                // close 只是流中的一个事件，之后可能还有数据行，且流结束后还有统一的收尾逻辑
                // （extractToolCalls → render → send(ToolCall) → send(Done)）。
                // 若在此提前发 Done，ChatBridge 的 stream.collect 会 return@collect 提前退出，
                // 后续收尾发的 ToolCall 事件无人消费，channelFlow 挂起 → 工具不执行、isBusy 卡死。
                // 且 AutoRetry 在 ChatBridge 尚无处理分支（被 else 吞掉），发了同样卡死。
                // 故 close 仅记录日志，收尾逻辑照常处理。
                if (eventName == "close") {
                    val clickBehavior = d.optString("click_behavior", "")
                    val autoResume = d.optBoolean("auto_resume", false)
                    LogStore.i("SSE", "close 事件: click_behavior=$clickBehavior, auto_resume=$autoResume（仅记录，不打断事件流）")
                    return
                }

                // 提取 parent/response 消息 id 锚点（best-effort，对齐 py 的 meta 回传）
                val respId = d.optString("response_message_id", "").takeIf { it.isNotEmpty() }
                val reqId = d.optString("request_message_id", "").takeIf { it.isNotEmpty() }
                val maybeId = respId ?: reqId
                    ?: d.optString("id", "").takeIf { it.isNotEmpty() }
                    ?: runCatching { d.getJSONObject("biz_data") }.getOrNull()
                        ?.optString("id", "")?.takeIf { it.isNotEmpty() }
                if (maybeId != null) {
                    if (isMessageId(maybeId)) {
                        if (respId != null) capturedRespId = maybeId else capturedReqId = maybeId
                    } else {
                        // 非 1..u32 的 id 一律忽略（最典型是文件 id）：放进捕获槽
                        // 会让整条回复链断裂，详见 [isMessageId]。
                        LogStore.w("SSE", "忽略非法消息 id（非 1..u32，疑似文件 id）: $maybeId")
                    }
                }

                patcher.feedEvent(eventName, d, dataStr)

                // 实时增量：与 py 的 render() 一致，仅发射自上次以来的新增片段
                val (think, content) = patcher.render()
                if (think.length > prevThink.length) {
                    val delta = think.substring(prevThink.length)
                    if (delta.isNotEmpty()) {
                        send(MessageEvent.Thinking(delta))
                        prevThink = think
                    }
                }
                if (content.length > prevContent.length) {
                    val delta = content.substring(prevContent.length)
                    if (delta.isNotEmpty()) {
                        send(MessageEvent.Content(delta))
                        prevContent = content
                    }
                }
            }

            // 逐行读取（对齐 py 的 iter_sse_events）：空行为事件边界，':' 注释(心跳)忽略，
            // event:/data: 跨多非空行仍属同一事件。
            val reader = httpStream.bufferedReader(Charsets.UTF_8)
            // 诊断日志：完整累积整条 SSE 响应体（不做截断）
            val rawBody = StringBuilder()
            try {
                var eventName: String? = null
                val dataLines = ArrayList<String>()
                var line = reader.readLine()
                while (line != null) {
                    // 取消检查点：两次阻塞读之间唯一能观察到 cancel 的挂起点。
                    // 断连钩子已让阻塞读抛 IOException，这里再 ensureActive 是第二道保险：
                    // 保证取消后不再进入下一次 readLine，也不会继续累积 rawBody。
                    currentCoroutineContext().ensureActive()
                    rawBody.appendLine(line)
                    when {
                        line.isEmpty() -> {
                            if (eventName != null || dataLines.isNotEmpty()) {
                                handleEvent(eventName, dataLines.joinToString("\n"))
                                eventName = null
                                dataLines.clear()
                            }
                        }
                        line.startsWith(":") -> { /* 心跳/注释行忽略，不打断事件分组 */ }
                        line.startsWith("event:") -> eventName = line.substring(6).trim()
                        line.startsWith("data:") -> dataLines.add(line.substring(5).trim())
                    }
                    line = reader.readLine()
                }
                if (eventName != null || dataLines.isNotEmpty()) {
                    handleEvent(eventName, dataLines.joinToString("\n"))
                }
            } finally {
                runCatching { reader.close() }
            }
            // 只记长度 + 头尾，别把整个响应体塞进日志缓冲：长对话可达数 MB，
            // 而缓冲只限条数不限制单条大小，累积起来会把 Java 堆撑爆（OOM）。
            LogStore.i("SSE", "原始响应体: ${rawBody.length} 字符, 尾部: ${rawBody.takeLast(500)}")
            // 响应状态码（流已读完，安全获取）
            val respCode = runCatching { conn.responseCode }.getOrDefault(-1)
            LogStore.i("SSE", "HTTP 响应码: $respCode")
            conn.disconnect()

            // Token 看板：provider 上报的累计 token 用量（response.accumulated_token_usage）。
            // 仅在 provider 携带该字段时发射；未携带则不发 Usage，上层继续用启发式估算。
            // 注意：DeepSeek 只回传总数，无 prompt/completion 拆分，这里必须本地拆。
            // 拆分方向是关键（踩过的坑）：totalTokens 是服务端**累积上下文 + 本轮产出**的用量，
            // 所以要用**本地可测**的本轮产出长度估 completion，再从 total 反推 prompt。
            // 反过来做（只把本轮输入当 prompt、让 completion 吃下整个累积上下文）会输出
            // 「3 个字的回复 = 24000 completion_tokens」——真机实测复现过，客户端成本口径全错。
            // 两个数仍是估算，故标记 providerUsageOnly=true 让 ChatBridge 跳过 calibrate
            // （避免噪声污染压缩阈值），但看板照常展示。
            val totalTokens = patcher.accumulatedTokenUsage()
            if (totalTokens >= 0) {
                // completion 估算：以本轮**实际产出**的字符数为基准（与 ContextCompactor 同口径
                // chars/3+12，+12 是单条消息的框架开销）。思考区与正文都算产出；
                // 纯工具调用轮正文为空，用调用名+参数长度兜底。
                val (usageThink, usageContent) = patcher.render()
                var completionChars = usageThink.length + usageContent.length
                if (completionChars == 0) {
                    completionChars = patcher.extractToolCalls().sumOf { (_, n, a) -> n.length + a.length }
                }
                val (estPrompt, estCompletion) = splitAccumulatedUsage(totalTokens, completionChars)
                send(
                    MessageEvent.Usage(
                        promptTokens = estPrompt,
                        completionTokens = estCompletion,
                        totalTokens = totalTokens,
                        reasoningTokens = -1,
                        cacheReadTokens = -1,
                        providerUsageOnly = true,
                    )
                )
                LogStore.i(
                    "TOKEN",
                    "DeepSeek usage: total=$totalTokens (真实) prompt≈$estPrompt " +
                        "completion≈$estCompletion (由本轮产出 " + completionChars + " 字符反推)"
                )
            }

            // 助手消息 id：SSE 回传优先；缺失时用 [fallbackMessageId] 推导。
            // 推导的前提是本轮确实产出了助手消息（正文/思考/原生工具调用非空）——
            // 服务端没落库时不该声称某个 id 存在，否则下一轮会指向一条不存在的消息。
            // 推导不出就不回传 MessageId：锚点保持不动，好过把一个错值写进
            // parent_message_id 导致下一轮被服务端当成「开新分支」（历史全丢）。
            val producedAssistant = patcher.render().let { (t, c) -> t.isNotEmpty() || c.isNotEmpty() } ||
                patcher.extractToolCalls().isNotEmpty()
            val sseMessageId = capturedRespId ?: capturedReqId
            val msgId = sseMessageId ?:
                if (endpoint == "/chat/completion" && producedAssistant && isMessageId(fallbackMessageId)) fallbackMessageId
                else null
            if (msgId != null) {
                LogStore.i(
                    "SSE",
                    "助手消息 id=$msgId（${if (sseMessageId != null) "SSE 回传" else "由父 id 推导"}）"
                )
                // 只在「助手 id 与请求 id 确实是两条不同消息」时才带上 requestId：
                // 回退路径下 msgId 本身就取自 capturedReqId，再带上会把它当成 user id 记错。
                val reqForUser = capturedReqId?.takeIf { it != msgId }
                send(MessageEvent.MessageId(msgId, reqForUser))
            } else {
                LogStore.w("SSE", "未取到助手消息 id：parent_message_id 锚点保持不动")
            }
            // 检查是否有 tool_calls（function calling）
            val toolCalls = patcher.extractToolCalls()
            LogStore.i("TOOL", "SSE 结束，extractToolCalls() 发现 ${toolCalls.size} 个片段级 tool_call")
            for ((id, name, args) in toolCalls) {
                send(MessageEvent.ToolCall(id, name, args))
            }
            val (finalThink, finalContent) = patcher.render()
            LogStore.i("TOOL", "render() 最终内容长度: think=${finalThink.length} content=${finalContent.length}")
            LogStore.d("TOOL", "最终内容全文: ${finalContent.take(2000)}")
            // 如果片段中没有原生 tool_call，尝试从文本内容中解析文本级 JSON 工具调用
            // 文本级解析作为 fallback（DeepSeek 可能不总是产生原生 tool_call 片段）
            if (toolCalls.isEmpty()) {
                // 文本级解析 fallback（DeepSeek 逆向协议常把工具调用以纯文本 JSON 输出）。
                // 只从正文（finalContent）解析 tool_calls：
                //  - 思考区（finalThink）里的 tool_calls 不执行——那是模型的内部推理/草稿，
                //    不一定代表最终要发起的调用；误执行会导致重复调用或执行了模型放弃的计划。
                //  - 模型在思考里复述的同一段 JSON 也因此不会产生重复解析。
                // 按 (id, name, arguments) 三元组去重，防御同段内出现完全相同的重复条目。
                val parsed = parseToolCallFromText(finalContent, jsonOnly = jsonOnlyToolProtocol)
                        .distinctBy { it.first to (it.second to it.third) }
                LogStore.i("TOOL", "parseToolCallFromText() 发现 ${parsed.size} 个文本级 tool_call")
                if (parsed.isEmpty()) {
                    // 无工具调用，正常结束
                    send(MessageEvent.Done(finalThink, finalContent))
                } else {
                    var cleanedThink = finalThink
                    var cleanedContent = finalContent
                    for ((id, name, args) in parsed) {
                        LogStore.i("TOOL", "解析到工具调用: name=$name args=$args")
                        send(MessageEvent.ToolCall(id, name, args))
                        // 从各自所在文本中移除已提取的 JSON 块（含外层 markdown 代码块 ```json ... ```）
                        cleanedThink = removeToolCallJson(cleanedThink)
                        cleanedContent = removeToolCallJson(cleanedContent)
                    }
                    // 发送 Done 触发 ChatBridge 自动续聊
                    // 即使清洗后文本为空也发送 Done，由 ChatBridge 根据 pendingToolResult 决定是否续聊
                    send(MessageEvent.Done(cleanedThink, cleanedContent))
                }
            } else {
                // 原生片段已有 tool_call，render() 已排除其 JSON 文本，正常结束
                send(MessageEvent.Done(finalThink, finalContent))
            }
        }.flowOn(Dispatchers.IO).catch {
            // 必须落日志：这条通道的异常原先只 emit 给上层，LogStore 里一条都不留 ——
            // 而气泡末端写着「详情见日志页」，用户点进去会是空的。
            // 带上类型、msg 与首个栈帧，够在日志页对上这一条。
            val where = it.stackTrace.firstOrNull()
                ?.let { fr -> " at=" + fr.className + "." + fr.methodName + ":" + fr.lineNumber } ?: ""
            LogStore.e("SSE", "流异常 " + it.javaClass.name + " msg=" + it.message + where)
            emit(MessageEvent.Error(it))
        }
}

/**
 * 把 provider 回传的「累积 token 用量」拆成 OpenAI 口径的 (prompt, completion)。
 *
 * DeepSeek 逆向只回 `accumulated_token_usage`（服务端**累积上下文 + 本轮产出**），没有拆分，
 * 本地唯一**可测**的量是本轮实际产出的字符数，于是：
 *  - completion ≈ 产出字符数 / 3（只取内容部分：回复没有 prompt 侧的消息框架开销，
 *    且加常数会让「空产出」也声称消耗了若干 token，破坏「短回复 ⇒ 短 completion」这条性质）
 *  - prompt = total − completion（即累积上下文 —— 这才是客户端做成本核算时要的数）
 *
 * 反方向拆（把本轮输入当 prompt）会让 completion 吃下整个历史，真机实测出现过
 * 「3 个字的回复 = 24000 completion_tokens」，客户端的成本口径全错。**别改回去。**
 * 两个数仍是估算，调用方必须标 `providerUsageOnly=true`（跳过 tokenScale 校准）。
 *
 * @return (promptTokens, completionTokens)，恒有 prompt + completion == total；total <= 0 时返回 (0, 0)
 */
internal fun splitAccumulatedUsage(totalTokens: Int, completionChars: Int): Pair<Int, Int> {
    if (totalTokens <= 0) return 0 to 0
    val completion = (completionChars / 3).coerceIn(1, totalTokens)
    return (totalTokens - completion) to completion
}

/**
 * DeepSeek 中文四行协议文本级解析（分支：不兼容 JSON 兜底——OpenAI 走原生 function calling，不经此路径）。
 * Web 自动化后端复用同一解析器解析站点回复里的调用段（见 WebAutomationClient）。
 * 「数据」段是完整参数 JSON 对象，按 JSON 规则转义。
 * @param jsonOnly 只接受 JSON 协议。网关（/v1 OpenAI 兼容）专用：它在提示词里教模型
 *   写 JSON，DSML / 简化标签 / 中文四行就都成了**格式错误**。不禁用的话 DSML 会先命中 XML
 *   分支、被当成合法调用正常执行 —— 客户端看到的行为与提示词宣称的格式不一致，
 *   模型也永远学不会正确格式（错了也没反馈）。App 内部路径保持三协议全认。
 * @return (callId, name, argumentsJson) 列表；无则返回空列表。
 */
internal fun parseToolCallFromText(
    text: String,
    jsonOnly: Boolean = false,
): List<Triple<String, String, String>> {
    // 「工具解析器」自定义模板优先：人设里写了占位符样板 / `regex:` 正则时，先用它
    // 从正文抠出 (id, name, args)。命中即返回，未命中 / 模板非法一律继续下面的内置四套解析
    // ——绝不把「模板没匹配上」当成「本轮没有工具调用」，否则写错一个标签就静默吞掉整轮调用。
    // jsonOnly（OpenAI 兼容网关）禁用：网关教的是纯 JSON 协议，自定义模板与网关客户端的
    // 声明形态冲突；且人设协议段本来就只对 DeepSeek / Web 文本协议后端生效。
    if (!jsonOnly) {
        val tpl = com.mcp.core.prompt.PresetPromptOverride.customToolParser
        val custom = com.mcp.toolbox.CustomToolParser.parse(tpl, text)
        if (custom.isNotEmpty()) {
            return custom.map { Triple(it.callId, it.name, it.argumentsJson) }
        }
    }
    // 中文四行协议解析可能抛 ToolArgsParseException（如「数据」段不是合法 JSON 对象）。
    // 捕获后转成 ("" , "error", argumentsJson) 的 ToolCall envelope——
    // 该 envelope 会走正常工具执行链路，ChatBridge 按 name="error" 查不到工具时
    // 返回「unknown tool: error」，错失真正的格式提示。因此这里不抛异常，
    // 而是返回一条 name="__parse_error__" 的特殊调用，由上层将其作为错误结果回传模型。
    return try {
        // 四套协议并存：XML 优先，未命中则试 JSON（第三套风格），再试简化标签，
        // 最后回退中文四行协议。全部都认，不强制其一——提示词层只决定教模型用哪套；
        // 风格与预设正交（用户偏好 > 预设声明），不存在「某预设只能用某个解析器」。
        // jsonOnly：网关路径只认 JSON，XML / 简化标签一律不解析 ——
        // 让它们落进「协议痕迹」检测，由端点如实回传格式错误（否则模型永远学不会）。
        // 补救说明收集器：解析器自动救回的写法（孤立闭合残片、arguments 参数包）
        // 必须让模型知道 —— 补救只是兜底，模型仍要按标准格式输出。
        val xmlRepairNotes = mutableListOf<String>()
        val xml = if (jsonOnly) emptyList()
                  else com.mcp.toolbox.parseToolCallXmlProtocol(text, xmlRepairNotes)
        // 简化标签协议（<run_code><code>…</code></run_code>）：模型在 PTC 场景下会写成这种
        // 「外层标签名 = 工具名」的形式。它既不是 DSML（无 invoke/parameter），也不是 JSON，
        // 更不是中文四行——不单独认就会当成普通正文，调用被静默丢弃（用户只看到一段标签）。
        // 顺序解析：XML → JSON → 简化标签 → 中文四行。命中即停，不合并。
        //
        // 为什么 JSON 排在简化标签之前：JSON 的判据最严格（必须同时有
        // name(字符串) + arguments(对象)），误命中率最低；而简化标签是
        // 「外层标签名 = 工具名」的宽松匹配，先试它会把正文里恰好包着 JSON 的
        // <xxx> 段整体吃掉，JSON 调用就此丢失（真实现场：调用没被识别）。
        //
        // jsonOnly 语义不变：网关路径只认 JSON，XML / 简化标签一律不解析，
        // 让它们落进「协议痕迹」检测并由端点回传格式错误。
        val json = if (!jsonOnly && xml.isEmpty()) {
            com.mcp.toolbox.parseToolCallJsonProtocol(text)
        } else emptyList()
        val simple = if (!jsonOnly && xml.isEmpty() && json.isEmpty()) {
            com.mcp.toolbox.parseSimpleTagToolCalls(text)
        } else emptyList()
        val parsed: List<Triple<String, String, String>>
        val repairNotes: List<String>
        if (xml.isNotEmpty()) {
            parsed = xml.map { Triple(it.callId, it.name, it.argumentsJson) }
            // 解析成功 ≠ 格式完全正确。
            //
            // 真实现场：模型把尾部闭合标签写坏（斜线位置错、漏标签名），
            // 主体 invoke 仍能解析出来、参数也成对 —— 坏残片被静默丢弃，
            // 客户端拿到看似正常的响应，模型永远不知道尾部写错了。
            //
            // 因此这里**成功时也检查**：只把问题作为 __repair_note__ 回传模型，
            // 不阻断本轮调用（调用本身是好的，没必要让客户端重试）。
            // 围栏与行首双斜杠已在检查器内部豁免，正文示例不会误报。
            // 语法检查 + 补救说明：补救过的写法仍要如实告诉模型哪里不规范，
            // 否则模型学不会正确格式（静默修复 = 训练坏习惯）。
            repairNotes = xmlRepairNotes +
                runCatching {
                    // 语法检查必须跑在**补齐之后**的文本上。
                    //
                    // 否则刚补好的缺 `<` / `</` 会被再报一次「标签写坏了」，
                    // 网关侧的判据是「有语法问题就重试」→ 又白跑一整轮生成。
                    // 补了等于白补（现场就是这套组合拳：补好 → 仍报错 → 重试 → 再补）。
                    com.mcp.toolbox.checkXmlProtocolSyntax(
                        com.mcp.toolbox.normalizeBrokenDsmlTags(text).first
                    )
                }
                    .getOrDefault(emptyList())
                    .map { it.toString() }
        } else if (json.isNotEmpty()) {
            // JSON 自带类型与转义，无需信封自愈（旧行式畸形信封的补丁已随协议删除）
            parsed = json.map { Triple(it.callId, it.name, it.argumentsJson) }
            repairNotes = emptyList()
        } else if (simple.isNotEmpty()) {
            // 简化标签没有 callId，由上层补（与中文四行协议缺「轮次」时同一套补位路径）
            parsed = simple.map { Triple(it.callId, it.name, it.argumentsJson) }
            repairNotes = emptyList()
        } else {
            // LINE 档现为「中文四行协议」：直接解析，不再做旧行式 `tool_call:` / `code <<< >>>`
            // 畸形信封的整段重写式自愈（那套逻辑已随行式协议删除）。JSON 数据段的
            // 自愈与校验统一在 parseToolCallCnProtocol → parseToolArguments 内完成。
            val cnCalls = parseToolCallLineProtocol(text)
            if (cnCalls.isNotEmpty()) {
                parsed = cnCalls.map { Triple(it.callId, it.name, it.argumentsJson) }
                repairNotes = emptyList()
            } else {
                // 最后一道兜底：整条回复就是一个 JSON 对象。
                //
                // 真实现场：模型写成 `<{"name": "run_code", "arguments": {...}}>`，
                // 既没有 DSML 外壳也没有中文四行协议。上面几条路径全落空，最终被当正文下发，
                // 客户端看到一坨 JSON，而调用根本没执行。
                // 判据在 parseBareJsonToolCalls 内部收得很紧（name + arguments 齐全才认）。
                val bareJson = com.mcp.toolbox.parseBareJsonToolCalls(text)
                if (bareJson.isNotEmpty()) {
                    parsed = bareJson.map { Triple(it.callId, it.name, it.argumentsJson) }
                    repairNotes = listOf(
                        "你把工具调用写成了裸 JSON 对象（`{\"name\": ..., \"arguments\": ...}`）。" +
                            "标准写法是用 <｜｜DSML｜｜ calls> / <｜｜DSML｜｜ invoke name=\"工具名\"> / " +
                            "<｜｜DSML｜｜ parameter name=\"参数名\"> 三层标签。"
                    )
                } else {
                    parsed = emptyList()
                    repairNotes = emptyList()
                }
            }
        }
        // 信封自愈留下的痕迹：合成一条 __repair_note__ 伪调用，随正常结果一起回传。
        // 模型因此能看到「你的格式哪里不规范」，下一轮自愈——这是本通道存在的全部意义。
        // 用 __repair_note__ 而非 __parse_error__：前者是「已执行、但格式有提醒」，
        // 后者是「解析失败、未执行」，语义不同，UI 处理也不同（都走内部通道不呈现卡片）。
        //
        // 置顶：警告必须插在**所有工具结果之前**，而不是追加在末尾——
        // 追加时模型容易只顾读工具结果、忽略末尾的格式提醒，下一轮继续犯同样的错。
        // 伪调用 callId 为空，不参与「按 id 认领」，置顶不破坏结果顺序约定。
        // 文本加醒目标记（【⚠ 格式提醒】+ 分隔线），确保混在结果里一眼可见。
        // 注意：**解析成功时不做语法检查**。
        // 检查器的启发式是「找含 DSML 的连续行段」，而正常正文里完全可能出现
        // 协议示例（模型在解释格式、或在代码里写了字面量）—— 那会被误报成语法错误，
        // 反而给模型错误的引导。语法检查只在**解析失败**时用，那时才有必要定位错因。
        val allNotes = repairNotes.toMutableList()

        // 四套协议都没命中，但文本里出现了别家的调用方言（<tool_call> / <invoke> 漏 DSML 等）：
        // 判定「这确实是想发起调用」，但**不执行**，如实回一份语法错误。
        // 不做这一步的话，整段标签会落进正文——用户看到一坨原始标签，模型也得不到任何反馈，
        // 下一轮照样这么写（真实现场：用户贴回 <tool_call> 文本问「解析器为什么不报错」）。
        // 只在 parsed 为空时查：解析成功说明模型写对了某套协议，正文里的协议示例不该被打断。
        // 外来方言检测：判定为调用、**不执行**、回语法错误。
        //
        // 判据已收紧到「外来标签 + 调用特征」（见 ForeignToolCall 的 CALL_FEATURE_RE）：
        // 只有标签没有 name= / 中文四行标签 / arguments 等结构化标记时，视为模型在
        // 讨论或引用格式，放过。
        //
        // 上一版只看「标签名出现过」，于是模型每段解释都被自己的检测器打断
        //（一次回复报 4~5 处），补了围栏 / 行首 // / 单反引号 / 双反引号仍然漏。
        // 收紧后「提到这个词」与「真想发起调用」才可区分。
        if (parsed.isEmpty()) {
            // ── 判定顺序：JSON 写坏的调用意图优先于外来方言 ──
            //
            // 真实现场（网关 502）：模型想发 JSON 调用，但 code 值里的引号没转义，
            // 写出来的文本是 {"name":"run_code","arguments":{"code":"const r = await
            // tools.read({ file_path: "X.xaml", limit: 3 });",...}} —— 裸引号让字符串提前
            // 闭合，括号计数一路失衡。这段文本里同时含 name= 字样与 {，于是**先跑的外来方言
            // 检测**把末尾那个像标签的残片 + 附近的 name= 特征判成「别家 XML 调用」，
            // 端点回一份「未知工具语法」——模型看到与自己写法完全无关的提示，只会照抄重试。
            //
            // 判据：JSON 信封特征（name + arguments 共现）说明这确实是 JSON 调用意图，
            // 先交给 checkJsonProtocolSyntax 报出精确的引号位置；它查不出问题时
            // （jsonIssues 为空）再回落到外来方言检测，原有行为不变。
            val looksLikeJsonCall =
                text.contains("name") && text.contains("arguments")
            val jsonIssues = if (looksLikeJsonCall) {
                runCatching { com.mcp.toolbox.checkJsonProtocolSyntax(text) }
                    .getOrDefault(emptyList())
            } else emptyList()
            if (jsonIssues.isEmpty()) {
                val foreign = runCatching { com.mcp.toolbox.detectForeignToolCallSyntax(text) }
                    .getOrDefault(emptyList())
                if (foreign.isNotEmpty()) {
                    return listOf(
                        Triple(
                            "", "__parse_error__",
                            errorResult(com.mcp.toolbox.formatForeignToolCallError(foreign)),
                        )
                    )
                }
            }
            // ── JSON 写坏的调用意图：报语法错误，绝不当作正文下发 ──
            //
            // 判据（looksLikeJsonCall / jsonIssues）已在上方算好：JSON 信封特征优先，
            // 这样外来方言检测不会抢走本该报「引号未转义」的现场。
            if (looksLikeJsonCall) {
                val detail = if (jsonIssues.isNotEmpty()) {
                    jsonIssues.joinToString("\n")
                } else {
                    "JSON 无法解析，且未能定位到具体位置。请检查引号是否成对、字符串内的双引号是否已转义、换行是否已转义。"
                }
                return listOf(
                    Triple(
                        "", "__parse_error__",
                        errorResult(
                            "【⚠ 工具调用 JSON 语法错误】该调用不是合法 JSON，因此未执行。" + detail +
                                " —— 请修正后重新输出该调用：参数值里的双引号必须转义，换行必须转义。",
                        ),
                    )
                )
            }
        }

        if (allNotes.isEmpty()) parsed
        else listOf(
            Triple("", "__repair_note__", errorResult(
                "【⚠ 工具调用格式提醒】你的上一次调用格式不规范，已自动修正并执行：\n" +
                    allNotes.joinToString("\n") +
                    "\n—— 请在下一次调用中按上述提示改正，避免重复触发。"
            ))
        ) + parsed
    } catch (e: ToolArgsParseException) {
        // 解析失败：先跑一遍**语法检查**，把具体哪一行哪一列写错了告诉模型。
        // 只报解析器抛出的那句「参数格式不对」没有可行动性 —— 模型不知道改哪里，
        // 下一轮往往原样再写一遍。语法检查给出行号、列号、原文片段与正确写法。
        // XML 与 JSON 两套语法都查：模型可能写其中任意一套。
        // 与成功分支同一口径：检查补齐之后的文本。
        // 否则刚补好的闭合标签会在这里再报一次，网关据此重试一整轮。
        val xmlIssues = runCatching {
            com.mcp.toolbox.checkXmlProtocolSyntax(
                com.mcp.toolbox.normalizeBrokenDsmlTags(text).first
            )
        }
            .getOrDefault(emptyList())
            .map { it.toString() }
        val jsonIssues = runCatching { com.mcp.toolbox.checkJsonProtocolSyntax(text) }
            .getOrDefault(emptyList())
        val issues = xmlIssues + jsonIssues
        val detail = if (issues.isNotEmpty()) {
            "\n\n语法检查发现 " + issues.size + " 处问题：\n" +
                issues.joinToString("\n") { "  - " + it }
        } else ""
        val msg = (e.message ?: "工具参数解析失败") + detail
        // 复用 errorResult 做正确转义，避免 message 含引号/换行时产出非法 JSON
        listOf(Triple("", "__parse_error__", errorResult(msg)))
    }
}

/**
 * 从文本内容中移除已提取的 OpenAI function calling 工具调用 JSON 块。
 * 支持嵌在 markdown 代码块中（```json ... ```）或独立出现。
 */
private fun removeToolCallJson(content: String): String =
    // 三套协议的调用段剥离统一由 tool-compiler 提供，与前端 stripToolCalls 同一算法
    // （两端一致性由 HtmlAssetParityTest + 单测锁定）。
    // 先剥 XML（XML 协议风格），再剥 JSON（第三套），最后剥中文四行（默认）——
    // 三者互不干扰，文本里通常只含其一。
    // 最外层再剥一次「工具解析器」自定义模板命中的调用段：模板生效时模型按自定义格式
    // 输出，内置三套剥离器都不认，不补这一层调用段会原样残留在气泡里。
    // 模板未启用 / 非法 / 未命中时 strip 原样返回，不影响既有行为。
    com.mcp.toolbox.CustomToolParser.strip(
        com.mcp.core.prompt.PresetPromptOverride.customToolParser,
        com.mcp.toolbox.stripLineProtocolCalls(
            com.mcp.toolbox.stripJsonProtocolCalls(
                com.mcp.toolbox.stripXmlProtocolCalls(content)
            )
        ),
    )

/**
 * SSE 增量 patch 还原器。
 * 把每条 data: JSON 当作 path-based 增量 patch（{"p":路径,"o":操作,"v":值}），
 * 还原为嵌套响应树，再按客户端顺序 render() 出「思考过程 + 正式回复」。
 *
 * 还原要点（对应 APK 字节码 / docs/SSE拼接与排序_逆向分析.md）：
 *  - 路径按 '/' 切段逐段导航；段为整型（含负数）时按列表索引（-1 = 末尾）。
 *  - 叶子操作：SET=覆盖；APPEND=累加（字符串拼接 / 列表 extend）；BATCH=批量子 patch。
 *  - 收集器有状态：缺 p 复用上一条 path；缺 o 复用上一条 op（缺省 APPEND）；
 *    缺 p 且值为整棵 response 对象时，视为根 SET。
 */
private val SSE_THINK_TYPES = setOf(
    "think", "thinking", "deep_think", "deepthink", "reasoning", "reason"
)

/**
 * 不该出现在正文里的片段类型。
 *
 * DeepSeek 网页端会在响应尾部注入一条 TIP 片段（content 形如
 * 「本回答由 AI 生成，内容仅供参考，请仔细甄别」）。它是**平台水印**，不是模型
 * 说的话；混进正文会让网关与客户端多出一行用户不想要的免责声明。
 * 这里按类型整段跳过 —— 判据是类型而非文案，文案会随平台改版变化。
 */
private val SSE_NON_CONTENT_TYPES = setOf(
    "tip", "tips", "warning", "notice", "disclaimer", "banner", "hint"
)

internal class SSEPatcher {
    val root: MutableMap<String, Any?> = LinkedHashMap()
    val meta: MutableMap<String, Any?> = LinkedHashMap()
    var title: String? = null
    var nEvents = 0
    var nPatches = 0
    val opCounts: MutableMap<String, Int> = LinkedHashMap()
    val pathCounts: MutableMap<String, Int> = LinkedHashMap()

    // —— 状态机（对应 et0->u 上一条 patch 的 p/o 复用）——
    private var lastPath: String? = null
    private var lastOp: String = "APPEND"

    /**
     * tool_call 的 `arguments` 原始 v 累积缓冲区（仍含转义，未解码），**按片段下标分别累积**，
     * 以支持多个 tool_call 并发累积而互不串扰（取代原先仅单 tool_call 可用的单一缓冲区）。
     * key 为片段在 fragments 列表中的下标；value 为该片段 arguments 的原始 v 累积文本。
     * extractToolCalls 时每个片段各自「解码一次」，从根源消除跨片段转义破坏导致的「非法 JSON」。
     */
    private val rawArgsBuf: MutableMap<Int, StringBuilder> = mutableMapOf()

    // ---- 导航：按段取子节点（dict 键 / list 索引，负索引从末尾）----
    private fun navigate(node: Any?, seg: String): Any? = when (node) {
        is MutableList<*> -> {
            val idx = seg.toIntOrNull() ?: return null
            val i = if (idx < 0) idx + node.size else idx
            if (i in node.indices) node[i] else null
        }
        is MutableMap<*, *> -> node[seg]
        else -> null
    }

    // ---- 确保路径中途节点存在（不存在则建空 dict）----
    private fun ensure(node: Any?, seg: String): Any? = when (node) {
        is MutableList<*> -> {
            val idx = seg.toIntOrNull() ?: return null
            val i = if (idx < 0) idx + node.size else idx
            if (i in node.indices) node[i] else null
        }
        is MutableMap<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            val m = node as MutableMap<String, Any?>
            val child = m[seg]
            if (child == null) {
                val newChild = LinkedHashMap<String, Any?>()
                m[seg] = newChild
                newChild
            } else child
        }
        else -> null
    }

    private fun setLeaf(node: MutableMap<String, Any?>, seg: String, value: Any?) {
        node[seg] = value
    }

    private fun appendLeaf(node: MutableMap<String, Any?>, seg: String, value: Any?) {
        val cur = node[seg]
        node[seg] = when {
            // 字符串：content = 旧 + 新
            cur is String && value is String -> cur + value
            // 列表：extend
            cur is MutableList<*> && value is MutableList<*> -> {
                @Suppress("UNCHECKED_CAST")
                (cur as MutableList<Any?>).addAll(value as Collection<Any?>)
                cur
            }
            // SET 尚未初始化时的首段内容（cur 为 null）
            cur == null -> value
            // 其余：覆盖兜底
            else -> value
        }
    }

    private fun apply(node: Any?, segs: List<String>, op: String, value: Any?) {
        val seg = segs[0]
        if (segs.size == 1) {
            when (op) {
                "SET" -> if (node is MutableMap<*, *>) @Suppress("UNCHECKED_CAST") setLeaf(node as MutableMap<String, Any?>, seg, value)
                "APPEND" -> if (node is MutableMap<*, *>) @Suppress("UNCHECKED_CAST") appendLeaf(node as MutableMap<String, Any?>, seg, value)
                "BATCH" -> {
                    // 导航到 seg 容器后，批量应用子 patch（子 patch 的 p 相对该容器）
                    val child = ensure(node, seg)
                    if ((child is MutableMap<*, *> || child is MutableList<*>) && value is MutableList<*>) {
                        for (sub in value) {
                            if (sub !is MutableMap<*, *>) continue
                            val subP = (sub["p"]?.toString() ?: "").trim('/')
                            val subSegs = if (subP.isEmpty()) listOf(seg) else subP.split('/')
                            val subOp = (sub["o"]?.toString() ?: "APPEND").uppercase()
                            apply(child, subSegs, subOp, sub["v"])
                        }
                    }
                }
                // 未知操作按覆盖处理，保证不丢数据
                else -> if (node is MutableMap<*, *>) @Suppress("UNCHECKED_CAST") setLeaf(node as MutableMap<String, Any?>, seg, value)
            }
        } else {
            val child = ensure(node, seg) ?: return
            apply(child, segs.subList(1, segs.size), op, value)
        }
    }

    // ---- 把一条 patch 的 (path, op, value) 解出，复用上一条的 p/o ----
    // raw 为该条 SSE 事件的原始文本；当 path 命中 arguments 时，额外做「原始 v 累积」
    // （转义感知扫描，避免 org.json 在边界误解析），供 extractToolCalls 最后只解码一次。
    private fun resolve(data: JSONObject, raw: String? = null): Triple<String?, String, Any?> {
        if (!data.has("p") && !data.has("o") && !data.has("v")) {
            return Triple(null, "APPEND", null) // 纯元信息标记
        }
        val path = if (data.has("p")) data.opt("p")?.toString() else lastPath
        val op = if (data.has("o")) data.opt("o")?.toString() else lastOp
        val opUp = op ?: "APPEND"
        // arguments 路径：按片段下标累积原始（未解码）v，修复跨片段转义被破坏的问题；
        // 多 tool_call 各自累积到独立缓冲区，互不串扰（不再限制单 tool_call）。
        if (raw != null && path?.contains("arguments") == true) {
            val rawV = extractRawV(raw)
            if (rawV != null) {
                // 从 path 抽取片段下标（如 /response/fragments/0/arguments → 0）；取不到则归到 0
                val fragIdx = Regex("fragments/(\\d+)").find(path)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val buf = rawArgsBuf.getOrPut(fragIdx) { StringBuilder() }
                if (opUp == "SET" || opUp == "REPLACE") buf.setLength(0)
                buf.append(rawV)
            }
        }
        return Triple(path, opUp.uppercase(), toNative(data.opt("v")))
    }

    /**
     * 从原始 SSE 文本中按「转义感知」扫描定位 "v" 字段，取出其原始值（仍含转义、未解码）。
     * 与 org.json 不同：org.json 独立解码每条 v，若 v 原始文本以单个反斜杠结尾会把闭合引号
     * 当转义而误解析/丢弃；本函数只做字符串扫描，绝不误判，从而保证跨片段转义序列完整保留。
     * 仅处理字符串型 v（arguments 恒为字符串）；非字符串返回 null（交由解码路径兜底）。
     */
    private fun extractRawV(raw: String): String? {
        val vi = raw.indexOf("\"v\"")
        if (vi < 0) return null
        // 越过 "v" 键：跳过空白与可选的 ':'，再定位值字符串的开引号
        // （兼容紧凑格式 "v":"..." 与带空格格式 "v" : "..."，原实现 vi+3 在紧凑格式下会落在 ':' 上误判）
        var i = vi + 3
        while (i < raw.length && raw[i] in " \t\r\n:") i++
        if (i >= raw.length || raw[i] != '"') return null // 非字符串 v（如 object）：回退解码路径
        i++ // 越过开引号
        val sb = StringBuilder()
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\') {
                sb.append(ch)
                if (i + 1 < raw.length) { sb.append(raw[i + 1]); i += 2; continue }
                else { i++; break }
            }
            if (ch == '"') break // 未转义闭引号：结束（其内容即原始 v）
            sb.append(ch); i++
        }
        return sb.toString()
    }

    // ---- org.json → 原生可变结构，便于后续导航/追加 ----
    private fun toNative(v: Any?): Any? = when (v) {
        null -> null
        is JSONObject -> LinkedHashMap<String, Any?>().apply {
            val keys = v.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                put(k, toNative(v.get(k)))
            }
        }
        is JSONArray -> ArrayList<Any?>().apply {
            for (i in 0 until v.length()) add(toNative(v.get(i)))
        }
        else -> v
    }

    fun feedEvent(eventName: String?, data: JSONObject, raw: String? = null) {
        nEvents++
        if (!data.has("p") && !data.has("o") && !data.has("v")) {
            mergeMeta(data)
            if (eventName == "title") title = data.optString("content")
            return
        }
        val (path, op, value) = resolve(data, raw)

        // 没有 p 且无历史 path：整棵 response 的根 SET（如 {"v":{"response":{...}}}）
        if (path == null) {
            if (value is MutableMap<*, *>) {
                if (value.containsKey("response")) {
                    root["response"] = value["response"]
                } else {
                    @Suppress("UNCHECKED_CAST")
                    root.putAll(value as MutableMap<String, Any?>)
                }
                lastOp = "SET" // 与 APK lp0("", "SET", value) 一致
                lastPath = null
                nPatches++
                opCounts["SET"] = opCounts.getOrDefault("SET", 0) + 1
            }
            return
        }

        // 更新状态机（供后续缺省 p/o 的续传行复用）
        lastPath = path
        lastOp = op
        opCounts[op] = opCounts.getOrDefault(op, 0) + 1
        val firstSeg = path.trim('/').split('/').firstOrNull() ?: path
        pathCounts[firstSeg] = pathCounts.getOrDefault(firstSeg, 0) + 1
        nPatches++
        val segs = path.trim('/').split('/')
        apply(root, segs, op, value)
    }

    private fun mergeMeta(data: JSONObject) {
        val keys = data.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            meta[k] = toNative(data.get(k))
        }
    }

    /**
     * 从还原树按片段顺序提取可见文本（对应客户端渲染）。
     * 返回 (thinking, content)。fragments 缺失时回退到顶层 content / thinking_content。
     */
    fun render(): Pair<String, String> {
        val response = (root["response"] as? MutableMap<*, *>) ?: root
        val frags = (response["fragments"] as? MutableList<*>)
            ?: (root["fragments"] as? MutableList<*>)
        val thinkingParts = ArrayList<String>()
        val contentParts = ArrayList<String>()
        frags?.forEach { frag ->
            if (frag !is MutableMap<*, *>) return@forEach
            val ftype = (frag["type"]?.toString() ?: "").lowercase()
            // 跳过工具调用片段（tool_call/function_call），它们不应出现在用户可见文本中
            if (ftype == "tool_call" || ftype == "function_call") return@forEach
            // 跳过平台水印类片段（TIP 等）。它们不是模型输出，拼进正文会让
            // 网关与客户端多出一行「本回答由 AI 生成…」的免责声明。
            if (SSE_NON_CONTENT_TYPES.contains(ftype)) return@forEach
            var c = frag["content"]
            if (c is MutableList<*>) {
                @Suppress("UNCHECKED_CAST")
                c = (c as MutableList<Any?>).filterIsInstance<String>().joinToString("")
            }
            val cs = c?.toString() ?: ""
            if (SSE_THINK_TYPES.contains(ftype)) thinkingParts.add(cs) else contentParts.add(cs)
        }
        // 兜底：若没有任何片段，回退到顶层 content / thinking_content
        if (thinkingParts.isEmpty()) {
            val tc = (response["thinking_content"] ?: root["thinking_content"])?.toString()
            if (!tc.isNullOrEmpty()) thinkingParts.add(tc)
        }
        if (contentParts.isEmpty()) {
            val cc = (response["content"] ?: root["content"])?.toString()
            if (!cc.isNullOrEmpty()) contentParts.add(cc)
        }
        return thinkingParts.joinToString("") to contentParts.joinToString("")
    }

    // org.json.toNative 解码出的 Map/List/基础类型 → kotlinx JsonElement，
    // 供 McpJson 序列化 arguments（与 dispatch 链路同一 JSON 引擎，避免再用 JSONObject）。
    private fun anyToJsonElement(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.mapNotNull { (k, vv) ->
            if (k is String) k to anyToJsonElement(vv) else null
        }.toMap())
        is List<*> -> JsonArray(v.map { anyToJsonElement(it) })
        is JSONArray -> JsonArray((0 until v.length()).map { anyToJsonElement(v.opt(it)) })
        // org.json.JSONObject 在本依赖版本没有 toMap()；手写转 Map<String, Any?> 后复用 Map 分支。
        is JSONObject -> anyToJsonElement(v.keys().asSequence().associateWith { v.opt(it) })
        else -> JsonPrimitive(v.toString())
    }

    /**
     * 从 fragments 中提取 LLM 发起的工具调用（function calling）。
     * 返回三元组列表：(id, name, arguments_json_string)。
     */
    fun extractToolCalls(): List<Triple<String, String, String>> {
        val response = (root["response"] as? MutableMap<*, *>) ?: root
        val frags = (response["fragments"] as? MutableList<*>)
            ?: (root["fragments"] as? MutableList<*>)
            ?: return emptyList()
        val result = mutableListOf<Triple<String, String, String>>()
        // 每个 tool_call 片段各自用「原始 v 累积 + 解码一次」的结果（按片段下标匹配），
        // 从根源修复跨片段转义破坏导致的「非法 JSON」，且支持多个 tool_call 互不串扰
        // （不再限制 toolCallCount <= 1：原先的单 tool_call 限制会使多 tool_call 回退到易损的旧路径）。
        for ((fi, frag) in frags.withIndex()) {
            if (frag !is MutableMap<*, *>) continue
            val ftype = (frag["type"]?.toString() ?: "").lowercase()
            if (ftype != "tool_call" && ftype != "function_call") continue
            val content = frag["content"]
            if (content is MutableMap<*, *>) {
                // 兼容两种 schema：
                //  A) name/arguments/id 在 content 顶层
                //  B) 包裹在 content.params 下（部分 provider 会这样返回）
                val params = content["params"] as? Map<*, *>
                val name = (content["name"] ?: params?.get("name"))?.toString() ?: ""
                val args = content["arguments"] ?: params?.get("arguments")
                // 优先用该片段对应的「原始累积 + 解码一次」结果；无则回退旧解码路径
                val rawArgsStr = rawArgsBuf[fi]?.takeIf { it.isNotEmpty() }?.let { buf ->
                    runCatching {
                        val el = McpJson.parseToJsonElement(buf.toString())
                        McpJson.encodeToString(JsonElement.serializer(), el)
                    }.getOrNull()
                }
                val argsStr = rawArgsStr ?: when (args) {
                    // SSE patch 的 v 被 org.json 解码（去转义），arguments 字符串的转义会丢失，
                    // 须用 cleanJsonString 重新转义，与文本级兜底路径保持一致，否则下游解析必败。
                    is String -> cleanJsonString(args)
                    // SSE patch 解码出的 arguments 是 org.json.toNative 转成的 Map/List/基础类型，
                    // 这里统一经 McpJson 序列化（与 dispatch 链路同一解析入口），不再依赖 JSONObject。
                    is Map<*, *> -> McpJson.encodeToString(JsonElement.serializer(), anyToJsonElement(args))
                    else -> args?.toString() ?: "{}"
                }
                val id = (content["id"] ?: params?.get("id"))?.toString() ?: ""
                if (name.isNotEmpty()) result.add(Triple(id, name, argsStr))
            }
        }
        return result
    }

    /**
     * 读取 provider 上报的**累计 token 用量**（`response.accumulated_token_usage`）。
     *
     * DeepSeek 逆向 SSE 在流结尾用 BATCH 补丁回填该字段（流开头的根 SET 里为 0），
     * 经 [apply] 处理 [render] 之后，还原树里即为最终值。仅提供总数，无 prompt/completion 拆分。
     *
     * @return 累计 token 数；未携带该字段时返回 -1（调用方据此跳过 Usage 发射）。
     */
    fun accumulatedTokenUsage(): Int {
        val response = (root["response"] as? MutableMap<*, *>) ?: root
        val raw = response["accumulated_token_usage"]
            ?: root["accumulated_token_usage"]
        // SSE patch 的 v 经 org.json 解码：可能是 Int/Long/Number/String，统一取整。
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull() ?: -1
            else -> -1
        }
    }
}

/** 统一异常：httpCode 为 HTTP 状态码（非 2xx 时）、业务码（code!=0 时），-1 表示本地/解析错误。 */
class DeepSeekException(val httpCode: Int, message: String) : Exception(message)

/**
 * 业务码：登录态失效 / token 过期。
 *
 * 服务端返回的是 HTTP 200 + `{"code":40003,"msg":"INVALID TOKEN"}`，
 * 经 [DeepSeekApi.request] 的业务码分支抛出后，httpCode 字段里装的是 **40003**
 * （不是 HTTP 状态码）。调用方一律用 [isAuthInvalid] 判断，不要自己比 401/403。
 */
const val BIZ_CODE_INVALID_TOKEN = 40003

/**
 * 是否为「登录态失效」——涵盖 HTTP 401/403 与业务码 40003。
 *
 * 为什么要有它：此前各调用方只认 401/403（HTTP 层），而 DeepSeek 逆向接口的
 * token 过期走的是业务码 40003，永远不命中，导致 token 不被清除、用户卡在
 * 「新建会话失败」的重试死循环里。
 */
val DeepSeekException.isAuthInvalid: Boolean
    get() = httpCode == 401 || httpCode == 403 || httpCode == BIZ_CODE_INVALID_TOKEN
