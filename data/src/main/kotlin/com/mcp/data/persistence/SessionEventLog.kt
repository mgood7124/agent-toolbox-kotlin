package com.mcp.data.persistence

import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import com.mcp.serialization.McpJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 会话日志格式版本。写在首行 header 里，供读取方判定是否可解释该日志。
 *
 * 历史：1 = header + 事件行；2 = 事件行新增可选字段 [PtcToolPayload]，用来把「PTC 程序内子调用」
 * 从独立审计行（ptc/call·ptc/result，与父消息各写一行、只靠 parentId 字符串关联）改成**内联折叠**
 * 在所属消息上（[SessionLogEvent.ptcCalls]）。旧日志仍按 1 读，见 [SessionEventLog.LOG_VERSION_SUPPORTS_INLINE_PTC]。
 */
const val SESSION_LOG_VERSION = 2

/**
 * 日志专用序列化器：`encodeDefaults=true` 让 `type`/`version`/`seq` 显式落盘，日志自描述、
 * 无需依赖「缺省字段回填默认值」的脆弱约定（对齐 dsh 总是写出 `type: 'session'` 与 `seq`）。
 * 读取仍走宽容的 [McpJson]，两者共享同一组 @Serializable 模型，显式字段只是多解几个已知键。
 */
private val LogJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * 会话日志首行：不可变会话元数据，`type: "session"` 用于与事件行区分。
 * 借鉴 deepseek-harness 的 `HeaderLine`：日志是一个「header 行 + 连续事件行」的
 * append-only 文件，header 让读取方无需解析整篇即可识别身份与格式版本。
 */
@Serializable
data class SessionLogHeader(
    val type: String = "session",
    val version: Int = SESSION_LOG_VERSION,
    val id: String,
    val createdAt: Long,
    val tag: String = ""
)

/**
 * 一条仅追加的会话事件。`seq` 从 0 连续递增，是事件溯源日志「连续、可校验」的
 * 不变量来源；消息字段内联（等价于一条 [ChatMessage] 载荷）。
 *
 * 之所以内联而不是嵌套 payload：旧版磁盘上的「裸 ChatMessage JSONL」恰好是本
 * 结构的子集（type/seq 都有默认值），因此可用同一反序列化器读取新旧两种 JSONL，
 * 实现平滑迁移。
 */
@Serializable
data class SessionLogEvent(
    val type: String = "message",
    val seq: Long = 0,
    val isUser: Boolean = false,
    val content: String = "",
    val thinking: String = "",
    val toolCall: ToolCallData? = null,
    val id: String = "",
    val parentId: String = "",
    /**
     * 父事件的 [seq]（嵌套事件用）。PTC 的 `ptc/call` / `ptc/result` 挂在外层
     * `run_code` 调用事件之下，日志重放时可据此还原调用树；顶层事件为 null。
     * 有默认值 ⇒ 旧日志可无字段读取，向后兼容。
     */
    val parentSeq: Long? = null,
    /** 嵌套深度（0 = 顶层）。用于 UI 缩进渲染，避免递归计算 parentSeq。 */
    val depth: Int = 0,
    /**
     * PTC 程序内的子工具调用（内联折叠，v2 起）。
     * 只有 `type == "message"` 且本轮程序调用过工具的消息才非空；
     * 旧日志（v1）里这些子调用是独立的 `ptc/call` / `ptc/result` 事件行，读取时由
     * [SessionEventLog.foldLegacyPtcEvents] 还原成本字段，UI / 模型历史看到的都是同一个形状。
     */
    val ptcCalls: List<PtcToolPayload> = emptyList(),
    /**
     * 消息来源（[com.mcp.core.chat.ChatMessage.source] 的小写名）。
     *
     * 此前这个领域字段**落盘即丢**：`of()` 不写、`toMessage()` 不读，
     * 于是「这条 user 消息是人打的还是机器写的」在磁盘上无从分辨，
     * 前端只能靠正文特征去猜 —— 压缩检查点就是这样被误当成用户发言的。
     *
     * 空串 = 老日志 / 用户亲手打的（老数据没有这个字段，读出来就是空）。
     */
    val source: String = "",
    /** 仅压缩事件使用。第一条保留的历史 id 与其父级，旧记录缺失时不可猜测切点。 */
    val retainedStartId: String? = null,
    val retainedParentId: String? = null,
) {
    /**
     * 还原为领域消息对象。
     *
     * 全部用具名参数：ChatMessage 的构造顺序是
     * (isUser, content, thinking, toolCall, id, parentId, source)，
     * 一旦有人往中间插字段，位置参数会把值悄悄错位到别的字段上。
     */
    fun toMessage(): ChatMessage = ChatMessage(
        isUser = isUser,
        content = content,
        thinking = thinking,
        toolCall = toolCall,
        id = id,
        parentId = parentId,
        source = source,
    )

    companion object {
        fun of(seq: Long, m: ChatMessage, ptcCalls: List<PtcToolPayload> = emptyList()): SessionLogEvent = SessionLogEvent(
            seq = seq,
            isUser = m.isUser,
            content = m.content,
            thinking = m.thinking,
            toolCall = m.toolCall,
            id = m.id,
            parentId = m.parentId,
            // 空列表不落盘：绝大多数消息没跑过程序，每个事件行都拖一个 `"ptcCalls":[]` 纯属浪费
            ptcCalls = ptcCalls,
            source = m.source,
        )
    }
}

