package com.mcp.composition

import com.mcp.core.subagent.SubagentRuntime
import java.lang.ref.WeakReference

/**
 * 运行时里 [SubagentRuntime] 的进程级句柄。
 *
 * 为什么要有它：子 Agent 面板是原生 Fragment，它要看「谁在跑」必须问运行时；
 * 而运行时是组合根在启动时装配的（AGENTS.md §1.3 依赖方向靠注入反转）。
 * 用弱引用：运行时的生命周期由组合根决定，不该反过来被界面拖住。
 */
object SubagentRegistry {
    private var ref: WeakReference<SubagentRuntime>? = null

    fun bind(runtime: SubagentRuntime) {
        ref = WeakReference(runtime)
    }

    /** 未装配时返回 null（界面据此显示空态，而不是崩在 NPE 上）。 */
    fun runtimeOrNull(): SubagentRuntime? = ref?.get()
}
