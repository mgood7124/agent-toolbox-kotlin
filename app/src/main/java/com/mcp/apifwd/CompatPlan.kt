package com.mcp.apifwd

import com.mcp.LogStore
import com.mcp.core.llm.BackendType
import com.mcp.llm.ChatMessage
import com.mcp.llm.WebAutomationPrompt
import com.mcp.toolbox.ToolMessages

/**
 * 该后端的上游是否接受**完整** `messages[]` 数组。
 *
 * 这是设计文档 §7.1 的唯一判据 —— 按**接口形态**分，不是按后端名字猜：
 *  - OPENAI / WEB_AUTOMATION / LITERT：上游接全量 messages，透传即可，**不需要**本地记录；
 *  - DEEPSEEK_REVERSE：上游是「单条 prompt + chat_session_id + parent_message_id」，
 *    **没有批量投喂接口** —— 所以本地记录是必需品，而不是优化。
 */
fun acceptsFullMessages(backend: BackendType): Boolean = when (backend) {
    BackendType.OPENAI, BackendType.WEB_AUTOMATION, BackendType.LITERT, BackendType.MNN -> true
    BackendType.DEEPSEEK_REVERSE -> false
}

/**
 * 客户端自跑工具循环时，末尾会追加 `role:"tool"` 的结果（OpenAI 语义）。
 * 返回按 App 工具结果回执封装的结果块；没有工具结果时返回 null。
 *
 * 为什么必须有这一步：/v1 在增量/绑定模式下只发"最后一条 user"。
 * 客户端执行完工具后把结果以 `tool` 角色追加进来，那不是 user ——
 * 于是我们会**把旧问题再发一遍**，模型看不到结果，只好重复调用同一个工具，
 * 连环 tool_call 之后被上游限流。实测 DSH 连调 9 次后 DeepSeek 返回 RATE_LIMIT。
 */
fun toolResultsPrompt(messages: List<ChatMessage>): String? {
    val tail = messages.takeLastWhile { it.role == "tool" }
    if (tail.isEmpty()) return null
    // 按 **OpenAI 原生结构**下发工具结果，而不是 App 内部的行式 tool_result 块：
    // /v1 是 OpenAI 兼容网关，模型在上下文里看到的应当是客户端本来的形状。
    // 行式块会让模型把「工具结果」也当成一门需要回应的文本协议，
    // 继而在下一轮继续用行式输出调用（与客户端声明冲突）。
    val objs = tail.map { m ->
        org.json.JSONObject()
            .put("role", "tool")
            .put("tool_call_id", m.toolCallId.orEmpty().ifEmpty { "call" })
            // CRLF 归一为 LF：工具结果常来自 Windows（pwsh 输出、路径），原样透传会把 \r\n
            // 带进 prompt，既让提示词长度统计偏大，也让同一内容在 LF/CRLF 下字节不同。
            .put(
                "content",
                m.content.orEmpty().replace("\r\n", "\n").replace('\r', '\n'),
            )
    }
    return if (objs.size == 1) objs[0].toString(2)
    else org.json.JSONArray(objs).toString(2)
}

// ───────────────────────── 绑定模式决策（纯函数，便于单测） ─────────────────────────

/**
 * 绑定模式下「本轮发什么、能否推进轮次表」的决策结果。
 *
 * 抽成纯函数的原因：这段判断原先内联在 `chatCompletions` 里，与 Context / org.json 耦合，
 * **无法单测** —— 而它恰恰是绑定路径的核心（前几轮多起缺陷都出在这里）。
 */
data class BoundDecision(
    /** 是否发送客户端全量转录（而非只发最后一条 user）。 */
    val sendTranscript: Boolean,
    /** 是否允许推进轮次表（失配时禁止，避免覆盖链依据）。 */
    val canAdvanceTable: Boolean,
    /** 分叉且能定位被编辑的用户消息时，走 edit_message 原位建分支；null 表示不走。 */
    val editBranchMessageId: String?,
)

/**
 * 绑定模式决策。
 *
 * @param tableReady 记录里已有轮次（即链的依据已建立）
 * @param hasToolResults 本轮携带工具结果
 * @param isFirstUpstreamTurn 服务端会话还没有锚点（首次进入该会话）
 * @param match 客户端 messages 与本地轮次表的比对结果
 * @param nonSystemCount 非 system 消息条数（决定转录是否有意义）
 * @param editServerMessageId 分叉点可定位到的「被编辑用户消息」的服务端 id
 */
