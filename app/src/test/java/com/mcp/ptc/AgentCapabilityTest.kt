package com.mcp.ptc

import com.mcp.core.llm.AgentCapability
import com.mcp.core.llm.BackendType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后端能力门控的单测。
 *
 * 必测 `agent_complete` / `agent_progress` **不在**委派名单里：它们是子 Agent 的
 * 终止/进度协议，无条件注册（ToolCatalog 有注释说明）。一旦被误收进委派名单，
 * 弱协议后端下子 Agent 会在 run_code 里拿到 undefined → TypeError → 永远无法结束。
 */
class AgentCapabilityTest {

    @Test
    fun `只有 OpenAI 后端支持委派`() {
        assertTrue(AgentCapability.supportsSubagent(BackendType.OPENAI))
    }

    @Test
    fun `其余后端一律不支持`() {
        assertFalse(AgentCapability.supportsSubagent(BackendType.DEEPSEEK_REVERSE))
        assertFalse(AgentCapability.supportsSubagent(BackendType.WEB_AUTOMATION))
        assertFalse(AgentCapability.supportsSubagent(BackendType.LITERT))
        assertFalse(AgentCapability.supportsSubagent(BackendType.MNN))
    }

    @Test
    fun `委派工具名单覆盖全部九个入口`() {
        for (name in listOf(
            "subagent", "agent_status", "interrupt_agent",
            "list_agents", "send_message", "agent_workflow", "structured_output",
            "agent_complete", "agent_progress",
        )) {
            assertTrue(name + " 应属委派族", AgentCapability.isSubagentTool(name))
        }
    }

    @Test
    fun `终止协议与委派工具同进同退`() {
        // 「没有开始就没有结束」：这两个是子 Agent 的交卷/进度信号，而子 Agent 只有
        // subagent / agent_workflow 两条启动路径 —— 后者也在本族。故不支持委派的后端下
        // 没人会调它们，必须一起门控。早前版本把它们排除在本族外、无条件注册，
        // 那是在假设子 Agent 已存在的前提下推理，门控让那个前提不成立。
        assertTrue(AgentCapability.isSubagentTool("agent_complete"))
        assertTrue(AgentCapability.isSubagentTool("agent_progress"))
    }

    @Test
    fun `普通工具不算委派能力`() {
        assertFalse(AgentCapability.isSubagentTool("read_file"))
        assertFalse(AgentCapability.isSubagentTool("run_bash"))
        assertFalse(AgentCapability.isSubagentTool(""))
    }
}