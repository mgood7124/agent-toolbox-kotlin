package com.mcp.team

import android.content.Context
import com.mcp.TeamTaskStore
import com.mcp.core.subagent.SubagentActivationSpec
import com.mcp.core.subagent.SubagentDelivery
import com.mcp.core.subagent.SubagentStartRequest
import com.mcp.core.subagent.tool.SubagentToolBinding
import com.mcp.core.team.TeamTaskError
import com.mcp.core.team.TeamTaskView
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 团队共享任务板的模型可见工具（照抄 deepseek-harness 的
 * `packages/team/tool-agent-team/src/index.ts` 四个工具）。
 *
 * 为什么值得搬：并行派活真正的风险是「两个人改同一个文件」和「顺序依赖没排对」。
 * 光靠提示词里一句「写操作要切成不重叠的范围」是**口头约定**；有了任务板，
 * 写范围会互相报警、依赖会让后置任务抢不动、revision 会让并发修改撞车时被拒。
 *
 * 团队 id 就用**根会话 id**（与官方 TeamId = root SessionId 一致）：
 * 同一个团队下的子 Agent 共享一块板子，不同会话互不干扰。
 */
object TeamTaskTools {

    /** 从一次工具调用的执行上下文取「团队是谁 / 我是谁 / 我是不是根」。 */
    data class Caller(
        val ctx: Context,
        /** 团队 id（= 根会话 id）。 */
        val teamId: String,
        /** 本次调用者的会话 id（子 Agent 就是它自己的子会话 id）。 */
        val callerId: String,
        /** 调用者是不是团队根（根能改派、能管别人的任务）。 */
        val isLead: Boolean,
        /** 会话 id → 显示名（label / 标题）。 */
        val nameOf: (String) -> String? = { null },
        /**
         * 评审者是否独立于执行者所在分支。
         * 不允许执行者派生一个子会话去批准自己；主控另派的 Critic 与 Worker 是兄弟分支，返回 true。
         */
        val reviewerIndependentOf: (String) -> Boolean = { true },
        /** 当前调用者是否在只读 plan 模式（评审者硬校验：Critic 必须只读，不能改产物）。 */
        val isReadOnlyReviewer: Boolean = false,
    )

    /** 列表默认返回条数：模型一次读进上下文的量要可控，多了既费 token 又看不清重点。 */
    private const val LIST_DEFAULT_LIMIT = 50

    /** 上限：再大就等于「把整块板子倒进上下文」，那正是要避免的事。 */
    private const val LIST_MAX_LIMIT = 100

    /** 由组合根注入：每次工具执行现取当前调用者（会话归属随执行上下文变化）。 */
    @Volatile
    var callerProvider: () -> Caller? = { null }

    /**
         * 负责人会话是否已经不存在。
         *
         * 判据统一走 [TeamPresence]：subagent 工具走 SubagentManager 激活（不进
         * AgentTaskRegistry），agent_workflow 走另一张表；两套都要认，否则长任务
         * （团队模式现在不设时间上限）会被误回收成「负责人不在」。
         *
         * 为什么不用「会话文件还在不在」：子会话的 jsonl 落盘后会一直留着，
         * 用它判断等于永远「还在」，回收就成了死代码。
         * 也不用「前台会话」：那是用户在看的那个，跟队友死活无关。
         *
         * 进程刚重启时台账是空的 —— 这时所有 in_progress 都会被判「人不在」，
         * 所以必须配合 claimedAt 超时（见 staleClaimants），刚认领的不碰。
         */
        private fun ownerSessionGone(ownerId: String): Boolean =
            TeamPresence.isGone(ownerId)
    
        private fun caller(): Caller = callerProvider()
        ?: throw TeamTaskError("拿不到当前会话，任务板不可用", com.mcp.core.team.TeamTaskErrorCode.UNAUTHORIZED)

    // ── team_task_create ───────────────────────────────────────

