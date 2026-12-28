package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「正常聊天凭空冒出『分支 2/2 / 3/3』」的防回归测试。
 *
 * 根因：历史分页用「从末尾倒数 offset」。翻页期间会话继续增长（正常聊天的新消息、
 * 流式回复落盘），同一个 offset 返回的窗口会整体漂移，与已加载页**重叠**；重叠的
 * 每条消息被再次注册进 messages，同一个 id 在同一个父下出现两份，turnsOf 判成
 * 「同父多轮」→ 每个气泡都挂上分支切换器（内容相同所以看起来没重复）。
 *
 * 修法（三处都要在）：
 *  1. 前端按「已加载的最老消息 id」做锚点分页（getMessagesBefore / beforeId）；
 *  2. 前端对分页结果按 id 去重，且 offset 游标按服务端窗口大小推进；
 *  3. buildTree 对同 id 节点只认第一条（兜底自愈，已污染的页面也能立刻恢复）。
 */
class HistoryPaginationBranchTest {

    private fun text(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() } ?: error("找不到 " + rel)
        return f.readText().replace("\r\n", "\n")
    }

    private val mobile: String by lazy { text("src/main/assets/chat.html") }
    private val desktop: String by lazy { text("src/main/assets/chat_desktop.html") }

    @Test
    fun `分页必须走锚点口径而不是从末尾倒数`() {
        assertTrue("移动端上拉分页要调用 getMessagesBefore", mobile.contains("getMessagesBefore(sid, anchorId, limit)"))
        assertTrue("桌面端上拉分页要带 beforeId", desktop.contains("beforeId="))
        assertTrue("桌面端上拉分页要有锚点来源", desktop.contains("anchorId"))
        assertFalse("移动端分页不得再用未去重的旧调用直接渲染", mobile.contains("const list = payload.messages || [];"))
    }

    @Test
    fun `分页结果要按 id 去重且游标按窗口推进`() {
        for ((name, src) in listOf("chat.html" to mobile, "chat_desktop.html" to desktop)) {
            val a = src.indexOf("function loadOlderMessages")
            assertTrue("$name 找不到 loadOlderMessages", a >= 0)
            val b = src.indexOf("window.onHistory = function", a)
            assertTrue("$name 找不到 loadOlderMessages 结尾", b > a)
            val fn = src.substring(a, b)
            assertTrue("$name 分页结果必须按 id 去重（同 id 节点不能注册两份）", fn.contains("seenKeys"))
            assertTrue("$name offset 游标必须按服务端返回窗口大小推进", fn.contains("olderMessagesOffset += rawList.length"))
        }
    }

    @Test
    fun `buildTree 同 id 只认第一条`() {
        for ((name, src) in listOf("chat.html" to mobile, "chat_desktop.html" to desktop)) {
            val a = src.indexOf("function buildTree()")
            val b = src.indexOf("function turnsOf", a)
            val fn = src.substring(a, b)
            assertTrue("$name buildTree 必须按 id 去重（兜底隐藏重复副本）", fn.contains("seenIds"))
            assertTrue("$name 重复副本不得进入 childrenOf", fn.contains("if (seenIds.has(mid)) continue"))
        }
    }
}
