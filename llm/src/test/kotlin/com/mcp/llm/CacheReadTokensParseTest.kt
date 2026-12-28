package com.mcp.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * usage 里「缓存命中 token」的解析口径（[parseCacheReadTokens]）。
 *
 * 真机证据（oa-29dd552b）：`prompt_tokens_details: {}` 全部落在「整段前缀全废」的轮次上
 * （4500 / 4622 / 4669 都是重铺后第一轮），而同样重铺但蹭到部分前缀的轮次（4375 = 6144、
 * 4421 = 226,816、4563 = 8,192）照常报 cached_tokens。→ 这家网关 0 命中时回 `{}`，
 * 不是「未上报」。把 `{}` 记成 -1 会让看板显示「—」，把 0 命中说成「不知道」。
 */
class CacheReadTokensParseTest {

    @Test
    fun `cached_tokens 正常数值直接采用`() {
        assertEquals(123, parseCacheReadTokens(JSONObject("""{"prompt_tokens_details":{"cached_tokens":123}}""")))
        assertEquals(0, parseCacheReadTokens(JSONObject("""{"prompt_tokens_details":{"cached_tokens":0}}""")))
    }

    @Test
    fun `details 为空对象记 -1 未知 而不是 0`() {
        // 4500 / 4669 与上一轮有 ≈8 万 token 逐字节相同，按前缀该命中 8 万，网关却回 {}；
        // 而同样是 seed 的 4563 断在 18,561 字符处照常给了 8,192。
        // → {} 不能读成「0 命中」，是「这一轮没给统计」→ -1 → 看板显示「—」。
        assertEquals(-1, parseCacheReadTokens(JSONObject("""{"prompt_tokens":500,"prompt_tokens_details":{}}""")))
    }

    @Test
    fun `压根没有 details 字段才是未上报 -1`() {
        assertEquals(-1, parseCacheReadTokens(JSONObject("""{"prompt_tokens":500}""")))
    }

    @Test
    fun `DeepSeek 与网关平铺的字段照旧兜底`() {
        assertEquals(77, parseCacheReadTokens(JSONObject("""{"prompt_cache_hit_tokens":77}""")))
        assertEquals(88, parseCacheReadTokens(JSONObject("""{"cached_tokens":88}""")))
        // details 里没有 cached_tokens，但 DeepSeek 顶层字段有 → 取顶层那个非零值。
        assertEquals(99, parseCacheReadTokens(JSONObject("""{"prompt_tokens_details":{},"prompt_cache_hit_tokens":99}""")))
    }
}