fun decideBound(
    tableReady: Boolean,
    hasToolResults: Boolean,
    isFirstUpstreamTurn: Boolean,
    match: ConvMatch,
    nonSystemCount: Int,
    editServerMessageId: String?,
): BoundDecision {
    // ⚠️ 携带工具结果的请求**不参与分叉判定**：轮次表粒度是「一轮 user + 一轮 assistant」，
    // 而工具循环是「assistant(含 K 个 tool_calls) → K 条 tool 结果 → assistant…」，表里没有 tool 的位置，
    // 拿它比对必然失配。实测：模型一轮发 3 个 tool_call 后**每轮都判 Fork**。
    val consistent = hasToolResults || match is ConvMatch.Incremental || match is ConvMatch.Idempotent
    // 链不可信：首次进入、记录缺失、客户端改了历史、或一次追加多条
    val untrusted = isFirstUpstreamTurn || match is ConvMatch.NoMatch || match is ConvMatch.Fork
    return BoundDecision(
        // 多条非 system 消息时不能只发最后一条（实测 DSH 一轮发 [system,user,user]，只取末条会丢掉真问题）
        sendTranscript = untrusted && nonSystemCount > 1,
        // 表未被建立时可建立；已建立时只有一致的请求才能推进。
        //
        // 分叉也允许推进：本轮把「客户端有、上游没有」的那段**增量补齐**发出去之后，
        // 上游叙事已经追平客户端，本地表若还停在旧长度，下一轮必然又判 Fork ——
        // 真机实测过这种死循环（连续四轮 turns 纹丝不动、每轮都「在第 3 条不一致」）。
        // 推进 = 让下一轮拿新基线去比，而不是永远拿旧基线去比。
        canAdvanceTable = !tableReady || consistent || match is ConvMatch.Fork,
        // ⚠️ 必须同时排除 hasToolResults：既然工具结果不参与分叉判定（它必然失配），
        // 就不能拿这次失配去触发 edit_message —— 否则工具循环里每一轮都会在链上乱建分支。
        // （此条由单测发现：初版只判了 match is Fork，端点内联版本同样漏判。）
        editBranchMessageId = if (match is ConvMatch.Fork && !hasToolResults) editServerMessageId else null,
    )
}

/** 本次 /v1 请求应当如何投喂上游。由 [planCompat] 纯函数推导，便于单测。 */
sealed interface CompatPlan {
    /** **全量通道**：外部 messages 原样交给上游（无需本地记录）。 */
    data class FullMessages(val messages: List<ChatMessage>) : CompatPlan

    /** **增量通道 · 情形 A**：只发客户端新增的那一条 user，续聊靠服务端锚点。 */
    data class Incremental(val userText: String, val newUserIndex: Int) : CompatPlan

    /** **增量通道 · 情形 B**：客户端重发了已覆盖的内容 —— 重新生成最后一条 user。 */
    data class Regenerate(val userText: String) : CompatPlan

    /**
     * **情形 C 的最优路径**：在分叉点**原位建兄弟分支**。
     *
     * DeepSeek 服务端是消息树，`edit_message` 能以被编辑的那条用户消息为锚点，
     * 在其父节点下新建「新提问 + 新回复」的兄弟分支。于是分叉点**之前**的服务端历史
     * 完全不必重建 —— 比"另起会话 + 打包重放"便宜得多，也不丢上下文。
     *
     * @param editServerMessageId 被编辑的那条**用户**消息的服务端 id（分叉点的左邻）
     */
    data class EditBranch(
        val userText: String,
        val editServerMessageId: String,
        val forkClientIndex: Int,
    ) : CompatPlan

