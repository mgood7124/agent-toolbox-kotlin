package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选端点与失败日志的契约（2026-12-16 真机事故）。
 *
 * ## 现场
 *
 * 用户档案填的是 `https://ai.mikumc.com/v1`。15:50:22 那一轮日志却是：
 *
 * ```
 * [RESP] 请求 http://ai.mikumc.com/v1/responses ...
 * [OPENAI] chat/completions 失败: <html>404 Not Found</html> (nginx)
 * ```
 *
 * 看起来像「同时请求了两个 URL」。真相是两处毛病：
 *  1. https 握手失败后，代码悄悄退到 http 副本 → nginx 回 404 HTML；
 *     公网域名不该做这种「TLS 失败伪装成 404」的降级。
 *  2. 失败日志写死「chat/completions 失败」，实际走的是 Responses 接口。
 */
class EndpointsFallbackTest {

    @Test
    fun `公网 https 不回退 http`() {
        val got = openAIEndpointsFor("https://ai.mikumc.com/v1")
        assertEquals(listOf("https://ai.mikumc.com/v1"), got)
    }

    @Test
    fun `内网 https 保留 http 回退候选`() {
        val got = openAIEndpointsFor("https://192.168.1.9:8000/v1")
        assertEquals(listOf("https://192.168.1.9:8000/v1", "http://192.168.1.9:8000/v1"), got)
        assertEquals(
            listOf("https://localhost:11434/v1", "http://localhost:11434/v1"),
            openAIEndpointsFor("https://localhost:11434/v1"),
        )
        assertEquals(
            listOf("https://10.0.0.2/v1", "http://10.0.0.2/v1"),
            openAIEndpointsFor("https://10.0.0.2/v1"),
        )
    }

    @Test
    fun `填 http 就只用 http`() {
        assertEquals(listOf("http://ai.mikumc.com/v1"), openAIEndpointsFor("http://ai.mikumc.com/v1"))
    }

    @Test
    fun `内网判定覆盖回环与私有网段`() {
        assertTrue(isLocalhostOrLanUrl("https://localhost:11434/v1"))
        assertTrue(isLocalhostOrLanUrl("https://127.0.0.1:8080/v1"))
        assertTrue(isLocalhostOrLanUrl("https://192.168.1.1/v1"))
        assertTrue(isLocalhostOrLanUrl("https://172.16.0.1/v1"))
        assertTrue(isLocalhostOrLanUrl("https://172.31.255.1/v1"))
        assertTrue(isLocalhostOrLanUrl("https://10.1.2.3/v1"))
        assertFalse(isLocalhostOrLanUrl("https://ai.mikumc.com/v1"))
        assertFalse(isLocalhostOrLanUrl("https://172.32.0.1/v1"))
    }

    @Test
    fun `公网 https 握手失败不谎称只支持 http`() {
        val base = "https://opencode.ai/inference/go/openai/v1"
        val msg = openAIHandshakeErrorMessage(
            base,
            openAIEndpointsFor(base),
            "Unable to parse TLS packet header",
            insecureSkipVerify = false,
        )
        assertTrue(msg.contains("公网域名不会自动改用 http"))
        assertFalse("没有尝试过 http 候选就不能断言只支持 http", msg.contains("只支持 http，不支持 https"))
        assertFalse("不能在只试了 https 的候选上说「已自动尝试」", msg.contains("已自动尝试"))
    }

    @Test
    fun `内网 https 回退 http 也失败才断言只支持 http`() {
        val base = "https://192.168.1.9:8000/v1"
        val msg = openAIHandshakeErrorMessage(
            base,
            openAIEndpointsFor(base),
            "Unable to parse TLS packet header",
            insecureSkipVerify = false,
        )
        assertTrue(msg.contains("这个地址只支持 http，不支持 https"))
        assertTrue(msg.contains("已自动尝试"))
    }

    @Test
    fun `证书错误仍提示跳过证书校验`() {
        val msg = openAIHandshakeErrorMessage(
            "https://example.com/v1",
            listOf("https://example.com/v1"),
            "SSL handshake failed: CERTIFICATE_VERIFY_FAILED",
            insecureSkipVerify = false,
        )
        assertTrue(msg.contains("TLS 证书校验失败"))
    }

    @Test
    fun `失败日志按实际接口照实写`() {
        val src = listOf(
            "src/main/kotlin/com/mcp/llm/OpenAIClient.kt",
            "llm/src/main/kotlin/com/mcp/llm/OpenAIClient.kt",
        ).map { java.io.File(it) }.first { it.exists() }.readText()
        assertTrue(
            "失败日志必须按 useResponsesApi 区分接口名",
            src.contains("val apiName = if (config.useResponsesApi) \"responses\" else \"chat/completions\""),
        )
        assertFalse(
            "不能再写死「chat/completions 失败」——走 Responses 时那是假话",
            src.contains("\"chat/completions 失败: \$err\"") ||
                src.contains("\"chat/completions 失败（上游持续不可用"),
        )
    }
}
