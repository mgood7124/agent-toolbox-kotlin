package com.mcp

import android.content.Context
import com.mcp.core.llm.BackendType
import com.mcp.apifwd.CompatChatRunner
import com.mcp.apifwd.CompatConcurrency
import com.mcp.apifwd.CompatPlan
import com.mcp.apifwd.isMetaOnlyUserMessage
import com.mcp.apifwd.afterFork
import com.mcp.apifwd.afterIncremental
import com.mcp.apifwd.afterPacked
import com.mcp.apifwd.withDiscardedUpstreamItems
import com.mcp.apifwd.usedToolCallIdsForStorage
import com.mcp.apifwd.ExternalConversationStore
import com.mcp.apifwd.deriveConversationKey
import com.mcp.apifwd.normalizeClientMessages
import com.mcp.apifwd.newConversationRecord
import com.mcp.apifwd.ConvMatch
import com.mcp.apifwd.decideBound
import com.mcp.apifwd.matchConversation
import com.mcp.apifwd.planCompat
import com.mcp.apifwd.renderOpenAiIncremental
import com.mcp.apifwd.incrementalMessages
import com.mcp.apifwd.renderTranscript
import com.mcp.apifwd.sanitizeKeyPart
import com.mcp.apifwd.textFingerprint
import com.mcp.apifwd.toolResultsPrompt
import com.mcp.apifwd.TOOL_CALL_OUTPUT_GUIDE
import com.mcp.data.LocalStore
import com.mcp.apifwd.turnRecordOf
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.DeepSeekApi
import com.mcp.deepseek.MessageEvent
import com.mcp.llm.ChatMessage
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction
import com.mcp.toolbox.JsonSchemaSubset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * OpenAI 兼容 API 端点（发射方向：把本机 LLM 能力以 OpenAI 格式暴露出去）。
 *
 * 与 `/mcp`（把**工具**发射给外部）互补：这里发射的是**对话能力**——
 * 外部客户端（OpenAI SDK / Cherry Studio / NextChat / LangChain / Cursor 自定义模型…）
 * 把本机当成一个 OpenAI 兼容的 LLM 服务端点。
 *
 * 设计要点（按用户确认的语义）：
 *  - **透传优先**：外部带 `tools` 就原样带给上游，不带就不带；本机工具**不注入**。
 *    本质是让外部「使用」本机模型通道，而不是让本机工具掺和进来。
 *  - **上下文以外部 messages 为准**：完全忽略内部会话历史，符合 OpenAI 无状态语义。
 *  - **会话仅作归属**：自动使用 App 当前选中会话，用于日志 / Token 统计，不影响上下文。
 *  - **鉴权复用 MCP**：`Authorization: Bearer <McpPrefs.token>`，token 为空则不校验。
 *  - **支持流式**：`stream=true` 走 SSE（`data: {...}` 帧 + `data: [DONE]`）。
 *
 * 路径：`/v1/chat/completions`、`/v1/models`（以及 `/web` 前缀下的等价路径）。
 */
object OpenAICompatEndpoint {

    /**
     * 客户端已断开（SSE 写不出去 / 保活失败）。
     *
     * 抛出它会掀掉 [chatCompletions] 里的 runBlocking，上游请求随之取消 —— 断连不再
     * 等于「白烧一轮生成 + 白占一个全局槽位（最长 280s）」。它不是错误：调用方捕获后
     * **不要**回 5xx（对端已无连接可写），安静收尾即可。
     */
    internal class ClientGoneException : RuntimeException("client disconnected")

    private const val TAG = "OPENAI_COMPAT"


    /** 非流式等待上游的硬上限（秒）。超时必须走错误路径，不能把截断结果当成功。 */
    private const val UPSTREAM_TIMEOUT_SEC = 280L

    /** 瞬时故障（限流 / 5xx / 网络）最多重试几次。留 2 是够退避出限流窗口又不至于久等。 */
    private const val MAX_TRANSIENT_RETRY = 2


    /** SSE 流的终止帧。**任何**终止路径（成功 / 错误 / 超时）都必须发它。 */
    private const val DONE_FRAME = "data: [DONE]\n\n"

    /**
     * 一次 /v1/chat/completions 的结果。
     *
     * 用类型携带状态码，取代旧的"返回 String、由路由层 contains("error") 嗅探"。
     * 旧写法有两个独立缺陷：模型正文里出现 error 字样就会把 200 判成 400；
     * 而 401 / 500 又一律被压成 400，客户端无法据状态码决定重新认证或退避重试。
     */
    sealed interface CompatResult {
        /** 成功。非流式时 [body] 是完整响应 JSON；流式时帧已由 emit 写出，[body] 为空串。 */
        data class Ok(val body: String) : CompatResult

        /** 失败。[httpStatus] 是**应当返回给客户端的真实 HTTP 状态码**。 */
        data class Err(val httpStatus: Int, val type: String, val message: String) : CompatResult
    }

    /**
     * 请求是否要求流式。
     *
     * 路由层必须**先**知道这一点：错误响应要与成功响应同形态
     * （流式走 SSE 帧，非流式走 JSON），否则流式客户端会收到一段裸 JSON 而解析失败。
     * 因此它要在鉴权之前就能算出来。
     */
    fun wantsStream(bodyJson: String): Boolean =
        runCatching { JSONObject(bodyJson).optBoolean("stream", false) }.getOrDefault(false)

    /**
     * 辅助请求（会话标题生成之类）的本地记录 key。
     *
     * 与主对话的 convKey 分开：辅助请求的问答**必须**落盘（否则发出去、回复到了、
     * 却无处留痕），但绝不能写进主记录（会把主链覆盖成 2 条、下一轮必然判 Fork）。
     * 主链的前缀比对只读 convKey，因此永远看不到这份记录。
     */
    private fun auxKey(convKey: String): String = convKey + "#aux"

    /**
     * 是否需要鉴权；返回 null 表示放行，否则是拒绝原因。
     *
     * 复用 [McpPrefs.checkBearer]（三处调用点共用一份解析，避免"同一份 token 三种口径"）。
     *
     * 路由层已经**先**校验过一次（鉴权必须早于会话解析，见 openAiCompatRoute）；
     * 这里是纵深防御 —— 本对象是公开 API，将来若有第二个调用点，不该默认它已经鉴权过。
     */
    private fun checkAuth(context: Context, authHeader: String?): String? =
        McpPrefs.checkBearer(context, authHeader)

    /**
     * `GET /v1/models` 响应：暴露当前后端与模型名，供客户端探测。
     *
     * 只列**当前生效**的那一个：网关不提供「按 model 参数切换档案」的能力
     * （请求里给出别的名字会被 400 明确拒绝，见 [chatCompletions]）。
     * 列出全部档案会诱导客户端去选一个实际跑不起来的模型，比不列更糟。
     */
    fun models(context: Context, auth: AuthPrefs): JSONObject {
        val model = currentModelName(auth)
        return JSONObject()
            .put("object", "list")
            .put("data", JSONArray().put(
                JSONObject()
                    .put("id", model)
                    .put("object", "model")
                    .put("created", System.currentTimeMillis() / 1000)
                    .put("owned_by", "agent-toolbox")
            ))
    }

    /**
     * 当前对外暴露的模型名：`GET /v1/models` 的 id，也是客户端未指定 `model` 时的默认值。
     *
     * 设置页的「API 转发」区块会把它直接展示给用户——外部客户端该填什么模型名，
     * 只能从这里读，不要让用户猜。public 就是为了这一处展示。
     */
    fun modelName(auth: AuthPrefs): String = currentModelName(auth)

    private fun currentModelName(auth: AuthPrefs): String = runCatching {
        when (auth.getBackend()) {
            BackendType.OPENAI -> auth.getOpenAIModel().ifBlank { "gpt-4o" }
            BackendType.WEB_AUTOMATION -> "web-automation"
            BackendType.LITERT -> "litert-local"
            BackendType.MNN -> "mnn-local"
            BackendType.DEEPSEEK_REVERSE -> "deepseek"
        }
    }.getOrDefault("agent-toolbox")

