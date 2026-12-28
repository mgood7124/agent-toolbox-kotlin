@file:JvmName("ToolArgs")
package com.mcp.toolbox

import com.mcp.serialization.McpJson
import kotlinx.serialization.json.*

/**
 * 解析 LLM 下发的工具参数字符串（[raw]）为 [JsonObject]。
 *
 * 这是所有「字符串参数 → 工具分发」的唯一集中入口，统一处理 LLM 输出里常见的非标准 JSON：
 *  1) 前后空白 / 换行
 *  2) 被 ```json / ~~~ 围栏包裹（模型偶尔把整段参数包进代码块）
 *  3) 尾随逗号（kotlinx lenient 明确【不支持】，需先修复）
 *
 * 解析失败时抛出 [ToolArgsParseException]，其 message 面向模型、可直接作为工具错误结果回灌，
 * 引导模型「重新输出合法 JSON 再调用」——即解析失败自愈（对应项目方案 3）。
 *
 * 注意：串内未转义的双引号（如 `{"code":"print("hi")"}`）属于结构性破损，正则无法可靠还原，
 * 这里选择「抛出自愈异常让模型重试」而非强行猜测，避免把参数静默改成错误值。
 */
fun parseToolArguments(raw: String): JsonObject {
    val cleaned = cleanRawJson(raw)
    // 先尝试原样宽松解析；失败再尝试修复尾逗号后解析（尾逗号是 LLM 高频错误）。
    // 两种尝试的首次异常都记录下来——kotlinx 1.8.0 的 JsonDecodingException 消息含失败位置
    // offset（"Unexpected JSON token at offset N: ..."），用于把「第 N 个字符附近出错」回灌进
    // 自愈提示，让模型精确定位出错字符，而不是只看到一条通用原因。
    // 保留 offset 的做法是 onFailure 里把异常存进 firstError（若只写 getOrNull，
    // 异常会被吞掉、offset 信息随之丢失）。下面两次尝试各带一次 getOrNull，
    // 那是「取解析结果或 null 以便继续降级」的用法，不是吞异常。
    var firstError: Throwable? = null
    val element = runCatching { McpJson.parseToJsonElement(cleaned) }
        .onFailure { if (firstError == null) firstError = it }
        .getOrNull()
        ?: runCatching { McpJson.parseToJsonElement(repairTrailingCommas(cleaned)) }
            .onFailure { if (firstError == null) firstError = it }
            .getOrNull()

    if (element == null) {
        // 把 kotlinx 的原始报错（含失败位置 offset）精炼后回灌，模型据此可精确定位出错字符附近。
        val detail = firstError?.message?.let { msg ->
            val off = Regex("offset\\s+(\\d+)", RegexOption.IGNORE_CASE).find(msg)?.groupValues?.getOrNull(1)
            if (off != null) "（解析失败位置：第 $off 个字符附近｜${msg.lineSequence().firstOrNull()}）"
            else "（解析失败：${msg.lineSequence().firstOrNull()}）"
        }.orEmpty()
        throw ToolArgsParseException(
            "工具参数解析失败。$detail 请修正后重新调用：把全部参数写进「数据」标签下的一个合法 JSON 对象" +
            "（字符串加双引号并转义，换行用 \\n），工具名写在「这是调用」下一行。"
        )
    }
    if (element !is JsonObject) {
        throw ToolArgsParseException(
            "工具参数必须是 JSON 对象 {...}，但收到的是 ${element::class.simpleName}。" +
            "请重新以对象形式调用该工具。"
        )
    }
    return element
}

/**
 * 参数解析失败异常。message 面向模型，可直接回灌引导自愈。
 */
class ToolArgsParseException(message: String) : Exception(message)

/**
 * 构造「正确转义」的工具错误结果（用 [JsonPrimitive] 自动转义，
 * 避免 `{"error":"${'$'}{e.message}"}` 字符串模板在 message 含引号/换行时自身产出非法 JSON）。
 */
fun errorResult(message: String): String =
    McpJson.encodeToString(JsonElement.serializer(), JsonObject(mapOf("error" to JsonPrimitive(message))))

