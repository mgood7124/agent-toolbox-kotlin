package com.mcp

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.core.view.doOnPreDraw
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import com.google.android.material.card.MaterialCardView
import kotlin.math.roundToInt

/**
 * 「扩展」下拉菜单：锚在按钮下方右侧的**毛玻璃**卡片。
 *
 * 为什么从 ListPopupWindow 换成 Dialog：
 *  - ListPopupWindow / PopupMenu 的内容挂在 PopupWindow 上，拿不到 [Window] 对象，
 *    也就调不了 [Window.setBackgroundBlurRadius]（Android 12+ 的系统级窗口模糊）。
 *    之前那版只能拿半透明色"模拟"毛玻璃，背后的内容一点都不会被模糊。
 *  - 换成全屏透明 Dialog 后，窗口本身可以模糊；卡片位置由本类按锚点算，
 *    仍然是「贴着按钮下方、右边缘对齐」的下拉卡片，不是底部大面板。
 *
 * 两级降级（不能只做有模糊的那一档）：
 *  - Android 12+ 且系统「窗口与模糊」开着 → 真模糊 + 更透的玻璃底；
 *  - 其余设备 → 86% 不透明的玻璃底 + 顶部高光 + 1dp 描边，文字对比度优先。
 */
object ExtensionMenu {

    /** 菜单项：图标 + 文案。点击行为由调用方按 index 决定，避免这里反向依赖各个 Fragment。 */
    data class Entry(val label: String, val iconRes: Int)

    fun show(anchor: View, entries: List<Entry>, onPick: (Int) -> Unit) {
        val ctx = anchor.context
        // 菜单弹出时键盘若还开着会盖住半张面板，先收掉（与系统下拉菜单一致）
        (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(anchor.windowToken, 0)

        val dialog = Dialog(ctx, R.style.Theme_mcp_GlassMenu)
        val root = LayoutInflater.from(ctx)
            .inflate(R.layout.dialog_extension_menu, null) as FrameLayout
        val card = root.findViewById<MaterialCardView>(R.id.menuCard)
        val itemBox = root.findViewById<LinearLayout>(R.id.menuItems)

        entries.forEachIndexed { index, entry ->
            val row = LayoutInflater.from(ctx).inflate(R.layout.item_extension_menu, itemBox, false)
            row.findViewById<TextView>(R.id.tvExtensionLabel).text = entry.label
            row.findViewById<ImageView>(R.id.ivExtensionIcon).setImageResource(entry.iconRes)
            row.setOnClickListener {
                // 先关卡片再切页：否则新 Fragment 的入场动画会和面板叠在一起
                dialog.dismiss()
                onPick(index)
            }
            itemBox.addView(row)
        }
        // 点到卡片以外的空白即关闭（根布局自己消费空白区的触摸，卡片与菜单行消费自己的）。
        // 卡片必须也接一个空点击：卡片本身默认不可点击，点在菜单行的上下 6dp padding 上时
        // 事件会一路冒泡到根布局，把「点面板内边距」误判成「点外面」而直接关掉。
        root.setOnClickListener { dialog.dismiss() }
        card.setOnClickListener { }

        dialog.setContentView(root)
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setDimAmount(0f)
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(w, false)
            applyGlassBackdrop(ctx, w, card)
        }

        dialog.show()
        // 关键：先把 Dialog 显示出来，root 才有真实的屏幕坐标；再在 root 预绘制时定位卡片。
        // 之前放在 card.doOnLayout 里，card 的初始 gravity 在右上角，第一次 layout 拿到的
        // root 坐标还是窗口坐标系的默认值，算出来的 y 会偏到页面上方 —— 就是你看到的"不在按钮下面"。
        root.doOnPreDraw {
            placeCard(anchor, root, card, ctx)
            // 从锚点方向展开：以卡片右上角为轴轻放大。整窗缩放会让背景一起缩（像"整屏在动"），
            // 所以缩放只作用在卡片上，窗口层面只做淡入。
            card.pivotX = card.width.toFloat()
            card.pivotY = 0f
            card.scaleX = 0.92f
            card.scaleY = 0.92f
            card.alpha = 0f
            card.visibility = View.VISIBLE
            // M3 Expressive：缩放走 spatial 弹簧（有过冲，从锚点方向「弹」出来），
            // 透明度走 effects 弹簧（阻尼 1.0 无过冲，不会闪）。
            // 两者刻意分开：把 alpha 也交给 spatial 会冲过 1.0 被夹值，出现一下白闪。
            MotionSpring.scaleTo(card, 1f)
            MotionSpring.fadeTo(card, 1f)
        }
    }

