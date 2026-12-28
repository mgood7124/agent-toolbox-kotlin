package com.mcp

import com.mcp.core.chat.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「未命名会话唯一」规则：新建会话时若已有未命名会话，直接复用而不是再建一个。
 *
 * 只断言纯判定（[pickReusableUnnamedSession]）：Fragment 方法要 Activity 才能跑，
 * 仓里没有 Robolectric，按既有做法把可测的那部分抽成顶层纯函数来钉住行为。
 */
class UnnamedSessionReuseTest {

    private fun s(id: String, title: String = "", updatedAt: Double = 0.0) =
        ChatSession(id, title, false, updatedAt)

    @Test
    fun `没有未命名会话时返回 null（允许新建）`() {
        val list = listOf(
            s("a", "查天气"),
            s("b", "写代码"),
        )
        assertNull("全都有标题，应允许新建", pickReusableUnnamedSession(list))
    }

    @Test
    fun `空列表时返回 null`() {
        assertNull(pickReusableUnnamedSession(emptyList()))
    }

    @Test
    fun `只有一个未命名会话时复用它`() {
        val target = s("u1")
        val list = listOf(s("a", "查天气"), target)
        assertEquals("u1", pickReusableUnnamedSession(list)?.id)
    }

    @Test
    fun `多个未命名会话时取最近活跃的那个`() {
        val list = listOf(
            s("u1", updatedAt = 100.0),
            s("u2", updatedAt = 900.0),
            s("u3", updatedAt = 300.0),
        )
        assertEquals("u2", pickReusableUnnamedSession(list)?.id)
    }

    @Test
    fun `updatedAt 相同时不挑最旧的那个以外的逻辑`() {
        // 全部 updatedAt=0（网页会话就是这种情况）：maxByOrNull 返回首个最大值，
        // 钉住「不会因为排序不稳定而每次新建都跳到不同会话」——那会让用户看着同一个
        // 「(未命名会话)」条目点进去却是另一条历史。
        val list = listOf(s("u1"), s("u2"), s("u3"))
        val first = pickReusableUnnamedSession(list)?.id
        val again = pickReusableUnnamedSession(list)?.id
        assertEquals(first, again)
    }

    @Test
    fun `纯空白标题也算未命名`() {
        // 手动把标题清成空格时 UI 会显示成空白（isNotEmpty 为真、isBlank 也为真），
        // 若只按 isEmpty 判，这种会话就会被漏掉、于是又造出第二个「未命名」。
        val list = listOf(s("named", "正常标题"), s("spaced", "   "))
        assertEquals("spaced", pickReusableUnnamedSession(list)?.id)
    }

    @Test
    fun `不会误选有标题的会话`() {
        // 复用最近活跃的**未命名**会话，而不是「最近活跃的会话」——后者会把用户
        // 刚聊完的具名会话当成新会话打开，气泡全在但标题对不上上下文。
        val list = listOf(
            s("named-fresh", "刚聊完的会话", updatedAt = 9999.0),
            s("unnamed-old", updatedAt = 1.0),
        )
        assertEquals("unnamed-old", pickReusableUnnamedSession(list)?.id)
    }
}