@file:JvmName("CnLineProtocol")
package com.mcp.toolbox

import com.mcp.serialization.McpJson
import kotlinx.serialization.json.JsonObject

/**
 * 中文四行工具调用协议 —— `LINE` 档的**现协议**（旧 `tool_call:` + `<<< >>>` 行式已彻底弃用）。
 *
 * ## 格式
 *
 * 四个标签**各自独占一行**，值写在标签下方，靠下一个标签收束：
 *
 * ```
 * 这是调用
 * run_code
 * 轮次
 * call_1
 * 数据
 * {"code":"console.log(\"你好\");"}
 * 作用
 * 打印你好
 * ```
 *
 * - `这是调用`（必填）：工具名，写在下一行，必须严格等于「工具清单」里的名字。
 * - `轮次`（可空可无）：本轮调用 id，写在下一行；整段可省略、可留空，系统自动生成。
 * - `数据`（必填）：**完整参数 JSON 对象**，写在下方，可多行。所有工具参数一律写在这里
 *   （含 `run_code` 的 `description`）；按 JSON 规则转义，多行字符串用 `\n`。
 * - `作用`（可选）：给人看的一句调用说明，写在下一行；**不是工具参数、不进 JSON**。
 *   只取一行，遇空行即收束，其后的内容按正文保留。
 *
 * ## 为什么换成这套
 *
 * 旧行式协议用独占一行的 `>>>` 闭合定界块。DeepSeek 对**助手回复**做 Markdown 渲染，
 * 而 `>>>` 恰是三层块引用前缀（`> > >`）：行首 `>` 被当作引用标记吃掉，独占一行又
 * 无内容 → 渲染成空引用块，屏幕上什么都不显示。Xposed 读屏读的是**渲染后的语义树
 * 文本**，闭合行整行拿不到，块循环一路吃到段尾并吞掉后续元数据（真机截图实证：
 * 用户气泡里 `>>>` 可见、助手回复里同一行消失，只剩 `⋮ ⋮ ⋮` 残留）。
 *
 * 新协议所有行首都是普通中文 / JSON 的 `{`、`"`、空白，**不含任何 Markdown 行级特殊字符**
 * （`>` `<` `#` 反引号 `-` `*` 等），渲染前后文本逐字一致；且完全不需要闭合定界符，
 * 字段边界由「下一个标签行」+ JSON 花括号自配平天然给出。
 *
 * ## 单一真源
 *
 * [splitCnSections] 同时供 [parseToolCallCnProtocol]（执行路径）与
 * [stripCnProtocolCalls]（展示路径）使用 —— 两段共用同一套段边界，
 * 杜绝「执行了却没从气泡剥掉 / 剥掉了却没执行」的前后端漂移。
 */

const val CN_TAG_CALL = "这是调用"
const val CN_TAG_ROUND = "轮次"
const val CN_TAG_DATA = "数据"
const val CN_TAG_NOTE = "作用"

private val CN_TAGS = setOf(CN_TAG_CALL, CN_TAG_ROUND, CN_TAG_DATA, CN_TAG_NOTE)

/** 整行 trim 后严格等于标签才认；`// 这是调用`、`> 这是调用` 等一律不算（演示/引用豁免）。 */
internal fun cnTagOf(line: String): String? = line.trim().takeIf { it in CN_TAGS }

/** 段内一个「标签块」：标签名、标签所在行号、以及标签下方到下一个标签之间的原始值行。 */
internal class CnBlock(val tag: String, val tagLine: Int, val valueLines: List<String>) {
    /** 该块的第一行非空值（工具名 / 轮次 / 作用都只取一行）。 */
    fun firstValue(): String = valueLines.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
}

/** 一个调用段：起止行号（半开区间）+ 有序标签块。 */
internal class CnSection(val startLine: Int, val endExclusive: Int, val blocks: List<CnBlock>) {
    private fun block(tag: String): CnBlock? = blocks.firstOrNull { it.tag == tag }
    fun name(): String = block(CN_TAG_CALL)?.firstValue().orEmpty()
    fun round(): String = block(CN_TAG_ROUND)?.firstValue().orEmpty()
    fun note(): String = block(CN_TAG_NOTE)?.firstValue().orEmpty()

    /**
     * 「数据」块里的 JSON：按花括号配平截断、去掉首尾空行，并剥离 DeepSeek 追加在
     * 响应末尾的 AI 生成标识（水印贴在 JSON 尾部会让整段解析失败）。
     */
    fun dataJson(): String {
        val b = block(CN_TAG_DATA) ?: return ""
        val raw = b.valueLines.take(balancedJsonLineCount(b.valueLines)).joinToString("\n").trim()
        return stripAiWatermark(raw)
    }
}

/**
 * 切出全部调用段。
 *
 * 段起点 = 非围栏、非 `//` 的 `这是调用` 标签行；段硬终点 = 下一起点或文末。
 * 段内按标签行切块，其余行归给当前块。`作用` 只收一行、遇空行收束。
 */
