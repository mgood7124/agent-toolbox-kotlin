package com.mcp.llm

/**
 * 上游 400 `duplicate tool call ID <id>` 的定点修复（纯函数，供单测钉住）。
 *
 * 为什么只改「第二次及以后」出现的那份：首份保留原 id，认领它的 tool 消息仍能配上；
 * 多出来的副本换新 id 后，对应的 tool 消息必须**一起成对改写**，否则真实工具结果会
 * 变成孤儿被丢弃、新 id 又被补成「调用被中断」的骨架输出（信息丢失但 400 消失了）。
 *
 * 新 id 由已用 id 集合推出稳定序号（`call_gen_N`），不放随机串：同样的坏缓冲重放时
 * 得到同样的新 id，前缀缓存不被无谓打掉。
 */
object DuplicateToolCallIds {

    data class Plan(
        /** 下标 → 改写后的整条消息；调用方按下标写回，不替换整个列表（流式回调可能正在尾部追加）。 */
        val replacements: List<Pair<Int, ChatMessage>>,
        val rewrittenCount: Int,
    )

    private val TARGET_RE = Regex("duplicate tool[_ ]call id\\s*([^\\s,;)]+)", RegexOption.IGNORE_CASE)

    /** 从上游错误文本里取被点名的 id；空 / null / 骨架 id 不算（骨架由 [MessageSequenceRepair] 管）。 */
    fun targetOf(errorMessage: String): String? {
        val target = TARGET_RE.find(errorMessage)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (target.isBlank() || target.equals("null", ignoreCase = true)) return null
        if (target.startsWith("call_gen_")) return null
        return target
    }

    /**
     * 计算重复 id 的改写方案；没有可改的返回 null（按普通错误收尾，不空转重试）。
     *
     * 配对按出现顺序：每个 `toolCalls` 里的 target 依次映射到 [target, call_gen_N, ...]，
     * 后续 `toolCallId == target` 的 tool 消息按同一队列领取自己的新 id。
     */
    fun plan(messages: List<ChatMessage>, target: String): Plan? {
        if (target.isBlank() || target.equals("null", ignoreCase = true)) return null
        if (target.startsWith("call_gen_")) return null
        val callOccurrences = messages.sumOf { m -> m.toolCalls?.count { it.id == target } ?: 0 }
        if (callOccurrences < 2) return null

        val used = HashSet<String>()
        messages.forEach { m ->
            m.toolCalls?.forEach { if (it.id.isNotBlank()) used += it.id }
            m.toolCallId?.takeIf { it.isNotBlank() }?.let { used += it }
        }
        var slot = 0
        fun freshId(): String {
            var id: String
            do {
                slot++
                id = "call_gen_$slot"
            } while (!used.add(id))
            return id
        }

        var seenFirst = false
        val pendingToolIds = ArrayDeque<String>()
        val replacements = ArrayList<Pair<Int, ChatMessage>>()
        var rewrittenCount = 0
        messages.forEachIndexed { i, m ->
            var msg = m
            val calls = m.toolCalls
            if (calls != null && calls.any { it.id == target }) {
                val rewritten = calls.map { tc ->
                    if (tc.id != target) {
                        tc
                    } else if (!seenFirst) {
                        seenFirst = true
                        pendingToolIds.addLast(target)
                        tc
                    } else {
                        val nid = freshId()
                        pendingToolIds.addLast(nid)
                        rewrittenCount++
                        tc.copy(id = nid)
                    }
                }
                if (rewritten != calls) msg = msg.copy(toolCalls = rewritten)
            }
            if (msg.role == "tool" && msg.toolCallId == target && pendingToolIds.isNotEmpty()) {
                val mapped = pendingToolIds.removeFirst()
                if (mapped != target) msg = msg.copy(toolCallId = mapped)
            }
            if (msg !== m) replacements += i to msg
        }
        return if (replacements.isEmpty()) null else Plan(replacements, rewrittenCount)
    }

    /**
     * 对整个消息列表做一次全量去重（用于 seed 重放旧历史时自愈）。
     *
     * 没有重复时原样返回同一引用；有重复时每个重复 id 依次套用 [plan]，
     * 得到新的完整列表（调用方整体替换缓冲）。
     */
    fun dedupeAll(messages: List<ChatMessage>): List<ChatMessage> {
        var current = messages
        val handled = HashSet<String>()
        while (true) {
            val counts = HashMap<String, Int>()
            for (m in current) {
                m.toolCalls?.forEach { tc ->
                    if (tc.id.isNotBlank()) counts[tc.id] = (counts[tc.id] ?: 0) + 1
                }
            }
            val target = counts.entries.firstOrNull { it.value >= 2 && it.key !in handled }?.key ?: break
            handled += target
            val p = plan(current, target) ?: continue
            current = current.toMutableList().also { list ->
                for ((i, m) in p.replacements) list[i] = m
            }
        }
        return current
    }
}