    /**
     * **情形 D / 分叉的兜底**：把整段历史渲染成**一条** prompt 单次投喂。
     *
     * 逐轮重放对 DeepSeek 逆向不可行（30 轮 = 30 次往返，必然拖到 HTTP 超时），
     * 所以打包成一条 —— 只要 1 次往返。代价是模型看到的是转录文本而非原生轮次结构。
     *
     * @param packedCount 被吞进这条 prompt 的客户端消息条数（写入记录的 packedThrough）
     * @param resetSession 是否放弃原服务端会话另起一个。
     *   分叉（客户端改了历史）时必须为 true —— 服务端那棵树已经与客户端叙事不一致，
     *   继续在它上面续聊只会得到自相矛盾的上下文。
     */
    data class PackedReplay(
        val prompt: String,
        val packedCount: Int,
        val resetSession: Boolean,
    ) : CompatPlan
}

/**
 * 推导本次请求的投喂方式。
 *
 * 这是增量通道的决策核心：[ConversationRecord] 是**经过校验的缓存**，
 * 比对一旦失败就必须退化到打包重放，**绝不能带着可能失效的锚点继续发**
 * （那会让服务端开新分支、历史静默丢失）。
 */
fun planCompat(
    backend: BackendType,
    record: ConversationRecord?,
    messages: List<ChatMessage>,
    toolsDeclaration: String? = null,
): CompatPlan {
    // 外部声明的 tools 以**文本声明**形式随 prompt 下发，与 App 内部同一套中文四行协议 ——
    // 本机后端没有原生 function calling，声明只能走文本，模型按文本回复即可。
    //
    // 只在「上游会话刚开始」时注入一次：DeepSeek 逆行的工具清单本就是仅首条注入，
    // 之后由服务端会话记住；每轮重复注入只会撑大上下文并造成指令冲突。
    fun withDecl(text: String): String =
        if (toolsDeclaration.isNullOrBlank()) text
        else toolsDeclaration + "\n\n---\n\n" + text

    if (acceptsFullMessages(backend)) {
        val msgs = if (toolsDeclaration.isNullOrBlank()) messages
        else listOf(ChatMessage(role = "system", content = toolsDeclaration)) + messages
        return CompatPlan.FullMessages(msgs)
    }

    // 客户端刚回传了工具结果 → 那就是本轮该发给上游的内容（与已有记录无关）
    //
    // 但「与已有记录无关」这句话本身要打个问号：若历史其实已经分叉（Fork），
    // 说明这条工具结果对应的 assistant.tool_calls 上游**从没见过**，只发工具结果
    // 等于把结果挂到了另一个父节点上。现在仍按快路径走（实测这样能继续推进，
    // 走打包重放反而会把几十条历史整段重发、更贵），但必须把冲突**记进日志** ——
    // 否则「形状诊断 match=Fork / 投喂规划 plan=Incremental」这对矛盾在日志里
    // 永远看不出是谁盖了谁（排查时只能靠猜）。
    val toolResultFastPath = toolResultsPrompt(messages)
    val clientTurns = normalizeClientMessages(messages)
    val match = record?.let { matchConversation(it, clientTurns) } ?: ConvMatch.NoMatch
    if (toolResultFastPath != null) {
        if (match is ConvMatch.Fork) {
            LogStore.w(
                "OPENAI_COMPAT",
                "工具结果快路径盖过了分叉判定：match=Fork(" + match.matchedClientMessages +
                    ") 但本轮只发工具结果（history 已对不上，结果可能挂错父节点）",
            )
        }
        return CompatPlan.Incremental(withDecl(toolResultFastPath), messages.lastIndex)
    }

    return when (match) {
        is ConvMatch.Incremental -> {
            // match.newUserIndex 指向**新增部分的起点**（客户端全量数组下标）。
            // 本轮真正要发的内容：
            //  - 有新增 user → 发那条 user 的正文；
            //  - 只有 tool（工具结果回传轮）→ 发工具结果（toolResultsPrompt 会处理）；
            //  - 都不是 → 退回发新增部分最后一条的正文。
            //
            // ⚠️ 关键：取「最后一条 user」是错的。
            // 真实现场（15:48）：客户端把【图片 + 正文】放在一条 user 里，紧接着又追加
            // 一条只含时间戳的 user（"Time sampled while preparing turn 45…"）。
            // 取最后一条 → 拿到时间戳 → 模型只看到一句时间，图片和正文全丢。
            // 正确做法：**跳过纯元信息消息**，取最后一条有实质内容的 user。
            val added = messages.drop(match.newUserIndex)
            val userMsg = added.lastOrNull { it.role == "user" && !isMetaOnlyUserMessage(it.content) }
                ?: added.lastOrNull { it.role == "user" }
            val body = userMsg?.content
                ?: added.lastOrNull { it.role == "tool" }?.let { it.content }
                ?: added.lastOrNull()?.content
                ?: ""
            CompatPlan.Incremental(withDecl(body), match.newUserIndex)
        }

        // 情形 B：请求体与上一轮完全相同 —— 无法区分"超时重试"与"用户点了重新生成"，
        // 按设计文档 §7.10 的决策：不缓存正文，重发就重新生成。
        ConvMatch.Idempotent ->
            CompatPlan.Regenerate(
                withDecl(
                    messages.lastOrNull { it.role == "user" && !isMetaOnlyUserMessage(it.content) }?.content
                        ?: lastUserText(messages)
                        ?: messages.last().content.orEmpty(),
                ),
            )

        // 情形 C：客户端改了历史。
        // 优先走 edit_message 原位建兄弟分支 —— 服务端是消息树，分叉点之前的历史不必重建。
        // 只有当分叉点上没有可编辑的用户消息（例如客户端只是把尾部删了、
        // 或那条消息没拿到服务端 id）时，才退化为"另起会话 + 打包重放"。
        is ConvMatch.Fork -> {
            val idx = match.matchedClientMessages
            val editTurn = record?.turns?.getOrNull(idx - record.packedThrough)
            val clientMsg = messages.getOrNull(idx)
            val editId = editTurn?.serverMessageId
            // 抽成局部 val：跨模块的 public 属性无法参与 smart cast
            val clientText = clientMsg?.content
            if (editTurn != null && editId != null && editTurn.role == "user" &&
                clientMsg?.role == "user" && !clientText.isNullOrBlank()
            ) {
                CompatPlan.EditBranch(withDecl(clientText), editId, idx)
            } else {
                // 分叉点之后客户端**新追加**的消息（通常是本轮真正的问题）。
                //
                // 真实现场：客户端历史与上游链在第 464 条不一致，`idx=464` 恰好等于
                // messages.size（客户端把新 user 追加在末尾，分叉点就在它前面），
                // 于是 `messages.getOrNull(464)` 是 null → 走打包重放。
                // 而打包重放发的是**分叉点之前**的全量转录，那条新 user 根本不在里面 ——
                // 模型看到的是「用户上一轮的话」，本轮的问题被整条丢掉。
                //
                // 修法：把分叉点之后的内容单独取出来，追加到转录末尾。
                // 从**分叉点本身**开始取，而不是 idx+1。
                //
                // 真实现场（14:48）：分叉点 idx=467 恰好就是那条新 user 自己
                // （客户端把新 user 追加在末尾，而记录里没有它 → 比对在它这里断）。
                // 用 idx+1 会把它跳过，prompt 又只剩时间戳 —— 用户消息照样丢。
                // 从 idx 开始取，最坏情况是把分叉点那条重复一次（无害），
                // 但绝不会漏掉本轮真正的问题。
                val tail = messages.drop(idx.coerceIn(0, messages.size))
                val tailText = tail.filter { it.role == "user" }
                    .mapNotNull { it.content?.takeIf { c -> c.isNotBlank() } }
                    .joinToString("\n\n")
                // 兜底：尾部一条像样的 user 都没有（idx 落在末尾之后、或尾部只有时间戳），
                // 就退化成「最后一条非空 user 的正文」。
                // 真实现场（15:20）：idx=518 == messages.size，tail 为空，prompt 只剩时间戳。
                // 宁可把上一条 user 重发一次（模型会重新回答），也不能让模型看不到任何问题。
                val fallbackUser = messages.lastOrNull { it.role == "user" && !it.content.isNullOrBlank() }
                    ?.content.orEmpty()
                val effectiveTail = tailText.ifBlank { fallbackUser }
                val prompt = if (effectiveTail.isBlank()) {
                    renderTranscriptOpenAi(messages)
                } else {
                    renderTranscriptOpenAi(messages) + "\n\n---\n\n" + effectiveTail
                }
                // 诊断：把「分叉点 / 尾部条数 / 尾部角色 / prompt 长度」打出来。
                // 这条链路出过多次「用户消息被丢」，而日志里只看得到 "改发全量转录"，
                // 看不出尾部到底取到了什么 —— 加一行就能一眼判定。
                LogStore.i(
                    "OPENAI_COMPAT",
                    "分叉重放：idx=" + idx + " 客户端=" + messages.size +
                        " 尾部条数=" + tail.size +
                        " 尾部角色=[" + tail.joinToString(",") { it.role } + "]" +
                        " 尾部正文长度=" + tailText.length +
                        " prompt长度=" + prompt.length,
                )
                // tailText 已经拼进 prompt 了，这里**不能再**用 withDecl —— 那会再套一遍
                // 工具声明，prompt 里出现两份指南（实测每轮多烧约 1.5k tokens）。
                CompatPlan.PackedReplay(prompt, messages.size, resetSession = true)
            }
        }

        // 情形 D：新对话，或记录已失效 / 被截断到打包点之前
        ConvMatch.NoMatch ->
            CompatPlan.PackedReplay(
                prompt = withDecl(renderTranscriptOpenAi(messages)),
                packedCount = messages.size,
                resetSession = record != null,
            )
    }
}

