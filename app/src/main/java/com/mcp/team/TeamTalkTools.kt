package com.mcp.team

import com.mcp.core.subagent.tool.SubagentToolBinding
import com.mcp.serialization.McpJson
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import java.io.File

/**
 * Agent 之间的主动沟通：`team_say` 一次广播给**当前在线的同队成员**（主控 + 活跃队友）。
 *
 * 为什么不是只有 `send_message`：send_message 要模型先知道对方是谁、逐个点名；
 * 团队协作里更常见的是「我在做 task-N，谁和我有关」「我交了，依赖它的可以走」这种一句话
 * 群发。没有群发入口时，模型倾向于闷头做自己的活 —— 这正是用户反馈的问题。
 *
 * ⚠️ 目标只选**在线**成员（主控 + RUNNING/PENDING 的子 Agent），绝不群发历史子会话：
 * 那些已经结算、只是能冷恢复的会话被叫醒，会平白多跑一轮、烧 token。
 */
object TeamTalkTools {

    /** 队内消息留档上限：超过就裁到最近这么多条，避免长期使用无限膨胀。 */
    private const val FEED_KEEP = 200
    private const val FEED_FILE_MAX_BYTES = 512 * 1024

    /** 一条持久化的队内消息（team_say 留档）。 */
    data class FeedMessage(
        val fromId: String,
        val fromName: String,
        val text: String,
        val at: Long,
    )

    private fun feedFile(ctx: android.content.Context, teamId: String): File {
        val safe = teamId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(ctx.filesDir, "team_messages_$safe.jsonl")
    }

    private fun appendFeed(
        ctx: android.content.Context,
        teamId: String,
        fromId: String,
        fromName: String,
        text: String,
    ) {
        runCatching {
            val f = feedFile(ctx, teamId)
            val line = buildJsonObject {
                put("from", fromId)
                put("name", fromName)
                put("text", text)
                put("at", System.currentTimeMillis())
            }.toString()
            f.appendText(line + "\n")
            if (f.length() > FEED_FILE_MAX_BYTES) {
                val lines = f.readLines()
                if (lines.size > FEED_KEEP) {
                    com.mcp.data.writeTextAtomically(
                        f,
                        lines.takeLast(FEED_KEEP).joinToString("\n", postfix = "\n"),
                    )
                }
            }
        }.onFailure {
            com.mcp.LogStore.w("TEAM", "队内消息落盘失败 teamId=$teamId err=" + it.message)
        }
    }

