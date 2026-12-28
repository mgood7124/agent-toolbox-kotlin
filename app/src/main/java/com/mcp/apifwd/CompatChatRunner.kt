package com.mcp.apifwd

import com.mcp.LogStore
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.MessageEvent
import com.mcp.toolbox.ToolCallGuard
import com.mcp.llm.ChatMessage
import com.mcp.llm.LLMClient
import com.mcp.llm.LLMClientFactory
import com.mcp.llm.LLMConfig
import com.mcp.llm.LLMRequest
import kotlinx.coroutines.flow.collect

/**
 * `/v1` 的执行器：**完全绕开 ChatBridge 的会话链**，直接驱动 [LLMClient]。
 *
 * ## 为什么不复用 `ChatBridge.streamLLM`
 * 那是为"App 前台聊天"写的高度有状态函数，带了一堆对外部 API 调用毫无必要、而且有害的副作用：
 * 注册 `StreamTaskManager`（App 里冒出"正在生成"气泡）、经进程级扇出把正文
 * **广播给所有桌面 SSE 订阅者**、把消息落盘进用户会话、触发上下文压缩与 session rotation。
 *
 * 直接驱动 LLMClient 则天然满足设计文档的三条隔离不变量：
 *  - **INV-1**：不碰 `bridge.currentSessionId`（本对象根本不持有 bridge）；
 *  - **INV-2**：不注册 StreamTaskManager、不广播 SSE、不落盘用户会话；
 *  - **INV-3**：不触发 App 前台的策略（重试 / 压缩 / 轮转）。
 *
 * ## 代价（有意接受的）
 * 失去 `streamLLM` 的限流重试与上下文溢出压缩。对 /v1 这是**正确的** ——
 * 那些是 App 前台的策略，不该由外部调用触发；上游限流会如实以错误返回，
 * 由外部客户端按 HTTP 状态码自己退避（这也正是阶段 1 把真实状态码接通的原因）。
 */
internal object CompatChatRunner {

    /**
     * app 侧行式解析器在解析失败时合成的特殊工具名（见 \`DeepSeekApi.kt:1282\`）。
     * 模型从未发起过它，因此**不是**可以交给客户端执行的工具。
     */
    private const val PARSE_ERROR_TOOL = "__parse_error__"

    /**
     * 格式提醒伪工具（见 DeepSeekApi：解析成功但格式有瑕疵时合成）。
     *
     * 与 [PARSE_ERROR_TOOL] 同属**内部通道**，都不是模型真正发起的调用。
     * 真实现场：只过滤了 __parse_error__，这个被转发给客户端后回
     * `Error: unknown tool "__repair_note__"` —— 模型收到一条无意义的工具结果，
     * 客户端则看到一个不存在的工具被调用。
     */
    private const val REPAIR_NOTE_TOOL = "__repair_note__"

