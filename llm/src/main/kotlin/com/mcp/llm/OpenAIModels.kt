package com.mcp.llm

import com.mcp.LogStore
import org.json.JSONArray
import org.json.JSONObject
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

/**
 * 从 OpenAI 兼容端点拉取可用模型列表（`GET {baseUrl}/models`）。
 *
 * 独立成文件而不是塞进 [OpenAIClient]：那边是**流式对话**客户端，构造函数要求一整份
 * config（模型名、温度、工具…），而拉模型列表只需要 baseUrl + apiKey 两个参数，
 * 且调用时机在设置页「还没决定用哪个模型」之前 —— 用不上那套 config。
 *
 * 网络层刻意与 [OpenAIClient.openConnection] 保持同样的取舍：
 * - 允许 insecureSkipVerify（自签证书的局域网网关很常见）；
 * - 不自动跟随重定向（与对话路径一致，避免方法体语义歧义）；
 * - scheme 容错交给调用方（这里只按传入 baseUrl 拼 /models）。
 */
object OpenAIModels {

    /** 拉取失败时抛出，message 为可直接展示给用户的中文原因。 */
    class FetchException(message: String) : Exception(message)

    private val INSECURE_SOCKET_FACTORY: SSLSocketFactory by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
            .socketFactory
    }

    private val INSECURE_HOSTNAME_VERIFIER: HostnameVerifier by lazy {
        HostnameVerifier { _, _ -> true }
    }

    /**
     * 同步拉取模型 id 列表（需在 IO 线程调用）。返回去重后的 id，保持服务端顺序。
     *
     * [baseUrl] 允许填「网关根」（`.../v1`）或已是 `.../models` 的完整端点；
     * 与对话路径同款拼接规则，避免用户两处填法不一致。
     */
    @Throws(FetchException::class)
    fun fetchModelIds(
        baseUrl: String,
        apiKey: String,
        insecureSkipVerify: Boolean = false,
        timeoutMs: Int = 15_000,
    ): List<String> {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) throw FetchException("请先填写 Base URL")
        // 与对话路径（OpenAIClient.openConnection）保持同一套容错，否则会出现「能聊天但拉不到模型」：
        //  - 填网关根 `.../v1`            → 补 /models
        //  - 填完整对话端点 `.../chat/completions` → **先剥掉** /chat/completions 再补 /models
        //    （此前直接拼成 .../chat/completions/models，必然 404）
        //  - 填完整模型端点 `.../models`  → 原样使用
        var url = raw.trimEnd('/')
        if (url.endsWith("/chat/completions")) {
            url = url.removeSuffix("/chat/completions").trimEnd('/')
        }
        if (!url.endsWith("/models")) url = "$url/models"
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            // 与对话路径的 scheme 容错一致：只填 host:port/path 时默认补 http
            url = "http://$url"
        }

        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw FetchException("地址无法解析：${e.message ?: url}")
        }
        conn.instanceFollowRedirects = false
        if (insecureSkipVerify && conn is HttpsURLConnection) {
            conn.sslSocketFactory = INSECURE_SOCKET_FACTORY
            conn.hostnameVerifier = INSECURE_HOSTNAME_VERIFIER
        }
        conn.requestMethod = "GET"
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "mcp/1.0")
        if (apiKey.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
        }

        val body = try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = parseApiError(text)
                throw FetchException("HTTP $code${if (detail != null) "：$detail" else ""}")
            }
            text
        } catch (e: FetchException) {
            throw e
        } catch (e: Exception) {
            throw FetchException("请求失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { conn.disconnect() }
        }

        val ids = parseModelIds(body)
        if (ids.isEmpty()) throw FetchException("服务端返回的模型列表为空")
        LogStore.i("OPENAI", "拉取模型列表 $url → ${ids.size} 个")
        return ids
    }

    /**
     * 解析模型列表响应。兼容三种常见形态：
     * 1. 标准 OpenAI：`{"data":[{"id":"gpt-4o",...}]}`
     * 2. 裸数组：`[{"id":...}]` 或 `["gpt-4o", ...]`
     * 3. 其他网关：`{"models":[...]}` / `{"data":["gpt-4o"]}`（元素直接是字符串）
     *
     * 不做「猜字段名」的过度兼容 —— 识别不出就返回空列表，由上层报「列表为空」，
     * 好过把一堆无关字符串当模型名塞给用户。
     */
    internal fun parseModelIds(body: String): List<String> {
        val out = LinkedHashSet<String>()
        val text = body.trim()
        if (text.isEmpty()) return emptyList()
        try {
            when {
                text.startsWith("[") -> collectFromArray(JSONArray(text), out)
                text.startsWith("{") -> {
                    val o = JSONObject(text)
                    val arr = o.optJSONArray("data") ?: o.optJSONArray("models")
                    if (arr != null) collectFromArray(arr, out)
                }
                else -> return emptyList()
            }
        } catch (e: Exception) {
            LogStore.w("OPENAI", "模型列表解析失败：${e.message}")
            return emptyList()
        }
        return out.toList()
    }

    private fun collectFromArray(arr: JSONArray, out: MutableSet<String>) {
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            val id = when (item) {
                is String -> item
                is JSONObject -> item.optString("id", "").ifBlank { item.optString("name", "") }
                else -> ""
            }.trim()
            if (id.isNotEmpty()) out.add(id)
        }
    }

    /** 从错误响应体里抠出可读信息（OpenAI 标准 `{error:{message}}`，兜底取原文前 200 字）。 */
    private fun parseApiError(body: String?): String? {
        val t = body?.trim().orEmpty()
        if (t.isEmpty()) return null
        runCatching {
            val o = JSONObject(t)
            val err = o.optJSONObject("error")
            val msg = err?.optString("message", "").orEmpty().ifBlank { o.optString("message", "") }
            if (msg.isNotBlank()) return msg
        }
        return t.take(200)
    }
}
