package com.mcp
    
    import android.content.ClipData
    import android.content.ClipboardManager
    import android.content.Context
    import android.provider.OpenableColumns
    import com.mcp.core.chat.ChatSession
    import com.mcp.core.chat.SessionMarkdown
    import com.mcp.data.LocalStore
    import java.io.File
    import java.io.InputStream
    import java.text.SimpleDateFormat
    import java.util.Date
    import java.util.Locale
    
    /**
     * 会话导出 / 导入的落地实现（写文件、读 SAF uri、剪贴板）。
     *
     * 与 [com.mcp.core.chat.SessionMarkdown] 的分工：那边是**纯逻辑**的编解码（可单测），
     * 这边只做 IO 与系统交互。分开的理由同项目惯例：协议/格式逻辑必须能脱离 Android 测。
     */
    object SessionTransfer {
    
        /** 导出结果：文件路径 + 是否成功复制到剪贴板。 */
        data class ExportResult(val file: File, val copiedToClipboard: Boolean)
    
        /**
         * 导出会话为 Markdown 文件。
         *
         * 落盘位置：应用专属外部目录 Android/data/<包>/files/exports/
         * （用户可用文件管理器访问，不需要任何存储权限）。
         *
         * @return 导出结果；会话为空时返回 null。
         */
        fun exportSession(ctx: Context, session: ChatSession, tag: String): ExportResult? {
            val msgs = runCatching { LocalStore.loadMessages(ctx, tag, session.id) }
                .onFailure { LogStore.w("SESS", "导出会话读历史失败 session=" + session.id + ": " + it.message) }
                .getOrDefault(emptyList())
            if (msgs.isEmpty()) return null
    
            val now = Date()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(now)
            val dir = File(ctx.getExternalFilesDir(null), "exports")
            if (!dir.exists()) dir.mkdirs()
            val safeId = session.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val file = File(dir, safeId + "-" + stamp + ".md")
            // 流式写文件：旧实现先 SessionMarkdown.encode 出整份 String，再 writeText
            // （toByteArray 又复制一份），然后才复制到剪贴板。大导出峰值至少三份。
            file.bufferedWriter(Charsets.UTF_8).use { w ->
                SessionMarkdown.encodeTo(
                    w,
                    title = session.title,
                    sessionId = session.id,
                    backend = tag,
                    messages = msgs,
                    exportedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(now),
                )
            }
    
            // 复制到剪贴板：Android 13+ 系统自带「已复制」提示，用户能立刻粘贴给同事。
            // 剪贴板 API 必须持有完整文本，这里只保留这一份 String（不再同时持有 encode 的 String + byte[]）。
            val copied = runCatching {
                val md = file.readText(Charsets.UTF_8)
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("会话导出", md))
                true
            }.getOrDefault(false)
            LogStore.i("SESS", "导出会话 session=" + session.id + " → " + file.absolutePath + " (" + msgs.size + " 条)")
            return ExportResult(file, copied)
        }
    
        /**
         * 读取用户选中的导出文件内容。
         *
         * @return 文件文本；读不出内容时返回 null。
         */
        fun readImportedText(ctx: Context, uri: android.net.Uri): String? = runCatching {
            ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.onFailure { LogStore.w("SESS", "导入读取失败: " + it.message) }.getOrNull()
    
        /**
         * 解析导出文件。
         *
         * @return 解析结果；不是本工具导出的文件时返回 null（调用方提示「这不是会话导出文件」）。
         */
        fun parseImported(text: String): SessionMarkdown.Parsed? = SessionMarkdown.decode(text)

        /**
         * 导入进度：已读字节 / 总字节。
         *
         * @property readBytes 已从文件读出的字节数。
         * @property totalBytes 文件总字节数；provider 不给准确值时是 -1（UI 退化成不确定进度）。
         */
        data class ImportProgress(val readBytes: Long, val totalBytes: Long)

        /**
         * 流式读取并解析导出文件。
         *
         * 它与 [readImportedText] + [parseImported] 的区别，也是「导入大文件黑屏」的根治点：
         *  - 不再 `readText()` 把整份文件读成一个 String；
         *  - 解码侧不再做全文副本（见 SessionMarkdown.decodeLines 的注释）；
         *  - 边读边解析，内存峰值 ≈ 单条消息正文 + 一个读缓冲，与文件总大小基本无关；
         *  - 每读若干行回调一次进度，UI 能显示「已读 12.3MB / 48.0MB」而不是假死。
         *
         * **必须在后台线程调用**：解析是 IO + CPU 混合活，放主线程同样会卡死界面，
         * 这里的流式化只解决「内存峰值」，线程切换由调用方负责。
         *
         * @param onProgress 进度回调（在调用线程触发；要在主线程刷 UI 需自行切线程）。
         * @return 解析结果；读不出内容或不是本工具导出的文件时返回 null。
         */
        fun parseImportedStream(
            ctx: Context,
            uri: android.net.Uri,
            onProgress: ((ImportProgress) -> Unit)? = null,
        ): SessionMarkdown.Parsed? = runCatching {
            val total = querySize(ctx, uri)
            ctx.contentResolver.openInputStream(uri)?.use { raw ->
                val counting = CountingInputStream(raw)
                counting.bufferedReader(Charsets.UTF_8).use { reader ->
                    SessionMarkdown.decodeStream(reader) { _, _ ->
                        onProgress?.invoke(ImportProgress(counting.count, total))
                    }
                }
            }
        }.onFailure { LogStore.w("SESS", "导入解析失败: " + it.message) }.getOrNull()

        /**
         * 查询待导入文件的字节数；拿不到时为 -1。
         *
         * 只用于**显示进度**，不做准入判断：SAF provider 可能返回 null / -1 / 虚假值，
         * 拿它当硬闸会把正常文件误拒（准入策略是另一回事，见导入入口的上限校验）。
         */
        fun querySize(ctx: Context, uri: android.net.Uri): Long = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
        }.getOrDefault(-1L)

        /** 计数输入流：只为把「已读字节」喂给进度回调，自身不做任何缓冲。 */
        private class CountingInputStream(private val inner: InputStream) : InputStream() {
            var count: Long = 0L
                private set

            override fun read(): Int {
                val b = inner.read()
                if (b >= 0) count++
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = inner.read(b, off, len)
                if (n > 0) count += n
                return n
            }

            override fun available(): Int = inner.available()

            override fun close() {
                inner.close()
            }
        }
    }
    