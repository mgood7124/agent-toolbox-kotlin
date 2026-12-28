package com.mcp.ptc

import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 执行期会话上下文：**本次工具/PTC 子调用属于哪个会话**。
 *
 * 为什么需要它（多会话并发下的硬伤）：
 * 会话归属原先只有进程级单值 [PtcAudit]（`@Volatile var sid`，最后一个 bind 的赢）。
 * 单线程时代它只是「审计落错会话」的观感问题；[js 线程池]真正并行之后，它变成了
 * **功能性错误**：
 *  - 会话 A 执行到一半，会话 B 开始执行并 bind，B 的子调用会读到 A 的持久 shell；
 *  - A 点「停止」查的是 B 的取消桶，或反之——互杀；
 *  - PTC 子调用事件落进别人的会话日志。
 *
 * 因此路由一律改为**沿执行链显式透传 sid**，并在每个执行边界把它写进本上下文：
 *  - 模型直调：[com.mcp.ChatBridge.executeToolAsync] 用 [SessionElement] 包住 dispatch；
 *  - PTC 子调用（JS）：[com.mcp.ptc.JsEngine.JsDispatchBridge] 同步包住 dispatch；
 *  - PTC 子调用（python/node）：[com.mcp.ptc.PtcBridge] 用 [SessionElement] 包住 dispatch。
 *
 * [SessionElement] 同时是协程上下文元素与 [ThreadContextElement]：挂起换线程后
 * 值会跟着迁移，工具本体（可能在任何线程、任何线程池上跑）读到的仍是**发起方**会话。
 *
 * 读法统一走 [currentSessionId]；[PtcAudit] 仅作为历史调用点的兜底，不再是唯一真相。
 */
object SessionCtx {

    /** 线程级载体。公开 inline 的 [with] 需要它可访问，故标 [PublishedApi]。 */
    @PublishedApi
    internal val local = ThreadLocal<String?>()

    /** 当前线程所属会话（未设置时 null）。 */
    fun current(): String? = local.get()

    /**
     * 在**当前线程**上绑定会话并执行 [block]，返回后恢复原值。
     *
     * 只用于**全程同步、不挂起**的路径（Rhino JS 子调用在 ptc-js 线程上同步跑完）。
     * 会挂起的路径请用 [SessionElement] + `withContext`，否则 ThreadLocal 会在挂起
     * 换线程后失效（读到 null，退回全局单值——等于没修）。
     */
    inline fun <T> with(sessionId: String?, block: () -> T): T {
        val prev = local.get()
        local.set(sessionId?.takeIf { it.isNotBlank() })
        try {
            return block()
        } finally {
            local.set(prev)
        }
    }
}

/**
 * 挂起路径的会话上下文元素：进 `withContext` 即绑定，随协程跨线程迁移。
 *
 * 用法：`withContext(SessionElement(sid)) { toolbox.dispatch(...) }`。
 */
// key 必须经构造参数传入：companion object Key 在**基类实参位置**不可直接引用
// （此时 companion 尚未初始化，Kotlin 报「does not have a companion object, so it
// cannot be used as an expression」）。标准写法是私有主构造收key + 次构造传 Key。
class SessionElement private constructor(
    key: CoroutineContext.Key<SessionElement>,
    private val sid: String?,
) : ThreadContextElement<String?>, AbstractCoroutineContextElement(key) {

    constructor(sid: String?) : this(Key, sid)

    companion object Key : CoroutineContext.Key<SessionElement>

    override fun updateThreadContext(context: CoroutineContext): String? {
        val old = SessionCtx.local.get()
        SessionCtx.local.set(sid?.takeIf { it.isNotBlank() })
        return old
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
        SessionCtx.local.set(oldState)
    }
}

/**
 * 当前执行所属会话：优先执行期上下文（准确），其次回退进程级 [PtcAudit] 绑定（历史调用点）。
 *
 * 供工具实现按会话取状态用（如持久 shell 分桶、预设白名单）。
 */
fun currentSessionId(): String? = SessionCtx.current() ?: PtcAudit.current()
