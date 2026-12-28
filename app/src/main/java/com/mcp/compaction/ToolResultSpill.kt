package com.mcp.compaction

import com.mcp.core.io.Utf8

import android.content.Context
import com.mcp.LogStore
import com.mcp.core.llm.BackendType
import com.mcp.data.LocalStore
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * 工具结果 spill 落盘（对齐 deepseek-harness `spill-policy`）。
 *
 * **两档**（按 UTF-8 字节计），边界是 [PREVIEW_AFTER_BYTES]：
 *  - `≤ PREVIEW_AFTER_BYTES`（512 KiB）：**原样内联，不落盘、不改写正文**。
 *    一次性工具输出（读文件 / 列目录 / 跑命令 / 抓网页）绝大多数落在这档——
 *    它们正是模型当下要用的东西，换成预览只会让它多跑一轮 read_file。
 *  - `> PREVIEW_AFTER_BYTES`：把**完整文本**写入会话作用域的 spill 目录
 *    （`<filesDir>/spill/<sessionId>/`），喂给模型的正文替换为「头/尾预览 + 定位符 + 取回指引」，
 *    避免一条巨型输出把上下文撑爆、也避免 B4 硬剪掉仍有价值的细节。
 *
 * 两档之外没有中间档：不存在「落盘但全文内联」的状态。
 * [MAX_INLINE_BYTES] 与 [PREVIEW_AFTER_BYTES] 当前同值，名字不同是因为语义不同
 * （前者「多小算不值得折腾」、后者「多大才允许改写正文」），将来可分别调整。
 *
 * 设计取舍（与 dsh 一致）：
 *  - **best-effort**：无 session 归属、无存储后端、写盘失败时一律**保留原样**，绝不把成功的工具调用
 *    变成错误，也不隐藏原始内容（dsh：spill failure must NEVER turn a successful call into an isError）。
 *  - **跳过 read 类工具**（[SKIP_TOOLS]）以避免「read → spill → 再 read」死循环（dsh 同样跳过
 *    `read` 的模型面分支——它正是产生巨大日志的工具）。
 *  - **仅处理纯文本结果**；非文本（图片 / 二进制）不 spill。
 *  - 预览按 **UTF-8 字节**预算切分（头/尾各约一半），绝不切断增补平面字符的代理对。
 *  - **落盘不是无界的**：单会话总量受 [MAX_SESSION_SPILL_BYTES] 约束，超出按最旧写入优先淘汰；
 *    文件另有 [SPILL_TTL_MS] 保留期；会话已不存在的目录按孤儿回收。
 *    语义对齐上游 dsh `spill-local/cleanup.ts`（只删过期普通文件、剪掉空 session 目录）。
 */
object ToolResultSpill {

    /**
     * 单条工具结果「原样内联」的上限（UTF-8 字节）。≤ 此值的结果连磁盘都不碰。
     *
     * 取值：512 KiB。原来的 8 KiB 会让一次普通的 read_file / 列目录结果被替换成
     * 「头尾预览」，模型必须再 read 一次才能干活——用户看到的就是「工具结果被省略了」。
     * 一次性工具输出绝大多数落在 512 KiB 以内，这个值把它们全部覆盖。
     */
    const val MAX_INLINE_BYTES = 524_288

    /**
     * 切成「头尾预览 + 定位符」的阈值（UTF-8 字节）。超过它就必须 read_file 取回。
     *
     * 与 [MAX_INLINE_BYTES] 同名同值但语义不同：前者是「多小算不值得折腾」，
     * 后者是「多大才允许改写正文」。现在恰好相等——即只有超过 512 KiB 才切预览；
     * 将来若只想放宽其中一条，不必连带改另一条。
     */
    const val PREVIEW_AFTER_BYTES = 524_288

    /** 头尾预览实际内联的字节预算（合计，头尾各占一半）。 */
    private const val PREVIEW_BUDGET_BYTES = 8_192

    /** 预览在头/尾之间的字节分配（与 dsh TextRetainer headTail 一致：各占一半）。 */
    private const val HEAD_RATIO = 0.5

    /** 跳过 spill 的工具名（小写），避免读类工具触发 read→spill→read 循环。 */
    private val SKIP_TOOLS = setOf("read", "read_file", "readfile", "cat", "type", "read_text")

    /** spill 结果：替换后的模型面内容 + 是否真的发生了落盘。 */
    data class Result(val content: String, val spilled: Boolean)

