package com.mcp

import android.content.Context
import com.mcp.serialization.McpJson
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 会话级长期目标存储：事件溯源 + 按会话隔离。
 *
 * 每个会话一个 JSON 数组文件：filesDir/ds_goals_{sid}.json。
 * 每次变更追加一条 GoalEvent，读取时回放最后一条得到当前快照。
 *
 * 契约对齐 deepseek-harness 的 `dsh-goal`（改行为前先读那边的 goal/README.zh.md）：
 *  1. 每会话至多一个当前目标。未完成的（active/paused/blocked）**不能被 create 覆盖**，
 *     必须先 edit / pause / resume / block / clear；complete 的才可以直接换新。
 *  2. `activation`（armed / disarmed）是**进程本地**状态，绝不落盘：进程重启、会话重新
 *     装载之后一律 disarmed，必须由人显式 resume 才会继续自动跑。见 [armedSessions]。
 *  3. resume 只在轮次预算还有剩余时接受（否则先 edit 提高 maxGoalRounds），并重新 arm。
 *  4. block 的 code 必须是 lower-kebab-case；message 不能为空。
 *  5. 回放不合法就**报错**，绝不把损坏的记录当成「没有目标」静默吞掉（dsh 是 fail-closed）。
 */
object GoalStore {

    private const val FILE_PREFIX = "ds_goals"

    private val writeLock = Any()

    /**
     * 进程本地的续跑授权（对齐 dsh 的 activation）。
     *
     * 为什么不做进快照：dsh 明确「续行权限是进程本地的而非持久状态」。落盘会让
     * 「重启后接着无人值守跑」变成默认行为；而正确语义是重启后等人说一句继续。
     */
    private val armedSessions = ConcurrentHashMap.newKeySet<String>()

    private fun fileName(sid: String): String = "${FILE_PREFIX}_${sid}.json"

    private fun fileOf(ctx: Context, sid: String): File = File(ctx.filesDir, fileName(sid))

    @Serializable
    data class GoalSnapshot(
        /** 墓碑位：true = 已清除标记，不再代表一个活目标（见 get）。 */
        val cleared: Boolean = false,
        val id: String,
        val revision: Int,
        val objective: String,
        val phase: String = PHASE_ACTIVE,
        val maxGoalRounds: Int = 256,
        val blockedReasonCode: String? = null,
        val blockedReasonMessage: String? = null,
        val roundsStarted: Int = 0,
        val createdAt: Long = 0L,
        val updatedAt: Long = 0L,
    )

    @Serializable
    private data class GoalEvent(
        val eventId: String = UUID.randomUUID().toString(),
        val at: Long = System.currentTimeMillis(),
        val snapshot: GoalSnapshot,
    )

    const val PHASE_ACTIVE = "active"
    const val PHASE_PAUSED = "paused"
    const val PHASE_BLOCKED = "blocked"
    const val PHASE_COMPLETE = "complete"

    const val ACTIVATION_ARMED = "armed"
    const val ACTIVATION_DISARMED = "disarmed"

    private val phases = setOf(PHASE_ACTIVE, PHASE_PAUSED, PHASE_BLOCKED, PHASE_COMPLETE)

    /** 模型自报的阻塞代码（对齐 dsh tool-goal：code 固定 model-reported）。 */
    const val CODE_MODEL_REPORTED = "model-reported"

    /** 非法状态转换 / 陈旧 revision / 损坏记录，统一以异常表达，交给工具的 runCatching 转成 error JSON。 */
    open class GoalException(message: String) : IllegalArgumentException(message)

    /**
     * 记录结构损坏（能读出来但回放不合法）。
     *
     * 单独一个类型是为了让 /goal clear 有一条**自救**路径：损坏的记录按正常 CAS 删不掉
     * （连 id / revision 都读不出来），只有整份删掉才能重建。其它异常（读盘失败等）
     * 不允许走这条路 —— 那会把一次临时 IO 错误变成「目标被悄悄删了」。
     */
    class GoalCorruptException(message: String) : GoalException(message)

