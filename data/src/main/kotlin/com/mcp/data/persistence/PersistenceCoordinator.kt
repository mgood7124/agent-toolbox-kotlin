package com.mcp.data.persistence

import com.mcp.LogStore
import com.mcp.core.chat.ChatMessage
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 会话持久化写路径编排器（同步门面）。
 *
 * 借鉴 deepseek-harness 的 `PersistenceCoordinator`：把「读/写/物化/游标/崩溃修复」的编排
 * 与物理存储（[PersistenceBackend]）解耦。相比 dsh 的差异是刻意收敛的：
 *  - dsh 是事件总线 + Promise 链 + AbortSignal + structuredClone 的异步模型；本项目是
 *    Android 单进程同步文件模型，用一把 [ReentrantLock] 做「按会话串行化」即可，避免并发
 *    append 交错或并发物化竞态。
 *  - dsh 的有界 LRU 针对「未发布的 prepared Session」；这里的 LRU 针对「内存中的每会话
 *    游标状态」，超过 [maxStates] 时淘汰最久未访问的会话，避免内存无界增长。
 *  - 事件序列由协调器内部按游标分配（ChatMessage 无 seq），因此「seq 连续」是内置不变量，
 *    无需调用方传递预编号事件。
 *
 * 每个 tag（ds/oa 后端命名空间）对应一个协调器实例，由 [com.mcp.data.LocalStore] 持有。
 */
/**
 * 历史回放需要的一对产物：模型历史消息 + 每条消息挂的 PTC 子调用。
 *
 * 为什么不塞进 [ChatMessage]：那是领域模型，服务端协议/模型上下文都按它序列化，
 * 多一个纯展示字段会污染两条链（并让每次请求多带几十 KB 工具输出）。
 *
 * ⚠️ [ptcCalls] 的键**不是统一的「消息 id」**，而是打了来源前缀的两套键（见 [ptcMsgKey] / [ptcSeqKey]）：
 *  - `m:<消息id>`：折叠进消息行的事件（[SessionEventLogEvent.ptcCalls]），宿主是小体积的助手消息；
 *  - `s:<seq>`：被工具结果外置（spill）挤爆的那条大消息走 v1 折叠，落盘时其 id 被清空、
 *    只能靠 seq 锚定。两种键都放同一张表里必须带前缀，否则 `id="1"` 会与 `seq=1` 互相覆盖。
 */
data class HistoryWithPtc(
    val messages: List<ChatMessage>,
    val ptcCalls: Map<String, List<PtcToolPayload>> = emptyMap(),
)

/** 折叠进消息行的 PTC 明细键（宿主消息 id）。 */
fun ptcMsgKey(messageId: String): String = "m:${messageId}"

/** 只有 seq、没有消息 id 的 PTC 明细键（工具结果被外置的大消息）。 */
fun ptcSeqKey(seq: Long): String = "s:${seq}"

