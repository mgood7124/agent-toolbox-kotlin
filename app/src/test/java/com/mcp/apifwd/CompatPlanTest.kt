package com.mcp.apifwd

import com.mcp.core.llm.BackendType
import com.mcp.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * /v1 投喂规划的单元测试（纯函数，不依赖 Android / 网络）。
 *
 * 这条规划是增量通道的决策核心：选错就会把请求发进错误的服务端会话，
 * 或者把本该增量的续聊退化成有损重放。
 */
class CompatPlanTest {

    private val t0 = 1_700_000_000_000L

    private fun msgs(vararg m: Pair<String, String>) =
        m.map { ChatMessage(role = it.first, content = it.second) }

    private fun record(
        packedThrough: Int = 0,
        vararg existing: Pair<String, String>,
    ): ConversationRecord = newConversationRecord("k", "ext-k", "DEEPSEEK_REVERSE", t0).copy(
        packedThrough = packedThrough,
        turns = existing.map { turnRecordOf(it.first, it.second) },
    )

    @Test
    fun `只有 DeepSeek 逆向不接受全量 messages`() {
        assertTrue(acceptsFullMessages(BackendType.OPENAI))
        assertTrue(acceptsFullMessages(BackendType.WEB_AUTOMATION))
        assertTrue(acceptsFullMessages(BackendType.LITERT))
        assertFalse("上游只有单条 prompt + 锚点，没有批量投喂接口", acceptsFullMessages(BackendType.DEEPSEEK_REVERSE))
    }

    @Test
    fun `全量后端原样透传外部 messages`() {
        val m = msgs("system" to "你是助手", "user" to "问题1", "assistant" to "回答1", "user" to "问题2")
        val plan = planCompat(BackendType.WEB_AUTOMATION, null, m)
        assertTrue("期望 FullMessages，实际 $plan", plan is CompatPlan.FullMessages)
        assertEquals("必须原样，一个角色都不能丢", m, (plan as CompatPlan.FullMessages).messages)
    }

    @Test
    fun `全量后端即便有记录也不做增量`() {
        val rec = record(0, "user" to "问题1", "assistant" to "回答1")
        val plan = planCompat(BackendType.WEB_AUTOMATION, rec, msgs("user" to "问题1", "assistant" to "回答1", "user" to "问题2"))
        assertTrue("全量通道不该走增量", plan is CompatPlan.FullMessages)
    }

    @Test
    fun `新对话走打包重放且不重置会话`() {
        val m = msgs("system" to "你是助手", "user" to "问题1")
        val plan = planCompat(BackendType.DEEPSEEK_REVERSE, null, m)
        assertTrue("期望 PackedReplay，实际 $plan", plan is CompatPlan.PackedReplay)
        plan as CompatPlan.PackedReplay
        assertEquals(2, plan.packedCount)
        assertFalse("本来就没有服务端会话可重置", plan.resetSession)
        assertTrue("转录应含 system 段（否则外部 system 提示词会丢）", plan.prompt.contains("你是助手"))
        assertTrue("转录应含 user 段", plan.prompt.contains("问题1"))
    }

