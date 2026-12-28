package com.mcp.wechat

import android.content.Context
import com.mcp.ChatBridge
import com.mcp.LogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * 把「App 会话里正在生成的工具调用」推到微信（调用工具: xxx / 完成 / 失败）。
 *
 * 为什么需要它：微信通道原来只在「微信收到消息 → reply → 走 LLM → notifyToolCall」这条链上发进度。
 * 用户在 App 里打开一个会话、让它跑工具时，那条链根本没被触发 —— 微信端什么也收不到。
 * 现在补一条：订阅进程级流事件（[ChatBridge.StreamListener]），
 * 当 sid == 微信当前选中的会话时，把标题发到该微信聊天窗口。
 *
 * 只推「微信选中的那个会话」：别的会话在跑不打扰用户。
 *
 * 注册时机：App.onCreate（[com.mcp.App]）—— 不能只在设置页注册，否则重启后
 * 没进过设置页就一条都不推。
 *
 * 入站上下文（accountId / fromUserId / contextToken）由 [OpenClawWeChat.handleMessage]
 * 每条入站消息刷新（[rememberIncoming]），不依赖设置页存活。
 */
object WeixinPushBridge {

    private const val TAG = "Weixin"

    /** 最近一次微信入站消息的上下文（推回同一个聊天窗口要用）。 */
    @Volatile private var accountId: String = ""
    @Volatile private var fromUserId: String = ""
    @Volatile private var contextToken: String? = null

    /** 已注册的流监听（字段持有：lambda 每次求值都是新对象，移除会匹配不上）。 */
    @Volatile private var listener: ChatBridge.StreamListener? = null

    /** 注册锁：ensureRegistered 的 check-then-act 必须原子，否则并发会注册两次。 */
    private val registerLock = Any()

    /** 推送用协程作用域（sendText 是 suspend，而流事件回调是同步的）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 由 [OpenClawWeChat.handleMessage] 每条入站消息调用：刷新「推回哪个聊天窗口」。 */
    fun rememberIncoming(accountId: String, fromUserId: String, contextToken: String?) {
        this.accountId = accountId
        this.fromUserId = fromUserId
        this.contextToken = contextToken
    }

    /** 幂等注册（App.onCreate 调一次；重复调不会多挂）。 */
    fun ensureRegistered(context: Context) {
        synchronized(registerLock) {
            if (listener != null) return
            val appCtx = context.applicationContext
            val l = ChatBridge.StreamListener { _, sid, event, data ->
                if (sid == null) return@StreamListener
                // 2026-12 用户要求：**不推工具进度，改推流式正文**（微信每条用户消息只有约
                // 10 条 sendmessage 额度，10 次工具调用各推 1 条会把额度用光 → 最终回复被拒
                // ret=-2 prepare failed）。正文按节流推，额度留 1 条给最终回复。
                when (event) {
                    "content" -> onContentDelta(appCtx, sid, data)
                    "done", "error", "stopped" -> flushContent(appCtx, sid)
                }
            }
            listener = l
            ChatBridge.addStreamListener(l)
        }
    }

    /** 当前微信选中的会话是否就是 sid（不是就不推）。 */
    private fun isSelectedSession(context: Context, sid: String): Boolean {
        val acc = accountId
        val to = fromUserId
        if (acc.isEmpty() || to.isEmpty()) return false
        val selected = WeixinConversationGuide.selectedSessionIdStatic(context, acc, to)
        return selected != null && selected == sid
    }

    /** 把一条文本推到微信（查 sendText 的 isOk，失败落日志，不抛）。 */
    private suspend fun push(context: Context, acc: String, to: String, text: String, tok: String?) {
        val a = OpenClawWeChat.listAccounts(context).firstOrNull { it.accountId == acc } ?: return
        val resp = OpenClawWeChat.sendText(context, a, to, text, tok)
        if (!resp.isOk) {
            LogStore.w(TAG, "推送失败 ret=${resp.ret} err=${resp.errmsg}")
            OpenClawWeChat.wxFileLog("推送失败 ret=${resp.ret} err=${resp.errmsg}")
        }
    }

    /** 流式正文的节流间隔：每 3 秒推一条（微信不能编辑消息，推多条就是多条独立消息）。 */
    private const val CONTENT_PUSH_INTERVAL_MS = 3_000L

    /** 正文累积缓冲（按 sid）：content delta 拼进来，节流到点再推。 */
    private val contentBuf = java.util.concurrent.ConcurrentHashMap<String, StringBuilder>()
    /** 上次推送时间（按 sid）。 */
    private val lastPushAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 流式正文：累积到缓冲，节流（每 3 秒）推一条到微信。 */
    private fun onContentDelta(context: Context, sid: String, data: String) {
        if (!isSelectedSession(context, sid)) return
        val delta = runCatching { JSONObject(data).optString("delta") }.getOrNull().orEmpty()
        if (delta.isEmpty()) return
        val buf = contentBuf.computeIfAbsent(sid) { StringBuilder() }
        synchronized(buf) { buf.append(delta) }
        val now = System.currentTimeMillis()
        val last = lastPushAt[sid] ?: 0L
        if (now - last < CONTENT_PUSH_INTERVAL_MS) return
        lastPushAt[sid] = now
        val text = synchronized(buf) {
            if (buf.isEmpty()) return
            val t = buf.toString()
            buf.setLength(0)
            t
        }
        if (text.isBlank()) return
        val acc = accountId; val to = fromUserId; val tok = contextToken
        scope.launch {
            runCatching {
                OpenClawWeChat.wxFileLog("推送正文到微信: ${text.take(40)}")
                withTimeout(20_000L) { push(context, acc, to, text, tok) }
            }.onFailure { LogStore.w(TAG, "推送正文失败（已忽略）: ${it.message?.take(120)}") }
        }
    }

    /** 流结束：把还没推出去的正文尾巴 flush 掉（节流窗口内累积的那段）。 */
    private fun flushContent(context: Context, sid: String) {
        val buf = contentBuf.remove(sid) ?: return
        lastPushAt.remove(sid)
        val text = synchronized(buf) { buf.toString() }
        if (text.isBlank()) return
        val acc = accountId; val to = fromUserId; val tok = contextToken
        scope.launch {
            runCatching {
                OpenClawWeChat.wxFileLog("推送正文尾巴到微信: ${text.take(40)}")
                withTimeout(20_000L) { push(context, acc, to, text, tok) }
            }.onFailure { LogStore.w(TAG, "推送正文尾巴失败（已忽略）: ${it.message?.take(120)}") }
        }
    }

}
