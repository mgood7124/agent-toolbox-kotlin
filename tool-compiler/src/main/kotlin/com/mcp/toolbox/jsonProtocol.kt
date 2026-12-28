package com.mcp.toolbox

import kotlinx.serialization.json.*

/**
 * JSON 工具调用协议的解析与剥离（与 [parseToolCallLineProtocol] / [parseToolCallXmlProtocol] 对等）。
 *
 * 为什么需要第三套：中文四行（参数写进「数据」标签的 JSON 对象）与 XML（标签之间原样保留）对模型各有门槛，
 * JSON 是模型最熟的形状——参数值天然带类型，多行内容用 \n 转义，不需要定界块。
 * 解析层三套都认（分发见 com.mcp.deepseek.parseToolCallFromText），提示词层只决定教模型用哪套。
 *
 * 协议形态（模型输出，单个对象或对象数组）：
 *
 *     { "name": "read_file", "arguments": { "path": "/sdcard/x.txt" } }
 *
 *     [
 *       { "name": "run_shell", "arguments": { "cmd": "ls -la" } },
 *       { "name": "get_time",   "arguments": {} }
 *     ]
 *
 * 语义约定（刻意与其他两套对齐，降低三套并存的认知成本）：
 *  - 一个含 name（非空字符串）+ arguments（对象）的对象 = 一次工具调用；
 *  - 可选 id（字符串）视作 callId（与「轮次」、XML name="id" 同义），
 *    省略时由本函数自动生成 call_1、call_2…（同一份文本内唯一）；
 *  - arguments 按 JSON 原样透传（不做标量推断——JSON 自带类型，
 *    这是与中文四行/XML 的关键差异，那两套需要 [inferScalar] 猜类型）；
 *  - arguments 若被写成 JSON 字符串（模型照抄 OpenAI function calling 的习惯，
 *    即 arguments 的值是一段带引号的 JSON 文本）也能识别，解析回对象；
 *  - 数组内的每个元素都必须是合法调用对象，混入一个非法元素则整个数组判否
 *    （避免把模型随手输出的普通 JSON 数组当成调用执行）；
 *  - 围栏（三反引号或 ~ 波浪线）内一律视为示例：不解析、不剥离（与中文四行/XML 同规则）；
 *  - 行首 // 前缀行视为示例：不解析、不剥离（与中文四行同规则）。
 *
 * 判据从严的意义：本协议没有任何调用专用前缀（不像中文四行标签或 DSML 标签），
 * 若只看「是不是 JSON」会把模型给用户看的普通 JSON 当调用执行。因此要求同时具备
 * name（字符串）与 arguments（对象）两个键——这就是本协议的信封。
 *
 * @return 按出现顺序的工具调用列表；无则返回空列表（由上层回退其他解析路径）。
 */
fun parseToolCallJsonProtocol(text: String): List<ToolCallEnvelope> {
    if (text.isEmpty()) return emptyList()
    val spans = findJsonCallSpans(text)
    if (spans.isEmpty()) return emptyList()
    val out = mutableListOf<ToolCallEnvelope>()
    // 先把所有**显式** id 收进占用集：自动 id 必须避开它们，
    // 否则「显式 call_2 + 一个没写 id 的调用」会撞出两个 call_2，
    // 下游按 id 去重时后一个被静默丢掉（用户看到工具没执行）。
    val used = HashSet<String>()
    for (span in spans) {
        for (obj in span.calls) {
            obj.strField("id")?.trim()?.takeIf { it.isNotEmpty() }?.let { used.add(it) }
        }
    }
    for (span in spans) {
        for (obj in span.calls) {
            val name = obj.strField("name")?.trim().orEmpty()
            if (name.isEmpty()) continue
            val id = obj.strField("id")?.trim().orEmpty()
            val args = obj["arguments"] as? JsonObject ?: continue
            val callId = id.ifEmpty { nextCallId(used) }
            used.add(callId)
            out.add(
                ToolCallEnvelope(
                    callId = callId,
                    name = name,
                    argumentsJson = args.toString(),
                )
            )
        }
    }
    return out
}

