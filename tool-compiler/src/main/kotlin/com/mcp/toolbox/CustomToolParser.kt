package com.mcp.toolbox

import com.mcp.serialization.McpJson
import kotlinx.serialization.json.JsonObject

/**
 * 自定义「工具解析器」——把用户在人设里写的**解析模板**编译成运行时解析规则，
 * 真正参与「模型输出 → 工具调用」的解析，而不只是一段给模型看的结果格式说明。
 *
 * ## 为什么需要它
 *
 * 内置解析（[parseToolCallCnProtocol] / [parseToolCallXmlProtocol] / [parseToolCallJsonProtocol]
 * / [parseSimpleTagToolCalls]）的形状是硬编码的：中文四行的四个标签是 `const val`，
 * XML/JSON 的标签与字段也都写死。用户改不动「系统到底怎么认出一条工具调用」。
 *
 * 本对象把这份能力交给人设：用户写一份样板，用占位符标出要抠出的字段，编译成正则后
 * **优先**解析；解析不到的调用继续由内置四套兜底（见 [parse] 的空列表约定）。
 * 这样「解析 → 执行 → 按既有协议格式回传结果」的整条链路才闭合。
 *
 * ## 模板语法
 *
 * 1. **占位符样板**（推荐）：`{{name}}` 工具名、`{{id}}` 轮次、`{{args}}` 参数 JSON 对象、
 *    `{{note}}` 说明（可选）。至少要有 `{{name}}` 与 `{{args}}`。以 `#` 开头的行为注释。
 *    其余字面文本按行匹配、行间空白弹性；`{{args}}` 可跨行，靠「下一个字面锚点 /
 *    下一次调用起始锚点 / 文末」收束。样板本身同时是给模型看的格式约定。
 * 2. **原生正则**：以 `regex:` 开头，用**位置捕获组**：第 1 组 = 工具名、第 2 组 = 参数
 *    JSON 对象、第 3 组（可选）= 轮次 id。`#` 开头的行是注释，用来写清模型应输出的格式。
 *    不支持 `(?<name>…)` 命名组——Android 的 `Matcher.group(String)` 是 API 26 才有，
 *    而本工程 minSdk = 24，用了会在 Android 7.x 上直接失败。
 *
 * **旧版兼容**：既不含占位符、也不以 `regex:` 开头的非空文本，视为旧版「工具结果格式」
 * 自然语言说明，[isTemplate] 返回 false —— 组包层按旧语义注入 system，解析层不介入。
 * 已有档案里的内容既不被改写、行为也不变。
 *
 * ## 边界
 *
 * 只在文本协议后端（DeepSeek / Web）生效：OpenAI 走原生 function calling，根本不调用
 * 文本级解析函数；网关 `jsonOnly` 路径也由调用方禁用本解析器。
 */
object CustomToolParser {

    /**
     * 新建 / 恢复默认人设时预填的默认模板：与内置中文四行协议等价，
     * 用户可直接照着改标签、字段顺序或换成 `regex:` 正则。
     * 不含「作用」行——它是可选段，放进模板会让 `{{args}}` 的收束变脆；
     * 模型若仍输出「作用」，该次解析会失败并自动回落内置解析器。
     */
    // 不能用 const val：初值是 """…""".trimIndent()（函数调用），不是编译期常量。
    val DEFAULT_TEMPLATE: String = """
# 工具解析器：定义「系统怎样从你的输出里解析出一条工具调用」。
# 占位符：{{name}} 工具名  {{id}} 轮次  {{args}} 参数 JSON  {{note}} 说明（可选）
# 也可整段改成 regex: 开头写原生正则：第 1 组 name、第 2 组 args、第 3 组（可选）id。
这是调用
{{name}}
轮次
{{id}}
数据
{{args}}
""".trimIndent()

    /** 模板长度上限：防止误粘贴超长文本拖慢每次响应的解析。 */
    private const val MAX_TEMPLATE_LEN = 4000

    /** 单条回复最多解析出的调用数，防止灾难性匹配把主链路拖死。 */
    private const val MAX_MATCHES = 64

    private val PLACEHOLDER = Regex("\\{\\{\\s*(name|id|args|note)\\s*\\}\\}")

