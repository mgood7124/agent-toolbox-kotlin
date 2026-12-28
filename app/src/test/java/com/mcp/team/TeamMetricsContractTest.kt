package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 协同可观测：team_metrics 只读汇总事件日志；工具注册与提示词都要接通。
 */
class TeamMetricsContractTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    @Test
    fun `team_metrics 工具注册且从事件汇总指标`() {
        val tool = read("app/src/main/java/com/mcp/team/TeamMetricsTools.kt")
        assertTrue(tool.contains("fun metricsTool()"))
        assertTrue(tool.contains("TeamMetrics.summarize"))
        assertTrue(tool.contains("TeamTaskStore.events"))
        assertTrue(tool.contains("avg_review_latency_ms"))
        assertTrue(tool.contains("tasks_by_risk"))
        val module = read("app/src/main/java/com/mcp/composition/modules/AgentToolsModule.kt")
        assertTrue(module.contains("TeamMetricsTools.metricsTool()"))
        val boxes = read("app/src/main/java/com/mcp/composition/SessionToolboxes.kt")
        assertTrue(boxes.contains("\"team_metrics\""))
        val metrics = read("core/src/main/kotlin/com/mcp/core/team/TeamMetrics.kt")
        assertTrue(metrics.contains("reviewRejected"))
        assertTrue(metrics.contains("avgReviewLatencyMs"))
        assertTrue(metrics.contains("humanVerdicts"))
        val prompt = read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
        assertTrue(prompt.contains("team_metrics"))
    }
}
