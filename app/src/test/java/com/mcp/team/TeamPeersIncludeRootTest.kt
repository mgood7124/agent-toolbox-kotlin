package com.mcp.team

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `list_agents(scope="team")` 必须能看到**主控（根会话）**。
 *
 * 病根：teamPeers 只从 ChildSessionIndex.all() 取 —— 那是**子会话**索引，
 * 根（主会话）不在里面 → 子 Agent 的 team 列表里看不到主控。
 * 而它要给主控回话（send_message 父会话）得知道 id。
 */
class TeamPeersIncludeRootTest {

    private fun read(rel: String): String {
        val cands = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        return cands.first { it.exists() }.readText()
    }

    @Test
    fun `teamPeers 必须把根会话列进去`() {
        val src = read("src/main/java/com/mcp/composition/ToolRuntime.kt")
        assertTrue("缺 rootRow", src.contains("val rootRow = if (root.isNotBlank() && root != sid)"))
        assertTrue("根的 label 应为「主控」", src.contains("label = \"主控\""))
        assertTrue("必须把 rootRow 拼到 children 后面", src.contains("children + rootRow"))
    }
}
