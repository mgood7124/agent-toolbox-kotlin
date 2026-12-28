package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 请求级 baseUrl / apiKey 覆盖。
 *
 * 为什么必须存在：客户端按全局 active profile 构造，而窗口可以选别的供应商的模型。
 * 只覆盖 model 不覆盖 baseUrl，就会出现「模型是 A 家的、请求打到 B 家网关」，
 * 上游直接报 Model xxx isn't included in ...。
 */
class LLMConfigRoutingTest {

    @Test
    fun `默认不覆盖 用客户端配置`() {
        val cfg = LLMConfig(model = "gpt-4o")
        assertNull(cfg.baseUrlOverride)
        assertNull(cfg.apiKeyOverride)
    }

    @Test
    fun `窗口档案可整体覆盖 model 与网关`() {
        val cfg = LLMConfig(
            model = "Hy4",
            baseUrlOverride = "https://token.sensenova.cn/v1/chat/completions",
            apiKeyOverride = "sk-xxx",
        )
        assertEquals("Hy4", cfg.model)
        assertEquals("https://token.sensenova.cn/v1/chat/completions", cfg.baseUrlOverride)
        assertEquals("sk-xxx", cfg.apiKeyOverride)
    }

    @Test
    fun `空串覆盖等同不覆盖`() {
        // 调用方常直接传 profileFor(sid)?.baseUrl，取不到时是 null；
        // 但也要容忍空串（某些档案 baseUrl 未填），客户端按 isNullOrBlank 判定。
        val cfg = LLMConfig(model = "m", baseUrlOverride = "", apiKeyOverride = "")
        assertEquals(true, cfg.baseUrlOverride.isNullOrBlank())
    }
}
