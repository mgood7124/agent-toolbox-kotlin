package com.mcp

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「内存压力让位」的四条契约。
 *
 * 回归背景（真机证据，不是推测）：系统 15GB 已用 14.3GB、只剩 755MB，本进程 PSS 891MB，
 * 于是每次切后台都出现：
 *
 *   wm_on_stop_called      STOP_ACTIVITY_ITEM
 *   wm_destroy_activity    [.., com.mcp/.MainActivity, low-mem]   ← 0.2~6 秒后
 *
 * 进程 pid 全程未变，所以不是进程被杀，是系统因 low-mem 销毁了 Activity。
 * 而全 App 原先一个 trim 回调都没有（grep onTrimMemory 零命中）——系统没有别的办法。
 */
class TrimMemoryContractTest {

    private fun src(rel: String): String {
        val f = listOf(File(rel), File("app/$rel")).firstOrNull { it.isFile }
        assertTrue("找不到 $rel", f != null)
        return f!!.readText()
    }

    @Test
    fun `Application 必须实现 onTrimMemory 且在 UI_HIDDEN 级让位`() {
        val a = src("src/main/java/com/mcp/App.kt")
        assertTrue("App 必须实现 onTrimMemory", a.contains("override fun onTrimMemory(level: Int)"))
        assertTrue("必须按级别处置", a.contains("TRIM_MEMORY_UI_HIDDEN"))
        // 三处让位都要被调用到
        assertTrue("压力下要裁日志缓冲", a.contains("trimTo("))
        assertTrue("压力下要淘汰闲置会话态", a.contains("evictIdleUnderPressure("))
        assertTrue("压力下要淘汰闲置 WebView", a.contains("evictPoolUnderPressure("))
    }

    @Test
    fun `会话态让位必须跳过有活跃流的会话`() {
        val s = src("src/main/java/com/mcp/SessionStateStore.kt")
        val head = s.indexOf("fun evictIdleUnderPressure(")
        assertTrue("找不到 evictIdleUnderPressure", head >= 0)
        val body = s.substring(head, minOf(s.length, head + 900))
        assertTrue(
            "必须跳过 isBusy / streamJob != null：正在生成的会话不可淘汰",
            body.contains("st.isBusy || st.streamJob != null") && body.contains("continue"),
        )
        assertTrue("必须跳过当前会话", body.contains("currentSessionIdOrNullForTrim()"))
    }

    @Test
    fun `WebView 池让位必须跳过当前会话与有活跃流的会话`() {
        val t = src("src/main/java/com/mcp/Tabs.kt")
        val head = t.indexOf("private fun evictPoolUnderPressure()")
        assertTrue("找不到 evictPoolUnderPressure", head >= 0)
        val body = t.substring(head, minOf(t.length, head + 900))
        assertTrue("必须跳过当前会话", body.contains("sid == currentSessionId") && body.contains("continue"))
        assertTrue(
            "必须跳过有活跃流的会话：WebView 一死，增量事件就投递不到",
            body.contains("StreamTaskManager.hasActiveTask(sid)") && body.contains("continue"),
        )
    }

    @Test
    fun `LogStore 压力裁剪不得低于零`() {
        val l = src("../core/src/main/kotlin/com/mcp/LogStore.kt")
        assertTrue("要有 trimTo 入口", l.contains("fun trimTo(keep: Int)"))
        assertTrue("负数入参要夹到 0", l.contains("coerceAtLeast(0)"))
        assertTrue("裁完要推进累计值（日志页据此裁头部）", l.contains("_trimmedTotal.update"))
    }
}
