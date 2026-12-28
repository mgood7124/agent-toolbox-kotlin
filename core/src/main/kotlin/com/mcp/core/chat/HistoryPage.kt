package com.mcp.core.chat

/**
 * 会话历史分页的纯逻辑（供 ChatBridge / WebApiServer 共用，可 JVM 单测）。
 *
 * ## 为什么不能只用「从末尾倒数 offset」
 *
 * 日志是 append-only 的：**新消息只会追加在末尾**。offset 按「最新一条往回数」计算，
 * 翻页期间只要会话继续增长（用户正常聊天、流式回复落盘、工具卡片入库），
 * `total` 就变大，同一个 offset 返回的窗口会整体向新方向漂移，与上一页**重叠**。
 * 前端把重叠的那几条再次注册进消息表：同一个 id 在同一个父下出现两份，
 * `turnsOf` 把重复节点判成「同父多轮」→ 界面凭空冒出「分支 2/2 / 3/3」。
 * （真机现场：正常聊天、上拉看更早消息后，每个气泡都挂了分支切换器。）
 *
 * ## 做法：按锚点（当前已加载的最老消息 id）取更早一页
 *
 * [byAnchor] 在完整历史里定位锚点，取它之前 [limit] 条。窗口边界由消息 id 决定，
 * 与 total 如何增长无关，翻多少页都不会重叠 / 漏条。锚点缺失（老数据空 id）
 * 或锚点已不在历史里才退回 [byOffset]，并靠前端去重兜底。
 */
object HistoryPage {

    /** 一页的切片范围（`[start, end)`，按 `all` 的下标）与是否还有更早。 */
    data class Window(val start: Int, val end: Int, val hasMore: Boolean)

    /** 旧口径：从末尾倒数 [offset] 条起，取 [limit] 条。 */
    fun byOffset(total: Int, offset: Int, limit: Int): Window {
        val lim = limit.coerceAtLeast(1)
        val off = offset.coerceAtLeast(0)
        if (off >= total) return Window(total, total, false)
        val start = (total - off - lim).coerceAtLeast(0)
        val end = (total - off).coerceAtMost(total)
        if (start >= end) return Window(start.coerceIn(0, total), start.coerceIn(0, total), false)
        return Window(start, end, start > 0)
    }

    /**
     * 锚点口径：取 [beforeId] 那条消息之前的 [limit] 条。
     *
     * @return 锚点找不到（空 / 不在历史里）时返回 null，调用方退回 [byOffset]。
     */
    fun byAnchor(history: List<ChatMessage>, beforeId: String?, limit: Int): Window? {
        if (beforeId.isNullOrBlank()) return null
        val idx = history.indexOfFirst { it.id == beforeId }
        if (idx < 0) return null
        val lim = limit.coerceAtLeast(1)
        if (idx == 0) return Window(0, 0, false)
        val start = (idx - lim).coerceAtLeast(0)
        return Window(start, idx, start > 0)
    }
}
