package com.mcp.core.subagent

/**
 * 可续接子 Agent 编排里**模型可见的消息**（照抄 deepseek-harness
 * packages/subagent/subagent/src/continuation-messages.ts）。
 *
 * ⚠️ 文案是本仓改写的：上游用英文是因为 DeepSeek 自家 harness 英文优先，
 * 而本项目所有对模型说的话都是中文（见 AgentOrchestrator 的续聊提示）。
 * **结构一字未改** —— 尤其下面两种归属必须分开，那是这套机制的关键。
 */

/**
 * 造一条模型可见且可持久化的相邻 Agent 消息。
 *
 * @param sender 撰写这条消息的 Agent 会话 id
 * @param content 模型可见正文
 */
fun createAgentMessage(senderSessionId: String, content: String): String =
    "Agent " + senderSessionId + " sent a message:\n" + content

/**
 * 给可续接子 Agent 的首轮任务追加「怎么把结果交回去」的说明。
 *
 * 这段说明存在的原因是**父会话拿不到子 Agent 的中间过程**：
 * 不明说，子 Agent 会以为干完活就等于交付。
 */
fun withContinuableReturnGuidance(parentId: String, prompt: String): String =
    prompt + "\n\n你的父 Agent 会话 id 是 " + quoteJson(parentId) + "。结束之前，先用 " +
        "send_message({ agent_id: " + quoteJson(parentId) + ", message: \"<自包含的结果>\" }) " +
        "把结果发给它。父 Agent 与你共享工作目录，但**不会**自动收到你的转录、工具输出与思考过程。" +
        "发现会改变父 Agent 下一步动作的结论时，也**尽早**发消息；发消息不会结束你这一轮。\n"

/**
 * 一行告诉父 Agent：后台子 Agent 结束了，**以及为什么**。
 *
 * 七种终态七种措辞，缺一不可：模型据此采取的后续动作完全不同
 * （refusal 该换个角度重派，max-tokens 该要求精简，error 该重试，aborted 该停手）。
 */
fun settlementSummary(childId: String, stopReason: SubagentStopReason, continuable: Boolean): String {
    val subject = "后台子 Agent " + childId
    return when (stopReason) {
        SubagentStopReason.COMPLETED ->
            if (continuable) subject + " 已完成，除非你再给它发消息，否则它不会再做任何事。"
            else subject + " 已完成。它不接受后续消息。"
        SubagentStopReason.ABORTED -> subject + " 在完成之前被停掉了。"
        SubagentStopReason.MAX_TOKENS -> subject + " 撞到了 token 上限，在完成之前就结束了。"
        // 步骤前被拒（钩子否决、策略插件）：活被**拒绝**了，父 Agent 不得当成做完了。
        SubagentStopReason.REFUSAL -> subject + " 拒绝执行这个任务。"
        SubagentStopReason.ERROR -> subject + " 失败了。"
        // 轮数耗尽：活太大，不是它坏了。措辞必须把「拆小重派」点出来。
        SubagentStopReason.MAX_ROUNDS ->
            subject + " 跑满轮数上限仍没交卷（活太大，不是它坏了）。别原样重派：拆成更小的任务。"
        // 空转超时：它没出错、也没干完。措辞必须把「该拆小重派」这条动作点出来，
        // 否则主控只会收到一句「未完成」，然后原样重派同一个大任务再超时一次。
        SubagentStopReason.IDLE_TIMEOUT ->
            subject + " 连续多轮没有任何进展（无输出、无工具调用）被超时裁掉了，没干完。" +
                "别原样重派：把任务拆小，或先查它卡在哪一步。"
        // 这一档必须自己占一行：混进 completed 会让主控把待回答的问题当成收尾结论。
        SubagentStopReason.AWAITING_DECISION ->
            subject + " 停下来在等你决定（没失败、也没做完）。" +
                "用 send_message 回答它，它会在同一个子会话里接着干 —— 别当成已经交付。"
        SubagentStopReason.QUEUE_TIMEOUT -> subject + " 排队等并发槽位超时，压根没开始执行。"
        SubagentStopReason.SKIPPED -> subject + " 被跳过了（未执行）。"
        // 认不出的终态按「未完成」报告，绝不静默当成功（照抄上游的 default 分支）。
        else -> subject + " 异常结束（" + stopReason.wire + "），未完成。"
    }
}

/**
 * 造结算通知（运行时自述，发给父会话）。
 *
 * 结构照抄上游，顺序不可改：
 * 1. 一行摘要（终态 + 是否可续聊）；
 * 2. 子 Agent 的收尾正文——**只转发非空文本块**；
 * 3. 可选的结构化结果；
 * 4. 可选的后端诊断。
 *
 * @param childId 子会话 id
 * @param terminal 已记录的终态
 * @param continuable 是否还能接新任务
 */
