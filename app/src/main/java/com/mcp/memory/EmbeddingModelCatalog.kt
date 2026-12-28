package com.mcp.memory

import android.content.Context
import com.mcp.deepseek.AuthPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 从网关的 `GET /v1/models` 拉取可用模型，**标出哪些能嵌入**。
 *
 * 为什么需要它：用户配好的对话模型（如 deepseek-v4.1-flash）几乎都不是嵌入模型，
 * 直接拿它调 `/v1/embeddings` 只会得到「接口没有返回向量」这种毫无指向性的报错。
 * 与其让用户猜「该填哪个模型名」，不如把网关上真实存在的模型列出来，
 * 并且**默认只显示嵌入模型**（名称里带 embed / bge / m3e / 向量 等特征）。
 *
 * 识别是启发式的，所以列表永远保留「显示全部」的可能性 —— 猜错时不至于把人堵死。
 */
object EmbeddingModelCatalog {

    /** 一个可选模型。 */
    data class Entry(val id: String, val embeddingCapable: Boolean)

    /**
     * 名称启发式：命中即视为「可能支持嵌入」。
     *
     * 覆盖主流命名：OpenAI text-embedding-*、BGE / bge-m3 / bge-large、M3E、
     * nomic-embed、jina-embeddings、gte、e5、Qwen3-Embedding、text2vec、m3e、llama 系列的 embed 变体。
     */
    fun looksLikeEmbedding(id: String): Boolean =
        com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding(id)

    /**
     * 列出模型。
     *
     * @return 失败时返回异常说明（给用户看），成功时返回列表（可能为空：网关不实现 /models）
     */
    fun fetch(context: Context, profileId: String? = null): kotlin.Result<List<Entry>> = runCatching {
        val auth = AuthPrefs(context)
        val all = auth.getOpenAIProfiles()
        val profile = all.firstOrNull { it.id == profileId }
            ?: all.firstOrNull { it.id == auth.getActiveOpenAIProfileId() }
            ?: all.firstOrNull()
            ?: throw IllegalStateException("还没有 OpenAI 兼容档案")
        val endpoint = modelsEndpoint(profile.baseUrl)
        val json = httpGet(endpoint, profile.apiKey)
        val data = json.optJSONArray("data") ?: JSONArray()
        val out = ArrayList<Entry>(data.length())
        for (i in 0 until data.length()) {
            val id = data.optJSONObject(i)?.optString("id").orEmpty()
            if (id.isNotBlank()) out.add(Entry(id, looksLikeEmbedding(id)))
        }
        // 嵌入模型排前面：用户来这里就是为了挑它。
        out.sortedWith(compareByDescending<Entry> { it.embeddingCapable }.thenBy { it.id })
    }

    /** baseUrl → /models（复用 /embeddings 的推导规则，只是末段不同）。 */
    fun modelsEndpoint(rawBase: String): String {
        val emb = MemoryPrefs.embeddingsEndpoint(rawBase)
            ?: throw IllegalStateException("档案里没有 Base URL")
        return emb.removeSuffix("/embeddings") + "/models"
    }

    private fun httpGet(endpoint: String, apiKey: String): JSONObject {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer " + apiKey)
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { it.readText() }
                // 404 很常见：不少网关不实现 /models。如实说清楚，别让用户以为是网络问题。
                throw IOException(
                    if (code == 404) "这个网关没有 /models 接口，请手动填嵌入模型名"
                    else "读取模型列表失败 HTTP " + code + "：" + raw.orEmpty().take(160)
                )
            }
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return JSONObject(text)
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
