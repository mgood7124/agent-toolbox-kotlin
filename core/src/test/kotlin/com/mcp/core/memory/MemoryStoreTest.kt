package com.mcp.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆库核心逻辑的契约测试。
 *
 * 这些断言守的都是「没有报错、但结果是错的」那类失效：去重把两条不同的记忆并成一条、
 * 中文查询召回 0 条、向量过期了还参与排序、落盘半截 JSON 导致整库读空。
 */
class MemoryStoreTest {

    private fun item(
        id: String,
        title: String,
        content: String,
        tags: List<String> = emptyList(),
        tier: String = MemoryItem.TIER_FACT,
        enabled: Boolean = true,
        scope: String = MemoryItem.SCOPE_GLOBAL,
    ) = MemoryItem(
        id = id,
        title = title,
        content = content,
        tags = tags,
        tier = tier,
        enabled = enabled,
        scope = scope,
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun `完全相同的内容视为同一条并保留原 id`() {
        val existing = mutableListOf(item("m_1", "构建命令", "gradlew assembleDebug"))
        val (merged, created) = MemoryStore.upsert(
            existing, "构建命令", "gradlew assembleDebug", tags = listOf("gradle", "构建"),
        )
        assertFalse("内容完全相同时不应新建条目", created)
        assertEquals("m_1", merged.id)
        assertEquals(listOf("gradle", "构建"), merged.tags)
    }

    @Test
    fun `内容不同则新建且从正文抽标签`() {
        val (created, isNew) = MemoryStore.upsert(
            emptyList(),
            title = "",
            content = "用户偏好用中文回答 #偏好 #沟通\n第二行",
        )
        assertTrue(isNew)
        assertTrue("空标题要能兜底", created.title.isNotBlank())
        assertTrue(created.tags.containsAll(listOf("偏好", "沟通")))
    }

    @Test
    fun `中文按字二元切分，查询能召回`() {
        val items = listOf(
            item("m_1", "构建流程", "用 gradlew 打 debug 包"),
            item("m_2", "记忆库设计", "向量检索与关键词混合召回"),
        )
        val hits = MemoryStore.search(items, "记忆 检索", limit = 5)
        assertTrue("中文查询必须有命中", hits.isNotEmpty())
        assertEquals("m_2", hits.first().item.id)
    }

    @Test
    fun `禁用条目默认不参与召回，显式包含才返回`() {
        val items = listOf(item("m_1", "隐私", "不要把密钥写进日志", enabled = false))
        assertTrue(MemoryStore.search(items, "密钥").isEmpty())
        assertEquals(1, MemoryStore.search(items, "密钥", includeDisabled = true).size)
    }

    @Test
    fun `标签过滤是收窄而不是重排`() {
        // 分区（scope）已废弃：本项目只有会话、没有项目实体，原先的「全局/项目/会话」
        // 是三个永远只用一个的 chip。筛选职责全部交给 tags。
        val items = listOf(
            item("m_1", "部署脚本", "ssh 到服务器执行", tags = listOf("运维")),
            item("m_2", "部署脚本二", "用 k8s 滚动发布", tags = listOf("运维", "k8s")),
            item("m_3", "部署脚本三", "docker compose up", tags = listOf("运维")),
        )
        assertEquals(3, MemoryStore.search(items, "部署", tags = listOf("运维")).size)
        val narrowed = MemoryStore.search(items, "部署", tags = listOf("运维", "k8s"))
        assertEquals(1, narrowed.size)
        assertEquals("m_2", narrowed.first().item.id)
    }

    @Test
    fun `历史分区值一律归一成全局`() {
        // 旧库文件里可能留着 project / session：不归一的话，用户在新界面上怎么筛都看不到它们。
        assertEquals(MemoryItem.SCOPE_GLOBAL, MemoryItem.normalizeScope("project"))
        assertEquals(MemoryItem.SCOPE_GLOBAL, MemoryItem.normalizeScope("session"))
        assertEquals(MemoryItem.SCOPE_GLOBAL, MemoryItem.normalizeScope(null))
    }

    @Test
    fun `tier 与固定参与排序权重，零分不会被抬成有分`() {
        assertEquals(1.5, MemoryItem.tierScore(MemoryItem.TIER_EPISODE), 0.0001)
        assertEquals(0.5, MemoryItem.tierScore(MemoryItem.TIER_NOTE), 0.0001)
        val note = item("m_1", "甲乙", "丙丁", tier = MemoryItem.TIER_NOTE)
        val episode = item("m_2", "甲乙", "丙丁", tier = MemoryItem.TIER_EPISODE)
        assertEquals(3.0, MemoryStore.tierWeight(episode) / MemoryStore.tierWeight(note), 0.0001)
        assertTrue(MemoryStore.search(listOf(note), "完全无关的查询词组").isEmpty())
    }

    @Test
    fun `余弦相似度对维度不一致与零向量给 0`() {
        assertEquals(0.0, MemoryStore.cosine(listOf(1f, 2f), listOf(1f, 2f, 3f)), 1e-9)
        assertEquals(0.0, MemoryStore.cosine(listOf(0f, 0f), listOf(1f, 1f)), 1e-9)
        assertEquals(1.0, MemoryStore.cosine(listOf(1f, 0f), listOf(2f, 0f)), 1e-9)
    }

    @Test
    fun `RRF 融合保留关键词与向量两侧的证据`() {
        val a = item("m_1", "关键词命中", "内容 a")
        val b = item("m_2", "向量命中", "内容 b")
        val keywordHits = listOf(MemoryHit(a, 5.0, 0.0, 5.0), MemoryHit(b, 1.0, 0.0, 1.0))
        val fused = MemoryStore.hybridRank(
            candidates = listOf(a, b),
            keywordHits = keywordHits,
            vectorScore = { if (it.id == "m_2") 0.9 else 0.1 },
            limit = 5,
        )
        assertEquals(2, fused.size)
        assertTrue("融合后必须保留两边的证据", fused.all { it.rrf > 0.0 })
        assertNotNull(fused.firstOrNull { it.item.id == "m_2" })
    }

    @Test
    fun `落盘与读回一致，且原子写不留 tmp 文件`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "mem_test_" + System.nanoTime())
        dir.mkdirs()
        val repo = MemoryRepository(java.io.File(dir, "memory.json"))
        repo.save(
            listOf(
                item("m_1", "标题", "正文", tags = listOf("a")),
                item("m_2", "标题二", "正文二").copy(
                    vector = MemoryVector("openai:x", 3, listOf(0.1f, 0.2f, 0.3f)),
                ),
            ),
        )
        val loaded = repo.load()
        assertEquals(2, loaded.size)
        assertEquals("正文二", loaded[1].content)
        assertEquals(3, loaded[1].vector?.dim)
        assertFalse(java.io.File(dir, "memory.json.tmp").exists())
        assertTrue(repo.delete("m_1"))
        assertEquals(1, repo.load().size)
        assertFalse(repo.delete("m_404"))
        dir.deleteRecursively()
    }

    @Test
    fun `损坏的库文件读成空表而不是抛异常`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "mem_bad_" + System.nanoTime())
        dir.mkdirs()
        val f = java.io.File(dir, "memory.json")
        f.writeText("{\"version\":1,\"items\":[")
        assertTrue(MemoryRepository(f).load().isEmpty())
        dir.deleteRecursively()
    }
}