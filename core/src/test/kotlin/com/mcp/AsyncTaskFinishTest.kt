package com.mcp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 异步任务「终态回调」的契约测试。
 *
 * 这条链路存在的理由：async_task_submit 原本只有「提交 → 模型自己轮询」一条路，
 * 而模型只有被叫醒才会再发请求——于是任务跑完后，除非用户恰好又说了一句话，结果永远送不回去。
 * 现在靠 [AsyncTaskManager.onFinish] 在**终态**主动通知（按 ownerSessionId 找回会话）。
 * 因此必须钉住三件事：终态一定回调、归属会话一定带出去、回调抛异常不能污染任务状态。
 */
class AsyncTaskFinishTest {

    @After
    fun tearDown() {
        AsyncTaskManager.onFinish = null
    }

    @Test
    fun `成功结束会回调且带出归属会话`() {
        val latch = CountDownLatch(1)
        var seen: AsyncTask? = null
        AsyncTaskManager.onFinish = { t ->
            seen = t
            latch.countDown()
        }
        val task = AsyncTaskManager.submit("test", "label", ownerSessionId = "sid-A") { "exit_code=0" }
        assertTrue("终态回调未在 5s 内到达", latch.await(5, TimeUnit.SECONDS))
        assertNotNull(seen)
        assertEquals(task.id, seen!!.id)
        assertEquals("sid-A", seen!!.ownerSessionId)
        assertEquals(AsyncTaskStatus.DONE, seen!!.status)
        assertNotNull("finishedAt 必须在回调可见之前写好", seen!!.finishedAt)
    }

    @Test
    fun `失败结束同样回调`() {
        val latch = CountDownLatch(1)
        var seen: AsyncTask? = null
        AsyncTaskManager.onFinish = { t ->
            seen = t
            latch.countDown()
        }
        AsyncTaskManager.submit("test", "boom", ownerSessionId = "sid-B") {
            throw IllegalStateException("exit_code=1")
        }
        assertTrue("FAILED 也必须通知", latch.await(5, TimeUnit.SECONDS))
        assertEquals(AsyncTaskStatus.FAILED, seen!!.status)
        assertEquals("sid-B", seen!!.ownerSessionId)
    }

    @Test
    fun `回调自身抛异常不影响任务终态`() {
        val latch = CountDownLatch(1)
        AsyncTaskManager.onFinish = { _ ->
            latch.countDown()
            throw RuntimeException("通知炸了")
        }
        val task = AsyncTaskManager.submit("test", "cb-throw", ownerSessionId = "sid-C") { "ok" }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        // 等 finally 把状态补齐（回调就在 finally 里，异常已被隔离）
        var guard = 0
        while (task.status == AsyncTaskStatus.RUNNING && guard++ < 100) Thread.sleep(20)
        assertEquals("通知失败不该把成功的任务改判为 FAILED", AsyncTaskStatus.DONE, task.status)
        assertNull(task.error)
    }

    @Test
    fun `未指定归属会话时默认为空串`() {
        val latch = CountDownLatch(1)
        var seen: AsyncTask? = null
        AsyncTaskManager.onFinish = { t ->
            seen = t
            latch.countDown()
        }
        AsyncTaskManager.submit("test", "no-owner") { "ok" }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals("", seen!!.ownerSessionId)
    }
}