/**
 * 把整段历史渲染成一条 prompt（打包重放用）。
 *
 * 复用 [WebAutomationPrompt.build] 而**不是**另写一个渲染器：
 * 它在 Web 自动化通道上本来就承担同一件事（`[系统]/[用户]/[助手]/[工具]` 逐条渲染），
 * 共用一份可以避免两条通道出现"渲染方言"漂移。
 *
 * 注意它对单条消息会直接返回原文 —— 所以"1 条消息的打包重放"等价于原样直发，无额外损耗。
 */
fun renderTranscript(messages: List<ChatMessage>): String =
    // renderToolCalls = true：助手轮的 tool_calls 必须进转录，否则那一轮 content 为空会被整行跳过，
    // 模型只看到悬空的 [工具] 结果，也拿不到调用协议的在场示例（真机实测会退化成裸 JSON 参数块）。
    WebAutomationPrompt.build(messages, renderToolCalls = true)

/**
 * 把整段历史渲染成一条 prompt —— 仅供 /v1 网关使用，按 OpenAI 原生结构序列化。
 *
 * ## 为什么不复用 [renderTranscript]
 *
 * 那个用的是 App 内部方言：`[系统]/[用户]/[助手]/[工具]` 前缀 + 中文四行「这是调用」标签。
 * 它服务的是 Web 自动化通道（那条通道的解析器只认行式，见 WebAutomationPrompt 的警告）。
 *
 * 而 /v1 是 **OpenAI 兼容网关**：客户端按 OpenAI 结构声明消息与工具，
 * 期待模型也按同一套结构回复。给模型喂 App 方言，等于让它学一门
 * 「客户端看不懂、我们还要再翻译一次」的中间语言 —— 实测就是
 * 模型输出单行 `code:`（旧行式要求定界块）→ 解析失败 → 502。
 *
 * 这里把每条消息序列化成 OpenAI 的 JSON 形状（role / content / tool_calls 等键），
 * 助手轮带 tool_calls、工具轮带 tool_call_id，整体作为一个 JSON 数组下发。
 * 模型看到的就是客户端本来的结构，无需在两种方言之间来回翻译。
 *
 * 代价：结构标记（role/content 键名）每条消息都要重复一遍，比 `[用户] ` 前缀更费 token。
 * 这是「透传」换来的语义一致性，属预期取舍。
 */