/**
 * PTC 程序内的一次子工具调用（调用 + 结果折叠成一条）。
 *
 * 为什么内联在消息上而不是独立事件行：旧设计里 `ptc/call` / `ptc/result` 是两条独立的会话事件，
 * 与它们所属的那条助手消息只有「parentId 字符串相等」这一层弱关联 —— 实际落盘数据显示
 * parentId 存的是 `runCode:<runId>:<描述>`（每次运行唯一），而助手消息的 id 是 `"12"` 这类本地序号，
 * 于是这批审计行成了永远挂不上的孤儿：模型历史看不到（正确），界面也看不到（丢失工作痕迹），
 * 更糟的是编辑/重新生成触发 [PersistenceCoordinator.rebuild] 时它们被静默丢弃。
 *
 * 折叠进消息以后：一次追加 = 一条消息行（含它的子调用树），rebuild 天然带着它们，
 * 且前端渲染历史时可以像实时流一样把工具卡片摆回正文中间。
 */
@Serializable
data class PtcToolPayload(
    /** 子调用序号（一次程序运行内从 1 递增，跨运行不复位）。 */
    val seq: Int = 0,
    val name: String = "",
    /**
     * 外层 run_code 的 `description`（模型写的 5-10 词概述）。
     *
     * 为什么带它：界面上「程序内调用」卡片只有「● run_bash」一行 —— 看不出这段程序
     * 在干什么（用户原话：「工具名称和调用说明呢？」）。description 在 PtcDispatchEvent
     * 里本来就有，只是落盘时被丢掉了。旧日志没有这个字段 → 默认空串，前端回退到工具名。
     */
    val description: String = "",
    /** 调用参数（JSON 文本，原样保留，UI 负责截断展示）。 */
    val arguments: String = "",
    /** 结果文本；[error] 非空时这里通常是错误摘要。 */
    val result: String = "",
    val error: String? = null,
    /** 耗时（毫秒）；未知为 0。 */
    val durationMs: Long = 0,
    /** 嵌套深度：程序内再调 run_code 时递增，仅用于缩进展示。 */
    val depth: Int = 0
)

/**
 * 一次日志扫描的结果：header（新版才有）、可解析的事件前缀、是否存在 torn-tail，
 * 以及是否为带 header 的新版格式。
 */
data class LogScan(
    val meta: SessionLogHeader?,
    val events: List<SessionLogEvent>,
    val tornTail: Boolean,
    val hasHeader: Boolean
)

/**
 * 会话日志编解码 + 增量兼容扫描。
 *
 * 借鉴 deepseek-harness 的 `SessionLogScanner`：扫描只解码「完整的新行结尾记录」，
 * 末尾若存在一行没有换行结尾（写入中途断电/崩溃留下的半行），视为 torn-tail 而不
 * 丢弃已提交的前缀——下次 append 时截断该半行即可自愈。
 *
 * 兼容三种历史磁盘格式：
 *  1. 旧 JSON 数组 `[ {...}, {...} ]`
 *  2. 旧裸 ChatMessage JSONL（无 header、无 type/seq）
 *  3. 新 header + 事件行（`type/seq` 内联）
 */