    /** 读最近队内消息；供 team_feed 与子 Agent 启动快照共用（单一读法）。 */
    fun recentMessages(
        ctx: android.content.Context,
        teamId: String,
        limit: Int = 20,
    ): List<FeedMessage> {
        val f = feedFile(ctx, teamId)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { line ->
                if (line.isBlank()) return@mapNotNull null
                val obj = McpJson.parseToJsonElement(line).jsonObject
                FeedMessage(
                    fromId = (obj["from"] as? JsonPrimitive)?.content.orEmpty(),
                    fromName = (obj["name"] as? JsonPrimitive)?.content.orEmpty(),
                    text = (obj["text"] as? JsonPrimitive)?.content.orEmpty(),
                    at = (obj["at"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L,
                )
            }.takeLast(limit.coerceAtLeast(1))
        }.getOrElse {
            com.mcp.LogStore.w("TEAM", "队内消息读取失败 teamId=$teamId err=" + it.message)
            emptyList()
        }
    }

    fun sayTool(): ToolDef = tool("team_say") {
        description = "在团队里喊一声（群发给当前在线的同队成员：主控 + 活跃队友）。" +
            "**主动沟通**：认领任务后报备、交付后交接、卡住/发现冲突时求助，各用一次；" +
            "一两句话说清「我是谁 / 在做哪条 / 需要别人做什么」。对方会在下一轮或闲置时收到。" +
            "只看某个队友或要对某个人说，用 send_message(agent_id=...)。" +
            "不要发闲聊、不要重复任务板里已有的大段内容。"
        string("message") {
            description = "要群发的话（1–3 句）。例：我认领了 task-3（改 AgentOrchestrator），" +
                "写范围 app/.../agent；有重叠或依赖请直接找我。"
        }
        handler { args ->
            val text = (args["message"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@handler errorJson("缺少 message")
            // 不设长度上限：用户明确要求「不做限制」（长文自己用 team_task_update 写板子更好，
            // 但那是建议不是闸门）。
            val c = TeamTaskTools.callerProvider()
                ?: return@handler errorJson("拿不到当前会话，team_say 不可用（团队未启用或会话上下文缺失）")
            withContext(Dispatchers.IO) {
                runCatching {
                    val sender = c.callerId
                    val root = c.teamId
                    val senderLabel = if (sender == root) "主控" else (c.nameOf(sender) ?: sender.take(8))
                    // 先留档再投递：离线/后加入的成员之后 team_feed 还能补看。
                    appendFeed(c.ctx, c.teamId, sender, senderLabel, text)
                    // 活跃成员：仍在跑且属于本团队的子会话。
                    //
                    // ⚠️ 判据必须是**子会话索引 + isRunning**，不能用 AgentTaskRegistry：
                    //   那个注册表只有 AgentOrchestrator 的任务（agent_workflow / delegate）才会写，
                    //   而 `subagent` 工具走的是 SubagentManager 激活（不进 AgentTaskRegistry）。
                    //   用 AgentTaskRegistry 判在线 → 主控用 subagent 派的队友一个都看不见 →
                    //   team_say 永远回 delivered=0「当前没有其他在线队友」（实测：ce2393f0 明明在跑）。
                    val runtime = com.mcp.composition.SubagentRegistry.runtimeOrNull()
                    val teamChildren = com.mcp.agent.subagent.ChildSessionIndex.all()
                        .filter { TeamRoot.of(it.childId) == root }
                    val active = teamChildren
                        .filter { runtime?.isRunning(it.childId) == true }
                        .map { it.childId }
                    // 子 Agent → 父会话：根对深度 1 有效；更深时直发父会话（sendToParent），
                    // 不直发根（根不是它的直接父会话，sendMessage 会当成父→子去冷恢复根会话）。
                    val senderParent = teamChildren.firstOrNull { it.childId == sender }?.parentSessionId
                        ?: com.mcp.agent.AgentTaskRegistry.list()
                            .firstOrNull { it.sessionId == sender }?.parentSessionId
                    val targets = LinkedHashSet<String>().apply {
                        if (!senderParent.isNullOrBlank() && senderParent != sender) add(senderParent)
                        addAll(active)
                    }.filter { it != sender }
                    if (targets.isEmpty()) {
                        return@runCatching buildJsonObject {
                            put("delivered", 0)
                            put(
                                "note",
                                "已记入队内消息（team_feed 可查），但当前没有其他在线队友；" +
                                    "等队友上线后可以直接看到，或把进度写进 team_task_update",
                            )
                        }.toString()
                    }
                    val body = "[团队消息] $senderLabel: $text"
                    val delivered = ArrayList<String>()
                    val failed = ArrayList<String>()
                    for (t in targets) {
                        runCatching { SubagentToolBinding.require().sendMessage(sender, t, body) }
                            .onSuccess { delivered += t.take(8) }
                            .onFailure { failed += t.take(8) + ": " + (it.message ?: "?") }
                    }
                    buildJsonObject {
                        put("delivered", delivered.size)
                        put("targets", targets.size)
                        put("message", "已群发给 " + delivered.size + "/" + targets.size + " 个在线成员")
                        putJsonArray("ok") { delivered.forEach { add(it) } }
                        if (failed.isNotEmpty()) putJsonArray("failed") { failed.forEach { add(it) } }
                    }.toString()
                }.getOrElse { errorJson("发不出去：" + (it.message ?: it::class.simpleName ?: "未知错误")) }
            }
        }
    }

    private fun errorJson(message: String): String = buildJsonObject {
        put("error", message)
    }.toString()

    /** 读队内消息留档：解决「新加入 / 离线回来的队友看不到之前说过什么」。 */
    fun feedTool(): ToolDef = tool("team_feed") {
        description = "读队内最近消息（team_say 的持久留档）。新加入或离线回来的队友也能看到历史；" +
            "开工前、交付前各看一次，别各干各的。只看某人可配合 send_message 点名。"
        integer("limit") {
            description = "最多返回多少条（默认 20，最大 50）"
            required = false
        }
        handler { args ->
            val c = TeamTaskTools.callerProvider()
                ?: return@handler errorJson("拿不到当前会话，team_feed 不可用（团队未启用或会话上下文缺失）")
            val limit = ((args["limit"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 20)
                .coerceIn(1, 50)
            withContext(Dispatchers.IO) {
                val messages = recentMessages(c.ctx, c.teamId, limit)
                buildJsonObject {
                    put("count", messages.size)
                    putJsonArray("messages") {
                        messages.forEach { m ->
                            add(
                                buildJsonObject {
                                    put("from", m.fromId)
                                    put("name", m.fromName)
                                    put("text", m.text)
                                    put("at", m.at)
                                },
                            )
                        }
                    }
                }.toString()
            }
        }
    }
}
