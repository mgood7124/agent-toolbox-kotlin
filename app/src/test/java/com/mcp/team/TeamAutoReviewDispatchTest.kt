package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 自动评审调度：auto R2 / critic 模式进入 in_review 后，系统自动派一个只读 plan Critic，
 * 不再等主控手动另派一轮。
 */
class TeamAutoReviewDispatchTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    private val tools by lazy { read("app/src/main/java/com/mcp/team/TeamTaskTools.kt") }
    private val prompt by lazy { read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt") }
    private val review by lazy { read("core/src/main/kotlin/com/mcp/core/team/TeamReview.kt") }
    private val bridge by lazy { read("app/src/main/java/com/mcp/ChatBridge.kt") }

    @Test
    fun `进入评审时自动派只读 Critic`() {
        assertTrue(tools.contains("autoDispatchReview("))
        assertTrue(tools.contains("TeamReviewMode.autoCriticRequired"))
        assertTrue(tools.contains("SubagentStartRequest("))
        assertTrue(tools.contains("planOnly = true"))
        assertTrue(tools.contains("parentSessionId = c.teamId"))
        assertTrue(tools.contains("delivery = SubagentDelivery.PARENT"))
        assertTrue(tools.contains("SubagentToolBinding.require().startActivation"))
        assertTrue(tools.contains("已自动派只读评审者"))
        assertTrue(tools.contains("自动派评审失败"))
        assertTrue(tools.contains("team_review_verdict"))
        assertTrue(tools.contains("autoReviewPrompt"))
    }

    @Test
    fun `自动派规则只在 auto R2 与 critic 模式生效`() {
        assertTrue(review.contains("fun autoCriticRequired"))
        assertTrue(review.contains("CRITIC -> true"))
        assertTrue(review.contains("AUTO -> risk == TeamRisk.R2"))
    }

    @Test
    fun `提示词与主控待评审队列同步自动派 Critic`() {
        assertTrue(prompt.contains("自动派一个只读 Critic"))
        assertTrue(prompt.contains("自动派评审失败"))
        assertTrue(bridge.contains("系统已自动派只读 Critic"))
    }
}