    /** 编译结果：正则 + 各字段对应的**位置捕获组下标**（1-based；0 表示无该字段）。 */
    private class Compiled(
        val regex: Regex,
        val nameIdx: Int,
        val argsIdx: Int,
        val idIdx: Int,
    )

    /**
     * 文本是否是「自定义解析模板」。旧版自然语言说明返回 false，保持旧行为。
     * 以「能否成功编译出合法规则」为准，因此写坏的模板不会把内置协议指南替换掉。
     */
    fun isTemplate(raw: String?): Boolean = compiled(raw) != null

    /**
     * 返回模板约定的「调用起点行」的独占一行匹配，供停止定稿时按起点截断半截调用段
     * （与内置中文四行的「这是调用」、`tool_result:`、DSML 起点标记同一用途）。
     *
     * 只有**合法占位符模板**且第一行是独占的字面标记时才有可靠起点：
     *  - `regex:` 模板没有字面起点；以占位符开头、或首个占位符与首行字面同行的模板，
     *    首行并不是独占标记 —— 这些情况一律返回 null；
     *  - 候选行少于 2 个字符、或含空白（像一句自然语言）也返回 null。
     *
     * 之所以这么保守：这一步是「按起点截断」，截断错了会**永久丢掉用户正文**，
     * 比残留一段半截协议串严重得多。没有可靠起点时就宁可不截断，交回内置标记兜底。
     * 返回的正则已对字面转义，并要求该行独占一行，不会匹配句子中间出现的同样文字。
     */
    fun startMarker(raw: String?): Regex? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > MAX_TEMPLATE_LEN) return null
        if (s.startsWith("regex:", ignoreCase = true)) return null
        if (!isTemplate(s)) return null
        val body = s.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        val lit = tokenize(body).firstOrNull() as? Tok.Lit ?: return null
        // 首行字面必须以换行结束：否则占位符就在同一行，起点不是一个独占标记。
        val lf = lit.text.indexOf('\n')
        if (lf < 0) return null
        val line = lit.text.substring(0, lf).trim()
        if (line.length < 2 || line.any { it.isWhitespace() }) return null
        return Regex("(?m)^[ \\t]*" + Regex.escape(line) + "[ \\t]*\\r?$")
    }

    /**
     * 按模板从模型输出里解析工具调用。
     *
     * @return 成功解析的调用；**空列表表示「不适用 / 未命中」**，调用方必须据此回落内置解析，
     *         绝不能把空列表当作「本次回复没有工具调用」——否则用户填了模板却写错一个字，
     *         整轮调用会被静默吞掉。
     */
    fun parse(rawTemplate: String?, text: String): List<ToolCallEnvelope> {
        val c = compiled(rawTemplate) ?: return emptyList()
        if (text.isBlank()) return emptyList()
        // 「演示不执行」是项目强约定（内置中文四行解析器同样豁免）：代码围栏内的
        // 格式示例、行首 // 的演示行都不算真调用。否则模型给用户演示格式时会被误执行工具。
        val exempt = exemptSpans(text)
        val out = mutableListOf<ToolCallEnvelope>()
        for (m in c.regex.findAll(text).take(MAX_MATCHES)) {
            if (exempt.any { m.range.first in it }) continue
            envelopeOf(c, m)?.let { out.add(it) }
        }
        return out
    }

    /**
     * 计算「示例豁免」的字符区间：代码围栏块（含首尾围栏行）与行首 `//` 的演示行。
     * 与 [parseToolCallCnProtocol] 用同一套 [fenceRanges] / [isFencedLine]，判定口径不分叉。
     */
    private fun exemptSpans(text: String): List<IntRange> {
        val lines = text.split('\n')
        val fences = fenceRanges(lines)
        val spans = mutableListOf<IntRange>()
        var offset = 0
        for ((i, line) in lines.withIndex()) {
            val end = offset + line.length
            if (isFencedLine(i, fences) || line.trimStart().startsWith("//")) {
                spans.add(offset..end)
            }
            offset = end + 1 // 跳过 '\n'
        }
        return spans
    }

    /**
     * 从展示文本里剥掉模板命中的调用段（与内置 `strip*ProtocolCalls` 同一用途）。
     *
     * 只删「确实能解析成合法调用」的段，且**精确截到参数 JSON 配平处**——模板的
     * `{{args}}` 惰性收束可能一直吃到文末，整段 replace 会把模型紧接着写的正文一起吞掉
     * （永久丢内容比残留一段协议串更糟）。模板非法 / 未命中时原样返回。
     */
    fun strip(rawTemplate: String?, text: String): String {
        val c = compiled(rawTemplate) ?: return text
        if (text.isEmpty()) return text
        val exempt = exemptSpans(text)
        val ranges = mutableListOf<IntRange>()
        for (m in c.regex.findAll(text).take(MAX_MATCHES)) {
            // 围栏内 / // 演示行是给用户看的示例，既不执行也不剥离（与内置剥离器一致）。
            if (exempt.any { m.range.first in it }) continue
            if (envelopeOf(c, m) == null) continue
            val argsGroup = runCatching { m.groups[c.argsIdx] }.getOrNull() ?: continue
            val end = balancedJsonEnd(argsGroup.value)
            if (end < 0) continue
            // 段起点到「参数 JSON 结束」为止，后面的正文 / 空行一律保留。
            val last = (argsGroup.range.first + end).coerceAtMost(m.range.last + 1)
            if (last > m.range.first) ranges.add(m.range.first until last)
        }
        if (ranges.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        for (r in ranges) {
            if (r.first < cursor) continue
            sb.append(text, cursor, r.first)
            cursor = r.last + 1
        }
        sb.append(text, cursor, text.length)
        // 剥离后可能留下成片空行，折叠成最多一个空行；不 trim，保住正文首尾空白语义。
        return sb.toString().replace(Regex("\\n{3,}"), "\n\n")
    }

    /**
     * 把模板渲染成注入 system 的「调用格式」说明。
     *
     * 模板既是解析规则、又是给模型看的格式约定，两者必须同源，否则会出现
     * 「提示词教 A、解析器只认 B」的漂移。本段声明最高优先级，让内置协议示例作废。
     */
    fun formatGuide(raw: String): String {
        val s = raw.trim()
        val isRegex = s.startsWith("regex:", ignoreCase = true)
        val comments = s.lines()
            .filter { it.trimStart().startsWith("#") }
            .map { it.trimStart().removePrefix("#").trim() }
            .filter { it.isNotEmpty() }
        val body = s.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n").trim()
        val sample = if (isRegex) {
            s.substringAfter(":").lines()
                .filterNot { it.trimStart().startsWith("#") }
                .joinToString("\n").trim()
        } else {
            body.replace(PLACEHOLDER) { m ->
                when (m.groupValues[1]) {
                    "name" -> "read_file"
                    "id" -> "call_1"
                    "args" -> "{\"path\": \"/sdcard/x.txt\"}"
                    "note" -> "读取文件内容"
                    else -> m.value
                }
            }
        }
        return buildString {
            append("## 工具调用格式（自定义解析模板 · 最高优先级）\n\n")
            append("本会话的「工具解析器」模板决定了工具调用该怎么输出。系统严格按这份模板解析你的输出，\n")
            append("不匹配模板的调用不会被执行；内置协议格式示例在本模板生效时一律作废。\n\n")
            if (comments.isNotEmpty()) {
                append("### 格式约定\n\n")
                comments.forEach { append(it).append('\n') }
                append('\n')
            }
            if (isRegex) {
                append("解析规则（原生正则，位置捕获组：第 1 组 name、第 2 组 args、第 3 组可选 id）：\n\n")
            } else {
                append("按下面的样板输出（占位符处换成实际值，不要保留花括号；不要加代码围栏）：\n\n")
            }
            append("    ").append(sample.replace("\n", "\n    ")).append("\n\n")
            append("- `name`：工具名，必须严格等于下方「工具清单」里列出的名字，写错会报 unknown tool。\n")
            append("- `id`：本轮唯一标识（如 call_1），可留空由系统补；并行调用请用不同 id。\n")
            append("- `args`：**一个完整的参数 JSON 对象**，全部参数写在这里，按 JSON 规则转义，写完即止。\n")
            append("- `note`：给人看的一句话说明，不进参数 JSON。\n")
            append("- 互不依赖的多个工具可并行：连续写多段调用；有依赖时先调 A、拿到结果再调 B。\n")
            append("- 决定调用工具的那一轮只输出调用，不要同时输出正文；拿到工具结果后再输出最终回复。\n")
            append("- 需要向用户演示格式时，把示例放进 ``` 代码围栏、或每行加 // 前缀——围栏内与 // 开头的行不会被解析执行。\n")
            append("- 工具结果仍由系统按既有协议格式回传给你（与本模板无关），按 id 认领即可。\n")
        }
    }

    // ────────────────────────── 编译 ──────────────────────────

    private sealed class Tok {
        data class Lit(val text: String) : Tok()
        data class Ph(val key: String) : Tok()
    }

    /** 编译缓存：模板是全局人设文本，一次编译反复用；raw 与结果打包成单值避免并发下错配。 */
    private class Cache(val raw: String, val compiled: Compiled?)

    @Volatile private var cache: Cache? = null

    private fun compiled(raw: String?): Compiled? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > MAX_TEMPLATE_LEN) return null
        val hit = cache
        if (hit?.raw == s) return hit.compiled
        val c = runCatching { compileTemplate(s) }.getOrNull()
        cache = Cache(s, c)
        return c
    }

    private fun tokenize(body: String): List<Tok> {
        val out = mutableListOf<Tok>()
        var cursor = 0
        for (m in PLACEHOLDER.findAll(body)) {
            if (m.range.first > cursor) out.add(Tok.Lit(body.substring(cursor, m.range.first)))
            out.add(Tok.Ph(m.groupValues[1]))
            cursor = m.range.last + 1
        }
        if (cursor < body.length) out.add(Tok.Lit(body.substring(cursor)))
        return out
    }

    private fun compileTemplate(s: String): Compiled {
        if (s.startsWith("regex:", ignoreCase = true)) {
            return compileRegexMode(s.substringAfter(":"))
        }
        val body = s.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        val tokens = tokenize(body)
        require(tokens.any { it is Tok.Ph && it.key == "name" } &&
            tokens.any { it is Tok.Ph && it.key == "args" }) { "模板缺少 name / args 占位符" }

        val startAnchor = firstAnchor(tokens)
        val sb = StringBuilder("(?m)")
        // 行首锚只能出现在整条正则的最前面：模板若以占位符开头（如 `{{name}} …`），
        // 把 `^` 插到中途会要求「已消耗若干字符后又回到行首」，永远匹配不上。
        // 因此仅当第一个 token 是字面量时才锚定；否则不加锚，由用户模板自行声明边界。
        if (tokens.firstOrNull() is Tok.Lit) sb.append("^[ \\t]*")
        var groupNo = 0
        var nameIdx = 0
        var argsIdx = 0
        var idIdx = 0
        for (i in tokens.indices) {
            when (val t = tokens[i]) {
                is Tok.Lit -> {
                    val p = literalPattern(t.text)
                    if (p.isEmpty()) continue
                    sb.append(p)
                }
                is Tok.Ph -> {
                    groupNo++
                    when (t.key) {
                        "name" -> nameIdx = groupNo
                        "args" -> argsIdx = groupNo
                        "id" -> idIdx = groupNo
                    }
                    if (t.key == "args") {
                        sb.append("([\\s\\S]*?)")
                        val next = nextAnchor(tokens, i)
                        val anchors = listOfNotNull(next, startAnchor).distinct().joinToString("|")
                        sb.append(
                            if (anchors.isEmpty()) "(?=\\s*\\z)"
                            else "(?=\\s*(?:$anchors)|\\s*\\z)"
                        )
                    } else {
                        sb.append("([^\\r\\n]*?)")
                    }
                }
            }
        }
        require(nameIdx > 0 && argsIdx > 0) { "模板缺少 name / args 捕获组" }
        return Compiled(Regex(sb.toString()), nameIdx, argsIdx, idIdx)
    }

    /**
     * `regex:` 模式：过滤注释行后编译原生正则，按**位置捕获组**取字段。
     * 用 `java.util.regex.Pattern` 读 groupCount（纯 JVM，Android API 1 起可用），
     * 避免依赖 API 26 才有的命名组 API。
     */
    private fun compileRegexMode(rawBody: String): Compiled {
        val pattern = rawBody.lines()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n").trim()
        require(pattern.isNotEmpty()) { "regex: 模板为空" }
        // 只拦 `(?<name>` 这类命名组；lookbehind `(?<=` / `(?<!` 是合法且常见的，不能误杀。
        require(!Regex("\\(\\?<[A-Za-z]").containsMatchIn(pattern)) {
            "不支持命名组，请用位置捕获组：第 1 组 name、第 2 组 args"
        }
        val groupCount = java.util.regex.Pattern.compile(pattern).matcher("").groupCount()
        require(groupCount >= 2) { "regex: 模板至少需要 2 个捕获组（name、args）" }
        return Compiled(
            Regex(pattern),
            nameIdx = 1,
            argsIdx = 2,
            idIdx = if (groupCount >= 3) 3 else 0,
        )
    }

    /** 字面片段 → 正则：逐行 trim 后转义，行间空白弹性；片段首尾空白也吞掉。 */
    private fun literalPattern(text: String): String {
        if (text.isEmpty()) return ""
        val parts = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "\\s*"
        val joined = parts.joinToString("\\s*") { Regex.escape(it) }
        val pre = if (text.firstOrNull()?.isWhitespace() == true) "\\s*" else ""
        val post = if (text.lastOrNull()?.isWhitespace() == true) "\\s*" else ""
        return pre + joined + post
    }

    /** 模板第一个非空字面片段的首行，用作「下一次调用」的切分锚点。 */
    private fun firstAnchor(tokens: List<Tok>): String? =
        tokens.firstNotNullOfOrNull { (it as? Tok.Lit)?.let { l -> firstLiteralLine(l.text) } }

    /** args 之后第一个非空字面片段的首行，用作 args 的收束锚点。 */
    private fun nextAnchor(tokens: List<Tok>, from: Int): String? {
        for (i in from + 1 until tokens.size) {
            val l = tokens[i] as? Tok.Lit ?: continue
            firstLiteralLine(l.text)?.let { return it }
        }
        return null
    }

    private fun firstLiteralLine(text: String): String? =
        text.split('\n').firstOrNull { it.trim().isNotEmpty() }?.trim()?.let { Regex.escape(it) }

    /** 单个匹配 → 合法调用；失败返回 null（该段既不能执行、也不能从正文剥离）。 */
    private fun envelopeOf(c: Compiled, m: MatchResult): ToolCallEnvelope? {
        val name = valueAt(m, c.nameIdx)?.trim().orEmpty()
        val rawArgs = valueAt(m, c.argsIdx).orEmpty()
        if (name.isEmpty() || rawArgs.isBlank()) return null
        // 模板的 {{args}} 惰性收束可能把「作用」/空行等尾随内容一起带进来，
        // 先按花括号配平截出第一个完整 JSON 对象，再交给内置校验重新序列化。
        val objStart = rawArgs.indexOf('{')
        val end = balancedJsonEnd(rawArgs)
        if (objStart < 0 || end <= objStart) return null
        val obj = runCatching { parseToolArguments(rawArgs.substring(objStart, end)) }.getOrNull()
            ?: return null
        val id = if (c.idIdx > 0) valueAt(m, c.idIdx)?.trim().orEmpty() else ""
        return ToolCallEnvelope(
            id,
            name,
            McpJson.encodeToString(JsonObject.serializer(), obj),
        )
    }

    private fun valueAt(m: MatchResult, idx: Int): String? =
        if (idx <= 0) null else runCatching { m.groupValues[idx] }.getOrNull()

    /**
     * 返回 [raw] 里第一个花括号配平的 JSON 对象的**结束下标（exclusive）**（跳过字符串内的括号）。
     * 找不到完整对象返回 -1。
     */
    private fun balancedJsonEnd(raw: String): Int {
        val start = raw.indexOf('{')
        if (start < 0) return -1
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until raw.length) {
            val c = raw[i]
            if (inString) {
                if (escaped) escaped = false
                else when (c) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
        }
        return -1
    }
}