    /**
     * 处理一次 `POST /v1/chat/completions`。
     *
     * @param bodyJson 原始请求体
     * @param authHeader Authorization 头（纵深防御；路由层已先校验过一次）
     * @param conversationIdHeader X-Conversation-Id 头（外部对话标识，优先级最高）
     * @param emit 流式帧写出回调（非流式传空实现）
     * @param isAborted 客户端是否已断开（流式路由用 SSE 写失败 / 保活失败置位）。
     *   每个帧出口都问一次，为 true 即抛 [ClientGoneException] 中止本轮并取消上游请求。
     *   非流式没有可观测的断连信号，默认恒 false。
     */
    fun chatCompletions(
        context: Context,
        auth: AuthPrefs,
        bodyJson: String,
        authHeader: String?,
        conversationIdHeader: String?,
        sessionIdHeader: String?,
        emit: (String) -> Unit,
        isAborted: () -> Boolean = { false },
    ): CompatResult {
        val stream = wantsStream(bodyJson)

        // 是否已向客户端写过帧。写过就只能"流内报错 + 收尾"（HTTP 状态码早已定格为 200）；
        // 没写过则回 Err，由路由层按真实状态码渲染。
        var started = false
        /**
         * 帧级协议清理：只清理 `choices[].delta.content` 里的 DSML 标签，其它字段原样保留。
         *
         * 返回 null 表示「清完没内容了」，该帧不必再发（例如整帧只有一个闭合残片）。
         * 解析失败时原样返回，绝不因为兜底逻辑把正常帧弄丢。
         */
        fun sanitizeFrame(frame: String): String? {
            val payload = frame.substringAfter("data: ", "").trim()
            if (!payload.startsWith("{")) return frame
            return runCatching {
                val obj = JSONObject(payload)
                val choices = obj.optJSONArray("choices") ?: return frame
                var changed = false
                for (i in 0 until choices.length()) {
                    val ch = choices.optJSONObject(i) ?: continue
                    val delta = ch.optJSONObject("delta") ?: continue
                    if (!delta.has("content")) continue
                    val c = delta.optString("content", "")
                    if (!c.contains("DSML")) continue
                    val cleaned = stripToolProtocol(c)
                    if (cleaned == c) continue
                    changed = true
                    if (cleaned.isEmpty()) delta.put("content", "") else delta.put("content", cleaned)
                }
                if (!changed) return frame
                // 所有 content 都被清空 → 这一帧没有信息量，直接丢弃。
                var hasAny = false
                for (i in 0 until choices.length()) {
                    val ch = choices.optJSONObject(i) ?: continue
                    val delta = ch.optJSONObject("delta") ?: continue
                    val c = delta.optString("content", "")
                    if (c.isNotEmpty()) { hasAny = true; break }
                    if (delta.has("role") || delta.has("reasoning_content") || delta.has("tool_calls")) { hasAny = true; break }
                    if (ch.has("finish_reason") && !ch.isNull("finish_reason")) { hasAny = true; break }
                }
                if (!hasAny) return null
                "data: " + obj.toString() + "\n\n"
            }.getOrElse { frame }
        }
        /**
         * 是否允许向客户端发帧。
         *
         * 格式错误重试的前置条件是「一帧都没发过」（SSE 无法回退）。但旧实现里思考/正文
         * 一到达就 send，started 立刻为 true，于是「格式写坏 → 回喂模型重写」这条路
         * **永远走不到**，直接落进 502 —— 真实现场：模型写坏 DSML，网关既没把语法错误
         * 告诉 DeepSeek、也没重试，客户端只拿到 502。
         *
         * 现在把关口前移：在「本轮格式是否合法」尚未判定前（还没解出 tool_call、也没到 Done）
         * 暂不发帧，只累积在 acc / windowBuf 里；判定合法或到 Done 时再统一放行。
         * 代价是首字延迟变大（用户已确认接受）。
         */
        var holdFrames = true

        fun send(frame: String) {
            // 断连感知：对端走了就立刻中止本轮（异常穿出 runBlocking，上游 HTTP 随之取消）。
            // 必须放在 hold 判断**之前** —— hold 期同样在逐帧过这道闸，而那段长静默
            // 恰恰是最需要「发现客户端已走」的时刻。
            if (isAborted()) throw ClientGoneException()
            // hold 期间一帧都不许出：重试的前提是「客户端还没收到任何东西」。
            // 这里是**唯一**出口，闸门设在此处才真正兜住所有分支
            // （旧实现只拦 ensureRole，思考/正文的直发照样漏出去，started 立刻为 true，
            //   于是格式错误重试永远走不到，客户端只拿到 502）。
            // 注意顺序：先判 hold 再置 started —— hold 期被拦下的帧并没有真的发出去，
            // 若先置 started，重试判据（要求 !started）仍会被跳过，等于白拦。
            if (holdFrames) return
            started = true
            // 最外层兜底：SSE 帧里不该出现任何 DSML 协议痕迹。
            // 前面各分支已各自剥离，但流式事件形态多变（ContentReplace / 信封解包 /
            // 窗口放行…），漏一条就会让 `</｜｜DSML｜｜ calls>` 之类残片进客户端。
            // 这里按帧内容再查一次：含 DSML 就把协议标签从 content 字段里剥掉。
            val safe = if (frame.contains("DSML")) sanitizeFrame(frame) else frame
            if (safe == null) return
            emit(safe)
        }

        /**
         * 上游报「登录态失效」时，清 token 并通知 UI 切回登录页。
         *
         * 真实现场（16:58）：token 过期后上游回 `Authorization Failed (invalid token)`，
         * 网关这边只把它包成 500 送回客户端，token 还留在本地 ——
         * 用户点重试仍是同一个过期 token，永远撞同样的错，界面也不会回登录页。
         *
         * 判据刻意用**文本匹配**而不是 HTTP 码：这条错误是上游做成
         * `MessageEvent.Error` 送进正文的，没有可用的状态码。
         */
        fun handleAuthExpired(msg: String) {
            val t = msg.lowercase()
            val expired = t.contains("authorization failed") ||
                t.contains("invalid token") ||
                t.contains("token expired") ||
                t.contains("登录已过期")
            if (!expired) return
            LogStore.e(TAG, "上游登录态失效，清除 token 并通知 UI 回登录页")
            runCatching { auth.clearToken() }
            runCatching { auth.notifyAuthExpired() }
        }

        fun fail(code: Int, msg: String, type: String): CompatResult {
            LogStore.e(TAG, "chat/completions 失败($code): $msg")
            // 走到 fail 说明本轮已无重试价值（重试在循环里做完/被排除），必须把错误送出去。
            // 先解除 hold：否则 send 会把错误帧与 DONE_FRAME 一起拦掉，客户端拿到一个
            // 空洞的 200 响应，既没有内容也没有错误 —— 比重试失败更糟。
            holdFrames = false
            if (stream && started) {
                // 客户端已断（或刚好在这一刻断）：错误帧写不出去，抛出去让路由层安静收尾。
                // 这里必须显式判一次 —— 下面走的是 emit 而不是 send，绕过了 send 的断连闸门。
                if (isAborted()) throw ClientGoneException()
                emit(errorFrame(msg))
                emit(DONE_FRAME)
                return CompatResult.Ok("")
            }
            return CompatResult.Err(code, type, msg)
        }

        checkAuth(context, authHeader)?.let { reason ->
            return fail(401, reason, "invalid_request_error")
        }
        val body = runCatching { JSONObject(bodyJson) }.getOrElse {
            return fail(400, "请求体不是合法 JSON: ${it.message}", "invalid_request_error")
        }

        // n > 1 显式拒绝：本机后端每次只产出一个候选，
        // 静默只回 1 条会让客户端按 choices[0..n-1] 取用时直接错位。
        if (body.optInt("n", 1) > 1) {
            return fail(400, "不支持 n > 1（本机后端每次只产出一个候选）", "invalid_request_error")
        }


        // ── 透传：把客户端请求体原样序列化后下发 ──
        // 本机后端没有原生 function calling（DeepSeek 逆向只吃单条 prompt），
        // 所以只能把请求体当文本发过去 —— 但**内容结构原样保留**：
        // model / messages[] / tools[] 与客户端发出的完全一致，
        // 而不是拆成 [系统] 前缀 + 行式工具清单 + [用户] 方言。
        //
        // ⚠️ 无条件透传：**不管客户端带不带 tools**，走的都是同一条路径。
        // 早前用 `if (hasTools)` 分流，导致不带 tools 时退回旧行为（只发最后一条 user、
        // 丢掉 system 与历史结构），同一个网关出现两套语义 —— 客户端看到的行为会随
        // 「这次带没带 tools」而变，无法预期。
        // ── 增量投喂 ──
        // 旧实现把整个请求体（model + 全量 messages[] + tools[]）序列化成一条 prompt，
        // 每轮都重发历史 —— 而 DeepSeek 逆向本就靠服务端会话树承担历史，重发纯属浪费。
        // 现在只发「本轮新增」：首轮额外带一次 tools / tool_choice 与 system 提示词，
        // 之后只发新增的 user 提问与工具结果（标准 OpenAI 结构）。
        //
        // toolsDeclaration 仅为「首轮是否已注入过」服务：台账比对后决定 includeDeclarations。
        //
        // 声明后面必须跟一段**输出格式指南**：本机后端没有原生 function calling，
        // 工具只能靠模型在正文里手写调用。不给指南的话模型会按训练习惯写 DSML 标签，
        // 而我们要的是最接近 function calling 的 JSON 形态（name + arguments 两个键）。
        val hasTools = (body.optJSONArray("tools")?.length() ?: 0) > 0
        val toolsDeclaration: String? = if (hasTools) {
            body.optJSONArray("tools")?.toString(2) + "\n\n" + TOOL_CALL_OUTPUT_GUIDE
        } else null

        val model = body.optString("model", currentModelName(auth))

        // thinking：映射客户端的推理强度参数。只能做"开/关"——
        // DeepSeek 逆向协议发的是 thinking_enabled: bool，没有档位概念。
        //
        // 支持两种官方/事实写法：
        //   1. `reasoning_effort: "none"`            —— Chat Completions 常见写法；
        //   2. `reasoning: { "effort": "none" }`      —— Responses/新版 SDK 的对象写法。
        //
        // **缺省即关闭**：请求里没带任何推理强度字段时一律不发 thinking_enabled=true。
        // 理由：网关是对外 API，调用方没表态就按「不需要推理」处理最省 token；
        // 想要推理的一方显式传 low/medium/high（或 reasoning.effort）即可。
        val effortTop = body.optString("reasoning_effort", "").trim().lowercase()
        val effortNested = body.optJSONObject("reasoning")
            ?.optString("effort", "")?.trim()?.lowercase().orEmpty()
        val effort = effortTop.ifEmpty { effortNested }
        val thinking = when {
            effort == "none" || effort == "off" || effort == "disabled" -> false
            effort.isNotEmpty() -> true
            // 没传任何推理强度字段：关闭思考。
            else -> false
        }

        // 参数可执行性：本机两个在用后端都不暴露采样参数（DeepSeek 逆向是网页会话协议、
        // Web 自动化是驱动网页）。这里**不**回 400 —— 绝大多数客户端默认就带 temperature，
        // 拒绝会让端点直接不可用；但必须留痕，否则用户会以为自己设的值生效了。
        if (body.has("temperature") || body.has("top_p")) {
            LogStore.w(TAG, "temperature/top_p 对当前后端 ${auth.getBackend()} 不可执行，已忽略")
        }
        if (body.has("max_tokens") || body.has("max_completion_tokens")) {
            LogStore.w(TAG, "max_tokens 对当前后端 ${auth.getBackend()} 不可执行，已忽略")
        }

        // ── 参数校验：语义上做不到的**显式拒绝**，绝不静默忽略 ──
        // 判据是"客户端是否依赖该参数的结果"，而不是"我们能否原样转发"：
        //  - logprobs / top_logprobs：客户端要拿 token 概率分布，本机后端产不出来 → 必须拒；
        //  - logit_bias：客户端要干预词表 → 拒；
        //  - seed：客户端要可复现采样 → 拒（置 null 是常见默认值，不算）。
        //
        // 采样类（temperature / top_p / presence_penalty / frequency_penalty）**不拒** ——
        // 绝大多数客户端默认就带这些字段，拒绝了端点直接不可用；
        // 但它们在本机后端同样不生效，所以非默认值时会留痕（见上方日志）。
        // ── model 校验：只接受当前生效的模型名 ──
        // 网关不提供「按 model 切换配置档案」的能力：本机一次只跑一个后端，
        // 悄悄忽略客户端指定的模型会让它以为自己在用 A，实际跑的是 B ——
        // 比直接拒绝更糟（客户端会拿错误的上下文窗口 / 能力去规划请求）。
        // 未传 model 时沿用默认（与 OpenAI 行为一致）。
        val requestedModel = body.optString("model", "").trim()
        val activeModel = currentModelName(auth)
        if (requestedModel.isNotEmpty() && requestedModel != activeModel) {
            return fail(
                400,
                "不支持的模型 \"$requestedModel\"：本网关当前只提供 \"$activeModel\"。" +
                    "请把请求里的 model 改成该值，或不传 model 以使用默认模型。",
                "invalid_request_error",
            )
        }

        val paramRejection = when {
            body.optBoolean("logprobs", false) ->
                "logprobs=true：本机后端不产出 token 概率"
            body.has("top_logprobs") && !body.isNull("top_logprobs") ->
                "top_logprobs：本机后端不产出 token 概率"
            body.has("logit_bias") && (body.optJSONObject("logit_bias")?.length() ?: 0) > 0 ->
                "logit_bias：本机后端不支持词表干预"
            body.has("seed") && !body.isNull("seed") ->
                "seed：本机后端不支持可复现采样"
            else -> null
        }
        paramRejection?.let { return fail(400, "$it，请移除该参数后重试。", "invalid_request_error") }

        val messagesJson = body.optJSONArray("messages")
            ?: return fail(400, "缺少 messages 字段", "invalid_request_error")
        // 多模态：DeepSeek 逆向**支持**图片（upload_file → ref_file_ids 通道，
        // read_image 工具走的就是它）。但那条通道要求先把图片落到本地文件、
        // 再上传拿 fileId，所以这里只负责**提取**，上传在会话建立之后做。
        // 只处理最后一条 user 消息里的图片：历史图片已在上游消息树里，重传既浪费又可能重复计费。
        // 只有**最后一轮**才带图上传。
        //
        // 真实现场（19:09）：用户这一轮只发了工具结果，客户端却把历史里那张图
        // 原样又带了一遍 —— extractLastUserImages 取「最后一条 content 是数组的 user」，
        // 于是每轮都重新上传、每轮都挂 ref_file_ids。
        // 后果不只是浪费：同一张图被反复 attach，上游把它当成新输入，
        // 模型每轮都以为「用户又发了一张图」。
        //
        // 判据：消息序列里最后一条非 system 消息必须是 user **且 content 是数组**。
        //
        // 只判 role 不够。真实现场（19:12）：客户端一轮发来
        //   [..., user(图+文字), user(时间戳)]
        // 末条是 user（时间戳那条），role 判据放行，于是又回头去翻历史里那张图，
        // 每轮重新上传、每轮挂 ref_file_ids —— 用户根本没发图。
        // 时间戳那条的 content 是纯字符串，不是数组，据此即可排除。
        val lastNonSystem = (messagesJson.length() - 1 downTo 0)
            .mapNotNull { messagesJson.optJSONObject(it) }
            .firstOrNull { it.optString("role") != "system" && it.optString("role") != "developer" }
        val lastNonSystemRole = lastNonSystem?.optString("role")
        val lastIsImageArray = lastNonSystem?.opt("content") is JSONArray
        val imageParts = if (lastNonSystemRole == "user" && lastIsImageArray) {
            extractLastUserImages(messagesJson)
        } else {
            emptyList()
        }
        if (imageParts.isEmpty() && containsImagePart(messagesJson)) {
            // 有图片但本轮不提取 —— 历史图片已在上游消息树里，不重复 attach。
            LogStore.i(
                TAG,
                "本轮末条 role=" + lastNonSystemRole + " contentIsArray=" + lastIsImageArray +
                    "，历史图片不重传",
            )
        } else if (imageParts.isNotEmpty()) {
            LogStore.i(TAG, "提取到 " + imageParts.size + " 张图片，准备上传")
        }
        val messages = parseMessages(messagesJson)
        // ── 临时诊断：客户端提示词到底放在哪里 ──
        // 轨迹表显示客户端有「初始系统提示词」，但 messages[] 里看不到 system 角色。
        // 这里把 body 的顶层键、messages 角色序列、以及各顶层字符串键的前 200 字打出来，
        // 用来确认它究竟放在 messages 的别的 role、还是顶层独立字段（如 system / prompt）。
        runCatching {
            val keys = body.keys().asSequence().toList()
            LogStore.i(
                TAG,
                "BODY诊断 keys=" + keys +
                    " roles=" + messages.joinToString(",") { it.role } +
                    " msgs=" + messages.size,
            )
            for (k in keys) {
                if (k == "messages" || k == "tools") continue
                val v = body.opt(k)
                if (v is String && v.isNotBlank()) {
                    LogStore.i(TAG, "BODY诊断 顶层字段 " + k + " = " + v.take(200))
                }
            }
            for ((i, m) in messages.withIndex()) {
                LogStore.i(
                    TAG,
                    "BODY诊断 msg[" + i + "] role=" + m.role +
                        " content=" + (m.content ?: "").take(160).replace("\n", " "),
                )
            }
        }


        // ── 外部对话：解析归属 + 规划投喂方式（设计文档 §7.1 / §7.2）──
        // 这里**不再解析用户的 App 会话**。旧实现把 /v1 的上下文挂在用户会话上，
        // 于是外部调用与 App 聊天互相串味、并跟随桌面页焦点漂移（P0-1）。
        // 现在增量通道用的是「外部对话自己的隔离记录」，App 会话完全不参与。
        val store = ExternalConversationStore(ExternalConversationStore.defaultRoot(context.filesDir))
        val now = System.currentTimeMillis()
        runCatching { store.evict(now) }   // 顺手回收（TTL / LRU）

        val clientTurns = normalizeClientMessages(messages)
        // ── 会话绑定（用户确认语义：设置页选定的会话是**唯一绑定**）──
        // 一旦设置页配了会话，所有 /v1 请求都归入它，客户端每轮换 session_id 也不影响 ——
        // 否则每换一次 id 就会新建一个 DeepSeek 服务端会话，会话列表里会不停冒出新会话。
        // 未配置时才退回：X-Conversation-Id > X-Session-Id > body.session_id > body.user > 首轮内容派生。
        // 注：曾按「无 system + 无 tools + 单条 user」把一次性请求（如 DSH 的会话标题生成）
        // 分流到独立会话，避免它污染绑定的消息树。**已撤回** ——
        // 该形状与「极简客户端的正常一轮对话」完全同形，而客户端语义（谁是一次性调用）
        // 不上线，判据不足以支撑这个决定：一旦误判，极简客户端会整体失去绑定连续性。
        // 代价（有意接受）：客户端若发辅助调用，它的问答会留在绑定会话树里。
        val settingsSeed = ApiForwardPrefs.sessionId(context).takeIf { it.isNotBlank() }
        val explicitSessionId = conversationIdHeader ?: sessionIdHeader
            ?: body.optString("session_id").takeIf { it.isNotBlank() }
            ?: settingsSeed
        val derivedKey = if (settingsSeed != null) {
            "s_" + sanitizeKeyPart(settingsSeed)
        } else {
            deriveConversationKey(
                explicitConversationId = explicitSessionId,
                bodySessionId = null,
                bodyUser = body.optString("user").takeIf { it.isNotBlank() },
                clientTurns = clientTurns,
            )
        }
        // 绑定到某个**会话 id** 时（s_ 前缀），复用该会话已有的服务端会话与续聊锚点 ——
        // 否则"归入那个会话"只是名义上的：记录里没有服务端会话，仍会新建一个。
        // 客户端传来的会话 id，**只有在长得像上游 UUID 时**才能当服务端 chat_session_id 用。
        // 实测：`X-Conversation-Id: forktest-alpha` 被原样塞进上游 → DeepSeek 直接 500
        // （"chat_session_id: UUID parsing failed ... found `o` at 2"），我们又把这个
        // 上游反序列化错误当成自己的 500 抛回客户端 —— 客户端拿不到任何可行动的提示（§1.4）。
        fun isUpstreamSessionId(s: String): Boolean =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
                .matches(s)
        val explicitUpstreamId = explicitSessionId?.takeIf { isUpstreamSessionId(it) }
        if (explicitSessionId != null && explicitUpstreamId == null) {
            // 不静默：告诉调用方这个 id 被忽略了，以及为什么
            LogStore.w(
                TAG,
                "客户端会话 id 不是合法 UUID，已忽略、不作为上游 chat_session_id：$explicitSessionId",
            )
        }
        // 无效的客户端 id 退回设置页绑定的会话；绑定会话也不是 UUID 时同为 null（→ 新建会话）
        val boundSessionId = if (derivedKey.startsWith("s_")) {
            explicitUpstreamId ?: settingsSeed?.takeIf { isUpstreamSessionId(it) }
        } else null
        val backend = auth.getBackend()

        // ── 绑定模式 ──
        // 绑定了具体会话时，续聊位置以**该会话自己的持久化锚点**为准：
        // 不参与前缀比对，也**不新建服务端会话**。
        //
        // 为什么必须这样：客户端不一定会把助手回复回传进 messages（很多客户端自己管历史，
        // 只发它认为必要的部分）。那样前缀比对必然失败 → 判为分叉 → resetSession →
        // 另起一个服务端会话，表现就是**每轮都冒出新会话**。
        // 绑定语义下不该给这条路径任何自主权：客户端 messages 只用于决定"这一轮发哪条"，
        // 续聊接在哪里由会话自身的锚点决定。
        val boundState = if (boundSessionId != null && backend == BackendType.DEEPSEEK_REVERSE) {
            readBoundSessionState(context, boundSessionId)
        } else {
            null
        }

        // 显式 key 查不到时用 messages 前缀反查 —— 很多客户端不传任何标识，
        // 这是唯一能把它们认回同一个对话的手段（仅非绑定模式需要）。
        // 绑定模式也读同一条记录 —— 它既当「系统提示词 / 工具声明是否已注入过」的台账，
        // 也当**锚点兜底**：绑定会话若不是 App 会话列表里的会话（例如 /v1 外部请求
        // 指定的服务端 UUID），readBoundSessionState 读不到锚点，
        // 没有这层兜底就会每轮 parent_message_id=null、服务端每轮开新分支。
        val boundLedger = if (boundState != null) store.load(derivedKey) else null
        val found = if (boundState != null) store.load(derivedKey)
        else store.load(derivedKey) ?: store.findByMessagePrefix(clientTurns)
        val convKey = found?.convKey ?: derivedKey

        // ── 辅助请求（会话标题生成之类）──
        //
        // 真实现场：客户端在发主对话的同时，另发一个「给会话起标题」的请求
        // （developer + user，没有 tools，msgs=2）。它和主请求**共用同一个 convKey**，
        // 于是：① 在按会话的互斥锁上排队，主请求要跑 6~8s，它等满 5s 拿不到槽位 → 429；
        // ② 落盘时把主对话的记录覆盖成 2 条，主请求下一轮比对必然对不上。
        //
        // 判据刻意收窄（宁可漏判，不可误判）：
        //   - 客户端没声明 tools（辅助调用不需要工具）；
        //   - 且没有任何 assistant 消息（不是多轮对话）；
        //   - 且消息数 ≤ 2。
        // 极简客户端「无 tools 的一轮问答」也满足前两条，但那种请求本来就不需要
        // 锚点连续性 —— 它每轮都是独立问答，跳过闸门与记录不影响正确性。
        //
        // 判据是「形状 + 确认」两级，绝不靠形状单独定罪（be4c9db1 的教训）：
        //
        //  1. **形状**：无 tools、无 assistant、消息数 ≤ 2。极简客户端的一轮问答也长这样，
        //     所以它只用来**圈定候选**，不构成判决；
        //  2. **确认**：候选里再看「客户端是否显式给了会话标识」。
        //     - 带了 X-Conversation-Id / X-Session-Id / body.session_id → 它明确说自己
        //       属于某个对话，那就**必须**按正常对话处理（极简客户端正是这种，
        //       一旦误判成辅助请求就会失去绑定连续性）；
        //     - 什么都没带（DSH 实测就是如此）→ 它没有对话身份，一次问答用完即弃，
        //       隔离出去不会伤害任何人。
        //
        // 这条确认把误判面收敛到「形状对得上、且不声明任何身份」的请求 ——
        // 那类请求本来也没有可延续的对话语义，隔离与否都不影响正确性。
        val shapesLikeAuxiliary = body.optJSONArray("tools") == null &&
            clientTurns.none { it.role == "assistant" } &&
            clientTurns.size <= 2
        val clientDeclaredIdentity = !explicitSessionId.isNullOrBlank()
        val isAuxiliaryRequest = shapesLikeAuxiliary && !clientDeclaredIdentity
        // 辅助请求（标题生成）走**独立的服务端会话 + 独立的本地记录**：
        //  - 锁：不与主对话抢同一条上游会话（否则两个请求交替覆盖锚点）；
        //  - 服务端会话：主对话的消息树里不再多出两条 parent=null 的孤立消息；
        //  - 本地记录：标题问答有地方落盘，不再「发出去、回复到了、却没留痕」。
        // 形状同形不能当「客户端属于哪个对话」的判据（撤回记录见 be4c9db1），
        // 这里只用它把辅助请求**隔离**出去，不改变任何对话归属语义。
        val gateKey = if (isAuxiliaryRequest) auxKey(convKey) else convKey
        /** 辅助请求独占的上游会话 id（按 auxKey 落盘，与主对话无关）。 */
        var auxServerSid: String? = if (isAuxiliaryRequest) store.load(gateKey)?.serverSessionId else null

        // 注入台账：本轮实际注入了哪些声明（供下面落盘）
        var ledgerSysFp: String? = null
        var ledgerToolsFp: String? = null
        // 本轮投喂形态：决定记录怎么推进（与结构契约 turns[i] ↔ 客户端第 packedThrough+i 条对齐）
        var ledgerPackedThrough: Int? = null
        var ledgerUserText: String? = null
        // 本轮是否允许推进轮次表（失配时禁止，避免覆盖链依据）
        var ledgerCanAdvance = true

        var plan: CompatPlan
        if (isAuxiliaryRequest) {
            // ── 辅助请求（标题生成）：整段投喂，不碰主对话的服务端会话与轮次表 ──
            //
            // 它是**一次性问答**：没有历史可续，也不该在上游留下任何痕迹。
            // 旧行为让它走绑定分支 → 只发「最后一条 user」→ 挂进主对话的消息树，
            // 于是主树里多出两条 parent_message_id=null 的孤立消息（实测）。
            // 现在改成「整段拼成一条 prompt + 自带一条一次性上游会话」。
            // ⚠️ DEEPSEEK_REVERSE 不吃 messages[]：它的适配器只取最后一条当 prompt。
            // 所以这里把整段拼成一条 prompt（system 在前、user 在后），而不是发
            // FullMessages —— 那会让标题请求只剩「Generate the session title…」那半句，
            // 丢掉 system 里的长度/语言约束。拼接只影响这一次请求，不写任何记录。
            val auxPrompt = buildString {
                for (m in messages) {
                    val body = m.content?.takeIf { it.isNotBlank() } ?: continue
                    if (length > 0) append("\n\n")
                    append(body)
                }
            }
            plan = CompatPlan.Incremental(auxPrompt, messages.lastIndex.coerceAtLeast(0))
        } else if (boundState != null) {
            // 绑定模式下只发「最后一条 user」；历史由该会话的服务端消息树承担。
            //
            // 例外：客户端刚回传工具结果时，本轮要发的是**结果**而不是旧问题 ——
            // 否则模型看不到结果，会重复调用同一个工具，连环 tool_call 后被上游限流。
            //
            // 且必须跳过**纯元信息**的 user（时间戳 / 时区 / system-reminder / 运行时上下文）。
            // 真实现场（17:28）：DSH 每条用户消息后面都跟一条
            // "Time sampled while preparing turn 3…"，取最后一条 user 就只发了时间戳，
            // 用户的「你好」和图片全丢 —— 模型答「你发的还是同一张截图」。
            val lastUserIdx = messages.indexOfLast {
                it.role == "user" && !isMetaOnlyUserMessage(it.content)
            }.takeIf { it >= 0 } ?: messages.indexOfLast { it.role == "user" }
            val toolRes = toolResultsPrompt(messages)

            // 首轮（服务端会话还是空的）必须发**客户端全量内容**，不能只发最后一条 user。
            // 反例（实测 DSH）：它一轮会发 [system, user("你好"), user(运行时上下文)]，
            // 只取最后一条 user 就会把用户真正的问题丢掉，发过去的只剩样板文 ——
            // 表现就是"排版不对"（内容组装错了）与"没有延续"（模型答的不是被问的）。
            // 之后服务端会话记住了历史，才退回"只发新增"。
            // 与 App 内同源：首条注入完整提示词，之后只发新消息原文。
            // ── 客户端历史 ↔ 上游链 的一致性校验（绑定模式下也曾被跳过，是个回归）──
            // 「绑定用哪个会话」与「在该会话里从哪儿续」是两件正交的事：
            // 前者由设置页决定，后者必须靠 messages 前缀比对决定 —— 缺了后者，
            // 客户端一旦编辑/截断历史，我们仍按旧锚点硬发，服务端会在一条已经对不上的链上续，
            // 表现为答非所问且无从察觉。
            val match = boundLedger?.let { matchConversation(it, clientTurns) } ?: ConvMatch.NoMatch

            // 表是否可推进：只有**与现有表一致**的请求（增量/幂等），或首次建立（表为空）时才推进。
            // ⚠️ 失配时若照样改写表，会把整条链的依据覆盖掉 ——
            // 实测场景：绑定会话被两条请求流共用（主对话 + 客户端的辅助调用，如会话标题生成），
            // 它们各自按自己的 messages 推进同一张表、互相覆盖，
            // 下一轮主对话就"第 0 条即分叉"，进而误触 edit_message 在好链上建分支。
            // 宁可表暂时落后，也不能让它被无关请求改写。
            // ⚠️ 携带工具结果的请求**不参与分叉判定**：轮次表的粒度是「一轮 user + 一轮 assistant」，
            // 而 OpenAI 的工具循环是「assistant(可能含 K 个 tool_calls) → K 条 tool 结果 → assistant…」，
            // 表里没有 tool 的位置 —— 拿它去比对必然失配。
            // 实测：模型一轮发 3 个 tool_call，此后**每轮都判 Fork**、每轮发全量转录，
            // 而锚点 2→4→6 一直正常推进，说明链本身是连续的，是检测错了。
            // ── 决策统一交给纯函数 decideBound（本仓库 §1.2 单一事实源）──
            // 这段判断原先内联在此，与 Context/org.json 耦合而无法单测；抽出后：
            //  - 判据只有一处实现，不会出现"测试覆盖的规格"与"实际执行的代码"分叉；
            //  - 五类分支（首轮 / 链一致 / 带工具结果 / 分叉可定位 / 分叉不可定位）已有单测。
            val hasToolResults = toolResultsPrompt(messages) != null
            val tableReady = !boundLedger?.turns.isNullOrEmpty()
            // 分叉点可定位到的「被编辑用户消息」服务端 id（仅 Fork 时有意义；
            // 是否真走 edit_message 由 decideBound 决定，它还会排除 hasToolResults）
            val forkEditIdRaw: String? = run {
                if (match !is ConvMatch.Fork) return@run null
                val idx = match.matchedClientMessages - (boundLedger?.packedThrough ?: 0)
                val t = boundLedger?.turns?.getOrNull(idx) ?: return@run null
                t.serverMessageId?.takeIf { t.role == "user" && it.isNotBlank() }
            }
            val d = decideBound(
                tableReady = tableReady,
                hasToolResults = hasToolResults,
                isFirstUpstreamTurn = boundState.second == null,
                match = match,
                nonSystemCount = messages.count { it.role != "system" },
                editServerMessageId = forkEditIdRaw,
            )
            ledgerCanAdvance = d.canAdvanceTable
            if (tableReady && !d.canAdvanceTable) {
                LogStore.w(
                    TAG,
                    "本轮与上游链不一致（${match::class.simpleName}），仅发内容、**不推进轮次表**（避免覆盖链依据）",
                )
            }
            if (match is ConvMatch.Fork && !hasToolResults) {
                // 降为 INFO：fork 是客户端的**正常语义**（子代理分叉会话就是从主链岔出去），
                // 服务端消息树本就支持分支，主链读不到岔出的轮次。按 WARN 报会淹没真问题。
                LogStore.i(
                    TAG,
                    "客户端历史与上游链在第 ${match.matchedClientMessages} 条不一致，" +
                        "本轮改发全量转录对齐（fork/编辑场景属预期）",
                )
            }
            // 诊断：把「客户端消息形状」与「台账形状」一起打出来。
            // 轮次表表示不了工具循环（表里只有 user/assistant，客户端还有 tool），
            // 要断定错位发生在第几条、差多少，必须同时看到两侧的真实序列。
            // 这条日志是**临时测量**，定位完就删。
            LogStore.i(
                TAG,
                "形状诊断：client=[" + messages.joinToString(",") { it.role } + "] " +
                    "turns=" + (boundLedger?.turns?.size ?: -1) +
                    " packedThrough=" + (boundLedger?.packedThrough ?: -1) +
                    " nonSystem=" + messages.count { it.role != "system" } +
                    " match=" + match::class.simpleName,
            )

            // ── 系统提示词 / 工具声明：按**注入台账**决定，不用"有没有锚点"猜 ──
            // 绑定模式只发"最后一条 user"，而 system 的角色不是 user，不注入就等于**整条丢弃**
            // （CompatChatRunner 绕开了 ChatBridge，App 自己的 composeDeepSeek 注入也不会跑）。
            //
            // 判据是「这次的内容指纹 ≠ 上次已注入的指纹」——首次、或客户端换了提示词时注入；
            // 没变就不重复注入（每轮重发会撑大上下文并造成指令冲突，表现就是"重发了上次"）。
            // developer 与 system 同义：DSH 这类客户端用 developer 下发 agent 指令，
            // 只认 system 会把整段身份/规则丢掉（模型表现成「不知道自己在哪个项目」）。
            // 去重：客户端常把同一段身份提示词同时放进 system 与 developer（实测 DSH 就是如此），
            // 原样 join 会让同一份长提示词在上游上下文里出现两三遍 —— 既费 token 又造成指令权重被放大。
            // 按「内容相同」去重（不按角色），因为两者的语义在 OpenAI 规范里本就同义。
            //
            // 只去掉**完全重复**的整段内容；部分重叠（例如 developer 是 system 的子集）不动 ——
            // 那种情况下谁该保留没有确定答案，擅自裁剪会丢信息。
            val systemText = messages
                .filter { it.role == "system" || it.role == "developer" }
                .mapNotNull { it.content?.takeIf { c -> c.isNotBlank() } }
                .distinct()
                .joinToString("\n\n")
                .trim()
            val sysFp = textFingerprint(systemText)
            val toolsFp = toolsDeclaration?.let { textFingerprint(it) }
            val needSys = systemText.isNotEmpty() && boundLedger?.systemFp != sysFp
            val needTools = toolsDeclaration != null && boundLedger?.toolsFp != toolsFp

            // system / tools 的注入已并入 incrementalPrompt（仅首轮），这里不再单独拼 prefix，
            // 否则同一段提示词会出现两次（撑大上下文且指令冲突）。
            if (needSys) ledgerSysFp = sysFp
            if (needTools) ledgerToolsFp = toolsFp

            // 记录本轮投喂形态：发全量转录 → packedThrough；只发一条 → 追加一轮。
            // 不维护 turns 的话，下一轮的 matchConversation 拿不到任何依据
            // （记录里 turns 恒为空 = 空前缀 = 任何请求的前缀，还会让 findByMessagePrefix 误命中）。
            val lastUserText = messages.getOrNull(lastUserIdx)?.content?.takeIf { it.isNotBlank() }
            ledgerUserText = lastUserText ?: (toolRes ?: "")
            // 本轮恒为增量投喂（不再发全量转录），packedThrough 保持 null
            ledgerPackedThrough = null
            // 本轮「新增部分」在客户端 messages 中的起点。
            //  - 增量：从比对出的新增起点开始；
            //  - 首轮（无锚点 / NoMatch）：**从 0 开始**，把客户端的全部消息都发出去。
            //    不能退化成「只发最后一条 user」—— 多段 user 的客户端（如 DSH 把
            //    AGENTS.md、skills 清单、时间戳分成多条 user 发）会因此丢掉大部分上下文，
            //    表现为模型完全不知道自己在什么项目里、该守什么规则。
            val isFirstTurn = boundState.second == null && boundLedger == null
            //  - 分叉：从**分叉点**开始，把客户端有、上游链没有的那一段全发出去。
            //    不能只发最后一条 user —— 真实现场（17:28）分叉点在第 9 条，
            //    客户端新增的是 [你好]、[时间戳] 两条 user，只发最后一条就只剩时间戳。
            //    比对出来哪条不一致，就把那之后的一律补上，这才是「对齐」的本义。
            val newStart = when {
                isFirstTurn -> 0
                match is ConvMatch.Incremental -> match.newUserIndex
                // 分叉：从分叉点开始补齐。
                //
                // 但起点必须**再往后收一步**：matchedClientMessages 是「前 N 条一致」，
                // 索引 N 本身已经是那条不一致的消息。真实现场（19:36）：
                // 客户端末尾是 [user(测试,你只需要回复收到), user(时间戳)]，
                // 分叉点算成 23 = 最后那条时间戳的下标，于是只发了时间戳，
                // 用户真正说的「测试,你只需要回复收到」被跳过 —— 模型答「只收到一条时间戳」。
                // 从分叉点往前找最近的一条**有实质内容的 user**，从它开始发。
                match is ConvMatch.Fork -> forkStartIndex(messages, match.matchedClientMessages)
                else -> lastUserIdx.coerceAtLeast(0)
            }
            // 是否需要在本轮注入 tools / system 声明。
            // 判据是**注入台账**，不是「服务端会话有没有锚点」——
            // 绑定模式下会话往往早就有锚点（是用户在设置页选的既有会话），
            // 用锚点判断会导致声明永远注不进去。
            // 台账里没有指纹 = 这个会话还没注入过，本轮补上；有指纹且未变 = 跳过。
            val neverInjected = boundLedger?.toolsFp == null || boundLedger.systemFp == null
            val includeDecl = neverInjected || needTools || needSys
            val incrementalPrompt = renderOpenAiIncremental(
                body = body,
                newMessages = incrementalMessages(messages, newStart),
                includeDeclarations = includeDecl,
                systemText = if (includeDecl) systemText else null,
            )

            val forkEditId = d.editBranchMessageId
            plan = if (forkEditId != null) {
                LogStore.i(TAG, "分叉点定位到用户消息 id=$forkEditId，改用 edit_message 原位建分支")
                CompatPlan.EditBranch(
                    // 增量投喂：首轮带声明，之后只发新增内容
                    userText = incrementalPrompt,
                    editServerMessageId = forkEditId,
                    forkClientIndex = (match as? ConvMatch.Fork)?.matchedClientMessages ?: 0,
                )
            } else {
                CompatPlan.Incremental(
                    userText = incrementalPrompt,
                    newUserIndex = lastUserIdx.coerceAtLeast(0),
                )
            }
        } else {
            // 工具声明只在「上游会话刚开始」时注入一次（首次请求 / 刚重建过服务端会话 / 打包重放）：
            // DeepSeek 逆行的工具清单本就是仅首条注入，之后由服务端会话记住；
            // 每轮重复注入只会撑大上下文并造成指令冲突。
            plan = planCompat(backend, found, messages, toolsDeclaration = null)
            val needsFreshInjection = found?.serverSessionId == null ||
                (plan is CompatPlan.PackedReplay && plan.resetSession)
            if (needsFreshInjection && toolsDeclaration != null) {
                plan = planCompat(backend, found, messages, toolsDeclaration)
            }
        }

        if (plan is CompatPlan.FullMessages && messages.isEmpty()) {
            return fail(400, "messages 中没有可用内容", "invalid_request_error")
        }
        // 辅助请求必须豁免这条校验：它的 plan 是 Incremental(auxPrompt, ...)，
        // 而「拼出来是空」只可能意味着客户端真发了个空 messages —— 那种情况
        // FullMessages 分支（messages.isEmpty()）已经拦过。这里若照拦，
        // 形状合规的标题请求会在**发出前**被 400 掉，等于又把请求丢了。
        if (!isAuxiliaryRequest && plan !is CompatPlan.FullMessages &&
            CompatChatRunner.promptOf(plan).isBlank()
        ) {
            return fail(400, "messages 中没有可用内容", "invalid_request_error")
        }
        LogStore.i(
            TAG,
            "投喂规划 backend=$backend convKey=$convKey plan=${plan::class.simpleName} messages=${messages.size}"
        )

        val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").take(24)
        val created = System.currentTimeMillis() / 1000
        val acc = AssistantAccum()
        // 流式信封探针：先攒后判，避免把 assistant 信封的壳发给客户端
        val envelopeProbe = EnvelopeProbe()
        // 5 秒窗口缓冲的状态：首个 Content 到达时记时间，期满一次性下发。
        val windowBuf = StringBuilder()
        // 流式标签探针：拦下 <run_code>…</run_code> 这类协议段，不让它进正文。
        // 只认当前会话暴露的工具名（从请求体的 tools 里取）。
        val toolTagProbe = ToolTagProbe(
            (body.optJSONArray("tools")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.optJSONObject("function")?.optString("name")
                        ?.takeIf { it.isNotBlank() }
                }
            }.orEmpty() + setOf("run_code")).toSet()
        )

        // 流式下两个必须维护的状态：
        //  - roleSent：OpenAI 规范要求首帧带 role。旧实现 chunkFrame 的 role 形参
        //    在全部 8 个调用点都传 null，**从未发过 role**。
        //  - sentContentLen / sentThinkingLen：ContentReplace 是"整段替换"语义，
        //    而 SSE delta 是**追加**语义。直接把 full 当 delta 发，客户端会追加成
        //    "半截 + 整段"的重复正文。必须转成后缀增量。
        var roleSent = false
        var sentContentLen = 0
        var sentThinkingLen = 0
        /**
         * 是否允许向客户端发帧。
         *
         * 格式错误重试的前置条件是「一帧都没发过」（SSE 无法回退）。但旧实现里思考/正文
         * 一到达就 send，started 立刻为 true，于是「格式写坏 → 回喂模型重写」这条路
         * **永远走不到**，直接落进 502 —— 真实现场：模型写坏 DSML，网关既没把语法错误
         * 告诉 DeepSeek、也没重试，客户端只拿到 502。
         *
         * 现在把关口前移：在「本轮格式是否合法」尚未判定前（还没解出 tool_call、也没到 Done）
         * 暂不发帧，只累积在 acc / windowBuf 里；判定合法或到 Done 时再统一放行。
         * 代价是首字延迟变大（用户已确认接受）。
         */
        fun ensureRole() {
            // hold 由 send 统一拦截，这里只判断 role 是否已发。
            if (!roleSent) {
                roleSent = true
                send(chunkFrame(id, created, model, role = "assistant"))
            }
        }

        // ── 服务端会话：仅增量通道需要 ──
        // 全量通道的上游自带全量 messages，不需要服务端会话。
        // 取值顺序：外部对话记录 → 绑定会话的持久化状态 → 新建。
        var serverSid = when {
            // 辅助请求：绝不用主对话那条上游会话（否则两条孤立消息会挂进主树）。
            // 它只在有自己记录时续用自己那条；没有就留空，走 FullMessages 整段投喂，
            // 不新建任何服务端会话 —— 一次性请求不需要「上游记忆」。
            isAuxiliaryRequest -> auxServerSid
            boundState != null -> boundState.first
            else -> found?.serverSessionId
        }
        // 绑定模式不建新会话：会话是用户选定的，服务端会话由它自己决定。
        // 辅助请求是例外：它**必须**有自己的一条上游会话，但绝不能是主对话那条 ——
        // 否则标题那两条 parent=null 的消息会挂进主树（真实现场）。所以这里给它
        // 单独建一个一次性会话，用完就随上游超时自行淘汰，不进用户会话列表。
        if (plan !is CompatPlan.FullMessages && (boundState == null || isAuxiliaryRequest)) {
            if (plan is CompatPlan.PackedReplay && plan.resetSession) {
                // 分叉 / 对齐失效：服务端那棵树已与客户端叙事不一致，必须另起一个。
                // （DeepSeek 其实支持 edit_message 原位建兄弟分支，那是阶段 3 的最优路径；
                //   在那之前退化为"另起会话 + 打包重放"，代价更高但结果正确。）
                serverSid = null
            }
            if (serverSid.isNullOrBlank()) {
                val token = auth.getToken()
                if (token.isNullOrBlank()) {
                    return fail(401, "DeepSeek 逆向后端需要先登录，才能作为外部端点使用", "invalid_request_error")
                }
                serverSid = runCatching { DeepSeekApi.createSession(token) }.getOrElse {
                    return fail(502, "创建服务端会话失败: ${it.message}", "server_error")
                }
            }
        }

        // 事件出口：只喂给本请求的 emit（转成 OpenAI 帧），不进 StreamTaskManager、不广播 SSE。
        val onEv: (MessageEvent) -> Unit = { ev ->
                acc.apply(ev)
                if (stream) {
                    when (ev) {
                        is MessageEvent.Content -> {
                            ensureRole()
                            // 流式信封缓冲：模型可能把整条回复包成 assistant JSON 对象。
                            // 逐 token 直发会让客户端先看到 {"role":"assistant"...} 这串壳，
                            // 等 Done 再解包已经晚了（字已经发出去了，SSE 无法回退）。
                            // 所以先攒着，一旦确认不是信封就立刻全部放行，之后直通。
                            // 先过标签探针：命中工具调用段则整段丢弃，不发给客户端。
                            // 探针返回空串表示仍在缓冲（等闭合标签），此时不能发任何内容。
                            val tagOut = toolTagProbe.feed(ev.delta)
                            // ── 全程 hold：正文一律攒到 Done 再判定、再下发 ──
                            // 旧实现按「5 秒窗口期满」解除 hold，那是**时钟**判据、不是**合法性**判据：
                            // 窗口一满就把后续残片原样放出去，`started` 立刻为 true，
                            // 于是 shouldRetryMalformed 的 `!started` 前置条件再也满足不了 ——
                            // 模型写坏协议时既没回喂、也没重试，客户端只拿到被 stripToolProtocol
                            // 削平的残文或一个 502（真实现场）。
                            //
                            // SSE 无法回退，「本轮协议是否合法」只有 Done 才能确定
                            // （Done.content 是上游清洗后的最终文本）。所以这里不再按时钟解锁：
                            // 正文全程只累积进 windowBuf，唯一的下发裁决点在 Done 分支。
                            // 代价是首字延迟 = 整轮生成时间（用户已确认接受，见上方 hold 注释）。
                            windowBuf.append(tagOut)
                            // 信封探测：不直发任何内容。
                            // ⚠️ 只在**尚未判定**时喂 —— 已判定「不是信封」后再喂会把同一段
                            // delta 重复攒进 release() 的结果，最终与 windowBuf 叠加成重复正文。
                            if (!envelopeProbe.done) envelopeProbe.feed(ev.delta)
                            if (envelopeProbe.done) {
                                // 判定「不是信封」：**不要在这里 send** ——
                                // release() 返回的正是已 append 进 windowBuf 的同一段内容，
                                // 直发一次、Done 再发一次 = 正文整段重复（实测「返回1→11」）。
                                // 这里只需把信封探针的缓冲释放掉（丢弃，内容已在 windowBuf 里）。
                                envelopeProbe.release()
                            }
                        }
                        is MessageEvent.Done -> {
                            // 探针若仍在缓冲（整条回复都可能是信封），流结束时收尾。
                            //
                            // 三种情形：
                            //  1) 探针已判定「不是信封」：内容早发完了，无需处理；
                            //  2) 确认是信封：缓冲内容整体丢弃，改为发出**解包后的正文**
                            //     （acc.apply 已解包，content 里是干净的正文）；
                            //  3) 判定失败按普通正文处理：把缓冲发出去，一个字不丢。
                            // 探针状态决定收尾动作，**不看 done 标志**：
                            // feed() 一旦判定「是信封」就立刻置 done=true（后续增量不再缓冲），
                            // 若这里再用 `if (!done)` 判断，就会跳过补发，正文永远发不出去
                            // （实测：日志显示 isEnvelope=true 但客户端 content 全 null）。
                            if (!envelopeProbe.done) envelopeProbe.finish()
                            // ── 写坏的 JSON 调用：正文同样不许下发，也不许解除 hold ──
                            //
                            // 真实现场：模型把调用写成 JSON，但 code 值里的引号没转义。
                            // 解析器一条调用都解不出，正文因此是那段坏 JSON。旧实现到这里
                            // 无条件 holdFrames = false 并把正文发出去，于是：
                            //  1. 客户端看到一坨无法理解的 JSON 字面量；
                            //  2. started 被置 true，shouldRetryMalformed 的 !started
                            //     前置条件再也满足不了 —— **回喂模型重写这条路被自己掐断**，
                            //     直接落到 502（日志：parseErrors=1 却没有任何一次重试）。
                            //
                            // 判据用解析器自己的语法检查：有调用意图（name + arguments 共现）
                            // 且语法确实有问题，就判定「这是写坏的调用」，按工具轮处理。
                            val brokenJsonCall = acc.toolCalls.isEmpty() &&
                                acc.content.contains("name") &&
                                acc.content.contains("arguments") &&
                                runCatching {
                                    com.mcp.toolbox.checkJsonProtocolSyntax(acc.content.toString())
                                }.getOrDefault(emptyList()).isNotEmpty()
                            // 本轮格式已成定局（有调用 or 普通正文），解除 hold —— 否则下面的
                            // send 会被 ensureRole 的闸门吞掉，客户端一个字都收不到。
                            // 写坏的调用例外：此时仍要保持 hold，让重试有机会在「客户端
                            // 什么都没收到」的前提下发生。
                            if (!brokenJsonCall) holdFrames = false
                            // ── 正文下发的唯一裁决点 ──
                            // 工具调用轮（acc.toolCalls 非空）**整段正文都不发**：
                            //  1. 调用本身已通过 tool_calls 字段表达，正文只是模型的解释；
                            //  2. 解释里常夹带模型自己写的调用文本（DSML / 半截 JSON），
                            //     剥离后往往只剩残文，发出去既无意义又误导；
                            //  3. OpenAI 语义下 tool_calls 轮的 content 本就允许为 null。
                            // 写坏的 JSON 调用同属工具轮：正文是那段坏 JSON，发出去只会误导。
                            val bodySuppressed = acc.toolCalls.isNotEmpty() || brokenJsonCall
                            if (bodySuppressed) {
                                envelopeProbe.release()
                                windowBuf.setLength(0)
                                toolTagProbe.flush()
                            } else if (envelopeProbe.isEnvelope) {
                                // 信封：缓冲整体丢弃，改发**解包后的正文**
                                envelopeProbe.release()
                                // 窗口缓冲里攒的是信封壳，一并丢弃（否则会重复发送）
                                windowBuf.setLength(0)
                                toolTagProbe.flush()
                                // 正文必须再过一遍剥离：解包后仍可能含工具调用协议串
                                val body = stripToolProtocol(acc.content.toString())
                                if (body.isNotEmpty() && sentContentLen == 0) {
                                    sentContentLen = body.length
                                    send(chunkFrame(id, created, model, null, content = body))
                                }
                            } else {
                                // 信封探针已判定「不是信封」时，它的缓冲内容早已并入 windowBuf
                                // （feed 时同源），此处 release 只取残余；若已 done 则残余为空。
                                val tailOut = if (envelopeProbe.done) "" else envelopeProbe.release()
                                // 窗口缓冲统一收尾。
                                // ⚠️ 不要 append toolTagProbe.flush()：那是「等闭合但流已结束」的
                                // 残留缓冲，内容正是未闭合的协议串（如 <｜｜DSML｜｜ calls> 后半截）。
                                // 把它发出去 = 把协议泄漏给用户，与探针的目的正好相反。
                                windowBuf.append(tailOut)
                                toolTagProbe.flush()   // 丢弃，仅清空状态
                                val finalOut = stripToolProtocol(windowBuf.toString())
                                windowBuf.setLength(0)
                                if (finalOut.isNotEmpty()) {
                                    sentContentLen += finalOut.length
                                    send(chunkFrame(id, created, model, null, content = finalOut))
                                }
                            }
                        }
                        is MessageEvent.Thinking -> {
                            ensureRole()
                            sentThinkingLen += ev.delta.length
                            send(chunkFrame(id, created, model, null, reasoning = ev.delta))
                        }
                        is MessageEvent.ContentReplace -> {
                            ensureRole()
                            // 必须先剥离协议串：ContentReplace 携带的是**整段正文**，
                            // 若上游把工具调用协议也拼进 full，直接发就会漏进客户端
                            // （实测：正文里单独出现 `</｜｜DSML｜｜ calls>`）。
                            // 剥离后再按 sentContentLen 取增量，两端口径一致。
                            val full = stripToolProtocol(ev.full)
                            // 本轮已出现工具调用 → 正文整段不发（与 Done 分支同一裁决）。
                            // 这里只推进 sentContentLen，不发帧：否则工具轮的残文会先漏出去，
                            // Done 分支再想撤回已来不及（SSE 无法回退）。
                            if (acc.toolCalls.isNotEmpty()) {
                                sentContentLen = full.length
                            } else if (full.length > sentContentLen) {
                                send(chunkFrame(id, created, model, null, content = full.substring(sentContentLen)))
                            } else if (full.length < sentContentLen) {
                                LogStore.w(
                                    TAG,
                                    "ContentReplace 缩短了正文(${sentContentLen}→${full.length})，SSE 无法表达回退"
                                )
                            }
                            sentContentLen = full.length
                        }
                        is MessageEvent.ThinkingReplace -> {
                            ensureRole()
                            val full = ev.full
                            if (full.length > sentThinkingLen) {
                                send(chunkFrame(id, created, model, null, reasoning = full.substring(sentThinkingLen)))
                            } else if (full.length < sentThinkingLen) {
                                LogStore.w(
                                    TAG,
                                    "ThinkingReplace 缩短了思考(${sentThinkingLen}→${full.length})，SSE 无法表达回退"
                                )
                            }
                            sentThinkingLen = full.length
                        }
                        is MessageEvent.ToolCall -> {
                            // 解出工具调用 = 本轮格式合法，立即放行（后续帧不再受 hold 约束）
                            holdFrames = false
                            ensureRole()
                            send(toolCallFrame(id, created, model, acc.toolCalls.size - 1, ev.id, ev.name, ev.arguments))
                        }
                        else -> {}
                    }
                }
        }

        val startedAt = System.currentTimeMillis()
        // 本会话跨轮已用的 tool_call_id（运行器往里写，完成后落盘）
        val usedToolCallIds = LinkedHashSet<String>()
        // 本轮（本次外部请求）里**已经被作废的尝试**用掉的 id。
        //
        // 为什么必须分开记：格式错误重试时，上一版回复的 tool_call 已经被运行器写进
        // usedToolCallIds 了（那是跨轮持久集合，会落盘）。重试成功后，模型给出的 id
        // 往往还是 call_1 —— 撞上就**被迫改名**。客户端（LangChain / Vercel AI SDK）
        // 是靠 id 把 tool 消息和 assistant.tool_calls 对上的，改名等于对不上，
        // 下一轮直接报「tool_call_id 不存在」。也就是说：一次重试 = 一次必然的调用对不上。
        // 作废尝试里的 id 从没到过客户端，不该占用命名空间 —— 这里在重试前摘掉。
        val idsFromDiscardedAttempts = LinkedHashSet<String>()
        // 作废尝试里的**全部**上游产物（tool_call；Responses 后端的 reasoning / message
        // 条目也在这里面，它们是用 id 逐条引用的）。与 idsFromDiscardedAttempts 的分工：
        // 后者只负责「把 id 命名空间让出来」，必须摘；前者负责「整条回复作废」，不能留。
        var discardedAttemptOutcome: CompatChatRunner.Outcome? = null
        val outcome: CompatChatRunner.Outcome = try {
            // 并发闸门：按 convKey 串行化（并发请求会交替覆盖服务端锚点 →
            // 消息树分叉、两边都丢历史），同时限制全局并发（上游烧的是用户自己的额度）。
            CompatConcurrency.run(gateKey) {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(UPSTREAM_TIMEOUT_SEC * 1000) {
                        // 跨轮已用 tool_call_id：从会话记录恢复，交给运行器去重。
                        // 必须持久化而不是只放内存 —— 重启后同一会话仍在续聊，id 仍要唯一。
                        usedToolCallIds.addAll(found?.usedToolCallIds.orEmpty())
                        // 请求前限速：与 App 内的「任务执行间隔」共用 task_interval_sec。
                        // App 里这个间隔用在「工具结果回传模型之前」，避免连续请求太快被上游限流；
                        // 网关没有工具循环，等价的位置就是「每次向上游发请求之前」。
                        // 网关**不做**限流重试（那是 App 前台的策略）：间隔到点再发，失败就如实返回。
                        val gwPrefs = context.getSharedPreferences(
                            MainActivity.PREF_TAB_MODE, android.content.Context.MODE_PRIVATE,
                        )
                        val taskIntervalMs =
                            (gwPrefs.getFloat("task_interval_sec", 3f).coerceIn(0f, 30f) * 1000).toLong()
                        // 辅助请求（标题生成）**不排队**：它是与正文并行发出的一次性调用，
                        // 让它在 #aux 锁里再睡满 3 秒，等于凭空把首字延迟加长 ——
                        // 而限速的意义（避免连续打上游）对一次独立请求并不成立。
                        if (taskIntervalMs > 0 && !isAuxiliaryRequest) {
                            kotlinx.coroutines.delay(taskIntervalMs)
                        }
                        // 图片上传：DeepSeek 逆向不吃 messages[] 内联图片，
                        // 必须先 upload_file 换 fileId，再随 completion 的 ref_file_ids 下发。
                        // 放在限速 delay 之后、真正发请求之前 —— 上传本身也打上游接口。
                        // 失败时抛出：由外层 catch 转成可读错误，不静默丢图（§1.4）。
                        val refFileIds = uploadImages(context, auth, imageParts)
                        // ── 格式错误重试 ──
                        //
                        // 模型偶尔写坏工具调用格式（DSML 少竖线、缺 parameter 名等），
                        // 解析器一个都没认出来。此前直接把 502 甩给客户端，
                        // 但这是**模型内部**的问题：客户端只是调了个 API，凭什么要懂 DSML 语法？
                        // 正确做法是把错误告诉模型、让它重写，直到格式正确。
                        //
                        // 三条边界（缺一不可）：
                        //  1. 只重试「有协议痕迹但零调用」这一种（其它错误重试也没意义）；
                        //  2. 必须 `!started` —— 已向客户端发过帧就无法撤回（SSE 不可回退）；
                        //  3. 上限 3 次重试（共 4 轮），超限才如实报 502（文案面向客户端）。
                        var attempt = 0
                        var lastOutcome: CompatChatRunner.Outcome? = null
                        var lastMalformed: List<String> = emptyList()
                        // 解析器给出的**真实错因**（缺闭合标签、参数重复等）。
                        // lastMalformed 只是「正文里检出的协议片段」，前者才说明具体哪里错了。
                        var lastParseDetails: List<String> = emptyList()
                        // 解析成功但标签写法不合法时的语法问题（__repair_note__）
                        var lastSyntaxIssues: List<String> = emptyList()
                        // 实参与 tools schema 不符的违规（缺必填/类型错/多余键）
                        var lastArgIssues: List<String> = emptyList()
                        // 上一轮失败指纹：用来识别「模型又写了完全一样的东西」。
                        // 现场：闭合标签漏 `</` 时会连续 4 次输出同一段坏文本，每次都
                        // 完整跑一遍生成（约 15 万 prompt tokens），最后仍然 502。
                        // 同样的输入 + 同样的提示 → 同样的输出，再试只是烧额度。
                        var prevFailureSignature: String? = null
                        // 本次 attempt **开始前**的 id 快照。
                        //
                        // 只摘「本版新产生的 id」必须靠差分：usedToolCallIds 是跨轮集合，
                        // 里面既有历史 id（客户端早就见过，绝不能摘），也有本版刚写入的。
                        // 旧实现整包摘除跨轮集合 —— 一旦首轮就重试
                        // （found == null，没有历史可回填），历史 id 会被整体清空。
                        var idsBeforeAttempt: Set<String> = usedToolCallIds.toSet()
                        while (attempt <= 3) {
                            // 重试时把错误作为 user 消息追加：让模型看到「你上一轮写错了什么」，
                            // 但不带错误原文（省 token，描述里已指出问题）。
                            val planForAttempt = if (attempt == 0) plan else {
                                // 重试提示拼进**原 plan 的正文**，而不是新建一条独立对话：
                                // 新建会让上游多记一条 user 消息，污染会话历史。
                                // 错误必须**可行动**：只说「格式不合法」模型不知道该改哪。
                                // 优先用解析器给出的真实错因（哪个参数、缺什么、该怎么写）。
                                val detail = if (lastParseDetails.isNotEmpty()) {
                                    "具体错误：" + lastParseDetails.joinToString("；")
                                } else if (lastSyntaxIssues.isNotEmpty()) {
                                    "具体错误：" + lastSyntaxIssues.joinToString("；")
                                 } else if (lastArgIssues.isNotEmpty()) {
                                     // 契约违规（缺必填 / 类型错 / 多余键）：必须点名到参数，
                                     // 否则模型只会把整段重写一遍，大概率还是同一个错。
                                     "参数不符合工具声明：" + lastArgIssues.joinToString("；")
                                 } else if (lastMalformed.isNotEmpty()) {
                                     "检出的片段：" + lastMalformed.joinToString("；") { "「" + it + "」" }
                                 } else {
                                     "未能定位到具体位置。"
                                 }
                                 // 措辞要跟着失败面走：参数不满足 schema 时调用**是解析出来了**的，
                                 // 再说「无法解析出任何调用」会把模型带偏（它会去改标签写法，
                                 // 而真正要改的是参数内容）。
                                 val argOnly = lastArgIssues.isNotEmpty() && lastParseDetails.isEmpty() &&
                                     lastSyntaxIssues.isEmpty() && lastMalformed.isEmpty()
                                 val what = if (argOnly) {
                                     "你上一轮输出的工具调用参数不符合工具声明"
                                 } else {
                                     "你上一轮输出的工具调用格式不合法，无法解析出任何调用"
                                 }
                                 val hint = "\n\n[系统提示]" + what + "。" + detail +
                                     "。请严格按当前会话声明的工具调用协议重新输出该调用，" +
                                     "不要输出任何解释性文字。"
                                when (plan) {
                                    is CompatPlan.Incremental ->
                                        plan.copy(userText = plan.userText + hint)
                                    is CompatPlan.Regenerate ->
                                        plan.copy(userText = plan.userText + hint)
                                    is CompatPlan.EditBranch ->
                                        plan.copy(userText = plan.userText + hint)
                                    is CompatPlan.PackedReplay ->
                                        plan.copy(prompt = plan.prompt + hint)
                                    is CompatPlan.FullMessages -> plan
                                }
                            }
                            val o = CompatChatRunner.run(
                                auth = auth,
                                plan = planForAttempt,
                                thinking = thinking,
                                serverSessionId = serverSid,
                                // 重试时用**上一轮的 anchor** 作锚点：否则同一锚点被回复两次，
                                // 上游会建出兄弟分支，客户端下轮续聊就接错了地方。
                                //
                                // 辅助请求例外：它有自己的上游会话，锚点也必须来自**自己的**记录。
                                // 借用主对话的 anchorMessageId，等于让标题消息挂到主树的某个节点下 ——
                                // 那样一来「独立会话」就白做了，孤立消息又回来了。
                                parentMessageId = if (attempt == 0) {
                                    when {
                                        isAuxiliaryRequest -> auxServerSid?.let { store.load(gateKey)?.anchorMessageId }
                                        boundState != null -> boundState.second ?: found?.anchorMessageId
                                        else -> found?.anchorMessageId
                                    }
                                } else {
                                    if (isAuxiliaryRequest) lastOutcome?.anchorMessageId
                                    else lastOutcome?.anchorMessageId ?: found?.anchorMessageId
                                },
                                usedToolCallIds = usedToolCallIds,
                                refFileIds = refFileIds,
                                // 历史里已作废的上游条目：出站前整条摘掉。
                                // 只给「已落库的」——本轮 attempt 内新作废的由
                                // effectiveOutcome 落盘，下一轮自然带上来。
                                discardedUpstreamItems = LinkedHashSet(
                                    found?.discardedUpstreamItems.orEmpty() +
                                        idsFromDiscardedAttempts,
                                ),
                                onEvent = onEv,
                            )
                            lastOutcome = o
                            // ── 瞬时故障单独一条重试轴 ──
                            // 限流 / 5xx / 网络抖动与「模型输出格式坏」是两回事，
                            // shouldRetryMalformed 见到 error 会直接判「不重试」，
                            // 于是限流被原样甩成 500 给客户端，客户端只能自己再打一次 ——
                            // 而那一次间隔只有 0.2s，必然还是限流（现场连撞三次）。
                            // 这里退避后重试，且**不改写任何内容**（重新生成同一轮）。
                            val transientMsg = o.error?.message ?: acc.error
                            if (!started && attempt < MAX_TRANSIENT_RETRY &&
                                isTransientUpstreamError(transientMsg)
                            ) {
                                val backoff = 1_000L shl attempt
                                LogStore.w(
                                    TAG,
                                    "上游瞬时失败（第 " + (attempt + 1) + " 次），退避 " +
                                        backoff + "ms 后重试：" + transientMsg?.take(160),
                                )
                                // runBlocking 里，睡住这个线程就是睡住这一路请求；
                                // 不阻塞别的请求（每路请求是独立线程 + 自己的上游流）。
                                Thread.sleep(backoff)
                                attempt++
                                acc.reset()
                                envelopeProbe.reset()
                                toolTagProbe.reset()
                                windowBuf.setLength(0)
                                roleSent = false
                                sentContentLen = 0
                                sentThinkingLen = 0
                                holdFrames = true
                                // 瞬时失败的那一次回复同样作废（Responses 侧已经落了 id）：
                                // 不登记的话，这些条目会以「带 id 但客户端从没见过」的形态
                                // 留在本轮记录里，下一次请求上游直接回
                                // 「No tool output found for tool call ...」。
                                discardedAttemptOutcome = o
                                continue
                            }
                            // 实参是否满足客户端声明的 tools schema。
                            // 解析成功 ≠ 调用可用：缺必填 / 类型错 / 多余键都必须回喂模型，
                            // 否则客户端拿到的是一条执行必炸的调用（missing required property）。
                            val argIssues = validateToolCallArguments(
                                body.optJSONArray("tools"),
                                acc.toolCalls,
                            )
                            // 只对这一种情形重试：有协议痕迹、但一个调用都没解析出来
                            val needsRetry = shouldRetryMalformed(
                                argIssueCount = argIssues.size,
                                malformedCount = o.malformedProtocol.size,
                                syntaxIssueCount = o.syntaxIssues.size,
                                parseErrorCount = o.parseErrors,
                                hasToolCalls = acc.toolCalls.isNotEmpty(),
                                outcomeError = o.error,
                                accumError = acc.error,
                                started = started,
                            )
                            if (!needsRetry) break
                            // 走到这里 = 这一版回复被作废（下面的重试会用同一份输入重新生成）。
                            // 记下来：作废的尝试可能已经在上游落了条目（Responses 的
                            // function_call / reasoning / message 都按 id 逐条引用），
                            // 而它的 tool 消息永远不会出现 —— 留着就是一条悬空引用。
                            discardedAttemptOutcome = o
                            // 失败指纹：把「为什么失败」压成一个可比较的串。
                            // 与上一轮完全相同 = 模型没有改变写法，重试注定复现。
                            val failureSignature = listOf(
                                o.malformedProtocol.joinToString("|"),
                                o.parseErrorDetails.joinToString("|"),
                                o.syntaxIssues.joinToString("|"),
                                argIssues.joinToString("|"),
                            ).joinToString("#")
                            if (failureSignature == prevFailureSignature && attempt > 0) {
                                LogStore.w(
                                    TAG,
                                    "工具调用连续两轮以同样的方式失败，停止重试（再试只会复现同样的输出）：" +
                                        o.parseErrorDetails.firstOrNull()?.take(200),
                                )
                                break
                            }
                            prevFailureSignature = failureSignature
                            // 两轮之间必须留间隔。旧实现是零间隔连发（实测 0.2s），
                            // 上游按「消息发送过于频繁」直接掐断 —— 重试反而把这条路堵死。
                            // 线性递增、上限 2s：既有退避作用，又不至于把 280s 的预算睡光。
                            Thread.sleep(minOf(2_000L, 400L * attempt))
                            // 已向客户端发过帧的情形已由 shouldRetryMalformed 排除。
                            lastMalformed = o.malformedProtocol
                            lastParseDetails = o.parseErrorDetails
                            lastSyntaxIssues = o.syntaxIssues
                            lastArgIssues = argIssues
                            attempt++
                            // 作废这一版回复占用的 tool_call_id（见 idsFromDiscardedAttempts 的注释）：
                            // 它们从没发给客户端，不该让重试出来的调用被迫改名。
                            //
                            // **只摘本版新增的**（与 attempt 开始前的快照求差集）：历史 id 客户端
                            // 已经收下了，摘掉反而会让下一轮的 tool 消息对不上调用。
                            val idsFromThisAttempt = usedToolCallIds - idsBeforeAttempt
                            idsFromDiscardedAttempts.addAll(idsFromThisAttempt)
                            usedToolCallIds.removeAll(idsFromThisAttempt)
                            idsBeforeAttempt = usedToolCallIds.toSet()
                            // 重置累积状态，准备下一轮
                            acc.reset()
                            envelopeProbe.reset()
                            toolTagProbe.reset()
                            windowBuf.setLength(0)
                            roleSent = false
                            sentContentLen = 0
                            sentThinkingLen = 0
                            // 新一轮重新进入「未判定」状态：继续压住帧，直到解出调用或到 Done。
                            // 若不复位，上一轮已解除的 hold 会让本轮的残文直接漏给客户端，
                            // 重试就失去意义（SSE 无法回退）。
                            holdFrames = true
                            LogStore.w(
                                TAG,
                                "模型工具调用格式不合法，第 " + attempt + " 次重试" +
                                    "（片段：" + lastMalformed.joinToString("；") + "）",
                            )
                        }
                        // 一轮都没成功（全被作废）：把**最后一版被作废的回复**交回去。
                        //
                        // 交空白 Outcome 等于假装「上游什么都没落」，可实际上那几版回复
                        // 都到了上游、条目都落了库，而它们的工具结果永远不会回来 ——
                        // 下一轮按 id 引用它们，上游就回「No tool output found」（现场日志）。
                        // 带上它，调用方才能把这些孤儿 id 登记下来统一过滤。
                        lastOutcome ?: discardedAttemptOutcome ?: CompatChatRunner.Outcome(
                            anchorMessageId = null,
                            usage = null,
                            error = null,
                            parseErrors = 0,
                        )
                    }
                }
            } ?: return fail(
                429,
                "本机 /v1 并发已满（上限 ${CompatConcurrency.MAX_CONCURRENT} 路），请稍后重试",
                "rate_limit_error",
            )
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // 超时必须走错误路径。旧实现丢弃了 latch.await 的返回值：超时后用**部分累积**的
            // 内容拼出一个 finish_reason:"stop" 的"成功"响应 —— 客户端拿到腰斩的正文
            // 却完全无法察觉。宁可报 504 让客户端自己决定重试。
            return fail(504, "上游 ${UPSTREAM_TIMEOUT_SEC}s 内未返回（可能仍在生成，请重试或改用流式）", "server_error")
        }

        outcome.error?.let { err ->
            val m = err.message ?: err.javaClass.simpleName
            handleAuthExpired(m)
            return fail(500, m, "server_error")
        }
        // 上游把错误做成 MessageEvent.Error 时不抛异常，必须显式检查 ——
        // 否则会把上游报错静默转成"内容为空的成功响应"（P1-8）。
        acc.error?.let {
            handleAuthExpired(it)
            return fail(500, it, "server_error")
        }

        // 丢弃合成调用后如果**什么都没剩下**，不能给客户端一个空成功响应 ——
        // 那会让它以为模型无话可说，而真实原因是模型的行式工具调用写得不合规范。
        // 如实报错，并给出可行动的说明（模型下一轮会据此改正写法）。
        // ⚠️ 判据是「解析失败 **且没有可用的工具调用**」，**不看是否有正文**。
        // 旧写法加了 acc.content.isBlank()，于是"有正文 + 调用解析失败"时会静默丢弃 ——
        // 实测：模型一轮里同时写了 tool_call 与多余的 >>> 导致解析失败，客户端的正文有了，
        // 却**在等一个永远不会来的 tool_call**，无从察觉。这违反了「错误必须可读、不许静默失败」。
        // 有正文不代表调用意图消失：模型想调工具，我们送不到，就必须如实告知。
        // 工具调用被 id 门禁拒绝：同样不能静默 —— 模型想调、我们送不到，
        // 客户端会一直等一个永远不会来的 tool_call。与 parseErrors 同一条原则：
        // 只要「有调用意图但一个都没送到」，就必须让客户端看见原因。
        if (outcome.rejectedToolCalls.isNotEmpty() && acc.toolCalls.isEmpty()) {
            return fail(
                502,
                "模型发起的工具调用被网关拒绝（" + outcome.rejectedToolCalls.size + " 个）：" +
                    outcome.rejectedToolCalls.joinToString("；") +
                    " 请重试；若持续出现，请在该客户端关闭工具调用。",
                "server_error",
            )
        }

        // 协议痕迹但一个调用都没解析出来：模型写了工具调用、标签却写坏了
        // （少竖线、缺 parameter 名、缺 `<` 等），解析器完全没认出形状。
        // 必须如实报错：否则客户端只看到一段被剥离后的残文，以为模型无话可说。
        // 诊断：确认协议痕迹与解析结果的实际值。
        LogStore.i(
            TAG,
            "协议检查 malformed=" + outcome.malformedProtocol.size +
                " toolCalls=" + acc.toolCalls.size +
                " parseErrors=" + outcome.parseErrors +
                " contentLen=" + acc.content.length,
        )
        // parseError 优先于 malformed：`__parse_error__` 携带的是**确定的错因**
        // （如「第 3 行第 86 列：字符串里的双引号没有转义」），而 malformed 只是
        // 「正文里出现了 ｜｜ / DSML 字样」的启发式痕迹——模型写的 JSON 代码里
        // 完全可能自带这两个串，那不是 DSML 协议，也不说明格式写坏了。
        //
        // 真实现场：模型发了一段 JSON 调用，code 值里有未转义引号；正文中恰好也出现
        // ｜｜ 字样 → malformed 非空 → 抢先走下面这条 502，把解析器已经算好的
        // 精确错因（引号未转义）整条丢掉，客户端只看到「格式异常，请检查工具协议」。
        if (outcome.malformedProtocol.isNotEmpty() && acc.toolCalls.isEmpty() &&
            outcome.parseErrors <= 0
        ) {
            // 走到这里说明**已经重试过 3 次仍然失败**（或已向客户端发过帧、无法重试）。
            //
            // 文案必须面向**客户端**，不是模型：客户端只是调了个 OpenAI 兼容接口，
            // 它不懂 DSML 语法，也不该被要求去懂。模型侧的改正提示已在重试循环里给过。
            // 详情只进日志，便于排障。
            LogStore.w(
                TAG,
                "工具调用格式错误，重试后仍无法解析：" +
                    outcome.malformedProtocol.joinToString("；"),
            )
            return fail(
                502,
                "上游模型返回的工具调用格式异常，本轮无法完成。请重试；" +
                    "若持续出现，请检查该会话声明的工具协议是否与模型实际输出一致。",
                "server_error",
            )
        }

        if (outcome.parseErrors > 0 && acc.toolCalls.isEmpty()) {
            return fail(
                502,
                // 用**解析器给出的真实错因**，不要写死通用提示 —— 实测真因是「参数 'THREW' 重复出现」，
                // 而写死的「多行参数必须用 <<< >>> 定界块」会把客户端引向错误方向，白费一轮。
                "模型输出的工具调用无法解析（${outcome.parseErrors} 处）：" +
                    outcome.parseErrorDetails.joinToString("；") +
                    " 请按提示改写该调用后重试；若持续出现，请在该客户端关闭工具调用。",
                "server_error",
            )
        }

        LogStore.i(
            TAG,
            "完成 convKey=$convKey plan=${plan::class.simpleName} " +
                "用时=${System.currentTimeMillis() - startedAt}ms " +
                "锚点=${outcome.anchorMessageId ?: "-"} " +
                "tokens=${outcome.usage?.totalTokens ?: -1}"
        )

        // 最终要落盘的 outcome：把**被作废的尝试**（格式错误重试 / 瞬时失败重试）留在上游的
        // 条目 id 一并登记成孤儿，交给记录层统一过滤。
        //
        // 为什么必须有：重试意味着上一版回复已经发到上游、条目也已落库（Responses 侧的
        // function_call / reasoning / message item 都按 id 逐条引用），而它的工具结果永远不会
        // 回来。下一轮若仍按 id 引用它，上游直接拒：
        //   `No tool output found for tool call call_xxx`（现场日志）。
        // 客户端从没见过这些 id，丢掉毫无副作用。
        var effectiveOutcome: CompatChatRunner.Outcome = outcome
        discardedAttemptOutcome?.let { d ->
            effectiveOutcome = effectiveOutcome
                .withDiscardedUpstreamItems(d.discardedUpstreamItems + d.toolCallIds)
        }

        // 绑定到 App 会话时把新锚点写回该会话：否则 App 里再聊这个会话会用旧锚点
        // 另开一条分支，两条链就分叉了（表现为"同一会话里历史接不上"）。
        //
        // 辅助请求必须排除：它跑在自己的上游会话里，那条 anchor 属于**别的**消息树。
        // 写回主会话会让 App 下一次发消息接到一条根本不存在于主树的父节点上 ——
        // 比「不写」更糟：不写只是退化成重发，写错是整条链断掉。
        if (boundSessionId != null && !isAuxiliaryRequest && outcome.anchorMessageId != null) {
            runCatching {
                LocalStore.saveSessionCurrentId(
                    context,
                    LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE),
                    boundSessionId,
                    outcome.anchorMessageId,
                )
            }.onFailure { LogStore.w(TAG, "回写会话锚点失败 sid=$boundSessionId: ${it.message}") }
        }

        // ── 记录推进：把本轮结果写回外部上下文库 ──
        // 失败不致命（下次会退化为打包重放），但必须留痕 —— 否则表现为"偶尔变慢变差"。
        // 绑定模式：把注入台账与锚点落盘（否则下轮无法判断"要不要再注入"）
        if (boundState != null && !isAuxiliaryRequest) {
            runCatching {
                val base = (boundLedger ?: newConversationRecord(convKey, "ext-$convKey", backend.name, now))
                    .copy(bound = true)
                // 记下服务端消息 id —— 分叉时 edit_message 要按「被编辑的那条**用户**消息」
                // 定位，缺了它就只能退化为重发全量。
                // 优先用服务端下发的**真实** user 消息 id（SSE 的 request_message_id）。
                //
                // 此前用「user = assistant − 1」推算。它在连续轮次里成立（实测 user3/assistant4、
                // user5/assistant6），但**分叉之后 id 会跳号**（台账实测 …18 → 21/22、25/26），
                // 推算出来的 id 会指向**另一条消息** —— 而分叉定位（edit_message 锚点）用的
                // 正是它，指错就等于在错误的位置建分支。两个 id 服务端本来就都发下来了。
                // 拿不到时才退回推算；非数字（本地合成 id）仍留空，不猜。
                val assistantId = outcome.anchorMessageId
                val userId = outcome.userMessageId
                    ?: assistantId?.toLongOrNull()?.minus(1)?.toString()
                // 被作废的尝试（格式错误重试 / 瞬时失败重试）留在上游的条目 —— 包括
                // reasoning / message 这类**正文里看不见**的 item —— 一律登记成本轮的
                // 丢弃产物。不登记 = 下一轮 backfill 时按 id 引用一个客户端从没见过的
                // 条目，上游直接拒：`No tool output found for tool call call_xxx`（现场日志）。
                //
                // 注意：这里**不摘** usedToolCallIds（那是重试当场就做掉的事），只在最终
                // 要落盘的那一份 outcome 上合并 —— 重试成功时 o 是最后一版，不会重复登记。
                // 记**剥过协议串**的正文，而不是 acc.content 原文。
                //
                // 台账是用来和「客户端下一轮回传的 assistant 消息」比对的，
                // 而客户端拿到的是网关剥过协议串的版本（见上方 msg.put("content", cleanText)）。
                // 记原文 = 拿 A 去比 B，前缀比对必然失配 —— 每轮判 Fork。
                // 工具调用轮的正文在响应里本就是 null，这里同样记空串，保持两边一致。
                val assistantText = if (acc.toolCalls.isNotEmpty()) "" else stripToolProtocol(acc.content.toString())
                val assistantTurn = turnRecordOf("assistant", assistantText, serverId = assistantId)
                val packed = ledgerPackedThrough
                val advanced = if (!ledgerCanAdvance) {
                    // 不能推进 ⇒ **重定基线**，不是冻结。
                    //
                    // 旧行为是原样保留既有 turns / packedThrough。真机实测的后果是**永久 Fork**：
                    // 表一旦与客户端错位，canAdvanceTable 就恒为 false，表永远停在旧长度
                    // （实测连续四轮 turns=27 纹丝不动、每轮都「在第 3 条不一致」），
                    // 而 Fork 又让下一轮继续不推进 —— 再也回不到对齐状态。
                    //
                    // 本轮已经把客户端**全量转录**发上去了（服务端叙事已跟上），所以本地表也
                    // 跟着重定：packedThrough 推到客户端当前消息数，turns 从本轮助手重新开始。
                    // 这样即使下一轮还对不上，也只是**再重定一次**，不会卡死。
                    base.afterPacked(
                        clientTurns = clientTurns,
                        assistantTurn = assistantTurn,
                        serverSessionId = serverSid,
                        anchorMessageId = effectiveOutcome.anchorMessageId,
                        discardedUpstreamItems = effectiveOutcome.discardedUpstreamItems,
                        now = now,
                    )
                } else if (packed != null) {
                    base.afterPacked(
                        clientTurns = clientTurns,
                        assistantTurn = assistantTurn,
                        serverSessionId = serverSid,
                        anchorMessageId = outcome.anchorMessageId,
                        discardedUpstreamItems = effectiveOutcome.discardedUpstreamItems,
                        now = now,
                    )
                } else {
                    // 轮次表必须**逐条镜像客户端的消息序列**。
                    //
                    // 比对是逐位置的：turns[i] ↔ client[packedThrough + i]，而 client 是客户端
                    // messages 的**全表**（含 system）。所以表里少一条、多一条，后面**全部**错位。
                    // 真机实测：工具循环轮里客户端新增的是 [assistant(tool_calls), tool, tool]，
                    // 旧实现却只记 (lastUserText, 本轮助手)—— 于是同一条 user 连记 7 次、
                    // tool 条目一条不记，下一轮前缀比对直接落在 Fork(packedThrough)（连比较循环
                    // 都没进），表现为「每轮 Fork → edit_message 重建分支 → 表不推进 → 再 Fork」，
                    // prompt 6788→7254→9085 逐轮膨胀。
                    //
                    // 改法：把客户端**本轮新增的那些消息原样记录**（连同 tool），再接上本轮助手。
                    // coveredNow = 已被表覆盖到的客户端消息数。
                    val coveredNow = base.packedThrough + base.turns.size
                    val appended = messages.drop(coveredNow)
                        .map { turnRecordOf(it.role, it.content.orEmpty()) }
                    base.copy(
                        turns = base.turns + appended + assistantTurn,
                        serverSessionId = serverSid ?: base.serverSessionId,
                        anchorMessageId = outcome.anchorMessageId,
                        discardedUpstreamItems = base
                            .withDiscardedUpstreamItems(effectiveOutcome.discardedUpstreamItems)
                            .discardedUpstreamItems,
                        lastUsedAt = now,
                    )
                }
                // 乐观并发：闸门（CompatConcurrency）只护住了**上游调用**这一段，
                // load → 计划 → save 都在闸门外。并发流（主对话 / 标题生成 / 子代理 fork）
                // 会基于同一份旧记录各自计算，后写覆盖先写（日志实证）。
                // 这里在落盘前复核：若记录已被别的请求改写，则**本轮跳过落盘**，不覆盖。
                val current = store.load(convKey)
                if (boundLedger != null && current != null &&
                    current.lastUsedAt != boundLedger.lastUsedAt
                ) {
                    LogStore.w(TAG, "记录已被其他请求更新，本轮跳过落盘以免覆盖（并发流）")
                } else {
                    store.save(
                        advanced.copy(
                            systemFp = ledgerSysFp ?: advanced.systemFp,
                            toolsFp = ledgerToolsFp ?: advanced.toolsFp,
                            // 已用 tool_call_id 也要落盘：否则重启后同一会话会重新发 call_1
                            // （封顶见 MAX_USED_TOOL_CALL_IDS：只保最近一批，见 withUsedToolCallIds）
                            usedToolCallIds = usedToolCallIdsForStorage(usedToolCallIds),
                            discardedUpstreamItems = effectiveOutcome.discardedUpstreamItems,
                        )
                    )
                }
            }.onFailure { LogStore.w(TAG, "注入台账落盘失败: ${it.message}") }
        }

        // ── 辅助请求自己的记录（auxKey）──
        // 标题问答**必须**留痕：它已经发到上游、回复也拿到了，不记就等于「凭空丢了」。
        // 但它绝不能写进主对话那一份（会把主链覆盖成 2 条），所以单独一个 key。
        // 主链的前缀比对只读 convKey，永远看不到这份记录，Fork 误判随之消失。
        if (plan !is CompatPlan.FullMessages && isAuxiliaryRequest) {
            runCatching {
                val base = store.load(gateKey)
                    ?: newConversationRecord(gateKey, "ext-$gateKey", backend.name, now)
                val assistantTurn = turnRecordOf(
                    "assistant",
                    if (acc.toolCalls.isNotEmpty()) "" else stripToolProtocol(acc.content.toString()),
                )
                // 辅助请求恒为一问一答：把这一轮的 user + assistant 追加进它自己的表。
                // 起点取「已覆盖到哪」——辅助链不会有工具循环，逐条追加即可对齐。
                val coveredNow = base.packedThrough + base.turns.size
                val appended = messages.drop(coveredNow)
                    .map { turnRecordOf(it.role, it.content.orEmpty()) }
                store.save(
                    base.copy(
                        turns = base.turns + appended + assistantTurn,
                        serverSessionId = serverSid ?: base.serverSessionId,
                        anchorMessageId = outcome.anchorMessageId,
                        // 辅助链自己也可能重试作废（标题问答同样走 runWithRepair）：
                        // 孤儿条目一样要登记，否则它自己的下一问就会引用不存在的 id。
                        discardedUpstreamItems = base
                            .withDiscardedUpstreamItems(effectiveOutcome.discardedUpstreamItems)
                            .discardedUpstreamItems,
                        lastUsedAt = now,
                    ),
                )
            }.onFailure { LogStore.w(TAG, "辅助请求记录落盘失败（不影响主链）: ${it.message}") }
        }

        // 辅助请求不写主记录：它的 2 条消息会把主对话的记录覆盖掉（真实现场）。
        if (plan !is CompatPlan.FullMessages && boundState == null && !isAuxiliaryRequest) {
            runCatching {
                val base = found ?: newConversationRecord(convKey, "ext-$convKey", backend.name, now)
                // 与绑定分支同口径：记剥过协议串的正文，工具轮记空串。
                // 台账要和「客户端下一轮回传的 assistant 消息」比对，
                // 而客户端拿到的是剥过协议的版本 —— 记原文必然失配。
                val assistantTurn = turnRecordOf(
                    "assistant",
                    if (acc.toolCalls.isNotEmpty()) "" else stripToolProtocol(acc.content.toString()),
                )
                val next = when (plan) {
                    is CompatPlan.Incremental -> base.afterIncremental(
                        // 记录客户端**本轮新增的全部消息**（工具调用轮是 assistant+tool，
                        // 普通轮是一条 user）。写死「user+assistant」会在工具轮错位。
                        //
                        // 起点用**本轮的匹配位置**（plan.newUserIndex），不用 coveredMessages。
                        // 两者本该相等，但 coveredMessages = packedThrough + turns.size 是
                        // 一个派生量：只要历史上有过一次越界记录，它就会比客户端还长，
                        // 于是 drop() 得到空列表 —— 记录从此不再增长，而客户端一直在长，
                        // 下一轮比对必然错位、永远判 Fork（真实现场：turns=195 而客户端 196 条）。
                        // plan.newUserIndex 是**这一轮实际比对命中的位置**，天然不会越界。
                        newClientTurns = clientTurns.drop(
                            plan.newUserIndex.coerceIn(0, clientTurns.size),
                        ),
                        assistantTurn = assistantTurn,
                        serverSessionId = serverSid,
                        anchorMessageId = effectiveOutcome.anchorMessageId,
                        now = now,
                        // 作废尝试的孤儿 id 跟着本轮记录一起落盘
                        discardedUpstreamItems = effectiveOutcome.discardedUpstreamItems,
                    )
                    // 情形 B：重发即重新生成 —— 覆盖上一条 assistant，而不是再追加一轮
                    is CompatPlan.Regenerate -> base.copy(
                        turns = base.turns.dropLast(1) + assistantTurn,
                        serverSessionId = serverSid ?: base.serverSessionId,
                        anchorMessageId = outcome.anchorMessageId,
                        lastUsedAt = now,
                    ).withDiscardedUpstreamItems(effectiveOutcome.discardedUpstreamItems)
                    // 情形 C 最优路径：分叉点原位建兄弟分支。
                    // 截断到分叉点，再接上"被编辑的新提问 + 新回复"。
                    is CompatPlan.EditBranch -> base.afterFork(
                        forkClientIndex = plan.forkClientIndex,
                        userTurn = turnRecordOf("user", plan.userText),
                        assistantTurn = assistantTurn,
                        serverSessionId = serverSid,
                        anchorMessageId = outcome.anchorMessageId,
                        now = now,
                    ).withDiscardedUpstreamItems(effectiveOutcome.discardedUpstreamItems)
                    is CompatPlan.PackedReplay -> base.afterPacked(
                        // 传客户端**全部**归一化消息：打包后 turns 要重建为全量，
                        // 下一轮才能从第 0 条开始逐条比对命中（见 afterPacked 的注释）
                        clientTurns = clientTurns,
                        assistantTurn = assistantTurn,
                        serverSessionId = serverSid,
                        anchorMessageId = outcome.anchorMessageId,
                        discardedUpstreamItems = effectiveOutcome.discardedUpstreamItems,
                        now = now,
                    )
                    is CompatPlan.FullMessages -> base
                }
                // 已用 tool_call_id 合并进记录（跨轮唯一，重启后仍生效）
                store.save(
                    next.copy(
                        usedToolCallIds = usedToolCallIdsForStorage(usedToolCallIds),
                        // 作废尝试留下的上游条目：无论走哪条重建路径，都要登记到**最终**记录上
                        // （afterIncremental / afterPacked 里已按本轮传入的合并过，这里兜住
                        // Regenerate / EditBranch / FullMessages 这些不接收该参数的路径）。
                        discardedUpstreamItems = next
                            .withDiscardedUpstreamItems(effectiveOutcome.discardedUpstreamItems)
                            .discardedUpstreamItems,
                    )
                )
            }.onFailure {
                LogStore.w(TAG, "外部对话记录落盘失败（下次将退化为打包重放）: ${it.message}")
            }
        }

        return if (stream) {
            // 结束帧必须**无条件**发得出去。
            //
            // send() 有个 hold 闸门（格式判定通过前一帧都不出）。正常路径在 Done / 收到
            // 工具调用时就放行了，但只要有任何一条路径把 hold 留在了 true（上游在 Done
            // 之前断流、只回了思考、解析走的是某个没放行的分支…），finish 帧和 [DONE]
            // 就会被静默吞掉 —— 客户端拿到一条**没有 finish_reason** 的流，
            // 报「Stream ended without finish_reason」，而服务端日志一切正常。
            // 这里在收尾前强制放行：宁可发一个 finish_reason，也不要发半条流。
            holdFrames = false
            if (!acc.done) {
                // 上游没发 Done 就断了：内容可能是腰斩的。至少要能在日志里看出来，
                // 否则只能从客户端那句语焉不详的报错去反推。
                LogStore.w(
                    TAG,
                    "上游流在 Done 之前结束（内容可能被截断）：content=" + acc.content.length +
                        " toolCalls=" + acc.toolCalls.size + " truncated=" + acc.truncated,
                )
            }
            val finish = when {
                acc.toolCalls.isNotEmpty() -> "tool_calls"
                acc.truncated -> "length"
                else -> "stop"
            }
            send(finishFrame(id, created, model, finish))
            // usage chunk：OpenAI 只在客户端显式要求时下发
            // （stream_options.include_usage=true），这里对齐该约定。
            val includeUsage = runCatching {
                body.optJSONObject("stream_options")?.optBoolean("include_usage", false) == true
            }.getOrDefault(false)
            if (includeUsage) {
                outcome.usage?.let { send(usageFrame(id, created, model, it)) }
            }
            send(DONE_FRAME)
            CompatResult.Ok("")
        } else {
            CompatResult.Ok(buildCompletion(id, created, model, acc, outcome.usage))
        }
    }

    /**
     * 读取某个 App 会话的「服务端会话 id + 续聊锚点」。
     *
     * 绑定到设置页选定的会话时用它播种外部对话记录 —— 这样 /v1 是**接着那个会话**聊，
     * 而不是给它另开一条平行的服务端会话（后者会在会话列表里冒出一个新会话）。
     *
     * 服务端会话取不到时回落到本地 sid 本身：DeepSeek 的会话 id 就是建会话时服务端给的，
     * 未轮转过就没有 rotation 文件。
     */
    private fun readBoundSessionState(context: Context, sid: String): Pair<String?, String?> {
        val tag = LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE)
        val rotation = runCatching { LocalStore.loadSessionRotation(context, tag, sid) }.getOrNull()
        // 锚点必须**按 sid 直接读 per-session 文件**，不能绕道 loadSessions：
        // 后者只遍历 ds_sessions.json 里存在的会话，而 /v1 的绑定会话可能是
        // 外部请求指定的服务端 UUID —— 它不在 App 会话列表里，
        // 按列表查恒为 null，于是 parent_message_id 每轮都是 null、
        // 服务端每轮开新分支（表现为消息 id 不延续、历史接不上）。
        val anchor = runCatching { LocalStore.loadSessionCurrentId(context, tag, sid) }.getOrNull()
        val server = rotation?.serverSessionId?.takeIf { it.isNotBlank() } ?: sid
        return server to anchor?.takeIf { it.isNotBlank() }
    }

    /**
     * 把外部声明的 tools 渲染成**文本工具声明**。
     *
     * 直接序列化客户端给的原样 JSON Schema，**不做 ParamSpec 往返** ——
     * 那是有损的（丢 format / oneOf / $ref / 数组完整 items），
     * 而这里根本不需要理解 schema，只要如实转达。
     *
     * 调用格式用 **JSON** 而不是 App 内部的正文协议：/v1 是 OpenAI 兼容网关，
     * 客户端用 JSON Schema 声明工具、期待拿回 JSON 结构的 tool_calls。
     * 若在这里教模型写旧行式（tool_call: + key <<< >>>），两套语义就打架：
     * 实测模型会写出单行 `code: ...`，而旧行式要求定界块 → 解析失败 → 502。
     * 教 JSON 则与客户端的声明形态一致，由 parseToolCallJsonProtocol 直接命中。
     */
    private fun renderToolsDeclaration(tools: JSONArray): String = buildString {
        append("[工具清单]\n")
        append("你可以调用下列工具。\n\n")
        append(tools.toString(2))
        // 刻意**不教调用格式**：网关侧四套协议（DSML / XML / 中文四行 / JSON）全认，
        // 模型按自己最自然的方式输出即可，由 parseToolCallFromText 统一识别。
        // 此前在这里教 JSON 形状，模型于是只会写 JSON——而客户端拿到的调用格式
        // 应当由客户端自己的 system prompt 决定，网关不该替它做主。
    }

    /**
     * 提取**最后一条 user 消息**里的图片部分。
     *
     * 返回 [ImagePart]，每项含 url（data URL 或 http(s)）；空列表表示没有图片。
     * 历史消息里的图片不在这里处理 —— 它们已在上游消息树中，重传既浪费又可能重复计费。
     */
    /**
     * 分叉时本轮从客户端第几条开始发。
     *
     * [forkAt] 是「前 N 条一致」的 N，索引 N 本身已经是那条对不上的消息 ——
     * 但它常常是客户端追加的**纯元信息**（时间戳 / 时区 / system-reminder），
     * 从它开始发，用户真正说的话就被跳过了。
     *
     * 所以从 forkAt 往前找最近的一条**有实质内容的 user**，从它开始；
     * 找不到就退回 forkAt。往前找是安全的：那几条本来就是「客户端有、上游没有」，
     * 一起补发只会更完整，不会重复。
     */
    private fun forkStartIndex(messages: List<ChatMessage>, forkAt: Int): Int {
        val from = forkAt.coerceIn(0, messages.size)
        // 先试分叉点本身，再往前退。
        for (i in from downTo 0) {
            val m = messages.getOrNull(i) ?: continue
            if (m.role == "user" && !isMetaOnlyUserMessage(m.content)) {
                LogStore.i(TAG, "分叉起点 forkAt=" + from + " 回退到 " + i + "（" + m.content.orEmpty().take(20) + "）")
                return i
            }
        }
        LogStore.w(TAG, "分叉起点 forkAt=" + from + " 之前没有实质 user，原样使用")
        return from
    }

    private fun extractLastUserImages(arr: JSONArray): List<ImagePart> {
        val out = mutableListOf<ImagePart>()
        // 找最后一条**带图片**的 role=user 消息，而不是最后一条 user。
        //
        // 真实现场（15:48）：客户端把图片和正文放在一条 user 里，紧接着又追加了一条
        // 只含时间戳的 user（"Time sampled while preparing turn 45…"）。
        // 旧实现取「最后一条 user」→ 拿到的是时间戳那条 → content 不是数组 → 直接 return 空。
        // 结果：图片既没被上传，也没进任何文本，模型完全不知道用户发了图；
        // 而正文里的 base64 又被 extractContent 丢掉，整条消息等于消失。
        var lastUser: JSONObject? = null
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            val c = m.opt("content")
            if (c is JSONArray) lastUser = m
        }
        val content = lastUser?.opt("content") as? JSONArray ?: return out
        for (j in 0 until content.length()) {
            val part = content.optJSONObject(j) ?: continue
            when (part.optString("type")) {
                "image_url" -> {
                    val u = part.opt("image_url")
                    // 无主语的 when：`part.opt` 是 Any?，用带主语的 when 会一直报「不穷尽」。
                    val url: String = when {
                        u is JSONObject -> u.optString("url")
                        u is String -> u
                        else -> ""
                    }
                    if (url.isNotBlank()) out.add(ImagePart(url))
                }
                "image", "input_image" -> {
                    // 少数客户端把 base64 直接放在 data 字段
                    val b64 = part.optString("data")
                    if (b64.isNotBlank()) out.add(ImagePart("data:image/png;base64," + b64))
                }
            }
        }
        return out
    }

    /**
     * 把图片部分上传到 DeepSeek，返回 fileId 列表（供 completion 的 ref_file_ids）。
     *
     * 支持两种来源：data URL（base64 内联）与 http(s) 远程地址。
     * 流程与 read_image 一致：落临时文件 → uploadImage（含 PoW）→ waitForFileReady。
     */
    private suspend fun uploadImages(
        context: android.content.Context,
        auth: AuthPrefs,
        parts: List<ImagePart>,
    ): List<String> {
        if (parts.isEmpty()) return emptyList()
        val token = auth.getToken()
        if (token.isNullOrBlank()) throw IllegalStateException("上传图片需要先登录 DeepSeek")
        val ids = mutableListOf<String>()
        for ((idx, part) in parts.withIndex()) {
            val tmp = java.io.File(context.cacheDir, "gw_img_" + System.currentTimeMillis() + "_" + idx + ".png")
            try {
                writeImagePart(part.url, tmp)
                val fileId = DeepSeekApi.uploadImage(token, tmp)
                DeepSeekApi.waitForFileReady(token, fileId)
                ids.add(fileId)
                LogStore.i(TAG, "图片已上传: " + fileId + " (" + tmp.length() + " bytes)")
            } finally {
                runCatching { tmp.delete() }
            }
        }
        return ids
    }

    /** 把 data URL 或 http(s) 地址写成临时图片文件。 */
    private fun writeImagePart(url: String, dest: java.io.File) {
        if (url.startsWith("data:")) {
            // data:image/png;base64,xxxx
            val comma = url.indexOf(',')
            if (comma < 0) throw IllegalArgumentException("图片 data URL 缺少逗号分隔的载荷")
            val meta = url.substring(0, comma)
            if (!meta.contains("base64")) {
                throw IllegalArgumentException("只支持 base64 编码的 data URL")
            }
            val bytes = android.util.Base64.decode(url.substring(comma + 1), android.util.Base64.DEFAULT)
            dest.writeBytes(bytes)
        } else if (url.startsWith("http://") || url.startsWith("https://")) {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 15_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("下载图片失败: HTTP " + conn.responseCode)
                }
                conn.inputStream.use { input -> dest.outputStream().use { out -> input.copyTo(out) } }
            } finally {
                runCatching { conn.disconnect() }
            }
        } else {
            throw IllegalArgumentException("不支持的图片地址: " + url.take(40))
        }
    }

    /** 图片部分：url 可能是 data URL（base64 内联）或 http(s) 远程地址。 */
    private data class ImagePart(val url: String)


    /** content 数组里是否含图片部分（多模态）。用于显式拒绝，而不是静默丢弃。 */
    private fun containsImagePart(arr: JSONArray): Boolean {
        for (i in 0 until arr.length()) {
            val content = arr.optJSONObject(i)?.opt("content") as? JSONArray ?: continue
            for (j in 0 until content.length()) {
                when (content.optJSONObject(j)?.optString("type", "")) {
                    "image_url", "image", "input_image" -> return true
                }
            }
        }
        return false
    }

    /** 解析 OpenAI messages 数组 → 内部 ChatMessage 列表。 */
    private fun parseMessages(arr: JSONArray): List<ChatMessage> {
        val out = ArrayList<ChatMessage>(arr.length())
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val role = m.optString("role", "user")
            val content = extractContent(m)
            val toolCalls = m.optJSONArray("tool_calls")?.let { tc ->
                (0 until tc.length()).mapNotNull { j ->
                    val t = tc.optJSONObject(j) ?: return@mapNotNull null
                    val fn = t.optJSONObject("function") ?: return@mapNotNull null
                    ToolCall(
                        id = t.optString("id", "call_$j"),
                        type = t.optString("type", "function"),
                        function = ToolCallFunction(
                            name = fn.optString("name", ""),
                            arguments = fn.optString("arguments", "{}")
                        )
                    )
                }
            }
            out.add(
                ChatMessage(
                    role = role,
                    content = content,
                    toolCalls = toolCalls?.takeIf { it.isNotEmpty() },
                    toolCallId = m.optString("tool_call_id").takeIf { it.isNotBlank() },
                    name = m.optString("name").takeIf { it.isNotBlank() },
                )
            )
        }
        return out
    }

    /** 提取 content：字符串直接取；数组（多模态）取 text 部分拼接。 */
    private fun extractContent(m: JSONObject): String? {
        if (m.isNull("content")) return null
        val c = m.opt("content")
        return when (c) {
            is String -> c
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until c.length()) {
                    val part = c.optJSONObject(i) ?: continue
                    val t = part.optString("type", "")
                    if (t == "text") sb.append(part.optString("text", ""))
                }
                val text = sb.toString()
                // 多模态消息里的图片在这里是**看不见**的：base64 不能当正文发给上游
                // （几十万字符，既撑爆上下文又毫无意义）。
                // 但也不能静默丢 —— 正文为空时留一个占位，让模型知道「这儿原来有张图」，
                // 真实的图片内容由 ref_file_ids 通道送达（见 uploadImages）。
                // 真实现场：客户端把图片+文字放在一条 user 里，后面又跟一条时间戳 user，
                // 图片没被提取、正文被掏空，整条消息对模型等于不存在。
                if (text.isBlank() && c.length() > 0) {
                    val hasImage = (0 until c.length()).any { k ->
                        when (c.optJSONObject(k)?.optString("type", "")) {
                            "image_url", "image", "input_image" -> true
                            else -> false
                        }
                    }
                    if (hasImage) "[图片]" else text
                } else {
                    text
                }
            }
            null -> null
            else -> c.toString()
        }
    }

    private fun buildCompletion(
        id: String,
        created: Long,
        model: String,
        acc: AssistantAccum,
        usage: MessageEvent.Usage? = null,
    ): String {
        val msg = JSONObject().put("role", "assistant")
        // 正文剥离工具调用协议串：网关对外是 OpenAI 兼容接口，正文里不该混协议。
        // 历史记录（assistantTurn）保留原文 —— 那是客户端回传的对照依据，剥了会导致前缀比对失配。
        // 工具调用轮：正文整段丢弃（与流式路径同一裁决）。
        // 调用已由 tool_calls 字段表达，正文只是解释且常夹带半截协议串；
        // OpenAI 语义下 tool_calls 轮的 content 本就允许为 null。
        val cleanText = if (acc.toolCalls.isNotEmpty()) "" else stripToolProtocol(acc.content.toString())
        msg.put("content", if (cleanText.isEmpty()) JSONObject.NULL else cleanText)
        if (acc.reasoning.isNotEmpty()) msg.put("reasoning_content", acc.reasoning.toString())
        if (acc.toolCalls.isNotEmpty()) {
            val tc = JSONArray()
            acc.toolCalls.forEachIndexed { i, t ->
                tc.put(
                    JSONObject()
                        .put("id", t.first)
                        .put("type", "function")
                        .put("index", i)
                        .put("function", JSONObject().put("name", t.second).put("arguments", t.third))
                )
            }
            msg.put("tool_calls", tc)
        }
        val finish = if (acc.toolCalls.isNotEmpty()) "tool_calls" else if (acc.truncated) "length" else "stop"
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(
                JSONObject()
                    .put("index", 0)
                    .put("message", msg)
                    .put("finish_reason", finish)
            ))
        usage?.let {
            obj.put("usage", usageJson(it))
            // DeepSeek 逆向只回传 total，拆分是本地推算 —— 用非标准顶层字段如实标注，
            // 免得客户端把估算当 provider 真实值。
            if (it.providerUsageOnly) obj.put("x_usage_split_estimated", true)
        }
        return obj.toString()
    }

    /** MessageEvent.Usage → OpenAI 的 usage 对象。 */
    private fun usageJson(u: MessageEvent.Usage): JSONObject = JSONObject()
        .put("prompt_tokens", u.promptTokens)
        .put("completion_tokens", u.completionTokens)
        .put("total_tokens", u.totalTokens)
        .apply {
            if (u.reasoningTokens >= 0) {
                put(
                    "completion_tokens_details",
                    JSONObject().put("reasoning_tokens", u.reasoningTokens)
                )
            }
            if (u.cacheReadTokens >= 0) {
                put(
                    "prompt_tokens_details",
                    JSONObject().put("cached_tokens", u.cacheReadTokens)
                )
            }
            // 注：「拆分为估算值」的标记**放在 usage 之外**（见 buildCompletion / usageFrame 的
            // x_usage_split_estimated 顶层字段）。塞进 usage 里会让它看起来是 OpenAI usage 的一部分。
        }

    /**
     * 流式的 usage 帧。
     *
     * 对齐 OpenAI：`choices` 为空数组，usage 挂在顶层，
     * 且只在客户端传了 `stream_options.include_usage=true` 时下发。
     */
    private fun usageFrame(id: String, created: Long, model: String, u: MessageEvent.Usage): String {
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray())
            .put("usage", usageJson(u))
        if (u.providerUsageOnly) obj.put("x_usage_split_estimated", true)
        return "data: $obj\n\n"
    }

    private fun chunkFrame(
        id: String, created: Long, model: String,
        role: String?, content: String? = null, reasoning: String? = null,
    ): String {
        val delta = JSONObject()
        role?.let { delta.put("role", it) }
        content?.let { delta.put("content", it) }
        reasoning?.let { delta.put("reasoning_content", it) }
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)
            ))
        return "data: $obj\n\n"
    }

    private fun toolCallFrame(
        id: String, created: Long, model: String,
        index: Int, callId: String, name: String, args: String,
    ): String {
        val delta = JSONObject().put("tool_calls", JSONArray().put(
            JSONObject()
                .put("index", index)
                .put("id", callId)
                .put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", args))
        ))
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)
            ))
        return "data: $obj\n\n"
    }

    private fun finishFrame(id: String, created: Long, model: String, finish: String): String {
        val obj = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0).put("delta", JSONObject()).put("finish_reason", finish)
            ))
        return "data: $obj\n\n"
    }

    private fun errorFrame(msg: String): String {
        val obj = JSONObject().put("error", JSONObject().put("message", msg).put("type", "server_error"))
        return "data: $obj\n\n"
    }

    /** 非流式错误响应 JSON。 */
    private fun errorJson(code: Int, msg: String, type: String): String =
        JSONObject()
            .put("error", JSONObject()
                .put("message", msg)
                .put("type", type)
                .put("code", code)
            )
            .toString()

    /** 事件累积器：把流式增量拼成完整 assistant 消息。 */
