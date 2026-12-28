package com.mcp.toolbox

/**
 * `LINE` 档调用协议的展示层入口（历史文件名/函数名，现承载中文四行协议）。
 *
 * 旧 `tool_call:` + `<<< >>>` 行式协议已**彻底弃用**：调用语法、定界块、逐行解析与
 * 剥离算法全部删除，不再保留任何兼容分支。真正的解析在 [parseToolCallCnProtocol]、
 * 剥离在 [stripCnProtocolCalls]（[cnLineProtocol.kt]），二者共用同一套段切分。
 *
 * 本文件只保留两类仍然通用的东西：
 *  - 围栏块识别（[fenceRanges] / [isFencedLine]）：`cnLineProtocol.kt`、
 *    [xmlProtocol.kt]、[jsonProtocol.kt]、[ForeignToolCall.kt] 共用；
 *  - `stripLineProtocolCalls`：稳定的公开入口名，供 DeepSeekApi / WebAutomationClient /
 *    OpenAICompatEndpoint / 前端 JS 调用，避免改名牵动多处接线。
 *
 * ## 区分规则（与提示词一致）
 *  - `//` 前缀行 = 示例/说明，不执行、也不从气泡剥离；
 *  - 代码围栏（``` / ~~~）内的内容**一律**视为示例/演示：不执行，也不从气泡剥离；
 *  - 其余「这是调用」段 = 真调用：执行，并从展示文本中剥离。
 */

/** 围栏行（``` 或 ~~~，可带语言标记；独占一行）。 */
private val FENCE_LINE = Regex("^\\s*(`{3,}|~{3,})\\s*[a-zA-Z0-9_+-]*\\s*$")

/**
 * 围栏块覆盖的行号区间（闭区间，**含首尾围栏行**）。
 * 未闭合的围栏延伸到文本末尾（模型输出被截断时按示例处理，宁可少执行不误执行）。
 */
internal fun fenceRanges(lines: List<String>): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    var i = 0
    while (i < lines.size) {
        if (!FENCE_LINE.matches(lines[i])) { i++; continue }
        var j = i + 1
        while (j < lines.size && !FENCE_LINE.matches(lines[j])) j++
        val end = if (j < lines.size) j else lines.size - 1
        ranges.add(i..end)
        i = end + 1
    }
    return ranges
}

/** 行号是否落在任一围栏块内。 */
internal fun isFencedLine(index: Int, ranges: List<IntRange>): Boolean =
    ranges.any { index in it }

/**
 * 从展示文本中剥离**真调用**的中文四行协议段。
 * 围栏内的段落原样保留（那是模型给用户看的示例/演示）。
 */
fun stripLineProtocolCalls(text: String): String = stripCnProtocolCalls(text)