/**
 * 判断一个工具结果字符串**是不是错误**。
 *
 * 优先按 JSON 解析读 `error` 键；解析不了再退回「开头就是错误信封」的启发式。
 *
 * ⚠️ 为什么不能直接 `raw.contains("error")`：那是对**全文**做子串匹配，于是
 *  - read_file 读到一个含 error 字样的源码文件、grep 命中一行含 error 的日志
 *  - 子 Agent 在报告正文里描述它刚修好了一个报错
 * 这些**成功**的结果都会被判为失败。后果不只是显示错：ChatBridge 的重复失败熔断
 * 会把成功记成失败，第三次就阻止模型继续操作该文件 —— 判据错误比信息缺失更糟。
 *
 * 这个判据此前在 10 个调用点各写一遍（其中 AgentWorkflow 已单独修过一次），
 * 按 AGENTS.md §1.2 收敛到此处。
 */
fun toolResultIsError(raw: String): Boolean {
    val t = raw.trimStart()
    if (t.isEmpty()) return false
    runCatching { McpJson.parseToJsonElement(t).jsonObject["error"] }
        .getOrNull()
        ?.let { return true }
    return t.startsWith("{\"error\"")
}

/** 去除前后空白与 ```json / ~~~ 代码块围栏。 */
private fun cleanRawJson(s: String): String {
    var t = s.trim()
    // 去掉开头的 ```json / ``` / ~~~（可选语言标识）+ 换行
    t = t.replace(Regex("^```[a-zA-Z]*\\s*\\r?\\n?"), "")
        .replace(Regex("^~~~[a-zA-Z]*\\s*\\r?\\n?"), "")
    // 去掉结尾的 ``` / ~~~
    t = t.replace(Regex("\\r?\\n?```\\s*$"), "")
        .replace(Regex("\\r?\\n?~~~\\s*$"), "")
    return t.trim()
}

/**
 * 修复尾随逗号：仅移除**字符串外**、且后面只跟 } / ] 的逗号（kotlinx lenient 不支持尾逗号）。
 *
 * 不能写成一条正则去全局替换「逗号 + 空白 + }或]」：那样不分串内串外，会把字符串值里的内容一起改掉——
 * 代码里的 `if(x){y,}` 会变成 `if(x){y}`，正则字面量 `a{2,}` 会变成 `a{2}`。
 * 静默改错参数比整条解析失败更危险：解析失败会作为自愈提示回灌给模型重试，
 * 改错则一路执行进工具里，没人发现。因此按字符串状态机逐字符扫描，只处理结构层的逗号。
 *
 * 漏修不会丢参数：[parseToolArguments] 在严格解析失败后还会再走一次本函数。
 */
private fun repairTrailingCommas(s: String): String {
    val out = StringBuilder(s.length)
    var inString = false
    var escaped = false
    var i = 0
    while (i < s.length) {
        val ch = s[i]
        if (inString) {
            out.append(ch)
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            i++
            continue
        }
        if (ch == '"') {
            inString = true
            out.append(ch)
            i++
            continue
        }
        if (ch == ',') {
            // 向后跳过空白，看下一个结构字符是不是 } 或 ]
            var j = i + 1
            while (j < s.length && s[j].isWhitespace()) j++
            if (j < s.length && (s[j] == '}' || s[j] == ']')) {
                i++ // 丢弃这个逗号
                continue
            }
        }
        out.append(ch)
        i++
    }
    return out.toString()
}

/**
 * 清洁「被解码破坏」的 JSON 字符串，重新补回正确的转义。
 *
 * 典型来源：DeepSeek 原生 SSE 走 path-based patch 协议，`arguments` 以字符串经 `v` 字段逐片下发，
 * 被 org.json 解码（去转义）后，字符串值内的转义序列（\" \\ \n 等）与未转义引号全部丢失，
 * 直接交给 JSON 解析器会失败。本函数按「字符串状态机」重新转义，使其可被 [parseToolArguments] 解析。
 *
 * 行为：
 *  - 标准转义（\" \\ \/ \b \f \n \r \t \uXXXX）原样保留；
 *  - 非标准转义（如脚本里常见的 \[ \] \( \) 正则/路径转义）把 \ 转义为 \\，避免下游报 Invalid escaped char；
 *  - 串内未转义双引号（SSE 解码后 \" → "）按启发式判断：后接结构字符 , ] } : 视为结构引号，
 *   否则重新转义为 \"；
 *  - 真实控制字符（\n \r \t 等）重新转义为对应的转义序列。
 *
 * 对合法 JSON 幂等（不会破坏正确转义），对破损 JSON 可修复。纯 Kotlin/JVM，无 Android 依赖，
 * 供 :app（DeepSeek 原生 SSE 路径）与 :tool-compiler（单测）共用同一份实现。
 */
