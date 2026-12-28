package com.mcp.core.subagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 组合、路由继承与权限钉住的契约（照抄
 * packages/subagent/subagent/src/child-agent.ts）。
 */
class ChildAgentTest {

    @Test
    fun `不指定任何东西时完全继承父级`() {
        val parent = ChildAgentOptions(provider = "ds", model = "m1", reasoningEffort = "high", maxTokens = 4096)
        val out = ChildAgent.resolveChildAgentOptions(parent, null, null)
        assertEquals(parent, out)
    }

    @Test
    fun `覆盖盖过继承`() {
        val parent = ChildAgentOptions(provider = "ds", model = "m1", maxTokens = 4096)
        val out = ChildAgent.resolveChildAgentOptions(
            parent,
            ChildAgentOptions(model = "m2"),
            null,
        )
        assertEquals("m2", out.model)
        assertEquals("ds", out.provider)
        assertEquals("token 上限仍按继承", 4096, out.maxTokens)
    }

    @Test
    fun `换路由时清掉继承来的 effort`() {
        // effort 是挂在特定模型上的旋钮，带着上一个模型的 effort 去调新模型，
        // 要么被上游拒、要么静默按默认值跑——两种都比「新模型用自己的默认」更糟。
        val parent = ChildAgentOptions(provider = "ds", model = "m1", reasoningEffort = "high")
        val out = ChildAgent.resolveChildAgentOptions(
            parent,
            ChildAgentOptions(provider = "other", model = "m2"),
            null,
        )
        assertNull(out.reasoningEffort)
    }

    @Test
    fun `没换路由时 effort 继续继承`() {
        val parent = ChildAgentOptions(provider = "ds", model = "m1", reasoningEffort = "high")
        val out = ChildAgent.resolveChildAgentOptions(parent, ChildAgentOptions(model = "m2"), null)
        assertEquals("high", out.reasoningEffort)
    }

    @Test
    fun `显式指定的 effort 永远优先`() {
        val parent = ChildAgentOptions(provider = "ds", model = "m1", reasoningEffort = "high")
        val out = ChildAgent.resolveChildAgentOptions(
            parent,
            ChildAgentOptions(provider = "other", model = "m2", reasoningEffort = "low"),
            null,
        )
        assertEquals("low", out.reasoningEffort)
    }

    @Test
    fun `提供方静态路由排在父级之下`() {
        val parent = ChildAgentOptions(provider = "ds", model = "m1")
        val out = ChildAgent.resolveChildAgentOptions(
            parent,
            null,
            ChildAgentOptions(provider = "static", model = "s1"),
        )
        assertEquals("static", out.provider)
        assertEquals("s1", out.model)
    }

    // ── 权限钉住 ────────────────────────────────────────────────────────────

    @Test
    fun `只继承 auto 与 danger-full-access 两种权限预设`() {
        assertEquals(
            "auto",
            ChildAgent.captureDelegatedPolicy("auto", null, hasApprovalService = true).permissionPreset,
        )
        assertNull(
            ChildAgent.captureDelegatedPolicy("readonly", null, hasApprovalService = true).permissionPreset,
        )
        assertNull(
            ChildAgent.captureDelegatedPolicy(null, null, hasApprovalService = true).permissionPreset,
        )
    }

    @Test
    fun `沙箱只继承父会话的显式覆盖`() {
        // 部署默认值不继承：它不属于「这次委派」的授权。
        assertEquals(
            "deny-write",
            ChildAgent.captureDelegatedPolicy(null, "deny-write", hasApprovalService = true).sandboxOverride,
        )
        assertNull(
            ChildAgent.captureDelegatedPolicy(null, null, hasApprovalService = true).sandboxOverride,
        )
    }

    @Test
    fun `委派出去的子 Agent 一律 never 审批`() {
        // 没人能在一次委派过程中弹窗批准。
        assertEquals(
            "never",
            ChildAgent.captureDelegatedPolicy(null, null, hasApprovalService = true).approvalPolicy,
        )
    }

    @Test
    fun `委派范围声明要求不要反复重试被拒的操作`() {
        assertTrue(ChildAgent.DELEGATION_SCOPE_CONTEXT.contains("不要反复重试"))
        assertTrue(ChildAgent.DELEGATION_SCOPE_CONTEXT.contains("不能从本会话内部放宽"))
    }

    @Test
    fun `相邻消息工具的标记按对象身份认`() {
        // 同名工具可能完全是另一回事，所以不能比字符串。
        assertTrue(SubagentInternal.isAdjacentAgentSendMessage(SubagentInternal.ADJACENT_AGENT_SEND_MESSAGE))
        assertFalse(SubagentInternal.isAdjacentAgentSendMessage(Any()))
        assertFalse(SubagentInternal.isAdjacentAgentSendMessage(null))
    }
}
