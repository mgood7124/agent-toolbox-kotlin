package com.mcp

import android.content.Context
import com.mcp.core.team.TeamEvent
import com.mcp.core.team.TeamEvents
import com.mcp.core.team.TeamTask
import com.mcp.core.team.TeamTaskBoard
import com.mcp.core.team.TeamTaskError
import com.mcp.core.team.TeamTaskErrorCode
import com.mcp.serialization.McpJson
import java.io.File

/**
 * 团队共享任务板的**持久化**（一个团队一个文件）。
 *
 * 存储形态刻意做成「一个团队一份 JSON」，而不是官方那套「事件写进 Lead 会话日志」：
 * 本仓的会话日志是聊天转录格式，把任务快照混进去会让历史重放、压缩、
 * 分支这些逻辑都多一条不认识的记录类型。任务板是**独立状态**，独立存更干净。
 *
 * 并发：所有写都在 [lock] 里做「读-改-写」，因此两个子 Agent 同时抢任务时
 * 不会互相覆盖（revision 的 compare-and-set 才有意义）。
 */
object TeamTaskStore {

    private val lock = Any()

    /** 保留多少条墓碑才开始物理清理：删完马上还想查得到，所以留足余量。 */
    private const val TOMBSTONE_KEEP = 50

    /** 认领多久算「卡死」：默认 30 分钟。短了会误杀跑长任务的队友，长了板子上一直挂着尸体。 */
    private const val STALE_CLAIM_MILLIS = 30L * 60 * 1000

    private fun file(ctx: Context, teamId: String): File {
        val safe = teamId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(ctx.filesDir, "team_tasks_$safe.json")
    }

    /** 审计事件文件：追加式 JSONL，一份团队一份（与快照分开，读快照不解析日志）。 */
    private fun eventsFile(ctx: Context, teamId: String): File {
        val safe = teamId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(ctx.filesDir, "team_events_$safe.jsonl")
    }

    /** 事件文件超过这个大小就裁到最近 [EVENT_KEEP] 条，避免长期使用无限膨胀。 */
    private const val EVENT_KEEP = 500
    private const val EVENT_FILE_MAX_BYTES = 512 * 1024

    private fun appendEvents(ctx: Context, teamId: String, events: List<TeamEvent>) {
        if (events.isEmpty()) return
        runCatching {
            val f = eventsFile(ctx, teamId)
            f.appendText(events.joinToString("") { McpJson.encodeToString(it) + "\n" })
            if (f.length() > EVENT_FILE_MAX_BYTES) {
                val lines = f.readLines()
                if (lines.size > EVENT_KEEP) {
                    com.mcp.data.writeTextAtomically(
                        f,
                        lines.takeLast(EVENT_KEEP).joinToString("\n", postfix = "\n"),
                    )
                }
            }
        }.onFailure { e ->
            // 事件日志失败不阻断主流程，但必须留痕（否则指标 / 审计会无声缺失）。
            com.mcp.LogStore.w("TEAM", "事件日志写入失败 teamId=" + teamId + " err=" + e.message)
        }
    }

