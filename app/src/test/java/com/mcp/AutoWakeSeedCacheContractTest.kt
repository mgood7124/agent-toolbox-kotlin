package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 自动唤醒/后台回执在进程重启后的 seed 前缀一致性契约。 */
class AutoWakeSeedCacheContractTest {

    private fun bridge(): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (rel in listOf(
                "app/src/main/java/com/mcp/ChatBridge.kt",
                "src/main/java/com/mcp/ChatBridge.kt",
            )) {
                val f = File(base, rel)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到 ChatBridge.kt")
    }

    @Test
    fun `自动唤醒正文要按历史锚点持久化并 seed 补回`() {
        val source = bridge()
        assertTrue(
            "auto 轮请求构造前必须登记自动唤醒正文",
            source.contains("recordAutoWakePrompt(sid, st, openAIUserContent)"),
        )
        assertTrue("seed 要读取自动唤醒旁路记录", source.contains("loadAutoWakePromptRecords(sid)"))
        assertTrue("seed 要按锚点补回 user 消息", source.contains("localId = \"auto-wake:\$anchorId:\$idx\""))
    }

    @Test
    fun `display-only 后台回执卡不能作为额外工具消息进入 seed`() {
        val source = bridge()
        assertTrue(
            "display-only 卡片全部跳过（live 本来就没有它们）",
            source.contains("com.mcp.llm.DisplayOnlyToolCalls.isDisplayOnly(it.id)"),
        )
        assertTrue("PTC 内 ask_user 持久化卡不能在 seed 里重复成工具调用", source.contains("it.id.startsWith(\"ptc-ask-\")"))
        assertTrue(
            "seed 注入前必须确认锚点之后确有助手侧回复，失败/被停止的 auto 轮不能注入",
            source.contains("anchorId !in autoWakeAnchorsWithReply"),
        )
        assertTrue("空锚点的 auto 记录不写无效行", source.contains("if (anchorId.isBlank()) return"))
    }
}