/**
 * 流式「assistant 信封」探针。
 *
 * 模型有时按 OpenAI 响应格式回复：
 *   {"role":"assistant","content":"..."}
 * 这层壳不该出现在客户端正文里。非流式可在 Done 时整体解包，
 * 但流式已逐 token 发出，SSE 无法回退 —— 客户端会先看到半截壳。
 *
 * 做法：先缓冲，只要已收内容仍是 assistant 信封的前缀就继续攒；
 * 一旦确定不是信封，立即把缓冲整段放行，之后直通。
 */
/** 网关侧剥离：正文里的工具调用协议串（DSML / 简化标签 / 行式）一并清掉。 */
private fun stripToolProtocol(text: String): String {
    if (text.isEmpty()) return text
    var r = com.mcp.toolbox.stripXmlProtocolCalls(text)
    r = com.mcp.toolbox.stripSimpleTagToolCalls(r)
    r = com.mcp.toolbox.stripLineProtocolCalls(r)
    // 最后一道兜底：任何残留的 DSML 标签（含无标签名的 `</｜｜DSML｜｜>` 残片）
    // 一律清掉。上面三层剥离各有职责，但流式分片会产生各种写坏的形态；
    // 网关对外的正文不该出现任何协议痕迹，这里做一次兜底最稳妥。
    if (r.contains("DSML")) {
        r = Regex(
            """<?/?[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*(?:calls|invoke|parameter)?\\b[^>]*>?""",
            RegexOption.IGNORE_CASE,
        ).replace(r, "")
    }
    return r
}


