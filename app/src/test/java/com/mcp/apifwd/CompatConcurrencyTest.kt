package com.mcp.apifwd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CompatConcurrencyTest {

    /** 同会话的第二个请求必须有界放弃（429），而不是无限挂在 per-key 锁上。 */
    @Test
    fun sameKeyWaiterGivesUpAfterTimeout() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = Thread {
            CompatConcurrency.run("k-same", 10) {
                holding.countDown()
                release.await(10, TimeUnit.SECONDS)
                "first"
            }
        }
        first.isDaemon = true
        first.start()
        assertTrue("首个请求未按时进入", holding.await(5, TimeUnit.SECONDS))

        val begin = System.nanoTime()
        val second = CompatConcurrency.run("k-same", 1) { "second" }
        val waitedMs = (System.nanoTime() - begin) / 1_000_000
        assertNull("同会话并发应被拒（429）", second)
        assertTrue("应约 1s 后放弃，实际 $waitedMs ms", waitedMs >= 800 && waitedMs < 8_000)

        release.countDown()
        first.join(5_000)
    }

    /** 会话键必须能被回收：外部客户端每换一个随机 id 就永久多一个槽位 = 慢泄漏。 */
    @Test
    fun keyIsReleasedWhenIdle() {
        assertEquals(0, CompatConcurrency.trackedKeyCount())
        assertEquals("v", CompatConcurrency.run("k-ephemeral", 5) { "v" })
        assertEquals("空闲后必须摘除", 0, CompatConcurrency.trackedKeyCount())
    }

    /**
     * 辅助请求（会话标题生成）用 `#aux` 后缀的独立键：不与该会话的主请求互斥。
     *
     * 真实现场：标题请求和主请求共用 convKey，主请求要跑 6~8s，标题请求在按会话的
     * 互斥锁上等满 5s → 429，而全局其实只有 2 路（上限 8）。
     */
    @Test
    fun `辅助键不与主键互斥`() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val main = Thread {
            CompatConcurrency.run("s_abc", 10) {
                holding.countDown()
                release.await(10, TimeUnit.SECONDS)
                "main"
            }
        }
        main.isDaemon = true
        main.start()
        assertTrue(holding.await(5, TimeUnit.SECONDS))

        val begin = System.nanoTime()
        val aux = CompatConcurrency.run("s_abc#aux", 2) { "aux" }
        val waitedMs = (System.nanoTime() - begin) / 1_000_000
        assertEquals("辅助请求必须立刻拿到槽位", "aux", aux)
        assertTrue("不该等主请求，实际等了 $waitedMs ms", waitedMs < 500)

        release.countDown()
        main.join(5_000)
    }

    /** 不同会话互不阻塞。 */
    @Test
    fun differentKeysDoNotBlockEachOther() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = Thread {
            CompatConcurrency.run("k-a", 10) {
                holding.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        first.isDaemon = true
        first.start()
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        assertEquals("v", CompatConcurrency.run("k-b", 2) { "v" })
        release.countDown()
        first.join(5_000)
    }
}
