package com.mcp

import android.content.Context
import com.mcp.ptc.currentRunCodeSessionId
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import com.mcp.serialization.McpJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive

/**
 * LLM 可调用的会话级目标工具：查看 / 创建 / 更新目标。
 *
 * 权限模型对齐 deepseek-harness 的 `dsh-tool-goal`（见其 authority.ts）：
 *  - get_goal：无门槛，只读；
 *  - create_goal / edit / pause / resume：必须**真人直接发起**的轮次；
 *  - complete：真人轮次，或「当前这一轮正好是该目标的续跑轮」；
 *  - blocked：同 complete，且同一阻塞条件必须已经连续存在至少 [BLOCKED_AFTER_ROUNDS] 轮；
 *  - 模型不能 resume 一个 paused 目标 —— paused 是人按下的暂停，只有人能解除。
 */

private fun sessionId(): String = currentRunCodeSessionId() ?: "main"

/**
 * 目标写入成功后通知前端重画目标条。
 *
 * 放在工具层而不是 GoalStore：Store 是纯持久化，不反向依赖 ChatBridge（同 TodoTools）。
 * 通知失败不能影响工具结果——目标条晚一拍刷新，比让模型以为创建失败要好。
 */
private fun notifyGoalPanel() {
    runCatching { ChatBridge.notifyGoalChanged() }
}

/** 授权来源（对齐 dsh 的 GoalToolAuthority）。 */
private const val AUTH_DIRECT_HUMAN = "direct-human"
private const val AUTH_GOAL_ROUND = "goal-round"

/** 模型自报 blocked 前至少要跑够的目标轮数（dsh 的 blockedAfterConsecutiveRounds 默认 3）。 */
private const val BLOCKED_AFTER_ROUNDS = 3

/*
 * 这一轮是不是「真人直接发起」的轮次。
 *
 * 为什么要这道闸：目标一旦由模型自己随手建起来，它就能宣布「我要长期干这件事」，
 * 然后靠自动续跑一轮轮跑下去，而用户从没同意过。dsh 把 create_goal / edit / pause /
 * resume 限制成 direct-human，正是这条理由。
 *
 * 判定口径：本轮最后一条用户消息不是运行时注入的机器消息（排队/插话/后台通知/
 * 运行时上下文都属于非人类直说，见 PendingMessageSource）。子 Agent 会话一律不算
 * （dsh：`session.header.origin === 'subagent'` 直接拒绝）。
 *
 * 读不到会话态时**按非真人处理**（fail-closed）：宁可让模型多问一句，也不要因为
 * 一次状态缺失就凭空造出一个无人授权的自跑目标。
 */
private fun isDirectHumanRound(): Boolean {
    val sid = currentRunCodeSessionId() ?: return false
    if (com.mcp.ChatBridge.isSubagentSession(sid)) return false
    val st = com.mcp.ChatBridge.goalRoundStateOf(sid) ?: return false
    return st.lastUserSource == com.mcp.core.chat.PendingMessageSource.USER
}

/** 要求真人轮次，否则抛出可读错误（由 handler 的 runCatching 转成 error JSON）。 */
private fun requireDirectHuman(operation: String) {
    if (!isDirectHumanRound()) {
        throw IllegalStateException("$operation 只能由用户直接要求时调用（当前轮不是真人发起的）")
    }
}

/** 当前这一轮若正是该目标的续跑轮，返回它的预留凭据；否则 null。 */
private fun currentGoalTicket(): GoalDriver.RoundTicket? = currentRunCodeSessionId()?.let {
    com.mcp.ChatBridge.goalRoundTicketOf(it)
}

/**
 * 解析 complete / blocked 的授权来源。
 *
 * dsh 的口径是「真人直说，或**精确的这一轮**目标续跑」。只比对 goal id + revision 不够：
 * 同 revision 下也可能有旧的排队轮（roundsStarted 已经推进过），所以轮次号也要对得上。
 */
