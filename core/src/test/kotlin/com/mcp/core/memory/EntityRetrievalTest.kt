package com.mcp.core.memory
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 实体路（第三路召回信号）的契约。
     *
     * 设计追溯 mem0 v3 的 entity linking / multi-signal retrieval（mem0ai/mem0，69k⭐，Apache-2.0）：
     * 语义 + BM25 + 实体三路并行打分后 RRF 融合。这里把「本地化后的规则抽取」钉死，
     * 因为它没有模型兜底 —— 规则写错就是静默抽不到，检索少一路而没人知道。
     */
    class EntityRetrievalTest {
    
        @Test
        fun extractor_pulls_tool_project_person_concept() {
            val tick = '`'
        val text = "用 " + tick + "gradlew assembleDebug" + tick + " 打包，部署到 github.com/mcp/agent 这个仓库。@张三 负责。参见《记忆库设计》。"
            val names = EntityExtractor.extract("构建流程", text, listOf("构建")).map { it.name }
            assertTrue("反引号里的命令应成为实体", names.any { it.contains("gradlew") })
            assertTrue("域名式标识应成为实体", names.any { it.contains("github.com") })
            assertTrue("书名号短语应成为实体", names.any { it.contains("记忆库设计") })
            assertTrue("用户标签应成为实体", names.contains("构建"))
        }
    
        @Test
        fun extractor_drops_stopwords_and_noise() {
            val names = EntityExtractor.extract("the", "The API is ok. 的了在", emptyList()).map { it.name }
            assertFalse(names.contains("the"))
            assertFalse(names.contains("ok"))
            assertFalse(names.contains("的"))
        }
    
        @Test
        fun extractor_caps_entity_count() {
            val long = (1..60).joinToString(" ") { "Word$it" }
            val ents = EntityExtractor.extract("t", long, emptyList())
            assertTrue("实体数必须有上限，否则名字匹配退化成噪声", ents.size <= EntityExtractor.MAX_PER_ITEM)
        }
    
        @Test
        fun entity_hits_rank_exact_name_matches() {
            val a = MemoryItem(
                id = "m_a", title = "部署到 opencode", content = "网关是 opencode.ai",
                entities = listOf(MemoryEntityRef("opencode.ai", MemoryEntityRef.KIND_PROJECT)),
            )
            val b = MemoryItem(id = "m_b", title = "无关", content = "完全无关的内容", entities = emptyList())
            val hits = MemoryStore.entityHits(listOf(a, b), "opencode.ai 怎么配")
            assertEquals(1, hits.size)
            assertEquals("m_a", hits.first().item.id)
        }
    
        @Test
        fun entity_hits_empty_when_query_has_no_entity() {
            val a = MemoryItem(
                id = "m_a", title = "t", content = "c",
                entities = listOf(MemoryEntityRef("gradle", MemoryEntityRef.KIND_TOOL)),
            )
            // 查询里没有可抽的实体 → 这一路不参与，调用方据此走两路融合。
            assertTrue(MemoryStore.entityHits(listOf(a), "怎么弄").isEmpty())
        }
    
        @Test
        fun fuse_rank_merges_three_signals_and_respects_limit() {
            val a = MemoryItem(id = "m_a", title = "A", content = "a")
            val b = MemoryItem(id = "m_b", title = "B", content = "b")
            val kw = listOf(MemoryHit(a, 3.0, 0.0, 3.0), MemoryHit(b, 1.0, 0.0, 1.0))
            val ent = listOf(MemoryHit(b, 0.0, 0.0, 2.0))
            val fused = MemoryStore.fuseRank(
                keywordHits = kw,
                entityHits = ent,
                candidates = listOf(a, b),
                vectorScore = { if (it.id == "m_a") 0.4 else 0.0 },
                limit = 2,
            )
            assertEquals(2, fused.size)
            assertTrue("两路都命中的条目必须仍在结果里", fused.any { it.item.id == "m_b" })
            assertTrue("融合分必须为正", fused.all { it.totalScore > 0.0 })
        }
    
        @Test
        fun document_rebuilds_entities_from_items() {
            val a = MemoryItem(
                id = "m_a", title = "A", content = "a",
                entities = listOf(MemoryEntityRef("x", MemoryEntityRef.KIND_TOOL)),
            )
            val b = MemoryItem(
                id = "m_b", title = "B", content = "b",
                entities = listOf(MemoryEntityRef("x", MemoryEntityRef.KIND_TOOL), MemoryEntityRef("y", MemoryEntityRef.KIND_CONCEPT)),
            )
            val doc = MemoryDocument.build(listOf(a, b))
            assertEquals(2, doc.entities.size)
            assertEquals("x", doc.entities.first().name)
            assertEquals(2, doc.entities.first().count)
        }
    }
    