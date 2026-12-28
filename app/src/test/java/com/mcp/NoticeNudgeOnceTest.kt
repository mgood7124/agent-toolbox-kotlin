package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「同一条回执只该补一轮」的不变量。
 *
 * 现场症状：后台任务结束后，同一件事被回答了两遍——连续两条内容几乎相同的回复。
 * 成因是回执的「待处理」标记是个布尔值，而它**没有任何地方在一轮真正跑起来时清掉**：
 *
 *   写卡片置 true → 投递通路唤醒第一轮 → 第一轮跑完标记仍是 true
 *   → 收尾一看还是 true，再补一轮 → 同一件事答两遍
 *
 * 用代数替代布尔：写卡片时 +1，请求成型时追平，收尾只看两者是否相等。
 * 这一组用例锁住那条链路的三段：到货、追平、判断。
 */
class NoticeNudgeOnceTest {

    private fun chatBridge(): String = read("app/src/main/java/com/mcp/ChatBridge.kt")

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    @Test
    fun `回执待处理用代数而非布尔`() {
        val t = chatBridge()
        // 布尔标记必须彻底退休：留着它就会重新长出「谁负责清」这个无解问题。
        assertTrue("不应再有布尔标记", !t.contains("@Volatile var noticeNudgePending"))
        assertTrue("应有到货代数", t.contains("private var noticeSeq: Long"))
        assertTrue("应有已处理代数", t.contains("private var noticeHandledSeq: Long"))
        assertTrue("应有到货入账", t.contains("fun markNoticeArrived()"))
        assertTrue("应有追平", t.contains("fun markNoticesHandled()"))
        assertTrue("应有判断", t.contains("val hasUnhandledNotice: Boolean"))
    }

    @Test
    fun `写卡片时必须记一次到货`() {
        val t = chatBridge()
        val card = t.substringAfter("private fun onBackgroundNoticeCard(").lines().take(80).joinToString("\n")
        assertTrue("写卡片时应 markNoticeArrived", card.contains("markNoticeArrived()"))
    }

    @Test
    fun `请求成型即追平且必须早于队列判空`() {
        // 追平若排在 early return 之后，「没有新回执」的那一轮就不会追平 →
        // 收尾继续以为有回执 → 又补一轮。
        val t = chatBridge()
        val fn = t.substringAfter("private suspend fun claimSteeringInto(")
        val mark = fn.indexOf("markNoticesHandled()")
        val early = fn.indexOf("if (st.inboxNextStep.isEmpty()) return 0")
        assertTrue("claimSteeringInto 应追平代数", mark > 0)
        assertTrue("追平必须早于 early return", early > 0 && mark < early)
    }

    @Test
    fun `收尾补唤醒只看代数差且不就地清标记`() {
        val t = chatBridge()
        val seg = t.substringAfter("// 回执已经落在历史里（卡片），但模型还没被叫醒处理它")
            .lines().take(14).joinToString("\n")
        assertTrue("收尾应看 hasUnhandledNotice", seg.contains("hasUnhandledNotice"))
        assertTrue("收尾不得就地清标记（唤醒可能失败，清了就永久丢）",
            !seg.contains("noticeHandledSeq ="))
    }
}
