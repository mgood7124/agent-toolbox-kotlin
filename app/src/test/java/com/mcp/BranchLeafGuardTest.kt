package com.mcp

import com.mcp.core.chat.ChatMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「叶子只是沿同一条链前移」的判据单测。
 *
 * 真机 oa-29dd552b：用户每发一句新提问 → 前端 syncActiveBranchToNative 把新 user 消息的
 * id 推给 selectBranch → 原生当成「换了分支」重铺缓冲 → 三次断点（4374→4375 掉 76,059、
 * 4420→4421 掉 30,346、4499→4500 掉 60,638）。判据成立时不该重铺。
 */
class BranchLeafGuardTest {

    private fun m(id: String, parent: String, user: Boolean = false) =
        ChatMessage(isUser = user, content = "c$id", id = id, parentId = parent)

    @Test
    fun `新提问是上一条回复的后代 不该重铺`() {
        // 1(user) → 2(asst) → 3(user 新提问)：上一轮定稿后 activeLeafId=2，前端推来 3。
        val h = listOf(m("1", "", true), m("2", "1"), m("3", "2", true))
        assertTrue(BranchLeafGuard.isDescendant(h, "2", "3"))
    }

    @Test
    fun `隔多层的后代也算同一条链`() {
        val h = listOf(m("1", "", true), m("2", "1"), m("3", "2", true), m("4", "3"), m("5", "4", true))
        assertTrue(BranchLeafGuard.isDescendant(h, "2", "5"))
    }

    @Test
    fun `同一个叶子算成立（幂等）`() {
        val h = listOf(m("1", "", true), m("2", "1"))
        assertTrue(BranchLeafGuard.isDescendant(h, "2", "2"))
    }

    @Test
    fun `兄弟分支不是后代 必须重铺`() {
        // 2 与 3 同挂在 1 下（重新生成出来的两条回复）→ 切到兄弟必须换上下文。
        val h = listOf(m("1", "", true), m("2", "1"), m("3", "1"))
        assertFalse(BranchLeafGuard.isDescendant(h, "2", "3"))
        assertFalse(BranchLeafGuard.isDescendant(h, "3", "2"))
    }

    @Test
    fun `往回切到祖先不是后代 必须重铺`() {
        val h = listOf(m("1", "", true), m("2", "1"), m("3", "2", true))
        assertFalse(BranchLeafGuard.isDescendant(h, "3", "2"))
    }

    @Test
    fun `空 id 与未知 id 一律不成立 退回旧行为重铺`() {
        val h = listOf(m("1", "", true), m("2", "1"))
        assertFalse(BranchLeafGuard.isDescendant(h, "", "2"))
        assertFalse(BranchLeafGuard.isDescendant(h, "2", ""))
        assertFalse(BranchLeafGuard.isDescendant(h, "2", "999"))
        assertFalse(BranchLeafGuard.isDescendant(h, "999", "2"))
    }

    @Test
    fun `成环脏数据不会死循环`() {
        // 1→2→1（parentId 指回自己那一支）：走不出去也不能转圈。
        val h = listOf(m("1", "2"), m("2", "1"))
        assertFalse(BranchLeafGuard.isDescendant(h, "9", "1"))
    }
}