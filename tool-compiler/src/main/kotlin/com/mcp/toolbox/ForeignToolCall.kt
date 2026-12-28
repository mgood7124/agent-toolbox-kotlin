package com.mcp.toolbox

/**
 * 「疑似调用但协议不认识」的识别与报错。
 *
 * 背景（真实现场）：模型偶尔输出 `<tool_call>`…`</tool_call>`、`<tool_calls>`、
 * `<invoke name="x">`（漏了 DSML 前缀）这类**别家的调用方言**。四套解析器
 * （XML / 简化标签 / JSON / 中文四行）全都不认，于是整段落进正文——用户只看到一坨标签，
 * 模型也得不到任何反馈，下一轮照样这么写。
 *
 * 本文件的立场：**判定它是调用、但绝不执行，如实回一份语法错误**。
 * 这与 [com.mcp.toolbox.checkXmlProtocolSyntax] 的「严格模式」同源——容错会让模型
 * 永远学不会正确写法，静默放过等于训练它继续犯错。
 *
 * 豁免（与三套协议的剥离规则完全一致，见 [fenceRanges]）：
 *  - 代码围栏（三反引号 / 三波浪线）内的内容一律视为示例，不报错；
 *  - 行首 `//` 的行视为示例，不报错。
 * 没有这层豁免，模型正常解释协议格式时会被自己的示例打断。
 */

/**
 * 已知的「别家」调用标签。刻意只收**结构上明确是调用**的形态：
 * 标签名本身带 call / invoke / function 语义，普通正文不会这么写。
 *
 * 用词边界收尾，避免 `<tool_calling>` 这类词被误命中。
 */
private val FOREIGN_TAG_RE = Regex(
    "<\\s*/?\\s*(tool_call|tool_calls|function_call|function_calls|invoke|tool_use|tool_result)\\b",
    RegexOption.IGNORE_CASE,
)

/** 裸 DSML 残片：竖线 + DSML 但没有尖括号（模型把标签写坏了）。 */
/**
 * 该位置是否落在行内代码片段里（单反引号 `…` 或双反引号 ``…``）。
 *
 * 模型解释协议时最自然的写法就是把标签裹进行内代码：`<tool_call>`。
 * 那是在**引用**格式，不是在发起调用——报错会把正常解释打断（真实现场：
 * 助手回复里逐条说明格式，每一处 `<tool_call>` 都被判成语法错误）。
 *
 * 判据：把行内连续的反引号按**连续段**切分（`、``、``` 各算一个定界符），
 * 与围栏块同一套配对规则（[fenceRanges] 用 `{3,}` 认三连及以上，这里认任意长度）。
 * 不能用「数到当前位置的反引号个数取奇偶」——双反引号包裹（`` `<x>` ``）时
 * 那会把外层 2 个 + 内层 1 个算成 3 个（奇数），同一行里下一个片段就配对错位，
 * 于是列表项里的 `<tool_call>` 全被误报（真实现场：一次回复报 5 处）。
 */
private fun isInsideInlineCode(line: String, offset: Int): Boolean {
    val limit = offset.coerceIn(0, line.length)
    // 逐个扫描定界符：遇到连续反引号段就翻转「在代码内」状态，并与它等长的段配对。
    var i = 0
    var inCode = false
    var openLen = 0
    while (i < limit) {
        if (line[i] != '`') { i++; continue }
        var j = i
        while (j < line.length && line[j] == '`') j++
        val run = j - i
        if (!inCode) {
            inCode = true
            openLen = run
        } else if (run == openLen) {
            // 等长段才算闭合（与 Markdown 行内代码规则一致：`a` 不会被 `` 闭合）。
            inCode = false
            openLen = 0
        }
        i = j
    }
    return inCode
}
private val BARE_DSML_RE = Regex(
    "[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*(invoke|parameter|calls|result)\\b",
    RegexOption.IGNORE_CASE,
)

/**
 * 调用特征：出现这些才算「真想发起调用」。
 *
 * 这是**收紧判据**的核心。上一版只看「标签名出现过」，结果模型讨论这个功能本身时
 * 必然写出裸的 `<tool_call>` 字样，每段解释都被自己的检测器打断（一次回复报 4~5 处），
 * 豁免规则补了围栏 / 行首双斜杠 / 单反引号 / 双反引号仍然漏。
 *
 * 现在要求标签**附近**（同一行或紧随其后的若干行）出现下列任一调用特征：
 *  - `name=` / `parameter`：XML / 简化标签的必备属性；
 *  - `id:` 或 `id=`：JSON 等带调用 id 的方言；
 *  - 中文四行协议的标签（这是调用 / 轮次 / 数据 / 作用）；
 *  - `arguments` / JSON 的 name 键。
 *
 * 「提到 `<tool_call>` 这个词」与「想发起 `<tool_call>` 调用」由此可区分：
 * 前者周围只有自然语言，后者周围一定有上面这些结构化标记。
 */
private val CALL_FEATURE_RE = Regex(
    "(name\\s*=|parameter|\\bid\\s*[:=]|这是调用|轮次|数据|作用|arguments|\\\"name\\\")",
    RegexOption.IGNORE_CASE,
)

