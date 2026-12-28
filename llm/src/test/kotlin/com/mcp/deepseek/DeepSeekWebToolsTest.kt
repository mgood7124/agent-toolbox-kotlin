package com.mcp.deepseek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DeepSeek 网页工具（Search / Fetch）的本地可测部分。
 *
 * 只测「不发网络请求」的契约：URL 校验、错误分类、错误体解析、异常语义。
 * 真正的 HTTP 行为依赖服务端，属于联调范畴（不要在单测里打真实端点，会真计费）。
 */
class DeepSeekWebToolsTest {

    // ── Fetch 的 url 本地校验（文档：≤8192、含 host 的 http/https、不能带用户名密码）──

    @Test
    fun `合法 http 与 https URL 通过校验`() {
        DeepSeekWebTools.validateFetchUrl("https://example.com/article")
        DeepSeekWebTools.validateFetchUrl("http://example.com")
        DeepSeekWebTools.validateFetchUrl("https://example.com/a?b=1#c")
    }

    @Test
    fun `非 http 协议被拒`() {
        val e = runCatching { DeepSeekWebTools.validateFetchUrl("ftp://example.com/a") }.exceptionOrNull()
        assertTrue(e is DeepSeekWebTools.DeepSeekWebException)
        assertEquals(DeepSeekWebTools.Kind.INVALID, (e as DeepSeekWebTools.DeepSeekWebException).kind)
    }

    @Test
    fun `缺 host 被拒`() {
        val e = runCatching { DeepSeekWebTools.validateFetchUrl("https:///a") }.exceptionOrNull()
        assertEquals(DeepSeekWebTools.Kind.INVALID, (e as DeepSeekWebTools.DeepSeekWebException).kind)
    }

    @Test
    fun `带用户名密码的 URL 被拒`() {
        // 文档明确：url 不能携带用户名或密码。本地先挡，避免白花一次 400 往返。
        val e = runCatching { DeepSeekWebTools.validateFetchUrl("https://user:pass@example.com/a") }.exceptionOrNull()
        assertEquals(DeepSeekWebTools.Kind.INVALID, (e as DeepSeekWebTools.DeepSeekWebException).kind)
    }

    @Test
    fun `超过 8192 字符的 URL 被拒`() {
        val long = "https://example.com/" + "a".repeat(DeepSeekWebTools.MAX_URL_CHARS)
        val e = runCatching { DeepSeekWebTools.validateFetchUrl(long) }.exceptionOrNull()
        assertEquals(DeepSeekWebTools.Kind.INVALID, (e as DeepSeekWebTools.DeepSeekWebException).kind)
    }

    // ── 异常语义 ──────────────────────────────────────────────

    @Test
    fun `可重试与需充值分别给出不同建议且都不含字段级提示`() {
        val retryable = DeepSeekWebTools.DeepSeekWebException(DeepSeekWebTools.Kind.RETRYABLE, 429, "rate limited", attempts = 3)
        val recharge = DeepSeekWebTools.DeepSeekWebException(DeepSeekWebTools.Kind.NEED_RECHARGE, 402, "insufficient balance")
        val fatal = DeepSeekWebTools.DeepSeekWebException(DeepSeekWebTools.Kind.FATAL, 400, "'count' must be between 1 and 50")

        assertTrue(retryable.retryable)
        assertFalse(recharge.retryable)
        assertFalse(fatal.retryable)

        assertTrue(retryable.advice().contains("429"))
        assertTrue(recharge.advice().contains("充值"))
        assertTrue(fatal.advice().contains("不改请求"))
        // param 恒为 null：任何提示里都不能出现「字段 xxx 不合法」这种按 param 推出的说法。
        for (a in listOf(retryable.advice(), recharge.advice(), fatal.advice())) {
            assertFalse(a.contains("param"))
        }
    }

    @Test
    fun `网络层失败按可重试处理`() {
        val e = DeepSeekWebTools.DeepSeekWebException(DeepSeekWebTools.Kind.NETWORK, -1, "超时")
        assertTrue(e.retryable)
    }

    @Test
    fun `本地校验失败不属于可重试`() {
        val e = DeepSeekWebTools.DeepSeekWebException(DeepSeekWebTools.Kind.INVALID, -1, "url 必须是 HTTP/HTTPS")
        assertFalse(e.retryable)
    }

    // ── 常量与文档一致 ─────────────────────────────────────────

    @Test
    fun `端点常量与文档一致`() {
        assertEquals("https://api.deepseek.com", AuthPrefs.DEEPSEEK_API_BASE_URL)
        assertEquals("/v1/tools/search", AuthPrefs.DEEPSEEK_SEARCH_PATH)
        assertEquals("/v1/tools/fetch", AuthPrefs.DEEPSEEK_FETCH_PATH)
        assertEquals(50, DeepSeekWebTools.MAX_SEARCH_COUNT)
        assertEquals(10, DeepSeekWebTools.DEFAULT_SEARCH_COUNT)
        assertEquals(8192, DeepSeekWebTools.MAX_URL_CHARS)
        assertEquals(128, DeepSeekWebTools.MAX_QUERY_CHARS)
    }

    // ── 空结果不是错误 ────────────────────────────────────────

    @Test
    fun `空 results 是正常结局`() {
        // 文档：搜索正常结束但没有匹配结果时返回空数组（HTTP 200），且不计费。
        val page = DeepSeekWebTools.SearchPage(emptyList())
        assertTrue(page.isEmpty)
        assertEquals(0, page.results.size)
    }

    @Test
    fun `可空字段缺失时为 null 而不是空串`() {
        val r = DeepSeekWebTools.SearchResult(2.4, "t", "u", "s", "sum", "", null, null, null, -1)
        assertNull(r.siteName)
        assertNull(r.siteIcon)
        assertNull(r.date)
        assertEquals(-1, r.authority)
    }
}
