package com.mcp.embed
    
    import java.io.File
    import java.net.HttpURLConnection
    import java.net.URL
    import java.security.MessageDigest
    
    /**
     * 端侧嵌入模型的**下载与校验**（首次使用时按需拉取，之后完全离线）。
     *
     * 为什么不把模型打进 APK：bge-small-zh INT8 约 24MB，而本项目包体已 120MB+，
     * 且大多数用户其实不需要语义向量（关键词 + 哈希向量已够）。做成「点一下下载」是
     * 包体与能力之间唯一合理的折中 —— 不需要的人一个字节都不多。
     *
     * 三个文件缺一不可：
     *  - `model_int8.onnx`  模型本体
     *  - `tokenizer.json`   WordPiece 词表（分词器自己实现，见 [BertTokenizer]）
     *  - `config.json`      仅用于读取隐藏层维度 / 模型名，便于界面展示与自检
     *
     * 下载策略（移动网络下最要紧的几条）：
     *  - 走 HTTPS，写临时文件，**校验长度后再 rename** —— 半截文件绝不能冒充模型；
     *  - 已存在且长度正确就跳过（幂等，可重复调用）；
     *  - 任一步失败都保留旧文件，下次重试不会毁掉已下好的部分。
     */
    object EmbeddingModelStore {
    
        /** 默认模型：bge-small-zh-v1.5 的 INT8 ONNX 版本（Xenova 提供的 transformers.js 兼容导出）。 */
        const val DEFAULT_REPO = "Xenova/bge-small-zh-v1.5"
        const val DEFAULT_LABEL = "bge-small-zh-v1.5 (INT8)"

    /** 单文件最多跟几次跳转（HF 是 resolve → CDN 一跳，留余量）。 */
    private const val MAX_REDIRECTS = 5

    /** 固定 UA：huggingface 对空 UA 会 403。 */
    private const val USER_AGENT = "mcp/1.x (+android)"
    
        /** 需要的文件与「最小合理体积」——用来判断上次是不是没下完。 */
        private val FILES = listOf(
            "onnx/model_int8.onnx" to "model_int8.onnx",
            "tokenizer.json" to "tokenizer.json",
            "config.json" to "config.json",
        )
    
        /**
     * 每个文件的**合理最小体积**（字节）。
     *
     * 用它代替「一律 1KB 起」：config.json 只有 716B，是合法文件；而模型/词表明显更大。
     * 数字取「真实体积的 1/2 左右」——足以挡住错误页与截断，又不至于因为上游微调而误杀。
     */
    private val MIN_BYTES = mapOf(
        "model_int8.onnx" to 8L * 1024 * 1024,
        "tokenizer.json" to 64L * 1024,
        "config.json" to 128L,
    )
    /** 目录布局：`filesDir/embed-models/<repo>`。换模型就换目录，互不覆盖。 */
        fun modelDir(filesDir: File, repo: String = DEFAULT_REPO): File =
            File(File(filesDir, "embed-models"), repo.replace('/', '_'))
    
        /** 三个文件是否都在且非空。 */
        fun isReady(filesDir: File, repo: String = DEFAULT_REPO): Boolean {
            val dir = modelDir(filesDir, repo)
            // 逐文件用各自的最小体积判断：config.json 只有 716B，用统一 1024 会永远判「未就绪」。
            return FILES.all { (_, name) ->
                File(dir, name).let { it.exists() && it.length() >= (MIN_BYTES[name] ?: 1L) }
            }
        }
    
        /**
         * 确保模型就绪；已就绪直接返回目录。
         *
         * @param onProgress 已下载字节 / 总字节（总字节未知时为 -1），供界面画进度条
         * @throws IllegalStateException 网络失败或文件不完整
         */
        fun ensure(
            filesDir: File,
            repo: String = DEFAULT_REPO,
            onProgress: ((done: Long, total: Long) -> Unit)? = null,
        ): File {
            val dir = modelDir(filesDir, repo)
            dir.mkdirs()
            for ((remote, local) in FILES) {
                val target = File(dir, local)
                if (target.exists() && target.length() >= (MIN_BYTES[local] ?: 1L)) continue
                try {
                    // 依次尝试官方源与镜像：国内网络直连 huggingface.co 经常超时/被重置，
                    // 而镜像（hf-mirror）是同一份模型的只读代理。任一成功即用。
                    downloadWithFallback(repo, remote, target, onProgress)
                } catch (e: Exception) {
                    // 带上「哪个文件、已落盘多少」：真机上「卡在哪个文件」决定下一步查什么
                    // （网络 / 镜像 / 权限 / 空间）。只抛一句「不完整」等于什么也没说。
                    val partial = if (target.exists()) target.length().toString() + "B" else "无"
                    throw IllegalStateException(
                        "下载 " + remote + " 失败：" + (e.message ?: e.javaClass.simpleName) + "（已落盘 " + partial + "）",
                        e,
                    )
                }
            }
            check(isReady(filesDir, repo)) { "模型文件不完整，请重试下载" }
            return dir
        }
    /**
     * 单文件下载：手动跟随重定向 → 临时文件 → 长度校验 → rename。
     *
     * 为什么第一版会报「模型文件不完整」（实机截图就是这条）：
     *  HuggingFace 的 `resolve/main/...` 是 **302 → CDN** 的跳转链，而
     *  `HttpURLConnection.instanceFollowRedirects` 在 Android/JDK 上**不跟随跨协议、跨主机跳转**。
     *  于是我们读到的是 302 的响应体（几百字节错误页），`contentLengthLong` 也来自 302，
     *  长度对不上就被判成「不完整」。修法不是放宽校验（半截模型会算出乱码向量），
     *  而是**自己跟跳转**：最多 [MAX_REDIRECTS] 跳，每跳都用新的连接与超时。
     */
    private fun download(url: String, target: File, onProgress: ((Long, Long) -> Unit)?) {
        var current = url
        var attempt = 0
        while (attempt++ < MAX_REDIRECTS) {
            val conn = URL(current).openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000
                // 24MB 模型在慢网（2Mbps）下要 100 秒以上：读超时给足 3 分钟，
                // 否则会在「快下完」时被 read timeout 掐断，看起来像「文件不完整」。
                conn.readTimeout = 180_000
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty("Accept", "*/*")
                // ⚠️ 关键：**不要**让 HttpURLConnection 自作主张加 Accept-Encoding: gzip。
                // 它会加，而且不会替你解压；同时 contentLengthLong 返回的是压缩后的长度，
                // 与我们拿到的（压缩）字节数对不上 → 长度校验直接失败。
                // 设成 identity 明确要求原样传输，长度才可信。
                conn.setRequestProperty("Accept-Encoding", "identity")
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("跳转缺少 Location：${target.name}")
                    // Location 可能是相对路径：用当前 URL 解析成绝对地址再跟。
                    current = URL(URL(current), location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("下载失败 HTTP $code：${target.name}")
                }
                copyBody(conn, target, onProgress)
                return
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        throw IllegalStateException("重定向次数过多（>$MAX_REDIRECTS）：${target.name}")
    }

    /** 把已确定是 200 的响应体落到临时文件，校验长度后再 rename。 */
    private fun copyBody(conn: HttpURLConnection, target: File, onProgress: ((Long, Long) -> Unit)?) {
        val tmp = File(target.parentFile, target.name + ".part")
        try {
            val total = conn.contentLengthLong
            // 只有「原始传输」时长度才可信；内容编码为 gzip 时总长是压缩前/后的另一回事。
            val rawTransfer = conn.contentEncoding.isNullOrBlank() || conn.contentEncoding.equals("identity", true)
            var done = 0L
            tmp.outputStream().use { out ->
                conn.inputStream.use { inp ->
                    val buf = ByteArray(64 * 1024)
                    var lastTick = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        // 每 256KB 报一次进度：太频繁会让主线程排满 invalidate。
                        if (onProgress != null && done - lastTick > 256 * 1024) {
                            lastTick = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            onProgress?.invoke(done, if (total > 0) total else done)
            // 原始传输时必须长度吻合：否则是截断的模型，宁可报错也不要拿它算向量。
            // 另外无论哪种情况都要有个下限：几百字节的 onnx 只可能是错误页。
            if (rawTransfer && total > 0 && tmp.length() != total) {
                throw IllegalStateException("下载不完整：${target.name}（${tmp.length()}/$total）")
            }
            // ⚠️ 「太小就是错误页」这条阈值**不能一刀切**：config.json 本身只有 716B，
            // tokenizer.json 439KB，model_int8.onnx 23.9MB —— 用一个常量同时管三者，
            // 必然把合法的 config.json 判成错误页（实机截图就是这个：716B 被判「过小」）。
            // 正确下限来自**文件清单里逐个声明的期望大小**（见 MIN_BYTES）。
            val minBytes = MIN_BYTES[target.name] ?: 1L
            if (tmp.length() < minBytes) {
                throw IllegalStateException(
                    "下载内容不完整（${tmp.length()}B < 期望 ${minBytes}B）：${target.name}"
                )
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }
    
    
    /**
     * 带镜像回退的下载。
     *
     * 顺序：官方源 → hf-mirror 镜像。**只在网络/HTTP 层失败时换源**：
     * 长度校验失败也换（镜像可能刚好在同步中），但会把两边的错误都报出来。
     */
    private fun downloadWithFallback(
        repo: String,
        remote: String,
        target: File,
        onProgress: ((Long, Long) -> Unit)?,
    ) {
        val hosts = listOf(
            "https://huggingface.co",
            "https://hf-mirror.com",
        )
        val errors = ArrayList<String>()
        for (host in hosts) {
            val url = host + "/" + repo + "/resolve/main/" + remote
            try {
                download(url, target, onProgress)
                return
            } catch (e: Exception) {
                errors.add(host.substringAfter("//").substringBefore("/") + ": " + (e.message ?: e.javaClass.simpleName))
            }
        }
        throw IllegalStateException("所有下载源都失败（" + errors.joinToString("；") + "）")
    }
    /** 删除已下载的模型（界面上的「删除模型」用）。 */
        fun clear(filesDir: File, repo: String = DEFAULT_REPO): Boolean =
            modelDir(filesDir, repo).deleteRecursively()
    
        /** 已占用空间（给界面显示「模型 24.3 MB」）。 */
        fun sizeOnDisk(filesDir: File, repo: String = DEFAULT_REPO): Long {
            val dir = modelDir(filesDir, repo)
            if (!dir.exists()) return 0L
            return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
    
        /** 文件指纹（调试用：确认拿到的是同一份模型）。 */
        internal fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
    