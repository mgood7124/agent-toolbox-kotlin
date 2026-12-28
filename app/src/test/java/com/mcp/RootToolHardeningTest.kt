package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * run_root 执行器硬化（源码契约）。
 *
 * 关键回归：旧实现先等进程退出再读 stdout，命令输出超过管道缓冲（约 64KB）时，
 * 子进程阻塞在写、父进程阻塞在等，最后被误判超时并 kill。现在必须由独立线程并发排空，
 * 超时/取消时也返回已收集的部分输出；同时 run_bash 不再有 host 映射（已撤回）。
 */
class RootToolHardeningTest {

    private fun src(rel: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (r in listOf(rel, "app/$rel")) {
                val f = File(base, r)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到文件：$rel")
    }

    @Test
    fun `run_root 并发排空输出 避免大输出管道死锁`() {
        val s = src("src/main/java/com/mcp/AndroidTools.kt")
        assertTrue("必须有独立输出读线程", s.contains("name = \"run-root-output-reader\""))
        assertTrue("读线程要在等待进程前启动", s.contains("val outputReader = Thread {"))
        assertTrue("输出收集必须加锁", s.contains("synchronized(rootOutputLock)"))
        assertTrue("完整输出要等读线程排空", s.contains("outputReader.join(5_000)"))
        assertTrue("超时要返回已收集的 partial_output", s.contains("rootOutput.toString()"))
        assertTrue("超时等待也要 join 输出线程", s.contains("outputReader.join(1_000)"))
        assertFalse("不再从进程流重复读取（会和读线程抢数据）", s.contains("val reader = process.inputStream.bufferedReader()"))
    }

    @Test
    fun `run_bash 宿主机映射已撤回`() {
        val s = src("src/main/java/com/mcp/AndroidTools.kt")
        assertFalse("不应残留 environment 参数", s.contains("enumValues = listOf(\"proot\", \"host\")"))
        assertFalse("不应残留 executeHostBash", s.contains("executeHostBash"))
    }
}
