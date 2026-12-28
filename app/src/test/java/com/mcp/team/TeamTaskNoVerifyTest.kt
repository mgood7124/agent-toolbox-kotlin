package com.mcp.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 团队任务不做人工验收：完成即终态。
 *
 * 曾经有个「已完成 → 等团队根盖章 → 已验收」的两段式，动机是「它说它做完了不等于做对了」。
 * 问题在于那一步**没有人真的会去点**：板子上长期挂着一堆「已完成·待验收」，
 * 分不清是不合格还是没人有空盖章 —— 比单段式更糟。
 *
 * 现在核对的时机是「真要用到这份产出的时候」，方式是自己去看（读文件 / 跑测试），
 * 不是维护一个额外的状态位。
 */
class TeamTaskNoVerifyTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    @Test
    fun `模型层没有验收动作与字段`() {
        val model = read("core/src/main/kotlin/com/mcp/core/team/TeamTask.kt")
        assertFalse("TeamTaskAction 里还有 VERIFY", model.contains("VERIFY(\"verify\")"))
        assertFalse("TeamTask 里还有 verified 字段", model.contains("val verified: Boolean"))
        // 老数据里带 verified / verify_* 键不能把解析打崩：McpJson 是 ignoreUnknownKeys 的，
        // 这里只锁「字段删了、且解析确实宽松」这两点同时成立。
        val json = read("tool-compiler/src/main/kotlin/com/mcp/serialization/McpJson.kt")
        assertTrue("McpJson 必须忽略未知键，否则旧任务板文件会解析失败", json.contains("ignoreUnknownKeys = true"))
    }

    @Test
    fun `状态机与界面都没有验收分支`() {
        val board = read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt")
        assertFalse("状态机还有 VERIFY 分支", board.contains("TeamTaskAction.VERIFY ->"))
        val frag = read("app/src/main/java/com/mcp/TeamTasksFragment.kt")
        assertFalse("界面还有验收回调", frag.contains("confirmVerify"))
        assertFalse("界面还在读 verified", frag.contains("t.verified"))
        assertTrue("完成态应显示「已完成」而不是「待验收」", frag.contains("TeamTaskStatus.COMPLETED -> \"已完成\""))
        val layout = read("app/src/main/res/layout/item_team_task.xml")
        assertFalse("布局里还有验收按钮", layout.contains("btnTeamVerify\""))
    }

    @Test
    fun `提示词不再教模型去盖章`() {
        val prompt = read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
        assertFalse("提示词还在教 action=verify", prompt.contains("action=\\\"verify\\\""))
        assertFalse("提示词还提「待验收」", prompt.contains("已完成·待验收"))
        assertTrue("提示词应说明完成即终态", prompt.contains("没有人工验收这一档"))
    }

    @Test
    fun `工具不再暴露 verify 动作`() {
        val tools = read("app/src/main/java/com/mcp/team/TeamTaskTools.kt")
        assertFalse("工具描述还列着 verify", tools.contains("/ progress / verify"))
        assertFalse("工具结果还在渲染 verified", tools.contains("put(\"verified\""))
    }
}
