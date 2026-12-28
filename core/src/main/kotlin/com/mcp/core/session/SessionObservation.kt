package com.mcp.core.session

/**
 * 一次「读某个会话」的不可变快照（照抄 deepseek-harness
 * `packages/session-query/session-query/src/observation.ts` 的 `SessionObservation`）。
 *
 * 为什么要这个类型而不是直接返回 `List<SessionEvent>`：
 * 上游的读路径有**三种来源**（活会话 / 从持久化冷读 / 从种子预备），
 * 而子 Agent 的冷恢复要求「读到的是一份一致的切面」——中途被写进去的新事件
 * 不能算进这次恢复。于是读结果必须是一个带来源、带修订号、可释放的东西。
 *
 * [inheritedEventCount] 是 fork 的切口线：消费者靠它把「继承来的」与「自己的」
 * 分开，而不必猜。这就是子 Agent 能冷恢复又不把父会话的历史算成自己的原因。
 */
class SessionObservation(
    /** 这份快照从哪来。 */
    val source: Source,
    val header: SessionHeader,
    /** 与 [header] 配对的 fork 继承事件条数。 */
    val inheritedEventCount: Long,
    /** 已提交事件 + 崩溃尾部的合成闭合事件。合成部分**永不写回**。 */
    val events: List<SessionEvent>,
    val projections: Map<String, Any?>,
    /** 读时刻的持久化修订号；活会话为 0。 */
    val revision: Long = 0,
    private val onRelease: () -> Unit = {},
) : AutoCloseable {

    enum class Source { LIVE, PREPARED }

    private var released = false

    /** 自己拥有合成闭合事件吗（即是不是冷读补出来的）。 */
    val hasSyntheticClosers: Boolean get() = source == Source.PREPARED

    /** 当前读到的最后一条 seq；空日志为 -1。 */
    val lastSeq: Long get() = events.lastOrNull()?.seq ?: -1L

    fun <S : Any> stateOf(table: SessionProjectionTable, key: String): S =
        table.stateOf(projections, key)

    /** 释放读句柄。可重复调用。 */
    override fun close() {
        if (released) return
        released = true
        onRelease()
    }

    override fun toString(): String =
        "SessionObservation(" + source + ", id=" + header.id +
            ", events=" + events.size + ", rev=" + revision + ")"
}

/**
 * 一份已配平的冷读日志（照抄上游 `ColdSessionLog`）。
 *
 * @param events 已存储事件 + 为被中断的尾部 turn 补的确定性闭合事件；**不回写**。
 */
data class ColdSessionLog(
    val header: SessionHeader,
    val inheritedEventCount: Long,
    val events: List<SessionEvent>,
)

/**
 * 冷读：把一个落盘的会话日志读成**平衡**的快照。
 *
 * 这是整套移植里最关键的一步（照抄上游 `readColdSessionLog`）：
 * 进程被杀时日志往往停在某个 turn 中间，不补齐就折不出合法转录，
 * 后续任何「读这条会话」的动作都会失败——子 Agent 的冷恢复也就无从谈起。
 *
 * 补出来的闭合事件只在内存里存在，**永不写回**：它们是读时派生物，
 * 写回去会污染原始日志（下次读又补一遍）。
 *
 * @param read 已读到的日志内容（调用方负责打开/关闭物理句柄）
 */
fun readColdSessionLog(header: SessionHeader, events: List<SessionEvent>): ColdSessionLog =
    ColdSessionLog(
        header = header,
        inheritedEventCount = header.inheritedEventCount,
        events = events + interruptedTurnClosers(events),
    )
