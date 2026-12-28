package com.mcp.apifwd

import com.mcp.llm.ChatMessage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * 外部对话（`/v1` 意义上的一个 OpenAI 会话）在本地的那份记录。
 *
 * 这是设计文档 §7.2 的「外部上下文库」条目。判据是**上游接口形态**，不是后端名字：
 *  - 接受全量 `messages[]` 的后端（Web 自动化）不需要它；
 *  - DeepSeek 逆向**只接受「单条 prompt + parent_message_id」**，没有"一次投喂整段历史"
 *    的接口 —— 续聊只能靠服务端锚点串链，所以本地记录是必需品而非优化。
 *
 * 字段口径与现有 DeepSeek 逆向那套**一一对应**（不新造机制）：
 *  - [serverSessionId] ↔ `ChatBridge.SessionState.serverSessionId`
 *  - [anchorMessageId] ↔ `ChatBridge.SessionState.parentMessageId`
 *  - [idOffset]        ↔ `ChatBridge.SessionState.idOffset`
 *
 * ## 对齐关系（前缀比对的全部依据）
 *
 * `turns[i]` 对应**客户端 messages 数组**里的第 `packedThrough + i` 条。
 *
 * 打包重放之后，客户端前 N 条被吞进**一条** prompt，不再与 turns 逐条对应，
 * 所以用 [packedThrough] 记住被吞掉的条数，比对从它之后开始。
 * 少了这个字段，**重放后的第一次续聊必然被误判成分叉**，白跑一次重放。
 */
@Serializable
data class ConversationRecord(
    @SerialName("conv_key") val convKey: String,
    @SerialName("internal_sid") val internalSid: String,
    @SerialName("backend") val backend: String,
    /**
     * 该记录是**绑定模式的注入台账**，而非对话记忆。
     *
     * 两种用途的生命周期不同，必须显式区分 —— 早前混在同一个文件里，派生出两个真实缺陷：
     *  1) 台账只维护 serverSessionId / anchor / 声明指纹，**从不维护 turns**，
     *     于是"空 turns"成了任何请求的前缀，前缀反查会误命中它、把无关对话合并进来；
     *  2) 记录自身的结构契约（turns[i] ↔ 客户端第 packedThrough+i 条）被违反。
     * 有了这个标记，反查可以**按语义**排除台账，而不是靠 turns 是否为空去猜。
     */
    @SerialName("bound") val bound: Boolean = false,
    @SerialName("server_session_id") val serverSessionId: String? = null,
    @SerialName("anchor_message_id") val anchorMessageId: String? = null,
    @SerialName("id_offset") val idOffset: Long = 0L,
    @SerialName("packed_through") val packedThrough: Int = 0,
    @SerialName("turns") val turns: List<TurnRecord> = emptyList(),
    /**
     * 已注入过的**客户端系统提示词**指纹（台账）。
     *
     * 不能拿"会话有没有锚点"当"系统提示词注入过没有"的代理 ——
     * 那会让已有历史的会话永远注入不进去，也会在锚点读取有偏差时每轮重复注入。
     * 用指纹比对才是"变了才注入"的正确判据。
     */
    /**
     * 本会话已下发过的 `tool_call_id`（跨轮累积，用于保证**全局唯一**）。
     *
     * 为什么必须由网关记：OpenAI 规范里 `tool_call_id` 是**服务端生成**的，客户端只回传。
     * 而本机模型（尤其被要求「按 OpenAI 响应格式输出」时）会每轮都写 `call_1` ——
     * 实测两次独立请求返回的都是 `call_1`。客户端一旦把历史累积起来回传，
     * 同一个 id 就对应了多个工具结果，客户端无法把它们关联回正确的调用
     * （App 内链路的 ToolCallGuard 会直接拒绝第二个，表现为「工具被吞掉」）。
     *
     * 这里落盘而不是只放内存：记录本身就是「跨请求的会话状态」，
     * 重启后同一会话仍在续聊，id 必须接着保证唯一。
     */
    @SerialName("used_tool_call_ids") val usedToolCallIds: List<String> = emptyList(),
    @SerialName("system_fp") val systemFp: String? = null,
    /** 已注入过的**工具声明**指纹（同上）。 */
    @SerialName("tools_fp") val toolsFp: String? = null,
    /**
     * **被作废的尝试**留在上游的条目 id（function_call / reasoning / message item 的 id）。
     *
     * 重试是允许的（格式错误重试、瞬时失败重试），但重试前那一版回复已经发到上游、
     * 条目也已落库，而它的工具结果永远不会回来。若下一轮仍按 id 引用它，上游直接拒：
     *   `No tool output found for tool call call_xxx`（现场日志，Responses 后端）。
     *
     * 这里集中登记这些「孤儿 id」，由 Responses 请求构造侧统一过滤：不回放、不引用、
     * 也不让它们占着 tool_call 命名空间。客户端**从没见过**这些 id，丢掉毫无副作用。
     */
    @SerialName("discarded_upstream_items") val discardedUpstreamItems: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: Long = 0L,
    @SerialName("last_used_at") val lastUsedAt: Long = 0L,
) {
    /** 客户端 messages 中已被本记录覆盖的条数（打包点 + 逐条记录的轮次）。 */
    val coveredMessages: Int get() = packedThrough + turns.size
}