fun renderTranscriptOpenAi(messages: List<ChatMessage>): String {
    val arr = org.json.JSONArray()
    for (m in messages) {
        val text = m.content.orEmpty()
        val calls = m.toolCalls.orEmpty()
        // 空正文且无工具调用：跳过（否则会塞进一串无意义的空消息）
        if (text.isBlank() && calls.isEmpty()) continue
        val o = org.json.JSONObject().put("role", m.role)
        // content 保持原样：有正文就写字符串，纯工具调用的助手轮写 null
        // （OpenAI 语义：那种轮的正文就是 null，不是空串）
        if (text.isNotBlank()) o.put("content", text) else o.put("content", org.json.JSONObject.NULL)
        if (!m.toolCallId.isNullOrBlank()) o.put("tool_call_id", m.toolCallId)
        if (!m.name.isNullOrBlank()) o.put("name", m.name)
        if (calls.isNotEmpty()) {
            val tc = org.json.JSONArray()
            for (c in calls) {
                tc.put(
                    org.json.JSONObject()
                        .put("id", c.id)
                        .put("type", c.type.ifBlank { "function" })
                        .put(
                            "function",
                            org.json.JSONObject()
                                .put("name", c.function.name)
                                // arguments 是**字符串**（OpenAI 约定），原样透传，不解析再序列化
                                .put("arguments", c.function.arguments),
                        ),
                )
            }
            o.put("tool_calls", tc)
        }
        arr.put(o)
    }
    return arr.toString(2)
}
/**
 * 这条 user 消息是不是**纯元信息**（时间戳 / 运行时上下文 / 系统提醒），没有实际诉求。
 *
 * 真实现场（15:48）：客户端每轮都会追加一条
 *   `Time sampled while preparing turn 45, step 1: 2026-11-03T15:48:26+08:00…`
 * 它排在真正的用户消息之后。旧实现取「最后一条 user」就取到它，
 * 于是模型只看到一句时间，用户的图片和正文全丢。
 *
 * 判据：去空白后以这几个固定前缀开头，且长度较短（元信息不会很长）。
 * 刻意保守 —— 宁可多带一条真消息，也不能把真消息当元信息跳过。
 */