/** 取一个本轮尚未使用的自动 id（call_1、call_2…，跳过已被显式 id 占用的号）。 */
private fun nextCallId(used: Set<String>): String {
    var n = 1
    while (used.contains("call_$n")) n++
    return "call_$n"
}

/** 文本里是否含 JSON 协议的工具调用（供上层决定走哪套解析器）。 */
fun containsJsonProtocolCalls(text: String): Boolean =
    text.isNotEmpty() && findJsonCallSpans(text).isNotEmpty()

/**
 * 从展示文本中剥离 JSON 协议的工具调用。
 *
 * 与 [stripLineProtocolCalls] / [stripXmlProtocolCalls] 同规则：围栏内与行首 // 的行
 * 是示例，原样保留；其余位置的调用段整段剥离。空白裁剪复用 [trimBlankLines]。
 *
 * 实现要点：扫描器自己在 [findJsonCallSpans] 里跳过围栏与行首 // 的行，返回的区间
 * 直接是原文下标，因此可以原样拿来裁剪。掩码只用于「该不该当调用」的判断。
 */
fun stripJsonProtocolCalls(text: String): String {
    if (text.isEmpty()) return text
    val spans = findJsonCallSpans(text)
    if (spans.isEmpty()) return text
    val sb = StringBuilder(text.length)
    var last = 0
    for (s in spans) {
        if (s.start < last) continue
        sb.append(text, last, s.start)
        last = s.end
    }
    sb.append(text, last, text.length)
    return trimBlankLines(sb.toString())
}

/** 一处被识别为工具调用的 JSON 值：文本区间 [start, end) 及其中的调用对象。 */
private class JsonCallSpan(val start: Int, val end: Int, val calls: List<JsonObject>)

/**
 * 扫描文本，找出所有形如工具调用的平衡 JSON 值。
 *
 * 逐个候选（花括号或方括号）取平衡区间再尝试解析：解析失败或形状不符即跳过，
 * 并把游标推到该候选之后继续——因此正文里夹着普通 JSON 不会被误当调用，
 * 也不会阻断后面的真调用。
 */
private fun findJsonCallSpans(text: String): List<JsonCallSpan> {
    if (text.isEmpty()) return emptyList()
    // 掩码必须用原文算：括号计数、字符串状态机都要看真内容。
    //
    // 早先是「拿 maskExamples(text) 当扫描输入」——那样字符串里出现「换行 + // 注释」
    // 的内容（真实现场：code 参数带一行 // 注释）时，那行被抹成空格，括号计数错乱，
    // 扫描器找不到闭合位置，整条调用被当成正文漏掉（工具不执行，用户只看到 JSON 文本）。
    // 现在改成：扫描走原文，只在切出区间后判断起点是否落在示例行上，是则丢弃。
    val mask = maskExamples(text)
    val out = mutableListOf<JsonCallSpan>()
    // 只把**字符串外**的 `{` / `[` 当候选起点，理由与 checkJsonProtocolSyntax 相同：
    // code 值里常有 `tools.read({ ... })` 这种写法，字符串内的 `{` 会让
    // matchJsonValue 从字符串中间起算、一路失衡到文末，整条调用就此漏掉。
    //
    // 真实现场（17:02 日志）：模型输出 `{"name":"run_code","arguments":{"code":
    // "const r = await tools.read({ file_path: \"...\", limit: 3 });\nreturn \"...\";",
    // "description":"..."}}` —— 注意 code 值里**没有**转义引号（模型写的就是裸引号，
    // 但这里能解析是因为 JSON 解析器把内层引号当字符串结束……）。扫描器先命中
    // code 里的那个 `{`，matchJsonValue 返回 null，i++ 后继续，最终只在某处切出
    // 一个残缺区间，parseCallValue 判否 → 整条调用被当成正文吞掉。
    var i = 0
    var inStr = false
    var esc = false
    while (i < text.length) {
        val c = text[i]
        if (inStr) {
            if (esc) esc = false
            else if (c == '\\') esc = true
            else if (c == '"') inStr = false
            i++
            continue
        }
        if (c == '"') { inStr = true; i++; continue }
        if (c != '{' && c != '[') { i++; continue }
        var end = matchJsonValue(text, i)
        // 括号失衡时再试一次「尾部多余闭括号」：
        // 真实现场模型写出 `{"name":..., "arguments":{...}}}`（多一个 `}`），
        // 严格配对会一路失衡到文末，整条调用被当正文丢掉。
        // 这里只对**起点是 `{`** 的情况退一步：少读一个字符重新配对。
        if (end == null && c == '{') end = matchJsonValue(text, i, allowExtraClose = true)
        if (end == null) { i++; continue }
        // 起点在示例行（围栏内 / 行首 //）上：掩码把它抹成了空格，原文不是空格。
        if (isMaskedAt(mask, text, i)) { i = end; continue }
        val calls = parseCallValue(text.substring(i, end))
        if (calls.isNullOrEmpty()) { i = end; continue }
        out.add(JsonCallSpan(i, end, calls))
        i = end
    }
    return out
}

