package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **团队开关不许改工具面 / 稳定前缀**（源码契约）。
 *
 * 请求的 token 序列是 `tools + messages(system → 历史 → 易变段)`，缓存按内容前缀匹配。
 * 以前开会团队会：往会话工具桶补派活工具、剔掉 `agent_workflow`、并重建工具桶 ——
 * `tools` 数组一旦变字节，system 与整段历史全部失去前缀缓存；关掉再整体失效一次。
 * 现在团队开关只追加易变段 `team_policy`（[TeamPolicyVolatileTest] 另测），工具面与开关正交。
 */
class TeamTogglePrefixStableTest {

    private fun read(rel: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(6).toList()
        for (base in bases) {
            for (r in listOf(rel, "app/$rel", "../$rel")) {
                val f = File(base, r)
                if (f.isFile) return f.readText().replace("\r\n", "\n")
            }
        }
        error("找不到文件：$rel")
    }

    @Test
    fun `工具桶构建不读团队开关`() {
        val boxes = read("src/main/java/com/mcp/composition/SessionToolboxes.kt")
        val build = boxes.substringAfter("private fun build(sid: String): Toolbox {")
            .substringBefore("\n    }\n")
        assertFalse("工具桶构建不许按团队开关增删工具", build.contains("ChatBridge.isTeamMode"))
        assertFalse("工具桶构建不许剔除 agent_workflow", build.contains("\"agent_workflow\""))
        // 校验入口还在（TEAM_TOOLS 仅用于开会前检查当前预设缺哪些工具）。
        assertTrue(boxes.contains("fun missingTeamTools("))
        assertTrue(boxes.contains("\"team_say\""))
        assertTrue(boxes.contains("\"team_metrics\""))
    }

    @Test
    fun `团队开关不改工具面也不重建工具桶`() {
        val bridge = read("src/main/java/com/mcp/ChatBridge.kt")
        val setFor = bridge.substringAfter("fun setTeamModeFor(sid: String, on: Boolean) {")
            .substringBefore("\n    }\n")
        assertFalse("setTeamModeFor 不许重建工具桶", setFor.contains("SessionToolboxes.rebuild"))
        assertFalse("setTeamModeFor 不许碰工具桶", setFor.contains("SessionToolboxes"))
        val set = bridge.substringAfter("fun setTeamMode(on: Boolean): String {")
            .substringBefore("\n    }\n")
        assertTrue("开会前必须校验当前预设是否具备团队工具", set.contains("missingTeamTools(sid)"))
        assertTrue("缺工具要给出可操作提示", set.contains("工具白名单缺少团队工具"))
        assertTrue(
            "切到缺团队工具的受限预设时要自动关闭团队，不能让团队提示词悬空",
            bridge.contains("切换预设后工具面缺少团队工具，自动关闭团队"),
        )
    }

    @Test
    fun `团队模式靠执行期拒绝旧 workflow 而不是摘掉工具`() {
        val workflow = read("src/main/java/com/mcp/agent/AgentWorkflow.kt")
        val handler = workflow.substringAfter("handler { args ->")
            .substringBefore("val stepsJson")
        assertTrue("handler 入口按执行期会话判团队", handler.contains("ChatBridge.isTeamMode(execSid)"))
        assertTrue("给出替代路径：任务板 + subagent", handler.contains("team_task_create"))
        assertTrue(handler.contains("subagent"))
    }
}
