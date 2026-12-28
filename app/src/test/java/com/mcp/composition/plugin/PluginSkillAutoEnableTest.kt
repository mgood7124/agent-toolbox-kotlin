package com.mcp.composition.plugin

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「启用插件 = 启用它附带的技能」这条联动的不变量。
 *
 * 现场：装了带 23 个技能的红队插件，插件页显示已启用，
 * 而 `/skill redteam-active-scan` 直接被拒「该技能已在设置中禁用」。
 * 用户以为插件坏了，实际是两套开关互不知情（技能开关缺省 false）。
 *
 * 这里锁的是**方向与边界**，不是实现细节：
 *  - 启用插件 → 一并打开它附带的技能；
 *  - 禁用插件 → **不动**技能开关（用户可能特意关过其中某几个，不能替他复活）；
 *  - 只写开关，不在这里装工具（工具重扫由插件拓扑变化那条路径统一做）。
 */
class PluginSkillAutoEnableTest {

    private fun manager(): String = read("app/src/main/java/com/mcp/composition/plugin/PluginManager.kt")

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    /**
     * 只取 setEnabled 本身的函数体。
     *
     * 不能用 substringAfter(...).substringBefore(下一个函数)：setEnabled 后面紧跟着的
     * enableBundledSkills 就含有关键词，区间会把它一起卷进来，断言随即失真
     *（这条注释本身就是被它坑过一次的记录）。
     */
    private fun setEnabledBody(): String {
        val t = manager()
        val start = t.indexOf("fun setEnabled(id: String, enabled: Boolean): Boolean {")
        // 从函数开头按花括号配对截取，遇到深度归零即为函数结束。
        val body = StringBuilder()
        var depth = 0
        var seenBrace = false
        for (ch in t.substring(start)) {
            body.append(ch)
            if (ch == '{') { depth++; seenBrace = true }
            else if (ch == '}') {
                depth--
                if (seenBrace && depth == 0) break
            }
        }
        return body.toString()
    }

    @Test
    fun `启用方向要一并打开附带技能`() {
        val body = setEnabledBody()
        assertTrue("启用分支缺少技能联动", body.contains("if (enabled) enableBundledSkills(id)"))
    }

    @Test
    fun `禁用方向不得改动技能开关`() {
        // 关键边界：禁用插件时若把技能写成 false，
        // 用户重新启用插件后「他特意关掉的那几个」会全部复活。
        val body = setEnabledBody()
        // 只看禁用分支里真正执行的那几行：注释里会提到 SkillPreferences（解释为什么不动它），
        // 按整段 contains 判会把「解释」当成「行为」。
        val disableBranch = body.substringAfter("} else {").lines()
            .filterNot { it.trim().startsWith("//") }
            .joinToString("\n")
        assertTrue("禁用分支不应触技能", !disableBranch.contains("enableBundledSkills"))
        assertTrue("禁用分支不应写技能开关", !disableBranch.contains("SkillPreferences"))
    }

    @Test
    fun `技能名以 skill_json 为准且失败有兜底`() {
        val t = manager()
        assertTrue("应有 skillNameOf", t.contains("private fun skillNameOf(dir: File): String"))
        val fn = t.substringAfter("private fun skillNameOf(dir: File): String").lines().take(8).joinToString("\n")
        assertTrue("缺文件要返回空串而不是抛", fn.contains("if (!f.isFile) return \"\""))
    }

    @Test
    fun `只写开关不在这里装工具`() {
        // 装工具是插件拓扑变化那条路径的事（publishPluginTopology → reloadAll）。
        // 在这里顺手装一次会与那次重扫打架（先注册再被注销）。
        val t = manager()
        val fn = t.substringAfter("private fun enableBundledSkills" )
            .lines().take(30).joinToString("\n")
        assertTrue("不应在此注册工具", !fn.contains("registry.register"))
        assertTrue("不应在此重建会话桶", !fn.contains("SessionToolboxes"))
    }
}
