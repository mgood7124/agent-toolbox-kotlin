package com.mcp.core.memory
    
    import com.mcp.serialization.McpJson
    import kotlinx.serialization.Serializable
    import java.io.File
    
    /**
     * 记忆条目 — 「记忆」页与 mind_* 工具共用的唯一数据模型。
     *
     * 为什么把它放在 :core：记忆库的读写与检索只依赖 kotlinx.serialization 与 java.io
     * （**不依赖 Android**），因此可以在桌面 JVM 上直接跑单测；:app 只负责落盘目录与 UI。
     * 这是 AGENTS.md §2.2 依赖方向的直接后果——:core 不许 import :app。
     *
     * @param id       稳定标识（m_ + 时间戳 + 随机后缀），工具按它精确更新/删除
     * @param title    一句话标题（检索权重最高的字段）
     * @param content  正文（Markdown 纯文本）
     * @param tags     标签；同时是检索时的**过滤器**（按标签收窄候选集）
     * @param scope    已废弃（保留字段只为兼容旧库文件，读出来统一归一成 global）。
     *                 历史原因：最初想按「全局 / 项目 / 会话」分区，但这个 App 只有会话、
     *                 没有项目实体，分区在界面上是三个永远只用一个的 chip —— 属于假维度。
     *                 现在改用 tags 做筛选（见 MemoryStore.search 的 tags 参数）。
     * @param source   manual（界面手写）/ tool（模型写入）/ import（导入文件）
     * @param tier     episode（1.5）/ fact（1.0）/ note（0.5），参与最终排序
     * @param vector   该条目的向量池（provider/dim/vector），未嵌入时为 null
     * @param embedText 生成 [vector] 时用的原文；与正文不一致即表示向量已过期
     * @param entities 从正文抽出的实体（人物/项目/工具/概念），检索时作为**第三路信号**。
     *                 设计追溯 mem0 的 entity linking（见 [MemoryEntityRef] 的说明），
     *                 但用规则抽取换零 token 成本；为空表示没抽到，不影响检索。
     */
    @Serializable
    data class MemoryItem(
        val id: String,
        val title: String,
        val content: String,
        val tags: List<String> = emptyList(),
        val scope: String = SCOPE_GLOBAL,
        val source: String = SOURCE_MANUAL,
        val tier: String = TIER_FACT,
        val createdAt: Long = 0L,
        val updatedAt: Long = 0L,
        val pinned: Boolean = false,
        val enabled: Boolean = true,
        val hitCount: Int = 0,
        val vector: MemoryVector? = null,
        val embedText: String = "",
        val entities: List<MemoryEntityRef> = emptyList(),
    ) {
        /** 参与检索的正文：标题重复一次以提权，标签也计入（标签常是被搜索的词）。 */
        fun searchBody(): String =
            (title + "\n" + title + "\n" + content + "\n" + tags.joinToString(" ")).trim()
    
        /** 生成向量用的原文（标题 + 正文）。 */
        fun embedSource(): String = (title + "\n" + content).trim()
    
        /** 界面上展示的单行摘要。 */
        fun summary(max: Int = 120): String {
            val flat = content.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
            return if (flat.length <= max) flat else flat.take(max) + "…"
        }
    
        companion object {
            /** @deprecated 分区已废弃，只保留这一个值；见 [MemoryItem.scope] 的说明。 */
            const val SCOPE_GLOBAL = "global"
    
            const val SOURCE_MANUAL = "manual"
            const val SOURCE_TOOL = "tool"
            const val SOURCE_IMPORT = "import"
    
            const val TIER_EPISODE = "episode"
            const val TIER_FACT = "fact"
            const val TIER_NOTE = "note"
    
            /** @deprecated 只剩一个合法值；保留是为了让旧代码/旧库的归一逻辑有单一入口。 */
            val SCOPES = listOf(SCOPE_GLOBAL)
            val TIERS = listOf(TIER_EPISODE, TIER_FACT, TIER_NOTE)
    
            /** 分级分：写入时的类型标签在检索时变成排序权重（claude-mem 的口径）。 */
            fun tierScore(tier: String): Double = when (tier) {
                TIER_EPISODE -> 1.5
                TIER_FACT -> 1.0
                else -> 0.5
            }
    
            /**
             * 历史 scope 一律归一成 global。
             *
             * 旧库文件里可能还留着 project / session —— 直接丢弃这两个值，与「界面上已经没有
             * 分区」保持一致；否则用户会看到一批「查不到、也改不掉」的条目（按新界面怎么筛都不出现）。
             */
            fun normalizeScope(raw: String?): String = SCOPE_GLOBAL
    
            fun normalizeTier(raw: String?): String =
                raw?.trim()?.lowercase()?.takeIf { it in TIERS } ?: TIER_FACT
    
            /** 稳定 id。不用 UUID：日志与工具回执里要能一眼看出这是记忆条目。 */
            fun newId(now: Long = System.currentTimeMillis()): String =
                "m_" + now.toString(36) + "_" + (1000 + (Math.random() * 9000).toInt())
        }
    }
    
    /**
     * 条目向量。按 [provider] 分池存放：不同嵌入模型的维度与语义空间互不通用，
     * 混在一个池里算余弦相似度会得到「看着有分、其实无意义」的结果。
     */
    @Serializable
    data class MemoryVector(
        /** 例如 openai:text-embedding-3-small；换模型就等于换池 */
        val provider: String,
        val dim: Int,
        val vector: List<Float>,
        val updatedAt: Long = 0L,
    )
    
    /**
     * 记忆库的**纯业务**部分：增删改查、去重、打分排序。
     *
     * 刻意不做两件事（都出过问题）：
     *  1. **不碰文件**：落盘交给 [MemoryRepository]，同一套逻辑被 UI / 工具 / 测试共用；
     *  2. **不做嵌入 I/O**：向量由调用方算好塞进 [MemoryItem.vector]。
     */
    object MemoryStore {
    
        /** 单条记忆正文上限。超过就截断：上万字的记忆既吃预算又注定被截断。 */
        const val MAX_CONTENT = 8000
    
        /** 归一化空白后的 title+content，用于完全去重。 */
        fun dedupKey(title: String, content: String): String =
            (title + "|" + content).replace(Regex("\\s+"), " ").trim().lowercase()
    
        /**
         * 保存一条记忆（新增或命中完全相同的内容时更新旧条）。
         *
         * 去重规则：标题 + 正文完全相同 → 视为同一条，**保留 id 与 createdAt**，合并标签。
         * 不做「相似度去重」是刻意的：语义相近的两条记忆常常是互补的两件事，静默合并会丢信息。
         *
         * @return 落库后的条目 + 是否为新增
         */
        fun upsert(
            existing: List<MemoryItem>,
            title: String,
            content: String,
            tags: List<String> = emptyList(),
            scope: String = MemoryItem.SCOPE_GLOBAL,
            source: String = MemoryItem.SOURCE_MANUAL,
            tier: String = MemoryItem.TIER_FACT,
            now: Long = System.currentTimeMillis(),
        ): Pair<MemoryItem, Boolean> {
            val c = content.trim().take(MAX_CONTENT)
            val t = title.trim().ifBlank {
                c.lineSequence().firstOrNull { it.isNotBlank() }?.take(40) ?: "未命名记忆"
            }
            val key = dedupKey(t, c)
            val dup = existing.firstOrNull { dedupKey(it.title, it.content) == key }
            val normTags = normalizeTags(tags + extractHashtags(c))
            if (dup != null) {
                return dup.copy(
                    tags = (dup.tags + normTags).distinct(),
                    updatedAt = now,
                ) to false
            }
            val item = MemoryItem(
                id = MemoryItem.newId(now),
                title = t,
                content = c,
                tags = normTags,
                scope = MemoryItem.normalizeScope(scope),
                source = source,
                tier = MemoryItem.normalizeTier(tier),
                createdAt = now,
                updatedAt = now,
                // 写入时抽一次实体并固化：查询时全库现抽太浪费，而且实体集合是「这条记忆讲了谁」。
                // 抽不到就是空表，检索侧对空表自动跳过实体路（RRF 少一路而已）。
                entities = EntityExtractor.extract(t, c, normTags),
            )
            return item to true
        }
    
        fun normalizeTags(tags: List<String>): List<String> =
            tags.map { it.trim().trimStart('#') }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(12)
    
        /** 从正文里抽 #tag（模型写记忆时常带）。 */
        fun extractHashtags(text: String): List<String> =
            Regex("#([^\\s#,，。；;]{1,24})").findAll(text).map { it.groupValues[1] }.distinct().toList()
    
        /**
         * 关键词召回（BM25）。
         *
         * 为什么自己实现而不用 SQLite FTS：本仓库没有任何数据库依赖（:data 是 JSONL 事件日志），
         * 为千条量级的记忆引入 FTS5 + 中文分词是纯负担；且中文没有空格，FTS 默认分词器
         * 对中文几乎无效（要么整句一个 token，要么拆成字）。
         */
        fun search(
            items: List<MemoryItem>,
            query: String,
            limit: Int = 8,
            tags: List<String> = emptyList(),
            scope: String? = null,
            includeDisabled: Boolean = false,
        ): List<MemoryHit> {
            val pool = items.filter { includeDisabled || it.enabled }
                .filter { scope == null || it.scope == scope }
                .filter { it.tags.containsAll(tags) }
            if (pool.isEmpty()) return emptyList()
            val qTerms = tokenize(query).distinct()
            if (qTerms.isEmpty()) {
                return pool.sortedWith(
                    compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt }
                ).take(limit).map { MemoryHit(it, 0.0, 0.0, 0.0) }
            }
    
            // 移动端规模是「千条量级」：每次查询重建倒排表（几百 KB）比维护增量索引更简单，也不会不一致。
            val docs = pool.map { tokenize(it.searchBody()) }
            val avgLen = docs.sumOf { it.size }.toDouble() / docs.size.coerceAtLeast(1)
            // 只需要查询词文档频次：旧实现对每个文档的每个词都建一遍 df/tf（几十万个临时 Map
            // 条目），而查询词通常十来个 —— 先建 qTerms 集合再只统计命中项，结果完全一致。
            val qSet = HashSet<String>(qTerms.size * 2)
            for (t in qTerms) qSet.add(t)
            val df = HashMap<String, Int>()
            for (d in docs) {
                val hit = HashSet<String>()
                for (term in d) if (qSet.contains(term)) hit.add(term)
                for (term in hit) df[term] = (df[term] ?: 0) + 1
            }
    
            val k1 = 1.2
            val bParam = 0.75
            val scored = ArrayList<MemoryHit>()
            for (i in pool.indices) {
                val toks = docs[i]
                val tf = HashMap<String, Int>()
                for (term in toks) if (qSet.contains(term)) tf[term] = (tf[term] ?: 0) + 1
                var s = 0.0
                for (term in qTerms) {
                    val f = tf[term] ?: continue
                    val n = df[term] ?: 0
                    val idf = Math.log(1.0 + (pool.size - n + 0.5) / (n + 0.5))
                    val denom = f + k1 * (1 - bParam + bParam * toks.size / avgLen.coerceAtLeast(1.0))
                    s += idf * (f * (k1 + 1)) / denom
                }
                if (s > 0.0) scored.add(MemoryHit(pool[i], s, 0.0, s * tierWeight(pool[i])))
            }
            return scored.sortedByDescending { it.totalScore }.take(limit)
        }
    
        /**
         * 实体召回（第三路信号）。
         *
         * 思路照抄 mem0 v3 的 multi-signal retrieval：语义、BM25、实体三路并行打分后 RRF 融合。
         * 本项目里「语义」那一路是本地哈希向量（不是神经嵌入），所以实体匹配承担了更重的
         * 「精确锚点」职责：查「opencode.ai」或「gradlew」时，名字精确命中的条目必须排前面，
         * 而 BM25 会被这些词在库里高频出现拖平，哈希向量又对短标识不敏感。
         *
         * 打分 = 查询实体与条目实体的**精确名匹配数** × IDF 权重（越少见的实体越值钱）。
         * 查询里没抽到实体、或条目没有实体时返回空表 —— 调用方据此跳过这一路（不参与融合）。
         */
        fun entityHits(
            items: List<MemoryItem>,
            query: String,
            limit: Int = 16,
        ): List<MemoryHit> {
            if (items.isEmpty()) return emptyList()
            // 查询侧实体用同一套抽取器：口径一致才不会「库里存的词查不到」。
            val qEntities = EntityExtractor.extract("", query).map { it.name }.toSet()
            if (qEntities.isEmpty()) return emptyList()
            // 文档频次：有多少条记忆提到过这个实体。用于 IDF。
            val df = HashMap<String, Int>()
            for (item in items) for (e in item.entities) df[e.name] = (df[e.name] ?: 0) + 1
            val n = items.size.coerceAtLeast(1)
            val out = ArrayList<MemoryHit>()
            for (item in items) {
                if (item.entities.isEmpty()) continue
                var score = 0.0
                for (e in item.entities) {
                    if (e.name !in qEntities) continue
                    val freq = df[e.name] ?: 1
                    // 标准 IDF 平滑：出现得越普遍，命中越不值钱；只出现一次的实体权重最高。
                    score += Math.log(1.0 + (n - freq + 0.5) / (freq + 0.5))
                }
                if (score > 0.0) out.add(MemoryHit(item, 0.0, 0.0, score * tierWeight(item)))
            }
            return out.sortedByDescending { it.totalScore }.take(limit)
        }

        /**
         * 三路融合：BM25、向量、实体，用 RRF 合并名次。
         *
         * 与 [hybridRank]（两路）并存而不是替换它：两路是「没有实体表」时的降级路径
         * （旧库升级后实体还没回填时就走它）。三路里任何一路为空都不影响另外两路 ——
         * 这是 RRF 的性质，也是我们敢让它「缺一路也能用」的前提。
         *
         * @param entityHits 实体路结果；空表表示这一路不参与
         */
        fun fuseRank(
            keywordHits: List<MemoryHit>,
            entityHits: List<MemoryHit>,
            candidates: List<MemoryItem>,
            vectorScore: (MemoryItem) -> Double,
            limit: Int,
            entityWeight: Double = 1.0,
        ): List<MemoryHit> {
            val rrfK = 60.0
            val fused = LinkedHashMap<String, MemoryHit>()
            keywordHits.forEachIndexed { rank, hit ->
                val prev = fused[hit.item.id] ?: MemoryHit(hit.item, hit.keywordScore, 0.0, 0.0)
                fused[hit.item.id] = prev.copy(rrf = prev.rrf + 1.0 / (rrfK + rank + 1))
            }
            entityHits.forEachIndexed { rank, hit ->
                val prev = fused[hit.item.id] ?: MemoryHit(hit.item, 0.0, 0.0, 0.0)
                fused[hit.item.id] = prev.copy(rrf = prev.rrf + entityWeight / (rrfK + rank + 1))
            }
            candidates.map { it to vectorScore(it) }
                .filter { it.second > 0.0 }
                .sortedByDescending { it.second }
                .forEachIndexed { rank, pair ->
                    val prev = fused[pair.first.id] ?: MemoryHit(pair.first, 0.0, pair.second, 0.0)
                    fused[pair.first.id] = prev.copy(
                        vectorScore = pair.second,
                        rrf = prev.rrf + 1.0 / (rrfK + rank + 1),
                    )
                }
            return fused.values
                .map { it.copy(totalScore = it.rrf * tierWeight(it.item)) }
                .sortedByDescending { it.totalScore }
                .take(limit)
        }

        /**
         * 分级权重：episode 1.5 / fact 1.0 / note 0.5，固定条目再抬 1.5 倍。
         *
         * 「固定」乘在分数上而不是加常数：和大分条目比它压得住；和无关查询比，
         * 它也不会把 0 分抬成有分（0 × 任何数还是 0）。
         */
        fun tierWeight(item: MemoryItem): Double =
            MemoryItem.tierScore(item.tier) * (if (item.pinned) 1.5 else 1.0)
    
        /** 余弦相似度；维度不一致或零向量返回 0（不同池的向量本就不该比较）。 */
        fun cosine(a: List<Float>, b: List<Float>): Double {
            if (a.isEmpty() || a.size != b.size) return 0.0
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            var i = 0
            while (i < a.size) {
                dot += a[i].toDouble() * b[i].toDouble()
                na += a[i].toDouble() * a[i].toDouble()
                nb += b[i].toDouble() * b[i].toDouble()
                i++
            }
            if (na <= 0.0 || nb <= 0.0) return 0.0
            return dot / (Math.sqrt(na) * Math.sqrt(nb))
        }
    
        /**
         * 混合召回：BM25 + 向量，用 RRF（倒数排名融合）合并两个**名次**。
         *
         * 为什么是 RRF 而不是加权求和：BM25 分数无界、余弦在 [-1,1]，直接相加必须归一化，
         * 而归一化系数随查询漂移（一次 8.3、下一次 0.4），调不出普适值。RRF 只看名次：
         * 1/(k+rank)，k=60 是检索界常用默认。
         *
         * @param vectorScore 给定条目返回余弦分（0 = 该条无同池向量 / 与本查询不相似）
         */
        fun hybridRank(
            candidates: List<MemoryItem>,
            keywordHits: List<MemoryHit>,
            vectorScore: (MemoryItem) -> Double,
            limit: Int,
            vectorWeight: Double = 1.0,
        ): List<MemoryHit> {
            val rrfK = 60.0
            val fused = LinkedHashMap<String, MemoryHit>()
            keywordHits.forEachIndexed { rank, hit ->
                val prev = fused[hit.item.id] ?: MemoryHit(hit.item, hit.keywordScore, 0.0, 0.0)
                fused[hit.item.id] = prev.copy(rrf = prev.rrf + 1.0 / (rrfK + rank + 1))
            }
            // 向量名次只在**有同池向量**的候选里排；没有向量的条目仍凭 BM25 名次参与融合。
            val vecRanked = candidates
                .map { it to vectorScore(it) }
                .filter { it.second > 0.0 }
                .sortedByDescending { it.second }
            vecRanked.forEachIndexed { rank, pair ->
                val prev = fused[pair.first.id] ?: MemoryHit(pair.first, 0.0, pair.second, 0.0)
                fused[pair.first.id] = prev.copy(
                    vectorScore = pair.second,
                    rrf = prev.rrf + vectorWeight / (rrfK + rank + 1),
                )
            }
            return fused.values
                .map { it.copy(totalScore = it.rrf * tierWeight(it.item)) }
                .sortedByDescending { it.totalScore }
                .take(limit)
        }
    
        /**
         * 轻量分词：西文按词（小写、去单字母噪声）、CJK 按**字二元**（bigram）。
         *
         * 中文没有空格，单字切分会让「记忆」与「回忆」共享一个字而误命中；二元切分是
         * 免词典方案里召回/精度最平衡的折中（不引词典，是为了不背 2MB+ 的依赖）。
         */
        fun tokenize(text: String): List<String> {
            val out = ArrayList<String>()
            val buf = StringBuilder()
            val n = text.length
            var i = 0
            while (i < n) {
                val ch = text[i]
                if (ch in '\u4e00'..'\u9fff' || ch in '\u3040'..'\u30ff') {
                    if (buf.length > 0) {
                        val w = buf.toString().lowercase()
                        if (w.length > 1 || (w.isNotEmpty() && w[0].isDigit())) out.add(w)
                        buf.setLength(0)
                    }
                    if (i + 1 < n) {
                        val next = text[i + 1]
                        if (next in '\u4e00'..'\u9fff' || next in '\u3040'..'\u30ff') {
                            // 二元切分逐位重叠（「用户」之后还有「户平」），与旧实现口径一致
                            out.add(String(charArrayOf(ch, next)))
                        } else {
                            out.add(ch.toString())
                        }
                    } else {
                        out.add(ch.toString())
                    }
                } else if (ch.isLetterOrDigit() || ch == '_' || ch == '-') {
                    buf.append(ch)
                } else if (buf.length > 0) {
                    val w = buf.toString().lowercase()
                    if (w.length > 1 || (w.isNotEmpty() && w[0].isDigit())) out.add(w)
                    buf.setLength(0)
                }
                i++
            }
            if (buf.length > 0) {
                val w = buf.toString().lowercase()
                if (w.length > 1 || (w.isNotEmpty() && w[0].isDigit())) out.add(w)
            }
            return out
        }
    
        /** prompt 用的紧凑索引行：id · 标题 · 标签 — 摘要。 */
        fun indexLine(item: MemoryItem, maxSummary: Int = 80): String {
            val tagPart = if (item.tags.isEmpty()) "" else " [" + item.tags.joinToString(",") + "]"
            val pin = if (item.pinned) "★" else ""
            return pin + item.id + " · " + item.title + tagPart + " — " + item.summary(maxSummary)
        }
    }
    
    /** 一条召回结果：三个分数分离保存，UI 与日志能看出「为什么它排在这里」。 */
    data class MemoryHit(
        val item: MemoryItem,
        val keywordScore: Double,
        val vectorScore: Double,
        val totalScore: Double,
        val rrf: Double = 0.0,
    )
    
    /**
     * 记忆库文件格式。**单一文件**而不是「一条一个文件」：
     * 记忆是「整个库一起读」的访问模式，单文件一次读完最简单，也避免遍历几千个小文件。
     *
     * v2 起写入时附带实体表（[MemoryDocument.entities]）；读取仍走这里，
     * 因为实体表可以**从条目现算**，不必成为读取的前提 —— 旧 v1 文件照常能读。
     */
    @Serializable
    data class MemoryFile(
        val version: Int = 2,
        val items: List<MemoryItem> = emptyList(),
        /** 实体表（v2 新增）；老文件读出为空表，检索侧会自动跳过实体路。 */
        val entities: List<MemoryEntityRef> = emptyList(),
    )
    
    /** 记忆库的落盘边界。放在 :core 让 UI / 工具 / 测试共用同一份读写逻辑。 */
    class MemoryRepository(private val file: File) {
    
        private val lock = Any()
    
        fun load(): MutableList<MemoryItem> {
            if (!file.exists()) return mutableListOf()
            return runCatching {
                McpJson.decodeFromString<MemoryFile>(file.readText()).items.toMutableList()
            }.getOrElse { mutableListOf() }
        }
    
        /**
         * 原子写：先写 .tmp 再 rename。
         *
         * 直接覆盖写在进程被杀时会留下**半截 JSON**，下次启动整个记忆库都读不出来
         * （load() 的兜底会静默返回空表 —— 用户看到的是「记忆全没了」）。
         */
        fun save(items: List<MemoryItem>) {
            synchronized(lock) {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                // 写盘时把实体表一起算出来存进去：它只是统计量（谁出现过几次），
                // 供界面展示与将来做实体详情用；检索时不依赖它（查询侧现算，见 entityHits）。
                tmp.writeText(
                    McpJson.encodeToString(
                        MemoryFile(
                            version = 2,
                            items = items,
                            entities = MemoryDocument.build(items).entities,
                        ),
                    ),
                )
                if (file.exists() && !file.delete()) {
                    // 删不掉就退回直接覆盖，至少不丢内容。
                    file.writeText(tmp.readText())
                    tmp.delete()
                    return
                }
                if (!tmp.renameTo(file)) {
                    // rename 失败（跨分区 / 某些 FUSE 挂载）时退回直接写。
                    file.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }
    
        fun delete(id: String): Boolean {
            synchronized(lock) {
                val items = load()
                val removed = items.removeAll { it.id == id }
                if (removed) save(items)
                return removed
            }
        }
    }
    