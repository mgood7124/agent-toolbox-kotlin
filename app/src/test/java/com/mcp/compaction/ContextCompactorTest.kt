package com.mcp.compaction

import com.mcp.llm.ChatMessage
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ContextCompactor 单元测试：覆盖 deepseek-harness 移植的四项核心机制——
 * tool-pairing 平衡切点、模型感知阈值、token 预算保留、收敛/收缩验证，以及溢出分类。
 */
class ContextCompactorTest {

    // headroom 置 0：本组用例校验的是阈值/保留量的**比例与优先级**本身，
    // 不掺入压缩自身调用的预留（那部分由 headroomTokens_* 用例单独覆盖）。
    private val compactor = ContextCompactor(headroomTokens = 0)

    // ── 消息构造辅助 ──────────────────────────────────────────────

    private fun userMsg(text: String) = ChatMessage(role = "user", content = text)

    private fun assistantMsg(text: String) = ChatMessage(role = "assistant", content = text)

    private fun toolCallMsg(id: String, name: String = "run_bash", args: String = "{}") = ChatMessage(
        role = "assistant",
        toolCalls = listOf(ToolCall(id, "function", ToolCallFunction(name, args)))
    )

    private fun toolMsg(id: String, content: String) = ChatMessage(
        role = "tool",
        content = content,
        toolCallId = id
    )

    /** 构造一轮「用户 → 工具调用 → 工具结果 → 回答」的合法工具会话。 */
    private fun toolRound(round: Int): List<ChatMessage> = listOf(
        userMsg("用户问题 $round"),
        toolCallMsg("c$round", "run_bash", """{"script":"echo $round"}"""),
        toolMsg("c$round", "工具结果 $round"),
        assistantMsg("回答 $round")
    )

    // ── estimateTokens ─────────────────────────────────────────────

    @Test
    fun estimateTokens_accountsForContentAndOverhead() {
        val one = compactor.estimateTokens(listOf(userMsg("a".repeat(120))))
        // 密度对齐 dsh：120/4 = 30 token，加块开销 4 + 角色开销 4 = 38
        assertEquals(38, one)
        val two = compactor.estimateTokens(listOf(userMsg("a".repeat(120)), assistantMsg("b".repeat(60))))
        assertTrue(two > one)
        // 工具调用参数计入
        val withTool = compactor.estimateTokens(
            listOf(ChatMessage(role = "assistant", toolCalls = listOf(ToolCall("1", "function", ToolCallFunction("read_file", "path=/x")))))
        )
        assertTrue(withTool > 12)
    }

    // ── toolPairingBalanced ─────────────────────────────────────────

    @Test
    fun balancedCut_neverSplitsToolPair() {
        val msgs = listOf(
            userMsg("u1"),
            toolCallMsg("c1", "read_file", "{}"),
            toolMsg("c1", "result")
        )
        // 切在 assistant(tool_calls) 之后 = 切断调用/结果对 → 不平衡
        assertFalse(compactor.toolPairingBalanced(msgs, 2))
        // 切在调用之前 / 完整列表末尾 = 平衡
        assertTrue(compactor.toolPairingBalanced(msgs, 1))
        assertTrue(compactor.toolPairingBalanced(msgs, 3))
        assertTrue(compactor.toolPairingBalanced(msgs, 0))
    }

    @Test
    fun balancedCut_handlesParallelCalls() {
        // 一次调用两个工具：assistant(tool_calls=2) + 2 条 tool 结果
        val msgs = listOf(
            userMsg("u"),
            ChatMessage(
                role = "assistant",
                toolCalls = listOf(
                    ToolCall("a", "function", ToolCallFunction("read_file", "{}")),
                    ToolCall("b", "function", ToolCallFunction("glob", "{}"))
                )
            ),
            toolMsg("a", "r1"),
            toolMsg("b", "r2")
        )
        // 只有两条 tool 都闭合后切点才平衡
        assertFalse(compactor.toolPairingBalanced(msgs, 3))
        assertTrue(compactor.toolPairingBalanced(msgs, 4))
    }

    @Test
    fun balancedCut_rejectsOrphanToolMessage() {
        // 孤立 tool 消息（无前驱调用）→ 非法序列，任何切点都不平衡
        val msgs = listOf(userMsg("u"), toolMsg("x", "orphan"))
        assertFalse(compactor.toolPairingBalanced(msgs, 2))
    }

    /**
     * 数量相等但 **id 对不上**：旧的“数个数”实现会判它平衡，于是切出一个
     * 数量平衡、id 错位的区间 —— 上游照样回 400。配对必须按 id 判。
     */
    @Test
    fun balancedCut_rejectsIdMismatchWithEqualCount() {
        val msgs = listOf(
            userMsg("u"),
            toolCallMsg("expected", "read_file", "{}"),
            toolMsg("actual", "result"),
        )
        // 旧实现在这里返回 true（1 个调用 vs 1 条 tool 消息），修复后必须为 false。
        assertFalse(compactor.toolPairingBalanced(msgs, 3))
    }

