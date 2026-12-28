package com.mcp

import com.mcp.core.chat.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 异步会话列表加载的合并规则（[mergeLoadedSessions]）。
 *
 * 背景：会话列表的读盘挪到了后台线程，磁盘快照与「此刻内存里的列表」之间
 * 就有了一个时间差。这段时间里用户可能新建了会话、也可能删掉了会话 ——
 * 快照整份盖上去就会「刚建的消失 / 刚删的复活」。这里把规则钉死。
 */
class LocalSessionLoadMergeTest {

    private fun s(id: String, title: String = "") = ChatSession(id, title, false, 0.0)

    @Test
    fun `加载期间新建的会话不被磁盘快照盖掉`() {
        val old = s("a")
        val fresh = s("b")
        val out = mergeLoadedSessions(listOf(old), listOf(old, fresh), setOf("a"))
        assertEquals(listOf("a", "b"), out.map { it.id })
    }

    @Test
    fun `加载期间删掉的会话不会被磁盘快照复活`() {
        val old = s("a")
        val deleted = s("b")
        val out = mergeLoadedSessions(listOf(old, deleted), listOf(old), setOf("a", "b"))
        assertEquals(listOf("a"), out.map { it.id })
    }

    @Test
    fun `磁盘为准且不重复`() {
        val onDisk = s("a", "磁盘标题")
        val inMemory = s("a", "内存标题")
        val out = mergeLoadedSessions(listOf(onDisk), listOf(inMemory), setOf("a"))
        assertEquals(1, out.size)
        assertEquals("磁盘标题", out[0].title)
    }

    /**
     * 加载期间「自磁盘读到的条目」若被就地替换（比如回填了 updatedAt），
     * 合并结果必须采用磁盘那一份 —— 否则回填值在 applySessionList 时被内存旧值顶回去，
     * 而 needsPersist 已按「有改动」落盘，磁盘与内存从此长期不一致。
     */
    @Test
    fun `磁盘侧的字段改动不会被内存旧值覆盖`() {
        val backfilled = s("a").copy(updatedAt = 1234.0)
        val staleInMemory = s("a")
        val out = mergeLoadedSessions(listOf(backfilled), listOf(staleInMemory), setOf("a"))
        assertEquals(1, out.size)
        assertEquals(1234.0, out[0].updatedAt, 0.0)
    }

    /**
     * 回归：加载期间**新建 + 删除**同时发生。旧实现只处理「新建」一侧时，
     * 删除掉的那条会随磁盘快照一起回来（用户删了还在列表里）。
     */
    @Test
    fun `加载期间的新增与删除同时发生时各自生效`() {
        val kept = s("a")
        val deleted = s("b")
        val fresh = s("c")
        val out = mergeLoadedSessions(
            fromDisk = listOf(kept, deleted),
            current = listOf(kept, fresh),
            idsAtLoadStart = setOf("a", "b")
        )
        assertEquals(listOf("a", "c"), out.map { it.id })
    }
}
