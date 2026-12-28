package com.mcp.deepseek

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * DeepSeek 网页工具（原生 Search / Fetch）客户端。
 *
 * 事实来源：guides/web_search.md、api/search.md、api/fetch.md。字段不要凭记忆改。
 *
 * 两条硬边界：
 * 1) 独立只读 HTTP 调用，与 Chat/Responses 的附件上传（Files API）无关；
 *    也不接到模型侧联网工具那条线上——模型侧搜索不计费，客户端直调按次计费，同开即双重计费。
 * 2) 文档写明只有 HTTP 200 且 results 非空才计费，所以空数组是正常结局，不是异常。
 */
object DeepSeekWebTools {

    const val MAX_SEARCH_COUNT = 50
    const val DEFAULT_SEARCH_COUNT = 10
    const val MAX_QUERY_CHARS = 128
    const val MAX_URL_CHARS = 8192

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 120_000
    private const val MAX_ATTEMPTS = 3
    private const val BASE_BACKOFF_MS = 600L

    /** 一条搜索结果，字段与文档 results[] 一一对应。 */
    data class SearchResult(
        val rerankScore: Double,
        val title: String,
        val url: String,
        val snippet: String,
        val summary: String,
        val content: String,
        val siteName: String?,
        val siteIcon: String?,
        val date: String?,
        val authority: Int
    )

    /** results 可能为空：搜索正常结束但无匹配（HTTP 200，不计费）。 */
    data class SearchPage(val results: List<SearchResult>) {
        val isEmpty: Boolean get() = results.isEmpty()
    }

    /** title 缺失时为空串；content 为 Markdown 正文。 */
    data class FetchedPage(val title: String, val content: String)

    /** 错误分类：调用方只看这一层，不要再去比 HTTP 码。 */
    enum class Kind {
        /** 408 / 429 / 5xx：等一会儿原样重试可能成功。 */
        RETRYABLE,
        /** 402：余额不足，充值后可重试。 */
        NEED_RECHARGE,
        /** 其它 4xx：不改请求勿重试。 */
        FATAL,
        /** 网络层失败：与 HTTP 码无关，按可重试处理。 */
        NETWORK,
        /** 本地参数校验失败：根本没发请求。 */
        INVALID
    }

    /**
     * 一次失败。param 恒为 null（文档：错误体的 param 字段恒为 null），故不做字段级提示。
     */
    class DeepSeekWebException(
        val kind: Kind,
        /** HTTP 状态码；网络层失败为 -1。 */
        val statusCode: Int,
        override val message: String,
        val errorType: String? = null,
        val errorCode: String? = null,
        val attempts: Int = 1,
        val retryAfterSeconds: Long? = null,
        cause: Throwable? = null
    ) : IOException(message, cause) {
        val retryable: Boolean get() = kind == Kind.RETRYABLE || kind == Kind.NETWORK

        /** 给模型看的一句话：是什么、能不能重试、下一步怎么办。 */
        fun advice(): String = when (kind) {
            Kind.RETRYABLE -> "上游暂时不可用（HTTP $statusCode），已重试 $attempts 次仍失败，可稍后再试。"
            Kind.NEED_RECHARGE -> "DeepSeek 账号余额不足（HTTP 402），需先充值再重试。"
            Kind.FATAL -> "请求被拒绝（HTTP $statusCode），不改请求重试也不会成功：$message"
            Kind.NETWORK -> "网络层失败，已重试 $attempts 次仍失败：$message"
            Kind.INVALID -> "请求参数不合法（未发出请求）：$message"
        }
    }