/**
 * 工具调用标签段的流式探针：拦下 `<run_code>…</run_code>` 这类协议串，不让它进正文。
 *
 * 网关对外是 OpenAI 兼容接口，正文里不该混协议串。非流式可在 Done 时整体剥离，
 * 但流式已逐 token 发出、SSE 无法回退 —— 客户端会先看到 `<run_code>` 这串壳。
 * 所以必须在发出前按前缀判断：见到 `<` 就缓冲，到对应闭合标签再决定剥或放行。
 */
/**
 * 是否应当重试「格式错误」这一种失败。
 *
 * 抽成纯函数便于单测：这段判据的每一条都对应一个真实现场的坑。
 *
 * @param malformedCount 检出的协议痕迹条数（0 = 没有格式问题）
 * @param hasToolCalls 本轮是否解出了可用调用（有就不算「格式错误」）
 * @param outcomeError 运行器层面的错误
 * @param accumError 上游 MessageEvent.Error
 * @param started 是否已向客户端发过帧
 */
internal fun validateToolCallArguments(
    tools: JSONArray?,
    calls: List<Triple<String, String, String>>,
): List<String> {
    if (tools == null || tools.length() == 0 || calls.isEmpty()) return emptyList()

    // 工具名 -> 参数 schema（JSON Schema 子集）
    val schemas = HashMap<String, JsonObject>()
    for (i in 0 until tools.length()) {
        val fnObj = tools.optJSONObject(i)?.optJSONObject("function") ?: continue
        val name = fnObj.optString("name", "").trim()
        if (name.isEmpty()) continue
        val paramsJson = fnObj.optJSONObject("parameters")?.toString() ?: continue
        runCatching { Json.parseToJsonElement(paramsJson).jsonObject }
            .getOrNull()?.let { schemas[name] = it }
    }
    if (schemas.isEmpty()) return emptyList()

    val issues = mutableListOf<String>()
    for ((_, name, argsJson) in calls) {
        val schema = schemas[name] ?: continue
        // 先试原样，再试「修过的」：模型在 JSON 字符串值里写裸换行 / 制表符是最常见的
        // 一类坏参数（尤其 arguments 里塞代码、SQL、多行 prompt 时）。
        // 原样解析失败就把字符串字面量里的裸控制字符转义后重试 —— 这是**无损**的
        // （JSON 规范本来就不允许字面量里出现裸控制字符，转义是唯一正确表示），
        // 不能因此判成「无法校验」再触发一次整轮重试：重试烧的是用户额度，
        // 而模型的下一版大概率还是同样的写法（实测连续 4 次同样报错）。
        val value = runCatching { Json.parseToJsonElement(argsJson) }.getOrNull()
            ?: runCatching { Json.parseToJsonElement(escapeBareControlChars(argsJson)) }.getOrNull()
        if (value == null) {
            issues += name + "：arguments 不是合法 JSON，无法校验"
            continue
        }
        for (err in JsonSchemaSubset.validate(schema, value)) {
            issues += name + " " + err
        }
    }
    return issues
}
/**
 * 是不是**上游瞬时故障**（值得退避后重试，而不是回 5xx 让客户端自己扛）。
 *
 * 现场：格式重试两次之间只隔 0.2s，DeepSeek 回 `消息发送过于频繁，请稍后重试
 * (rate_limit_reached)`，网关把它当普通错误直接 500 —— 客户端只能 0.2s 后再打一次，
 * 于是稳定复现限流。限流是**可恢复**的，只要退避。
 *
 * 判据宁窄不宽：只认「明显是暂时性」的措辞，鉴权/参数错一律不重试（重试也不会好）。
 */
