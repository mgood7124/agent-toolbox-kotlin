package com.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 浏览器本地目录的**反向文件闸门**：模型要读写"电脑上的文件"时，服务端挂起一条请求，
 * 经 SSE 推给浏览器，由浏览器用 File System Access API 的目录句柄完成操作后 POST 回来。
 *
 * ## 为什么需要它（而不是复用 FsProvider）
 *
 * `FsProvider.resolveTarget` 是**同步**的，返回 [FileTarget]（本地 File / SAF DocumentFile）。
 * 浏览器句柄既不能序列化成路径，也拿不到"已经打开的文件"——它只存在于那个标签页的 JS 堆里。
 * 所以这里必须是"挂起 → 等下一条 HTTP 请求带回结果"的形态，与 [RootConfirmGate] 同构。
 *
 * ## 与 RootConfirmGate 的差别
 *
 *  - 那个等的是**用户点按钮**（人做决定）；这个等的是**浏览器的文件操作结果**（机器执行）；
 *  - 那个绑会话（sid），这个不绑会话：目录是浏览器标签页级别的，同一页面上所有会话共用；
 *  - 那个超时按用户耐心算（分钟级），这个按一次磁盘 IO 算（秒级）。
 *
 * ## 多标签页
 *
 * 请求是**广播**给所有 SSE 客户端的。只有挂载了目录的那个标签页能响应——它按 reqId 匹配、
 * 完成操作后 POST 回来。未挂载的页收到后静默忽略。同一 reqId 的重复回复只认第一条。
 */
internal object FsBridgeGate {

    private const val TAG = "WEBFS"

    /** 单次文件操作的等待上限：磁盘 IO 秒级足够，超时说明浏览器没响应（标签页关了 / 没挂载）。 */
    private const val DEFAULT_TIMEOUT_MS = 20_000L

    /** 一次待完成的请求。 */
    private class Pending(val deferred: CompletableDeferred<JSONObject>)

    /** reqId → 待完成请求。并发进入（多个工具协程 + HTTP 线程），必须用并发容器。 */
    private val pending = ConcurrentHashMap<String, Pending>()

    private val seq = AtomicLong(0)

    /** 已挂载目录的名字（浏览器回报）。null = 没有任何标签页挂载了目录。 */
    @Volatile
    private var mountedName: String? = null

    /** 事件发射口：由 WebApiServer 在启动时注入（走 SSE 广播）。 */
    @Volatile
    private var emitEvent: ((String, JSONObject) -> Unit)? = null

    /** 注入 SSE 广播。重复注入覆盖旧的（服务重启时重新接线）。 */
    fun attach(emitter: (String, JSONObject) -> Unit) {
        emitEvent = emitter
    }

    fun detach() {
        emitEvent = null
        // 断线时把所有等待中的请求一次性失败掉：不 cancel 会让工具协程挂到超时，
        // 而那时浏览器早已不在，等到底也等不到结果。
        for ((_, p) in pending) p.deferred.cancel()
        pending.clear()
    }

    /** 当前是否有标签页挂载了目录。 */
    fun isMounted(): Boolean = mountedName != null

    /** 挂载点名字（目录名），未挂载时 null。 */
    fun mountName(): String? = mountedName

    /**
     * 浏览器回报挂载成功：记下名字，让 [isMounted] 立刻为真。
     *
     * 单独一个入口而不是复用 [submit]：挂载是**状态变更**（之后所有请求都用这个句柄），
     * 不是一次请求的应答。混在一起会让"挂载"这条没有对应 pending 项而被丢弃。
     */
    fun markMounted(name: String?) {
        mountedName = name?.takeIf { it.isNotBlank() }
        LogStore.i(TAG, "浏览器目录挂载状态变更: " + (mountedName ?: "已卸载"))
    }

    /**
     * 发起一次文件操作并等待浏览器回填。
     *
     * @param op      操作名（list / read / write / delete / mkdir / move / stat / search）
     * @param payload 操作参数（path / content_base64 / target 等），原样转给浏览器
     * @return 浏览器的响应对象；超时或被取消时返回带 error 的对象——**不抛异常**，
     *         因为工具 handler 需要的是一段可读文案，而不是让整轮对话中断。
     */
    suspend fun request(op: String, payload: JSONObject, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val emitter = emitEvent
            ?: return err("浏览器文件通道未就绪：Web 服务未运行或未接入事件流")
        if (!isMounted()) {
            return err("没有可用的浏览器目录：请先在网页端点「挂载本地目录」选择要操作的文件夹")
        }
        val reqId = "fs-" + seq.incrementAndGet() + "-" + UUID.randomUUID().toString().take(8)
        val deferred = CompletableDeferred<JSONObject>()
        val entry = Pending(deferred)
        pending[reqId] = entry
        val req = JSONObject()
            .put("reqId", reqId)
            .put("op", op)
            .put("args", payload)
        try {
            LogStore.d(TAG, "请求浏览器文件操作 op=$op reqId=$reqId")
            emitter("web_fs_request", req)
            val resp = withTimeoutOrNull(timeoutMs) { deferred.await() }
            return resp ?: err("浏览器未在 " + (timeoutMs / 1000) + " 秒内响应（标签页可能已关闭，或没有授予目录权限）")
        } finally {
            // 用 remove(key, value)：可能在超时与回填之间发生过一次真实提交，
            // 那时 deferred 已经被 complete 并移走，这里再按 key 删就是误删下一条。
            pending.remove(reqId, entry)
        }
    }

    /**
     * 浏览器回填一次操作结果。
     *
     * @return true = 找到了对应的等待项（本条被采纳）；false = reqId 不存在或已超时，
     *         浏览器侧应据此提示这次操作已失效，而不是当作成功。
     */
    fun submit(reqId: String, result: JSONObject): Boolean {
        val p = pending.remove(reqId) ?: run {
            LogStore.w(TAG, "收到未知/已超时的文件回执 reqId=" + reqId)
            return false
        }
        p.deferred.complete(result)
        return true
    }

    private fun err(msg: String): JSONObject = JSONObject().put("error", msg)
}
