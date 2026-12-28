package com.mcp.core.io

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.io.RandomAccessFile

/**
 * 大文本文件的**行索引**：只记录每行起始字节偏移（8 字节/行），按需随机读行。
 *
 * 为什么需要：`read_file` 的 content_pattern / expand_blocks 需要随机访问全文行（向上找 `{`、
 * 向下找匹配的 `}`、按缩进找定义边界）。旧实现把整份文件 `readText()` 成 String、再 `lines()`
 * 建全量 String 列表——100MB 日志会同时持有「全文 + 行列表 + 输出」三份。
 * 行索引只保留偏移量：1 万行 ≈ 80KB，读哪行解哪行；输出与旧算法逐字节一致，不设任何上限。
 *
 * 行切分口径与 `String.lines()` 一致：`\r\n`、`\n`、`\r`，且结尾分隔符后保留一个空行。
 * `emptyAsNoLines = true` 保留 read_file 旧实现对空文件的 `emptyList()` 特判。
 */
object StreamingLineIndex {

    /** 只读行源：文件索引与流式（SAF）索引共用的接口，调用方不需要知道能否 seek。 */
    interface LineSource {
        val totalLines: Int
        fun readLine(index: Int): String
    }

    class Index internal constructor(
        private val file: File,
        private val starts: LongArray,
        override val totalLines: Int,
    ) : LineSource {
        /** 0-based 行号；越界抛 IndexOutOfBoundsException（调用方保证范围来自索引自身）。 */
        override fun readLine(index: Int): String {
            if (index < 0 || index >= totalLines) {
                throw IndexOutOfBoundsException("line=$index total=$totalLines")
            }
            val start = starts[index]
            val end = if (index + 1 < starts.size) starts[index + 1] else file.length()
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val len = (end - start).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val bytes = ByteArray(len)
                if (len > 0) raf.readFully(bytes)
                var n = len
                if (n > 0 && bytes[n - 1] == '\n'.code.toByte()) n--
                if (n > 0 && bytes[n - 1] == '\r'.code.toByte()) n--
                return String(bytes, 0, n, Charsets.UTF_8)
            }
        }

