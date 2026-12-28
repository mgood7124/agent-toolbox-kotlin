package com.mcp.core.subagent

import com.mcp.core.session.SessionHeader
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 结算通知、结构化交卷与归档准入的契约。
 *
 * 这三处的共同点是：**它们决定父 Agent 拿到什么结论、以及会话被归档时
 * 会不会留下攥着工作目录的孤儿**。
 */
class SubagentNoticeTest {

    private fun result(
        output: String = "改完了登录流程",
        structured: JsonObject? = null,
        diagnostic: String? = null,
        telemetry: SubagentTelemetry? = null,
        stopReason: SubagentStopReason = SubagentStopReason.COMPLETED,
    ) = SubagentResult(output, structured, diagnostic, stopReason, telemetry)

    // ── 结算通知 ────────────────────────────────────────────────────────────

    @Test
    fun `可续接的完成文案提到还能再发消息`() {
        val s = settlementSummary("c1", SubagentStopReason.COMPLETED, continuable = true)
        assertTrue(s.contains("c1"))
        assertTrue(s.contains("除非你再给它发消息"))
    }

    @Test
    fun `不可续接的完成文案说明它接不了消息`() {
        val s = settlementSummary("c1", SubagentStopReason.COMPLETED, continuable = false)
        assertTrue(s.contains("不接受后续消息"))
    }

    @Test
    fun `七种终态七种措辞`() {
        // 模型据此采取的动作完全不同，混成一句话等于让它瞎猜。
        val map = mapOf(
            SubagentStopReason.ABORTED to "被停掉",
            SubagentStopReason.MAX_TOKENS to "token 上限",
            SubagentStopReason.REFUSAL to "拒绝执行",
            SubagentStopReason.ERROR to "失败",
            SubagentStopReason.QUEUE_TIMEOUT to "排队",
            SubagentStopReason.SKIPPED to "跳过",
        )
        for ((reason, needle) in map) {
            assertTrue(reason.wire + " 的文案里应有「" + needle + "」",
                settlementSummary("c1", reason, true).contains(needle))
        }
    }

    @Test
    fun `认不出的终态按未完成报告`() {
        val weird = object : SubagentStopReason { override val wire = "某个后端新加的变体" }
        val s = settlementSummary("c1", weird, true)
        assertTrue(s.contains("异常结束"))
        assertTrue("绝不静默当成功", !s.contains("已完成"))
    }

    @Test
    fun `结算通知带摘要与收尾正文`() {
        val n = createSettlementMessage("c1", result("改完了"), continuable = true)
        assertTrue(n.text.contains("c1"))
        assertTrue(n.text.contains("它的收尾消息："))
        assertTrue(n.text.contains("改完了"))
    }

    @Test
    fun `没有收尾正文时明说没有`() {
        val n = createSettlementMessage("c1", result(""))
        assertTrue(n.text.contains("没有留下收尾消息"))
    }

    @Test
    fun `结构化结果被带上`() {
        val s = buildJsonObject { put("answer", 42) }
        val n = createSettlementMessage("c1", result("x", structured = s))
        assertTrue(n.text.contains("结构化结果"))
        assertTrue(n.text.contains("42"))
    }

    @Test
    fun `结算归属与 Agent 消息分开`() {
        // 混成一种的话，转录会把管理器的话记在子 Agent 名下——
        // 等于替它编造了它没说过的话。
        val n = createSettlementMessage("c1", result("x"))
        val settled = n.source as SubagentSettledMessageSource
        assertEquals("subagent-settled", settled.kind)
        assertEquals("notice", settled.form)
        assertEquals("c1", settled.senderSessionId)
        assertEquals("agent-message", AgentMessageSource(senderSessionId = "c1").kind)
    }

    @Test
    fun `遥测未知就整项省略`() {
        // 报 0 等于告诉父 Agent「这次委派几乎没花钱」，结论正好反过来。
        val n = createSettlementMessage(
            "c1", result("x", telemetry = SubagentTelemetry(rounds = 3, totalTokens = -1L, durationMs = 1200L)),
        )
        assertTrue(n.text.contains("3 轮"))
        assertTrue(n.text.contains("1.2s"))
        assertFalse(n.text.contains("tokens"))
    }

    // ── 结构化交卷 ──────────────────────────────────────────────────────────

