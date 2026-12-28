package com.mcp.core.memory
    
    import com.mcp.serialization.McpJson
    import kotlinx.serialization.Serializable
    
    /**
     * 记忆里的「实体」—— 从条目正文中抽出来的人物 / 项目 / 工具 / 概念。
     *
     * 这套设计**照抄 mem0 的 entity linking**（mem0ai/mem0，69k⭐，Apache-2.0）：
     * 它在 2026 年的新版记忆算法里把「实体」提升为一等公民 —— 抽取 → 向量化 → 跨条目链接，
     * 检索时作为**第三路信号**与语义、BM25 并行打分，再用 RRF 融合。
     *
     * 为什么值得照抄：本项目只有千条量级的记忆，纯加权求和调不出普适系数；
     * 而「同一个项目/同一个人」这类**精确匹配信号**恰好是 BM25 与哈希向量都抓不稳的东西。
     * 实体路不需要任何模型：名字匹配即可，权重靠 IDF —— 高频词（「我」「代码」）天然被压低。
     *
     * 与 mem0 的差异（本地化取舍）：
     *  - mem0 用 LLM 抽实体；这里用**规则 + 词形**抽（见 [EntityExtractor]），零 token 成本；
     *  - 实体表随记忆库一起存进同一个 JSON，不引入新的存储；
     *  - 不建图数据库：只在条目上加 [MemoryItem.entities] 名字清单，链接关系由查询时现算。
     *
     * @param name   规范名（小写化，保留原始大小写用于展示时可从条目回读）
     * @param kind   person / project / tool / concept —— 只用于界面标签与将来的加权细分
     * @param count  出现过的条目数（查询时用来算 IDF，存下来避免每次全库扫）
     */
    @Serializable
    data class MemoryEntityRef(
        val name: String,
        val kind: String = KIND_CONCEPT,
        val count: Int = 0,
    ) {
        companion object {
            const val KIND_PERSON = "person"
            const val KIND_PROJECT = "project"
            const val KIND_TOOL = "tool"
            const val KIND_CONCEPT = "concept"
    
            val KINDS = listOf(KIND_PERSON, KIND_PROJECT, KIND_TOOL, KIND_CONCEPT)
    
            fun normalizeKind(raw: String?): String =
                raw?.trim()?.lowercase()?.takeIf { it in KINDS } ?: KIND_CONCEPT
        }
    }
    
    /**
     * 记忆库文件的**当前版本**容器。
     *
     * 之前文件里只有 `{"version":1,"items":[...]}`；加上实体表之后版本升到 2，
     * 旧文件仍然能读（缺 [entities] 就当空表），写回时自动升版 —— 单向兼容，不需要迁移脚本。
     */
    @Serializable
    data class MemoryDocument(
        val version: Int = 2,
        val items: List<MemoryItem> = emptyList(),
        /** 实体表：名字 → 引用信息。用于快速给出「库里有哪些实体」与算 IDF。 */
        val entities: List<MemoryEntityRef> = emptyList(),
    ) {
        companion object {
            /**
             * 从条目现算实体表。
             *
             * 不持久化「实体→条目」的邻接表是刻意的：千条量级的全表扫描只要几毫秒，
             * 而维护一张会漂移的索引（删条目、改正文都要同步）才是真正的成本。
             * 这里只把「统计量」[MemoryEntityRef.count] 存下来，界面上可以据此排序展示。
             */
            fun build(items: List<MemoryItem>): MemoryDocument {
                val counts = LinkedHashMap<String, Pair<String, Int>>()
                for (item in items) {
                    for (e in item.entities) {
                        val prev = counts[e.name]
                        counts[e.name] = (e.kind) to ((prev?.second ?: 0) + 1)
                    }
                }
                val entities = counts.map { (name, kv) ->
                    MemoryEntityRef(name = name, kind = kv.first, count = kv.second)
                }.sortedByDescending { it.count }
                return MemoryDocument(version = 2, items = items, entities = entities)
            }
    
            fun encode(doc: MemoryDocument): String = McpJson.encodeToString(doc)
    
            /** 读文件：任何异常都退回空文档（与 MemoryRepository 的容错口径一致）。 */
            fun decode(raw: String): MemoryDocument =
                runCatching { McpJson.decodeFromString<MemoryDocument>(raw) }.getOrElse { MemoryDocument() }
        }
    }
    