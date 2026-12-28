package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 多会话并行（含手机 ⇄ 桌面同时发消息）的逻辑回归测试。
 *
 * 三条被修掉的并行缺陷，任一回归都会出现可复现的用户可见故障：
 *  1) **事件串会话**：非流事件（错误 / 工具卡片回填）原先只推 frontWebView，A 会话后台
 *     发送失败会在 B 会话页面弹出「发送失败」；桌面多标签同理（sid=null 时 SSE 过滤失效）。
 *     修法：emitFor(sid, ...) 按会话归属路由（自己的池中页面 → 前台页面 → 丢弃）。
 *  2) **同会话双流**：isBusy 的「检查」与「置位」之间隔着整个请求构造过程，
 *     两个并发请求都通过检查、各起一条 SSE 流，交错写同一份 history。
 *     修法：claimSend 在锁内一次完成「检查 + 置位」，且在任何挂起点之前调用。
 *  3) **打挂已销毁 WebView**：事件可经 wv.post 从 IO 线程投递，排队期间页面可能已被
 *     LRU 淘汰并 destroy()；onPageFinished 也可能在淘汰后才回调。
 *     修法：destroyedWebViews 登记 + post 落地前复查 + onPageFinished 校验池归属。
 * 另有一条体验修复：后台会话的事件直接投给它**自己的**池中页面（sessionWebViewProvider），
 * 不再一律标脏、切回时拆页重建（丢输入框内容与滚动位置）。
 */
class MultiSessionParallelTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val bridge: String by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }
    private val tabs: String by lazy { src("src/main/java/com/mcp/Tabs.kt") }

    /** 取 [marker] 之后 [len] 字符的片段（与 MobileViewResilienceTest 同款做法）。 */
    private fun block(from: String, marker: String, len: Int = 2200): String {
        val at = from.indexOf(marker)
        assertTrue("找不到片段: " + marker, at > 0)
        return from.substring(at, minOf(from.length, at + len))
    }

    // ── 1) 同会话双流：发送权必须原子取得 ─────────────────────────────────

    @Test
    fun `发送权检查与置位必须在同一把锁内完成`() {
        assertTrue(
            "SessionState 缺少发送权锁（检查与置位之间隔着请求构造 → 同会话可起两条流）",
            bridge.contains("val sendLock = Any()")
        )
        val claim = block(bridge, "private fun claimSend(st: SessionState): Boolean", 500)
        assertTrue("claimSend 必须在 sendLock 内检查", claim.contains("synchronized(st.sendLock)"))
        assertTrue("claimSend 必须在锁内置位 isBusy", claim.contains("st.isBusy = true"))
        assertTrue("已有在途请求时 claimSend 必须返回 false", claim.contains("return false"))
    }

    @Test
    fun `三个发送入口都在挂起点之前 claimSend`() {
        // 发送 / 重新生成 / 编辑重发：任一路径漏了 claim 都能起第二条流
        for (entry in listOf(
            "private suspend fun innerSendMessage(",
            "private suspend fun innerRegenerate(",
            "private suspend fun innerEditMessage("
        )) {
            // 窗口取大些：函数体随功能增长，窗口过紧会让断言退化成「找不到 claimSend」的假失败。
            val body = block(bridge, entry, 3600)
            val claimAt = body.indexOf("claimSend(st)")
            assertTrue("$entry 未调用 claimSend（同会话双流的入口）", claimAt > 0)
            // 兼容两种顺序写法：claim 在前，或在 ensureOpenAIContextSeeded 之前
            val seedAt = body.indexOf("ensureOpenAIContextSeeded(sid)")
            if (seedAt > 0) {
                assertTrue("$entry 的 claimSend 必须早于 ensureOpenAIContextSeeded", claimAt < seedAt)
            }
        }
        // 旧写法「先 if (st.isBusy) return，末尾再 st.isBusy = true」必须消失
        assertTrue(
            "innerSendMessage 仍保留非原子的 isBusy 检查",
            !block(bridge, "private suspend fun innerSendMessage(", 1600)
                .contains("if (st.isBusy) {")
        )
    }

    @Test
    fun `自动唤醒只能占一次发送权，且失败要放回槽位`() {
        // 唤醒在 sendMessageFor 里已经 claimSend 过一次；innerSendMessage 再抢一次必然失败，
        // 于是「回执已在队列、唤醒却永远开不出轮」。两处必须成对：
        // 入口抢一次 + 进 innerSendMessage 时不再重抢（claimLock = false）。
        // 窗口覆盖到 launchSend 尾部的 innerSendMessage 调用（claimLock = !autoWake）。
        val send = block(bridge, "internal fun sendMessageFor(", 4000)
        assertTrue(
            "唤醒入口没有先占发送权",
            send.contains("if (autoWake) {") && send.contains("claimSend(st)")
        )
        assertTrue(
            "唤醒轮进入 innerSendMessage 时又抢了一次发送权（必然失败、回执永远叫不醒模型）",
            send.contains("claimLock = !autoWake")
        )
        // 抢不到发送权时 autoWakeInFlight 必须放开 + 留延后重试。
        // 重试已挪进 sendMessageFor 的唤醒入口（launchSend 里 claimSend 失败的那一支）——
        // onAgentAutoWake 只负责 grep 冒烟检查，不再在函数体内直接排重试。
        assertTrue("唤醒入口抢不到发送权时未留重试", send.contains("scheduleWakeRetry(sid0)"))
        assertTrue("唤醒入口抢不到槽位时未放掉 autoWakeInFlight", send.contains("st.autoWakeInFlight.set(false)"))
        assertTrue(
            "autoWakeInFlight 字段被删了？",
            bridge.contains("val autoWakeInFlight = java.util.concurrent.atomic.AtomicBoolean(false)")
        )
        // 一处失败就再没人放槽位：发送被拒 / 早退分支都必须复位
        val inner = block(bridge, "private suspend fun innerSendMessage(", 6000)
        assertTrue(
            "innerSendMessage 的发送被拒分支没放掉唤醒槽位（之后回执永远叫不醒）",
            // 分支里必须成对：放槽位 + 延后重试，否则回执只能等下一次偶然的提问。
            inner.contains("st.autoWakeInFlight.set(false)") && inner.contains("scheduleWakeRetry(sid)")
        )
    }

    // ── 2) 非流事件不得串会话 ─────────────────────────────────────────────

    @Test
    fun `非流事件按会话归属路由`() {
        val emitFor = block(bridge, "private fun emitFor(sid: String?, event: String, data: JSONObject)", 700)
        assertTrue("emitFor 必须带上 sid 给 SSE（桌面多标签据此过滤）", emitFor.contains("onWebEvent?.invoke(sid, event"))
        assertTrue("emitFor 必须先取该会话自己的池中页面", emitFor.contains("sessionWebViewProvider?.invoke(it)"))
        assertTrue("emitFor 无自有页面时才退回前台页面", emitFor.contains("sid == currentSessionId"))
        // 发送路径的报错必须走 emitFor，而不是裸 emit（会弹到别的会话页面）
        val send = block(bridge, "internal fun sendMessageFor(", 3000)
        assertTrue("sendMessageFor 的 busy 错误未按会话路由", send.contains("emitFor(sid0, \"error\""))
        assertTrue(
            "sendMessageFor 仍用裸 emit 回传发送失败",
            !send.contains("emit(\"error\", JSONObject().put(\"message\", \"发送失败")
        )
    }

    // ── 3) 后台会话投给它自己的页面（体验）+ 不碰已销毁页面（稳定） ────────

    @Test
    fun `后台会话优先投递到自己的池中页面`() {
        val stream = block(bridge, "private fun emitStream(sid: String?, event: String, data: JSONObject)", 1200)
        assertTrue("emitStream 未尝试直投该会话自己的页面", stream.contains("pushToOwnWebView(sid, event, data.toString())"))
        assertTrue("emitStream 池中无页面时仍须标脏重建", stream.contains("onOffstageStreamEvent?.invoke(sid)"))
        val helper = block(bridge, "private fun pushToOwnWebView(sid: String, event: String, dataJson: String)", 700)
        assertTrue("直投助手未按会话取页面", helper.contains("sessionWebViewProvider?.invoke(sid)"))
        assertTrue("投给自己页面时必须允许未挂载（后台页面不在容器里）", helper.contains("allowDetached = true"))
        // 对端发起的流同样按会话投递
        val foreign = block(bridge, "private fun onForeignStreamEvent(", 1100)
        assertTrue("对端流未尝试直投给它自己的页面", foreign.contains("pushToOwnWebView(sid, event, data)"))
    }

    @Test
    fun `绝不向已销毁的 WebView 投递`() {
        // 窗口给到 1400：投递函数改成多行签名（带返回值）后，900 字符够不到 wv.post {。
        // 断言意图不变 —— 仍然要求「投递前检查 + post 内复查」这两处都在函数体内。
        val push = block(bridge, "private fun pushToWebView(", 1400)
        assertTrue("投递前未检查 destroyedWebViews", push.contains("destroyedWebViews.contains(wv)"))
        assertTrue("post 落地前的复查丢失（会命中已 destroy 的页面）", push.contains("wv.post {"))
        // 计数：投递前 + post 内各一次，共至少 2 次检查
        val n = Regex("destroyedWebViews.contains\\(wv\\)").findAll(push).count()
        assertTrue("destroyedWebViews 复查次数不足（当前 $n）", n >= 2)
        assertTrue(
            "ChatBridge 未暴露销毁登记入口",
            bridge.contains("internal fun onWebViewDestroyed(wv: WebView)")
        )
        assertTrue(
            "销毁登记必须摘掉前台指针（否则残留已销毁 WebView）",
            block(bridge, "internal fun onWebViewDestroyed(wv: WebView)", 300).contains("frontWebView === wv")
        )
    }

    // ── 4) Tabs 侧：池状态并发安全 + 就绪登记 + 淘汰通知 ──────────────────

    @Test
    fun `页面就绪表可跨线程读且登记对应 WebView`() {
        assertTrue(
            "就绪表必须并发安全（IO 线程按会话查页面 / 主线程增删）",
            tabs.contains("private val readyWebViews = java.util.concurrent.ConcurrentHashMap<String, WebView>()")
        )
        assertTrue("webLoaded 必须改读并发就绪表", tabs.contains("readyWebViews.containsKey(sid)"))
        assertTrue("旧的非并发 loadedSids 必须消失", !tabs.contains("loadedSids"))
        assertTrue("onPageFinished 未把 sid → WebView 登记进就绪表", tabs.contains("readyWebViews[sid] = view"))
    }

    @Test
    fun `事件直投入口与淘汰通知都接上了`() {
        assertTrue(
            "Tabs 未注入 sessionWebViewProvider（后台会话就不再有实时页面）",
            tabs.contains("chatBridge?.sessionWebViewProvider = { sid -> readyWebViews[sid] }")
        )
        val teardown = block(tabs, "private fun teardownWebView(sid: String)", 700)
        assertTrue("淘汰后未从就绪表摘除", teardown.contains("readyWebViews.remove(sid)"))
        assertTrue("淘汰后未通知 ChatBridge 登记销毁", teardown.contains("chatBridge?.onWebViewDestroyed(wv)"))
        val pageFinished = block(tabs, "override fun onPageFinished(", 900)
        assertTrue(
            "onPageFinished 未校验池归属（淘汰后回调会对着已销毁页面注入历史）",
            pageFinished.contains("webViewPool[sid] !== view")
        )
    }
}