    /**
     * 同一个 id 被重复声明（重建历史时会出现）：第一条 tool 消息就足以闭合它。
     *
     * 用集合语义而不是计数语义，正是为了避免「两个调用声明、只有一条结果」被误判成
     * 未闭合 —— 那种误判会让本来平衡的切点被拒，压缩白白损失范围。
     */
    @Test
    fun balancedCut_duplicateCallIdClosedBySingleResult() {
        val msgs = listOf(
            userMsg("u"),
            toolCallMsg("c1", "read_file", "{}"),
            toolCallMsg("c1", "read_file", "{}"),
            toolMsg("c1", "result"),
        )
        assertTrue(compactor.toolPairingBalanced(msgs, 4))
    }

    // ── selectRetainedTail ──────────────────────────────────────────

    @Test
    fun retainTail_declinesWhenTooShort() {
        val msgs = (0 until 5).map { userMsg("m$it") }
        assertNull(compactor.selectRetainedTail(msgs, 50))
    }

    @Test
    fun retainTail_declinesOpenToolCallAtTail() {
        val msgs = (0 until 12).flatMap { if (it == 11) listOf(toolCallMsg("open", "x", "{}")) else listOf(userMsg("m$it")) }
        assertNull(compactor.selectRetainedTail(msgs, 50))
    }

    @Test
    fun retainTail_floorAppliesWhenBudgetIsPlentiful() {
        // 短消息：预算宽裕时条数地板兜底，至少保留 minRetain 条
        val msgs = (0 until 20).map { userMsg("m$it") }
        val sel = compactor.selectRetainedTail(msgs, 1_000_000)
            ?: throw AssertionError("预算宽裕时应能选出可压缩范围")
        assertEquals(8, sel.retained.size) // 条数地板
        assertEquals(12, sel.shadowed.size)
        // 切点必须平衡（全用户消息 → 平凡平衡）
        assertTrue(compactor.toolPairingBalanced(msgs, sel.shadowed.size))
    }

    @Test
    fun retainTail_floorIsALowerBound_neverRetainsLessThanBudget() {
        // 契约（对齐 dsh selectCompactableRange 的意图，但保留条数地板）：
        // 条数地板是「至少保留」的下界，**不能**反过来把 token 预算已选中的保留量再砍掉。
        //
        // 历史：这里曾是 maxOf(预算, 地板)，等于「谁保留得少就按谁」。单条工具结果上万
        // token 时会把最近一轮对话一起压掉，模型看不到刚调过什么 → 立刻重复调用同一工具。
        // 现改为 minOf：地板只允许保留更多，不允许保留更少。
        val longMsg = "x".repeat(20_000) // ≈ 6.6k tokens/条
        val msgs = (0 until 12).map { userMsg(longMsg) }
        val retainTokens = 4_000 // 预算覆盖不到 1 条，但地板要求至少 8 条
        val sel = compactor.selectRetainedTail(msgs, retainTokens)!!
        // 地板生效：保留数不少于 minRetainMessages
        assertTrue(sel.retained.size >= compactor.minRetainMessages)
        assertEquals(msgs.size, sel.shadowed.size + sel.retained.size)
        assertTrue(compactor.toolPairingBalanced(msgs, sel.shadowed.size))
    }

    @Test
    fun retainTail_cutIsAlwaysBalanced_acrossToolRounds() {
        val msgs = (0 until 3).flatMap { toolRound(it) } // 12 条
        val sel = compactor.selectRetainedTail(msgs, 50)
            ?: throw AssertionError("工具会话应能选出可压缩范围")
        // 关键不变量：切点平衡，保留尾部不以 tool 消息开头（无孤立 tool）
        assertTrue(compactor.toolPairingBalanced(msgs, sel.shadowed.size))
        assertNotEquals("tool", sel.retained.first().role)
        // 保留尾部自身也必须平衡
        assertTrue(compactor.toolPairingBalanced(sel.retained, sel.retained.size))
    }

    @Test
    fun retainTail_respectsTokenBudget() {
        // 长消息在前、短消息在后：token 预算应能越过部分旧消息
        val msgs = (0 until 12).map {
            if (it < 4) userMsg("x".repeat(2000)) else userMsg("m$it")
        }
        // 预算取 4 条短消息的 token 左右，确保 keepFrom 由预算决定（> 条数地板）
        val retainTokens = compactor.estimateTokens((4 until 12).map { msgs[it] })
        val sel = compactor.selectRetainedTail(msgs, retainTokens)!!
        assertTrue(sel.shadowed.size >= 4)
        assertTrue(compactor.toolPairingBalanced(msgs, sel.shadowed.size))
    }

    @Test
    fun retainTail_nullWhenConversationTooShort() {
        // 12 条仍触发地板保留（预算极大时保留最近 8 条），而真正太短的对话返回 null
        val short = (0 until 5).map { userMsg("m$it") }
        assertNull(compactor.selectRetainedTail(short, 50))
        // 预算极大时不再返回 null：地板保证至少保留 minRetain 条并压缩其余
        val msgs = (0 until 12).map { userMsg("m$it") }
        val sel = compactor.selectRetainedTail(msgs, 1_000_000)!!
        assertEquals(8, sel.retained.size)
    }

