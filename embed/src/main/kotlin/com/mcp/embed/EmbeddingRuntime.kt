package com.mcp.embed
    
    import kotlinx.coroutines.Dispatchers
    import kotlinx.coroutines.sync.Mutex
    import kotlinx.coroutines.sync.withLock
    import kotlinx.coroutines.withContext
    import java.io.File
    
    /**
     * 进程级嵌入运行时：**一个模型一份会话**，全局单例。
     *
     * 三条硬约束，都来自实机能踩到的坑：
     *  1. OrtSession 持有 native 内存，**重复创建会 OOM** —— 所以这里做单例 + 互斥加载；
     *  2. 推理是同步 CPU 活（10~100ms/条），必须在 [Dispatchers.Default] 上跑，不能占主线程；
     *  3. 模型可能还没下载，也可能下载到一半 —— 加载失败要能**退化**（调用方回落到哈希向量），
     *     而不是让整条记忆链路崩掉。
     *
     * 与 [EmbeddingModelStore] 的分工：Store 管「文件在不在」，这里管「会话建没建」。
     */
    object EmbeddingRuntime {
    
        private val lock = Mutex()
    
        @Volatile
        private var embedder: OnnxEmbedder? = null
    
        @Volatile
        private var loadedKey: String? = null
    
        /** 当前是否已加载可用模型。 */
        val isReady: Boolean get() = embedder != null
    
        /** 已加载模型的输出维度（未加载为 0）。 */
        val dim: Int get() = embedder?.dim ?: 0
    
        /**
         * 确保模型已加载。
         *
         * @return 加载好的运行时；模型文件缺失时返回 null（**不抛异常**：调用方据此降级）
         */
        suspend fun ensureLoaded(
            filesDir: File,
            repo: String = EmbeddingModelStore.DEFAULT_REPO,
            threads: Int = 2,
        ): OnnxEmbedder? = lock.withLock {
            embedder?.let { return@withLock it }
            if (!EmbeddingModelStore.isReady(filesDir, repo)) return@withLock null
            return@withLock withContext(Dispatchers.Default) {
                val dir = EmbeddingModelStore.modelDir(filesDir, repo)
                val created = runCatching {
                    OnnxEmbedder.load(
                        modelFile = File(dir, "model_int8.onnx"),
                        tokenizerJson = File(dir, "tokenizer.json"),
                        threads = threads,
                    )
                }.getOrNull()
                embedder = created
                loadedKey = repo
                // 先跑一次 dummy 推理把维度探出来：某些导出版本的输出形状要实际跑才算得准，
                // 而 dim 是向量池名的一部分（换维度=换池），必须尽早确定。
                created?.let { runCatching { it.embed("维度探测") } }
                created
            }
        }
    
        /**
         * 批量嵌入。模型不可用时**返回 null**，由调用方决定降级策略。
         *
         * @param onItem 每条算完回调一次（界面可以画进度）
         */
        suspend fun embedAll(
            filesDir: File,
            texts: List<String>,
            repo: String = EmbeddingModelStore.DEFAULT_REPO,
            onItem: ((Int) -> Unit)? = null,
        ): List<FloatArray>? {
            val e = ensureLoaded(filesDir, repo) ?: return null
            return withContext(Dispatchers.Default) {
                val out = ArrayList<FloatArray>(texts.size)
                for ((i, t) in texts.withIndex()) {
                    out.add(e.embed(t))
                    onItem?.invoke(i)
                }
                out
            }
        }
    
        /** 单条嵌入（查询用）。模型不可用返回 null。 */
        suspend fun embed(
            filesDir: File,
            text: String,
            repo: String = EmbeddingModelStore.DEFAULT_REPO,
        ): FloatArray? = embedAll(filesDir, listOf(text), repo)?.firstOrNull()
    
        /** 卸载模型（换模型 / 释放内存时调用）。 */
        suspend fun unload() = lock.withLock {
            embedder?.close()
            embedder = null
            loadedKey = null
        }
    
        /** 已加载的是哪个仓库（调试 / 界面展示用）。 */
        fun loadedRepo(): String? = loadedKey
    }
    