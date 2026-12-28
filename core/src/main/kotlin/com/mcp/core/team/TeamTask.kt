package com.mcp.core.team

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 团队共享任务板的数据模型（照抄 deepseek-harness 的
 * `packages/team/agent-team/src/types.ts` + `task-graph.ts` + `task-view.ts`）。
 *
 * 为什么要这个任务板：多个子 Agent 并行改同一个仓库时，光靠提示词里一句
 * 「写操作要切成不重叠的范围」是不够的 —— 那是**口头约定**，撞车了没人知道。
 * 官方这一层的价值就在三件事：
 *  1. **依赖**（[TeamTask.blockedBy]）：B 依赖 A 时，B 在 A 完成前抢不到（DAG + 环检测）；
 *  2. **写范围**（[TeamTask.writeScopes]）：声明自己的改动落在哪些路径前缀下，
 *     与别人重叠时**报警**（只是提示，不是锁 —— 官方语义如此，不要偷偷升级成阻塞）；
 *  3. **乐观锁**（[TeamTask.revision]）：两个 Agent 同时改一个任务时，后手会被
 *     [TeamTaskErrorCode.STALE_REVISION] 拒掉，而不是静默覆盖。
 *
 * 全部纯 Kotlin、不依赖 Android：持久化由 app 层做（见 TeamTaskStore）。
 */

/** 任务状态。deleted 是墓碑：保留下来让历史依赖仍然可解析。 */
enum class TeamTaskStatus {
    @SerialName("pending") PENDING,
    @SerialName("in_progress") IN_PROGRESS,
    @SerialName("in_review") IN_REVIEW,
    @SerialName("completed") COMPLETED,
    @SerialName("deleted") DELETED;

    val wire: String
        get() = when (this) {
            PENDING -> "pending"
            IN_PROGRESS -> "in_progress"
            IN_REVIEW -> "in_review"
            COMPLETED -> "completed"
            DELETED -> "deleted"
        }

    companion object {
        fun fromWire(v: String?): TeamTaskStatus? = when (v?.trim()?.lowercase()) {
            "pending" -> PENDING
            "in_progress" -> IN_PROGRESS
            "in_review" -> IN_REVIEW
            "completed" -> COMPLETED
            "deleted" -> DELETED
            else -> null
        }
    }
}

/** 任务可执行的动作（对齐官方 `UpdateTeamTaskRequest.action` 的八个取值）。 */
/** 优先级的三个取值（与 [TeamTask.priority] 同步）。 */
const val PRIORITY_HIGH = "high"
const val PRIORITY_NORMAL = "normal"
const val PRIORITY_LOW = "low"

enum class TeamTaskAction(val wire: String) {
    CLAIM("claim"),
    RELEASE("release"),
    EDIT("edit"),
    SET_DEPENDENCIES("set_dependencies"),
    COMPLETE("complete"),
    /** 独立评审通过（非负责人、非团队根；R3 只允许 human=true 的人审）。 */
    APPROVE("approve"),
    /** 独立评审驳回（必须给出结构化理由，任务退回负责人返工）。 */
    REJECT("reject"),
    /** 回滚到历史产物版本（可作为新的提交重新进入评审）。 */
    ROLLBACK("rollback"),
    REOPEN("reopen"),
    REASSIGN("reassign"),
    DELETE("delete"),

    /** 更新自己这条的进展（一句人话）。不改状态、不改任何其它字段。 */
    PROGRESS("progress");

    // VERIFY 已移除：不做「人工验收」这种没人会点的常态盖章。
    // 独立评审是另一回事：只对 R2/R3 强制，且由另一个上下文（Critic）或人来做。

    companion object {
        fun fromWire(v: String?): TeamTaskAction? =
            entries.firstOrNull { it.wire == v?.trim()?.lowercase() }
    }
}

