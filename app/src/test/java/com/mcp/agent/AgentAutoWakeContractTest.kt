package com.mcp.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [AgentAutoWake] 的「不丢通知」契约。
 *
 * 这条链路存在的理由：后台任务/子 Agent 的完成时刻与桥的生死无关。
 * 早先 listeners 为空时直接 return，既不记日志也不计数——任务跑完了，模型却永远不会被叫醒，
 * 事后连「请求过没有」都查不出来。现在必须满足三条：
 * 1. 有监听者 → 正常投递并计数；
 * 2. 无监听者但有接收槽 → 交给暂存，不能丢；
 * 3. 无监听者且无接收槽 → 计入 dropped 并留痕（不能静默）。
 */
class AgentAutoWakeContractTest {

    @After
    fun tearDown() {
        EarlyWakeHolder.sink = null
    }

    @Test
    fun `有监听者时正常投递并计数`() {
        val latch = CountDownLatch(1)
        val got = CopyOnWriteArrayList<String>()
        val listener: (String, String) -> Boolean = { sid, body ->
            got.add(sid + "|" + body)
            latch.countDown()
            true
        }
        AgentAutoWake.addListener(listener)
        try {
            val before = AgentAutoWake.triggeredCount
            AgentAutoWake.requestWake("sid-1", "hello")
            assertTrue("监听者未在 5s 内收到唤醒", latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("sid-1|hello"), got.toList())
            // triggeredCount 是在**监听者返回之后**自增的（要等它回 true 才知道「有人接了」），
            // 而 latch 在监听者内部就放行了 —— 直接断言会撞上这个窗口。
            // 这里轮询等它落账，而不是 sleep 一个固定时长。
            var guard = 0
            while (AgentAutoWake.triggeredCount == before && guard++ < 100) Thread.sleep(20)
            assertEquals(before + 1, AgentAutoWake.triggeredCount)
        } finally {
            AgentAutoWake.removeListener(listener)
        }
    }

    @Test
    fun `一次唤醒只派发给第一个接受者`() {
        // 线上症状：错误提示关掉了又回来——根因不是没清，是被重复发了 N 份。
        // 每个 ChatBridge 实例都注册监听时，广播会把同一轮生成触发 N 次。
        val calls = CopyOnWriteArrayList<String>()
        val first: (String, String) -> Boolean = { _, _ -> calls.add("first"); true }
        val second: (String, String) -> Boolean = { _, _ -> calls.add("second"); true }
        AgentAutoWake.addListener(first)
        AgentAutoWake.addListener(second)
        try {
            val latch = CountDownLatch(1)
            // 等派发落地（requestWake 是异步的），用重试轮询拿结果，不睡固定时长。
            AgentAutoWake.requestWake("sid-dup", "x")
            var guard = 0
            while (calls.isEmpty() && guard++ < 100) Thread.sleep(20)
            assertEquals("只该有一个监听者接手", listOf("first"), calls.toList())
            latch.countDown()
        } finally {
            AgentAutoWake.removeListener(first)
            AgentAutoWake.removeListener(second)
        }
    }

    @Test
    fun `第一个监听者拒收时才轮到下一个`() {
        val calls = CopyOnWriteArrayList<String>()
        val refuser: (String, String) -> Boolean = { _, _ -> calls.add("refuser"); false }
        val taker: (String, String) -> Boolean = { _, _ -> calls.add("taker"); true }
        AgentAutoWake.addListener(refuser)
        AgentAutoWake.addListener(taker)
        try {
            AgentAutoWake.requestWake("sid-chain", "x")
            var guard = 0
            while (!calls.contains("taker") && guard++ < 100) Thread.sleep(20)
            assertEquals("拒收后应继续问下一个，且只问一次", listOf("refuser", "taker"), calls.toList())
        } finally {
            AgentAutoWake.removeListener(refuser)
            AgentAutoWake.removeListener(taker)
        }
    }
    @Test
    fun `无监听者但有接收槽时转入暂存`() {
        val stash = CopyOnWriteArrayList<String>()
        EarlyWakeHolder.sink = { sid, body -> stash.add(sid + "|" + body) }
        val droppedBefore = AgentAutoWake.droppedNoListenerCount
        AgentAutoWake.requestWake("sid-2", "payload")
        assertEquals("应转交暂存而不是丢弃", listOf("sid-2|payload"), stash.toList())
        assertEquals("转交成功不该计入丢弃", droppedBefore, AgentAutoWake.droppedNoListenerCount)
    }

    @Test
    fun `无监听者也无接收槽时计入丢弃`() {
        assertTrue("本测试必须在无监听者前提下跑", !AgentAutoWake.hasListener())
        EarlyWakeHolder.sink = null
        val before = AgentAutoWake.droppedNoListenerCount
        AgentAutoWake.requestWake("sid-3", "lost")
        assertEquals("真的没人接时必须计入丢弃，否则无法观测", before + 1, AgentAutoWake.droppedNoListenerCount)
    }

    @Test
    fun `空会话 id 直接忽略`() {
        EarlyWakeHolder.sink = { _, _ -> throw AssertionError("不该转交") }
        val before = AgentAutoWake.requestedCount
        AgentAutoWake.requestWake("", "x")
        assertEquals("空 shell 不该计入请求数", before, AgentAutoWake.requestedCount)
    }
}