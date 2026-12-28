package com.mcp.core.team

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 薄控制平面的风险分级与独立评审契约（纯逻辑，不依赖 Android）。
 *
 * 与「已下线的人工验收」的区别：
 *  - 人工验收是让人给每条已完成任务盖章，没人点就会长期挂在「待验收」；
 *  - 这里只对 **R2 / R3** 强制评审：R2 由**另一个会话**里的 Critic 判，
 *    R3 必须由人在团队任务页点通过/驳回。R0/R1 完成即终态。
 *
 * 硬规则：
 *  - 执行者不可自审：负责人 / 产物作者不能批准或驳回；
 *  - 协调者（团队根）不审批：它只拆解与路由，评审必须另起一个独立上下文；
 *  - R3 只接受 `human=true` 的审批（工具面永远不会传 true）。
 */
object TeamRisk {
    const val R0 = "r0"
    const val R1 = "r1"
    const val R2 = "r2"
    const val R3 = "r3"

    val ALL: List<String> = listOf(R0, R1, R2, R3)

    /** 归一化：空值走默认 R1；非法值返回 null（由调用方决定报错还是兜底）。 */
    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.lowercase().orEmpty()
        if (value.isEmpty()) return R1
        return value.takeIf { it in ALL }
    }

    /** 创建任务用：空值默认 R1，写错直接报错（风险等级决定后面走不走评审，不能静默吞掉）。 */
    fun normalizeOrDefault(raw: String?): String =
        normalize(raw) ?: throw TeamTaskError(
            "risk_level 只接受 r0 / r1 / r2 / r3，收到：$raw",
            TeamTaskErrorCode.INVALID_ARGUMENT,
        )

    /** R2 / R3 必须先进入独立评审，通过后下游依赖才就绪。 */
    fun requiresIndependentReview(risk: String): Boolean =
        risk == R2 || risk == R3

    /** R3 不可逆 / 责任归属：只能由人审批。 */
    fun requiresHumanApproval(risk: String): Boolean = risk == R3

    /** 给模型与人看的一句话标签。 */
    fun label(risk: String): String = when (risk) {
        R0 -> "R0 低风险"
        R1 -> "R1 普通"
        R2 -> "R2 高风险（强制独立评审）"
        R3 -> "R3 不可逆 / 需人审"
        else -> risk
    }

    /**
     * 任务的 review_status 字段：从状态与最近一次评审**派生**，不单独存一份。
     *
     * 单点派生避免「状态说已通过、评审记录说驳回」这种自相矛盾。
     */
    fun reviewStatusOf(task: TeamTask): String = when {
        task.review != null -> task.review.verdict
        task.status == TeamTaskStatus.IN_REVIEW ->
            if (TeamReviewMode.humanRequired(task.riskLevel, task.reviewMode)) "awaiting_human" else "pending"
        else -> "not_required"
    }
}

/**
 * 评审方式（任务级，创建任务时选择）：
 *  - [AUTO]：按风险默认 —— R2 独立 Critic、R3 人审（R0/R1 不审）；
 *  - [MAIN]：主控审核（团队根可以 approve/reject，但主控仍不能审自己认领 / 产出的任务）；
 *  - [CRITIC]：独立 Critic 审核（任何风险，主控不能审）；
 *  - [HUMAN]：只由人在团队任务页审核（R2/R3 也可选）。
 *
 * 显式选 main/critic/human 时**覆盖风险默认**（所以 R0/R1 也可能进评审）。
 * 用户要求：团队模式可选人工审核 / 审核 Agent，主控也可以审核。
 */
object TeamReviewMode {
    const val AUTO = "auto"
    const val MAIN = "main"
    const val CRITIC = "critic"
    const val HUMAN = "human"