class PersistenceCoordinator(
    private val backend: PersistenceBackend,
    private val tag: String,
    private val maxStates: Int = DEFAULT_MAX_SESSION_STATES,
    private val maxCacheChars: Long = DEFAULT_MAX_CACHE_CHARS,
) {
    companion object {
        /** 有界 LRU：内存中最多保留的会话游标状态数。 */
        const val DEFAULT_MAX_SESSION_STATES = 16

        /**
         * 缓存消息的总字符预算（字符数近似字节数）。
         *
         * 为什么需要：`maxStates=16` 只限**条目数**，16 个会话各自缓存上百 MB 的历史照样能把 512 MB
         * 堆吃光（真实事故：单个会话日志 123 MB）。真正的约束是内存，所以按字节设上限。
         */
        const val DEFAULT_MAX_CACHE_CHARS = 8L * 1024 * 1024
    }

    /**
     * 每会话的持久化游标状态。`cursor` 是「已持久化事件的条数」= 下一条事件的 seq，
     * 与 [SessionEventLog.scan] 按位置重建 seq 的语义一致。
     */
    private class State(
        val meta: SessionLogHeader,
        var cursor: Int,
        var materialized: Boolean,
        var lastAccessAt: Long,
        /**
         * 上次 load 得到的「模型历史」缓存（B8）：冷启动反复 load 同一会话时避免整文件重扫。
         * 以「文件字节长度」作为新鲜度判据；任何写路径都会把它置空。
         */
        var cachedMessages: List<ChatMessage>? = null,
        /** 与 [cachedMessages] 同一次扫描得到的「消息id → PTC 子调用」，供历史回放画工具卡片。 */
        var cachedPtc: Map<String, List<PtcToolPayload>> = emptyMap(),
        var cachedLen: Long = -1L,
        /** [cachedMessages] + [cachedPtc] 的估算字符数，用于全局字节预算淘汰。 */
        var cachedChars: Long = 0L,
    )

    private val lock = ReentrantLock()
    private val states = HashMap<String, State>()

    // ───────────────────────── 读路径 ─────────────────────────

    /**
     * 扫描并自愈一份会话日志，返回派生出的消息历史（已提交前缀）。
     * 若末尾存在崩溃留下的半行（torn tail），截断重写为已提交前缀后再返回。
     */
    fun load(sid: String): List<ChatMessage> = lock.withLock { loadInternal(sid).messages }

    /**
     * 一次扫描同时给出「消息历史」与「消息id → PTC 子调用」。
     *
     * 与 [load] 共享同一份扫描结果（含缓存判定），不是再读一遍盘：历史回放需要两边，
     * 分两次调用会拿到两份可能不一致的快照，也会把整份日志多解码一遍。
     */
    fun loadHistory(sid: String): HistoryWithPtc = lock.withLock { loadInternal(sid) }

    /** 读路径公用实现（调用方必须已持有 [lock]）。 */
    private fun loadInternal(sid: String): HistoryWithPtc {
        // B8：文件长度未变且已缓存 → 直接命中，避免冷启动反复整文件读 + 扫描
        val len = backend.length(sid)
        val cached = states[sid]
        if (cached != null && cached.cachedMessages != null && cached.cachedLen == len && len > 0L) {
            cached.lastAccessAt = nowMillis()
            return HistoryWithPtc(cached.cachedMessages!!, cached.cachedPtc)
        }
        // 流式扫描：不再把整份日志读成一个 String 再 split（峰值 ≈ 文件大小 × 3~5）。
        val scan0 = scanStreamOf(sid) ?: return HistoryWithPtc(emptyList(), emptyMap())
        val scan = recoverFromBackup(sid, scan0)
        normalizeLog(sid, scan)
        if (scan.events.isEmpty()) return HistoryWithPtc(emptyList(), emptyMap())
        val meta = scan.meta ?: SessionLogHeader(id = sid, createdAt = nowMillis(), tag = tag)
        val state = State(meta, scan.events.size, true, nowMillis())
        track(state)
        // 只取 message 事件：PTC 子调用不进模型历史（它们折叠在所属消息的 ptcCalls 字段上，
        // 供界面回放；v1 日志里的独立 ptc/call·result 事件行在这里一次性折叠进来）。
        val events = SessionEventLog.foldLegacyPtcEvents(scan.events)
        // 取日志全量：压缩**没有删过任何一条历史消息**（append-only 的语义就是如此），
        // 它只重建内存缓冲 openAIMessages。所以这里必须原样返回全量。
        //
        // ⚠️ 别改成「按检查点位置折叠」：检查点事件是**追加在日志末尾**的旁路记录，
        // 记的是条数（shadowedCount / retainedCount），不是被遮蔽事件的 seq。
        // 拿它做位置投影，会把「检查点之前」的全部消息判成已遮蔽 ——
        // 实测当前会话 1790 条会被砍到只剩 50 条。
        val msgs = SessionEventLog.messagesOf(events)
        // ⚠️ 键必须打上来源前缀（见 HistoryWithPtc.ptcCalls 的注释）：seq 是日志游标、
        // id 是消息本地序号，两者都是**小整数**，混用同一个键空间必然互相覆盖 ——
        // 曾经的写法是 calls[ev.id]，折叠后的消息 id="1" 会盖掉同 seq 的 PTC 宿主，
        // 表现为历史回放时一批 run_code 卡片下的子调用清单整段消失。
        val calls = HashMap<String, List<PtcToolPayload>>()
        for (ev in events) {
            if (ev.ptcCalls.isEmpty()) continue
            calls[ptcSeqKey(ev.seq)] = ev.ptcCalls
            if (ev.id.isNotEmpty()) calls[ptcMsgKey(ev.id)] = ev.ptcCalls
        }
        state.cachedMessages = msgs
        state.cachedPtc = calls
        state.cachedLen = backend.length(sid)   // normalizeLog 可能重写，取写后长度
        state.cachedChars = estimateChars(msgs, calls)
        evictIfNeeded()   // 刚填的缓存可能已超总预算，立刻按 LRU 回收
        return HistoryWithPtc(msgs, calls)
    }

    // ───────────────────────── 写路径 ─────────────────────────

    /**
     * 追加一条消息事件。首次写入会「惰性物化」：header 行 + 首个事件作为一个原子覆写落盘
     * （等价于 dsh 的「materialize 与首个 batch 原子提交」）；之后只做 append-only 追加。
     */
    fun append(sid: String, msg: ChatMessage) = lock.withLock {
        val now = nowMillis()
        val state = adopt(sid, now)
        val ev = SessionLogEvent.of(state.cursor.toLong(), msg)
        if (!state.materialized) {
            backend.write(sid, materializeText(state.meta, listOf(ev)))
            state.materialized = true
        } else {
            backend.appendLine(sid, eventLineFor(sid, ev))
        }
        state.cursor += 1
        state.lastAccessAt = now
        state.cachedMessages = null   // B8：写后读缓存失效
        state.cachedPtc = emptyMap()
        state.cachedChars = 0L
        state.cachedChars = 0L
        evictIfNeeded()
    }

    /**
     * 追加一条**任意类型**的会话事件：seq 由协调器游标分配，与消息共用同一条日志。
     *
     * ⚠️ 只适合「一次性、与消息无强关联」的旁路事件：`rebuild` 会重写整份日志
     * （编辑/重新生成/压缩时），这些事件不参与重建、会被静默丢弃。
     * PTC 子调用**不要**走这里——它们必须活到消息被删为止，改用 [overlayPtcCalls] 折叠进
     * 所属消息行；v1 日志里的历史数据在读取时由 [SessionEventLog.foldLegacyPtcEvents] 折叠回来。
     */
    fun appendEvent(sid: String, ev: SessionLogEvent) = lock.withLock {
        val now = nowMillis()
        val state = adopt(sid, now)
        val stamped = ev.copy(seq = state.cursor.toLong())
        if (!state.materialized) {
            backend.write(sid, materializeText(state.meta, listOf(stamped)))
            state.materialized = true
        } else {
            backend.appendLine(sid, eventLineFor(sid, stamped))
        }
        state.cursor += 1
        state.lastAccessAt = now
        state.cachedMessages = null   // B8：写后读缓存失效
        state.cachedPtc = emptyMap()
        evictIfNeeded()
    }

    /**
     * 把一段 PTC 子调用**折叠进它所属的那条消息行**（v2 起的主路径）。
     *
     * 为什么不「再追加几行审计事件」：审计事件与消息只有 parentId 字符串这层弱关联
     * （实际落盘是 `runCode:<runId>:<描述>`，而消息 id 是 `"12"` 这类本地序号，永远对不上），
     * 于是它们在 [rebuild] 时被丢弃、界面上也定位不到宿主。
     *
     * 做法：读出整份日志 → 定位 [messageId] 的那条 message 事件 → 按 seq 去重合并 ptcCalls →
     * 原子覆写。代价是一次全量重写；但 PTC 子调用只在一次程序运行**结束**时落一次
     * （不是每次子调用都写），并且编辑/重新生成/拉远端历史本来就在重写整份日志，
     * 相对「事后无法归属、工具栏里丢痕迹」这点代价可以接受。
     *
     * @return 是否找到目标消息；false = 该消息还没落盘，调用方应放弃这次折叠（不报错）
     */
    fun overlayPtcCalls(
        sid: String,
        messageId: String,
        calls: List<PtcToolPayload>
    ): Boolean = lock.withLock {
        if (messageId.isEmpty() || calls.isEmpty()) return@withLock false
        // 流式扫描：旧实现 readRaw 整串再 scan；PTC 折叠在大日志上会多出整份文本副本。
        val scan = scanStreamOf(sid) ?: return@withLock false
        if (scan.events.isEmpty()) return@withLock false
        var hit = false
        val events = scan.events.map { ev ->
            if (!hit && ev.type == SessionEventLog.MESSAGE_TYPE && ev.id == messageId) {
                hit = true
                // 按 seq 去重合并：重新生成会重跑同一批子调用，后者覆盖前者
                val merged = LinkedHashMap<Int, PtcToolPayload>()
                ev.ptcCalls.forEach { merged[it.seq] = it }
                calls.forEach { merged[it.seq] = it }
                ev.copy(ptcCalls = merged.values.toList())
            } else {
                ev
            }
        }
        if (!hit) return@withLock false
        val header = scan.meta ?: SessionLogHeader(id = sid, createdAt = nowMillis(), tag = tag)
        backend.write(sid, materializeText(header, events))
        states[sid]?.let {
            it.cursor = events.size
            it.cachedMessages = null
            it.cachedPtc = emptyMap()
            it.cachedChars = 0L
        }
        true
    }

    /**
     * 全量重建会话日志（拉取服务端历史、编辑/重新生成改写历史时用）。
     * 保留既有 header 的 `createdAt`（若有），无则取当前时间。
     */
    fun rebuild(sid: String, msgs: List<ChatMessage>) = lock.withLock {
        val now = nowMillis()
        val events = msgs.mapIndexed { i, m -> SessionLogEvent.of(i.toLong(), m) }
        // 空写守卫：原日志里已有消息事件，却要拿**空列表**整体覆盖 → 拒绝。
        //
        // 真实事故：会话 oa-94aa2c12 的 oa_msg 被写成「只有 header 行、0 条事件」——
        // 合法 JSON、非 torn tail，读路径一路放行，80 多条历史（含 70 个 run_code 卡片）
        // 瞬间归零，只能靠请求流水重建。真删会话走 [delete]（删文件），不会经过这里；
        // 走到 rebuild(empty) 必然是上游传了空列表（setHistory(list 为空) / 截断算错）。
        if (events.isEmpty() && hasMessageEvents(sid)) {
            LogStore.w("STORE", "拒绝空写：要拿空列表覆盖已有消息的日志 sid=$sid（真删会话请走 delete）")
            return@withLock
        }
        // 压缩检查点是**会话级状态**，不属于任何一条消息：全量重建（编辑/重新生成/拉远端历史）
        // 只该重写消息，不该把「已压缩过」这件事一并抹掉 —— 抹掉之后下一次重铺又会把
        // 压掉的历史原样搬回来，压缩等于白做。
        //
        // 检查点保留消息锚点，不依赖检查点本身在日志里的行号。
        val compactions = readCompactionEvents(sid)
        val all = if (compactions.isEmpty()) events else events + compactions
        val createdAt = readMeta(sid)?.createdAt ?: now
        val meta = SessionLogHeader(id = sid, createdAt = createdAt, tag = tag)
        backend.write(sid, materializeText(meta, all))
        track(State(meta, all.size, all.isNotEmpty(), now))
    }

    /** 读出该会话日志里全部压缩检查点事件（按原顺序）；没有或读不到时返回空表。 */
    private fun readCompactionEvents(sid: String): List<SessionLogEvent> {
        val scan = scanStreamOf(sid) ?: return emptyList()
        return scan.events.filter { it.type == SessionEventLog.COMPACTION_TYPE }
    }

    /**
     * 追加一条压缩检查点事件（对齐 deepseek-harness 的 `compaction/summary` + surfaceOp replace）。
     *
     * 语义：消息日志里前 [shadowedCount] 条对话消息被 [summary] 摘要取代，尾部保留
     * [retainedCount] 条原始消息；[sourceId] 是最后一次覆盖它的检查点（合并用）。
     * 只追加、不改历史消息行，因此老日志完全不受影响，重铺时按它重建即可。
     */
    fun appendCompactionCheckpoint(
        sid: String, summary: String, shadowedCount: Int, retainedCount: Int,
        retainedStart: ChatMessage? = null,
    ) {
        val ev = SessionLogEvent(
            type = SessionEventLog.COMPACTION_TYPE,
            content = summary,
            id = shadowedCount.toString(),
            parentId = retainedCount.toString(),
            retainedStartId = retainedStart?.id,
            retainedParentId = retainedStart?.parentId,
        )
        appendEvent(sid, ev)
    }

    /** 只在当前分支存在相同的保留起点时恢复。旧检查点没有位置证据，保留全部原文。 */
    fun checkpointForBranch(sid: String, chain: List<ChatMessage>): Pair<String, Int>? = lock.withLock {
        if (chain.size < 2) return@withLock null
        val last = readCompactionEvents(sid).lastOrNull() ?: return@withLock null
        val startId = last.retainedStartId?.takeIf { it.isNotBlank() } ?: return@withLock null
        val parent = last.retainedParentId?.takeIf { it.isNotBlank() } ?: return@withLock null
        val index = chain.indexOfFirst { it.id == startId }
        if (index <= 0 || chain[index].parentId != parent || chain[index - 1].id != parent ||
            chain.indexOfLast { it.id == startId } != index || last.content.isBlank() ||
            (last.id.toIntOrNull() ?: 0) <= 0 || (last.parentId.toIntOrNull() ?: 0) <= 0
        ) return@withLock null
        val batch = chain[index].toolCall?.batchId
        if (!batch.isNullOrBlank() && chain[index - 1].toolCall?.batchId == batch) return@withLock null
        last.content to index
    }

    /** 旧接口只返回统计信息，不能据此从当前尾部倒算历史起点。 */
    fun loadCompactionCheckpoint(sid: String): Triple<String, Int, Int>? {
        val last = readCompactionEvents(sid).lastOrNull() ?: return null
        val shadowed = last.id.toIntOrNull() ?: return null
        val retained = last.parentId.toIntOrNull() ?: return null
        if (last.content.isBlank()) return null
        return Triple(last.content, shadowed, retained)
    }

    /** 删除某会话的日志文件并丢弃其内存游标状态。 */
    fun delete(sid: String) = lock.withLock {
        states.remove(sid)
        backend.delete(sid)
    }

    /** 清空内存游标状态（配合 [com.mcp.data.LocalStore.clearAll] 的批量文件删除）。 */
    fun reset() = lock.withLock { states.clear() }

    /** 某会话日志文件的最后修改时间（Unix 秒）；不存在返回 0.0。 */
    fun lastModified(sid: String): Double = backend.lastModified(sid)

    // ───────────────────────── 内部实现 ─────────────────────────

    /** 取某会话的游标状态：内存命中则刷新访问时间；否则从磁盘扫描「采纳」重建游标。 */
    private fun adopt(sid: String, now: Long): State {
        states[sid]?.let { it.lastAccessAt = now; return it }
        val scan0 = scanStreamOf(sid)
        if (scan0 != null) {
            val scan = recoverFromBackup(sid, scan0)
            normalizeLog(sid, scan)
            val meta = scan.meta ?: SessionLogHeader(id = sid, createdAt = now, tag = tag)
            return State(meta, scan.events.size, scan.events.isNotEmpty(), now).also { track(it) }
        }
        // 全新会话：惰性（无文件、尚未物化），首个 append 才落盘。
        return State(SessionLogHeader(id = sid, createdAt = now, tag = tag), 0, false, now).also { track(it) }
    }

    /** 读取既有 header（仅用于 rebuild 保留 createdAt）；无则返回 null。 */
    private fun readMeta(sid: String): SessionLogHeader? =
        scanStreamOf(sid)?.meta

    /** 当前日志（主文件）里是否已有 message 事件。供空写守卫 [rebuild] 判断。 */
    private fun hasMessageEvents(sid: String): Boolean {
        val scan = scanStreamOf(sid) ?: return false
        return scan.events.any { ev -> ev.type == SessionEventLog.MESSAGE_TYPE }
    }

    /**
     * 以只读流扫描主日志；文件不存在 / 打开失败 / 读取异常都按「读不到」返回 null
     * （与旧 [PersistenceBackend.readRaw] 的 runCatching 口径一致，不把 IO 抖动放大成崩溃）。
     */
    private fun scanStreamOf(sid: String): LogScan? = runCatching {
        backend.openRaw(sid)?.use { SessionEventLog.scanStream(it) }
    }.getOrNull()

    /**
     * 主日志「空得可疑」时回退 `.bak`。
     *
     * 判据：主文件扫出来 **0 条事件**（只剩 header 行 / 空文件），而备份里有事件。
     * 这就是真实事故 oa-94aa2c12 的形态 —— 一次空写把 80 多条事件写成只剩 header，
     * 文件合法、非 torn tail、读路径不会报任何错。有了 `.bak` 就该自动自愈：
     * 采用备份的扫描结果并把它写回主文件（同 sessions.json 的回退纪律）。
     *
     * 只在主文件**没有**事件时回退：主文件有事件就说明它是现行有效版本，
     * 哪怕比备份少（用户主动删过消息）也不能拿旧备份去覆盖。
     */
    private fun recoverFromBackup(sid: String, scan: LogScan): LogScan {
        if (scan.events.isNotEmpty()) return scan
        val bakScan = runCatching {
            backend.openBackup(sid)?.use { SessionEventLog.scanStream(it) }
        }.getOrNull() ?: return scan
        if (bakScan.events.isEmpty()) return scan
        LogStore.w("STORE", "主日志已空（仅 header），从 .bak 恢复 ${bakScan.events.size} 条事件 sid=$sid")
        // 写回主文件：下次不用再走回退路径。保留主文件 header 的 createdAt（若可读）。
        val meta = scan.meta ?: bakScan.meta ?: SessionLogHeader(id = sid, createdAt = nowMillis(), tag = tag)
        backend.write(sid, materializeText(meta, bakScan.events))
        return LogScan(meta, bakScan.events, false, true)
    }

    /**
     * 日志自愈/迁移（读路径内完成，调用方无需再靠全量回写补课）：
     *  - torn-tail：截断崩溃半行，回写已提交前缀；
     *  - 旧格式迁移：无 header 但有事件（旧 JSON 数组 / 裸 ChatMessage JSONL）一次性重写为
     *    header+事件行。必须在此完成——后续 append 是纯追加，旧格式若不先迁移，
     *    新事件行会接在 JSON 数组结尾之后，下次扫描整体解码失败。
     */
    private fun normalizeLog(sid: String, scan: LogScan) {
        val needsRewrite = scan.tornTail || (!scan.hasHeader && scan.events.isNotEmpty())
        if (!needsRewrite) return
        val meta = scan.meta ?: SessionLogHeader(id = sid, createdAt = nowMillis(), tag = tag)
        backend.write(sid, materializeText(meta, scan.events))
    }

    /**
     * 事件行文本：写盘前先做落盘层的大字段外置（[SessionLogShrink]）。
     *
     * 三个落盘点（append / appendEvent / materializeText）都从这里出，保证无论是追加一条
     * 还是整份重写（overlayPtcCalls、rebuild、torn-tail 修复），日志里都不会再出现几十 MB 的
     * 工具原文 —— 那是把 512 MB 堆撑爆的直接原因。
     *
     * 后端不支持外置（内存/测试后端）时 [SessionLogShrink.shrink] 原样返回，行为与改动前一致。
     */
    private fun eventLineFor(sid: String, ev: SessionLogEvent): String =
        SessionEventLog.eventLine(SessionLogShrink.shrink(ev, sid, tag, backend))

    /** header 行 + 连续事件行的完整 JSONL 文本（末尾补换行）。 */
    private fun materializeText(meta: SessionLogHeader, events: List<SessionLogEvent>): String =
        buildString {
            append(SessionEventLog.headerLine(meta)).append('\n')
            for (e in events) append(eventLineFor(meta.id, e)).append('\n')
        }

    private fun track(state: State) {
        states[state.meta.id] = state
        evictIfNeeded()
    }

    /**
     * 有界淘汰，两级：
     *
     * 1. 会话**状态**数超过 [maxStates] → 整条剔除（游标一起丢，下次重新 adopt）；
     * 2. 缓存总字符超过 [maxCacheChars] → 只释放最久未访问会话的**缓存**（保留游标与 meta，避免下次重扫整份日志）。
     *
     * 第 2 级是 OOM 治理的关键：真实事故里 16 个会话各自缓存一份百 MB 历史，条目数完全没超限，堆却炸了。
     */
    private fun evictIfNeeded() {
        while (states.size > maxStates) {
            var victim: String? = null
            var victimAt = Long.MAX_VALUE
            for ((sid, st) in states) {
                if (st.lastAccessAt < victimAt) {
                    victimAt = st.lastAccessAt
                    victim = sid
                }
            }
            val target = victim ?: break
            states.remove(target)
        }
        while (totalCachedChars() > maxCacheChars) {
            var victim: State? = null
            for (st in states.values) {
                if (st.cachedMessages == null && st.cachedPtc.isEmpty()) continue
                if (victim == null || st.lastAccessAt < victim.lastAccessAt) victim = st
            }
            val target = victim ?: break
            target.cachedMessages = null
            target.cachedPtc = emptyMap()
            target.cachedLen = -1L
            target.cachedChars = 0L
        }
    }

    private fun totalCachedChars(): Long {
        var total = 0L
        for (st in states.values) total += st.cachedChars
        return total
    }

    /** 缓存体积估算：只算真正占内存的大字段（正文 / 思考 / 工具入参与结果）。 */
    private fun estimateChars(
        msgs: List<ChatMessage>,
        calls: Map<String, List<PtcToolPayload>>,
    ): Long {
        // 注意类型：命中带 toolCall 的消息时若写成 `total += Int`，Kotlin 会按
        // `Long.plus(Int)` 求值并**保持 total 不变**（编译能过、警告不拦），整份缓存体积
        // 于是恒等于「无工具消息的字符数」—— 超预算淘汰形同虚设，长会话照样堆爆。
        var total = 0L
        for (m in msgs) {
            total += m.content.length.toLong() + m.thinking.length +
                (m.toolCall?.let { it.arguments.length.toLong() + it.result.length } ?: 0L)
        }
        for (list in calls.values) {
            for (p in list) {
                total += p.arguments.length.toLong() + p.result.length + p.name.length +
                    (p.error?.length ?: 0)
            }
        }
        return total
    }

    private fun nowMillis(): Long = System.currentTimeMillis()
}
