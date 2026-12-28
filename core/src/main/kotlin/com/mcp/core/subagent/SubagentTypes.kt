package com.mcp.core.subagent

import com.mcp.core.session.SessionEvent
import kotlinx.serialization.json.JsonObject

/**
 * 子 Agent 接缝的**对外契约**（照抄 deepseek-harness
 * `packages/subagent/subagent/src/types.ts`）。
 *
 * 这一层只放消费者要碰的类型：请求、结果、能力位，以及 `subagent/start` /
 * `subagent/end` 两组可观察载荷。内部控制接口跟着它们的实现走
 * （生命周期观察者在 SubagentLifecycle，管理器宿主在 SubagentManager）——
 * 保持本文件是**发布面**，而不是「所有长得像类型的东西」。
 */

// ── 终态原因 ───────────────────────────────────────────────────────────────

/**
 * 子 Agent 跑完为什么停（照抄上游的 `SubagentStopReasonMap`）。
 *
 * **做成接口而不是枚举是上游的关键设计，别改回去**：它可扩展——后端能加变体，
 * 消费方对已知分支判断、其余走 default。加一个变体不该让所有 `when` 重新编译，
 * 漏掉的分支也不该静默把失败当成功。
 *
 * 已知取值与本仓的扩展：
 * - `completed` 正常做完
 * - `aborted` 被取消/中止
 * - `error` 模型或传输层失败
 * - `max-tokens` 撞 token 上限被截断
 * - `refusal` 子 Agent 拒绝执行
 * - `queue-timeout` **本仓扩展**：排队等并发槽位超时，不是它自己的问题
 * - `skipped` **本仓扩展**：压根没跑（如并行开关关闭）
 *
 * 三种对模型意义完全不同的情况在上游会被混成同一个 `error`，模型只能瞎猜；
 * 本仓的两个扩展同样是这个道理。
 */
interface SubagentStopReason {
    val wire: String

    companion object {
        val COMPLETED: SubagentStopReason = KnownStopReason("completed")
        val ABORTED: SubagentStopReason = KnownStopReason("aborted")
        val ERROR: SubagentStopReason = KnownStopReason("error")
        val MAX_TOKENS: SubagentStopReason = KnownStopReason("max-tokens")
        val REFUSAL: SubagentStopReason = KnownStopReason("refusal")

        /** 本仓扩展。 */
        val QUEUE_TIMEOUT: SubagentStopReason = KnownStopReason("queue-timeout")

        /** 本仓扩展。 */
        val SKIPPED: SubagentStopReason = KnownStopReason("skipped")

        /**
         * **本仓扩展**：空转超时 —— 连续 N 秒没有任何进展（无输出增量、无工具调用）被裁。
         *
         * 为什么必须独立一档：它既不是 error（没出错）、也不是 completed（没干完）。
         * 归 completed 会让主控以为活干完了；归 error 会让主控无脑重试同一件事。
         * 正确处置是「换个更小的任务重派」或「接手」——只有这一档能表达它。
         */
        val IDLE_TIMEOUT: SubagentStopReason = KnownStopReason("idle-timeout")

        /**
         * **本仓扩展**：轮数耗尽 —— 跑到 maxRounds 仍没收到 agent_complete。
         *
         * 与 [IDLE_TIMEOUT] 分开：前者是「活太大」，后者是「它卡住」。
         * 主控的处置不同（拆小重派 vs 查卡点），合并会让它只能瞎猜。
         */
        val MAX_ROUNDS: SubagentStopReason = KnownStopReason("max-rounds")

        /**
         * **本仓扩展**：队友停下来问人（`ask_parent`），没失败、也没做完。
         *
         * 为什么不能归进 completed：主控看到「已完成」就会把这件事划掉 ——
         * 而它其实在等一个回答。真机现场就是这样：队友问了「要我直接动手吗」，
         * 主控当成了收尾结论，自己把话题结掉，问题既没人答、也没进待办。
         * 也不能归 error：它什么都没错，重试只会再问一遍。
         */
        val AWAITING_DECISION: SubagentStopReason = KnownStopReason("awaiting-decision")

        private val BY_WIRE: Map<String, SubagentStopReason> =
            listOf(
                COMPLETED, ABORTED, ERROR, MAX_TOKENS, REFUSAL, QUEUE_TIMEOUT, SKIPPED,
                AWAITING_DECISION, IDLE_TIMEOUT, MAX_ROUNDS,
            )
                .associateBy { it.wire }

        /** 按 wire 取已知取值；不认识返回 null——**不猜**（AGENTS.md §1.5）。 */
        fun ofWire(wire: String?): SubagentStopReason? = wire?.let { BY_WIRE[it] }
    }
}

