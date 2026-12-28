package com.mcp.core.chat

import java.io.Reader

/**
 * 会话导出 / 导入的 Markdown 编解码（**纯逻辑**，无 Android 依赖，故可单测）。
 *
 * 为什么要自己定格式而不是直接 dump JSON：
 *  - 导出文件是给人看的（贴给同事、贴进 issue），JSON 没法读；
 *  - 但又必须**可逆**（导入要还原成真会话），Markdown 没有 JSON 那样现成的解析器。
 *
 * 格式（标记分两族，避免正文误切）：
 * ```
 * # 标题
 * <!--agent-toolbox:session:v1-->
 * <!--id:oa-xxxx-->
 * <!--backend:oa-->
 * <!--exported:2026-10-19T20:30:00-->
 *
 * <!--@user-->
 * <!--#id-->
 * 消息 id
 * <!--#parent-->
 * 父消息 id
 * <!--#content-->
 * 用户原话（多行原样）
 *
 * <!--@assistant-->
 * <!--#id-->
 * 消息 id
 * <!--#parent-->
 * 父消息 id
 * <!--#thinking-->
 * 思考过程
 * <!--#content-->
 * 助手回复
 *
 * <!--@tool:run_code-->
 * <!--#id-->
 * 消息 id
 * <!--#parent-->
 * 父消息 id
 * <!--#callid-->
 * 工具调用 id
 * <!--#args-->
 * {\"code\":\"...\"}
 * <!--#result-->
 * 工具输出
 * <!--@end-->
 * ```
 *
 * ⚠️ **id / parentId 必须进文件**：它们是消息树的结构信息（§4.13 契约 2）。
 * 丢掉之后导入的会话只剩一条线性链 —— 同一提问下的多条回复会被拉平成兄弟，
 * 「重新生成 / 编辑中间那条」再也定位不到锚点。工具调用 id 同理：
 * 续聊请求里的 tool_calls[].id 与 tool_call_id 全空 → 上游按非法 id 拒绝。
 *
 * 「块级」标记用 `<!--@...-->`，「子级」用 `<!--#...-->`：正文里出现同族标记才会误切，
 * 两族分开后概率极低。工具调用必须带 `<!--@end-->` 收尾——它的结果正文可能很长，
 * 靠下一个块头判断结束会让「正文里恰好有 `<!--@`」变成灾难。
 */
object SessionMarkdown {

    /** 格式版本标记（导入时用来识别「这是本工具导出的文件」）。 */
    const val FORMAT = "agent-toolbox:session:v1"

    /** 头部行 `<!--key:value-->`（子段标记以 `#` 开头，与它不冲突）。 */
    private val HEADER_RE = Regex("^<!--([A-Za-z]+):(.*)-->$")

    /** 块头 `<!--@kind-->`；工具块形如 `<!--@tool:name-->`，收尾是 `<!--@end-->`。 */
    private val BLOCK_RE = Regex("^<!--@([A-Za-z]+(?::[^>]*)?)-->$")

    /** 子段标记 `<!--#name-->`：值跟在标记行余下部分，或从下一行继续。 */
    private val SECTION_RE = Regex("^<!--#([A-Za-z0-9_]+)-->(.*)$")

    /** 前多少行内没见到格式标记就判定「不是本工具的文件」：标记必在头部，不必读完整份。 */
    private const val FORMAT_SCAN_LINES = 200

    /** 每多少行回调一次进度（逐行回调等于让 UI 每行切一次线程，得不偿失）。 */
    private const val PROGRESS_EVERY_LINES = 200

    /** 解析结果。 */
    data class Parsed(
        val title: String = "",
        val sessionId: String = "",
        val backend: String = "",
        val messages: List<ChatMessage> = emptyList(),
    )

    /**
     * 序列化为 Markdown。
     *
     * 正文里的标记族必须**转义**：用户完全可能让模型输出整行 `<!--@assistant-->`，
     * 不转义的话导入时那一行会被当成块头，把一条消息劈成两半。
     * 转义规则：正文里的 `<!--@` → `<!--&@`、`<!--#` → `<!--&#`（解码时反向还原）。
     * 已知边界：原文若本身就含 `<!--&@`，解码后会变成 `<!--@`（转义不是完全双射）——
     * 这是刻意的取舍：正文里出现「标记族」比出现「& + 标记族」常见得多。
     *
     * @param exportedAt ISO-8601 本地时间（调用方格式化，core 不碰 java.time 以免影响纯 JVM 测试）
     */
    fun encode(
        title: String,
        sessionId: String,
        backend: String,
        messages: List<ChatMessage>,
        exportedAt: String,
    ): String {
        val sb = StringBuilder()
        encodeTo(sb, title, sessionId, backend, messages, exportedAt)
        return sb.toString()
    }