/**
 * 取 [start] 处 JSON 值的平衡结束下标（不含），字符串内的括号不计数；不平衡返回 null。
 *
 * 不做括号种类必须配对的严格校验：形状不对时 [parseCallValue] 会解析失败，
 * 判否由那一步统一负责（这里只负责尽快切出候选区间）。
 */
/**
 * 从 [start] 起找一段括号配对的 JSON 值的结束下标（不含）。
 *
 * @param allowExtraClose 为 true 时，遇到「depth 已经归零又来一个闭括号」不当作结束，
 *   而是继续往后找 —— 用来容忍模型多写的那一个 `}`。
 *   注意只放宽**闭括号**：多写的开括号无解，照旧返回 null。
 */
private fun matchJsonValue(text: String, start: Int, allowExtraClose: Boolean = false): Int? {
    var depth = 0
    var inString = false
    var escaped = false
    var i = start
    while (i < text.length) {
        val c = text[i]
        if (inString) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') inString = false
        } else {
            when (c) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) {
                        // 宽松模式：后面紧跟的又是闭括号，说明这是多写的那一个，
                        // 把它算进来继续找真正的结尾。
                        if (allowExtraClose && i + 1 < text.length &&
                            (text[i + 1] == '}' || text[i + 1] == ']')
                        ) {
                            depth = 1
                        } else {
                            return i + 1
                        }
                    }
                }
            }
        }
        i++
    }
    return null
}

/**
 * 解析候选区间为调用对象列表；不是调用则返回 null。
 *
 * 容错：严格 JSON 解析失败后用宽松模式重试一次（尾逗号、单引号、裸键能救回来）。
 */
private fun parseCallValue(raw: String): List<JsonObject>? {
    val el = parseStrict(raw) ?: return null
    return when (el) {
        // 注意必须返回 null 而不是空列表：空列表会被上层当成「是调用、但一个都没解析出来」，
        // 于是普通 JSON（无 name/arguments）也会被划进调用区间并被剥离。这是踩过的坑。
        is JsonObject -> parseObjectOrEnvelope(el)
        is JsonArray -> {
            if (el.isEmpty()) return null
            val acc = mutableListOf<JsonObject>()
            for (item in el) {
                val o = item as? JsonObject ?: return null
                val got = parseObjectOrEnvelope(o) ?: return null
                acc.addAll(got)
            }
            acc.ifEmpty { null }
        }
        else -> null
    }
}

/**
 * 一个 JSON 对象 → 调用列表；不是调用形状则返回 null。
 *
 * 除了单个调用对象，还要认 **assistant 信封**：
 *   {"role":"assistant","content":null,"tool_calls":[{...},{...}]}
 * 这是 /v1 要求模型输出的形状（与 OpenAI 响应一致），里面的 tool_calls
 * 再逐个走 [parseCallObject]（它已同时支持扁平与嵌套两种项形态）。
 */
