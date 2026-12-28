package com.mcp.toolbox

/**
 * 「聚焦修复」（focused repair）：工具调用被拒绝时回给模型的**最小**纠错信息。
 *
 * 对齐 universal-web-api 的 focused_repair 策略（`tool_calling_validation_retry.py`）：
 * 不重发整份工具 schema / 整段会话，只回「哪个字段错了 + 该字段的正确写法 + 一条修正指令」，
 * 让模型下一轮只改这一处。原实现只回一句
 * `invalid arguments for edit_file: $.old_string: 缺少必填参数 "old_string"`——
 * 模型不知道参数类型、是否多行、怎么补，往往要连续试错两三轮才修好。
 *
 * 这里只做**渲染**：调用方（[Toolbox.dispatch] / [Toolbox.dispatchOrThrow]）负责把文本
 * 作为工具结果回传。PTC 程序内调用拿到的是同一条文本（包在 `ToolCallError.message` 里）。
 */
object ToolRepair {

    /** 校验器错误串里的「缺少必填参数 "x"」。 */
    private val MISSING_RE = Regex("缺少必填参数 \"([^\"]+)\"")
    /** 校验器错误串里的「不允许多余参数 "x"」。 */
    private val EXTRA_RE = Regex("不允许多余参数 \"([^\"]+)\"")
    /** 校验器错误串的 JSON 路径前缀，如 `$.options.maxResults: …`。 */
    private val PATH_RE = Regex("^\\$\\.([A-Za-z0-9_.]+)")
    /** 可用工具清单的展示上限（避免几十个工具名把纠错信息本身撑成上下文负担）。 */
    private const val MAX_LISTED_TOOLS = 24

    /**
     * 参数校验失败（[JsonSchemaSubset.validate] 返回非空）时的聚焦修复文本。
     *
     * @param problems 校验器的全部错误串（原样回显，保证「缺少必填参数」等关键字可被日志/测试检索）。
     */
    fun invalidArguments(
        toolName: String,
        tool: ToolDef,
        problems: List<String>,
        style: ToolProtocolStyle = ToolProtocolStyle.LINE,
    ): String {
        val fields = problems.mapNotNull { offendingField(it) }.distinct()
        // 任一字段在签名里查不到 → 模型很可能挑错了工具。此时若还硬塞
        // 「不要改用别的工具」，会把它锁死在错误的工具上反复试错。
        val toolMismatch = fields.any { resolveSpec(tool, it) == null }
        return buildString {
            append("[工具调用修复] invalid arguments for ").append(toolName).append('\n')
            append("错误：\n")
            problems.forEach { append("- ").append(it).append('\n') }
            if (fields.isNotEmpty()) {
                append("相关参数：\n")
                fields.forEach { field ->
                    append("- ").append(field)
                    val spec = resolveSpec(tool, field)
                    if (spec == null) {
                        append("（该工具没有这个参数，请只使用签名里列出的参数名）")
                    } else {
                        append(" (").append(spec.type.jsonName)
                        append(if (spec.required) "，必填" else "，可选")
                        // 多行写法三套方言各不相同，不能互相串教：
                        //   LINE → 「数据」标签下的 JSON 对象；XML → 写在标签之间；JSON → arguments 内 \n 转义。
                        if (spec.multiLine) {
                            when (style) {
                                ToolProtocolStyle.LINE ->
                                    append("，多行值：写进「数据」标签下的 JSON 对象，字符串换行用 \\n 转义")
                                ToolProtocolStyle.XML ->
                                    append("，多行值：直接写在 parameter name=\"").append(spec.name).append("\" 标签之间，无需定界块")
                                ToolProtocolStyle.JSON ->
                                    append("，多行值：写进 arguments 的 JSON 字符串，换行用 \\n 转义")
                                ToolProtocolStyle.FUNCTION_CALLING ->
                                    append("，多行值：作为一个 JSON 字符串，换行用 \\n 转义")
                            }
                        }
                        append(')')
                        if (spec.description.isNotBlank()) {
                            append(" — ").append(spec.description.replace('\n', ' ').trim().take(120))
                        }
                        if (spec.enumValues.isNotEmpty()) {
                            append("；可选值：").append(spec.enumValues.joinToString("/"))
                        }
                    }
                    append('\n')
                }
            }
            append("正确签名：").append(signature(tool, style)).append('\n')
            if (toolMismatch) {
                // 参数名不属于本工具：更可能是选错工具，不能禁止它换工具。
                append("请先确认工具是否选对；若这些参数属于另一个工具，请改用那个工具重新调用。")
            } else {
                append("请只修正上述问题后重新调用 ").append(toolName)
                    .append("：本轮不要输出其它内容，不要改用别的工具。")
            }
        }
    }

