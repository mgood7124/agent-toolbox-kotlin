package com.mcp

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.mcp.core.team.TeamTaskStatus
import com.mcp.core.team.TeamTaskView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 团队共享任务板（从待办页顶栏的团队按钮进入）。
 *
 * **只读查看 + 手动删除 + 人审入口**，不支持在界面上认领/改状态。理由：
 * 认领、依赖、写范围、compare-and-set 全都建立在「谁在干活」这个前提上，
 * 人在界面上随手改状态等于绕过 revision 契约去改别人正在做的事。
 *
 * 唯一的例外是 `in_review` 任务上的「通过 / 驳回」：`human` 与 `auto` 的 R3 按方案
 * 只能由人审批；`review_mode=main/critic` 的任务则由主控 / 独立 Critic 审（见 TeamTaskBoard.requireReviewer）。
 *
 * 但**删除必须给人工开口**：板子上不免留下跑废的、重复建的、子 Agent 死掉后没标完的条目，
 * 这些只能由人来清。删自己团队的任务，用户就是这块板子的主人，权限按「团队根」算。
 *
 * 团队 = 一棵子 Agent 树的根会话（与模型侧 [com.mcp.team.TeamRoot] 同一口径）。
 * 所以本页显示的是**当前会话所属团队**的板子；没有前台会话时退到最近改过的那一个。
 */
class TeamTasksFragment : Fragment(R.layout.fragment_team_tasks) {

    // ⚠️ 同 TodoFragment：不用 Fragment 级自建 scope 跑轮询（cancel 后永久死 / 不 cancel 就泄漏，
    //    泄漏的 while(true) 协程会累积到 OOM）。一律用 viewLifecycleOwner.lifecycleScope。
    private val adapter = TeamTaskAdapter(
        onDelete = ::confirmDelete,
        onApprove = ::approveReview,
        onReject = ::rejectReview,
    )
    private var lastStamp = ""

