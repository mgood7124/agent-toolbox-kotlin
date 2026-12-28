package com.mcp.memory

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这个模型名能不能做嵌入」的判据。
 *
 * 它同时决定两件事：列表里默认显示哪些候选、以及迁移时要不要判定「这份远端配置根本不可用」。
 * 真实事故：旧版本把聊天模型名 deepseek-v4.1-flash 抄进嵌入配置，之后一直报「接口没有返回向量」，
 * 而状态行还显示本机网关 · opencode.ai —— 迁移正是靠这条判据把它识别出来的。
 */
class MemoryPrefsTest {

    @Test
    fun `对话模型不算嵌入模型`() {
        assertFalse(com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding("deepseek-v4.1-flash"));
        assertFalse(com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding("gpt-4o"));
        assertFalse(com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding(""));
    }

    @Test
    fun `常见嵌入模型能识别`() {
        assertTrue(com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding("text-embedding-3-small"));
        assertTrue(com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding("bge-m3"));
        assertTrue(com.mcp.core.memory.EmbeddingModelHeuristic.looksLikeEmbedding("nomic-embed-text"));
    }
}
