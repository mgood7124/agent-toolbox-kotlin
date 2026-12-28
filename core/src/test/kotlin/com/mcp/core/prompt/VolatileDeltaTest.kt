package com.mcp.core.prompt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 易变段行级增量的纯逻辑测试。 */
class VolatileDeltaTest {

    @Test
    fun `只列出增删行而不是整段重发`() {
        val old = "## 长期记忆（索引）\n旧规则\n- m_1 · 构建命令\n- m_2 · 旧条目"
        val new = "## 长期记忆（索引）\n旧规则\n- m_1 · 构建命令\n- m_2 · 新条目\n- m_3 · 新记忆"
        val r = VolatileDelta.render(old, new, "## 长期记忆（索引）更新")
        assertNotNull(r)
        assertTrue(r!!.text.contains("长期记忆（索引）更新"))
        assertTrue(r.text.contains("m_3 · 新记忆"))
        assertTrue(r.text.contains("m_2 · 新条目"))
        assertTrue(r.text.contains("m_2 · 旧条目"))
        assertFalse("不该重发未变化的主标题/旧规则全文", r.text.contains("旧规则"))
        assertFalse(r.text.contains("m_1 · 构建命令"))
        assertEqualsPair(2, 1, r.added, r.removed)
    }

    @Test
    fun `变化太大或文本相同必须回退全文`() {
        val old = (1..50).joinToString("\n") { "old-$it" }
        val new = (1..50).joinToString("\n") { "new-$it" }
        assertNull("未知旧文本 / 变化过大应返回 null 让调用方回退全文",
            VolatileDelta.render(old, new, "t"))
        assertNull(VolatileDelta.render("a", "a", "t"))
        assertNull(VolatileDelta.render("", "a", "t"))
        assertNull(VolatileDelta.render("a", "", "t"))
        assertNull("仅顺序变了（集合相同）也不发增量，回退全文", VolatileDelta.render("a\nb", "b\na", "t"))
    }

    private fun assertEqualsPair(a: Int, b: Int, actualA: Int, actualB: Int) {
        org.junit.Assert.assertEquals(a, actualA)
        org.junit.Assert.assertEquals(b, actualB)
    }
}