    /** 当前显示的是哪块板子：删除时要写回同一个文件。 */
    private var teamId: String? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 补安全区：本页是 add 到 nav_host 上的**原生子页**，不在 MainActivity 的
        // applyToolbarTopInset 遍历范围里（那只走 5 个 tab），也不受主页面的 padding 影响。
        // 不自己补，顶栏就压在状态栏下面 —— 真机截图里标题被时间/信号图标盖住。
        // 与 TerminalFragment / MemoryManagementFragment 用同一个工具，口径一致。
        NativePageInsets.apply(view)
        view.findViewById<RecyclerView>(R.id.rvTeamTasks).adapter = adapter
        // 返回按钮是顶栏里的**文字按钮**（与终端/记忆/MCP/技能/插件页同一规格），
        // 不是 navigationIcon 箭头 —— 箭头图标要自己带色，写死色在另一套主题下会消失。
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnTeamBack)
            .setOnClickListener { parentFragmentManager.popBackStack() }

        // 与待办页同款轮询：任务板文件由子 Agent 在自己会话里写，界面没有回调可用，
        // 只能按文件指纹轮询。3 秒一次只 stat 不解析，代价可以忽略。
        viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                reload()
                delay(3000)
            }
        }
    }

    private fun reload() {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val snap = withContext(Dispatchers.IO) { readSnapshot(ctx) }
            if (!isAdded) return@launch
            teamId = snap.teamId
            val stamp = snap.tasks.joinToString("|") {
                it.task.id + ":" + it.task.revision + ":" + it.task.status.wire
            }
            val v = view ?: return@launch
            val tvEmpty = v.findViewById<TextView>(R.id.tvTeamEmpty)
            val tvSummary = v.findViewById<TextView>(R.id.tvTeamSummary)
            if (snap.tasks.isEmpty()) {
                tvEmpty.visibility = View.VISIBLE
                tvSummary.visibility = View.GONE
                adapter.submit(emptyList())
                lastStamp = ""
            } else {
                tvEmpty.visibility = View.GONE
                tvSummary.visibility = View.VISIBLE
                val done = snap.tasks.count { it.task.status == TeamTaskStatus.COMPLETED }
                val doing = snap.tasks.count { it.task.status == TeamTaskStatus.IN_PROGRESS }
                val ready = snap.tasks.count { it.ready }
                val reviewing = snap.tasks.count { it.task.status == TeamTaskStatus.IN_REVIEW }
                tvSummary.text = "共 " + snap.tasks.size + " 条｜进行中 " + doing +
                    "｜待评审 " + reviewing + "｜已完成 " + done + "｜可认领 " + ready
                if (stamp != lastStamp) {
                    lastStamp = stamp
                    adapter.submit(snap.tasks)
                }
            }
        }
    }

    private class Snapshot(val teamId: String?, val tasks: List<TeamTaskView>)

    /**
     * 读「该看哪块板子」+ 那份板子的任务。
     *
     * 团队 id 的取法与模型侧一致：当前前台会话往上追到根。
     * 追不到（用户还没打开过任何会话）就退到最近修改过的那份板子文件 ——
     * 否则刚派完活切过来会看到「空板」，像是任务丢了。
     */
    private fun readSnapshot(ctx: android.content.Context): Snapshot {
        val tag = com.mcp.data.LocalStore.backendTag(com.mcp.deepseek.AuthPrefs(ctx).getBackend())
        val sessions = runCatching {
            com.mcp.data.LocalStore.loadSessions(ctx, tag).associateBy { it.id }
        }.getOrDefault(emptyMap())

        val foreground = com.mcp.ChatBridge.foregroundSessionId()
        val topicRoot = foreground?.let { runCatching { com.mcp.team.TeamRoot.of(it) }.getOrDefault(it) }

        val candidates = ArrayList<String>()
        if (!topicRoot.isNullOrBlank()) candidates.add(topicRoot)
        // 兜底：磁盘上最近改过的板子。
        runCatching {
            ctx.filesDir.listFiles { f -> f.name.startsWith("team_tasks_") && f.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { candidates.add(it.name.removePrefix("team_tasks_").removeSuffix(".json")) }
        }

        val teamId = candidates.firstOrNull { id ->
            File(ctx.filesDir, "team_tasks_" + id.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".json").exists()
        } ?: candidates.firstOrNull() ?: return Snapshot(null, emptyList())

        val views = runCatching { TeamTaskStore.views(ctx, teamId) }.getOrDefault(emptyList())
        // 给负责人名字补上「人话」：板子里存的是子会话 id 或抓取时的 label，
        // 界面上看到一串 uuid 等于没看见是谁。
        val named = views.map { v ->
            val t = v.task
            if (t.ownerName.isNullOrBlank() && !t.ownerId.isNullOrBlank() && t.ownerId != teamId) {
                val label = sessions[t.ownerId]?.title?.takeIf { it.isNotBlank() }
                if (label != null) v.copy(task = t.copy(ownerName = label)) else v
            } else v
        }
        return Snapshot(teamId, named)
    }


    // ── 删除 ────────────────────────────────────────────────

    /**
     * 人工删除一条任务。
     *
     * 权限按**团队根**算（isLead = true）：用户是这块板子的主人，别人（含已跑废的子 Agent）
     * 留下的条目得由他来清。仍走 TeamTaskStore.update 的完整规则 ——
     * 尤其是「还被别的任务依赖时不能删」，那条保护在这条路径上同样有效，
     * 只是删除依赖的那个任务本身可以先改依赖。
     */
    private fun confirmDelete(view: TeamTaskView) {
        val ctx = context ?: return
        val team = teamId ?: return
        val t = view.task
        val dependents = dependentsOf(ctx, team, t.id)
        val doing = if (t.status == TeamTaskStatus.IN_PROGRESS) {
            "\n\n它此刻处于「进行中」：如果有子 Agent 正在做，删掉之后它标完成会失败。"
        } else ""
        // 还挡着别的任务时，不能只丢一句「先拆依赖再删」—— 界面上根本没有拆依赖的入口，
        // 那就成了死路（用户只能去求模型）。人工删除就一刀切掉：连带把那几条任务的
        // 这项前置移除，并在确认框里说清楚，别让人以为发生了魔法。
        val cascade = if (dependents.isNotEmpty()) {
            "\n\n有 " + dependents.size + " 条任务在等它先完成（" +
                dependents.joinToString("、") { it.task.id } + "）：删除会顺带解除它们的这项前置。"
        } else ""
        MaterialDialogs.confirmDestructive(
            context = ctx,
            title = "删除团队任务",
            message = "删除「" + t.subject + "」？此操作不可恢复。" + cascade + doing,
            confirmText = "删除",
        ) {
            // 对话框确认时用户可能已切走（视图销毁）→ viewLifecycleOwner 会抛。用 Fragment 级 scope。
            lifecycleScope.launch {
                val err = withContext(Dispatchers.IO) {
                    runCatching {
                        // 先解开依赖（每条都走 compare-and-set，用它们自己的 revision）。
                        for (dep in dependents) {
                            TeamTaskStore.update(
                                ctx = ctx,
                                teamId = team,
                                callerId = team,
                                isLead = true,
                                taskId = dep.task.id,
                                expectedRevision = dep.task.revision,
                                action = "set_dependencies",
                                newBlockedBy = dep.task.blockedBy.filter { it != t.id },
                            )
                        }
                        TeamTaskStore.update(
                            ctx = ctx,
                            teamId = team,
                            // 人工操作以团队根身份执行：界面上没有「我是哪个子会话」这回事。
                            callerId = team,
                            isLead = true,
                            taskId = t.id,
                            expectedRevision = t.revision,
                            action = "delete",
                        )
                        null
                    }.getOrElse { it.message ?: "删除失败" }
                }
                if (err != null) {
                    MaterialDialogs.alert(ctx, "删不掉", err)
                }
                lastStamp = ""
                reload()
            }
        }
    }

    // 人工验收已移除：任务完成即终态，不再有「等人盖章」这一环。
    // 见 TeamTask.verified 字段上方的说明。

    // ── 人审（只对 in_review 的任务显示）──────────────────────

    /**
     * 人审通过。
     *
     * 这里传 `human = true`：工具面永远不会传这个参数，所以模型无法代替人点通过。
     * `human` / `auto` 的 R3 授权只认这一个入口；其他任务人也可以兜底。
     */
    private fun approveReview(view: TeamTaskView) {
        val ctx = context ?: return
        val team = teamId ?: return
        val t = view.task
        MaterialDialogs.confirm(
            context = ctx,
            title = "通过评审",
            message = "通过「" + t.subject + "」（" + t.id + "，风险 " + t.riskLevel.uppercase() +
                "）？通过后任务进入 completed，依赖它的下游才能开工。",
            confirmText = "通过",
            onConfirm = {
                lifecycleScope.launch {
                    val err = withContext(Dispatchers.IO) {
                        runCatching {
                            TeamTaskStore.update(
                                ctx = ctx,
                                teamId = team,
                                callerId = team,
                                isLead = true,
                                taskId = t.id,
                                expectedRevision = t.revision,
                                action = "approve",
                                human = true,
                                newReason = "人工审批通过",
                            )
                            null
                        }.getOrElse { it.message ?: "审批失败" }
                    }
                    if (err != null) MaterialDialogs.alert(ctx, "通不过", err)
                    lastStamp = ""
                    reload()
                }
            }
        )
    }

    /**
     * 人审驳回。
     *
     * 方案要求否决结构化（reason / severity / suggested_fix / required_evidence）。
     * 界面上只问一次「理由 / 修改建议」：用户写的通常是同一段话，把它同时落进
     * reason 和 suggested_fix；severity 由界面统一记 blocker（人主动驳回即阻塞），
     * required_evidence 记「修改后的产物与重新验证的证据」——流程上 Worker 必须重新 complete。
     */
    private fun rejectReview(view: TeamTaskView) {
        val ctx = context ?: return
        val team = teamId ?: return
        val t = view.task
        MaterialDialogs.prompt(
            context = ctx,
            title = "驳回「" + t.subject + "」",
            hint = "驳回理由 / 修改建议",
            confirmText = "驳回",
        ) { text ->
            lifecycleScope.launch {
                val err = withContext(Dispatchers.IO) {
                    runCatching {
                        TeamTaskStore.update(
                            ctx = ctx,
                            teamId = team,
                            callerId = team,
                            isLead = true,
                            taskId = t.id,
                            expectedRevision = t.revision,
                            action = "reject",
                            human = true,
                            newReason = text,
                            newSeverity = "blocker",
                            newSuggestedFix = text,
                            newRequiredEvidence = listOf("修改后的产物与重新验证的证据"),
                        )
                        null
                    }.getOrElse { it.message ?: "驳回失败" }
                }
                if (err != null) MaterialDialogs.alert(ctx, "驳回失败", err)
                lastStamp = ""
                reload()
            }
        }
    }

    /** 有哪些活任务正把 [taskId] 当自己的前置。 */
    private fun dependentsOf(ctx: android.content.Context, team: String, taskId: String): List<TeamTaskView> =
        runCatching {
            TeamTaskStore.views(ctx, team).filter {
                it.task.status != TeamTaskStatus.DELETED && taskId in it.task.blockedBy
            }
        }.getOrDefault(emptyList())

    // ── 列表 ────────────────────────────────────────────────

    private class TeamTaskAdapter(
        private val onDelete: (TeamTaskView) -> Unit,
        private val onApprove: (TeamTaskView) -> Unit,
        private val onReject: (TeamTaskView) -> Unit,
    ) : RecyclerView.Adapter<TeamTaskAdapter.VH>() {

        private var items: List<TeamTaskView> = emptyList()

        fun submit(list: List<TeamTaskView>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_team_task, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            val view = items[pos]
            val t = view.task

            // 状态用纯文字方括号，与待办页同一套写法（TodoStatus.mdBox）：
            // 不用图形符号 —— 字体缺字会变成豆腐块，而且一行字读起来比辨认图形快。
            h.tvStatus.text = when (t.status) {
                TeamTaskStatus.PENDING -> "[ ]"
                TeamTaskStatus.IN_PROGRESS -> "[~]"
                TeamTaskStatus.IN_REVIEW -> "[?]"
                TeamTaskStatus.COMPLETED -> "[x]"
                TeamTaskStatus.DELETED -> "[-]"
            }
            h.tvStatus.alpha = if (t.status == TeamTaskStatus.COMPLETED) 0.45f else 1f
            h.tvSubject.text = t.subject
            h.tvSubject.alpha = if (t.status == TeamTaskStatus.COMPLETED) 0.45f else 1f

            val meta = ArrayList<String>()
            meta.add(
                when {
                    // 完成即终态：不做人工验收，也就不再分「待验收 / 已验收」。
                    t.status == TeamTaskStatus.COMPLETED -> "已完成"
                    t.status == TeamTaskStatus.IN_PROGRESS -> "进行中｜" + (t.ownerName ?: t.ownerId?.take(8) ?: "无主")
                    t.status == TeamTaskStatus.IN_REVIEW ->
                        when {
                            com.mcp.core.team.TeamReviewMode.humanRequired(t.riskLevel, t.reviewMode) -> "待人工审批"
                            t.reviewMode == com.mcp.core.team.TeamReviewMode.MAIN -> "待主控审批"
                            else -> "评审中｜待独立 Critic"
                        }
                    view.ready -> "可认领"
                    t.blockedBy.isNotEmpty() -> "等前置：" + t.blockedBy.joinToString("、")
                    else -> "待认领"
                }
            )
            // 优先级：high 标出来，low 不占地方（默认 normal 也不标）。
            if (t.priority == com.mcp.core.team.PRIORITY_HIGH) meta.add("急")
            else if (t.priority == com.mcp.core.team.PRIORITY_LOW) meta.add("不急")
            if (t.needsReview) {
                val mode = if (t.reviewMode == com.mcp.core.team.TeamReviewMode.AUTO) ""
                else "｜" + com.mcp.core.team.TeamReviewMode.label(t.reviewMode)
                meta.add("风险 " + t.riskLevel.uppercase() + mode)
            }
            t.confidence?.let {
                meta.add("置信 " + String.format(java.util.Locale.US, "%.2f", it))
            }
            if (t.writeScopes.isNotEmpty()) meta.add("范围 " + t.writeScopes.joinToString("、"))
            // 谁登记的：无主任务上也要能看出这活是谁派的，
            // 否则「主控派的」「我手加的」「队友自己找的」在板子上全长一个样。
            val creator = t.createdByName?.takeIf { it.isNotBlank() }
                ?: t.createdBy?.take(8)
            if (!creator.isNullOrBlank()) meta.add("由 " + creator + " 登记")
            meta.add("第 " + t.revision + " 版")
            h.tvMeta.text = meta.joinToString("｜")
            // 队友自报的进展：只有三态的话，人根本看不出它在干活还是卡住了。
            // 放在写范围冲突之前：那个是异常（少见），这个是常态。
            if (!t.progress.isNullOrBlank()) {
                h.tvMeta.text = h.tvMeta.text.toString() + "\n做到：" + t.progress
            }
            t.review?.let { review ->
                val who = if (review.human) "人审" else "Critic"
                val verdict = if (review.verdict == com.mcp.core.team.ReviewVerdict.APPROVED) "通过" else "驳回"
                val severity = review.severity?.let { "（$it）" }.orEmpty()
                h.tvMeta.text = h.tvMeta.text.toString() +
                    "\n" + who + "评审：" + verdict + severity + " — " + review.reason
                if (!review.suggestedFix.isNullOrBlank() && review.verdict == com.mcp.core.team.ReviewVerdict.REJECTED) {
                    h.tvMeta.text = h.tvMeta.text.toString() + "\n建议：" + review.suggestedFix
                }
            }
            // 写范围冲突：这是任务板存在的最大价值（防两个人改同一批文件），必须显眼。
            if (view.writeScopeWarnings.isNotEmpty()) {
                h.tvMeta.text = h.tvMeta.text.toString() + "\n冲突：" + view.writeScopeWarnings.joinToString("\n冲突：")
            }

            // 人审入口只对 in_review 显示：human / auto 的 R3 靠它审批；其他任务也能兜底。
            val reviewing = t.status == TeamTaskStatus.IN_REVIEW
            h.reviewActions.visibility = if (reviewing) View.VISIBLE else View.GONE
            h.btnApprove.setOnClickListener { onApprove(view) }
            h.btnReject.setOnClickListener { onReject(view) }

            h.btnDelete.setOnClickListener { onDelete(view) }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvStatus: TextView = v.findViewById(R.id.tvTeamStatus)
            val tvSubject: TextView = v.findViewById(R.id.tvTeamSubject)
            val tvMeta: TextView = v.findViewById(R.id.tvTeamMeta)
            val reviewActions: View = v.findViewById(R.id.teamReviewActions)
            val btnApprove: TextView = v.findViewById(R.id.btnTeamApprove)
            val btnReject: TextView = v.findViewById(R.id.btnTeamReject)
            val btnDelete: TextView = v.findViewById(R.id.btnTeamDelete)
        }
    }
}
