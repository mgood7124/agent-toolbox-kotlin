package com.mcp.core.subagent

import kotlinx.serialization.json.JsonObject

/**
 * 子 Agent 的组合、路由与权限继承（照抄 deepseek-harness
 * packages/subagent/subagent/src/child-agent.ts）。
 *
 * 全部是**纯函数**：给定父级的状态，算出子 Agent 该拿到什么。
 * 之所以拆成纯函数，是因为这些判断每一处都牵涉「为什么」——
 * 放进一个大函数里，那些理由活不过下一次改动。
 */
object ChildAgent {

    /**
     * 算出子 Agent 的 LLM 路由。
     *
     * 三层叠加（低 → 高）：
     * 1. [SubagentProvider.agentRouteDefaults] ——提供方自带的静态路由；
     * 2. 父级当前的路由 ——子 Agent 默认继承；
     * 3. 本次请求的覆盖 ——模型显式指定的。
     *
     * **换路由时清掉继承来的 effort**（照抄上游）：effort 是挂在特定模型上的旋钮，
     * 带着上一个模型的 effort 去调新模型，要么被上游拒，要么静默按默认值跑——
     * 两种都比「让新模型用自己的默认」更糟。
     */
    fun resolveChildAgentOptions(
        parent: ChildAgentOptions,
        requested: ChildAgentOptions?,
        routeDefaults: ChildAgentOptions?,
    ): ChildAgentOptions {
        val provider = requested?.provider ?: routeDefaults?.provider ?: parent.provider
        val model = requested?.model ?: routeDefaults?.model ?: parent.model
        val routeChanged = requested?.provider != null && requested.provider != parent.provider
        return ChildAgentOptions(
            provider = provider,
            model = model,
            // 换路由且没有显式指定 effort 时，清掉继承来的那个，让新模型用自己的默认。
            reasoningEffort = when {
                requested?.reasoningEffort != null -> requested.reasoningEffort
                routeChanged -> null
                else -> parent.reasoningEffort
            },
            maxTokens = requested?.maxTokens ?: parent.maxTokens,
        )
    }

    /**
     * 委派时被钉住的权限覆盖（照抄上游 `captureDelegatedPolicyOverrides`）。
     *
     * 关键点：**在第一次 await 之前同步捕获**，然后写进**子会话自己的日志**。
     * 冷恢复重放这些事件，**不再回头读父会话**——父会话那时的设置可能早就变了，
     * 按新设置恢复一个旧子 Agent，等于给了它当初没有的权限。
     */
    data class DelegatedPolicy(
        /** 只有父级处在 auto / danger-full-access 时才继承。 */
        val permissionPreset: String? = null,
        /** 只继承父会话的显式覆盖，绝不继承部署默认值。 */
        val sandboxOverride: String? = null,
        /** 委派出去的子 Agent 一律 `never`——没人能在委派过程中弹窗批准。 */
        val approvalPolicy: String = "never",
    )

    fun captureDelegatedPolicy(
        parentPermission: String?,
        parentSandboxOverride: String?,
        hasApprovalService: Boolean,
    ): DelegatedPolicy = DelegatedPolicy(
        permissionPreset = parentPermission
            ?.takeIf { it == "auto" || it == "danger-full-access" },
        sandboxOverride = parentSandboxOverride,
        approvalPolicy = if (hasApprovalService) "never" else "none",
    )

    /**
     * 注入给子 Agent 的委派范围声明（照抄上游 `SUBAGENT_DELEGATION_CONTEXT`）。
     *
     * 写成**运行时上下文**而不是系统提示词的一段：部署提示词因此保持统一，
     * 前缀缓存不受影响，而这句话每个子 Agent 都会看到。
     */
    const val DELEGATION_SCOPE_CONTEXT =
        "你是一个被委派的子 Agent：你的权限范围在启动时就已固定，不能从本会话内部放宽——" +
            "需要审批的操作会被直接拒绝。当任务需要超出该范围时，不要反复重试那个被拒的操作；" +
            "在回复里说明这个限制，好让委派方去处理。"
}

/**
 * 包内标记（照抄 deepseek-harness
 * packages/subagent/subagent/src/internal.ts）。
 *
 * 上游用它标记「相邻 Agent 的标准 send_message 工具」，
 * 好让管理器决定要不要给子 Agent 追加「先把结果发回去」的说明。
 * 标记必须是**对象身份**而不是字符串——同名工具可能完全是另一回事。
 */
object SubagentInternal {
    /** 相邻 Agent 消息工具的标记；由工具注册方持有那个唯一实例。 */
    val ADJACENT_AGENT_SEND_MESSAGE: Any = Any()

    /** 这个工具定义是不是相邻 Agent 的标准消息工具。 */
    fun isAdjacentAgentSendMessage(toolId: Any?): Boolean = toolId === ADJACENT_AGENT_SEND_MESSAGE
}

/** 一个对象根的输出 schema 是否合规（照抄 `assertObjectJsonSchema`）。 */
fun assertObjectJsonSchema(schema: JsonObject) {
    ChildRouteCheck.assertObjectJsonSchema(schema)
}
