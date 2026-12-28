package com.mcp.core.memory

/**
 * 纯本地的「哈希向量」：把文本压成固定维度的稀疏-稠密混合向量（feature hashing）。
 *
 * 为什么需要它（这是被反复推翻后定下来的取舍）：
 *  - 记忆是**本地**能力，不该要求用户再去某个云端开 `/v1/embeddings`；大多数对话供应商也确实不提供；
 *  - 端侧神经嵌入模型要背 20~600MB 与 onnxruntime，与「包体受限」硬约束冲突，且低端机上慢；
 *  - 而向量检索在这里的**唯一目的**是补 BM25 的短板：同一个意思换了说法（同义、近义、中英混写）就搜不到。
 *    哈希向量配合「字二元 + 词干」已经能把「构建命令」与「打包命令」这类变体拉到一起，
 *    代价是 0MB 包体、0ms 冷启动、完全离线。
 *
 * 它**不是**语义嵌入：同义不同字（「部署」vs「上线」）仍然拉不到，那部分继续交给 BM25 的标签与人工标签。
 * 因此它必须与关键词检索并存（RRF 融合），不能单独作为召回通道。
 *
 * 实现要点：
 *  - 特征 = 中文按**字二元**切（中文没有空格，字二元是最省事且够用的近似）、英文按词 + 4 前缀；
 *  - 每个特征用 64 位 FNV-1a 哈希映射到 [0, DIM) 的桶，带正负号（hashing trick 去偏）；
 *  - 最后 L2 归一化，于是余弦相似度 = 点积，比较开销最小。
 */
object LocalHasher {

    /** 维度：512 足够千条量级的记忆，且每条向量只有 2KB（Float 4 字节），整库也就几 MB。 */
    const val DIM = 512

    /** 池名：本地向量与任何远端模型都不可比，所以池名必须自带 distinct 前缀。 */
    const val PROVIDER = "local-hash-v1"

    /**
     * 断词用的分隔符：空白 + ASCII 标点 + 常见中文标点。
     *
     * 刻意不用 `\\p{Punct}`：Kotlin 的 Regex 是 Java 方言，`\\p{Punct}` 只覆盖 POSIX 标点，
     * 中文全角标点不在内；写死这几类比猜它包含什么更可靠（也不是热路径，编译一次即可）。
     */
    private val SPLIT_RE = Regex("[\\s!-/:-@\\[-`{-~，。、；：！？（）「」【】《》“”‘’…—]+")

    /** 把文本压成归一化向量。空文本返回全零（调用方据此判定「没算出来」）。 */
    fun embed(text: String): List<Float> {
        val vec = FloatArray(DIM)
        var any = false
        for (feat in features(text)) {
            val h = fnv1a(feat)
            val idx = (h ushr 1).toInt().mod(DIM)
            val sign = if (h and 1L == 0L) 1f else -1f
            vec[idx] += sign
            any = true
        }
        if (!any) return List(DIM) { 0f }
        var norm = 0.0
        for (v in vec) norm += v.toDouble() * v
        norm = Math.sqrt(norm)
        if (norm <= 0.0) return List(DIM) { 0f }
        return List(DIM) { i -> (vec[i] / norm).toFloat() }
    }

    /**
     * 文本 → 特征集合。
     *
     * 中文连续段按字二元切（单字也保留一个特征，否则单字查询会全落空）；
     * 英文/数字按词切，并额外加 4 字符前缀，让 build / building / builder 落到同一个桶。
     * 大小写统一小写化。
     */
    fun features(text: String): List<String> {
        val out = ArrayList<String>()
        val lower = text.lowercase()
        val sb = StringBuilder()
        var i = 0
        // 先把连续的「非空白非标点」切成段，再按段内是否含中文决定切法。
        val chunks = lower.split(SPLIT_RE)
        for (chunk in chunks) {
            if (chunk.isEmpty()) continue
            for (part in splitByScript(chunk)) {
                if (isCjk(part)) {
                    if (part.length == 1) out.add(part)
                    else for (j in 0 until part.length - 1) out.add(part.substring(j, j + 2))
                } else {
                    out.add(part)
                    if (part.length > 4) out.add(part.take(4))
                }
            }
        }
        return out
    }

    /** 把一段文本按「中文段 / 其它段」切开，避免中英混写时字二元跨过语言边界。 */
    private fun splitByScript(s: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var curCjk: Boolean? = null
        for (c in s) {
            val cjk = isCjkChar(c)
            if (curCjk != null && cjk != curCjk && sb.isNotEmpty()) {
                out.add(sb.toString())
                sb.setLength(0)
            }
            curCjk = cjk
            sb.append(c)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    private fun isCjkChar(c: Char): Boolean =
        Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    private fun isCjk(s: String): Boolean = s.isNotEmpty() && isCjkChar(s[0])

    /** 64 位 FNV-1a：够快、够散，且不依赖任何第三方库。 */
    private fun fnv1a(s: String): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325
        for (c in s) {
            h = h xor c.code.toLong()
            h *= 1099511628211L
        }
        return h
    }
}