    /** 本会话目标是否仍被授权自动续跑（进程本地）。 */
    fun isArmed(sid: String): Boolean = armedSessions.contains(sid)

    /** 撤销续跑授权但不改持久状态（dsh 的 disarm）。幂等。 */
    fun disarm(sid: String) {
        armedSessions.remove(sid)
    }

    private fun arm(sid: String) {
        armedSessions.add(sid)
    }

    /**
     * 回放事件表，并校验结构性不变量。
     *
     * 为什么解析失败不能再 `getOrDefault(empty)`：那会把「记录坏了」伪装成「没有目标」，
     * 于是 /goal 显示未设置、续跑静默停摆，用户永远不知道发生了什么（违反 AGENTS.md §1.4）。
     * 这里抛 [GoalException]，调用方要么展示错误，要么（驱动器）安全地不续跑。
     */
    private fun events(ctx: Context, sid: String): MutableList<GoalEvent> {
        val f = fileOf(ctx, sid)
        if (!f.exists()) return mutableListOf()
        val raw = runCatching { f.readText() }.getOrElse {
            throw GoalException("目标记录读取失败：${it.message ?: it.javaClass.simpleName}")
        }
        val list = runCatching { McpJson.decodeFromString<List<GoalEvent>>(raw) }.getOrElse {
            throw GoalCorruptException("目标状态损坏（${fileName(sid)} 无法解析），/goal clear 可删除重建")
        }
        var prev: GoalSnapshot? = null
        for (e in list) {
            val g = e.snapshot
            if (g.phase !in phases) throw GoalCorruptException("目标状态损坏（未知阶段 ${g.phase}）")
            val p = prev
            if (p != null) {
                if (g.id == p.id && g.revision <= p.revision) {
                    throw GoalCorruptException("目标状态损坏（revision 回退：${p.revision} → ${g.revision}）")
                }
                if (g.id == p.id && p.cleared) {
                    throw GoalCorruptException("目标状态损坏（墓碑之后仍有同 id 的变更）")
                }
                if (g.updatedAt < p.updatedAt) {
                    throw GoalCorruptException("目标状态损坏（时间回退）")
                }
            }
            prev = g
        }
        return list.toMutableList()
    }

    private fun append(ctx: Context, sid: String, snapshot: GoalSnapshot) {
        val list = events(ctx, sid)
        list.add(GoalEvent(snapshot = snapshot))
        fileOf(ctx, sid).writeText(McpJson.encodeToString(list))
    }

    /**
     * 回放最后一条事件得到当前目标；无目标返回 null。
     *
     * 清除后必须返回 null：clear 是墓碑语义（保留历史、追加一条已清除标记）。若把墓碑
     * 当普通快照返回，清除就退化成「内容改成空串、阶段仍是 active」——于是 /goal 新内容
     * 会走 edit 分支改在墓碑上，旧目标也继续被自动续跑读到。
     */
    @Synchronized
    fun get(ctx: Context, sid: String): GoalSnapshot? {
        val last = events(ctx, sid).lastOrNull()?.snapshot ?: return null
        return if (last.cleared) null else last
    }

    /** 校验目标内容：dsh 在领域边界就拒绝空目标与非正数轮数。 */
    private fun requireObjective(value: String): String {
        val v = value.trim()
        if (v.isEmpty()) throw GoalException("目标内容不能为空")
        return v
    }

    private fun requireMaxRounds(value: Int): Int {
        if (value <= 0) throw GoalException("maxGoalRounds 必须是正整数，收到 $value")
        return value
    }