    /**
     * 若 [rawContent] 超过上限则 spill，否则原样返回。
     *
     * @param context   用于定位会话作用域 spill 目录（[Context.getFilesDir]）。
     * @param sessionId 归属会话 id（spill 目录按会话隔离，便于整会话清理）。
     * @param callId    工具调用 id（用作落盘文件名，便于与 tool_call_id 对应）。
     * @param toolName  工具名（命中 [SKIP_TOOLS] 则跳过 spill）。
     * @param rawContent 工具返回的纯文本结果（UTF-8）。
     */
    fun maybeSpill(
        context: Context,
        sessionId: String,
        callId: String,
        toolName: String,
        rawContent: String
    ): Result {
        if (rawContent.isEmpty()) return Result(rawContent, false)
        if (SKIP_TOOLS.contains(toolName.lowercase())) return Result(rawContent, false)
        val size = utf8Length(rawContent)
        if (size <= PREVIEW_AFTER_BYTES) return Result(rawContent, false)

        val dir = spillDir(context, sessionId)
        val file = File(dir, "${safeName(callId)}.txt")
        return try {
            dir.mkdirs()
            // 流式写盘：writeText() 会先 toByteArray 出一份等长字节数组（几十 MB 的瞬时峰值）。
            file.bufferedWriter(UTF8).use { it.write(rawContent) }
            // 落盘后立刻按配额淘汰旧文件：spill 只在会话被删除时才清空，不设上限会无界增长。
            // 保留本次新写的文件：它单独就超限时也不删，否则正文里的定位符会指向已删除的文件。
            val evicted = enforceQuota(dir, MAX_SESSION_SPILL_BYTES, keep = file)
            if (evicted.filesRemoved > 0) {
                LogStore.i("SPILL", "会话 spill 超配额，淘汰最旧 ${evicted.filesRemoved} 个文件，释放 ${evicted.bytesRemoved / 1024} KB")
            }
            Result(modelPreview(rawContent, size, file), true)
        } catch (e: Exception) {
            // best-effort：写盘失败保留原样（绝不丢失/报错工具结果）
            LogStore.w("SPILL", "工具结果落盘失败（${toolName} $callId），保留内联：${e.message}")
            Result(rawContent, false)
        }
    }

    /** 首次发送和重建共用相同的 8 KiB 预览和定位符。 */
    internal fun modelPreview(raw: String, size: Int, file: File): String {
        val preview = previewContent(raw, PREVIEW_BUDGET_BYTES)
        val locator = "spill/${file.parentFile!!.name}/${file.name}"
        val notice = "(已省略约 ${size - utf8Length(preview)} 字节。完整结果已存盘（相对路径：$locator；" +
            "绝对路径：${file.absolutePath}）。如需查看，请用 read_file 打开该相对路径取回全文，或先摘要关键部分再继续。"
        return "$preview\n$notice"
    }

    /**
     * 历史重放时，直接从 spill 文件按与 [modelPreview] 相同算法重建预览。
     *
     * 为什么需要：`seedOpenAIMessages` 从历史引用还原原文有内存上限，超大结果
     * 被上限截断后内容会与 live 发送的预览不一致，重启/编辑重发后的前缀就会在
     * 这条 tool 消息处断裂。spill 文件里是完整的原始正文，且只在原文超过
     * [PREVIEW_AFTER_BYTES] 时存在；直接读头尾各 4 KiB 就能得到与 live 逐字节
     * 相同的预览，完全不需要把整份大结果读进内存。
     *
     * @return 预览正文；不适用（工具跳过 / 无文件 / 未超阈值）返回 null，调用方
     *   继续走历史引用还原 + [replayContent] 的旧路径。
     */
    fun replayPreviewFromFile(
        filesDir: File,
        sessionId: String,
        callId: String,
        toolName: String,
    ): String? {
        if (toolName.lowercase() in SKIP_TOOLS) return null
        val file = File(filesDir, "spill/${safeName(sessionId)}/${safeName(callId)}.txt")
        return try {
            if (!file.isFile) return null
            val size = file.length()
            if (size <= PREVIEW_AFTER_BYTES) return null
            val headBudget = (PREVIEW_BUDGET_BYTES * HEAD_RATIO).toInt().coerceAtLeast(1)
            val tailBudget = (PREVIEW_BUDGET_BYTES - headBudget).coerceAtLeast(1)
            val head = readHeadUtf8(file, headBudget)
            val tail = readTailUtf8(file, tailBudget)
            val omitted = size - utf8Length(head) - utf8Length(tail)
            val locator = "spill/${file.parentFile!!.name}/${file.name}"
            val preview = "$head\n…[已省略约 $omitted 字节]…\n$tail"
            val notice = "(已省略约 ${size - utf8Length(preview)} 字节。完整结果已存盘（相对路径：$locator；" +
                "绝对路径：${file.absolutePath}）。如需查看，请用 read_file 打开该相对路径取回全文，或先摘要关键部分再继续。"
            "$preview\n$notice"
        } catch (_: IOException) { null }
          catch (_: SecurityException) { null }
    }

