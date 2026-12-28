package com.mcp.core.subagent.tool

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子 Agent 模型可见工具面的**契约测试**：AgentType 定义层下线后，工具面上不该再有任何
 * 「选类型」的痕迹。
 *
 * 为什么这是契约而不只是实现细节：agent_type 与 list_subagent_types 只要有一个还在，
 * 模型就会以为子 Agent 有角色之分——于是它挑一个「只读型」委派，再撞上早已不存在的白名单，
 * 或者去查一份已经查不到东西的清单。这两处是这次删改的对外边界，钉住它们。
 */
class SubagentToolSurfaceTest {

    @Test
    fun `subagent 工具不再暴露 agent_type`() {
        assertFalse(
            "subagent 不该再有 agent_type：子 Agent 没有角色，委派时无类型可选",
            subagentTool().parameters.containsKey("agent_type"),
        )
    }

    @Test
    fun `subagent 工具仍要求任务正文与起始目录`() {
        val params = subagentTool().parameters
        // 删类型不能顺手删掉别的必填项：这两个是委派能不能跑起来的底线。
        assertTrue(params["prompt"]?.required == true)
        assertTrue(params["starting_directory"]?.required == true)
        assertTrue(params["description"]?.required == true)
    }

    @Test
    fun `工具面里没有列类型的工具`() {
        // 「有哪些类型可选」这个问题已不存在，工具留着只会回一份空清单。
        assertFalse(SUBAGENT_TOOL_NAMES.contains("list_subagent_types"))
        assertFalse(SUBAGENT_TOOL_NAMES.contains("list_agent_types"))
    }

    @Test
    fun `委派工具的说明不再宣称类型与权限差异`() {
        val desc = subagentTool().description
        assertFalse("说明里不该再引导模型去选类型", desc.contains("agent_type"))
        assertFalse("子 Agent 与主 Agent 能力相同，不该说「独立的工具权限」", desc.contains("独立的会话与工具权限"))
        assertTrue("要说清它与主控能力一致", desc.contains("能力与你完全相同"))
    }

    private companion object {
        /**
         * 子 Agent 工具面的名字清单。
         *
         * 单点列在这里，让「注册了什么」与「断言了什么」看的是同一份；
         * 增删工具时改这一处即可（AGENTS.md §1.2）。
         */
        val SUBAGENT_TOOL_NAMES = listOf(
            subagentTool().name,
            subagentStatusTool().name,
            subagentInterruptTool().name,
            subagentListAgentsTool().name,
            subagentSendMessageTool().name,
        )
    }
}
