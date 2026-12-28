package com.mcp.composition.plugin
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 面板协议 v2 新增的两种组件：`table` 与 `image`。
     *
     * 锁三件事：
     *  1. 表格的容量上限（列 / 行 / 单元格）生效，插件塞一万行也撑不爆面板；
     *  2. 没有表头的表格降级成文本（留个空壳比降级更糟）；
     *  3. 图片**只接受插件内的相对路径** —— 绝对路径 / `..` 一律丢弃。
     *
     * 第三条是安全边界，不是格式校验：面板数据来自插件脚本，脚本是外部输入，
     * 放行绝对路径等于让它把 /data/data/... 下的任意文件画到界面上。
     */
    class PluginUiExtraNodeTest {
    
        @Test
        fun `表格解析出列与行`() {
            val json = """
                {"title":"资产","nodes":[
                  {"type":"table","columns":["IP","端口","服务"],
                   "rows":[["10.0.0.5","80","nginx"],["10.0.0.6","22","ssh"]]}
                ]}
            """.trimIndent()
            val panel = PluginUiParser.parse(json)!!
            val t = panel.nodes.single() as PluginUiNode.Table
            assertEquals(listOf("IP", "端口", "服务"), t.columns)
            assertEquals(2, t.rows.size)
            assertEquals("10.0.0.6", t.rows[1][0])
        }
    
        @Test
        fun `表格的列与行都有上限`() {
            val cols = (1..20).joinToString(",") { "\"c$it\"" }
            val row = (1..20).joinToString(",") { "\"v$it\"" }
            val rows = (1..50).joinToString(",") { "[$row]" }
            val json = """{"title":"t","nodes":[{"type":"table","columns":[$cols],"rows":[$rows]}]}"""
            val t = PluginUiParser.parse(json)!!.nodes.single() as PluginUiNode.Table
            assertEquals(PluginUiParser.MAX_COLUMNS, t.columns.size)
            assertEquals(PluginUiParser.MAX_ROWS, t.rows.size)
            // 每行都补齐到列数，前端不用自己处理长短不齐。
            assertEquals(PluginUiParser.MAX_COLUMNS, t.rows[0].size)
        }
    
        @Test
        fun `没有表头的表格降级成文本`() {
            val json = """{"title":"t","nodes":[
                {"type":"table","rows":[["a","b"],["c","d"]]}
            ]}"""
            val node = PluginUiParser.parse(json)!!.nodes.single()
            assertTrue("没有表头应降级成 Text，实际是 " + node::class.simpleName, node is PluginUiNode.Text)
            assertTrue((node as PluginUiNode.Text).text.contains("a"))
        }
    
        @Test
        fun `空表格不产生节点`() {
            val json = """{"title":"t","nodes":[{"type":"table","columns":[],"rows":[]}]}"""
            assertEquals(0, PluginUiParser.parse(json)!!.nodes.size)
        }
    
        @Test
        fun `图片接受插件内相对路径`() {
            val json = """{"title":"t","nodes":[{"type":"image","path":"shots/a.png","caption":"回显"}]}"""
            val img = PluginUiParser.parse(json)!!.nodes.single() as PluginUiNode.Image
            assertEquals("shots/a.png", img.path)
            assertEquals("回显", img.caption)
        }
    
        @Test
        fun `图片拒绝绝对路径与上跳`() {
            for (bad in listOf("/etc/passwd", "../secret.png", "a/../../b.png", "  ")) {
                val json = """{"title":"t","nodes":[{"type":"image","path":"$bad"}]}"""
                val nodes = PluginUiParser.parse(json)!!.nodes
                assertTrue("应丢弃非法路径 [$bad]，实际产出 $nodes", nodes.isEmpty())
            }
        }
    
        @Test
        fun `图片缺少路径时丢弃`() {
            val json = """{"title":"t","nodes":[{"type":"image","caption":"只有说明"}]}"""
            assertEquals(0, PluginUiParser.parse(json)!!.nodes.size)
        }
    
        @Test
        fun `未知组件仍然降级成文本-新类型不破坏兜底`() {
            val json = """{"title":"t","nodes":[{"type":"sparkline","text":"折线图暂不支持"}]}"""
            val node = PluginUiParser.parse(json)!!.nodes.single()
            assertTrue(node is PluginUiNode.Text)
            assertEquals("折线图暂不支持", (node as PluginUiNode.Text).text)
        }
    
        @Test
        fun `坏 JSON 返回 null 由调用方显示占位`() {
            assertNull(PluginUiParser.parse("{not json"))
        }
    }
    