private fun parseObjectOrEnvelope(obj: JsonObject): List<JsonObject>? {
    // 信封优先：有 tool_calls 数组就说明这是 assistant 消息
    val calls = obj["tool_calls"] as? JsonArray
    if (calls != null) {
        if (calls.isEmpty()) return null
        val acc = mutableListOf<JsonObject>()
        for (c in calls) {
            val o = c as? JsonObject ?: return null
            acc.add(parseCallObject(o) ?: return null)
        }
        return acc
    }
    // 退化为「这个对象本身就是一次调用」
    return parseCallObject(obj)?.let { listOf(it) }
}

/**
 * **严格** JSON 解析：不修正尾逗号、不认单引号、不认裸键。
 *
 * 早先有过宽松回退（isLenient + allowTrailingComma），已移除：容错会让模型
 * 永远学不会写合法 JSON，而非法 JSON 一旦被悄悄修正，模型也无从知道该改哪里。
 * 现在解析失败就如实返回 null，由上层抛语法错误并告诉模型具体位置。
 */
private fun parseStrict(raw: String): JsonElement? =
    runCatching { Json.parseToJsonElement(raw) }.getOrNull()

/**
 * 单个 JSON 对象 → 调用对象；形状不符返回 null。
 *
 * 要求：name 是非空字符串，arguments 是对象（或能解析成对象的 JSON 字符串）。
 * 额外键（如模型自加的 reason）忽略，不因此判否——判据只认信封两要素。
 */
private fun parseCallObject(obj: JsonObject): JsonObject? {
    // 两种形态都认，因为它们都是「模型可能写出来的正确形状」：
    //
    //  1) 扁平：{"name":"read_file","arguments":{...}}
    //     本协议的原始形态，提示词教的就是它。
    //
    //  2) OpenAI 嵌套：{"id":"call_1","type":"function",
    //                   "function":{"name":"read_file","arguments":"{...}"}}
    //     /v1 是 OpenAI 兼容网关，模型被要求按 OpenAI 响应格式回复时会输出这个。
    //     只认扁平形态的后果是实测过的：模型完整正确地输出了 tool_calls，
    //     解析器却不认识，于是整段 JSON 被当成正文返回给客户端（finish_reason=stop），
    //     客户端永远等不到 tool_calls。
    val fn = obj["function"] as? JsonObject
    val src = fn ?: obj
    // 工具名：标准是 name。模型也常写 tool / tool_name / function_name，
    // 或把 OpenAI 的 function.name 拆到外层（{"type":"function","name":...}）。
    // 这些变体的语义与 name 完全一致，认不出就会把整条调用当正文丢掉。
    val name = (src.strField("name")
        ?: src.strField("tool")
        ?: src.strField("tool_name")
        ?: src.strField("function_name")
        ?: obj.strField("name")
    )?.trim().orEmpty()
    if (name.isEmpty()) return null
    // id 在 OpenAI 形态里位于外层，在扁平形态里可能与 name 同级
    val id = obj["id"] ?: src["id"]
    if (id != null && id !is JsonPrimitive) return null
    // 参数容器：标准是 arguments。模型也常写 parameters（JSON Schema 的习惯叫法）、
    // args、input、params。语义相同，都应识别。
    val argsRaw = src["arguments"]
        ?: src["parameters"]
        ?: src["args"]
        ?: src["params"]
        ?: src["input"]
    // 无参工具：模型常只写 {"name":"get_time"}，或写 "arguments": null / ""。
    // 这类形状语义明确（无参数），按空对象处理；判否会把它当正文丢掉。
    val args: JsonObject = when (argsRaw) {
        null -> JsonObject(emptyMap())
        // JSON 的 null 是 JsonNull，既不是 Kotlin null 也不是 JsonObject
        is JsonNull -> JsonObject(emptyMap())
        is JsonObject -> argsRaw
        // arguments 是字符串（OpenAI 约定）时，内容本身是 JSON 文本
        is JsonPrimitive -> if (argsRaw.isString) {
            val s = argsRaw.content.trim()
            if (s.isEmpty()) JsonObject(emptyMap())
            else (parseStrict(s) as? JsonObject) ?: return null
        } else return null
        else -> return null
    }
    val idText = (obj.strField("id") ?: src.strField("id"))?.takeIf { it.isNotEmpty() }
    // 嵌套 arguments 包：{"name":"run_code","arguments":{"arguments":{...}}}
    // 模型偶尔会多包一层。剥到不能再剥（最多 3 层），否则下游拿到的是
    // 一个只有 arguments 键的对象，客户端报 missing required property。
    var finalArgs = args
    var depth = 0
    while (depth < 3) {
        val inner = finalArgs["arguments"] ?: break
        val next = when (inner) {
            is JsonObject -> inner
            is JsonPrimitive -> if (inner.isString) {
                (parseStrict(inner.content.trim()) as? JsonObject)
            } else null
            else -> null
        } ?: break
        if (next.isEmpty()) break
        finalArgs = next
        depth++
    }
    return buildJsonObject {
        if (idText != null) put("id", idText)
        put("name", name)
        put("arguments", finalArgs)
    }
}

