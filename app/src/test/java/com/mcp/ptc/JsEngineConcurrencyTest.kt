package com.mcp.ptc

import com.mcp.toolbox.Toolbox
import com.mcp.toolbox.tool
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/**
 * run_code 并发隔离回归测试。
 *
 * 背景：JS 执行器此前是**单线程**（`newSingleThreadExecutor`，全进程一条 `ptc-js`），
 * 所有会话的 run_code 排同一条队——一个会话的程序最长可跑 3600s，`tools.ask_user` 等用户
 * 作答期间更是把这条线程整个占住，多会话表现为「一开工具就全卡」。改为有界线程池后，
 * 多会话的 run_code 可以真正并行。
 *
 * 断言方式不用「耗时小于串行」这种易抖动的比较，而是用 [CyclicBarrier] 让两路程序在
 * 工具里会合：若仍是单线程，先到的那路会一直等不到后到者，屏障超时 → 测试失败。
 *
 * 同时验证两路落在**不同线程**上（证明是并行而不是同线程重入）。
 */
class JsEngineConcurrencyTest {

    @Test
    fun `两个 run_code 在不同线程上真正并行`() {
        val threads = Collections.synchronizedSet(LinkedHashSet<String>())
        val barrier = CyclicBarrier(2)
        val box = Toolbox().apply {
            register(
                tool("meet") {
                    description = "记录当前线程并与另一路会合"
                    handler { _ ->
                        threads.add(Thread.currentThread().name)
                        val met = try {
                            barrier.await(15, TimeUnit.SECONDS)
                            true
                        } catch (e: Exception) {
                            false
                        }
                        if (met) """{"ok":true}""" else """{"error":"未并行：另一路 15 秒内未到达"}"""
                    }
                }
            )
        }

        val code = """return tools.meet({});"""
        val results = runBlocking {
            (1..2)
                .map {
                    async(JsEngine.dispatcher) {
                        JsEngine.run(code, box, { null }, 200, 30, "runCode:concurrency", "并发测试", 0)
                    }
                }
                .awaitAll()
        }

        results.forEachIndexed { i, r ->
            assertNull("第 $i 路执行失败: " + r.err, r.err)
            assertTrue("第 $i 路未与另一会合（仍被串行化）: ret=" + r.ret, (r.ret ?: "").contains("\"ok\":true"))
        }
        assertEquals("两路应跑在不同线程上，实际线程: " + threads, 2, threads.size)
    }
}