internal fun isMetaOnlyUserMessage(content: String?): Boolean {
    val t = content?.trim().orEmpty()
    if (t.isEmpty()) return true
    if (t.length > 400) return false
    val prefixes = listOf(
        "Time sampled while preparing",
        "Browser time zone for this request",
        "Elapsed since the preceding model-visible message",
        "<system-reminder>",
        "Current runtime context.",
    )
    return prefixes.any { t.startsWith(it) }
}

/**
 * 把客户端的原始请求体组装成一个**完整、合规的 OpenAI Chat Completions 请求**，
 * 作为一条文本 prompt 下发给上游（DeepSeek 逆向只吃单条 prompt，没有 messages[] 接口）。
 *
 * 客户端发来的就是标准 OpenAI 结构：model + messages[] + tools[]。
 * 网关的职责是**原样转达** —— 把 system 抽成前缀、tools 抽成清单、
 * messages 拍成 [用户]/[助手] 方言，等于让模型学一门中间语言，输出格式必然漂移。
 */
fun renderOpenAiRequest(body: org.json.JSONObject): String {
    val req = org.json.JSONObject()
    // model：客户端指定的模型名（与 /v1/models 同源，调用前已校验过）
    req.put("model", body.optString("model", ""))
    // messages：原样透传（role/content/tool_calls/tool_call_id/name 一个不动）
    body.optJSONArray("messages")?.let { req.put("messages", it) }
    // tools：原样透传（JSON Schema 无损，不做 ParamSpec 往返）
    val tools = body.optJSONArray("tools")
    if (tools != null && tools.length() > 0) req.put("tools", tools)
    // tool_choice：有就透传（auto/none/required/指定函数）
    if (body.has("tool_choice")) req.put("tool_choice", body.opt("tool_choice"))
    return req.toString(2)
}



/**
 * 拼出最终下发的 prompt —— **纯透传**。
 *
 * 只发客户端的原始请求体（model + messages + tools + tool_choice），
 * 不追加任何自有指令、分隔符或格式说明。
 *
 * 为什么不追加「请按 JSON 输出 tool_calls」之类的提示：
 *  - 那是**网关自造的文本**，不属于客户端的请求；混进 prompt 后模型看到的结构
 *    与客户端发出的不一致，输出行为会随「这段提示在不在」漂移；
 *  - 请求体里的 tools 已是完整 JSON Schema 声明，模型据此足以理解工具形状。
 *
 * 模型若仍输出 assistant 信封，由端点侧的解包逻辑归一化 —— 那属于协议适配，
 * 不改变下发给模型的内容。
 */
fun renderOpenAiPrompt(body: org.json.JSONObject): String =
    renderOpenAiRequest(body)