    /** 工具名不在清单中：给出最接近的候选与可用清单，避免模型反复编造名字。 */
    fun unknownTool(name: String, available: Collection<String>): String {
        val candidates = available.sorted()
        val suggestions = candidates
            .map { it to distance(it.lowercase(), name.lowercase()) }
            .filter { (it, d) -> d <= 2 || it.contains(name, ignoreCase = true) || name.contains(it, ignoreCase = true) }
            .sortedBy { it.second }
            .map { it.first }
            .take(5)
        return buildString {
            append("[工具调用修复] unknown tool: ").append(name).append('\n')
            if (suggestions.isNotEmpty()) {
                append("最接近的候选：").append(suggestions.joinToString(", ")).append('\n')
            }
            append("当前可用工具（共 ").append(candidates.size).append(" 个）：")
            append(candidates.take(MAX_LISTED_TOOLS).joinToString(", "))
            if (candidates.size > MAX_LISTED_TOOLS) append(" …")
            append('\n')
            append("请改用清单中的准确工具名重新调用；不要编造工具名，也不要调用清单之外的工具。")
        }
    }

    /** 参数文本无法解析（[ToolArgsParseException]）：回显原因 + 正确签名 + 格式要求。 */
    fun parseError(
        toolName: String,
        reason: String,
        tool: ToolDef? = null,
        style: ToolProtocolStyle = ToolProtocolStyle.LINE,
    ): String = buildString {
        append("[工具调用修复] 工具 ").append(toolName).append(" 的参数无法解析\n")
        append("原因：").append(reason.replace('\n', ' ').trim()).append('\n')
        if (tool != null) append("正确签名：").append(signature(tool, style)).append('\n')
        // 格式指引必须与当前协议一致：教错方言只会让它越修越错。
        when (style) {
            ToolProtocolStyle.JSON ->
                append("请按上述格式重新调用：arguments 必须是合法 JSON 对象（字符串值加双引号并转义）。")
            ToolProtocolStyle.FUNCTION_CALLING ->
                append("请按上述签名重新调用：多行内容用 \\n 转义，字符串值加双引号并转义。")
            ToolProtocolStyle.XML -> {
                append("请按上述格式重新调用：调用写成工具调用标签，每个参数一个 parameter name=\"参数名\" 子标签；")
                append("多行内容直接写在标签之间、原样保留，不要写成「参数名: 值」。")
            }
            ToolProtocolStyle.LINE -> {
                append("请按上述格式重新调用：中文四行协议的四个标签「这是调用 / 轮次 / 数据 / 作用」各自独占一行；")
                append("把全部参数写进「数据」标签下的一个合法 JSON 对象（字符串加双引号并转义，换行用 \\n），不要写成「参数名: 值」。")
            }
        }
    }

    /**
     * 单行签名：`edit_file(path: string, old_string: string!, new_string: string!, replace_all?: boolean)`。
     * 必填参数后加 `!`，多行参数标注定界块写法——一眼能看出该补什么。
     */
    fun signature(tool: ToolDef, style: ToolProtocolStyle = ToolProtocolStyle.LINE): String =
        when (style) {
            ToolProtocolStyle.JSON -> jsonSignature(tool)
            ToolProtocolStyle.FUNCTION_CALLING -> functionCallingSignature(tool)
            ToolProtocolStyle.XML -> xmlSignature(tool)
            ToolProtocolStyle.LINE -> lineSignature(tool)
        }

    /** 中文四行协议的签名：参数一律写进「数据」标签下的 JSON 对象，故只列名字与类型。 */
    private fun lineSignature(tool: ToolDef): String = buildString {
        append(tool.name).append('(')
        var first = true
        for ((k, p) in tool.parameters) {
            if (!first) append(", ")
            first = false
            append(p.name.ifBlank { k }).append(": ").append(p.type.jsonName)
            if (p.required) append('!')
        }
        append(")（参数写进「数据」标签下的一个 JSON 对象）")
    }

