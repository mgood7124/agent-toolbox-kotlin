package com.mcp.llm

/**
 * OpenAI 兼容端点的消息序列**结构修复**（纯函数，可单测）。
 *
 * 为什么需要它：[MessageSequenceLint] 只负责**报**出违规，报完没有任何人修，
 * 于是坏序列被每一轮原样重发 —— 上游回一句 `An assistant message with 'tool_calls'
 * must be followed by tool messages responding to each 'tool_call_id'`，会话从此
 * **永久 400**，只能新建会话才能恢复。这里把违规变成**可执行的修复**，
 * 让请求在发出前就已经合法。
 *
 * 与 lint 的分工：lint 是**判据**（违规有名字），本对象是**动作**（按名字修）。
 * 修完仍不合法说明修复逻辑本身有漏，调用方应拒绝发送而不是把已知非法的报文送上去。
 *
 * 修复规则：
 * 0. `empty_tool_call_id` → **补一个唯一 id**（不是丢弃）。空 id 在 JSON 里都是同一个 null，
 *    两条即触发上游 `duplicate tool call ID null` 而整单 400（线上事故）；
 *    补 id 保留调用本身的信息，成对改写 assistant 与 tool 两侧；
 * 1. `empty_tool_call_name` → 丢弃该 tool_call，**并连带丢弃**
 *    认领它的 tool 消息（成对丢弃，绝不留半对）；
 * 2. `orphan_tool` → 没有任何 open tool_call 认领的 tool 消息，丢弃；
 * 3. `unanswered_tool_call` → 补一条骨架 tool 消息（写明调用被中断），
 *    而不是删掉这条 tool_call —— 删掉会让模型忘记自己发起过该调用；
 * 4. `leading_non_user` → 首条非 system 消息之前补一条骨架 user 消息。
 *
 * 不做「按顺序重绑 id」：脏数据里 id 对不上时，错配一对会把绑定关系永久写歪，
 * 而补骨架 + 丢孤儿的信息损失可以接受。宁可少信息，不要错信息。
 */
object MessageSequenceRepair {

    /** 最近一次 [repair] 做过的动作。放在对象上是为了不改动 [Result] 的对外形状（调用方只关心 messages）。 */
    @Volatile
    var lastApplied: List<String> = emptyList()
        private set

    /** 骨架 tool 消息的正文（中英都写，避免模型把占位当成真实结果）。 */
    private const val SYNTHETIC_TOOL_CONTENT =
        "[synthetic] 该工具调用在上一轮被中断，没有产生结果；如需继续请重新调用。"

    /** 骨架 user 消息的正文。 */
    private const val SYNTHETIC_USER_CONTENT =
        "[synthetic] （此前对话记录不完整，此处补一条占位提问以维持消息序列合法。）"


    /**
     * 修复一条待发送的消息序列，返回**保证合法**的新列表。
     *
     * 接 [ChatMessage] 而不是序列化后的 JSON：请求形状由好几层拼装（fork 快照 +
     * 工具结果回填 + 任务追加），唯一共同接缝就是这份 `List<ChatMessage>`；
     * 在这里修，一个点堵死所有来源，且修完还能被上层继续复用（不需要再反序列化）。
     */
    fun repair(messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.isEmpty()) {
            lastApplied = emptyList()
            return messages
        }
        val applied = ArrayList<String>()

