package com.mcp

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout

/**
 * 支持边缘手势拉出抽屉的 DrawerLayout。
 *
 * 触摸处理按「当前页面是不是 WebView」分两条路：
 *
 * 1. **原生页面**（待办 / 工具 / 日志 / 设置 / 会话列表）
 *    —— 由本类拦截。没有 WebView 抢事件，原生按坐标判定就够了：
 *       起手在左边缘窄区 + 向右拖动 → 交给 DrawerLayout 拖拽。
 *
 * 2. **WebView 页面**（聊天 / 浏览器）
 *    —— 本类**不拦截**。原因见下：
 *       网页里表格、代码块、长公式都要横滑，只有网页自己知道手指摸到了什么。
 *       若原生按坐标抢事件，用户想滑表格时会误拉出抽屉。
 *       所以由网页（chat.html）判断后经 ChatBridge.openNavDrawer 通知原生。
 *       启用哪条路靠 [setWebViewContentMode] 切换（切页时由 MainActivity 设置）。
 *
 * 踩过的坑（务必别再踩）：曾往 DrawerLayout 里 addView 两条带 gravity 的透明边做触摸代理，
 * 结果 DrawerLayout 把它们当成「第二个抽屉」，onMeasure 直接抛
 *   IllegalStateException: Child drawer has absolute gravity LEFT ...
 * DrawerLayout 的子 View 语义是强约束（带 gravity = 抽屉），不能用它做触摸代理。
 */
class EdgeDrawerLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : DrawerLayout(context, attrs, defStyleAttr) {

    /**
     * 起手区域宽度（px）：屏幕左半边。
     *
     * 早期用固定 24dp/48dp，手机上太窄、很难精准落进去（用户反馈「触发不了」）。
     * 放宽到半屏后，只要在左侧往右划就有机会开抽屉；
     * 纵向滚动、列表滑动不受影响（只有「向右且横向为主」才认）。
     */
    private val edgeWidth: Int by lazy { (resources.displayMetrics.widthPixels * 0.5f).toInt() }

    /** 判定为「横向拖动」的最小位移。 */
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop

    /**
     * 是否启用抽屉手势（抽屉模式开，底栏模式关；内嵌浏览器的浏览页也关，见 MainActivity）。
     *
     * 开关必须同时管住**两条**边缘识别路径，少一条就等于没关：
     *   1. 本类的坐标判定（onInterceptTouchEvent 里直接 openDrawer）；
     *   2. DrawerLayout 内部 ViewDragHelper 的系统级边缘拖拽（见 leftDragger）。
     */
    private var edgeEnabled = true

    /** DrawerLayout 内部的左侧 ViewDragHelper（反射取），用于开关它的边缘拖拽。 */
    private var leftDragger: Any? = null

    /** ViewDragHelper.mTrackingEdges 的句柄；置 0 即完全不跟踪边缘。 */
    private var trackingEdgesField: java.lang.reflect.Field? = null

    /**
     * 当前内容是否为 WebView 页面。
     * true 时本类不拦截（交给网页自己判断），避免误伤表格/代码块横滑。
     */
    private var webViewContent = false

    fun setEdgeGestureEnabled(enabled: Boolean) {
        edgeEnabled = enabled
        applySystemEdgeTracking(enabled)
    }

