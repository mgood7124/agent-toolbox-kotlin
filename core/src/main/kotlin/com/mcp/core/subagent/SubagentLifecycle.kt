package com.mcp.core.subagent

import com.mcp.core.session.SessionCodec
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.TurnEndData
import java.util.UUID

/**
 * 一次激活驻留期的生命周期事件发布（照抄 deepseek-harness
 * packages/subagent/subagent/src/lifecycle.ts）。
 *
 * 三条边：`subagent/start` / `subagent/end` / `subagent/provider-removed`。
 * start 与 end **成对**，按 `runId` 配对。
 */

/** 发布一条生命周期边。 */
interface SubagentLifecycleEmitter {
    /** 发布 [SubagentRunInfo]（start 边）。 */
    fun start(info: SubagentRunInfo, parentSessionId: String)

    /** 发布 [SubagentRunEndInfo]（end 边）。 */
    fun end(info: SubagentRunEndInfo, parentSessionId: String)

    /** 某个后端被注销；没有父级载体，全局可达。 */
    fun providerRemoved(provider: String)
}

/**
 * 一次驻留期的观察者（照抄上游 `ActivationObserver`）。
 *
 * **入驻之前失败不发任何边**：凭空造一条 start/end 等于报告一段
 * 子 Agent 从未有过的生命周期，UI 会显示一个不存在的运行。
 */
class ActivationObserver(
    private val emit: SubagentLifecycleEmitter,
    private val provider: String,
    private val childId: String,
    private val parentSessionId: String,
) {
    /** 每次驻留期铸一个新 runId ——续跑是第二个 start/end 对，不是同一个。 */
    val runId: String = UUID.randomUUID().toString()

    private var started = false
    private var settled = false

    /** 发布 start 边（仅一次）。 */
    fun start(local: Boolean) {
        if (started) return
        started = true
        emit.start(
            SubagentRunInfo(runId = runId, provider = provider, id = childId, local = local),
            parentSessionId,
        )
    }

    /** 发布 end 边（仅一次，且必须已 start 过）。 */
    fun settle(result: SubagentResult) {
        if (settled || !started) return
        settled = true
        emit.end(
            SubagentRunEndInfo(
                runId = runId,
                provider = provider,
                id = childId,
                local = true,
                stopReason = result.stopReason,
                lastAssistantMessage = result.output.takeIf { it.isNotEmpty() },
                telemetry = result.telemetry,
            ),
            parentSessionId,
        )
    }
}

/** 本次驻留期「已经消费掉的活」与「被丢弃未跑的活」（照抄上游 `foldConsumedWork` 的两个产物）。 */
data class ConsumedWork(
    /** 结算了本轮的那条 turn/end 的原因；null = 根本没有 turn 收尾。 */
    val end: String?,
    /** 收了活却没让任何 turn 去跑它。 */
    val droppedUnrun: Boolean,
)

/**
 * 折出「消费了哪些活」。
 *
 * 上游的 `foldConsumedWork` 在 dsh-agent 里，本仓按同义规则自己折：
 * - `end` = 事件后缀里**最后一条** turn/end 的 reason；
 * - `droppedUnrun` = 后缀停在某个未闭合的 turn 上（收了活但没有 turn 去消费）。
 */
fun foldConsumedWork(events: List<SessionEvent>): ConsumedWork {
    var end: String? = null
    var openTurn = false
    for (e in events) {
        when (e.type) {
            SessionEventTypes.TURN_START -> openTurn = true
            SessionEventTypes.TURN_END -> {
                openTurn = false
                end = runCatching {
                    SessionCodec.decodeOrNull<TurnEndData>(e.data)?.reason?.kind
                }.getOrNull() ?: "unknown"
            }
            else -> Unit
        }
    }
    return ConsumedWork(end = end, droppedUnrun = openTurn)
}

