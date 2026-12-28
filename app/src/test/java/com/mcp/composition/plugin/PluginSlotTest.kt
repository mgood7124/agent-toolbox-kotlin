package com.mcp.composition.plugin
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 面板插槽的解析契约。
     *
     * 背景：解析层曾经把 `slot` 白名单成只有 `composer_dock`，插件写 `page`（想显示在自定义页面）
     * 会被**静默丢弃**——面板在插件详情页算「1 块」，实际哪都渲染不出来。这几条锁住新语义：
     * 任何 slot 取值都保留，由渲染入口自己筛。
     */
    class PluginSlotTest {
    
        private fun capability(ui: String): PluginCapability =
            PluginCapability.fromJsonText(ui)!!
    
        @Test
        fun `默认插槽仍是输入区不放`() {
            val cap = capability(
                """
                {
                  "target": { "id": "panel-test" },
                  "ui": [{ "id": "main", "title": "面板", "impl": { "kind": "static", "output": "{}" } }]
                }
                """.trimIndent(),
            )
            assertEquals(1, cap.ui.size)
            assertEquals(PluginUiSpec.SLOT_COMPOSER_DOCK, cap.ui[0].slot)
        }
    
        @Test
        fun `page 插槽不再被丢弃`() {
            val cap = capability(
                """
                {
                  "target": { "id": "panel-test" },
                  "ui": [{ "id": "checkup", "slot": "page", "title": "体检", "impl": { "kind": "static", "output": "{}" } }]
                }
                """.trimIndent(),
            )
            assertEquals(1, cap.ui.size)
            assertEquals(PluginUiSpec.SLOT_PAGE, cap.ui[0].slot)
            assertTrue(PluginUiSpec.isPageSlot(cap.ui[0].slot))
        }
    
        @Test
        fun `未知插槽也保留面板`() {
            // 前向兼容：未来新增的插槽不该因为旧宿主不认识就整块面板消失。
            val cap = capability(
                """
                {
                  "target": { "id": "panel-test" },
                  "ui": [{ "id": "future", "slot": "chat_header", "impl": { "kind": "static", "output": "{}" } }]
                }
                """.trimIndent(),
            )
            assertEquals(1, cap.ui.size)
            assertEquals("chat_header", cap.ui[0].slot)
            assertTrue(!PluginUiSpec.isPageSlot(cap.ui[0].slot))
        }
    
        @Test
        fun `缺 id 的面板仍然丢弃`() {
            val cap = capability(
                """
                {
                  "target": { "id": "panel-test" },
                  "ui": [{ "slot": "page", "impl": { "kind": "static", "output": "{}" } }]
                }
                """.trimIndent(),
            )
            assertTrue(cap.ui.isEmpty())
        }
    
        @Test
        fun `坏 JSON 返回 null 而不是抛异常`() {
            assertNull(PluginCapability.fromJsonText("{ not json"))
        }
    }
    