    /**
     * 创建并 arm 一个目标。
     *
     * 已有未完成目标时拒绝（dsh: GOAL_ALREADY_EXISTS）：覆盖会让旧目标的 roundsStarted
     * 与阻塞原因凭空消失，而用户以为自己只是「改了一句话」。要改内容请 edit——那会保留
     * 轮次与 phase。complete 的目标允许直接替换。
     */
    @Synchronized
    fun create(ctx: Context, sid: String, objective: String, maxRounds: Int = 256): GoalSnapshot {
        val obj = requireObjective(objective)
        val rounds = requireMaxRounds(maxRounds)
        synchronized(writeLock) {
            val prev = events(ctx, sid).lastOrNull()?.snapshot
            if (prev != null && !prev.cleared && prev.phase != PHASE_COMPLETE) {
                throw GoalException(
                    "已有目标（id=${prev.id}，${prev.phase}）：请用 edit 修改、pause/resume 切换，或先 clear 再新建",
                )
            }
            val now = System.currentTimeMillis()
            val createdAt = if (prev != null) maxOf(now, prev.updatedAt) else now
            val g = GoalSnapshot(
                id = UUID.randomUUID().toString().take(8),
                revision = 1,
                objective = obj,
                phase = PHASE_ACTIVE,
                maxGoalRounds = rounds,
                roundsStarted = 0,
                createdAt = createdAt,
                updatedAt = createdAt,
            )
            append(ctx, sid, g)
            arm(sid)
            return g
        }
    }

    /** 校验 id + revision，确保旧编号不能覆盖新状态。 */
    private fun current(ctx: Context, sid: String, id: String, revision: Int): GoalSnapshot {
        val g = get(ctx, sid) ?: throw GoalException("当前会话没有目标")
        if (g.id != id) throw GoalException("目标 ID 不匹配：期望 ${g.id}，收到 $id")
        if (g.revision != revision) throw GoalException("目标 revision 过期：当前 ${g.revision}，收到 $revision")
        if (g.phase !in phases) throw GoalException("未知目标阶段：${g.phase}")
        return g
    }

    private fun commit(
        ctx: Context, sid: String, g: GoalSnapshot,
        phase: String, objective: String = g.objective,
        maxGoalRounds: Int = g.maxGoalRounds,
        code: String? = null, message: String? = null,
    ): GoalSnapshot {
        val now = maxOf(System.currentTimeMillis(), g.updatedAt)
        val updated = g.copy(
            revision = g.revision + 1,
            objective = objective,
            phase = phase,
            maxGoalRounds = maxGoalRounds,
            blockedReasonCode = code,
            blockedReasonMessage = message,
            updatedAt = now,
        )
        append(ctx, sid, updated)
        return updated
    }

    /**
     * 修改目标内容 / 轮数，不改变 phase，也不改变 armed（dsh：edit 原样保留 activation）。
     *
     * 为什么至少要有一样：空 edit 会白白抬 revision，把所有在途的预留全部判成过期，
     * 于是自动续跑停一轮 —— 用户看到的是「我什么都没改，它却卡住了」。
     */
    @Synchronized
    fun edit(
        ctx: Context, sid: String, id: String, revision: Int,
        objective: String? = null, maxRounds: Int? = null,
    ): GoalSnapshot {
        if (objective == null && maxRounds == null) throw GoalException("edit 至少需要 objective 或 maxGoalRounds 之一")
        val obj = objective?.let { requireObjective(it) }
        val rounds = maxRounds?.let { requireMaxRounds(it) }
        synchronized(writeLock) {
            val g = current(ctx, sid, id, revision)
            // 上限不能低于已用轮次：否则目标立刻处于「超预算」状态，
            // 之后 resume 会被预算闸门拒绝，而用户以为自己只是「改小了一点」。
            if (rounds != null && rounds < g.roundsStarted) {
                throw GoalException(
                    "maxGoalRounds 不能小于已用轮次（已跑 ${g.roundsStarted} 轮，收到 $rounds）",
                )
            }
            return commit(
                ctx, sid, g, g.phase,
                objective = obj ?: g.objective,
                maxGoalRounds = rounds ?: g.maxGoalRounds,
            )
        }
    }

