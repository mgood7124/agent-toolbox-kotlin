package com.mcp.compaction

import com.mcp.llm.ChatMessage
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * token 估算口径。
 *
 * 逐项对齐 deepseek-harness `packages/llm/token-meter/src/estimate.ts`：
 *  - CHARS_PER_TOKEN = 4（不区分中英文）
 *  - 每个内容块 BLOCK_OVERHEAD = 4
 *  - 每条消息 ROLE_OVERHEAD = 4
 *
 * 旧实现用「一律 /3 + 每条 +12」，系统性高估约 33%，导致压缩阈值提前触发、面板占比虚高。
 */
class TokenEstimateTest {

    private val compactor = ContextCompactor()

    private fun user(text: String?) = ChatMessage(role = "user", content = text)
    private fun assistant(text: String?) = ChatMessage(role = "assistant", content = text)

    @Test
    fun `纯英文按 4 字符一个 token`() {
        // 8 个字符 → 2 token，加块开销 4 + 角色开销 4 = 10
        assertEquals(10, compactor.rawEstimateTokens(listOf(user("abcdefgh"))))
    }

    @Test
    fun `中文与英文同密度 不额外加权`() {
        // 8 个中文字符 → 同样 2 token + 8 开销。
        // 旧实现中文按 /2 计，会得到 4 + 8 = 12 —— 这正是前后端数字对不上的根源。
        assertEquals(10, compactor.rawEstimateTokens(listOf(user("你好世界你好世界"))))
    }

    @Test
    fun `工具调用按 name 与 arguments 分别计价`() {
        val msg = ChatMessage(
            role = "assistant",
            content = null,
            toolCalls = listOf(
                ToolCall(
                    id = "1",
                    function = ToolCallFunction(name = "abcd", arguments = "12345678"),
                )
            ),
        )
        // name 4/4=1 + args 8/4=2 + 块开销 4 + 角色开销 4 = 11（无文本块）
        assertEquals(11, compactor.rawEstimateTokens(listOf(msg)))
    }

    @Test
    fun `空消息只计角色开销`() {
        assertEquals(4, compactor.rawEstimateTokens(listOf(user(""))))
    }

    @Test
    fun `多轮累加是线性的`() {
        val one = listOf(user("abcdefgh"))
        val two = one + listOf(assistant("abcdefgh"))
        assertEquals(compactor.rawEstimateTokens(one) * 2, compactor.rawEstimateTokens(two))
    }

    @Test
    fun `密度常量与 dsh 一致`() {
        assertEquals(4, ContextCompactor.CHARS_PER_TOKEN)
        assertEquals(4, ContextCompactor.BLOCK_OVERHEAD)
        assertEquals(4, ContextCompactor.ROLE_OVERHEAD)
    }

    @Test
    fun `长文本估算远小于字符数`() {
        // 4000 字符 → 1000 token + 8 开销；旧实现 /3 会给 1333+12，明显偏大。
        val tokens = compactor.rawEstimateTokens(listOf(user("a".repeat(4000))))
        assertEquals(1008, tokens)
        assertTrue("估算应远小于字符数", tokens < 4000 / 2)
    }
}