    @Test
    fun `前缀匹配时只发新增的那一条 user`() {
        val rec = record(0, "user" to "问题1", "assistant" to "回答1")
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            rec,
            msgs("user" to "问题1", "assistant" to "回答1", "user" to "问题2"),
        )
        assertTrue("期望 Incremental，实际 $plan", plan is CompatPlan.Incremental)
        plan as CompatPlan.Incremental
        assertEquals("只发新增的那条，历史由服务端会话承担", "问题2", plan.userText)
        assertEquals(2, plan.newUserIndex)
    }

    @Test
    fun `重发同一请求走重新生成而不是新建对话`() {
        val rec = record(0, "user" to "问题1", "assistant" to "回答1")
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            rec,
            msgs("user" to "问题1", "assistant" to "回答1"),
        )
        assertTrue("期望 Regenerate，实际 $plan", plan is CompatPlan.Regenerate)
        assertEquals("问题1", (plan as CompatPlan.Regenerate).userText)
    }

    @Test
    fun `客户端改了历史时另起会话并打包重放`() {
        val rec = record(
            0,
            "user" to "问题1", "assistant" to "回答1",
            "user" to "问题2", "assistant" to "回答2",
        )
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            rec,
            msgs(
                "user" to "问题1", "assistant" to "回答1",
                "user" to "问题2（改过）", "assistant" to "回答2", "user" to "问题3",
            ),
        )
        assertTrue("期望 PackedReplay，实际 $plan", plan is CompatPlan.PackedReplay)
        plan as CompatPlan.PackedReplay
        assertTrue("分叉后服务端那棵树已与客户端叙事不一致，必须另起会话", plan.resetSession)
        assertEquals(5, plan.packedCount)
    }

    @Test
    fun `客户端截断到打包点之前时另起会话重放`() {
        val rec = record(4, "assistant" to "回答")
        val plan = planCompat(BackendType.DEEPSEEK_REVERSE, rec, msgs("user" to "a", "assistant" to "b"))
        assertTrue(plan is CompatPlan.PackedReplay)
        assertTrue("已有记录却对不上 → 必须重置", (plan as CompatPlan.PackedReplay).resetSession)
    }

    @Test
    fun `打包重放后的续聊走增量而不是再重放`() {
        // 打包 4 条后 assistant 接在 packedThrough 之后
        val rec = record(4, "assistant" to "回答2")
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            rec,
            msgs(
                "system" to "你是助手",
                "user" to "问题1",
                "assistant" to "回答1",
                "user" to "问题2",
                "assistant" to "回答2",
                "user" to "问题3",
            ),
        )
        assertTrue("不该再触发一次重放，实际 $plan", plan is CompatPlan.Incremental)
        assertEquals("问题3", (plan as CompatPlan.Incremental).userText)
    }

    // ───────────────────────── 客户端自跑工具循环 ─────────────────────────

    @Test
    fun `末尾是工具结果时按 OpenAI 原生结构回传而不是重发旧问题`() {
        val m = msgs(
            "user" to "计算 1+1",
            "assistant" to "",
            "tool" to "2",
        ).mapIndexed { i, msg -> if (i == 2) ChatMessage(role = "tool", content = "2", toolCallId = "call_1") else msg }

        val block = toolResultsPrompt(m)
        assertTrue("应识别出末尾的工具结果", block != null)
        // 形状是**客户端原生的 OpenAI tool 消息**，不是 App 内部的行式 `tool_result:` 块：
        // 早期实现下发行式块，模型会把工具结果当成一门要回应的文本协议，
        // 于是下一轮继续用行式输出调工具，和客户端声明的 tool_calls 打架。
        // 这条断言曾长期写的是行式块，属于「测试滞后于有意变更」。
        assertTrue("应为 OpenAI 原生 tool 消息: $block", block!!.trimStart().startsWith("{"))
        assertTrue("应带 role=tool: $block", block.contains("\"role\": \"tool\""))
        assertTrue("应带 tool_call_id: $block", block.contains("\"tool_call_id\": \"call_1\""))
        assertTrue("应保留结果原文", block.contains("2"))
        assertTrue("不该出现工具结果标记", !block.contains("tool_result:"))

        // 关键：规划必须选工具结果，而不是把"最后一条 user"再发一遍
        val plan = planCompat(BackendType.DEEPSEEK_REVERSE, null, m)
        assertTrue("期望 Incremental，实际 $plan", plan is CompatPlan.Incremental)
        val text = (plan as CompatPlan.Incremental).userText
        assertTrue("应发工具结果而非旧问题，实际: $text", text.contains("\"tool_call_id\": \"call_1\""))
        assertTrue("不该把旧问题当正文重发", !text.startsWith("计算 1+1"))
    }

    @Test
    fun `没有工具结果时不产生结果块`() {
        assertTrue(toolResultsPrompt(msgs("user" to "hi")) == null)
    }

    // ───────────────────────── 绑定模式决策（decideBound） ─────────────────────────

    private fun assertNil(v: Any?) = assertTrue("期望为 null，实际 $v", v == null)

    @Test
    fun `首次进入绑定会话：发全量转录且可建立轮次表`() {
        val d = decideBound(
            tableReady = false, hasToolResults = false, isFirstUpstreamTurn = true,
            match = ConvMatch.NoMatch, nonSystemCount = 3, editServerMessageId = null,
        )
        assertTrue("首轮多条非 system 消息必须发转录（实测只发末条会丢掉真问题）", d.sendTranscript)
        assertTrue("表未建立时可推进", d.canAdvanceTable)
        assertNil(d.editBranchMessageId)
    }

    @Test
    fun `链一致：只发增量且可推进`() {
        val d = decideBound(
            tableReady = true, hasToolResults = false, isFirstUpstreamTurn = false,
            match = ConvMatch.Incremental(3), nonSystemCount = 5, editServerMessageId = null,
        )
        assertFalse("一致时不该重发全量", d.sendTranscript)
        assertTrue("一致时可推进", d.canAdvanceTable)
    }

    @Test
    fun `携带工具结果：不算分叉、允许推进表且不走 edit_message`() {
        // 轮次表粒度是「一轮 user + 一轮 assistant」，工具循环的 K 条 tool 结果在表里没有位置，
        // 拿它比对必然失配 —— 实测模型一轮发 3 个 tool_call 后每轮都误判 Fork。
        val d = decideBound(
            tableReady = true, hasToolResults = true, isFirstUpstreamTurn = false,
            match = ConvMatch.Fork(3), nonSystemCount = 8, editServerMessageId = "7",
        )
        assertTrue("带工具结果时允许推进表（否则表永远停在旧状态）", d.canAdvanceTable)
        assertNil(d.editBranchMessageId)
    }

    @Test
    fun `分叉且能定位编辑点：改走 edit_message 并推进表`() {
        val d = decideBound(
            tableReady = true, hasToolResults = false, isFirstUpstreamTurn = false,
            match = ConvMatch.Fork(2), nonSystemCount = 5, editServerMessageId = "3",
        )
        assertEquals("应带上被编辑用户消息的服务端 id", "3", d.editBranchMessageId)
        // 分叉补齐之后上游已追平客户端，表必须跟着推进 ——
        // 否则下一轮仍拿旧基线比，永远 Fork（真机实测过这个死循环）。
        assertTrue("分叉补齐后应推进表", d.canAdvanceTable)
    }

    @Test
    fun `分叉但定位不到编辑点：退化为全量转录`() {
        val d = decideBound(
            tableReady = true, hasToolResults = false, isFirstUpstreamTurn = false,
            match = ConvMatch.Fork(2), nonSystemCount = 5, editServerMessageId = null,
        )
        assertNil(d.editBranchMessageId)
        assertTrue("定位不到就只能重发全量对齐", d.sendTranscript)
        assertTrue("补齐后同样应推进表", d.canAdvanceTable)
    }

    @Test
    fun `单条消息的打包重放等价于原样直发`() {
        val m = msgs("user" to "只有一个问题")
        assertEquals("只有一个问题", renderTranscript(m))
    }

    // ───────────────────────── 情形 C 的最优路径：edit_message ─────────────────────────

    private fun recordWithServerIds(): ConversationRecord =
        newConversationRecord("k", "ext-k", "DEEPSEEK_REVERSE", t0).copy(
            turns = listOf(
                turnRecordOf("user", "问题1", serverId = "1"),
                turnRecordOf("assistant", "回答1", serverId = "2"),
                turnRecordOf("user", "问题2", serverId = "3"),
                turnRecordOf("assistant", "回答2", serverId = "4"),
            ),
        )

    @Test
    fun `分叉点有服务端 id 时原位建兄弟分支而不是重放`() {
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            recordWithServerIds(),
            msgs(
                "user" to "问题1", "assistant" to "回答1",
                "user" to "问题2（改过）", "assistant" to "回答2", "user" to "问题3",
            ),
        )
        assertTrue("期望 EditBranch，实际 $plan", plan is CompatPlan.EditBranch)
        plan as CompatPlan.EditBranch
        assertEquals("应以被编辑的那条用户消息的服务端 id 为锚点", "3", plan.editServerMessageId)
        assertEquals("问题2（改过）", plan.userText)
        assertEquals(2, plan.forkClientIndex)
    }

    @Test
    fun `分叉点没有服务端 id 时退化为另起会话重放`() {
        // turns 里没有 serverMessageId（例如记录是重放刚建立的、还没拿到服务端 id）
        val rec = record(
            0,
            "user" to "问题1", "assistant" to "回答1",
            "user" to "问题2", "assistant" to "回答2",
        )
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            rec,
            msgs(
                "user" to "问题1", "assistant" to "回答1",
                "user" to "问题2（改过）", "assistant" to "回答2",
            ),
        )
        assertTrue("拿不到锚点就只能重放，实际 $plan", plan is CompatPlan.PackedReplay)
        assertTrue((plan as CompatPlan.PackedReplay).resetSession)
    }

    @Test
    fun `客户端纯回滚（尾部被删且无新消息）退化为另起会话重放`() {
        val plan = planCompat(
            BackendType.DEEPSEEK_REVERSE,
            recordWithServerIds(),
            msgs("user" to "问题1", "assistant" to "回答1"),
        )
        assertTrue("分叉点之后没有新 user 消息可编辑，实际 $plan", plan is CompatPlan.PackedReplay)
        assertTrue((plan as CompatPlan.PackedReplay).resetSession)
    }
}