    /** 读文件开头最多 [maxBytes] 字节，丢弃末尾不完整的 UTF-8 序列。 */
    private fun readHeadUtf8(file: File, maxBytes: Int): String {
        val length = minOf(file.length(), maxBytes.toLong()).toInt()
        if (length <= 0) return ""
        val buf = ByteArray(length)
        RandomAccessFile(file, "r").use { it.readFully(buf) }
        var end = length
        var i = end - 1
        while (i >= 0 && (buf[i].toInt() and 0xC0) == 0x80) i--
        if (i >= 0) {
            val seq = utf8SeqLen(buf[i].toInt() and 0xff)
            if (i + seq > end) end = i
        }
        return String(buf, 0, end, Charsets.UTF_8)
    }

    /** 读文件末尾最多 [maxBytes] 字节，丢弃开头不完整的 UTF-8 序列。 */
    private fun readTailUtf8(file: File, maxBytes: Int): String {
        val size = file.length()
        val start = maxOf(0L, size - maxBytes)
        val length = (size - start).toInt()
        if (length <= 0) return ""
        val buf = ByteArray(length)
        RandomAccessFile(file, "r").use {
            it.seek(start)
            it.readFully(buf)
        }
        var begin = 0
        while (begin < length && (buf[begin].toInt() and 0xC0) == 0x80) begin++
        return String(buf, begin, length - begin, Charsets.UTF_8)
    }

    private fun utf8SeqLen(lead: Int): Int = when {
        lead < 0x80 -> 1
        lead and 0xE0 == 0xC0 -> 2
        lead and 0xF0 == 0xE0 -> 3
        lead and 0xF8 == 0xF0 -> 4
        else -> 1
    }

