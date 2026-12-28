package com.mcp.embed
    
    import ai.onnxruntime.OnnxTensor
    import ai.onnxruntime.OrtEnvironment
    import ai.onnxruntime.OrtSession
    import java.io.File
    import java.nio.LongBuffer
    
    /**
     * 端侧文本嵌入：ONNX Runtime + 一个 BERT 家族的小模型（默认 bge-small-zh-v1.5 INT8）。
     *
     * 为什么把它做成**独立模块**（:embed）而不是塞进 :app：
     *  - ONNX Runtime 的 native 库约 18MB（arm64 的 libonnxruntime.so），谁引用谁背；
     *  - 记忆库是唯一需要它的功能，隔离成模块后将来换 / 删都有明确边界。
     *
     * 与「本机网关」的关系：这条通道**完全离线**，不需要 Ollama / LM Studio，也不需要网络权限。
     * 它解决的是纯哈希向量做不到的事：同义改写（「部署」vs「上线」）能被拉近。
     *
     * 使用约束（写在这里免得调用方踩）：
     *  - 一个进程只该有一个 [OnnxEmbedder] 实例：OrtSession 持有 native 内存，重复创建会 OOM；
     *  - 调用方必须在**后台线程**用（推理是同步 CPU 活，10~100ms/条）；
     *  - 模型文件由 [EmbeddingModelStore] 负责下载与校验，本类只管「给我文件就能算」。
     */
    class OnnxEmbedder private constructor(
        private val env: OrtEnvironment,
        private val session: OrtSession,
        private val tokenizer: BertTokenizer,
        initialDim: Int = 0,
    ) : AutoCloseable {

        /**
         * 模型输出维度。
         *
         * 用 `var + private set` 而不是构造参数直接暴露：维度是**推理一次后从实际输出校正**的，
         * 不是调用方传入的配置。构造参数只给初始值（通常 0）。
         */
        var dim: Int = initialDim
            private set
    
        /**
         * 把一条文本编码成**已 L2 归一化**的向量。
         *
         * 归一化在这里做而不是交给调用方：余弦相似度在归一化后等于点积，
         * 而记忆库的排序只看相对大小 —— 统一在出口归一，能避免「某条忘了归一」导致排行全乱。
         */
        fun embed(text: String): FloatArray {
            val encoded = tokenizer.encode(text)
            val shape = longArrayOf(1, encoded.length.toLong())
            OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(encoded.ids),
                shape,
            ).use { idsTensor ->
                OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(encoded.mask),
                    shape,
                ).use { maskTensor ->
                    // 输入名不写死：不同导出的模型叫 input_ids / attention_mask / token_type_ids 不等，
                    // 按 session 的实际输入名填，缺哪个就不传哪个（bge 系通常只要前两个）。
                    val feeds = HashMap<String, OnnxTensor>()
                    val names = session.inputNames
                    names.firstOrNull { it.contains("input_ids") }?.let { feeds[it] = idsTensor }
                    names.firstOrNull { it.contains("attention_mask") }?.let { feeds[it] = maskTensor }
                    // token_type_ids：BERT 系可选，全 0 即可；不传时多数导出版本会自动补 0。
                    val ttName = names.firstOrNull { it.contains("token_type_ids") }
                    var tt: OnnxTensor? = null
                    if (ttName != null) {
                        tt = OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(encoded.length)), shape)
                        feeds[ttName] = tt
                    }
                    try {
                        session.run(feeds).use { result ->
                            val out = result.get(0) as OnnxTensor
                            val vec = extractSentenceVector(out)
                            dim = vec.size
                            return l2Normalize(vec)
                        }
                    } finally {
                        tt?.close()
                    }
                }
            }
        }
    
        /**
         * 从模型输出里取「句向量」。
         *
         * 两种常见导出：
         *  - `last_hidden_state` [1, seq, hidden]：BERT 惯例取 **[CLS]**（第 0 个 token）；
         *  - 已做池化的 [1, hidden]：直接用。
         *
         * bge 系官方推荐对 CLS 向量再做归一化 —— 我们出口统一归一，与之一致。
         */
        private fun extractSentenceVector(out: OnnxTensor): FloatArray {
            val shape = out.info.shape
            val buf = out.floatBuffer
            val total = shape.fold(1L) { acc, v -> acc * v }.toInt()
            val floats = FloatArray(total)
            buf.rewind()
            buf.get(floats)
            return when (shape.size) {
                2 -> floats                       // [batch, hidden]
                3 -> {
                    val hidden = shape[2].toInt()
                    FloatArray(hidden) { i -> floats[i] }   // [1, seq, hidden] → CLS
                }
                else -> throw IllegalStateException("不支持的输出形状：${shape.toList()}")
            }
        }
    
        private fun l2Normalize(v: FloatArray): FloatArray {
            var n = 0.0
            for (x in v) n += x.toDouble() * x
            val norm = Math.sqrt(n)
            if (norm <= 1e-9) return v
            for (i in v.indices) v[i] = (v[i] / norm).toFloat()
            return v
        }
    
        override fun close() {
            runCatching { session.close() }
        }
    
        companion object {
            /**
             * 加载模型。
             *
             * @param modelFile      `.onnx` 文件（建议 INT8 量化版，~24MB）
             * @param tokenizerJson  `tokenizer.json`（WordPiece 词表）
             * @param threads        推理线程数：手机上 2~4 足够，给多了反而拖慢首字延迟
             */
            fun load(modelFile: File, tokenizerJson: File, threads: Int = 2): OnnxEmbedder {
                require(modelFile.exists()) { "模型文件不存在：${modelFile.absolutePath}" }
                require(tokenizerJson.exists()) { "分词器文件不存在：${tokenizerJson.absolutePath}" }
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(threads.coerceIn(1, 4))
                    // 图优化全开：INT8 量化模型在手机上靠它把算子融合掉，实测快 20~40%。
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                // ⚠️ OrtEnvironment.createSession 在 1.19 有两参/三参两个重载；
            // 显式写出 (path, options) 形式，避免 Kotlin 在可变参数版本上选错。
            val session = env.createSession(modelFile.absolutePath, opts)
                val tokenizer = BertTokenizer.fromTokenizerJson(tokenizerJson.readText())
                return OnnxEmbedder(env, session, tokenizer)
            }
        }
    }
    