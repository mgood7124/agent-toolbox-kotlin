package com.mcp.core.session

/**
 * 会话态缓存的按字节淘汰选择（纯逻辑，可单测）。
 *
 * 会话态只是缓存：唯一的持久化真相是 append-only 会话日志。闲置会话被淘汰后，
 * 下次打开/发送时从磁盘重读重建，功能不受影响；因此这里可以放心按字节预算淘汰最久未访问的。
 */
object SessionMemoryBudget {

    /** 一条候选会话态的估算尺寸与最近访问时刻。 */
    data class Entry(
        val sid: String,
        val bytes: Long,
        val lastAccessAt: Long,
    )

    /**
     * 选出需要淘汰的会话 id（最久未访问优先），直到总量回到 [budgetBytes] 以内。
     *
     * @param protected 受保护、绝不淘汰的会话（当前会话 / 有在途流或等待用户输入的会话）。
     */
    fun selectVictims(
        entries: List<Entry>,
        protected: Set<String>,
        budgetBytes: Long,
    ): List<String> {
        if (budgetBytes <= 0L) return emptyList()
        var total = 0L
        for (e in entries) total += e.bytes.coerceAtLeast(0L)
        if (total <= budgetBytes) return emptyList()
        val out = ArrayList<String>()
        for (e in entries.asSequence()
            .filter { it.sid !in protected }
            .sortedBy { it.lastAccessAt }) {
            if (total <= budgetBytes) break
            total -= e.bytes.coerceAtLeast(0L)
            out.add(e.sid)
        }
        return out
    }
}
