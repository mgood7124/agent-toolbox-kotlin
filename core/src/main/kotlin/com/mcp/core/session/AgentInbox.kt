package com.mcp.core.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * 待投递输入挂在哪条队列上（照抄 deepseek-harness `InboxTarget`）。
 *
 * 两条队列的语义差别是**整套 parked 机制的地基**，不是随手加的：
 * - [NEXT_TURN] —— 「各自独立占一轮」的提示。取走即结束一条 turn。
 * - [NEXT_STEP] —— 「等下一个步骤边界」的输入。运行中的驱动在下一个边界吃掉它；
 *   **被拒绝的 steer 会一直 park 到下一次唤醒**。
 */
enum class InboxTarget(val wire: String) {
    NEXT_TURN("next-turn"),
    NEXT_STEP("next-step"),
    ;

    companion object {
        fun of(wire: String): InboxTarget =
            entries.firstOrNull { it.wire == wire }
                ?: throw IllegalArgumentException("未知的 inbox target: " + wire)
    }
}

/** 一条待投递的输入。id 是**去重身份**：两条队列里不得出现同一个 id。 */
@Serializable
data class InboxMessage(
    val id: String,
    /** 正文（子 Agent 场景下就是主控发来的追加指令）。 */
    val text: String,
    /** 发送方标识；null = 用户。 */
    val from: String? = null,
    val at: Long = 0,
)

/** `agent/inbox/spliced` 的载荷：一次归一化后的队列变更。 */
@Serializable
data class InboxSplice(
    val target: String,
    val start: Int,
    /** 删除条数；0 时**不落该字段**（上游同样省略，避免「删了 0 条」被读成一次变更）。 */
    val removedCount: Int? = null,
    val inserted: List<InboxMessage> = emptyList(),
)

/** inbox 投影状态。 */
data class AgentInboxState(
    val nextTurn: List<InboxMessage> = emptyList(),
    val nextStep: List<InboxMessage> = emptyList(),
) {
    /** 任一队列有活儿没干。parked 判定看的就是它（对照上游 settlementState 的 `wait` 分支）。 */
    val hasPending: Boolean get() = nextTurn.isNotEmpty() || nextStep.isNotEmpty()

    fun list(target: InboxTarget): List<InboxMessage> =
        if (target == InboxTarget.NEXT_TURN) nextTurn else nextStep
}

/**
 * inbox 投影：把持久化的 splice 历史折回当前待投递内容（照抄
 * `packages/core/agent-loop/src/inbox.ts` 的 `inboxProjectionDefinition`）。
 *
 * **为什么必须落盘**：内存队列在进程被杀时全丢，于是「主控给跑着的子 Agent 发了
 * 一条纠偏」这种最要紧的消息会凭空消失，而双方都不知道。折自日志之后，
 * 待投递内容与普通会话事件共享同一份持久性——顺带白拿 fork 截断（inheritedEventCount）。
 */
object AgentInboxFold {

    const val KEY = "inbox"
    const val STATE_VERSION = 1

    fun init(): AgentInboxState = AgentInboxState()

    /**
     * 应用一条事件；非 inbox 事件原样返回。
     *
     * @throws InboxFoldException splice 越界或出现重复 id 时抛出——
     *   **坏的持久化历史必须响亮地失败**：静默纠正会折出一个与写方记忆不符的队列，
     *   而队列直接决定「子 Agent 会不会漏执行一条指令」。
     */
    fun apply(state: AgentInboxState, event: SessionEvent): AgentInboxState {
        if (event.type != SessionEventTypes.AGENT_INBOX_SPLICED) return state
        val splice = decode(event.data)
        val target = try {
            InboxTarget.of(splice.target)
        } catch (e: IllegalArgumentException) {
            throw InboxFoldException("日志 seq " + event.seq + " 处有非法 inbox splice：" + e.message, e)
        }
        val inbox = state.list(target)
        val removed = splice.removedCount ?: 0
        if (splice.start < 0 || splice.start > inbox.size ||
            removed < 0 || splice.start + removed > inbox.size
        ) {
            throw InboxFoldException(
                "日志 seq " + event.seq + " 处有非法 inbox splice：start=" + splice.start +
                    " removedCount=" + removed + " 越界（队列长度 " + inbox.size + "）",
            )
        }
        val next = ArrayList<InboxMessage>(inbox)
        repeat(removed) { next.removeAt(splice.start) }
        next.addAll(splice.start, splice.inserted)
        assertNoDuplicatePending(state, target, next, event.seq)
        return if (target == InboxTarget.NEXT_TURN) state.copy(nextTurn = next)
        else state.copy(nextStep = next)
    }

