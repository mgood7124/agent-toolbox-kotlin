package com.mcp.ptc

import android.content.Context
import com.mcp.LogStore
import com.mcp.data.LocalStore
import com.mcp.data.persistence.PtcToolPayload
import com.mcp.toolbox.ptc.PtcDispatchEvent
import com.mcp.toolbox.ptc.PtcEventKind
import com.mcp.deepseek.AuthPrefs
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * run_code 执行期间的会话归属提示：PtcDispatchEvent 本身不带 sessionId，
 * 由 ChatBridge 在调用 run_code 前 bind、结束后 unbind，审计订阅据此把事件写进正确会话。
 */
object PtcAudit {
    @Volatile private var sid: String? = null

    fun bind(sessionId: String?) { sid = sessionId }

    /**
     * 进程级「当前绑定」，**仅供审计落盘使用**。
     *
     * 不可用于会话路由（ask_user 弹窗该投递到哪个页面）：多会话并行时后启动的
     * run_code 会覆盖这里的值，拿到的是「最后一个 bind 的」而非发起方。
     * 路由请用 run_code 执行链显式透传的 sid（见 PtcAskUserBridge.awaitUserInput）。
     */
    fun current(): String? = sid
}

/**
 * 当前 run_code 的会话 id（供工具注册处提供给 [runCodeTool]）。
 *
 * 取值优先级：执行期上下文（[currentSessionId]，由 dispatch 入口写入）→ 进程级绑定。
 * 多会话并发时后者会被别的会话 bind 覆盖，只作为历史调用点的兜底；
 * ChatBridge.executeToolAsync / JsDispatchBridge 在 dispatch 前写入执行期上下文，
 * 因此工具实现读到的一定是本次调用的发起方。
 */
fun currentRunCodeSessionId(): String? = currentSessionId()

/**
 * PTC 子调用落盘（v2：折叠进所属消息行，不再写独立审计事件）。
 *
 * 为什么改：旧实现把每次子调用写成两条 `ptc/call` / `ptc/result` 事件行，靠 parentId
 * 去和助手消息关联 —— 实际落盘 parentId 是 `runCode:<runId>:<描述>`（每次运行唯一），
 * 助手消息 id 却是 `"12"` 这类本地序号，于是这批行全部挂空：模型历史看不到（正确），
 * 界面也看不到（丢失工作痕迹），编辑/重新生成 `rebuild` 时还会被静默丢弃。
 * 现在改成「一次程序运行结束后，把本轮的 [PtcToolPayload] 折叠进那张 run_code 卡片行」
 * （[LocalStore.overlayPtcCalls]），随消息一起存活、一起重建、一起被界面回放。
 *
 * 订阅仍只在进程内做一次；日志仍打，PTC 面板照旧实时可见。
 */
object PtcAuditSink {
    private val started = AtomicBoolean(false)

    fun ensureSubscribed(context: Context, auth: AuthPrefs) {
        if (!started.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        PtcEventBus.subscribe { e ->
            val ok = e.error == null
            LogStore.d("PTC", "[" + e.callId + "] " + e.name + (if (ok) " ✓" else " ✗ " + e.error))
            // 会话归属优先取事件自带的 sid：多会话并发时进程级 PtcAudit.current() 是单值，
            // 拿到的是最后一个 bind 的会话，子调用会记到别人头上。
            val sid = e.sessionId ?: PtcAudit.current()
            if (sid.isNullOrBlank()) return@subscribe
            // 只在内存里攒：本轮的宿主卡片落盘后由 ChatBridge 调 [PtcCallSink.flush] 一次性折叠。
            PtcCallSink.record(sid, e)
        }
    }
}

/**
 * 一个会话待折叠的子调用记录：run_code 这次程序运行期间累积，结束时一次性写进那条卡片行。
 *
 * 缓冲而不是逐条落盘的原因：一次程序运行可能产生几十次子调用，逐条各写一次等于几十次
 * 全量重写（见 [LocalStore.overlayPtcCalls]）；攒到结束写一次，成本与子调用数量无关。
 */
private class PendingPtc(val since: Long) {
    val calls = ArrayList<PtcToolPayload>()
    /** callId → 已写入 calls 的下标（等 result 回来时原地补结果）。 */
    val indexOfCall = HashMap<String, Int>()
}

object PtcCallSink {
    private val lock = Any()

    /** sid → 当前正在累积的一批。 */
    private val pending = HashMap<String, PendingPtc>()

    /** 超过这个时长还没被 flush 的一批视为「宿主已经结束了」，下次 record 时直接丢弃。 */
    private const val STALE_MS = 30L * 60 * 1000

    /**
     * 记一条子调用事件（call 建条目，result 原地补结果）。
     *
     * 所属会话由订阅端按「事件自带 sid → 进程级 bind」解析后传入；这里只按 sid 分桶。
     */
    fun record(sid: String, e: PtcDispatchEvent) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val bucket = pending[sid]?.takeIf { now - it.since < STALE_MS }
                ?: PendingPtc(now).also { pending[sid] = it }

            if (e.kind != PtcEventKind.PTC_RESULT.type) {
                bucket.indexOfCall[e.callId] = bucket.calls.size
                bucket.calls.add(
                    PtcToolPayload(
                        seq = bucket.calls.size + 1,
                        name = e.name,
                        description = e.description,
                        arguments = e.arguments,
                        depth = e.depth
                    )
                )
                return
            }
            val at = bucket.indexOfCall[e.callId]
            if (at == null) {
                // 只有 result（call 行丢了，或本轮开始时程序已在跑）：据自身内容补一条
                bucket.calls.add(
                    PtcToolPayload(
                        seq = bucket.calls.size + 1,
                        name = e.name,
                        description = e.description,
                        result = e.result.orEmpty(),
                        error = e.error,
                        depth = e.depth
                    )
                )
            } else {
                val old = bucket.calls[at]
                bucket.calls[at] = old.copy(result = e.result ?: old.result, error = e.error)
            }
        }
    }

    /**
     * 把该会话累积的子调用折叠进 [messageId] 那条消息行，然后清空缓冲。
     *
     * 调用时机：那张 run_code **卡片**落盘之后（卡片本身就是这次程序运行的宿主，
     * 它的内容不会被 rebuild 丢——卡片进了历史）。必须在同一段 NonCancellable 里调用，
     * 否则用户中途停止会连已经跑完的子调用痕迹一起丢。
     *
     * @return 是否真的写进去了；false = 没有待写记录，或目标消息行还没落盘
     */
    fun flush(context: Context, auth: AuthPrefs, sid: String, messageId: String): Boolean {
        val calls = synchronized(lock) {
            val bucket = pending.remove(sid) ?: return false
            bucket.calls.toList()
        }
        if (calls.isEmpty() || messageId.isEmpty()) return false
        val tag = LocalStore.backendTag(auth.getBackend())
        return runCatching { LocalStore.overlayPtcCalls(context, tag, sid, messageId, calls) }
            .onFailure { LogStore.w("PTC", "子调用折叠失败: " + it.message) }
            .getOrDefault(false)
    }

    /** 丢弃该会话的缓冲（本轮没有落盘的宿主消息时调用，避免脏数据串到下一轮）。 */
    fun clear(sid: String) {
        synchronized(lock) { pending.remove(sid) }
    }
}