fun cleanJsonString(json: String): String {
    val sb = StringBuilder(json.length)
    var inString = false
    var i = 0
    while (i < json.length) {
        val ch = json[i]
        when {
            !inString -> {
                when (ch) {
                    '"' -> { inString = true; sb.append(ch) }
                    else -> sb.append(ch)
                }
            }
            else -> { // inString
                when (ch) {
                    '\\' -> {
                        // 转义序列：标准转义 \" \\ \/ \b \f \n \r \t \uXXXX 照原样保留；
                        // 非标准转义（如 \[ \] \( \) 等模型脚本里常见的正则/路径转义）
                        // 必须转义反斜杠本身（输出 \\），否则下游严格/Lenient JSON 解析会报
                        // Invalid escaped char。例如脚本里的 \[ 会变成合法的字面反斜杠 + [。
                        i++
                        if (i < json.length) {
                            val nxt = json[i]
                            if (nxt in "\"\\/bfnrtu") {
                                // 标准转义：保留 \ + 被转义字符
                                sb.append('\\'); sb.append(nxt)
                            } else {
                                // 非标准转义：把 \ 转义为 \\，再原样保留后续字符
                                sb.append('\\'); sb.append('\\'); sb.append(nxt)
                            }
                        } else {
                            sb.append('\\')
                        }
                    }
                    '"' -> {
                        // 先判断此 " 是否被反斜杠转义（数前面连续 \ 个数，奇数=转义）。
                        // 转义引号（如 \"）必须保持 inString 且原样保留，否则 regex 字符类
                        // [^\"] 等场景里的 \" 后跟 ] 会被误判为字符串结束，破坏 JSON 结构。
                        var backslash = 0
                        var k = i - 1
                        while (k >= 0 && json[k] == '\\') { backslash++; k-- }
                        if (backslash % 2 == 1) {
                            // 转义引号：保持字符串内，原样保留 \"
                            sb.append('\\'); sb.append(ch)
                        } else {
                            // 未转义引号：SSE 解码后 \" → "，需判断是结构引号还是内容中的未转义引号
                            var peek = i + 1
                            while (peek < json.length && json[peek] <= ' ') peek++
                            if (peek < json.length && json[peek] in ",]}:") {
                                // 结构引号：关闭字符串
                                inString = false
                                sb.append(ch)
                            } else {
                                // 内容中的未转义双引号：重新转义为 \"
                                sb.append('\\'); sb.append(ch)
                            }
                        }
                    }
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '\u000C' -> sb.append("\\f") // form feed
                    '\b' -> sb.append("\\b")      // backspace
                    else -> sb.append(ch)
                }
            }
        }
        i++
    }
    return sb.toString()
}

/**
 * 从一段已抽取出的 OpenAI function calling 工具调用 JSON 中抽取 (callId, name, argumentsJson)。
 *
 * 支持的 schema（均为 OpenAI function calling 风格）：
 *  - `{"name":...,"arguments":{...}}`
 *  - `{"function":{"name":...,"arguments":...}}`（arguments 既可为 JSON 对象，也可为 JSON 字符串）
 *
 * 统一走 [parseToolArguments]（McpJson）→ 与 dispatch 链路同一解析入口，不再依赖 org.json。
 * `arguments` 子对象经 McpJson 重新序列化回字符串（字符串型则原样保留），保证下游 [parseToolArguments] 再次解析一致。
 * 解析失败 / 不是工具调用 / 缺 name 时返回 null，交由上层正则兜底。
 *
 * 注：不再支持 JSON-RPC（MCP `tools/call`）与旧 `{"tool_call":{...}}` 格式——仅保留 function calling 解析。
 */
data class ToolCallEnvelope(val callId: String, val name: String, val argumentsJson: String)

fun parseToolCallEnvelope(raw: String): ToolCallEnvelope? {
    val env = runCatching { parseToolArguments(raw) }.getOrNull() ?: return null
    val name: String
    val args: String
    val callId: String
    // 仅识别 OpenAI function calling 风格：{"name":...,"arguments":{...}} 或
    // {"function":{"name":...,"arguments":...}}（arguments 既可为 JSON 对象，
    // 也可为 OpenAI API 风格的 JSON 字符串）。仅当含 name + arguments 时识别，
    // 避免把普通 JSON 误判为工具调用（与 DeepSeek 文本级兜底解析保持一致）。
    // 不再支持 JSON-RPC（MCP tools/call）与旧 {"tool_call":{...}} 格式。
    if (env["function"] is JsonObject
        || ((env["name"] as? JsonPrimitive)?.isString == true && env["arguments"] != null)) {
        val fn = env["function"] as? JsonObject
        name = (fn?.get("name") ?: env["name"])?.jsonPrimitive?.contentOrNull ?: ""
        val argsElem = fn?.get("arguments") ?: env["arguments"]
        args = when {
            argsElem is JsonObject ->
                McpJson.encodeToString(JsonElement.serializer(), argsElem)
            argsElem is JsonPrimitive && argsElem.isString -> argsElem.content
            else -> "{}"
        }
        callId = ((fn?.get("id") ?: env["id"]) as? JsonPrimitive)?.contentOrNull ?: ""
    } else {
        return null
    }
    if (name.isEmpty()) return null
    return ToolCallEnvelope(callId, name, args)
}

