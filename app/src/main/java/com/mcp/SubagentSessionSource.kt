package com.mcp

import com.mcp.agent.subagent.ChildSessionIndex
import com.mcp.composition.SubagentRegistry
import com.mcp.core.chat.ChatMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 子 Agent 会话接进**主链路**的那一层（见 [SessionSource]）。
 *
 * 它只回答三个问题：这个子会话有哪些消息、发一句话等于什么、删掉等于什么。
 * 页面、历史加载、发送按钮、停止、重命名、删除——**全部是主会话那一份实现**，
 * 这里一行 UI 代码都没有，也不该有。
 */
class SubagentSessionSource(
    private val childId: String,
    override val parentSessionId: String,
) : SessionSource {

    /** 子会话日志里的 user/assistant 消息，按时间顺序。 */
    override fun history(): List<ChatMessage> {
        val out = ArrayList<ChatMessage>()
        // tool/call 与 tool/result 是**成对**的事件：先记下 call，等 result 到齐再拼成卡片。
        val pending = LinkedHashMap<String, JsonObject>()
        for (line in ChildSessionIndex.rawEvents(childId)) {
            val ev = runCatching { Json.parseToJsonElement(line) }.getOrNull() as? JsonObject ?: continue
            val type = (ev["type"] as? JsonPrimitive)?.safeContent()
            // 工具调用按「卡片」形态还原：content 留空，由 chat.html 的
            // m.toolCall 分支渲染成可折叠的工具卡片（与主会话同一套）。
            if (type == "tool/call") {
                val data = ev["data"] as? JsonObject ?: continue
                pending[(data["callId"] as? JsonPrimitive)?.safeContent().orEmpty()] = data
                continue
            }
            if (type == "tool/result") {
                val data = ev["data"] as? JsonObject ?: continue
                val call = pending.remove((data["callId"] as? JsonPrimitive)?.safeContent().orEmpty()) ?: continue
                out.add(
                    ChatMessage(
                        isUser = false,
                        content = "",
                        toolCall = com.mcp.core.chat.ToolCallData(
                            id = (call["callId"] as? JsonPrimitive)?.safeContent().orEmpty(),
                            name = (call["name"] as? JsonPrimitive)?.safeContent().orEmpty(),
                            arguments = (call["arguments"] as? JsonPrimitive)?.safeContent().orEmpty(),
                            result = (data["result"] as? JsonPrimitive)?.safeContent().orEmpty(),
                        ),
                    )
                )
                continue
            }
            val isUser = when (type) {
                "user/message" -> true
                "assistant/message" -> false
                else -> continue
            }
            val msg = (ev["data"] as? JsonObject)?.get("message") as? JsonObject ?: continue
            val content = (msg["content"] as? JsonPrimitive)?.safeContent().orEmpty()
            if (content.isBlank()) continue
            out.add(ChatMessage(isUser = isUser, content = content))
        }
        return out
    }

    /** 追加一轮任务；已结算的子会话会被冷恢复拉起来（与主会话「已结束会话继续聊」同义）。 */
    override suspend fun send(text: String) {
        val runtime = SubagentRegistry.runtimeOrNull()
            ?: error("子 Agent 运行时未就绪")
        runtime.sendMessage(parentSessionId, childId, text)
    }

    /** 删除：先让它彻底出册（否则它还会往一个已删的文件里追加），再删日志。 */
    override suspend fun delete(): Boolean {
        val runtime = SubagentRegistry.runtimeOrNull()
        if (runtime?.isRunning(childId) == true) runCatching { runtime.forget(childId) }
        return ChildSessionIndex.delete(childId)
    }

    /**
     * 是否还在跑：直接问运行时（驻留且未进入关闭事务）。
     *
     * 派发后的轮询要靠它区分「子 Agent 冷启动那段静默」和「真的干完了」——
     * 只看有没有新内容的话，首 token 到达前会被误判成结束，输入框提前解锁。
     * 运行时未就绪时按 false 处理（宁可多等一轮空闲窗口，也不提前收尾）。
     */
    override fun isActive(): Boolean =
        SubagentRegistry.runtimeOrNull()?.isRunning(childId) == true

    /**
     * 订阅新事件（对齐主 Agent 的推送，见 [SubagentEventBus]）。
     *
     * **不轮询**：此前每 400ms 全量重读 jsonl —— 既慢（子 Agent 一段话写完才有一条事件，
     * 平均要等 200ms）又贵（每次都把整个日志解析一遍，O(n) 变 O(n²)）。
     *
     * 直接订阅即可，不预先判断「此刻有没有别的监听者」：调用方是先 subscribe 才收通知，
     * 用 hasListeners 做闸门会永远把自己挡在门外。
     */
    override fun onAppend(cb: () -> Unit): (() -> Unit)? =
        com.mcp.agent.subagent.SubagentEventBus.subscribe(childId, cb)

    private fun JsonPrimitive.safeContent(): String = try { content } catch (e: Exception) { "" }
}
