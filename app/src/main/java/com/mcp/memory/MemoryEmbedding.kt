package com.mcp.memory

import android.content.Context
import com.mcp.LogStore
import com.mcp.core.memory.LocalHasher
import com.mcp.core.memory.MemoryItem
import com.mcp.core.memory.MemoryVector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 记忆库的**唯一**向量化通道：本地哈希，或 OpenAI 兼容 `/v1/embeddings`。
 *
 * 这是「检索增强」这一层的全部实现，与「记忆存在哪」无关：
 * 事实真源永远是 [com.mcp.core.memory.MemoryRepository] 那份本地 JSON + BM25，
 * 向量只是给它加一路召回。把这两件事混在一起，是这套代码历史上反复出问题的根因。
 *
 * 两条后端，判据**只在这里**（[com.mcp.memory.MemoryPrefs] 提供取值，本函数做裁决）：
 *  1. local（默认）→ [LocalHasher]，纯计算、永不失败、不需要任何配置；
 *  2. remote → 先查配置是否**发得出去**（[com.mcp.memory.MemoryPrefs.remoteBroken]），
 *     不完整就直接返回可读原因，**一个请求都不发**。
 *     —— 这一条是本次重构的核心：此前调用方各判各的，增量重建/后台补算绕过了判据，
 *     于是「端点指向对话网关 + 没填嵌入模型」也照样 POST，日志里就是那条 HTTP 404。
 *
 * 为什么用远程 API 而不是端侧模型（这是被反复问到的取舍，写在这里免得再走一遍）：
 *  - 端侧嵌入要打进 30~120MB 的 ONNX/tflite 模型 + onnxruntime（本 App 已 ~100MB，
 *    AGENTS.md §0 明写「包体受限」「34MB rootfs」是硬约束）；
 *  - 而用户**本来就已经配了一个 OpenAI 兼容网关**（对话在用），`/embeddings` 大概率就在同一个端点；
 *  - 隐私边界可以说清楚：记忆正文会随嵌入请求发给**用户自己的**网关，与聊天走同一条链路，不新增第三方。
 *
 * 失败策略（AGENTS.md §1.4 不许静默失败，但也不许一次失败就打挂功能）：
 *  - 嵌入失败 **不影响记忆落库**：文本先存住，向量留空，检索退回纯 BM25；
 *  - 错误一律是可读中文，直接显示在记忆页的状态条上，并给出「去哪儿改」。
 */
object MemoryEmbedding {

    /** 单条输入上限（字符）。分批时按它切，避免超长正文被服务端 400。 */
    private const val MAX_INPUT_CHARS = 4000

    /** 一次请求最多带几条。多数网关对 batch 有上限（常见 2048），这里取保守值。 */
    private const val BATCH = 16

    /** 一次嵌入调用的结果：成功给向量，失败给**给用户看的中文原因**。 */
    sealed interface Result {
        data class Ok(val vectors: List<List<Float>>, val provider: String, val dim: Int) : Result
        data class Err(val message: String) : Result
    }

    /**
     * 把一批文本嵌入成向量。
     *
     * 返回的 provider 是**这一次**实际使用的池名（模型 + 端点），调用方要把它跟着向量一起存，
     * 否则将来换模型就分不清哪些向量过期了。
     */
    suspend fun embed(context: Context, texts: List<String>): Result = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext Result.Ok(emptyList(), MemoryPrefs.activeProvider(context), 0)

        // ① 端侧神经模型（真语义，ONNX 离线推理）。
        //    模型没下载 / 加载失败都**不报错**，直接降级到下面的哈希向量 ——
        //    记忆库的核心承诺是「永远能检索」，语义只是加分项。
        if (MemoryPrefs.isNeural(context)) {
            val filesDir = context.applicationContext.filesDir
            val vectors = com.mcp.embed.EmbeddingRuntime.embedAll(filesDir, texts)
            if (vectors != null && vectors.all { it.isNotEmpty() }) {
                val dim = vectors.first().size
                MemoryPrefs.setLastProvider(context, MemoryPrefs.NEURAL_PROVIDER)
                return@withContext Result.Ok(
                    vectors.map { v -> v.toList() },
                    MemoryPrefs.NEURAL_PROVIDER,
                    dim,
                )
            }
            LogStore.i("MEMORY", "端侧模型未就绪，本次降级为本地哈希向量")
            // 「实际产出池」必须落盘：否则 lastProvider 会一直停在 neural，与刚写进去的
            // hash 向量自相矛盾 —— 界面显示「端侧模型」、检索却拿 neural 池去比 hash 向量。
            if (MemoryPrefs.lastProvider(context) != LocalHasher.PROVIDER) {
                MemoryPrefs.setLastProvider(context, LocalHasher.PROVIDER)
            }
            return@withContext localEmbed(texts)
        }

