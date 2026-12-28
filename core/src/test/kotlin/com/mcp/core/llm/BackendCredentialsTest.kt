package com.mcp.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「凭据是否就绪」判定的回归测试。
 *
 * 背景：这个判定原先在 ChatBridge.checkHealth 与 WebApiServer.health 各写了一份
 * 「token != null」。修好前者时漏了后者，于是选 OpenAI 后端的用户在网页端看到
 * 连接指示器恒为「未连接」、还弹「尚未登录」的误导横幅。
 * 抽成纯函数后这里锁定语义，两个调用点共用同一份实现。
 */
class BackendCredentialsTest {

    @Test
    fun `OpenAI 兼容后端不需要 DeepSeek token`() {
        assertTrue(
            "选了 OpenAI 后端就不该要求登录 DeepSeek（凭据只有 Base URL / API Key）",
            backendCredentialsSatisfied(BackendType.OPENAI, hasDeepSeekToken = false)
        )
        assertTrue(
            "有 token 时当然也满足",
            backendCredentialsSatisfied(BackendType.OPENAI, hasDeepSeekToken = true)
        )
    }

    @Test
    fun `DeepSeek 逆向后端必须有 token`() {
        assertFalse(
            "DeepSeek 逆向依赖服务端会话态，没有 token 不算就绪",
            backendCredentialsSatisfied(BackendType.DEEPSEEK_REVERSE, hasDeepSeekToken = false)
        )
        assertTrue(
            backendCredentialsSatisfied(BackendType.DEEPSEEK_REVERSE, hasDeepSeekToken = true)
        )
    }

    @Test
    fun `Web 自动化后端必须有 token`() {
        assertFalse(
            "Web 自动化驱动的是已登录的 DeepSeek 网页版，没有登录态不算就绪",
            backendCredentialsSatisfied(BackendType.WEB_AUTOMATION, hasDeepSeekToken = false)
        )
        assertTrue(backendCredentialsSatisfied(BackendType.WEB_AUTOMATION, hasDeepSeekToken = true))
    }

    // 回归：白名单式写法漏掉了 MNN，于是「用本地 MNN 模型 + 没登 DeepSeek」的用户
    // 被判为凭据不满足、直接被挡在会话外。改成排除式后，新后端默认免凭据。
    @Test
    fun `本地模型后端 LiteRT 与 MNN 都不需要 DeepSeek token`() {
        for (backend in listOf(BackendType.LITERT, BackendType.MNN)) {
            assertTrue(
                "$backend 是离线本地推理，不该要求 DeepSeek 登录",
                backendCredentialsSatisfied(backend, hasDeepSeekToken = false)
            )
        }
    }

    /**
     * 把全部后端列一遍，防止将来再加后端时忘了决定它要不要凭据。
     * 新后端默认应落在「不需要 token」那一侧（排除式实现）。
     */
    @Test
    fun `全部后端在无 token 时的判定符合契约`() {
        val needsToken = setOf(BackendType.DEEPSEEK_REVERSE, BackendType.WEB_AUTOMATION)
        for (backend in BackendType.entries) {
            val expected = backend in needsToken
            assertEquals(
                "$backend 无 DeepSeek token 时应判定为 ${if (expected) "不满足" else "满足"}",
                !expected,
                backendCredentialsSatisfied(backend, hasDeepSeekToken = false)
            )
        }
    }

    @Test
    fun `有 token 时所有后端都满足`() {
        for (backend in BackendType.entries) {
            assertTrue(backendCredentialsSatisfied(backend, hasDeepSeekToken = true))
        }
    }
}
