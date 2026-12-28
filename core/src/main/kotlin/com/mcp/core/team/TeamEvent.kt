package com.mcp.core.team

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 控制平面事件类型（方案里的最小事件集）。
 *
 * 任务快照回答「现在是什么」，事件日志回答「怎么走到这里的」。
 * 后续指标（人工介入率、评审误杀率、回滚率）都从这份日志里算，不另建一套埋点。
 */
enum class TeamEventType(val wire: String) {
    TASK_CREATED("TaskCreated"),
    PLAN_PROPOSED("PlanProposed"),
    ARTIFACT_WRITTEN("ArtifactWritten"),
    REVIEW_REQUESTED("ReviewRequested"),
    REVIEW_VERDICT("ReviewVerdict"),
    CONFLICT_RAISED("ConflictRaised"),
    ESCALATION("Escalation"),
    MERGED("Merged"),
}

/** 一条追加式审计事件。只追加、不改写。 */
@Serializable
data class TeamEvent(
    val type: String,
    @SerialName("task_id")
    val taskId: String,
    val actor: String,
    val human: Boolean = false,
    val revision: Int = 0,
    @SerialName("risk_level")
    val riskLevel: String? = null,
    val state: String? = null,
    val detail: String? = null,
    val timestamp: Long = 0L,
)

/** 把一次状态迁移翻成事件列表（纯函数，可单测；持久化由 app 层追加 JSONL）。 */
object TeamEvents {
    private const val DETAIL_MAX = 500

    fun created(task: TeamTask, actor: String, now: Long): List<TeamEvent> = listOf(
        TeamEvent(
            type = TeamEventType.TASK_CREATED.wire,
            taskId = task.id,
            actor = actor.ifBlank { "unknown" },
            revision = task.revision,
            riskLevel = task.riskLevel,
            state = task.status.wire,
            detail = task.subject.take(DETAIL_MAX),
            timestamp = now,
        ),
    )

    fun updated(
        before: TeamTask,
        after: TeamTask,
        action: TeamTaskAction,
        actor: String,
        human: Boolean,
        now: Long,
    ): List<TeamEvent> {
        val events = ArrayList<TeamEvent>(2)
        fun add(type: TeamEventType, detail: String? = null) {
            events += TeamEvent(
                type = type.wire,
                taskId = after.id,
                actor = actor.ifBlank { "unknown" },
                human = human,
                revision = after.revision,
                riskLevel = after.riskLevel,
                state = after.status.wire,
                detail = detail?.take(DETAIL_MAX),
                timestamp = now,
            )
        }
        when (action) {
            TeamTaskAction.COMPLETE -> {
                add(TeamEventType.ARTIFACT_WRITTEN, "artifact_version=${after.artifactVersion}")
                if (after.status == TeamTaskStatus.IN_REVIEW) {
                    if (TeamReviewMode.humanRequired(after.riskLevel, after.reviewMode)) {
                        add(TeamEventType.ESCALATION, "R3 待人工审批（团队任务页）")
                    } else {
                        add(TeamEventType.REVIEW_REQUESTED, "待独立评审")
                    }
                }
            }
            TeamTaskAction.ROLLBACK -> {
                add(
                    TeamEventType.ARTIFACT_WRITTEN,
                    "rollback ${before.artifactVersion}→${after.artifactVersion}",
                )
                if (after.status == TeamTaskStatus.IN_REVIEW) {
                    if (TeamReviewMode.humanRequired(after.riskLevel, after.reviewMode)) {
                        add(TeamEventType.ESCALATION, "R3 待人工审批（团队任务页）")
                    } else {
                        add(TeamEventType.REVIEW_REQUESTED, "回滚后重新提交评审")
                    }
                }
            }
            TeamTaskAction.APPROVE -> {
                val review = after.review
                add(
                    TeamEventType.REVIEW_VERDICT,
                    "approved artifact_version=${review?.artifactVersion ?: after.artifactVersion}" +
                        (if (human) " human=true" else ""),
                )
                add(TeamEventType.MERGED, "任务通过评审，依赖它的下游可以开工")
            }
            TeamTaskAction.REJECT -> {
                val review = after.review
                add(
                    TeamEventType.REVIEW_VERDICT,
                    "rejected severity=${review?.severity ?: "?"} artifact_version=${review?.artifactVersion ?: before.artifactVersion}" +
                        (if (human) " human=true" else ""),
                )
                add(TeamEventType.CONFLICT_RAISED, "评审否决，任务退回负责人返工")
            }
            else -> Unit
        }
        return events
    }
}
