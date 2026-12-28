package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 后台回执「看得见、传得到」的两条不变量。
 *
 * 现场症状：后台任务/子 Agent 结算后卡片已落盘，界面上却什么都没有，
 * 模型那一轮也像没收到回执。三个独立成因，这里锁住能在 JVM 里静态验证的部分：
 *
 *  1. 前端：回执卡片分支排在「没有承载气泡就 return」之后 —— 用户没在对话时
 *     根本没有承载气泡，事件整条被丢弃；
 *  2. 后端：先发唤醒、后写卡片 —— 唤醒是异步的，模型拼请求时卡片可能还没进历史，
 *     看到的就是「被告知有回执、回执却不在请求里」；
 *  3. 后端：写卡片用 state()，会话态被淘汰时直接 return —— 静默不落盘。
 *
 * 用源码契约测试是刻意的：本仓没有 Robolectric，WebView 与 ChatBridge 都跑不起来；
 * 而这三条都是**顺序**性质的不变量，读源码正好能锁。
 */
class BackgroundNoticeReachTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    @Test
    fun `前端两端都能在无承载气泡时补建回执气泡`() {
        for (f in listOf("app/src/main/assets/chat.html", "app/src/main/assets/chat_desktop.html")) {
            val t = read(f)
            assertTrue("$f 缺少 ensureNoticeBubble", t.contains("function ensureNoticeBubble()"))
            assertTrue("$f 未调用 ensureNoticeBubble", t.contains("ensureNoticeBubble();"))
            // 补建必须排在守卫之前，否则事件照旧被丢掉。
            val guard = t.indexOf("  if (!currentAi) return;")
            val patch = t.indexOf("ensureNoticeBubble();")
            assertTrue("$f 找不到 currentAi 守卫", guard > 0)
            assertTrue("$f 补建必须排在 currentAi 守卫之前", patch in 0 until guard)
        }
    }

    @Test
    fun `补建气泡不得把界面置成生成中`() {
        // 置 busy / setSendMode("stop") 会让按钮变成「停止」，
        // 而它停的是一个早已结束的后台任务 —— 用户点了什么也不会发生。
        for (f in listOf("app/src/main/assets/chat.html", "app/src/main/assets/chat_desktop.html")) {
            val t = read(f)
            val body = t.substringAfter("function ensureNoticeBubble()").substringBefore("\n}")
            assertTrue("$f 补建不得置 busy", !body.contains("busy = true"))
            assertTrue("$f 补建不得改按钮", !body.contains("setSendMode"))
            assertTrue("$f 补建不得标成在收流", !body.contains("streamActive = true"))
        }
    }

    @Test
    fun `后端必须先落卡片再叫醒模型`() {
        val t = read("app/src/main/java/com/mcp/agent/subagent/AppSubagentBridge.kt")
        val publish = t.substringAfter("fun publish(sessionId: String, text: String").substringBefore("fun drain(")
        val notify = publish.indexOf("for (l in listeners)")
        val wake = publish.indexOf("requestWake(sessionId, body)")
        assertTrue("publish 里应有落卡片", notify > 0)
        assertTrue("publish 里应请求唤醒", wake > 0)
        assertTrue("必须先落卡片再唤醒（唤醒是异步的，反了模型就看不到回执）", notify < wake)
    }

    @Test
    fun `回执落盘不得因会话态缺失而丢弃`() {
        // 会话态有界淘汰（16 个），而后台任务结束的时刻与「用户在哪个会话」无关。
        // 用会返回 null 的 state() 就成了：拿不到 → 直接 return → 静默不落盘。
        val t = read("app/src/main/java/com/mcp/ChatBridge.kt")
        for (fn in listOf("onBackgroundNoticeCard", "onAgentResultNotice")) {
            // 只取函数开头若干行：区间若一路截到下一个 private fun，会把后面
            // 别的函数的 state() 也卷进来（正好含同一条语句），断言就假失败了。
            val body = t.substringAfter("private fun $fn(").lines().take(24).joinToString("\n")
            assertTrue("$fn 区间没截到内容", body.isNotBlank())
            assertTrue("$fn 不得用会返回 null 的 state() 后直接 return",
                !body.contains("val st = state(sid) ?: return"))
            assertTrue("$fn 应改用 stateFor", body.contains("stateFor(sid)"))
        }
    }
}