    /** 一次执行的结果。 */
    data class Outcome(
        /** 本轮产生的服务端消息 id；增量通道把它记成下一次续聊的锚点。 */
        val anchorMessageId: String?,
        /** provider 上报的真实 token 用量（有就透传给客户端）。 */
        val usage: MessageEvent.Usage?,
        /** 失败原因；null 表示成功收流。 */
        val error: Throwable?,
        /**
         * 被 id 门禁拒绝、**未转发**给客户端的工具调用说明。
         *
         * 非空时必须让客户端看得见：模型确实发起了调用，我们送不到，
         * 静默丢弃会让客户端「等一个永远不会来的 tool_call」而无从察觉。
         */
        val rejectedToolCalls: List<String> = emptyList(),
        /**
         * 被丢弃的「行式解析失败」合成调用数。
         *
         * 模型输出的文本工具调用不合规范时，app 侧解析器（DeepSeekApi.kt:1282）会合成一条
         * \`name="__parse_error__"\`、\`id=""\` 的**假调用**。它**绝不能**当工具调用转发给客户端：
         * 客户端会去执行一个不存在的工具，再拿一个无法关联的空 id 回传结果 ——
         * 模型收到不认识的结果，对话就此断掉（实测表现就是"没有延续"）。
         */
        val parseErrors: Int = 0,
        /**
         * 本轮 **user 消息**的服务端 id（来自 SSE 的 request_message_id）。
         *
         * 此前端点用 `assistantId - 1` 推算它。正常轮次 id 连续（user3/assistant4）时成立，
         * 但走分叉（edit_message 建兄弟分支）后实测会跳号（…18 → 21/22），推算就指错了 ——
         * 而 edit_message 的锚点必须是真实的 user id。服务端本就把两个 id 都发下来了。
         */
        val userMessageId: String? = null,
        /**
         * 解析失败**本身的原因**（来自 __parse_error__ 的 arguments.error）。
         *
         * 端点要据此生成 502 文案。此前文案是写死的「多行参数必须用 <<< >>> 定界块包裹」，
         * 而真机实测的错因是「参数 'THREW' 重复出现」—— 客户端拿着错的提示去改，白费一轮。
         * 错误必须可读，且必须是**真实**的那一个（§1.4）。
         */
        val parseErrorDetails: List<String> = emptyList(),
        /**
         * 正文里检出「工具调用协议痕迹」但一个调用都没解析出来的片段。
         *
         * 与 [parseErrors] 的区别：parseErrors 是「解析器认出了形状但内容不合法」，
         * 这里是「解析器完全没认出形状」（少竖线、缺 parameter 名、缺 `<` 等写坏的标签）。
         * 两者都必须让调用方看见 —— 模型想调工具，网关既没送到、也没告知，
         * 客户端就只会看到一段被剥离后的残文。
         */
        val malformedProtocol: List<String> = emptyList(),
        /**
         * 解析**成功**但格式有瑕疵时，解析器给出的语法问题（来自 __repair_note__）。
         *
         * 与 [malformedProtocol] 的区别：那是「一个调用都没认出来」，这是「调用认出来了、
         * 但标签写法不合法」（如多写了缺标签名的孤立闭合标签）。
         * 真实现场：这类响应被判定为「解析成功」，语法问题只作为提醒回传模型，
         * 调用照常下发 —— 客户端发现缺参，报 missing required property。
         * 网关必须把它当作**格式错误**处理（回喂模型重写），不能下发给客户端。
         */
        val syntaxIssues: List<String> = emptyList(),
        /**
         * 本版回复在**上游落下的条目 id**（tool_call id 以及 Responses 侧的 reasoning /
         * message item id），供调用方在「这版回复被作废」时登记成孤儿。
         *
         * 为什么需要它：重试（格式错误重试 / 瞬时失败重试）意味着上一版回复已经发到
         * 上游、条目也已落库，而它的工具结果永远不会回来。下一轮若仍按 id 引用这些条目，
         * 上游直接拒：`No tool output found for tool call call_xxx`（现场日志）。
         */
        val toolCallIds: List<String> = emptyList(),
        /** 本轮作废尝试留下的上游条目（由调用方在记录层累积，见 ConversationRecord）。 */
        val discardedUpstreamItems: List<String> = emptyList(),
    ) {
        fun withDiscardedUpstreamItems(add: List<String>): Outcome =
            if (add.isEmpty()) this else copy(discardedUpstreamItems = (discardedUpstreamItems + add).distinct())
    }

