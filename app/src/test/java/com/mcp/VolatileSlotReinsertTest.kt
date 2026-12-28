package com.mcp

import com.mcp.llm.ChatMessage
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 易变段「按原位插回」的纯逻辑单测（真机现场 oa-29dd552b seq 4173→4174：索引从下标 1
 * 被重铺搬到下标 2 → 整轮 0 命中、10637 token 全价）。
 */
class VolatileSlotReinsertTest {

    private fun sys(c: String, localId: String? = null) = ChatMessage(role = "system", content = c, localId = localId)
    private fun user(c: String, localId: String? = null) = ChatMessage(role = "user", content = c, localId = localId)
    private fun asst(c: String?, tc: List<ToolCall>? = null, localId: String? = null) =
        ChatMessage(role = "assistant", content = c, toolCalls = tc, localId = localId)
    private fun tool(id: String, c: String, localId: String? = null) =
        ChatMessage(role = "tool", content = c, toolCallId = id, localId = localId)

    @Test
    fun `冷启形态 索引在提问之前 重铺后要按原位插回`() {
        // 旧缓冲 [S, I, U]；seed 重铺（历史只有那条 user）→ [S, U]。
        val old = listOf(sys("S"), sys("索引"), user("问题"))
        val rebuilt = mutableListOf(sys("S"), user("问题"))
        val plan = VolatileSlotReinsert.plan(old, rebuilt)
        assertEquals(1, plan.size)
        assertEquals(1, plan[0].first)
        VolatileSlotReinsert.apply(rebuilt, plan)
        assertEquals(old, rebuilt)
    }

    @Test
    fun `会话中形态 索引夹在历史中间 重铺后逐条一致`() {
        val call = ToolCall("c1", "function", ToolCallFunction("run_code", "{}"))
        val old = listOf(sys("S"), user("u1"), sys("索引"), asst(null, listOf(call)), tool("c1", "r1"), asst("答完了"))
        val rebuilt = mutableListOf(sys("S"), user("u1"), asst(null, listOf(call)), tool("c1", "r1"), asst("答完了"))
        val plan = VolatileSlotReinsert.plan(old, rebuilt)
        assertEquals(1, plan.size)
        assertEquals(2, plan[0].first)
        VolatileSlotReinsert.apply(rebuilt, plan)
        assertEquals(old, rebuilt)
    }

    @Test
    fun `多个槽位按下标升序插回`() {
        val old = listOf(sys("S"), sys("I1"), user("u"), sys("I2"), asst("a"))
        val rebuilt = mutableListOf(sys("S"), user("u"), asst("a"))
        val plan = VolatileSlotReinsert.plan(old, rebuilt)
        assertEquals(listOf(1, 3), plan.map { it.first })
        VolatileSlotReinsert.apply(rebuilt, plan)
        assertEquals(old, rebuilt)
    }

    @Test
    fun `历史真变了就不插 退回旧行为`() {
        // 重铺后少了一条（删除 / 压缩 / 分支切换）：下标已经没有意义。
        val old = listOf(sys("S"), user("u1"), sys("索引"), asst("a1"), asst("a2"))
        val rebuilt = mutableListOf(sys("S"), user("u1"), asst("a2"))
        assertTrue(VolatileSlotReinsert.plan(old, rebuilt).isEmpty())

        // 条数对上了但正文不同（剪枝改过正文）：一样不插。
        val rebuilt2 = mutableListOf(sys("S"), user("u1"), asst("改过的"), asst("a2"))
        assertTrue(VolatileSlotReinsert.plan(old, rebuilt2).isEmpty())
    }

    @Test
    fun `没有易变段或已经对齐时什么都不做`() {
        val plain = listOf(sys("S"), user("u"), asst("a"))
        assertTrue(VolatileSlotReinsert.plan(plain, plain.toMutableList()).isEmpty())

        // 已经对齐（缓冲里已有同一份索引）：plan 为空 —— 绝不能重复插一份。
        val aligned = listOf(sys("S"), user("u"), sys("索引"), asst("a"))
        assertTrue(VolatileSlotReinsert.plan(aligned, aligned.toMutableList()).isEmpty())
    }

    @Test
    fun `只在本端用的字段不算差异 会把插回判成不生效`() {
        // seed 派生的消息带 localId、续聊追加的不带 —— 比了它，plan 永远为空。
        val old = listOf(sys("S"), sys("索引"), user("u", localId = "1"), asst("a", localId = "2"))
        val rebuilt = listOf(sys("S"), user("u", localId = null), asst("a", localId = null))
        assertEquals(1, VolatileSlotReinsert.plan(old, rebuilt).size)
        assertTrue(
            VolatileSlotReinsert.sameSurfaceMessage(
                user("u", localId = "1").copy(cacheControl = "x"),
                user("u", localId = null),
            ),
        )
        assertFalse(VolatileSlotReinsert.sameSurfaceMessage(user("u"), user("different")))
        assertFalse(
            VolatileSlotReinsert.sameSurfaceMessage(
                asst(null, listOf(ToolCall("c1", "function", ToolCallFunction("f", "{}")))),
                asst(null, listOf(ToolCall("c2", "function", ToolCallFunction("f", "{}")))),
            ),
        )
    }

    @Test
    fun `下标越界时一条都不插 不留半截状态`() {
        val buf = mutableListOf(sys("S"), user("u"))
        val slots = listOf(1 to sys("I"), 99 to sys("X"))
        VolatileSlotReinsert.apply(buf, slots)
        assertEquals(2, buf.size)
    }