        // ── 第零步：给「空 id」的 tool_call 补上唯一 id ──────────────────────
        //    背景（线上 400：`input[197].tool_calls: duplicate tool call ID null`）：
        //    Responses API（以及我们自己拼 arm/重试的路径）会产出 `id` 为 null 的 tool_call。
        //    这些 null 在 JSON 里是**同一个** null：只要有两条，上游就判定「重复的 tool call id」并整单拒绝。
        //    第一步只丢「空 name」的调用，空 id 会原样留下来，于是这条坏数据每轮重发、永久 400。
        //    这里把每个空 id 换成由「位置 + 序号」决定的稳定串：同一轮内唯一，且跨轮重放时值不变
        //    （前缀缓存友好，也避免每次都产生新 id 把缓存全打掉）。
        //    assistant 的 tool_call.id 与 tool 消息的 toolCallId 必须**成对**改写，否则配对会散。
        val usedIds = HashSet<String>()
        // 只登记「保留下来」的 id：重复出现的非空 id 第二次起会被下面重新分配，
        // 若先全部登记，新 id 会跳过这些值、而旧值仍重复留在报文里。
        messages.forEach { m ->
            m.toolCalls?.forEach { tc ->
                if (tc.id.isNotBlank() && !usedIds.contains(tc.id)) usedIds += tc.id
            }
            m.toolCallId?.takeIf { it.isNotBlank() }?.let { if (!usedIds.contains(it)) usedIds += it }
        }
        var slot = 0
        fun freshId(): String {
            var id: String
            do {
                slot++
                id = "call_gen_$slot"
            } while (!usedIds.add(id))
            return id
        }
        // 只给「成对出现」的空 id 补号；**只出现一次**的空 id 仍走第一步丢弃（等价旧行为）。
        //
        // 为什么区分：上游报的是 `duplicate ... null`，真正的伤害来自「多个 null 撞成同一个 id」。
        // 孤零零一条空 id 不会触发这个问题，丢弃它对语义的损失最小（也保持与历史行为一致，
        // 免得把本来会被剔掉的半个调用强行留下来、再诱发配对问题）。
        // 只有「多个**未配对**的空 id 调用」才会在 JSON 里撞成同一个 null → 上游报 duplicate。
        // 必须排除「已被某条 tool 消息认领」的空 id：`ToolCall("") + tool("")` 这一对里，
        // toolCallId 为空是正常的本地形态（两侧都空 = 互相认领），配对不产生重复。
        val claimedBlankCalls = messages.sumOf { m -> m.toolCalls?.count { it.id.isBlank() } ?: 0 }
        val blankToolMsgs = messages.count { it.role == "tool" && it.toolCallId.isNullOrBlank() }
        // 认领是按顺序的：每条空 id 的 tool 消息消化掉一条空 id 的调用。
        val unclaimedBlankCalls = (claimedBlankCalls - blankToolMsgs).coerceAtLeast(0)
        val repairEmptyIds = unclaimedBlankCalls > 1
        val idFixed = if (!repairEmptyIds) messages else messages.map { m ->
            var changed = false
            val calls = m.toolCalls?.map {
                if (it.id.isBlank()) {
                    changed = true
                    val nid = freshId()
                    applied += "gen_tool_call_id(blank)"
                    it.copy(id = nid)
                } else {
                    it
                }
            }
            val tid = m.toolCallId
            if (m.role == "tool" && tid.isNullOrBlank()) {
                changed = true
                val nid = freshId()
                applied += "gen_tool_message_id(at=" + slot + ")"
                m.copy(toolCalls = calls, toolCallId = nid)
            } else if (changed) {
                m.copy(toolCalls = calls)
            } else {
                m
            }
        }
        val normalized = idFixed