object SessionEventLog {

    fun headerLine(h: SessionLogHeader): String = LogJson.encodeToString(h)

    fun eventLine(e: SessionLogEvent): String = LogJson.encodeToString(e)

    /**
     * 解码一行事件；空行或坏行返回 null。
     *
     * 与 [scan] 里的逐行解码同语义，供**流式**处理复用（见 [SessionLogCompactor]）——
     * 那条路径不能先把整份日志读成 String，否则百 MB 级文件会重演 OOM。
     */
    fun decodeEventLine(line: String): SessionLogEvent? =
        runCatching { McpJson.decodeFromString<SessionLogEvent>(line) }.getOrNull()

    /**
     * 从事件流派生「模型历史」：只取 `type == "message"` 的事件。
     * PTC 的 `ptc/call` / `ptc/result` 是审计事件（子调用不进模型上下文），
     * 若不在此过滤，它们会被当成消息塞回历史并污染后续请求。
     */
    fun messagesOf(events: List<SessionLogEvent>): List<ChatMessage> =
        events.filter { it.type == MESSAGE_TYPE }.map { it.toMessage() }

    /** 消息事件类型（默认值，见 [SessionLogEvent.type]）。 */
    const val MESSAGE_TYPE = "message"

    /**
     * 压缩检查点事件类型：记录「哪几条消息被摘要替换、摘要原文是什么、保留了几条」。
     *
     * 为什么要落盘（对齐 deepseek-harness 的 `compaction/summary` + surfaceOp replace）：
     * 压缩原先只改内存里「这一次要发出去的内容」，存档不动。于是每次发消息从历史重铺时，
     * 刚压掉的内容原样回来 —— 表现为「发一条压一次、压了等于白压」。把检查点写进日志后，
     * 重铺时按它重建，压缩成果才能跨轮存活。
     */
    const val COMPACTION_TYPE = "compaction"

    // ── PTC 子调用：类型常量与 v1 折叠 ─────────────────────────────

    /** 「PTC 子调用」事件类型前缀（只有 v1 的独立审计行才用得到）。 */
    const val PTC_TYPE_PREFIX = "ptc/"

    /** 是否是 PTC 子调用审计事件（v1 日志里它们与 message 事件平铺存放）。 */
    fun isPtcType(type: String): Boolean = type.startsWith(PTC_TYPE_PREFIX)