    private val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            put("answer", buildJsonObject { put("type", "integer") })
            put("note", buildJsonObject { put("type", "string") })
        }
        put("required", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("answer"))))
    }

    @Test
    fun `合法值通过暂存`() {
        val cap = StructuredCapture(schema)
        val value = buildJsonObject { put("answer", 42) }
        assertNull(cap.stage("e1", value))
        assertFalse(cap.acceptsInput())
    }

    @Test
    fun `缺必填字段给出可自愈的错误`() {
        val cap = StructuredCapture(schema)
        val err = cap.stage("e1", buildJsonObject { put("note", "x") })
        assertNotNull(err)
        assertTrue(err!!.contains("answer"))
    }

    @Test
    fun `类型不符被拒`() {
        val cap = StructuredCapture(schema)
        val err = cap.stage("e1", buildJsonObject { put("answer", "不是数字") })
        assertNotNull(err)
    }

    @Test
    fun `只有权威执行成功后才提交`() {
        // 模型可能调了这个工具但执行失败。一步到位会把从未发生的结果报给父 Agent。
        val cap = StructuredCapture(schema)
        cap.stage("e1", buildJsonObject { put("answer", 42) })
        assertNull("暂存阶段还没有结果", cap.captured)
        assertNotNull(cap.commit("e1"))
        assertEquals(42, cap.captured!!["answer"].toString().toInt())
    }

    @Test
    fun `失败的暂存不提交且重新打开输入`() {
        val cap = StructuredCapture(schema)
        cap.stage("e1", buildJsonObject { put("answer", 1) })
        cap.discard("e1")
        assertNull(cap.captured)
        assertTrue("一次失败的尝试不该把这次运行锁死", cap.acceptsInput())
    }

    @Test
    fun `已交卷后不再执行后续调用`() {
        val cap = StructuredCapture(schema)
        cap.stage("e1", buildJsonObject { put("answer", 1) })
        cap.commit("e1")
        val err = cap.stage("e2", buildJsonObject { put("answer", 2) })
        assertNotNull(err)
        assertTrue(err!!.contains("已记录"))
    }

    @Test
    fun `有子 Agent 或有未处理输入时不允许交卷`() {
        val cap = StructuredCapture(schema)
        assertFalse(cap.canComplete(ownedChildren = 1, hasPendingInbox = false))
        assertFalse(cap.canComplete(ownedChildren = 0, hasPendingInbox = true))
        assertTrue(cap.canComplete(0, false))
    }

    @Test
    fun `声明了 schema 却没交卷 降级为失败`() {
        // 一次干净的散文收尾，对声明了结构化契约的运行来说就是失败。
        assertEquals(
            SubagentStopReason.ERROR,
            downgradeWhenStructuredMissing(true, false, SubagentStopReason.COMPLETED),
        )
        assertEquals(
            SubagentStopReason.COMPLETED,
            downgradeWhenStructuredMissing(true, true, SubagentStopReason.COMPLETED),
        )
        assertEquals(
            SubagentStopReason.COMPLETED,
            downgradeWhenStructuredMissing(false, false, SubagentStopReason.COMPLETED),
        )
    }

    // ── 归档准入 ────────────────────────────────────────────────────────────

    private fun childHeader(parent: String?, origin: String?) =
        SessionHeader(id = "?", createdAt = 0, parentSession = parent, origin = origin)

    @Test
    fun `只有同时具备 parentSession 与 origin 的才算依赖`() {
        assertTrue(SubagentArchiveAdmission.isSubagentChild(childHeader("p", "subagent")))
        assertFalse(SubagentArchiveAdmission.isSubagentChild(SessionHeader(id = "?", createdAt = 0)))
        assertFalse(SubagentArchiveAdmission.isSubagentChild(childHeader("p", null)))
    }

    @Test
    fun `fork 不被拖住`() {
        val headers = mapOf(
            "c1" to childHeader("p", null),
        )
        val running = SubagentArchiveAdmission.runningDescendants(
            rootSessionId = "p",
            childIdsOf = { if (it == "p") listOf("c1") else emptyList() },
            readHeader = { headers[it] },
            isRunning = { true },
        )
        assertTrue("fork 是独立对话，不该被父会话的归档拖住", running.isEmpty())
    }

    @Test
    fun `只停正在跑的`() {
        val headers = mapOf(
            "c1" to childHeader("p", "subagent"),
            "c2" to childHeader("p", "subagent"),
        )
        val running = SubagentArchiveAdmission.runningDescendants(
            rootSessionId = "p",
            childIdsOf = { if (it == "p") listOf("c1", "c2") else emptyList() },
            readHeader = { headers[it] },
            isRunning = { it == "c1" },
        )
        assertEquals(listOf("c1"), running.map { it.childSessionId })
    }

    @Test
    fun `损坏的 header 链不会死循环`() {
        // 成环的血缘必须终止，否则归档一个会话能把 App 挂住。
        val headers = mapOf(
            "a" to childHeader("b", "subagent"),
            "b" to childHeader("a", "subagent"),
        )
        val running = SubagentArchiveAdmission.runningDescendants(
            rootSessionId = "a",
            childIdsOf = { if (it == "a") listOf("b") else listOf("a") },
            readHeader = { headers[it] },
            isRunning = { false },
        )
        assertTrue(running.isEmpty())
    }

    @Test
    fun `一个子 Agent 拒绝停止不连累兄弟`() {
        val failed = SubagentArchiveAdmission.stopAll(
            listOf(
                SubagentArchiveAdmission.RunningDescendant("c1", "p", 1),
                SubagentArchiveAdmission.RunningDescendant("c2", "p", 1),
            ),
            stop = { if (it.childSessionId == "c1") throw IllegalStateException("拒绝") },
        )
        assertEquals(listOf("c1"), failed)
    }
}