/**
 * 这个驻留期为什么结束。
 *
 * **以子 Agent 自己的日志为准**：释放成功说明不了模型是否报错、是否撞了 token 上限、
 * 是否被取消——从释放结果倒推原因会把失败的工作报成完成。
 *
 * 映射（照抄上游）:
 * - max-tokens → max-tokens
 * - aborted / interrupted → aborted
 * - error → error
 * - idle-timeout → idle-timeout（空转超时：既非出错也非干完）
 * - blocked（步骤前被拒：钩子否决、策略插件）→ refusal：活是被**拒绝**了，不是做完了
 * - undefined / completed → 有被丢弃未跑的活则 aborted，否则 completed
 * - 其它 → **error**：认不出的原因**绝不当作成功**
 */
fun epochStopReason(events: List<SessionEvent>, queueTimeout: Boolean = false): SubagentStopReason {
    val work = foldConsumedWork(events)
    val base = when (work.end) {
        "max-tokens" -> SubagentStopReason.MAX_TOKENS
        "aborted", "interrupted" -> SubagentStopReason.ABORTED
        "error" -> SubagentStopReason.ERROR
        "blocked" -> SubagentStopReason.REFUSAL
        // 队友问完就停：与 completed 分开，否则主控会把「等你回答」当成交付完成。
        "awaiting-decision" -> SubagentStopReason.AWAITING_DECISION
        // 空转超时：既不是 error（没出错）也不是 completed（没干完）。
        // 落到 else 归 ERROR 会让主控无脑重试同一件事 —— 而那件事正是它做不动的。
        "idle-timeout" -> SubagentStopReason.IDLE_TIMEOUT
        "max-rounds" -> SubagentStopReason.MAX_ROUNDS
        null, "completed" -> if (work.droppedUnrun) SubagentStopReason.ABORTED else SubagentStopReason.COMPLETED
        // 认不出的原因不能算成功——否则失败的工作会被报成完成。
        else -> SubagentStopReason.ERROR
    }
    // 本仓扩展：排队等槽位超时。它压根没跑，不该和「跑了但失败」共用 error。
    return if (queueTimeout && base === SubagentStopReason.ERROR) SubagentStopReason.QUEUE_TIMEOUT else base
}

/**
 * 按父会话分区派发的生命周期总线（照抄上游的分作用域派发）。
 *
 * 父 A 的子 Agent 启动不该吵到父 B 的界面。每个监听者独立隔离。
 */
class SubagentLifecycleBus(
    private val onListenerError: (String) -> Unit = {},
) : SubagentLifecycleEmitter {

    private val scoped = java.util.concurrent.ConcurrentHashMap<String, CopyOnWriteList>()
    private val global = CopyOnWriteList()

    private class CopyOnWriteList {
        val items = java.util.concurrent.CopyOnWriteArrayList<(Any) -> Unit>()
    }

    /** 订阅某个父会话的事件。 */
    fun subscribe(parentSessionId: String, body: (Any) -> Unit) {
        scoped.computeIfAbsent(parentSessionId) { CopyOnWriteList() }.items.add(body)
    }

    fun unsubscribe(parentSessionId: String, body: (Any) -> Unit) {
        scoped[parentSessionId]?.items?.remove(body)
    }

    /** 订阅全部事件（不分父会话），用于日志与调试。 */
    fun subscribeAll(body: (Any) -> Unit) {
        global.items.add(body)
    }

    override fun start(info: SubagentRunInfo, parentSessionId: String) {
        dispatch("subagent/start", info, parentSessionId)
    }

    override fun end(info: SubagentRunEndInfo, parentSessionId: String) {
        dispatch("subagent/end", info, parentSessionId)
    }

    override fun providerRemoved(provider: String) {
        for (cb in global.items) {
            try {
                cb(provider)
            } catch (e: Throwable) {
                // provider-removed 是从释放流程里发出来的——监听者崩了绝不能打断释放。
                onListenerError("subagent/provider-removed 监听者抛异常（已忽略）: " + renderThrown(e))
            }
        }
    }

    private fun dispatch(name: String, info: Any, parentSessionId: String) {
        val payload = Pair(name, info)
        val targets = global.items + (scoped[parentSessionId]?.items ?: emptyList())
        for (cb in targets) {
            try {
                cb(payload)
            } catch (e: Throwable) {
                onListenerError(name + " 监听者抛异常（已忽略）: " + renderThrown(e))
            }
        }
    }
}