    /** 读该团队的事件日志（按追加顺序；坏文件按空处理并留痕，不拖垮任务板）。 */
    fun events(ctx: Context, teamId: String): List<TeamEvent> {
        val f = eventsFile(ctx, teamId)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { line ->
                line.takeIf { it.isNotBlank() }?.let { McpJson.decodeFromString<TeamEvent>(it) }
            }
        }.getOrElse { e ->
            com.mcp.LogStore.w("TEAM", "事件日志读取失败，按空处理 teamId=" + teamId + " err=" + e.message)
            emptyList()
        }
    }

    /**
     * 读全部任务（含墓碑）。
     *
     * 读失败仍兜成空板（不能因为一份坏文件把整个功能打死），但**必须留痕**：
     * 原先静默返回空列表，于是「文件损坏」在界面上表现为「任务全没了」，
     * 日志里一条线索都没有 —— 排查时完全不知道发生过什么。
     */
    fun load(ctx: Context, teamId: String): MutableList<TeamTask> {
        val f = file(ctx, teamId)
        if (!f.exists()) return mutableListOf()
        return runCatching {
            McpJson.decodeFromString<List<TeamTask>>(f.readText()).toMutableList()
        }.getOrElse { e ->
            com.mcp.LogStore.w(
                "TEAM",
                "任务板读取失败，按空板处理 teamId=" + teamId +
                    " size=" + f.length() + " err=" + e.message,
            )
            mutableListOf()
        }
    }

    /**
     * 落盘。用**原子写**（同目录临时文件 + rename）。
     *
     * 原来直接 writeText：它是「先截断再写」，写到一半进程被杀就只剩半截文件，
     * 而读的一方会把坏文件兜成空板 —— 一块几十条任务的板子就这么无声消失了。
     * 团队任务是子 Agent 干活时的协作状态，丢了它比丢一条聊天记录更难恢复。
     */
    private fun save(ctx: Context, teamId: String, tasks: List<TeamTask>) {
        val ok = com.mcp.data.writeTextAtomically(
            file(ctx, teamId),
            McpJson.encodeToString(pruneTombstones(tasks)),
        )
        if (!ok) com.mcp.LogStore.w("TEAM", "任务板落盘失败 teamId=" + teamId + " count=" + tasks.size)
    }

    /**
     * 物理清掉一部分「已删除」的墓碑。
     *
     * 为什么需要：删除只是打 deleted 标记（依赖链要能解析历史），于是一个用久了的板子
     * 会攒下大量谁也不再看的墓碑 —— 文件越来越大，每次读盘都要解析它们。
     *
     * 清理规则（都是保守的）：
     *  - 还被别的活任务依赖的墓碑**不能删**，否则那条依赖会指向不存在的 id（图校验会拒）；
     *  - 超过 [TOMBSTONE_KEEP] 条时才动手，一次只删最老的那些，留出余量；
     *  - 只删先创建的（列表前部），新删的留在文件里，便于刚删完还能查到。
     *
     * 返回清理后的列表；不需要清理时原样返回。
     */
    private fun pruneTombstones(tasks: List<TeamTask>): List<TeamTask> {
        val tombstones = tasks.filter { it.status == com.mcp.core.team.TeamTaskStatus.DELETED }
        if (tombstones.size <= TOMBSTONE_KEEP) return tasks
        // 仍被活任务依赖的墓碑：一律保留。
        val stillReferenced = tasks
            .filter { it.status != com.mcp.core.team.TeamTaskStatus.DELETED }
            .flatMap { it.blockedBy }
            .toSet()
        val removable = tombstones.filter { it.id !in stillReferenced }
        val excess = tombstones.size - TOMBSTONE_KEEP
        if (excess <= 0) return tasks
        val dropIds = removable.take(excess).map { it.id }.toSet()
        if (dropIds.isEmpty()) return tasks
        return tasks.filter { it.id !in dropIds }
    }

/**
         * 把「占着活但人已经不在了」的任务释放回待认领。
         *
         * 判据由 [com.mcp.core.team.TeamTaskBoard.staleClaimants] 给（超时 + 负责人会话不存在），
         * 这里只负责执行释放 —— 每条都走 update（compare-and-set），不绕过版本校验。
         *
         * 为什么挂在 list 路径上而不是定时器：模型每次看板必然经过这里，不需要额外保活；
         * 定时器在 Android 上被系统冻结是常态，靠它反而会让回收时灵时不灵。
         *
         * @param isOwnerGone 判断负责人会话是否已不存在。
         * @return 实际释放的任务 id（空 = 没有需要回收的）。
         */
        fun reclaimStale(
            ctx: Context,
            teamId: String,
            nowMillis: Long = System.currentTimeMillis(),
            staleMillis: Long = STALE_CLAIM_MILLIS,
            isOwnerGone: (String) -> Boolean,
        ): List<String> {
            val stale = com.mcp.core.team.TeamTaskBoard.staleClaimants(
                tasks = load(ctx, teamId),
                nowMillis = nowMillis,
                staleMillis = staleMillis,
                isOwnerGone = isOwnerGone,
            )
            val released = ArrayList<String>()
            for (id in stale) {
                val snapshot = load(ctx, teamId).firstOrNull { it.id == id } ?: continue
                val ok = runCatching {
                    update(
                        ctx = ctx,
                        teamId = teamId,
                        // 代它释放：权限按「本人」算（它就是 current.ownerId），不需要借根会话身份。
                        callerId = snapshot.ownerId ?: continue,
                        isLead = false,
                        taskId = id,
                        expectedRevision = snapshot.revision,
                        action = "release",
                    )
                }.isSuccess
                if (ok) released.add(id)
            }
            return released
        }

