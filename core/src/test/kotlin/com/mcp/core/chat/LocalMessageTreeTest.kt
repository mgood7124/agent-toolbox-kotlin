package com.mcp.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地消息树纯逻辑的表驱动测试。
 *
 * 每条断言都对应一个真实 bug（见 [LocalMessageTree] 类注释），不是覆盖率游戏：
 *  - 工具轮「重新生成」不能把工具卡片覆盖掉（B1）
 *  - 定稿后新 id 不得与历史里的 id 撞车（B1）
 *  - 截断必须返回 null 让调用方报错，而不是退化成追加（B2 的前提）
 *  - backfill 不得把磁盘上真实存在的分叉拉平（B5）
 */
class LocalMessageTreeTest {

    private fun user(content: String, id: String = "", parent: String = "") =
        ChatMessage(isUser = true, content = content, id = id, parentId = parent)

    private fun ai(content: String, id: String = "", parent: String = "") =
        ChatMessage(isUser = false, content = content, id = id, parentId = parent)

    private fun tool(id: String, parent: String) =
        ChatMessage(
            isUser = false,
            content = "",
            toolCall = ToolCallData(id = "call_1", name = "run_code", arguments = "{}", result = "42"),
            id = id,
            parentId = parent,
        )

    /** 分配器：模拟 ChatBridge 的 nextLocalMessageId（只增不减）。 */
    private class Seq(var n: Long = 0L) {
        fun next(): String = (++n).toString()
    }

    @Test
    fun `重复工具卡片编号会自动追加后缀避免上游拒绝`() {
        val s = Seq()
        var h = LocalMessageTree.appendTagged(emptyList(), tool("1", ""), false) { s.next() }.history
        val dup = ChatMessage(
            isUser = false,
            toolCall = ToolCallData(id = "call_1", name = "agent_notice", arguments = "", result = "second"),
        )
        val r = LocalMessageTree.appendTagged(h, dup, false) { s.next() }
        assertEquals("call_1-r2", r.stored.toolCall!!.id)
        h = r.history
        val r3 = LocalMessageTree.appendTagged(h, dup, false) { s.next() }
        assertEquals("call_1-r3", r3.stored.toolCall!!.id)
        assertEquals(3, r3.history.map { it.toolCall!!.id }.distinct().size)
    }

    // ── 追加：id 分配与父子链 ──────────────────────────────────────────

    @Test
    fun `追加时本地 id 单调递增且父子链连续`() {
        val s = Seq()
        var h = emptyList<ChatMessage>()
        var r = LocalMessageTree.appendTagged(h, user("q1"), false) { s.next() }
        h = r.history
        assertEquals("1", r.stored.id)
        assertEquals("", r.stored.parentId)
        assertTrue(r.appended)
        assertTrue(r.idConsumed)

        r = LocalMessageTree.appendTagged(h, ai("a1"), false) { s.next() }
        h = r.history
        assertEquals("2", r.stored.id)
        assertEquals("1", r.stored.parentId)
        assertEquals(listOf("1", "2"), h.map { it.id })
    }

    @Test
    fun `服务端拥有 id 的后端与已带 id 的消息都不分配本地 id`() {
        val s = Seq()
        val deepSeek = LocalMessageTree.appendTagged(emptyList(), user("q"), true) { s.next() }
        assertEquals("", deepSeek.stored.id)
        assertFalse(deepSeek.idConsumed)

        val tagged = ai("a", id = "77", parent = "76")
        val kept = LocalMessageTree.appendTagged(emptyList(), tagged, false) { s.next() }
        assertEquals("77", kept.stored.id)
        assertEquals("76", kept.stored.parentId)
        assertFalse(kept.idConsumed)
        assertEquals(0L, s.n)   // 一次都没分配：id 不会与既有节点撞车
    }

    // ── 定稿：覆盖分支只属于 DeepSeek（B1）───────────────────────────