    /**
     * 执行一个规划好的投喂。
     *
     * @param serverSessionId DeepSeek 逆向的服务端会话 id；全量通道忽略
     * @param parentMessageId 续聊锚点（= 上一条服务端消息 id）；仅增量 / 重放使用
     */
    suspend fun run(
        auth: AuthPrefs,
        plan: CompatPlan,
        thinking: Boolean,
        serverSessionId: String?,
        parentMessageId: String?,
        /**
         * 本会话**已下发过**的 tool_call_id（跨轮累积，调用方负责持久化）。
         *
         * 模型每轮都写 `call_1`（它照抄我们给的示例），客户端累积历史后
         * 同一个 id 会对应多个工具结果、无法关联回正确调用。
         * OpenAI 规范里 id 本就由服务端生成，所以这里由网关保证唯一：
         * 与本集合（或本轮已用集）重复的 id 一律改写成新 id 并写回本集合。
         */
        usedToolCallIds: MutableSet<String> = HashSet(),
        /**
         * 已上传到上游的图片 fileId（来自 messages 里的 image_url）。
         *
         * DeepSeek 逆向的图片不走 messages[] 内联，而是先用 upload_file 换成 fileId，
         * 再随 completion 的 ref_file_ids 一起发。空表示本轮没有图片。
         */
        refFileIds: List<String> = emptyList(),
        /**
         * 本会话**已作废**的上游条目 id（跨轮累积，调用方负责持久化）。
         *
         * 作废的那版回复已经被发到上游、条目也已落库，但它的工具输出永远不回来；
         * 出站时若仍带着它们，上游直接拒 `No tool output found for tool call call_xxx`。
         * 交给 Responses 后端在构造 input 时整条摘掉（见 ResponsesApi.repairToolPairing）。
         */
        discardedUpstreamItems: Set<String> = emptySet(),
        onEvent: (MessageEvent) -> Unit,
    ): Outcome {
        // 诊断：把「本轮实际发给上游的正文长度 / 图片数」打出来。
        // 图片链路出过「提取不到 → 一张没上传 → 模型只看到时间戳」的问题，
        // 这条日志能一眼判定是提取失败还是上传失败。
        LogStore.i(
            "OPENAI_COMPAT",
            "投喂正文：plan=" + plan::class.simpleName +
                " 正文长度=" + promptOf(plan).length +
                " 图片数=" + refFileIds.size,
        )
        val request = buildRequest(
            plan, thinking, serverSessionId, parentMessageId, refFileIds, discardedUpstreamItems,
        )
            ?: return Outcome(
                anchorMessageId = null,
                usage = null,
                error = null,
                parseErrors = 0,
            )

        var anchor: String? = null
        var usage: MessageEvent.Usage? = null
        var error: Throwable? = null
        var parseErrors = 0
        var userMsgId: String? = null
        val parseErrorDetails = mutableListOf<String>()
        // 本轮正文累积（仅供协议痕迹检测，不参与任何输出）
        val contentAcc = StringBuilder()
        // 检出的写坏协议片段（去重后最多留 3 条，够模型定位即可）
        val malformedProtocol = mutableListOf<String>()
        // 解析成功但格式有瑕疵（__repair_note__ 携带的语法问题）
        val syntaxIssues = mutableListOf<String>()
        // 本轮已用过的工具调用 id（保证转发给客户端的 id 唯一）
        val seenToolCallIds = HashSet<String>()
        // 被 id 门禁拒绝的调用说明（必须回传给客户端，不能静默丢弃）
        val rejectedToolCalls = mutableListOf<String>()
        try {
            val stream = when (plan) {
                // 情形 C 的最优路径：以被编辑的那条用户消息为锚点原位建兄弟分支。
                // 服务端是消息树，所以分叉点之前的历史不必重建。
                is CompatPlan.EditBranch ->
                    LLMClientFactory.create(auth).editMessage(request, plan.editServerMessageId)
                else -> LLMClientFactory.create(auth).sendMessage(request)
            }
            stream.collect { ev ->
                when (ev) {
                    // 服务端分配的消息 id —— 必须捕获，它就是下一轮的 parent_message_id。
                    // 漏掉它，下一次续聊只会带 null 锚点 → 服务端开新分支 → 历史静默丢失。
                    is MessageEvent.MessageId -> {
                        anchor = ev.id
                        // 服务端下发的**本轮 user 消息 id**（request_message_id）。
                        // 有它就不必用「user = assistant − 1」推算 —— 分叉后 id 会跳号，
                        // 推算会指错消息，而 edit_message 的锚点必须是真实的 user id。
                        if (ev.requestId != null) userMsgId = ev.requestId
                        onEvent(ev)
                    }
                    // provider 的真实 token 用量：透传给外部客户端（OpenAI 的 usage 字段）。
                    is MessageEvent.Usage -> {
                        usage = ev
                        onEvent(ev)
                    }
                    is MessageEvent.ToolCall -> {
                        if (ev.name == REPAIR_NOTE_TOOL) {
                            // 格式提醒：模型侧已在上一轮拿到过（DeepSeekApi 已拼进提示），
                            // 且它不是可执行工具。转发给客户端只会换来 unknown tool。
                            // 这里只记日志便于排障，不进 parseErrors（本轮调用是有效的）。
                            runCatching {
                                org.json.JSONObject(ev.arguments).optString("error")
                            }.getOrNull()?.takeIf { it.isNotBlank() }
                                ?.let { note ->
                                    // 已经就地修好的缺陷**不能**进 syntaxIssues。
                                    //
                                    // 判据的口径是「有语法问题就重试」，而这里的调用其实
                                    // 已经完全有效；重试换来的只是同一次生成再跑一遍。
                                    // 真实现场：闭合标签漏 `</` 被补好后若仍重试，每轮多烧
                                    // 约 15 万 prompt tokens，且模型下一版照样漏。
                                    //
                                    // 注意不能拿整段 note 判 startsWith：它开头永远是那句
                                    // 「【⚠ 工具调用格式提醒】…」，恒不成立。要按行挑残差。
                                    val residual = com.mcp.toolbox.residualSyntaxIssues(note)
                                    if (residual.isEmpty()) {
                                        LogStore.i("OPENAI_COMPAT", "工具调用已自动补齐：" + note)
                                    } else {
                                        LogStore.w("OPENAI_COMPAT", "工具调用格式提醒：" + note)
                                        syntaxIssues.addAll(residual)
                                    }
                                }
                        } else if (ev.name == PARSE_ERROR_TOOL) {
                            // app 侧解析器的合成调用：只计数，不转发（理由见 Outcome.parseErrors）
                            parseErrors++
                            // 留下**真实**错因，供端点生成 502 文案（默认文案会误导客户端）
                            runCatching {
                                org.json.JSONObject(ev.arguments).optString("error")
                            }.getOrNull()?.takeIf { it.isNotBlank() }
                                ?.let { parseErrorDetails.add(it) }
                            LogStore.w(
                                "OPENAI_COMPAT",
                                "模型的行式工具调用无法解析，已丢弃该合成调用（不转发给客户端）",
                            )
                        } else {
                            // 工具 id 分级门禁（委托 ToolCallGuard，统一畸形/重复的判定与自愈）：
                            //  - 空 id -> warning 级：补位后放行（自愈），下次请显式给定唯一 id；
                            //  - 重复 id -> error 级：拒绝该调用（不转发），避免客户端拿到重复 id
                            //    后构造不出合法 tool_call_id、工具结果关联不回来。错误文本由守卫产出，
                            //    调用方按需回传给模型。
                            //
                            // ⚠️ 补位 id 必须**跨轮唯一**，不能每次从 call_1 重新数：
                            // 模型（尤其 DSML 协议）经常不给 id，而客户端会把收到的 id 记进历史、
                            // 下一轮原样回传。若每轮都补 call_1，客户端历史里就会出现多个同名 id，
                            // 协议上非法，且会让我们的历史比对判定 Fork（实测每轮 Fork → 全量重放 →
                            // 上下文逐轮膨胀）。用本轮服务端锚点参与命名即可天然唯一：
                            // 锚点取自 MessageEvent.MessageId，每轮不同，且先于 ToolCall 到达。
                            // ── id 唯一性：由**网关**保证，跨轮生效 ──
                            // OpenAI 规范里 tool_call_id 由服务端生成，客户端只回传。
                            // 模型（尤其被要求「按 OpenAI 响应格式输出」时）会每轮都写
                            // `call_1` —— 实测两次独立请求返回的都是 call_1。客户端一旦
                            // 累积历史回传，同一个 id 就对应多个工具结果、无法关联。
                            //
                            // 所以这里不再「重复就拒绝」（拒绝等于把模型的调用吞掉），
                            // 而是**改写成新 id**：调用照常送达，只是换了个唯一标识。
                            var callId = ev.id.trim()
                            if (callId.isEmpty() || callId in usedToolCallIds || callId in seenToolCallIds) {
                                callId = "call_" + (anchor ?: "x") + "_" + (usedToolCallIds.size + 1)
                                // 极端情况下（同锚点重复）再退一步加序号，确保不撞
                                var n = usedToolCallIds.size + 1
                                while (callId in usedToolCallIds || callId in seenToolCallIds) {
                                    n++
                                    callId = "call_" + (anchor ?: "x") + "_" + n
                                }
                                LogStore.w(
                                    "OPENAI_COMPAT",
                                    "工具调用 id 重复或缺失（原值=\"" + ev.id + "\"），已改写为 " + callId,
                                )
                            }
                            seenToolCallIds.add(callId)
                            usedToolCallIds.add(callId)
                            onEvent(ev.copy(id = callId))
                        }
                    }
                    is MessageEvent.Error -> {
                        error = ev.throwable
                        onEvent(ev)
                    }
                    is MessageEvent.Content -> {
                        // 累积正文用于「协议痕迹」检测：模型可能写了工具调用，但标签写坏
                        // （少竖线、缺 parameter 名、缺 < 等），解析器一个都没认出来 ——
                        // 这时 parseErrors 仍是 0，客户端却拿不到任何 tool_call，只能看到
                        // 一段被剥离后的残文。这里主动记账，让端点能如实报错并告诉模型哪里写坏了。
                        contentAcc.append(ev.delta)
                        // 协议痕迹检测：在**累计正文**上判，不在单个 delta 上判。
                        //
                        // 旧实现在 ev.delta 上判 contains("DSML")，而 DSML 标签会被上游
                        // 拆成多个 delta 下发（</ + 竖线 + 竖线DSML ...），每片单独看都不含
                        // 完整的 DSML 串 —— 检测不到，端点也就不会判「格式错误」，
                        // 坏协议被 stripToolProtocol 削平成残文发出去。
                        //
                        // 这里只负责**记账**，不下发、不阻断 —— 剥离与放行由端点裁决，
                        // 判据用累计正文，与端点 hold 到 Done 的时机对齐。
                        // 只在**还没解出任何调用**时记账。
                        //
                        // 真实现场：模型这次写的是裸 JSON 调用（指南要求的形态），解析成功、
                        // 调用正常下发；但 `code` 里恰好有 `｜｜`（JS 逻辑或）和 `DSML`
                        // 字样，于是 malformed 被记了 3 条。端点日志里就成了
                        // `malformed=3 toolCalls=1` —— 看着像「格式坏了但居然有调用」，
                        // 排查时极容易被带偏（实际一切正常）。
                        // 已经有调用解出来时，正文里的任何字样都只是内容，不是协议痕迹。
                        if (malformedProtocol.size < 3 && seenToolCallIds.isEmpty()) {
                            val accText = contentAcc.toString()
                            val iDsml = accText.indexOf("DSML")
                            val iBar = accText.indexOf("｜｜")
                            val hit = when {
                                iDsml >= 0 -> iDsml
                                iBar >= 0 -> iBar
                                else -> -1
                            }
                            if (hit >= 0) {
                                val from = (hit - 60).coerceAtLeast(0)
                                val to = minOf(accText.length, hit + 100)
                                // 取到的是**正文**切片：其中的 `|` 可能是 Markdown 表格、
                                // 也可能是代码里的位或，`DSML` 可能只是模型在解释格式。
                                // 端点只拿它当「协议痕迹」的证据去重试，不能据此断言「标签写坏了」。
                                val snippet = accText.substring(from, to).trim()
                                if (snippet.isNotEmpty() && snippet !in malformedProtocol) {
                                    malformedProtocol.add(snippet.take(160))
                                }
                            }
                        }
                        onEvent(ev)
                    }
                    is MessageEvent.Done -> {
                        // JSON 协议兜底：把「模型把调用写成 JSON 文本」接住。
                        //
                        // /v1 透传网关把客户端 tools 原样下发，模型常按训练习惯直接回
                        // {"name":...,"arguments":{...}}。上游解析链只挂了 DSML/XML/行式，
                        // JSON 不会被抽成 ToolCall，于是这段 JSON 原样作为正文回了客户端，
                        // 客户端拿不到 tool_calls 也就不会执行（真实现场：调用没接住）。
                        //
                        // 这里用现成的 parseToolCallJsonProtocol 在最终正文上补解析：
                        //  - 要求同时有 name(字符串) + arguments(对象)，普通 JSON 不误判；
                        //  - 围栏 / 行首 // 内的示例自动跳过（与其它协议同规则）；
                        //  - 解出调用就以 MessageEvent.ToolCall 补发，走与 DSML 相同的
                        //    id 门禁、schema 校验、重试与下发路径，不另开分支。
                        //
                        // 正文要同时清空：调用已由 tool_calls 表达，留着 JSON 原文会让
                        // 客户端看到一段无法理解的字面量。
                        val jsonCalls = runCatching {
                            com.mcp.toolbox.parseToolCallJsonProtocol(ev.content)
                        }.getOrDefault(emptyList())
                        for (jc in jsonCalls) {
                            LogStore.i(
                                "OPENAI_COMPAT",
                                "从正文中解出 JSON 工具调用：" + jc.name + " id=" + jc.callId,
                            )
                            onEvent(MessageEvent.ToolCall(id = jc.callId, name = jc.name, arguments = jc.argumentsJson))
                        }
                        if (jsonCalls.isNotEmpty()) {
                            // 调用已抽出，正文置空。Done 在 acc.apply 里会用 ev.content
                            // 覆盖累积正文，所以必须改内容再发，不能只吞掉。
                            onEvent(ev.copy(content = ""))
                        } else {
                            onEvent(ev)
                        }
                    }
                    else -> onEvent(ev)
                }
            }
        } catch (e: Throwable) {
            error = e
        }
        return Outcome(
            anchorMessageId = anchor,
            usage = usage,
            error = error,
            rejectedToolCalls = rejectedToolCalls,
            parseErrors = parseErrors,
            userMessageId = userMsgId,
            parseErrorDetails = parseErrorDetails,
            malformedProtocol = malformedProtocol,
            syntaxIssues = syntaxIssues,
            // 本版回复在上游落下的条目 id：一旦这次尝试被判作废（重试），
            // 调用方会把它们登记成「孤儿」，避免下一轮按 id 引用到不存在 / 无结果的条目。
            toolCallIds = usedToolCallIds.toList(),
        )
    }