    // ── pruneToolResults ────────────────────────────────────────────

    @Test
    fun prune_truncatesOversizedToolResultHeadTail() {
        // 阈值已对齐 dsh DEFAULTS：8192 触发 / 头 4096 / 尾 1024
        val long = "x".repeat(20_000)
        val msgs = mutableListOf(userMsg("u"), toolMsg("c1", long), assistantMsg("a"))
        compactor.pruneToolResults(msgs)
        val pruned = msgs[1].content!!
        assertTrue(pruned.length < 20_000)
        assertTrue(pruned.startsWith("x".repeat(4_096)))  // 头
        assertTrue(pruned.endsWith("x".repeat(1_024)))    // 尾
        assertTrue(pruned.contains("已截断"))
    }

    @Test
    fun prune_doesNotTouchResultsUnderThreshold() {
        // 8192 阈值下，5000 字符的结果应完整保留（旧阈值 3000 会误剪）
        val msgs = mutableListOf(userMsg("u"), toolMsg("c1", "y".repeat(5_000)), assistantMsg("a"))
        compactor.pruneToolResults(msgs)
        assertEquals(5_000, msgs[1].content!!.length)
    }

    @Test
    fun prune_neverSplitsSurrogatePairs() {
        // 😀 是增补平面字符，UTF-16 占 2 个 code unit。
        // 若按 String.length 截取，可能在代理对中间下刀，产出非法字符串。
        val emoji = "😀"
        val long = emoji.repeat(9_000) // 9000 个 code point > 8192 阈值
        val msgs = mutableListOf(toolMsg("c1", long))
        compactor.pruneToolResults(msgs)
        val pruned = msgs[0].content!!
        // 按 code point 计数：头 4096 + 尾 1024
        assertTrue(pruned.startsWith(emoji.repeat(4_096)))
        assertTrue(pruned.endsWith(emoji.repeat(1_024)))
        // 关键：结果必须是合法字符串（无孤立代理项）
        var i = 0
        while (i < pruned.length) {
            val cp = pruned.codePointAt(i)
            assertTrue("出现孤立代理项（代理对被切断）", !Character.isSurrogate(pruned[i]) || Character.isHighSurrogate(pruned[i]))
            i += Character.charCount(cp)
        }
    }

    @Test
    fun codePointLength_countsSupplementaryPlaneAsOne() {
        assertEquals(1, compactor.codePointLength("😀"))
        assertEquals(2, compactor.codePointLength("a😀"))
        // 与 UTF-16 length 的差别正是修复点
        assertNotEquals("😀".length, compactor.codePointLength("😀"))
    }

    @Test
    fun prune_leavesShortAndNonToolMessagesUntouched() {
        val msgs = mutableListOf(userMsg("u"), toolMsg("c1", "short"), assistantMsg("a"))
        compactor.pruneToolResults(msgs)
        assertEquals("short", msgs[1].content)
        assertEquals("u", msgs[0].content)
    }

    // ── buildCheckpoint ─────────────────────────────────────────────

    @Test
    fun checkpoint_replacesNotAppends() {
        val sys = ChatMessage(role = "system", content = "sys")
        val retained = listOf(userMsg("新消息"))
        val out = compactor.buildCheckpoint(sys, "摘要内容", retained)
        assertEquals(4, out.size)
        assertEquals("system", out[0].role)
        assertEquals("user", out[1].role)
        assertTrue(out[1].content!!.contains("<compacted-summary>"))
        assertTrue(out[1].content!!.contains("摘要内容"))
        assertEquals("assistant", out[2].role)
        assertEquals("新消息", out[3].content)
    }

    @Test
    fun checkpointTokens_growsWithSummaryLength() {
        val small = compactor.checkpointTokens("短")
        val large = compactor.checkpointTokens("长".repeat(500))
        assertTrue(large > small)
    }

    // ── renderForSummary ────────────────────────────────────────────

    @Test
    fun render_includesAllRolesAndBoundsArgs() {
        val msgs = listOf(
            userMsg("问题"),
            toolCallMsg("c1", "run_bash", "x".repeat(5000)),
            toolMsg("c1", "结果"),
            assistantMsg("回答")
        )
        val text = compactor.renderForSummary(msgs)
        assertTrue(text.contains("[用户]"))
        assertTrue(text.contains("问题"))
        assertTrue(text.contains("[助手-工具调用]"))
        assertTrue(text.contains("run_bash"))
        assertTrue(text.contains("[工具结果]"))
        assertTrue(text.contains("[助手]"))
        // 超长参数被截断（500 字符上限），不会把 5000 字符全量塞进摘要输入
        assertFalse(text.contains("x".repeat(4000)))
    }

    // ── 模型感知阈值 ────────────────────────────────────────────────

