package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 产物历史闭环：旧版本不只可看，还可以作为一次新提交回滚（保留当前版本，重新进评审）。
 */
class TeamArtifactRollbackTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText().replace("\r\n", "\n")

    @Test
    fun `任务工具与状态机支持 rollback`() {
        val tools = read("app/src/main/java/com/mcp/team/TeamTaskTools.kt")
        val board = read("core/src/main/kotlin/com/mcp/core/team/TeamTaskBoard.kt")
        val store = read("app/src/main/java/com/mcp/TeamTaskStore.kt")
        val prompt = read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
        assertTrue(tools.contains("rollback / reopen"))
        assertTrue(tools.contains("integer(\"artifact_version\")"))
        assertTrue(tools.contains("newArtifactVersion = artifactVersion"))
        assertTrue(board.contains("TeamTaskAction.ROLLBACK"))
        assertTrue(board.contains("下游任务"))
        assertTrue(board.contains("withCurrentArchived"))
        assertTrue(store.contains("newArtifactVersion: Int? = null"))
        assertTrue(prompt.contains("action=\"rollback\""))
    }
}
