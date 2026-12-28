package com.mcp.core.io

import java.io.File
import java.security.MessageDigest

/**
 * 大文本文件的流式读取原语（纯 JVM，可桌面单测）。
 *
 * 为什么需要：`read_file` 以前不管请求多少行，都先 `readText()` 整份文件、再 `lines()`、
 * 再做全文 SHA-256 —— 一次读取 100MB 日志的峰值是「全文 + 行列表 + 输出」三份，
 * 远超 Android 堆。这里改成逐行流式：内存只与**实际返回的行**有关，与文件大小无关。
 */
object StreamingText {

    data class Window(
        val totalLines: Int,
        val lines: List<String>,
        val startLine: Int,
        val endLine: Int,
    )

    data class HeadTail(
        val totalLines: Int,
        val head: List<String>,
        val tail: List<String>,
        val headCount: Int,
        val tailCount: Int,
        val folded: Int,
    )

    /**
     * 与 `sha256(file.readText(Charsets.UTF_8))` 等价，但全程流式。
     *
     * 逐块解码为字符再按 UTF-8 重新编码入摘要（旧实现正是对解码后的文本 re-encode），
     * 代理对跨块时保留高代理字符，保证与整串结果逐字节一致。
     */
    fun sha256Utf8(file: File): String {
        return file.bufferedReader(Charsets.UTF_8).use { sha256Utf8(it) }
    }

