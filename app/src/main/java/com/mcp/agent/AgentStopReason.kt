package com.mcp.agent

/**
 * 子 Agent 的终态原因（对齐 harness SubagentStopReasonMap，types.ts:233-246）。
 *
 * 为什么要它独立于 [AgentTaskStatus]：状态回答「它还在不在跑」，stopReason 回答
 * **「为什么停了」**。此前两者被挤在一起，于是三种对模型意义完全不同的情况共用 FAILED：
 *
 *   completed   正常做完                → DONE
 *   aborted     被取消/中止             → CANCELLED
 *   error       模型或传输层出错        → FAILED
 *   max-tokens  撞 token 上限被迫截断   → 混入 FAILED（丢失）
 *   refusal     子 Agent 拒绝执行       → 混入 FAILED（丢失）
 *
 * 模型据此采取的后续动作完全不同：refusal 该换个角度重派，max-tokens 该要求精简输出，
 * error 该重试或上报，aborted 该停手。混成 FAILED 等于让模型瞎猜。
 */
enum class AgentStopReason(val wire: String) {
    /** 正常完成一轮并给出结果。 */
    COMPLETED("completed"),

    /** 被取消或中止（agent_cancel、父会话销毁、上层中止）。 */
    ABORTED("aborted"),

    /** 模型或传输层失败（异常、HTTP 错误、SSE 断流）。 */
    ERROR("error"),

    /** 撞到 maxTokens 上限被截断——结果多半是半截的，不可当完整结果用。 */
    MAX_TOKENS("max-tokens"),

    /** 子 Agent 明确拒绝执行这个任务（模型层面的 refusal）。 */
    REFUSAL("refusal"),

    /** 排队等待并发槽位超时——不是子 Agent 自己的问题，是本机负载。 */
    QUEUE_TIMEOUT("queue-timeout"),

    /** 并行关闭时被跳过（Agent 并行开关为关，它压根没跑）。 */
    SKIPPED("skipped"),

    /**
     * 网络层失败：连不上、连接被重置、读写超时、DNS 失败。
     *
     * 为什么要单独分：这类错误**重试就能好**，而模型本身报错、任务描述不对重试没用。
     * 主控分不清就只能瞎重试或瞎放弃，两头都是浪费。
     */
    NETWORK("network"),

    /** 上游协议层错误：流中断、非 2xx、响应不合法、SSE 帧畸形。 */
    UPSTREAM("upstream"),

    /** 任务 token 预算用尽而主动停手（按成功收尾，但没做完）。 */
    BUDGET("budget"),

    /** 空转超时：连续没有任何进展，到时间被裁。 */
    IDLE_TIMEOUT("idle-timeout"),

    /**
     * 轮数耗尽：跑到 maxRounds 仍没收到 agent_complete。
     *
     * 与 [IDLE_TIMEOUT] 分开的理由：空转超时说明「它卡住了」，轮数耗尽说明「这活太大」。
     * 主控的处置不同 —— 前者要查卡在哪，后者要拆小重派。混成 FAILED 等于让它瞎猜。
     */
    MAX_ROUNDS("max-rounds"),

    /** 工具反复报错（任务本身能做，但实现路径不通）。 */
    TOOL_ERROR("tool-error"),

    /**
     * **队友停下来问你**（`ask_parent`）：不是失败，也不是干完了。
     *
     * 为什么必须单独一档：`ask_parent` 与 `agent_complete` 写的是同一个 `completion` 字段，
     * 于是「它在问我」和「它做完了」在主控那边长得一模一样（都是 DONE + 一段正文）。
     * 真机后果就在眼前：主控把「需要你定一下」当成收尾结论，自己把话题结掉，
     * 队友的问题既没人回答、也没有被当成待办 —— 对话就这么停了。
     *
     * 分出去之后，主控与界面都能一眼看出「球在我手里」。
     */
    AWAITING_DECISION("awaiting-decision"),
    ;

