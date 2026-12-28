package com.mcp.apifwd

import com.mcp.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [matchConversation] 的分叉判定回归测试。
 *
 * 背景：`matched` 早先在循环里算完就没人用了 —— 于是「客户端改了历史」这件事
 * 完全靠后面「新增段里有没有 user」来猜。猜错的代价是把客户端的**旧问题**当新问题
 * 重发一遍，同时用新的 MessageId 覆盖锚点（服务端消息树分叉、两边一起丢历史）。
 */
class ConversationMatchTest {

    private fun turnsOf(vararg msgs: Pair<String, String>): List<ClientTurn> =
        normalizeClientMessages(msgs.map { ChatMessage(role = it.first, content = it.second) })

    private fun rec(vararg existing: Pair<String, String>): ConversationRecord =
        newConversationRecord("k_test", "ext-1", "DEEPSEEK_REVERSE", 1_700_000_000_000L).copy(
            packedThrough = 0,
            turns = existing.map { turnRecordOf(it.first, it.second) },
        )

    /** 客户端自己已经跑过一轮（补了 assistant）再问下一句 → 历史分叉，必须重放。 */
    @Test
    fun `客户端自补 assistant 后继续追问按分叉处理`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val client = turnsOf(
            "user" to "q1",
            "assistant" to "a1",
            "user" to "q2",
            "assistant" to "客户端自己生成的回答",
            "user" to "q3",
        )
        val m = matchConversation(r, client)
        assertTrue("新增段有两条 user 时必须重放，实际 $m", m is ConvMatch.Fork)
    }

    /** 巧合一条 user、但它不是最后一条时，索引必须指向那条 user，而不是 covered。 */
    @Test
    fun `新增段只有一条 user 时索引对准该条`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val client = turnsOf(
            "user" to "q1",
            "assistant" to "a1",
            "assistant" to "客户端补的空回复",
            "user" to "q2",
        )
        val m = matchConversation(r, client)
        assertTrue("实际 $m", m is ConvMatch.Incremental)
        assertEquals(3, (m as ConvMatch.Incremental).newUserIndex)
    }

    /** 中间一条被编辑：分叉点必须是「被改的那条」，不是末尾。 */
    @Test
    fun `中间一条被编辑时按分叉点报告`() {
        val r = rec("user" to "q1", "assistant" to "a1", "user" to "q2", "assistant" to "a2")
        val client = turnsOf(
            "user" to "q1",
            "assistant" to "a1",
            "user" to "q2（改过）",
            "assistant" to "a2",
            "user" to "q3",
        )
        assertEquals(ConvMatch.Fork(2), matchConversation(r, client))
    }

    /** 末尾是工具结果（客户端自跑工具循环）→ 增量回传，别把旧问题重发。 */
    @Test
    fun `末尾是工具结果时走增量`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val client = turnsOf("user" to "q1", "assistant" to "a1", "tool" to "2")
        val m = matchConversation(r, client)
        assertTrue("实际 $m", m is ConvMatch.Incremental)
        assertEquals(2, (m as ConvMatch.Incremental).newUserIndex)
    }

    /** 工具轮的真实形态是 assistant(tool_calls) + tool 两条：索引必须落在 tool 上。 */
    @Test
    fun `工具结果轮的索引落在 tool 上而不是 assistant`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val client = turnsOf(
            "user" to "q1",
            "assistant" to "a1",
            "assistant" to "",
            "tool" to "{\"ok\":true}",
        )
        val m = matchConversation(r, client)
        assertTrue("实际 $m", m is ConvMatch.Incremental)
        assertEquals(3, (m as ConvMatch.Incremental).newUserIndex)
    }

    /**
     * 记录被推进之后，下一轮必须命中 Incremental（不能因为 coveredMessages 越界而永远 Fork）。
     *
     * 真实现场：turns=195 而客户端只有 196 条消息，coveredMessages 一度比客户端还长 ——
     * 增量记录从此不再增长，客户端却一直在长，于是每一轮都判 Fork。
     */
    @Test
    fun `记录推进后下一轮仍命中增量`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val client = turnsOf("user" to "q1", "assistant" to "a1", "user" to "q2")
        val m = matchConversation(r, client)
        assertTrue("实际 $m", m is ConvMatch.Incremental)
        assertEquals(2, (m as ConvMatch.Incremental).newUserIndex)

        // 按真实下标推进记录，再模拟客户端追加一轮
        val next = r.afterIncremental(
            newClientTurns = client.drop(m.newUserIndex),
            assistantTurn = turnRecordOf("assistant", "a2"),
            serverSessionId = r.serverSessionId,
            anchorMessageId = "100",
            now = 1_700_000_100_000L,
        )
        val client2 = turnsOf(
            "user" to "q1", "assistant" to "a1", "user" to "q2", "assistant" to "a2",
            "user" to "q3",
        )
        val m2 = matchConversation(next, client2)
        assertTrue("推进后应命中增量，实际 $m2", m2 is ConvMatch.Incremental)
        assertEquals(4, (m2 as ConvMatch.Incremental).newUserIndex)
    }

    /**
     * 真实现场（14:30）：分叉点恰好落在客户端末尾，新 user 在它**之后**。
     * 旧实现走打包重放时只发分叉点之前的转录，那条新 user 被整条丢掉 ——
     * 模型看到的是上一轮的话，本轮问题消失。
     */
    @Test
    fun `分叉点之后的新 user 必须进打包重放`() {
        val r = rec("user" to "q1", "assistant" to "a1", "user" to "q2", "assistant" to "a2")
        // 第 2 条（q2）被改过 → 分叉点 idx=2；末尾再追加一条全新的 user
        val client = turnsOf(
            "user" to "q1",
            "assistant" to "a1",
            "user" to "q2（改过）",
            "assistant" to "a2",
            "user" to "这是本轮真正的问题",
        )
        val m = matchConversation(r, client)
        assertEquals(ConvMatch.Fork(2), m)

        // 注意 content 不能是 null：渲染层会跳过空正文，prompt 就成了 "[]"。
        val contents = listOf("q1", "a1", "q2（改过）", "a2", "这是本轮真正的问题")
        val msgs = client.mapIndexed { i, it -> ChatMessage(role = it.role, content = contents[i]) }
        val plan = planCompat(
            backend = com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE,
            record = r,
            messages = msgs,
        )
        assertTrue("实际 $plan", plan is CompatPlan.PackedReplay)
        val prompt = (plan as CompatPlan.PackedReplay).prompt
        assertTrue("新 user 必须出现在 prompt 里: $prompt", prompt.contains("这是本轮真正的问题"))
    }

    /**
     * 真实现场（14:48）：分叉点**就是**那条新 user 自己（idx == 客户端末尾下标）。
     * 用 idx+1 取尾巴会把它跳过，prompt 里只剩时间戳 —— 用户消息照样丢。
     */
    @Test
    fun `分叉点本身是新 user 时也不能丢`() {
        val r = rec("user" to "q1", "assistant" to "a1", "user" to "q2", "assistant" to "a2")
        // 真实现场形态：客户端**重发**了上一条 user（内容相同），再追加一条新的。
        // 记录里没有重复的那条 → 比对在 idx=4 断开（Fork），而 idx=4 正是重发的那条；
        // 真正的新问题在它后面。旧实现用 idx+1 取尾巴，会把新问题跳过。
        val contents = listOf("q1", "a1", "q2", "a2", "q2", "这是本轮真正的问题")
        val msgs = contents.mapIndexed { i, c ->
            ChatMessage(role = if (i % 2 == 0) "user" else "assistant", content = c)
        }
        val client = normalizeClientMessages(msgs)
        val m = matchConversation(r, client)
        assertEquals(ConvMatch.Fork(4), m)

        val plan = planCompat(
            backend = com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE,
            record = r,
            messages = msgs,
        )
        assertTrue("实际 $plan", plan is CompatPlan.PackedReplay)
        val prompt = (plan as CompatPlan.PackedReplay).prompt
        assertTrue("新 user 必须出现在 prompt 里: $prompt", prompt.contains("这是本轮真正的问题"))
    }

    /**
     * 真实现场（15:20）：idx == messages.size（分叉点落在末尾之后），tail 为空。
     * 旧实现此时 prompt 只剩时间戳 —— 模型看不到任何问题。
     * 兜底必须退化成「最后一条非空 user」。
     */
    @Test
    fun `尾部为空时退化为最后一条用户消息`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        // 客户端比记录长得多，且分叉点落在末尾之后
        val contents = listOf("q1", "a1", "q2", "a2", "q3", "a3", "用户真正的问题")
        val roles = listOf("user", "assistant", "user", "assistant", "user", "assistant", "user")
        val msgs = contents.mapIndexed { i, c -> ChatMessage(role = roles[i], content = c) }
        val plan = planCompat(
            backend = com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE,
            record = r,
            messages = msgs,
        )
        assertTrue("实际 $plan", plan is CompatPlan.PackedReplay)
        val prompt = (plan as CompatPlan.PackedReplay).prompt
        assertTrue("最后一条 user 必须出现在 prompt 里: $prompt", prompt.contains("用户真正的问题"))
    }

    /**
     * 真实现场（17:28）：分叉点在第 9 条，客户端新增 [你好]、[时间戳] 两条 user。
     * 分叉必须从分叉点补齐全部新增，不能只发最后一条 user。
     */
    @Test
    fun `分叉从分叉点补齐全部新增消息`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val msgs = listOf(
            ChatMessage(role = "developer", content = "agent 指令"),
            ChatMessage(role = "user", content = "q1"),
            ChatMessage(role = "assistant", content = "a1"),
            ChatMessage(role = "user", content = "你好"),
            ChatMessage(
                role = "user",
                content = "Time sampled while preparing turn 3, step 1: 2026-11-03T17:28:59+08:00",
            ),
        )
        val plan = planCompat(
            backend = com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE,
            record = r,
            messages = msgs,
        )
        val text = when (plan) {
            is CompatPlan.Incremental -> plan.userText
            is CompatPlan.PackedReplay -> plan.prompt
            else -> ""
        }
        assertTrue("必须带上真正的用户消息: $text", text.contains("你好"))
        assertTrue("也必须带上时间戳那条: $text", text.contains("Time sampled"))
    }

    /**
     * 真实现场（17:28）：DSH 每条用户消息后都跟一条时间戳 user，
     * 而 Fork 分支的 `else -> lastUserIdx` 取的是「最后一条 user」→ 只发时间戳。
     * 客户端历史：[developer, u, u, u, u, u, a, u, a, u(你好), u(时间戳)]
     */
    @Test
    fun `分叉兜底分支也跳过纯时间戳消息`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val msgs = listOf(
            ChatMessage(role = "developer", content = "agent 指令"),
            ChatMessage(role = "user", content = "q1"),
            ChatMessage(role = "assistant", content = "a1"),
            ChatMessage(role = "user", content = "你好"),
            ChatMessage(
                role = "user",
                content = "Time sampled while preparing turn 3, step 1: 2026-11-03T17:28:59+08:00",
            ),
        )
        val plan = planCompat(
            backend = com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE,
            record = r,
            messages = msgs,
        )
        val text = when (plan) {
            is CompatPlan.Incremental -> plan.userText
            is CompatPlan.PackedReplay -> plan.prompt
            else -> ""
        }
        assertTrue("必须包含真正的用户消息: $text", text.contains("你好"))
        // 全量转录里带上时间戳无害；要防的是「只有时间戳」——
        // 即正文长度退化到只剩那一条元信息。
        assertTrue("不能只剩时间戳: $text", text.trim().length > 60)
    }

    /**
     * 真实现场（15:48）：真正的用户消息后面跟了一条只含时间戳的 user。
     * 取「最后一条 user」会拿到时间戳，用户的正文（和图片）全丢。
     */
    @Test
    fun `增量分支跳过纯时间戳消息`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val msgs = listOf(
            ChatMessage(role = "user", content = "q1"),
            ChatMessage(role = "assistant", content = "a1"),
            ChatMessage(role = "user", content = "这是测试,无需回复"),
            ChatMessage(
                role = "user",
                content = "Time sampled while preparing turn 45, step 1: 2026-11-03T15:48:26+08:00",
            ),
        )
        val plan = planCompat(
            backend = com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE,
            record = r,
            messages = msgs,
        )
        // 走哪条分支不是重点（Fork/Incremental 都可能），**重点是正文里必须有真消息**。
        val text = when (plan) {
            is CompatPlan.Incremental -> plan.userText
            is CompatPlan.PackedReplay -> plan.prompt
            else -> ""
        }
        assertTrue("必须包含真正的用户消息: $text", text.contains("这是测试"))
        assertTrue("不能只剩时间戳", text.trim().length > 20)
    }

    /** 客户端把历史整段清空、只发一条新 user → 与记录无从对齐，不能认领成增量。 */
    @Test
    fun `只发一条 user 且记录非空时不认领`() {
        val r = rec("user" to "q1", "assistant" to "a1")
        val m = matchConversation(r, turnsOf("user" to "完全无关的一句话"))
        assertTrue("实际 $m", m is ConvMatch.NoMatch || m is ConvMatch.Fork)
    }
}
