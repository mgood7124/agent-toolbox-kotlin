package com.mcp

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 给「叠加在 nav_host 上的原生子页」补安全区（状态栏 + 系统导航栏）。
 *
 * 背景：
 * - 本应用 targetSdk=36，Android 15+ 强制边到边，内容区铺满整屏，安全区由各页面自行补。
 * - 主页面（会话/待办/工具/日志/设置）走 MainActivity.applyToolbarTopInset +
 *   applyContentPadding 那套；它们各自的 toolbar 在 applyToolbarTopInset 的白名单里。
 * - 但「工具页里 push 出来的子页」（MCP 管理、技能管理）是后加到 nav_host 的 Fragment，
 *   既不进白名单、也不受主页面 padding 影响，于是：
 *     1) 顶栏压在状态栏下面；
 *     2) 抽屉导航模式下底栏 GONE，列表最后一项被系统导航栏挡住。
 *
 * 因此这两个子页各自调用本函数，给自己的根布局补：
 *   - 顶部：systemBars.top（让顶栏避开状态栏）
 *   - 底部：仅抽屉导航模式补 systemBars.bottom（底栏模式下底部已由底栏保护，
 *     再补会双重留白）。
 *
 * 不改 MainActivity 全局逻辑，避免波及 WebView 的 env(safe-area-inset-*) 适配。
 */
object NativePageInsets {

    /**
     * 给 [root] 挂上 inset 监听：顶部恒补 systemBars.top，底部仅抽屉模式补 systemBars.bottom。
     *
     * 监听器挂在 root 上，随视图销毁自动失效；Fragment 复用时重复调用会用
     * setOnApplyWindowInsetsListener 覆盖旧监听，不会叠加。
     */
    fun apply(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, windowInsets ->
            val bars: Insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars()
                        or WindowInsetsCompat.Type.displayCutout()
            )
            // 底部：仅抽屉导航模式需要子页自己避让系统导航栏。
            // 底栏模式下底栏本身已占据底部并做了避让，这里再补会双重留白。
            val drawerMode = (v.context as? MainActivity)?.isDrawerNavMode() ?: false
            val bottom = if (drawerMode) bars.bottom else 0
            if (v.paddingTop != bars.top || v.paddingBottom != bottom) {
                v.setPadding(v.paddingLeft, bars.top, v.paddingRight, bottom)
            }
            windowInsets
        }
        // 首帧主动请求一次派发，避免 attach 前监听未触发导致顶部仍压状态栏。
        ViewCompat.requestApplyInsets(root)
    }
}