/**
 * 单个轮次在记录里的形态。
 *
 * [fingerprint] 是**归一化内容指纹**，只用于前缀比对 —— 刻意不存全文：
 * 记录要频繁落盘，体积压到最小（单条约 100B），
 * 这样"多留几个记录"的代价远低于"频繁触发打包重放"。
 */
@Serializable
data class TurnRecord(
    @SerialName("role") val role: String,
    @SerialName("fp") val fingerprint: String,
    @SerialName("local_id") val localMessageId: String = "",
    @SerialName("server_id") val serverMessageId: String? = null,
)

// ───────────────────────── 归一化与指纹 ─────────────────────────

/** 客户端一条消息的归一化视图：比对只需要角色与内容指纹。 */
data class ClientTurn(val role: String, val fingerprint: String)

/**
 * 内容指纹。
 *
 * ⚠️ 归一化规则必须与「记录时」**逐字一致**。两边不同，正常续聊就会被误判成分叉，
 * 触发一次代价高昂且有损的打包重放 —— 这是本模块最容易踩的坑。
 *
 * 这里只做**保守**归一：统一换行、去行尾空白、整段 trim、角色小写。
 *  - 覆盖客户端常见的重新序列化（CRLF/LF 混用、行尾空格、首尾空行）；
 *  - **不做**大小写折叠 / 空白压缩 / 标点归一 —— 那些会把语义不同的消息混为一谈，
 *    比"偶尔多一次重放"危险得多。
 */
fun turnFingerprint(role: String, content: String?): String {
    val r = role.trim().lowercase()
    val body = content.orEmpty()
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .lines()
        .joinToString("\n") { it.trimEnd() }
        .trim()
    return sha256Hex(r + "\u0000" + body).take(32)
}

/** 把客户端 messages 归一化成可比对序列。 */
fun normalizeClientMessages(messages: List<ChatMessage>): List<ClientTurn> =
    messages.map { ClientTurn(it.role.trim().lowercase(), turnFingerprint(it.role, it.content)) }

/** 由一条消息构造记录项。 */
fun turnRecordOf(
    role: String,
    content: String?,
    localId: String = "",
    serverId: String? = null,
): TurnRecord = TurnRecord(
    role = role.trim().lowercase(),
    fingerprint = turnFingerprint(role, content),
    localMessageId = localId,
    serverMessageId = serverId,
)

/**
 * 任意文本的短指纹，用于"这段声明是否已经注入过"的台账。
 * 归一化与 [turnFingerprint] 同口径（统一换行 + trim），避免同一内容因空白差异被当成变了。
 */
fun textFingerprint(text: String): String =
    sha256Hex(text.replace("\r\n", "\n").trim()).take(16)

private const val HEX = "0123456789abcdef"

