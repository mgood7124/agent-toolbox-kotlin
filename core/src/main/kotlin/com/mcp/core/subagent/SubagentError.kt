package com.mcp.core.subagent

/**
 * 接缝的统一错误类型（照抄 deepseek-harness
 * `packages/subagent/subagent/src/error.ts`）。
 *
 * **为什么错误码是字符串常量而不是枚举**：照抄上游的 `SubagentError.code` 语义——
 * 错误码跨模块边界流动（接缝 → 工具层 → 模型可见文本），枚举会在加一个新码时
 * 逼着所有 `when` 分支重新编译，而漏掉的分支会静默吞掉一种失败。
 *
 * 代价是调用方可能拼错码字面量；因此所有码都集中在这里，且工具层只做
 * 「非 null 即失败」的判断，不按码分支。
 */
open class SubagentError(
    /** 面向人的可读原因（AGENTS.md §1.4：错误必须可读）。 */
    message: String,
    val code: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    companion object {
        const val UNAUTHORIZED = "UNAUTHORIZED"
        const val DUPLICATE_CHILD = "DUPLICATE_CHILD"
        const val DUPLICATE_PROVIDER = "DUPLICATE_PROVIDER"
        const val ACTIVATION_CLOSING = "ACTIVATION_CLOSING"
        const val ACTIVATION_LIMIT_REACHED = "ACTIVATION_LIMIT_REACHED"
        const val ACTIVATION_TEARDOWN_FAILED = "ACTIVATION_TEARDOWN_FAILED"
        const val INPUT_CLOSED = "INPUT_CLOSED"
        const val NOT_CONTINUABLE = "NOT_CONTINUABLE"
        const val NOT_RESUMABLE = "NOT_RESUMABLE"
        const val DRAINING = "DRAINING"
        const val NO_PROVIDER = "NO_PROVIDER"
        const val UNSUPPORTED_CAPABILITY = "UNSUPPORTED_CAPABILITY"
        const val PERSISTENCE_UNAVAILABLE = "PERSISTENCE_UNAVAILABLE"
        const val CONTINUATION_UNAVAILABLE = "CONTINUATION_UNAVAILABLE"
        const val PARENT_UNAVAILABLE = "PARENT_UNAVAILABLE"
        const val PRESET_UNAVAILABLE = "PRESET_UNAVAILABLE"
        const val CANCELLED = "CANCELLED"
        const val SUBAGENT_CONTROL_QUERY_UNAVAILABLE = "SUBAGENT_CONTROL_QUERY_UNAVAILABLE"
        const val SUBAGENT_CONTROL_PROJECTIONS_UNAVAILABLE = "SUBAGENT_CONTROL_PROJECTIONS_UNAVAILABLE"
    }
}
