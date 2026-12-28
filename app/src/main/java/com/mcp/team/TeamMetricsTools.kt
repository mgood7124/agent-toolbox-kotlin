package com.mcp.team

import com.mcp.TeamTaskStore
import com.mcp.core.team.TeamMetrics
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 团队协同指标：从追加式事件日志汇总，供主控/用户判断协同是否健康。
 *
 * 不做成本上限、不额外埋点：事件日志已经在记，这里只做聚合。
 * 成本由主控会话的 TokenLedger 单独记（见 ChatBridge.subagentUsageTarget）。
 */
object TeamMetricsTools {

    fun metricsTool(): ToolDef = tool("team_metrics") {
        description = "查看团队协同指标（只读，从 team_events 事件日志汇总）：任务创建、产物提交、" +
            "评审请求、评审通过/驳回、人工裁决、冲突、升级、合并、平均评审耗时、风险分布。" +
            "指标受事件日志滚动窗口影响；token 成本不在这里，由主控会话 TokenLedger 单独记录。"
        handler {
            val c = TeamTaskTools.callerProvider()
                ?: return@handler buildJsonObject {
                    put("error", "拿不到当前会话，team_metrics 不可用（团队未启用或会话上下文缺失）")
                }.toString()
            withContext(Dispatchers.IO) {
                val m = TeamMetrics.summarize(TeamTaskStore.events(c.ctx, c.teamId))
                buildJsonObject {
                    put("tasks_created", m.tasksCreated)
                    put("artifacts_written", m.artifactsWritten)
                    put("review_requested", m.reviewRequested)
                    put("review_approved", m.reviewApproved)
                    put("review_rejected", m.reviewRejected)
                    put("human_verdicts", m.humanVerdicts)
                    put("conflicts_raised", m.conflictsRaised)
                    put("escalations", m.escalations)
                    put("merged", m.merged)
                    m.avgReviewLatencyMs?.let { put("avg_review_latency_ms", it) }
                    putJsonObject("tasks_by_risk") {
                        m.tasksByRisk.forEach { (risk, count) -> put(risk, count) }
                    }
                }.toString()
            }
        }
    }
}
