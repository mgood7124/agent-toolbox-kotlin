package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「正文/工具出来就折掉上面的思考」这条交互的不变量。
 *
 * 用户原话：「只要工具或者正文出来就自动折叠上面的思考，注意，只是上面，
 * 不是全部的否则用户自己打开的你又折叠掉，那就不好了」。
 *
 * 所以这里锁的是**边界**而不是「会不会折」：
 *
 *  1. 正文第一帧、工具卡片出现、整段重渲染 → 都要折（三条入口）；
 *  2. 折的时候必须跳过「用户亲手展开过」的块，否则就是抢用户的操作；
 *  3. 用户点一下要留下标记，否则第 2 条无从判断；
 *  4. 自动展开（思考还在流）也要尊重折叠标记，不能来回抖。
 *
 * ## 为什么用源码契约测试
 *
 * 这是 WebView 里的行为，JVM 单测起不了 DOM。而这几条都是**结构性**的：
 * 「有没有那道 guard」「入口在不在」。用文本断言正好能锁，且改坏时会立刻红。
 * 更细的交互（点击后是否真的保持展开）只能真机验。
 */
class ThinkAutoCollapseTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private val files = listOf("app/src/main/assets/chat.html", "app/src/main/assets/chat_desktop.html")

    @Test
    fun `两端都有自动折叠助手且会跳过用户展开的块`() {
        for (f in files) {
            val t = read(f)
            assertTrue("$f 缺少 collapseThinkAbove", t.contains("function collapseThinkAbove(bubble)"))
            val fn = t.substringAfter("function collapseThinkAbove(bubble)")
                .substringBefore("function renderLinearThink")
            assertTrue("$f 折叠前必须问用户是否展开过", fn.contains("isThinkUserToggled"))
            assertTrue("$f 空思考块不该被折（会留一个空框）", fn.contains("thinkRaw"))
        }
    }

    @Test
    fun `正文与工具卡片三条入口都接了自动折叠`() {
        for (f in files) {
            val t = read(f)
            // content / content_replace 两个分支 + tool_call_start 一处
            val hits = Regex("collapseThinkAbove\\(currentAi\\)").findAll(t).count()
            assertTrue("$f 自动折叠入口太少（找到 $hits 处）", hits >= 4)
        }
    }

    @Test
    fun `用户点击必须留下痕迹`() {
        for (f in files) {
            val t = read(f)
            assertTrue("$f 顶部思考区点击未标记", t.contains("markThinkUserToggled(thinkEl)"))
            assertTrue("$f 线性思考块点击未标记", t.contains("markThinkUserToggled(el)"))
        }
    }

    @Test
    fun `自动展开也要尊重折叠标记`() {
        // 否则「用户折起来 → 思考继续流 → 自动展开」来回抖，标记等于白做。
        for (f in files) {
            val t = read(f)
            val top = t.substringAfter("currentAi.thinkEl.style.display = \"\";").lines().take(6).joinToString("\n")
            assertTrue("$f 顶部思考自动展开未看标记", top.contains("isThinkUserToggled(currentAi.thinkEl)"))
            // 窗口要够长：guard 在函数尾部（delta 累积、渲染之后才决定展不展开）。
            val lin = t.substringAfter("function renderLinearThink(state, delta) {").lines().take(40).joinToString("\n")
            assertTrue("$f 线性思考自动展开未看标记", lin.contains("isThinkUserToggled(tb.el)"))
        }
    }

    @Test
    fun `收尾折叠也要尊重用户展开`() {
        // done / stopped 是「这一轮结束了」，不是「把用户打开的全关掉」的理由。
        for (f in files) {
            val t = read(f)
            val stopped = t.substringAfter("// 思考内容自动折叠").lines().take(4).joinToString("\n")
            assertTrue("$f 停止分支仍是无条件折叠", stopped.contains("collapseThinkAbove"))
        }
    }
}
