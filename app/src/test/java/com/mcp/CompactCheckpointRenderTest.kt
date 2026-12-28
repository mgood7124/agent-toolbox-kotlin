package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 压缩检查点在前端的呈现契约。
 *
 * 现场：上下文被压缩后，原生会把摘要当成一条 user 消息写进历史；
 * 前端不认它，于是画成用户气泡 —— 用户回看时看到一大段自己没打过的
 * 「以下是自动生成的对话摘要检查点…」，只会以为界面出错了。
 *
 * 关键取舍：判据必须是**内容标记**而不是 source。
 * 检查点由压缩层直接写进历史，老日志里那条消息根本没有 source 字段
 * （实测当前会话 13 条检查点全部缺 source），只按 source 判会把已有数据全漏掉。
 */
class CompactCheckpointRenderTest {

    private fun asset(name: String): String {
        val candidates = listOf(File("src/main/assets/$name"), File("../app/src/main/assets/$name"))
        val f = candidates.firstOrNull { it.exists() } ?: error("找不到资源 " + name)
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `两端历史渲染都先判检查点`() {
        for ((name, html) in listOf("chat.html" to asset("chat.html"), "chat_desktop.html" to asset("chat_desktop.html"))) {
            assertTrue("$name 缺少检查点判定函数", html.contains("function isCompactCheckpoint("))
            assertTrue("$name 缺少检查点卡片渲染", html.contains("function addHistoryCompactRow("))
            // 分支顺序：检查点必须排在通知之前判 —— 检查点的 content 里也可能带其它标记。
            val at = html.indexOf("const row = isCompactCheckpoint(m)")
            assertTrue("$name 历史渲染没接检查点分支", at > 0)
            val notice = html.indexOf("isNoticeSource(m.source)", at)
            assertTrue("$name 检查点分支必须排在通知判定之前", notice > at)
        }
    }

    @Test
    fun `判据是内容标记而不是 source`() {
        val html = asset("chat.html")
        val fn = html.substringAfter("function isCompactCheckpoint(m) {").substringBefore("\n    }")
        assertTrue("必须认内容标记", fn.contains("COMPACT_MARK"))
        // source 只作为「将来写对了更省一次字符串查找」的补充，不能是唯一判据。
        assertTrue("source 只能是补充判据", fn.contains("compaction"))
    }

    @Test
    fun `卡片只显示摘要本体`() {
        for ((name, html) in listOf("chat.html" to asset("chat.html"), "chat_desktop.html" to asset("chat_desktop.html"))) {
            assertTrue("$name 缺少摘要剥壳", html.contains("function compactSummaryBody("))
            val card = html.substringAfter("function addHistoryCompactRow(").substringBefore("\n    }\n")
            assertTrue("$name 卡片必须用剥壳后的正文", card.contains("compactSummaryBody(text)"))
            assertTrue("$name 卡片要进 messages 注册表（否则行号错位）", card.contains("messages.push(entry)"))
        }
    }
}
