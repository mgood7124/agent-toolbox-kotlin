package com.mcp.ptc

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 持久 shell 会话隔离测试。
 *
 * 背景：`run_bash_persistent` 的长活进程原先是**全局唯一**实例，多会话并发时 A 的
 * `cd` / `export` 会串到 B，A 的 `persistent_bash_reset` 还会把 B 的状态一起丢掉。
 * 改为 sid 分桶后，各会话各持一份，互不影响。
 *
 * 只验证**分桶与路由**，不真起 bash 进程（PRoot 在 JVM 单测里不可用）：
 * 实例身份的同一性 + [SessionScopedPersistentShell] 按执行期会话分发。
 */
class PersistentShellIsolationTest {

    @After
    fun tearDown() {
        PersistentShellRegistry.resetAll()
    }

    @Test
    fun `不同会话拿到不同的持久 shell 实例`() {
        val a1 = PersistentShellRegistry.get("A")
        val a2 = PersistentShellRegistry.get("A")
        val b = PersistentShellRegistry.get("B")
        assertSame("同一会话应复用同一实例", a1, a2)
        assertNotSame("不同会话不得共用实例", a1, b)
    }

    @Test
    fun `无会话归属落到共享桶`() {
        val d1 = PersistentShellRegistry.get(null)
        val d2 = PersistentShellRegistry.get("")
        assertSame("无会话上下文应共用兜底桶", d1, d2)
        assertNotSame("兜底桶不得与会话桶相同", d1, PersistentShellRegistry.get("A"))
    }

    @Test
    fun `reset 只影响本会话`() {
        val a = PersistentShellRegistry.get("A")
        val b = PersistentShellRegistry.get("B")
        PersistentShellRegistry.reset("A")
        assertNotSame("A 的实例应被销毁重建", a, PersistentShellRegistry.get("A"))
        assertSame("B 的实例必须原样保留", b, PersistentShellRegistry.get("B"))
    }

    @Test
    fun `能力接缝按执行期会话分发到对应实例`() {
        val a = PersistentShellRegistry.get("A")
        val b = PersistentShellRegistry.get("B")
        val routedA = SessionCtx.with("A") { SessionScopedPersistentShell.peekForTest() }
        val routedB = SessionCtx.with("B") { SessionScopedPersistentShell.peekForTest() }
        assertSame(a, routedA)
        assertSame(b, routedB)
    }

    @Test
    fun `会话上下文退出后不残留`() {
        SessionCtx.with("A") { assertEquals("A", SessionCtx.current()) }
        assertTrue("with 结束后必须恢复原值，实际=" + SessionCtx.current(), SessionCtx.current() == null)
    }
}
