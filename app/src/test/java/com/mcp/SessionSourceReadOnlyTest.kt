package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「子 Agent 会话只读」的契约。
 *
 * 这是**产品决定**，不是权宜之计：子会话的消息由别的执行体在写
 * （子 Agent 的 jsonl 事件流），页面这一侧的发送链路走的是主会话那一套 ——
 * 它既不会把输入投给子 Agent 的收件箱，也不会落进子会话日志。
 * 放开输入框只会让人以为「我说了但它没收到」。
 *
 * 想跟子会话接着聊的正规通道是 `send_message(agent_id=<子会话 id>)`：
 * 在跑的 steer 进去、已结算的冷恢复拉起来，会进收件箱、算进轮次、结果照常回执。
 *
 * 这三条锁住「别再为了『能续聊』把输入框放开」——续聊从来不是靠输入框实现的。
 */
class SessionSourceReadOnlyTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    @Test
    fun `挂着外部来源的会话一律只读`() {
        val t = read("app/src/main/java/com/mcp/ChatBridge.kt")
        val fn = t.substringAfter("fun isCurrentSessionReadOnly(): Boolean {")
            .lines().take(6).joinToString("\n")
        assertTrue("判据必须是「挂着外部来源」", fn.contains("sessionSources.containsKey(sid)"))
    }

    @Test
    fun `子会话来源确实登记在外部来源表里`() {
        val t = read("app/src/main/java/com/mcp/Tabs.kt")
        assertTrue("子会话必须 bindSessionSource，否则它会被当普通会话打开",
            t.contains("bindSessionSource") && t.contains("SubagentSessionSource("))
    }

    @Test
    fun `归档来源的 send 仍然是 no-op`() {
        val t = read("app/src/main/java/com/mcp/SessionSource.kt")
        assertTrue("归档会话不可发送", t.contains("归档会话不可发送（只读）"))
    }
}
