package com.mcp

import com.mcp.core.llm.BackendType
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 流任务清理（StreamTaskManager.completeIfOwnedBy）的回归测试。
 *
 * 这条规则对应用户报的 bug：「会话因为错误确确实实停止了，生成中动画还在转」。
 * 根因是清理只在协程**异常**结束（cause != null）时发生，而出错路径都是把异常吃掉后
 * 正常 break 出重试循环——任务永远留在表里，hasActiveTask 恒为 true。
 *
 * 同时钉住另一半：工具续聊会在旧 Job 结束**之前**用新 Job 注册同一 sid 的任务，
 * 所以清理必须校验 Job 归属，不能无条件移除（否则续聊刚开始动画就消失）。
 */
class StreamTaskCleanupTest {

    @Before
    fun setUp() = StreamTaskManager.clearAll()

    @After
    fun tearDown() = StreamTaskManager.clearAll()

    private fun register(sid: String, job: Job) {
        StreamTaskManager.register(
            StreamTaskManager.StreamTask(
                sessionId = sid,
                messageId = "pending",
                job = job,
                backend = BackendType.DEEPSEEK_REVERSE,
            )
        )
    }

    @Test
    fun `任务结束时移除自己的登记`() {
        val job = Job()
        register("s1", job)
        assertTrue(StreamTaskManager.hasActiveTask("s1"))
        assertTrue(StreamTaskManager.completeIfOwnedBy("s1", job))
        assertFalse(StreamTaskManager.hasActiveTask("s1"))
    }

    @Test
    fun `续聊换了新Job时不动新登记`() {
        val oldJob = Job()
        val newJob = Job()
        register("s1", newJob)   // 续聊已用新 Job 重新登记
        // 旧 Job 此时才结束：不能把新流的登记误删
        assertFalse(StreamTaskManager.completeIfOwnedBy("s1", oldJob))
        assertTrue(StreamTaskManager.hasActiveTask("s1"))
    }

    @Test
    fun `重复清理第二次返回false`() {
        val job = Job()
        register("s1", job)
        assertTrue(StreamTaskManager.completeIfOwnedBy("s1", job))
        assertFalse(StreamTaskManager.completeIfOwnedBy("s1", job))
    }

    @Test
    fun `未登记的会话清理返回false`() {
        assertFalse(StreamTaskManager.completeIfOwnedBy("ghost", Job()))
    }
}