        // ── 第一步：剔掉非法 tool_call 及其认领的 tool 消息 ─────────────────
        //    空 name 的调用在原实现里被「跳过」却把 tool 消息留着，正是 400 的直接来源。
        val droppedIds = HashSet<String>()
        val keptCalls = ArrayList<ChatMessage>(normalized.size)
        for (m in normalized) {
            val calls = m.toolCalls
            if (m.role != "assistant" || calls.isNullOrEmpty()) {
                keptCalls += m
                continue
            }
            val good = ArrayList<ToolCall>(calls.size)
            var bad = false
            for (tc in calls) {
                if (tc.id.isBlank() || tc.function.name.isBlank()) {
                    if (tc.id.isNotBlank()) droppedIds += tc.id
                    applied += "drop_tool_call(id=${tc.id.ifBlank { "<empty>" }}, name=${tc.function.name.ifBlank { "<empty>" }})"
                    bad = true
                } else {
                    good += tc
                }
            }
            if (!bad) {
                keptCalls += m
            } else if (good.isNotEmpty()) {
                keptCalls += m.copy(toolCalls = good)
            } else if (m.content.isNullOrEmpty()) {
                // tool_calls 全被剔掉且正文也空：这条 assistant 已无信息，丢弃。
                applied += "drop_assistant(empty_after_drop)"
            } else {
                // 正文还在：降级成纯文本 assistant，不能留空 tool_calls 数组。
                keptCalls += m.copy(toolCalls = null)
            }
        }

        // ── 第二步：一次扫描配对，open 集合记「已声明尚未被应答」的 id ────────
        //    多 tool_call 的 assistant 要等它**全部**被应答，才允许后面出现 assistant；
        //    未应答的槽位就地补骨架 tool 消息（骨架必须紧跟 assistant，不能飘到后面）。
        val out = ArrayList<ChatMessage>(keptCalls.size + 4)
        val open = LinkedHashSet<String>()
        for (m in keptCalls) {
            when {
                m.role == "tool" -> {
                    val id = m.toolCallId ?: ""
                    if (id.isNotBlank() && open.remove(id)) {
                        out += m
                    } else {
                        applied += "drop_orphan_tool_message(id=${id.ifBlank { "<empty>" }})"
                    }
                }

                else -> {
                    // 新消息进来之前，先把上一条 assistant 未兑现的调用补成骨架。
                    if (open.isNotEmpty()) {
                        for (id in open) {
                            out += syntheticTool(id)
                            applied += "synthetic_tool_message(id=$id)"
                        }
                        open.clear()
                    }
                    out += m
                    val calls = m.toolCalls
                    if (m.role == "assistant" && !calls.isNullOrEmpty()) {
                        for (tc in calls) open += tc.id
                    }
                }
            }
        }
        // 收尾：末尾仍未兑现的调用（正常不该有，防御）。
        for (id in open) {
            out += syntheticTool(id)
            applied += "synthetic_tool_message(id=$id, tail)"
        }

        // ── 第三步：首条非 system 必须是 user ────────────────────────────────
        //    判据与 MessageSequenceLint 完全一致（它先滤掉 system 再看首条），
        //    否则「system 打头」这种完全合法的序列会被误判成违规、白白补一条占位提问。
        val firstNonSystem = out.indexOfFirst { it.role != "system" }
        if (out.isEmpty()) {
            // 空序列（理论上进不来，防御）：不补，调用方会自行处理。
        } else if (firstNonSystem >= 0 && out[firstNonSystem].role != "user") {
            // 插在第一条非 system 之前（system 保持置前）。
            applied += "insert_user_message(at=$firstNonSystem)"
            out.add(firstNonSystem, syntheticUser())
        } else if (firstNonSystem < 0 && out.isNotEmpty()) {
            // 全是 system：补在末尾。system→user 是合法开头，不能插到 system 前面去。
            applied += "append_user_message(tail)"
            out.add(syntheticUser())
        }

        // 无动作时透传原列表（调用方可用 `!==` 判断“没修过”，也省一次拷贝）。
        // lastApplied 在这里**快照**一份：它的语义是“最近一次 repair 做了什么”，
        // 提前绑定会被后续追加和调用方的重复读取搅乱。
        lastApplied = applied.toList()
        return if (applied.isEmpty()) messages else out
    }

    private fun syntheticTool(callId: String) = ChatMessage(
        role = "tool",
        content = SYNTHETIC_TOOL_CONTENT,
        toolCallId = callId,
    )

    private fun syntheticUser() = ChatMessage(
        role = "user",
        content = SYNTHETIC_USER_CONTENT,
    )
}
