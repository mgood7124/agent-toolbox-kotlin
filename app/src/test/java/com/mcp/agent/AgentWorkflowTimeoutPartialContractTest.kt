package com.mcp.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * agent_workflow「超时先返回 partial」的契约。
 *
 * 背景：宿主对单次工具调用有 280s 的等待上限（ptc/JsEngine.kt 的 JS_DISPATCH_TIMEOUT_MS）。
 * 旧实现里，一旦被掐断，整个 coroutineScope 被取消 → 聚合结果全丢 ——
 * 连已经跑完的步骤都拿不回来。现在改成：工作流自己有一个更早的预算（240s），
 * 到点就收尾：已完成的步骤结果照常聚合返回（status=partial，timed_out=true），
 * 没跑完的步骤标 running（不是失败）。
 */
class AgentWorkflowTimeoutPartialContractTest {

    @Test
    fun `running 步骤不算失败，但让整体降为 partial`() {
        val s = summarize(listOf("a", "b"), mapOf("a" to "done", "b" to "running"))
        assertEquals(WorkflowStatus.PARTIAL, s.status)
        assertEquals(1, s.ok)
        assertTrue("running 不能计入 failed", s.failed.isEmpty())
        assertEquals(listOf("b"), s.running)
    }

    @Test
    fun `ok 为 0 但有 running 时是 partial 不是 failed`() {
        val s = summarize(listOf("a"), mapOf("a" to "running"))
        assertEquals(WorkflowStatus.PARTIAL, s.status)
        assertEquals(0, s.ok)
        assertTrue(s.failed.isEmpty())
        assertEquals(listOf("a"), s.running)
    }

    @Test
    fun `全 done 仍是 done`() {
        val s = summarize(listOf("a", "b"), mapOf("a" to "done", "b" to "done"))
        assertEquals(WorkflowStatus.DONE, s.status)
        assertTrue(s.running.isEmpty())
    }

    @Test
    fun `全 failed 仍是 failed`() {
        val s = summarize(listOf("a"), mapOf("a" to "failed"))
        assertEquals(WorkflowStatus.FAILED, s.status)
    }

    @Test
    fun `有 done 有 failed 是 partial`() {
        val s = summarize(listOf("a", "b"), mapOf("a" to "done", "b" to "failed"))
        assertEquals(WorkflowStatus.PARTIAL, s.status)
        assertEquals(listOf("b"), s.failed)
    }

    @Test
    fun `源码契约：工作流有自己的预算，超时收尾并如实报 running`() {
        val src = workflowSource()
        assertTrue("要有 WORKFLOW_BUDGET_MS 常量", src.contains("WORKFLOW_BUDGET_MS"))
        assertTrue("要用 withTimeoutOrNull 包住执行", src.contains("withTimeoutOrNull(WORKFLOW_BUDGET_MS)"))
        assertTrue("顶层输出要有 timed_out", src.contains(".put(\"timed_out\", timedOut)"))
        assertTrue("顶层输出要有 running_steps", src.contains(".put(\"running_steps\", JSONArray(summary.running))"))
        assertTrue("CancellationException 要放行（不能当步骤失败）", src.contains("catch (e: CancellationException)"))
        assertTrue("完成即写 results（不等 awaitAll）", src.contains("results[step.id] = stepResult"))
    }

    private fun workflowSource(): String {
        val candidates = listOf(
            File("src/main/java/com/mcp/agent/AgentWorkflow.kt"),
            File("../app/src/main/java/com/mcp/agent/AgentWorkflow.kt"),
            File("app/src/main/java/com/mcp/agent/AgentWorkflow.kt"),
        )
        val f = candidates.firstOrNull { it.exists() } ?: error("找不到 AgentWorkflow.kt")
        return f.readText().replace("\r\n", "\n")
    }
}