fun createSettlementMessage(
    childId: String,
    terminal: SubagentResult,
    continuable: Boolean = true,
): SettlementNotice {
    val summary = settlementSummary(childId, terminal.stopReason, continuable)
    val closing = terminal.output.takeIf { it.isNotEmpty() }
    val text = buildString {
        append(summary).append("\n\n")
        if (closing == null) {
            append("它没有留下收尾消息。")
        } else {
            append("它的收尾消息：\n").append(closing)
        }
        terminal.structured?.let { append("\n\n结构化结果：").append(it.toString()) }
        terminal.diagnostic?.let { append("\n\n").append(it) }
        terminal.telemetry?.let { t ->
            val parts = ArrayList<String>()
            if (t.rounds > 0) parts.add(t.rounds.toString() + " 轮")
            if (t.toolUseCount > 0) parts.add(t.toolUseCount.toString() + " 次工具调用")
            if (t.durationMs >= 0) parts.add(String.format("%.1fs", t.durationMs / 1000.0))
            // usage 未知就整项省略：报 0 等于告诉父 Agent「这次委派几乎没花钱」，结论正好反过来。
            if (t.totalTokens >= 0) parts.add(t.totalTokens.toString() + " tokens")
            if (parts.isNotEmpty()) {
                append("\n\n—— 子Agent 统计：").append(parts.joinToString(" · "))
            }
        }
    }
    return SettlementNotice(
        text = text,
        source = SubagentSettledMessageSource(summary = summary, senderSessionId = childId),
        childId = childId,
        stopReason = terminal.stopReason,
    )
}

/**
 * 投给父会话的通知的持久归属（照抄上游 @BT@MessageSourceMap@BT@ 的两个条目）。
 *
 * 做成一个封闭父类型，是为了让「子 Agent 自己说的话」与「运行时对它的陈述」
 * 在类型上就分得开——合并成一种的话，转录会把管理器的话记在子 Agent 名下，
 * 等于替它编造了它没说过的话。
 */
sealed interface SubagentNoticeSource

/**
 * 一条「某个 Agent 写给另一个 Agent」的消息的持久归属。
 */
data class AgentMessageSource(
    val kind: String = "agent-message",
    /** 别的 Agent 明确投递给它的那类消息。 */
    val form: String = "relay",
    /** 产生这条消息的那个 Agent 的会话 id。 */
    val senderSessionId: String,
) : SubagentNoticeSource

/**
 * 运行时**自己对**子 Agent 结算的说明的持久归属。
 *
 * **刻意与 [AgentMessageSource] 分成两种 kind**：Agent 消息是发送方**自己选择**说的内容，
 * 而这条是**管理器在陈述子 Agent 怎么了**。混成一种的话，转录会把管理器的话
 * 记在子 Agent 名下——等于替它编造了它没说过的话。
 */
data class SubagentSettledMessageSource(
    val kind: String = "subagent-settled",
    /** 运行时的一段陈述，不展开也能看懂。 */
    val form: String = "notice",
    /** 一句话说明子 Agent 怎么结束的。 */
    val summary: String,
    val senderSessionId: String,
) : SubagentNoticeSource

/** 投给父会话的一条通知：正文 + 持久归属。 */
data class SettlementNotice(
    val text: String,
    val source: SubagentNoticeSource,
    /** 结算的子 Agent 会话 id；子→父的普通消息为空（那不是一次结算）。 */
    val childId: String = "",
    /** 为什么结束的（wire 值）；非结算通知为 null。UI 卡片按它上色，**不猜**。 */
    val stopReason: SubagentStopReason? = null,
    /** 发起这次驻留期的后端名。 */
    val providerName: String = "",
    /** 发起这次驻留期的人话标签（模型在委派时自取）；界面按它显示，不用会话 id 顶着。 */
    val childLabel: String = "",
)

/** JSON 字符串字面量，用于嵌进给模型看的示例里。 */
fun quoteJson(raw: String): String {
    val bs = 92.toChar()
    val sb = StringBuilder()
    sb.append('"')
    for (ch in raw) when (ch) {
        bs -> sb.append(bs).append(bs)
        '"' -> sb.append(bs).append('"')
        '\n' -> sb.append(bs).append('n')
        '\r' -> sb.append(bs).append('r')
        '\t' -> sb.append(bs).append('t')
        else -> sb.append(ch)
    }
    sb.append('"')
    return sb.toString()
}
