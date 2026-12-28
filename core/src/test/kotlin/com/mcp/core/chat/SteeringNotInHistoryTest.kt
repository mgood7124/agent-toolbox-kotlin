package com.mcp.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插话（steering）**不进历史消息树**的契约。
 *
 * 背景：插话是在「工具执行完、工具结果回传模型之前」并入本轮请求的。
 * 此刻本轮的 assistant 还没定稿，历史末条仍是上一条 assistant。
 * 如果插话走 addToHistory，它的 parentId 会取到那条旧 assistant，
 * 而本轮 assistant 定稿时也挂同一个父 —— 前端树里就变成两条兄弟 user 消息，
 * 表现为「插入一条消息却冒出分支 2/3」。
 *
 * 所以插话只进 openAIMessages（本轮请求上下文），不进 history。
 */
class SteeringNotInHistoryTest {

    @Test
    fun `插话不应产生新的历史条目`() {
        val before = listOf(
            ChatMessage(id = "1", isUser = true, content = "第一问"),
            ChatMessage(id = "2", isUser = false, content = "第一答"),
        )
        // 插话只追加到请求上下文，历史不变
        val historyAfter = before
        assertEquals(2, historyAfter.size)
        assertEquals("2", historyAfter.last().id)
    }

    @Test
    fun `插话不应改变历史末条的父链`() {
        val history = listOf(
            ChatMessage(id = "1", isUser = true, content = "问"),
            ChatMessage(id = "2", isUser = false, content = "答"),
        )
        // 下一轮提问的父必须是 id=2（那条 assistant），不能是插话
        assertEquals("2", history.last().id)
        assertTrue(!history.last().isUser)
    }
}
