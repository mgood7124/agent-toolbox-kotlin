package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 评审者只读硬校验：Critic 必须是 plan 只读；planOnly 还要随子会话描述符持久化，
 * 否则冷恢复会把只读 Critic 变回可写。
 */
class TeamReviewerReadOnlyTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    @Test
    fun `裁决入口传递只读标志且状态机硬校验`() {
        val runtime = read("app/src/main/java/com/mcp/composition/ToolRuntime.kt")
        val tools = read("app/src/main/java/com/mcp/team/TeamTaskTools.kt")
        val board = read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt")
        val orch = read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        assertTrue(runtime.contains("isReadOnlyReviewer = orchestrator.currentAgentPlanOnly()"))
        assertTrue(tools.contains("reviewerReadOnly = c.isReadOnlyReviewer"))
        assertTrue(board.contains("独立评审必须在只读 plan 模式"))
        assertTrue(orch.contains("fun currentAgentPlanOnly()"))
    }

    @Test
    fun `planOnly 随子会话描述符保存并在恢复时还原`() {
        val descriptor = read("core/src/main/kotlin/com/mcp/core/subagent/SubagentDescriptor.kt")
        val manager = read("core/src/main/kotlin/com/mcp/core/subagent/SubagentManager.kt")
        val factory = read("app/src/main/java/com/mcp/agent/subagent/OrchestratorAgentFactory.kt")
        assertTrue(descriptor.contains("val planOnly: Boolean = false"))
        assertTrue(descriptor.contains("put(\"planOnly\", true)"))
        assertTrue(manager.contains("planOnly = request.planOnly"))
        assertTrue(manager.contains("planOnly = descriptor.planOnly"))
        assertTrue(factory.contains("planOnly = request.planOnly"))
    }
}
