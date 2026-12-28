package com.mcp.core.session

import org.junit.Assert.assertEquals
import org.junit.Test

/** 自适应缓存写入等待的纯逻辑测试。 */
class CacheWriteGapTest {

    @Test
    fun `前缀缺口抬升下一轮等待并有上限`() {
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(0L, "append", 64))
        assertEquals(2_000L, CacheWriteGap.nextExtraMs(1_000L, "same", 4_096))
        assertEquals(CacheWriteGap.MAX_EXTRA_MS, CacheWriteGap.nextExtraMs(6_000L, "append", 1_000))
        assertEquals(CacheWriteGap.MAX_EXTRA_MS, CacheWriteGap.nextExtraMs(5_800L, "append", 64))
    }

    @Test
    fun `满前缀命中缓慢回落且不会为负`() {
        assertEquals(500L, CacheWriteGap.nextExtraMs(1_000L, "append", 0, hasShortfall = true))
        assertEquals(0L, CacheWriteGap.nextExtraMs(250L, "same", 0, hasShortfall = true))
        assertEquals(0L, CacheWriteGap.nextExtraMs(0L, "same", 0, hasShortfall = true))
    }

    @Test
    fun `短暂满命中不立即降档以免隔轮抖动`() {
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(1_000L, "append", 0, true, cleanRounds = 1))
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(1_000L, "append", 0, true, cleanRounds = 3))
        assertEquals(500L, CacheWriteGap.nextExtraMs(1_000L, "append", 0, true, cleanRounds = 4))
        // 缺口出现即抬档，与 cleanRounds 无关（调用方同时把 cleanRounds 清零）
        assertEquals(2_000L, CacheWriteGap.nextExtraMs(1_000L, "append", 64, true, cleanRounds = 9))
    }

    @Test
    fun `缺失口径或非追加轮次不改变`() {
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(1_000L, "append", 0, hasShortfall = false))
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(1_000L, "history_changed", 0))
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(1_000L, "config_changed", 0))
        assertEquals(1_000L, CacheWriteGap.nextExtraMs(1_000L, "unknown", 0))
        assertEquals(CacheWriteGap.MAX_EXTRA_MS, CacheWriteGap.nextExtraMs(99_999L, "unknown", 0))
    }
}
