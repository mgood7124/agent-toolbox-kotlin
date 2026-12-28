package com.mcp.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 历史分页切片契约测试（见 [HistoryPage] 的根因说明）。
 *
 * 核心场景：会话持续增长时（total 变大），按末尾 offset 翻页会返回与上一页**重叠**的
 * 窗口（前端把重复节点当成「分支 2/2」）；锚点口径必须始终无重叠、无缺口。
 */
class HistoryPageTest {

    private fun m(id: String) = ChatMessage(isUser = true, content = "m$id", id = id, parentId = "")

    @Test
    fun `offset 口径：翻页期间会话增长会与上一页重叠（锚点口径要避免的旧行为）`() {
        // 初始 total=10 加载最新 4 条：[6, 10)；随后追加 2 条 → total=12，offset=4 → [4, 8)
        val old = HistoryPage.byOffset(10, 0, 4)
        assertEquals(6, old.start)
        assertEquals(10, old.end)
        val drifted = HistoryPage.byOffset(12, 4, 4)
        assertEquals(4, drifted.start)
        assertEquals(8, drifted.end)
        // [6, 8) 与上一页 [6, 10) 重叠 —— 正是重复节点的来源
        assertTrue(drifted.end > old.start)
    }

    @Test
    fun `锚点口径：会话增长后仍取锚点之前的连续一页且不重叠`() {
        val history = (1..12).map { m(it.toString()) }
        // 当前已加载窗口从 id=7 开始（模拟增长后的窗口）
        val page = HistoryPage.byAnchor(history, beforeId = "7", limit = 4)!!
        assertEquals(2, page.start) // id 3..6
        assertEquals(6, page.end)
        assertTrue(page.hasMore)
        // 再往上一页以 id=3 为锚点：[0, 2) → id 1,2
        val page2 = HistoryPage.byAnchor(history, beforeId = "3", limit = 4)!!
        assertEquals(0, page2.start)
        assertEquals(2, page2.end)
        // 两页 + 现有窗口拼起来无重叠、无缺口（下标 0..6 连续后接 7..）
        assertEquals(page.start, page2.end)
    }

    @Test
    fun `锚点口径：锚点是第一条或不存在时返回空窗口或退回兜底`() {
        val history = (1..3).map { m(it.toString()) }
        val first = HistoryPage.byAnchor(history, "1", 50)!!
        assertEquals(0, first.start)
        assertEquals(0, first.end)
        assertTrue(!first.hasMore)
        assertNull("锚点不在历史里应返回 null，让调用方退回 offset 口径", HistoryPage.byAnchor(history, "999", 50))
        assertNull(HistoryPage.byAnchor(history, "", 50))
    }

    @Test
    fun `offset 口径边界：offset 越过最旧时 hasMore 为 false 且不越界`() {
        val w = HistoryPage.byOffset(10, 10, 5)
        assertEquals(10, w.start)
        assertEquals(10, w.end)
        assertTrue(!w.hasMore)
        val small = HistoryPage.byOffset(3, 0, 50)
        assertEquals(0, small.start)
        assertEquals(3, small.end)
        assertTrue(!small.hasMore)
    }
}