    /** 同上，从已打开的字符流读（调用方负责 close）。 */
    fun sha256Utf8(reader: java.io.Reader): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = CharArray(16 * 1024)
        val carry = StringBuilder(1)
        while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            carry.append(buf, 0, n)
            var end = carry.length
            if (end > 0 && Character.isHighSurrogate(carry[end - 1])) end--
            if (end > 0) {
                md.update(carry.substring(0, end).toByteArray(Charsets.UTF_8))
                carry.delete(0, end)
            }
        }
        if (carry.isNotEmpty()) md.update(carry.toString().toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 与 `file.readText().split("\n")` 输出一致的行列表：只按 `\n` 切（保留 `\r`），
     * 末尾/空输入都保留最后的空段。diff_files 旧实现就是这么切的，这里只去掉整份文本副本。
     */
    fun readSplitLf(file: File): List<String> {
        val out = ArrayList<String>()
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(16 * 1024)
            val sb = StringBuilder(256)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                for (i in 0 until n) {
                    val c = buf[i]
                    if (c == '\n') {
                        out.add(sb.toString())
                        sb.setLength(0)
                    } else {
                        sb.append(c)
                    }
                }
            }
            out.add(sb.toString())
        }
        return out
    }

    /** 与 `text.lines()` 等价的总行数（流式，不保留内容）。 */
    fun lineCount(file: File, emptyAsNoLines: Boolean = false): Int =
        file.bufferedReader(Charsets.UTF_8).use { lineCount(it, emptyAsNoLines) }

    fun lineCount(reader: java.io.Reader, emptyAsNoLines: Boolean = false): Int {
        val lines = TextLineReader(reader, emptyAsNoLines)
        var n = 0
        while (lines.nextLine() != null) n++
        return n
    }

    /** 可重复打开输入流的版本（SAF 等没有 seek 的来源）。 */
    fun lineCount(open: () -> java.io.Reader?, emptyAsNoLines: Boolean = false): Int {
        val r = open() ?: throw java.io.IOException("无法打开输入流")
        return r.use { lineCount(it, emptyAsNoLines) }
    }

    data class PrefixCompare(val totalLines: Int, val firstDiffLine: Int)

    /**
     * 与旧 `while (firstDiff < oldLn.size && firstDiff < newLn.size && oldLn[firstDiff] == newLn[firstDiff])`
     * 等价：返回旧文件总行数与该循环结束后的 firstDiff（0-based）。
     * 只流式扫旧文件，不保留整份行列表；[other] 是新内容的行列表（调用方已有，≤ MAX_WRITE_BYTES）。
     */
    fun comparePrefix(file: File, other: List<String>, emptyAsNoLines: Boolean = false): PrefixCompare =
        file.bufferedReader(Charsets.UTF_8).use { comparePrefix(it, other, emptyAsNoLines) }

    fun comparePrefix(reader: java.io.Reader, other: List<String>, emptyAsNoLines: Boolean = false): PrefixCompare {
        val lines = TextLineReader(reader, emptyAsNoLines)
        var total = 0
        var firstDiff = -1
        while (true) {
            val line = lines.nextLine() ?: break
            if (firstDiff < 0 && total < other.size && line != other[total]) firstDiff = total
            total++
        }
        if (firstDiff < 0) firstDiff = minOf(total, other.size)
        return PrefixCompare(total, firstDiff)
    }

    /** 可重复打开输入流的版本（SAF）。 */
    fun comparePrefix(
        open: () -> java.io.Reader?,
        other: List<String>,
        emptyAsNoLines: Boolean = false,
    ): PrefixCompare {
        val r = open() ?: throw java.io.IOException("无法打开输入流")
        return r.use { comparePrefix(it, other, emptyAsNoLines) }
    }

    /**
     * 与大文件 `file.readLines().takeLast(maxLines)` 等价，但从文件末尾按块回读，
     * 不把整份文件读进内存（后台 bash 任务日志可能持续增长到数百 MB）。
     *
     * 每块从 64KB 起倍增，直到拿到 maxLines+1 个完整行（多一个用于识别块首的半行）；
     * 单行本身很长时仍会按需扩到该行大小——输出本身就有这么大，无法避免。
     */
    fun tailLines(file: File, maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        java.io.RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len <= 0L) return emptyList()
            var chunk = minOf(len, 64L * 1024).coerceAtLeast(1L)
            while (true) {
                val start = (len - chunk).coerceAtLeast(0L)
                val n = (len - start).toInt()
                val bytes = ByteArray(n)
                raf.seek(start)
                raf.readFully(bytes)
                val text = String(bytes, Charsets.UTF_8)
                // BufferedReader.readLine 口径：结尾换行不产生尾部空行。
                val all = text.lines()
                val lines = if (text.endsWith("\n") || text.endsWith("\r")) {
                    if (all.isNotEmpty()) all.dropLast(1) else all
                } else all
                val complete = if (start == 0L) lines.size else (lines.size - 1).coerceAtLeast(0)
                if (complete >= maxLines || start == 0L) {
                    return if (lines.size <= maxLines) lines else lines.takeLast(maxLines)
                }
                if (chunk >= len) return if (lines.size <= maxLines) lines else lines.takeLast(maxLines)
                chunk = minOf(len, chunk * 2)
            }
        }
    }

    /**
     * 读取 [startLine]..[endLine]（1-based，闭区间；end 为 null = 到文件尾）的行窗口。
     * 语义与旧 `read_file` 的 coerce 规则一致：越界的 start 夹到最后一行，end 不超过总行数。
     * 只收集请求的行窗口（输出与旧整读路径逐字符一致），不保留整份文件文本。
     */
    fun readWindow(
        file: File,
        startLine: Int?,
        endLine: Int?,
    ): Window = file.bufferedReader(Charsets.UTF_8).use {
        // 旧 read_file 的 FileRef 分支对空文件特判为 emptyList()。
        readWindow(it, startLine, endLine, emptyAsNoLines = true)
    }

    /** 可重复打开输入流的版本（SAF）。 */
    fun readWindow(
        open: () -> java.io.Reader?,
        startLine: Int?,
        endLine: Int?,
        emptyAsNoLines: Boolean = false,
    ): Window {
        val r = open() ?: throw java.io.IOException("无法打开输入流")
        return r.use { readWindow(it, startLine, endLine, emptyAsNoLines) }
    }

    /** 同上，从已打开的字符流读（调用方负责 close）。 */
    fun readWindow(
        reader: java.io.Reader,
        startLine: Int?,
        endLine: Int?,
        emptyAsNoLines: Boolean = false,
    ): Window {
        val wantStart = (startLine ?: 1).coerceAtLeast(1)
        // 旧实现用 coerceIn(s, total)：endLine < startLine 时被夹到 startLine（仍返回一行）。
        val wantEnd = maxOf(wantStart, endLine ?: Int.MAX_VALUE)
        var total = 0
        val out = ArrayList<String>()
        var lastLine: String? = null
        val lines = TextLineReader(reader, emptyAsNoLines)
        while (true) {
            val line = lines.nextLine() ?: break
            total++
            lastLine = line
            if (total >= wantStart && total <= wantEnd) {
                out.add(line)
            }
        }
        if (total == 0) {
            return Window(0, emptyList(), 1, 0)
        }
        // 旧实现的 start 用 coerceIn(1, maxOf(total,1))：start 超过总行数时回退到最后一行。
        if (out.isEmpty() && wantStart > total) {
            val last = lastLine ?: ""
            return Window(total, listOf(last), total, total)
        }
        val s = if (out.isEmpty() && wantStart > total) minOf(wantStart, total) else wantStart
        val e = if (out.isEmpty()) {
            minOf(wantEnd, total).coerceAtLeast(s)
        } else {
            s + out.size - 1
        }
        return Window(total, out, s, e)
    }

    /**
     * 头 N 行 + 尾 N 行的流式读取（`mode=head_tail`）。
     * 尾行用环形缓冲保存，最多 [tailLines] 行；不保留整份文件文本。
     */
    fun readHeadTail(
        file: File,
        headLines: Int,
        tailLines: Int,
    ): HeadTail = file.bufferedReader(Charsets.UTF_8).use {
        readHeadTail(it, headLines, tailLines, emptyAsNoLines = true)
    }

    /** 同上，从已打开的字符流读（调用方负责 close）。 */
    fun readHeadTail(
        reader: java.io.Reader,
        headLines: Int,
        tailLines: Int,
        emptyAsNoLines: Boolean = false,
    ): HeadTail {
        val head = ArrayList<String>()
        val tail = ArrayDeque<String>()
        var total = 0
        val lines = TextLineReader(reader, emptyAsNoLines)
        while (true) {
            val line = lines.nextLine() ?: break
            total++
            if (head.size < headLines) head.add(line)
            if (tailLines > 0) {
                tail.addLast(line)
                while (tail.size > tailLines) {
                    tail.removeFirst()
                }
            }
        }
        val headCount = minOf(headLines, total)
        val tailCount = minOf(tailLines, (total - headCount).coerceAtLeast(0), tail.size)
        val tailList = if (tailCount <= 0) emptyList() else tail.toList().takeLast(tailCount)
        val folded = (total - headCount - tailList.size).coerceAtLeast(0)
        return HeadTail(
            totalLines = total,
            head = head,
            tail = tailList,
            headCount = headCount,
            tailCount = tailList.size,
            folded = folded,
        )
    }
}