    /**
     * 流式序列化到任意 [Appendable]（导出直接写文件时用）：不构造整份 Markdown 字符串；
     * 单条正文逐段转义写入，也不为每个字段复制一份 escape 后的整串。
     */
    fun encodeTo(
        out: Appendable,
        title: String,
        sessionId: String,
        backend: String,
        messages: List<ChatMessage>,
        exportedAt: String,
    ) {
        out.append("# ").append(sanitizeHeader(title.ifBlank { "未命名会话" })).append("\n\n")
        out.append("<!--").append(FORMAT).append("-->\n")
        out.append("<!--id:").append(sanitizeHeader(sessionId)).append("-->\n")
        out.append("<!--backend:").append(sanitizeHeader(backend)).append("-->\n")
        out.append("<!--exported:").append(sanitizeHeader(exportedAt)).append("-->\n\n")
        for (m in messages) {
            val tc = m.toolCall
            when {
                tc != null -> {
                    out.append("<!--@tool:").append(tc.name).append("-->\n")
                    appendMessageMeta(out, m)
                    // 工具调用 id：续聊时 assistant(tool_calls).id 与 tool.tool_call_id 都用它，
                    // 空 id 会让上游按非法 tool_call id 拒绝整个请求。
                    out.append("<!--#callid-->"); appendEscaped(out, tc.id); out.append("\n")
                    out.append("<!--#args-->"); appendEscaped(out, tc.arguments); out.append("\n")
                    out.append("<!--#result-->"); appendEscaped(out, tc.result); out.append("\n")
                    out.append("<!--@end-->\n\n")
                }
                m.isUser -> {
                    out.append("<!--@user-->\n")
                    appendMessageMeta(out, m)
                    out.append("<!--#content-->"); appendEscaped(out, m.content); out.append("\n\n")
                }
                else -> {
                    out.append("<!--@assistant-->\n")
                    appendMessageMeta(out, m)
                    if (m.thinking.isNotBlank()) {
                        out.append("<!--#thinking-->"); appendEscaped(out, m.thinking); out.append("\n")
                    }
                    out.append("<!--#content-->"); appendEscaped(out, m.content); out.append("\n\n")
                }
            }
        }
    }

    /**
     * 解析导出文件（整串入口）。
     *
     * @return 解析结果；不是本工具导出的文件时返回 null（调用方提示「这不是会话导出文件」）。
     */
    fun decode(md: String): Parsed? = decodeLines(md.lineSequence())