private fun completionAuthority(goal: GoalStore.GoalSnapshot): String {
    if (isDirectHumanRound()) return AUTH_DIRECT_HUMAN
    val t = currentGoalTicket()
    if (t != null && t.goalId == goal.id && t.revision == goal.revision && t.round == goal.roundsStarted) {
        return AUTH_GOAL_ROUND
    }
    throw IllegalStateException("complete/blocked 需要用户直接发起的轮次，或当前这个目标轮")
}

fun getGoal(context: Context): ToolDef = tool("get_goal") {
    description = "读取当前会话的长期目标（JSON）：含 update_goal 需要的 goal_id / revision、轮次进度与 " +
        "activation（armed=会自动续跑；disarmed=已停止，此时用户说「继续」应调用 update_goal action=resume 重新授权）。" +
        "无目标时返回 {\"goal\":null}。"
    handler {
        withContext(Dispatchers.IO) {
            runCatching {
                val sid = sessionId()
                goalJson(GoalStore.get(context, sid), GoalStore.isArmed(sid))
            }.getOrElse { e -> """{"error":"获取目标失败: ${err(e)}"}""" }
        }
    }
}

fun createGoal(context: Context): ToolDef = tool("create_goal") {
    description = "为当前会话创建可跨自动续跑轮次的持久目标。用户直接提出的长期任务即使没说「目标」也可以创建；" +
        "单轮任务不要创建。已有未完成目标时会被拒绝——改内容请用 update_goal action=edit。"
    string("objective") {
        description = "目标内容（从用户请求里提炼出的具体完成条件）"
    }
    integer("max_goal_rounds") {
        description = "自动续跑的最大轮数，省略时用部署默认值 256"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                requireDirectHuman("create_goal")
                val objective = args.jsonPrimitiveText("objective", "create_goal")
                // 省略上限 = 用默认 256；给了就必须是正整数（dsh 在领域边界拒绝非正数，
                // 这里提前拒绝是为了给出「参数错了」而不是「目标已存在」这种误导性错误）。
                val rawRounds = args["max_goal_rounds"]?.jsonPrimitive?.content?.toIntOrNull()
                // 注意用 if/else 而不是 when 条件式：后者不会把 Int? 智能转换成 Int。
                val maxRounds = if (rawRounds == null) 256 else {
                    if (rawRounds <= 0) {
                        throw IllegalArgumentException("max_goal_rounds 必须是正整数，收到 $rawRounds")
                    }
                    rawRounds
                }
                goalJson(GoalStore.create(context, sessionId(), objective, maxRounds), armed = true)
            }.onSuccess { notifyGoalPanel() }.getOrElse { e -> """{"error":"创建目标失败: ${err(e)}"}""" }
        }
    }
}