    val ALL: List<String> = listOf(AUTO, MAIN, CRITIC, HUMAN)

    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.lowercase().orEmpty()
        if (value.isEmpty()) return AUTO
        return value.takeIf { it in ALL }
    }

    fun normalizeOrDefault(raw: String?): String =
        normalize(raw) ?: throw TeamTaskError(
            "review_mode 只接受 auto / main / critic / human，收到：$raw",
            TeamTaskErrorCode.INVALID_ARGUMENT,
        )

    /** 是否需要进入 in_review（显式选定审核方式时，低风险任务也审）。 */
    fun requiresReview(risk: String, mode: String): Boolean = when (normalize(mode)) {
        AUTO -> TeamRisk.requiresIndependentReview(risk)
        MAIN, CRITIC, HUMAN -> true
        else -> TeamRisk.requiresIndependentReview(risk)
    }

    /** 非 human=true 的模型调用是否一律拒绝（必须人审）。 */
    fun humanRequired(risk: String, mode: String): Boolean = when (normalize(mode)) {
        HUMAN -> true
        AUTO -> TeamRisk.requiresHumanApproval(risk)
        MAIN, CRITIC -> false
        else -> TeamRisk.requiresHumanApproval(risk)
    }

    /**
     * 进入评审后是否应由系统**自动派一个只读 Critic**（而不是等主控手动派或人审）。
     *  - auto：只对 R2（R3 人审）；
     *  - critic：任何风险都自动派 Critic；
     *  - main / human：不自动派。
     */
    fun autoCriticRequired(risk: String, mode: String): Boolean = when (normalize(mode)) {
        CRITIC -> true
        AUTO -> risk == TeamRisk.R2
        else -> false
    }

    fun label(mode: String): String = when (normalize(mode)) {
        MAIN -> "主控审"
        CRITIC -> "Critic 审"
        HUMAN -> "人审"
        else -> "自动"
    }
}

/** 评审裁决（与 [TeamReview.verdict] 同步）。 */
object ReviewVerdict {
    const val APPROVED = "approved"
    const val REJECTED = "rejected"
}

/** 否决严重度：封驳必须说清多严重。 */
object ReviewSeverity {
    const val BLOCKER = "blocker"
    const val MAJOR = "major"
    const val MINOR = "minor"

    val ALL: List<String> = listOf(BLOCKER, MAJOR, MINOR)

    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.lowercase().orEmpty()
        return value.takeIf { it in ALL }
    }
}

/**
 * 最近一次独立评审结论。
 *
 * 否决必须是结构化的：reason / severity / suggested_fix / required_evidence。
 * 只回一句「不行」会让执行者无从改起，也无法统计评审误杀。
 */
@Serializable
data class TeamReview(
    /** [ReviewVerdict.APPROVED] 或 [ReviewVerdict.REJECTED]。 */
    val verdict: String,
    val reason: String,
    val severity: String? = null,
    @SerialName("suggested_fix")
    val suggestedFix: String? = null,
    @SerialName("required_evidence")
    val requiredEvidence: List<String> = emptyList(),
    /** 评审者会话 id；人审时是团队根会话 id + [human] = true。 */
    @SerialName("reviewer_id")
    val reviewerId: String,
    @SerialName("reviewer_name")
    val reviewerName: String? = null,
    /** 这次裁决针对的产物版本（complete 时递增）。 */
    @SerialName("artifact_version")
    val artifactVersion: Int = 0,
    @SerialName("reviewed_at")
    val reviewedAt: Long = 0L,
    /** true = 人在团队任务页作出的裁决，不是模型。 */
    val human: Boolean = false,
)

/**
 * 旧版本产物的一份快照（最近几版保留在任务上）。
 *
 * 为什么不让新一次 complete 直接覆盖：评审被驳回后返工，上一版「哪里不对」的证据
 * 仍然有价值；回滚 / 对比也需要它。只保留最近 [TeamTaskBoard.ARTIFACT_HISTORY_MAX] 份，
 * 避免任务板 JSON 无限膨胀。
 */
@Serializable
data class TeamArtifactVersion(
    val version: Int,
    val artifact: String,
    val evidence: String? = null,
    val confidence: Double? = null,
    @SerialName("author_id")
    val authorId: String? = null,
    @SerialName("author_name")
    val authorName: String? = null,
    @SerialName("submitted_at")
    val submittedAt: Long = 0L,
)
