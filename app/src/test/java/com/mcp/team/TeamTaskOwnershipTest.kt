package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 团队任务的「归属」与「心跳会不会推进它」。
 *
 * 两件事以前都缺：
 *  1. 任务只记 owner（认领的人），从不记 createdBy（谁登记的）——
 *     一条无主任务在板子上根本看不出是谁派的活；
 *  2. 心跳只看会话自己的待办，不看团队板上有没有能开工的活。
 *     主控把三条任务写进板子、自己没列待办，心跳就认为它没事。
 *
 * 这两条都是「链路通了但语义不全」的典型：功能看着有，实际推不动。
 */
class TeamTaskOwnershipTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    @Test
    fun `任务记创建者而不只是认领者`() {
        val model = read("core/src/main/kotlin/com/mcp/core/team/TeamTask.kt")
        assertTrue("任务模型缺 created_by", model.contains("\"created_by\""))
        assertTrue("任务模型缺创建者显示名", model.contains("\"created_by_name\""))
        // 老数据没有这两个字段，必须能给默认值，否则反序列化直接炸。
        assertTrue("createdBy 必须有默认值", model.contains("val createdBy: String? = null"))
    }

    @Test
    fun `创建链路把创建者一路带下去`() {
        val board = read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt")
        assertTrue("TeamTaskBoard.create 不收创建者", board.contains("createdBy: String? = null"))
        val store = read("app/src/main/java/com/mcp/TeamTaskStore.kt")
        assertTrue("TeamTaskStore.create 没收创建者", store.contains("createdBy: String? = null"))
        val tools = read("app/src/main/java/com/mcp/team/TeamTaskTools.kt")
        assertTrue("工具层没把当前会话记成创建者", tools.contains("createdBy = c.callerId"))
        // 渲染里也要有，否则模型看板时还是不知道是谁登记的。
        assertTrue("看板渲染缺 created_by", tools.contains("put(\"created_by\","))
        // 界面同理。
        val frag = read("app/src/main/java/com/mcp/TeamTasksFragment.kt")
        assertTrue("任务行没显示登记人", frag.contains("登记"))
    }

    @Test
    fun `心跳把团队任务板算作有事要做`() {
        val src = read("app/src/main/java/com/mcp/RouterPulse.kt")
        assertTrue("心跳没有读团队板", src.contains("private fun teamTasks("))
        assertTrue("板子按团队根取", src.contains("com.mcp.team.TeamRoot.of(sid)"))
        assertTrue("只认根本身（子会话由根代劳）", src.contains("if (root != sid) return emptyList()"))
        // 判据：待办 or 板子，任一非空都算有事。
        // 现在「都没有」时不是直接 continue —— 先看「主动找活」开关（默认关）。
        assertTrue("心跳判据没并上板子（tick）", src.contains("if (todos.isEmpty() && board.isEmpty()) {"))
        assertTrue(
            "心跳判据没并上板子（诊断）",
            src.contains("if (todos.isEmpty() && board.isEmpty()) {") &&
                src.contains("noTodo++"),
        )
        // 「主动找活」必须是显式开关（默认关）：没待办时绝不空转。
        assertTrue("主动找活要有开关", src.contains("fun isAutoSeek("))
        assertTrue("主动找活要有冷却", src.contains("allowSeek("))
        // 正文里要说清是团队板上的活，别和「我自己的待办」混在一起。
        assertTrue("自检正文没带团队板", src.contains("团队任务板上还有这些活"))
    }
}