        /** 读取闭区间 [from, to]（0-based）；越界部分夹到合法范围。 */
        fun lines(from: Int, to: Int): List<String> {
            if (totalLines <= 0) return emptyList()
            val a = from.coerceIn(0, totalLines - 1)
            val b = to.coerceIn(a, totalLines - 1)
            val out = ArrayList<String>(b - a + 1)
            for (i in a..b) out.add(readLine(i))
            return out
        }
    }

    /**
     * 无随机访问接口的输入流（SAF content://）上的行索引。
     *
     * 只存每行起始**字节**偏移；读某行时重新打开流并 skip 到偏移。不能 seek 的 provider 上
     * skip 是 O(offset)，所以只在 content_pattern / expand_blocks 这种必须随机访问的路径使用，
     * 且调用方（expandToBlock）会缓存读过的行。输出与旧整读算法一致，不设任何上限。
     */
    class StreamIndex internal constructor(
        private val length: Long,
        private val starts: LongArray,
        override val totalLines: Int,
        private val open: () -> InputStream?,
    ) : LineSource {
        override fun readLine(index: Int): String {
            if (index < 0 || index >= totalLines) {
                throw IndexOutOfBoundsException("line=$index total=$totalLines")
            }
            val start = starts[index]
            val end = if (index + 1 < starts.size) starts[index + 1] else length
            val input = open() ?: throw IOException("无法打开输入流读取第 ${index + 1} 行")
            input.use { s ->
                var skip = start
                while (skip > 0) {
                    val skipped = s.skip(skip)
                    if (skipped > 0) {
                        skip -= skipped
                    } else {
                        if (s.read() < 0) throw IOException("输入流提前结束（skip=$start）")
                        skip--
                    }
                }
                val len = (end - start).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val bytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = s.read(bytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                var n = off
                if (n > 0 && bytes[n - 1] == '\n'.code.toByte()) n--
                if (n > 0 && bytes[n - 1] == '\r'.code.toByte()) n--
                return String(bytes, 0, n, Charsets.UTF_8)
            }
        }
    }

    /** 从可重复打开的输入流建立行索引（SAF 用）；行切分口径同 [build]。 */
    fun buildFromStream(
        open: () -> InputStream?,
        emptyAsNoLines: Boolean = false,
        onLine: ((Int, String) -> Unit)? = null,
    ): StreamIndex {
        val raw = open() ?: throw IOException("无法打开输入流")
        val input = PushbackInputStream(BufferedInputStream(raw, 64 * 1024), 1)
        val starts = LongList()
        starts.add(0L)
        val lineBuf = if (onLine != null) ByteArrayOutputStream(256) else null
        var lineNo = 0
        var pos = 0L

        fun emitLine() {
            if (onLine != null) {
                onLine.invoke(lineNo, String(lineBuf!!.toByteArray(), Charsets.UTF_8))
                lineBuf.reset()
            }
            lineNo++
        }

        try {
            while (true) {
                val b = input.read()
                if (b < 0) break
                pos++
                if (b == '\r'.code) {
                    val next = input.read()
                    if (next == '\n'.code) {
                        pos++
                    } else if (next >= 0) {
                        input.unread(next)
                    }
                    emitLine()
                    starts.add(pos)
                } else if (b == '\n'.code) {
                    emitLine()
                    starts.add(pos)
                } else {
                    lineBuf?.write(b)
                }
            }
            if (pos == 0L) {
                if (emptyAsNoLines) return StreamIndex(0L, LongArray(0), 0, open)
                onLine?.invoke(0, "")
                return StreamIndex(0L, longArrayOf(0L), 1, open)
            }
            emitLine()
            return StreamIndex(pos, starts.toArray(), lineNo, open)
        } finally {
            runCatching { input.close() }
        }
    }

    /**
     * 单趟扫描文件字节建立行索引；[onLine] 非空时顺带把每行解码后回调（用于 content_pattern
     * 的匹配计数 —— 不额外再读一遍文件，也不把行内容留在内存里）。
     */
    fun build(
        file: File,
        emptyAsNoLines: Boolean = true,
        onLine: ((Int, String) -> Unit)? = null,
    ): Index {
        val length = file.length()
        if (length == 0L) {
            if (emptyAsNoLines) return Index(file, LongArray(0), 0)
            onLine?.invoke(0, "")
            return Index(file, longArrayOf(0L), 1)
        }
        val starts = LongList()
        starts.add(0L)
        val lineBuf = if (onLine != null) ByteArrayOutputStream(256) else null
        var lineNo = 0

        fun emitLine() {
            if (onLine != null) {
                onLine.invoke(lineNo, String(lineBuf!!.toByteArray(), Charsets.UTF_8))
                lineBuf.reset()
            }
            lineNo++
        }

        // 整块读 + 块内扫描：旧实现每字节一次 RandomAccessFile.read()（几乎每行都是系统调用），
        // 20MB/24 万行实测 ~25s —— 堆上没有 24 万个 String 也没用。现在按 64KB 块读，
        // 同一文件 ~0.1s 级。
        val buf = ByteArray(64 * 1024)
        RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            readBlocks@ while (pos < length) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), length - pos).toInt())
                if (n <= 0) break
                var i = 0
                while (i < n) {
                    val b = buf[i]
                    if (b == '\r'.code.toByte()) {
                        // CRLF：整段算一个分隔符；单独 CR 也是分隔符
                        if (i + 1 < n && buf[i + 1] == '\n'.code.toByte()) {
                            i++
                        } else if (i + 1 >= n && pos + n < length) {
                            // 块边界：下一字节可能是 LF，向后看一眼。
                            // ⚠️ 直接 continue@readBlocks，不能落到循环尾的 pos += n ——
                            //   那样会再叠加一整块偏移，把下一个 64KB 整段跳过（索引错位）。
                            val afterCR = pos + i + 1
                            val next = raf.read()
                            if (next != '\n'.code) raf.seek(afterCR)
                            emitLine()
                            starts.add(raf.filePointer)
                            pos = raf.filePointer
                            continue@readBlocks
                        }
                        emitLine()
                        starts.add(pos + i + 1)
                    } else if (b == '\n'.code.toByte()) {
                        emitLine()
                        starts.add(pos + i + 1)
                    } else {
                        lineBuf?.write(b.toInt())
                    }
                    i++
                }
                pos += n
            }
        }
        // 结尾是分隔符时这次 emit 产出尾部空行；不是时产出最后一个非空行。
        emitLine()
        return Index(file, starts.toArray(), lineNo)
    }

    /** 轻量 Long 数组，避免 1 万行级别 boxing 成 ArrayList<Long>。 */
    private class LongList {
        private var data = LongArray(1024)
        private var size = 0

        fun add(v: Long) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }

        fun toArray(): LongArray = data.copyOf(size)
    }
}