    /**
     * 流式解析：逐行喂状态机，**内存峰值 = 单条消息正文**，而不是整份文件。
     *
     * 为什么必须流式（大文件导入把界面卡死 / 黑屏的根因）：
     *  - 老实现 `md.replace("\r\n","\n")` 先复制一份全文；
     *  - 再 `findAll(text).toList()` 为**每个块**保留 MatchResult；
     *  - 再逐块 `substring` 又复制一次。
     * 三次拷贝叠加，峰值约为文件大小的 3~5 倍；再加上导入整段跑在主线程，几十 MB 直接 ANR。
     * 增量状态机把「按块切全文」换成「逐行累积当前块」，只保留当前块正文。
     *
     * 与老实现对行为对齐（有单测守着）：
     *  - 块头 `<!--@kind-->` / 子段标记 `<!--#name-->` 必须**独占一行**才算标记
     *    （正文里的同名文本已被 [escape] 转义，见文件头格式说明）；
     *  - 子段内容 = 标记行 `-->` 之后的余下部分 + 后续行，到下一个 `<!--#` 行为止，末尾 trim；
     *  - 老格式（没有 `<!--#content-->` 段）整块正文即 content；
     *  - 头部 `<!--id:...-->` / `<!--backend:...-->` 取首次出现，标题取首个 `# ` 行。
     *
     * @param lines 逐行文本；可来自 [String.lineSequence]，也可来自 `Reader.readLine()`。
     * @param onProgress 进度回调（已读行数、已读字符数），每 [PROGRESS_EVERY_LINES] 行触发一次。
     */
    fun decodeLines(
        lines: Sequence<String>,
        onProgress: ((lines: Int, chars: Long) -> Unit)? = null,
    ): Parsed? {
        var title = ""
        var sessionId = ""
        var backend = ""
        var sawFormat = false
        var kind = ""
        var rawBody = StringBuilder()
        var sections = LinkedHashMap<String, StringBuilder>()
        var curSec = ""
        var lineNo = 0
        var chars = 0L
        val messages = ArrayList<ChatMessage>()

        fun textOf(name: String): String = sections[name]?.toString()?.trim() ?: ""

        fun flushBlock() {
            val k = kind
            if (k.isNotEmpty()) {
                // 老格式（没有 content 段）整块正文即 content；新格式按 content 段取，
                // 「content 段存在但为空」时也必须取空串，不能回退到整块正文。
                val legacy = rawBody.toString().trim()
                val body = if (sections.containsKey("content")) textOf("content") else legacy
                when {
                    k == "user" -> messages.add(
                        ChatMessage(
                            isUser = true,
                            content = unescape(body),
                            id = unescape(textOf("id")),
                            parentId = unescape(textOf("parent")),
                        )
                    )

                    k == "assistant" -> messages.add(
                        ChatMessage(
                            isUser = false,
                            content = unescape(body),
                            thinking = unescape(textOf("thinking")),
                            id = unescape(textOf("id")),
                            parentId = unescape(textOf("parent")),
                        )
                    )

                    k.startsWith("tool:") -> messages.add(
                        ChatMessage(
                            isUser = false,
                            content = "",
                            toolCall = ToolCallData(
                                id = unescape(textOf("callid")),
                                name = k.removePrefix("tool:").trim(),
                                arguments = unescape(textOf("args")),
                                result = unescape(textOf("result")),
                            ),
                            id = unescape(textOf("id")),
                            parentId = unescape(textOf("parent")),
                        )
                    )
                }
            }
            kind = ""
            rawBody = StringBuilder()
            sections = LinkedHashMap()
            curSec = ""
        }

        for (raw in lines) {
            lineNo++
            chars += raw.length + 1L
            // 进度按行批量回调：逐行回调会让 UI 每行都切一次线程，得不偿失
            if (lineNo % PROGRESS_EVERY_LINES == 0) onProgress?.invoke(lineNo, chars)
            val line = if (raw.endsWith("\r")) raw.substring(0, raw.length - 1) else raw
            if (!sawFormat) {
                if (line.contains(FORMAT)) {
                    sawFormat = true
                } else if (lineNo >= FORMAT_SCAN_LINES) {
                    // 导出文件的格式标记必在头部；扫够行数还没见到，直接判「不是本工具的文件」，
                    // 不必把几百 MB 的无关文件读完
                    return null
                }
            }
            if (title.isEmpty() && line.startsWith("# ")) title = line.removePrefix("# ").trim()
            val header = HEADER_RE.matchEntire(line)
            if (header != null) {
                val key = header.groupValues[1]
                val value = header.groupValues[2].trim()
                if (key == "id" && sessionId.isEmpty()) sessionId = value
                else if (key == "backend" && backend.isEmpty()) backend = value
                continue
            }
            val blockOpen = BLOCK_RE.matchEntire(line)
            if (blockOpen != null) {
                val next = blockOpen.groupValues[1]
                flushBlock()
                if (next != "end") kind = next
                continue
            }
            val secOpen = SECTION_RE.matchEntire(line)
            if (secOpen != null) {
                val name = secOpen.groupValues[1]
                if (sections.containsKey(name)) {
                    // 同名子段只认第一次（老实现的 indexOf 取到的也是首个标记）
                    curSec = ""
                } else {
                    sections[name] = StringBuilder(secOpen.groupValues[2])
                    curSec = name
                }
                continue
            }
            val cur = sections[curSec]
            if (cur != null) cur.append('\n').append(line) else rawBody.append(line).append('\n')
        }
        if (!sawFormat) return null
        flushBlock()
        onProgress?.invoke(lineNo, chars)
        return Parsed(title = title, sessionId = sessionId, backend = backend, messages = messages)
    }

    /**
     * 从 [Reader] 流式解析（reader 由调用方打开并关闭；内存只占一行）。
     *
     * `buffered()` 必须提到 [generateSequence] 外面：放进闭包里等于每取一行都新建一个
     * BufferedReader，第一次 readLine 就把底层流读到尾、后续全是 null，解析结果恒为 null。
     *
     * @param onProgress 同 [decodeLines]。
     */
    fun decodeStream(
        reader: Reader,
        onProgress: ((lines: Int, chars: Long) -> Unit)? = null,
    ): Parsed? {
        val buffered = reader.buffered()
        return decodeLines(generateSequence { buffered.readLine() }, onProgress)
    }

    /** 追加消息的 id / parentId 子段（为空就不写，导入时按空串处理）。 */
    private fun appendMessageMeta(out: Appendable, m: ChatMessage) {
        if (m.id.isNotBlank()) {
            out.append("<!--#id-->"); appendEscaped(out, m.id); out.append("\n")
        }
        if (m.parentId.isNotBlank()) {
            out.append("<!--#parent-->"); appendEscaped(out, m.parentId); out.append("\n")
        }
    }

    /** 逐字符转义写入：与 [escape] 输出一致，但不为整段正文复制一份转义后的字符串。 */
    private fun appendEscaped(out: Appendable, s: String) {
        var i = 0
        val n = s.length
        while (i < n) {
            if (s.startsWith("<!--@", i)) {
                out.append("<!--&@")
                i += 5
            } else if (s.startsWith("<!--#", i)) {
                out.append("<!--&#")
                i += 5
            } else {
                out.append(s[i])
                i++
            }
        }
    }

    /** 头部值单行化：换行会破坏块结构（标题里的换行 + 一行 <!--@user--> 会被切出一条假消息）。 */
    private fun sanitizeHeader(s: String): String =
        s.replace("\r\n", " ").replace("\n", " ").replace("\r", " ").replace("-->", "--&gt;")


    /** 正文反转义（[escape] 的逆操作，见那里的已知边界说明）。 */
    private fun unescape(s: String): String =
        s.replace("<!--&@", "<!--@").replace("<!--&#", "<!--#")


}