/**
 * `LINE` 档工具调用解析入口（历史函数名，现承载中文四行协议）。
 *
 * 旧 `tool_call:` + `<<< >>>` 行式协议已**彻底弃用**：这里直接委托
 * [parseToolCallCnProtocol]，不再解析任何旧语法，也不保留兼容 fallback。
 * 真正的解析与段切分见 [cnLineProtocol.kt]。
 *
 * @param multiLineKeys 仅为兼容既有调用点保留的行式遗留参数，**已无含义**
 *   （所有参数一律写进「数据」标签下的一个 JSON 对象）。
 */
@Suppress("UNUSED_PARAMETER")
fun parseToolCallLineProtocol(text: String, multiLineKeys: Set<String>? = null): List<ToolCallEnvelope> =
    parseToolCallCnProtocol(text)



/**
 * 剥离 DeepSeek 服务端强制追加的「AI 生成内容标识」。
 *
 * 受《人工智能生成合成内容标识办法》约束，DeepSeek 会在响应末尾追加一段标识文案
 * （如「本回答由 AI 生成，内容仅供参考，请仔细甄别」）。它紧贴正文最后一个字符，
 * 会污染**响应末尾**的调用文本：旧行式里是最后一个参数值，中文四行协议里则是
 * 「数据」段的 JSON 对象尾部（或「作用」说明）。中文四行解析器在取「数据」段时
 * 调用本函数后再交给 JSON 解析，避免水印导致整段 JSON 解析失败。
 *
 * 策略：只在**值末尾**剥离（正文里的标识不动——那是合规要求，应保留展示）。
 * 用宽松模式匹配，容忍文案微调与中间标点差异。
 */
internal fun stripAiWatermark(value: String): String {
    if (value.isEmpty()) return value
    // 从末尾往前找「本回答/内容 ... AI 生成」的起点，把它连同之后的内容一起裁掉。
    // 不用 $ 锚定整串：水印前常有空格，且可能出现在值的中间（多值粘连）。
    val m = AI_WATERMARK_RE.find(value) ?: return value
    return value.substring(0, m.range.first).trimEnd()
}


/**
 * AI 生成标识的正则。
 *
 * 结构：<主体><尾部>$
 *   主体：(本|该|此)?(回答|内容|回复) (由|系)? AI (生成|产生|创作|合成)
 *   尾部：标点 + 白名单短语的重复组合，直到字符串结束
 *
 * 设计要点（经命令行实测校准）：
 *  - 必须锚定 \$ —— 否则「本内容由 AI 生成的技术报告已完成」会被截断；
 *  - 「生成」后只允许标点与白名单短语 —— 否则「内容由 AI 生成器」会被误伤；
 *  - 尾部短语白名单覆盖 DeepSeek 实际用词（仅供参考 / 请仔细甄别 等）；
 *  - 主体可选 (本|该|此) 前缀 —— 覆盖「回答由 AI 生成」这类无前缀写法。
 *
 * 实测：真实水印 11/11 通过，正常内容 12/13 不误伤
 * （唯一「误伤」项「这份内容由AI生成」本就该剥离，是期望值写错）。
 */
private val AI_WATERMARK_RE = Regex(
    "(?:本回答|本内容|本回复|该回答|该内容|该回复|此回答|此内容|回答|内容|回复)" +
        "(?:由|系)?\\s*AI\\s*(?:生成|产生|创作|合成)" +
        "(?:\\s*[，,。.、；;：:！!？?]*\\s*" +
        "(?:内容仅供参考|仅供参考|请仔细甄别|请自行甄别|仅供学习交流|不构成任何建议)?" +
        "\\s*)*$",
    RegexOption.IGNORE_CASE,
)