/** 内置的七种终态。 */
data class KnownStopReason(override val wire: String) : SubagentStopReason

// ── 能力位 ─────────────────────────────────────────────────────────────────

/**
 * 后端在**启动时**支持的选项（照抄上游 `SubagentCapabilities`）。
 *
 * 存在的唯一意义是让管理器**在任何子 Agent 被创建之前**就把不支持的请求拒掉：
 * 先接受再忽略，等于让模型拿到一个「参数写了但没生效」的结果，
 * 失败原因会被归因到别处。
 */
data class SubagentCapabilities(
    /** 支持为子 Agent 指定模型 / token 上限等路由选项。 */
    val agentOptions: Boolean = false,
    /** 支持独立于父级组合地选预设。 */
    val agentPreset: Boolean = false,
    /** 支持要求结构化输出。 */
    val outputSchema: Boolean = false,
    /** 接受 maxDepth 上限约束。 */
    val depthLimit: Boolean = false,
) {
    companion object {
        /** 外部后端的默认能力位：四项皆否（照抄上游 `NO_START_CAPABILITIES`）。 */
        val NONE = SubagentCapabilities()
    }
}

// ── 请求 ───────────────────────────────────────────────────────────────────

/**
 * 委派给后端的任务与可选能力（照抄上游 `SubagentStartRequest`）。
 *
 * 与上游的差异（见溯源表 §6）：上游的 `parent` 是活的 Agent 对象，
 * 本仓换成 [parentSessionId] + [parentDepth]——接缝不该持有宿主 Agent 实例，
 * 而这两个值正是「继承上下文」与「深度预算」真正需要的东西。
 */
data class SubagentStartRequest(
    /** 子 Agent 的起始目录（绝对路径）；null = 继承父级当前目录。 */
    val cwd: String? = null,
    /** 独立预设 id；null = 加入父级当前代际。 */
    val agentPreset: String? = null,
    /** 可选短标签，随会话落盘。 */
    val label: String? = null,
    /** 作为子 Agent 首条 user 消息投递的内容。 */
    val prompt: String,
    /** 委派方会话 id。 */
    val parentSessionId: String,
    /** 委派方当前深度。 */
    val parentDepth: Int = 0,
    /** 子 Agent 的 LLM 路由覆盖。 */
    val agentOptions: ChildAgentOptions? = null,
    /** 对象根的 JSON Schema；成功时子 Agent 回传匹配的值作为 [SubagentResult.structured]。 */
    val outputSchema: JsonObject? = null,
    /** 本次启动的绝对深度上限；算出的深度必须 ≤ 它。 */
    /**
     * **只读计划模式**：子 Agent 只能探索并提出方案，不能改任何东西。
     *
     * 为什么需要它：现在派活立刻开干，方向错了要改一堆文件才发现，回滚很痛。
     * 计划模式把「想清楚」和「动手」分成两步：先让它只读地调研并出一份方案，
     * 主控看过再决定要不要真的执行。
     *
     * 实现上是**两道闸**：工具面里剔掉所有写类工具，派发层再拦一次。
     * 只靠工具面不够：PTC 下子 Agent 走 run_code，程序内部照样能调 tools.write_file。
     */
    val planOnly: Boolean = false,
    val maxDepth: Int? = null,
)

/** 启动前已把目录定成绝对路径的请求（照抄上游 `ResolvedSubagentStartRequest`）。 */
data class ResolvedSubagentStartRequest(
    val base: SubagentStartRequest,
    /** 从父级或显式请求里取到的绝对目录。 */
    val cwd: String,
)

/** 子 Agent 的 LLM 路由覆盖（上游 AgentOptions 在本仓需要的子集）。 */
data class ChildAgentOptions(
    val provider: String? = null,
    val model: String? = null,
    /** 思考强度。**跟着模型走**：换模型时不继承（见 ChildAgent.resolveChildAgentOptions）。 */
    val reasoningEffort: String? = null,
    val maxTokens: Int? = null,
)

/**
 * 「可续接」子 Agent 的**第一次**激活时，管理器向 provider 要的东西。
 *
 * 管理器已经预留好了持久身份，之后的一切都归它管，所以这个请求**只带「全新子 Agent」
 * 与「铺过父历史」之间的区别**。
 */
