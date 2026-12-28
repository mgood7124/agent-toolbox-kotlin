package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 未登录时「抽屉/汉堡入口不能消失」的回归测试。
 *
 * 背景 bug：用户选了 DeepSeek 后端但没登录 —— 屏幕上是登录卡（loginCard），
 * listLayout / windowLayout 都是 GONE，而抽屉模式下底栏又被 applyNavMode 设成 GONE。
 * 三个顶栏（listToolbar / windowToolbar / loginToolbar）里当时只有前两个被设了汉堡，
 * 前两个又都不可见 → 整屏没有任何导航入口，用户被困在登录卡上，连设置页都进不去。
 *
 * 修法：给登录卡加了自己的 MaterialToolbar（loginToolbar），并把「要不要显示汉堡」
 * 抽成纯函数 [shouldShowSessionNavIcon]，让三种顶栏走同一处判定。
 *
 * 仓里没有 Robolectric，按既有做法（见 DrawerEdgeGestureTest）只钉纯判定这一层。
 */
class DrawerLoginEntryTest {

    @Test
    fun `抽屉模式下会话页顶栏必须有导航图标`() {
        // 登录卡、会话列表、聊天窗口三处顶栏共用这个判定：
        // 只要抽屉模式成立，任何一屏都必须有打开抽屉的入口。
        assertTrue(shouldShowSessionNavIcon(drawerMode = true))
    }

    @Test
    fun `底栏模式下会话页顶栏不出汉堡`() {
        // 底栏模式导航靠底栏，再放个汉堡就是重复入口（聊天窗口的返回箭头另行处理）。
        assertFalse(shouldShowSessionNavIcon(drawerMode = false))
    }

    @Test
    fun `抽屉模式与边缘手势互不牵连`() {
        // 登录卡上没有可横滑的内容，边缘手势照常放行：未登录也能划出抽屉。
        assertTrue(shouldAllowDrawerEdgeGesture(drawerMode = true, inBrowserTab = false, browserOnHome = true))
        // 反过来，底栏模式下既没有汉堡也不放行手势 —— 两者一致，不会出现
        // 「有入口但打不开」或「能打开但找不到入口」的割裂状态。
        assertFalse(shouldShowSessionNavIcon(drawerMode = false))
        assertFalse(shouldAllowDrawerEdgeGesture(drawerMode = false, inBrowserTab = false, browserOnHome = true))
    }
}