    /**
     * 记一轮：把当前目标的 roundsStarted 推进到 round（只增不减）。
     *
     * 为什么必须单独有这个方法：轮数上限 maxGoalRounds 是自动续跑唯一的总闸，
     * 而它读的就是 roundsStarted。不推进的话上限永远不会到，续跑就成了无限循环。
     *
     * 为什么还要求 id + revision + 精确的「下一轮」：这是 dsh 的 admission 栅栏。
     * 预留时记下 {goalId, revision, round}，真正进请求前再核对一次；中间被 edit / pause /
     * clear 过的过期提示一律不算数（返回 null，调用方丢弃该轮），预算不被白吃。
     * 只增不减：乱序到达的旧轮次不能把计数改小（否则上限又被绕过）。
     */
    @Synchronized
    fun markRound(ctx: Context, sid: String, id: String, revision: Int, round: Int): GoalSnapshot? {
        if (round <= 0) return null
        synchronized(writeLock) {
            val g = runCatching { get(ctx, sid) }.getOrNull() ?: return null
            if (g.id != id || g.revision != revision) return null
            if (g.phase != PHASE_ACTIVE || !isArmed(sid)) return null
            if (round != g.roundsStarted + 1) return null
            val now = maxOf(System.currentTimeMillis(), g.updatedAt)
            val updated = g.copy(revision = g.revision + 1, roundsStarted = round, updatedAt = now)
            append(ctx, sid, updated)
            return updated
        }
    }

    @Synchronized
    fun pause(ctx: Context, sid: String, id: String, revision: Int): GoalSnapshot {
        synchronized(writeLock) {
            val g = current(ctx, sid, id, revision)
            if (g.phase != PHASE_ACTIVE) throw GoalException("只有 active 目标可以暂停，当前为 ${g.phase}")
            val updated = commit(ctx, sid, g, PHASE_PAUSED)
            disarm(sid)
            return updated
        }
    }

    /**
     * 恢复并 arm。
     *
     * 三种来源都要接受：paused（人暂停过）、blocked（阻塞已解除）、active 但 disarmed
     * （会话重启 / 被取消之后重新授权）。已 active 且 armed 时拒绝——那是一次空操作，
     * 静默成功会让调用方误以为「重新授权了」，其实什么都没变。
     *
     * 轮次预算耗尽时拒绝：dsh 的语义是「先 edit 提高上限再 resume」，否则 resume 完
     * 立刻又撞上限，白写一条 blocked 记录。
     */
    @Synchronized
    fun resume(ctx: Context, sid: String, id: String, revision: Int): GoalSnapshot {
        synchronized(writeLock) {
            val g = current(ctx, sid, id, revision)
            if (g.phase != PHASE_ACTIVE && g.phase != PHASE_PAUSED && g.phase != PHASE_BLOCKED) {
                throw GoalException("只有 active/paused/blocked 目标可以恢复，当前为 ${g.phase}")
            }
            if (g.phase == PHASE_ACTIVE && isArmed(sid)) throw GoalException("目标已是 active 且 armed，无需恢复")
            if (g.roundsStarted >= g.maxGoalRounds) {
                throw GoalException(
                    "目标已用满 ${g.maxGoalRounds} 轮，请先 edit 提高 maxGoalRounds 再 resume",
                )
            }
            val updated = commit(ctx, sid, g, PHASE_ACTIVE)
            arm(sid)
            return updated
        }
    }

    /**
     * 标记完成并撤销续跑授权。
     *
     * dsh 允许从 active / paused / blocked 三种 phase 完成；只有「已经 complete」才拒绝。
     */
    @Synchronized
    fun complete(ctx: Context, sid: String, id: String, revision: Int): GoalSnapshot {
        synchronized(writeLock) {
            val g = current(ctx, sid, id, revision)
            if (g.phase == PHASE_COMPLETE) throw GoalException("目标已完成，无需重复完成")
            val updated = commit(ctx, sid, g, PHASE_COMPLETE)
            disarm(sid)
            return updated
        }
    }