    /**
     * 同步开关 DrawerLayout 内部 ViewDragHelper 的边缘拖拽（mTrackingEdges）。
     *
     * 为什么不用 setDrawerLockMode(LOCK_MODE_LOCKED_CLOSED) 来关：
     * 锁定是**双向**的 —— 抽屉打开后 onKeyUp 只在 LOCK_MODE_UNLOCKED 时才
     * closeDrawers，横划关闭同样依赖 tryCaptureView（也要求 UNLOCKED）。
     * 而浏览页恰恰要靠菜单按钮 openDrawer 打开抽屉，打开后必须还能正常关掉，
     * 所以只能精准地关掉「从边缘起手」这一件事。
     *
     * 关掉后 onInterceptTouchEvent 的坐标判定也不再生效（edgeEnabled 同步为 false），
     * 触摸事件原样落到 WebView，网页里的横滑（表格 / 轮播）恢复正常。
     */
    private fun applySystemEdgeTracking(enabled: Boolean) {
        val helper = leftDragger ?: return
        val field = trackingEdgesField ?: return
        runCatching {
            field.isAccessible = true
            // ViewDragHelper.EDGE_LEFT = 1；置 0 = 不跟踪任何边（构造默认即 EDGE_LEFT）
            field.setInt(helper, if (enabled) 1 else 0)
        }
    }

    fun setWebViewContentMode(isWebView: Boolean) {
        webViewContent = isWebView
    }

    /** 本次手势是否由左边缘起手（决定要不要抢）。 */
    private var armed = false
    private var downX = 0f
    private var downY = 0f

    init {
        // 放宽内部 ViewDragHelper 的边缘判定宽度（默认仅 20dp）。
        runCatching {
            // 注意：这里用固定的 48dp，不要用 edgeWidth（它是半屏）——
            // 那是给「我们自己的拦截判定」用的；ViewDragHelper 的 edgeSize 影响的是
            // 系统级的边缘识别，设成半屏会让整屏左半边都变成系统边缘区，干扰正常操作。
            val sysEdge = (48 * resources.displayMetrics.density).toInt()
            val f = DrawerLayout::class.java.getDeclaredField("mLeftDragger")
            f.isAccessible = true
            val helper = f.get(this)
            val edgeField = try {
                helper.javaClass.superclass?.getDeclaredField("mEdgeSize")
            } catch (e: NoSuchFieldException) {
                null
            } ?: helper.javaClass.getDeclaredField("mEdgeSize")
            edgeField.isAccessible = true
            edgeField.setInt(helper, sysEdge)
            // 顺带取下边缘跟踪的开关句柄：setEdgeGestureEnabled 要靠它关掉系统级边缘拖拽。
            leftDragger = helper
            trackingEdgesField =
                helper.javaClass.getDeclaredField("mTrackingEdges").apply { isAccessible = true }
        }
        // 初始状态与 edgeEnabled（默认 true）对齐：EDGE_LEFT。
        applySystemEdgeTracking(edgeEnabled)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // 两条路都不该由原生抢的情况：手势关闭 / 底栏模式 / WebView 页面
        if (!edgeEnabled || webViewContent) return super.onInterceptTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                // 起手在左边缘窄区、且左侧抽屉是关着的 → 进入待命状态
                armed = ev.x <= edgeWidth && !isDrawerOpen(GravityCompat.START)
                return super.onInterceptTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!armed) return super.onInterceptTouchEvent(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                // 向右、横向为主、位移够大 → 确认是抽屉手势。
                //
                // 这里**直接 openDrawer**，而不是 return true 让父类拖拽跟随：
                // return true 只是声明「我要拦截」，但 DrawerLayout 内部的 ViewDragHelper
                // 并不会因为这一句话就开始跟踪——它有自己的边缘判定（20dp 内、且起手点
                // 在它认可的范围内）。我们的 48dp 边缘超出了它的认知，于是出现
                // 「拦截了但抽屉不动」。直接 openDrawer 最简单可靠。
                // 位移门槛：用 20dp 而不是 touchSlop（后者仅约 8px，手指一抖就误触）
                val minDx = (20 * resources.displayMetrics.density).toInt()
                if (dx > minDx && Math.abs(dx) > Math.abs(dy)) {
                    armed = false
                    openDrawer(GravityCompat.START)
                    return true
                }
                // 往左划或纵向为主：不是抽屉手势，放弃
                if (dx < -touchSlop || Math.abs(dy) > Math.abs(dx)) {
                    armed = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> armed = false
        }
        return super.onInterceptTouchEvent(ev)
    }
}