internal fun splitCnSections(lines: List<String>, fences: List<IntRange>): List<CnSection> {
    val starts = lines.indices.filter { i ->
        !isFencedLine(i, fences) &&
            !lines[i].trimStart().startsWith("//") &&
            cnTagOf(lines[i]) == CN_TAG_CALL
    }
    if (starts.isEmpty()) return emptyList()
    val out = ArrayList<CnSection>(starts.size)
    for ((k, start) in starts.withIndex()) {
        val hardEnd = if (k + 1 < starts.size) starts[k + 1] else lines.size
        val blocks = ArrayList<CnBlock>()
        var curTag = CN_TAG_CALL
        var curTagLine = start
        var cur = ArrayList<String>()
        var i = start + 1
        while (i < hardEnd) {
            val tag = if (!isFencedLine(i, fences)) cnTagOf(lines[i]) else null
            // 段内只允许 轮次/数据/作用 三种标签；新的「这是调用」是下一段起点（已被 hardEnd 排除）。
            if (tag != null && tag != CN_TAG_CALL) {
                blocks.add(CnBlock(curTag, curTagLine, cur))
                curTag = tag
                curTagLine = i
                cur = ArrayList()
            } else {
                cur.add(lines[i])
            }
            i++
        }
        blocks.add(CnBlock(curTag, curTagLine, cur))
        out.add(CnSection(start, computeEnd(start, hardEnd, blocks), blocks))
    }
    return out
}

/** 段的结构终点（不剥掉其后正文）：作用取一行、数据吃到 JSON 配平、其余取一行值。 */
private fun computeEnd(start: Int, hardEnd: Int, blocks: List<CnBlock>): Int {
    val last = blocks.last()
    val e = when (last.tag) {
        CN_TAG_NOTE -> last.tagLine + 2                                  // 标签 + 一行说明
        CN_TAG_DATA -> last.tagLine + 1 + balancedJsonLineCount(last.valueLines)
        CN_TAG_ROUND -> last.tagLine + 2
        else -> start + 2                                                // 标签 + 一行工具名
    }
    // 结构性终点可能越过段硬终点：末段且「这是调用」恰为最后一行（流被截断）、
    // 或两个「这是调用」相邻时，hardEnd 只比 start 大 1。此时段内就只有标签行本身，
    // 返回 hardEnd 才是正确边界——把这条悬空标签剥掉。
    //
    // 旧写法是 `e.coerceIn(start + 2, hardEnd)`：min > max 时 Kotlin 的 coerceIn
    // 抛 IllegalArgumentException，而它不是 ToolArgsParseException，
    // 会穿透 DeepSeekApi 的解析 try 一路打到流终态，把整轮对话变成一个错误事件。
    return minOf(e, hardEnd)
}

/**
 * 「数据」块里完整的 JSON 对象占了几行。
 *
 * 从第一个 `{` 起统计花括号深度（忽略字符串内的括号与转义），深度归零即止；
 * 未配平则返回全部行数，交由 [parseToolArguments] 报出明确的 JSON 错误。
 */
private fun balancedJsonLineCount(valueLines: List<String>): Int {
    var depth = 0
    var inStr = false
    var escaped = false
    var started = false
    var used = 0
    for ((idx, line) in valueLines.withIndex()) {
        used = idx + 1
        for (c in line) {
            if (inStr) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inStr = false
                }
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> { depth++; started = true }
                '}' -> if (depth > 0) depth--
            }
        }
        if (started && depth == 0) return used
    }
    return maxOf(1, used)
}

/**
 * 解析中文四行协议，产出标准 [ToolCallEnvelope]。
 *
 * - 「数据」段交给 [parseToolArguments] 校验（复用同一 JSON 自愈入口），
 *   重新序列化保证 `argumentsJson` 干净合法；
 * - 单段出错只作废该段，不牵连同一响应里的其它合法调用；
 * - 一段都没成功且有错误时抛 [ToolArgsParseException]，由上层合成 `__parse_error__`。
 */
fun parseToolCallCnProtocol(text: String): List<ToolCallEnvelope> {
    val lines = text.lines()
    val sections = splitCnSections(lines, fenceRanges(lines))
    if (sections.isEmpty()) return emptyList()
    val out = mutableListOf<ToolCallEnvelope>()
    var firstErr: String? = null
    for (s in sections) {
        val name = s.name()
        if (name.isBlank()) {
            if (firstErr == null) firstErr = "调用缺少「这是调用」的工具名（标签下一行写工具名）。"
            continue
        }
        val raw = s.dataJson()
        if (raw.isBlank()) {
            if (firstErr == null) firstErr = "工具 '$name' 缺少「数据」段：请在独立的「数据」标签下一行写完整参数 JSON 对象。"
            continue
        }
        val obj = runCatching { parseToolArguments(raw) }.getOrElse { ex ->
            if (firstErr == null) firstErr = "工具 '$name' 的「数据」段不是合法 JSON 对象：${ex.message ?: "解析失败"}。"
            null
        } ?: continue
        out.add(
            ToolCallEnvelope(
                s.round(),
                name,
                McpJson.encodeToString(JsonObject.serializer(), obj),
            )
        )
    }
    if (out.isEmpty() && firstErr != null) throw ToolArgsParseException(firstErr)
    return out
}

/**
 * 从展示文本里剥离真调用段。围栏内 / `//` 前缀的示例不识别、也不剥离。
 * 与 [parseToolCallCnProtocol] 共用 [splitCnSections]，段边界天然一致。
 */
fun stripCnProtocolCalls(text: String): String {
    if (text.isEmpty()) return text
    val lines = text.lines()
    val sections = splitCnSections(lines, fenceRanges(lines))
    if (sections.isEmpty()) return text
    val drop = BooleanArray(lines.size)
    for (s in sections) {
        for (i in s.startLine until s.endExclusive) if (i < drop.size) drop[i] = true
    }
    val kept = lines.filterIndexed { i, _ -> !drop[i] }
    return trimBlankLines(kept.joinToString("\n"))
}
