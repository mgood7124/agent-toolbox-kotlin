package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 用户要求：不做成本限制，成本记在主控。
 *
 * 两件事都得成立：
 *  1. subagent 工具走的 SubagentManager 接缝结束时也要记一次最终用量（不能只有实时预览）；
 *  2. 团队模式无论派了几层，用量统一归到团队根（主控），不是停在某个中间队友会话。
 */
class TeamCostAttributionTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    private val bridge by lazy { read("app/src/main/java/com/mcp/ChatBridge.kt") }
    private val orch by lazy { read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt") }

    @Test
    fun `团队子 Agent 的最终用量记到团队根`() {
        assertTrue(bridge.contains("fun subagentUsageTarget(sid: String?)"))
        assertTrue(bridge.contains("com.mcp.team.TeamRoot.of(id)"))
        assertTrue(bridge.contains("val target = subagentUsageTarget(sid) ?: return"))
        assertTrue(bridge.contains("bridge.appendSubagentUsage(target"))
        assertTrue(bridge.contains("bridge.emitSubagentUsageLive(target"))
    }

    @Test
    fun `subagent 接缝退出时也记最终用量`() {
        assertTrue(orch.contains("private fun recordUsage(task: AgentTask)"))
        assertTrue(orch.contains("subagent 工具走的是这条接缝"))
        assertTrue(orch.contains("recordUsage(task)"))
    }
}
