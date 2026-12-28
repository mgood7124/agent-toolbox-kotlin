package com.mcp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.mcp.core.io.StreamingText
import com.mcp.core.io.Utf8
import com.mcp.core.io.StreamingLineIndex
import com.mcp.core.io.StreamingSearch
import com.mcp.data.replaceFileAtomically
import com.mcp.serialization.McpJson
import com.mcp.toolbox.BraceBalance
import com.mcp.toolbox.EditBatchResult
import com.mcp.toolbox.EditSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ReceiptSpan
import com.mcp.toolbox.SingleEditResult
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.applySequentialEdits
import com.mcp.toolbox.applySingleEdit
import com.mcp.toolbox.renderPostWriteReceipts
import com.mcp.toolbox.replaceAllOccurrences
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

// ─────────────────────────────────────────────────────────────
//  路径解析（能力接缝，见 CapabilitySeam.kt）
// ─────────────────────────────────────────────────────────────

/**
 * 智能获取文件访问目标的统一入口：收敛到 [Seams.Fs] 能力接缝。
 * 具体解析逻辑由当前 [FsProvider]（默认 [LocalFsProvider]）实现，Provider 可换。
 */
internal fun resolveTarget(ctx: Context, path: String): Pair<FileTarget, String?> =
    Seams.Fs.current.resolveTarget(ctx, path)



// ─────────────────────────────────────────────────────────────
//  写入辅助（健壮性）
// ─────────────────────────────────────────────────────────────

/** 单次写入上限（10 MB），防止异常大内容撑爆存储或卡死。 */
private const val MAX_WRITE_BYTES = 10 * 1024 * 1024

/**
 * 单行返回的最大字符数（read_file 与 grep 共用）。
 *
 * 取值链：dsh 原生 READ_MAX_LINE_LENGTH = 2000 → 破甲 #22 抬到 **10000**。
 * 我们原来 grep 单行只给 500 —— 长行（压缩 JSON、单行 CSS、minified JS）
 * 会被砍掉 3/4，模型看到的是残句却以为完整。
 *
 * 跟到 10000（与破甲一致）：一行 1 万字符足以容纳绝大多数压缩产物，
 * 又不至于让单个匹配吃掉整段上下文。
 */
private const val GREP_LINE_MAX_CHARS = 10000

/**
 * 单次读取返回的最大行数（head_lines / tail_lines / context_lines 共用）。
 *
 * 取值链：dsh 原生 READ_LIMIT = 2000 → 破甲 #22 抬到 **20000**。
 * 我们原来写死 500，是最紧的一档。
 *
 * 跟到 20000（与破甲一致）：一次读 2 万行足以覆盖绝大多数源码文件全文，
 * 模型不用再分段往返。真更大的文件交给 start_line/end_line。
 */
private const val READ_LINES_MAX = 20000

/**
 * 缺少必填参数时抛出的自愈异常：message 面向模型，直接回灌即可引导其重发合法调用。
 *
 * 背景：此前工具 handler 用 `args["path"]!!` 取必填参数，一旦上游解析把 arguments
 * 退化成 `{}`（例如参数内容自带 ``` 围栏导致 JSON 被腰斩），`!!` 会抛出 message 为 null 的
 * NullPointerException，经 dispatch 的 `e.message ?: e::class.simpleName` 兜底后
 * 只剩字面量 "NullPointerException" —— 模型和用户都无从判断出了什么问题，也无法自愈。
 */
internal class MissingArgException(argName: String, toolName: String) : Exception(
    "调用 $toolName 缺少必填参数「$argName」。请重新输出该工具调用，确保包含 $argName 参数，然后重试。"
)

/** 取必填字符串参数；缺失时抛 [MissingArgException]（由 handler 的 runCatching 捕获成可读错误）。 */
internal fun JsonObject.requireStr(name: String, tool: String): String =
    (this[name] ?: throw MissingArgException(name, tool)).jsonPrimitive.content

/**
 * 原子写入文本：先写临时文件，再 rename 到目标，避免写入中途失败损坏原文件
 * （直接 writeText 会先清空再写，进程中断就会丢失原文）。借鉴编辑器/commons-io 的“安全保存”套路。
 */
