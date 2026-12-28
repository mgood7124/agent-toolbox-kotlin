package com.mcp.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这次失败值不值得再试一次」的判定契约。
 *
 * 这组用例的三类价值：
 *
 *  1. **锁住真实现场**。`unexpected end of stream on com.android.okhttp.Address@…`
 *     是用户真机上出现过的原文，必须被判为可重试（网络类）。
 *  2. **锁住顺序**。配额/鉴权必须早于限流判定 —— 文案里同时出现「余额」与「频繁」时，
 *     判成限流会导致在「钱已经没了」的情况下无限退避重试。
 *  3. **锁住误判边界**。`contains("502")` 会把 `task_1502` 当 502；
 *     裸 `eof` 会把 `geoff` 当 EOF。这两类误判的后果是「不该重试的错误被反复重发」。
 */
class TransientFailuresTest {

    @Test
    fun `真机现场的流的意外结束判为网络类且可重试`() {
        // 逐字来自用户真机：这串如果不判可重试，就是「同样的抖动，有的链路能自愈、有的直接报错」。
        val real = "unexpected end of stream on com.android.okhttp.Address@99ff9f63"
        assertEquals(FailureKind.NETWORK, TransientFailures.classify(real))
        assertTrue(TransientFailures.isRetryable(real))
    }

    @Test
    fun `EOF异常与独立的EOF词都算网络类`() {
        assertEquals(FailureKind.NETWORK, TransientFailures.classify("java.io.EOFException"))
        assertEquals(FailureKind.NETWORK, TransientFailures.classify("read failed: EOF"))
        // 裸 contains("eof") 会误判这些：收紧后必须落到 UNKNOWN（不重试）。
        assertEquals(FailureKind.UNKNOWN, TransientFailures.classify("geoff is not here"))
    }

    @Test
    fun `配额与鉴权最先判且不可重试`() {
        // 关键顺序用例：文案里同时有「余额」和「频繁」。
        val both = "当前请求过于频繁，且账户余额不足"
        assertEquals(FailureKind.QUOTA, TransientFailures.classify(both))
        assertFalse("钱没了还重试只会空转", TransientFailures.isRetryable(both))

        assertFalse(TransientFailures.isRetryable("HTTP 401: invalid api key"))
        assertFalse(TransientFailures.isRetryable("鉴权失败"))
    }

    @Test
    fun `限流网络超时上游都算可重试`() {
        for (msg in listOf(
            "HTTP 429: rate_limit_reached",
            "消息发送过于频繁，请稍后重试",
            "connection reset by peer",
            "broken pipe",
            "read timed out",
            "连接中断：服务端在响应完成前关闭了连接（EOFException）",
            "HTTP 503: service unavailable",
        )) {
            assertTrue("应可重试：$msg", TransientFailures.isRetryable(msg))
        }
    }

    @Test
    fun `状态码按边界匹配不误伤长数字串`() {
        // 裸 contains 会把这些当 502/503 —— 一个业务错误被反复重发。
        assertEquals(FailureKind.UNKNOWN, TransientFailures.classify("任务 task_5022 已完成", 0))
        assertEquals(FailureKind.UNKNOWN, TransientFailures.classify("exit_code=1502", 0))
        // 真正的状态码要认出来。
        assertEquals(FailureKind.UPSTREAM, TransientFailures.classify("HTTP 502 Bad Gateway", 0))
        assertEquals(FailureKind.RATE_LIMIT, TransientFailures.classify("", 429))
    }

    @Test
    fun `参数错与内容违规不重试`() {
        assertEquals(FailureKind.REJECTED, TransientFailures.classify("", 400))
        assertFalse(TransientFailures.isRetryable("HTTP 422: invalid request format"))
        assertFalse("认不出来就不要试，别在真错误上空转", TransientFailures.isRetryable("something odd happened"))
        assertFalse(TransientFailures.isRetryable(null))
    }

    @Test
    fun `上游文案必须早于状态码判定`() {
        // 网关常把上游内部错误包成 400 转发，正文里带着 upstream 字样。
        // 按状态码先判会误杀成「拒绝」，这里必须是 UPSTREAM（可重试）。
        val wrapped = "HTTP 400: upstream request failed"
        assertEquals(FailureKind.UPSTREAM, TransientFailures.classify(wrapped, 400))
    }

    @Test
    fun `每一类都有中文解释`() {
        for (k in FailureKind.values()) {
            val text = TransientFailures.explain(k)
            assertTrue("$k 缺解释", text.isNotBlank())
            assertTrue("解释应是中文：$text", text.any { it.code > 0x4e00 })
        }
    }
}
