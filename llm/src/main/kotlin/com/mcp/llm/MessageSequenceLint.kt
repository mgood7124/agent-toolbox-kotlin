package com.mcp.llm

/**
 * OpenAI 兼容端点的消息序列**结构校验**（纯函数，可单测）。
 *
 * 为什么需要它：这类违规在上游只回一句 `invalid_request_error`，不指出位置，
 * 而本仓的请求形状由好几层拼装（fork 快照 + 工具结果回填 + 任务消息追加），
 * 出了错只能靠肉眼数 35 条消息的首角色——这正是子 Agent 全线400 定位花掉三轮的原因。
 * 把规则写成可执行检查，违规就变成一个**名字**而不是一句猜测。
 *
 * 检查项（按 OpenAI Chat Completions 的硬性要求，宽松网关也基本都守）：
 * 1. `leading_non_user`：非 system 的首条必须是 user；
 * 2. `orphan_tool`：tool 消息的 `tool_call_id` 必须匹配**前面某个尚未被满足**的 assistant tool_call；
 * 3. `unanswered_tool_call`：assistant 的 tool_calls 必须紧跟对应的 tool 消息（缺一个就非法）；
 * 4. `empty_tool_call_id`：tool 消息缺 `tool_call_id`；
 * 5. `empty_tool_call_name`：tool_call 的 function.name 为空。
 *
 * 不检查的（合法但个别网关挑剔，交给 [diagnose] 一并报出而不是判错）：
 * 连续同角色消息、assistant 的 content 为空串。
 */
object MessageSequenceLint {

    /** 一条违规。 [at] 是消息下标，[detail] 便于人眼定位。 */
    data class Violation(val rule: String, val at: Int, val detail: String) {
        override fun toString(): String = "$rule@$at($detail)"
    }

    /** 完整报告：违规列表 + 若干统计（用于诊断文本，一次把形状说全）。 */
    data class Report(
        val violations: List<Violation>,
        val stats: Map<String, String>,
    ) {
        val ok: Boolean get() = violations.isEmpty()
    }

    fun lint(messages: List<ChatMessage>): List<Violation> {
        val out = mutableListOf<Violation>()
        val body = messages.withIndex().filter { it.value.role != "system" }
        if (body.isEmpty()) return out
        if (body.first().value.role != "user") {
            out.add(Violation("leading_non_user", body.first().index, body.first().value.role))
        }
        // 已被声明过的 tool_call id（查重用）。
        val seenCallIds = HashSet<String>()
        // 未被满足的 tool_call id → 它声明时的下标
        val pending = LinkedHashMap<String, Int>()
        for ((i, m) in messages.withIndex()) {
            when (m.role) {
                "assistant" -> {
                    val calls = m.toolCalls.orEmpty()
                    for (tc in calls) {
                        if (tc.id.isBlank()) out.add(Violation("empty_tool_call_id", i, "assistant"))
                        // 重复 id：空 id 在 JSON 里是同一个 null，两条就会被上游判成
                        // `duplicate tool call ID null` 整单拒绝。这里也报一次，便于定位来源。
                        else if (tc.id in seenCallIds) out.add(Violation("duplicate_tool_call_id", i, tc.id))
                        if (tc.function.name.isBlank()) {
                            out.add(Violation("empty_tool_call_name", i, tc.id))
                        }
                        if (tc.id.isNotBlank()) {
                            pending[tc.id] = i
                            seenCallIds += tc.id
                        }
                    }
                }
                "tool" -> {
                    val id = m.toolCallId.orEmpty()
                    if (id.isBlank()) {
                        out.add(Violation("empty_tool_call_id", i, "tool"))
                    } else if (!pending.containsKey(id)) {
                        out.add(Violation("orphan_tool", i, id))
                    } else {
                        pending.remove(id)
                    }
                }
            }
        }
        for ((id, at) in pending) out.add(Violation("unanswered_tool_call", at, id))
        return out
    }

    /**
     * 一次给全：违规 + 统计（首角色、连续同角色、assistant 轮数、cache 断点数）。
     *
     * 统计项刻意包含 `cache_control` 的**开关状态**——它不在messages 里，
     * 但「网关不认cache_control」是 400 的一大来源，必须能一眼看见。
     */
    fun diagnose(messages: List<ChatMessage>, promptCacheEnabled: Boolean): Report {
        val body = messages.filter { it.role != "system" }
        var consecutive = 0
        for (i in 1 until body.size) if (body[i].role == body[i - 1].role) consecutive++
        val stats = linkedMapOf(
            "msgs" to messages.size.toString(),
            "firstRole" to (body.firstOrNull()?.role ?: "none"),
            "roles" to messages.groupingBy { it.role }.eachCount().toString(),
            "toolCalls" to messages.sumOf { it.toolCalls?.size ?: 0 }.toString(),
            "consecutiveSameRole" to consecutive.toString(),
            "emptyAssistantContent" to messages.count { it.role == "assistant" && it.toolCalls.isNullOrEmpty() && it.content.isNullOrBlank() }.toString(),
            "promptCacheOn" to promptCacheEnabled.toString(),
            "cacheBreakpoints" to messages.count { !it.cacheControl.isNullOrBlank() }.toString(),
            // 下一项是 400 的第三类来源：请求关着思考却回传了 reasoning_content。
            "reasoningMsgs" to messages.count { !it.reasoning.isNullOrBlank() }.toString(),
        )
        return Report(lint(messages), stats)
    }
}
