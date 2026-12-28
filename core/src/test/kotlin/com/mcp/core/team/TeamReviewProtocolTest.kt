package com.mcp.core.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 薄控制平面的最小闭环：风险分级 + 证据字段 + 独立评审 + 事件。
 *
 * 这些规则是后面算「错误传播率 / 人工介入率 / 评审误杀率」的前提 ——
 * 状态机先得站稳，指标才有意义。
 */
class TeamReviewProtocolTest {

    private fun newTask(
        risk: String,
        subject: String = "任务",
        reviewMode: String = TeamReviewMode.AUTO,
    ): TeamTask =
        TeamTaskBoard.create(
            tasks = emptyList(),
            subject = subject,
            description = "做一件事",
            riskLevel = risk,
            reviewMode = reviewMode,
            createdBy = "root",
        )

    private fun MutableList<TeamTask>.replace(next: TeamTask) {
        val i = indexOfFirst { it.id == next.id }
        if (i >= 0) this[i] = next else add(next)
    }

    private fun MutableList<TeamTask>.claim(taskId: String, worker: String = "worker"): TeamTask =
        TeamTaskBoard.update(
            tasks = this,
            callerId = worker,
            isLead = false,
            taskId = taskId,
            expectedRevision = first { it.id == taskId }.revision,
            action = TeamTaskAction.CLAIM,
            ownerNameOf = { if (it == worker) "Worker" else null },
        ).also { replace(it) }

    private fun MutableList<TeamTask>.complete(
        taskId: String,
        worker: String = "worker",
        artifact: String? = "改了 A.kt",
        evidence: String? = "跑了测试，通过",
        confidence: Double? = 0.8,
    ): TeamTask =
        TeamTaskBoard.update(
            tasks = this,
            callerId = worker,
            isLead = false,
            taskId = taskId,
            expectedRevision = first { it.id == taskId }.revision,
            action = TeamTaskAction.COMPLETE,
            newArtifact = artifact,
            newEvidence = evidence,
            newConfidence = confidence,
        ).also { replace(it) }

    private fun MutableList<TeamTask>.review(
        taskId: String,
        action: TeamTaskAction,
        reviewer: String = "critic",
        isLead: Boolean = false,
        human: Boolean = false,
        reviewerReadOnly: Boolean = true,
        reason: String? = "核验通过",
        severity: String? = null,
        suggestedFix: String? = null,
        requiredEvidence: List<String>? = null,
    ): TeamTask =
        TeamTaskBoard.update(
            tasks = this,
            callerId = reviewer,
            isLead = isLead,
            taskId = taskId,
            expectedRevision = first { it.id == taskId }.revision,
            action = action,
            human = human,
            reviewerReadOnly = reviewerReadOnly,
            newReason = reason,
            newSeverity = severity,
            newSuggestedFix = suggestedFix,
            newRequiredEvidence = requiredEvidence,
            ownerNameOf = { if (it == reviewer) "Critic" else null },
        ).also { replace(it) }

    private fun expectError(code: TeamTaskErrorCode, block: () -> Unit) {
        try {
            block()
            fail("应该抛 $code")
        } catch (e: TeamTaskError) {
            assertEquals(code, e.code)
        }
    }

    private fun r2ReadyForReview(): MutableList<TeamTask> {
        val tasks = mutableListOf(newTask(TeamRisk.R2))
        tasks.claim("task-1")
        val inReview = tasks.complete("task-1")
        assertEquals(TeamTaskStatus.IN_REVIEW, inReview.status)
        return tasks
    }

