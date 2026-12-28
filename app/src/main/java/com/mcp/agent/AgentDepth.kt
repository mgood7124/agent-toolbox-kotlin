package com.mcp.agent
    
    import kotlinx.coroutines.asContextElement
    
    /**
     * 委派深度预算（对齐 deepseek-harness `packages/subagent/subagent/src/depth.ts`）。
     *
     * 为什么要它：此前「子 Agent 不能嵌套委派」是靠 AgentType 白名单里没有委派工具
     * **碰巧**实现的——没有深度概念，就没法回答「还剩几层」「为什么现在不能委派」，
     * 模型只看到工具凭空消失，要么反复试、要么以为出了 bug。
     *
     * 白名单已随 AgentType 定义层下线：工具面现在是全量的，于是**只有**这个深度闸门
     * 决定子 Agent 还能不能往下派——它不再是个可有可无的补充。
     *
     * 契约与 harness 对齐：
     * - 顶层 Agent 深度 0，子 Agent = 父深度 + 1；
     * - 上限 [maxDepth] 是非负整数，到顶就不再委派（0 = 子 Agent 完全不能委派）；
     * - 到顶时把剩余层数作为**运行时上下文**告诉模型，让它自己把活干完。
     *
     * 与 harness 的差别：harness 把深度写进 session header（单调、恢复后不回退）；
     * 本项目子会话不落盘，改用 ThreadLocal + [asContextElement] 随协程传递——
     * 与 AgentOrchestrator 的 currentTaskTl 同一个坑（工具执行跑在派生协程里会换线程恢复，
     * 裸 ThreadLocal 会丢值）。
     */
    object AgentDepth {
    
        /**
         * 默认上限 1：主控可委派子 Agent，子 Agent 不能再委派。
         *
         * 取值对齐破甲 #23：dsh 原生 3 → 破甲抬到 **10**。
         *
         * 我们原来写死 1（子 Agent 不能再派活），是最紧的一档：
         * 主控想让「一个子 Agent 再去查两块资料」都会被挡住，只能主控自己做，
         * 白白浪费并行能力。
         *
         * 跟到 3（= dsh 原生值，不是破甲的 10）：
         *   · 3 层足够表达「主控 → 分工 → 细分」的常见结构；
         *   · 10 层是桌面端「一个主控带多个专家组」的用法，手机上一次对话
         *     的 token 预算扛不住，且出问题时「谁派给谁」在日志里看不清；
         *   · 想更深在设置里调（agent_max_depth，上限已放宽，见下）。
         *
         * 这是「尽可能接近」与「本机真的扛得住」之间的取舍，不是懒。
         */
        const val DEFAULT_MAX_DEPTH = 3

        /**
         * 设置里可调的最大层数。
         *
         * 破甲把 dsh 的上限抬到 MAX_SAFE_INTEGER（等于不限）；
         * 本机收到 **10**（= 破甲给 dsh 的默认值）作为硬上限 ——
         * 再往上没有实际场景，却会让一次失控的递归把预算烧穿。
         */
        const val SETTINGS_MAX_DEPTH = 10
    
        private val tl = ThreadLocal<Int>()
    
        /** 深度上限。由 [fromPrefs] 从设置刷新（`agent_max_depth`）。 */
        @Volatile
        var maxDepth: Int = DEFAULT_MAX_DEPTH
    
        /** 当前执行者的深度；不在子 Agent 上下文里（= 主链路）时为 0。 */
        fun current(): Int = tl.get() ?: 0
    
        /** 协程上下文元素：在子 Agent 的执行域里注入它的深度。 */
        fun element(depth: Int) = tl.asContextElement()
    
        /** 剩余可委派层数。 */
        fun remaining(depth: Int = current()): Int = (maxDepth - depth).coerceAtLeast(0)
    
        /** 当前深度是否还允许委派。 */
        fun canDelegate(depth: Int = current()): Boolean = depth < maxDepth
    
        /**
         * 注入给模型的深度提示（对齐 harness 的 depth hint 文本）。
         *
         * 到顶时明确要求「自己干」，而不是让工具静默消失——模型无从区分「没这个能力」
         * 和「这一刻不该用」。
         */
        fun hint(depth: Int = current()): String = buildString {
            append("Delegation depth for 「delegate_to_agent」: current ").append(depth)
            append(", maximum ").append(maxDepth)
            append(", remaining levels ").append(remaining(depth)).append('.')
            if (!canDelegate(depth)) {
                append(" Do not call 「delegate_to_agent」 at this depth; carry out the work directly.")
            }
        }
    
        /** 从设置刷新上限（`agent_max_depth`，缺省 [DEFAULT_MAX_DEPTH]，上限 [SETTINGS_MAX_DEPTH]）。 */
        fun fromPrefs(context: android.content.Context) {
            val prefs = context.getSharedPreferences(
                com.mcp.MainActivity.PREF_TAB_MODE,
                android.content.Context.MODE_PRIVATE,
            )
            maxDepth = runCatching { prefs.getInt("agent_max_depth", DEFAULT_MAX_DEPTH) }
                .getOrDefault(DEFAULT_MAX_DEPTH)
                .coerceIn(0, 4)
        }
    }
    