/**
         * 会话被删掉时，把「以它为根的团队板」一并清掉。
         *
         * 为什么必须做：团队任务的归属是**根会话 id**，板子文件就叫 `team_tasks_<会话id>.json`。
         * 删掉会话后那个文件没人再认领 —— 模型侧永远拿不到它（根会话没了，没人能从它往上追），
         * 界面只能靠「最近改过的板子」这种兜底把它翻出来，看着像幽灵数据。
         *
         * 两个刻意的边界：
         *  1. **只清「以它自己为根」的板子**：子 Agent 会话被删时，teamRootOf 会追到主会话，
         *     那块板子是主会话的活，不能连坐删掉。
         *  2. 走文件删除，不走「标记 deleted」：会话都没了，没有人需要看到这些墓碑。
         *
         * @return 删掉的板子文件数（仅用于日志）。
         */
        fun clearBoardOf(ctx: Context, rootSessionId: String): Int {
            if (rootSessionId.isBlank()) return 0
            val ok = runCatching {
                val boardDeleted = file(ctx, rootSessionId).delete()
                // 事件日志是同一块团队的审计数据，板子没了它也无人再读。
                eventsFile(ctx, rootSessionId).delete()
                boardDeleted
            }.getOrDefault(false)
            if (ok) com.mcp.LogStore.i("TEAM", "会话已删除，一并清掉它的团队板 root=" + rootSessionId)
            return if (ok) 1 else 0
        }

    /**
     * 新建任务（读-改-写全程持锁）。
     *
     * @return 新任务快照。
     */
    fun create(
        ctx: Context,
        teamId: String,
        subject: String,
        description: String,
        blockedBy: List<String> = emptyList(),
        writeScopes: List<String> = emptyList(),
        priority: String = com.mcp.core.team.PRIORITY_NORMAL,
        riskLevel: String = com.mcp.core.team.TeamRisk.R1,
        reviewMode: String = com.mcp.core.team.TeamReviewMode.AUTO,
        /** 创建者会话 id（主人是哪条会话）与它的显示名。 */
        createdBy: String? = null,
        createdByName: String? = null,
    ): TeamTask = synchronized(lock) {
        val tasks = load(ctx, teamId)
        val task = TeamTaskBoard.create(
            tasks = tasks,
            subject = subject,
            description = description,
            blockedBy = blockedBy,
            writeScopes = writeScopes,
            priority = priority,
            riskLevel = riskLevel,
            reviewMode = reviewMode,
            createdBy = createdBy, createdByName = createdByName,
        )
        tasks.add(task)
        save(ctx, teamId, tasks)
        appendEvents(ctx, teamId, TeamEvents.created(task, createdBy ?: "system", task.updatedAt))
        task
    }

    /**
     * 对某一任务做状态迁移（读-改-写全程持锁）。
     *
     * @return 迁移后的新快照。
     */
    @Suppress("LongParameterList")
    fun update(
        ctx: Context,
        teamId: String,
        callerId: String,
        isLead: Boolean,
        taskId: String,
        expectedRevision: Int,
        action: String,
        ownerNameOf: (String) -> String? = { null },
        newSubject: String? = null,
        newDescription: String? = null,
        newBlockedBy: List<String>? = null,
        newWriteScopes: List<String>? = null,
        newOwnerId: String? = null,
        newProgress: String? = null,
        newPriority: String? = null,
        /** 人审标记：只有团队任务页传 true；模型工具永远不传。 */
        human: Boolean = false,
        newArtifact: String? = null,
        newEvidence: String? = null,
        newConfidence: Double? = null,
        newReason: String? = null,
        newSeverity: String? = null,
        newSuggestedFix: String? = null,
        newRequiredEvidence: List<String>? = null,
        newArtifactVersion: Int? = null,
        reviewerReadOnly: Boolean = false,
        reviewerIndependentOf: (String) -> Boolean = { true },
    ): TeamTask = synchronized(lock) {
        val parsed = com.mcp.core.team.TeamTaskAction.fromWire(action)
            ?: throw TeamTaskError(
                "未知动作 \"$action\"（可选：claim / release / edit / set_dependencies / complete / " +
                    "approve / reject / reopen / reassign / delete / progress）",
                TeamTaskErrorCode.INVALID_ARGUMENT,
            )
        val tasks = load(ctx, teamId)
        val before = tasks.firstOrNull { it.id == taskId }
        val next = TeamTaskBoard.update(
            tasks = tasks,
            callerId = callerId,
            isLead = isLead,
            taskId = taskId,
            expectedRevision = expectedRevision,
            action = parsed,
            ownerNameOf = ownerNameOf,
            newSubject = newSubject,
            newDescription = newDescription,
            newBlockedBy = newBlockedBy,
            newWriteScopes = newWriteScopes,
            newOwnerId = newOwnerId,
            newProgress = newProgress,
            newPriority = newPriority,
            human = human,
            newArtifact = newArtifact,
            newEvidence = newEvidence,
            newConfidence = newConfidence,
            newReason = newReason,
            newSeverity = newSeverity,
            newSuggestedFix = newSuggestedFix,
            newRequiredEvidence = newRequiredEvidence,
            newArtifactVersion = newArtifactVersion,
            reviewerReadOnly = reviewerReadOnly,
            reviewerIndependentOf = reviewerIndependentOf,
        )
        val idx = tasks.indexOfFirst { it.id == next.id }
        if (idx >= 0) tasks[idx] = next else tasks.add(next)
        save(ctx, teamId, tasks)
        if (before != null) {
            appendEvents(
                ctx,
                teamId,
                TeamEvents.updated(before, next, parsed, callerId, human, next.updatedAt),
            )
        }
        next
    }

