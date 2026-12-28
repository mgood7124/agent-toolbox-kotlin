package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「设置改了要生效」的契约测试（读源码做断言）。
 *
 * 病根：`AgentOrchestrator` 是长生命周期对象，`refreshSettings()` 此前只在
 * `ChatBridge.init` 与 `delegate()` 前被调用。设置页把值写进 SharedPreferences 之后
 * **没有任何人通知它重读** —— 值确实持久化了，但 `maxRounds` 仍是构造时的旧值。
 * 用户看到的是「最大续聊轮数改了不生效」，自然判断成「没持久化」。
 *
 * 这三条路径都必须通知重读，漏任何一条都会重现「改了不生效」：
 * 1. 设置页数值输入变化（saveSettings）
 * 2. 重置设置
 * 3. 导入配置文件
 */
class AgentSettingsReloadTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val settings by lazy { src("src/main/java/com/mcp/SettingsFragment.kt") }
    private val bridge by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }

    @Test
    fun `ChatBridge 提供全局重载入口`() {
        assertTrue(
            "必须有一个遍历所有实例重读 Agent 设置的入口",
            bridge.contains("fun reloadAgentSettingsEverywhere()")
        )
        assertTrue(
            "该入口必须调用 applyAgentSettings（否则重载不落地）",
            bridge.contains("bridge.applyAgentSettings()")
        )
    }

    @Test
    fun `保存设置后通知重读`() {
        // saveSettings 内的 ed.apply() 之后必须紧跟通知
        val idx = settings.indexOf("fun saveSettings()")
        assertTrue("saveSettings 必须存在", idx >= 0)
        val body = settings.substring(idx, (idx + 2000).coerceAtMost(settings.length))
        assertTrue(
            "saveSettings 写盘后必须通知编排器重读",
            body.contains("ChatBridge.reloadAgentSettingsEverywhere()")
        )
    }

    @Test
    fun `重置与导入后通知重读`() {
        val count = Regex(Regex.escape("ChatBridge.reloadAgentSettingsEverywhere()"))
            .findAll(settings).count()
        assertTrue(
            "saveSettings / 重置 / 导入 三处都要通知，实际只有 " + count + " 处",
            count >= 3
        )
    }

    @Test
    fun `并发上限与委派深度必须有可见入口`() {
        // 这两个键一直有实现（AgentOrchestrator / AgentDepth 都会读），
        // 但曾经**没有任何输入框**——只能手改配置文件。这条钉住「有实现就要有入口」。
        val layout = src("src/main/res/layout/settings_card_agent.xml")
        assertTrue(
            "布局缺少并发上限输入框 etAgentMaxConcurrent",
            layout.contains("etAgentMaxConcurrent")
        )
        assertTrue(
            "布局缺少委派深度输入框 etAgentMaxDepth",
            layout.contains("etAgentMaxDepth")
        )
        // 绑定 / 读值 / 保存 / 监听 / 重置 五处都要有，缺一处就是半个功能
        assertTrue("未绑定并发上限控件", settings.contains("val etAgentMaxConcurrent ="))
        assertTrue("未绑定委派深度控件", settings.contains("val etAgentMaxDepth ="))
        assertTrue("并发上限未读初值", settings.contains("\"agent_max_concurrent\", 4"))
        assertTrue("并发上限未落盘", settings.contains("putInt(\"agent_max_concurrent\""))
        assertTrue("委派深度未落盘", settings.contains("putInt(\"agent_max_depth\""))
    }

    @Test
    fun `重置必须覆盖编排器读取的全部 Agent 键`() {
        // 这些键 AgentOrchestrator.refreshSettings 都会读，重置漏写就会「重置了但行为没变」
        val keys = listOf(
            "agent_max_rounds", "agent_timeout_sec", "agent_parallel",
            "agent_max_concurrent", "agent_max_depth"
        )
        val idx = settings.indexOf("btn_reset")
        assertTrue("重置入口必须存在", idx >= 0)
        // 窗口按「重置块」的实际长度取：新增一个开关（switchCacheWriteGap）就会把后面的键顶出 3000，
        // 那是窗口太窄，不是重置漏写。放宽到 6000 仍能挡住「漏写」这类真问题。
        val body = settings.substring(idx, (idx + 6000).coerceAtMost(settings.length))
        for (k in keys) {
            assertTrue(
                "重置遗漏 Agent 键：" + k,
                body.contains("\"" + k + "\"")
            )
        }
    }
}