/** 持久化的任务快照。每次变更 revision + 1（compare-and-set 的前置条件）。 */
@Serializable
data class TeamTask(
    val id: String,
    val revision: Int = 1,
    val subject: String,
    val description: String = "",
    val status: TeamTaskStatus = TeamTaskStatus.PENDING,
    /**
     * 创建者会话 id；空 = 老数据 / 认不出。
     *
     * 与 [ownerId] 是两件事：owner 是**认领去干**的人，createdBy 是**提出这件事**的人。
     * 只记 owner 的后果是：一条从没被认领的任务，板子上根本看不出是谁登记的 ——
     * 主控派出去的活、用户在界面上加的任务、队友自己给自己找的活，全都长一个样。
     */
    @SerialName("created_by")
    val createdBy: String? = null,
    /** 创建者显示名（创建那一刻抓取）。 */
    @SerialName("created_by_name")
    val createdByName: String? = null,

    /** 负责人会话 id；空 = 无主。 */
    @SerialName("owner_id")
    val ownerId: String? = null,
    /** 负责人显示名（抢单那一刻抓取，之后名字改了也不影响历史）。 */
    @SerialName("owner_name")
    val ownerName: String? = null,
    /** 必须先完成的任务 id。 */
    @SerialName("blocked_by")
    val blockedBy: List<String> = emptyList(),
    /** 提示性的工作区相对路径前缀；重叠只是报警，不是锁。 */
    @SerialName("write_scopes")
    val writeScopes: List<String> = emptyList(),
    /**
     * 认领时刻（毫秒）。0 = 未认领 / 未知（老数据）。
     *
     * 为什么需要：子 Agent 超时或进程被杀时，「结算时自动释放」那段代码根本不会跑，
     * 任务就永久卡在 in_progress —— 板子上显示一个早已不在的队友在干活，别人也接不了手。
     * 靠这个时刻配合「负责人会话是否还存在」，才能把死任务捞回来；
     * 只有时刻没有会话存在性判断，会误杀「还活着只是慢」的队友。
     */
    @SerialName("claimed_at")
    val claimedAt: Long = 0L,
    /**
     * 子 Agent 自报的「进行到哪一步」（一句人话）；null = 没报过。
     *
     * 为什么要有：任务只有三态，队友干活的中间进展板子上完全看不到。
     * 主控和用户问「A 到哪了」只能等它结束，而它可能还要跑几分钟。
     * 完成 / 释放 / 重开时清空，避免下一个接手的人看到上一个人的旧进展。
     */
    @SerialName("progress")
    val progress: String? = null,
    /**
     * 优先级：high / normal / low。
     *
     * 为什么要有：板子只有先来后到时，十个任务里哪个最急模型只能猜，
     * 而看板的人（主控与用户）正好是最清楚该先干哪个的。
     */
    @SerialName("priority")
    val priority: String = PRIORITY_NORMAL,
    /**
     * 风险等级 r0–r3（见 [TeamRisk]）。老数据默认 r1，保持原有「完成即终态」。
     *
     * R2 / R3 的 complete 不直接进入 completed，而是先进入 [TeamTaskStatus.IN_REVIEW]：
     *  - R2：由另一个会话里的 Critic 调 approve / reject；
     *  - R3：只能由人在团队任务页审批（不可逆 / 责任归属）。
     */
    @SerialName("risk_level")
    val riskLevel: String = TeamRisk.R1,
    /**
     * 评审方式：auto（默认按风险）/ main（主控审）/ critic（独立 Critic）/ human（人审）。
     * 显式选择会覆盖 R0/R1 的「不审」默认。
     */
    @SerialName("review_mode")
    val reviewMode: String = TeamReviewMode.AUTO,
    /** Worker 交付的产物（做了什么 / 改了哪些文件 / 最终内容摘要）。 */
    @SerialName("artifact")
    val artifact: String? = null,
    /** 交付证据（跑过的测试 / 命令与输出 / 文件:行号等）。 */
    @SerialName("evidence")
    val evidence: String? = null,
    /** 交付置信度 0.0–1.0（Worker 自评；不是评审结论）。 */
    @SerialName("confidence")
    val confidence: Double? = null,
    /** 产物版本：每次 complete 提交 +1；评审记录绑定到具体版本。 */
    @SerialName("artifact_version")
    val artifactVersion: Int = 0,
    /** 提交这份产物的会话 id（评审独立性按它判，不按后来可能被改派的 ownerId）。 */
    @SerialName("artifact_author_id")
    val artifactAuthorId: String? = null,
    @SerialName("artifact_author_name")
    val artifactAuthorName: String? = null,
    /** 旧版本产物快照（最新一版仍在上面 artifact/evidence/confidence 里）。 */
    @SerialName("artifact_history")
    val artifactHistory: List<TeamArtifactVersion> = emptyList(),
    /** 最近一次独立评审结论（通过 / 驳回）；null = 还没评审过。 */
    @SerialName("review")
    val review: TeamReview? = null,
    /** 最近一次变更时刻（毫秒），便于后续算时延 / 排序与审计。 */
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
    // verified 字段已移除：团队任务不做人工验收，completed 就是终态。
    //
    // 曾经这里有个「已完成 → 等团队根盖章 → 已验收」的两段式，动机是「它说它做完了
    // 不等于做对了」。但那一步没有人真的会去点：板子上于是长期挂着一堆「已完成·待验收」，
    // 分不清是没验收还是没做完，反而比单段式更糟。
    // 现在 R0/R1 完成即终态；R2/R3 走独立评审（不是人工验收那一档）。
    // 真觉得没做对，直接在对话里说、用 reopen 重开，或让 Critic 驳回。
) {
    /** 风险等级要求先过独立评审（R2 / R3）。 */
    val needsReview: Boolean
        get() = TeamReviewMode.requiresReview(riskLevel, reviewMode)

    /** 派生评审状态，见 [TeamRisk.reviewStatusOf]。 */
    val reviewStatus: String
        get() = TeamRisk.reviewStatusOf(this)
}

