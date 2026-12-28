package com.mcp.ptc

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 子 Agent **终止协议**的工具是否进了工具目录的契约测试。
 *
 * 背景（P0，真机表现为「子 Agent 跑满默认轮次仍在继续」）：
 * `ToolCatalog` 曾以「弱协议后端起不了子 Agent，留着只是给模型一个调不通的工具」为由，
 * 删掉了 `agent_complete` / `agent_progress` 的登记。但门控真正的落点在 PresetRuntime：
 *
 * ```
 * for (agentControl in AGENT_CONTROL_TOOLS) catalog.get(agentControl)?.let { toolbox.register(it) }
 * ```
 *
 * 目录里没有 → `get` 返回 null → `?.let` 静默跳过 → 即使在支持委派的后端上也永不注册。
 * 而子 Agent 的提示词强制要求「完成后必须调用 agent_complete」，
 * 它拿到的是未注册的工具：调不通、也交不了卷，只能一路跑到轮次上限。
 *
 * 这里锁两件事：目录里必须有这两个条目；门控侧必须仍是「按目录取」而不是自己新建。
 */
class AgentControlCatalogTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `终止协议的两个工具必须在工具目录里登记`() {
        val catalog = src("src/main/java/com/mcp/composition/ToolCatalog.kt") +
            src("src/main/java/com/mcp/composition/modules/AgentToolsModule.kt")
        assertTrue(
            "agent_complete 未登记：PresetRuntime 用 catalog.get 取它，目录里没有就永不注册",
            catalog.contains("add(agentCompleteToolNew())"),
        )
        assertTrue(
            "agent_progress 未登记：同上",
            catalog.contains("add(agentProgressToolNew())"),
        )
    }

    @Test
    fun `门控侧按目录取工具 而不是自己 new 一份`() {
        val runtime = src("src/main/java/com/mcp/preset/PresetRuntime.kt")
        assertTrue(
            "门控必须走 catalog.get(agentControl)，否则「目录」与「注册」会再次脱钩",
            runtime.contains("catalog.get(agentControl)?.let { toolbox.register(it) }"),
        )
        assertTrue(
            "AGENT_CONTROL_TOOLS 应恰好含这两个名字",
            runtime.contains("""listOf("agent_complete", "agent_progress")"""),
        )
    }
}
