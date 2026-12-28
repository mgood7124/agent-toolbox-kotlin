package com.mcp

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 斜杠候选栏的两条行为契约（回归：点完候选不关、插入不带空格）。
 *
 * 根因是两处独立缺陷叠在一起：
 *  1. `commandItems` 只给 `/skill` 补尾随空格，`/goal`、`/compress`、`/system` 都没有；
 *  2. `updateSuggest` 把「已输入的内容含空格」当成继续补全 —— 于是点完 `/goal`
 *     插入的字符串又被匹配成一次新补全，面板原地复活。
 */
class SlashSuggestContractTest {

    private fun asset(name: String): String {
        val rel = "src/main/assets/$name"
        val f = listOf(File(rel), File("app/$rel")).firstOrNull { it.isFile }
        assertTrue("找不到 $name（workingDir=" + File(".").absolutePath + "）", f != null)
        return f!!.readText()
    }

    private fun body(src: String, name: String): String {
        val head = src.indexOf("function $name(")
        assertTrue("找不到函数 $name", head >= 0)
        var d = 0
        var started = false
        var i = head
        while (i < src.length) {
            if (src[i] == '{') { d++; started = true }
            if (src[i] == '}') {
                d--
                if (started && d == 0) return src.substring(head, i + 1)
            }
            i++
        }
        return ""
    }

    private fun assertBoth(file: String) {
        val src = asset(file)

        // ① 命令候选一律带尾随空格（不能只给 /skill 特判）
        val cmd = body(src, "commandItems")
        assertTrue("$file: commandItems 函数体没截到", cmd.isNotEmpty())
        assertTrue(
            "$file: 命令候选必须统一补尾随空格（/goal 要接参数，也才能触发「已收尾」判据）",
            cmd.contains("c.cmd + \" \""),
        )
        assertTrue("$file: 不该再有只给 /skill 的特判", !cmd.contains("c.cmd === \"/skill\""))

        // ② 含空格即隐藏：命令写完了，后面是参数
        val upd = body(src, "updateSuggest")
        assertTrue("$file: updateSuggest 函数体没截到", upd.isNotEmpty())
        assertTrue(
            "$file: 出现空格后必须关面板（否则点完候选原地复活）",
            upd.contains("if (sp >= 0) { skillSuggest.style.display = \"none\""),
        )

        // ③ 点击插入后立刻收起，不等下一次重算
        val rs = body(src, "renderSuggest")
        assertTrue("$file: renderSuggest 函数体没截到", rs.isNotEmpty())
        val iInsert = rs.indexOf("inputEl.value = it.insert")
        val iHide = rs.indexOf("skillSuggest.style.display = \"none\"", iInsert)
        assertTrue("$file: 插入后必须立刻隐藏面板", iInsert >= 0 && iHide > iInsert)
    }

    @Test
    fun `手机版`() = assertBoth("chat.html")

    @Test
    fun `桌面版`() = assertBoth("chat_desktop.html")
}
