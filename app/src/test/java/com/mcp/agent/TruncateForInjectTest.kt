package com.mcp.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子 Agent 结果注入的契约：**不截断**。
 *
 * 这里曾经有 4000 字上限，理由是「整段塞进 system 会击穿前缀缓存」。
 * 那个理由站不住：
 *   1. 结果进的是**易变段**，本来就在缓存断点之后 —— 截断并不保护前缀；
 *   2. 截断的真实后果是模型拿半截结论当完整结论，而它看不出被截了；
 *   3. 用户要的是完整交付，砍一半等于把活白派了。
 *
 * 所以这些测试锁的是「原文照发」：无论多长都必须一字不少地进去。
 */
class TruncateForInjectTest {

    @Test
    fun `短结果原样返回`() {
        val s = "短结果"
        assertEquals(s, AgentResultInbox.prepareForInject(s))
    }

    @Test
    fun `超长结果也必须一字不少`() {
        // 12 万字 —— 远超当年那个 4000 字上限。
        val s = "长".repeat(120_000)
        val out = AgentResultInbox.prepareForInject(s)
        assertEquals("长度必须不变", s.length, out.length)
        assertEquals("内容必须逐字相同", s, out)
    }

    @Test
    fun `不许出现任何截断标记`() {
        val out = AgentResultInbox.prepareForInject("内容".repeat(50_000))
        assertTrue("不应出现「已截断」", !out.contains("已截断"))
        assertTrue("不应出现省略号标记", !out.contains("…["))
    }

    @Test
    fun `只去首尾空白，不动正文`() {
        val out = AgentResultInbox.prepareForInject("\n\n  正文中间的  空格保留  \n\n")
        assertEquals("正文中间的  空格保留", out)
    }

    @Test
    fun `上限常量不再限制任何东西`() {
        // 兼容用的常量必须是 Int.MAX_VALUE，否则「不截断」是假的。
        assertEquals(Int.MAX_VALUE, AgentResultInbox.MAX_INJECT_CHARS)
    }
}