/**
         * 把一个负责人名下所有 in_progress 的任务释放回待认领（无主）。
         *
         * 为什么要这个：任务板没有「失败」态。子 Agent 超时/异常/被中断时人已经不在了，
         * 它认领的任务会永远卡在 in_progress —— 板子上显示一个不在的队友在干活，
         * 别人也没法接手（claim 会以 ALREADY_CLAIMED 拒掉）。
         *
         * 走 compare-and-set：每个任务都带当前 revision 释放，不绕过版本校验。
         * 单个失败不影响其余（一个任务刚被别人改过，就跳过它继续处理下一个）。
         *
         * @return 实际释放的任务 id 列表（空 = 该负责人名下没有进行中的任务）。
         */
        fun releaseAllOf(ctx: android.content.Context, teamId: String, ownerId: String): List<String> {
            if (ownerId.isBlank()) return emptyList()
            val released = ArrayList<String>()
            // 一次读完再逐个释放：每个 update 内部都会重新读改写，所以不能在同一个快照里批量改。
            val snapshot = load(ctx, teamId).filter {
                it.ownerId == ownerId && it.status == com.mcp.core.team.TeamTaskStatus.IN_PROGRESS
            }
            for (task in snapshot) {
                val ok = runCatching {
                    update(
                        ctx = ctx,
                        teamId = teamId,
                        callerId = ownerId,
                        // 结算路径代它释放：权限按「本人」算，不需要借根会话的身份。
                        isLead = false,
                        taskId = task.id,
                        expectedRevision = task.revision,
                        action = "release",
                    )
                }.isSuccess
                if (ok) released.add(task.id)
            }
            return released
        }

    /** 未删除任务的视图列表（按 id 的数字序稳定排列）。 */
    fun views(ctx: Context, teamId: String): List<com.mcp.core.team.TeamTaskView> {
        val tasks = load(ctx, teamId)
        return tasks
            .filter { it.status != com.mcp.core.team.TeamTaskStatus.DELETED }
            .sortedBy { it.id.removePrefix("task-").toIntOrNull() ?: Int.MAX_VALUE }
            .map { TeamTaskBoard.view(tasks, it) }
    }

    /** 取单条视图（含墓碑；找不到返回 null）。 */
    fun view(ctx: Context, teamId: String, taskId: String): com.mcp.core.team.TeamTaskView? {
        val tasks = load(ctx, teamId)
        val task = tasks.firstOrNull { it.id == taskId } ?: return null
        return TeamTaskBoard.view(tasks, task)
    }
}
