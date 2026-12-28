package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 团队模式「高效协同」的回归契约（5 个卡点）。
 *
 * P1 任务板硬判据 / P2 subagent task_id 联动 / P3 agent_status 带 fullResult /
     * P4 团队运行保护沿用设置（空闲超时/轮次上限/并发排队超时）/ P5 list_agents 带 progressMessage + 易变段进度。
 */
class TeamModeCoordinationContractTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel), File("../core/" + rel))
        val f = candidates.firstOrNull { it.exists() } ?: error("找不到源码 " + rel)
        return f.readText().replace("\r\n", "\n")
    }

    private val tools by lazy { src("src/main/kotlin/com/mcp/core/subagent/tool/SubagentTools.kt") }
    private val prompt by lazy { src("src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt") }
    private val orch by lazy { src("src/main/java/com/mcp/agent/AgentOrchestrator.kt") }
    private val bridge by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }

    @Test
    fun `P2 subagent 有 task_id 参数并把认领流程写进 prompt`() {
        assertTrue(tools.contains("string(\"task_id\")"))
        assertTrue(tools.contains("team_task_get(task_id="))
        assertTrue(tools.contains("action=\\\"claim\\\""))
        assertTrue("团队模式未传 task_id 要有软提醒", tools.contains("teamModeOf(parentSid)"))
    }

    @Test
    fun `P1 团队提示词有硬判据`() {
        assertTrue(prompt.contains("硬判据"))
        assertTrue(prompt.contains("task_id 传给 `subagent`") || prompt.contains("task_id` 参数"))
    }

    @Test
    fun `P3 agent_status 结算后返回 fullResult`() {
        assertTrue(tools.contains("if (a.fullResult.isNotBlank())"))
        assertTrue(tools.contains("append(a.fullResult.trim())"))
    }

    @Test
    fun `P4 团队模式沿用设置里的并发、空闲超时与轮次上限`() {
        assertFalse("不应再有团队专属并发地板", orch.contains("TEAM_CONCURRENT_FLOOR"))
        assertFalse("不应再有团队专属空闲超时常数", orch.contains("TEAM_IDLE_TIMEOUT_MS"))
        assertTrue(orch.contains("val limit = maxConcurrentSubagents"))
        assertTrue(orch.contains("val idleLimitMs = timeoutMs"))
        assertTrue(orch.contains("while (rounds < maxRounds)"))
        assertTrue(orch.contains("val deadline = System.currentTimeMillis() + timeoutMs"))
        assertFalse(orch.contains("waitForever"))
    }

    @Test
    fun `P5 list_agents 带 progressMessage 且易变段有 team_progress`() {
        assertTrue(tools.contains("val progressMessage: String = \"\""))
        assertTrue(tools.contains("做到："))
        assertTrue(bridge.contains("VolatilePart(\"team_progress\""))
        assertTrue(bridge.contains("private fun teamProgressText("))
    }
}
