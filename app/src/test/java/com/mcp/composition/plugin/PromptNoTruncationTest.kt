package com.mcp.composition.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「提示词不许截断」的守门测试。
 *
 * 背景：组包时给每段设了字符预算，结果 dsh-purge 注册的 2 万字提示词段被砍掉 6791 字。
 * 界面上照样显示「提示词段 3 段」，模型收到的却是残篇 —— 而模型不知道，用户也看不出来。
 * 这是最难查的一类：不是功能坏了，是**功能看起来正常但内容缺了一半**。
 *
 * 所以这里把规则钉死：任何 VolatilePart 都不许传正数预算，截断代码本身也不许回来。
 */
class PromptNoTruncationTest {

    private val chatBridge: String by lazy {
        val candidates = listOf(
            File("src/main/java/com/mcp/ChatBridge.kt"),
            File("../app/src/main/java/com/mcp/ChatBridge.kt"),
            File("../../app/src/main/java/com/mcp/ChatBridge.kt"),
        )
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到 ChatBridge.kt")
        f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `没有任何一段传正数预算`() {
        val offenders = ArrayList<String>()
        for (line in chatBridge.lines()) {
            if (!line.contains("VolatilePart(")) continue
            if (!line.contains("budgetChars") || line.contains("budgetChars = 0")) continue
            offenders.add(line.trim())
        }
        assertTrue(
            "这些段还在传字符预算，超限会被截断：" + offenders,
            offenders.isEmpty(),
        )
    }

    @Test
    fun `截断代码本身不许回来`() {
        assertFalse(
            "「本节超出预算，已截断」这段逻辑已删除，加回来会让提示词再次静默缺半截",
            chatBridge.contains("本节超出预算"),
        )
        assertFalse(
            "take(budgetChars) 这种截断写法不许回来",
            chatBridge.contains("text.take(p.budgetChars)"),
        )
    }

    @Test
    fun `渲染函数必须原样拼接`() {
        val at = chatBridge.indexOf("private fun renderVolatileParts")
        assertTrue("renderVolatileParts 被改名或挪走了，本测试要跟着改", at > 0)
        // 窗口从 1200 放宽到 4000：renderVolatileParts 里「只发变化段 + 行级增量」的
        // 注释与分支把整段回退那行推到了 ~2000 字符处，1200 的窗口够不着了。
        val body = chatBridge.substring(at, minOf(at + 4000, chatBridge.length))
        assertTrue("必须原样加进去", body.contains("rendered.add(p.text)"))
    }
}
