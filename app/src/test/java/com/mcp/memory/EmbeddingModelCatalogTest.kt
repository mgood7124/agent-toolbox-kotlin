package com.mcp.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 嵌入模型识别的契约。
 *
 * 这条规则决定「用户点放大镜后，列表里第一个看到的是不是正确的东西」。
 * 真实的翻车场景就写在断言里：deepseek-v4.1-flash 是对话模型，不能用来做嵌入。
 */
class EmbeddingModelCatalogTest {

    @Test
    fun `对话模型不会被误判成嵌入模型`() {
        assertFalse(EmbeddingModelCatalog.looksLikeEmbedding("deepseek-v4.1-flash"));
        assertFalse(EmbeddingModelCatalog.looksLikeEmbedding("gpt-4o"));
        assertFalse(EmbeddingModelCatalog.looksLikeEmbedding("claude-sonnet-4"));
    }

    @Test
    fun `主流嵌入模型全部识别`() {
        listOf(
            "text-embedding-3-small",
            "text-embedding-ada-002",
            "bge-m3",
            "BAAI/bge-large-zh-v1.5",
            "nomic-embed-text",
            "jina-embeddings-v3",
            "Qwen3-Embedding-0.6B",
            "m3e-base",
            "text2vec-large-chinese",
        ).forEach { assertTrue(it, EmbeddingModelCatalog.looksLikeEmbedding(it)) }
    }

    @Test
    fun `models 端点从 baseUrl 正确推导`() {
        assertEquals(
            "https://opencode.ai/v1/models",
            EmbeddingModelCatalog.modelsEndpoint("https://opencode.ai/v1"),
        );
        assertEquals(
            "http://127.0.0.1:11434/v1/models",
            EmbeddingModelCatalog.modelsEndpoint("127.0.0.1:11434"),
        );
        assertEquals(
            "https://api.deepseek.com/v1/models",
            EmbeddingModelCatalog.modelsEndpoint("https://api.deepseek.com"),
        );
    }
}
