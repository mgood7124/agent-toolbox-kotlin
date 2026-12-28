package com.mcp.core.memory

/**
 * 「这个名字是不是嵌入模型」的启发式。
 *
 * ⚠️ **只用于提示与排序，绝不用来做控制流决策。**
 * 历史事故：它曾被拿去做配置迁移的判据 —— 名字不像嵌入模型就把 backend 静默改回 local，
 * 于是「用户明明填了 bge-m3、只是网关没开」被默默掰成「本地」，状态行与日志从此对不上。
 * 现在它的唯一职责是：界面模型列表里把疑似嵌入模型排前面 / 过滤掉明显的对话模型。
 * 「能不能发请求」由 [com.mcp.memory.MemoryPrefs.remoteBroken] 判，
 * 「该不该发」由 [com.mcp.memory.MemoryEmbedding.embed] 判。
 *
 * 放进 :core 而不是 :app，是因为界面与工具两侧都要用同一套命名口径；
 * 它只依赖字符串，没有 Android 依赖，可以桌面单测。
 */
object EmbeddingModelHeuristic {

    /**
     * 命中即视为「可能支持嵌入」。
     *
     * 覆盖主流命名：OpenAI text-embedding-*、BGE / bge-m3、M3E、nomic-embed、
     * jina-embeddings、gte、e5、Qwen3-Embedding、text2vec 等。
     * 刻意不追求完备：这只是「默认显示哪些候选」，列表里永远保留手动输入的口子。
     */
    fun looksLikeEmbedding(id: String): Boolean {
        val n = id.lowercase()
        if (n.isBlank()) return false
        return n.contains("embed") || n.contains("bge") || n.contains("m3e") ||
            n.contains("gte") || n.contains("text2vec") || n.contains("jina") ||
            n.contains("e5-") || n.startsWith("e5") || n.contains("向量")
    }
}
