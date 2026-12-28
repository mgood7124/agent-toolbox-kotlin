package com.mcp.composition.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 安全区接线的守门测试。
 *
 * 踩过的坑：页面 60ms 后去问 AppBridge.safeArea()，而那一刻视图还没 attach、
 * inset 还没派发，拿到的全是 0 —— 页面看起来「完全没避让」。
 * 只做「页面主动问」这条路是不够的，必须同时有「宿主拿到真值后推一次」。
 */
class SafeAreaWiringTest {

    private fun read(vararg rels: String): String {
        val candidates = rels.flatMap { listOf(File(it), File("../app/" + it), File("../../" + it)) }
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到文件: " + rels.joinToString())
        return f.readText().replace("\r\n", "\n")
    }

    private val frag: String by lazy { read("src/main/java/com/mcp/pages/CustomPageFragment.kt") }

    @Test
    fun `必须用真实已派发的 rootWindowInsets`() {
        assertTrue(
            "要用 wv.rootWindowInsets：ViewCompat.getRootWindowInsets 在未 attach 时返回 null，" +
                "会让 safeArea 全返回 0",
            frag.contains("wv.rootWindowInsets"),
        )
        // 只扫**代码行**：注释里写「不能用 ViewCompat.getRootWindowInsets」正是必要说明。
        val codeLines = frag.lines().filterNot { l ->
            val t = l.trim()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }
        assertFalse(
            "不能再用 ViewCompat.getRootWindowInsets（attach 前拿不到）",
            codeLines.any { it.contains("ViewCompat.getRootWindowInsets") },
        )
    }

    @Test
    fun `宿主必须在 inset 派发后主动推一次`() {
        assertTrue(
            "必须有 OnApplyWindowInsetsListener 主动回调页面",
            frag.contains("setOnApplyWindowInsetsListener(wv)"),
        )
        assertTrue(
            "回调的 JS 入口名必须与页面约定一致（__dshSafeArea）",
            frag.contains("__dshSafeArea"),
        )
    }

    @Test
    fun `safeArea 永不为 null`() {
        // 拿不到 inset 也要回一个**结构完整**的对象。返回 null 会让页面
        // JSON.parse 失败并静默放弃避让 —— 那正是「怎么改都不避让」的一个成因。
        assertTrue("必须有 getOrElse 兜底分支", frag.contains(".getOrElse {"))
        assertTrue("兜底里也要给全四个方向", frag.contains(".put(\"top\", 0)"))
        assertTrue("兜底必须带 source=none，页面据此显示排障信息", frag.contains("\"source\", \"none\""))
    }

    @Test
    fun `inset 为 0 时必须用系统资源兜底`() {
        // 宿主 Activity 消费过 systemBars 后，子视图拿到的 inset 常常是 0，
        // 而 0 与「本机真没有系统栏」无法区分 —— 不兜底就是永远不避让。
        assertTrue("必须读 status_bar_height", frag.contains("\"status_bar_height\""))
        assertTrue("必须读 navigation_bar_height", frag.contains("\"navigation_bar_height\""))
        assertTrue("必须优先用 inset、其次资源值", frag.contains("if (rTop > 0) rTop else resTop"))
    }
}
