package com.mcp.composition.plugin

    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test

    class PluginPromptSectionsTest {
        @Test fun `promptSections 与原 prompt 同时解析`() {
            val cap = PluginCapability.fromJsonText("""
                {"prompt":"旧说明","promptSections":[
                  {"id":"redteam.rules","order":42,"stable":true,"title":"红队规则","text":"固定文本"},
                  {"id":"redteam.clock","order":60,"stable":false,"title":"时钟","text":"动态文本"}
                ]}
            """.trimIndent())!!
            assertEquals("旧说明", cap.prompt)
            assertEquals(2, cap.promptSections.size)
            assertEquals("redteam.rules", cap.promptSections[0].id)
            assertEquals(42, cap.promptSections[0].order)
            assertTrue(cap.promptSections[0].stable)
            assertFalse(cap.promptSections[1].stable)
            assertEquals("动态文本", cap.promptSections[1].text)
        }
    }

