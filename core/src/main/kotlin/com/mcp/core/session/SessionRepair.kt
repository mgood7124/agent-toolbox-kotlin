package com.mcp.core.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** 工具调用有记录、但结果没被持久化时的恢复码。 */
const val TOOL_OUTCOME_UNKNOWN = "TOOL_OUTCOME_UNKNOWN"

/** 助手请求了工具调用、但 Harness 连「已开始」都没记下时的恢复码。 */
const val TOOL_NOT_STARTED = "TOOL_NOT_STARTED"

/**
 * 尾部未闭合的 turn 为什么被合成事件关掉（照抄 deepseek-harness
 * `packages/core/session/src/repair.ts` 的 `OpenTurnCloseCause`）。
 *
 * `interrupted` = 崩溃恢复（日志写到一半断电）；`forked` = 在源会话尚未结束的 turn
 * 内部切出的 fork 种子。**成因决定三件事**：合成 `turn/end` 的 reason、
 * 给模型看的兜底文案、以及合成 message id 的前缀。
 *
  * 两种成因共用同一对错误码——它们陈述的是关于调用生命周期的同一个事实。
 */
enum class OpenTurnCloseCause(val wire: String) {
    INTERRUPTED("interrupted"),
    FORKED("forked"),
}

/** 给模型看的兜底文案，按成因分（照抄上游 CLOSER_TEXT 的四段结构）。 */
private object CloserText {
    val interruptedStarted =
        "该工具调用在被记录后、结果被持久化前中断了，结果未知。" +
            "请按工具语义决定是否重试：只读或幂等的可直接重试；可能有副作用的，" +
            "先核实外部状态或询问用户，不要盲目重试。"
    val interruptedNotStarted =
        "该工具调用在 Harness 记录它开始之前就中断了。若仍需要它，请重试。"
    val forkedStarted =
        "本分支继承的历史记录里，这个工具调用开始了但没有结果。" +
            "父会话可能在 fork 点之后完成了它。请按工具语义决定是否重试：" +
            "只读或幂等的可直接重试；可能有副作用的，先核实外部状态或询问用户，不要盲目重试。"
    val forkedNotStarted =
        "本分支继承的历史里没有这个工具调用开始的记录。父会话可能在 fork 点之后执行了它。" +
            "请按工具语义决定是否重试：只读或幂等的可直接重试；可能有副作用的，" +
            "先核实外部状态或询问用户，不要盲目重试。"
}

// ── 事件载荷（信封 data 的解码目标）──────────────────────────────────────────

@Serializable
data class TurnStartData(val turn: Int)

@Serializable
data class TurnEndData(val turn: Int, val reason: Reason)

@Serializable
data class Reason(val kind: String)



/**
 * `assistant/message` 的载荷。
 *
 * 直接内联 [com.mcp.core.chat.ChatMessage] 而不是另造一套消息模型（AGENTS.md §1.2）：
 * 子 Agent 的转录与主会话是同一种消息形状，造第二套只会在两边转换时丢字段。
 */
@Serializable
data class AssistantMessageData(
    val turn: Int,
    val step: Int,
    val message: com.mcp.core.chat.ChatMessage,
)

@Serializable
data class ToolCallData2(val turn: Int, val step: Int, val callId: String, val name: String = "")

@Serializable
data class ToolResultData(
    val turn: Int,
    val step: Int,
    val callId: String,
    val message: com.mcp.core.chat.ChatMessage,
)

/**
 * 把一条可能**尾部未闭合**的日志补成平衡的（照抄上游 `openTurnClosers`）。
 *
 * 这是冷恢复能成立的**前提**：进程被杀时日志往往停在某个 turn 中间，
 * 不补齐就折不出合法的转录，后续任何「读这条会话」的动作都会失败。
 *
 * 算法（逐行照抄上游顺序）：
 * 1. 扫一遍，跟踪最后一个未闭合的 turn；
 * 2. 收集所有「问了但没答」的工具调用，按助手声明顺序补一条错误结果
 *    （必须先于 turn/end）；
 * 3. 最后补一条成因对应的 `turn/end`。
 *
 * 合成事件的 seq 接在最后一条真实事件之后，时间戳**沿用最后一条真实事件**——
 * 保持确定，且永远不会凭空造出一个「未来时刻」。
 *
 * @param events 已提交的有效前缀（可能带崩溃尾巴）
 * @param cause 关闭操作的归属：决定文案与 turn 结束原因
 * @return 追加在 events 之后的合成事件；日志已平衡时返回空
 */
fun openTurnClosers(events: List<SessionEvent>, cause: OpenTurnCloseCause): List<SessionEvent> {
    var openTurn: Int? = null
    val recovery = ToolCallRecovery(cause)
    for (e in events) {
        recovery.observe(e)
        when (e.type) {
            SessionEventTypes.TURN_START -> {
                openTurn = intOf(e.data["turn"])
            }
            SessionEventTypes.TURN_END -> {
                openTurn = null
            }
            // 其余事件不推进 turn/step 边界游标。
            else -> Unit
        }
    }
    val last = events.lastOrNull()
    val turn = openTurn
    if (turn == null || last == null) return emptyList()

    val closers = ArrayList<SessionEvent>()
    // 先补工具结果，让 seq 在它们之前定好。
    recovery.results().forEach { closers.add(it) }
    var seq = last.seq + closers.size + 1
    val time = last.time
    closers.add(
        SessionEvent(
            type = SessionEventTypes.TURN_END,
            seq = seq++,
            time = time,
            data = json(TurnEndData(turn, Reason(cause.wire))),
        )
    )
    return closers
}