internal fun isTransientUpstreamError(msg: String?): Boolean {
    if (msg.isNullOrBlank()) return false
    val m = msg.lowercase()
    // 明确不该重试的：鉴权 / 配额耗尽 / 内容违规。
    if (m.contains("unauthorized") || m.contains("invalid api key") ||
        m.contains("forbidden") || m.contains("content_policy") ||
        m.contains("insufficient") || m.contains("余额")
    ) return false
    return m.contains("rate_limit") || m.contains("过于频繁") || m.contains("请求频繁") ||
        m.contains("too many requests") || m.contains("429") ||
        m.contains("timeout") || m.contains("timed out") || m.contains("超时") ||
        m.contains("connection reset") || m.contains("connection refused") ||
        m.contains("broken pipe") || m.contains("unexpected end of stream") ||
        m.contains("eof") || m.contains("502") || m.contains("503") ||
        m.contains("504") || m.contains("service unavailable") || m.contains("overloaded")
}

internal fun shouldRetryMalformed(
    /**
     * 实参与 tools schema 不符的条数（缺必填、类型错、多余键…）。
     *
     * 与 syntaxIssueCount 的区别：那是「标签写法不合法」，这是「标签写对了、
     * 但内容不满足契约」。两者都是模型输出问题，都必须回喂模型重写，
     * 否则客户端会拿到一条执行必炸的调用（missing required property）。
     */
    argIssueCount: Int,
    malformedCount: Int,
    /**
     * 解析**成功**但标签写法不合法（__repair_note__）的条数。
     *
     * 这类响应曾经被判为「成功」：调用照常下发，客户端才发现缺参，
     * 报 missing required property（真实现场）。既然语法检查已经明确指出了
     * 不合法之处，就必须当格式错误处理 —— 回喂模型重写，而不是把残缺调用送出去。
     */
    syntaxIssueCount: Int,
    /** 解析器认出了形状但内容不合法（参数缺闭合标签、重复键等）。
     *  与 malformedCount 是两个不同的失败面：前者「完全没认出形状」，
     *  后者「认出来了但写坏了」。两者都必须重试 —— 否则模型写坏行式 / XML 参数时
     *  会被直接 502，连改正的机会都没有。 */
    parseErrorCount: Int,
    hasToolCalls: Boolean,
    outcomeError: Throwable?,
    accumError: String?,
    started: Boolean,
): Boolean {
    // 三种输出问题都算：没认出形状 / 认出了但内容不合法 / 内容不满足工具契约
    if (malformedCount <= 0 && parseErrorCount <= 0 &&
        syntaxIssueCount <= 0 && argIssueCount <= 0
    ) return false
    // 有可用调用时：仅当**存在语法问题或契约违规**才重试（解析成功 ≠ 格式正确）
    if (hasToolCalls && syntaxIssueCount <= 0 && argIssueCount <= 0) return false
    // 有真实错误 → 重试也解决不了（网络 / 鉴权 / 限流）
    if (outcomeError != null) return false
    if (accumError != null) return false
    // 已发过帧 → SSE 无法回退，重试会让客户端看到两轮拼接
    if (started) return false
    return true
}
private class ToolTagProbe(
    /** 认为是工具开标签的名字（如 run_code / read_file）。为空则不拦。 */
    private val toolNames: Set<String>,
) {
    var done = false
        private set

    private val buf = StringBuilder()
    private var pendingName: String? = null
    /**
     * 已确认进入 DSML 调用段。置位后**不再按 `<` 切分** —— 参数值里
     * 天然含 `<br/>`、`<summary>` 等标签，按 `<` 切会把参数值当正文发出。
     */
    private var dsmlMode = false
    // 1MB：单个工具参数超过这个量级本身就异常。旧值 64KB 太小 —— 实测一次
    // 「写文档」调用（code 参数里含三张 Mermaid 图）就超过 64KB，触发 flush()
    // 把缓冲的协议段当正文吐给客户端，正文从中间开始漏。
    private val maxBuffer = 1024 * 1024

    /** 喂入一段增量，返回可立刻发出的文本（空串表示仍在缓冲）。 */
    fun feed(delta: String): String {
        if (toolNames.isEmpty()) return delta
        if (done) {
            // 已判完，但后续增量仍可能是残留的协议闭合标签（如 DSML 的
            // calls 闭合晚于 invoke 闭合到达）。这类残片必须继续丢掉。
            // 判据用单竖线：残片可能只有一条（`</｜｜DSML｜｜ calls>` 这类写坏的形态）。
            if (delta.contains("DSML") || delta.contains("｜") || delta.contains("|")) {
                // 竖线 1~2 条、`<` 与 `/` 均可缺：模型写坏时会出现
                // `</｜｜DSML｜｜ calls>`（只一条竖线）这类残片，严格 {2} 清不掉。
                val re = Regex(
                    // 标签名可选：模型会写 `</｜｜DSML｜｜>`（无标签名）的残片。
                    """<?/?[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*(?:calls|invoke|parameter)?\\b[^>]*>?""",
                    RegexOption.IGNORE_CASE,
                )
                return re.replace(delta, "")
            }
            return delta
        }
        buf.append(delta)
        val text = buf.toString()

        // ── 协议段优先判定 ──
        // 参数值里可能是整段 HTML / Mermaid（含大量 `<`）。若先按 `<` 切分，
        // `<!DOCTYPE html>` 这类标签会被 judge 判成「普通正文」而整段放行，
        // 正文就从 CSS / 代码中间开始漏（实测两次）。
        // 所以先找协议起点：找到就把起点之前当正文、起点之后全部缓冲。
        val protoAt = protoStartIndex(text)
        if (protoAt >= 0) {
            val before = if (protoAt > 0) text.substring(0, protoAt) else ""
            val rest = text.substring(protoAt)
            if (rest.startsWith("<") && rest.length >= 2) {
                val bar = rest[1]
                if (bar == '|' || bar == 65372.toChar()) dsmlMode = true
            }
            buf.setLength(0)
            buf.append(rest)
            return before + judge(rest)
        }

        // 未出现协议：普通正文。为防把半个标签切碎，只在确认「不可能是标签前缀」时放行。
        val lt = text.indexOf('<')
        if (lt < 0) {
            buf.setLength(0)
            return text
        }
        if (lt > 0) {
            val head = text.substring(0, lt)
            buf.setLength(0)
            buf.append(text.substring(lt))
            return head + judge(buf.toString())
        }
        return judge(text)
    }

    /**
     * 找协议起点（工具调用开标签在本段文本中的下标）。
     *
     * 只认两种确定形态，避免把正文里偶然的 `<` 当成协议：
     *  1. DSML：`<` + 竖线 + 竖线 + `DSML`；
     *  2. 简化标签：`<工具名`（工具名取自 toolNames）。
     * 找不到返回 -1。
     */
    private fun protoStartIndex(text: String): Int {
        // 只认**开标签**：`<` 后面不能紧跟 `/`（那是闭合残片，不是协议起点）。
        // 否则 `</｜｜DSML｜｜ calls>` 会被当成起点，rest 从闭合标签开始，
        // 后续分支把正文误当协议内容处理。
        val dsmlRe = Regex("""<(?!/)[|｜]{1,2}\s*DSML\s*[|｜]{1,2}""", RegexOption.IGNORE_CASE)
        val a = dsmlRe.find(text)?.range?.first ?: -1
        var b = -1
        for (n in toolNames) {
            val idx = text.indexOf("<" + n, ignoreCase = true)
            if (idx >= 0 && (b < 0 || idx < b)) b = idx
        }
        return when {
            a < 0 -> b
            b < 0 -> a
            else -> minOf(a, b)
        }
    }
    private fun judge(text: String): String {
        // DSML 协议：<竖竖DSML竖竖 calls> / <竖竖DSML竖竖 invoke name="X"> 形态与简化标签不同，
        // 标签名固定是 calls/invoke，工具名在 name 属性里。见到 DSML 前缀就整段缓冲到闭合。
        // 注意：**不能要求 text.length >= 5**。流式分片可能把 `<｜｜DSML｜｜` 切成
        // `<｜｜` + `DSML｜｜`，第一片长度只有 3，若因长度不够放行，后面的参数值
        // 就会当正文泄漏（实测：正文从 HTML 的 <button> 中间冒出来）。
        // 判据只看前两个字符：`<` + 竖线就是 DSML 开头，先缓冲再说。
        // 先处理**闭合残片**：`</｜｜DSML｜｜ calls>` 这类单独到达的残片，
        // text[1] 是 `/` 而非竖线，原先会掉进下面的「普通文本」分支被原样放行
        // —— 这正是正文里只剩 `</｜｜DSML｜｜ calls>` 的根因。
        // 判据：以 `</` 开头且含 DSML 字样，直接清掉（可能还带换行，一并去掉）。
        if (text.startsWith("</") && text.contains("DSML")) {
            // 标签名可选：模型会写出 `</｜｜DSML｜｜>`（只有竖线、没有 calls/invoke/parameter），
            // 严格要求标签名会漏掉它，残片照常进正文。
            val cleaned = Regex(
                """<?/?[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*(?:calls|invoke|parameter)?\\b[^>]*>?""",
                RegexOption.IGNORE_CASE,
            ).replace(text, "").trim()
            // 清完还有内容 = 后面跟着真正的正文，放行；否则只清缓冲。
            buf.setLength(0)
            if (cleaned.isEmpty()) return ""
            return cleaned
        }
        if (text.length >= 2 && text.startsWith("<")) {
            val bar = text.getOrNull(1)
            if (bar == '|' || bar == 65372.toChar()) {
                // 确认进入 DSML 段：此后 feed 不再按 `<` 切分，全部缓冲到闭合。
                dsmlMode = true
                // 用原始字符串写正则：Kotlin 普通字符串里 \s 需双写，极易出错。
                // 竖线 1~2 条：模型会写坏成单竖线，严格 {2} 会匹配不到闭合，
                // 导致整段一直缓冲到 maxBuffer 才溢出。
                val closeCalls = Regex("""</[|｜]{1,2}\s*DSML\s*[|｜]{1,2}\s*calls\s*>""", RegexOption.IGNORE_CASE)
                val closeInvoke = Regex("""</[|｜]{1,2}\s*DSML\s*[|｜]{1,2}\s*invoke\s*>""", RegexOption.IGNORE_CASE)
                // ⚠️ DSML 是**嵌套**的：calls 包住 invoke。若先遇到 invoke 闭合就收工，
                // 后续到达的 </｜｜DSML｜｜ calls> 会在 done=true 后直接透传，漏进正文。
                // 判据：文本里出现过 calls 开标签，就必须等 calls 闭合；否则等 invoke 闭合。
                val hasCallsOpen = Regex("""<[|｜]{1,2}\s*DSML\s*[|｜]{1,2}\s*calls\b""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(text)
                val close = if (hasCallsOpen) closeCalls.find(text) else (closeCalls.find(text) ?: closeInvoke.find(text))
                if (close != null) {
                    // after 里可能还有协议残片：DSML 是嵌套的，若 close 匹配到 invoke
                    // 闭合而 calls 闭合在它后面，after 开头就是 </｜｜DSML｜｜ calls>。
                    // 直接返回会把残片漏进正文（实测），所以这里再清一遍。
                    val rawAfter = text.substring(close.range.last + 1)
                    val after = if (rawAfter.contains("DSML") || rawAfter.contains("｜｜")) {
                        Regex(
                            """</?[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*(?:calls|invoke|parameter)?\\b[^>]*>?""",
                            RegexOption.IGNORE_CASE,
                        ).replace(rawAfter, "")
                    } else rawAfter
                    flush(); done = true
                    return after
                }
                // 溢出保底：**绝不把缓冲内容当正文发出去**。DSML 一旦开头，
                // 后面必然是参数值 + 闭合，把参数值吐给客户端就是「代码泄漏进正文」。
                // 旧实现 flush() + return text 正是用户看到的「正文从中间开始漏」的根因
                // （code 参数里含 Mermaid 图，轻松超过旧上限 64KB）。
                // 这里改为只保留尾部 8KB 继续等闭合，超出的部分直接丢弃 ——
                // 反正那是协议载荷，本来就不该展示。
                if (text.length > maxBuffer) {
                    val keep = 8 * 1024
                    buf.setLength(0)
                    buf.append(text.substring(text.length - keep))
                }
                return ""
            }
        }
        val m = Regex("^<([a-zA-Z_][\\w-]*)").find(text)
        if (m == null) {
            if (text.length < 2) return ""
            if (!text[1].isLetter() && text[1] != '_') { flush(); return text }
            return ""
        }
        val name = m.groupValues[1]
        val lower = name.lowercase()
        val matched = toolNames.any { it.equals(name, ignoreCase = true) }
        val isPrefix = toolNames.any { it.lowercase().startsWith(lower) }
        if (!matched) {
            if (isPrefix && !text.contains('>')) return ""
            flush(); return text
        }
        pendingName = name
        val closeTag = "</" + name + ">"
        val ci = text.indexOf(closeTag, ignoreCase = true)
        if (ci >= 0) {
            val after = text.substring(ci + closeTag.length)
            flush(); done = true
            return after
        }
        if (text.length > maxBuffer) {
            // 溢出保底：绝不把缓冲内容当正文返回（那正是代码泄漏进正文的根因）。
            // flush() 已内置残片清理，这里只用它丢弃并返回干净部分。
            return flush()
        }
        return ""
    }

    /**
     * 把缓冲区交出去（流结束 / 判定完成时调用）。
     *
     * **必须清掉协议残片**：流结束时若仍未等到闭合（模型写坏闭合标签），缓冲里会
     * 留着半截协议；原样返回就会漏进正文（实测：`</｜｜DSML｜｜ calls>` 单独出现在气泡里）。
     * 这里统一过一遍清理，只放行真正属于正文的部分。
     */
    fun flush(): String {
        val s = buf.toString()
        buf.setLength(0)
        if (s.isEmpty()) return s
        // 没有任何协议痕迹就原样返回，避免无谓的正则开销。
        if (!s.contains("DSML") && !s.contains("｜") && !s.contains("|")) return s
        // 整段协议（含参数值）一律丢弃：DSML 一旦开头，后面全是载荷。
        val protoStart = protoStartIndex(s)
        if (protoStart >= 0) return s.substring(0, protoStart)
        // 没有协议起点但残留了闭合标签：逐条清掉。
        return Regex(
            """<?/?[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*(?:calls|invoke|parameter)?\\b[^>]*>?""",
            RegexOption.IGNORE_CASE,
        ).replace(s, "")
    }

    /** 重试前重置探针状态。 */
    fun reset() {
        done = false
        buf.setLength(0)
        pendingName = null
        dsmlMode = false
    }
}

private class EnvelopeProbe {
    /** 判定结束：true = 已可放行，后续直通。 */
    var done = false
        private set

    private val buf = StringBuilder()
    /** 是否已确认是 assistant 信封（确认后缓冲内容整体丢弃）。 */
    var isEnvelope = false
        private set

    /** 是否仍可能是信封（决定要不要继续缓冲）。 */
    private var maybeEnvelope = true

    /**
     * 喂入一段增量。
     *
     * 判定规则（按顺序）：
     *  1. 首个非空白字符不是 { → 普通正文，立即放行；
     *  2. 是 { → 用平衡括号扫描，对象**完整闭合前**一直缓冲；
     *  3. 闭合后整体解析：role == "assistant" 才是信封，否则按正文放行。
     *
     * 为什么不能「见到 } 就放行」：信封本身也含 }，content 里也可能有 }，
     * 那样会在半路误判成普通正文，把壳泄漏出去（实测踩到）。
     */
    fun feed(delta: String) {
        if (done) return
        buf.append(delta)
        val t = buf.toString().trimStart()
        if (t.isEmpty()) return
        if (t[0] != '{') {
            // 明确不是信封：普通正文，立即放行
            maybeEnvelope = false
            done = true
            return
        }
        // 平衡括号扫描：字符串内的括号不计数
        var depth = 0
        var inString = false
        var escaped = false
        var closed = false
        for (ch in t) {
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) { closed = true }
                    }
                }
            }
            if (closed) break
        }
        if (!closed) return  // 还没闭合，继续等
        // 完整闭合：解析判断是不是 assistant 信封
        val obj = runCatching { org.json.JSONObject(t) }.getOrNull()
        isEnvelope = obj != null && obj.optString("role") == "assistant"
        maybeEnvelope = false
        done = true
    }

    /**
     * 流结束时的收尾判定。
     *
     * 走到这里说明内容一直没闭合（可能被截断，或模型输出不完整）。
     * 尽力解析一次：能解析出 assistant 信封就当信封，否则按正文放行 ——
     * 宁可多显示一段 JSON，也不能把用户内容吞掉。
     */
    fun finish() {
        if (done) return
        val t = buf.toString().trim()
        val obj = runCatching { org.json.JSONObject(t) }.getOrNull()
        isEnvelope = obj != null && obj.optString("role") == "assistant"
        maybeEnvelope = false
        done = true
    }

    /** 重试前重置探针状态（缓冲清空、回到「仍可能是信封」）。 */
    fun reset() {
        done = false
        isEnvelope = false
        maybeEnvelope = true
        buf.setLength(0)
    }
    /** 返回应立即发出的内容（信封时为空串，正文由解包结果决定）。 */
    fun release(): String {
        val out = if (isEnvelope) "" else buf.toString()
        buf.clear()
        return out
    }
}

    private class AssistantAccum {
        var content = StringBuilder()
        var reasoning = StringBuilder()
        val toolCalls = ArrayList<Triple<String, String, String>>()
        var done = false
        var truncated = false
        var error: String? = null

        /** 重试前清空本轮累积（正文 / 思考 / 调用 / 终态标志）。 */
        fun reset() {
            content = StringBuilder()
            reasoning = StringBuilder()
            toolCalls.clear()
            done = false
            truncated = false
            error = null
        }

    
            /**
             * 解包「assistant 信封」：模型可能整条回复就是一个 OpenAI 响应对象。
             *
             * /v1 把完整 OpenAI 请求体透传给模型，模型有时会按 OpenAI 响应格式回复：
             *   {"role":"assistant","content":"你好"}
             *   {"role":"assistant","content":null,"tool_calls":[...]}
             * 那不是正文，而是**响应的载体**。原样当正文返回，客户端会看到一坨 JSON 字面量。
             *
             * 判据刻意收紧为「role == assistant 且含 content/tool_calls 之一」：
             * 普通正文恰好是 JSON（比如用户让模型输出一段配置）不该被吞掉。
             */
            fun unwrapAssistantEnvelope() {
                val raw = content.toString().trim()
                if (!raw.startsWith("{") || !raw.endsWith("}")) return
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
                if (obj.optString("role") != "assistant") return
                val hasContent = obj.has("content")
                val hasCalls = obj.optJSONArray("tool_calls") != null
                if (!hasContent && !hasCalls) return
    
                // 正文：content 可能是 null（纯调用轮）或字符串
                if (hasContent && !obj.isNull("content")) {
                    content = StringBuilder(obj.optString("content", ""))
                } else {
                    content = StringBuilder()
                }
    
                // 工具调用：信封里的 tool_calls 才是真正的调用意图
                val calls = obj.optJSONArray("tool_calls") ?: return
                for (i in 0 until calls.length()) {
                    val t = calls.optJSONObject(i) ?: continue
                    val fn = t.optJSONObject("function") ?: continue
                    val id = t.optString("id", "").ifBlank { "call_" + (i + 1) }
                    val name = fn.optString("name", "")
                    if (name.isBlank()) continue
                    val args = fn.optString("arguments", "{}")
                    // 去重：解析器可能已经从正文里抽出过同一批调用
                    if (toolCalls.none { it.first == id && it.second == name }) {
                        toolCalls.add(Triple(id, name, args))
                    }
                }
            }
        fun apply(ev: MessageEvent) {
            when (ev) {
                is MessageEvent.Content -> content.append(ev.delta)
                is MessageEvent.ContentReplace -> content = StringBuilder(ev.full)
                is MessageEvent.Thinking -> reasoning.append(ev.delta)
                is MessageEvent.ThinkingReplace -> reasoning = StringBuilder(ev.full)
                is MessageEvent.ToolCall -> {
                    // 内部伪工具不是真调用：__parse_error__（解析失败）/ __repair_note__（格式提醒）。
                    // 它们由解析器合成，客户端从未发起、也无法执行。
                    // 计进来的后果：acc.toolCalls 非空 → finish_reason 写成 tool_calls，
                    // 客户端去执行一个不存在的工具，拿回 unknown tool（真实现场）。
                    if (ev.name != "__parse_error__" && ev.name != "__repair_note__") {
                        toolCalls.add(Triple(ev.id, ev.name, ev.arguments))
                    }
                }
                is MessageEvent.Done -> {
                    done = true; truncated = ev.truncated
                    // Done 里的正文是**清洗过的最终文本**（上游已剥离工具调用段），
                    // 增量累积的则是**原始文本**（含调用协议原文）。
                    // 必须用 Done 覆盖累积值 —— 否则工具调用会以"正文"形态泄漏给外部客户端；
                    // /v1 只是协议转换，不该把本机文本协议的原文转发出去。
                    //
                    // ⚠️ 判据是「本轮出现过工具调用 **或** Done 带正文」，而不是「Done 正文非空」：
                    // 模型整条回复就是一串调用时，剥离后正文**本来就是空的**，
                    // 用"非空"当条件会跳过覆盖、把增量攒下的调用原文留在正文里（实测踩到）。
                    if (toolCalls.isNotEmpty() || ev.content.isNotEmpty()) {
                        content = StringBuilder(ev.content)
                    }
                    if (ev.thinking.isNotEmpty() && reasoning.isEmpty()) {
                        reasoning = StringBuilder(ev.thinking)

                    }

                    unwrapAssistantEnvelope()
                }
                is MessageEvent.Error -> error = ev.throwable.message ?: "upstream error"
                else -> {}
            }
        }
    }
}

/**
 * 把 JSON 文本里**字符串字面量内部**的裸控制字符（换行 / 回车 / 制表符等）转义。
 *
 * 只动字符串内部：结构层的空白（缩进、成员之间的换行）原样保留，所以对合法 JSON
 * 是恒等变换；对已经写成 `\\n` 的转义序列也不会二次转义。
 *
 * 用途见 [validateToolCallArguments] —— 模型把多行内容（代码 / SQL / 多行 prompt）
 * 直接写进参数时，产出的 JSON 严格来说非法，但意图是明确的。旧实现直接判
 * 「arguments 不是合法 JSON」并触发整轮重试，而模型下一版往往还是同样写法
 * （实测连续 4 次同样报错，白烧 4 轮额度）。修一下比整轮重试划算得多。
 */
internal fun escapeBareControlChars(json: String): String {
    val sb = StringBuilder(json.length + 16)
    var inString = false
    var escaped = false
    for (ch in json) {
        if (inString) {
            when {
                escaped -> {
                    sb.append(ch)
                    escaped = false
                }
                ch == '\\' -> {
                    sb.append(ch)
                    escaped = true
                }
                ch == '"' -> {
                    sb.append(ch)
                    inString = false
                }
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch.code < 0x20 -> sb.append("\\u").append(String.format("%04x", ch.code))
                else -> sb.append(ch)
            }
        } else {
            if (ch == '"') inString = true
            sb.append(ch)
        }
    }
    return sb.toString()
}
