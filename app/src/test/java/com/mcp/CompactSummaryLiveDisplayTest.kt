package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「压缩后摘要不显示，冷启动才显示」的回归契约。
 *
 * 病根：压缩只把检查点塞进 openAIMessages（内存缓冲，给模型看），历史里没有它；
 * 前端只认历史消息（renderHistoryMessage → isCompactCheckpoint → addHistoryCompactRow），
 * 于是压缩后界面上没有摘要卡片 —— 只有冷启动时 installHistory 里
 * adoptSteerOrphansFromBuffer 顺手把检查点补进历史，才显示出来。
 *
 * 修复：压缩完成时 adoptCompactionIntoHistory 把检查点写进历史并 emit compact_summary，
 * 前端 insertCompactSummaryCard 立刻画那张卡。
 */
class CompactSummaryLiveDisplayTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel)
        return f.readText().replace("\r\n", "\n")
    }

    private val bridge by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }

    @Test
    fun `压缩完成必须把检查点写进历史并通知前端`() {
        assertTrue(
            "压缩完成处必须调用 adoptCompactionIntoHistory",
            bridge.contains("adoptCompactionIntoHistory(sid, st, outcome)")
        )
        assertTrue(
            "adoptCompactionIntoHistory 必须发 compact_summary 事件",
            bridge.contains("emitFor(sid, \"compact_summary\"")
        )
        assertTrue(
            "摘要必须落进历史（addToHistory）",
            bridge.contains("addToHistory(st, ChatMessage(isUser = true, content = text, source = ContextCompactor.COMPACT_SOURCE))")
        )
    }

    @Test
    fun `摘要卡片必须插在压缩点而不是列表末尾`() {
        // 用户原话：「新生成的怎么不在摘要下面？」
        // 压缩发生在**本轮中途**（续聊请求时 tokens 超阈值）→ 本轮气泡已存在、里面已有压缩前生成的卡片。
        // appendChild 会把摘要卡片排在整个气泡之后，而后续卡片插进气泡里 → 新生成的在摘要上面。
        // 修法：有当前气泡时插到「当前文本段之后」（与 tool_call_start 同一插法），并新建文本段承接后续。
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val html = src("src/main/assets/$name")
            val start = html.indexOf("function insertCompactSummaryCard(")
            assertTrue("$name 找不到 insertCompactSummaryCard", start >= 0)
            // 函数体到下一个函数定义之前
            val end = html.indexOf("\n    function ", start + 10).takeIf { it > 0 } ?: html.length
            val body = html.substring(start, end)
            assertTrue("$name 摘要卡片必须插到当前文本段之后", body.contains("seg.el.parentNode.insertBefore(row, seg.el.nextSibling)"))
            assertTrue("$name 必须新建文本段承接后续内容", body.contains("currentAi.state.curSeg = newSeg"))
            assertTrue("$name 必须先把当前文本段固化", body.contains("renderCurSeg(currentAi.state)"))
        }
    }

    @Test
    fun `两端前端都认 compact_summary 并画摘要卡`() {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val html = src("src/main/assets/$name")
            assertTrue("$name 缺少 compact_summary 分支", html.contains("event === \"compact_summary\""))
            assertTrue("$name 缺少 insertCompactSummaryCard", html.contains("function insertCompactSummaryCard("))
            assertTrue("$name 必须复用 addHistoryCompactRow", html.contains("const row = addHistoryCompactRow(text);"))
        }
    }
}