/**
 * 崩溃恢复入口：补齐被中断的尾部 turn（上游 `interruptedTurnClosers`）。
 *
 * fork 种子要用 `forked` 成因的等价物，见 [openTurnClosers]。
 */
fun interruptedTurnClosers(events: List<SessionEvent>): List<SessionEvent> =
    openTurnClosers(events, OpenTurnCloseCause.INTERRUPTED)

/**
 * 跟踪「助手已请求、结果尚未记录」的工具调用。
 *
 * **只保留未决身份，不留事件历史**——恢复逻辑要在长会话上反复跑，
 * 状态随 turn 边界滚动清空，不随事件数增长。
 *
 * 清空时机：`turn/start`、`turn/end`。
 * `tool/result` 只在 turn/step 对得上时才销账——否则那是一次跨步骤的迟到结果，
 * 不能用来证明当前这次调用已经结束。
 */
class ToolCallRecovery(private val cause: OpenTurnCloseCause = OpenTurnCloseCause.INTERRUPTED) {

    private class Pending(val turn: Int, val step: Int, var callSeq: Long? = null)

    // LinkedHashMap 保住助手声明的顺序——补出来的错误结果必须按这个顺序回放。
    private val pending = LinkedHashMap<String, Pending>()
    private var lastSeq: Long? = null
    private var lastTime: Long = 0

    /** 消费下一条已提交事件。 */
    fun observe(event: SessionEvent) {
        lastSeq = event.seq
        lastTime = event.time
        when (event.type) {
            SessionEventTypes.TURN_START, SessionEventTypes.TURN_END ->
                pending.clear()
            SessionEventTypes.ASSISTANT_MESSAGE -> {
                val turn = intOf(event.data["turn"]) ?: return
                val step = intOf(event.data["step"]) ?: return
                val callId = assistantToolCallId(event) ?: return
                pending[callId] = Pending(turn, step)
            }
            SessionEventTypes.TOOL_CALL -> {
                val callId = strOf(event.data["callId"]) ?: return
                pending[callId]?.callSeq = event.seq
            }
            SessionEventTypes.TOOL_RESULT -> {
                val callId = strOf(event.data["callId"]) ?: return
                val entry = pending[callId] ?: return
                if (event.surfaceOp == "append" &&
                    entry.turn == intOf(event.data["turn"]) &&
                    entry.step == intOf(event.data["step"])
                ) {
                    pending.remove(callId)
                }
            }
            // 事件词汇可扩展；不相关的类型不动未决请求。
            else -> Unit
        }
    }

    /**
     * 按助手声明顺序构造保守的错误结果，**不改变跟踪状态**。
     *
     * 调用方负责提交这些结果并在自己提交后再 observe 回来。
     */
    fun results(): List<SessionEvent> {
        val base = lastSeq ?: return emptyList()
        var seq = base + 1
        val time = lastTime
        val out = ArrayList<SessionEvent>()
        for ((callId, entry) in pending) {
            val started = entry.callSeq != null
            val text = when {
                cause == OpenTurnCloseCause.FORKED && started -> CloserText.forkedStarted
                cause == OpenTurnCloseCause.FORKED -> CloserText.forkedNotStarted
                started -> CloserText.interruptedStarted
                else -> CloserText.interruptedNotStarted
            }
            out.add(
                SessionEvent(
                    type = SessionEventTypes.TOOL_RESULT,
                    seq = seq++,
                    time = time,
                    data = json(
                        ToolResultData(
                            turn = entry.turn,
                            step = entry.step,
                            callId = callId,
                            message = com.mcp.core.chat.ChatMessage(
                                isUser = false,
                                content = text,
                                id = cause.wire + "-tool-result-" + callId + "-" + (seq - 1),
                                parentId = callId,
                            ),
                        )
                    ),
                    surfaceOp = "append",
                )
            )
        }
        return out
    }
}

// ── 小工具 ─────────────────────────────────────────────────────────────────

private val RepairJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** 把载荷模型编成信封的 `data`；reified 以便自动取到对应的 serializer。 */
private inline fun <reified T> json(value: T): JsonObject = RepairJson.encodeToJsonElement(value).jsonObject

private fun intOf(el: kotlinx.serialization.json.JsonElement?): Int? =
    (el as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()

private fun strOf(el: kotlinx.serialization.json.JsonElement?): String? =
    (el as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }

/** 从 assistant/message 的载荷里取工具调用 id；没有则 null。 */
private fun assistantToolCallId(event: SessionEvent): String? {
    val msg = event.data["message"] ?: return null
    val m = runCatching {
        RepairJson.decodeFromJsonElement(com.mcp.core.chat.ChatMessage.serializer(), msg)
    }.getOrNull() ?: return null
    return m.toolCall?.id?.takeIf { it.isNotEmpty() }
}
