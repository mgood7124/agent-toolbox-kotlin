package com.mcp.core.team

/**
 * 从团队事件日志汇总的协同指标（纯逻辑，可单测）。
 *
 * 事件日志是追加式的：任务快照回答「现在」，这里回答「发生了什么」。
 * 不做成本上限，只做可观测统计；token 成本由主控会话的 TokenLedger 单独记。
 */
data class TeamMetricsSnapshot(
    val tasksCreated: Int = 0,
    val artifactsWritten: Int = 0,
    val reviewRequested: Int = 0,
    val reviewApproved: Int = 0,
    val reviewRejected: Int = 0,
    val humanVerdicts: Int = 0,
    val conflictsRaised: Int = 0,
    val escalations: Int = 0,
    val merged: Int = 0,
    /** 从最近一次 ArtifactWritten 到 ReviewVerdict 的平均毫秒数；没有样本为 null。 */
    val avgReviewLatencyMs: Long? = null,
    /** 各风险等级的任务创建数。 */
    val tasksByRisk: Map<String, Int> = emptyMap(),
)

object TeamMetrics {

    fun summarize(events: List<TeamEvent>): TeamMetricsSnapshot {
        var tasks = 0
        var artifacts = 0
        var requested = 0
        var approved = 0
        var rejected = 0
        var human = 0
        var conflicts = 0
        var escalations = 0
        var merged = 0
        var latencySum = 0L
        var latencyCount = 0
        val risk = LinkedHashMap<String, Int>()
        val lastArtifactAt = HashMap<String, Long>()

        // 日志按追加顺序；按时间稳定排序，避免并发写造成的同秒内乱序影响配对。
        for (e in events.sortedBy { it.timestamp }) {
            when (e.type) {
                TeamEventType.TASK_CREATED.wire -> {
                    tasks++
                    e.riskLevel?.takeIf { it.isNotBlank() }?.let {
                        risk[it] = (risk[it] ?: 0) + 1
                    }
                }
                TeamEventType.ARTIFACT_WRITTEN.wire -> {
                    artifacts++
                    lastArtifactAt[e.taskId] = e.timestamp
                }
                TeamEventType.REVIEW_REQUESTED.wire -> requested++
                TeamEventType.REVIEW_VERDICT.wire -> {
                    val ok = e.state == TeamTaskStatus.COMPLETED.wire
                    if (ok) approved++ else rejected++
                    if (e.human) human++
                    val start = lastArtifactAt[e.taskId]
                    if (start != null && e.timestamp >= start) {
                        latencySum += e.timestamp - start
                        latencyCount++
                    }
                }
                TeamEventType.CONFLICT_RAISED.wire -> conflicts++
                TeamEventType.ESCALATION.wire -> escalations++
                TeamEventType.MERGED.wire -> merged++
            }
        }
        return TeamMetricsSnapshot(
            tasksCreated = tasks,
            artifactsWritten = artifacts,
            reviewRequested = requested,
            reviewApproved = approved,
            reviewRejected = rejected,
            humanVerdicts = human,
            conflictsRaised = conflicts,
            escalations = escalations,
            merged = merged,
            avgReviewLatencyMs = if (latencyCount > 0) latencySum / latencyCount else null,
            tasksByRisk = risk,
        )
    }
}