/**
 * 把「示例行」掩码成等长的空白（长度与原行相同），供扫描器跳过：
 *  - 围栏（三反引号 / ~~~）块内的行；
 *  - 行首（允许前置空白）为 // 的行。
 *
 * 为什么必须等长：解析与剥离都拿掩码文本算区间，再按同一组下标回原文取内容。
 * 若像 XML 解析器那样把整行换成单个换行，下标就会整体左移，剥离会切错位置。
 */
private fun maskExamples(text: String): String {
    // 必须用 split('\n') 而不是 lines()：lines() 会吃掉 \r，掩码文本比原文短，
    // 下标整体左移——接着按这组下标回原文裁剪就会切错位置（CRLF 正文里表现为吃字/留残渣）。
    // split('\n') + join('\n') 是恒等重建，掩码长度与原文逐字符对齐。
    val lines = text.split('\n')
    val fenced = fenceRanges(lines)
    val sb = StringBuilder(text.length + 1)
    lines.forEachIndexed { idx, line ->
        if (isFencedLine(idx, fenced) || line.trimStart().startsWith("//")) {
            repeat(line.length) { sb.append(' ') }
        } else {
            sb.append(line)
        }
        sb.append('\n')
    }
    return sb.toString()
}

/** 取字符串字段；非字符串原语 / 对象 / 数组一律视为缺失。 */
private fun JsonObject.strField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

// ───────────── 语法检查：给模型可行动的精确报错 ─────────────

/**
 * 检查 JSON 工具调用的语法，返回问题描述（空列表 = 合法）。
 *
 * 只检查**确实是要当调用**的 JSON 区间（含 name 或 tool_calls 字样的花括号段），
 * 不对普通正文里的 JSON 做检查 —— 那多半是模型给用户看的示例。
 */
