package com.mcp

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * 可横向抖动的导航图标：把原 Drawable 包一层，按正弦曲线做水平位移。
 *
 * 为什么抖 Drawable 而不是 View：工具栏的 navigationIcon（汉堡/返回箭头）与
 * 底栏 item 的图标**都是 Drawable**，其宿主 View 由 Material 内部创建
 * （NavigationIconView / ItemIconView），业务侧拿不到稳定引用；退一步去依赖
 * `com.google.android.material.internal.NavigationIconView` 这类内部类，又会被
 * Material 库的版本升级打断。包一层 Drawable 只影响绘制时的 canvas 平移，
 * 不动宿主结构，且工具栏与底栏两种入口共用同一套代码。
 *
 * 委托写全（bounds / alpha / colorFilter / state / **tint** 都要转发）而不是继承
 * `androidx.appcompat.graphics.drawable.DrawableWrapper`——那个类在不同 AndroidX
 * 版本里可见性不稳定，自己写死更省事，也少一层依赖。
 *
 * ⚠️ **tint 是最容易漏的那个，别再漏**：Material 的 NavigationBarItemView 是靠
 * `ImageView.setImageTintList` → `drawable.setTintList(...)` 给图标上色的；而基类
 * Drawable 是把 tint 存进字段、等到 `draw()` 里再转成 ColorFilter。本类覆盖了
 * `draw()` 且不调 super，基类那一步就永远不会发生 —— tint 被静默吃掉，
 * 包起来的图标保持自己的 fillColor。症状是「只有被包的那一项不变色」：
 * 底栏第 0 项（会话）被 [com.mcp.MainActivity.bottomNavSessionIcon] 包了层，
 * 于是夜间模式下它是黑的、其余四项是亮的，而它的文字标签却正常变色。
 */
class ShakeableDrawable(
    private val delegate: Drawable,
    /** 抖动幅度（px）。3~4dp 足够醒目，又不至于像故障。 */
    private val amplitudePx: Float,
) : Drawable() {

    /** 抖动相位 0..1，由 [NavAttentionShake] 的动画驱动写入。 */
    var phase: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidateSelf()
        }

    override fun draw(canvas: Canvas) {
        val dx = sin(phase * 2.0 * PI).toFloat() * amplitudePx
        if (dx == 0f) {
            delegate.draw(canvas)
            return
        }
        val checkpoint = canvas.save()
        canvas.translate(dx, 0f)
        delegate.draw(canvas)
        canvas.restoreToCount(checkpoint)
    }

    override fun setAlpha(alpha: Int) { delegate.alpha = alpha }

    override fun setColorFilter(colorFilter: ColorFilter?) { delegate.colorFilter = colorFilter }

    // ── tint：转发给 delegate ──────────────────────────────────────────────
    // 见类注释：漏了它，被包起来的图标就拿不到选中态颜色（表现为「不变色」）。
    override fun setTintList(tint: ColorStateList?) {
        delegate.setTintList(tint)
        invalidateSelf()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setTint(tintColor: Int) {
        delegate.setTint(tintColor)
        invalidateSelf()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = delegate.intrinsicWidth

    override fun getIntrinsicHeight(): Int = delegate.intrinsicHeight

    // bounds / 可见性 / 状态必须转发：Toolbar 与 BottomNavigationView 都会在
    // 布局与状态变化时回调这些方法，不转发会出现「图标不显示」或「阴影丢失」。
    override fun onBoundsChange(bounds: Rect) { delegate.bounds = bounds }

    // setVisible 而非 onVisibilityChange：后者在新版 Drawable 上已不存在（API 24 起移除）。
    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        delegate.setVisible(visible, restart)
        return super.setVisible(visible, restart)
    }

    override fun isStateful(): Boolean = delegate.isStateful

    // 只转发 setState：onStateChange 是 protected，跨实例调不到（委托方自己会处理）。
    override fun setState(state: IntArray): Boolean = delegate.setState(state)
}

/**
 * 「后台会话正在等你回答 ask_user」的导航入口抖动。
 *
 * ## 为什么需要它
 * ask_user 弹窗只在该会话自己的 WebView 里弹。用户若停在**别的会话 / 别的标签页**，
 * 那个弹窗完全不可见，而会话不会推进 —— 表现为「Agent 卡住了，但界面上看不出在等我」。
 * 抽屉里的黄色圆点（见 RoundDotLoadingView.setAwaitingUserInput）只解决了
 * 「列表恰好可见」的那一半；抽屉关着、或用户停在工具/设置页时，仍然没有任何提示。
 *
 * ## 为什么抖导航入口
 * 导航入口（抽屉模式的汉堡、底栏模式的「会话」标签）是**通往会话列表的唯一入口**，
 * 抖它等于在说「列表里有事等你」。不自动弹出、不抢焦点：用户可能正在做别的事。
 *
 * ## 状态是算出来的，不是事件累积的
 * 激活与否由唯一裁决方每次重新推导（见 SessionFragment.refreshNavAttention：
 * 除当前会话外是否还有会话在等回答）。因此「切到那个会话」「回答完成」
 * 「出错中止」等所有终止路径都自然收敛，不必在每条路径上补一次取消 ——
 * 事件驱动的写法最容易漏掉其中一条。
 */
object NavAttentionShake {

    /** 单次往返周期。刻意与圆点动画的 1.1s 呼吸周期错开，避免两处动画同步晃动。 */
    private const val PERIOD_MS = 560L

    /** 抖动幅度（dp）。 */
    private const val AMPLITUDE_DP = 3.5f

    /** 当前抖动目标。同一时刻只应有一个可见的导航入口，故是单值而非集合。 */
    private var current: ShakeableDrawable? = null

    private var animator: ValueAnimator? = null

    /** 是否处于抖动态。 */
    var isActive: Boolean = false
        private set

    /** 把 [drawable] 包成可抖动图标（已是实例则原样返回，避免重复包装）。 */
    fun wrap(context: Context, drawable: Drawable?): ShakeableDrawable? {
        if (drawable == null) return null
        if (drawable is ShakeableDrawable) return drawable
        // mutate()：delegate 是从 menu 取出的 Drawable，可能与别处共用同一份 ConstantState。
        // 下面 setTintList 会写到它身上，不 mutate 就会把 tint 漏给共用者（侧滑抽屉的会话项）。
        return ShakeableDrawable(drawable.mutate(), context.resources.displayMetrics.density * AMPLITUDE_DP)
    }

    /**
     * 换掉当前抖动目标（传 null = 停抖）。
     *
     * 先 [setTarget] 再 [setActive]：目标是新的但尚未激活时不会空转；
     * 反过来则可能对着刚被替换掉的旧 Drawable 抖。
     */
    fun setTarget(target: ShakeableDrawable?) {
        if (current === target) return
        current?.phase = 0f
        current = target
        if (isActive) start()
    }

    /** 开关抖动。由持有「后台是否有会话在等回答」这一事实的唯一裁决方调用。 */
    fun setActive(active: Boolean) {
        if (isActive == active) return
        isActive = active
        if (active) start() else stop()
    }

    private fun start() {
        if (animator != null) return
        val target = current ?: return
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PERIOD_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim -> target.phase = anim.animatedFraction }
        }
        animator = a
        a.start()
    }

    private fun stop() {
        animator?.cancel()
        animator = null
        current?.phase = 0f
    }
}