    /**
     * 记录阻塞原因并撤销续跑授权。
     *
     * code 必须是 lower-kebab-case（dsh 的领域校验）：它是策略代码，不是给人看的句子；
     * 人看的说明放 message。允许自由文本当 code 会让同一个原因出现十种拼法，无法聚合。
     */
    @Synchronized
    fun block(
        ctx: Context, sid: String, id: String, revision: Int,
        code: String?, message: String?,
    ): GoalSnapshot {
        synchronized(writeLock) {
            val g = current(ctx, sid, id, revision)
            if (g.phase != PHASE_ACTIVE) throw GoalException("只有 active 目标可以阻塞，当前为 ${g.phase}")
            val c = code?.trim().orEmpty()
            val m = message?.trim().orEmpty()
            if (!c.matches(Regex("^[a-z][a-z0-9]*(-[a-z0-9]+)*$"))) {
                throw GoalException("block 的 code 必须是 lower-kebab-case，收到「$c」")
            }
            if (m.isEmpty()) throw GoalException("block 必须带说明（message 不能为空）")
            val updated = commit(ctx, sid, g, PHASE_BLOCKED, code = c, message = m)
            disarm(sid)
            return updated
        }
    }

    @Synchronized
    fun clear(ctx: Context, sid: String, id: String, revision: Int): Boolean {
        synchronized(writeLock) {
            val g = current(ctx, sid, id, revision)
            val now = maxOf(System.currentTimeMillis(), g.updatedAt)
            val cleared = g.copy(
                revision = g.revision + 1,
                phase = PHASE_COMPLETE,
                cleared = true,
                objective = "",
                maxGoalRounds = 256,
                blockedReasonCode = null,
                blockedReasonMessage = null,
                roundsStarted = 0,
                updatedAt = now,
            )
            append(ctx, sid, cleared)
            disarm(sid)
            return true
        }
    }

    /**
     * 删除整份记录（仅用于「损坏到无法 CAS」的自救路径）。
     *
     * 不对外暴露成普通操作：正常清除走 [clear]（留墓碑、留历史）；这里是把损坏文件
     * 整个删掉，等于放弃可审计性，只在用户明确执行 /goal clear 且记录确实损坏时用。
     *
     * @return true = 确实删掉了一个文件
     */
    @Synchronized
    fun reset(ctx: Context, sid: String): Boolean {
        synchronized(writeLock) {
            disarm(sid)
            val f = fileOf(ctx, sid)
            return f.exists() && f.delete()
        }
    }

    /** 该 phase / activation 组合下真正有意义的命令（对齐 dsh command-goal 的 commandHint）。 */
    private fun commandHint(g: GoalSnapshot, armed: Boolean): String {
        if (g.phase == PHASE_ACTIVE) {
            return if (armed) "/goal edit <目标>、/goal pause、/goal clear"
            else "/goal edit <目标>、/goal resume、/goal clear"
        }
        return when (g.phase) {
            PHASE_PAUSED, PHASE_BLOCKED -> "/goal edit <目标>、/goal resume、/goal clear"
            PHASE_COMPLETE -> "/goal <目标>、/goal clear"
            else -> "/goal clear"
        }
    }

    @Synchronized
    fun toMarkdown(ctx: Context, sid: String): String {
        val g = get(ctx, sid) ?: return "当前会话还没有目标。发送 /goal <要做的事> 即可设置。"
        val activation = if (isArmed(sid)) ACTIVATION_ARMED else ACTIVATION_DISARMED
        val blocker = if (g.blockedReasonCode != null || g.blockedReasonMessage != null)
            "\n- 阻塞原因：" + (g.blockedReasonCode ?: "") + " — " + (g.blockedReasonMessage ?: "") else ""
        return "**当前目标** | " + g.phase + " | " + activation + " | r" + g.revision + " | " + g.id +
            "\n- 目标：" + g.objective +
            "\n- 轮次：" + g.roundsStarted + "/" + g.maxGoalRounds + blocker +
            "\n- 可用： " + commandHint(g, isArmed(sid))
    }
}
