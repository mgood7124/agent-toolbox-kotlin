package com.mcp.core.subagent

import com.mcp.core.session.SessionHeader

/**
 * 委派深度（照抄 deepseek-harness `packages/subagent/subagent/src/depth.ts`）。
 *
 * 取 `max(会话头里的 delegationDepth, 运行时选项)` 而不是任选其一：
 * 恢复出来的子 Agent 带着**全新的运行时选项**进来，若从运行时那个 0 起数，
 * 它会以顶层身份去委派——深度上限直接被绕过。落盘值是**单调下限**，不是快照。
 *
 * 与上游的差别：上游校验 `Number.isSafeInteger`（2^53）并显式拒绝 `-0`；
 * Kotlin 的 [Int] 本身就窄得多，这两条检查退化为「必须 ≥ 0」。
 */
object SubagentDepth {

    /** 默认上限 1：主控可委派子 Agent，子 Agent 不能再委派。 */
    const val DEFAULT_MAX_DEPTH = 1

    /** 设置页允许的上限。本项目跑在手机内存里，再深的递归没有意义。 */
    const val MAX_ALLOWED_DEPTH = 4

    /**
     * 当前执行者的委派深度。
     *
     * @param header 子会话头；主会话为 null
     * @param runtime 运行时选项里带的深度；null = 未知
     */
    fun delegationDepthOf(header: SessionHeader?, runtime: Int?): Int {
        runtime?.let { assertSubagentMaxDepth(it) }
        val persisted = header?.delegationDepth ?: 0
        return maxOf(persisted, runtime ?: 0)
    }

    /** 深度必须是非负整数。 */
    fun assertSubagentMaxDepth(depth: Int) {
        if (depth < 0) {
            throw SubagentError(
                "委派深度必须是非负整数，收到 " + depth,
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        }
    }

    /**
     * 子 Agent 的深度 = 父深度 + 1，并检查是否越界。
     *
     * @throws SubagentDepthError 超过 [maxDepth]（null = 无上限）
     */
    fun resolveChildDepth(parentDepth: Int, maxDepth: Int?): Int {
        val childDepth = parentDepth + 1
        if (childDepth < 0) {
            throw SubagentError("委派深度溢出", SubagentError.UNSUPPORTED_CAPABILITY)
        }
        if (maxDepth != null && childDepth > maxDepth) {
            throw SubagentDepthError(childDepth, maxDepth)
        }
        return childDepth
    }

    /** 还剩几层可委派。 */
    fun remaining(depth: Int, maxDepth: Int): Int = (maxDepth - depth).coerceAtLeast(0)

    /**
     * 注入给模型的深度提示。
     *
     * 与上游的一处**刻意差别**：上游只在**到顶时**才发这条文本，本仓每轮都发。
     * 理由是上游把上限设成只到顶才可见，而我们在设置页把上限开放到 0..4，
     * 模型有权知道还剩几层——「工具凭空消失」与「这一刻不该用」对它没有区别。
     */
    fun hint(depth: Int, maxDepth: Int): String = buildString {
        append("Delegate a sub-agent. Delegation depth: current ").append(depth)
        append(", maximum ").append(maxDepth)
        append(", remaining levels ").append(remaining(depth, maxDepth)).append('.')
        if (depth >= maxDepth) {
            append(" Do not call 「subagent」 at this depth; carry out the work directly.")
        }
    }
}

/** 深度越界。单独一个类型：调用方要能只接这一种，别把别的异常一起吞。 */
class SubagentDepthError(val attemptedDepth: Int, val maxDepth: Int) : SubagentError(
    "委派深度 " + attemptedDepth + " 超过上限 " + maxDepth,
    SubagentError.UNSUPPORTED_CAPABILITY,
)
