package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 面板渲染协议 v1 解析层的契约（docs/plugin-ui-extension.md §4.3 / §6）。
 *
 * 锁的是「插件写坏了界面也不能把聊天页拖下水」这条底线：
 * 未知组件要降级、超长文本要截断、非法外链要丢掉、坏 JSON 要能被调用方识别。
 */
class PluginUiParserTest {

    @Test
    fun `正常面板解析出全部组件类型`() {
        val json = """
            {"title":"余额","nodes":[
              {"type":"text","text":"DeepSeek 余额"},
              {"type":"value","text":"¥12.34","tone":"ok"},
              {"type":"progress","value":0.62,"text":"本月 62%"},
              {"type":"chips","items":["余额充足","峰时"]},
              {"type":"row","items":[{"type":"button","id":"r","text":"刷新","role":"primary"}]},
              {"type":"divider"}
            ]}
        """.trimIndent()
        val panel = PluginUiParser.parse(json)
        assertTrue(panel != null)
        assertEquals("余额", panel!!.title)
        assertEquals(6, panel.nodes.size)
        assertTrue(panel.nodes[1] is PluginUiNode.Value)
        assertEquals(0.62f, (panel.nodes[2] as PluginUiNode.Progress).value, 0.001f)
        assertEquals(listOf("余额充足", "峰时"), (panel.nodes[3] as PluginUiNode.Chips).items)
        assertEquals(1, (panel.nodes[4] as PluginUiNode.Row).items.size)
        assertEquals(PluginUiNode.Divider, panel.nodes[5])
    }

    @Test
    fun `未知组件降级成文本而不是消失`() {
        val panel = PluginUiParser.parse("""{"nodes":[{"type":"chart","text":"折线图占位"}]}""")
        assertEquals(1, panel!!.nodes.size)
        val node = panel.nodes[0]
        assertTrue(node is PluginUiNode.Text)
        assertEquals("折线图占位", (node as PluginUiNode.Text).text)
    }

    @Test
    fun `未知组件且无文本时整条忽略，不留空白`() {
        val panel = PluginUiParser.parse("""{"nodes":[{"type":"chart"}]}""")
        assertEquals(0, panel!!.nodes.size)
    }

    @Test
    fun `坏 JSON 返回 null 交给调用方显示错误占位`() {
        assertNull(PluginUiParser.parse("not json"))
        assertNull(PluginUiParser.parse(""))
        assertNull(PluginUiParser.parse("{\"nodes\":\"oops\"}"))
    }

    @Test
    fun `超长文本被截断`() {
        val long = "x".repeat(PluginUiParser.MAX_TEXT + 500)
        val panel = PluginUiParser.parse("""{"nodes":[{"type":"text","text":"$long"}]}""")
        assertEquals(PluginUiParser.MAX_TEXT, (panel!!.nodes[0] as PluginUiNode.Text).text.length)
    }

    @Test
    fun `胶囊与按钮数量有上限`() {
        val chips = (1..20).joinToString(",") { "\"c$it\"" }
        val buttons = (1..10).joinToString(",") { "{\"type\":\"button\",\"id\":\"b$it\",\"text\":\"B$it\"}" }
        val panel = PluginUiParser.parse("""{"nodes":[{"type":"chips","items":[$chips]},{"type":"row","items":[$buttons]}]}""")
        assertEquals(PluginUiParser.MAX_CHIPS, (panel!!.nodes[0] as PluginUiNode.Chips).items.size)
        assertEquals(PluginUiParser.MAX_ROW_BUTTONS, (panel.nodes[1] as PluginUiNode.Row).items.size)
    }

    @Test
    fun `节点总数有上限`() {
        val nodes = (1..80).joinToString(",") { "{\"type\":\"divider\"}" }
        val panel = PluginUiParser.parse("""{"nodes":[$nodes]}""")
        assertEquals(PluginUiParser.MAX_NODES, panel!!.nodes.size)
    }

    @Test
    fun `非法外链被丢弃，只保留 http 与 https`() {
        val panel = PluginUiParser.parse(
            """{"nodes":[{"type":"button","id":"a","text":"A","role":"link","url":"javascript:alert(1)"},
               {"type":"button","id":"b","text":"B","role":"link","url":"file:///etc/passwd"},
               {"type":"button","id":"c","text":"C","role":"link","url":"https://example.com"}]}"""
        )
        val nodes = panel!!.nodes
        assertEquals(null, (nodes[0] as PluginUiNode.Button).url)
        assertEquals(null, (nodes[1] as PluginUiNode.Button).url)
        assertEquals("https://example.com", (nodes[2] as PluginUiNode.Button).url)
    }

    @Test
    fun `进度值被夹到 0 到 1`() {
        val panel = PluginUiParser.parse("""{"nodes":[{"type":"progress","value":5},{"type":"progress","value":-3}]}""")
        assertEquals(1f, (panel!!.nodes[0] as PluginUiNode.Progress).value, 0.001f)
        assertEquals(0f, (panel.nodes[1] as PluginUiNode.Progress).value, 0.001f)
    }

    @Test
    fun `空节点数组不算解析失败`() {
        val panel = PluginUiParser.parse("""{"nodes":[]}""")
        assertTrue(panel != null)
        assertTrue(panel!!.isEmpty)
    }
}