    /** 把整段事件历史折成最终状态。 */
    fun fold(events: List<SessionEvent>): AgentInboxState =
        events.fold(init()) { s, e -> apply(s, e) }

    /**
     * 两条队列合起来不得有重复 id。
     *
     * 跨队列也要查：同一条消息同时 park 在 next-turn 和 next-step 上，
     * 会被消费两次——对「改文件」这类操作就是执行两遍。
     */
    private fun assertNoDuplicatePending(
        state: AgentInboxState,
        target: InboxTarget,
        candidate: List<InboxMessage>,
        seq: Long,
    ) {
        val seen = HashSet<String>()
        val all = if (target == InboxTarget.NEXT_TURN) candidate + state.nextStep
        else state.nextTurn + candidate
        for (m in all) {
            if (!seen.add(m.id)) {
                throw InboxFoldException("日志 seq " + seq + " 处出现重复的待投递消息 id '" + m.id + "'")
            }
        }
    }

    private fun decode(data: JsonObject): InboxSplice =
        SessionCodec.decodeOrNull(data) ?: throw InboxFoldException("agent/inbox/spliced 载荷无法解码")
}

/** inbox 折失败。单独一个类型：调用方要能只捕获这一类，别把别的异常一起吞掉。 */
class InboxFoldException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 运行期的 inbox 门面：内存里就是 [AgentInboxState]，每次变更都**先校验再落一条 splice**。
 *
 * 校验放在写之前而不是只放在折的时候：坏历史一旦落盘，这篇日志就永远读不回来了。
 *
 * @param onSplice 变更回调——由调用方接上会话 append（:core 不认识会话实现，AGENTS.md §1.3）。
 *   回调里抛异常时**内存状态不回滚**：这与上游一致（写方先算好再记），
 *   但我们额外要求调用方把 append 失败当致命错误处理，不要静默吞掉。
 */