data class ContinuableCreateRequest(
    /** 启动前定好的绝对目录。 */
    val cwd: String,
    /** 预留好的持久子会话 id，仅供 provider 诊断用。 */
    val sessionId: String,
    /** 委派方会话 id——要铺历史的 provider 从这里读。 */
    val parentSessionId: String,
    /** 委派方当前深度。 */
    val parentDepth: Int,
)

/**
 * provider 对一次「可续接」子 Agent 创建的**贡献**。
 *
 * 这是**数据，不是能力**（照抄上游的关键约束，务必守住）：它不携带 Agent、句柄、
 * 提示投递、结果、释放或恢复操作——因为创建之后整个生命周期归管理器所有。
 * 一旦 provider 能自己持有这些，它就能绕开管理器对深度、权限与结算的所有判断。
 */
data class ContinuableCreateSpec(
    /**
     * 要铺进子会话的父级「已完成轮次」前缀；null = 全新子 Agent。
     * 契约与 fork 种子相同：从 seq 0 起连续、无损 JSON、已配平。
     */
    val seed: List<SessionEvent>? = null,
)

// ── 结果 ───────────────────────────────────────────────────────────────────

/**
 * 子 Agent 的终态（照抄上游 `SubagentResult` 的四个字段，**一个不改**）。
 *
 * ⚠️ 上游在这四个字段之外**没有任何遥测**——token、工具调用数、耗时、轮次全都没有，
 * 主控无法据此判断「这次委派花了多少」。本仓的遥测走 [telemetry] 这个**扩展字段**，
 * 不动这四个，免得把两边的形状搅在一起。
 */
data class SubagentResult(
    /**
     * 子 Agent 的最终输出：**最后一条非空 assistant 消息**的内容；
     * 没有非空消息时退化为累计的正文流；都没有则为空串。
     *
     * 选它的规则是单一事实源（[AssistantOutput]），与 `subagent/end` 携带的
     * 最后一条消息同源——两处必须一致。
     */
    val output: String,
    /** 请求了 [SubagentStartRequest.outputSchema] 且成功满足时的结构化结果。 */
    val structured: JsonObject? = null,
    /** 后端自撰的失败细节；不含工具入参、文件内容、环境变量、凭据、原始协议载荷。 */
    val diagnostic: String? = null,
    /** 为什么停。非 `completed` 意味着 [output] 可能是半截的。 */
    val stopReason: SubagentStopReason,
    /** **本仓扩展**：结构化遥测。 */
    val telemetry: SubagentTelemetry? = null,
)

/**
 * 本仓扩展：每次委派的量化遥测。
 *
 * 为什么值得单独一个字段而不是塞进 `diagnostic`：诊断文本是给人看的自由文本，
 * 模型无法从里面解析出数字。而这些数必须**逐项省略而不是补 0**——
 * usage 没返回就写 0，等于告诉主控「这次委派几乎没花钱」，结论正好反过来。
 */
data class SubagentTelemetry(
    val rounds: Int = 0,
    val toolUseCount: Int = 0,
    val durationMs: Long = -1L,
    /** -1 = 上游没返回 usage（未知），不是 0。 */
    val totalTokens: Long = -1L,
)

// ── 后端 ───────────────────────────────────────────────────────────────────

/**
 * 后端执行句柄，由激活注册表直接持有（照抄上游 `SubagentRun`）。
 *
 * **result 在发布之后永不因子 Agent 级失败而 reject**：模型/传输失败一律解析成
 * `stopReason = error`，让消费方映射成工具错误结果。只有接缝表达不了的
 * 基础设施故障才 reject。这一条消掉了整整一类「某个后端忘了处理失败」的 bug。
 */
interface SubagentRun {
    /** 后端铸的 id，在本运行时跨父级、后端与本地会话唯一。 */
    val id: String

    /** 子 Agent 结算后的终态结果。子级失败不抛异常（见上）。 */
    suspend fun result(): SubagentResult

    /** 取消剩余工作、等子 Agent 静止、释放资源。幂等。 */
    suspend fun dispose()
}

/**
 * 一条注册的后端通道（照抄上游 `SubagentProvider`）。
 *
 * **方法的有无就是能力本身**：实现了 [prepareContinuable] 的是本地（可续接）后端，
 * 只实现 [start] 的是外部一次性后端——后者再发消息一律拒绝
 * （`NOT_CONTINUABLE`）。这条规则比任何显式标志都难写错。
 */
interface SubagentProvider {
    /** 注册表里的唯一名字（如 `spawn` / `fork` / `proot`）。 */
    val name: String