fun checkJsonProtocolSyntax(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    if (!text.contains('{')) return emptyList()

    val issues = mutableListOf<String>()
    val masked = maskExamples(text)

    // 括号匹配必须用原文，不能用掩码文本。
    //
    // 掩码会把「行首 // 的行」整行抹成空格 —— 而 JSON 字符串里完全可能出现
    // 换行加 // 注释的内容（真实现场：code 参数里带一行 // 注释）。那行被抹掉后，
    // 括号计数错乱，matchJsonValue 找不到闭合位置，检查器只能报「未能定位」。
    //
    // 掩码只用于判断这段要不要检查（围栏里的示例不查），不参与计数。
    // 只把**字符串外**的 `{` 当候选起点。
    //
    // 真实现场（网关 502，日志里报「JSON 无法解析，且未能定位到具体位置」）：
    // 模型写的 JSON 里 code 值是 `... tools.read({ file_path: "X.xaml", ... }) ...`，
    // 那个 `{` 在字符串内部。旧实现逐字符找 `{`，于是先命中它，matchJsonValue 从
    // 字符串中间开始计数、必然失衡返回 null；而报错判据取的是「从该下标起 400 字符」，
    // 这段里根本没有 `"name"`（它在字符串之前）→ 判定「不是调用形状」→ 一个字都不报，
    // 上层只能回「未能定位到具体位置」。
    //
    // 现在维护一份字符串状态机，字符串内的 `{` 直接跳过，候选起点必然落在
    // JSON 结构层；同时补一条兜底判据：全文同时含 "name" 与 "arguments" 也算调用意图
    // （这正是上层 looksLikeJsonCall 的判据，二者对齐）。
    val looksLikeCall = text.contains("\"name\"") || text.contains("tool_calls") ||
        (text.contains("name") && text.contains("arguments"))
    var i = 0
    var inStr = false
    var esc = false
    // 「字符串没闭合」是整段扫描级别的结论，不是每个 `{` 各自的结论：
    // 外层对象、arguments、code 层层不闭合，根因只有一个（少了一个结尾引号）。
    // 真实现场（call_4）：一次报了 3 条「第 3/5/7 行开始的字符串没有闭合」，
    // 模型收到三条重复提示，反而不知道到底该补几个引号。
    // 因此只报最外层第一条（起点最靠前，最接近真实错处），后续同类抑制。
    var unterminatedReported = false
    // 边界用 text.length：maskExamples 是 split + join，末尾会多补一个 \n，
    // masked 比原文长 1 —— 拿 masked.length 当上界会让 text[i] 越界。
    while (i < text.length) {
        val ch = text[i]
        if (inStr) {
            if (esc) esc = false
            else if (ch == '\\') esc = true
            else if (ch == '"') inStr = false
            i++
            continue
        }
        if (ch == '"') { inStr = true; i++; continue }
        // 方括号同样是候选起点（调用可以是对象数组）。
        // 早先这里只认 '{'，于是 [{"name":...}, {...}] 这种数组形态整段漏检，
        // 数组里的未转义引号也就永远报不出来（真实现场：数组形态的调用写坏了，
        // 检查器一条问题都没有，上层只能回「未能定位到具体位置」）。
        if (masked[i] != '{' && masked[i] != '[') { i++; continue }
        val end = matchJsonValue(text, i)
        if (end == null) {
            // 花括号不闭合：只有明确是调用形状时才报（普通正文里的 { 不算）
            val tail = masked.substring(i, minOf(i + 400, masked.length))
            if (tail.contains("\"name\"") || tail.contains("tool_calls") || looksLikeCall) {
                // 成因有四种，报错必须指向**该补什么**，否则模型只会照原样再写一遍：
                //  1) 字符串里漏转义引号 —— 字符串提前闭合，后续内容被当语法；
                //  2) 字符串真的缺结尾引号；
                //  3) 括号缺了闭合；
                //  4) 括号其实配平、只是尾逗号/单引号等别的非法写法。
                // 先查 1：它最常见（模型在 code 参数里写裸引号），且报「缺少 }」会把人引向错误修法。
                // 注意必须用**从起点到末尾**的原文切片——对象不闭合时 rawJson 根本切不出来，
                // 早先只对「已配平区间」查未转义引号，于是这类现场全部落到「对象没有闭合」，
                // 模型收到的提示与真实错因（引号没转义）对不上。
                val unescaped = findUnescapedQuote(text.substring(i))
                if (unescaped != null) {
                    val pos = i + unescaped
                    issues.add(
                        "第 " + lineOf(text, pos) + " 行第 " + colOf(text, pos) +
                            " 列：字符串里的双引号没有转义。JSON 字符串内部的引号必须写成反斜杠加引号，否则字符串会提前结束、后面的内容被当成语法而报错。"
                    )
                } else if (hasUnterminatedString(text, i)) {
                    if (!unterminatedReported) {
                        unterminatedReported = true
                        issues.add("第 " + (lineOf(text, i)) + " 行开始的字符串没有闭合，缺少结尾的双引号")
                    }
                } else {
                    issues.add("第 " + (lineOf(text, i)) + " 行的 JSON 对象没有闭合（缺少 `}`）")
                }
            }
            i++
            continue
        }
        val rawJson = text.substring(i, end)
        // 只有看起来像调用的才检查（含 name 或 tool_calls）
        if (!rawJson.contains("\"name\"") && !rawJson.contains("tool_calls")) {
            i = end
            continue
        }
        if (parseStrict(rawJson) == null) {
            val unescaped = findUnescapedQuote(rawJson)
            if (unescaped != null) {
                val pos = i + unescaped
                issues.add(
                    "第 " + lineOf(text, pos) + " 行第 " + colOf(text, pos) +
                        " 列：字符串里的双引号没有转义。JSON 字符串内部的引号必须写成反斜杠加引号，否则字符串会提前结束、后面的内容被当成语法而报错。"
                )
            } else {
                val reason = jsonErrorHint(rawJson)
                issues.add("第 " + (lineOf(text, i)) + " 行：JSON 不合法（" + reason + "）")
            }
        }
        i = end
    }
    // ── 兜底：扫描一无所获，但文本确实解析失败且带调用信封特征 ──
    //
    // 真实现场（18:49，contentLen=5604）：模型输出的正文前缀是一段说明文字，
    // 里面含反引号与引号（`` `$"..."` 内插字符串里包含 `@"` 时…… ``）。扫描器的
    // 字符串状态机从这段正文进入「字符串内」后，靠后面的引号翻不回来 —— 于是整段
    // JSON 调用里所有 `{` / `[` 都被当成字符串内容跳过，一个候选都切不出来，
    // issues 为空，上层只能回「JSON 无法解析，且未能定位到具体位置」。
    //
    // 这类形态没法靠修状态机穷举（正文与 JSON 混排时，引号的语义本来就二义）。
    // 但「有没有问题」不依赖扫描器：parseStrict 失败就是确定有问题。所以这里退一步
    // 用解析器自己的报错位置兜底 —— kotlinx.serialization 的消息形如
    // 「Unexpected JSON token at offset 123: ...」，offset 可直接换算成行列。
    //
    // 只在扫描器一条都没查出来时才走这里：能精确报因时，那条提示质量更高。
    // 同时要求掩码里确实有非空白的 `{` / `[` —— 否则整段都在围栏或行首 // 里，
    // 那是模型给用户看的示例，不该报错（与既有豁免规则一致）。
    val hasRealJson = masked.any { it == '{' || it == '[' }
    if (issues.isEmpty() && hasRealJson && looksLikeCall && parseStrict(text) == null) {
        val parserMsg = runCatching { Json.parseToJsonElement(text) }
            .exceptionOrNull()?.message.orEmpty()
        val off = Regex("offset (\\d+)").find(parserMsg)?.groupValues?.get(1)?.toIntOrNull()
        val reason = parserMsg.substringAfter(": ", parserMsg).trim().take(160)
            .ifEmpty { "JSON 不合法" }
        if (off != null && off in 0..text.length) {
            issues.add(
                "第 " + lineOf(text, off) + " 行第 " + colOf(text, off) +
                    " 列：JSON 不合法（" + reason + "）。请检查该位置附近的引号是否成对、" +
                    "字符串内的双引号是否已转义、换行是否写成 \\n。"
            )
        } else {
            issues.add(
                "JSON 不合法（" + reason + "）。请检查引号是否成对、" +
                    "字符串内的双引号是否已转义、换行是否已转义。"
            )
        }
    }

    // 去重：同一处错因可能被多条路径重复报出（真实现场：文案里「第 5 行第 169 列」
    // 原样出现了两次）。成因是对象不闭合时无法可靠地重新同步——报完一条后 i++ 继续扫，
    // 后面又遇到嵌套的 `{`，findUnescapedQuote 从那里重新跑状态机，仍可能定位到
    // 同一个未转义引号。重复的提示对模型没有额外信息，只会稀释真正的那一条。
    return issues.distinct()
}