    fun createTool(): ToolDef = tool("team_task_create") {
        description = "在团队共享任务板上创建一条**无主**任务。适合：把一件要交给别人做的活先登记下来，" +
            "写清做完的标志（怎样算做完了）与它依赖的前置任务；同时声明你预计会改动的目录前缀（write_scopes），" +
            "别人也在改同一块时会收到冲突提示。创建后需要有人 claim 才会开工。"
        string("subject") {
            description = "一句话标题（短、能认出是哪件事）"
        }
        string("description") {
            description = "完整任务详情与「做完的标志」。队友看不到你的对话，这里要能独立读懂。"
        }
        // required 必须作为 array() 的**参数**传，写在 block 里会被当成嵌套对象的属性设置，
        // 数组本身仍是必填 —— 真机表现就是「只想 claim 却被要 blocked_by」。
        array(
            "blocked_by", com.mcp.toolbox.ParamType.STRING, required = false,
            description = "必须先完成的任务 id 列表（可选）。这些任务没完成前，本条抢不动。",
        )
        array(
            "write_scopes", com.mcp.toolbox.ParamType.STRING, required = false,
            description = "预计会改动的**工作区相对**路径前缀（如 src/main/java/com/mcp/agent）。" +
                "必须相对路径、不能含 ..；不打算改文件就省略。这是提示性声明，不是锁。",
        )
        string("priority") {
            description = "优先级：high / normal / low（可选，默认 normal）。" +
                "急的活标 high，它会排在看板最前面，别人优先领它。"
            required = false
            enumValues = listOf("high", "normal", "low")
        }
        string("risk_level") {
            description = "风险等级（薄控制平面用）：r0 低（纯查询 / 可逆小改动）、r1 普通（默认）、" +
                "r2 高风险（改多处、错误代价高、需要核验）、r3 不可逆或需责任归属（删除 / 发布 / 付款 / 对外写入等）。" +
                "默认（auto）R2 由另一个独立 Critic 评审、R3 由人在团队任务页审批；可用 review_mode 改。"
            required = false
            enumValues = listOf("r0", "r1", "r2", "r3")
        }
        string("review_mode") {
            description = "评审方式（可选，默认 auto）：auto 按风险（R2 独立 Critic、R3 人审）；" +
                "main 主控审核（团队根可以 approve/reject，但不能审自己认领/产出的）；" +
                "critic 独立 Critic 审核；human 只由人在团队任务页审核。" +
                "显式选 main/critic/human 时，低风险任务也会进评审。"
            required = false
            enumValues = listOf("auto", "main", "critic", "human")
        }
        handler { args ->
            // 调用者必须在**切线程之前**取：会话身份是 ThreadLocal，切到 IO 线程就读不到。
            val c = caller()
            withContext(Dispatchers.IO) {
                runCatching {
                    val task = TeamTaskStore.create(
                        ctx = c.ctx,
                        teamId = c.teamId,
                        subject = args.str("subject") ?: error("缺少 subject"),
                        description = args.str("description") ?: error("缺少 description"),
                        blockedBy = args.strList("blocked_by"),
                        writeScopes = args.strList("write_scopes"),
                        priority = args.str("priority")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: com.mcp.core.team.PRIORITY_NORMAL,
                        riskLevel = args.str("risk_level")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: com.mcp.core.team.TeamRisk.R1,
                        reviewMode = args.str("review_mode")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: com.mcp.core.team.TeamReviewMode.AUTO,
                        // 谁登记的这条任务：认领是之后的事，归属从这一刻就要有。
                        createdBy = c.callerId,
                        createdByName = c.nameOf(c.callerId),
                    )
                    val view = TeamTaskStore.view(c.ctx, c.teamId, task.id)
                    view?.let { render(it) } ?: render(TeamTaskView(task, ready = true, writeScopeWarnings = emptyList()))
                }.getOrElse { err(it) }
            }
        }
    }

    // ── team_task_list ─────────────────────────────────────────

