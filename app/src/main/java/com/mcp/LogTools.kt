package com.mcp

import android.content.Context
import com.mcp.toolbox.tool
import com.mcp.toolbox.ToolDef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * 日志分析工具集。
 *
 * 提供日志查看和分析功能。
 */
fun logTools(context: Context): List<ToolDef> = listOf(
    tailLogTool(context),
    analyzeLogTool(context)
)

/**
 * 查看日志文件尾部。
 *
 * 参数：
 * - path (必填): 日志文件路径
 * - lines (可选): 读取行数，默认 50
 *
 * 返回：日志尾部内容
 */
fun tailLogTool(context: Context): ToolDef = tool("tail_log") {
    description = "查看日志文件尾部（默认 50 行）。返回指定行数的日志内容。"
    string("path") {
        description = "日志文件路径（绝对路径）"
        required = true
    }
    integer("lines") {
        description = "读取行数，默认 50，最大 500"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            val path = args.requireStr("path", "tail_log")
            val lines = args["lines"]?.jsonPrimitive?.content?.toIntOrNull()?.coerceIn(1, 500) ?: 50

            val file = File(path)
            if (!file.exists()) {
                return@withContext """{"error":"文件不存在: $path"}"""
            }
            if (!file.canRead()) {
                return@withContext """{"error":"无法读取文件: $path"}"""
            }

            // 读取尾部行：从文件末尾回读，不把整份日志读进内存。
            val content = runCatching {
                com.mcp.core.io.StreamingText.tailLines(file, lines).joinToString("\n")
            }.getOrElse { e ->
                return@withContext """{"error":"读取文件失败: ${e.message?.take(200)?.replace("\"", "'")}"}"""
            }

            val totalLines = runCatching { file.useLines { it.count() } }.getOrElse { 0 }

            buildString {
                appendLine("""{"path":"$path","total_lines":$totalLines,"tail_lines":$lines,"content":""")
                appendLine(content.replace("\"", "\\\""))
                appendLine("\"}")
            }
        }
    }
}

/**
 * 分析日志文件。
 *
 * 参数：
 * - path (必填): 日志文件路径
 * - pattern (可选): 过滤关键词
 * - group_by (可选): 分组方式，error / warning / all（默认 all）
 *
 * 返回：按类型分组的统计结果
 */
fun analyzeLogTool(context: Context): ToolDef = tool("analyze_log") {
    description = "解析日志中的错误/警告/异常，按类型分组统计。"
    string("path") {
        description = "日志文件路径（绝对路径）"
        required = true
    }
    string("pattern") {
        description = "过滤关键词（可选，如 \"Exception\", \"ERROR\"）"
        required = false
    }
    string("group_by") {
        description = "分组方式：error、warning、all（默认 all）"
        required = false
        enumValues = listOf("error", "warning", "all")
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            val path = args.requireStr("path", "analyze_log")
            val pattern = args["pattern"]?.jsonPrimitive?.content.orEmpty()
            val groupBy = args["group_by"]?.jsonPrimitive?.content ?: "all"

            val file = File(path)
            if (!file.exists()) {
                return@withContext """{"error":"文件不存在: $path"}"""
            }
            if (!file.canRead()) {
                return@withContext """{"error":"无法读取文件: $path"}"""
            }

            // 流式逐行分析：旧实现先把整份日志 readLines() 进内存，再为四类各建一份
            // 完整行列表——大日志直接翻几倍。现在每类只留计数与前 20 条样本，行为输出一致。
            val groups = linkedMapOf(
                "errors" to LogGroup(),
                "warnings" to LogGroup(),
                "exceptions" to LogGroup(),
                "others" to LogGroup(),
            )
            var total = 0
            var filteredCount = 0
            val errorPatterns = listOf("ERROR", "FATAL", "CRITICAL", "SEVERE")
            val warningPatterns = listOf("WARN", "WARNING")
            val exceptionPatterns = listOf("Exception", "Throwable", "at ", "Caused by")
            val readResult = runCatching {
                file.useLines { seq ->
                    seq.forEach { line ->
                        total++
                        if (pattern.isNotEmpty() && !line.contains(pattern, ignoreCase = true)) {
                            return@forEach
                        }
                        filteredCount++
                        when {
                            errorPatterns.any { line.contains(it, ignoreCase = true) } ->
                                groups.getValue("errors").add(line)
                            exceptionPatterns.any { line.contains(it) } ->
                                groups.getValue("exceptions").add(line)
                            warningPatterns.any { line.contains(it, ignoreCase = true) } ->
                                groups.getValue("warnings").add(line)
                            else -> groups.getValue("others").add(line)
                        }
                    }
                }
            }
            readResult.getOrElse { e ->
                return@withContext """{"error":"读取文件失败: ${e.message?.take(200)?.replace("\"", "'")}"}"""
            }

            val result = analyzeLogContent(groups, groupBy)
            buildString {
                appendLine("""{"path":"$path","total_lines":$total,"filtered_lines":$filteredCount,"group_by":"$groupBy","analysis":""")
                appendLine(result.replace("\"", "\\\""))
                appendLine("\"}")
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  内部实现
// ─────────────────────────────────────────────────────────────

/** 一个类别的统计：只保留计数与前 20 条样本（样本用于展示，计数用于 total）。 */
private class LogGroup {
    var count: Int = 0
        private set
    val samples = ArrayList<String>(20)

    fun add(line: String) {
        count++
        if (samples.size < 20) samples.add(line)
    }
}

private fun analyzeLogContent(groups: Map<String, LogGroup>, groupBy: String): String {
    // 与旧实现相同的类别顺序/过滤规则；样本来自逐行处理时保留的前 20 条。
    val selected: Map<String, LogGroup> = when (groupBy) {
        "error" -> mapOf("errors" to groups.getValue("errors"), "exceptions" to groups.getValue("exceptions"))
        "warning" -> mapOf("warnings" to groups.getValue("warnings"))
        else -> mapOf(
            "errors" to groups.getValue("errors"),
            "warnings" to groups.getValue("warnings"),
            "exceptions" to groups.getValue("exceptions"),
            "others" to groups.getValue("others"),
        )
    }

    return buildString {
        appendLine("{")
        selected.forEach { (key, group) ->
            appendLine("  \"$key\": {")
            appendLine("    \"count\": ${group.count},")
            val samples = group.samples.joinToString("\n    ") { "\"${it.replace("\"", "\\\"")}\"" }
            appendLine("    \"samples\": [")
            append(samples)
            if (group.count > 20) {
                appendLine(",")
                appendLine("      \"... (还有 ${group.count - 20} 条)\"")
            } else if (group.samples.isNotEmpty()) {
                appendLine()
            }
            appendLine("    ]")
            appendLine("  },")
        }
        appendLine("}")
    }
}
