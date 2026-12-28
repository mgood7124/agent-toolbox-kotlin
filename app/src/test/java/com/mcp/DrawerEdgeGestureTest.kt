package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置浏览器浏览页禁用「左边缘侧滑呼出侧边栏」的规则。
 *
 * 背景：内嵌浏览器浏览的是任意第三方网页，表格 / 轮播 / 横向滚动都靠横滑手势，
 * 原生按坐标抢边缘手势必然误伤（用户想横滑却拉出了侧边栏）。所以浏览页一律禁滑，
 * 导航入口改到浏览器 FAB 菜单里的「侧边栏」按钮。
 *
 * 只断言纯判定（[shouldAllowDrawerEdgeGesture]）：真实手势链路要 Activity + WebView，
 * 仓里没有 Robolectric，故按仓库既有做法把可测的那部分抽成纯函数来钉住行为。
 */
class DrawerEdgeGestureTest {

    @Test
    fun `浏览器浏览页禁侧滑`() {
        assertFalse(shouldAllowDrawerEdgeGesture(drawerMode = true, inBrowserTab = true, browserOnHome = false))
    }

    @Test
    fun `浏览器起始页保持侧滑`() {
        // 起始页是自家的 browser_home.html，横滑无歧义，且左上角本来就有汉堡按钮。
        assertTrue(shouldAllowDrawerEdgeGesture(drawerMode = true, inBrowserTab = true, browserOnHome = true))
    }

    @Test
    fun `非浏览器页面侧滑照旧`() {
        assertTrue(shouldAllowDrawerEdgeGesture(drawerMode = true, inBrowserTab = false, browserOnHome = false))
        assertTrue(shouldAllowDrawerEdgeGesture(drawerMode = true, inBrowserTab = false, browserOnHome = true))
    }

    @Test
    fun `底栏模式一律禁侧滑`() {
        // 底栏模式没有抽屉可拉（applyNavMode 已锁 LOCK_MODE_LOCKED_CLOSED），别再叠一层手势。
        assertFalse(shouldAllowDrawerEdgeGesture(drawerMode = false, inBrowserTab = false, browserOnHome = false))
        assertFalse(shouldAllowDrawerEdgeGesture(drawerMode = false, inBrowserTab = true, browserOnHome = true))
    }
}
