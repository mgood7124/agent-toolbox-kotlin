package com.mcp.core.team

/**
 * 团队共享任务板的**纯逻辑**（照抄 deepseek-harness 的
 * `packages/team/agent-team/src/task-board.ts` + `task-graph.ts` + `task-view.ts`）。
 *
 * 这一层故意不碰持久化、不碰 Android、不碰协程：给一串当前任务快照 + 一个请求，
 * 算出「下一个快照」或者抛 [TeamTaskError]。存取与并发交给调用方（TeamTaskStore）。
 *
 * 为什么这么切：官方那套是「journal 事务 + 事件追加」，本仓没有事件溯源日志；
 * 但**校验规则、状态机、授权规则**是这套东西的真正价值，它们与持久化机制无关。
 * 拆出来之后，规则可以被单元测试逐条钉住，换存储也不影响。
 */
object TeamTaskBoard {

    /** 任务上保留多少份旧产物快照（最新一版不在历史里，是当前字段）。 */
    const val ARTIFACT_HISTORY_MAX = 5

    /**
     * 新建任务。
     *
     * @param tasks 当前全部任务（含墓碑）。
     * @param callerId 发起者会话 id（记进 owner 字段的是 `claim` 那一刻，不是这里）。
     * @return 新任务快照（revision = 1，无主、pending）。
     */
    fun create(
        tasks: List<TeamTask>,
        subject: String,
        description: String,
        blockedBy: List<String> = emptyList(),
        writeScopes: List<String> = emptyList(),
        priority: String = PRIORITY_NORMAL,
        /** 风险等级 r0–r3（决定是否强制评审；空值默认 r1）。 */
        riskLevel: String = TeamRisk.R1,
        /** 评审方式 auto / main / critic / human（空值默认 auto）。 */
        reviewMode: String = TeamReviewMode.AUTO,
        /** 创建者会话 id（认领者另算，见 [TeamTask.createdBy]）。 */
        createdBy: String? = null,
        createdByName: String? = null,
    ): TeamTask {
        // 不设任务总数上限：团队模式不设不必要的限制（长生命周期的团队会反复建任务）。
        val id = nextTaskId(tasks)
        val task = TeamTask(
            id = id,
            revision = 1,
            // 团队模式不设文本长度上限（用户要求：不设 token / 时间类限制）。
            subject = requiredText(subject, "subject"),
            description = requiredText(description, "description"),
            status = TeamTaskStatus.PENDING,
            blockedBy = normalizeDependencies(blockedBy, tasks, selfId = id),
            writeScopes = normalizeWriteScopes(writeScopes),
            // 归一化：认不出的值一律当 normal，不报错。
            // 优先级写错不该阻止建任务（那是一个信息不完整的颜色标签，不是数据）。
            priority = normalizePriority(priority),
            riskLevel = TeamRisk.normalizeOrDefault(riskLevel),
            reviewMode = TeamReviewMode.normalizeOrDefault(reviewMode),
            createdBy = createdBy?.takeIf { it.isNotBlank() },
            createdByName = createdByName?.takeIf { it.isNotBlank() },
            updatedAt = System.currentTimeMillis(),
        )
        assertGraph(tasks, task)
        return task
    }