    /**
     * 把 v1 日志里的独立审计事件（`ptc/call` / `ptc/result`）折叠成
     * 「所属消息 + [PtcToolPayload] 列表」。
     *
     * 归属规则（按可靠度递减，任一命中即归）：
     *  1. 事件的 `parentId` **等于**某条 message 的 `id` —— 这是设计本意，但历史数据里几乎不成立；
     *  2. 事件的 `parentId` 以 `runCode:` 开头，取 `runCode:` 之后那段（`<runId>:<描述>` 里的 runId）
     *     去比对 message.toolCall.id 的后半段（`runCode:<runId>`）—— 实际落盘的形态；
     *  3. 都挂不上：归给「日志里位于它之前、最近的 message 事件」（时间上就是它那次程序运行的主人）。
     *
     * 孤儿审计事件**不再进入消息历史**（[messagesOf] 本来就过滤掉了），折叠只是让它们能被 UI
     * 当作某条助手消息的工具卡片显示出来，而不是永久丢失。
     *
     * @return 折叠后的消息事件列表（顺序与输入中的 message 事件一致）
     */
    fun foldLegacyPtcEvents(events: List<SessionLogEvent>): List<SessionLogEvent> {
        // 压缩检查点事件必须原样保留：它不参与 PTC 折叠，但重铺历史时要用它重建「压缩后的形态」。
        // 早期写法直接 filter 成 message，等于把检查点丢掉，压缩成果又会在下一次重铺时蒸发。
        if (events.none { isPtcType(it.type) }) return events.filter { it.type == MESSAGE_TYPE || it.type == COMPACTION_TYPE }

        // 消息 id → 它的事件下标（规则 1：审计事件的 parentId 恰好是某条消息的 id）
        val idToEventIdx = HashMap<String, Int>()
        // 「runCode:<runId>」→ 消息事件下标（规则 2：审计事件的 parentId 是 runCode:<runId>:<描述>）
        val runKeyToEventIdx = HashMap<String, Int>()
        for ((i, ev) in events.withIndex()) {
            if (ev.type != MESSAGE_TYPE) continue
            if (ev.id.isNotEmpty()) idToEventIdx[ev.id] = i
            ev.toolCall?.id?.let { callId -> runKeyOf(callId)?.let { runKeyToEventIdx[it] = i } }
        }

        val pendingCalls = HashMap<String, SessionLogEvent>()
        val perMessage = HashMap<Int, MutableList<PtcToolPayload>>()
        val messageOrder = ArrayList<Int>()
        var lastMessageIdx = -1

        for ((i, ev) in events.withIndex()) {
            if (ev.type == MESSAGE_TYPE) {
                lastMessageIdx = i
                messageOrder.add(i)
                continue
            }
            if (!isPtcType(ev.type)) continue

            val owner = resolveOwner(ev, idToEventIdx, runKeyToEventIdx, lastMessageIdx)
            if (owner < 0) continue

            // result 行：与同 id 的 call 行配对后折叠成一条。找不到配对的 call 也照样生成
            // （call 行可能被上一次 rebuild 丢掉，或者本来就只有 result 被落盘）。
            val isResult = ev.type.endsWith("result") || ev.toolCall?.result?.isNotEmpty() == true
            if (isResult) {
                val call = pendingCalls.remove(ev.id)
                perMessage.getOrPut(owner) { mutableListOf() }.add(payloadOf(call, ev))
            } else {
                pendingCalls[ev.id] = ev
            }
        }
        // 只落了 call 没等到 result（进程被杀 / 用户取消）：也保留一条，UI 显示成「未完成」
        for ((_, call) in pendingCalls) {
            val owner = resolveOwner(call, idToEventIdx, runKeyToEventIdx, lastMessageIdx)
            if (owner < 0) continue
            perMessage.getOrPut(owner) { mutableListOf() }.add(payloadOf(call, null))
        }

        // 输出 = 消息事件（按原顺序、补上折叠的子调用）+ 压缩检查点事件（原样、按原顺序）。
        // 检查点不参与 PTC 折叠，但它必须留在结果里：重铺历史靠它重建压缩后的形态。
        val out = ArrayList<SessionLogEvent>(messageOrder.size + 4)
        for (eventIdx in messageOrder) {
            val calls = perMessage[eventIdx]
            out.add(if (calls.isNullOrEmpty()) events[eventIdx] else events[eventIdx].copy(ptcCalls = calls.toList()))
        }
        for (ev in events) {
            if (ev.type == COMPACTION_TYPE) out.add(ev)
        }
        return out
    }

    /** `runCode:<runId>:<描述>` → `runCode:<runId>`；不是 runCode 形态则返回 null。 */
    private fun runKeyOf(callId: String): String? {
        if (!callId.startsWith("runCode:")) return null
        val parts = callId.split(':')
        return if (parts.size >= 2) parts[0] + ":" + parts[1] else callId
    }

    /** 找出某条审计事件所属的 message 事件下标（-1 = 无法归属）。规则见 [foldLegacyPtcEvents]。 */
    private fun resolveOwner(
        ev: SessionLogEvent,
        idToEventIdx: Map<String, Int>,
        runKeyToEventIdx: Map<String, Int>,
        lastMessageIdx: Int
    ): Int {
        val pid = ev.parentId
        if (pid.isNotEmpty()) {
            idToEventIdx[pid]?.let { return it }
            runKeyOf(pid)?.let { key -> runKeyToEventIdx[key]?.let { idx -> return idx } }
        }
        // 兜底：时间上紧邻的前一条消息就是它那次程序运行的宿主
        return lastMessageIdx
    }