        // ② 本地哈希：完全离线、零配置。默认路径，也是「供应商不提供 /v1/embeddings」下唯一不会失败的路。
        if (!MemoryPrefs.isRemote(context)) {
            return@withContext localEmbed(texts)
        }

        // ③ remote 但缺模型名 / 端点：**配置坏**，连请求都别发。
        //    这一步是这次重构的核心：以前两种模型用同一个 embed()，调用方又只在
        //    isConfigured() 为真时才 embed，看似有保护；但增量重建（rebuild / 保存后补算）
        //    与后台任务并不都过这道门，于是端点指向对话网关、又没填嵌入模型时，
        //    请求照样发出去，日志里就是那条「嵌入接口 HTTP 404（端点 .../embeddings）」。
        //    现在整个 App 只有 embed() 这一个出口，坏配置在这里统一拦下并给出可执行的原因。
        if (MemoryPrefs.remoteBroken(context)) {
            return@withContext Result.Err(
                "向量暂不可用：选了「本机网关」但没配全（" + MemoryPrefs.brokenReason(context) +
                    "）。记忆已按关键词检索正常工作，去「记忆 → 配置」补上即可。"
            )
        }

        val model = MemoryPrefs.model(context)
        val endpoint = MemoryPrefs.resolveEndpoint(context)
            ?: return@withContext Result.Err(
                "找不到嵌入端点：选一份 OpenAI 兼容档案，或在向量设置里手填 Base URL（如 http://127.0.0.1:11434/v1）。"
            )
        val apiKey = MemoryPrefs.resolveApiKey(context)
        val provider = MemoryPrefs.providerOf(context)
        val all = ArrayList<List<Float>>(texts.size)
        var dim = 0
        var offset = 0
        while (offset < texts.size) {
            val batch = texts.subList(offset, minOf(offset + BATCH, texts.size))
                .map { it.take(MAX_INPUT_CHARS) }
            try {
                val resp = postEmbeddings(endpoint, apiKey, model, batch)
                val data = resp.optJSONArray("data")
                    ?: return@withContext Result.Err("嵌入响应缺少 data 字段：" + resp.toString().take(200))
                if (data.length() != batch.size) {
                    return@withContext Result.Err(
                        "嵌入响应条数与请求不一致（请求 " + batch.size + "，返回 " + data.length() + "）——" +
                            "该网关可能不支持批量嵌入，请换个模型或网关。"
                    )
                }
                for (i in 0 until data.length()) {
                    val arr = data.getJSONObject(i).optJSONArray("embedding")
                        ?: return@withContext Result.Err("嵌入响应第 " + (i + 1) + " 条缺少 embedding 数组")
                    val vec = ArrayList<Float>(arr.length())
                    for (j in 0 until arr.length()) vec.add(arr.getDouble(j).toFloat())
                    if (vec.isEmpty()) return@withContext Result.Err("嵌入返回了空向量")
                    if (dim == 0) dim = vec.size
                    else if (vec.size != dim) {
                        return@withContext Result.Err("同一批嵌入维度不一致（" + dim + " / " + vec.size + "）")
                    }
                    all.add(vec)
                }
            } catch (e: Exception) {
                LogStore.w("MEMORY", "嵌入失败: " + e.message)
                return@withContext Result.Err(e.message ?: e.toString())
            }
            offset += batch.size
        }
        // 期望维度与实际不符：向量池会「看着有分数但完全无意义」，必须显式报错。
        val expected = MemoryPrefs.dim(context)
        if (expected > 0 && dim != expected) {
            return@withContext Result.Err(
                "嵌入维度与配置不符：配置 " + expected + "，实际 " + dim +
                    "。请把维度改成实际值（或留 0 表示自动），否则向量比较没有意义。"
            )
        }
        MemoryPrefs.setLastProvider(context, provider)
        Result.Ok(all, provider, dim)
    }

    /**
     * 本地哈希嵌入：同步、纯计算、无 I/O，因此不需要网络错误分支。
     *
     * 池名固定为 [LocalHasher.PROVIDER]：它保证「本地向量」与任何远端模型的向量永不被混在一起比较。
     */
    private fun localEmbed(texts: List<String>): Result {
        val vectors = texts.map { LocalHasher.embed(it) }
        return Result.Ok(vectors, LocalHasher.PROVIDER, LocalHasher.DIM)
    }
    /** 嵌入单条记忆正文并写回条目。失败时把原因返回给调用方（工具 / 界面据此提示）。 */
    suspend fun embedItem(context: Context, item: MemoryItem): Result {
        val res = embed(context, listOf(item.embedSource()))
        if (res is Result.Ok) {
            val vec = res.vectors.firstOrNull()
            if (vec != null) {
                MemoryHub.attachVector(
                    context, item.id,
                    MemoryVector(provider = res.provider, dim = res.dim, vector = vec, updatedAt = System.currentTimeMillis()),
                )
            }
        }
        return res
    }

    /**
     * 给「还没有向量 / 向量已过期」的条目补算。
     *
     * @param onProgress 每处理完一条回调一次（done, total），界面据此更新进度条
     * @return (成功条数, 失败条数, 第一条失败原因)
     */
    suspend fun rebuild(
        context: Context,
        force: Boolean = false,
        onProgress: ((Int, Int) -> Unit)? = null,
    ): Triple<Int, Int, String?> {
        // 用 activeProvider 而不是 providerOf：后者是「配置想用哪个池」，而这个循环要判的是
        // 「重算后**实际**会落到哪个池」。neural 模式下模型没就绪时 embed() 会降级成 hash，
        // 若按 providerOf（neural）判定，则库里每个 hash 向量都被当成过期 → 每次重建整库，
        // 重算结果仍是 hash → 下次依旧全部过期，永远重建不收敛。
        val provider = MemoryPrefs.activeProvider(context)
        val items = MemoryHub.all(context)
        val todo = items.filter { item ->
            val v = item.vector
            force || v == null || v.provider != provider || item.embedText != item.embedSource()
        }
        var ok = 0
        var fail = 0
        var firstErr: String? = null
        var done = 0
        for (item in todo) {
            val res = embedItem(context, item)
            if (res is Result.Ok) ok++ else {
                fail++
                if (firstErr == null) firstErr = (res as Result.Err).message
            }
            done++
            onProgress?.invoke(done, todo.size)
        }
        return Triple(ok, fail, firstErr)
    }

    /**
     * 查询向量。失败返回 null —— 调用方**必须**降级成纯关键词检索而不是报错，
     * 因为「检索不到」比「检索变慢但能用」糟糕得多。
     */
    /**
     * 查询向量 **+ 它实际所属的池名**。
     *
     * 检索侧必须拿这个池名去和条目的 `vector.provider` 比对，而不要用
     * [MemoryPrefs.providerOf]（配置意图）或 [MemoryPrefs.activeProvider]（预测）去猜：
     * neural 未就绪时会静默降级成 hash，两者是完全不同的向量空间，混着比等于随机排序。
     * 返回真值就不会有第二次错配。
     */
    suspend fun embedQueryWithProvider(
        context: Context,
        query: String,
    ): Pair<List<Float>, String>? {
        val res = embed(context, listOf(query)) as? Result.Ok ?: return null
        val vec = res.vectors.firstOrNull() ?: return null
        return vec to res.provider
    }

    private fun postEmbeddings(
        endpoint: String,
        apiKey: String,
        model: String,
        input: List<String>,
    ): JSONObject {
        val body = JSONObject()
        body.put("model", model)
        val arr = org.json.JSONArray()
        input.forEach { arr.put(it) }
        body.put("input", arr)
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer " + apiKey)
            conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(body.toString()) } }
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { it.readText() }
                throw IOException("嵌入接口 HTTP " + code + "：" + apiErrorMessage(raw) + "（端点 " + endpoint + "）")
            }
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return JSONObject(text)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** 从 OpenAI 风格错误体里摘出可读信息；摘不出回原文前 300 字。 */
    private fun apiErrorMessage(raw: String?): String {
        if (raw.isNullOrBlank()) return "(空响应)"
        return runCatching {
            val o = JSONObject(raw)
            val e = o.opt("error")
            if (e is JSONObject) e.optString("message", raw) else o.optString("message", raw.take(300))
        }.getOrElse { raw.take(300) }
    }
}