    /** 启动时支持的能力位。 */
    val capabilities: SubagentCapabilities

    /**
     * 子 Agent 是否看得见父级的已完成轮次。
     *
     * **只是描述，不是被校验的启动能力**：模型可见的工具文案据此如实措辞。
     * 它不表示任何工具注册、注入服务或权限继承。
     */
    val inheritsParentContext: Boolean

    /** 提供方自有的静态路由默认值；要求 [SubagentCapabilities.agentOptions]。 */
    val agentRouteDefaults: ChildAgentOptions? get() = null

    /** 建立一次**外部**执行。能力位已在上游校验过。 */
    suspend fun start(request: ResolvedSubagentStartRequest): SubagentRun =
        throw SubagentError(
            "子 Agent 后端 '" + name + "' 没有实现 start()，不能作为外部后端使用",
            SubagentError.UNSUPPORTED_CAPABILITY,
        )

}

/**
 * 本地（可续接）后端：实现了它就意味着这个后端能接受后续消息。
 *
 * **为什么用接口而不是「方法有没有实现」来判定**：上游靠方法存在性分流，
 * Kotlin 里接口带默认实现就区分不出来，反射又脆。拆成两个接口后，
 * 判据变成 `provider is LocalSubagentProvider` ——结构性的，写不错。
 *
 * 语义完全照抄上游：本地后端只能返回**数据**（[ContinuableCreateSpec]），
 * 创建之后的身份、组合、投递、恢复、释放全归管理器。
 */
interface LocalSubagentProvider : SubagentProvider {
    /** 产出一次本地子 Agent 的创建数据。 */
    suspend fun prepareContinuable(request: ContinuableCreateRequest): ContinuableCreateSpec
}

// ── 可观察载荷 ─────────────────────────────────────────────────────────────

/** 一次已发布运行的标识身份，由 `subagent/start` 携带。 */
data class SubagentRunInfo(
    /** 与配对的终态事件共享的唯一身份。 */
    val runId: String,
    /** 子 Agent 创建时记录的后端名；**后端注销后仍然保留**。 */
    val provider: String,
    /** 子 Agent 的会话 id。 */
    val id: String,
    /** 本次激活是否持有本地 Agent，发布时定死。 */
    val local: Boolean,
)

/** 结算后的结果身份，由 `subagent/end` 携带，按 [SubagentRunInfo.runId] 与 start 配对。 */
data class SubagentRunEndInfo(
    val runId: String,
    val provider: String,
    val id: String,
    val local: Boolean,
    val stopReason: SubagentStopReason,
    /** 子 Agent 的最终 assistant 输出；选取规则与 [SubagentResult.output] 相同。 */
    val lastAssistantMessage: String? = null,
    /** 本仓扩展：量化遥测。 */
    val telemetry: SubagentTelemetry? = null,
)

/**
 * 一次 `interrupt` 请求被准许时依据的权限。
 *
 * `USER` 带的是人类客户端出示的**持久父会话地址**；
 * `ANCESTOR` 带的是调用方的会话 id，其血缘必须包含目标。
 */
sealed interface SubagentInterruptAuthority {
    data class User(val parentSessionId: String) : SubagentInterruptAuthority
    data class Ancestor(val agentSessionId: String) : SubagentInterruptAuthority
}

/**
 * 结果投递策略（照抄上游 `delivery`）。
 *
 * `PARENT` = 结算时通知模型；`CALLER` = 只把结果返回给调用方。
 * 本地子 Agent **总是**进父会话目录。
 */
enum class SubagentDelivery { PARENT, CALLER }

/** 一次受管的子 Agent 执行及其投递策略。 */
data class SubagentActivationSpec(
    /** 要用的后端名。 */
    val provider: String,
    /** 随目录留存的短标签。 */
    val label: String,
    /** 本地子 Agent 可预留的固定身份；外部后端自己铸 id。 */
    val childId: String? = null,
    /** 任务与后端支持的执行选项。 */
    val request: SubagentStartRequest,
    /** 投递策略。 */
    val delivery: SubagentDelivery,
)

/** 一次受管的执行；释放只作用于这次激活，绝不波及后续的恢复。 */
interface SubagentActivation {
    /** 子 Agent 的稳定身份。 */
    val childId: String

    /** 被接受的那条 inbox 消息 id（后端有本地 inbox 时）。 */
    val messageId: String?

    /** 释放后结算的执行结果。 */
    suspend fun result(): SubagentResult

    /** 停掉并释放这次激活及其拥有的后代。 */
    suspend fun dispose()
}
