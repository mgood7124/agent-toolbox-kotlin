package com.mcp.core.chat

import com.mcp.serialization.McpJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 窗口级模型的**寻址键**：model_profile_id。
 *
 * 为什么不能只存模型名：同一个模型名可能挂在多个供应商下
 *（如 deepseek-v4-flash 在商汤网关与百炼上都有），只按名字寻址会指错网关。
 * 有 id 时优先按 id 解析出 model/baseUrl/apiKey；id 失效（档案被删）再回退 model 名。
 */
class ChatSessionModelAddressingTest {

    @Test
    fun `档案 id 与模型名一起落盘`() {
        val session = ChatSession(
            id = "oa-1",
            model = "deepseek-v4-flash",
            modelProfileId = "profile-sensenova-1",
        )
        val json = McpJson.encodeToString(session)
        assertTrue(json.contains("model_profile_id"))
        assertTrue(json.contains("profile-sensenova-1"))
        assertEquals(session, McpJson.decodeFromString<ChatSession>(json))
    }

    @Test
    fun `旧会话没有档案 id 时默认空串`() {
        // 升级前的会话只有 model 名；解码必须成功，id 落到空串（走按名回退）。
        val legacy = "{\"id\":\"oa-old\",\"model\":\"glm-5.3\"}"
        val session = McpJson.decodeFromString<ChatSession>(legacy)
        assertEquals("glm-5.3", session.model)
        assertEquals("", session.modelProfileId)
    }

    @Test
    fun `同名模型靠档案 id 区分供应商`() {
        // 两个窗口用同一个模型名，但来自不同供应商 —— 只有 id 能区分。
        val a = ChatSession(id = "oa-a", model = "deepseek-v4-flash", modelProfileId = "p-sensenova")
        val b = ChatSession(id = "oa-b", model = "deepseek-v4-flash", modelProfileId = "p-bailian")
        val restored = McpJson.decodeFromString<List<ChatSession>>(
            McpJson.encodeToString(listOf(a, b))
        )
        assertEquals("p-sensenova", restored[0].modelProfileId)
        assertEquals("p-bailian", restored[1].modelProfileId)
        assertEquals("模型名相同", restored[0].model, restored[1].model)
    }
}