    /**
     * 楔子防护：磁盘槽位（上一次缓冲的下标）在压缩/删除/剪枝后错位，可能正好落在
     * assistant(toolCalls) 与它的 tool 结果之间 —— 那就是楔子（DeepSeek 按位置配对会 400）。
     * 真机：01:32:36 上提楔入条目=2；01:42:24 易变段按磁盘槽位插回 397,886,1182。
     */
    @Test
    fun `插入点落在 call 与 tool 之间时往前挪到 call 之前`() {
        val call = ToolCall("c1", "function", ToolCallFunction("run_code", "{}"))
        val buf = mutableListOf(sys("S"), user("u1"), asst(null, listOf(call)), tool("c1", "r1"))
        // 下标 3 = 夹在 assistant(toolCalls) 与 tool 之间
        assertEquals(2, VolatileSlotReinsert.safeInsertIndex(buf, 3))
        // 下标 4（末尾）= 安全
        assertEquals(4, VolatileSlotReinsert.safeInsertIndex(buf, 4))
        // 下标 1（user 之后）= 安全
        assertEquals(1, VolatileSlotReinsert.safeInsertIndex(buf, 1))
    }

    @Test
    fun `apply 走安全插入点 不会把易变段插进 call 与 tool 之间`() {
        val call = ToolCall("c1", "function", ToolCallFunction("run_code", "{}"))
        val buf = mutableListOf(sys("S"), user("u1"), asst(null, listOf(call)), tool("c1", "r1"))
        VolatileSlotReinsert.apply(buf, listOf(3 to sys("I")))
        // 易变段必须排在 assistant(toolCalls) 之前
        val sysIdx = buf.indexOfFirst { it.role == "system" && it.content == "I" }
        val callIdx = buf.indexOfFirst { it.toolCalls != null }
        assertTrue("易变段应在 call 之前（不能成楔子）", sysIdx < callIdx)
    }

    /**
     * 真机事故 oa-314432d3：每轮再插一条，同一份易变段在历史里反复出现。
     * 真机事故 oa-68621acc：位置在 `user` 之后，模型把它当成用户发言
     *（模型自述「系统附了一段工作目录与长期记忆的说明，那不是你发的话」）。
     *
     * 两条契约一起钉：**只有一条**，且**在系统头**（首条 system 之后、第一条对话消息之前）。
     */
    @Test
    fun `已有基线时 变化只追加到末尾 不搬位不顶历史`() {
        val buf = mutableListOf(sys("S"), sys("基线"), user("u1"), asst("答1"), user("u2"))
        val before = buf.toList()
        val inserted = VolatileSlotReinsert.emitVolatile(buf, "更新")
        assertTrue(inserted)
        assertEquals("前五条一个字节都不动", before, buf.subList(0, before.size))
        assertEquals("变化段追加到末尾", "更新", buf.last().content)
    }

    @Test
    fun `已在系统头时不改动缓冲`() {
        val buf = mutableListOf(sys("S"), sys("易变段"), user("u1"), asst("答1"))
        val inserted = VolatileSlotReinsert.emitVolatile(buf, "易变段")
        assertFalse("位置正确时一个字节都不动", inserted)
        assertEquals(1, buf.indexOfFirst { it.content == "易变段" })
    }

    @Test
    fun `连续两轮同一份仍只有一条且在系统头`() {
        val buf = mutableListOf(sys("S"), user("u1"), asst("a1"), user("u2"))
        VolatileSlotReinsert.emitVolatile(buf, "易变段")
        VolatileSlotReinsert.emitVolatile(buf, "易变段")
        VolatileSlotReinsert.emitVolatile(buf, "易变段")
        assertEquals("同一份易变段只能有一条", 1, buf.count { it.content == "易变段" })
        assertEquals("且在系统头", 1, buf.indexOfFirst { it.content == "易变段" })
    }

    @Test
    fun `首轮无历史时 易变段紧跟首条 system`() {
        val buf = mutableListOf(sys("S"), user("第一条提问"))
        VolatileSlotReinsert.emitVolatile(buf, "易变段")
        assertEquals(listOf("S", "易变段", "第一条提问"), buf.map { it.content })
    }

    @Test
    fun `出站清洗 只摘重复 不搬位置`() {
        val buf = listOf(sys("S"), user("u1"), sys("易变段"), asst("a1"), user("u2"))
        val (out, dropped) = VolatileSlotReinsert.dedupeVolatileSlots(buf)
        assertEquals(0, dropped)
        assertEquals("顺序原样不动", buf, out)
    }

    @Test
    fun `出站清洗 历史里堆了多份时只留最新一份 且保持顺序`() {
        val buf = listOf(
            sys("S"), user("u1"), sys("易变段"), asst("a1"),
            user("u2"), sys("易变段"), asst("a2"), user("u3"),
        )
        val (out, dropped) = VolatileSlotReinsert.dedupeVolatileSlots(buf)
        assertEquals(1, dropped)
        assertEquals("只留一条", 1, out.count { it.content == "易变段" })
        assertEquals("首条 system 不动", "S", out[0].content)
        assertEquals("留下的是最新那份（在两次 user 之间）", 4, out.indexOfFirst { it.content == "易变段" })
        assertEquals(listOf("u1", "a1", "u2", "a2", "u3"), out.filter { it.role != "system" }.map { it.content })
    }

    @Test
    fun `出站清洗 不同内容的易变段各留一条 不堆到头部`() {
        val buf = listOf(sys("S"), user("u1"), sys("记忆索引A"), asst("a1"), user("u2"), sys("记忆索引B"))
        val (out, dropped) = VolatileSlotReinsert.dedupeVolatileSlots(buf)
        assertEquals("不同内容不误删", 0, dropped)
        assertEquals("位置不变", buf, out)
    }
}
