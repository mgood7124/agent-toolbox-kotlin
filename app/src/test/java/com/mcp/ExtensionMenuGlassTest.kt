package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「扩展」菜单毛玻璃的契约（防回归）。
 *
 * 上一版用 ListPopupWindow + 半透明底色假装毛玻璃：底色再透也只是「半透明卡片」，
 * 背后的内容一点也不会被模糊。真模糊（API 31+ 的 Window.setBackgroundBlurRadius）
 * 只能挂在 Window 上，而 PopupWindow 系拿不到 Window —— 所以实现改成全屏透明 Dialog。
 *
 * 这里锁三件事：
 *  1. 模糊必须真的调下去，且先判断系统是否开启跨窗口模糊（否则部分机型上永远不生效）；
 *  2. 模糊生效时底色要够实（>=90%）：背景的糊由窗口负责，底色太透会把背后高对比
 *     色块透成隐约矩形（下拉菜单上那个方块）—— 不是越透越像毛玻璃；
 *  3. 不能悄悄退回 ListPopupWindow（那意味着毛玻璃又没了）。
 */
class ExtensionMenuGlassTest {

    private fun src(rel: String): String {
        val candidates = listOf(File("src/$rel"), File("../app/src/$rel"))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源文件 $rel（尝试过: ${candidates.joinToString { it.path }}）")
        return f.readText(Charsets.UTF_8)
    }

    private val menu = src("main/java/com/mcp/ExtensionMenu.kt")

    @Test
    fun `使用窗口级背景模糊`() {
        assertTrue("必须调用 Window.setBackgroundBlurRadius", menu.contains("setBackgroundBlurRadius"))
        assertTrue(
            "调模糊前必须判断 WindowManager.isCrossWindowBlurEnabled —— 用户/厂商关掉模糊时它是 false",
            menu.contains("isCrossWindowBlurEnabled"),
        )
        assertTrue("窗口必须声明 FLAG_BLUR_BEHIND，否则部分版本上半径不生效", menu.contains("FLAG_BLUR_BEHIND"))
    }

    @Test
    fun `模糊态玻璃底足够实避免背景色块透出成矩形`() {
        assertTrue(
            "模糊分支里要把底色换成 glass_blur",
            menu.contains("extension_menu_glass_blur"),
        )
        // 背景的糊由窗口级模糊负责，卡片底必须够实（alpha 通道 >= 0xE6 / 90%），
        // 否则背后高对比色块（紫色按钮列）会透过半透明卡片显成隐约矩形。
        fun alphaOf(variant: String): Int {
            val xml = src("main/res/$variant/colors_extension_menu.xml")
            val line = xml.lines().first { "extension_menu_glass_blur" in it && "<color" in it }
            val hex = Regex("#([0-9A-Fa-f]{2})").find(line)?.groupValues?.get(1)
            return hex?.toInt(16) ?: error("$variant glass_blur 颜色格式异常: $line")
        }
        assertTrue("浅色模糊底 alpha 必须 >= 0xE6(90%)，太透会透出背景矩形，当前 ${alphaOf("values").toString(16)}",
            alphaOf("values") >= 0xE6)
        assertTrue("深色模糊底 alpha 必须 >= 0xE6(90%)，太透会透出背景矩形，当前 ${alphaOf("values-night").toString(16)}",
            alphaOf("values-night") >= 0xE6)
    }

    @Test
    fun `菜单项按压态是圆角胶囊而非矩形水波纹`() {
        val itemBg = src("main/res/drawable/bg_extension_menu_item.xml")
        // ripple 必须有 @android:id/mask 把高亮裁进圆角；裸 ripple（无 mask / 无 corners）
        // 长按会从触点铺满整行四角是直角 —— 就是之前"长按太离谱、隐约一个矩形"的根因。
        assertTrue("按压高亮必须有 mask 裁形，不能是裸矩形 ripple",
            itemBg.contains("@android:id/mask"))
        assertTrue("mask 必须是圆角矩形（12dp 胶囊）", "12dp" in itemBg && "corners" in itemBg)
        assertTrue("ripple 的 android:color 不能指向系统 colorControlHighlight（不透明、与玻璃不同色系）",
            "android:color=\"?attr/colorControlHighlight\"" !in itemBg)
        assertTrue("高亮应用自定义低透明色", itemBg.contains("@color/extension_menu_item_hl"))
        // 深浅两套高亮色都要定义，否则切夜览会退回默认（刺眼白块）。
        assertTrue("浅色主题缺少按压高亮色",
            src("main/res/values/colors_extension_menu.xml").contains("name=\"extension_menu_item_hl\""))
        assertTrue("深色主题缺少按压高亮色",
            src("main/res/values-night/colors_extension_menu.xml").contains("name=\"extension_menu_item_hl\""))
        // 菜单项容器不能再铺矩形渐变 drawable（会透出矩形轮廓）。
        val dlg = src("main/res/layout/dialog_extension_menu.xml")
        assertTrue("菜单项容器不应铺 bg_glass_sheen 矩形渐变",
            !dlg.contains("android:background=\"@drawable/bg_glass_sheen\""))
        // item 带左右 margin，高亮两侧留白读起来才是悬浮胶囊。
        val item = src("main/res/layout/item_extension_menu.xml")
        assertTrue("菜单项需带左右 margin 让高亮成悬浮胶囊",
            item.contains("android:layout_marginStart=") && item.contains("android:layout_marginEnd="))
    }

    @Test
    fun `不再回退到 PopupWindow 系`() {
        val tools = src("main/java/com/mcp/ToolsFragment.kt")
        // 只查代码：注释里那句「为何不用 ListPopupWindow」是说明，不算回退。逐行剔掉注释再判。
        val codeOnly = tools.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
            .joinToString("\n")
        assertTrue(
            "扩展菜单不应再用 ListPopupWindow：它拿不到 Window，做不出真毛玻璃",
            !codeOnly.contains("ListPopupWindow"),
        )
        assertTrue("扩展菜单应统一走 ExtensionMenu.show", tools.contains("ExtensionMenu.show("))
    }
}