/** 算给模型看的任务视图：在快照之上补就绪性、写范围冲突提示。 */
data class TeamTaskView(
    val task: TeamTask,
    /** 是否「可以抢」：无主 + pending + 所有前置已完成。 */
    val ready: Boolean,
    /** 与其它进行中任务的写范围重叠提示（人话，直接给模型看）。 */
    val writeScopeWarnings: List<String>,
)

/** 任务板错误码（照抄官方，方便对照上游文档排查）。 */
enum class TeamTaskErrorCode(val wire: String) {
    INVALID_ARGUMENT("TEAM_INVALID_ARGUMENT"),
    INVALID_WRITE_SCOPE("TEAM_INVALID_WRITE_SCOPE"),
    TASK_NOT_FOUND("TEAM_TASK_NOT_FOUND"),
    TASK_DELETED("TEAM_TASK_DELETED"),
    STALE_REVISION("TEAM_TASK_STALE_REVISION"),
    ALREADY_CLAIMED("TEAM_TASK_ALREADY_CLAIMED"),
    BLOCKED("TEAM_TASK_BLOCKED"),
    INVALID_TRANSITION("TEAM_TASK_INVALID_TRANSITION"),
    UNAUTHORIZED("TEAM_TASK_UNAUTHORIZED"),
    LEAD_REQUIRED("TEAM_LEAD_REQUIRED"),
    /** 执行者（负责人 / 产物作者）或协调者（团队根）试图自己审批。 */
    SELF_REVIEW("TEAM_SELF_REVIEW"),
    /** R3 只能由人审批，模型侧 approve/reject 一律拒绝。 */
    HUMAN_REQUIRED("TEAM_HUMAN_REQUIRED"),
    HAS_DEPENDENTS("TEAM_TASK_HAS_DEPENDENTS"),
    LIMIT("TEAM_TASK_LIMIT"),
    DEPENDENCY_CYCLE("TEAM_TASK_DEPENDENCY_CYCLE"),
    DISABLED("TEAM_DISABLED"),
}

/** 任务板抛出的业务错误。工具层把它翻成 `{"error": ...}` 回给模型。 */
class TeamTaskError(
    override val message: String,
    val code: TeamTaskErrorCode,
) : Exception(message)
