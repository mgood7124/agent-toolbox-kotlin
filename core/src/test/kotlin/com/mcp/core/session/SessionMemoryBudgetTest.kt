package com.mcp.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话态缓存按字节淘汰：保护当前/活跃会话，先淘汰最久未访问的，直到回到预算内。
 */
class SessionMemoryBudgetTest {

    private fun entry(sid: String, mb: Long, at: Long) =
        SessionMemoryBudget.Entry(sid, mb * 1024 * 1024, at)

    @Test
    fun `预算内不淘汰`() {
        val entries = listOf(entry("a", 10, 1), entry("b", 10, 2))
        assertTrue(SessionMemoryBudget.selectVictims(entries, setOf("a"), 100L * 1024 * 1024).isEmpty())
    }

    @Test
    fun `超预算时先淘汰最久未访问且跳过受保护会话`() {
        val entries = listOf(
            entry("old", 30, 1),
            entry("cur", 30, 2),
            entry("new", 30, 3),
        )
        val victims = SessionMemoryBudget.selectVictims(
            entries,
            protected = setOf("cur"),
            budgetBytes = 35L * 1024 * 1024,
        )
        assertEquals(listOf("old", "new"), victims)
    }

    @Test
    fun `淘汰到预算内即停`() {
        val entries = listOf(entry("a", 40, 1), entry("b", 40, 2), entry("c", 40, 3))
        val victims = SessionMemoryBudget.selectVictims(entries, emptySet(), 80L * 1024 * 1024)
        assertEquals(listOf("a"), victims)
    }

    @Test
    fun `全部受保护时一个也不淘汰`() {
        val entries = listOf(entry("a", 100, 1))
        assertTrue(SessionMemoryBudget.selectVictims(entries, setOf("a"), 10L * 1024 * 1024).isEmpty())
    }

    @Test
    fun `预算非正时不做任何淘汰（避免误清空）`() {
        val entries = listOf(entry("a", 100, 1))
        assertTrue(SessionMemoryBudget.selectVictims(entries, emptySet(), 0L).isEmpty())
    }
}