fun updateGoal(context: Context): ToolDef = tool("update_goal") {
    description = "更新当前会话的目标：edit（改内容/轮数）、pause、resume、complete、blocked。必须传 goal_id 和当前 " +
        "revision 防止旧编号覆盖。edit/pause/resume 只能由用户直接要求；用户说「继续 / 接着做」时用 resume 重新授权" +
        "（会话重启或被打断后目标会变成 disarmed，不会再自动续跑）。complete/blocked 也可以在目标续跑轮里调用；" +
        "blocked 还要求同一阻塞条件已连续存在至少 $BLOCKED_AFTER_ROUNDS 轮。"
    string("goal_id") {
        description = "目标 ID（从 get_goal/create_goal 的返回里取）"
    }
    integer("revision") {
        description = "当前目标 revision（每次变更后递增）"
    }
    string("action") {
        description = "操作：edit、pause、resume、complete、blocked"
        enumValues = listOf("edit", "pause", "resume", "complete", "blocked", "block")
    }
    string("objective") {
        description = "新目标内容（仅 edit 使用）"
        required = false
    }
    integer("max_goal_rounds") {
        description = "新最大轮数（仅 edit 使用）"
        required = false
    }
    string("blocked_reason") {
        description = "阻塞说明（仅 blocked 使用）：那个跨轮持续存在、让你无法推进的具体条件"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val sid = sessionId()
                val id = args.jsonPrimitiveText("goal_id", "update_goal")
                val revision = args["revision"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: throw IllegalArgumentException("缺少整数参数 revision")
                val action = args.jsonPrimitiveText("action", "update_goal")
                val objective = args["objective"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val rawMaxRounds = args["max_goal_rounds"]?.jsonPrimitive?.content?.toIntOrNull()
                if (rawMaxRounds != null && rawMaxRounds < 0) {
                    throw IllegalArgumentException("max_goal_rounds 必须是非负整数，收到 $rawMaxRounds")
                }
                // dsh 把 0 当作「没给」（严格 schema 的空填充），负数才算错。
                val maxRounds = rawMaxRounds?.takeIf { it > 0 }
                val blockedReason = args["blocked_reason"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }

                when (action) {
                    "edit" -> {
                        requireDirectHuman("edit")
                        if (objective == null && maxRounds == null) {
                            throw IllegalArgumentException("edit 至少需要 objective 或 max_goal_rounds 之一")
                        }
                        goalJson(GoalStore.edit(context, sid, id, revision, objective, maxRounds), GoalStore.isArmed(sid))
                    }
                    "pause" -> {
                        requireDirectHuman("pause")
                        goalJson(GoalStore.pause(context, sid, id, revision), armed = false)
                    }
                    "resume" -> {
                        requireDirectHuman("resume")
                        val cur = requireCurrent(context, sid, id, revision)
                        // 模型不能替人解除 paused：那是用户按下的暂停。
                        // 它能在真人轮里做的是「重新武装一个 active 但 disarmed 的目标」（会话重启后）。
                        if (cur.phase == GoalStore.PHASE_PAUSED) {
                            throw IllegalStateException("模型不能恢复已 paused 的目标；请让用户执行 /goal resume")
                        }
                        goalJson(GoalStore.resume(context, sid, id, revision), armed = true)
                    }
                    "complete" -> {
                        val cur = requireCurrent(context, sid, id, revision)
                        val authority = completionAuthority(cur)
                        val g = GoalStore.complete(context, sid, id, revision)
                        // 收尾指令只在「自动续跑轮」里下发：真人轮里人就在场，
                        // 告诉模型「这轮自动运行结束、不要再调工具」反而是错的（dsh 也只在 goal-round 下发）。
                        if (authority == AUTH_GOAL_ROUND) {
                            goalJson(g, armed = false) + "\n" + wrapupText("complete", g.objective)
                        } else {
                            goalJson(g, armed = false)
                        }
                    }
                    "blocked", "block" -> {
                        if (blockedReason == null) {
                            throw IllegalArgumentException("action=blocked 必须提供 blocked_reason（具体阻塞条件）")
                        }
                        val cur = requireCurrent(context, sid, id, revision)
                        val authority = completionAuthority(cur)
                        if (authority == AUTH_GOAL_ROUND && cur.roundsStarted < BLOCKED_AFTER_ROUNDS) {
                            throw IllegalStateException(
                                "blocked 需要同一阻塞条件连续至少 $BLOCKED_AFTER_ROUNDS 个目标轮；" +
                                    "当前是第 ${cur.roundsStarted} 轮，请继续推进或按现状收尾",
                            )
                        }
                        val g = GoalStore.block(context, sid, id, revision, GoalStore.CODE_MODEL_REPORTED, blockedReason)
                        if (authority == AUTH_GOAL_ROUND) {
                            goalJson(g, armed = false) + "\n" + wrapupText("blocked", g.objective, blockedReason)
                        } else {
                            goalJson(g, armed = false)
                        }
                    }
                    else -> throw IllegalArgumentException("未知 action：$action")
                }
            }.onSuccess { notifyGoalPanel() }.getOrElse { e -> """{"error":"更新目标失败: ${err(e)}"}""" }
        }
    }
}

