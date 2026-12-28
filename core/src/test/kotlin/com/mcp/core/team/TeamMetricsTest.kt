package com.mcp.core.team

import org.junit.Assert.assertEquals
import org.junit.Test

class TeamMetricsTest {

    private fun event(
        type: TeamEventType,
        taskId: String = "task-1",
        state: String? = null,
        risk: String? = null,
        human: Boolean = false,
        at: Long,
    ) = TeamEvent(
        type = type.wire,
        taskId = taskId,
        actor = "tester",
        human = human,
        revision = 1,
        riskLevel = risk,
        state = state,
        timestamp = at,
    )

    @Test
    fun `从事件汇总任务、评审、人工介入与评审耗时`() {
        val events = listOf(
            event(TeamEventType.TASK_CREATED, risk = "r2", at = 1000),
            event(TeamEventType.TASK_CREATED, taskId = "task-2", risk = "r3", at = 1100),
            event(TeamEventType.ARTIFACT_WRITTEN, at = 2000),
            event(TeamEventType.REVIEW_REQUESTED, at = 2000),
            event(TeamEventType.REVIEW_VERDICT, state = "completed", at = 3000),
            event(TeamEventType.MERGED, state = "completed", at = 3000),
            event(TeamEventType.ARTIFACT_WRITTEN, taskId = "task-2", at = 4000),
            event(TeamEventType.ESCALATION, taskId = "task-2", at = 4000),
            event(
                TeamEventType.REVIEW_VERDICT,
                taskId = "task-2",
                state = "in_progress",
                human = true,
                at = 6000,
            ),
            event(TeamEventType.CONFLICT_RAISED, taskId = "task-2", state = "in_progress", at = 6000),
        )
        val m = TeamMetrics.summarize(events)
        assertEquals(2, m.tasksCreated)
        assertEquals(2, m.artifactsWritten)
        assertEquals(1, m.reviewRequested)
        assertEquals(1, m.reviewApproved)
        assertEquals(1, m.reviewRejected)
        assertEquals(1, m.humanVerdicts)
        assertEquals(1, m.conflictsRaised)
        assertEquals(1, m.escalations)
        assertEquals(1, m.merged)
        assertEquals((1000L + 2000L) / 2, m.avgReviewLatencyMs)
        assertEquals(mapOf("r2" to 1, "r3" to 1), m.tasksByRisk)
    }

    @Test
    fun `没有评审样本时平均耗时为空`() {
        val m = TeamMetrics.summarize(listOf(event(TeamEventType.TASK_CREATED, at = 1)))
        assertEquals(null, m.avgReviewLatencyMs)
        assertEquals(1, m.tasksCreated)
    }
}
