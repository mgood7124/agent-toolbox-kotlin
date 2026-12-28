package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「主动干活 / 主动找活 / 多 Agent 之间的沟通」的回归契约。
 *
 * - 主动找活：RouterPulse 的 autoSeek 开关（默认关）+ 冷却 + buildSeekBody
 * - 队友沟通：list_agents(scope="team") + teamPeers 注入口 + 提示词里的「和队友沟通」
 */
class TeamProactiveAndPeerTalkTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    @Test
    fun `主动找活是显式开关且默认关`() {
        val pulse = read("app/src/main/java/com/mcp/RouterPulse.kt")
        assertTrue("缺 autoSeek 偏好键", pulse.contains("KEY_AUTO_SEEK"))
        assertTrue("缺 isAutoSeek", pulse.contains("fun isAutoSeek("))
        assertTrue("缺 setAutoSeek", pulse.contains("fun setAutoSeek("))
        assertTrue("缺找活冷却", pulse.contains("SEEK_COOLDOWN_MS"))
        assertTrue("缺找活正文", pulse.contains("private fun buildSeekBody("))
        // 默认关（getBoolean 的默认值必须是 false）
        assertTrue("autoSeek 必须默认关", pulse.contains("getBoolean(KEY_AUTO_SEEK, false)"))
    }

    @Test
    fun `找活正文说清可以什么都不做`() {
        val pulse = read("app/src/main/java/com/mcp/RouterPulse.kt")
        assertTrue(pulse.contains("没有值得做的就什么都不做"))
        assertTrue(pulse.contains("不要为了有产出而造活"))
    }

    @Test
    fun `设置页有主动找活开关`() {
        val frag = read("app/src/main/java/com/mcp/SettingsFragment.kt")
        assertTrue(frag.contains("switchRouterAutoSeek"))
        assertTrue(frag.contains("RouterPulse.setAutoSeek"))
        val layout = read("app/src/main/res/layout/settings_card_agent.xml")
        assertTrue(layout.contains("switchRouterAutoSeek"))
    }

    @Test
    fun `list_agents 有 team 范围且 teamPeers 有注入口`() {
        val tools = read("core/src/main/kotlin/com/mcp/core/subagent/tool/SubagentTools.kt")
        assertTrue(tools.contains("enumValues = listOf(\"children\", \"descendants\", \"team\")"))
        assertTrue(tools.contains("var teamPeers: (String) -> List<SubagentChildRow>"))
        assertTrue(tools.contains("同团队成员"))
        val rt = read("app/src/main/java/com/mcp/composition/ToolRuntime.kt")
        assertTrue(rt.contains("teamPeers = { sid ->"))
    }

    @Test
    fun `提示词教队友互相沟通与主动干活`() {
        val prompt = read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
        assertTrue(prompt.contains("和队友沟通"))
        assertTrue(prompt.contains("list_agents(scope=\"team\")"))
        assertTrue(prompt.contains("主动干活"))
        assertTrue(prompt.contains("[团队自动推进]"))
    }
}