/**
 * **增量投喂**：只把「本轮新增的部分」序列化下发，不重发历史、不重发 system / tools。
 *
 * ## 为什么需要它
 *
 * [renderOpenAiPrompt] 把整个请求体（model + 全量 messages[] + tools[]）序列化成一条 prompt。
 * 那是「透传」，语义正确但**每轮都发全量**：客户端回放完整历史，我们就跟着把历史再发一遍。
 * 而 DeepSeek 逆向本就靠服务端会话树承担历史（sendMessage 只吃单条 prompt + 锚点），
 * 重发历史等于把已经在上游存在的内容再付一次输入 token，且会让模型看到两份重复叙事。
 *
 * ## 发什么
 *
 * - **首轮**（[includeDeclarations] = true）：带 model + tools / tool_choice（system 由调用方并入 prompt），
 *   一次注入后由服务端会话记住；
 * - **后续轮**：仅 [newMessages] 里的内容，不带 model 之外的任何声明。
 *
 * 输出形态与 [renderOpenAiRequest] 一致（一个 JSON 对象的字符串），只是 messages 被替换成增量切片。
 */
fun renderOpenAiIncremental(
    body: org.json.JSONObject,
    newMessages: List<org.json.JSONObject>,
    includeDeclarations: Boolean,
    systemText: String? = null,
): String {
    val req = org.json.JSONObject()
    // 字段顺序刻意与客户端的原始请求体保持一致（model → messages → tools → tool_choice）：
    // org.json.JSONObject 底层是 LinkedHashMap，输出顺序 = put 顺序。
    // JSON 规范上对象无序、服务端也不依赖顺序，但保持与客户端同序让请求体可直接对比，
    // 排查时不必再心算"这两份为什么字段位置不同"。
    req.put("model", body.optString("model", ""))

    val arr = org.json.JSONArray()
    // 首轮才带声明：一次注入后由服务端会话记住，每轮重发只会撑大上下文并造成指令冲突。
    //
    // system 消息 = 客户端 system/developer 文本 + 工具调用输出指南，**合成一条**。
    // 为什么必须合并：本机后端没有原生 function calling，模型只能在正文里手写调用；
    // 只给 tools schema（下面的 req.put("tools", ...)）而不同时给输出格式指南，
    // 模型不知道要写 JSON 还是 DSML，实测会退化成 DSML 标签或正文调用标签 → 解析失败 502。
    //
    // ⚠️ 指南只随 includeDeclarations 注入一次（与服务端会话的记忆范围一致）。
    val hasToolsDecl = (body.optJSONArray("tools")?.length() ?: 0) > 0
    // 指南**每轮都注入**，不再只在首轮注入。
    //
    // 真实现场：长会话跑到十几轮之后，模型开始退化 —— 先是漏 `</`，然后是
    // `arguments` 包裹、裸 JSON 套尖括号……根因是首轮那条 system 早已被挤出
    // 模型的注意力窗口，格式约束事实上失效了。指南只有几十行，每轮重发成本可忽略，
    // 换来的是「格式约束始终在场」。
    if (hasToolsDecl) {
        val sysParts = ArrayList<String>(2)
        if (includeDeclarations && !systemText.isNullOrBlank()) sysParts.add(systemText)
        sysParts.add(TOOL_CALL_OUTPUT_GUIDE)
        if (sysParts.isNotEmpty()) {
            arr.put(
                org.json.JSONObject()
                    .put("role", "system")
                    .put("content", sysParts.joinToString("\n\n")),
            )
        }
    }
    // 最后一道收敛：只发**尾部连续**的消息。
    //
    // 真实现场（19:17）：分叉点算错到第 3 条，于是把 580 多条历史整段重发，
    // 上下文直接叠加成 5 万 token。增量投喂的语义是「客户端有、上游没有的那一段」，
    // 而这一段必然是**连续的尾部** —— 中间不可能有洞。
    // 所以这里按「尾部连续 user/assistant/tool 链」截断：一旦出现第二条 user
    // 或链断裂，更早的内容就属于「上游早就有了」，不再重发。
    // 窗口内**一条不丢**，全部原样发出。
    //
    // 这里曾经从尾部往前扫、遇到第二条 user 就截断，理由是「一条 prompt 只承载一个问题」。
    // 那是错的：窗口的起点已经由比对算出来了（分叉点 / 新增下标），
    // 窗口里剩下的每一条都是「客户端有、上游没有」的增量，没有理由再挑。
    // 真实现场（19:53）：窗口是 [user(*4), user(Current runtime context…)]，
    // 截断把 *4 切掉了，模型只看到运行时上下文 —— 用户明明说了话，模型说没收到。
    for (m in newMessages) arr.put(m)
    req.put("messages", arr)

    // 首轮才带 tools / tool_choice：之后由服务端会话记住，每轮重发只会撑大上下文并造成指令冲突
    if (includeDeclarations) {
        val tools = body.optJSONArray("tools")
        if (tools != null && tools.length() > 0) req.put("tools", tools)
        if (body.has("tool_choice")) req.put("tool_choice", body.opt("tool_choice"))
    }
    return req.toString(2)
}