    /** call + result 两条事件 → 一条 [PtcToolPayload]。任一可为 null（缺失的一半）。 */
    private fun payloadOf(call: SessionLogEvent?, result: SessionLogEvent?): PtcToolPayload {
        val args = call?.toolCall?.arguments?.takeIf { it.isNotEmpty() } ?: call?.content.orEmpty()
        val raw = result?.toolCall?.result?.takeIf { it.isNotEmpty() } ?: result?.content.orEmpty()
        // 失败事件：PtcLogAdapter 把错误写进 content（"错误: xxx"），toolCall.result 留空
        val failed = raw.startsWith("错误") && result?.toolCall?.result?.isNullOrEmpty() == true
        return PtcToolPayload(
            seq = (call?.seq ?: result?.seq ?: 0L).toInt(),
            name = call?.toolCall?.name?.takeIf { it.isNotEmpty() } ?: result?.toolCall?.name.orEmpty(),
            arguments = args,
            result = raw,
            error = if (failed) raw else null,
            durationMs = 0,
            depth = call?.depth ?: result?.depth ?: 0
        )
    }

    /**
     * 按行切分文本，并无损保留「结尾是否有换行」这一信息（用于判定最后一行为
     * 完整提交还是 torn tail）。`String.split('\n')` 会吞掉末尾空段，故此处手动处理。
     */
    private fun splitLines(text: String): Pair<List<String>, Boolean> {
        if (text.isEmpty()) return emptyList<String>() to true
        val endsWithNewline = text.endsWith("\n")
        val raw = text.split("\n")
        val lines = if (endsWithNewline) raw.dropLast(1) else raw
        return lines to endsWithNewline
    }

    /** 首行是否为合法 header；是则返回 (header, 事件起始行下标)，否则 (null, 0)。 */
    private fun parseHeader(firstLine: String?): Pair<SessionLogHeader?, Int> {
        val line = firstLine ?: return null to 0
        val h = runCatching { McpJson.decodeFromString<SessionLogHeader>(line) }.getOrNull()
            ?: return null to 0
        // header 要求缺省字段 id/createdAt（无默认值）成立；type 由默认值保证为 "session"。
        return if (h.type == "session" && h.id.isNotEmpty()) h to 1 else null to 0
    }

    /**
     * 从完整日志文本重建事件前缀。
     * - 旧 JSON 数组：解码为 [ChatMessage] 列表，按序赋 seq。
     * - JSONL（新旧皆可）：首行尝试 header，其余每行解码为 [SessionLogEvent]；
     *   seq 以「事件在日志中的位置」为准（旧格式无 seq 记录，靠位置推导）。
     * - torn-tail：最后一行无换行结尾且解析失败时，标记 [LogScan.tornTail] 并保留
     *   已解析前缀（不丢弃中间已提交消息）。
     * - 中间损坏行：停止扫描并保留此前的前缀（与 dsh「保留 committed prefix」一致）。
     */
    fun scan(text: String): LogScan {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return LogScan(null, emptyList(), false, false)

        // 旧 JSON 数组格式
        if (trimmed.startsWith("[")) {
            val list = runCatching { McpJson.decodeFromString<List<ChatMessage>>(text) }.getOrNull()
            if (list == null) return LogScan(null, emptyList(), !text.endsWith("\n"), false)
            val events = list.mapIndexed { i, m -> SessionLogEvent.of(i.toLong(), m) }
            return LogScan(null, events, false, false)
        }

        val (lines, endsWithNewline) = splitLines(text)
        if (lines.isEmpty()) return LogScan(null, emptyList(), false, false)

        val (meta, startIndex) = parseHeader(lines.firstOrNull())
        val events = mutableListOf<SessionLogEvent>()
        var torn = false

        for (idx in lines.indices) {
            if (idx < startIndex) continue
            val line = lines[idx]
            if (line.isBlank()) continue
            val ev = runCatching { McpJson.decodeFromString<SessionLogEvent>(line) }.getOrNull()
            if (ev == null) {
                // 最后一行且无换行结尾 → torn tail（半行），忽略但标记，可自愈。
                if (idx == lines.lastIndex && !endsWithNewline) torn = true
                break
            }
            // 以解析顺序重建 seq（新旧格式统一由位置锚定，避免旧数据 seq 全 0 造成断裂）。
            events.add(ev.copy(seq = events.size.toLong()))
        }
        return LogScan(meta, events, torn, meta != null)
    }

