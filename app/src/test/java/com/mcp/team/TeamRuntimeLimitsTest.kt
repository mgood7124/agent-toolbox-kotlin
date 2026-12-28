package com.mcp.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 用户目标：团队模式不设不必要的 token 成本上限，但运行保护沿用设置页的参数。
 *
 * 用户明确确认：空闲超时、轮次上限、并发排队超时都是需要的，而且「这些都在设置里」。
 * 这里用源码契约钉住：
 *  1. 子 Agent 的空闲超时 / 轮次上限 / 并发排队超时直接取设置值，不设团队专属地板或豁免；
 *  2. 任务板不因文本长度拒绝交付 / 评审；
 *  3. 主控的进度可见性用真实 subagent 激活路径（ChildSessionIndex + isRunning）。
 */
class TeamRuntimeLimitsTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    private val orch by lazy { read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt") }
    private val bridge by lazy { read("app/src/main/java/com/mcp/ChatBridge.kt") }
    private val board by lazy { read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt") }
    private val boxes by lazy { read("app/src/main/java/com/mcp/composition/SessionToolboxes.kt") }

    @Test
    fun `团队子 Agent 的空闲超时、轮次上限、排队超时都走设置`() {
        assertFalse("不应再有团队专属空闲超时常数", orch.contains("TEAM_IDLE_TIMEOUT_MS"))
        assertFalse("不应再有团队并发地板", orch.contains("TEAM_CONCURRENT_FLOOR"))
        assertTrue("并发上限取设置 agent_max_concurrent", orch.contains("val limit = maxConcurrentSubagents"))
        assertTrue("空闲超时取设置 agent_timeout_sec", orch.contains("val idleLimitMs = timeoutMs"))
        assertTrue("轮次上限取设置 agent_max_rounds", orch.contains("while (rounds < maxRounds)"))
        assertFalse("不能绕过轮次上限", orch.contains("unboundedTeam"))
        assertTrue("排队截止时间取设置 timeoutMs", orch.contains("val deadline = System.currentTimeMillis() + timeoutMs"))
        assertTrue("排队超时给出明确错误", orch.contains("等待并发槽位超时"))
        assertFalse("不能绕过并发排队超时", orch.contains("waitForever"))
        // 工具自身的防挂死超时保留（不是团队生命周期限制）。
        assertTrue(orch.contains("工具 '\$name' 执行超时"))
    }

    @Test
    fun `团队任务板不再按文本长度拒绝内容`() {
        assertFalse(board.contains("SUBJECT_MAX"))
        assertFalse(board.contains("DESCRIPTION_MAX"))
        assertFalse(board.contains("ARTIFACT_MAX"))
        assertFalse(board.contains("EVIDENCE_MAX"))
        assertFalse(board.contains("REVIEW_TEXT_MAX"))
        assertFalse(board.contains("REQUIRED_EVIDENCE_MAX_ITEMS"))
        assertFalse("团队任务数不应有 200 条硬上限", board.contains("MAX_TASKS = 200"))
        assertTrue(board.contains("private fun requiredText(value: String, field: String)"))
        assertTrue(board.contains("private fun optionalText(value: String?)"))
    }

    @Test
    fun `主控进度看真实 subagent 激活路径`() {
        assertTrue(bridge.contains("TeamPresence.isRunning"))
        assertTrue(bridge.contains("ChildSessionIndex.all()"))
        // 不能只靠 AgentTaskRegistry（subagent 工具不进那张表）。
        assertTrue(bridge.contains("AgentTaskRegistry.listByParent(sid)"))
    }

    @Test
    fun `团队模式不再调用有 240s 同步预算的旧 workflow`() {
        // 工具面必须与团队开关正交：按开关摘掉 agent_workflow 会改 tools 数组字节，
        // 整段前缀缓存当场失效。改为工具定义固定下发、团队模式在执行期拒绝。
        assertFalse("工具桶构建不许读团队开关", boxes.contains("ChatBridge.isTeamMode"))
        val workflow = read("app/src/main/java/com/mcp/agent/AgentWorkflow.kt")
        assertTrue(workflow.contains("ChatBridge.isTeamMode(execSid)"))
        assertTrue(workflow.contains("团队模式下不使用 agent_workflow"))
        assertTrue(workflow.contains("team_task_create"))
        assertTrue(workflow.contains("subagent"))
        assertFalse("不再靠工具面剔除 agent_workflow", boxes.contains("def.name == \"agent_workflow\""))
        assertFalse(boxes.contains("\"subagent\", \"agent_workflow\""))
    }
}