    /**
     * 调用 Search。只暴露 query 与 count；其余三个可选字段默认不下发
     * （文档只给默认值、没给行为语义，见参数上的 TODO）。
     */
    suspend fun search(
        apiKey: String,
        query: String,
        count: Int? = null,
        // TODO: 待确认 - ori_question 的收益文档未量化，默认不传。
        oriQuestion: String? = null,
        // TODO: 待确认 - localization 传空串与传 IP 的差异文档未写，默认不传。
        localization: String? = null,
        // TODO: 待确认 - need_content=true 时 content 的长度上限未写，默认不传。
        needContent: Boolean? = null,
        baseUrl: String = AuthPrefs.DEEPSEEK_API_BASE_URL
    ): SearchPage {
        val q = query.trim()
        if (q.isEmpty()) throw invalid("query 不能为空")
        if (q.length > MAX_QUERY_CHARS) throw invalid("query 超过 $MAX_QUERY_CHARS 个字符（当前 ${q.length}）")
        val n = count?.coerceIn(1, MAX_SEARCH_COUNT)

        val body = JSONObject().apply {
            put("query", q)
            if (n != null) put("count", n)
            oriQuestion?.trim()?.takeIf { it.isNotEmpty() }?.let { put("ori_question", it) }
            localization?.let { put("localization", it) }
            needContent?.let { put("need_content", it) }
        }.toString()

        val endpoint = endpoint(baseUrl, AuthPrefs.DEEPSEEK_SEARCH_PATH)
        val json = postJson(endpoint, apiKey, body)
        val arr = json.optJSONArray("results") ?: JSONArray()
        val list = ArrayList<SearchResult>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(parseResult(o))
        }
        return SearchPage(list)
    }

    /** 解析单条结果；可空字段缺失时为 null 而不是空串。 */
    private fun parseResult(o: JSONObject): SearchResult {
        val siteName = if (o.isNull("site_name")) null else o.optString("site_name", "").ifEmpty { null }
        val siteIcon = if (o.isNull("site_icon")) null else o.optString("site_icon", "").ifEmpty { null }
        // TODO: 待确认 - date 是 UTC RFC 3339，是否转本地时区未定，此处原样透传。
        val date = if (o.isNull("date")) null else o.optString("date", "").ifEmpty { null }
        // TODO: 待确认 - authority=-1（未知）的展示/排序未定，此处原样带回，不夹取。
        val authority = if (o.has("authority")) o.optInt("authority", -1) else -1
        return SearchResult(
            rerankScore = o.optDouble("rerank_score", 0.0),
            title = o.optString("title", ""),
            url = o.optString("url", ""),
            snippet = o.optString("snippet", ""),
            summary = o.optString("summary", ""),
            content = o.optString("content", ""),
            siteName = siteName,
            siteIcon = siteIcon,
            date = date,
            authority = authority
        )
    }

    /**
     * 调用 Fetch：抓单个网页，返回 Markdown 正文。
     * 404 是「没拿到可用内容」的合并语义（URL 不可用/被拦截/无正文），文档没给细分 code。
     */
    suspend fun fetch(
        apiKey: String,
        url: String,
        baseUrl: String = AuthPrefs.DEEPSEEK_API_BASE_URL
    ): FetchedPage {
        val u = url.trim()
        validateFetchUrl(u)
        val body = JSONObject().put("url", u).toString()
        val endpoint = endpoint(baseUrl, AuthPrefs.DEEPSEEK_FETCH_PATH)
        val json = postJson(endpoint, apiKey, body)
        return FetchedPage(
            title = json.optString("title", ""),
            content = json.optString("content", "")
        )
    }

    /**
     * 校验 Fetch 的 url：不超过 8192 字符、必须是含 host 的 HTTP/HTTPS、不能带用户名或密码。
     * 本地先挡：这些不满足时服务端给 400，属「不改请求勿重试」，白花一次往返。
     */
    fun validateFetchUrl(raw: String) {
        if (raw.isEmpty()) throw invalid("url 不能为空")
        if (raw.length > MAX_URL_CHARS) throw invalid("url 超过 $MAX_URL_CHARS 个字符（当前 ${raw.length}）")
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: throw invalid("url 不是合法的 URI：$raw")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") throw invalid("url 必须是 HTTP/HTTPS：$raw")
        if (uri.host.isNullOrBlank()) throw invalid("url 缺少 host：$raw")
        if (uri.userInfo != null) throw invalid("url 不能携带用户名或密码：$raw")
    }

    /** Base URL 去尾斜杠 + 以斜杠开头的 path。 */
    private fun endpoint(baseUrl: String, path: String): String = baseUrl.trim().trimEnd('/') + path

    /**
     * POST 一段 JSON 并返回解析后的响应体。
     * 重试：408/429/5xx 与网络失败做指数退避（最多 MAX_ATTEMPTS 次）；402 与其它 4xx 立即抛。
     * 尊重 Retry-After，但夹到 1 至 30 秒，避免被离谱的值拖死。
     */
    private suspend fun postJson(endpoint: String, apiKey: String, body: String): JSONObject {
        if (apiKey.isBlank()) throw invalid("缺少 DeepSeek API Key")
        var attempt = 0
        var last: DeepSeekWebException? = null
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                return withContext(Dispatchers.IO) { doPost(endpoint, apiKey, body) }
            } catch (e: DeepSeekWebException) {
                last = e
                if (!e.retryable || attempt >= MAX_ATTEMPTS) throw rethrow(e, attempt)
                delay(backoffMs(attempt, e.retryAfterSeconds))
            }
        }
        throw last ?: DeepSeekWebException(Kind.NETWORK, -1, "未知失败", attempts = attempt)
    }

    private fun rethrow(e: DeepSeekWebException, attempt: Int): DeepSeekWebException =
        DeepSeekWebException(
            kind = e.kind,
            statusCode = e.statusCode,
            message = e.message,
            errorType = e.errorType,
            errorCode = e.errorCode,
            attempts = attempt,
            retryAfterSeconds = e.retryAfterSeconds,
            cause = e.cause
        )

    /** 指数退避：600ms、1.2s、2.4s；有 Retry-After 时以它为准（1 至 30 秒）。 */
    private fun backoffMs(attempt: Int, retryAfterSeconds: Long?): Long =
        if (retryAfterSeconds != null) retryAfterSeconds.coerceIn(1, 30) * 1000L else BASE_BACKOFF_MS shl (attempt - 1)

    /** 真正的一次 POST（阻塞，跑在 IO 线程）。非 2xx 一律转成 DeepSeekWebException。 */
    private fun doPost(endpoint: String, apiKey: String, body: String): JSONObject {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(body) } }
            val code = conn.responseCode
            val raw = readBody(conn, code)
            if (code !in 200..299) throw httpError(conn, code, raw)
            return runCatching { JSONObject(raw) }
                .getOrElse { throw DeepSeekWebException(Kind.FATAL, code, "响应不是合法 JSON：${raw.take(200)}") }
        } catch (e: DeepSeekWebException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw DeepSeekWebException(Kind.NETWORK, -1, "读超时：${e.message}", cause = e)
        } catch (e: IOException) {
            throw DeepSeekWebException(Kind.NETWORK, -1, "网络失败：${e.message}", cause = e)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: ""
    }

    private fun httpError(conn: HttpURLConnection, code: Int, raw: String): DeepSeekWebException {
        val parsed = parseError(raw)
        val message = parsed.message ?: "HTTP $code"
        val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
        return DeepSeekWebException(classify(code), code, message, parsed.type, parsed.code, 1, retryAfter)
    }

    /**
     * 按文档错误表分类。403 与 404 都是 FATAL：403 是 Fetch 被安全策略拒绝，
     * 404 是 Fetch 没拿到可用内容，都不属于「等等再来」。
     */
    private fun classify(code: Int): Kind = when {
        code == 402 -> Kind.NEED_RECHARGE
        code == 408 || code == 429 -> Kind.RETRYABLE
        code in 500..599 -> Kind.RETRYABLE
        else -> Kind.FATAL
    }

    /** 解析 OpenAI 兼容错误体；param 恒为 null，刻意不读。 */
    private fun parseError(raw: String): ErrorBody {
        if (raw.isBlank()) return ErrorBody(null, null, null)
        return runCatching {
            val o = JSONObject(raw)
            val e = o.optJSONObject("error")
            if (e != null) {
                ErrorBody(
                    e.optString("message", "").ifEmpty { null },
                    e.optString("type", "").ifEmpty { null },
                    e.optString("code", "").ifEmpty { null }
                )
            } else {
                ErrorBody(o.optString("message", "").ifEmpty { null }, null, null)
            }
        }.getOrElse { ErrorBody(raw.take(300), null, null) }
    }

    private data class ErrorBody(val message: String?, val type: String?, val code: String?)

    private fun invalid(msg: String): DeepSeekWebException =
        DeepSeekWebException(Kind.INVALID, -1, msg)
}