    /**
     * 流式版本的事件日志扫描：与 [scan] 语义一致，但不把整份日志读成一个 String，
     * 也不做 `split("\n")` 的全文副本。
     *
     * 为什么需要：日志再瘦身（[SessionLogShrink] 单字段 8KB 外置）也可能因条数多而到几十 MB；
     * 旧路径 `readRaw` → 整串 → split 列表 → 逐行 decode 的峰值约是文件大小的 3~5 倍。
     * 这里一次只持有一行（多数行 < 几 KB）+ 解码后的事件对象，峰值与文件总大小无关。
     *
     * 旧 JSON 数组格式（历史遗留）仍需整体解码，走与 [scan] 相同的路径；JSONL 才是热路径。
     */
    fun scanStream(input: java.io.Reader): LogScan {
        val pushback = java.io.PushbackReader(
            if (input is java.io.BufferedReader) input else java.io.BufferedReader(input),
            1,
        )
        // 跳过前导空白判格式（旧 scan 用 trimStart 判 JSON 数组）；但保留「前导空白里是否换过行」：
        // 旧实现按原始文本 split，若第一行是空行，header 识别会失败（parseHeader(null)），
        // 第一行真正的 JSON 会被当成普通事件。这里用 leadingNewline 复刻该语义。
        var first = pushback.read()
        var leadingNewline = false
        while (first >= 0 && first.toChar().isWhitespace()) {
            if (first == '\n'.code) leadingNewline = true
            first = pushback.read()
        }
        if (first < 0) return LogScan(null, emptyList(), false, false)

        if (first.toChar() == '[') {
            // 旧格式：一次性解码（极少见，且旧文件通常很小）。
            val sb = StringBuilder()
            sb.append('[')
            val buf = CharArray(16 * 1024)
            while (true) {
                val n = pushback.read(buf)
                if (n < 0) break
                sb.append(buf, 0, n)
            }
            val text = sb.toString()
            val list = runCatching { McpJson.decodeFromString<List<ChatMessage>>(text) }.getOrNull()
            if (list == null) return LogScan(null, emptyList(), !text.endsWith("\n"), false)
            val events = list.mapIndexed { i, m -> SessionLogEvent.of(i.toLong(), m) }
            return LogScan(null, events, false, false)
        }

        pushback.unread(first)
        val lines = StreamLines(pushback)
        var meta: SessionLogHeader? = null
        var startIndex = 0
        val events = ArrayList<SessionLogEvent>()
        var torn = false
        var index = 0
        while (true) {
            val line = lines.nextLine() ?: break
            if (index == 0) {
                if (!leadingNewline) {
                    val (m, si) = parseHeader(line)
                    meta = m
                    startIndex = si
                }
            }
            if (index >= startIndex && line.isNotBlank()) {
                val ev = runCatching { McpJson.decodeFromString<SessionLogEvent>(line) }.getOrNull()
                if (ev == null) {
                    // 最后一行且文件末尾没有换行 → torn tail（半行）；否则是中间损坏行，保留已提交前缀。
                    if (!lines.lastLineTerminated) torn = true
                    break
                }
                events.add(ev.copy(seq = events.size.toLong()))
            }
            index++
        }
        return LogScan(meta, events, torn, meta != null)
    }

    /**
     * 逐行读取但不复制整份文本：内部 16KB 缓冲，按 `\n` 切行（与旧 `split("\n")` 一致，
     * 行尾的 `\r` 留给 JSON 解析器按空白处理）。
     */
    private class StreamLines(private val reader: java.io.Reader) {
        private val buf = CharArray(16 * 1024)
        private var pos = 0
        private var len = 0
        /** 最近一次 nextLine() 是否以换行符收尾（false 且返回非空 = EOF 结尾）。 */
        var lastLineTerminated: Boolean = true
            private set

        fun nextLine(): String? {
            val sb = StringBuilder(256)
            var sawAny = false
            while (true) {
                if (pos >= len) {
                    len = reader.read(buf)
                    pos = 0
                    if (len < 0) {
                        lastLineTerminated = false
                        return if (sawAny) sb.toString() else null
                    }
                }
                val c = buf[pos++]
                sawAny = true
                if (c == '\n') {
                    lastLineTerminated = true
                    return sb.toString()
                }
                sb.append(c)
            }
        }
    }
}