    /**
     * 把卡片钉在锚点按钮下方、右边缘与按钮对齐。
     *
     * 用「锚点屏幕坐标 − 根布局屏幕坐标」而不是直接拿屏幕 y 当 topMargin：
     * Dialog 窗口的 (0,0) 不一定等于屏幕 (0,0)（是否含状态栏 inset 取决于机型与系统版本），
     * 两者相减后才是窗口内坐标，换设备不会整体偏一条状态栏的高度。
     */
    private fun placeCard(anchor: View, root: View, card: View, ctx: Context) {
        val anchorLoc = IntArray(2)
        val rootLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        root.getLocationOnScreen(rootLoc)
        val lp = card.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.END
        // 卡片必须紧贴锚点按钮下方：一旦这里为了"不出屏"往上挪，出现在工具页就会看着
        // 像整个面板飘到了按钮上方 —— 用户要的是"就在按钮下面"，不是"尽量别出屏"。
        val gap = dp(ctx, 6)
        val anchorBottomInRoot = anchorLoc[1] - rootLoc[1] + anchor.height
        // 底部不能出屏：工具页按钮在最上方，但设置 / 终端等页的锚点可能靠近底部，
            // 条目多时卡片会顶到导航条甚至屏幕外，用户看到的是「菜单被切了一半」。
            // 放得下就贴在锚点下方（保持"就在按钮下面"）；放不下才上移，并留出导航栏安全区。
            val insets = ViewCompat.getRootWindowInsets(root)
            val navBottom = insets?.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )?.bottom ?: 0
            val cardHeight = measureCardHeight(card, lp, root)
            val want = anchorBottomInRoot + gap
            val minTop = dp(ctx, 8)
            val limit = root.height - navBottom - dp(ctx, 8) - cardHeight
            lp.topMargin = if (cardHeight > 0) want.coerceIn(minTop, limit.coerceAtLeast(minTop)) else want
        lp.rightMargin = (root.width - (anchorLoc[0] - rootLoc[0] + anchor.width)).coerceAtLeast(0)
        card.layoutParams = lp
    }

    /**
     * 系统级背景模糊：Android 12+ 且用户没关掉「窗口与模糊」时生效。
     *
     * 背景的"糊"完全由窗口级 setBackgroundBlurRadius 负责，不靠卡片透出来。所以模糊
     * 生效时把底色换成更实的 [R.color.extension_menu_glass_blur]（90%，比 glass 的
     * 86% 还实）：只留极淡通透感，但挡住背后高对比色块 —— 否则那列紫色按钮会透过
     * 半透明卡片显成一块隐约的矩形，正是下拉菜单上看到的那个方块。
     */
    private fun applyGlassBackdrop(ctx: Context, window: Window, card: MaterialCardView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return
        if (!wm.isCrossWindowBlurEnabled) return
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        window.setBackgroundBlurRadius(dp(ctx, 26))
        card.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.extension_menu_glass_blur))
    }

    /**
         * 卡片按内容高度量一次（还没 layout 时 card.height 是 0）。
         *
         * 用 UNSPECIFIED 高度量：卡片是 wrap_content，只有让它自己按内容算，才能知道
         * 会不会超出屏幕下方 —— 用 match_parent 量出来的值没有参考意义。
         */
        private fun measureCardHeight(card: View, lp: FrameLayout.LayoutParams, root: View): Int {
            val width = if (lp.width > 0) lp.width else (root.width.takeIf { it > 0 } ?: 0)
            if (width <= 0) return 0
            val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            card.measure(wSpec, hSpec)
            return card.measuredHeight
        }
    
        private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).roundToInt()
}