    /**
     * XML / DSML 协议的签名：参数列在括号里，值写在各自的 parameter 子标签之间。
     * 刻意不提中文四行协议的「数据」标签与冒号写法——那套只属于 LINE 档。
     */
    private fun xmlSignature(tool: ToolDef): String = buildString {
        append(tool.name).append('(')
        var first = true
        for ((k, p) in tool.parameters) {
            if (!first) append(", ")
            first = false
            append(p.name.ifBlank { k }).append(": ").append(p.type.jsonName)
            if (p.required) append('!') else append('?')
        }
        append(")（每个参数写成 parameter name=\"参数名\" 子标签，多行内容直接写在标签之间）")
    }

    /**
     * JSON **文本协议**的签名骨架，如
     * `edit_file({"path": <string，必填>, "replace_all": <boolean，可选>})`。
     *
     * 这里的 name/arguments 信封是**正文文本协议**的产物（模型在正文里写一个调用对象）；
     * 原生 function calling 后端没有这个信封 —— 它走 [functionCallingSignature]。
     *
     * 刻意不提「数据」标签、也不提冒号写法——那是中文四行协议的写法，
     * 与本套要产出的 JSON arguments 信封冲突。
     */
    private fun jsonSignature(tool: ToolDef): String = buildString {
        append(tool.name).append("({")
        var first = true
        for ((k, p) in tool.parameters) {
            if (!first) append(", ")
            first = false
            append('"').append(p.name.ifBlank { k }).append("\": <")
            append(p.type.jsonName)
            append(if (p.required) "，必填" else "，可选")
            if (p.enumValues.isNotEmpty()) append("，可选值 ").append(p.enumValues.joinToString("/"))
            append(">")
        }
        append("})")
    }

    /**
     * 原生 function calling 的签名骨架，如
     * `edit_file(path: string!, old_string: string!, new_string: string!, replace_all?: boolean)`。
     *
     * 与 [jsonSignature] 的差别：**没有** name/arguments 信封 —— 原生后端的「工具名 + arguments」
     * 由 `tools` 参数里的 function 声明承担，那个信封是正文文本协议（中文四行/DSML/JSON 对象）的产物，
     * 原生后端里不存在。参数值仍是 JSON（字符串要加双引号并转义），与原生 schema 一致。
     */
    private fun functionCallingSignature(tool: ToolDef): String = buildString {
        append(tool.name).append("(")
        var first = true
        for ((k, p) in tool.parameters) {
            if (!first) append(", ")
            first = false
            append(p.name.ifBlank { k }).append(": ").append(p.type.jsonName)
            if (p.required) append("!") else append("?")
        }
        append(")")
    }

    /** 从校验器错误串里取出出错的字段名（支持嵌套路径，返回顶层字段名）。 */
    private fun offendingField(problem: String): String? {
        // 错误串形如 `$.options.maxResults: 期望类型 integer`，或
        // `$.options: 缺少必填参数 "maxResults"`——后者要把路径前缀拼回去，
        // 否则只会显示顶层 `options`，模型仍然不知道该改哪个子字段。
        val prefix = PATH_RE.find(problem)?.groupValues?.get(1)
        MISSING_RE.find(problem)?.let { return joinPath(prefix, it.groupValues[1]) }
        EXTRA_RE.find(problem)?.let { return joinPath(prefix, it.groupValues[1]) }
        return prefix
    }

    private fun joinPath(prefix: String?, leaf: String): String = when {
        prefix.isNullOrEmpty() -> leaf
        prefix == leaf -> leaf
        else -> prefix + "." + leaf
    }

    /** 按 `a.b.c` 路径在工具签名里解析出参数定义（用于展示类型 / 必填 / 说明）。 */
    private fun resolveSpec(tool: ToolDef, field: String): ParamSpec? {
        val parts = field.split('.')
        var spec = tool.parameters[parts.first()] ?: return null
        for (i in 1 until parts.size) {
            spec = spec.properties[parts[i]] ?: return null
        }
        return spec
    }

    /** 小规模 Levenshtein（工具名最长几十字符，直接两行滚动数组）。 */
    private fun distance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }
}
