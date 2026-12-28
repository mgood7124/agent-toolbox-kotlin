package com.mcp.core.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具改名归一的契约测试。
 *
 * 这条链路存在的理由：微信工具从 openclaw_weixin_* 改成 weixin_* 之后，
 * 用户自建预设的白名单里若还写着旧名，工具就会「凭空消失」——
 * 归一让改名对已有配置透明。
 */
class ToolRenamesTest {

    @Test
    fun `微信旧名归一到新名`() {
        assertEquals("weixin_send_text", ToolRenames.canonical("openclaw_weixin_send_text"))
        assertEquals("weixin_qr_poll", ToolRenames.canonical("openclaw_weixin_qr_poll"))
    }

    @Test
    fun `新名保持不变且归一是幂等的`() {
        assertEquals("weixin_status", ToolRenames.canonical("weixin_status"))
        assertEquals(
            "weixin_send_text",
            ToolRenames.canonical(ToolRenames.canonical("openclaw_weixin_send_text")),
        )
    }

    @Test
    fun `无关工具名原样返回`() {
        assertEquals("read_file", ToolRenames.canonical("read_file"))
        assertEquals("browser_act", ToolRenames.canonical("browser_act"))
    }

    @Test
    fun `列出当前名对应的旧名候选`() {
        // 逐工具开关按工具名存偏好（ToolPrefs），改名后旧 key 成孤儿 →
        // 用户当初的显式禁用被静默抹掉。迁移靠这个反向列表。
        assertEquals(listOf("openclaw_weixin_send_text"), ToolRenames.legacyNames("weixin_send_text"))
        assertTrue(ToolRenames.legacyNames("read_file").isEmpty())
    }

    @Test
    fun `列表归一去重保序`() {
        val out = ToolRenames.canonicalAll(
            listOf("openclaw_weixin_send_text", "read_file", "weixin_send_text", "openclaw_weixin_logs"),
        )
        assertEquals(listOf("weixin_send_text", "read_file", "weixin_logs"), out)
    }
}
