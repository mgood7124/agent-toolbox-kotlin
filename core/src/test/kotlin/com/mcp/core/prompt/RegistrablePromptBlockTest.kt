package com.mcp.core.prompt

    import java.security.MessageDigest
    import org.junit.After
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test

    class RegistrablePromptBlockTest {
        @After fun tearDown() {
            PluginPromptBinding.sectionsProvider = null
        PromptBlockId.unregister("plugin.test.rules")
        }

        @Test fun `内置段保持大写旧名与稳定顺序`() {
            assertEquals(20, PromptBlockId.BUILT_IN.size)
            assertEquals("PLUGIN", PromptBlockId.PLUGIN.name)
            // 索引 5 现在是 USER_CONTEXT（order 45，紧接 MCP 之后），PLUGIN 顺延到 6。
            assertEquals(PromptBlockId.USER_CONTEXT, PromptBlockId.BUILT_IN[5])
            assertEquals(PromptBlockId.PLUGIN, PromptBlockId.BUILT_IN[6])
            // 2026-12-07 起多了一块 USER_CONTEXT（order 45，紧接 MCP 之后、插件之前），
            // 用于承载人设档案的「用户追加上下文」。
            assertEquals(
                listOf(0, 10, 20, 30, 40, 45, 50, 60, 65, 70, 80, 90, 100, 110, 120, 130, 140, 150, 160, 170),
                PromptBlockId.BUILT_IN.map { it.order },
            )
        }

        @Test fun `插件段可注册且按 order 与 id 排序`() {
            PluginPromptBinding.sectionsProvider = {
                listOf(
                    PluginPromptBinding.Section("redteam.z", 60, true, "Z", "z"),
                    PluginPromptBinding.Section("redteam.a", 50, true, "A", "a"),
                    PluginPromptBinding.Section("redteam.b", 50, true, "B", "b"),
                )
            }
            val blocks = PluginPromptBinding.registeredSections().map { it.first }
            assertEquals(listOf("plugin.redteam.a", "plugin.redteam.b", "plugin.redteam.z"), blocks.map { it.id })
            assertTrue(blocks.all { it.stable })
            assertTrue(blocks.all { it.mode == PromptBlockMode.COMMON })
        }

        @Test fun `PromptBlockId 注册表接受插件段并拒绝内建命名空间`() {
            val block = PromptBlockId("plugin.test.rules", 42, true, "测试")
            assertEquals(block, PromptBlockId.register(block))
            assertTrue(PromptBlockId.registered().contains(block))
            var rejected = false
            try {
                PromptBlockId.register(PromptBlockId("PLUGIN", 1, true))
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
        }

        @Test fun `非稳定插件段走易变形态`() {
            PluginPromptBinding.sectionsProvider = {
                listOf(PluginPromptBinding.Section("dynamic", 50, false, "动态", "time=now"))
            }
            val id = PluginPromptBinding.registeredSections().single().first
            assertFalse(id.stable)
            assertEquals(PromptBlockMode.VOLATILE, id.mode)
        }

        @Test fun `新增稳定段保持逐字节相同因此前缀哈希不变`() {
            val section = PluginPromptBinding.Section("redteam.rules", 50, true, "红队规则", "固定规则")
            PluginPromptBinding.sectionsProvider = { listOf(section) }
            val first = PluginPromptBinding.registeredSections().single().second.text
            val before = sha256(first)
            PluginPromptBinding.sectionsProvider = { listOf(section) }
            val after = sha256(PluginPromptBinding.registeredSections().single().second.text)
            assertEquals(before, after)
        }

        @Test fun `稳定插件段进入 system 文本且开关生效`() {
            val block = PromptBlockId("plugin.test.system", 50, true, "规则")
            val section = PromptBlockConfig.DEFAULT.section(block, "固定规则", applies = true)
            assertTrue(section.effectiveText == "固定规则" && section.enabled)
            val disabled = PromptBlockConfig.DEFAULT.withEnabled(block, false).section(block, "固定规则", true)
            assertFalse(disabled.enabled)
            PromptBlockId.unregister("plugin.test.system")
        }

        @Test fun `易变插件段可进入独立易变消息`() {
            val rendered = renderOpenAiVolatileSections(
                todoContext = null,
                operationHistory = "",
                complete = true,
                pluginSections = listOf("动态插件规则"),
            )
            assertTrue(rendered.contains("动态插件规则"))
        }

        private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