    /** 本次投喂要发出去的正文。 */
    fun promptOf(plan: CompatPlan): String = when (plan) {
        is CompatPlan.Incremental -> plan.userText
        is CompatPlan.Regenerate -> plan.userText
        is CompatPlan.EditBranch -> plan.userText
        is CompatPlan.PackedReplay -> plan.prompt
        is CompatPlan.FullMessages -> ""
    }

    private fun buildRequest(
        plan: CompatPlan,
        thinking: Boolean,
        serverSessionId: String?,
        parentMessageId: String?,
        refFileIds: List<String> = emptyList(),
        discardedUpstreamItems: Set<String> = emptySet(),
    ): LLMRequest? = when (plan) {
        // 全量通道：外部 messages 原样交给上游。上游自己处理前缀缓存，
        // 本地不做任何裁剪 —— system / assistant / tool 一个都不能丢。
        is CompatPlan.FullMessages -> LLMRequest(
            messages = plan.messages,
            tools = null,
            config = LLMConfig(
                thinkingEnabled = thinking,
                searchEnabled = false,
                refFileIds = refFileIds,
            ),
            // 客户端还没收下的作废条目，它在这份全量转录里**本就不存在**，不会重复摘；
            // 但历史里若混进了重试留下的条目（客户端从旧版网关拿到的），这里兜住。
            discardedUpstreamItems = discardedUpstreamItems.toSet(),
        )

        // 增量通道：上游只吃「单条 prompt + 锚点」，历史由服务端会话树承担。
        is CompatPlan.Incremental, is CompatPlan.Regenerate,
        is CompatPlan.EditBranch, is CompatPlan.PackedReplay ->
            LLMRequest(
                messages = listOf(ChatMessage(role = "user", content = promptOf(plan))),
                tools = null,
                config = LLMConfig(
                    sessionId = serverSessionId,
                    parentMessageId = parentMessageId,
                    thinkingEnabled = thinking,
                    searchEnabled = false,
                    refFileIds = refFileIds,
                    // 四套协议全认（DSML / XML / 行式 / JSON）：网关不再规定调用格式，
                    // 由客户端自己的 system prompt 决定模型写什么，解析层照单全收。
                    // 此前为 true（只认 JSON），前提是网关在工具声明里教了 JSON 形状；
                    // 那段教学已移除，若仍只认 JSON，模型写别家格式就会整条丢弃。
                    jsonOnlyToolProtocol = false,
                ),
                // 增量通道只发单条 prompt，靠上游会话树承载历史 —— 但作废条目仍要在
                // **服务端叙事侧**被剪掉：它们的 output 永远不会到，服务端却在等。
                // Responses 后端会用这个集合在本轮 input 里剔除它们，
                // 否则每轮都是 `No tool output found for tool call call_xxx`。
                discardedUpstreamItems = discardedUpstreamItems.toSet(),
            )
    }
}
