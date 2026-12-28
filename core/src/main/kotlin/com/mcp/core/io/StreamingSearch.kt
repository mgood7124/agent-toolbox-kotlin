package com.mcp.core.io

import java.io.Reader

/**
 * 逐行流式正则搜索（grep 的内存安全内核）。
 *
 * 旧实现把每个候选文件 `readText()` 整份进堆、再 `lines()` 建全文列表，然后才取前几十条匹配——
 * 一个几 MB 的日志目录就能把堆撑爆。这里文件只扫一遍：正文只保留长度为
 * `2*contextLines+1` 的上下文环，匹配详情最多保留 `maxMatches` 条。
 */
object StreamingSearch {

    /** 一条命中；[context] 为原文行（含匹配行），[contextStartLine] 为上下文首行（1-based）。 */
    data class Match(
        val line: Int,
        val text: String,
        val context: List<String>?,
        val contextStartLine: Int,
        val matchOffset: Int,
    )

    data class Result(
        val matches: List<Match>,
        val totalMatches: Int,
        val binary: Boolean,
        /** 命中数达到 maxMatches 后仍有更多（内容详情被截断）。 */
        val truncated: Boolean,
    )

    private data class Entry(val line: Int, val text: String, val matched: Boolean)

    /**
     * @param contextLines 匹配行前后各保留多少行；0 = 不需要上下文详情
     * @param maxMatches 最多收集多少条详情；<= 0 表示不限制
     * @param collectDetails false 时只计数（count / files_with_matches 模式），不保存行文本
     */
    fun grep(
        reader: Reader,
        regex: Regex,
        contextLines: Int,
        maxMatches: Int,
        collectDetails: Boolean,
        binaryCheck: Boolean = true,
    ): Result {
        val c = contextLines.coerceAtLeast(0)
        // 与旧 `text.lines()` 一致（含结尾换行后的尾部空行）。
        val lines = TextLineReader(reader, emptyAsNoLines = false)
        val window = ArrayDeque<Entry>()
        val details = ArrayList<Match>()
        var totalMatches = 0
        var truncated = false
        var lineNo = 0
        var emittedUpTo = 0
        var hasNul = false
        var chars = 0L
        var ctrl = 0L

        fun inspectBinary(s: String) {
            if (!binaryCheck) return
            // 旧 looksBinary 的分母是整份文本长度（含行尾换行）；这里按行累计并补一个换行，
            // 避免空行多的文件把控制字符占比算得偏高而误判为二进制。
            chars += s.length + 1
            for (ch in s) {
                if (ch == '\u0000') { hasNul = true; return }
                val code = ch.code
                if (code in 0x00..0x08 || code in 0x0B..0x0C || code in 0x0E..0x1F || code == 0x7F) ctrl++
            }
        }

        fun emit(e: Entry, ctx: List<Entry>) {
            if (!e.matched || !collectDetails) return
            if (maxMatches > 0 && details.size >= maxMatches) { truncated = true; return }
            val start = ctx.firstOrNull()?.line ?: e.line
            details.add(
                Match(
                    line = e.line,
                    text = e.text,
                    context = ctx.map { it.text },
                    contextStartLine = start,
                    matchOffset = (e.line - start).coerceAtLeast(0),
                )
            )
        }

        while (true) {
            val line = lines.nextLine() ?: break
            lineNo++
            inspectBinary(line)
            val matched = regex.containsMatchIn(line)
            if (matched) totalMatches++
            window.addLast(Entry(lineNo, line, matched))
            while (window.size > 2 * c + 1) {
                window.removeFirst()
            }
            // 已有 c 行后文的那条（lineNo - c）现在可以定稿：窗口恰好覆盖它的前后 c 行
            // （靠近文件头时前文不足 c 行，窗口也自然只从第 1 行开始）。
            val candidateLine = lineNo - c
            if (candidateLine >= 1 && candidateLine > emittedUpTo) {
                val candidate = window.firstOrNull { it.line == candidateLine }
                if (candidate != null) {
                    emit(candidate, window)
                    emittedUpTo = candidateLine
                }
            }
        }

        // EOF：窗口里剩下的匹配没有完整后文，按实际剩余行构造上下文。
        if (collectDetails) {
            for (e in window) {
                if (e.line <= emittedUpTo || !e.matched) continue
                val lo = maxOf(window.first().line, e.line - c)
                val hi = minOf(lineNo, e.line + c)
                val ctx = window.filter { it.line in lo..hi }
                emit(e, ctx)
            }
        } else if (maxMatches > 0 && totalMatches > maxMatches) {
            truncated = true
        }
        val binary = binaryCheck && (hasNul || (chars > 0 && ctrl.toDouble() / chars.toDouble() > 0.10))
        return Result(
            matches = if (binary) emptyList() else details,
            totalMatches = if (binary) 0 else totalMatches,
            binary = binary,
            truncated = truncated,
        )
    }
}
