package com.mcp.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 薄控制平面第一阶段的接线契约（源码级）。
 *
 * 核心规则的单测在 :core 的 TeamReviewProtocolTest；这里只钉「app 侧有没有接上」：
 * 工具参数、事件日志、人审入口、提示词，任何一处漏接，模型侧就会退回「自己宣布合格」。
 */
class TeamControlPlaneContractTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    private val tools by lazy { read("app/src/main/java/com/mcp/team/TeamTaskTools.kt") }
    private val store by lazy { read("app/src/main/java/com/mcp/TeamTaskStore.kt") }
    private val prompt by lazy { read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt") }

    @Test
    fun `任务工具暴露风险、证据与结构化评审字段`() {
        assertTrue(tools.contains("string(\"risk_level\")"))
        assertTrue(tools.contains("enumValues = listOf(\"r0\", \"r1\", \"r2\", \"r3\")"))
        assertTrue(tools.contains("string(\"review_mode\")"))
        assertTrue(tools.contains("enumValues = listOf(\"auto\", \"main\", \"critic\", \"human\")"))
        assertTrue(tools.contains("string(\"artifact\")"))
        assertTrue(tools.contains("string(\"evidence\")"))
        assertTrue(tools.contains("number(\"confidence\")"))
        assertTrue(tools.contains("string(\"reason\")"))
        assertTrue(tools.contains("string(\"severity\")"))
        assertTrue(tools.contains("string(\"suggested_fix\")"))
        assertTrue(tools.contains("array(\n            \"required_evidence\""))
        assertTrue(tools.contains("newArtifact = args.str(\"artifact\")"))
        assertTrue(tools.contains("newRequiredEvidence ="))
        assertTrue(tools.contains("put(\"review_status\", t.reviewStatus)"))
        assertTrue(tools.contains("put(\"risk_level\", t.riskLevel)"))
        assertTrue(tools.contains("put(\"review_mode\", t.reviewMode)"))
        assertTrue(tools.contains("putJsonObject(\"review\")"))
        assertTrue(tools.contains("boolean(\"include_history\")"))
        assertTrue(tools.contains("artifact_history"))
    }

    @Test
    fun `事件日志落盘并随任务板清理`() {
        assertTrue(store.contains("team_events_"))
        assertTrue(store.contains("TeamEvents.created("))
        assertTrue(store.contains("TeamEvents.updated("))
        assertTrue(store.contains("fun events(ctx: Context, teamId: String)"))
        assertTrue(store.contains("eventsFile(ctx, rootSessionId).delete()"))
    }

    @Test
    fun `审批只能由独立 Critic 或人审入口发起`() {
        val board = read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt")
        assertTrue(board.contains("SELF_REVIEW"))
        assertTrue(board.contains("HUMAN_REQUIRED"))
        assertTrue(board.contains("review_mode=main"))
        assertTrue(board.contains("只有主控可以审批"))
        assertTrue(board.contains("执行者不可自审"))
        assertTrue(board.contains("评审者必须独立于执行者分支"))
        // 工具不暴露 human 参数；人审只能走界面。
        assertFalse(tools.contains("boolean(\"human\")"))
        assertTrue(tools.contains("用 subagent(mode=\\\"plan\\\") 启动"))
        assertTrue(tools.contains("团队根）"))
        assertTrue(tools.contains("fun reviewVerdictTool()"))
        assertTrue(tools.contains("team_review_verdict"))
        val module = read("app/src/main/java/com/mcp/composition/modules/AgentToolsModule.kt")
        assertTrue(module.contains("TeamTaskTools.reviewVerdictTool()"))
        val boxes = read("app/src/main/java/com/mcp/composition/SessionToolboxes.kt")
        assertTrue(boxes.contains("\"team_review_verdict\""))
        val frag = read("app/src/main/java/com/mcp/TeamTasksFragment.kt")
        assertTrue(frag.contains("human = true"))
        assertTrue(frag.contains("action = \"approve\""))
        assertTrue(frag.contains("action = \"reject\""))
        val runtime = read("app/src/main/java/com/mcp/composition/ToolRuntime.kt")
        assertTrue(runtime.contains("reviewerIndependentOf ="))
        assertTrue(runtime.contains("isDescendant"))
        val layout = read("app/src/main/res/layout/item_team_task.xml")
        assertTrue(layout.contains("btnTeamApprove"))
        assertTrue(layout.contains("btnTeamReject"))
    }

    @Test
    fun `提示词把风险分级和独立评审教给主控与队员`() {
        assertTrue(prompt.contains("risk_level"))
        assertTrue(prompt.contains("review_mode"))
        assertTrue(prompt.contains("另派一个独立的 Critic 子 Agent"))
        assertTrue(prompt.contains("review_mode=main"))
        assertTrue(prompt.contains("显式选 `review_mode=main` 时主控可按上面的规则审"))
        assertTrue(prompt.contains("subagent(mode=\"plan\", ...)"))
        assertTrue(prompt.contains("team_review_verdict"))
        assertTrue(prompt.contains("执行者不可自审"))
        assertTrue(prompt.contains("R3"))
        assertTrue(prompt.contains("artifact"))
        assertTrue(prompt.contains("evidence"))
        assertTrue(prompt.contains("confidence"))
        assertTrue(prompt.contains("suggested_fix"))
        assertTrue(prompt.contains("required_evidence"))
        // 旧的「人工验收已下线」契约不能被误改回去。
        assertTrue(prompt.contains("没有人工验收这一档"))
    }

    @Test
    fun `评审中的任务会叫醒团队根`() {
        val pulse = read("app/src/main/java/com/mcp/RouterPulse.kt")
        assertTrue(pulse.contains("awaitingReview"))
        assertTrue(pulse.contains("TeamTaskStatus.IN_REVIEW"))
        val orch = read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        assertTrue(orch.contains("待独立评审"))
    }

    @Test
    fun `团队有主动群发，且只发给在线队友`() {
        val module = read("app/src/main/java/com/mcp/composition/modules/AgentToolsModule.kt")
        val boxes = read("app/src/main/java/com/mcp/composition/SessionToolboxes.kt")
        val talk = read("app/src/main/java/com/mcp/team/TeamTalkTools.kt")
        assertTrue(module.contains("TeamTalkTools.sayTool()"))
        assertTrue(module.contains("TeamTalkTools.feedTool()"))
        assertTrue(boxes.contains("\"team_say\""))
        assertTrue(boxes.contains("\"team_feed\""))
        assertTrue(talk.contains("fun sayTool()"))
        assertTrue(talk.contains("fun feedTool()"))
        assertTrue(talk.contains("team_messages_"))
        assertTrue(talk.contains("fun recentMessages("))
        assertTrue(talk.contains("team_say"))
        // 在线判据：ChildSessionIndex（同团队）+ subagentRuntime.isRunning。
        // 不能只拿 AgentTaskRegistry 判在线 —— `subagent` 工具走 SubagentManager 激活，
        // 不进 AgentTaskRegistry，那样 subagent 派的队友一个都看不见（实测 delivered=0）。
        assertTrue("必须在线上判据用 isRunning", talk.contains("runtime?.isRunning(it.childId) == true"))
        // 不能群发历史子会话（会冷恢复、白烧 token）—— isRunning 过滤保证只发在线的。
        assertFalse(talk.contains("val liveTasks = com.mcp.agent.AgentTaskRegistry.list()"))
        // 提示词要求主控与队员主动沟通。
        assertTrue(prompt.contains("team_say"))
        assertTrue(prompt.contains("team_feed"))
        assertTrue(prompt.contains("主动沟通"))
        assertTrue(prompt.contains("先报备，再动手"))
        assertTrue(prompt.contains("别各干各的") || prompt.contains("别让队友各干各的"))
        val orch = read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        assertTrue(orch.contains("teamStartupSnapshot"))
        assertTrue(orch.contains("团队启动快照"))
        assertTrue(orch.contains("team_task_list / team_feed / list_agents"))
    }

    @Test
    fun `主控能看到待评审队列，产物保留历史版本`() {
        val bridge = read("app/src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(bridge.contains("待处理评审"))
        assertTrue(bridge.contains("team_review_verdict"))
        val model = read("core/src/main/kotlin/com/mcp/core/team/TeamTask.kt")
        assertTrue(model.contains("\"artifact_history\""))
        val board = read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt")
        assertTrue(board.contains("ARTIFACT_HISTORY_MAX"))
        assertTrue(board.contains("TeamArtifactVersion("))
    }
}