    /**
     * 对一个任务做一次 compare-and-set 状态迁移。
     *
     * 授权规则（照抄官方）：
     *  - `claim` 谁都能做（抢无主就绪任务）；
     *  - 常规动作要求「是负责人」或「是团队根（Lead）」；
     *  - `reassign` **只有 Lead** 能做 —— 把别人的活改派给别人，不能由普通成员发起。
     *  - `approve` / `reject` 是独立评审：团队根与负责人都不行，必须由另一个会话里的
     *    Critic 发起；R3 只接受 [human] = true（团队任务页的人审入口）。
     *
     * @param tasks 当前全部任务。
     * @param callerId 发起者会话 id。
     * @param isLead 发起者是否团队根会话。
     * @param taskId 目标任务。
     * @param expectedRevision 调用方看到的 revision；与库里不一致即 STALE_REVISION。
     * @param action 动作。
     * @param ownerNameOf 解析负责人显示名（reassign 用；根自己传 null 表示无主）。
     * @param human 是否由人发起（只有团队任务页的审批会传 true；模型工具永远不传）。
     * @param newSubject / newDescription / newBlockedBy / newWriteScopes 各动作的负载。
     * @param newArtifact / newEvidence / newConfidence complete 的交付物与证据。
     * @param newReason / newSeverity / newSuggestedFix / newRequiredEvidence approve / reject 的评审负载。
     */
    @Suppress("LongParameterList")
    fun update(
        tasks: List<TeamTask>,
        callerId: String,
        isLead: Boolean,
        taskId: String,
        expectedRevision: Int,
        action: TeamTaskAction,
        ownerNameOf: (String) -> String? = { null },
        newSubject: String? = null,
        newDescription: String? = null,
        newBlockedBy: List<String>? = null,
        newWriteScopes: List<String>? = null,
        newOwnerId: String? = null,
        newProgress: String? = null,
        newPriority: String? = null,
        /** 人审标记：只有团队任务页传 true；工具面无法设置。 */
        human: Boolean = false,
        /** complete：交付产物 / 证据 / 置信度（R2/R3 必填；R0/R1 可选）。 */
        newArtifact: String? = null,
        newEvidence: String? = null,
        newConfidence: Double? = null,
        /** approve / reject：裁决理由与结构化封驳字段。 */
        newReason: String? = null,
        newSeverity: String? = null,
        newSuggestedFix: String? = null,
        newRequiredEvidence: List<String>? = null,
        /** rollback 用：要回滚到的历史产物版本。 */
        newArtifactVersion: Int? = null,
        /** 当前评审者是否在只读 plan 模式（模型侧硬校验；main / human 模式不受此限）。 */
        reviewerReadOnly: Boolean = false,
        /** 由 app 层注入：评审者是否独立于执行者所在分支（不能是执行者派生的子会话）。 */
        reviewerIndependentOf: (String) -> Boolean = { true },
    ): TeamTask {
        val now = System.currentTimeMillis()
        val current = tasks.firstOrNull { it.id == taskId }
            ?: throw TeamTaskError("任务 \"$taskId\" 不存在", TeamTaskErrorCode.TASK_NOT_FOUND)
        if (current.status == TeamTaskStatus.DELETED) {
            throw TeamTaskError("任务 \"$taskId\" 已删除", TeamTaskErrorCode.TASK_DELETED)
        }
        if (current.revision != expectedRevision) {
            throw TeamTaskError(
                "任务 \"$taskId\" 已被别人改过：你看到的是第 $expectedRevision 版，现在是第 ${current.revision} 版。" +
                    "先重新读一次再操作",
                TeamTaskErrorCode.STALE_REVISION,
            )
        }
        val isOwner = current.ownerId == callerId
        fun requireOwner() {
            if (!isLead && !isOwner) {
                throw TeamTaskError("只有负责人或团队根能改这个任务", TeamTaskErrorCode.UNAUTHORIZED)
            }
        }
        fun requireReviewer() {
            if (human) return
            if (callerId == current.ownerId || callerId == current.artifactAuthorId) {
                throw TeamTaskError(
                    "执行者不可自审：产物作者 / 负责人不能批准或驳回自己的任务",
                    TeamTaskErrorCode.SELF_REVIEW,
                )
            }
            val mode = TeamReviewMode.normalize(current.reviewMode) ?: TeamReviewMode.AUTO
            when (mode) {
                TeamReviewMode.MAIN -> {
                    if (!isLead) {
                        throw TeamTaskError(
                            "当前任务的 review_mode=main：只有主控可以审批",
                            TeamTaskErrorCode.SELF_REVIEW,
                        )
                    }
                    // 主控不是作者 / 负责人时即可审；不要求它与执行者不同分支（它就是根）。
                    return
                }
                TeamReviewMode.HUMAN -> throw TeamTaskError(
                    "当前任务的 review_mode=human：只能由人在团队任务页审批",
                    TeamTaskErrorCode.HUMAN_REQUIRED,
                )
                TeamReviewMode.CRITIC, TeamReviewMode.AUTO -> {
                    if (mode == TeamReviewMode.AUTO && TeamRisk.requiresHumanApproval(current.riskLevel)) {
                        throw TeamTaskError(
                            "任务 \"$taskId\" 按风险等级必须由人审批（review_mode=auto / R3）；" +
                                "如需改由 Agent 审，创建时选 review_mode=critic / main",
                            TeamTaskErrorCode.HUMAN_REQUIRED,
                        )
                    }
                    if (isLead) {
                        throw TeamTaskError(
                            "协调者（团队根）不能审 review_mode=$mode 的任务：" +
                                "另派独立 Critic，或创建任务时显式选 review_mode=main",
                            TeamTaskErrorCode.SELF_REVIEW,
                        )
                    }
                    if (!reviewerReadOnly) {
                        throw TeamTaskError(
                            "独立评审必须在只读 plan 模式（subagent mode=\"plan\"）下进行：评审者不能改产物",
                            TeamTaskErrorCode.SELF_REVIEW,
                        )
                    }
                }
                else -> Unit
            }
            val author = current.artifactAuthorId ?: current.ownerId
            if (!author.isNullOrBlank() && !reviewerIndependentOf(author)) {
                throw TeamTaskError(
                    "评审者必须独立于执行者分支：不能是执行者派生的子会话（那等于自己派个自己来放行）",
                    TeamTaskErrorCode.SELF_REVIEW,
                )
            }
        }

        val next = when (action) {
            TeamTaskAction.CLAIM -> {
                if (current.ownerId != null && current.ownerId != callerId) {
                    throw TeamTaskError("任务 \"$taskId\" 已被人认领", TeamTaskErrorCode.ALREADY_CLAIMED)
                }
                if (current.status != TeamTaskStatus.PENDING) {
                    throw TeamTaskError(
                        "任务 \"$taskId\" 当前是 ${current.status.wire}，只有 pending 能认领",
                        TeamTaskErrorCode.BLOCKED,
                    )
                }
                if (!isReady(tasks, current)) {
                    throw TeamTaskError("任务 \"$taskId\" 还有未完成的前置任务", TeamTaskErrorCode.BLOCKED)
                }
                current.copy(
                    status = TeamTaskStatus.IN_PROGRESS,
                    ownerId = callerId,
                    ownerName = ownerNameOf(callerId),
                    // 记下认领时刻：死后回收（reclaimStale）靠它判断「这条被占了多久」。
                    claimedAt = now,
                )
            }
            TeamTaskAction.RELEASE -> {
                requireOwner()
                if (current.status != TeamTaskStatus.IN_PROGRESS) {
                    throw TeamTaskError("只有进行中的任务能释放", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                // 释放要连时刻一起清：留着它会让下一个人接手时被误判成「占用了很久」。
                current.copy(status = TeamTaskStatus.PENDING, ownerId = null, ownerName = null, claimedAt = 0L, progress = null)
            }
            TeamTaskAction.EDIT -> {
                requireOwner()
                if (newSubject == null && newDescription == null && newWriteScopes == null) {
                    throw TeamTaskError("edit 至少要带 subject / description / write_scopes 之一", TeamTaskErrorCode.INVALID_ARGUMENT)
                }
                current.copy(
                    subject = newSubject?.let { requiredText(it, "subject") } ?: current.subject,
                    description = newDescription?.let { requiredText(it, "description") } ?: current.description,
                    writeScopes = newWriteScopes?.let { normalizeWriteScopes(it) } ?: current.writeScopes,
                    priority = newPriority?.let { normalizePriority(it) } ?: current.priority,
                )
            }
            TeamTaskAction.SET_DEPENDENCIES -> {
                requireOwner()
                if (newBlockedBy == null) {
                    throw TeamTaskError("set_dependencies 必须带 blocked_by", TeamTaskErrorCode.INVALID_ARGUMENT)
                }
                current.copy(blockedBy = normalizeDependencies(newBlockedBy, tasks, selfId = current.id))
            }
            TeamTaskAction.COMPLETE -> {
                requireOwner()
                if (current.status != TeamTaskStatus.IN_PROGRESS) {
                    throw TeamTaskError("只有进行中的任务能完成", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                val artifact = optionalText(newArtifact)
                val evidence = optionalText(newEvidence)
                val confidence = newConfidence?.also {
                    if (it.isNaN() || it < 0.0 || it > 1.0) {
                        throw TeamTaskError(
                            "confidence 必须在 0–1 之间，收到：$it",
                            TeamTaskErrorCode.INVALID_ARGUMENT,
                        )
                    }
                }
                if (current.needsReview) {
                    if (artifact == null) {
                        throw TeamTaskError(
                            "风险 ${current.riskLevel.uppercase()} 交付必须带 artifact（做了什么 / 改了哪些文件）",
                            TeamTaskErrorCode.INVALID_ARGUMENT,
                        )
                    }
                    if (evidence == null) {
                        throw TeamTaskError(
                            "风险 ${current.riskLevel.uppercase()} 交付必须带 evidence（测试 / 命令输出 / 文件:行号）",
                            TeamTaskErrorCode.INVALID_ARGUMENT,
                        )
                    }
                    if (confidence == null) {
                        throw TeamTaskError(
                            "风险 ${current.riskLevel.uppercase()} 交付必须带 confidence（0–1）",
                            TeamTaskErrorCode.INVALID_ARGUMENT,
                        )
                    }
                }
                val enteringReview = current.needsReview
                val history = withCurrentArchived(current)
                current.copy(
                    status = if (enteringReview) TeamTaskStatus.IN_REVIEW else TeamTaskStatus.COMPLETED,
                    artifact = artifact,
                    evidence = evidence,
                    confidence = confidence,
                    artifactVersion = current.artifactVersion + 1,
                    artifactAuthorId = callerId,
                    artifactAuthorName = ownerNameOf(callerId) ?: current.ownerName,
                    artifactHistory = history,
                    review = null,
                    // 进入评审时保留负责人：评审者要能查出这是谁交的活，退回返工也不用重新认领。
                    claimedAt = if (enteringReview) current.claimedAt else 0L,
                    progress = null,
                )
            }
            TeamTaskAction.APPROVE -> {
                if (current.status != TeamTaskStatus.IN_REVIEW) {
                    throw TeamTaskError("只有评审中的任务能通过", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                requireReviewer()
                val reason = requiredText(newReason ?: "", "reason")
                current.copy(
                    status = TeamTaskStatus.COMPLETED,
                    review = TeamReview(
                        verdict = ReviewVerdict.APPROVED,
                        reason = reason,
                        reviewerId = callerId,
                        reviewerName = if (human) "人工审批" else ownerNameOf(callerId),
                        artifactVersion = current.artifactVersion,
                        reviewedAt = now,
                        human = human,
                    ),
                    claimedAt = 0L,
                    progress = null,
                )
            }
            TeamTaskAction.REJECT -> {
                if (current.status != TeamTaskStatus.IN_REVIEW) {
                    throw TeamTaskError("只有评审中的任务能驳回", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                requireReviewer()
                val reason = requiredText(newReason ?: "", "reason")
                val severity = ReviewSeverity.normalize(newSeverity)
                    ?: throw TeamTaskError(
                        "驳回必须带 severity（blocker / major / minor），说清有多严重",
                        TeamTaskErrorCode.INVALID_ARGUMENT,
                    )
                val suggestedFix = optionalText(newSuggestedFix)
                    ?: throw TeamTaskError(
                        "驳回必须带 suggested_fix（可执行的修改建议）",
                        TeamTaskErrorCode.INVALID_ARGUMENT,
                    )
                val requiredEvidence = newRequiredEvidence
                    ?.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                    .orEmpty()
                if (requiredEvidence.isEmpty()) {
                    throw TeamTaskError(
                        "驳回必须带 required_evidence（需要补什么证据才能通过）",
                        TeamTaskErrorCode.INVALID_ARGUMENT,
                    )
                }
                current.copy(
                    // 退回原负责人返工：不重新认领，修完再 complete；评审记录留着当上下文。
                    status = TeamTaskStatus.IN_PROGRESS,
                    review = TeamReview(
                        verdict = ReviewVerdict.REJECTED,
                        reason = reason,
                        severity = severity,
                        suggestedFix = suggestedFix,
                        requiredEvidence = requiredEvidence,
                        reviewerId = callerId,
                        reviewerName = if (human) "人工审批" else ownerNameOf(callerId),
                        artifactVersion = current.artifactVersion,
                        reviewedAt = now,
                        human = human,
                    ),
                    // 刚被驳回，别让 30 分钟前的 claimedAt 立刻把它当成死任务回收。
                    claimedAt = now,
                    progress = null,
                )
            }
            TeamTaskAction.ROLLBACK -> {
                requireOwner()
                if (current.status == TeamTaskStatus.PENDING) {
                    throw TeamTaskError("待认领的任务还没有产物，不能回滚", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                val activeDependent = tasks.firstOrNull {
                    it.id != current.id &&
                        it.status != TeamTaskStatus.PENDING &&
                        it.status != TeamTaskStatus.DELETED &&
                        current.id in it.blockedBy
                }
                if (activeDependent != null) {
                    throw TeamTaskError(
                        "下游任务 \"${activeDependent.id}\" 已开始/完成，先处理下游再回滚",
                        TeamTaskErrorCode.INVALID_TRANSITION,
                    )
                }
                val targetVersion = newArtifactVersion
                    ?: throw TeamTaskError(
                        "rollback 必须带 artifact_version（要回滚到的历史版本）",
                        TeamTaskErrorCode.INVALID_ARGUMENT,
                    )
                val target = current.artifactHistory.firstOrNull { it.version == targetVersion }
                    ?: throw TeamTaskError(
                        "历史产物里没有版本 $targetVersion（可回滚：" +
                            current.artifactHistory.joinToString(", ") { it.version.toString() } + "）",
                        TeamTaskErrorCode.TASK_NOT_FOUND,
                    )
                val enteringReview = current.needsReview
                current.copy(
                    status = if (enteringReview) TeamTaskStatus.IN_REVIEW else TeamTaskStatus.COMPLETED,
                    artifact = target.artifact,
                    evidence = target.evidence,
                    confidence = target.confidence,
                    artifactVersion = current.artifactVersion + 1,
                    artifactAuthorId = target.authorId,
                    artifactAuthorName = target.authorName,
                    artifactHistory = withCurrentArchived(current),
                    review = null,
                    claimedAt = if (enteringReview) current.claimedAt else 0L,
                    progress = null,
                )
            }
            TeamTaskAction.REOPEN -> {
                requireOwner()
                if (current.status != TeamTaskStatus.COMPLETED) {
                    throw TeamTaskError("只有已完成的任务能重开", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                current.copy(status = TeamTaskStatus.PENDING, ownerId = null, ownerName = null, review = null, progress = null)
            }
            TeamTaskAction.REASSIGN -> {
                if (!isLead) throw TeamTaskError("只有团队根能改派任务", TeamTaskErrorCode.LEAD_REQUIRED)
                if (current.status != TeamTaskStatus.PENDING && current.status != TeamTaskStatus.IN_PROGRESS) {
                    throw TeamTaskError("只有 pending / in_progress 能改派", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                if (newOwnerId == null) {
                    current.copy(status = TeamTaskStatus.PENDING, ownerId = null, ownerName = null)
                } else {
                    if (!isReady(tasks, current)) {
                        throw TeamTaskError("任务 \"$taskId\" 还有未完成的前置任务，不能改派执行", TeamTaskErrorCode.BLOCKED)
                    }
                    current.copy(
                        status = TeamTaskStatus.IN_PROGRESS,
                        ownerId = newOwnerId,
                        ownerName = ownerNameOf(newOwnerId),
                    )
                }
            }
            // VERIFY 分支已移除：见 TeamTask.verified 处的说明。
            TeamTaskAction.PROGRESS -> {
                requireOwner()
                // 只允许在进行中时报进展：已完成的报进展没意义，
                // 待认领的报进展说明还没认领就干上了（流程错了）。
                if (current.status != TeamTaskStatus.IN_PROGRESS) {
                    throw TeamTaskError("只有进行中的任务能报进展", TeamTaskErrorCode.INVALID_TRANSITION)
                }
                current.copy(progress = newProgress?.takeIf { it.isNotBlank() })
            }
            TeamTaskAction.DELETE -> {
                requireOwner()
                val dependent = tasks.firstOrNull {
                    it.status != TeamTaskStatus.DELETED && it.id != current.id && current.id in it.blockedBy
                }
                if (dependent != null) {
                    throw TeamTaskError(
                        "任务 \"$taskId\" 还被 \"${dependent.id}\" 依赖，先拆掉依赖再删",
                        TeamTaskErrorCode.HAS_DEPENDENTS,
                    )
                }
                current.copy(status = TeamTaskStatus.DELETED)
            }
        }
        val withRevision = next.copy(revision = current.revision + 1, updatedAt = now)
        assertGraph(tasks, withRevision)
        return withRevision
    }

    // ── 派生视图 ────────────────────────────────────────────────

    /** 任务是否就绪：所有前置都已完成。 */
    fun isReady(tasks: List<TeamTask>, task: TeamTask): Boolean =
        task.blockedBy.all { id -> tasks.firstOrNull { it.id == id }?.status == TeamTaskStatus.COMPLETED }

    /**
     * 算给模型看的视图。
     *
     * 写范围冲突**只在「本方 pending / in_progress」与「对方 in_progress」之间**提示：
     * 已完成的任务不可能再被改动，拿它去报警只会制造噪声。
     */
    fun view(tasks: List<TeamTask>, task: TeamTask): TeamTaskView {
        val warnings = LinkedHashSet<String>()
        if (task.status == TeamTaskStatus.PENDING || task.status == TeamTaskStatus.IN_PROGRESS) {
            for (other in tasks) {
                if (other.id == task.id || other.status != TeamTaskStatus.IN_PROGRESS) continue
                val overlap = task.writeScopes.any { left -> other.writeScopes.any { right -> scopesOverlap(left, right) } }
                if (overlap) {
                    warnings += "写范围与 \"${other.id}\" 重叠（${other.ownerName ?: other.ownerId ?: "无主"}）：" +
                        "两边可能改同一批文件。" +
                        // 吐槽说清楚“现在该怎么办”：当下这条还没认领时，它还能换范围；
                        // 认领之后，它只能先协商。两种时机能做的事不一样。
                        if (task.status == TeamTaskStatus.PENDING) {
                            "你还没认领，现在换范围还来得及（edit 改 write_scopes）"
                        } else {
                            "你已经在做了：先跟对方商量谁改哪块，别硬碰"
                        }
                }
            }
        }
        return TeamTaskView(
            task = task,
            ready = task.status == TeamTaskStatus.PENDING && isReady(tasks, task),
            writeScopeWarnings = warnings.toList(),
        )
    }

    // ── 校验 ────────────────────────────────────────────────────

    /**
     * 整图校验：把候选快照放回去之后，全图不许有自依赖、重复依赖、缺失依赖、成环。
     *
     * 必须**整图**校验而不是只看候选那条：改一条任务的依赖，可能让别的任务成环
     * （A→B、B→A 只要改一边就成环）。
     */
    fun assertGraph(tasks: List<TeamTask>, candidate: TeamTask) {
        val all = LinkedHashMap<String, TeamTask>()
        tasks.forEach { all[it.id] = it }
        all[candidate.id] = candidate

        for (task in all.values) {
            if (task.status == TeamTaskStatus.DELETED) continue
            val seen = HashSet<String>()
            for (blockerId in task.blockedBy) {
                if (blockerId == task.id) {
                    throw TeamTaskError("任务 \"${task.id}\" 不能依赖自己", TeamTaskErrorCode.DEPENDENCY_CYCLE)
                }
                if (!seen.add(blockerId)) {
                    throw TeamTaskError("任务 \"${task.id}\" 重复依赖 \"$blockerId\"", TeamTaskErrorCode.INVALID_ARGUMENT)
                }
                val blocker = all[blockerId]
                if (blocker == null || blocker.status == TeamTaskStatus.DELETED) {
                    throw TeamTaskError(
                        "任务 \"${task.id}\" 的前置 \"$blockerId\" 不存在或已删除",
                        TeamTaskErrorCode.TASK_NOT_FOUND,
                    )
                }
            }
        }

        // 经典三色 DFS：visiting = 当前递归栈，visited = 已确认无环。
        // 栈里再遇到 = 成环；已确认过的直接跳过（否则 A→B、A→C→B 这种菱形会被误判）。
        val visiting = HashSet<String>()
        val visited = HashSet<String>()
        fun visit(id: String) {
            if (id in visited) return
            if (!visiting.add(id)) {
                throw TeamTaskError("任务依赖成环（涉及 \"$id\"）", TeamTaskErrorCode.DEPENDENCY_CYCLE)
            }
            val task = all[id]
            if (task != null && task.status != TeamTaskStatus.DELETED) {
                for (blockerId in task.blockedBy) visit(blockerId)
            }
            visiting.remove(id)
            visited.add(id)
        }
        for (id in all.keys.toList()) visit(id)
    }

    // ── 输入归一 ────────────────────────────────────────────────

    private fun requiredText(value: String, field: String): String {
        val text = value.trim()
        if (text.isEmpty()) throw TeamTaskError("$field 不能为空", TeamTaskErrorCode.INVALID_ARGUMENT)
        return text
    }

    /** 可选文本：空白当没给。 */
    private fun optionalText(value: String?): String? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        return text
    }

    /** 把当前产物归档进历史（供 complete / rollback 共用，历史最多保留最近若干版）。 */
    private fun withCurrentArchived(current: TeamTask): List<TeamArtifactVersion> {
        val previous = current.artifact?.takeIf { it.isNotBlank() }?.let { old ->
            TeamArtifactVersion(
                version = current.artifactVersion,
                artifact = old,
                evidence = current.evidence,
                confidence = current.confidence,
                authorId = current.artifactAuthorId,
                authorName = current.artifactAuthorName,
                submittedAt = current.updatedAt,
            )
        }
        return (current.artifactHistory + listOfNotNull(previous)).takeLast(ARTIFACT_HISTORY_MAX)
    }

    /**
     * 归一写范围：斜杠分隔、去掉 `./` 前缀与结尾斜杠；拒绝绝对路径、盘符、`..`。
     *
     * 为什么拒绝 `..`：写范围是用来判断「俩人会不会改同一块」的，
     * 一个能往上跳的路径可以让两个明明重叠的范围看起来不重叠 —— 那这层就白做了。
     */
    fun normalizeWriteScopes(values: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in values) {
            val normalized = raw.trim().replace('\\', '/').removePrefix("./").trimEnd('/')
            val segments = normalized.split('/')
            val bad = normalized.isEmpty() ||
                normalized.startsWith("/") ||
                Regex("^[a-zA-Z]:").containsMatchIn(normalized) ||
                segments.any { it.isEmpty() || it == "." || it == ".." }
            if (bad) {
                throw TeamTaskError(
                    "写范围 \"$raw\" 不合法：必须是工作区相对路径（不能绝对路径、不能含 ..）",
                    TeamTaskErrorCode.INVALID_WRITE_SCOPE,
                )
            }
            out += normalized
        }
        return out.toList()
    }

    private fun normalizeDependencies(values: List<String>, tasks: List<TeamTask>, selfId: String): List<String> {
        val out = LinkedHashSet<String>()
        for (v in values) {
            val id = v.trim()
            if (id.isEmpty()) continue
            out += id
        }
        // 成环 / 缺失由 assertGraph 统一判，这里只做去重与排序稳定化。
        return out.filter { it != selfId }.sorted()
    }

    private fun nextTaskId(tasks: List<TeamTask>): String {
        var max = 0
        for (t in tasks) {
            val n = t.id.removePrefix("task-").toIntOrNull() ?: continue
            if (n > max) max = n
        }
        return "task-${max + 1}"
    }

    /**
     * 找出「占着活但人已经不在了」的任务，返回应被释放的 id 列表。
     *
     * 这是 [TeamTaskAction.RELEASE] 的**兜底通道**：正常路径由子 Agent 结算时自己释放，
     * 但进程被杀 / 聊天页被关时那段代码根本不会执行，任务就永久卡在 in_progress ——
     * 板子上显示一个早已不在的队友在干活，别人 claim 会被 ALREADY_CLAIMED 拒掉。
     *
     * 两个条件**必须同时成立**才回收：
     *  1. 认领时刻早于 [staleBefore]（默认 30 分钟）—— 只看「会话不存在」会误杀
     *     刚派出、尚未建立会话的队友；
     *  2. 负责人会话确实不在了 —— 只看「超时」会误杀一个正在跑长任务的队友。
     *
     * @param isOwnerGone 判断某个负责人 id 是否已经不在了（由调用方提供，core 不认会话表）。
     */
    fun staleClaimants(
        tasks: List<TeamTask>,
        nowMillis: Long,
        staleMillis: Long,
        isOwnerGone: (String) -> Boolean,
    ): List<String> = tasks.filter { t ->
        t.status == TeamTaskStatus.IN_PROGRESS &&
            t.claimedAt > 0L &&
            nowMillis - t.claimedAt >= staleMillis &&
            !t.ownerId.isNullOrBlank() &&
            isOwnerGone(t.ownerId!!)
    }.map { it.id }

    /**
     * 两个写范围是否在路径分量上重叠（互为前缀即重叠）。
     *
     * ⚠️ 这条规则是**唯一权威**：写范围冲突提示（TeamWriteGuard）必须调这里，
     * 不许自己再写一套。曾经两边各写一份：这里判「父目录包含」，那边多了一条
     * 「任意层级包含」，于是板子说重叠、写守卫说没重叠 —— 提示与本该保护的对象对不上。
     */
    /** 优先级归一化：只认三个值，其余一律 normal。 */
    private fun normalizePriority(raw: String?): String = when (raw?.trim()?.lowercase()) {
        PRIORITY_HIGH -> PRIORITY_HIGH
        PRIORITY_LOW -> PRIORITY_LOW
        else -> PRIORITY_NORMAL
    }

    fun scopesOverlap(left: String, right: String): Boolean =
        left == right || left.startsWith("$right/") || right.startsWith("$left/")

    /**
     * 某个具体路径是否落在写范围 [scope] 之内（供写文件前的冲突检查用）。
     *
     * 与 [scopesOverlap] 同一套路径分量语义：把路径本身当成一个「范围」来比，
     * 这样「写 /a/b/c.kt 落在范围 /a/b 内」与「范围 /a/b 与 /a/b/c.kt 重叠」是同一个判断。
     * 不用 contains("/x/")：那会把 /other/src 误判成落在 /src 里。
     */
    fun pathWithinScope(path: String, scope: String): Boolean {
        val p = path.replace('\\', '/').trim('/')
        val s = scope.replace('\\', '/').trim('/')
        if (p.isBlank() || s.isBlank()) return false
        return scopesOverlap(p, s)
    }
}