    /** 历史重放只读。过期、同名覆盖或读失败都回退到已有原文，不能发出失效定位符。 */
    fun replayContent(filesDir: File, sessionId: String, callId: String, toolName: String, raw: String): String {
        // 每个 UTF-16 码元最多占 3 个 UTF-8 字节，短结果不分配字节数组也不碰磁盘。
        if (raw.length <= PREVIEW_AFTER_BYTES / 3 || toolName.lowercase() in SKIP_TOOLS) return raw
        val file = File(filesDir, "spill/${safeName(sessionId)}/${safeName(callId)}.txt")
        return try {
            if (!file.isFile || file.length() <= PREVIEW_AFTER_BYTES) return raw
            file.bufferedReader(UTF8).use { input ->
                val buf = CharArray(8192)
                var offset = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > raw.length - offset) return raw
                    for (i in 0 until n) if (buf[i] != raw[offset + i]) return raw
                    offset += n
                }
                if (offset != raw.length) return raw
            }
            val size = utf8Length(raw)
            if (size > PREVIEW_AFTER_BYTES && file.length() == size.toLong()) modelPreview(raw, size, file) else raw
        } catch (_: java.io.IOException) { raw }
          catch (_: SecurityException) { raw }
    }

    /** 会话作用域 spill 根目录。 */
    fun spillDir(context: Context, sessionId: String): File =
        File(context.filesDir, "spill").resolve(safeName(sessionId))

    /** 整会话清理（切换/删除会话时调用，避免 spill 文件无限堆积）。 */
    fun clearSession(context: Context, sessionId: String) {
        runCatching { spillDir(context, sessionId).deleteRecursively() }
    }

    /**
     * 单会话 spill 总量上限（2 GiB）。超限时按最旧写入优先淘汰，保证目录不超上限。
     *
     * 为什么从 64 MiB... 提到 2 GiB：触发落盘的门槛是 [PREVIEW_AFTER_BYTES] = 512 KiB，
     * 单个文件就可能吃掉旧上限的 1/128，几份大日志就会把**最近写入**的文件挤掉，
     * 于是正文里的定位符指向已删除文件——比不落盘更糟（模型按定位符去 read 会报不存在）。
     * 2 GiB 的依据：一次会话里不该有几百份可回取的巨量输出，同时仍把磁盘占用关在上限内。
     * 真正的回收靠 [SPILL_TTL_MS] 与 [sweepSpill]，配额只是最后一道闸。
     */
    const val MAX_SESSION_SPILL_BYTES = 2L * 1024 * 1024 * 1024

    /**
     * spill 文件保留期（7 天）。
     *
     * 口径与 StorageJanitor 其它目录一致：宁可多留几天，也不要删掉模型还可能用 read_file 取回的正文。
     */
    const val SPILL_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * 孤儿会话目录的宽限期：目录在最近这段时间内被改动过就不回收。
     *
     * 为什么需要：会话刚被删、列表文件尚未刷新时，目录会短暂「查不到」，
     * 立刻回收会误删正在用着的 spill 正文。
     */
    const val ORPHAN_GRACE_MS = 60L * 60 * 1000

    /** 清扫统计：删除的文件数、释放的字节数、删除的目录数。 */
    data class SweepStats(val filesRemoved: Int, val bytesRemoved: Long, val dirsRemoved: Int)

    /**
     * 清扫 spill 根目录：孤儿会话目录回收 → TTL 过期删除 → 单会话配额淘汰 → 空目录剪除。
     *
     * 语义对齐上游 dsh `spill-local/cleanup.ts`（只删过期普通文件、剪掉空 session 目录）；
     * 本仓额外加了两道闸——单会话配额与「会话已不存在」的孤儿目录回收。
     *
     * @param root spill 根目录（`<filesDir>/spill`）。
     * @param nowMs 当前时间（注入以便测试）。
     * @param ttlMs 文件保留期。
     * @param maxBytes 单会话 spill 总量上限。
     * @param sessionExists 判定「该 spill 目录所属会话是否仍存在」的回调（参数是 spill 目录名）；
     *   **null 表示判定不可信**，此时不做孤儿回收（宁可留垃圾也不误删正在用着的正文）。
     */
    fun sweepSpill(
        root: File,
        nowMs: Long,
        ttlMs: Long = SPILL_TTL_MS,
        maxBytes: Long = MAX_SESSION_SPILL_BYTES,
        sessionExists: ((String) -> Boolean)? = null
    ): SweepStats {
        var files = 0
        var bytes = 0L
        var dirs = 0
        val children = root.listFiles() ?: return SweepStats(0, 0L, 0)
        for (dir in children) {
            if (!dir.isDirectory) continue
            if (sessionExists != null && isOrphan(dir, nowMs, sessionExists)) {
                // 先量后删：目录删掉后就数不出文件数与字节数了
                val size = sizeOf(dir)
                val n = countFiles(dir)
                if (runCatching { dir.deleteRecursively() }.getOrDefault(false)) {
                    files += n
                    bytes += size
                    dirs++
                }
                continue
            }
            val r = sweepSessionDir(dir, nowMs, ttlMs, maxBytes)
            files += r.filesRemoved
            bytes += r.bytesRemoved
            // 清空后的会话目录没有保留价值（上游 cleanup.ts 同样剪除空 session 目录）
            if (dir.listFiles()?.isEmpty() == true && runCatching { dir.delete() }.getOrDefault(false)) dirs++
        }
        return SweepStats(files, bytes, dirs)
    }

    /**
     * 清扫单个会话目录：先删 TTL 过期的文件，再按配额淘汰最旧文件。
     *
     * @param dir 会话作用域的 spill 目录。
     * @param nowMs 当前时间（注入以便测试）。
     * @param ttlMs 文件保留期。
     * @param maxBytes 该会话 spill 总量上限。
     */
    fun sweepSessionDir(
        dir: File,
        nowMs: Long,
        ttlMs: Long = SPILL_TTL_MS,
        maxBytes: Long = MAX_SESSION_SPILL_BYTES
    ): SweepStats {
        var files = 0
        var bytes = 0L
        val cutoff = nowMs - ttlMs
        // TTL：只删普通文件；mtime 严格早于 cutoff 才过期（边界上的留着）
        dir.listFiles()?.filter { it.isFile }?.forEach { f ->
            if (f.lastModified() >= cutoff) return@forEach
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                files++
                bytes += len
            }
        }
        val q = enforceQuota(dir, maxBytes)
        return SweepStats(files + q.filesRemoved, bytes + q.bytesRemoved, 0)
    }

    /**
     * 配额淘汰：目录内文件总量超过 [maxBytes] 时，按**最旧写入优先**删除，直到不超上限。
     *
     * @param keep 保留文件（通常是刚写入的那个）：即使其它文件全删完仍超限也不删它，
     *   否则模型正文里的定位符会指向一个已被删除的文件。
     */
    fun enforceQuota(dir: File, maxBytes: Long, keep: File? = null): SweepStats {
        val files = dir.listFiles()?.filter { it.isFile } ?: return SweepStats(0, 0L, 0)
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return SweepStats(0, 0L, 0)
        var removed = 0
        var bytes = 0L
        // mtime 相同则按文件名排序，保证淘汰顺序稳定可测
        val ordered = files.sortedWith(compareBy({ it.lastModified() }, { it.name }))
        for (f in ordered) {
            if (total <= maxBytes) break
            if (keep != null && f.absolutePath == keep.absolutePath) continue
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
                removed++
                bytes += len
            }
        }
        return SweepStats(removed, bytes, 0)
    }

    /**
     * 判定某个 spill 目录所属的会话是否仍然存在。
     *
     * 刻意复用 LocalStore 已有的会话事实（列表文件 / 消息目录 / 会话目录），
     * 不另造持久化格式——两套 id 清单必然分叉，孤儿判定随之失准（把活着的会话当孤儿删掉正文）。
     *
     * @param spillDirName spill 目录名（即 safeName 之后的会话 id）。
     */
    fun sessionExists(context: Context, spillDirName: String): Boolean {
        for (tag in BackendType.entries.map { LocalStore.backendTag(it) }.distinct()) {
            // 会话目录还在 → 会话没被删（哪怕列表文件漏写、消息文件还没落盘）
            if (runCatching { LocalStore.sessionDirOf(context, tag, spillDirName).exists() }.getOrDefault(false)) return true
            if (runCatching { LocalStore.loadSessions(context, tag).any { it.id == spillDirName } }.getOrDefault(false)) return true
            if (runCatching { LocalStore.sessionIdsWithMessages(context, tag).contains(spillDirName) }.getOrDefault(false)) return true
        }
        return false
    }

    /**
     * 目录是否属于「会话已不存在」的孤儿：会话查不到，且目录已久未变动（超出宽限期）。
     *
     * 宽限期的意义：会话刚被删、列表尚未刷新时目录会短暂「查不到」，
     * 那段时间内回收会误删正在用着的正文。
     */
    private fun isOrphan(dir: File, nowMs: Long, sessionExists: (String) -> Boolean): Boolean =
        !runCatching { sessionExists(dir.name) }.getOrDefault(true) &&
            dir.lastModified() <= nowMs - ORPHAN_GRACE_MS

    /** 目录占用的总字节数。 */
    private fun sizeOf(file: File): Long {
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf(::sizeOf) ?: 0L
    }

    /** 目录内的普通文件个数。 */
    private fun countFiles(file: File): Int {
        if (file.isFile) return 1
        return file.listFiles()?.sumOf(::countFiles) ?: 0
    }

    /**
     * 纯函数预览：把 [text] 压成 [budgetBytes] UTF-8 字节上限内的「头 + 省略标记 + 尾」。
     * 不依赖 Context，可单元测试。头/尾各占预算的一半，按 code point 累加字节，绝不切断代理对。
     */
    fun previewContent(text: String, budgetBytes: Int): String {
        if (budgetBytes <= 0) return ""
        if (utf8Length(text) <= budgetBytes) return text
        val headBudget = (budgetBytes * HEAD_RATIO).toInt().coerceAtLeast(1)
        val tailBudget = (budgetBytes - headBudget).coerceAtLeast(1)
        val head = headByBytes(text, headBudget)
        val tail = tailByBytes(text, tailBudget)
        val headBytes = utf8Length(head)
        val tailBytes = utf8Length(tail)
        val omitted = utf8Length(text) - headBytes - tailBytes
        return "$head\n…[已省略约 $omitted 字节]…\n$tail"
    }

    // ── UTF-8 字节感知的头/尾截取（绝不切断增补平面代理对） ──

    private fun headByBytes(text: String, maxBytes: Int): String {
        var bytes = 0
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            val len = utf8Size(cp)
            if (bytes + len > maxBytes) break
            bytes += len
            idx += Character.charCount(cp)
        }
        return text.substring(0, idx)
    }

    private fun tailByBytes(text: String, maxBytes: Int): String {
        var bytes = 0
        var idx = text.length
        while (idx > 0) {
            val cp = text.codePointBefore(idx)
            val len = utf8Size(cp)
            if (bytes + len > maxBytes) break
            bytes += len
            idx -= Character.charCount(cp)
        }
        return text.substring(idx)
    }

    /** 整串的 UTF-8 字节数：不分配字节数组（见 core 的 Utf8）。 */
    internal fun utf8Length(text: String): Int = Utf8.byteLength(text)

    /** 单 code point 的 UTF-8 字节数（1/2/3/4）。 */
    private fun utf8Size(cp: Int): Int = when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }

    /** 文件名安全化：非 [A-Za-z0-9._-] 一律替换为下划线。 */
    private fun safeName(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private val UTF8: Charset = Charsets.UTF_8
}
