package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 团队自动推进/主动找活/文件监控的界面说明与开关契约。
 *
 * 用户指出：总闸、主动找活、监控需要明确说明；监控没有开关；总闸的作用域要写清。
 */
class TeamAutomationSettingsTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    private val strings by lazy { read("app/src/main/res/values/strings.xml") }
    private val layout by lazy { read("app/src/main/res/layout/settings_card_agent.xml") }
    private val settings by lazy { read("app/src/main/java/com/mcp/SettingsFragment.kt") }
    private val watch by lazy { read("app/src/main/java/com/mcp/CodeWatch.kt") }
    private val pulse by lazy { read("app/src/main/java/com/mcp/RouterPulse.kt") }
    private val docs by lazy { read("docs/super-agent.md") }

    @Test
    fun `界面有明确的团队自动推进与监控说明`() {
        assertTrue(strings.contains("settings_team_auto_title"))
        assertTrue(strings.contains("settings_team_auto_summary"))
        assertTrue(strings.contains("会自己消耗 token"))
        assertTrue(strings.contains("「总闸」说明"))
        assertTrue(strings.contains("跨会话生效"))
        assertTrue(strings.contains("定时自检、主动找活、文件变动监控"))
        assertTrue(strings.contains("受上面总闸控制"))
        assertTrue(layout.contains("tvTeamAutoTitle"))
        assertTrue(layout.contains("tvTeamAutoSummary"))
        assertTrue(layout.contains("switchCodeWatch"))
        assertTrue(settings.contains("switchCodeWatch"))
        assertTrue(docs.contains("总闸（允许团队会话自己接着干）") || docs.contains("总闸"))
    }

    @Test
    fun `文件变动监控有独立开关且受总闸控制`() {
        assertTrue(strings.contains("settings_code_watch\">文件变动监控"))
        assertTrue(watch.contains("KEY_ENABLED"))
        assertTrue(watch.contains("fun setEnabled(ctx: Context, enabled: Boolean)"))
        assertTrue(watch.contains("fun isActive(ctx: Context): Boolean"))
        assertTrue(watch.contains("RouterPulse.isEnabled(ctx)"))
        assertTrue(settings.contains("CodeWatch.setEnabled(ctx, isChecked)"))
        assertTrue(settings.contains("CodeWatch.setWatchPath(requireContext(), path)"))
        assertTrue(pulse.contains("com.mcp.CodeWatch.startIfConfigured(ctx.applicationContext)"))
    }
}
