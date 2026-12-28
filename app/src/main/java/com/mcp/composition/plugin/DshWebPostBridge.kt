package com.mcp.composition.plugin

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.mcp.LogStore
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 每个 WebView 独占回调目标，切会话不会把两个页面的请求串起来。 */
internal class DshWebPostBridge private constructor(view: WebView, private val alive: (WebView) -> Boolean) {
    private val target = WeakReference(view)

    companion object {
        private val main = Handler(Looper.getMainLooper())
        // 不允许 CallerRunsPolicy 把网络操作退回阻塞 JS 的桥线程。
        private val workers = ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(16),
            java.util.concurrent.ThreadFactory { task -> Thread(task, "dsh-plugin-web-post").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }

        fun attach(view: WebView, alive: (WebView) -> Boolean) {
            view.addJavascriptInterface(DshWebPostBridge(view, alive), "DshWebBridge")
        }
    }

    @JavascriptInterface
    fun dshWebPostAsync(path: String, body: String, callbackId: String): Boolean {
        val queuedAt = SystemClock.elapsedRealtime()
        return try {
            workers.execute {
                // JS 在 30 秒后放弃等待。为连接与读取留出时间，过期的排队任务不再发出。
                val result = try {
                    if (SystemClock.elapsedRealtime() - queuedAt > 10_000L) {
                        JSONObject().put("error", "插件请求排队超时").toString()
                    } else DshRuntime.webPost(path, body)
                } catch (e: Exception) {
                    JSONObject().put("error", e.message ?: "插件请求失败").toString()
                }
                val js = "window.__dshWebPostResolve && window.__dshWebPostResolve(" +
                    JSONObject.quote(callbackId) + "," + JSONObject.quote(result) + ")"
                main.post {
                    val view = target.get() ?: return@post
                    if (alive(view)) runCatching { view.evaluateJavascript(js, null) }
                        .onFailure { LogStore.w("DSH", "插件回调失败：" + it.javaClass.simpleName) }
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }
}