/** 下标 → 1-based 行号。 */
private fun lineOf(text: String, index: Int): Int {
    var n = 1
    for (k in 0 until minOf(index, text.length)) if (text[k] == '\n') n++
    return n
}

/** 给非法 JSON 一个可读的成因提示（常见几类）。 */
private fun jsonErrorHint(raw: String): String {
    val t = raw.trimEnd()
    return when {
        t.endsWith(",") || t.endsWith(",}") || t.endsWith(",]") ->
            "结尾多了逗号；JSON 不允许尾逗号"
        t.contains("'") && !t.contains("\"") -> "字符串必须用双引号，不能用单引号"
        t.contains("\\") -> "反斜杠需转义（写成 \\\\）；换行需写成 \\n"
        !t.startsWith("{") && !t.startsWith("[") -> "必须以 { 或 [ 开头"
        else -> "请检查引号、逗号与括号是否配对"
    }
}

/**
 * 找第一个「不该出现」的未转义双引号下标；没有则返回 null。
 *
 * 判据：按 JSON 字符串状态机走一遍。某个引号关闭字符串后，若紧跟的非空白字符
 * 不是结构字符（冒号、逗号、右括号等），说明这个引号本该在字符串内部，
 * 即模型漏了转义、字符串在这里被提前闭合。
 *
 * 只在 parseStrict 已失败时调用，不会误报合法 JSON。
 */
