package com.mcp.xposed

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator

/**
 * 注入成功后给官方 DeepSeek 输入框套上的「呼吸发光紫色」描边。
 *
 * 颜色取自 `chat.html` / `chat_desktop.html` 的主题变量：
 *  - `--accent`      = `#7F52FF`（主紫，描边与填充）
 *  - `--accent-soft` = `#C9B6FF`（浅紫柔光晕）
 *
 * 实现取舍：
 *  - **不用 `Paint.setShadowLayer`** —— 硬件加速下对图形描边的 shadow 经常被忽略，
 *    光晕时有时无，跨机型和 API 版本都不稳；这里用多层半透明描边叠加，
 *    任何加速策略下都能稳定看到柔光。
 *  - 圆角矩形向内 `inset` 绘制，让外圈光晕落在 View 的 padding 区域内，
 *    不会被 View 边界裁剪掉（EditText 的 background 绘制受 View bounds 裁剪）。
 *  - `phase` 由 1.8s 无限反向的 [ValueAnimator] 驱动，强度在 0.4..1.0 之间呼吸。
 */
class BreathingGlowDrawable : Drawable(), ValueAnimator.AnimatorUpdateListener {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    @Volatile private var phase = 0f

    private val animator: ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = LinearInterpolator()
        addUpdateListener(this@BreathingGlowDrawable)
        start()
    }

    fun start() {
        if (!animator.isRunning) animator.start()
    }

    override fun onAnimationUpdate(animation: ValueAnimator) {
        phase = animation.animatedValue as Float
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        val t = phase
        val strength = 0.4f + 0.6f * t            // 呼吸强度 0.4..1.0
        val corner = (h * 0.32f).coerceAtMost(28f)

        // 光晕层数 + 每层步进（px）；inset 给足余量，让外圈光晕落在 padding 内。
        val layers = 5
        val step = 3.2f
        val glowPad = step * layers + 2f
        val rect = RectF(
            b.left + glowPad, b.top + glowPad,
            b.right - glowPad, b.bottom - glowPad,
        )

        // 半透明紫色填充，呼吸时轻微加深。
        paint.style = Paint.Style.FILL
        paint.color = ACCENT
        paint.alpha = (16 + 18 * t).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(rect, corner, corner, paint)

        // 多层描边构成由内到外的柔光晕。
        paint.style = Paint.Style.STROKE
        for (i in layers downTo 1) {
            val inset = (layers - i) * step
            val r = RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            paint.color = ACCENT_SOFT
            paint.alpha = ((1f - (i - 1) / layers.toFloat()) * 70 * strength).toInt().coerceIn(0, 255)
            paint.strokeWidth = 2.2f + i
            canvas.drawRoundRect(r, (corner - inset).coerceAtLeast(2f), (corner - inset).coerceAtLeast(2f), paint)
        }

        // 主描边：清晰的紫色边线。
        paint.style = Paint.Style.STROKE
        paint.color = ACCENT
        paint.alpha = (180 * strength).toInt().coerceIn(0, 255)
        paint.strokeWidth = 2.4f
        canvas.drawRoundRect(rect, corner, corner, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        val ACCENT: Int = Color.parseColor("#7F52FF")        // chat.html --accent
        val ACCENT_SOFT: Int = Color.parseColor("#C9B6FF")   // chat.html --accent-soft
    }
}
