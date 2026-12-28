package com.mcp.core.subagent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 激活态容量池 / 串行锁 / 结算判定的契约（照抄
 * packages/subagent/subagent/src/activation.ts）。
 */
class ActivationTest {

    @Test
    fun `池在上限内发得出槽位`() {
        val pool = ActivationPool(2)
        val a = pool.reserve()
        val b = pool.reserve()
        assertEquals(2, pool.inUse)
        a()
        b()
        assertEquals(0, pool.inUse)
    }

    @Test
    fun `池满了 reserve 抛错`() {
        val pool = ActivationPool(1)
        pool.reserve()
        var code: String? = null
        try {
            pool.reserve()
        } catch (e: SubagentError) {
            code = e.code
        }
        assertEquals(SubagentError.ACTIVATION_LIMIT_REACHED, code)
    }

    @Test
    fun `tryReserve 满了返回 null 而不抛`() {
        // 本仓扩展：排队路径靠它，不能被异常打断。
        val pool = ActivationPool(1)
        val held = pool.reserve()
        assertNull(pool.tryReserve())
        held()
        assertNotNull(pool.tryReserve())
    }

    @Test
    fun `归还函数幂等`() {
        // 重复归还会让计数变负，而计数变负会让池永远发不出槽位。
        val pool = ActivationPool(2)
        val a = pool.reserve()
        a()
        a()
        assertEquals(0, pool.inUse)
        assertNotNull("还能再发一个", pool.tryReserve())
    }

    @Test
    fun `串行锁串起同一子 Agent 的连续进入`() = runBlocking {
        val lock = ChildLock()
        val first = lock.enter("c1")
        val second = lock.enter("c1")
        val other = lock.enter("c2")
        assertFalse("同子 Agent 的第二次进入必须排在前一次之后", second.previous!!.isCompleted)
        assertNull("不同子 Agent 之间不互斥", other.previous)
        first.close()
        assertTrue(second.previous!!.isCompleted)
        other.close()
        second.close()
        second.close()
    }

    @Test
    fun `失败只被更晚的 turn_end 清除`() {
        val log = LocalFailureLog()
        log.recordFailure(10)
        log.recordFailure(5)
        assertEquals(10L, log.failure)
        log.observeTurnEnd(9)
        assertEquals("更早的 turn/end 不该清掉后来的失败", 10L, log.failure)
        log.observeTurnEnd(11)
        assertNull(log.failure)
    }

    @Test
    fun `已进入关闭事务即结算闭合`() {
        assertEquals(
            SettlementState.CLOSED,
            settlementState(closing = true, poked = false, ownedChildren = 0, hasPendingInbox = false, hasUnresolvedFailure = false),
        )
    }

    @Test
    fun `判定期间被 poke 就重来`() {
        // 顺序错了会把「还有活没干」判成「干完了」。
        assertEquals(
            SettlementState.RETRY,
            settlementState(closing = false, poked = true, ownedChildren = 0, hasPendingInbox = false, hasUnresolvedFailure = false),
        )
    }

    @Test
    fun `还有子 Agent 时等待`() {
        assertEquals(
            SettlementState.WAIT,
            settlementState(closing = false, poked = false, ownedChildren = 2, hasPendingInbox = false, hasUnresolvedFailure = false),
        )
    }

    @Test
    fun `收件箱有未认领的输入时等待`() {
        assertEquals(
            SettlementState.WAIT,
            settlementState(closing = false, poked = false, ownedChildren = 0, hasPendingInbox = true, hasUnresolvedFailure = false),
        )
    }

    @Test
    fun `记着未结的失败时不允许结算`() {
        // 上游的失败优先于「看起来没事了」：一个失败着的子 Agent 被结算成 completed，
        // 主控就会拿到一份假成功。
        assertEquals(
            SettlementState.READY,
            settlementState(closing = false, poked = false, ownedChildren = 0, hasPendingInbox = false, hasUnresolvedFailure = false),
        )
        assertEquals(
            SettlementState.READY,
            settlementState(closing = false, poked = false, ownedChildren = 0, hasPendingInbox = true, hasUnresolvedFailure = true),
        )
    }

    @Test
    fun `没有任何欠账时才是 READY`() {
        assertEquals(
            SettlementState.READY,
            settlementState(closing = false, poked = false, ownedChildren = 0, hasPendingInbox = false, hasUnresolvedFailure = false),
        )
    }
}