    @Test
    fun `工具轮重新生成不得覆盖工具卡片`() {
        // 截断后的 PTC 历史末尾是工具卡片（非 user）——旧实现在这里命中「覆盖旧回复」。
        val before = listOf(user("q", id = "1", parent = ""), tool("2", "1"))
        val s = Seq(n = 2)
        val r = LocalMessageTree.finalizeAssistant(
            history = before,
            msg = ai("新的回复"),
            serverOwnsIds = false,
            allowOverwrite = false,      // OpenAI 兼容后端：一律追加
            nextId = { s.next() },
        )
        assertTrue("必须是追加语义", r.appended)
        assertEquals(3, r.history.size)
        assertNotNull("工具卡片必须保住", r.history[1].toolCall)
        assertEquals("2", r.history[1].id)
        assertEquals("3", r.stored.id)
        assertEquals("2", r.stored.parentId)
        assertEquals(listOf("1", "2", "3"), r.history.map { it.id })
        // 三个 id 互不相同：助手消息与工具卡片不共用 id
        assertEquals(3, r.history.map { it.id }.toSet().size)
    }

    @Test
    fun `DeepSeek 侧重新生成也不得覆盖工具卡片`() {
        // allowOverwrite=true（DeepSeek 逆向）时，覆盖目标必须**排除工具卡片**：
        // PTC 工具轮里最后一条非 user 消息正是工具卡片，覆盖它会让新回复顶掉工具卡片、
        // 复用它的 id，工具记录随之从历史与落盘日志里一并消失。
        val before = listOf(user("q", id = "1", parent = ""), tool("2", "1"))
        val s = Seq(n = 2)
        val r = LocalMessageTree.finalizeAssistant(
            history = before,
            msg = ai("新的回复"),
            serverOwnsIds = false,
            allowOverwrite = true,       // DeepSeek 逆向：允许覆盖旧回复
            nextId = { s.next() },
        )
        assertTrue("工具卡片在场时必须是追加语义", r.appended)
        assertEquals(3, r.history.size)
        assertNotNull("工具卡片必须保住", r.history[1].toolCall)
        assertEquals("2", r.history[1].id)
    }

    @Test
    fun `纯文本轮重新生成追加在提问之后`() {
        val before = listOf(user("q1", "1", ""), ai("a1", "2", "1"), user("q2", "3", "2"))
        val s = Seq(n = 3)
        val r = LocalMessageTree.finalizeAssistant(before, ai("a2"), false, false) { s.next() }
        assertTrue(r.appended)
        assertEquals("4", r.stored.id)
        assertEquals("3", r.stored.parentId)
    }

    @Test
    fun `DeepSeek 重新生成仍覆盖原位那条并沿用其 id`() {
        val before = listOf(
            user("q", "41", ""),
            ai("旧回复", "42", "41"),
        )
        val r = LocalMessageTree.finalizeAssistant(before, ai("新回复", parent = ""), true, true) { "99" }
        assertFalse("覆盖语义应交给调用方做全量重建", r.appended)
        assertEquals(2, r.history.size)
        assertEquals("42", r.stored.id)
        assertEquals("41", r.stored.parentId)
        assertEquals("新回复", r.stored.content)
    }

    // ── 截断 / 删除 ───────────────────────────────────────────────────

    @Test
    fun `截断丢弃锚点及其之后`() {
        val h = listOf(user("q1", "1", ""), ai("a1", "2", "1"), user("q2", "3", "2"), ai("a2", "4", "3"))
        assertEquals(listOf("1", "2"), LocalMessageTree.truncateBefore(h, "3")!!.map { it.id })
        assertEquals(listOf("1", "2", "3"), LocalMessageTree.truncateBefore(h, "4")!!.map { it.id })
        assertEquals(emptyList<ChatMessage>(), LocalMessageTree.truncateBefore(h, "1"))
        assertNull("找不到锚点必须返回 null，让调用方报错而不是追加到末尾", LocalMessageTree.truncateBefore(h, "99"))
        assertNull(LocalMessageTree.truncateBefore(h, ""))
        assertNull(LocalMessageTree.truncateBefore(h, null))
    }

    @Test
    fun `删除语义是该条及其之后`() {
        val h = listOf(user("q1", "1", ""), ai("a1", "2", "1"), user("q2", "3", "2"))
        assertEquals(listOf("1"), LocalMessageTree.deleteFrom(h, "2")!!.map { it.id })
        assertNull(LocalMessageTree.deleteFrom(h, "9"))
    }

    @Test
    fun `最大数值 id 用于推进计数器`() {
        val h = listOf(user("q", "7", ""), ai("a", "42", "7"), user("q2", "file-x", "42"))
        assertEquals(42L, LocalMessageTree.maxNumericId(h))
        assertEquals(0L, LocalMessageTree.maxNumericId(emptyList()))
    }