    fun listTool(): ToolDef = tool("team_task_list") {
        description = "列出团队共享任务板上的任务（含状态、负责人、revision、前置、写范围冲突提示）。" +
            "**动手前先看一眼**：确认你要做的不是别人已经认领的活。"
        string("status") {
            description = "只看某个状态：pending / in_progress / in_review / completed（可选）"
            required = false
        }
        string("owner") {
            description = "只看某个负责人的任务（填负责人显示名或会话 id，可选）"
            required = false
        }
        boolean("ready_only") {
            description = "只看「现在就能抢」的任务（无主 + 前置都完成，可选）"
            required = false
        }
        integer("limit") {
            description = "最多返回多少条（默认 $LIST_DEFAULT_LIMIT，最大 $LIST_MAX_LIMIT）。" +
                "板子很大时先看最要紧的几条，别一次把全部塞进上下文。"
            required = false
        }
        handler { args ->
            val c = caller()
            withContext(Dispatchers.IO) {
                runCatching {
                    val status = args.str("status")?.trim()?.lowercase()
                    val owner = args.str("owner")?.trim()?.takeIf { it.isNotEmpty() }
                    val readyOnly = args.str("ready_only")?.toBooleanStrictOrNull() == true
                    val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: LIST_DEFAULT_LIMIT)
                        .coerceIn(1, LIST_MAX_LIMIT)
                    // 看板之前先扫一遍「占着活但人已经不在」的任务，顺手放回待认领。
                    //
                    // 为什么挂在这里而不是定时器：模型每次要看板必然经过这条路径，不需要额外保活；
                    // Android 上定时器被系统冻结是常态，靠它会让回收时灵时不灵。
                    // 判据「超时 + 负责人会话不存在」两个条件同时成立才回收，见 staleClaimants。
                    val reclaimed = runCatching {
                        TeamTaskStore.reclaimStale(
                            ctx = c.ctx,
                            teamId = c.teamId,
                            isOwnerGone = ::ownerSessionGone,
                        )
                    }.getOrDefault(emptyList())
                    if (reclaimed.isNotEmpty()) {
                        com.mcp.LogStore.i("TEAM", "回收卡死任务: " + reclaimed.joinToString(", "))
                    }
                    val matched = TeamTaskStore.views(c.ctx, c.teamId).filter { v ->
                        (status == null || v.task.status.wire == status) &&
                            (owner == null || v.task.ownerName == owner || v.task.ownerId == owner) &&
                            (!readyOnly || v.ready)
                    }
                    // 排序：能动手的排前面（可认领 > 进行中 > 待认领 > 已完成），再按 id。
                    // 「一眼看到该干什么」比「按创建顺序」有用；截断时被丢掉的也正好是最不急的。
                    // 排序：优先级先决定「该先干哪个」，再看能不能动手。
                    //  为什么优先级在前：原本只有“可认领”的排前面，结果一条 high 如果被前置阻住，
                    //  会排到一堆 low 后面 —— 那恰恰是最急的那条被埋了。人看板子也是先看急的。
                    val ordered = matched.sortedWith(
                        compareBy(
                            { priorityRank(it.task.priority) },
                            {
                                if (it.ready) 0
                                else if (it.task.status == com.mcp.core.team.TeamTaskStatus.IN_PROGRESS) 1
                                else if (it.task.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW) 1
                                else if (it.task.status == com.mcp.core.team.TeamTaskStatus.PENDING) 2
                                else 3
                            },
                            { it.task.id.removePrefix("task-").toIntOrNull() ?: Int.MAX_VALUE },
                        ),
                    )
                    val rows = ordered.take(limit)
                    buildJsonObject {
                        put("count", rows.size)
                        // 截断必须说出来：不说，模型会以为板子上真的只有这些。
                        if (matched.size > rows.size) {
                            put("truncated", true)
                            put("total", matched.size)
                            put("note", "还有 " + (matched.size - rows.size) + " 条未显示；用 status / owner / ready_only 缩小范围，或调大 limit")
                        }
                        putJsonArray("tasks") { rows.forEach { add(renderObj(it)) } }
                    }.toString()
                }.getOrElse { err(it) }
            }
        }
    }

    // ── team_task_get ──────────────────────────────────────────

    fun getTool(): ToolDef = tool("team_task_get") {
        description = "取一条任务的最新详情（含它当前的 revision —— 改它的时候要把这个 revision 带上）。"
        string("task_id") {
            description = "任务 id，如 task-1"
        }
        boolean("include_history") {
            description = "是否带旧版本产物快照（artifact_history，最多 5 份）；默认不带，免得一次拉太多。"
            required = false
        }
        handler { args ->
            val c = caller()
            withContext(Dispatchers.IO) {
                runCatching {
                    val id = args.str("task_id") ?: error("缺少 task_id")
                    val view = TeamTaskStore.view(c.ctx, c.teamId, id)
                        ?: throw TeamTaskError("任务 \"$id\" 不存在", com.mcp.core.team.TeamTaskErrorCode.TASK_NOT_FOUND)
                    val includeHistory = (args["include_history"] as? JsonPrimitive)?.content
                        ?.toBooleanStrictOrNull() == true
                    render(view, includeHistory = includeHistory)
                }.getOrElse { err(it) }
            }
        }
    }

    // ── team_task_update ───────────────────────────────────────

    fun updateTool(): ToolDef = tool("team_task_update") {
        description = "对一条任务做状态变更（compare-and-set：必须带上你看到的 revision）。" +
            "动作：claim 认领 / release 释放 / edit 改内容 / set_dependencies 改依赖 / " +
            "complete 交付 / approve 评审通过 / reject 评审驳回 / reopen 重开 / " +
            "rollback 回滚到历史产物版本 / reassign 改派（只有团队根能做）/ delete 删除。" +
            "典型流程：list → get 拿 revision → claim → 干活 → complete。" +
            "**complete 带 artifact 产物 / evidence 证据 / confidence 0–1**；R2/R3 必填，且只会进入 in_review。" +
            "**auto R2 / critic 任务进入评审时，系统会自动派只读 Critic（plan）**；只有返回里说自动派失败才需主控手动补派。" +
            "**approve / reject 用于主控审 review_mode=main 的任务**；独立 Critic 用 team_review_verdict 提交裁决" +
            "（不能是负责人 / 产物作者 / 团队根）。" +
            "reject 必须带结构化 fields：reason / severity / suggested_fix / required_evidence；" +
            "R3 默认只能在团队任务页由人审批（显式选 review_mode=main/critic 除外）。"
        string("task_id") {
            description = "任务 id"
        }
        integer("expected_revision") {
            description = "你看到的版本号。与当前不一致会被拒（说明别人改过了），重新读一次再来。"
        }
        string("action") {
            description = "claim / release / edit / set_dependencies / complete / approve / reject / " +
                "rollback / reopen / reassign / delete / progress"
        }
        string("subject") {
            description = "edit 用的新标题（可选）"
            required = false
        }
        string("description") {
            description = "edit 用的新详情（可选）"
            required = false
        }
        array(
            "blocked_by", com.mcp.toolbox.ParamType.STRING, required = false,
            description = "set_dependencies 用的完整前置列表（可选）",
        )
        array(
            "write_scopes", com.mcp.toolbox.ParamType.STRING, required = false,
            description = "edit 用的新写范围（可选；传空数组表示清空）",
        )
        string("priority") {
            description = "edit 用：新的优先级（high / normal / low，可选）"
            required = false
            enumValues = listOf("high", "normal", "low")
        }
        string("progress") {
            description = "progress 动作用：一句人话说明你进行到哪一步（可选）。" +
                "主控和用户靠它知道你没卡住，所以长任务干到一半时报一句，别一句不说。"
            required = false
        }
        string("owner") {
            description = "reassign 用：改成谁负责（填会话 id 或显示名；留空表示收回成无主）"
            required = false
        }
        string("artifact") {
            description = "complete 用：交付产物（做了什么 / 改了哪些文件 / 最终内容摘要）。R2/R3 必填。"
            required = false
        }
        string("evidence") {
            description = "complete 用：交付证据（跑过的测试 / 命令与输出 / 文件:行号）。R2/R3 必填。"
            required = false
        }
        number("confidence") {
            description = "complete 用：0–1 的交付置信度（Worker 自评）。R2/R3 必填。"
            required = false
        }
        string("reason") {
            description = "approve / reject 用：裁决理由（通过也要写依据；驳回落这里说明哪里不行）。"
            required = false
        }
        string("severity") {
            description = "reject 用：严重度 blocker / major / minor。"
            required = false
            enumValues = listOf("blocker", "major", "minor")
        }
        string("suggested_fix") {
            description = "reject 用：可执行的修改建议（不能只说不合格）。"
            required = false
        }
        array(
            "required_evidence", com.mcp.toolbox.ParamType.STRING, required = false,
            description = "reject 用：需要补什么证据才能通过（每条一句，至少一条）。",
        )
        integer("artifact_version") {
            description = "rollback 用：要回滚到的历史产物版本号（从 team_task_get(include_history=true) 看）。" +
                "回滚保留当前版本到历史，生成新版本号，并按当前 review_mode 重新提交评审。"
            required = false
        }
        handler { args ->
            // 调用者必须在**切线程之前**取：会话身份是 ThreadLocal，切到 IO 线程就读不到。
            val c = caller()
            withContext(Dispatchers.IO) {
                runCatching {
                    val id = args.str("task_id") ?: error("缺少 task_id")
                    val revision = args["expected_revision"]?.jsonPrimitive?.intOrNull
                        ?: error("缺少 expected_revision")
                    val action = args.str("action") ?: error("缺少 action")
                    val rawOwner = args.str("owner")?.trim()?.takeIf { it.isNotEmpty() }
                    val rawProgress = args.str("progress")?.trim()?.takeIf { it.isNotEmpty() }
                    val artifactVersion = (args["artifact_version"] as? JsonPrimitive)?.content?.toIntOrNull()
                    val rawConfidence = args["confidence"]
                    val confidence = if (rawConfidence == null) null else {
                        (rawConfidence as? JsonPrimitive)?.content?.toDoubleOrNull()
                            ?: error("confidence 必须是 0–1 之间的数字")
                    }
                    val next = TeamTaskStore.update(
                        ctx = c.ctx,
                        teamId = c.teamId,
                        callerId = c.callerId,
                        isLead = c.isLead,
                        taskId = id,
                        expectedRevision = revision,
                        action = action,
                        ownerNameOf = c.nameOf,
                        newSubject = args.str("subject"),
                        newDescription = args.str("description"),
                        newBlockedBy = if (args.containsKey("blocked_by")) args.strList("blocked_by") else null,
                        newWriteScopes = if (args.containsKey("write_scopes")) args.strList("write_scopes") else null,
                        newOwnerId = rawOwner,
                        newProgress = rawProgress,
                        newPriority = args.str("priority")?.trim()?.takeIf { it.isNotEmpty() },
                        newArtifact = args.str("artifact"),
                        newEvidence = args.str("evidence"),
                        newConfidence = confidence,
                        newReason = args.str("reason"),
                        newSeverity = args.str("severity"),
                        newSuggestedFix = args.str("suggested_fix"),
                        newRequiredEvidence = if (args.containsKey("required_evidence")) {
                            args.strList("required_evidence")
                        } else {
                            null
                        },
                        newArtifactVersion = artifactVersion,
                        reviewerIndependentOf = c.reviewerIndependentOf,
                        reviewerReadOnly = c.isReadOnlyReviewer,
                    )
                    val view = TeamTaskStore.view(c.ctx, c.teamId, next.id)
                        ?: TeamTaskView(next, ready = false, writeScopeWarnings = emptyList())
                    val dependents = runCatching {
                        TeamTaskStore.load(c.ctx, c.teamId).filter {
                            it.id != next.id &&
                                it.status != com.mcp.core.team.TeamTaskStatus.DELETED &&
                                next.id in it.blockedBy
                        }
                    }.getOrDefault(emptyList())
                    val autoCritic = runCatching {
                        autoDispatchReview(c, action, next)
                    }.getOrElse {
                        "自动派评审失败：" + (it.message ?: "未知错误") +
                            "；请主控用 subagent(mode=\"plan\") 启动另一名独立的 Critic（plan 只读），" +
                            "并用 team_review_verdict 裁决。"
                    }
                    val hint = listOfNotNull(coordinationHint(action, next, dependents), autoCritic)
                        .joinToString("\n")
                        .takeIf { it.isNotBlank() }
                    if (hint != null) renderObj(view, hint).toString() else render(view)
                }.getOrElse { err(it) }
            }
        }
    }

    // ── team_review_verdict ────────────────────────────────────

    /**
     * 独立评审专用裁决入口。
     *
     * 为什么单开一个工具：审核者应该用 `subagent(mode="plan")` 启动 —— **只读**，
     * 工具面里根本没有 write_file / team_task_update。但 plan 模式又要把
     * `team_task_update` 剔掉（它会改任务状态），于是审核者没有合法途径交裁决。
     * 这个工具只做「评审通过 / 驳回」，不属于写文件，plan 模式保留它；
     * 任务状态机的授权（独立评审、非负责人、非团队根、R3 人审）仍在 TeamTaskBoard 里。
     */
    fun reviewVerdictTool(): ToolDef = tool("team_review_verdict") {
        description = "独立评审专用：提交 approve / reject 裁决（计划模式可用）。" +
            "评审者由系统自动派（只读 plan，看不到写文件工具），主控也可手动补派；" +
            "非只读（非 plan）调用会被状态机硬拒；不能是负责人 / 产物作者 / 团队根；R3 默认只能人审。" +
            "通过要写 reason；驳回必须带 reason / severity（blocker/major/minor）/ " +
            "suggested_fix / required_evidence（至少一条）。" +
            "普通任务修改仍用 team_task_update；主控审 review_mode=main 的任务也用 team_task_update。"
        string("task_id") {
            description = "要评审的任务 id"
        }
        integer("expected_revision") {
            description = "你看到的任务 revision（团队任务板是 compare-and-set）"
        }
        string("verdict") {
            description = "approve（通过）或 reject（驳回）"
            enumValues = listOf("approve", "reject")
        }
        string("reason") {
            description = "裁决理由（通过也要写依据；驳回说明哪里不行）"
            required = false
        }
        string("severity") {
            description = "reject 用：blocker / major / minor"
            required = false
            enumValues = listOf("blocker", "major", "minor")
        }
        string("suggested_fix") {
            description = "reject 用：可执行的修改建议（不能只说不合格）"
            required = false
        }
        array(
            "required_evidence", com.mcp.toolbox.ParamType.STRING, required = false,
            description = "reject 用：需要补什么证据才能通过（至少一条）",
        )
        handler { args ->
            val c = caller()
            withContext(Dispatchers.IO) {
                runCatching {
                    val id = args.str("task_id") ?: error("缺少 task_id")
                    val revision = (args["expected_revision"] as? JsonPrimitive)?.content?.toIntOrNull()
                        ?: error("缺少 expected_revision")
                    val verdict = args.str("verdict")?.trim()?.lowercase()
                        ?: error("缺少 verdict")
                    val action = when (verdict) {
                        "approve", "approved" -> "approve"
                        "reject", "rejected" -> "reject"
                        else -> error("verdict 只接受 approve / reject，收到：$verdict")
                    }
                    val next = TeamTaskStore.update(
                        ctx = c.ctx,
                        teamId = c.teamId,
                        callerId = c.callerId,
                        isLead = c.isLead,
                        taskId = id,
                        expectedRevision = revision,
                        action = action,
                        ownerNameOf = c.nameOf,
                        newReason = args.str("reason"),
                        newSeverity = args.str("severity"),
                        newSuggestedFix = args.str("suggested_fix"),
                        newRequiredEvidence = if (args.containsKey("required_evidence")) {
                            args.strList("required_evidence")
                        } else {
                            null
                        },
                        reviewerIndependentOf = c.reviewerIndependentOf,
                        reviewerReadOnly = c.isReadOnlyReviewer,
                    )
                    val view = TeamTaskStore.view(c.ctx, c.teamId, next.id)
                        ?: TeamTaskView(next, ready = false, writeScopeWarnings = emptyList())
                    coordinationHint(action, next, emptyList())?.let {
                        renderObj(view, hint = it).toString()
                    } ?: render(view)
                }.getOrElse { err(it) }
            }
        }
    }

    // ── 渲染 ───────────────────────────────────────────────────

    private fun render(view: TeamTaskView, includeHistory: Boolean = false): String =
        renderObj(view, includeHistory = includeHistory).toString()

    /**
     * 把「该说一句了」贴在任务操作结果里。
     *
     * 只靠提示词，模型经常忘了主动沟通（用户实际反馈：各干各的）。任务板状态变了的时候
     * 给一条可执行的一句话提醒，比在系统提示里写三遍有效。
     */
    private fun coordinationHint(
        action: String,
        t: com.mcp.core.team.TeamTask,
        dependents: List<com.mcp.core.team.TeamTask> = emptyList(),
    ): String? = when (action) {
        "claim" -> "用 team_say 给全队报备一句：我认领了 ${t.id}（${t.subject}）" +
            (if (t.writeScopes.isNotEmpty()) "，写范围 ${t.writeScopes.joinToString("、")}" else "") +
            "；有重叠或依赖的队友直接找我。"
        "complete" -> if (t.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW) {
            "已提交评审（review_mode=${t.reviewMode}）。用 team_say 通知全队：${t.id} 已交付待审，" +
                "产物与证据在任务板上。" + dependentHint(dependents)
        } else {
            "已交付。用 team_say 交接给依赖它的队友（产物与证据在任务板上）。" +
                dependentHint(dependents)
        }
        "reject" -> "已驳回。用 team_say 告知负责人 / 依赖方：${t.id} 需要按评审意见返工。"
        "approve" -> "已通过。用 team_say 告知依赖方：${t.id} 已通过，可以继续。" +
            dependentHint(dependents)
        "rollback" -> "已回滚到历史产物（当前版本 ${t.artifactVersion}）；" +
            (if (t.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW) "已按当前 review_mode 重新提交评审。"
            else "任务已按回滚产物标记完成。") + dependentHint(dependents)
        "progress" -> "进展已记录。关键节点用 team_say 同步给队友，别只写在板子上。"
        else -> null
    }

    /**
     * 任务进入 `in_review` 且应当由 Critic 审时，系统**自动**派一个只读
     * `plan` 子 Agent，省掉主控手动另派的一轮。
     *
     * - 只在 `action == complete` 且状态进入 `in_review` 时触发；
     * - `auto R2` 与 `review_mode=critic` 才自动派；`main`/`human` 不派；
     * - Critic 的 parent 固定是团队根（主控），所以它和 Worker 是兄弟分支，满足独立性；
     * - spawn 失败不阻塞任务交付：把失败原因写进 coordination_hint，主控可手动补派。
     */
    private suspend fun autoDispatchReview(
        c: Caller,
        action: String,
        t: com.mcp.core.team.TeamTask,
    ): String? {
        if (action != "complete" && action != "rollback") return null
        if (t.status != com.mcp.core.team.TeamTaskStatus.IN_REVIEW) return null
        if (!com.mcp.core.team.TeamReviewMode.autoCriticRequired(t.riskLevel, t.reviewMode)) return null

        val cwd = runCatching {
            val backend = com.mcp.deepseek.AuthPrefs(c.ctx).getBackend()
            com.mcp.data.LocalStore.ensureSessionWorkspace(
                c.ctx,
                com.mcp.data.LocalStore.backendTag(backend),
                c.teamId,
            ).absolutePath
        }.getOrNull() ?: throw IllegalStateException("拿不到主控工作目录")

        val label = "评审 ${t.id}"
        val started = SubagentToolBinding.require().startActivation(
            SubagentActivationSpec(
                provider = "spawn",
                label = label,
                request = SubagentStartRequest(
                    cwd = cwd,
                    label = label,
                    prompt = autoReviewPrompt(t),
                    parentSessionId = c.teamId,
                    // 主控是团队根：Critic 作为它的子会话（与 Worker 兄弟分支），
                    // 不是产出者的子会话，reviewerIndependentOf 才会放行。
                    parentDepth = 0,
                    planOnly = true,
                ),
                delivery = SubagentDelivery.PARENT,
            ),
            maxDepth = SubagentToolBinding.maxDepth(),
        )
        return "已自动派只读评审者 ${started.activation.childId}（mode=plan）审 ${t.id}；不用再手动另派 Critic。"
    }

    /** 自动派出的评审者任务正文（自包含：它看不到 Worker 的对话）。 */
    private fun autoReviewPrompt(t: com.mcp.core.team.TeamTask): String = buildString {
        append("你是团队任务的**独立评审**（系统自动派出，只读 plan 模式，不能改文件）。\n")
        append("任务：").append(t.id).append(" — ").append(t.subject).append("（当前第 ").append(t.revision).append(" 版）\n\n")
        append("步骤：\n")
        append("1. 调 team_task_get(task_id=\"").append(t.id).append("\")，读 artifact / evidence / confidence / risk_level / review_mode。\n")
        append("2. 用只读工具核验证据（read_file / grep 等）。不要修改任何文件，不要运行会落盘的命令，不要 claim 任务。\n")
        append("3. 调 team_review_verdict(task_id=\"").append(t.id)
            .append("\", expected_revision=<team_task_get 的最新 revision>, verdict=\"approve\"|\"reject\", ...)。\n")
        append("   - 通过：verdict=\"approve\" + reason。\n")
        append("   - 驳回：verdict=\"reject\" + reason + severity（blocker/major/minor）+ suggested_fix + required_evidence（至少一条）。\n")
        append("4. 交卷正文简要说明裁决与依据。\n")
    }

    /** 下游任务清单：完成后点名交接给谁，别让依赖方自己去猜。 */
    private fun dependentHint(dependents: List<com.mcp.core.team.TeamTask>): String {
        if (dependents.isEmpty()) return ""
        val who = dependents.take(5).joinToString("、") { d ->
            d.id + "（" + (d.ownerName ?: d.ownerId?.take(8) ?: "待认领") + "）"
        }
        return " 依赖它的下游：$who —— 用 send_message 点名交接，或 team_say 提醒。"
    }

    /** 优先级排序权重：high 最前（数字最小）。 */
    private fun priorityRank(p: String): Int = when (p) {
        com.mcp.core.team.PRIORITY_HIGH -> 0
        com.mcp.core.team.PRIORITY_LOW -> 2
        else -> 1
    }

    private fun renderObj(
        view: TeamTaskView,
        hint: String? = null,
        includeHistory: Boolean = false,
    ): JsonObject {
        val t = view.task
        return buildJsonObject {
            put("id", t.id)
            put("revision", t.revision)
            put("subject", t.subject)
            put("description", t.description)
            put("status", t.status.wire)
            put("risk_level", t.riskLevel)
            put("review_mode", t.reviewMode)
            put("review_status", t.reviewStatus)
            put("review_required", t.needsReview)
            t.ownerId?.let { put("owner_id", it) }
            t.ownerName?.let { put("owner", it) }
            // 创建者：无主任务也要能看出是谁登记的，否则「这活是谁派的」只能靠猜。
            t.createdBy?.let { put("created_by", it) }
            t.createdByName?.let { put("created_by_name", it) }
            put("ready", view.ready)
            putJsonArray("blocked_by") { t.blockedBy.forEach { add(it) } }
            putJsonArray("write_scopes") { t.writeScopes.forEach { add(it) } }
            // 进展：模型看板时要能看到“它做到哪一步”，不然只能看到一个干巴巴的 in_progress。
            t.progress?.takeIf { it.isNotBlank() }?.let { put("progress", it) }
            // 优先级：normal 不占字段（默认值，模型看不看都一样）。
            if (t.priority != com.mcp.core.team.PRIORITY_NORMAL) put("priority", t.priority)
            // 交付物与证据：评审者（独立 Critic）只看这些，不看 Worker 的对话。
            t.artifact?.let { put("artifact", it) }
            t.evidence?.let { put("evidence", it) }
            t.confidence?.let { put("confidence", it) }
            if (t.artifactVersion > 0) put("artifact_version", t.artifactVersion)
            t.artifactAuthorId?.let { put("artifact_author_id", it) }
            t.artifactAuthorName?.let { put("artifact_author_name", it) }
            if (t.artifactHistory.isNotEmpty()) {
                put("artifact_history_count", t.artifactHistory.size)
                if (includeHistory) {
                    putJsonArray("artifact_history") {
                        t.artifactHistory.forEach { v ->
                            add(
                                buildJsonObject {
                                    put("version", v.version)
                                    put("artifact", v.artifact)
                                    v.evidence?.let { put("evidence", it) }
                                    v.confidence?.let { put("confidence", it) }
                                    v.authorId?.let { put("author_id", it) }
                                    v.authorName?.let { put("author_name", it) }
                                    put("submitted_at", v.submittedAt)
                                },
                            )
                        }
                    }
                }
            }
            t.review?.let { review ->
                putJsonObject("review") {
                    put("verdict", review.verdict)
                    put("reason", review.reason)
                    review.severity?.let { put("severity", it) }
                    review.suggestedFix?.let { put("suggested_fix", it) }
                    if (review.requiredEvidence.isNotEmpty()) {
                        putJsonArray("required_evidence") { review.requiredEvidence.forEach { add(it) } }
                    }
                    put("reviewer_id", review.reviewerId)
                    review.reviewerName?.let { put("reviewer", it) }
                    put("artifact_version", review.artifactVersion)
                    put("reviewed_at", review.reviewedAt)
                    put("human", review.human)
                }
            }
            // verified 已下线：completed 就是终态，不再有「待验收 / 已验收」之分。
            if (view.writeScopeWarnings.isNotEmpty()) {
                putJsonArray("write_scope_warnings") { view.writeScopeWarnings.forEach { add(it) } }
            }
            hint?.takeIf { it.isNotBlank() }?.let { put("coordination_hint", it) }
        }
    }

    private fun err(t: Throwable): String {
        val code = (t as? TeamTaskError)?.code?.wire
        return buildJsonObject {
            put("error", t.message ?: (t::class.simpleName ?: "任务板操作失败"))
            if (code != null) put("code", code)
        }.toString()
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }

    private fun JsonObject.strList(key: String): List<String> {
        val arr = this[key] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }
}
