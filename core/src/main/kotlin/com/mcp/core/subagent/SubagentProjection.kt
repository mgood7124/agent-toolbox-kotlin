package com.mcp.core.subagent

import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.SessionHeader
import com.mcp.core.session.SessionProjection

/**
 * 子 Agent 身份投影（照抄 deepseek-harness
 * `packages/subagent/subagent/src/projection.ts` 的 identity 部分）。
 *
 * 目录记的是「父会话怎么称呼它」，这里记的是**子会话自己怎么说**——
 * 两者交叉验证：目录可能被 fork 继承污染，子会话自己的描述符不会。
 *
 * 损坏时的行为照抄上游：**折成「没有有效描述符」，绝不抛**。
 * 一个损坏的子 Agent 不该让整个投影表读不出来，那会让所有其他子 Agent 也跟着不可见。
 */
data class SubagentIdentity(
    val mode: SubagentMode,
    val label: String?,
    /** 取自哪条事件——必须来自子会话**自己**的后缀。 */
    val seq: Long,
)

/**
 * 投影状态：用一个包装类型承载「可能没有有效描述符」。
 *
 * 照抄上游用 `null` 当哨兵（而不是 `undefined`）的用意：**`null` 能活过
 * JSON 序列化**，消费方拿到它会替换掉旧身份，而 `undefined` 会让旧值留在原地。
 * 用包装类而不是放开泛型上界，是为了让这个哨兵显式到类型上。
 */
data class SubagentIdentityState(val identity: SubagentIdentity? = null)

object SubagentIdentityProjection : SessionProjection<SubagentIdentityState> {

    const val KEY = "subagent"
    const val STATE_VERSION = 2

    override val key = KEY
    override val stateVersion = STATE_VERSION

    override fun init(header: SessionHeader, inheritedEventCount: Long) = SubagentIdentityState(null)

    override fun caresAbout(event: SessionEvent) = event.type == SessionEventTypes.SUBAGENT_DESCRIPTOR

    override fun apply(state: SubagentIdentityState, event: SessionEvent): SubagentIdentityState {
        if (event.type != SessionEventTypes.SUBAGENT_DESCRIPTOR) return state
        // 损坏 → 折成「没有有效描述符」，**绝不抛**：一个坏子 Agent 不该让
        // 整张投影表读不出来，那会让其他子 Agent 也跟着不可见。
        val descriptor = runCatching { parseSubagentDescriptor(event.data) }.getOrNull()
            ?: return SubagentIdentityState(null)
        return SubagentIdentityState(SubagentIdentity(descriptor.mode, descriptor.label, event.seq))
    }
}

/**
 * 子 Agent 计时投影（照抄上游 `subagentTimingProjection`）。
 *
 * UI 要回答的是「它跑了多久 / 现在还在跑吗」，而这不该由日志重放得出——
 * 累计耗时是**读时**算出来的，不是写时记的。
 *
 * 每条 descriptor 都会**清零**累计值：fork 会把父会话的描述符重放一遍，
 * 不清零就会把祖先的耗时算到自己头上。
 */
data class SubagentTiming(
    /** 已结算轮次的累计毫秒。 */
    val settledMs: Long = 0,
    /** 正在跑的那一段（起点；终点要等结算）。 */
    val activeSince: Long? = null,
    val activeThrough: Long? = null,
    val lastTurnCompleted: Boolean? = null,
)

object SubagentTimingProjection : SessionProjection<SubagentTiming> {

    const val KEY = "subagentTiming"
    const val STATE_VERSION = 3

    override val key = KEY
    override val stateVersion = STATE_VERSION

    override fun init(header: SessionHeader, inheritedEventCount: Long) = SubagentTiming()

    override fun caresAbout(event: SessionEvent) =
        event.type in SessionEventTypes.BOUNDARY_TYPES ||
            event.type == SessionEventTypes.SUBAGENT_DESCRIPTOR

    override fun apply(state: SubagentTiming, event: SessionEvent): SubagentTiming = when (event.type) {
        // 描述符 = 这个子会话自己的起点，之前累计的一切（包括 fork 重放的）作废。
        SessionEventTypes.SUBAGENT_DESCRIPTOR -> SubagentTiming()
        SessionEventTypes.TURN_START -> state.copy(activeSince = event.time)
        SessionEventTypes.TURN_END -> state.copy(
            settledMs = state.settledMs + maxOf(
                0L,
                event.time - (state.activeSince ?: event.time),
            ),
            activeSince = null,
            activeThrough = event.time,
            lastTurnCompleted = turnEndCompleted(event),
        )
        else -> state
    }

    private fun turnEndCompleted(event: SessionEvent): Boolean? {
        val data = event.data
        val reason = data["reason"] as? kotlinx.serialization.json.JsonObject ?: return null
        val kind = (reason["kind"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return null
        return kind == "completed"
    }
}