private fun findUnescapedQuote(raw: String): Int? {
    var inString = false
    var escaped = false
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (c == 92.toChar()) {
                escaped = true
            } else if (c == 34.toChar()) {
                var j = i + 1
                while (j < raw.length && raw[j].isWhitespace()) j++
                val next = if (j < raw.length) raw[j] else 32.toChar()
                // 换行/制表/空格都算结构位置的分隔符：字符串合法结束在行尾时，
                // 后面跟的就是这些字符，漏掉换行会把合法 JSON 误报成「未转义引号」。
                val structural = next == 58.toChar() || next == 44.toChar() ||
                    next == 125.toChar() || next == 93.toChar() ||
                    next == 123.toChar() || next == 91.toChar() ||
                    next == 32.toChar() || next == 10.toChar() || next == 9.toChar() ||
                    next == 13.toChar()
                if (!structural) return i
                inString = false
            }
        } else {
            if (c == 34.toChar()) inString = true
        }
        i++
    }
    return null
}

/** 下标 → 1-based 列号（该行内）。 */
private fun colOf(text: String, index: Int): Int {
    var k = index - 1
    var col = 1
    while (k >= 0 && text[k] != 10.toChar()) { col++; k-- }
    return col
}

/**
 * 从 [start] 到文本末尾，是否存在一个尚未闭合的字符串（状态机跑到头 inString 仍为 true）。
 *
 * 用于把「对象没闭合」细分成两种成因：括号真的缺了，还是字符串缺了结尾引号。
 * 后者比前者常见得多（模型在 code 参数里写了裸的双引号），且修法完全不同。
 */
private fun hasUnterminatedString(text: String, start: Int): Boolean {
    var inString = false
    var escaped = false
    var i = start
    while (i < text.length) {
        val c = text[i]
        if (inString) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') inString = false
        } else {
            if (c == '"') inString = true
        }
        i++
    }
    return inString
}

/**
 * 下标 [idx] 是否落在「示例行」上（围栏内 / 行首 // 的行）。
 *
 * 判据全靠掩码的等长性质：[maskExamples] 把示例行整行换成空格、其余行原样保留，
 * 于是「掩码在该位置是空格、原文不是空格」就等价于「这一行是示例」。
 * 原文本身是空格的位置不能用这个判据，但那也不可能是一个 JSON 值的起点。
 */
private fun isMaskedAt(mask: String, text: String, idx: Int): Boolean =
    idx < mask.length && idx < text.length && mask[idx] == ' ' && text[idx] != ' '