    companion object {
        /**
         * 由任务快照推导终态原因（台账侧用）。
         *
         * `needsDecision` 优先于状态：队友是**问完就停**，它的 status 仍是 DONE
         *（调用方要按成功路径结算、结果要照常投递），但那不是「干完了」。
         */
        fun of(task: AgentTask): AgentStopReason =
            if (task.needsDecision) AWAITING_DECISION else fromStatus(task.status, task.error)

        /**
         * 由状态 + 错误文案推导终态原因。
         *
         * 目录侧（AgentChildCatalog）只有 status 没有 error，故签名吃两个可空值——
         * 认不出具体原因时如实归 ERROR，绝不猜。
         */
        fun fromStatus(status: AgentTaskStatus, error: String?): AgentStopReason = when (status) {
            AgentTaskStatus.DONE -> COMPLETED
            AgentTaskStatus.CANCELLED -> ABORTED
            AgentTaskStatus.SKIPPED -> SKIPPED
            AgentTaskStatus.FAILED -> fromError(error)
            AgentTaskStatus.PENDING, AgentTaskStatus.RUNNING -> ABORTED
        }

        /**
         * 从错误文案反推具体原因；认不出来时如实归为 ERROR。
         *
         * 关键词匹配是兜底：上游多数情况不给结构化 stopReason，只能从文案反推。
         * 「排队」必须排在「超时」语义之前——「排队等待并发槽位超时」否则会被判成普通超时。
         */
        fun fromError(error: String?): AgentStopReason {
            val text = error?.lowercase().orEmpty()
            return when {
                text.isBlank() -> ERROR
                "排队" in text || "槽位" in text || "queue" in text -> QUEUE_TIMEOUT
                "max_tokens" in text || "max tokens" in text ||
                    "长度上限" in text || "token 上限" in text -> MAX_TOKENS
                "拒绝" in text || "refusal" in text || "refuse" in text -> REFUSAL
                // 预算 / 空转：与上面的 token 上限不同，这是我们自己裁的，不是被截断。
                "预算用尽" in text -> BUDGET
                "空闲超时" in text -> IDLE_TIMEOUT
                "轮数达上限" in text || "轮数上限" in text || "max-rounds" in text -> MAX_ROUNDS
                // 网络层：这些词一出现就基本是连不上或被断，与模型本身无关。
                ("连接失败" in text || "连接中断" in text || "连接被拒绝" in text ||
                    "超时" in text && "空闲" !in text || "timed out" in text ||
                    "unknownhost" in text || "unknown host" in text ||
                    "connection reset" in text || "connection refused" in text ||
                    "sockettimeout" in text || "network is unreachable" in text ||
                    "broken pipe" in text) -> NETWORK
                // 上游协议：HTTP 状态码、流式帧畸形。
                ("http 4" in text || "http 5" in text || "流中断" in text ||
                    "unexpected end of stream" in text || "无法解析" in text) -> UPSTREAM
                // 工具反复报错：子 Agent 写满了工具错误后自己退出的情形。
                "工具" in text && ("失败" in text || "报错" in text) -> TOOL_ERROR
                else -> ERROR
            }
        }
    }
}

/**
 * 一句人类可读的终态说明（进通知正文与历史卡片）。
 *
 * 与 stopReason 配套：让用户在界面上看到「排队超时」而不是「失败」。
 */
fun stopReasonText(reason: AgentStopReason): String = when (reason) {
    AgentStopReason.COMPLETED -> "已完成"
    AgentStopReason.ABORTED -> "已取消"
    AgentStopReason.ERROR -> "失败"
    AgentStopReason.MAX_TOKENS -> "结果被 token 上限截断"
    AgentStopReason.REFUSAL -> "子 Agent 拒绝执行"
    AgentStopReason.QUEUE_TIMEOUT -> "排队超时（未开始执行）"
    AgentStopReason.SKIPPED -> "已跳过（未执行）"
    AgentStopReason.NETWORK -> "网络断了（可以重试）"
    AgentStopReason.UPSTREAM -> "上游返回异常（可以重试，或换个时间再试）"
    AgentStopReason.BUDGET -> "预算用尽而停手（没做完，可抬高预算或拆小重派）"
    AgentStopReason.IDLE_TIMEOUT -> "空转超时（卡住了，得换个做法）"
    AgentStopReason.MAX_ROUNDS -> "轮数耗尽（活太大，得拆小重派）"
    AgentStopReason.TOOL_ERROR -> "工具反复报错（先看它卡在哪个工具）"
    AgentStopReason.AWAITING_DECISION ->
        "在等你决定（没失败、也没做完 —— 用 send_message 回答它，它会在同一个子会话里接着干）"
}