/** SHA-256 十六进制。用 JDK 自带实现，避免为一段纯逻辑引入依赖。 */
internal fun sha256Hex(s: String): String {
    val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(d.size * 2)
    for (b in d) sb.append(HEX[(b.toInt() ushr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
    return sb.toString()
}

// ───────────────────────── 对话标识 ─────────────────────────

/** 无法从请求推导出任何标识时的兜底 key（所有此类客户端会共用一个对话）。 */
const val DEFAULT_CONVERSATION_KEY = "default"

/**
 * 推导「外部对话」标识。
 *
 * 优先级：
 *  1. 显式 `X-Conversation-Id` 头 —— 最可靠，客户端完全可控；
 *  2. body `session_id` —— 本项目旧字段，保留兼容；
 *  3. body `user` —— OpenAI 标准字段（通常是终端用户标识）；
 *  4. 「首个 system + 首个 user」指纹派生 —— 客户端每轮都重发同样的开头，因此稳定；
 *  5. 兜底常量。
 *
 * ⚠️ 第 4 项无法区分「同一客户端开两个内容相同的全新对话」—— 它们会合并成一个。
 * 这是无 id 客户端的固有代价；带 `X-Conversation-Id` 时不存在该问题。
 * 注意这里**不做**"按前缀反查已有记录"——那需要读全量记录，属于 store 层（见 [ExternalConversationStore.findByMessagePrefix]）。
 *
 * 返回值全部**文件名安全**（只含 `a-z0-9_`），可直接当落盘文件名。
 */
fun deriveConversationKey(
    explicitConversationId: String?,
    bodySessionId: String?,
    bodyUser: String?,
    clientTurns: List<ClientTurn>,
): String {
    // 会话 id **原样绑定**（只做文件名安全化），不再哈希。
    // 理由：出问题时必须能一眼看出「这条外部对话绑在哪个会话 id 上」——
    // 哈希过的 key 只能反查日志，等于把可观测性换成了省几个字符。
    explicitConversationId?.takeIf { it.isNotBlank() }
        ?.let { return "h_" + sanitizeKeyPart(it) }
    bodySessionId?.takeIf { it.isNotBlank() }
        ?.let { return "s_" + sanitizeKeyPart(it) }
    bodyUser?.takeIf { it.isNotBlank() }
        ?.let { return "u_" + sanitizeKeyPart(it) }
    // 客户端没给任何标识时才退化到「按首轮内容派生」——这种 key 无 id 可绑，只能哈希
    val sys = clientTurns.firstOrNull { it.role == "system" }?.fingerprint.orEmpty()
    val usr = clientTurns.firstOrNull { it.role == "user" }?.fingerprint.orEmpty()
    if (sys.isNotEmpty() || usr.isNotEmpty()) return "d_" + sha256Hex(sys + "|" + usr).take(16)
    return DEFAULT_CONVERSATION_KEY
}

/**
 * 把会话 id 变成**文件名安全**的 key 片段：只保留 ASCII 字母数字、连字符、下划线，
 * 其余一律替换成下划线；并小写化，保证大小写不同的同一 id 不会落成两个对话。
 *
 * ## 为什么要补短哈希（清洗是有损的）
 * `a/b`、`a.b`、`a_b` 都会被抹成 `a_b`；超长 id 还会被 [maxLen] 截断。旧实现在这两种
 * 情形下把**互不相干的外部对话**并到同一个 key 上：共用一份历史与锚点，返回的
 * MessageId 交替覆盖 → 服务端消息树分叉、两边一起丢历史（§7.2 的反面）。
 *
 * 现在只在**确实有损**时追加原始串的 8 位短哈希，常规 id（hex + 连字符，OpenAI SDK
 * 客户端默认就是这种）键名一个字节都不变，不制造无谓的历史迁移。
 */
fun sanitizeKeyPart(raw: String, maxLen: Int = 48): String {
    val trimmed = raw.trim()
    val sb = StringBuilder(trimmed.length.coerceAtMost(maxLen))
    var lossy = false
    for (ch in trimmed) {
        if (sb.length >= maxLen) {
            lossy = true
            break
        }
        val ok = ch == '-' || ch == '_' || (ch.code < 128 && ch.isLetterOrDigit())
        if (!ok) lossy = true
        sb.append(if (ok) ch.lowercaseChar() else '_')
    }
    val core = sb.toString().trim('_').ifEmpty { "x" }
    return if (lossy) core + "_" + shortHash(trimmed) else core
}

/** 8 位十六进制短哈希（FNV-1a 64）：只用于让「有损清洗」后的 key 重新保持单射。 */
private fun shortHash(s: String): String {
    var h = -0x340d631b7bdddcdbL
    for (ch in s) {
        h = h xor ch.code.toLong()
        h *= 0x100000001b3L
    }
    return (h and 0xFFFFFFFFL).toString(16).padStart(8, '0')
}

// ───────────────────────── 前缀比对（设计文档 §7.2 的四种情形） ─────────────────────────

/** 一次前缀比对的结果。 */
sealed interface ConvMatch {
    /** **情形 A**：前缀完全匹配且恰好新增一条 user —— 只发这一条。常规路径。 */
    data class Incremental(val newUserIndex: Int) : ConvMatch

    /** **情形 B**：客户端重发了已覆盖的内容、没有新增（超时重试 / 用户点重新生成）。 */
    data object Idempotent : ConvMatch

    /** **情形 C**：前缀在第 k 条客户端消息处断开 —— 客户端改了历史（编辑 / 删消息 / 回滚）。 */
    data class Fork(val matchedClientMessages: Int) : ConvMatch

    /** **情形 D**：无记录 / 记录已失效 / 对齐被破坏 —— 新建 + 打包重放。 */
    data object NoMatch : ConvMatch
}

/**
 * 把客户端发来的 messages 与本地记录做前缀比对。
 *
 * 这是增量通道的正确性核心：[ConversationRecord] 是**经过校验的缓存**，不是替代品。
 * 任何比对失败都必须能退化到「新建 + 打包重放」——**绝不能带着可能失效的
 * [ConversationRecord.anchorMessageId] 继续发**，那会让服务端开新分支、历史静默丢失
 * （现有 `ChatBridge.ensureDeepSeekAnchor` 的守卫注释防的正是这类事）。
 */
fun matchConversation(record: ConversationRecord, client: List<ClientTurn>): ConvMatch {
    // 客户端历史被截断到打包点之前 → 整条记录作废（已无法对齐）
    if (client.size < record.packedThrough) {
        // 但如果客户端只发了**尾部增量**（比打包点还短），说明它不再回放完整历史，
        // 而是每次只带最近的几条。这时改走「后缀匹配」。
        return matchClientSuffix(record, client) ?: ConvMatch.NoMatch
    }

    val turns = record.turns
    var matched = 0
    while (matched < turns.size && record.packedThrough + matched < client.size) {
        val t = turns[matched]
        val c = client[record.packedThrough + matched]
        // 角色必须一致（否则是真正的错位）
        if (t.role != c.role) break
        // assistant 轮只校验角色，不校验内容指纹。
        //
        // 原因：同一个 assistant 回复在两条链路上的「内容」完全不同 ——
        //  - 客户端存的是模型原始输出（可能是 <｜｜DSML｜｜ calls> 那套文本协议，
        //    也可能是它自己序列化的 tool_calls + 正文）；
        //  - 我们记录的是解包/清洗后的正文（工具调用轮往往是空串）。
        // 两边指纹必然不等，逐条严格比对会让**每一轮**都判 Fork（实测踩到）。
        // user / tool 轮的内容是稳定的事实输入与工具输出，足够锚定位置。
        if (t.role != "assistant" && t.fingerprint != c.fingerprint) break
        matched++
    }
    // 历史在中途断裂（role 或 user/tool 内容对不上）→ 客户端手里那段历史已经变了
    // （编辑 / 回滚 / 换了会话）。此时**不能**继续按「新增了 user」当增量：
    // 那会把它的旧问题重发一遍，还把锚点覆盖掉（服务端消息树分叉、两边一起丢历史）。
    // 先给「客户端只发尾部增量」的场景一次后缀匹配的机会，仍不中就按分叉点报 Fork。
    if (matched < turns.size && record.packedThrough + matched < client.size) {
        return matchClientSuffix(record, client) ?: ConvMatch.Fork(record.packedThrough + matched)
    }

    val covered = record.coveredMessages
    // ── 判定本轮该发什么 ──
    //
    // 关键：客户端**每次发全量历史**，所以「新增」= 客户端比记录多出的那几条。
    // 不要写成 `client.size == covered + 1 && last.role == "user"` 这种精确等式：
    // 工具调用轮客户端新增的是 assistant(tool_calls) + tool，是**两条**，
    // 精确等式会把它们全部判成 Fork，于是每轮都走全量重放（实测踩到）。
    if (client.size < covered) {
        // 客户端比记录还短：历史被截断/回滚，交给后缀匹配或 Fork
        return matchClientSuffix(record, client) ?: ConvMatch.Fork(client.size)
    }
    val added = client.subList(covered, client.size)
    val addedUsers = added.count { it.role == "user" }
    return when {
        added.isEmpty() -> ConvMatch.Idempotent
        // 恰好多一条 user，且它就是最后一条 → 本轮是一条新的用户请求，走增量。
        // 索引必须指向**那条 user 在客户端数组里的位置**（它前面可能还挂着客户端自己
        // 补的 assistant），不能直接写 covered —— 那会取到 assistant 的正文当 prompt。
        addedUsers == 1 && added.last().role == "user" ->
            ConvMatch.Incremental(covered + added.lastIndex)
        // 旧的写法是「新增里任意一条是 user 就算增量」。于是客户端自己已经跑过一轮
        // （它补了 assistant 再问下一个问题）时，我们会把**上一个**问题当新问题重发，
        // 答非所问还把锚点覆盖掉；多条 user 更是必然错位。这两类一律按分叉处理。
        // 新增里没有 user（只有 assistant / tool）：说明这是工具结果回传轮。
        // 增量通道一轮只能发一条 prompt，这种情况把工具结果作为本轮内容发出去。
        // 索引同样要指向**最后一条 tool 的真实位置**：客户端常见的形态是
        // assistant(tool_calls) + tool；写 covered 会取到那条 assistant 的空正文，
        // 于是工具结果整轮丢失，模型只能凭旧上下文瞎猜。
        added.any { it.role == "tool" } ->
            ConvMatch.Incremental(covered + added.indexOfLast { it.role == "tool" })
        // 只有 assistant（客户端自己补了回复）—— 无法当增量，交给后缀匹配
        else -> matchClientSuffix(record, client) ?: ConvMatch.Fork(covered)
    }
}

/**
 * 「客户端只发增量」场景的匹配。
 *
 * ## 为什么需要它
 *
 * 前缀比对假设客户端每次都回放**完整历史**。但有些客户端（实测 DSH）
 * 每次只带最近几条消息：记录里 turns 有 18 条，客户端却只发 5 条。
 * 此时 record.packedThrough + matched 恒为 5、client.size 也是 5，循环一次都不进，
 * matched 恒为 0 → 每轮都判 Fork → 每轮全量重放，token 暴涨且对话链断掉。
 *
 * ## 判据
 *
 * 把客户端的整段消息当作**记录尾部的后缀**去匹配：
 * 从记录末尾往前找，找到一段与 client 完全一致的连续区间即算命中。
 * 命中后按「客户端末尾是否比记录多一条 user」决定 Incremental / Idempotent。
 *
 * 刻意要求**完整吻合**（不是部分吻合）：任何一条对不上就不认，
 * 宁可退回 Fork 让上层重放，也不能把「客户端改过历史」误判成增量。
 */
private fun matchClientSuffix(
    record: ConversationRecord,
    client: List<ClientTurn>,
): ConvMatch? {
    if (client.isEmpty()) return null
    val history = mutableListOf<ClientTurn>()
    // 记录里的历史 = 打包点（内容已不可知，跳过）+ 逐条 turns
    for (t in record.turns) history.add(ClientTurn(t.role, t.fingerprint))
    if (history.isEmpty()) return null

    // 客户端末尾若是新增的 user（比历史多一条），先去掉它再比后缀
    val trailingNewUser = client.last().role == "user" &&
        (history.isEmpty() || history.last().fingerprint != client.last().fingerprint)
    val core = if (trailingNewUser) client.dropLast(1) else client
    if (core.isEmpty()) {
        // 只有一条新的 user，**且服务端也没有历史**才可能是首轮增量。
        // 历史非空却只发了一条 user，等于「这轮无从对齐」：可能客户端丢了历史，
        // 也可能根本是另一个对话 —— 旧实现只凭 role==user 就认领了，
        // 结果任意一条单条 user 请求都会并进某条已有记录（前缀反查误命中）。
        return if (trailingNewUser && history.isEmpty()) ConvMatch.Incremental(client.lastIndex) else null
    }
    if (core.size > history.size) return null

    // 从历史末尾取同样长度的一段，逐条比对
    val offset = history.size - core.size
    for (i in core.indices) {
        val h = history[offset + i]
        val c = core[i]
        if (h.role != c.role) return null
        // 与前缀比对同规则：assistant 轮只校验角色，不比内容指纹
        if (h.role != "assistant" && h.fingerprint != c.fingerprint) return null
    }
    // 起点必须是**客户端数组里第一条新增消息**的下标，不是最后一条。
    //
    // 真实现场（19:17）：客户端一轮发来 [assistant(tool_calls), tool, user]，
    // 旧实现返回 client.lastIndex（那条 user），于是只发了 user，
    // 它前面那条 assistant(tool_calls) 和 tool 结果全被丢掉 ——
    // 上游看到的是一句孤零零的「继续」，前面干了什么完全接不上。
    // 返回 core.size 即「历史覆盖到哪里」，之后的全是新增。
    return if (trailingNewUser) ConvMatch.Incremental(core.size)
    else ConvMatch.Idempotent
}

/** 新对话的起点记录（情形 D 的新建分支）。 */
fun newConversationRecord(
    convKey: String,
    internalSid: String,
    backend: String,
    now: Long,
): ConversationRecord = ConversationRecord(
    convKey = convKey,
    internalSid = internalSid,
    backend = backend,
    createdAt = now,
    lastUsedAt = now,
)

/**
 * **情形 A**（增量续聊）成功后推进记录。
 *
 * @param userTurn 本轮新发的用户消息（客户端下标 = newUserIndex）
 * @param assistantTurn 本轮产生的回复（客户端下标 = newUserIndex + 1）
 */
fun ConversationRecord.afterIncremental(
    /**
     * 客户端在本轮请求里**新增的**消息（按原顺序，已归一化）。
     *
     * 必须原样记录客户端新增了什么，而不是写死「user + assistant」两条：
     *  - 普通对话轮：新增 1 条 user；
     *  - 工具调用轮：新增 assistant(tool_calls) + tool(结果)，**没有** user；
     *  - 有些客户端还会把上轮 assistant 回复一起带回来。
     *
     * 写死两条会在工具调用轮直接错位（实测：turns 从 6 涨到 8，
     * 但客户端这轮新增的是 assistant+tool，下一轮比对必然 Fork）。
     */
    newClientTurns: List<ClientTurn>,
    /** 本轮模型产出的回复。 */
    assistantTurn: TurnRecord,
    serverSessionId: String?,
    anchorMessageId: String?,
    now: Long,
    /** 本轮作废尝试留下的上游条目（见 [ConversationRecord.discardedUpstreamItems]）。 */
    discardedUpstreamItems: List<String> = emptyList(),
): ConversationRecord = copy(
    // 本轮新增的消息按**客户端真实下标**记录（覆盖 packedThrough + turns.size 起的位置），
    // 因此 turns.size 必须与「客户端已覆盖条数」严格同步。
    //
    // 真实现场：记录里 turns=195 而客户端只有 196 条消息，`coveredMessages` 一度比
    // 客户端还长 —— 说明某一轮把「客户端没发过的消息」也记进去了（例如工具结果快路径
    // 下 newClientTurns 取的是 drop(coveredMessages)，而 coveredMessages 已经越界）。
    // 一旦 turns 比客户端长，下一轮比对从 turns[0] 开始就会错位，永远判 Fork。
    //
    // 这里做一次自我校正：新增部分**不能超过客户端实际消息数**，超了就截断。
    turns = turns +
        newClientTurns.map { TurnRecord(role = it.role, fingerprint = it.fingerprint) } +
        assistantTurn,
    // 顺带把越界的 packedThrough 拉回来（它只可能是历史遗留的脏数据）。
    serverSessionId = serverSessionId ?: this.serverSessionId,
    anchorMessageId = anchorMessageId,
    discardedUpstreamItems = withDiscardedUpstreamItems(discardedUpstreamItems).discardedUpstreamItems,
    lastUsedAt = now,
)

/**
 * **情形 D**（打包重放）成功后推进记录。
 *
 * 前 [clientMessageCount] 条客户端消息已被吞进一条 prompt，因此把 [packedThrough]
 * 推进到该位置，`turns` 从本轮 assistant 重新开始 ——
 * 它在客户端下一轮请求里正是第 [clientMessageCount] 条。
 */
/**
 * 合并「作废尝试留在上游的孤儿条目 id」：原有登记保留，本轮新增去重追加，并封顶。
 *
 * 这些 id 绝对不能再被引用（客户端从没见过它们），但也没法从服务端的消息树上擦掉，
 * 所以按上游会话累积登记，由请求构造侧统一过滤。封顶见 [MAX_DISCARDED_UPSTREAM_ITEMS]。
 */
fun usedToolCallIdsForStorage(ids: Collection<String>): List<String> =
    ids.toList().takeLast(MAX_USED_TOOL_CALL_IDS)

fun ConversationRecord.withDiscardedUpstreamItems(add: List<String>): ConversationRecord {
    if (add.isEmpty()) return this
    val merged = LinkedHashSet(discardedUpstreamItems)
    merged.addAll(add)
    // take（不是 takeLast）：宁可先记住**最早**的孤儿。
    //
    // 封顶值同时是下发给上游的条数上限 —— 示例给得越多，模型照抄示例 id 的概率越高
    // （`call_xxx` 被原样抄回来，见 [com.mcp.apifwd.CompatChatRunner] 里的 id 改写逻辑）。
    // 所以超出上限时**最新**的孤儿可以不出现，旧的必须留：旧条目离锚点更远，却更可能残留在
    // 早期轮次的 input 里被反复引用；新产生的孤儿只会出现在下一次起点的近邻处，丢掉影响小。
    return copy(discardedUpstreamItems = merged.toList().take(MAX_DISCARDED_UPSTREAM_ITEMS))
}

internal const val MAX_DISCARDED_UPSTREAM_ITEMS = 64

/**
 * `usedToolCallIds` 的落盘上限。
 *
 * 这份记录是**每请求读+写**的热数据（整条 JSON 序列化后在 SharedPreferences 里读写），
 * 不封顶就是线性膨胀：工具轮多的长会话能攒到几千个 id，每次都全量重写一遍。
 *
 * 取 512 是因为它只需要覆盖「客户端还可能回传的历史窗口」——唯一性校验只关心
 * 最近的 id；更早的调用早已沉淀成客户端那边的历史文本，不会再被模型重新生成。
 * 超限时丢**最旧**的（与 [MAX_DISCARDED_UPSTREAM_ITEMS] 相反：那个要保旧，这个要保新）。
 */
internal const val MAX_USED_TOOL_CALL_IDS = 512

fun ConversationRecord.afterPacked(
    /** 客户端本轮发出的**全部**消息（已归一化），按原顺序。 */
    clientTurns: List<ClientTurn>,
    assistantTurn: TurnRecord,
    serverSessionId: String?,
    anchorMessageId: String?,
    now: Long,
    /** 本轮作废尝试留下的上游条目（见 [ConversationRecord.discardedUpstreamItems]）。 */
    discardedUpstreamItems: List<String> = emptyList(),
): ConversationRecord = copy(
    // 关键：打包重放之后 packedThrough 必须归零，turns 重建为「客户端全部消息 + 本轮助手」。
    //
    // 旧实现把 packedThrough 推成 clientMessageCount、turns 只留 assistant，
    // 前提是「客户端下次只发新增的几条」—— 但实测客户端（DSH）**每次都发全量历史**，
    // 于是下一轮比对从 turns[0]（assistant）去对客户端第 N 条（可能是 tool），必然错位，
    // 又判 Fork、又打包、packedThrough 再涨…… 每轮都在重放，对话链永远接不上。
    //
    // 归零 + 全量重建后，下一轮从第 0 条开始逐条比对，能命中 Incremental。
    packedThrough = 0,
    turns = clientTurns.map { TurnRecord(role = it.role, fingerprint = it.fingerprint) } +
        assistantTurn,
    serverSessionId = serverSessionId ?: this.serverSessionId,
    anchorMessageId = anchorMessageId,
    discardedUpstreamItems = withDiscardedUpstreamItems(discardedUpstreamItems).discardedUpstreamItems,
    lastUsedAt = now,
)

/**
 * **情形 C**（分叉）成功后推进记录。
 *
 * DeepSeek 服务端是消息树，可从分叉点 `edit_message` 建兄弟分支；
 * 因此分叉点**之前**的轮次与锚点仍然有效，不必重建会话。
 * 这里把记录截断到分叉点，再接上新的一轮。
 *
 * @param forkClientIndex 客户端 messages 中第一个不再匹配的下标
 * @param userTurn 客户端在该下标处的新 user 消息（若是纯回滚、此处没有新消息则传 null）
 */
fun ConversationRecord.afterFork(
    forkClientIndex: Int,
    userTurn: TurnRecord?,
    assistantTurn: TurnRecord,
    serverSessionId: String?,
    anchorMessageId: String?,
    now: Long,
): ConversationRecord {
    val keep = (forkClientIndex - packedThrough).coerceIn(0, turns.size)
    return copy(
        turns = turns.take(keep) + listOfNotNull(userTurn, assistantTurn),
        serverSessionId = serverSessionId ?: this.serverSessionId,
        anchorMessageId = anchorMessageId,
        lastUsedAt = now,
    )
}
