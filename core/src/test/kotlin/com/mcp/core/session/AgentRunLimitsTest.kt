package com.mcp.core.session

import com.mcp.core.llm.BackendType
import com.mcp.core.llm.usesTextToolProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「Agent 运行参数」归一化与续聊闸门的纯函数测试。
 *
 * 判据放在 core（无 Android 依赖），才能在 JVM 单测里把「主会话 + 子会话、全后端共用」
 * 的口径锁住（见 AGENTS.md §7 / §4.16）。这里覆盖 `ChatBridge.agentRunLimits()` 与
 * `AgentOrchestrator.refreshSettings()` 共同依赖的 `resolve` / `verdict`。
 */
class AgentRunLimitsTest {

    private fun defaultLimits() = AgentRunLimits.resolve(
        maxRoundsRaw = AgentRunLimits.DEFAULT_MAX_ROUNDS,
        timeoutSecRaw = AgentRunLimits.DEFAULT_TIMEOUT_SEC,
        taskIntervalSecRaw = AgentRunLimits.DEFAULT_TASK_INTERVAL_SEC,
        retryMaxRaw = AgentRunLimits.DEFAULT_RETRY_MAX,
        retryIntervalSecRaw = AgentRunLimits.DEFAULT_RETRY_INTERVAL_SEC,
    )

    @Test
    fun `默认值口径 与子 Agent 编排原默认值一致`() {
        val l = defaultLimits()
        assertEquals(8, l.maxRounds)
        assertEquals(180_000L, l.timeoutMs)
        assertEquals(3_000L, l.taskIntervalMs)
        assertEquals(3, l.retryMax)
        assertEquals(3_000L, l.retryIntervalMs)
    }

    @Test
    fun `合法值原样保留`() {
        val l = AgentRunLimits.resolve(
            maxRoundsRaw = 25,
            timeoutSecRaw = 600,
            taskIntervalSecRaw = 12.5f,
            retryMaxRaw = 7,
            retryIntervalSecRaw = 9.5f,
        )
        assertEquals(25, l.maxRounds)
        assertEquals(600_000L, l.timeoutMs)
        assertEquals(12_500L, l.taskIntervalMs)
        assertEquals(7, l.retryMax)
        assertEquals(9_500L, l.retryIntervalMs)
    }

    @Test
    fun `最大轮数小于等于0 回退默认 防 while 一轮不跑`() {
        assertEquals(8, AgentRunLimits.resolve(0, 180, 3f, 3, 3f).maxRounds)
        assertEquals(8, AgentRunLimits.resolve(-5, 180, 3f, 3, 3f).maxRounds)
    }

    @Test
    fun `越界值按口径夹取 主子会话一致`() {
        val l = AgentRunLimits.resolve(
            maxRoundsRaw = 999,         // 轮数不夹取，用户填什么是什么
            timeoutSecRaw = 2,          // 下限 10s
            taskIntervalSecRaw = 999f,  // 上限 30s
            retryMaxRaw = 0,            // 下限 1
            retryIntervalSecRaw = 0.1f, // 下限 0.5s
        )
        assertEquals(999, l.maxRounds)
        assertEquals(10_000L, l.timeoutMs)
        assertEquals(30_000L, l.taskIntervalMs)
        assertEquals(1, l.retryMax)
        assertEquals(500L, l.retryIntervalMs)
    }

    @Test
    fun `verdict 未达上限允许续聊`() {
        val l = defaultLimits()
        assertEquals(AgentRunLimits.Verdict.ALLOW, AgentRunLimits.verdict(0, 0L, l))
        assertEquals(AgentRunLimits.Verdict.ALLOW, AgentRunLimits.verdict(7, 179_000L, l))
    }

    @Test
    fun `verdict 轮数达上限即停 边界等于也停`() {
        val l = defaultLimits()
        assertEquals(AgentRunLimits.Verdict.MAX_ROUNDS, AgentRunLimits.verdict(8, 0L, l))
        assertEquals(AgentRunLimits.Verdict.MAX_ROUNDS, AgentRunLimits.verdict(99, 0L, l))
    }

    @Test
    fun `verdict 整体超时达上限即停 边界等于也停`() {
        val l = defaultLimits()
        assertEquals(AgentRunLimits.Verdict.TIMEOUT, AgentRunLimits.verdict(0, 180_000L, l))
        assertEquals(AgentRunLimits.Verdict.TIMEOUT, AgentRunLimits.verdict(0, 999_999L, l))
    }

    @Test
    fun `verdict 轮数上限优先于超时`() {
        val l = defaultLimits()
        assertEquals(
            AgentRunLimits.Verdict.MAX_ROUNDS,
            AgentRunLimits.verdict(8, 999_999L, l),
        )
    }

    @Test
    fun `verdict timeoutMs 非正时不判超时守卫生效`() {
        // resolve 把 timeout 夹到 >= 10s，无法产出 0；直接构造 Limits 覆盖
        // `timeoutMs > 0` 守卫：0 表示「不因整体超时停」，任何 elapsed 都放行。
        val noTimeout = AgentRunLimits.Limits(
            maxRounds = 8,
            timeoutMs = 0L,
            taskIntervalMs = 0L,
            retryMax = 3,
            retryIntervalMs = 0L,
        )
        assertEquals(
            AgentRunLimits.Verdict.ALLOW,
            AgentRunLimits.verdict(0, Long.MAX_VALUE, noTimeout),
        )
    }

    @Test
    fun `文本协议后端额外抖动 设置5秒落在5到8秒`() {
        val base = 5_000L
        assertEquals(5_000L, AgentRunLimits.continuationDelayMs(base, true, 0L))
        assertEquals(6_500L, AgentRunLimits.continuationDelayMs(base, true, 1_500L))
        assertEquals(8_000L, AgentRunLimits.continuationDelayMs(base, true, AgentRunLimits.JITTER_MAX_MS))
        // 闭区间逐点验证：任何随机值都不会把间隔推出 [5s, 8s]
        for (r in 0L..AgentRunLimits.JITTER_MAX_MS) {
            val d = AgentRunLimits.continuationDelayMs(base, true, r)
            assertTrue("$r -> $d 超出 [5000,8000]", d in 5_000L..8_000L)
        }
    }

    @Test
    fun `非文本协议后端固定间隔 不受随机值影响`() {
        assertEquals(5_000L, AgentRunLimits.continuationDelayMs(5_000L, false, 0L))
        assertEquals(5_000L, AgentRunLimits.continuationDelayMs(5_000L, false, 3_000L))
        assertEquals(5_000L, AgentRunLimits.continuationDelayMs(5_000L, false, Long.MAX_VALUE))
        assertEquals(0L, AgentRunLimits.continuationDelayMs(0L, false, 1_234L))
    }

    @Test
    fun `随机值越界被夹住 间隔不会超出上限或低于基础值`() {
        assertEquals(5_000L, AgentRunLimits.continuationDelayMs(5_000L, true, -1L))
        assertEquals(8_000L, AgentRunLimits.continuationDelayMs(5_000L, true, 99_999L))
    }

    @Test
    fun `抖动判据与 usesTextToolProtocol 同源 仅 DeepSeek 逆向与 Web 自动化`() {
        assertTrue(usesTextToolProtocol(BackendType.DEEPSEEK_REVERSE))
        assertTrue(usesTextToolProtocol(BackendType.WEB_AUTOMATION))
        assertFalse(usesTextToolProtocol(BackendType.OPENAI))
        assertFalse(usesTextToolProtocol(BackendType.LITERT))
        assertFalse(usesTextToolProtocol(BackendType.MNN))
    }
}
