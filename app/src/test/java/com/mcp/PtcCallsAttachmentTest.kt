package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PTC 子调用（ptcCalls）挂载的契约。
 *
 * 真机事故（2026-12-20 02:47）：重载历史后，普通助手正文后面多出一张「程序内调用」独立卡片。
 * 根因：Tabs.messagesHistoryJsonPaginated 的 ptcCalls 兜底用 `?:` —— m: 键取不到（null）也走
 * seq 兜底，而 baseSeq 是「按位置推算的 seq」（假设 seq 从 1 连续，实际 seq 从 0 开始且有空洞）
 * → 推算错位 → 正文消息（无 toolCall）拿到别人（run_code 卡片）的 ptcCalls →
 * 前端 renderHistoryMessage 的 else 分支 → renderHistoryPtcCalls → 独立卡片。
 *
 * 锁住：id 有值时只查 m:<id> 键；seq 兜底只留给 id 为空的老日志。
 */
class PtcCallsAttachmentTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    @Test
    fun `id 有值时只查 m 键 不许用 seq 兜底错挂`() {
        val t = read("app/src/main/java/com/mcp/Tabs.kt")
        val fn = t.substringAfter("private fun messagesHistoryJsonPaginated(")
        // 兜底必须是「if (m.id.isNotEmpty()) ... else ...」，不能是 `?:`
        assertTrue(
            "id 有值只查 m: 键（否则 seq 兜底错位会把别人的 ptcCalls 挂到正文消息上）",
            fn.contains("if (m.id.isNotEmpty()) {") &&
                fn.contains("ptcCallsBySeq[com.mcp.data.persistence.ptcMsgKey(m.id)]"),
        )
        assertTrue(
            "seq 兜底只留给 id 为空的老日志",
            fn.contains("ptcCallsBySeq[com.mcp.data.persistence.ptcSeqKey(baseSeq + i)]"),
        )
    }

    @Test
    fun `分页历史（getMessagesPage）的 ptcCalls 键必须带 m 前缀`() {
        val t = read("app/src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "裸 m.id 永远取不到（map 键是 m:<id>）→ 分页历史丢 ptcCalls",
            t.contains("ptcCalls[com.mcp.data.persistence.ptcMsgKey(m.id)]"),
        )
    }
}
