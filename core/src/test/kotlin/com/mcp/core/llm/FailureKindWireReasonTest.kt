package com.mcp.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `FailureKind` 与前端 / 日志之间的**短标识契约**。
 *
 * 这个值会被序列化进 `retry` 事件的 `reason` 字段，前端据此决定倒计时横幅的措辞。
 * 所以它不是内部命名，改一个字母就等于改协议：
 *
 *  - 前端认不出 → 横幅退化成「请求失败」，用户不知道发生了什么；
 *  - 更糟的是「全都显示限流」——真实现场就是网络抖动被读成账号被风控。
 *
 * 因此这里把取值逐个钉死，改动必须同时改这个测试（那正是「有意变更」的样子）。
 */
class FailureKindWireReasonTest {

    @Test
    fun `每个类别的短标识都是钉死的`() {
        // 逐项写死而不是循环拼接：这份表本身就是契约，读起来要能一眼对上协议。
        assertEquals("quota", FailureKind.QUOTA.wireReason())
        assertEquals("auth", FailureKind.AUTH.wireReason())
        assertEquals("rejected", FailureKind.REJECTED.wireReason())
        assertEquals("rate_limit", FailureKind.RATE_LIMIT.wireReason())
        assertEquals("network", FailureKind.NETWORK.wireReason())
        assertEquals("timeout", FailureKind.TIMEOUT.wireReason())
        assertEquals("upstream", FailureKind.UPSTREAM.wireReason())
        assertEquals("unknown", FailureKind.UNKNOWN.wireReason())
    }

    @Test
    fun `短标识全小写且不含空格`() {
        // 前端按它做 map 查表、日志按它做 grep，出现大写或空格就会两头都对不上。
        for (k in FailureKind.values()) {
            val w = k.wireReason()
            assertEquals("应全小写：$w", w.lowercase(), w)
            assertTrue("不应含空格：$w", !w.contains(' '))
            assertTrue("不应为空：$k", w.isNotBlank())
        }
    }

    @Test
    fun `真机现场的错误映射到 network`() {
        // 端到端串一次：原始文案 → 类别 → 短标识，三段都对才算接通。
        val msg = "unexpected end of stream on com.android.okhttp.Address@99ff9f63"
        assertEquals(FailureKind.NETWORK, TransientFailures.classify(msg))
        assertEquals("network", TransientFailures.classify(msg).wireReason())
    }
}