private fun writeFileAtomic(file: File, text: String) {
    val parent = file.parentFile ?: file.absoluteFile.parentFile
    parent?.mkdirs()
    val tmp = File(parent ?: file.absoluteFile.parentFile, "${file.name}.tmp.${System.nanoTime()}")
    try {
        // 流式写临时文件：writeText() 会先 toByteArray 出一份等长字节数组。
        tmp.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
        // 此前是「先 delete 目标、再 renameTo」：这两步之间进程被杀，原文件就永久没了 ——
        // 而这个函数存在的意义正是「写到一半失败也不能损坏原文件」，删掉目标恰恰把
        // 唯一的副本提前销毁。renameTo 在 Android 上本来就能覆盖，delete 从来不是必需的，
        // 它只是为了迁就 Windows 上 renameTo 不覆盖的语义。
        // 换成 replaceFileAtomically：Android 走 rename（原子覆盖），Windows 走 NIO 显式替换。
        if (!replaceFileAtomically(tmp, file)) {
            // 两种替换都失败（跨分区 / 目标只读）时才退回流式覆盖：宁可牺牲原子性，
            // 也不能丢这次改动。
            file.outputStream().use { out -> tmp.inputStream().use { it.copyTo(out) } }
        }
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

// ─────────────────────────────────────────────────────────────
//  编辑撤销历史
// ─────────────────────────────────────────────────────────────
//
// 实现在 EditHistory.kt：**可持久化**版（快照落盘 + 「原本是否存在」语义 + 版本可见）。

// ─────────────────────────────────────────────────────────────
//  哈希辅助
// ─────────────────────────────────────────────────────────────

/**
 * 计算 UTF-8 文本的 SHA-256 十六进制小写字符串。
 * 按块编码入 digest：旧实现 `text.toByteArray()` 会为整份文本复制一份等长字节数组
 * （编辑 10MB 文件 / 全文哈希时峰值直接翻倍）。
 */
internal fun sha256(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val chars = CharArray(8192)
    var pos = 0
    while (pos < text.length) {
        var end = minOf(pos + chars.size, text.length)
        // 不把增补平面的代理对拆到两块里（分块 String 编码会得到替换字符）
        if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
        val n = end - pos
        for (i in 0 until n) chars[i] = text[pos + i]
        digest.update(String(chars, 0, n).toByteArray(Charsets.UTF_8))
        pos = end
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** 返回 SHA-256 前 6 位短哈希，用于行级锚定。 */
internal fun shaShort(line: String): String = sha256(line).take(6)

/** 行级前缀：`199[abc123]: content`。hash 是行内容的短哈希，作为不可变锚点。 */
internal fun linePrefix(lineNum: Int, line: String): String = "$lineNum[${shaShort(line)}]: $line"

/**
 * 按 return_format 渲染行范围：annotated → LINE[HASH] 前缀（阅读与定位）；
 * raw → 纯文本（可直接作为 edit_file 的 old_string，无需剥前缀）。
 * matchLine 用于 annotated 模式给匹配行加 ★ 标记。
 */
private fun renderLines(lines: List<String>, range: IntRange, annotated: Boolean, matchLine: Int? = null): String {
    val start = range.first
    val end = range.last
    if (start < 1 || end > lines.size || start > end) return ""
    // 直接写进一个 StringBuilder：旧实现 mapIndexed / joinToString 会先造一份带前缀的
    // 新字符串列表（每行一份），大窗口下又多出与正文等量的临时对象。
    val sb = StringBuilder()
    for (idx in start - 1 until end) {
        if (idx > start - 1) sb.append('\n')
        val line = lines[idx]
        val actualLine = idx + 1
        if (!annotated) sb.append(line)
        else if (actualLine == matchLine) sb.append("★ ").append(line)
        else sb.append(linePrefix(actualLine, line))
    }
    return sb.toString()
}

/** 结构化行输出，避免调用方解析 LINE[HASH] 文本前缀。 */
private fun renderStructuredLines(lines: List<String>, range: IntRange): JsonArray {
    val start = range.first
    val end = range.last
    if (start < 1 || end > lines.size || start > end) return JsonArray(emptyList())
    return JsonArray(lines.subList(start - 1, end).mapIndexed { index, line ->
        JsonObject(
            mapOf(
                "num" to JsonPrimitive(start + index),
                "content" to JsonPrimitive(line)
            )
        )
    })
}

/** 流式行窗口 → read_file 的 JSON 输出（字段与旧整读路径完全一致，不做任何截断）。 */
private fun streamWindowResult(
    displayPath: String,
    fileHash: String,
    win: StreamingText.Window,
    annotated: Boolean,
    structuredLines: Boolean,
): String {
    if (structuredLines) {
        val lineJson = JsonArray(win.lines.mapIndexed { i, line ->
            JsonObject(
                mapOf(
                    "num" to JsonPrimitive(win.startLine + i),
                    "content" to JsonPrimitive(line),
                )
            )
        })
        return """{"path":"$displayPath","sha256":"$fileHash","total_lines":${win.totalLines},"start":${win.startLine},"end":${win.endLine},"lines":$lineJson}"""
    }
    val sb = StringBuilder()
    for ((i, line) in win.lines.withIndex()) {
        if (i > 0) sb.append('\n')
        if (annotated) sb.append(linePrefix(win.startLine + i, line)) else sb.append(line)
    }
    val content = sb.toString()
    if (!annotated) {
        return content
    }
    return """{"path":"$displayPath","sha256":"$fileHash","total_lines":${win.totalLines},"start":${win.startLine},"end":${win.endLine},"content":${JsonPrimitive(content)}}"""
}

/** 流式 head_tail → read_file 的 JSON 输出。 */
private fun streamHeadTailResult(
    displayPath: String,
    fileHash: String,
    ht: StreamingText.HeadTail,
    annotated: Boolean,
): String {
    val sb = StringBuilder()
    for ((i, line) in ht.head.withIndex()) {
        sb.appendLine(if (annotated) linePrefix(i + 1, line) else line)
    }
    if (ht.folded > 0) sb.appendLine("... (${ht.folded} lines skipped)")
    val tailStart = ht.totalLines - ht.tailCount + 1
    for ((i, line) in ht.tail.withIndex()) {
        val lineNo = tailStart + i
        if (lineNo >= 1) sb.appendLine(if (annotated) linePrefix(lineNo, line) else line)
    }
    val content = sb.toString().trimEnd()
    return """{"path":"$displayPath","sha256":"$fileHash","total_lines":${ht.totalLines},"mode":"head_tail","head_lines":${ht.headCount},"tail_lines":${ht.tailCount},"folded":${ht.folded},"content":${JsonPrimitive(content)}}"""
}

/** 行索引上的 1-based 闭区间渲染（与 renderLines 的 annotated / raw 口径一致）。 */
private fun renderIndexContent(
    index: StreamingLineIndex.LineSource,
    fromLine1: Int,
    toLine1: Int,
    annotated: Boolean,
    matchLine1: Int? = null,
): String {
    if (fromLine1 > toLine1 || index.totalLines <= 0) return ""
    val a = fromLine1.coerceIn(1, index.totalLines)
    val b = toLine1.coerceIn(a, index.totalLines)
    val sb = StringBuilder()
    for (lineNo in a..b) {
        if (lineNo > a) sb.append('\n')
        val line = index.readLine(lineNo - 1)
        when {
            !annotated -> line
            matchLine1 == lineNo -> "★ $line"
            else -> linePrefix(lineNo, line)
        }.let { sb.append(it) }
    }
    return sb.toString()
}

private fun renderIndexStructured(
    index: StreamingLineIndex.LineSource,
    fromLine1: Int,
    toLine1: Int,
): JsonArray {
    if (fromLine1 > toLine1 || index.totalLines <= 0) return JsonArray(emptyList())
    val a = fromLine1.coerceIn(1, index.totalLines)
    val b = toLine1.coerceIn(a, index.totalLines)
    return JsonArray((a..b).map { lineNo ->
        JsonObject(
            mapOf(
                "num" to JsonPrimitive(lineNo),
                "content" to JsonPrimitive(index.readLine(lineNo - 1)),
            )
        )
    })
}

/** 行索引上的普通窗口输出（字段与 streamWindowResult 完全一致，无截断）。 */
private fun streamIndexWindowResult(
    displayPath: String,
    fileHash: String,
    index: StreamingLineIndex.LineSource,
    startLine1: Int,
    endLine1: Int,
    annotated: Boolean,
    structuredLines: Boolean,
): String {
    if (structuredLines) {
        val lineJson = renderIndexStructured(index, startLine1, endLine1)
        return """{"path":"$displayPath","sha256":"$fileHash","total_lines":${index.totalLines},"start":$startLine1,"end":$endLine1,"lines":$lineJson}"""
    }
    val content = renderIndexContent(index, startLine1, endLine1, annotated)
    if (!annotated) return content
    return """{"path":"$displayPath","sha256":"$fileHash","total_lines":${index.totalLines},"start":$startLine1,"end":$endLine1,"content":${JsonPrimitive(content)}}"""
}

/**
 * 智能块展开：尝试将 [lineIdx] 所在行展开到其所属的函数/类/块边界。
 *
 * 策略分层（通用启发式，不依赖语法）：
 * 1. 花括号匹配：找到前一个 `{` 和后一个匹配的 `}`
 * 2. 缩进对齐：向上找同缩进或更小缩进的「定义行」（fun/def/class/val等），向下找同缩进或更小缩进的「结束行」
 * 3. 空行段落：回退到空行分割的段落
 *
 * @return Pair(startIdx, endIdx) 块起始和结束的行索引（0-based，含两端）
 */
private fun expandToBlock(lines: List<String>, lineIdx: Int): Pair<Int, Int> =
    expandToBlock(lines.size, { lines[it] }, lineIdx)

private fun expandToBlock(index: StreamingLineIndex.LineSource, lineIdx: Int): Pair<Int, Int> {
    // 同一行会被反复访问（向上找 `{`/缩进、向下找 `}`）；文件索引每次 open RAF，
    // SAF 流索引每次要重新 skip 到偏移——缓存本次展开读过的行，避免 O(块大小 × 文件大小)。
    val cache = HashMap<Int, String>()
    return expandToBlock(index.totalLines, { i -> cache.getOrPut(i) { index.readLine(i) } }, lineIdx)
}

private fun expandToBlock(total: Int, lineAt: (Int) -> String, lineIdx: Int): Pair<Int, Int> {
    if (total <= 0) return 0 to 0
    val targetLine = lineAt(lineIdx)
    val targetIndent = targetLine.length - targetLine.trimStart().length

    // 策略 1：花括号匹配 — 找到最近的 `{` 行前和 `}` 行后
    var braceStart = lineIdx
    var braceEnd = lineIdx

    // 向前找 `{`（从当前行往前，找到最近的左花括号所在行，它是块的开头）
    var openBraceFound = false
    for (i in lineIdx downTo 0) {
        if (lineAt(i).contains("{")) {
            braceStart = i
            openBraceFound = true
            break
        }
    }
    // 向后找匹配的 `}`
    if (openBraceFound) {
        var depth = 0
        var started = false
        for (i in braceStart..<total) {
            val l = lineAt(i)
            for (c in l) {
                if (c == '{') { depth++; started = true }
                if (c == '}') depth--
            }
            if (started && depth <= 0) {
                braceEnd = i
                break
            }
        }
    }

    // 策略 2：缩进对齐 — 找同缩进的定义行（向上）和空行/更小缩进（向下）
    var indentStart = lineIdx
    var indentEnd = lineIdx

    // 字段/方法/类定义关键词
    val defKeywords = Regex("""^\s*(fun|def|function|class|struct|enum|interface|trait|object|type|val|var|const|let|import|package|namespace|module|public|private|protected|abstract|open|data|sealed|override|inline|suspend|tailrec|operator|infix)\b""")

    // 向上：找到同缩进的关键词定义行，或更小缩进的行
    for (i in lineIdx downTo 0) {
        val trimmed = lineAt(i).trim()
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#") || trimmed.startsWith("/*") || trimmed.startsWith("*")) continue
        val indent = lineAt(i).length - trimmed.length
        if (indent <= targetIndent) {
            indentStart = i
            // 如果是定义行，停在这里
            if (defKeywords.containsMatchIn(trimmed)) break
            // 如果是空行或注释，继续向上
        }
    }
    // 向下：找到第一个空行或更小缩进的行
    for (i in lineIdx..<total) {
        val trimmed = lineAt(i).trim()
        if (trimmed.isEmpty() || trimmed == "}") break
        val indent = lineAt(i).length - trimmed.length
        if (indent < targetIndent && trimmed.isNotEmpty() && !trimmed.startsWith("//") && !trimmed.startsWith("#")) {
            indentEnd = i - 1
            break
        }
        indentEnd = i
    }

    // 策略 3：空行段落
    var paraStart = lineIdx
    var paraEnd = lineIdx
    for (i in lineIdx downTo maxOf(0, lineIdx - 20)) {
        paraStart = i
        if (lineAt(i).trim().isEmpty()) { paraStart = i + 1; break }
    }
    for (i in lineIdx..<minOf(total, lineIdx + 20)) {
        paraEnd = i
        if (lineAt(i).trim().isEmpty()) { paraEnd = i - 1; break }
    }

    // 选择最优结果：优先花括号（范围最大），其次缩进，最后段落
    val braceSpan = braceEnd - braceStart
    val indentSpan = indentEnd - indentStart
    val paraSpan = paraEnd - paraStart

    return when {
        braceSpan > 0 && braceSpan <= 500 -> braceStart to braceEnd
        indentSpan > 0 && indentSpan <= 200 -> indentStart to indentEnd
        else -> paraStart to paraEnd
    }
}

// ─────────────────────────────────────────────────────────────
//  文件操作工具
// ─────────────────────────────────────────────────────────────

/**
 * 读取文件，支持分层读取策略。
 *
 * 模式：
 * - `normal`（默认）：按行号范围读取，支持 `expand_blocks` 自动展开到语义块边界
 * - `head_tail`：读取头 N 行和尾 N 行，中间折叠，适合大文件快速预览
 *
 * 输出格式：每行带短哈希锚点 `LINE[HASH]: content`，hash 是行内容的不可变指纹。
 * 全文输出 `sha256` 用于 edit_file 乐观锁。
 */
fun readFileTool(context: Context): ToolDef = tool("read_file") {
    description = "读取文件内容，支持分层读取策略。默认返回带短哈希锚点的行前缀（LINE[HASH]: content）及全文 SHA-256；return_format=raw 时返回纯文本内容，可直接作为 edit_file 的 old_string。路径为绝对路径或相对于应用内部存储（filesDir）。"
    string("path") { description = "文件路径（绝对路径 或 相对于 filesDir 的路径）" }
    string("mode") {
        description = "读取模式：normal（默认）按行号范围读取；head_tail 读取头尾、中间折叠"
        required = false
        enumValues = listOf("normal", "head_tail")
    }
    integer("start_line") {
        description = "起始行号（1-based，包含）。normal 模式使用"
        required = false
    }
    integer("end_line") {
        description = "结束行号（1-based，包含）。normal 模式使用。不填则读到末尾"
        required = false
    }
    integer("head_lines") {
        description = "head_tail 模式：从头部读取的行数，默认 50"
        required = false
    }
    integer("tail_lines") {
        description = "head_tail 模式：从尾部读取的行数，默认 50"
        required = false
    }
    string("expand_blocks") {
        description = "是否自动展开到函数/类/块边界（true/false，默认 false）。启用后，读取范围会扩展到完整的语义块，避免截断在函数中间。"
        required = false
        enumValues = listOf("true", "false")
    }
    string("content_pattern") {
        description = "内容锚定读取（取代行号模式）：搜索关键词（大小写不敏感），自动展开到所属语义块（函数/类/段落），匹配行以 ★ 前缀标记（非 emoji，是输出锚点符号）。与 expand_blocks 配合使用效果最佳。提供此参数时忽略 start_line/end_line；额外传 context_lines>0 则改为以命中行为中心的 ±N 行窗口。"
        required = false
    }
    integer("context_lines") {
        description = "命中行前后各带的上下文行数（0-500，默认 0）。与 search_files / grep / get_block 的同名参数同义：" +
            ">0 时以命中行为中心取 ±N 行窗口；不传或传 0 时，若配了 content_pattern，则自动按语义块（函数/类/段落）展开。"
        required = false
    }
    string("return_format") {
        description = "返回格式：annotated（默认）带 LINE[HASH] 行号前缀；raw 返回纯文本内容；lines 返回结构化行数组（num/content）"
        required = false
        enumValues = listOf("annotated", "raw", "lines")
    }
    handler { args ->
        withContext(Dispatchers.IO) {
          runCatching {
            val path        = args.requireStr("path", "read_file")
            val mode        = args["mode"]?.jsonPrimitive?.content ?: "normal"
            val startLine   = args["start_line"]?.jsonPrimitive?.content?.toIntOrNull()
            val endLine     = args["end_line"]?.jsonPrimitive?.content?.toIntOrNull()
            val headLines   = (args["head_lines"]?.jsonPrimitive?.content?.toIntOrNull() ?: 50).coerceIn(1, READ_LINES_MAX)
            val tailLines   = (args["tail_lines"]?.jsonPrimitive?.content?.toIntOrNull() ?: 50).coerceIn(1, READ_LINES_MAX)
            val expandBlocks = args["expand_blocks"]?.jsonPrimitive?.content == "true"
            val contentPattern = args["content_pattern"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val returnFormat = args["return_format"]?.jsonPrimitive?.content ?: "annotated"
            val annotated = returnFormat == "annotated"
            val structuredLines = returnFormat == "lines"

            if (structuredLines && mode == "head_tail") {
                return@runCatching """{"error":"return_format=lines 暂不支持 head_tail，请使用 normal 模式并传 start_line/end_line。"}"""
            }

            val (target, err) = resolveTarget(context, path)
            if (err != null) return@runCatching """{"error":"$err"}"""

            when (target) {
                is FileTarget.FileRef -> {
                    val file = target.file
                    if (!file.exists()) return@runCatching """{"error":"文件不存在: ${file.absolutePath}"}"""
                    if (!file.isFile)   return@runCatching """{"error":"不是文件: ${file.absolutePath}"}"""
                    val fileHash = StreamingText.sha256Utf8(file)
                    val patternText = contentPattern?.takeIf { it.isNotBlank() }
                    val needBlockExpand = expandBlocks && mode != "head_tail"

                    // 需要随机访问全文行的两条路径（content_pattern / expand_blocks）：
                    // 走行索引 —— 只保留每行字节偏移（8B/行），读哪行解哪行；输出与旧整读算法一致，
                    // 不再需要 readText() 整份文本 + lines() 全量字符串列表。
                    if (patternText != null || needBlockExpand) {
                        var firstMatch = -1
                        var matchCount = 0
                        val needle: String? = patternText
                        val index = if (needle == null) {
                            // 仅 expand_blocks：只需要行偏移，不必逐行解码。
                            StreamingLineIndex.build(file)
                        } else {
                            StreamingLineIndex.build(file) { i, line ->
                                if (line.contains(needle, ignoreCase = true)) {
                                    matchCount++
                                    if (firstMatch < 0) firstMatch = i
                                }
                            }
                        }
                        val total = index.totalLines
                        if (patternText != null) {
                            val p = patternText
                            if (firstMatch < 0) {
                                return@runCatching """{"error":"未找到匹配的内容: ${JsonPrimitive(p)}"}"""
                            }
                            val ctx = (args["context_lines"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0)
                                .coerceIn(0, READ_LINES_MAX)
                            val (bs, be) = if (ctx > 0) {
                                maxOf(0, firstMatch - ctx) to minOf(total - 1, firstMatch + ctx)
                            } else {
                                expandToBlock(index, firstMatch)
                            }
                            if (structuredLines) {
                                val blockLines = renderIndexStructured(index, bs + 1, be + 1)
                                return@runCatching """{"path":"${file.absolutePath}","sha256":"$fileHash","total_lines":$total,"match_line":${firstMatch + 1},"match_count":$matchCount,"block_start":${bs + 1},"block_end":${be + 1},"lines":$blockLines}"""
                            }
                            val blockContent = renderIndexContent(
                                index, bs + 1, be + 1, annotated, matchLine1 = firstMatch + 1
                            )
                            return@runCatching """{"path":"${file.absolutePath}","sha256":"$fileHash","total_lines":$total,"match_line":${firstMatch + 1},"match_count":$matchCount,"block_start":${bs + 1},"block_end":${be + 1},"content":${JsonPrimitive(blockContent)}}"""
                        }
                        // 仅 expand_blocks（normal 模式）：保留旧 coerce 规则与块展开算法。
                        if (total <= 0) {
                            return@runCatching streamIndexWindowResult(
                                file.absolutePath, fileHash, index, 1, 0, annotated, structuredLines
                            )
                        }
                        var s = (startLine ?: 1).coerceIn(1, maxOf(total, 1))
                        var e = (endLine ?: total).coerceIn(s, total)
                        val centerIdx = (s - 1 + e - 1) / 2
                        val (blockStart, blockEnd) = expandToBlock(index, centerIdx)
                        s = blockStart + 1
                        e = blockEnd + 1
                        return@runCatching streamIndexWindowResult(
                            file.absolutePath, fileHash, index, s, e, annotated, structuredLines
                        )
                    }

                    if (mode == "head_tail") {
                        val ht = StreamingText.readHeadTail(file, headLines, tailLines)
                        return@runCatching streamHeadTailResult(
                            file.absolutePath, fileHash, ht, annotated
                        )
                    }
                    val win = StreamingText.readWindow(file, startLine, endLine)
                    return@runCatching streamWindowResult(
                        file.absolutePath, fileHash, win, annotated, structuredLines
                    )
                }
                is FileTarget.SafRef -> {
                    val doc = target.doc
                    if (!doc.exists()) return@runCatching """{"error":"文件不存在: ${target.displayPath}"}"""
                    if (!doc.isFile)   return@runCatching """{"error":"不是文件: ${target.displayPath}"}"""
                    val needsWholeRead = !contentPattern.isNullOrBlank() || (expandBlocks && mode != "head_tail")
                    if (!needsWholeRead) {
                        fun open(): java.io.Reader? = runCatching {
                            context.contentResolver.openInputStream(doc.uri)
                                ?.bufferedReader(Charsets.UTF_8)
                        }.getOrNull()
                        val fileHash = open()?.use { StreamingText.sha256Utf8(it) }
                            ?: return@runCatching """{"error":"读取失败：无法打开 ${target.displayPath}"}"""
                        if (mode == "head_tail") {
                            val ht = open()?.use { StreamingText.readHeadTail(it, headLines, tailLines) }
                                ?: return@runCatching """{"error":"读取失败：无法打开 ${target.displayPath}"}"""
                            return@runCatching streamHeadTailResult(
                                target.displayPath, fileHash, ht, annotated
                            )
                        }
                        val win = open()?.use { StreamingText.readWindow(it, startLine, endLine) }
                            ?: return@runCatching """{"error":"读取失败：无法打开 ${target.displayPath}"}"""
                        return@runCatching streamWindowResult(
                            target.displayPath, fileHash, win, annotated, structuredLines
                        )
                    }
                    val patternText = contentPattern?.takeIf { it.isNotBlank() }
                    fun openStream(): java.io.InputStream? = runCatching {
                        context.contentResolver.openInputStream(doc.uri)
                    }.getOrNull()
                    val fileHash = runCatching {
                        context.contentResolver.openInputStream(doc.uri)
                            ?.bufferedReader(Charsets.UTF_8)?.use { StreamingText.sha256Utf8(it) }
                    }.getOrNull() ?: return@runCatching """{"error":"读取失败：无法打开 ${target.displayPath}"}"""
                    var firstMatch = -1
                    var matchCount = 0
                    val lineIndex: StreamingLineIndex.LineSource = if (patternText == null) {
                        StreamingLineIndex.buildFromStream({ openStream() }, emptyAsNoLines = false)
                    } else {
                        val needle: String = patternText
                        StreamingLineIndex.buildFromStream({ openStream() }, emptyAsNoLines = false) { i, line ->
                            if (line.contains(needle, ignoreCase = true)) {
                                matchCount++
                                if (firstMatch < 0) firstMatch = i
                            }
                        }
                    }
                    val total = lineIndex.totalLines
                    if (patternText != null) {
                        if (firstMatch < 0) {
                            return@runCatching """{"error":"未找到匹配的内容: ${JsonPrimitive(patternText)}"}"""
                        }
                        val ctx = (args["context_lines"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0)
                            .coerceIn(0, READ_LINES_MAX)
                        val (bs, be) = if (ctx > 0) {
                            maxOf(0, firstMatch - ctx) to minOf(total - 1, firstMatch + ctx)
                        } else {
                            expandToBlock(lineIndex, firstMatch)
                        }
                        if (structuredLines) {
                            val blockLines = renderIndexStructured(lineIndex, bs + 1, be + 1)
                            return@runCatching """{"path":"${target.displayPath}","sha256":"$fileHash","total_lines":$total,"match_line":${firstMatch + 1},"match_count":$matchCount,"block_start":${bs + 1},"block_end":${be + 1},"lines":$blockLines}"""
                        }
                        val blockContent = renderIndexContent(
                            lineIndex, bs + 1, be + 1, annotated, matchLine1 = firstMatch + 1
                        )
                        return@runCatching """{"path":"${target.displayPath}","sha256":"$fileHash","total_lines":$total,"match_line":${firstMatch + 1},"match_count":$matchCount,"block_start":${bs + 1},"block_end":${be + 1},"content":${JsonPrimitive(blockContent)}}"""
                    }
                    // 走到这里只可能是 expand_blocks（content_pattern 已在上方返回）。
                    if (total <= 0) {
                        return@runCatching streamIndexWindowResult(
                            target.displayPath, fileHash, lineIndex, 1, 0, annotated, structuredLines
                        )
                    }
                    var s = (startLine ?: 1).coerceIn(1, maxOf(total, 1))
                    var e = (endLine ?: total).coerceIn(s, total)
                    val centerIdx = (s - 1 + e - 1) / 2
                    val (blockStart, blockEnd) = expandToBlock(lineIndex, centerIdx)
                    s = blockStart + 1
                    e = blockEnd + 1
                    return@runCatching streamIndexWindowResult(
                        target.displayPath, fileHash, lineIndex, s, e, annotated, structuredLines
                    )
                }
                is FileTarget.None -> """{"error":"无权限访问该路径"}"""
            }
          }.getOrElse { e -> """{"error":"读取失败: ${e.message?.take(300)?.replace("\"", "'")}"}""" }
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  文件差异计算（行级 LCS + 字符级 LCS，供 write_file / edit_file 结果展示）
// ─────────────────────────────────────────────────────────────

private const val MAX_DIFF_LINES = 600        // 单侧最多比对行数（超出则开窗/截断）
private const val MAX_DIFF_LINE_CHARS = 4000  // 单行文本在 diff 中的最大长度（超出截断）
private const val MAX_CHAR_DIFF_CHARS = 240   // 仅对不超过此长度的配对行做字符级高亮
private const val DIFF_CTX_LINES = 3           // hunk 上下文行数（GitHub -U3 风格）
private const val MAX_DIFF_BYTES = 4096        // diff 数组总预算（变更行优先，ctx 按剩余）

/** 单行 diff 操作：' ' 上下文、'-' 删除、'+' 增加。 */
private data class LineOp(val type: Char, val text: String)

/** 行级 LCS（DP 回溯），返回从 old→new 的编辑脚本。 */
private fun computeLineDiff(oldLines: List<String>, newLines: List<String>): List<LineOp> {
    val m = oldLines.size
    val n = newLines.size
    val dp = Array(m + 1) { IntArray(n + 1) }
    for (i in m - 1 downTo 0) {
        for (j in n - 1 downTo 0) {
            dp[i][j] = if (oldLines[i] == newLines[j]) dp[i + 1][j + 1] + 1
                       else if (dp[i + 1][j] >= dp[i][j + 1]) dp[i + 1][j] else dp[i][j + 1]
        }
    }
    val ops = ArrayList<LineOp>(m + n)
    var i = 0; var j = 0
    while (i < m && j < n) {
        when {
            oldLines[i] == newLines[j] -> { ops.add(LineOp(' ', oldLines[i])); i++; j++ }
            dp[i + 1][j] >= dp[i][j + 1] -> { ops.add(LineOp('-', oldLines[i])); i++ }
            else -> { ops.add(LineOp('+', newLines[j])); j++ }
        }
    }
    while (i < m) { ops.add(LineOp('-', oldLines[i])); i++ }
    while (j < n) { ops.add(LineOp('+', newLines[j])); j++ }
    return ops
}

/** 字符级 LCS：返回 (a 中被删字符区间, b 中新增字符区间)，区间半开 [start,end)。 */
private fun charChangeRanges(a: String, b: String): Pair<List<IntArray>, List<IntArray>> {
    val m = a.length; val n = b.length
    val dp = Array(m + 1) { IntArray(n + 1) }
    for (i in m - 1 downTo 0) {
        for (j in n - 1 downTo 0) {
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1
                       else if (dp[i + 1][j] >= dp[i][j + 1]) dp[i + 1][j] else dp[i][j + 1]
        }
    }
    val changedA = BooleanArray(m)
    val changedB = BooleanArray(n)
    var i = 0; var j = 0
    while (i < m && j < n) {
        when {
            a[i] == b[j] -> { i++; j++ }
            dp[i + 1][j] >= dp[i][j + 1] -> { changedA[i] = true; i++ }
            else -> { changedB[j] = true; j++ }
        }
    }
    while (i < m) { changedA[i] = true; i++ }
    while (j < n) { changedB[j] = true; j++ }
    return rangesFromMask(changedA) to rangesFromMask(changedB)
}

private fun rangesFromMask(mask: BooleanArray): List<IntArray> {
    val out = ArrayList<IntArray>()
    var i = 0
    while (i < mask.size) {
        if (mask[i]) {
            var j = i
            while (j < mask.size && mask[j]) j++
            out.add(intArrayOf(i, j))
            i = j
        } else i++
    }
    return out
}

/** 字符串 JSON 转义（把行文本安全嵌入结果 JSON）。 */
private fun jsonEscape(s: String): String {
    val sb = StringBuilder(s.length + 8)
    sb.append('"')
    for (ch in s) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> {
                if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code))
                else sb.append(ch)
            }
        }
    }
    sb.append('"')
    return sb.toString()
}

/** 单行渲染为 diff 数组元素 JSON。c 为可选的字符级变更区间 [start,end)。 */
private fun rowJson(t: Char, o: Int, n: Int, raw: String, c: List<IntArray>): String {
    val text = if (raw.length > MAX_DIFF_LINE_CHARS) raw.take(MAX_DIFF_LINE_CHARS) + "…" else raw
    val cJson = if (c.isEmpty()) "" else {
        ",\"c\":[" + c.joinToString(",") { "[${it[0]},${it[1]}]" } + "]"
    }
    return "{\"t\":\"$t\",\"o\":$o,\"n\":$n,\"s\":${jsonEscape(text)}$cJson}"
}

/**
 * 计算 oldText→newText 的差异，输出供前端渲染的 JSON 数组字符串。
 * 行级 LCS 定位增删；对相近的「删/增」配对行再做字符级 LCS 高亮行内变更。
 * 大文件仅比对以 oldOffset 起始的最多 maxLines 行（edit_file 围绕编辑位置开窗）。
 */
private fun computeDiff(oldText: String, newText: String, maxLines: Int = MAX_DIFF_LINES, oldOffset: Int = 0, newOffset: Int = 0): String {
    // 只取窗口行 + 总行数：旧实现 oldText.lines()/newText.lines() 会为两份全文各造
    // 一整份行列表（大文件编辑时又是一倍内存）。
    val (a, oldTotal) = textWindow(oldText, maxLines, oldOffset)
    val (b, newTotal) = textWindow(newText, maxLines, newOffset)
    return computeDiffWindows(a, b, oldTotal, newTotal, maxLines, oldOffset, newOffset)
}

/**
 * 从字符串中按 `String.lines()` 口径流式取出「第 [offset] 行起最多 [maxLines] 行」，
 * 同时返回总行数（空串按旧 computeDiff 口径 = 0 行）。[text.lineSequence] 是惰性的，
 * 只保留窗口内的行字符串。
 */
private fun textWindow(
    text: String,
    maxLines: Int,
    offset: Int,
    emptyAsSingleLine: Boolean = false,
): Pair<List<String>, Int> {
    if (text.isEmpty()) {
        return if (emptyAsSingleLine) listOf("") to 1 else emptyList<String>() to 0
    }
    val out = ArrayList<String>(minOf(maxLines, 600).coerceAtLeast(1))
    var total = 0
    for (line in text.lineSequence()) {
        if (total >= offset && out.size < maxLines) out.add(line)
        total++
    }
    return out to total
}

/**
 * 已经是「按 offset 切好的窗口」的版本：写入大文件时只需流式取窗口与总行数，
 * 不再把整份旧内容读成 String/行列表。输出与 [computeDiff] 完全一致。
 */
private fun computeDiffWindows(
    a: List<String>,
    b: List<String>,
    oldTotalLines: Int,
    newTotalLines: Int,
    maxLines: Int = MAX_DIFF_LINES,
    oldOffset: Int = 0,
    newOffset: Int = 0,
): String {
    val ops = computeLineDiff(a, b)

    // 行号标注（窗口内行号 + 偏移）
    data class Row(val type: Char, val text: String, val oldNo: Int, val newNo: Int)
    val rows = ArrayList<Row>()
    var oldNo = 0; var newNo = 0
    for (op in ops) {
        when (op.type) {
            '-' -> { oldNo++; rows.add(Row('-', op.text, oldOffset + oldNo, 0)) }
            '+' -> { newNo++; rows.add(Row('+', op.text, 0, newOffset + newNo)) }
            else -> { oldNo++; newNo++; rows.add(Row(' ', op.text, oldOffset + oldNo, newOffset + newNo)) }
        }
    }

    // 变更块（-/+ 连续段）
    val blocks = ArrayList<IntArray>()
    var i = 0
    while (i < rows.size) {
        if (rows[i].type != ' ') {
            val s = i
            while (i < rows.size && rows[i].type != ' ') i++
            blocks.add(intArrayOf(s, i - 1))
        } else i++
    }

    // 预计算变更行的字符级高亮（块内 del/add 配对）
    val charC = HashMap<Int, List<IntArray>>()
    for (b in blocks) {
        val dels = ArrayList<Int>(); val adds = ArrayList<Int>()
        for (x in b[0]..b[1]) if (rows[x].type == '-') dels.add(x) else adds.add(x)
        val pairs = minOf(dels.size, adds.size)
        for (k in 0 until pairs) {
            val di = dels[k]; val ai = adds[k]
            if (rows[di].text.length <= MAX_CHAR_DIFF_CHARS && rows[ai].text.length <= MAX_CHAR_DIFF_CHARS) {
                val (dc, ac) = charChangeRanges(rows[di].text, rows[ai].text)
                charC[di] = dc; charC[ai] = ac
            }
        }
    }

    // 显示区：变更行必显示；ctx 仅显示块前后 DIFF_CTX_LINES 行（GitHub hunk 风格）
    val show = BooleanArray(rows.size)
    for (b in blocks) {
        for (x in b[0]..b[1]) show[x] = true
        for (x in (b[0] - DIFF_CTX_LINES).coerceAtLeast(0) until b[0]) if (rows[x].type == ' ') show[x] = true
        for (x in (b[1] + 1) until (b[1] + 1 + DIFF_CTX_LINES).coerceAtMost(rows.size)) if (rows[x].type == ' ') show[x] = true
    }

    // 单遍输出：变更行必留（预算优先），ctx 行按剩余预算，未显示/超预算段折叠为省略标记。
    // 直接写进 StringBuilder（旧实现先收集 List<String>，再 joinToString 再拼方括号，
    // 中间多出两份与整个 diff 等长的字符串副本）。
    val truncated = (oldTotalLines > maxLines && oldOffset == 0) || (newTotalLines > maxLines && newOffset == 0)
    val sb = StringBuilder()
    sb.append('[')
    var first = true
    fun addJson(text: String) {
        if (!first) sb.append(',')
        first = false
        sb.append(text)
    }
    if (truncated) {
        addJson(rowJson(' ', 0, 0, "… 文件超过 $maxLines 行，仅展示前 $maxLines 行差异", emptyList()))
    }
    var used = 0
    var omittedRun = 0
    fun flushOmitted() {
        if (omittedRun > 0) {
            addJson("{\"t\":\"…\",\"o\":0,\"n\":0,\"omitted\":$omittedRun}")
            omittedRun = 0
            used += 20
        }
    }
    for (idx in rows.indices) {
        val r = rows[idx]
        if (r.type != ' ') {
            flushOmitted()
            val s = rowJson(r.type, r.oldNo, r.newNo, r.text, charC[idx] ?: emptyList())
            addJson(s); used += Utf8.byteLength(s)
        } else if (show[idx]) {
            val est = 24 + r.text.length * 2
            if (used + est <= MAX_DIFF_BYTES) {
                flushOmitted()
                val s = rowJson(' ', r.oldNo, r.newNo, r.text, emptyList())
                addJson(s); used += Utf8.byteLength(s)
            } else {
                omittedRun++
            }
        } else {
            omittedRun++
        }
    }
    flushOmitted()
    sb.append(']')
    return sb.toString()
}

/**
 * 写入文件（创建/覆盖 或 追加）。
 */
fun writeFileTool(context: Context): ToolDef = tool("write_file") {
    description = "写入文件。mode=overwrite（默认）创建或覆盖整个文件；mode=append 追加到末尾。单次写入上限 ${MAX_WRITE_BYTES / 1024 / 1024} MB。"
    string("path") { description = "文件路径" }
    string("content") {
        description = "要写入的内容（完整文件内容）"
        multiLine = true
    }
    string("mode") {
        description = "写入模式：overwrite（覆盖，默认）或 append（追加）"
        required = false
        enumValues = listOf("overwrite", "append")
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                // 必填参数在保护网内取值，缺失→可读自愈错误（详见 MissingArgException）
                val path    = args.requireStr("path", "write_file")
                val content = args.requireStr("content", "write_file")
                val append  = args["mode"]?.jsonPrimitive?.content == "append"

                // 写范围软提醒：团队会话里这个路径若落在别人正在改的范围内，
                // 就在结果里附一句（**不阻止写入**，官方语义就是 advisory）。
                // 普通会话这里返回空串，零开销。
                val teamNote = com.mcp.team.TeamWriteGuard.conflictNote(context, path)
                val (target, err) = resolveTarget(context, path)
                if (err != null) return@runCatching """{"error":"$err"}"""

                val contentBytes = Utf8.byteLength(content)
                if (contentBytes > MAX_WRITE_BYTES)
                    return@runCatching """{"error":"内容过大（${contentBytes} 字节），上限 ${MAX_WRITE_BYTES} 字节"}"""

                // 大文件路径：旧内容不再整份 readText（几 GB 文件会直接 OOM），
                // 改为流式算总行数/首个差异行 + 只取 diff 窗口（≤MAX_DIFF_LINES 行）。
                // 小文件（≤ EditHistory 快照上限）保持原整读路径，行为逐字节不变。
                val fileRefTarget = target as? FileTarget.FileRef
                val safRefTarget = target as? FileTarget.SafRef
                val largeExistingFile = fileRefTarget != null &&
                    fileRefTarget.file.exists() && !fileRefTarget.file.isDirectory &&
                    fileRefTarget.file.length() > EditHistory.MAX_SNAPSHOT_BYTES.toLong()
                val largeExistingSaf = safRefTarget != null &&
                    safRefTarget.doc.exists() && !safRefTarget.doc.isDirectory &&
                    safRefTarget.doc.length() > EditHistory.MAX_SNAPSHOT_BYTES.toLong()
                val largeExisting = largeExistingFile || largeExistingSaf
                fun openOldReader(): java.io.Reader? = when {
                    fileRefTarget != null -> fileRefTarget.file.bufferedReader(Charsets.UTF_8)
                    safRefTarget != null -> runCatching {
                        context.contentResolver.openInputStream(safRefTarget.doc.uri)
                            ?.bufferedReader(Charsets.UTF_8)
                    }.getOrNull()
                    else -> null
                }
                var oldTextForSmall = ""
                var sep = ""
                val diffJson: String
                if (largeExisting) {
                    val contentLines = content.lines()
                    if (append) {
                        val oldLength = if (fileRefTarget != null) {
                            fileRefTarget.file.length()
                        } else {
                            safRefTarget!!.doc.length()
                        }
                        val lastByte = if (fileRefTarget != null) {
                            java.io.RandomAccessFile(fileRefTarget.file, "r").use { raf ->
                                if (oldLength <= 0L) -1 else {
                                    raf.seek(oldLength - 1)
                                    raf.read()
                                }
                            }
                        } else {
                            context.contentResolver.openInputStream(safRefTarget!!.doc.uri)?.use { input ->
                                var skip = oldLength - 1
                                var failed = false
                                while (skip > 0) {
                                    val s = input.skip(skip)
                                    if (s > 0) {
                                        skip -= s
                                    } else {
                                        if (input.read() < 0) { failed = true; break }
                                        skip--
                                    }
                                }
                                if (failed) -1 else input.read()
                            } ?: -1
                        }
                        val endsWithNewline = lastByte == '\n'.code || lastByte == '\r'.code
                        sep = if (endsWithNewline) "" else "\n"
                        val oldTotal = StreamingText.lineCount({ openOldReader() }, emptyAsNoLines = false)
                        val oldPartForNew = if (sep.isEmpty()) (oldTotal - 1).coerceAtLeast(0) else oldTotal
                        val firstDiff = if (sep.isEmpty()) {
                            if (contentLines.firstOrNull().orEmpty().isNotEmpty()) oldTotal - 1 else oldTotal
                        } else oldTotal
                        val newTotal = oldPartForNew + contentLines.size
                        val diffOffset = maxOf(0, firstDiff - 200)
                        val oldWindow = StreamingText.readWindow(
                            { openOldReader() }, diffOffset + 1, diffOffset + MAX_DIFF_LINES
                        ).lines
                        val windowCount = MAX_DIFF_LINES
                        val newWindow = ArrayList<String>(windowCount)
                        for (idx in diffOffset until diffOffset + windowCount) {
                            if (idx < oldPartForNew) {
                                val rel = idx - diffOffset
                                if (rel in oldWindow.indices) newWindow.add(oldWindow[rel])
                            } else {
                                val ci = idx - oldPartForNew
                                if (ci in contentLines.indices) newWindow.add(contentLines[ci])
                            }
                        }
                        diffJson = computeDiffWindows(
                            oldWindow, newWindow, oldTotal, newTotal,
                            oldOffset = diffOffset, newOffset = diffOffset,
                        )
                    } else {
                        val cmp = StreamingText.comparePrefix(
                            { openOldReader() }, contentLines, emptyAsNoLines = false
                        )
                        val oldTotal = cmp.totalLines
                        // computeDiff 对空 newText 走 emptyList()，而 firstDiff 循环用的是 newFull.lines()
                        // （空串 → [""]）。两处口径不同，这里分别保留，确保 diff 输出与旧实现一致。
                        val newLinesForDiff = if (content.isEmpty()) emptyList() else contentLines
                        val newTotal = newLinesForDiff.size
                        val diffOffset = maxOf(0, cmp.firstDiffLine - 200)
                        val oldWindow = StreamingText.readWindow(
                            { openOldReader() }, diffOffset + 1, diffOffset + MAX_DIFF_LINES
                        ).lines
                        val newWindow = newLinesForDiff.drop(diffOffset).take(MAX_DIFF_LINES)
                        diffJson = computeDiffWindows(
                            oldWindow, newWindow, oldTotal, newTotal,
                            oldOffset = diffOffset, newOffset = diffOffset,
                        )
                    }
                } else {
                    // 读取写入前内容（不存在则视为空），用于计算写入前后差异供前端红绿对比
                    oldTextForSmall = when (target) {
                        is FileTarget.FileRef -> if (target.file.exists() && !target.file.isDirectory)
                            runCatching { target.file.readText(Charsets.UTF_8) }.getOrDefault("") else ""
                        is FileTarget.SafRef -> if (target.doc.exists() && !target.doc.isDirectory)
                            runCatching { SafManager.readText(target.doc) }.getOrDefault("") else ""
                        is FileTarget.None -> ""
                    }
                    // append 换行感知：原文件非空且不以换行结尾时先补 \n，避免两段内容粘连
                    sep = if (append && oldTextForSmall.isNotEmpty() &&
                        !oldTextForSmall.endsWith("\n") && !oldTextForSmall.endsWith("\r")) "\n" else ""
                    val newFull = if (append) oldTextForSmall + sep + content else content
                    // 大文件 diff 截断：以首个差异行为中心开窗，避免超大文件全量 diff 撑爆结果
                    val oldLn = oldTextForSmall.lines(); val newLn = newFull.lines()
                    var firstDiff = 0
                    while (firstDiff < oldLn.size && firstDiff < newLn.size && oldLn[firstDiff] == newLn[firstDiff]) firstDiff++
                    val diffOffset = maxOf(0, firstDiff - 200)
                    diffJson = computeDiff(oldTextForSmall, newFull, oldOffset = diffOffset, newOffset = diffOffset)
                }
                when (target) {
                    is FileTarget.FileRef -> {
                        val file = target.file
                        if (file.isDirectory) return@runCatching """{"error":"是目录，无法写入: ${file.absolutePath}"}"""
                        if (!largeExistingFile) {
                            EditHistory.record(context, file.absolutePath, oldTextForSmall, existed = file.exists())
                        }
                        if (append) {
                            file.parentFile?.mkdirs()
                            java.io.FileOutputStream(file, true).use { out ->
                                java.io.OutputStreamWriter(out, Charsets.UTF_8).use { w ->
                                    if (sep.isNotEmpty()) w.write(sep)
                                    w.write(content)
                                }
                            }
                        } else {
                            writeFileAtomic(file, content)
                        }
                        // 记下「这个文件是哪个会话写的」：文件变动监视靠它把改动投回真正的事主
                        // （子 Agent 写的要去找它的父），而不是在团队池里随机挑一条。
                        com.mcp.team.FileChangeAttribution.record(file.absolutePath)
                        """{"ok":true,"path":"${file.absolutePath}","bytes":${file.length()},"diff":$diffJson${if (teamNote.isNotBlank()) ",\"team_note\":\"${teamNote.replace("\"", "'")}\"" else ""}}"""
                    }
                    is FileTarget.SafRef -> {
                        val doc = target.doc
                        if (doc.isDirectory) return@runCatching """{"error":"是目录，无法写入: ${target.displayPath}"}"""
                        if (!largeExistingSaf) {
                            EditHistory.record(context, target.displayPath, oldTextForSmall, existed = target.doc.exists())
                        }
                        if (append) {
                            if (largeExistingSaf) {
                                // 大文件追加：sep + content 拼成一整串会多复制一份 content；
                                // 直接流式写两段。
                                context.contentResolver.openOutputStream(doc.uri, "wa")?.use { out ->
                                    java.io.OutputStreamWriter(out, Charsets.UTF_8).use { w ->
                                        if (sep.isNotEmpty()) w.write(sep)
                                        w.write(content)
                                    }
                                } ?: throw java.io.FileNotFoundException("无法写入文件: ${doc.uri}")
                            } else {
                                SafManager.appendText(doc, sep + content)
                            }
                        } else {
                            SafManager.writeText(doc, content)
                        }
                        // SAF 文档同样记归属：写进去的可能正是被监视目录里的文件。
                        com.mcp.team.FileChangeAttribution.record(target.displayPath)
                        """{"ok":true,"path":"${target.displayPath}","bytes":${SafManager.fileSize(doc)},"diff":$diffJson${if (teamNote.isNotBlank()) ",\"team_note\":\"${teamNote.replace("\"", "'")}\"" else ""}}"""
                    }
                    is FileTarget.None -> """{"error":"无权限访问该路径"}"""
                }
            }.getOrElse { e -> """{"error":"写入失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/**
 * 哈希锚定 + 整块替换编辑（如 Aider 方案）。
 *
 * 不依赖行号，不依赖语法（Markdown / JSON / TXT 通吃）。
 * 通过 SHA-256 做乐观锁：文件若被外部修改，哈希不匹配则直接报错终止，
 * 从根源上杜绝"改错行"的幻觉。
 *
 * 最佳用法：Agent 读取文件后，将整个函数或代码块作为 old_string，
 * 用修改后的完整版本作为 new_string 一次性替换。
 */
fun editFile(context: Context): ToolDef = tool("edit_file") {
    description = """文件编辑（hash 模式）：通过 SHA-256 乐观锁和 old_string 精确替换代码块。

不依赖行号，Markdown/JSON/TXT/代码通吃。old_string 必须与文件中当前内容完全一致（出现多次时唯一或指定 occurrence），否则工具报错。"""
    string("path") { description = "文件路径" }
    string("old_hash") {
        description = "read_file 返回的 sha256 值，用于乐观锁校验：若文件已被外部修改（哈希不匹配）工具报错终止。省略则由工具自动按当前文件计算哈希（跳过外部修改校验），方便直接编辑。"
        required = false
    }
    string("old_string") {
        description = "要替换的精确原文（整个函数/代码块）。必须与文件中当前内容完全一致，否则会报错。"
        required = false
        multiLine = true
    }
    string("new_string") {
        description = "替换后的新内容（整个函数/代码块）。文件中的 old_string 将被此内容完整替换。"
        required = false
        multiLine = true
    }
    integer("occurrence") {
        description = "当 old_string 在文件中出现多次时，指定替换「第几次」匹配（1-based，从 1 开始）。省略则要求 old_string 唯一，否则工具报错并提示补充上下文或显式传入 occurrence。"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path      = args.requireStr("path", "edit_file")
                val oldHash   = args["old_hash"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }

                val oldString = args.requireStr("old_string", "edit_file")
                val newString = args.requireStr("new_string", "edit_file")
                if (oldString.isEmpty()) {
                    return@runCatching """{"error":"old_string 不能为空（空串会导致定位死循环）。"}"""
                }

                val (loaded, loadErr) = loadEditable(context, path, oldHash)
                if (loadErr != null) return@runCatching loadErr
                val editable = loaded ?: return@runCatching """{"error":"无法读取文件"}"""

                val occurrence = args["occurrence"]?.jsonPrimitive?.content?.toIntOrNull()

                when (val r = applySingleEdit(editable.fullText, EditSpec(oldString, newString, occurrence))) {
                    is SingleEditResult.Error -> """{"error":"${r.reason}"}"""
                    is SingleEditResult.Ok -> {
                        // 空操作防护：替换后文本未变（old_string 与 new_string 相同或替换结果不变）时，
                        // 不返回 ok:true 空 diff，而是明确报错引导重试，避免模型/调用方误以为已修改。
                        if (r.newText == editable.fullText) {
                            return@runCatching """{"error":"本次编辑未产生任何变化：old_string 与 new_string 相同或替换结果不变。请检查 old_string/new_string 参数后重新调用。","path":"${editable.displayPath}"}"""
                        }
                        EditHistory.record(context, editable.displayPath, editable.fullText, existed = true)
                        editable.save(r.newText)
                        val newHash = sha256(r.newText)
                        val editLineNum = r.outcome.editLine
                        // 只取编辑行附近（最多 7 行）：旧实现 r.newText.lines() 给整份新文本
                        // 建全量行列表，只为了切这 7 行。
                        val ctxStart = maxOf(0, editLineNum - 4)  // 前 3 行 + 编辑行本身的前置
                        val (contextWindow, totalNewLines) = textWindow(
                            r.newText, 8, ctxStart, emptyAsSingleLine = true
                        )
                        val ctxEnd = minOf(totalNewLines, editLineNum + 3)  // 后 3 行
                        val contextLines = contextWindow.take((ctxEnd - ctxStart).coerceAtLeast(0))
                        val contextText = contextLines.mapIndexed { i, l ->
                            val actualLine = ctxStart + i + 1
                            val marker = if (actualLine == editLineNum) "★" else " "
                            "$marker $actualLine: $l"
                        }.joinToString("\n")
                        // 围绕编辑位置开窗计算差异，供前端红绿对比（大文件也只展示编辑附近）
                        val diffRadius = 80
                        val diffOffset = maxOf(0, editLineNum - diffRadius)
                        val diffJson = computeDiff(editable.fullText, r.newText, oldOffset = diffOffset, newOffset = diffOffset)
                        val receiptJson = JsonPrimitive(renderPostWriteReceipts(listOf(ReceiptSpan(oldString, newString, fuzzy = r.outcome.fuzzy))))
                        val editResultJson = """{"ok":true,"path":"${editable.displayPath}","sha256":"$newHash","replaced_length":${r.outcome.replacedLength},"new_length":${r.outcome.newLength},"edit_line":$editLineNum,"fuzzy_match":${r.outcome.fuzzy},"receipt":$receiptJson,"context_start":${ctxStart + 1},"context_end":$ctxEnd,"diff":$diffJson,"context":${JsonPrimitive(contextText)}}"""
                        return@runCatching editResultJson
                    }
                }
            }.getOrElse { e -> """{"error":"编辑失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/**
 * 已加载的可编辑目标：全文 + 展示路径 + 保存回调（File 或 SAF）。
 */
private class LoadedEditable(
    val fullText: String,
    val displayPath: String,
    val save: (String) -> Unit
)

/**
 * 解析路径并读取全文 + 乐观锁校验（edit_file / multi_edit 共用的加载入口）。
 *
 * @return Pair(loaded, errorJson)——成功时 errorJson 为 null；失败时 loaded 为 null、
 *         errorJson 是可直接回灌给模型的 `{"error":...}` 字符串。
 */
private fun loadEditable(context: Context, path: String, oldHash: String?): Pair<LoadedEditable?, String?> {
    val (target, err) = resolveTarget(context, path)
    if (err != null) return null to """{"error":"$err"}"""
    return when (target) {
        is FileTarget.FileRef -> {
            val file = target.file
            if (!file.exists()) return null to """{"error":"文件不存在: ${file.absolutePath}"}"""
            if (file.isDirectory) return null to """{"error":"是目录，不是文件: ${file.absolutePath}"}"""
            val fullText = file.readText(Charsets.UTF_8)
            val hashErr = checkHash(fullText, oldHash, file.absolutePath)
            if (hashErr != null) return null to hashErr
            LoadedEditable(fullText, file.absolutePath, { text ->
                if (Utf8.byteLength(text) > MAX_WRITE_BYTES)
                    throw java.io.IOException("编辑后文件过大，上限 $MAX_WRITE_BYTES 字节")
                writeFileAtomic(file, text)
                com.mcp.team.FileChangeAttribution.record(file.absolutePath)
            }) to null
        }
        is FileTarget.SafRef -> {
            val doc = target.doc
            if (!doc.exists()) return null to """{"error":"文件不存在: ${target.displayPath}"}"""
            if (doc.isDirectory) return null to """{"error":"是目录，不是文件: ${target.displayPath}"}"""
            val fullText = SafManager.readText(doc)
            val hashErr = checkHash(fullText, oldHash, target.displayPath)
            if (hashErr != null) return null to hashErr
            LoadedEditable(fullText, target.displayPath, { text ->
                SafManager.writeText(doc, text)
                com.mcp.team.FileChangeAttribution.record(target.displayPath)
            }) to null
        }
        is FileTarget.None -> null to """{"error":"无权限访问该路径"}"""
    }
}

/** SHA-256 乐观锁校验；通过返回 null，失败返回 `{"error":...}` 字符串。 */
private fun checkHash(fullText: String, oldHash: String?, displayPath: String): String? {
    if (oldHash == null) return null
    val currentHash = sha256(fullText)
    if (currentHash == oldHash) return null
    return """{"error":"哈希校验失败（当前: $currentHash, 期望: $oldHash）。文件可能已被外部修改，或 old_hash 取自旧版本。请重新 read_file 获取最新 sha256 后再编辑；若确认 old_hash 无误、只是文件被外部改动，请基于最新内容重新构造 old_string。","sha256":"$currentHash","path":"$displayPath"}"""
}

/**
 * 从工具参数中解析编辑列表，兼容两种形态：
 *  1) `edits` 数组（OpenAI function calling 原生 JSON schema，或中文四行协议「数据」段里的 JSON 数组）；
 *  2) 扁平编号键（旧行式遗留） `edit_{N}_old` / `edit_{N}_new`（可选 `edit_{N}_occurrence`）——早期旧行式遗留形态，
 *     新协议下仍作为兼容形态保留。
 */
private fun parseMultiEditSpecs(args: JsonObject): List<EditSpec> {
    args["edits"]?.let { el ->
        val list = when (el) {
            is JsonArray -> el
            is JsonPrimitive -> runCatching { McpJson.parseToJsonElement(el.content) as? JsonArray }.getOrNull()
            else -> null
        }
        if (list != null) {
            val specs = list.mapNotNull { item ->
                val o = item as? JsonObject ?: return@mapNotNull null
                val oldS = (o["old_string"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                val newS = (o["new_string"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                val occ = (o["occurrence"] as? JsonPrimitive)?.content?.toIntOrNull()
                EditSpec(oldS, newS, occ)
            }
            if (specs.isNotEmpty()) return specs
        }
    }
    // 扁平编号键（旧行式遗留）：edit_{N}_old / edit_{N}_new / edit_{N}_occurrence
    val re = Regex("^edit_(\\d+)_(old|new|occurrence)$")
    val byIndex = LinkedHashMap<Int, LinkedHashMap<String, String>>()
    for ((k, v) in args) {
        val m = re.find(k) ?: continue
        val idx = m.groupValues[1].toInt()
        val kind = m.groupValues[2]
        val value = (v as? JsonPrimitive)?.content ?: continue
        byIndex.getOrPut(idx) { LinkedHashMap() }[kind] = value
    }
    if (byIndex.isEmpty()) return emptyList()
    val specs = ArrayList<EditSpec>()
    for (idx in byIndex.keys.sorted()) {
        val e = byIndex[idx] ?: continue
        val oldS = e["old"] ?: return emptyList()
        val newS = e["new"] ?: return emptyList()
        specs.add(EditSpec(oldS, newS, e["occurrence"]?.toIntOrNull()))
    }
    return specs
}

/**
 * 同一文件批量顺序编辑（原子）：一次调用按顺序应用多个「old_string → new_string」替换。
 *
 * 语义与 edit_file 相同（SHA-256 乐观锁、old_string 唯一或 occurrence 定位、CRLF 归一化匹配），
 * 但整体原子：每个编辑基于前一个编辑的结果在内存中应用，**全部成功才写盘**；
 * 任一编辑失败则整个文件保持原样，并指出是第几个编辑、失败原因。
 *
 * 参数 `edits` 为数组，每项 {old_string, new_string, occurrence?}，按顺序应用。
 * 也可用兼容编号键 `edit_{N}_old` / `edit_{N}_new`（旧行式遗留形态），
 * 后一个编辑可以命中前一个编辑刚写入的内容（连续替换多处）。
 */
fun multiEditFile(context: Context): ToolDef = tool("multi_edit") {
    description = """同一文件批量原子编辑：一次调用按顺序应用多个「old_string → new_string」替换，等价于连续多次 edit_file 但保证原子性——所有编辑都匹配成功才会写盘，任一失败则整个文件不变，并指出是第几个编辑失败、失败原因。

参数 edits 为数组，每项 {old_string, new_string, occurrence?}：
- old_string 必须与文件当前内容完全一致；出现多次时必须唯一（补充上下文）或指定 occurrence；
- 每个编辑都基于前一个编辑的结果定位，因此可以连续替换多处，也可以让后一个编辑命中前一个编辑刚写入的内容；
- 适合一次修改一个函数里的多处、或同一文件多个独立片段，减少调用往返。"""
    string("path") { description = "文件路径" }
    string("old_hash") {
        description = "read_file 返回的 sha256 值，用于乐观锁校验：文件已被外部修改则整体报错终止。省略则由工具自动按当前文件计算。"
        required = false
    }
    // 用 json 而非 array：旧行式下数组参数会被解析成 JSON 字符串，array 声明会被校验层
    // 以「期望类型 array, 实际 string」拒绝，工具根本进不到 handler。json 不输出 type 约束，
    // handler（parseMultiEditSpecs）已兼容「JSON 数组 / 字符串编码数组 / edit_N 编号键」三形态。
    json("edits") {
        description = "编辑列表，按顺序应用。传 JSON 数组，每项：old_string（必填，要替换的精确原文）、new_string（必填，替换后的新内容）、occurrence（可选，当 old_string 出现多次时指定第几次，1-based）。示例：[{\"old_string\":\"a\",\"new_string\":\"b\"}]。也可用扁平编号键逐项给出（edit_1_old / edit_1_new / …）。"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "multi_edit")
                val oldHash = args["old_hash"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }

                val edits = parseMultiEditSpecs(args)
                if (edits.isEmpty()) {
                    return@runCatching """{"error":"edits 为空：请提供 edits 数组（每项含 old_string 和 new_string），或用扁平编号键 edit_1_old / edit_1_new 逐项给出。"}"""
                }

                val (loaded, loadErr) = loadEditable(context, path, oldHash)
                if (loadErr != null) return@runCatching loadErr
                val editable = loaded ?: return@runCatching """{"error":"无法读取文件"}"""

                when (val r = applySequentialEdits(editable.fullText, edits)) {
                    is EditBatchResult.Failure ->
                        """{"error":"第 ${r.step} 个编辑失败：${r.reason}（整体未写入，文件保持原样）。请修正后重试。"}"""
                    is EditBatchResult.Success -> {
                        // 空操作防护：所有编辑替换后文本未变时，明确报错而非返回 ok:true 空 diff
                        if (r.newText == editable.fullText) {
                            return@runCatching """{"error":"本次 multi_edit 未产生任何变化：所有编辑的 old_string 与 new_string 相同或替换结果不变。请检查 edits 参数后重新调用。","path":"${editable.displayPath}"}"""
                        }
                        EditHistory.record(context, editable.displayPath, editable.fullText, existed = true)
                        editable.save(r.newText)
                        val newHash = sha256(r.newText)
                        // 以第一处编辑行为中心开窗计算差异，供前端红绿对比（大文件也只展示编辑附近）
                        val firstLine = r.outcomes.firstOrNull()?.editLine ?: 1
                        val diffRadius = 80
                        val diffOffset = maxOf(0, firstLine - diffRadius)
                        val diffJson = computeDiff(editable.fullText, r.newText, oldOffset = diffOffset, newOffset = diffOffset)
                        val editsJson = r.outcomes.mapIndexed { i, o ->
                            """{"index":${i + 1},"edit_line":${o.editLine},"replaced_length":${o.replacedLength},"new_length":${o.newLength}}"""
                        }.joinToString(",")
                        val receiptJson = JsonPrimitive(
                            renderPostWriteReceipts(edits.mapIndexed { i, e ->
                                ReceiptSpan(e.oldString, e.newString, fuzzy = r.outcomes.getOrNull(i)?.fuzzy ?: false)
                            })
                        )
                        """{"ok":true,"path":"${editable.displayPath}","sha256":"$newHash","edits_count":${r.outcomes.size},"receipt":$receiptJson,"edits":[$editsJson],"diff":$diffJson}"""
                    }
                }
            }.getOrElse { e -> """{"error":"编辑失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}


/**
 * 按关键词定位文件中的语义块（函数/类/代码块），返回该块的【纯文本内容】（不带行号前缀），
 * 可直接作为 edit_file 的 old_string 使用——实现「工具输出 = 下一工具输入」的数据流，
 * 免去 LLM 从 read_file 的 LINE[HASH] 前缀中手工剥取代码段。
 */
fun getBlockTool(context: Context): ToolDef = tool("get_block") {
    description = "按关键词定位文件中的语义块（函数/类/代码块），返回该块的纯文本内容（无行号前缀），" +
        "可直接作为 edit_file 的 old_string 使用。适合：取函数定义、类体、配置段做整块查看或替换。"
    string("path") { description = "文件路径" }
    string("block") {
        description = "定位关键词（大小写不敏感）。工具找到第一个包含它的行，并展开到完整语义块。"
        required = true
    }
    integer("occurrence") {
        description = "当关键词匹配多行时指定第几个（1-based，默认 1）"
        required = false
    }
    string("context_lines") {
        description = "auto（默认）自动展开到语义块边界；填数字则返回匹配行前后固定行数"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "get_block")
                val blockKey = args.requireStr("block", "get_block")
                val occurrence = (args["occurrence"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1).coerceAtLeast(1)

                val (loaded, loadErr) = loadEditable(context, path, oldHash = null)
                if (loadErr != null) return@runCatching loadErr
                val editable = loaded ?: return@runCatching """{"error":"无法读取文件"}"""
                val lines = if (editable.fullText.isEmpty()) emptyList() else editable.fullText.lines()
                val total = lines.size

                val matchIndices = mutableListOf<Int>()
                for ((idx, line) in lines.withIndex()) {
                    if (line.contains(blockKey, ignoreCase = true)) matchIndices.add(idx)
                }
                if (matchIndices.isEmpty()) {
                    return@runCatching """{"error":"未找到包含「${JsonPrimitive(blockKey)}」的行。请换一个关键词后重试。"}"""
                }
                if (occurrence > matchIndices.size) {
                    return@runCatching """{"error":"occurrence=$occurrence 超出范围，共匹配 ${matchIndices.size} 处（有效 1..${matchIndices.size}）。"}"""
                }
                val matchIdx = matchIndices[occurrence - 1]
                val ctx = args["context_lines"]?.jsonPrimitive?.content
                val (bs, be) = if (ctx == "auto" || ctx == null) {
                    expandToBlock(lines, matchIdx)
                } else {
                    val cl = (ctx.toIntOrNull() ?: 3).coerceIn(0, READ_LINES_MAX)
                    maxOf(0, matchIdx - cl) to minOf(total - 1, matchIdx + cl)
                }
                // 纯文本内容（无前缀），可直接作为 edit_file 的 old_string
                val content = lines.subList(bs, be + 1).joinToString("\n")
                val fileHash = sha256(editable.fullText)
                """{"ok":true,"path":"${editable.displayPath}","sha256":"$fileHash","total_lines":$total,"match_line":${matchIdx + 1},"match_count":${matchIndices.size},"block_start":${bs + 1},"block_end":${be + 1},"content":${JsonPrimitive(content)}}"""
            }.getOrElse { e -> """{"error":"get_block 失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}


/** 代码类文件扩展名（delete_range 删除前做花括号配对校验）。 */
private val BRACE_CHECK_EXTENSIONS = setOf(
    "kt", "kts", "java", "ts", "tsx", "js", "jsx", "py", "c", "h", "cpp", "hpp",
    "cs", "go", "rs", "swift", "scala", "groovy", "sh", "sql", "json", "xml", "html", "css"
)

/**
 * 按首尾行锚点删除一个完整区间（含首尾行），删除前对代码类文件做花括号配对校验，
 * 防止把代码块切半产生残缺语法（对齐官方 delete_range.go）。
 * 锚点行必须唯一（出现多次时报出全部行号，引导补上下文）。
 */
fun deleteRangeTool(context: Context): ToolDef = tool("delete_range") {
    description = "删除文件中从 start_anchor 行到 end_anchor 行（含首尾）的完整区间。" +
        "两个锚点必须是文件中唯一的行内容；对代码类文件删除前自动校验区间内花括号配对，" +
        "若区间切开代码块则拒绝并提示改用 edit_file / multi_edit。适合删除整个函数、配置段、注释块。"
    string("path") { description = "文件路径" }
    string("start_anchor") {
        description = "起始行内容（可含缩进；需在文件中唯一）。"
        required = true
    }
    string("end_anchor") {
        description = "结束行内容（可含缩进；需在文件中唯一，且位于 start_anchor 之后）。"
        required = true
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "delete_range")
                val startAnchor = args.requireStr("start_anchor", "delete_range")
                val endAnchor = args.requireStr("end_anchor", "delete_range")

                val (loaded, loadErr) = loadEditable(context, path, oldHash = null)
                if (loadErr != null) return@runCatching loadErr
                val editable = loaded ?: return@runCatching """{"error":"无法读取文件"}"""
                val lines = if (editable.fullText.isEmpty()) emptyList() else editable.fullText.lines()

                fun findLines(anchor: String): List<Int> =
                    lines.withIndex()
                        .filter { (_, l) -> l.trim() == anchor.trim() }
                        .map { it.index + 1 }

                val startLines = findLines(startAnchor)
                if (startLines.isEmpty()) return@runCatching """{"error":"未找到起始行锚点「${JsonPrimitive(startAnchor.take(40))}」。请从 read_file(return_format=raw) 输出中复制精确行内容。"}"""
                if (startLines.size > 1) return@runCatching """{"error":"起始行锚点出现 ${startLines.size} 次（第 ${startLines.take(5).joinToString("、")} 行）。请补充上下文使锚点唯一。"}"""
                val endLines = findLines(endAnchor)
                if (endLines.isEmpty()) return@runCatching """{"error":"未找到结束行锚点「${JsonPrimitive(endAnchor.take(40))}」。请从 read_file(return_format=raw) 输出中复制精确行内容。"}"""
                if (endLines.size > 1) return@runCatching """{"error":"结束行锚点出现 ${endLines.size} 次（第 ${endLines.take(5).joinToString("、")} 行）。请补充上下文使锚点唯一。"}"""

                val startLine = startLines[0]
                val endLine = endLines[0]
                if (endLine < startLine) return@runCatching """{"error":"end_anchor（第 $endLine 行）在 start_anchor（第 $startLine 行）之前，请检查锚点顺序。"}"""

                // 删除区间：[start 行起点, end 行末尾（含换行））
                var startOff = 0
                for (i in 0 until startLine - 1) startOff += lines[i].length + 1
                var endOff = startOff
                for (i in startLine - 1..endLine - 1) endOff += lines[i].length + 1
                if (endOff > editable.fullText.length) endOff = editable.fullText.length

                // 代码类文件：花括号配对校验，防切半代码块
                val ext = editable.displayPath.substringAfterLast('.', "").lowercase()
                if (ext in BRACE_CHECK_EXTENSIONS && !BraceBalance.deleteIsBalanced(editable.fullText, startOff, endOff)) {
                    return@runCatching """{"error":"删除区间内花括号不配对，会把代码块切半产生残缺语法（第 $startLine-$endLine 行）。请改用 edit_file / multi_edit 做精确修改。"}"""
                }

                val deletedLines = endLine - startLine + 1
                val newText = editable.fullText.removeRange(startOff, endOff)
                if (newText == editable.fullText) return@runCatching """{"error":"删除未产生变化（区间为空）。"}"""
                EditHistory.record(context, editable.displayPath, editable.fullText, existed = true)
                editable.save(newText)
                val newHash = sha256(newText)
                val diffRadius = 80
                val diffOffset = maxOf(0, startLine - diffRadius)
                val diffJson = computeDiff(editable.fullText, newText, oldOffset = diffOffset, newOffset = diffOffset)
                """{"ok":true,"path":"${editable.displayPath}","sha256":"$newHash","deleted_lines":$deletedLines,"start_line":$startLine,"end_line":$endLine,"diff":$diffJson}"""
            }.getOrElse { e -> """{"error":"delete_range 失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}


/**
 * 删除文件或空目录。
 */
fun deleteFileTool(context: Context): ToolDef = tool("delete_file") {
    description = "删除文件或目录。默认只删文件或空目录；recursive=true 可递归删除非空目录。删除不可恢复，请谨慎。"
    string("path") { description = "文件或目录路径" }
    string("recursive") {
        description = "是否递归删除非空目录，true 或 false（默认）"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "delete_file")
                val recursive = args["recursive"]?.jsonPrimitive?.content == "true"
                val (target, err) = resolveTarget(context, path)
                if (err != null) return@runCatching """{"error":"$err"}"""

                when (target) {
                    is FileTarget.FileRef -> {
                        val file = target.file
                        if (!file.exists()) return@runCatching """{"error":"不存在: ${file.absolutePath}"}"""
                        // 删除前留一份快照：否则删错了只能靠 git/手工重写（应用私有目录常常没 git）。
                        // 目录不记录（内容太大，且递归删除的快照没意义）。
                        if (file.isFile) {
                            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.let {
                                EditHistory.record(context, file.absolutePath, it, existed = true)
                            }
                        }
                        com.mcp.team.FileChangeAttribution.record(file.absolutePath)
                        val ok = if (file.isFile) {
                            file.delete()
                        } else if (recursive) {
                            file.deleteRecursively()
                        } else {
                            val empty = file.listFiles()?.isEmpty() ?: true
                            if (empty) file.delete()
                            else return@runCatching """{"error":"目录非空，若需删除请设置 recursive=true: ${file.absolutePath}"}"""
                        }
                        if (ok) """{"ok":true,"path":"${file.absolutePath}"}"""
                        else """{"error":"删除失败（权限不足或目录被占用）: ${file.absolutePath}"}"""
                    }
                    is FileTarget.SafRef -> {
                        val doc = target.doc
                        if (!doc.exists()) return@runCatching """{"error":"不存在: ${target.displayPath}"}"""
                        val ok = SafManager.deleteFile(doc)
                        if (ok) """{"ok":true,"path":"${target.displayPath}"}"""
                        else """{"error":"删除失败（目录非空或权限不足）: ${target.displayPath}"}"""
                    }
                    is FileTarget.None -> """{"error":"无权限访问该路径"}"""
                }
            }.getOrElse { e -> """{"error":"删除失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/** 复制/移动的源与目标归一化判断（canonical 路径一致即视为同一文件）。 */
private fun sameFile(a: File, b: File): Boolean =
    runCatching { a.canonicalPath }.getOrElse { a.absolutePath } ==
        runCatching { b.canonicalPath }.getOrElse { b.absolutePath }

/** 复制文件或目录（FileRef；dest 为副本完整新路径）。返回错误或 null。 */
private fun doCopyFile(src: File, dest: File, overwrite: Boolean): String? {
    if (!src.exists()) return "源不存在: ${src.absolutePath}"
    if (dest.exists() && !overwrite) return "目标已存在，若需覆盖请设置 overwrite=true: ${dest.absolutePath}"
    if (dest.exists() && sameFile(src, dest)) return "源与目标为同一路径，无需操作"
    dest.parentFile?.mkdirs()
    return try {
        if (src.isFile) {
            src.copyTo(dest, overwrite = overwrite)
        } else {
            if (overwrite && dest.exists()) dest.deleteRecursively()
            src.copyRecursively(dest, overwrite = overwrite)
        }
        null
    } catch (e: Exception) {
        "复制失败: ${e.message?.take(160)}"
    }
}

/** 移动或重命名文件/目录（FileRef；dest 为移动后完整新路径）。返回错误或 null。 */
private fun doMoveFile(src: File, dest: File, overwrite: Boolean): String? {
    if (!src.exists()) return "源不存在: ${src.absolutePath}"
    if (dest.exists() && !overwrite) return "目标已存在，若需覆盖请设置 overwrite=true: ${dest.absolutePath}"
    if (dest.exists() && sameFile(src, dest)) return "源与目标为同一路径，无需操作"
    dest.parentFile?.mkdirs()
    return try {
        if (overwrite && dest.exists()) dest.deleteRecursively()
        if (src.renameTo(dest)) {
            null
        } else {
            // 跨文件系统 renameTo 失败 → 复制后删除
            if (src.isDirectory) src.copyRecursively(dest, overwrite = true)
            else src.copyTo(dest, overwrite = true)
            src.deleteRecursively()
            null
        }
    } catch (e: Exception) {
        "移动失败: ${e.message?.take(160)}"
    }
}

/**
 * 复制文件或目录到新路径（dest 为副本完整路径）。
 * 支持目录递归复制。仅支持应用内部路径或已授权存储权限的普通路径；SAF 授权目录暂不支持。
 */
fun copyFileTool(context: Context): ToolDef = tool("copy_file") {
    description = "复制文件或目录到新路径。dest 是副本的完整路径；源为目录时递归复制整个目录。仅支持应用内部路径或已授权存储权限的普通路径，SAF 授权目录暂不支持。"
    string("path") { description = "源文件或目录路径" }
    string("dest") { description = "目标路径（副本的完整路径）" }
    string("overwrite") {
        description = "目标已存在时是否覆盖，true 或 false（默认）"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "copy_file")
                val dest = args.requireStr("dest", "copy_file")
                val overwrite = args["overwrite"]?.jsonPrimitive?.content == "true"

                val (srcT, srcErr) = resolveTarget(context, path)
                if (srcErr != null) return@runCatching """{"error":"$srcErr"}"""
                val (destT, destErr) = resolveTarget(context, dest)
                if (destErr != null) return@runCatching """{"error":"$destErr"}"""

                val srcFile = (srcT as? FileTarget.FileRef)?.file
                    ?: return@runCatching """{"error":"SAF 授权目录暂不支持复制，请使用应用内部路径或已授权存储权限的普通路径"}"""
                val destFile = (destT as? FileTarget.FileRef)?.file
                    ?: return@runCatching """{"error":"SAF 授权目录暂不支持复制，请使用应用内部路径或已授权存储权限的普通路径"}"""

                val err = doCopyFile(srcFile, destFile, overwrite)
                if (err != null) return@runCatching """{"error":"$err"}"""
                """{"ok":true,"src":"${srcFile.absolutePath}","dest":"${destFile.absolutePath}"}"""
            }.getOrElse { e -> """{"error":"复制失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/**
 * 移动或重命名文件/目录（path → dest）。同目录移动即重命名。
 * 支持目录。仅支持应用内部路径或已授权存储权限的普通路径；SAF 授权目录暂不支持。
 */
fun moveFileTool(context: Context): ToolDef = tool("move_file") {
    description = "移动或重命名文件/目录：将 path 移动到 dest。同目录移动即重命名。支持目录。仅支持应用内部路径或已授权存储权限的普通路径，SAF 授权目录暂不支持。"
    string("path") { description = "源文件或目录路径" }
    string("dest") { description = "目标路径（移动后的完整路径）" }
    string("overwrite") {
        description = "目标已存在时是否覆盖，true 或 false（默认）"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "move_file")
                val dest = args.requireStr("dest", "move_file")
                val overwrite = args["overwrite"]?.jsonPrimitive?.content == "true"

                val (srcT, srcErr) = resolveTarget(context, path)
                if (srcErr != null) return@runCatching """{"error":"$srcErr"}"""
                val (destT, destErr) = resolveTarget(context, dest)
                if (destErr != null) return@runCatching """{"error":"$destErr"}"""

                val srcFile = (srcT as? FileTarget.FileRef)?.file
                    ?: return@runCatching """{"error":"SAF 授权目录暂不支持移动，请使用应用内部路径或已授权存储权限的普通路径"}"""
                val destFile = (destT as? FileTarget.FileRef)?.file
                    ?: return@runCatching """{"error":"SAF 授权目录暂不支持移动，请使用应用内部路径或已授权存储权限的普通路径"}"""

                // 移动前留一份源文件快照：移动本质是「删源+建目标」，出错了要能搬回去。
                if (srcFile.isFile) {
                    runCatching { srcFile.readText(Charsets.UTF_8) }.getOrNull()?.let {
                        EditHistory.record(context, srcFile.absolutePath, it, existed = true)
                    }
                }
                val err = doMoveFile(srcFile, destFile, overwrite)
                if (err != null) return@runCatching """{"error":"$err"}"""
                """{"ok":true,"src":"${srcFile.absolutePath}","dest":"${destFile.absolutePath}"}"""
            }.getOrElse { e -> """{"error":"移动失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/**
 * 撤销对某个文件的最近一次（或多级）修改，恢复为写盘前的旧内容。
 *
 * 依赖 [EditHistory] 在 write_file / edit_file / multi_edit / delete_range
 * 写盘前记录的快照。levels 控制回退层数：1 恢复最近一次修改前的内容，
 * N 恢复 N 次修改前的内容；快照耗尽则恢复到最早记录。
 */
fun undoEditTool(context: Context): ToolDef = tool("undo_edit") {
    description = "撤销对指定文件的最近一次或多级修改：恢复 write_file / edit_file / multi_edit / delete_range 写盘前的旧内容。levels（可选，默认 1）控制回退层数；没有可撤销历史时返回 error。"
    string("path") { description = "要撤销的文件路径" }
    integer("levels") {
        description = "回退层数（默认 1；填 N 恢复 N 次修改前的内容）"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "undo_edit")
                val levels = (args["levels"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1).coerceAtLeast(1)

                val (target, err) = resolveTarget(context, path)
                if (err != null) return@runCatching """{"error":"$err"}"""

                // 撤销要三件事：写回内容（原本存在时）/ 删掉文件（原本不存在时）/ 记账。
                val undoPlan: Triple<String, (String) -> Unit, () -> Unit> = when (target) {
                    is FileTarget.FileRef -> {
                        val file = target.file
                        Triple(
                            file.absolutePath,
                            { text: String -> writeFileAtomic(file, text) },
                            { runCatching { file.delete() } },
                        )
                    }
                    is FileTarget.SafRef -> {
                        val doc = target.doc
                        Triple(
                            target.displayPath,
                            { text: String -> SafManager.writeText(doc, text) },
                            { runCatching { SafManager.deleteFile(doc) } },
                        )
                    }
                    is FileTarget.None -> return@runCatching """{"error":"无权限访问该路径"}"""
                }
                val key = undoPlan.first
                val writeBack = undoPlan.second
                val deleteFile = undoPlan.third

                val popped = EditHistory.pop(context, key, levels)
                    ?: return@runCatching """{"error":"该文件没有可撤销的历史（可能尚无修改，或历史已被清理）。","path":"$key"}"""
                val (before, existed) = popped
                if (existed) {
                    writeBack(before)
                } else {
                    // 快照记录的是「这文件当时还不存在」→ 撤销 = 删掉这次新建出来的文件。
                    // 旧实现一律写回空串，于是撤销一次留下一堆 0 字节垃圾文件。
                    deleteFile()
                }
                val remaining = EditHistory.remaining(key)
                """{"ok":true,"path":"$key","sha256":"${sha256(before)}","levels":$levels,"existed_before":$existed,"remaining_undo":$remaining}"""
            }.getOrElse { e -> """{"error":"撤销失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/**
 * file_history 工具：查看某文件的修改历史，并恢复到指定版本。
 *
 * 为什么需要它（undo_edit 不够）：
 *  - undo_edit 只能「一次退 N 层」，**看不见**有哪些版本、也不知道每层是什么时候的；
 *  - Agent 一次改乱多个文件时，没法逐个挑要回退到哪一版；
 *  - 历史此前只在进程内存里，进程一死就没了（[EditHistory] 落盘后本工具随之跨重启可用）。
 *
 * 注意：与 undo_edit 一样放在本文件——它要用到 private 的 resolveTarget / FileTarget。
 */
fun fileHistoryTool(context: Context): ToolDef = tool("file_history") {
    description = "列出指定文件的历史版本（每次修改前的内容快照），并可恢复到指定版本。" +
        "快照在每次写盘前自动记录，落盘保存，应用重启后仍在。" +
        "不填 restore 时只列出版本；填 restore=N 表示恢复到第 N 版（1 = 最近一次修改前）。" +
        "版本条目含序号、时间和字节数；existed=false 表示「那会儿这个文件还不存在」" +
        "（恢复它等于把文件删回去）。"
    string("path") { description = "文件路径" }
    integer("restore") {
        description = "恢复到第几个版本（1 = 最近一次修改前，2 = 再往前一次）。不填则只列出版本"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "file_history")
                val (target, err) = resolveTarget(context, path)
                if (err != null) return@runCatching """{"error":"$err"}"""

                val key = when (target) {
                    is FileTarget.FileRef -> target.file.absolutePath
                    is FileTarget.SafRef -> target.displayPath
                    is FileTarget.None -> return@runCatching """{"error":"无权限访问该路径"}"""
                }

                val versions = EditHistory.versions(context, key)
                // 安全取值：模型可能把 restore 传成对象/数组，而 kotlinx 的 .jsonPrimitive
                // 对 JsonArray/JsonObject 是**抛异常**而非返回 null（?. 链形同虚设，
                // 见 scripts/kotlin_sanity_check.py 的同名规则）。
                val restoreIdx = (args["restore"] as? JsonPrimitive)?.content?.toIntOrNull()

                if (restoreIdx == null) {
                    if (versions.isEmpty()) {
                        """{"ok":true,"path":"$key","count":0,"versions":[]}"""
                    } else {
                        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                        val items = versions.mapIndexed { i, v ->
                            """{"index":${i + 1},"time":"${fmt.format(Date(v.ts))}","bytes":${v.size},"existed":${v.existed}}"""
                        }.joinToString(",")
                        """{"ok":true,"path":"$key","count":${versions.size},"versions":[$items]}"""
                    }
                } else {
                    if (restoreIdx < 1 || restoreIdx > versions.size) {
                        return@runCatching """{"error":"版本序号越界（可用 1..${versions.size}）","path":"$key"}"""
                    }
                    val popped = EditHistory.takeAt(context, key, restoreIdx)
                        ?: return@runCatching """{"error":"该文件没有可恢复的历史","path":"$key"}"""
                    val (content, existed) = popped
                    when (target) {
                        is FileTarget.FileRef -> {
                            val file = target.file
                            if (existed) {
                                file.parentFile?.mkdirs()
                                writeFileAtomic(file, content)
                            } else {
                                runCatching { file.delete() }
                            }
                        }
                        is FileTarget.SafRef -> {
                            if (existed) SafManager.writeText(target.doc, content)
                            else runCatching { SafManager.deleteFile(target.doc) }
                        }
                        is FileTarget.None -> return@runCatching """{"error":"无权限访问该路径"}"""
                    }
                    val remaining = EditHistory.remaining(key)
                    """{"ok":true,"path":"$key","restored_version":$restoreIdx,"existed_before":$existed,"remaining_versions":$remaining}"""
                }
            }.getOrElse { e ->
                val msg = (e.message ?: e::class.simpleName ?: "未知错误").take(200).replace("\"", "'")
                """{"error":"读取历史失败: $msg"}"""
            }
        }
    }
}
/**
 * 列出目录内容。
 */
fun listFilesTool(context: Context): ToolDef = tool("list_files") {
    description = "列出目录内容（文件名、大小、类型）。不填路径则列出应用内部存储根目录（filesDir）。"
    // 这个声明曾被 b4611460（undo_edit 提交）连带删掉：handler 仍在读 path，
    // schema 里却没有 → 模型看不见这个参数，list_files 退化成「只能列 filesDir」。
    // required=false：不填时按 description 回落到 filesDir。
    string("path") {
        description = "目录路径（不填则为 filesDir）"
        required = false
    }
    handler { args ->
        // contentOrNull 而非 content：模型显式传 "path": null 时，content 会得到字符串
        // "null"（JsonNull 也是 JsonPrimitive），于是 `?: ""` 永远不触发、转去查 "null" 目录。
        val path = args["path"]?.jsonPrimitive?.contentOrNull ?: ""
        withContext(Dispatchers.IO) {
            val (target, err) = if (path.isEmpty())
                FileTarget.FileRef(context.filesDir) to null
            else
                resolveTarget(context, path)

            if (err != null) return@withContext """{"error":"$err"}"""

            when (target) {
                is FileTarget.FileRef -> {
                    val dir = target.file
                    if (!dir.exists())     return@withContext """{"error":"目录不存在: ${dir.absolutePath}"}"""
                    if (!dir.isDirectory)  return@withContext """{"error":"不是目录: ${dir.absolutePath}"}"""
                    val files = dir.listFiles() ?: emptyArray()
                    val entries = files
                        .sortedWith(compareBy({ !it.isDirectory }, { it.name }))
                        .take(300)
                        .joinToString(",") { f ->
                            val type = if (f.isDirectory) "dir" else "file"
                            val size = if (f.isFile) ",\"size\":${f.length()}" else ""
                            """{"name":"${f.name}","type":"$type"$size}"""
                        }
                    """{"path":"${dir.absolutePath}","count":${files.size},"entries":[$entries]}"""
                }
                is FileTarget.SafRef -> {
                    val doc = target.doc
                    if (!doc.exists())    return@withContext """{"error":"目录不存在: ${target.displayPath}"}"""
                    if (!doc.isDirectory) return@withContext """{"error":"不是目录: ${target.displayPath}"}"""
                    val files = SafManager.listFiles(doc)
                    val entries = files
                        .sortedWith(compareBy({ !it.isDirectory }, { it.name ?: "" }))
                        .take(300)
                        .joinToString(",") { f ->
                            val type = if (f.isDirectory) "dir" else "file"
                            val size = if (f.isFile) ",\"size\":${f.length()}" else ""
                            """{"name":"${f.name ?: "?"}","type":"$type"$size}"""
                        }
                    """{"path":"${target.displayPath}","count":${files.size},"entries":[$entries]}"""
                }
                is FileTarget.None -> """{"error":"无权限访问该路径"}"""
            }
        }
    }
}

/** 搜索时默认跳过的目录名（大小写不敏感）。与 .x 隐藏规则叠加生效。
 * 这些都是扫描代价大但搜索命中率低的目录：构建产物、依赖缓存、生成代码。 */
private val SEARCH_SKIP_DIRS: Set<String> = setOf(
    "build", "node_modules", "generated", "__pycache__"
)

/** 判断文件名是否应在搜索时跳过：隐藏文件（.开头）或常见产物目录。 */
private fun isSkippedSearchName(name: String): Boolean =
    name.startsWith(".") || name.lowercase() in SEARCH_SKIP_DIRS

/**
 * 搜索文件：按文件名模式 和/或 文件内容关键词。
 *
 * 支持 context_lines 参数，返回匹配行及其上下文的代码片段。
 * 这个"内容锚定"片段可直接作为 edit_file 的 old_string 使用，
 * 不依赖行号，通过内容指纹定位。
 */
fun searchFiles(context: Context): ToolDef = tool("search_files") {
    description = "在目录中搜索文件：按文件名包含匹配（name_pattern）和/或文件内容关键词搜索（content_pattern），支持递归。默认跳过隐藏文件与目录（名字以 . 开头）以及 build/node_modules/generated/__pycache__ 等常见产物目录。注意：name_pattern 是子串包含匹配，不是 glob 通配符。可设置 context_lines 返回匹配行上下文的代码片段，作为 edit_file 的内容锚定。"
    string("directory") {
        description = "搜索根目录（必须是目录路径，不填则为 filesDir）"
        required = false
    }
    string("path") {
        description = "directory 的别名，兼容旧调用（必须是目录路径，不能是文件路径）"
        required = false
    }
    string("name_pattern") {
        description = "文件名包含匹配（大小写不敏感），如 .kt、report、README。注意：不是 glob 通配符，'*.html' 会字面查找文件名含 '*.html' 的文件而不会匹配 .html 结尾的文件，应直接写 'html'"
        required = false
    }
    string("content_pattern") {
        description = "文件内容关键词（大小写不敏感），返回含该词的行号 + 行内容"
        required = false
    }
    string("recursive") {
        description = "是否递归子目录，true（默认）或 false"
        required = false
    }
    integer("max_results") {
        description = "最多返回条目数，默认 50"
        required = false
    }
    integer("context_lines") {
        description = "匹配行前后各返回多少行上下文（默认 0，推荐 3-5）。返回的 context 字段可直接作为 edit_file 的 old_string 使用，实现内容锚定定位。"
        required = false
    }
    boolean("text") {
        description = "是否强制按文本搜索二进制文件（默认 false：自动跳过含 NUL 等二进制特征的文件，ripgrep 风格）。"
        required = false
    }
    string("return_format") {
        description = "返回格式：legacy（默认，保持现有 results 结构）或 json（返回结构化 matches）"
        required = false
        enumValues = listOf("legacy", "json")
    }
    handler { args ->
        val dirPath        = args["directory"]?.jsonPrimitive?.content ?: args["path"]?.jsonPrimitive?.content ?: ""
        val namePattern    = args["name_pattern"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
        val contentPattern = args["content_pattern"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
        val recursive      = args["recursive"]?.jsonPrimitive?.content != "false"
        val maxResults     = args["max_results"]?.jsonPrimitive?.content?.toIntOrNull() ?: 50
        val contextLines   = args["context_lines"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        val textMode       = args["text"]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true
        val returnFormat   = args["return_format"]?.jsonPrimitive?.content ?: "legacy"
        val structured     = returnFormat == "json"

        withContext(Dispatchers.IO) {
            if (namePattern == null && contentPattern == null)
                return@withContext """{"error":"至少提供 name_pattern 或 content_pattern 之一"}"""
            if (structured && contentPattern == null)
                return@withContext """{"error":"return_format=json 需要提供 content_pattern。"}"""

            val (target, err) = if (dirPath.isEmpty())
                FileTarget.FileRef(context.filesDir) to null
            else
                resolveTarget(context, dirPath)

            if (err != null) return@withContext """{"error":"$err"}"""

            val results = mutableListOf<String>()

            when (target) {
                is FileTarget.FileRef -> {
                    val dir = target.file
                    if (!dir.exists())    return@withContext """{"error":"目录不存在: ${dir.absolutePath}"}"""
                    if (!dir.isDirectory) return@withContext """{"error":"不是目录: ${dir.absolutePath}"}"""
                    val files: Sequence<File> =
                        if (recursive) dir.walkTopDown()
                            .onEnter { !isSkippedSearchName(it.name) }
                            .filter {
                                !isSkippedSearchName(it.name) &&
                                    try { it.isFile } catch (_: Exception) { false }
                            }
                        else (dir.listFiles()
                            ?.filter {
                                !isSkippedSearchName(it.name) &&
                                    try { it.isFile } catch (_: Exception) { false }
                            }
                            ?: emptyList()).asSequence()
                    for (file in files) {
                        if (results.size >= maxResults) break
                        if (namePattern != null && !file.name.contains(namePattern, ignoreCase = true)) continue
                        if (contentPattern != null) {
                            if (results.size < maxResults) {
                                // 流式搜索：不再 readLines() 整份文件 + allLines.joinToString 再判二进制。
                                val res = runCatching {
                                    file.bufferedReader(Charsets.UTF_8).use { reader ->
                                        StreamingSearch.grep(
                                            reader,
                                            Regex(Regex.escape(contentPattern), setOf(RegexOption.IGNORE_CASE)),
                                            contextLines.coerceAtLeast(0),
                                            maxResults - results.size,
                                            collectDetails = true,
                                            binaryCheck = !textMode,
                                        )
                                    }
                                }.getOrNull()
                                if (res != null && !res.binary) {
                                    appendSearchMatches(
                                        file.absolutePath, structured, contextLines, res, results, maxResults
                                    )
                                }
                            }
                        } else {
                            val fileSize = try { file.length() } catch (_: Exception) { 0L }
                            results.add("""{"path":"${file.absolutePath}","size":$fileSize}""")
                        }
                    }
                }
                is FileTarget.SafRef -> {
                    val doc = target.doc
                    if (!doc.exists())    return@withContext """{"error":"目录不存在: ${target.displayPath}"}"""
                    if (!doc.isDirectory) return@withContext """{"error":"不是目录: ${target.displayPath}"}"""
                    searchSafRecursive(context, doc, namePattern, contentPattern, recursive, maxResults, contextLines, textMode, structured, results)
                }
                is FileTarget.None -> return@withContext """{"error":"无权限访问该路径"}"""
            }

            if (structured) {
                """{"count":${results.size},"matches":[${results.joinToString(",")}] }""".replace("] }", "]}")
            } else {
                """{"count":${results.size},"results":[${results.joinToString(",")}]}"""
            }
        }
    }
}

/** 把 StreamingSearch 的命中按 search_files 的 legacy / structured 形状写入 results。 */
private fun appendSearchMatches(
    displayPath: String,
    structured: Boolean,
    contextLines: Int,
    result: StreamingSearch.Result,
    results: MutableList<String>,
    maxResults: Int,
) {
    for (m in result.matches) {
        if (results.size >= maxResults) break
        val ctx = m.context ?: listOf(m.text)
        val start = m.contextStartLine
        val end = start + ctx.size - 1
        if (structured) {
            results.add("""{"file":${JsonPrimitive(displayPath)},"start_line":$start,"end_line":$end,"content":${JsonPrimitive(ctx.joinToString("\n"))}}""")
        } else if (contextLines > 0) {
            val ctxText = ctx.mapIndexed { i, l ->
                if (i == m.matchOffset) "★ $l" else "  $l"
            }.joinToString("\n")
            results.add("""{"path":"$displayPath","line":${m.line},"text":${JsonPrimitive(m.text.trim().take(300))},"context":${JsonPrimitive(ctxText)},"context_start":$start,"context_end":$end}""")
        } else {
            results.add("""{"path":"$displayPath","line":${m.line},"text":${JsonPrimitive(m.text.trim().take(300))}}""")
        }
    }
}

/** 递归搜索 SAF DocumentFile 目录。 */
private fun searchSafRecursive(
    context: Context,
    dir: DocumentFile,
    namePattern: String?,
    contentPattern: String?,
    recursive: Boolean,
    maxResults: Int,
    contextLines: Int,
    textMode: Boolean,
    structured: Boolean,
    results: MutableList<String>
) {
    for (child in dir.listFiles()) {
        if (results.size >= maxResults) break
        if (isSkippedSearchName(child.name ?: "")) continue
        if (child.isDirectory && recursive) {
            searchSafRecursive(context, child, namePattern, contentPattern, true, maxResults, contextLines, textMode, structured, results)
        } else if (child.isFile) {
            val name = child.name ?: continue
            if (namePattern != null && !name.contains(namePattern, ignoreCase = true)) continue
            if (contentPattern != null) {
                if (results.size < maxResults) {
                    val res = runCatching {
                        context.contentResolver.openInputStream(child.uri)
                            ?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                                StreamingSearch.grep(
                                    reader,
                                    Regex(Regex.escape(contentPattern), setOf(RegexOption.IGNORE_CASE)),
                                    contextLines.coerceAtLeast(0),
                                    maxResults - results.size,
                                    collectDetails = true,
                                    binaryCheck = !textMode,
                                )
                            }
                    }.getOrNull()
                    if (res != null && !res.binary) {
                        appendSearchMatches(
                            child.uri.toString(), structured, contextLines, res, results, maxResults
                        )
                    }
                }
            } else {
                results.add("""{"path":"${child.uri}","size":${child.length()}}""")
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  跨文件搜索替换（search_replace）
// ─────────────────────────────────────────────────────────────

/** search_replace 的候选文件句柄：展示路径 + 读 + 写，统一 File 与 SAF 两种底层。 */
private class ReplaceableFile(
    val displayPath: String,
    val read: () -> String,
    val save: (String) -> Unit
)

/** 递归收集 SAF DocumentFile 目录下的候选文件（按 namePattern 过滤）。 */
private fun collectSafCandidates(
    dir: DocumentFile,
    namePattern: String?,
    recursive: Boolean,
    maxFiles: Int,
    out: MutableList<ReplaceableFile>
) {
    for (child in dir.listFiles()) {
        if (out.size >= maxFiles) break
        if (isSkippedSearchName(child.name ?: "")) continue
        if (child.isDirectory && recursive) {
            collectSafCandidates(child, namePattern, true, maxFiles, out)
        } else if (child.isFile) {
            val name = child.name ?: continue
            if (namePattern != null && !name.contains(namePattern, ignoreCase = true)) continue
            out.add(
                ReplaceableFile(
                    child.uri.toString(),
                    { SafManager.readText(child) },
                    { SafManager.writeText(child, it) }
                )
            )
        }
    }
}

/**
 * 跨文件批量搜索替换：在目录下递归搜索所有包含 old_string 的文件（可按 name_pattern 过滤），
 * 对每个命中文件把 old_string 替换为 new_string。等价于「search_files + 多次 multi_edit」一次完成，
 * 显著减少来回轮数。dry_run=true 时仅预览命中文件与匹配数、不写盘。
 */
fun searchReplaceTool(context: Context): ToolDef = tool("search_replace") {
    description = "跨文件批量搜索替换：在目录下递归搜索所有包含 old_string 的文件（可按 name_pattern 过滤），对每个命中文件把 old_string 替换为 new_string。等价于 search_files + 多次 multi_edit 一次完成，显著减少往返。dry_run=true 仅预览命中文件与匹配数、不写盘（默认 false，会写盘）。"
    string("directory") {
        description = "搜索根目录（必须是目录路径，不填则默认为 filesDir）"
        required = false
    }
    string("path") {
        description = "directory 的别名，兼容旧调用（必须是目录路径，不能是文件路径）"
        required = false
    }
    string("name_pattern") {
        description = "文件名包含过滤（大小写不敏感），如 .kt、README"
        required = false
    }
    string("old_string") {
        description = "要被替换的精确原文（跨文件统一的搜索目标）。必须是文件中的精确内容（忽略 CRLF/LF 差异），不做模糊匹配。"
        required = true
        multiLine = true
    }
    string("new_string") {
        description = "替换后的新内容（跨文件统一）"
        required = true
        multiLine = true
    }
    boolean("recursive") {
        description = "是否递归子目录（默认 true）"
        required = false
    }
    boolean("replace_all") {
        description = "是否替换每文件中的所有匹配（默认 true）；false 只替换每文件第一处"
        required = false
    }
    boolean("dry_run") {
        description = "仅预览命中文件与匹配数、不写盘（默认 false）"
        required = false
    }
    integer("max_files") {
        description = "最多处理的文件数上限（默认 20，防止误伤大量文件）"
        required = false
    }

    handler { args ->
        val directory   = args["directory"]?.jsonPrimitive?.content ?: args["path"]?.jsonPrimitive?.content ?: ""
        val namePattern = args["name_pattern"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
        val oldString   = args.requireStr("old_string", "search_replace")
        val newString   = args.requireStr("new_string", "search_replace")
        val recursive   = args["recursive"]?.jsonPrimitive?.content != "false"
        val replaceAll  = args["replace_all"]?.jsonPrimitive?.content != "false"
        val dryRun      = args["dry_run"]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true
        val maxFiles    = args["max_files"]?.jsonPrimitive?.content?.toIntOrNull() ?: 20

        withContext(Dispatchers.IO) {
            runCatching {
                if (oldString.isEmpty())
                    return@runCatching """{"error":"old_string 不能为空。"}"""
                if (newString == oldString)
                    return@runCatching """{"error":"old_string 与 new_string 相同，无需替换。"}"""

                val (target, err) = if (directory.isEmpty())
                    FileTarget.FileRef(context.filesDir) to null
                else
                    resolveTarget(context, directory)
                if (err != null) return@runCatching """{"error":"$err"}"""

                // 收集候选文件（FileRef / SafRef 统一为 ReplaceableFile）
                val candidates = ArrayList<ReplaceableFile>()
                when (target) {
                    is FileTarget.FileRef -> {
                        val dir = target.file
                        if (!dir.exists()) return@runCatching """{"error":"目录不存在: ${dir.absolutePath}"}"""
                        if (!dir.isDirectory) return@runCatching """{"error":"不是目录: ${dir.absolutePath}"}"""
                        val files: Sequence<File> =
                            if (recursive) dir.walkTopDown().filter {
                                try { it.isFile } catch (_: Exception) { false }
                            }
                            else (dir.listFiles()?.filter {
                                try { it.isFile } catch (_: Exception) { false }
                            } ?: emptyList()).asSequence()
                        for (file in files) {
                            if (candidates.size >= maxFiles) break
                            if (namePattern != null && !file.name.contains(namePattern, ignoreCase = true)) continue
                            candidates.add(
                                ReplaceableFile(
                                    file.absolutePath,
                                    { file.readText(Charsets.UTF_8) },
                                    { writeFileAtomic(file, it) }
                                )
                            )
                        }
                    }
                    is FileTarget.SafRef -> {
                        val doc = target.doc
                        if (!doc.exists()) return@runCatching """{"error":"目录不存在: ${target.displayPath}"}"""
                        if (!doc.isDirectory) return@runCatching """{"error":"不是目录: ${target.displayPath}"}"""
                        collectSafCandidates(doc, namePattern, recursive, maxFiles, candidates)
                    }
                    is FileTarget.None -> return@runCatching """{"error":"无权限访问该路径"}"""
                }

                val modified = ArrayList<String>()
                var totalReplacements = 0
                for (c in candidates) {
                    if (modified.size >= maxFiles) break
                    val text = runCatching { c.read() }.getOrNull() ?: continue
                    if (looksBinary(text)) continue

                    val result = replaceAllOccurrences(text, oldString, newString)
                    if (result.replacedCount == 0) continue

                    val finalText: String
                    val count: Int
                    if (replaceAll || result.replacedCount == 1) {
                        finalText = result.newText
                        count = result.replacedCount
                    } else {
                        // 只替换第一处：已确认存在精确匹配，applySingleEdit 走精确路径（不会触发模糊回退）
                        val single = applySingleEdit(text, EditSpec(oldString, newString, occurrence = 1))
                        if (single is SingleEditResult.Ok) {
                            finalText = single.newText
                            count = 1
                        } else continue
                    }

                    totalReplacements += count
                    if (dryRun) {
                        modified.add("""{"path":${JsonPrimitive(c.displayPath)},"replacements":$count}""")
                    } else {
                        EditHistory.record(context, c.displayPath, text, existed = true)
                        c.save(finalText)
                        modified.add("""{"path":${JsonPrimitive(c.displayPath)},"replacements":$count,"sha256":"${sha256(finalText)}"}""")
                    }
                }

                """{"ok":true,"dry_run":$dryRun,"files_modified":${modified.size},"total_replacements":$totalReplacements,"files":[${modified.joinToString(",")}]}"""
            }.getOrElse { e -> """{"error":"search_replace 失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  Glob 模式匹配文件搜索
// ─────────────────────────────────────────────────────────────

// 使用通配符模式搜索文件，如 **/*.kt、app/src/**/*.json。
// 底层使用 java.nio.file.FileSystem#getPathMatcher 进行 glob 匹配，支持递归搜索。
fun globTool(context: Context): ToolDef = tool("glob") {
    description = "使用通配符模式搜索文件，如 **/*.kt、src/**/*.json。支持递归搜索，返回匹配文件路径列表。"
    string("pattern") {
        description = "通配符模式，如 **/*.kt（匹配所有 .kt 文件）、**/build/**（匹配 build 目录下所有文件）"
        required = true
    }
    string("directory") {
        description = "搜索根目录（不填则为 filesDir）。支持绝对路径和相对路径。"
        required = false
    }
    integer("max_results") {
        description = "最多返回条目数，默认 50，最大 500"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val pattern   = args.requireStr("pattern", "glob")
                val dirPath   = args["directory"]?.jsonPrimitive?.content ?: ""
                val maxResult = (args["max_results"]?.jsonPrimitive?.content?.toIntOrNull() ?: 50).coerceIn(1, 500)

                val (target, err) = if (dirPath.isEmpty())
                    FileTarget.FileRef(context.filesDir) to null
                else
                    resolveTarget(context, dirPath)
                if (err != null) return@runCatching """{"error":"$err"}"""

                // 用本文件的 globToRegex，而不是 java.nio 的 FileSystems.getPathMatcher：
                // java.nio.file 是 API 26 才有的类（minSdk=24），Android 7.x 上调用会抛
                // NoClassDefFoundError，整个 glob 工具直接不可用。顺带去掉「两份 glob 语义」：
                // grep 的文件名过滤本来就用 globToRegex，两处对 `**`/`{}` 的解释不该分叉。
                val matcher = globToRegex(pattern)
                val results = mutableListOf<String>()

                when (target) {
                    is FileTarget.FileRef -> {
                        val dir = target.file
                        if (!dir.exists())    return@runCatching """{"error":"目录不存在: ${dir.absolutePath}"}"""
                        if (!dir.isDirectory) return@runCatching """{"error":"不是目录: ${dir.absolutePath}"}"""
                        dir.walkTopDown().forEach { f ->
                            if (results.size >= maxResult) return@forEach
                            if (matcher.matches(f.absolutePath)) {
                                val type = if (f.isDirectory) "dir" else "file"
                                val size = if (f.isFile) ",\"size\":${f.length()}" else ""
                                results.add("""{"path":"${f.absolutePath}","type":"$type"$size}""")
                            }
                        }
                    }
                    is FileTarget.SafRef -> {
                        val doc = target.doc
                        if (!doc.exists())    return@runCatching """{"error":"目录不存在: ${target.displayPath}"}"""
                        if (!doc.isDirectory) return@runCatching """{"error":"不是目录: ${target.displayPath}"}"""
                        globSafRecursive(doc, matcher, maxResult, results)
                    }
                    is FileTarget.None -> return@runCatching """{"error":"无权限访问该路径"}"""
                }

                val msg = if (results.size >= maxResult) "（结果过多，仅显示前 $maxResult 条）" else ""
                """{"count":${results.size},"pattern":"$pattern","results":[${results.joinToString(",")}]${if (msg.isNotEmpty()) ",\"message\":\"$msg\"" else ""}}"""
            }.getOrElse { e -> """{"error":"glob 搜索失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/**
 * Grep 工具：正则内容搜索（ripgrep 风格）。区别于 search_files 的子串匹配，本工具用正则表达式
 * 匹配文件内容，并支持 glob 文件名过滤、大小写不敏感、三种输出模式（content / files_with_matches / count）。
 * context 字段返回原始文本（无 ★/空格前缀），可直接用于 edit_file 的 old_string；match_line_in_context 标记匹配行位置。
 */

/**
 * 判断文本是否疑似二进制文件。
 *
 * 信号（ripgrep 风格，以 NUL 字节为最可靠标志）：
 *  - 文本中含 U+0000（来自二进制里的 0x00 字节，UTF-8 解码后原样保留）→ 直接判二进制；
 *  - 兜底：不可打印控制字符（排除常见的 \t \n \r \f）占比超过阈值（默认 10%）→ 判二进制。
 *
 * 说明：U+FFFD（替换符，来自非法 UTF-8 字节）是可打印字符，不会被上述规则误伤；
 * 含 NUL 的真实二进制文件已被主信号覆盖。纯 U+FFFD、不含 NUL 的极端二进制可能漏判，与 ripgrep 行为一致。
 */
private fun looksBinary(text: String, threshold: Double = 0.10): Boolean {
    if (text.isEmpty()) return false
    if ('\u0000' in text) return true
    var ctrl = 0
    for (c in text) {
        val code = c.code
        val isControl = code in 0x00..0x08 || code in 0x0B..0x0C || code in 0x0E..0x1F || code == 0x7F
        if (isControl) ctrl++
    }
    return ctrl.toDouble() / text.length > threshold
}

fun grepTool(context: Context): ToolDef = tool("grep") {
    description = """正则内容搜索（ripgrep 风格）。与 search_files 的子串匹配不同，本工具用正则表达式匹配文件内容，并支持：
- glob 文件名过滤（如 *.kt、**/*.md）
- ignore_case 大小写不敏感
- output_mode：content（默认，逐行返回 路径/行号/内容/可选上下文）、files_with_matches（仅文件路径）、count（每文件匹配数）
- context_lines > 0 时返回 context 字段（原始文本，无额外前缀），可直接作为 edit_file 的 old_string；match_line_in_context 指示匹配行在 context 中的位置（1-based）
单行编辑：用 text 字段作 old_string；多行编辑：用 context 字段作 old_string（context 保留原始缩进和换行，无需修改）。"""
    string("pattern") {
        description = "正则表达式（Kotlin/Java 正则语法）。例：\"fun \\\\w+\"、\"TODO|FIXME\"、\"\\\\d{4}-\\\\d{2}-\\\\d{2}\"。"
        required = true
    }
    string("path") {
        description = "搜索的文件或目录路径；省略则搜索应用私有目录 filesDir。传文件则只搜该文件。"
        required = false
    }
    boolean("text") {
        description = "是否强制按文本搜索二进制文件（默认 false：自动跳过含 NUL 等二进制特征的文件，ripgrep 风格）。"
        required = false
    }
    string("glob") {
        description = "仅搜索文件名匹配该 glob 的文件，如 *.kt、**/*.md、src/**/*.kt。省略则不过滤。"
        required = false
    }
    boolean("ignore_case") {
        description = "是否大小写不敏感，默认 false"
        required = false
    }
    string("output_mode") {
        description = "输出模式：content（默认，逐行）/ files_with_matches（仅文件路径）/ count（每文件匹配数）"
        required = false
        enumValues = listOf("content", "files_with_matches", "count")
    }
    integer("context_lines") {
        description = "匹配行前后各返回多少行上下文（默认 0，推荐 2-3）。仅 output_mode=content 生效。"
        required = false
    }
    integer("head_limit") {
        description = "最多返回的匹配/文件数，默认 50；设为 0 表示不限制。"
        required = false
    }
    handler { args ->
        val pattern      = args.requireStr("pattern", "grep")
        val pathArg      = args["path"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
        val glob         = args["glob"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
        val ignoreCase   = args["ignore_case"]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true
        val outputMode   = args["output_mode"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() } ?: "content"
        val contextLines = (args["context_lines"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val headLimit    = (args["head_limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 50).coerceAtLeast(0)
        val textMode     = args["text"]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true

        withContext(Dispatchers.IO) {
            runCatching {
                if (pattern.isEmpty()) return@runCatching """{"error":"pattern 不能为空"}"""
                // 先编译正则，非法直接报错（早于任何文件 IO）
                val regex = runCatching {
                    Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
                }.getOrElse { e -> return@runCatching """{"error":"正则表达式无效: ${e.message?.take(120)?.replace("\"", "'")}"}""" }
                val globRegex = glob?.let { globToRegex(it) }

                val (target, err) = if (pathArg.isNullOrEmpty())
                    FileTarget.FileRef(context.filesDir) to null
                else resolveTarget(context, pathArg)
                if (err != null) return@runCatching """{"error":"$err"}"""

                val results = mutableListOf<String>()
                var hitLimit = false

                // 流式搜索：文件只扫一遍，内存只保留「上下文环形窗口 + 已收集的匹配详情」。
                // 旧实现 readText() + lines() 整文件进堆，目录里一个大文件就能 OOM。
                fun searchFileDisplay(displayPath: String, open: () -> java.io.Reader?) {
                    if (hitLimit) return
                    val reader = runCatching { open() }.getOrNull() ?: return
                    val needDetails = outputMode == "content"
                    val maxMatches = when {
                        needDetails -> if (headLimit > 0) (headLimit - results.size).coerceAtLeast(1) else 0
                        outputMode == "files_with_matches" -> 1
                        else -> 0
                    }
                    val res = runCatching {
                        reader.use {
                            StreamingSearch.grep(
                                it, regex, contextLines, maxMatches, needDetails,
                                binaryCheck = !textMode,
                            )
                        }
                    }.getOrNull() ?: return
                    if (res.binary || res.totalMatches == 0) return
                    when (outputMode) {
                        "files_with_matches" -> {
                            results.add("""{"path":${JsonPrimitive(displayPath)}}""")
                            if (headLimit > 0 && results.size >= headLimit) hitLimit = true
                        }
                        "count" -> {
                            results.add("""{"path":${JsonPrimitive(displayPath)},"count":${res.totalMatches}}""")
                            if (headLimit > 0 && results.size >= headLimit) hitLimit = true
                        }
                        else -> {
                            for (m in res.matches) {
                                if (hitLimit) break
                                val frag = if (contextLines > 0) {
                                    val ctxLines = m.context ?: listOf(m.text)
                                    // 不加 ★ / 空格前缀，保留原始内容，context 可直接用作 edit_file 的 old_string
                                    val ctx = ctxLines.joinToString("\n")
                                    val start = m.contextStartLine
                                    val end = start + ctxLines.size - 1
                                    ""","context":${JsonPrimitive(ctx)},"context_start":$start,"context_end":$end,"match_line_in_context":${m.matchOffset + 1}"""
                                } else ""
                                results.add("""{"path":${JsonPrimitive(displayPath)},"line":${m.line},"text":${JsonPrimitive(m.text.take(GREP_LINE_MAX_CHARS))}$frag}""")
                                if (headLimit > 0 && results.size >= headLimit) hitLimit = true
                            }
                            if (res.truncated) hitLimit = true
                        }
                    }
                }

                when (target) {
                    is FileTarget.FileRef -> {
                        val f = target.file
                        if (!f.exists()) return@runCatching """{"error":"路径不存在: ${f.absolutePath}"}"""
                        if (f.isFile) {
                            searchFileDisplay(f.absolutePath) { f.bufferedReader(Charsets.UTF_8) }
                        } else if (f.isDirectory) {
                            val globHasPath = glob != null && '/' in glob
                            f.walkTopDown().filter {
                                try { it.isFile } catch (_: Exception) { false }
                            }.forEach { file ->
                                if (hitLimit) return@forEach
                                if (globRegex != null) {
                                    val matchTarget = if (globHasPath)
                                        runCatching { file.relativeTo(f).path.replace('\\', '/') }.getOrDefault(file.name)
                                    else
                                        file.name
                                    if (!globRegex.matches(matchTarget)) return@forEach
                                }
                                searchFileDisplay(file.absolutePath) { file.bufferedReader(Charsets.UTF_8) }
                            }
                        } else return@runCatching """{"error":"既不是文件也不是目录: ${f.absolutePath}"}"""
                    }
                    is FileTarget.SafRef -> {
                        if (target.doc.isFile) {
                            // 单个 SAF 文件：直接搜索
                            searchFileDisplay(target.displayPath) {
                                runCatching {
                                    context.contentResolver.openInputStream(target.doc.uri)
                                        ?.bufferedReader(Charsets.UTF_8)
                                }.getOrNull()
                            }
                        } else if (target.doc.isDirectory) {
                            // SAF 目录：递归搜索
                            hitLimit = grepSafRecursive(
                                target.doc, regex, globRegex, glob, outputMode, contextLines,
                                headLimit, results, textMode,
                            ) { doc ->
                                runCatching {
                                    context.contentResolver.openInputStream(doc.uri)
                                        ?.bufferedReader(Charsets.UTF_8)
                                }.getOrNull()
                            }
                        }
                    }
                    is FileTarget.None -> return@runCatching """{"error":"无权限访问该路径"}"""
                }

                val modeNote = if (outputMode == "content") "" else ""","output_mode":${JsonPrimitive(outputMode)}"""
                """{"count":${results.size},"pattern":${JsonPrimitive(pattern)},"truncated":$hitLimit$modeNote,"results":[${results.joinToString(",")}]}"""
            }.getOrElse { e -> """{"error":"grep 失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

/** SAF 目录递归正则搜索（grep 工具用）。返回是否因 head_limit 而截断。 */
private fun grepSafRecursive(
    dir: DocumentFile,
    regex: Regex,
    globRegex: Regex?,
    glob: String?,
    outputMode: String,
    contextLines: Int,
    headLimit: Int,
    results: MutableList<String>,
    textMode: Boolean,
    openReader: (DocumentFile) -> java.io.Reader?,
): Boolean {
    var limited = false
    val globHasPath = glob != null && '/' in glob
    fun recurse(doc: DocumentFile, relDir: String) {
        if (limited) return
        for (child in doc.listFiles()) {
            if (limited) return
            val name = child.name ?: continue
            val childRel = if (relDir.isEmpty()) name else "$relDir/$name"
            if (child.isDirectory) {
                recurse(child, childRel)
            } else if (child.isFile) {
                if (globRegex != null) {
                    val matchTarget = if (globHasPath) childRel else name
                    if (!globRegex.matches(matchTarget)) continue
                }
                val reader = runCatching { openReader(child) }.getOrNull() ?: continue
                val needDetails = outputMode == "content"
                val maxMatches = when {
                    needDetails -> if (headLimit > 0) (headLimit - results.size).coerceAtLeast(1) else 0
                    outputMode == "files_with_matches" -> 1
                    else -> 0
                }
                val res = runCatching {
                    reader.use {
                        StreamingSearch.grep(
                            it, regex, contextLines, maxMatches, needDetails,
                            binaryCheck = !textMode,
                        )
                    }
                }.getOrNull() ?: continue
                if (res.binary || res.totalMatches == 0) continue
                val displayPath = child.uri.toString()
                when (outputMode) {
                    "files_with_matches" -> {
                        results.add("""{"path":${JsonPrimitive(displayPath)}}""")
                        if (headLimit > 0 && results.size >= headLimit) limited = true
                    }
                    "count" -> {
                        results.add("""{"path":${JsonPrimitive(displayPath)},"count":${res.totalMatches}}""")
                        if (headLimit > 0 && results.size >= headLimit) limited = true
                    }
                    else -> {
                        for (m in res.matches) {
                            if (limited) break
                            val frag = if (contextLines > 0) {
                                val ctxLines = m.context ?: listOf(m.text)
                                val ctx = ctxLines.mapIndexed { i, l ->
                                    if (i == m.matchOffset) "★ $l" else "  $l"
                                }.joinToString("\n")
                                val start = m.contextStartLine
                                val end = start + ctxLines.size - 1
                                ""","context":${JsonPrimitive(ctx)},"context_start":$start,"context_end":$end"""
                            } else ""
                            // 单行截断用与 read_file 一致的上限（dsh 的 READ_MAX_LINE_LENGTH 是 2000，
                            // 我们原来 500 —— 长行被砍掉 3/4，模型看到的是残句。）
                            results.add("""{"path":${JsonPrimitive(displayPath)},"line":${m.line},"text":${JsonPrimitive(m.text.take(GREP_LINE_MAX_CHARS))}$frag}""")
                            if (headLimit > 0 && results.size >= headLimit) limited = true
                        }
                        if (res.truncated) limited = true
                    }
                }
            }
        }
    }
    recurse(dir, "")
    return limited
}

/**
 * 把 glob 转为正则：`*`、`?`、`**`、`[...]`、`{a,b}`。
 *
 * 为什么自己实现而不是用 `FileSystems.getPathMatcher("glob:...")`：`java.nio.file` 是
 * **API 26** 才有的类，而 minSdk=24 且未开 desugaring —— Android 7.x 上调用直接抛
 * `NoClassDefFoundError`（是 Error，`catch (e: Exception)` 抓不住），整个工具不可用。
 *
 * 本函数同时服务 `grep` 的文件名过滤与 `glob` 工具的路径匹配：两处必须由同一份实现
 * 保证语义一致，否则「同一个 pattern 在 grep 能匹配、在 glob 匹配不到」。
 *
 * 语义对齐 java.nio 的 glob：`*`/`?`/`[...]` 都**不跨** `/`，只有 `**` 跨；
 * `[!abc]` 是取反；`{}` 只做一层展开（与 nio 一致）。
 *
 * 分隔符一律按 `/`：本工具只在 Android 上跑，`File.walkTopDown()` 给出的绝对路径与
 * SAF 拼出的 childPath 都是 `/` 分隔。Windows 上的单测喂的是相对 POSIX 路径。
 */
internal fun globToRegex(glob: String): Regex {
    val sb = StringBuilder()
    sb.append("^")
    var i = 0
    while (i < glob.length) {
        when (val c = glob[i]) {
            '*' -> {
                if (i + 1 < glob.length && glob[i + 1] == '*') {
                    sb.append(".*")
                    i += 2
                    if (i < glob.length && glob[i] == '/') i++
                    continue
                } else sb.append("[^/]*")
            }
            '?' -> sb.append("[^/]")
            '[' -> {
                // 字符类原样搬进正则；glob 的取反写法 `[!abc]` 要翻成 `[^abc]`。
                val end = glob.indexOf(']', i + 1)
                if (end < 0) {
                    sb.append(java.util.regex.Pattern.quote("["))
                } else {
                    var body = glob.substring(i + 1, end)
                    if (body.startsWith("!")) body = "^" + body.substring(1)
                    sb.append('[').append(body.replace("\\", "\\\\")).append(']')
                    i = end
                }
            }
            '{' -> {
                val end = glob.indexOf('}', i + 1)
                if (end < 0) {
                    sb.append(java.util.regex.Pattern.quote("{"))
                } else {
                    sb.append("(?:")
                    glob.substring(i + 1, end).split(',').forEachIndexed { idx, alt ->
                        if (idx > 0) sb.append('|')
                        // 分支里可能还有 `*`（如 {*.kt,*.java}），按同一规则展开。
                        sb.append(alt.split('*').joinToString("[^/]*") { java.util.regex.Pattern.quote(it) })
                    }
                    sb.append(')')
                    i = end
                }
            }
            else -> sb.append(java.util.regex.Pattern.quote(c.toString()))
        }
        i++
    }
    sb.append("\$")
    return Regex(sb.toString())
}

/** 递归在 SAF DocumentFile 中执行 glob 匹配。 */
private fun globSafRecursive(
    dir: DocumentFile,
    matcher: Regex,
    maxResults: Int,
    results: MutableList<String>,
    parentPath: String = ""
) {
    for (child in dir.listFiles()) {
        if (results.size >= maxResults) break
        val name = child.name ?: continue
        val childPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
        if (child.isDirectory) {
            // 目录也匹配 glob
            if (matcher.matches(childPath)) {
                results.add("""{"path":"${child.uri}","type":"dir"}""")
            }
            globSafRecursive(child, matcher, maxResults, results, childPath)
        } else if (child.isFile) {
            if (matcher.matches(childPath)) {
                results.add("""{"path":"${child.uri}","type":"file","size":${child.length()}}""")
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  SAF 安全访问工具
// ─────────────────────────────────────────────────────────────

/**
 * 打开系统目录选择器，授权访问指定目录（SAF 安全访问，无需存储权限）。
 * 授权后会持久化，后续文件操作自动走 SAF。
 */
fun safOpenDirectory(context: Context): ToolDef = tool("saf_open_directory") {
    description = "通过系统文件选择器安全授权访问一个目录（SAF），无需存储权限。授权后该目录下的文件操作（read_file/write_file/list_files 等）自动走安全访问通道。"
    string("path") {
        description = "建议的目录路径（如 /sdcard/gk），用于后续文件操作时匹配。不填则使用选择器返回的显示名称。"
        required = false
    }
    handler { args ->
        val suggestedPath = args["path"]?.jsonPrimitive?.content
        withContext(Dispatchers.Main) {
            try {
                val uri = SafManager.requestDirectoryAccess()
                if (uri != null) {
                    // 用建议路径或 URI 的最后一段作为显示名
                    val displayPath = suggestedPath ?: uri.lastPathSegment ?: uri.toString()
                    SafManager.saveRoot(displayPath, uri)
                    val roots = SafManager.getAllRoots()
                    val rootsJson = roots.joinToString(",") { "\"${it.first}\"" }
                    """{"ok":true,"path":"$displayPath","uri":"$uri","saf_roots":[$rootsJson]}"""
                } else {
                    """{"ok":false,"message":"用户取消了目录选择"}"""
                }
            } catch (e: Exception) {
                """{"error":"启动目录选择器失败: ${e.message}"}"""
            }
        }
    }
}

/**
 * 列出已授权的 SAF 根目录。
 */
fun safListRoots(context: Context): ToolDef = tool("saf_list_roots") {
    description = "列出所有已通过 SAF 授权的根目录。"
    handler {
        withContext(Dispatchers.IO) {
            val roots = SafManager.getAllRoots()
            if (roots.isEmpty()) return@withContext """{"roots":[],"message":"没有已授权的 SAF 根目录。使用 saf_open_directory 授权一个目录。"}"""
            val entries = roots.joinToString(",") { (path, uri) ->
                """{"path":"$path","uri":"$uri"}"""
            }
            """{"roots":[$entries]}"""
        }
    }
}

/**
 * 移除已授权的 SAF 根目录。
 */
fun safRemoveRoot(context: Context): ToolDef = tool("saf_remove_root") {
    description = "移除一个已授权的 SAF 根目录。"
    string("path") { description = "要移除的根目录路径（与 saf_open_directory 或 saf_list_roots 中显示的路径一致）" }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "saf_remove_root")
                val ok = SafManager.removeRoot(path)
                if (ok) """{"ok":true,"message":"已移除: $path"}"""
                else """{"error":"未找到该 SAF 根目录: $path"}"""
            }.getOrElse { e -> """{"error":"移除失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}