/** 读出当前目标并核对引用；引用过期时给出比 GoalStore 更贴近工具调用的说明。 */
private fun requireCurrent(
    context: Context,
    sid: String,
    id: String,
    revision: Int,
): GoalStore.GoalSnapshot {
    val cur = GoalStore.get(context, sid) ?: throw IllegalStateException("当前会话没有目标")
    if (cur.id != id || cur.revision != revision) {
        throw IllegalStateException("目标引用过期：当前是 ${cur.id} r${cur.revision}，收到 $id r$revision")
    }
    return cur
}

/**
 * 收尾指令（对齐 dsh 的 `<goal_complete>` / `<goal_blocked>` 块）。
 *
 * dsh 用 `deferContext` 追加一条独立的 user 消息；本工程没有那个通道，改成随工具结果
 * 一起下发 —— 模型本来就要读这段结果，紧接着看到「现在写收尾消息、不要再调工具」，
 * 效果等价，且不需要把目标状态塞进会话历史。
 */
private fun wrapupText(action: String, objective: String, blockedReason: String? = null): String {
    val heading = "Objective: " + McpJson.encodeToString(objective)
    return if (action == "complete") {
        "<goal_complete>\n$heading\n" +
            "The goal is marked complete and this autonomous run is ending. Write the closing message to the " +
            "user now: state the outcome, summarize what was done and how it was verified, and point to the " +
            "concrete results (files, commits, or other artifacts). Note anything the user should review or do " +
            "next. Address the user directly. Do not call any more tools in this run; further work waits for " +
            "the user's next instruction.\n</goal_complete>"
    } else {
        "<goal_blocked>\n$heading\nBlocked: " + McpJson.encodeToString(blockedReason ?: "") + "\n" +
            "The goal is marked blocked and this autonomous run is ending. Write the closing message to the " +
            "user now: state what has been completed so far, describe the concrete blocking condition and what " +
            "you tried, and say exactly what you need from the user to continue. Address the user directly. Do " +
            "not call any more tools in this run; further work waits for the user's next instruction.\n</goal_blocked>"
    }
}

private fun Map<String, kotlinx.serialization.json.JsonElement>.jsonPrimitiveText(key: String, tool: String): String {
    val v = this[key]?.jsonPrimitive?.content?.trim().takeUnless { it.isNullOrEmpty() }
        ?: throw IllegalArgumentException("$tool 缺少必填参数 $key")
    return v
}

/** 目标视图：字段名与嵌套形状对齐 dsh tool-goal 的紧凑 JSON。 */
private fun goalJson(g: GoalStore.GoalSnapshot?, armed: Boolean): String {
    if (g == null) return """{"goal":null}"""
    fun esc(s: String) = McpJson.encodeToString(s)
    val reason = if (g.blockedReasonCode == null || g.blockedReasonMessage == null) "null"
    else "{\"code\":" + esc(g.blockedReasonCode!!) + ",\"message\":" + esc(g.blockedReasonMessage!!) + "}"
    val activation = if (armed) GoalStore.ACTIVATION_ARMED else GoalStore.ACTIVATION_DISARMED
    return "{\"goal\":{" +
        "\"id\":" + esc(g.id) +
        ",\"revision\":" + g.revision +
        ",\"objective\":" + esc(g.objective) +
        ",\"phase\":" + esc(g.phase) +
        ",\"roundsStarted\":" + g.roundsStarted +
        ",\"maxGoalRounds\":" + g.maxGoalRounds +
        ",\"blockedReason\":" + reason +
        "},\"activation\":" + esc(activation) + "}"
}

private fun err(e: Throwable): String =
    e.message?.take(200)?.replace('"', '\'')?.replace('\n', ' ') ?: e::class.java.simpleName
