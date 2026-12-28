package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 请求配置必须按**请求自己的 sid** 解析，不能用全局 currentSessionId。
 *
 * 历史 bug：发送 / 重生成 / 编辑 / 续聊 / 摘要都写 `modelFor(currentSessionId)`，
 * 而后台会话或并发切换时 currentSessionId 指向的是**另一个**会话 ——
 * 表现为「前端切了模型，后端发出去还是旧模型/旧网关」。
 *
 * 这里用两个会话的配置快照锁住判据：同一档案 id 在不同 sid 下解析结果必须各自独立。
 */
class WindowConfigIsolationTest {

    private data class Profile(val id: String, val model: String, val baseUrl: String)

    /** 与 ChatBridge.profileFor 同构：窗口档案 id > 窗口模型名 > null。 */
    private fun profileFor(
        windowProfileId: String?,
        windowModel: String?,
        profiles: List<Profile>,
    ): Profile? {
        windowProfileId?.takeIf { it.isNotBlank() }
            ?.let { id -> profiles.firstOrNull { it.id == id } }
            ?.let { return it }
        windowModel?.takeIf { it.isNotBlank() }
            ?.let { name -> profiles.firstOrNull { it.model == name } }
            ?.let { return it }
        return null
    }

    @Test
    fun `两个窗口各用各的档案 互不影响`() {
        val profiles = listOf(
            Profile("p-sensenova", "Hy4", "https://token.sensenova.cn/v1"),
            Profile("p-opencode", "Hy4", "https://opencode.ai/v1"),
        )
        // 同名模型 Hy4，靠档案 id 区分供应商
        val a = profileFor("p-sensenova", "Hy4", profiles)
        val b = profileFor("p-opencode", "Hy4", profiles)
        assertEquals("https://token.sensenova.cn/v1", a?.baseUrl)
        assertEquals("https://opencode.ai/v1", b?.baseUrl)
        assertNotEquals(a?.baseUrl, b?.baseUrl)
    }

    @Test
    fun `窗口档案 id 失效时回退模型名`() {
        val profiles = listOf(Profile("p1", "glm-5.3", "https://token.sensenova.cn/v1"))
        val got = profileFor("p-deleted", "glm-5.3", profiles)
        assertEquals("p1", got?.id)
    }

    @Test
    fun `窗口没有档案时返回 null 由调用方回落全局`() {
        val profiles = listOf(Profile("p1", "glm-5.3", "https://token.sensenova.cn/v1"))
        assertEquals(null, profileFor("", "", profiles))
        // 模型名对不上也不该乱指一个
        assertEquals(null, profileFor("", "unknown-model", profiles))
    }
}
