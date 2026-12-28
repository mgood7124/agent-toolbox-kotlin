package com.mcp

import android.content.Context
import com.mcp.core.chat.PendingMessage
import com.mcp.core.chat.PendingMessageSource
import com.mcp.serialization.McpJson
import java.util.UUID

/**
 * 会话目标的自动续跑驱动器（对齐 deepseek-harness 的 goal-round-driver）。
 *
 * 接入点（唯一）：ChatBridge 收尾段的 suppressAutoDrain==false 分支，
 * 在 drainNextTurn 之前调用 [afterSuccessfulRound]。那里 isBusy 已释放、历史已落盘，
 * 新一轮的锚点是干净的。用户点停止时走另一条分支（本轮不续跑，且按 dsh 语义
 * 暂停该目标或撤销续跑授权，见 [onStopped]）。
 *
 * 与 dsh 对齐的三道闸，缺一不可：
 *  1. `phase == active` 且 `activation == armed`：会话重启 / 被取消 / 被人 pause 之后
 *     都是 disarmed，必须由人显式 resume 才会继续（进程本地状态，绝不落盘）；
 *  2. 轮次预算 reserve → admit：[afterSuccessfulRound] 只排队并带上 {goalId, revision, round}，
 *     真正进请求时由 [admitRound] 核对并推进 roundsStarted。排队期间目标被改过，
 *     这条过期提示整轮丢弃，不消耗预算；
 *  3. 队列去重：已有一条目标轮待发时不再排第二条。
 *
 * 注意：目标轮**结束后照常续下一轮**（dsh 的驱动器就是 idle 即续），
 * 唯一的停止条件是 phase 不再是 active、失去 armed、或轮次预算用尽。
 */
object GoalDriver {

    /** 目标轮正文的保留标签：出现在首行，任何消费者都可据此判断「本轮已是目标轮」。 */
    const val GOAL_ROUND_TAG = "<goal_round>"

    /**
     * 旧版标记。
     *
     * 升级前已经排在队列里的目标轮还带着它；不认的话它会被当成用户提问再续一轮，
     * 目标就多跑一次。保留一个版本周期后可以删。
     */
    const val LEGACY_GOAL_ROUND_MARK = "[GOAL_ROUND]"

    /** 达到轮数上限时写入 blocked_reason 的 code（dsh 同名稳定代码）。 */
    const val CODE_ROUND_LIMIT = "round-limit"

    /** 最大目标轮数兜底：防止存储里出现非正数导致快速空转。 */
    private const val DEFAULT_MAX_ROUNDS = 256

    /** 一条目标轮预留在队列里携带的凭据（对齐 dsh 的 GoalRef + round）。 */
    data class RoundTicket(val goalId: String, val revision: Int, val round: Int)

    /**
     * 判断一条待发消息（或上一轮提问）是否本身就是目标续跑轮。
     * 不新增 PendingMessageSource 枚举：用 RUNTIME_CONTEXT + 正文首行标签共同识别。
     *
     * @param source null = 来源未知（读上一轮提问正文时就是这种），此时只看正文；
     *               传了就要求是运行时上下文，避免用户手打同样一行被误判。
     */
    fun isGoalRoundMessage(source: PendingMessageSource?, text: String?): Boolean {
        if (source != null && source != PendingMessageSource.RUNTIME_CONTEXT) return false
        val first = text?.lineSequence()?.firstOrNull()?.trim() ?: return false
        return first == GOAL_ROUND_TAG || first == LEGACY_GOAL_ROUND_MARK
    }

    /** 队列里若已有任意一条目标轮（next-step / next-turn），就不再重复排队。 */
    fun hasQueuedGoalRound(messages: Collection<PendingMessage>): Boolean =
        messages.any { isGoalRoundMessage(it.source, it.text) }

    /**
     * 一轮正常结束后调用。返回 true 表示已向 [enqueue] 请求入队一条目标轮。
     *
     * @param context Android Context
     * @param sid 会话 id
     * @param pendingInbox 当前会话 next-step + next-turn 的合集（用于去重与用户插话判定）
     * @param enqueue 入队回调：由 ChatBridge 写入 inboxNextTurn 并持久化、推前端
     */
    fun afterSuccessfulRound(
        context: Context,
        sid: String,
        pendingInbox: Collection<PendingMessage>,
        enqueue: (PendingMessage) -> Unit,
    ): Boolean {
        if (hasQueuedGoalRound(pendingInbox)) return false

        val goal = runCatching { GoalStore.get(context, sid) }.getOrNull() ?: return false
        if (goal.phase != GoalStore.PHASE_ACTIVE) return false
        // armed 是进程本地的继续授权：会话重新装载 / 进程重启 / 用户停止之后都是 disarmed。
        // 这里是 dsh「重启后不自行复活工作」的落点 —— 没有它，一个 active 目标会在每次
        // 冷启动后无限续跑，而人从没同意过。
        if (!GoalStore.isArmed(sid)) {
            LogStore.i("GOAL", "目标未武装，跳过自动续跑 session=$sid goal=${goal.id}")
            return false
        }

        val limit = if (goal.maxGoalRounds > 0) goal.maxGoalRounds else DEFAULT_MAX_ROUNDS
        val nextRound = goal.roundsStarted + 1
        if (nextRound > limit) {
            blockOnLimit(context, sid, goal, nextRound, limit)
            return false
        }
        // 只预留，不记账：轮次在真正进请求时由 [admitRound] 推进（dsh: reserve → admit）。
        enqueue(newPendingMessage(buildPrompt(goal.objective, nextRound, limit), goal.id, goal.revision, nextRound))
        return true
    }

