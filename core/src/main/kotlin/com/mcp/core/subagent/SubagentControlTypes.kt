package com.mcp.core.subagent

/**
 * 控制面词汇（照抄 deepseek-harness
 * packages/subagent/subagent/src/control-types.ts 与 projection-types.ts）。
 *
 * 这一层是**给 UI 与控制工具看的**，所以它与运行时状态是两回事：
 * `activity` 只回答「它现在还在不在干活」，**不编码持久结果**。
 * 终态细节另有 `subagent/end` 与结算通知。
 */

/** 一个子会话的持久地址：父 + 子 + 模式。恢复与归档都靠它。 */
data class SubagentAddress(
    val parentSessionId: String,
    val childSessionId: String,
    val mode: SubagentMode,
)

/** 投递消息的确认回执。 */
data class SubagentPromptReceipt(
    val messageId: String,
    /** 投到了活着的激活态，还是冷恢复了一个已结算的子 Agent。 */
    val coldResumed: Boolean = false,
)

/** 中断请求的受理回执。 */
data class SubagentInterruptReceipt(val accepted: Boolean)

/**
 * 稳定可映射到工具结果的失败码（照抄上游 `control-types.ts` 的远端错误词表）。
 *
 * 五个 DRAINING / ACTIVATION_CLOSING / ACTIVATION_LIMIT_REACHED /
 * CONTINUATION_UNAVAILABLE / PERSISTENCE_UNAVAILABLE **一律塌成
 * 「投递不可用」**：它们对模型来说是同一件事——这条消息现在送不到，
 * 稍后重试或者换个写法。给出五个不同的码只会诱导它逐个试。
 */
object SubagentControlCodes {
    const val INVALID = "subagent/invalid"
    const val PARENT_UNAVAILABLE = "subagent/parent-unavailable"
    const val NOT_RESUMABLE = "subagent/not-resumable"
    const val UNAUTHORIZED = "subagent/unauthorized"
    const val DELIVERY_UNAVAILABLE = "subagent/delivery-unavailable"
    const val INTERNAL = "gateway/internal"

    /** 把接缝错误码映射成对外的稳定码。 */
    fun fromSubagentCode(code: String): String = when (code) {
        SubagentError.PARENT_UNAVAILABLE -> PARENT_UNAVAILABLE
        SubagentError.NOT_RESUMABLE -> NOT_RESUMABLE
        SubagentError.UNAUTHORIZED -> UNAUTHORIZED
        SubagentError.DRAINING,
        SubagentError.ACTIVATION_CLOSING,
        SubagentError.ACTIVATION_LIMIT_REACHED,
        SubagentError.CONTINUATION_UNAVAILABLE,
        SubagentError.PERSISTENCE_UNAVAILABLE,
        -> DELIVERY_UNAVAILABLE
        else -> INTERNAL
    }
}