class AgentInbox(
    initial: AgentInboxState = AgentInboxState(),
    private val onSplice: (InboxSplice) -> Unit,
) {
    private var state = initial

    val nextTurn: List<InboxMessage> get() = state.nextTurn
    val nextStep: List<InboxMessage> get() = state.nextStep
    val hasPending: Boolean get() = state.hasPending

    /** 彻底清空待投递内容：**先 next-step 再 next-turn**（上游同序，别改）。 */
    fun clear() {
        splice(InboxTarget.NEXT_STEP, 0, nextStep.size, emptyList())
        splice(InboxTarget.NEXT_TURN, 0, nextTurn.size, emptyList())
    }

    /**
     * 取走「这一步该处理的一整批」。
     *
     * 顺序照抄上游：先清空 next-step，再按需追加**一条** next-turn。
     * 这保证步骤边界上的输入永远先于新一轮的独立提示被处理。
     *
     * @param target 该边界是否顺带消费一条排队的 turn
     * @return 被认领的消息（next-step 全量 + 可选的 next-turn 首条）
     */
    fun claim(target: InboxTarget): List<InboxMessage> {
        val claimed = ArrayList(splice(InboxTarget.NEXT_STEP, 0, nextStep.size, emptyList()))
        if (target == InboxTarget.NEXT_TURN) {
            claimed.addAll(splice(InboxTarget.NEXT_TURN, 0, 1, emptyList()))
        }
        return claimed
    }

    fun append(target: InboxTarget, message: InboxMessage) {
        splice(target, state.list(target).size, 0, listOf(message))
    }

    fun prepend(target: InboxTarget, message: InboxMessage) {
        splice(target, 0, 0, listOf(message))
    }

    /** 就地替换一条待投递消息。@return 该消息原本是否还 pending。 */
    fun replace(messageId: String, newMessage: InboxMessage): Boolean {
        val at = locate(messageId) ?: return false
        splice(at.first, at.second, 1, listOf(newMessage))
        return true
    }

    /** 移除一条待投递消息。@return 该消息原本是否还 pending。 */
    fun remove(messageId: String): Boolean {
        val at = locate(messageId) ?: return false
        splice(at.first, at.second, 1, emptyList())
        return true
    }

    /**
     * 应用标准 splice 语义（负 start 从尾部数、超界截断），校验后落盘并更新内存。
     * @return 被移除的消息
     */
    fun splice(
        target: InboxTarget,
        start: Int,
        deleteCount: Int,
        inserted: List<InboxMessage>,
    ): List<InboxMessage> {
        val inbox = state.list(target)
        val offset = if (start < 0) maxOf(inbox.size + start, 0) else minOf(start, inbox.size)
        val actualDelete = minOf(maxOf(deleteCount, 0), inbox.size - offset)
        if (actualDelete == 0 && inserted.isEmpty()) return emptyList()
        val removed = inbox.subList(offset, offset + actualDelete).toList()
        val candidate = ArrayList<InboxMessage>(inbox)
        repeat(actualDelete) { candidate.removeAt(offset) }
        candidate.addAll(offset, inserted)
        // 写之前先验：坏历史一旦落盘就再也读不回来。
        val probe = if (target == InboxTarget.NEXT_TURN) state.copy(nextTurn = candidate)
        else state.copy(nextStep = candidate)
        val ids = HashSet<String>()
        for (m in probe.nextTurn + probe.nextStep) {
            if (!ids.add(m.id)) {
                throw InboxFoldException("待投递消息 id '" + m.id + "' 重复，拒绝落盘这条 splice")
            }
        }
        onSplice(
            InboxSplice(
                target = target.wire,
                start = offset,
                removedCount = if (actualDelete == 0) null else actualDelete,
                inserted = inserted,
            )
        )
        state = probe
        return removed
    }

    /** 在两条队列里定位一个 id。 */
    private fun locate(messageId: String): Pair<InboxTarget, Int>? {
        val i = state.nextTurn.indexOfFirst { it.id == messageId }
        if (i >= 0) return InboxTarget.NEXT_TURN to i
        val j = state.nextStep.indexOfFirst { it.id == messageId }
        if (j >= 0) return InboxTarget.NEXT_STEP to j
        return null
    }
}

/** 
 * 载荷编解码：事件信封的 `data` 字段专用。
 *
 * 宽容配置（未知字段忽略、缺省补齐）与 [com.mcp.data.persistence.SessionEventLog] 的
 * 宽容读取同口径——两处口径不一致时，一份日志在写侧能过、在读侧却过不了（AGENTS.md §1.2）。
 *
 * 这些函数是**公开**的：`:data` 的落盘 codec 是它们的第二个消费方。
 */
object SessionCodec {
    /** 宽容解码配置。 */
    val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** 把载荷模型编成事件信封的 `data`。 */
    inline fun <reified T> encode(value: T): JsonObject =
        json.encodeToJsonElement(value).jsonObject

    /** 解不出来返回 null，让调用方自己决定是降级还是响亮失败——这里不吞异常。 */
    inline fun <reified T> decodeOrNull(data: JsonObject): T? =
        runCatching { json.decodeFromJsonElement<T>(data) }.getOrNull()
}
