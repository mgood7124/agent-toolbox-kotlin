package com.mcp.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `team_say` 的「在线队友」判据契约。
 *
 * 病根（实测）：主控用 `subagent` 派了一个队友（ce2393f0，list_agents 显示 running），
 * 紧接着 `team_say` 群发 → 返回 `delivered:0`「当前没有其他在线队友」。
 *
 * 原因：team_say 的活跃成员从 `AgentTaskRegistry.list()` 取，而那个注册表只有
 * AgentOrchestrator 的任务（agent_workflow / delegate）才会写 —— `subagent` 工具走的是
 * SubagentManager 激活，**不进 AgentTaskRegistry**。于是 subagent 派的队友一个都看不见。
 *
 * 修法：活跃成员改成「ChildSessionIndex 同团队 + subagentRuntime.isRunning」。
 */
class TeamSayOnlinePeersTest {

    private fun read(rel: String): String {
        val cands = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        return cands.first { it.exists() }.readText()
    }

    @Test
    fun `team_say 的在线判据必须是子会话索引加 isRunning`() {
        val src = read("src/main/java/com/mcp/team/TeamTalkTools.kt")
        assertTrue("必须用 ChildSessionIndex 找同团队子会话", src.contains("ChildSessionIndex.all()"))
        assertTrue("必须用 runtime.isRunning 判在线", src.contains("runtime?.isRunning(it.childId) == true"))
        // 不能再拿 AgentTaskRegistry 当「在线队友」的唯一来源（subagent 激活不在里面）
        assertFalse(
            "活跃成员不能再从 AgentTaskRegistry.list() 取（subagent 派的队友不在里面）",
            src.contains("val liveTasks = com.mcp.agent.AgentTaskRegistry.list()")
        )
    }
}
