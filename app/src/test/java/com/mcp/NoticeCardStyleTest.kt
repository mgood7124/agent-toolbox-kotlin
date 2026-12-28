package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 后台回执 / 压缩摘要与「任务回报」工具卡同一套外观的源码契约。
 *
 * 现场：任务回报是 agent_notice 工具卡（.tool-call 紫边卡片，绿色标题行、点击展开），
 * 而「子 Agent 回报」是独立通知块、「上下文压缩摘要」是居中灰卡，三种样子各画各的。
 * 现在三者统一走 makeNoticeCard：标题行常显、正文默认折叠，点击展开/收起。
 */
class NoticeCardStyleTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun html(name: String): String =
        File(repoRoot(), "app/src/main/assets/$name").readText().replace("\r\n", "\n")

    @Test
    fun `回执与压缩摘要统一使用工具卡样式`() {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val src = html(name)
            assertTrue("$name 缺少统一卡片 makeNoticeCard", src.contains("function makeNoticeCard("))
            assertTrue("$name 缺少通知标题拆分 splitNoticeBody", src.contains("function splitNoticeBody("))
            val card = src.substringAfter("function makeNoticeCard(").substringBefore("\n    }")
            assertTrue("$name 的卡片必须复用 .tool-call 样式", card.contains("tool-call collapsed"))
            assertTrue("$name 的卡片标题必须与工具卡同色", card.contains("tc-name tc-ok"))
            assertTrue("$name 的卡片正文必须默认折叠", card.contains("tc-body"))
            for (fn in listOf("addHistoryCompactRow", "addHistoryNoticeRow", "appendNoticeBlock", "appendNoticeRow")) {
                if (!src.contains("function $fn(")) continue
                val body = src.substringAfter("function $fn(").substringBefore("\n    }")
                assertTrue("$name 的 $fn 没有走统一卡片 makeNoticeCard", body.contains("makeNoticeCard("))
            }
            assertTrue("$name 不应再吃回旧的 notice-block 样式", !src.contains("notice-block"))
        }
    }
}
