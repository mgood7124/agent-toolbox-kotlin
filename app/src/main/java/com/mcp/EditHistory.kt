package com.mcp
    
    import android.content.Context
import com.mcp.core.io.Utf8
    import java.io.File
    import java.security.MessageDigest
    import java.util.concurrent.ConcurrentHashMap
    import java.util.concurrent.atomic.AtomicLong
    
    /**
     * 文件编辑历史（**可持久化**的多级 undo + 版本可见）。
     *
     * 原来只有进程内存里的 LIFO 栈（每文件 20 层），有两个致命缺口：
     *  1. **进程一死全丢**：Agent 改坏文件、随后进程被系统杀掉 → 没有任何东西能回滚，
     *     用户只能靠 git 或手工重写（而 git 未必覆盖应用私有目录）。
     *  2. **「文件原本不存在」无法撤销**：新建文件时快照是空串，undo 写回一个 0 字节文件，
     *     垃圾留在盘上。快照必须带「原本是否存在」这个事实。
     *
     * 现在：快照落盘到 filesDir/EditHistory/<key 哈希>/，重启后仍在；
     * 每个版本一个文件，文件名带时间戳与序号；.absent 后缀表示「那时这个文件不存在」。
     *
     * 关键约束：
     *  - 快照**只针对文本**且单份上限 [MAX_SNAPSHOT_BYTES]：超限的文件不记快照
     *    （否则一次误写就能把磁盘撑爆），调用方会收到 false。
     *  - 落盘失败不抛异常：快照是**尽力而为**的保险，失败时只少一层保险，
     *    不能让「写文件」这种主操作因为快照失败而失败。
     */
    internal object EditHistory {
    
        /** 每个文件最多保留的撤销层级，超出丢弃最老快照。 */
        const val MAX_DEPTH = 20
    
        /** 单份快照的体积上限（超出不记录）。 */
        const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024
    
        /** 落盘根目录（应用内部存储，不进用户可见目录）。 */
        private const val ROOT_DIR = "EditHistory"
    
        /** 一个历史版本。 */
        data class Version(
            val file: File,
            val existed: Boolean,
            val ts: Long,
            val size: Long,
        )
    
        private val stacks = ConcurrentHashMap<String, ArrayDeque<Version>>()
        private val seq = AtomicLong(0)
    
        /**
         * 记录某文件写盘前的旧内容。
         *
         * @param existed 写盘前该文件**是否存在**（false = 这次是新建，撤销时应当删掉它）
         * @return 是否记录成功（超限 / 落盘失败 → false，主操作照常继续）
         */
        fun record(context: Context, key: String, before: String, existed: Boolean): Boolean {
            // 先按 code point 算字节数，超限直接返回 —— 旧实现先 toByteArray() 整份复制，
            // 再判断 >2MB 返回 false，大文件一次无用的等长字节数组分配。
            val beforeBytes = Utf8.byteLength(before)
            if (beforeBytes > MAX_SNAPSHOT_BYTES) return false
            val ts = System.currentTimeMillis()
            val suffix = if (existed) ".txt" else ".absent"
            val file = File(dirFor(context, key), "v" + ts + "-" + seq.incrementAndGet() + suffix)
            val ok = runCatching {
                file.parentFile?.mkdirs()
                file.bufferedWriter(Charsets.UTF_8).use { it.write(before) }
            }.isSuccess
            if (!ok) return false
            // ⚠️ 重建栈必须在 addLast 之前：进程重启后 stacks 是空的，
            //    getOrPut 建出来的新栈里只有这一次的版本 → MAX_DEPTH 的裁剪只作用在
            //    「本次进程写的」那一两个版本上，磁盘上上次进程留下的旧版本**永远不会被删**
            //    （实测：2392 个目录 357MB，只涨不删）。
            //    所以先扫盘把该 key 的现有版本装回栈里，再 addLast → 裁剪才覆盖全量。
            val stack = stacks.getOrPut(key) { rebuildStack(context, key) }
            synchronized(stack) {
                stack.addLast(Version(file, existed, ts, beforeBytes.toLong()))
                while (stack.size > MAX_DEPTH) {
                    val old = stack.removeFirst()
                    runCatching { old.file.delete() }
                }
            }
            return true
        }
    
        /**
         * 弹出 [levels] 级旧内容。
         *
         * @return (内容, 原本是否存在)；无历史时返回 null。
         *   「原本不存在」时内容为空串，调用方应当**删除**该文件而不是写回空内容。
         */
        fun pop(context: Context, key: String, levels: Int): Pair<String, Boolean>? {
            val stack = stacks[key] ?: return null
            var result: Pair<String, Boolean>? = null
            synchronized(stack) {
                if (stack.isEmpty()) return null
                repeat(minOf(levels, stack.size)) {
                    val v = stack.removeLast()
                    val text = if (v.existed) {
                        runCatching { v.file.readText(Charsets.UTF_8) }.getOrDefault("")
                    } else {
                        ""
                    }
                    result = text to v.existed
                    runCatching { v.file.delete() }
                }
            }
            return result
        }
    
        /** 剩余可撤销层级数（-1 表示无记录）。 */
        fun remaining(key: String): Int = stacks[key]?.size ?: -1
    
        /**
         * 列出某文件的历史版本（**新 → 旧**）。
         *
         * 内存索引空（进程重启后）时从磁盘重建：文件名带时间戳与序号，.absent 表示
         * 「那时文件不存在」。重建是懒的：只在真的要看历史时才扫盘。
         */
        fun versions(context: Context, key: String): List<Version> {
            val stack = stacks[key]
            if (stack != null && stack.isNotEmpty()) {
                synchronized(stack) { return stack.toList().reversed() }
            }
            return rebuildStack(context, key).toList().reversed()
        }

        /**
         * 从磁盘重建某 key 的版本栈（**旧 → 新**，与栈的 addLast 方向一致）。
         *
         * 抽出来是因为有两个调用方：
         *  - [versions]（要看历史时懒重建）；
         *  - [record]（**必须**先重建再 addLast —— 否则 MAX_DEPTH 的裁剪只作用在本次进程
         *    写的版本上，磁盘上上次进程留下的旧版本永远不会被删）。
         */
        private fun rebuildStack(context: Context, key: String): ArrayDeque<Version> {
            val dir = dirFor(context, key)
            val files = runCatching { dir.listFiles()?.toList() }.getOrNull().orEmpty()
            val list = files.mapNotNull { f ->
                val name = f.name
                if (!name.startsWith("v")) return@mapNotNull null
                val ts = name.removePrefix("v").substringBefore('-').toLongOrNull() ?: return@mapNotNull null
                val existed = !name.endsWith(".absent")
                Version(f, existed, ts, if (existed) f.length() else 0L)
            }.sortedByDescending { it.ts }
            val rebuilt = ArrayDeque<Version>()
            list.asReversed().forEach { rebuilt.addLast(it) }
            if (rebuilt.isNotEmpty()) stacks[key] = rebuilt
            return rebuilt
        }

        /**
         * 全局兜底：扫一遍 EditHistory 根目录，每个子目录只留最近 [MAX_DEPTH] 个版本。
         *
         * 为什么还需要它：上面 [record] 的「先重建再裁剪」只对**还会被再改一次**的文件生效。
         * 之前进程留下的、再也没被改过的目录永远不会走到 record → 那些旧版本还是躺在盘上
         * （实测 2392 个目录 357MB）。所以 App 启动时后台扫一次，把历史欠账清掉。
         *
         * @return 删除的文件数与字节数（日志/诊断用）
         */
        fun pruneAll(context: Context): Pair<Int, Long> {
            val root = File(context.filesDir, ROOT_DIR)
            val dirs = runCatching { root.listFiles { f -> f.isDirectory }?.toList() }.getOrNull().orEmpty()
            var deleted = 0
            var freed = 0L
            for (d in dirs) {
                val files = runCatching { d.listFiles { f -> f.isFile }?.toList() }.getOrNull().orEmpty()
                if (files.size <= MAX_DEPTH) continue
                // 按时间戳（文件名里的 v<ts>-<seq>）从旧到新排，删掉最老的
                val sorted = files.sortedBy { f ->
                    f.name.removePrefix("v").substringBefore('-').toLongOrNull() ?: Long.MAX_VALUE
                }
                val drop = sorted.size - MAX_DEPTH
                for (i in 0 until drop) {
                    val f = sorted[i]
                    val len = f.length()
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        deleted++
                        freed += len
                    }
                }
            }
            return deleted to freed
        }
    
        /**
     * 取出**指定序号**的版本（新 → 旧，1 = 最近一次修改前），并消费掉它与所有更新的版本。
     *
     * 为什么消费更新的版本：恢复到第 k 版意味着当前内容直接跳回那一刻，
     * 中间那些「更晚但已被跳过」的版本不再是合法的未来（否则再恢复一次会
     * 回到一条已经被推翻的中间态）。
     *
     * @return (内容, 原本是否存在)；序号越界时返回 null。
     */
    fun takeAt(context: Context, key: String, index: Int): Pair<String, Boolean>? {
        val stack = stacks[key] ?: return null
        synchronized(stack) {
            val n = stack.size
            if (index < 1 || index > n) return null
            val pos = n - index          // 0 = 最新
            val list = stack.toList()
            val v = list[pos]
            val text = if (v.existed) {
                runCatching { v.file.readText(Charsets.UTF_8) }.getOrDefault("")
            } else {
                ""
            }
            for (i in 0..pos) runCatching { list[i].file.delete() }
            val kept = list.subList(pos + 1, list.size)
            stack.clear()
            stack.addAll(kept)
            return text to v.existed
        }
    }

    /** 读取某版本的内容（不存在时返回空串）。 */
        fun readVersion(v: Version): String =
            if (!v.existed) "" else runCatching { v.file.readText(Charsets.UTF_8) }.getOrDefault("")
    
        /** 快照目录：按 key 哈希分桶，避免路径里的特殊字符进文件名。 */
        private fun dirFor(context: Context, key: String): File {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
            return File(File(context.filesDir, ROOT_DIR), digest)
        }
    }
    