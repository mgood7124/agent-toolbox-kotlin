package com.mcp.core.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 会话日志的**信封**（照抄 deepseek-harness `packages/core/session`）。
 *
 * 为什么是「信封 + data」而不是每个事件一个类：子 Agent 会话要落盘的是**结构化事实**
 * （descriptor / catalog / inbox），而模型对话本身另有既有的 [com.mcp.core.chat.ChatMessage]
 * 形状。信封让两者共用一条 append-only 日志、同一套 seq/时间戳/续读规则，
 * 又不必把 ChatMessage 硬塞进子 Agent 专属的 schema 里。
 *
 * 契约（与上游一致，勿改）：
 * - `seq` 从 0 连续递增且**等于它在日志中的行位置**——前缀切片因此天然是一个合法的
 *   可接管种子（fork 的 inheritedEventCount 就靠这条成立）；
 * - `ignorable` 是**唯一的向前兼容逃生门**：类型不在 [KNOWN_SESSION_EVENT_TYPES]
 *   里的事件，除非自己带 `ignorable=true`，否则读路径拒收整篇日志。
 *
 * 为什么这么严：静默跳过一条必需事件会**重建出一个错的会话**，比读不出来糟得多。
 * 而「未知事件」多半来自更新的 harness——用 `ignorable` 让调用方自己声明
 * 「少这条也能解释」，把分类权交给写方而不是读方。
 */
@Serializable
data class SessionEvent(
    /** 事件类型；取值见 [SessionEventTypes]。 */
    val type: String,
    /** 0 起连续递增；必须等于日志中的行下标。 */
    val seq: Long,
    /** epoch millis。 */
    val time: Long = 0,
    /** 事件载荷。按 `type` 用对应的 @Serializable 模型解码（见 SubagentEventCodec）。 */
    val data: JsonObject = JsonObject(emptyMap()),
    /**
     * 写方声明「读方不认识这条也能安全跳过」。
     * 见 [KNOWN_SESSION_EVENT_TYPES]：不在封闭表里且此位为 false 的事件会让整篇日志读不出来。
     */
    val ignorable: Boolean = false,
    /**
     * 是否进入模型可见上下文（上游 `surfaceOp`）。
     *
     * null = **纯日志事件**，永不进模型历史、压缩后仍然存在。
     * descriptor / catalog / inbox 事件必须是 null——它们是运行时事实，
     * 不是对话；混进历史会把「谁起过什么子 Agent」喂给模型当上下文。
     */
    val surfaceOp: String? = null,
)

/** 会话日志首行：不可变身份与格式版本。 */
@Serializable
data class SessionHeader(
    val id: String,
    val createdAt: Long,
    /** 格式版本。读方遇到不认识的版本一律拒绝解释，不猜。 */
    val version: Int = SESSION_HEADER_VERSION,
    /** 父会话 id；子 Agent 会话必填，主会话为 null。 */
    val parentSession: String? = null,
    /**
     * `"subagent"` 或 null。
     *
     * **归档准入（ArchiveAdmission）靠它区分「依赖」与「fork」**：fork 也带 parentSession，
     * 但它是独立会话、不会拖住源会话——只认 origin 就能把两者分开。
     */
    val origin: String? = null,
    /**
     * 委派深度；顶层为 0。
     *
     * 取 max(header, 运行时值)：续跑一个已恢复的子 Agent 时，它带着**全新的运行时选项**
     * 进来，从 0 数会让它以顶层身份去委派。落盘值是单调下限，不是快照。
     */
    val delegationDepth: Int = 0,
    /** 子 Agent 的起始工作目录。 */
    val cwd: String? = null,
    /** 是否由 fork 种子铺过历史。 */
    val isSeeded: Boolean = false,
    /** 从父会话继承的事件条数；自己的事件从这条线之后开始。 */
    val inheritedEventCount: Long = 0,
    /** 独立选择的 agent 预设 id；null = 跟随父级当前代际。 */
    val agentPreset: String? = null,
)

/** 会话头格式版本。 */
const val SESSION_HEADER_VERSION = 1

/**
 * 子 Agent 会话用到的事件类型常量。
 *
 * 上游有 60 多个（整个 harness 的词汇表），这里只留子 Agent 链路会写的那些——
 * **封闭表按我们实际会写什么定义**，不照抄全集：多登记用不到的类型等于给
 * 「读不懂就跳过」开了后门，那正是 [KNOWN_SESSION_EVENT_TYPES] 要堵的洞。
 */
object SessionEventTypes {
    const val TURN_START = "turn/start"
    const val TURN_END = "turn/end"
    const val ASSISTANT_MESSAGE = "assistant/message"
    const val TOOL_CALL = "tool/call"
    const val TOOL_RESULT = "tool/result"
    const val USER_MESSAGE = "user/message"
    const val AGENT_INBOX_SPLICED = "agent/inbox/spliced"
    const val SUBAGENT_DESCRIPTOR = "subagent/descriptor"
    const val SUBAGENT_PROVIDER = "subagent/provider"
    // 下面三个本仓不写（无实现），但**必须留在已知表里**：
    // 已知表是「读不懂就拒绝整篇」的守卫，删一项 = 对含它的旧日志失去容忍度。
    // 它们一行常量零成本，留着只会让读路径更宽容。
    const val SUBAGENT_CATALOG = "subagent/catalog"
    const val MODEL_SELECTION_POLICY = "subagent/model-selection-policy"
    const val SESSION_END = "session/end"

    /** 推进 turn/step 边界游标的事件（照抄上游 openTurnClosers 的判定集）。 */
    val BOUNDARY_TYPES: Set<String> = setOf(TURN_START, TURN_END)
}
