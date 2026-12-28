package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 抽屉「划出即自动刷新会话列表」的节流规则。
 *
 * 背景：会话列表已整体搬进侧滑抽屉（默认导航模式），每次划出都会触发一次刷新；
 * 但「拖一半收回、再划开」是常见手势，而 DeepSeek 后端每次刷新都要打一次
 * fetchSessions 网络请求——不节流就等于让用户自己制造请求风暴。
 *
 * 只断言纯判定（[shouldAutoRefreshDrawer]）：真实刷新链路要 Activity + Fragment，
 * 仓里没有 Robolectric，故按仓库既有做法把可测的那部分抽成纯函数来钉住行为。
 */
class DrawerRefreshThrottleTest {

    @Test
    fun `首次划出必刷新`() {
        // lastRefreshAt = 0 表示「从未刷新过」；elapsedRealtime 从开机起算，差值必然远超间隔
        assertTrue(shouldAutoRefreshDrawer(0L, 120_000L))
    }

    @Test
    fun `间隔内的重复划出不刷新`() {
        val last = 50_000L
        assertFalse(shouldAutoRefreshDrawer(last, last))   // 同一毫秒内
        assertFalse(shouldAutoRefreshDrawer(last, last + DRAWER_REFRESH_MIN_INTERVAL_MS - 1))
    }

    @Test
    fun `超过最小间隔后允许再刷新`() {
        val last = 50_000L
        assertTrue(shouldAutoRefreshDrawer(last, last + DRAWER_REFRESH_MIN_INTERVAL_MS))
    }
}