    @Test
    fun `R2 交付必须带 artifact evidence confidence，完成后进入 in_review`() {
        val tasks = mutableListOf(newTask(TeamRisk.R2))
        tasks.claim("task-1")
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.complete("task-1", artifact = null)
        }
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.complete("task-1", evidence = null)
        }
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.complete("task-1", confidence = null)
        }
        val done = tasks.complete("task-1")
        assertEquals(TeamTaskStatus.IN_REVIEW, done.status)
        assertEquals(1, done.artifactVersion)
        assertEquals("worker", done.artifactAuthorId)
        assertEquals("worker", done.ownerId)
        assertEquals("pending", done.reviewStatus)
        assertEquals("pending", TeamRisk.reviewStatusOf(done))
    }

    @Test
    fun `R0 R1 完成即终态且不强制评审`() {
        val tasks = mutableListOf(newTask(TeamRisk.R1))
        tasks.claim("task-1")
        val done = tasks.complete("task-1", artifact = null, evidence = null, confidence = null)
        assertEquals(TeamTaskStatus.COMPLETED, done.status)
        assertEquals("not_required", done.reviewStatus)
        // R1 不要求证据，但给了就存下（之后抽检能看到）。
        val tasks2 = mutableListOf(newTask(TeamRisk.R1, "第二条"))
        tasks2.claim("task-1")
        val withEvidence = tasks2.complete("task-1")
        assertEquals("跑了测试，通过", withEvidence.evidence)
        assertEquals(0.8, withEvidence.confidence!!, 0.0001)
    }

    @Test
    fun `执行者不可自审，团队根也不审批，独立 Critic 可以`() {
        val tasks = r2ReadyForReview()
        val task = tasks.first { it.id == "task-1" }
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            tasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "worker")
        }
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            TeamTaskBoard.update(
                tasks = tasks,
                callerId = "root",
                isLead = true,
                taskId = "task-1",
                expectedRevision = task.revision,
                action = TeamTaskAction.APPROVE,
                newReason = "我觉得行",
            )
        }
        val approved = tasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "critic")
        assertEquals(TeamTaskStatus.COMPLETED, approved.status)
        assertEquals(ReviewVerdict.APPROVED, approved.review?.verdict)
        assertEquals("Critic", approved.review?.reviewerName)
        assertEquals(1, approved.review?.artifactVersion)
        assertEquals("approved", approved.reviewStatus)
        assertFalse(approved.review?.human == true)
    }

    @Test
    fun `执行者派生的子会话不能充当评审`() {
        val tasks = r2ReadyForReview()
        val task = tasks.first { it.id == "task-1" }
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            TeamTaskBoard.update(
                tasks = tasks,
                callerId = "worker-spawned-critic",
                isLead = false,
                taskId = "task-1",
                expectedRevision = task.revision,
                action = TeamTaskAction.APPROVE,
                newReason = "自己派的人说通过",
                // 模拟 app 层：这个 reviewer 是 worker 分支派生出来的。
                reviewerIndependentOf = { false },
            )
        }
    }

    @Test
    fun `独立评审者必须在只读 plan 模式`() {
        val tasks = r2ReadyForReview()
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            tasks.review(
                "task-1", TeamTaskAction.APPROVE, reviewer = "execute-critic",
                reviewerReadOnly = false,
            )
        }
        val approved = tasks.review(
            "task-1", TeamTaskAction.APPROVE, reviewer = "plan-critic",
            reviewerReadOnly = true,
        )
        assertEquals(TeamTaskStatus.COMPLETED, approved.status)
    }

    @Test
    fun `驳回必须结构化，退回原负责人返工且保留评审记录`() {
        val tasks = r2ReadyForReview()
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.review("task-1", TeamTaskAction.REJECT, reason = "不行")
        }
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.review(
                "task-1", TeamTaskAction.REJECT, reason = "不行",
                severity = "blocker", suggestedFix = null, requiredEvidence = listOf("测试输出"),
            )
        }
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.review(
                "task-1", TeamTaskAction.REJECT, reason = "不行",
                severity = "blocker", suggestedFix = "补测试", requiredEvidence = emptyList(),
            )
        }
        val rejected = tasks.review(
            "task-1", TeamTaskAction.REJECT, reason = "测试没跑",
            severity = "blocker", suggestedFix = "补跑 gradle test",
            requiredEvidence = listOf("gradle test 的输出"),
        )
        assertEquals(TeamTaskStatus.IN_PROGRESS, rejected.status)
        assertEquals("worker", rejected.ownerId)
        assertEquals(ReviewVerdict.REJECTED, rejected.review?.verdict)
        assertEquals("测试没跑", rejected.review?.reason)
        assertEquals(listOf("gradle test 的输出"), rejected.review?.requiredEvidence)
        assertEquals("rejected", rejected.reviewStatus)

        val resubmitted = tasks.complete(
            "task-1", artifact = "补了测试", evidence = "gradle test 通过", confidence = 0.9,
        )
        assertEquals(TeamTaskStatus.IN_REVIEW, resubmitted.status)
        assertEquals(2, resubmitted.artifactVersion)
        assertEquals(null, resubmitted.review)
        assertEquals(1, resubmitted.artifactHistory.size)
        assertEquals(1, resubmitted.artifactHistory.single().version)
        assertEquals("改了 A.kt", resubmitted.artifactHistory.single().artifact)
    }

    @Test
    fun `R3 只能由人审批，模型侧一律 HUMAN_REQUIRED`() {
        val tasks = mutableListOf(newTask(TeamRisk.R3))
        tasks.claim("task-1")
        val inReview = tasks.complete("task-1")
        assertEquals(TeamTaskStatus.IN_REVIEW, inReview.status)
        assertEquals("awaiting_human", inReview.reviewStatus)

        expectError(TeamTaskErrorCode.HUMAN_REQUIRED) {
            tasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "critic")
        }
        val approved = tasks.review(
            "task-1", TeamTaskAction.APPROVE, reviewer = "root", human = true, reason = "用户确认",
        )
        assertEquals(TeamTaskStatus.COMPLETED, approved.status)
        assertTrue(approved.review?.human == true)
        assertEquals("人工审批", approved.review?.reviewerName)
    }

    @Test
    fun `review_mode=main 允许主控审核，但不允许主控审自己的产物`() {
        val tasks = mutableListOf(newTask(TeamRisk.R2, "主控审", reviewMode = TeamReviewMode.MAIN))
        tasks.claim("task-1")
        val inReview = tasks.complete("task-1")
        assertEquals(TeamTaskStatus.IN_REVIEW, inReview.status)
        assertEquals("pending", inReview.reviewStatus)

        // Worker 不能审（执行者不可自审）。
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            tasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "worker")
        }
        val approved = tasks.review(
            "task-1", TeamTaskAction.APPROVE, reviewer = "root", isLead = true,
            reason = "主控核验通过",
        )
        assertEquals(TeamTaskStatus.COMPLETED, approved.status)
        assertEquals(ReviewVerdict.APPROVED, approved.review?.verdict)
        assertEquals("root", approved.review?.reviewerId)

        // 主控自己认领的任务也不能自审。
        val own = mutableListOf(newTask(TeamRisk.R1, "主控自己做", reviewMode = TeamReviewMode.MAIN))
        own.claim("task-1", worker = "root")
        own.complete("task-1", worker = "root")
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            own.review("task-1", TeamTaskAction.APPROVE, reviewer = "root", isLead = true, reason = "自己批")
        }
    }

    @Test
    fun `review_mode=human 与 critic 覆盖风险默认`() {
        // R2 但显式人审：Critic 也不能批。
        val humanTasks = mutableListOf(newTask(TeamRisk.R2, "人审", reviewMode = TeamReviewMode.HUMAN))
        humanTasks.claim("task-1")
        val humanInReview = humanTasks.complete("task-1")
        assertEquals("awaiting_human", humanInReview.reviewStatus)
        expectError(TeamTaskErrorCode.HUMAN_REQUIRED) {
            humanTasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "critic")
        }
        val humanApproved = humanTasks.review(
            "task-1", TeamTaskAction.APPROVE, reviewer = "root", human = true, reason = "人审通过",
        )
        assertEquals(TeamTaskStatus.COMPLETED, humanApproved.status)

        // R0 但显式 Critic：低风险也要证据并进评审；主控不能审。
        val criticTasks = mutableListOf(newTask(TeamRisk.R0, "Critic 审", reviewMode = TeamReviewMode.CRITIC))
        criticTasks.claim("task-1")
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            criticTasks.complete("task-1", artifact = null)
        }
        val criticInReview = criticTasks.complete("task-1")
        assertEquals(TeamTaskStatus.IN_REVIEW, criticInReview.status)
        expectError(TeamTaskErrorCode.SELF_REVIEW) {
            criticTasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "root", isLead = true, reason = "主控")
        }
        val criticApproved = criticTasks.review("task-1", TeamTaskAction.APPROVE, reviewer = "critic")
        assertEquals(TeamTaskStatus.COMPLETED, criticApproved.status)
    }

    @Test
    fun `review_mode 非法值直接报错`() {
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            TeamTaskBoard.create(
                tasks = emptyList(),
                subject = "s",
                description = "d",
                reviewMode = "boss",
            )
        }
    }

    @Test
    fun `自动派 Critic 只对 auto R2 与 critic 模式生效`() {
        assertTrue(TeamReviewMode.autoCriticRequired(TeamRisk.R2, TeamReviewMode.AUTO))
        assertFalse(TeamReviewMode.autoCriticRequired(TeamRisk.R3, TeamReviewMode.AUTO))
        assertFalse(TeamReviewMode.autoCriticRequired(TeamRisk.R1, TeamReviewMode.AUTO))
        assertTrue(TeamReviewMode.autoCriticRequired(TeamRisk.R0, TeamReviewMode.CRITIC))
        assertTrue(TeamReviewMode.autoCriticRequired(TeamRisk.R3, TeamReviewMode.CRITIC))
        assertFalse(TeamReviewMode.autoCriticRequired(TeamRisk.R2, TeamReviewMode.MAIN))
        assertFalse(TeamReviewMode.autoCriticRequired(TeamRisk.R2, TeamReviewMode.HUMAN))
    }

    @Test
    fun `回滚到历史产物版本会保留当前版本并重新进评审`() {
        val tasks = r2ReadyForReview() // v1 已提交、in_review
        tasks.review(
            "task-1", TeamTaskAction.REJECT, reason = "要改",
            severity = "major", suggestedFix = "重做", requiredEvidence = listOf("新证据"),
        )
        val v2 = tasks.complete("task-1", artifact = "v2 产物", evidence = "v2 证据", confidence = 0.9)
        assertEquals(2, v2.artifactVersion)
        assertEquals(1, v2.artifactHistory.size)
        val rolled = TeamTaskBoard.update(
            tasks = tasks,
            callerId = "worker",
            isLead = false,
            taskId = "task-1",
            expectedRevision = v2.revision,
            action = TeamTaskAction.ROLLBACK,
            newArtifactVersion = 1,
        ).also { tasks.replace(it) }
        assertEquals(3, rolled.artifactVersion)
        assertEquals("改了 A.kt", rolled.artifact)
        assertEquals("跑了测试，通过", rolled.evidence)
        assertEquals(TeamTaskStatus.IN_REVIEW, rolled.status)
        assertEquals(null, rolled.review)
        assertEquals(2, rolled.artifactHistory.size)
        assertTrue(rolled.artifactHistory.any { it.version == 1 })
        assertTrue(rolled.artifactHistory.any { it.version == 2 })
    }

    @Test
    fun `回滚不存在的版本被拒`() {
        val tasks = r2ReadyForReview()
        val current = tasks.first()
        expectError(TeamTaskErrorCode.TASK_NOT_FOUND) {
            TeamTaskBoard.update(
                tasks = tasks,
                callerId = "worker",
                isLead = false,
                taskId = "task-1",
                expectedRevision = current.revision,
                action = TeamTaskAction.ROLLBACK,
                newArtifactVersion = 99,
            )
        }
    }

    @Test
    fun `下游已开始或完成时禁止回滚前置`() {
        val parent = newTask(TeamRisk.R1, "前置")
        val child = TeamTaskBoard.create(
            tasks = listOf(parent),
            subject = "下游",
            description = "等前置",
            blockedBy = listOf("task-1"),
        )
        val tasks = mutableListOf(parent, child)
        tasks.claim("task-1")
        tasks.complete("task-1", artifact = "v1", evidence = "e1", confidence = 0.5)
        val reopened = TeamTaskBoard.update(
            tasks = tasks,
            callerId = "root",
            isLead = true,
            taskId = "task-1",
            expectedRevision = tasks.first().revision,
            action = TeamTaskAction.REOPEN,
        ).also { tasks.replace(it) }
        assertNotNull(reopened)
        tasks.claim("task-1")
        tasks.complete("task-1", artifact = "v2", evidence = "e2", confidence = 0.5)
        // 此时 task-1 已完成，task-2 可认领并已开始。
        tasks.claim("task-2", worker = "peer")
        val current = tasks.first { it.id == "task-1" }
        expectError(TeamTaskErrorCode.INVALID_TRANSITION) {
            TeamTaskBoard.update(
                tasks = tasks,
                callerId = "worker",
                isLead = false,
                taskId = "task-1",
                expectedRevision = current.revision,
                action = TeamTaskAction.ROLLBACK,
                newArtifactVersion = 1,
            )
        }
    }

    @Test
    fun `团队任务文本不再有长度上限`() {
        val subject = "标题".repeat(500)
        val description = "描述".repeat(10_000)
        val task = TeamTaskBoard.create(
            tasks = emptyList(),
            subject = subject,
            description = description,
            riskLevel = TeamRisk.R1,
            createdBy = "root",
        )
        assertEquals(subject, task.subject)
        assertEquals(description, task.description)
        val tasks = mutableListOf(task)
        tasks.claim("task-1")
        val artifact = "产物".repeat(20_000)
        val evidence = "证据".repeat(10_000)
        val done = tasks.complete("task-1", artifact = artifact, evidence = evidence, confidence = 0.7)
        assertEquals(artifact, done.artifact)
        assertEquals(evidence, done.evidence)
    }

    @Test
    fun `依赖按 completed 算，评审中不让下游开工`() {
        val r2 = newTask(TeamRisk.R2, "前置")
        val dependent = TeamTaskBoard.create(
            tasks = listOf(r2),
            subject = "下游",
            description = "等前置",
            blockedBy = listOf("task-1"),
        )
        val tasks = mutableListOf(r2, dependent)
        tasks.claim("task-1")
        assertFalse(TeamTaskBoard.isReady(tasks, tasks.first { it.id == "task-2" }))
        tasks.complete("task-1")
        assertFalse("R2 在评审中，下游不能开工", TeamTaskBoard.isReady(tasks, tasks.first { it.id == "task-2" }))
        tasks.review("task-1", TeamTaskAction.APPROVE)
        assertTrue(TeamTaskBoard.isReady(tasks, tasks.first { it.id == "task-2" }))
    }

    @Test
    fun `置信度越界与过期版本被拒`() {
        val tasks = mutableListOf(newTask(TeamRisk.R2))
        tasks.claim("task-1")
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            tasks.complete("task-1", confidence = 1.2)
        }
        val current = tasks.first()
        expectError(TeamTaskErrorCode.STALE_REVISION) {
            TeamTaskBoard.update(
                tasks = tasks,
                callerId = "worker",
                isLead = false,
                taskId = "task-1",
                expectedRevision = current.revision - 1,
                action = TeamTaskAction.COMPLETE,
                newArtifact = "a",
                newEvidence = "b",
                newConfidence = 0.5,
            )
        }
    }

    @Test
    fun `风险等级非法值直接报错，不静默降级`() {
        expectError(TeamTaskErrorCode.INVALID_ARGUMENT) {
            TeamTaskBoard.create(
                tasks = emptyList(),
                subject = "s",
                description = "d",
                riskLevel = "r9",
            )
        }
    }

    @Test
    fun `事件日志按最小事件集生成`() {
        val created = newTask(TeamRisk.R2)
        val createEvents = TeamEvents.created(created, "root", 100L)
        assertEquals(listOf("TaskCreated"), createEvents.map { it.type })
        assertEquals("r2", createEvents.single().riskLevel)

        val tasks = mutableListOf(created)
        tasks.claim("task-1")
        val beforeComplete = tasks.first()
        val afterComplete = tasks.complete("task-1")
        val completeEvents = TeamEvents.updated(
            beforeComplete, afterComplete, TeamTaskAction.COMPLETE, "worker", false, 200L,
        )
        assertEquals(listOf("ArtifactWritten", "ReviewRequested"), completeEvents.map { it.type })
        assertTrue(completeEvents.last().detail!!.contains("独立评审"))

        val approved = tasks.review("task-1", TeamTaskAction.APPROVE)
        val approveEvents = TeamEvents.updated(
            afterComplete, approved, TeamTaskAction.APPROVE, "critic", false, 300L,
        )
        assertEquals(listOf("ReviewVerdict", "Merged"), approveEvents.map { it.type })

        val r3 = mutableListOf(newTask(TeamRisk.R3, "不可逆"))
        r3.claim("task-1")
        val beforeR3 = r3.first()
        val afterR3 = r3.complete("task-1")
        val r3Events = TeamEvents.updated(beforeR3, afterR3, TeamTaskAction.COMPLETE, "worker", false, 400L)
        assertEquals(listOf("ArtifactWritten", "Escalation"), r3Events.map { it.type })
        assertNotNull(r3Events.last().state)

        val rejected = r3.review(
            "task-1", TeamTaskAction.REJECT, reason = "不行", severity = "major",
            suggestedFix = "重做", requiredEvidence = listOf("证据"), human = true,
        )
        val rejectEvents = TeamEvents.updated(
            afterR3, rejected, TeamTaskAction.REJECT, "root", true, 500L,
        )
        assertEquals(listOf("ReviewVerdict", "ConflictRaised"), rejectEvents.map { it.type })
    }
}
