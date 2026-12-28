package com.mcp.core.chat
    
    import com.mcp.serialization.McpJson
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 窗口级偏好（模型 / 推理开关 / 搜索开关）的序列化与向后兼容。
     *
     * 事实源是 ChatSession：设置页「当前」只是**新建窗口的默认值**，
     * 已有窗口各自记自己的 model 与两个开关。
     */
    class ChatSessionWindowPrefsTest {
    
        @Test
        fun `窗口级模型与推理开关按蛇形字段落盘`() {
            val session = ChatSession(
                id = "oa-1",
                title = "Demo",
                model = "mimo-x-pro-preview",
                thinkingEnabled = true,
                searchEnabled = true,
            )
            val json = McpJson.encodeToString(session)
            assertTrue("模型字段应落盘", json.contains("\"model\""))
            assertTrue("推理开关应为蛇形键", json.contains("\"thinking_enabled\""))
            // 两个窗口开关必须都落盘：此前 search 被 setSessionOptions 收下就丢，
            // 打开窗口时又硬编码回填 false，表现为「搜索开了切走再回来又关了」。
            assertTrue("搜索开关应为蛇形键", json.contains("\"search_enabled\""))
            assertTrue(json.contains("mimo-x-pro-preview"))
            assertEquals(session, McpJson.decodeFromString<ChatSession>(json))
        }
    
        @Test
        fun `旧会话缺字段时默认不思考且模型为空`() {
            // 升级前的会话 JSON 没有 thinking_enabled；解码必须成功且落到安全默认值。
            val legacy = """{"id":"oa-old","title":"旧会话"}"""
            val session = McpJson.decodeFromString<ChatSession>(legacy)
            assertEquals("oa-old", session.id)
            assertFalse("旧会话默认不思考", session.thinkingEnabled)
            assertFalse("旧会话默认不搜索", session.searchEnabled)
            assertEquals("旧会话模型为空（打开时再固化为当时默认）", "", session.model)
        }
    
        @Test
        fun `两个窗口的偏好互不影响`() {
            val a = ChatSession(id = "oa-a", model = "glm-5.3", thinkingEnabled = true)
            val b = ChatSession(id = "oa-b", model = "mimo-x-pro-preview", thinkingEnabled = false, searchEnabled = true)
            val list = listOf(a, b)
            val restored = McpJson.decodeFromString<List<ChatSession>>(McpJson.encodeToString(list))
            assertEquals("glm-5.3", restored[0].model)
            assertTrue(restored[0].thinkingEnabled)
            assertEquals("mimo-x-pro-preview", restored[1].model)
            assertFalse(restored[1].thinkingEnabled)
            assertTrue("搜索开关同样按会话隔离", restored[1].searchEnabled)
        }
    }
    