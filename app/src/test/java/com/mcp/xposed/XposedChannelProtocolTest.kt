package com.mcp.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Xposed 通道纯逻辑的契约测试。
 *
 * 重点钉死「屏幕文本 → 本轮增量」的口径：这里多切一点最多让解析器多读一段旧文本
 * （靠 callId 去重），少切一点却会把新回复里的工具调用整段漏掉 —— 后者是真事故。
 */
class XposedChannelProtocolTest {

    @Test
    fun `追加式文本只取新增尾部`() {
        val baseline = "用户: 你好\n助手: 你好！"
        val current = baseline + "\n助手: 这是调用"
        assertEquals(
            "\n助手: 这是调用",
            XposedChannelProtocol.visibleTextDelta(baseline, current),
        )
    }

    @Test
    fun `流式增长时增量是逐步追加的字符`() {
        assertEquals("B", XposedChannelProtocol.visibleTextDelta("A", "AB"))
        assertEquals("C", XposedChannelProtocol.visibleTextDelta("AB", "ABC"))
    }

    @Test
    fun `baseline 为空时返回整段`() {
        assertEquals("全文", XposedChannelProtocol.visibleTextDelta("", "全文"))
    }

    @Test
    fun `尾部被重渲染改写时不会漏掉新回复`() {
        // Markdown 重渲染把旧尾部改写，但新回复仍在其后；不能因为 startsWith 不成立就返回空。
        val delta = XposedChannelProtocol.visibleTextDelta(
            "用户: A\n助手: **粗体**",
            "用户: A\n助手: 粗体\n助手: 这是调用",
        )
        assertTrue(delta.contains("这是调用"))
    }

    @Test
    fun `current 为空时没有增量`() {
        assertEquals("", XposedChannelProtocol.visibleTextDelta("有内容", ""))
    }

    @Test
    fun `稳定判定需要连续相同且非空`() {
        val s = XposedChannelProtocol.TextStability(2)
        assertFalse(s.observe("正在生成"))
        assertTrue(s.observe("正在生成"))
        assertFalse(s.observe("又变了"))
        assertTrue(s.observe("又变了"))
        s.reset()
        assertFalse(s.observe("又变了"))
    }

    @Test
    fun `空文本永远不算稳定`() {
        val s = XposedChannelProtocol.TextStability(2)
        assertFalse(s.observe(""))
        assertFalse(s.observe(""))
        assertFalse(s.observe(""))
    }

    @Test
    fun `超长结果截断并保留原长提示`() {
        val raw = "x".repeat(50)
        val out = XposedChannelProtocol.clampResult(raw, 20)
        assertTrue(out.length > 20)
        assertTrue(out.contains("原长 50 字符"))
        assertEquals(raw, XposedChannelProtocol.clampResult(raw, 100))
    }
}
