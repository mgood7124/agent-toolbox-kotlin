package com.mcp.core.memory
    
    /**
     * 从记忆正文里抽「实体」—— 零模型、零网络的规则抽取。
     *
     * 对照对象是 mem0 的 entity linking（69k⭐，Apache-2.0）。它的做法是让 LLM 抽实体；
     * 我们没有也不该为这件事花 token（每次写记忆都调一次模型，成本与延迟都不划算），
     * 所以退一档用**规则**，只在「免费且可复现」的信号上做：
     *
     *  1. 标签（用户自己标的就是最强的实体线索）；
     *  2. 反引号 / 代码片段里的标识（`gradlew`、`mind_save`）→ tool；
     *  3. 域名与仓库名（github.com/xxx、com.mcp）→ project；
     *  4. 形如 @名字 的提及 → person；
     *  5. 连续出现的英文专名（首字母大写且不在停用表）→ concept；
     *  6. 书名号 / 引号包裹的短语 → concept。
     *
     * 抽不到就不抽 —— 实体路只是**加分项**，缺了它检索照样工作（RRF 少一路而已）。
     * 这一点与 mem0 也不同：它的实体抽取失败会影响记忆写入，我们不让它有任何失败面。
     */
    object EntityExtractor {
    
        /** 每个条目最多保留多少个实体：太多会让「名字匹配」退化成噪声。 */
        const val MAX_PER_ITEM = 12
    
        /** 英文高频词：抽出来毫无区分度，反而把真正的专名淹没。 */
        private val STOP = setOf(
            "the", "and", "for", "with", "that", "this", "from", "have", "will", "not",
            "you", "your", "are", "was", "were", "but", "all", "any", "can", "has", "had",
            "use", "used", "using", "into", "than", "then", "when", "where", "which", "what",
            "true", "false", "null", "error", "ok", "yes", "no", "api", "id", "url", "http",
        )
    
        /** 中文虚词：单个字的「的/了/在」这种绝不该被当成实体。 */
        private val CJK_STOP = setOf("的", "了", "在", "是", "和", "与", "也", "就", "都", "而", "及", "其")
    
        /**
         * 抽取实体。返回已去重、已归一（小写名）的清单，最多 [MAX_PER_ITEM] 条。
         *
         * @param title   标题
         * @param content 正文
         * @param tags    用户标签（优先级最高）
         */
        fun extract(title: String, content: String, tags: List<String> = emptyList()): List<MemoryEntityRef> {
            val found = LinkedHashMap<String, String>()  // name -> kind（先到先得，后到的更具体类型可覆盖 concept）
            fun add(name: String, kind: String) {
                val n = name.trim().trim('"', '\'', '「', '」', '《', '》', '#', '@', ',', '，', '。').lowercase()
                if (n.length < 2 || n.length > 32) return
                if (n in STOP || n in CJK_STOP) return
                if (n.all { it.isDigit() }) return
                val prev = found[n]
                if (prev == null || (prev == MemoryEntityRef.KIND_CONCEPT && kind != prev)) {
                    found[n] = kind
                }
            }
    
            // ① 标签：用户写的就是分类，直接当 concept（将来可由 UI 改 kind）。
            tags.forEach { add(it, MemoryEntityRef.KIND_CONCEPT) }
    
            val text = title + "\n" + content
    
            // ② 反引号里的标识符 → tool
            Regex("`([^`\n]{2,40})`").findAll(text).forEach { add(it.groupValues[1], MemoryEntityRef.KIND_TOOL) }
    
            // ③ 仓库 / 域名式标识（github.com/xxx、com.mcp、a.b.c）→ project
            Regex("\\b([a-z0-9-]+\\.[a-z]{2,}(/[\\w.-]+)?)").findAll(text.lowercase()).forEach {
                add(it.groupValues[1], MemoryEntityRef.KIND_PROJECT)
            }
    
            // ④ @提及 → person
            Regex("@([\\w\\u4e00-\\u9fa5]{2,24})").findAll(text).forEach {
                add(it.groupValues[1], MemoryEntityRef.KIND_PERSON)
            }
    
            // ⑤ 英文专名（首字母大写，连续出现）→ concept
            Regex("\\b([A-Z][A-Za-z0-9]{2,23})\\b").findAll(text).forEach {
                add(it.groupValues[1], MemoryEntityRef.KIND_CONCEPT)
            }
    
            // ⑥ 书名号 / 引号短语 → concept
            Regex("[《「\"]([^》」\"\\n]{2,24})[》」\"]").findAll(text).forEach {
                add(it.groupValues[1], MemoryEntityRef.KIND_CONCEPT)
            }
    
            return found.entries.take(MAX_PER_ITEM).map { (name, kind) -> MemoryEntityRef(name = name, kind = kind) }
        }
    }
    