    /**
     * 目标轮的准入（对齐 dsh 的 agent/pre-step 栅栏）：消息真正要进请求之前再核对一次。
     *
     * 只处理目标消息（`msg.goalRound > 0`）；调用方先判这个条件，普通排队消息直接放行。
     *
     * @return 准入后的目标快照；null = 这条预留已过期，调用方必须整轮丢弃。
     *         返回快照而不是 Boolean 是必须的：记账会 +1 revision，会话态里那份
     *         「本轮凭据」要换成新 revision，否则同一轮里 complete/blocked 的授权核对
     *         会永远对不上（工具拿的是准入前的 revision）。
     */
    fun admitRound(context: Context, sid: String, msg: PendingMessage): GoalStore.GoalSnapshot? {
        if (msg.goalRound <= 0) return null
        val goal = runCatching { GoalStore.get(context, sid) }.getOrNull() ?: return null
        if (goal.id != msg.goalId || goal.revision != msg.goalRevision) return null
        if (goal.phase != GoalStore.PHASE_ACTIVE || !GoalStore.isArmed(sid)) return null
        if (goal.roundsStarted + 1 != msg.goalRound) return null
        return runCatching {
            GoalStore.markRound(context, sid, msg.goalId, msg.goalRevision, msg.goalRound)
        }.onSuccess { runCatching { ChatBridge.notifyGoalChanged() } }.getOrNull()
    }

    /**
     * 会话边界（会话态重新装载）→ 撤销续跑授权。
     *
     * dsh 在 `agent/created` 上做同一件事：回放出来的 active 目标也只是 active，
     * 不再 armed。人打开会话看到的是一份「停在这里」的目标，而不是自己又跑起来的东西。
     */
    fun onSessionBoundary(sid: String) {
        if (!GoalStore.isArmed(sid)) return
        GoalStore.disarm(sid)
        LogStore.i("GOAL", "会话重新装载，撤销目标续跑授权 session=$sid")
    }

    /**
     * 用户点了停止（或失败收尾）。
     *
     * dsh 的语义：取消**绝不**自动重启 Round。被取消的这一轮本身就是目标轮 → 把目标
     * 暂停（phase=paused，等人决定）；与目标无关的一轮被取消 → 只撤销续跑授权，
     * phase 保持 active，人可以说一句继续或 /goal resume。
     */
    fun onStopped(context: Context, sid: String, stoppedRoundWasGoal: Boolean) {
        val goal = runCatching { GoalStore.get(context, sid) }.getOrNull() ?: return
        if (stoppedRoundWasGoal) {
            if (goal.phase == GoalStore.PHASE_ACTIVE) {
                runCatching { GoalStore.pause(context, sid, goal.id, goal.revision) }
                    .onSuccess {
                        LogStore.i("GOAL", "目标轮被停止，目标转为 paused session=$sid")
                        runCatching { ChatBridge.notifyGoalChanged() }
                    }
            }
            return
        }
        GoalStore.disarm(sid)
        LogStore.i("GOAL", "本轮被停止，撤销目标续跑授权（不自动重启）session=$sid")
    }

    /** 达到上限时把目标置为 blocked（幂等：revision 不匹配会被 GoalStore 拒绝）。 */
    fun blockOnLimit(
        context: Context,
        sid: String,
        goal: GoalStore.GoalSnapshot,
        round: Int,
        limit: Int,
    ) {
        if (goal.phase != GoalStore.PHASE_ACTIVE) return
        runCatching {
            GoalStore.block(
                context, sid, goal.id, goal.revision,
                CODE_ROUND_LIMIT,
                "目标续跑已达轮数上限（$round/$limit），自动停止；如需继续请 /goal edit 调整轮数后 resume。",
            )
        }.onSuccess { runCatching { ChatBridge.notifyGoalChanged() } }
    }

    /**
     * 目标轮正文（对齐 dsh 的 `<goal_round>` 保留块）。
     *
     * 结构照抄：首行标签 → `Objective: <JSON>` → `Round: n/max` → 工作指令。
     * Objective 走 JSON 引号：目标里可能有多行或引号，裸拼会把整段指令挤成一行。
     */
    fun buildPrompt(objective: String, round: Int, limit: Int): String = buildString {
        append(GOAL_ROUND_TAG).append('\n')
        append("Objective: ").append(McpJson.encodeToString(objective)).append('\n')
        append("Round: ").append(round).append('/').append(limit).append("\n\n")
        append("Continue working toward the objective in this same session. Treat the current workspace, ")
        append("tool results, and durable session state as authoritative; inspect them instead of assuming ")
        append("earlier narration is still current. Make concrete progress and verify the result. Before ")
        append("claiming completion, gather evidence that the whole objective is achieved, read the current ")
        append("goal, and mark it complete. If work remains, leave the goal active for the next round. Follow ")
        append("the configured goal-tool policy before reporting a blocker.\n")
        append("</").append(GOAL_ROUND_TAG).append('>')
    }

    /** 供接入点构造一条 RUNTIME_CONTEXT 来源的待发消息（不落盘，由调用方负责）。 */
    fun newPendingMessage(text: String, goalId: String, revision: Int, round: Int): PendingMessage = PendingMessage(
        id = UUID.randomUUID().toString(),
        text = text,
        createdAt = System.currentTimeMillis(),
        source = PendingMessageSource.RUNTIME_CONTEXT,
        sourceSummary = "goal-round-driver",
        sourceOriginId = CODE_ROUND_LIMIT,
        goalId = goalId,
        goalRevision = revision,
        goalRound = round,
    )
}