    // ── 补 id：只补缺失，不动已有结构（B5）────────────────────────────

    @Test
    fun `全空 id 的存量会话被补成连续链`() {
        val s = Seq()
        val r = LocalMessageTree.backfillIds(
            listOf(user("q1"), ai("a1"), user("q2"), ai("a2")),
        ) { s.next() }
        assertTrue(r.changed)
        assertEquals(listOf("1", "2", "3", "4"), r.history.map { it.id })
        assertEquals(listOf("", "1", "2", "3"), r.history.map { it.parentId })
    }

    @Test
    fun `已完整的线性历史回填后完全不变`() {
        val h = listOf(user("q1", "1", ""), ai("a1", "2", "1"), user("q2", "3", "2"))
        val s = Seq()
        val r = LocalMessageTree.backfillIds(h) { s.next() }
        assertFalse("幂等：不得无谓改写并触发全量落盘", r.changed)
        assertEquals(h, r.history)
        assertEquals(0L, s.n)
    }

    @Test
    fun `真实分叉的 parentId 必须保住`() {
        // 同一提问下的两条回复：后者挂在前者之前（同一父），不是挂在前者之后
        val forked = listOf(
            user("q", "1", ""),
            ai("旧回复", "2", "1"),
            user("q2", "3", "2"),
            ai("被重新生成掉的尾巴", "4", "3"),
            ai("新回复（重新生成）", "5", "3"),
        )
        val s = Seq()
        val r = LocalMessageTree.backfillIds(forked) { s.next() }
        assertFalse("分叉结构不得被拉平", r.changed)
        assertEquals("3", r.history[4].parentId)
        assertEquals(forked, r.history)
        assertEquals(0L, s.n)
    }

    @Test
    fun `指向列表外的 parentId 被接到前一条`() {
        // 分页窗口：首条消息的父在窗口之外（不可达）
        val window = listOf(
            user("q5", "5", "3"),
            ai("a5", "6", "5"),
        )
        val r = LocalMessageTree.backfillIds(window) { "7" }
        assertTrue(r.changed)
        assertEquals("", r.history[0].parentId)
        assertEquals("5", r.history[1].parentId)
    }

    @Test
    fun `部分缺失时只补空缺并接上前一条`() {
        val mixed = listOf(
            user("q1", "1", ""),
            ai("a1", "", ""),      // id 缺失
            ai("a2", "", ""),
        )
        val s = Seq(n = LocalMessageTree.maxNumericId(mixed))
        val r = LocalMessageTree.backfillIds(mixed) { s.next() }
        assertEquals(listOf("1", "2", "3"), r.history.map { it.id })
        assertEquals(listOf("", "1", "2"), r.history.map { it.parentId })
    }

    @Test
    fun `补 id 前必须先把计数器推到已有最大 id 之后`() {
        // 混合历史（部分消息带 id、部分不带）时，若计数器还停在 0，新分配的 id 会与
        // 已有 id 直接撞车：撞车后 LocalMessageTree.indexOfId 命中的是错误那条，
        // 重新生成 / 删除会作用到别的消息上。调用方（ChatBridge.setHistory）因此必须
        // 先 syncLocalIdSeq 再 backfillLocalIds。
        val h = listOf(user("q1", "7", ""), ai("a1", "", ""))
        val s = Seq(n = LocalMessageTree.maxNumericId(h))
        val r = LocalMessageTree.backfillIds(h) { s.next() }
        assertEquals(listOf("7", "8"), r.history.map { it.id })
        assertEquals("7", r.history[1].parentId)
    }

    @Test
    fun `指向缺失 id 的 parentId 改接前一条`() {
        // 父消息的 id 在列表里找不到（被删过 / 来自更早的分页窗口）→ 断链要修
        val h = listOf(user("q1", "1", ""), ai("a1", "2", "1"), user("q2", "3", "99"))
        val s = Seq(n = LocalMessageTree.maxNumericId(h))
        val r = LocalMessageTree.backfillIds(h) { s.next() }
        assertTrue(r.changed)
        assertEquals("2", r.history[2].parentId)
        assertEquals("没有缺失 id → 一个新 id 都没分配（计数器仍停在播种值 3）", 3L, s.n)
    }
}
