package com.mcp.apifwd

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * `/v1` 的并发闸门。
 *
 * ## 为什么要按对话互斥
 * 同一对话的两个并发请求会同时读到同一个锚点、各自发出请求，
 * 而服务端返回的 MessageId 会把锚点**交替覆盖** —— 结果是服务端消息树分叉、
 * 两边都丢历史。串行化是按对话粒度的最小必要保护。
 *
 * ## 为什么还要全局上限
 * 外部客户端可能开几十路并发。上游烧的是**用户自己的额度**，
 * 无上限会让一次误配置直接打空配额，也把手机网络打满。
 *
 * ## 加锁顺序：先按会话，再抢全局
 * 反过来的话，8 个同会话请求会先把全局槽位全部占住（拿着号等座），
 * 其它会话一律 429 —— 一个会话的队头阻塞变成全局饥饿。
 *
 * ## 两把锁都必须有超时
 * 旧实现按会话用 `acquire()` 无限等：若前一个请求卡在上游（最长 280s），
 * 后续同会话请求会一直挂到客户端自己超时，而它攥着的全局槽位白占。
 * 现在两段等待都有上限，超了就回 429 让客户端退避（语义与全局满一致）。
 *
 * ## 槽位必须能回收
 * 会话键来自外部（X-Conversation-Id / body.session_id）。旧实现的
 * `ConcurrentHashMap<String, Semaphore>` 只增不删，客户端每换一个随机 id
 * 就永久多一个对象 —— 长跑的慢泄漏。现在按「在册调用数」计数，归零即摘除。
 *
 * ## 已知不足：这不是"在途 join"
 * 设计文档 §7.10 的决策是「同 key + 同 turn 指纹正在跑 → join（同一个流喂给两个请求）」。
 * 本实现只做到**串行化**：第二个请求排队，等第一个跑完后按"已完成"走重新生成路径。
 * 好处是**正确性**（不撕裂锚点、不并发跑两次），代价是超时重试仍会多花一次生成。
 * 真正的 join 需要跨请求共享一个上游流与事件缓冲，留待后续。
 */
internal object CompatConcurrency {

    /** 同时进行的 /v1 请求上限。 */
    const val MAX_CONCURRENT = 8

    /** 取槽位的等待上限：超过就回 429，让客户端自己退避。 */
    private const val ACQUIRE_TIMEOUT_SEC = 5L

    private val global = Semaphore(MAX_CONCURRENT, true)

    /** 单个会话键的互斥位 + 在册调用数（持有者与排队者都算）。 */
    private class Slot {
        val sem = Semaphore(1, true)
        var refs = 0
    }

    private val registry = HashMap<String, Slot>()

    /**
     * 在闸门内执行 [block]。
     *
     * @return null 表示**闸门已满 / 同会话有在途请求**，调用方应回 429 + `Retry-After`。
     */
    fun <T> run(convKey: String, block: () -> T): T? = run(convKey, ACQUIRE_TIMEOUT_SEC, block)

    /** 带显式等待上限的 [run]（测试用；生产走默认值）。 */
    internal fun <T> run(convKey: String, acquireTimeoutSec: Long, block: () -> T): T? {
        val slot = register(convKey)
        var keyLocked = false
        try {
            if (!slot.sem.tryAcquire(acquireTimeoutSec, TimeUnit.SECONDS)) return null
            keyLocked = true
            if (!global.tryAcquire(acquireTimeoutSec, TimeUnit.SECONDS)) return null
            try {
                return block()
            } finally {
                global.release()
            }
        } finally {
            if (keyLocked) slot.sem.release()
            unregister(convKey, slot)
        }
    }

    private fun register(convKey: String): Slot = synchronized(registry) {
        val slot = registry.getOrPut(convKey) { Slot() }
        slot.refs++
        slot
    }

    private fun unregister(convKey: String, slot: Slot) {
        synchronized(registry) {
            slot.refs--
            // 归零且锁在位（availablePermits == 1 表示没人持有）才能摘除：
            // 否则并发调用可能拿到「已摘掉的旧 Slot」和「新建的 Slot」两把不同的锁。
            if (slot.refs == 0 && slot.sem.availablePermits() == 1 && registry[convKey] === slot) {
                registry.remove(convKey)
            }
        }
    }

    /** 仅测试用：当前仍在册的会话键数量。 */
    internal fun trackedKeyCount(): Int = synchronized(registry) { registry.size }
}