/** 标签之后最多再看几行找调用特征（信封通常是多行：标签 / id / code / language）。 */
private const val FEATURE_LOOKAHEAD = 8

/**
 * 扫描文本，找出所有「疑似调用但协议不认识」的位置。
 *
 * 判据 = **外来标签** + **调用特征**，两者缺一不可：
 *  - 只有标签没有特征 → 模型在讨论/引用格式，放过；
 *  - 只有特征没有标签 → 正常正文或别的协议，不归本检测器管。
 *
 * @return 逐条问题（行号 1-based、列号 1-based、说明、原文片段）；空列表 = 没发现。
 *         调用方据此决定「不执行 + 回传语法错误」。
 */
fun detectForeignToolCallSyntax(text: String): List<XmlSyntaxIssue> {
    if (text.isEmpty()) return emptyList()
    if (!text.contains('<') && !text.contains('｜') && !text.contains('|')) return emptyList()

    val issues = mutableListOf<XmlSyntaxIssue>()
    val rawLines = text.split('\n')
    val fences = fenceRanges(rawLines)

    for ((idx, line) in rawLines.withIndex()) {
        if (isFencedLine(idx, fences)) continue
        if (line.trimStart().startsWith("//")) continue

        val lineNo = idx + 1
        val snippet = line.trim().take(80)

        // DSML 残片（缺尖括号）：写坏了 DSML，仍按 DSML 规则报（这类形态本身就是特征）。
        if (!line.contains('<')) {
            val bare = BARE_DSML_RE.find(line)
            if (bare != null) {
                issues.add(
                    XmlSyntaxIssue(
                        lineNo, bare.range.first + 1,
                        "标签缺少开头的 `<`；DSML 协议应写成 " +
                            "`<｜｜DSML｜｜ invoke name=\"工具名\">`",
                        snippet,
                    )
                )
            }
            continue
        }

        val m = FOREIGN_TAG_RE.find(line) ?: continue
        if (isInsideInlineCode(line, m.range.first)) continue

        // 关键：必须找到调用特征才判为调用。没有特征 = 在讨论格式，放过。
        if (!hasCallFeatureNearby(rawLines, idx)) continue

        val tag = m.groupValues[1].lowercase()
        val col = m.range.first + 1
        val hint = when (tag) {
            "invoke" ->
                "这是 XML 风格的调用标签，但缺少 DSML 命名空间前缀。" +
                    "若要用 XML 协议，应写成 `<｜｜DSML｜｜ invoke name=\"工具名\">…</｜｜DSML｜｜ invoke>`"
            "tool_call", "tool_calls" ->
                "`<tool_call>` 不是本环境支持的调用格式。中文四行协议用「这是调用 / 轮次 / 数据 / 作用」四个标签独占行" +
                    "（参数写进「数据」标签下的一个 JSON 对象）；" +
                    "XML 协议用 `<｜｜DSML｜｜ invoke name=\"工具名\">`；JSON 协议用 " +
                    "`{\"name\":\"工具名\",\"arguments\":{…}}`"
            "function_call", "function_calls" ->
                "`<function_call>` 不是本环境支持的调用格式；请改用中文四行协议、" +
                    "XML DSML 或 JSON 三者之一"
            else ->
                "`<" + tag + ">` 是其他框架的标签，本环境不支持；" +
                    "请改用中文四行协议、XML DSML 或 JSON 三者之一"
        }
        issues.add(XmlSyntaxIssue(lineNo, col, hint, snippet))
    }
    return issues
}

/**
 * 标签所在行及其后 [FEATURE_LOOKAHEAD] 行内是否出现调用特征。
 *
 * 只看「附近」而不是「全文」，是为了避免整篇长文里别处偶然出现的 `name=`
 * 把一句普通的 `<tool_call>` 提及也判成调用。
 */
private fun hasCallFeatureNearby(lines: List<String>, tagLineIndex: Int): Boolean {
    val from = tagLineIndex
    val to = minOf(lines.size - 1, tagLineIndex + FEATURE_LOOKAHEAD)
    for (i in from..to) {
        if (CALL_FEATURE_RE.containsMatchIn(lines[i])) return true
    }
    return false
}
/** 文本里是否含「疑似调用但协议不认识」的形态（供调用方快速分支）。 */
fun containsForeignToolCall(text: String): Boolean = detectForeignToolCallSyntax(text).isNotEmpty()

/**
 * 把 [detectForeignToolCallSyntax] 的结果格式化成给模型的错误文本。
 *
 * 与 [com.mcp.toolbox.checkXmlProtocolSyntax] 的输出风格保持一致：先说结论，再逐条列
 * 「哪一行哪一列、错在哪、正确写法是什么」。**不执行任何东西**——本函数存在的全部意义
 * 就是让模型知道「我认出了你的调用，但格式不对」。
 */
fun formatForeignToolCallError(issues: List<XmlSyntaxIssue>): String {
    if (issues.isEmpty()) return ""
    val sb = StringBuilder()
    sb.append("检测到疑似工具调用，但格式不在支持范围内（本次**未执行**）。")
    sb.append("共 ").append(issues.size).append(" 处问题：\n")
    for (i in issues) sb.append("  - ").append(i.toString()).append('\n')
    sb.append("请按上述提示改用受支持的格式重新发起调用。")
    return sb.toString()
}
