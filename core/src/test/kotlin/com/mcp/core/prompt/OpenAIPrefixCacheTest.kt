package com.mcp.core.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **缓存前缀稳定性**契约（两个后端共用一套规则：按内容前缀自动缓存，无参数可开）。
 *
 * 背景：服务端按内容前缀匹配缓存，一条 system message 里只要有字节变化，它**后面**的
 * 所有 token 都无法复用——哪怕变化只发生在末尾（见 docs/prefix-cache.md 第二节）。
 * 原本待办任务与操作记录就拼在 system 尾部，而它们每轮都变，等于每轮把整段历史
 * 的缓存全部作废。故把它们拆成独立消息（[renderOpenAiVolatileSections]），
 * system 只留逐字节稳定的内容。
 */
class OpenAIPrefixCacheTest {

    @Test
    fun `变化段只渲染记忆索引`() {
        // 记忆是唯一留在易变段的：放这里是缓存最优选择（改动只废尾部）。
        val v = renderOpenAiVolatileSections(
            "- 任务一",
            "read_file -> ✓ 成功",
            complete = false,
            memoryIndex = "## 长期记忆（索引）\nm_1 · 沟通偏好",
        )
        assertTrue("应含记忆段: $v", v.contains("长期记忆"))
        assertFalse("待办已下线: $v", v.contains("当前待办任务"))
        assertFalse("操作记录已下线: $v", v.contains("最近操作记录"))
    }

    @Test
    fun `两项都空时返回空串`() {
        // 空串意味着调用方不追加消息——否则会往缓冲里塞一条空 system 消息，
        // 既浪费 token 又多一处前缀分叉点。
        assertEquals("", renderOpenAiVolatileSections(null, "", complete = false))
        assertEquals("", renderOpenAiVolatileSections("", "", complete = false))
    }

    @Test
    fun `占位待办不算内容`() {
        // 「当前没有任何待办任务。」是 TodoStore 的空态文案，不是真待办；
        // 若不排除，每轮都会多出一条无信息量的段。
        assertEquals(
            "",
            renderOpenAiVolatileSections(EMPTY_TODO_MARKER, "", complete = false)
        )
    }

    @Test
    fun `complete 预设下没有附加内容时返回空串`() {
        // complete 只影响「每轮都变」的段的默认值；没有记忆时易变段就是空的。
        assertEquals("", renderOpenAiVolatileSections("- 任务", "read_file", complete = true))
    }

    @Test
    fun `没有附加内容时不产生任何消息`() {
        // 空串意味着调用方不追加消息 —— 否则会往请求里塞一条无信息量的 system，
        // 既浪费 token 又多一处前缀分叉点。
        assertEquals("", renderOpenAiVolatileSections(null, "", complete = false))
    }

    @Test
    fun `system 不再拼变化段（源码契约）`() {
        // 这条只能断言源码：composeOpenAiSystemContent 需要 Android Context，
        // core 的 JVM 单测起不来。但它是本改动的核心不变量——有人日后把变化段
        // 塞回 system，缓存会静默失效且没有任何功能症状，必须在此拦住。
        val src = java.io.File("src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
            .let { if (it.exists()) it else java.io.File("../core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt") }
            .readText()
        // 取 composeOpenAiSystemContent 的函数体（到下一个顶层声明为止）
        val start = src.indexOf("fun composeOpenAiSystemContent(")
        assertTrue("应能找到 composeOpenAiSystemContent", start >= 0)
        val body = src.substring(start, src.indexOf("\n    fun ", start + 10).takeIf { it > 0 } ?: src.length)
        assertFalse(
            "system 不应再拼待办段: " + body.take(400),
            body.contains("## 当前待办任务"),
        )
        assertFalse(
            "system 不应再拼操作记录段",
            body.contains("## 最近操作记录"),
        )
    }
}