/**
 * 从客户端 messages 里切出「本轮新增」的部分，并转成 OpenAI 原生 JSON 形状。
 *
 * @param startIndex 新增部分在客户端 messages 数组中的起始下标（含）
 *
 * 只保留三类对模型有意义的增量：
 *  - `user`：用户的新提问；
 *  - `tool`：工具返回结果（标准 OpenAI 结构，带 tool_call_id）；
 *  - `assistant` **且带 tool_calls**：模型上一轮发起的调用（它需要看到自己调用过什么，
 *    否则收到的 tool 结果会没有对应的调用可关联）。纯文本 assistant 一律跳过。
 *
 * system 一律跳过 —— 它只在首轮注入一次。
 */
fun incrementalMessages(
    messages: List<ChatMessage>,
    startIndex: Int,
): List<org.json.JSONObject> {
    val out = mutableListOf<org.json.JSONObject>()
    val from = startIndex.coerceIn(0, messages.size)
    for (i in from until messages.size) {
        val m = messages[i]
        val role = m.role.trim().lowercase()
        val text = m.content.orEmpty()
        val calls = m.toolCalls.orEmpty()
        when {
            // developer / system：DSH 这类客户端用 developer 下发 agent 指令。
            // 它们必须原样保留 —— 丢掉等于让模型失去身份与工作规则。
            // 保持原角色名（不归一化成 system）：客户端发的是什么就回什么，避免语义漂移。
            role == "developer" || role == "system" -> {
                if (text.isBlank()) continue
                out.add(org.json.JSONObject().put("role", role).put("content", text))
            }
            // user：**每一条**都发，不做取舍。
            //
            // 真实现场（17:28）：客户端一轮发来 [图+你好]、[时间戳] 两条 user，
            // 上游只收到时间戳 —— 因为「取最后一条 user」在三个地方各写了一遍，
            // 改一处漏两处。这里改成只按 startIndex 切窗口，窗口内全发：
            // 客户端发什么就转发什么，不替它判断哪条「有实质内容」。
            role == "user" -> {
                if (text.isBlank()) continue
                out.add(org.json.JSONObject().put("role", "user").put("content", text))
            }
            role == "tool" -> {
                // 标准 OpenAI 工具结果：tool_call_id 必须有，否则模型无法关联回调用
                val id = m.toolCallId.orEmpty()
                if (id.isBlank()) continue
                out.add(
                    org.json.JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", id)
                        .put("content", text.replace("\r\n", "\n").replace('\r', '\n')),
                )
            }
            role == "assistant" && calls.isNotEmpty() -> {
                val o = org.json.JSONObject().put("role", "assistant")
                // 纯工具调用的助手轮：正文按 OpenAI 语义写 null
                o.put("content", if (text.isNotBlank()) text else org.json.JSONObject.NULL)
                val tc = org.json.JSONArray()
                for (c in calls) {
                    tc.put(
                        org.json.JSONObject()
                            .put("id", c.id)
                            .put("type", c.type.ifBlank { "function" })
                            .put(
                                "function",
                                org.json.JSONObject()
                                    .put("name", c.function.name)
                                    .put("arguments", c.function.arguments),
                            ),
                    )
                }
                o.put("tool_calls", tc)
                out.add(o)
            }
            // system / 纯文本 assistant：不发
            else -> continue
        }
    }
    return out
}

private fun textAt(messages: List<ChatMessage>, index: Int): String =
    messages.getOrNull(index)?.content.orEmpty()

private fun lastUserText(messages: List<ChatMessage>): String? =
    messages.lastOrNull { it.role == "user" }?.content?.takeIf { it.isNotBlank() }