    @Test
    fun contextWindow_resolvesKnownModelsAndFallsBack() {
        assertEquals(128_000, ContextCompactor.contextWindowFor("gpt-4o"))
        assertEquals(128_000, ContextCompactor.contextWindowFor("gpt-4o-mini"))
        assertEquals(8_192, ContextCompactor.contextWindowFor("gpt-4"))
        assertEquals(16_384, ContextCompactor.contextWindowFor("gpt-3.5-turbo"))
        assertEquals(65_536, ContextCompactor.contextWindowFor("deepseek-chat"))
        assertEquals(200_000, ContextCompactor.contextWindowFor("claude-sonnet-4-20250514"))
        assertEquals(32_768, ContextCompactor.contextWindowFor("llama3.1:8b"))
        // nemotron：3-ultra 系列为 1M 窗口，其它 nemotron 回退 128k
        assertEquals(1_048_576, ContextCompactor.contextWindowFor("nemotron-3-ultra-free"))
        assertEquals(131_072, ContextCompactor.contextWindowFor("nemotron-70b-instruct"))
        // 未知模型回退 128k 默认窗口
        assertEquals(131_072, ContextCompactor.contextWindowFor(null))
        assertEquals(131_072, ContextCompactor.contextWindowFor("some-unknown-model"))
    }

    // ── headroomTokens（对齐 dsh BasicCompactionConfig.headroomTokens） ──

    @Test
    fun headroomTokens_capsThresholdBelowWindowMinusHeadroom() {
        // 8k 窗口 + 8k headroom：余量为 0，说明该模型装不下一次压缩调用，阈值退到 0 而不是负数
        val tight = ContextCompactor(headroomTokens = 8_000)
        assertTrue(tight.thresholdTokens("gpt-4o", 8_000) >= 0)
        // 128k 窗口：window × 0.8 = 102400 比 window - headroom = 120000 更紧 → 仍取比例值
        assertEquals(102_400, tight.thresholdTokens("gpt-4o"))
        // headroom 巨大时由余量主导：128k - 120k = 8k
        val huge = ContextCompactor(headroomTokens = 120_000)
        assertEquals(8_000, huge.thresholdTokens("gpt-4o"))
    }

    @Test
    fun headroomTokens_zeroDisablesReservation() {
        val noReserve = ContextCompactor(headroomTokens = 0)
        val withReserve = ContextCompactor(headroomTokens = 120_000)
        assertTrue(noReserve.thresholdTokens("gpt-4o") > withReserve.thresholdTokens("gpt-4o"))
    }

    @Test
    fun threshold_isRatioTimesWindow() {
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o"))          // 128000 × 0.8
        assertEquals(26_214, compactor.thresholdTokens("llama3.1:8b"))      // 32768 × 0.8
        assertEquals(20_480, compactor.retainTokensFor("gpt-4o"))           // 128000 × 0.16
    }

    @Test
    fun threshold_usesUserOverrideWhenProvided() {
        // 设置页「上下文窗口」手填值 >0 时覆盖模型表/默认推断
        assertEquals(51_200, compactor.thresholdTokens("gpt-4o", 64_000))            // 覆盖 64k × 0.8
        assertEquals(26_214, compactor.thresholdTokens("some-unknown-model", 32_768)) // 未知模型 + 覆盖 32k × 0.8
        assertEquals(20_480, compactor.retainTokensFor("gpt-4o", 128_000))           // 覆盖 128k × 0.16
        // 0（自动）与负数等同未覆盖
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 0))
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", -1))
    }
    @Test
    fun threshold_capsByMaxInputOverride() {
        // 只填窗口：窗口×0.8
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 0, 0))
        // 窗口 + 最大输入：取较小者（输入部分给输出/思考留预算）
        assertEquals(32_000, compactor.thresholdTokens("gpt-4o", 0, 32_000))       // min(102400, 32000)
        assertEquals(51_200, compactor.thresholdTokens("gpt-4o", 64_000, 51_200))  // min(51200, 51200)
        // 最大输入比窗口比例还大：不影响
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 0, 200_000))
        // 未知模型 + 窗口覆盖 + 最大输入
        assertEquals(24_000, compactor.thresholdTokens("unknown", 32_768, 24_000)) // min(26214, 24000)
    }

    @Test
    fun threshold_reservesOutputBudgetFromWindow() {
        // 输出预算 16k、窗口 128k：窗口比例（102400）本来就比「窗口−输出」（111616）更紧，
        // 阈值不变 —— 预留只在输出预算大到吃穿 20% 缺口时才起作用。
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 128_000, 0, 0))
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 128_000, 0, 16_384))
        // 输出预算 30k：吃掉 23% 窗口，但封顶 5%（128k × 5% = 6400）后只扣 6400，
            // 「窗口 − 预留」= 121600 仍比窗口比例 102400 宽松 → 阈值不变。
            //
            // 旧口径这里会得到 98_000（直接扣满 30k）。改口径的理由见
            // thresholdTokens 的注释：max_tokens 是上限不是预留，扣满会冻结输入空间。
            assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 128_000, 0, 30_000))
            // 本地小窗口 + 大输出预算：32k 窗口 × 5% = 1638 封顶，同样不压阈值。
            assertEquals(26_214, compactor.thresholdTokens("local", 32_768, 0, 0))
            assertEquals(26_214, compactor.thresholdTokens("local", 32_768, 0, 16_384))
            // 输出预算 ≥ 窗口：封顶后只扣 5%，退回窗口比例（否则阈值算成 0，压缩会永远触发）
            assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 128_000, 0, 200_000))
            // 与 maxInput 一起生效：maxInput 是硬上限，优先于一切推断
        assertEquals(64_000, compactor.thresholdTokens("gpt-4o", 128_000, 64_000, 30_000))
    }

    /**
     * 输出预留封顶：大窗口 + 大 max_tokens 不得冻结输入空间。
     *
     * 现场参数：sensenova-6.9-flash，窗口 1,048,576、max_tokens 393,216（官方上限，
     * 用户无权调小）。旧口径直接扣满 max_tokens → 阈值 655,360（62.5% 窗口），
     * 用户看到「1M 窗口却只能用 63 万」。封顶 5% 后阈值回到 838,860（80%）。
     */
    @Test
    fun outputReserve_isCappedAtFivePercentOfWindow() {
        val window = 1_048_576
        val maxTokens = 393_216
        // 封顶值 = 窗口 × 5% = 52,428；「窗口 − 预留」= 996,148 比比例线 838,860 宽松
        assertEquals(838_860, compactor.thresholdTokens("sensenova-6.9-flash", window, 0, maxTokens))
        // 对照：不传输出预算时结果相同 —— 说明封顶后输出预留已不再是瓶颈
        assertEquals(838_860, compactor.thresholdTokens("sensenova-6.9-flash", window, 0, 0))
        // 保留预算同样按封顶后的口径算：(1,048,576 − 52,428) × 0.16
        assertEquals(159_383, compactor.retainTokensFor("sensenova-6.9-flash", window, maxTokens))
        // 小 max_tokens 不受封顶影响：128k 窗口、4k 输出 → 预留 4k，仍取比例线
        assertEquals(102_400, compactor.thresholdTokens("gpt-4o", 128_000, 0, 4_096))
    }
    
    /** sensenova 系列登记为 1M 窗口，避免清空手填窗口后回落到 128k。 */
    @Test
    fun contextWindow_sensenovaIsOneMillion() {
        assertEquals(1_048_576, ContextCompactor.contextWindowFor("sensenova-6.9-flash"))
        assertEquals(1_048_576, ContextCompactor.contextWindowFor("openai/sensenova-6.9-flash"))
    }

    @Test
    fun threshold_deductsOutputAndHeadroomConsecutively() {
        // 对齐 dsh resolveCompactSpec：**两级连续扣减** window − output − headroom。
        //
        // 旧实现是「各自独立取 min」= window − max(output, headroom)：
        //   window=128000, output=8192, headroom=8192
        //     正确 = 111616，旧实现 = 119808（高 8192 → 压缩触发偏晚 → 撞 finish_reason=length）
        val c = ContextCompactor(headroomTokens = 8_192)
        // ⚠️ 2026-12 起输出预留**封顶**：outputReserve = min(max_tokens, window × 0.05)。
        // window=128000 → cap=6400。所以 8192 与 20000 都被封到 6400：
        //   预算 = 128000 − 6400 − 8192 = 113408 > 102400 → 比例主导，阈值 = 102400。
        // 封顶的理由见 ContextCompactor.OUTPUT_RESERVE_RATIO：max_tokens 是上限不是预留，
        // 扣满会把半个窗口冻结（1M 窗口 + 393216 max_tokens → 阈值只剩 62.5%）。
        assertEquals(102_400, c.thresholdTokens("gpt-4o", 128_000, 0, 8_192))
        assertEquals(102_400, c.thresholdTokens("gpt-4o", 128_000, 0, 20_000))
        // 比例值更紧时仍由比例主导
        assertEquals(102_400, c.thresholdTokens("gpt-4o", 128_000, 0, 0))
        // 让扣减真正生效：小窗口下 cap 不生效，连续扣减才看得出来。
        // window=8192 → cap=409 → 8192−409−8192 = 负数 → 钳到 1。
        // 换 window=20000（cap=1000）：20000−1000−8192 = 10808 < 16000（比例）→ 10808。
        assertEquals(10_808, c.thresholdTokens("gpt-4o", 20_000, 0, 20_000))
    }

    @Test
    fun threshold_neverGoesBelowOne() {
        // 小窗口 + 大输出 + 大 headroom：预算可能被扣成 0 或负数，
        // 必须钳到 1，否则「阈值 0」会让每一轮都触发压缩。
        val c = ContextCompactor(headroomTokens = 8_000)
        assertTrue(c.thresholdTokens("local", 8_000, 0, 7_999) >= 1)
        assertTrue(c.thresholdTokens("local", 4_000, 0, 4_000) >= 1)
    }

    @Test
    fun retain_budgetAlsoReservesOutput() {
        // 保留预算从「可装输入的窗口」算：窗口 − 输出预算，再乘保留比例。
        assertEquals(20_480, compactor.retainTokensFor("gpt-4o", 128_000, 0))
        // 输出预留封顶 5%（cap=6400）→ (128000−6400)×0.16 = 19456（旧值 17858 是未封顶的）。
        assertEquals(19_456, compactor.retainTokensFor("gpt-4o", 128_000, 16_384))
        // 输出预算 ≥ 窗口：同样封顶到 cap → 仍是 19456（不再退回总窗口口径）。
        assertEquals(19_456, compactor.retainTokensFor("gpt-4o", 128_000, 200_000))
    }
    fun overflowClassification_matchesKnownProviderMessages() {
        assertTrue(ContextCompactor.isContextWindowExceededError("This model maximum context length is 128000 tokens"))
        assertTrue(ContextCompactor.isContextWindowExceededError("context_length_exceeded maximum context length"))
        assertTrue(ContextCompactor.isContextWindowExceededError("input is too long for this model"))
        assertTrue(ContextCompactor.isContextWindowExceededError("input exceeds the model context window limit"))
        assertTrue(ContextCompactor.isContextWindowExceededError("request too large for model context"))
        assertTrue(ContextCompactor.isContextWindowExceededError("context window exceeded"))
        // SenseNova 网关对超大请求的通用拒收文案（无 context/length 字样）
        assertTrue(ContextCompactor.isContextWindowExceededError("HTTP 400: inference request is invalid"))
        assertTrue(ContextCompactor.isContextWindowExceededError("The request is invalid"))
        // 反向契约：网关的**内容安全**拒收不得被当成上下文溢出。
        //
        // 曾经把它收进溢出模式列表，结果一个只有 1.8 万 token、远没到阈值的会话，
        // 一遇安全拒收就被 `forceCompactForOverflow` 强制激进裁剪（无视压力阈值），
        // 用户看到「没超限却被压缩」，且压缩在错误时机改列表，随后引发下标越界。
        assertFalse(
            "内容安全拒收不属于上下文溢出",
            ContextCompactor.isContextWindowExceededError(
                "HTTP -1: Inappropriate input/output rejected for security reasons"
            )
        )
    }

    @Test
    fun summaryMaxTokens_takesConfiguredValueVerbatim() {
        // 设置值原样使用，不做任何保底抬升
        assertEquals(65_536, ContextCompactor.summaryMaxTokens(65_536))
        assertEquals(1_024, ContextCompactor.summaryMaxTokens(1_024))
        // 仅当配置为 0（未设置 / 表示不限制）时回退
        assertEquals(ContextCompactor.DEFAULT_SUMMARY_MAX_TOKENS, ContextCompactor.summaryMaxTokens(0))
    }

    @Test
    fun overflowClassification_doesNotMatchUnrelatedErrors() {
        assertFalse(ContextCompactor.isContextWindowExceededError("context window size must be positive"))
        assertFalse(ContextCompactor.isContextWindowExceededError("invalid input: temperature exceeds maximum allowed value"))
        assertFalse(ContextCompactor.isContextWindowExceededError("HTTP 401: unauthorized"))
        assertFalse(ContextCompactor.isContextWindowExceededError(""))
    }

    // ── 端到端：一次完整压缩流程的切点不变量 ─────────────────────────

    @Test
    fun fullSelectionKeepsBalancedInvariant() {
        // 5 轮工具会话（20 条非 system 消息）
        val msgs = (0 until 5).flatMap { toolRound(it) }
        val sel = compactor.selectRetainedTail(msgs, compactor.retainTokensFor("gpt-4o")) ?: return
        // 无论保留多少，切点与保留尾部都必须平衡
        assertTrue(compactor.toolPairingBalanced(msgs, sel.shadowed.size))
        assertTrue(compactor.toolPairingBalanced(sel.retained, sel.retained.size))
        assertEquals(msgs.size, sel.shadowed.size + sel.retained.size)
        // 替换后整体（含检查点）不引入孤立 tool
        val replacement = compactor.buildCheckpoint(
            ChatMessage(role = "system", content = "sys"),
            "## 核心请求与目标\n- 完成测试",
            sel.retained
        )
        assertTrue(compactor.toolPairingBalanced(replacement, replacement.size))
    }

    // ══ 对齐 deepseek-harness 补充的结构性机制 ══════════════════════

    /** 断言抛出指定异常；未抛出或类型不符均失败（不依赖 JUnit 版本）。 */
    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw e
        }
        throw AssertionError("期望抛出 ${T::class.java.simpleName}，但没有抛出")
    }

    /** 5 轮工具会话（20 条）下的一个合法选择，用于稳定性/收缩测试。 */
    private fun selectionOf20(): Pair<List<ChatMessage>, ContextCompactor.RetainedSelection> {
        val msgs = (0 until 5).flatMap { toolRound(it) }
        val sel = compactor.selectRetainedTail(msgs, 50)
            ?: throw AssertionError("5 轮工具会话应能选出可压缩范围")
        return msgs to sel
    }

    // ── 双向 tool-pairing 边界（对齐 dsh Before/After） ───────────────

    @Test
    fun balancedBeforeAndAfterAreOffsetByOne() {
        // [user, toolCall(c1), tool(c1), assistant] → 切点 0 平衡；切点 1（截断在调用后）不平衡
        val msgs = listOf(
            userMsg("问题"),
            toolCallMsg("c1"),
            toolMsg("c1", "结果"),
            assistantMsg("回答")
        )
        assertTrue(compactor.isBalancedBefore(msgs, 0))
        assertFalse(compactor.isBalancedBefore(msgs, 2))   // 调用已发起、结果未回
        assertTrue(compactor.isBalancedBefore(msgs, 3))    // 结果已回
        // After(i) == Before(i+1)：同一条边界的两种说法
        assertTrue(compactor.isBalancedAfter(msgs, 0))
        assertFalse(compactor.isBalancedAfter(msgs, 1))
        assertEquals(
            compactor.isBalancedBefore(msgs, 2),
            compactor.isBalancedAfter(msgs, 1)
        )
    }

    // ── 稳定性校验（对齐 dsh assertSelectedSpanStable） ───────────────

    @Test
    fun spanStable_passesWhenNothingChanged() {
        val (msgs, sel) = selectionOf20()
        compactor.assertSpanStable(msgs, sel) // 不应抛出
    }

    @Test
    fun spanStable_passesWhenTailAppendedDuringSummarization() {
        val (msgs, sel) = selectionOf20()
        // dsh selected-span 语义：范围外新增节点保持可见，不算失效
        val grown = msgs + userMsg("摘要期间新发的消息")
        compactor.assertSpanStable(grown, sel) // 不应抛出
    }

    @Test
    fun spanStable_throwsWhenSpanRewritten() {
        val (msgs, sel) = selectionOf20()
        val rewritten = listOf(userMsg("历史被编辑了")) + msgs.drop(1)
        expectThrows<SurfaceChangedException> { compactor.assertSpanStable(rewritten, sel) }
    }

    @Test
    fun spanStable_throwsWhenListShrunkBelowRange() {
        val (msgs, sel) = selectionOf20()
        val shrunk = msgs.take(1)
        expectThrows<SurfaceChangedException> { compactor.assertSpanStable(shrunk, sel) }
    }

    // ── 收缩验证（对齐 dsh shrink 检查） ─────────────────────────────

    @Test
    fun validateShrink_rejectsSummaryLargerThanShadowed() {
        val shadowedTokens = 100
        val hugeSummary = "长".repeat(10_000)
        expectThrows<IllegalArgumentException> {
            compactor.validateShrink(hugeSummary, shadowedTokens)
        }
    }

    @Test
    fun validateShrink_acceptsSmallerSummary() {
        val shadowedTokens = 10_000
        compactor.validateShrink("## 核心请求与目标\n- 很短的摘要", shadowedTokens) // 不应抛出
    }

    // ── 选择结果携带显式 range ───────────────────────────────────────

    @Test
    fun selectionRangeMatchesShadowedSlice() {
        val (msgs, sel) = selectionOf20()
        assertEquals(0, sel.shadowedRange.first)
        assertEquals(sel.shadowed.size - 1, sel.shadowedRange.last)
        // 按区间回取，必须与原切片一致（事务提交阶段依赖此不变量）
        assertEquals(sel.shadowed, msgs.subList(sel.shadowedRange.first, sel.shadowedRange.last + 1))
        assertEquals(sel.retained, msgs.subList(sel.shadowedRange.last + 1, msgs.size))
    }

    // ── token 计量校准（对齐 dsh token-meter 的双轨） ─────────────────

    @Test
    fun calibrate_firstSampleAdoptedDirectly() {
        val c = ContextCompactor()
        assertFalse(c.isCalibrated)
        // provider 报 300，启发式算 100 → 系数应为 3
        c.calibrate(promptTokens = 300, heuristicTokens = 100)
        assertTrue(c.isCalibrated)
        assertEquals(3.0, c.tokenScaleValue, 1e-6)
    }

    @Test
    fun calibrate_emaConvergesTowardRatioNotJump() {
        val c = ContextCompactor()
        c.calibrate(100, 100)              // 首个样本：系数 = 1.0
        assertEquals(1.0, c.tokenScaleValue, 1e-6)
        c.calibrate(200, 100)              // 比值 2.0，EMA(α=0.3) 只拉动三成
        assertEquals(1.3, c.tokenScaleValue, 1e-6)
        for (i in 0 until 50) c.calibrate(200, 100)
        assertEquals(2.0, c.tokenScaleValue, 1e-3)   // 反复观测后收敛到真实比值
    }

    @Test
    fun calibrate_clampsExtremeRatios() {
        val c = ContextCompactor()
        c.calibrate(promptTokens = 100_000, heuristicTokens = 100)   // 比值 1000
        assertEquals(ContextCompactor.MAX_TOKEN_SCALE, c.tokenScaleValue, 1e-6)
        val c2 = ContextCompactor()
        c2.calibrate(promptTokens = 1, heuristicTokens = 10_000)     // 比值 0.0001
        assertEquals(ContextCompactor.MIN_TOKEN_SCALE, c2.tokenScaleValue, 1e-6)
    }

    @Test
    fun calibrate_ignoresNonPositiveInputs() {
        val c = ContextCompactor()
        c.calibrate(0, 100)
        c.calibrate(100, 0)
        c.calibrate(-5, 100)
        assertFalse(c.isCalibrated)   // 无效样本不得污染系数，也不得计入学到的样本数
        assertEquals(1.0, c.tokenScaleValue, 1e-6)
    }

    @Test
    fun rawEstimateStaysUncalibratedToAvoidFeedbackLoop() {
        val c = ContextCompactor()
        val msgs = listOf(userMsg("a".repeat(300)))
        val raw = c.rawEstimateTokens(msgs)
        c.calibrate(promptTokens = raw * 2, heuristicTokens = raw)   // 系数 → 2.0
        // 未校准口径必须纹丝不动：calibrate 的分母若用已校准值，比值恒为 1，校准会空转
        assertEquals(raw, c.rawEstimateTokens(msgs))
        assertEquals((raw * 2.0).toInt(), c.estimateTokens(msgs))
    }

    @Test
    fun calibrate_scalesToolsEstimateToo() {
        val c = ContextCompactor()
        val tools = listOf(
            com.mcp.toolbox.ToolDef(
                name = "read_file",
                description = "读取文件内容",
                handler = { _: kotlinx.serialization.json.JsonObject -> "{}" }
            )
        )
        val raw = c.rawEstimateToolsTokens(tools)
        assertTrue(raw > 0)
        assertEquals(raw, c.estimateToolsTokens(tools))          // 未校准时两者相等
        c.calibrate(promptTokens = raw * 2, heuristicTokens = raw)
        assertEquals((raw * 2.0).toInt(), c.estimateToolsTokens(tools))
    }

    // ── DeepSeek session rotation 审查修复（2026-02） ─────────────────

    @Test
    fun shouldRotateDeepSeek_usesThisSessionPromptTokensOnly() {
        val c = ContextCompactor()
        // 阈值未配置（0）→ 永不轮转：窗口未知时宁可交给溢出恢复，也不猜窗口提前轮转
        assertFalse(c.shouldRotateDeepSeek(lastPromptTokens = 999_999, threshold = 0))
        // 未达阈值 → 不轮转
        assertFalse(c.shouldRotateDeepSeek(lastPromptTokens = 79_999, threshold = 80_000))
        // 达到/超过阈值 → 轮转（>=，服务端上报等于阈值时上下文已满）
        assertTrue(c.shouldRotateDeepSeek(lastPromptTokens = 80_000, threshold = 80_000))
        assertTrue(c.shouldRotateDeepSeek(lastPromptTokens = 120_000, threshold = 80_000))
        // 尚无上报值（0）→ 不轮转：0 代表「本会话还没有数据」，
        // 不能沿用别的会话的旧数值（那是全局变量版本的真实 bug）
        assertFalse(c.shouldRotateDeepSeek(lastPromptTokens = 0, threshold = 80_000))
    }

    @Test
    fun renderForSummary_canSkipSystemAndKeepsToolCalls() {
        val messages = listOf(
            ChatMessage(role = "system", content = "系统提示词"),
            userMsg("帮我看一下 /a.txt"),
            toolCallMsg("c1", "read_file", """{"path":"/a.txt"}"""),
            toolMsg("c1", "文件内容"),
            assistantMsg("读完了")
        )
        val withSystem = compactor.renderForSummary(messages)
        assertTrue(withSystem, withSystem.contains("[系统]"))
        assertTrue(withSystem, withSystem.contains("[助手-工具调用]"))
        assertTrue(withSystem, withSystem.contains("read_file({\"path\":\"/a.txt\"})"))
        assertTrue(withSystem, withSystem.contains("[工具结果]"))

        // rotation 场景：system 会被同一条消息里的 system + 工具清单覆盖，必须跳过
        val withoutSystem = compactor.renderForSummary(messages, includeSystem = false)
        assertFalse(withoutSystem, withoutSystem.contains("[系统]"))
        // 工具调用绝不能丢：原实现只取 content/reasoning，assistant(tool_calls) 会被整条跳过
        assertTrue(withoutSystem, withoutSystem.contains("[助手-工具调用]"))
        assertTrue(withoutSystem, withoutSystem.contains("read_file"))
    }

    @Test
    fun rotationNeedsSystemReinject_onlyForNonFirstMessageWithTools() {
        // 轮转通常发生在「非首条消息」——新服务端会话必须补注入 system + 工具清单
        assertTrue(compactor.rotationNeedsSystemReinject(isFirstMessage = false, hasTools = true))
        // 首条消息里已经注入过，重复注入会让模型看到两份协议指南
        assertFalse(compactor.rotationNeedsSystemReinject(isFirstMessage = true, hasTools = true))
        // 没有工具就没有工具清单，无需注入
        assertFalse(compactor.rotationNeedsSystemReinject(isFirstMessage = false, hasTools = false))
    }
}
