package com.mcp.memory

import android.content.Context
import com.mcp.LogStore
import com.mcp.core.memory.EntityExtractor
import com.mcp.core.memory.MemoryHit
import com.mcp.core.memory.MemoryItem
import com.mcp.core.memory.MemoryRepository
import com.mcp.core.memory.MemoryStore
import com.mcp.core.memory.MemoryVector
import java.io.File

/**
 * 记忆库的进程级句柄：所有消费者（界面 / mind_* 工具 / 检索）共用的**唯一**读写入口。
 *
 * 为什么要有这一层：
 *  1. 落盘路径必须唯一。工具与 UI 各自 new 一个 MemoryRepository 会得到两份互不可见的内存副本，
 *     结果是「界面里刚加的记忆，模型查不到」（AGENTS.md §1.2 单一事实源）；
 *  2. 向量池要能整体失效。换嵌入模型后旧向量与新查询向量不在一个语义空间，
 *     必须整库重算，而不是逐条碰运气；
 *  3. 界面要能订阅变更（工具在后台写了记忆，列表页得跟着刷新）。
 *
 * 线程模型：所有方法都在调用者线程同步执行，内部用一把锁串行化读改写。
 * 记忆库规模是「千条量级」，整库读改写只有几毫秒，不值得引入更复杂的并发结构。
 */
object MemoryHub {

    private const val DIR_NAME = "memory"
    private const val FILE_NAME = "memory.json"

    private val lock = Any()

    @Volatile
    private var repo: MemoryRepository? = null

    /** 数据版本号：每次写操作递增，供 UI 判断是否需要刷新（与 TodoStore 同一套做法）。 */
    @Volatile
    var version: Long = 0L
        private set

    /** 写操作后的通知（UI 订阅；工具侧的写入也会触发）。 */
    @Volatile
    var onChanged: (() -> Unit)? = null

    fun repository(context: Context): MemoryRepository {
        repo?.let { return it }
        synchronized(lock) {
            repo?.let { return it }
            // 一次性纠正「remote 但发不出请求」的存量配置（见 MemoryPrefs.migrateLegacyRemote 的 KDoc）。
            // 放在这里而不是 Application.onCreate：这是记忆库唯一必然经过的初始化点，
            // 所有消费者（界面 / 工具 / 检索）都会走到，不依赖启动时序。
            // 它只做**幂等收尾**（清残留池名），不再改用户选的后端 —— 见该函数的 KDoc。
            runCatching { MemoryPrefs.migrateLegacyRemote(context.applicationContext) }
            val dir = File(context.applicationContext.filesDir, DIR_NAME)
            val created = MemoryRepository(File(dir, FILE_NAME))
            repo = created
            return created
        }
    }

    fun all(context: Context): List<MemoryItem> = repository(context).load()

    fun find(context: Context, id: String): MemoryItem? =
        all(context).firstOrNull { it.id == id }

    /**
     * 保存一条记忆。命中完全相同内容时更新旧条（保留 id），否则新建。
     *
     * **这里是唯一写入口**：界面手写、mind_* 工具、Markdown 导入、配置备份恢复都走它。
     * 向量刻意不在这条同步路径上算（嵌入是网络/CPU 活，异步且可能失败）；
     * 落库只保证**文本一定存得住**，向量由 [MemoryEmbedding] 补。
     *
     * 为什么强调「唯一入口」：以前界面直接调它、工具直接调它、还有一条后台重建路径
     * 各写各的校验，坏配置就总有一条侧门能钻出去发请求。守住这一个口子，
     * 「界面上看到的」与「后台实际做的」才可能一致。
     */
    fun save(
        context: Context,
        title: String,
        content: String,
        tags: List<String> = emptyList(),
        scope: String = MemoryItem.SCOPE_GLOBAL,
        source: String = MemoryItem.SOURCE_MANUAL,
        tier: String = MemoryItem.TIER_FACT,
        pinned: Boolean = false,
    ): Pair<MemoryItem, Boolean> {
        val repo = repository(context)
        synchronized(lock) {
            val items = repo.load()
            val (item, created) = MemoryStore.upsert(
                existing = items,
                title = title,
                content = content,
                tags = tags,
                scope = scope,
                source = source,
                tier = tier,
            )
            val finalItem = if (pinned) item.copy(pinned = true) else item
            if (created) items.add(finalItem)
            else items[items.indexOfFirst { it.id == finalItem.id }] = finalItem
            repo.save(items)
            bump()
            return finalItem to created
        }
    }

    /** 局部更新：只改传入的字段，其余保持原样（界面上的开关 / 固定 / 编辑都用它）。 */
    fun update(context: Context, id: String, mutate: (MemoryItem) -> MemoryItem): MemoryItem? {
        val repo = repository(context)
        synchronized(lock) {
            val items = repo.load()
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val prev = items[idx]
            val mutated = mutate(prev)
            // updatedAt 只反映「用户可感知的内容变更」（标题 / 正文 / 标签）。
            // attachVector（补向量、补 embedText）也走这里，旧实现无条件刷时间戳，于是
            // 点一次「重建向量」就把整份索引按新次序重排 —— 而索引文本是提示词里的一段，
            // 顺序一抖，其后所有 token 全部重算，缓存收益归零。
            val contentChanged = mutated.title != prev.title ||
                mutated.content != prev.content ||
                mutated.tags != prev.tags
            val next = if (contentChanged) {
                mutated.copy(
                    updatedAt = System.currentTimeMillis(),
                    // 标题 / 正文 / 标签变了，实体集合必须跟着重抽。检索的第三路信号认的是
                    // entities，不重抽就会拿「旧正文里的实体」去匹配新正文 —— 界面编辑走的是
                    // 同一条 update，缺这一步时改完正文的条目在实体检索里会一直指向旧内容。
                    entities = EntityExtractor.extract(mutated.title, mutated.content, mutated.tags),
                )
            } else mutated
            items[idx] = next
            repo.save(items)
            bump()
            return next
        }
    }

    fun delete(context: Context, id: String): Boolean {
        val ok = repository(context).delete(id)
        if (ok) bump()
        return ok
    }

    /** 一次性导入多条（Markdown 分批 / 文件夹导入）。返回 (新增数, 更新数)。 */
    fun importAll(
        context: Context,
        entries: List<MemoryItem>,
    ): Pair<Int, Int> {
        val repo = repository(context)
        var added = 0
        var merged = 0
        synchronized(lock) {
            val items = repo.load()
            for (entry in entries) {
                val (item, created) = MemoryStore.upsert(
                    existing = items,
                    title = entry.title,
                    content = entry.content,
                    tags = entry.tags,
                    scope = entry.scope,
                    source = MemoryItem.SOURCE_IMPORT,
                    tier = entry.tier,
                )
                if (created) {
                    items.add(item)
                    added++
                } else {
                    val idx = items.indexOfFirst { it.id == item.id }
                    if (idx >= 0) items[idx] = item
                    merged++
                }
            }
            repo.save(items)
        }
        if (added > 0 || merged > 0) bump()
        return added to merged
    }

    /** 给某条记忆挂上向量（嵌入完成后调用）。条目已不存在时静默忽略。 */
    fun attachVector(context: Context, id: String, vector: MemoryVector) {
        update(context, id) { it.copy(vector = vector, embedText = it.embedSource()) }
    }

    /** 记一次命中（用于界面上的「被检索 N 次」与将来的衰减策略）。 */
    fun touchHits(context: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        val repo = repository(context)
        synchronized(lock) {
            val items = repo.load()
            var changed = false
            for (id in ids) {
                val idx = items.indexOfFirst { it.id == id }
                if (idx < 0) continue
                items[idx] = items[idx].copy(hitCount = items[idx].hitCount + 1)
                changed = true
            }
            if (changed) repo.save(items)
        }
    }

    /**
     * 清空所有向量（换嵌入模型 / 维度变化时调用）。
     * 只清向量不清文本：用户写的内容不属于模型配置，换模型不该让他们重写一遍。
     */
    fun clearVectors(context: Context) {
        val repo = repository(context)
        synchronized(lock) {
            val items = repo.load()
            val next = items.map { it.copy(vector = null, embedText = "") }
            repo.save(next)
        }
        bump()
    }

    /**
     * 检索入口：BM25 打底，有同池向量时用 RRF 融合向量名次。
     *
     * @param queryVector 查询向量；null / 空表示纯关键词检索（嵌入服务不可用时的降级路径）
     * @param vectorProvider 查询向量所属的池名；与条目 [MemoryVector.provider] 不一致的条目自动跳过
     */
    fun search(
        context: Context,
        query: String,
        limit: Int = 8,
        tags: List<String> = emptyList(),
        scope: String? = null,
        queryVector: List<Float>? = null,
        vectorProvider: String? = null,
        touchHits: Boolean = false,
    ): List<MemoryHit> {
        val items = all(context)
        val pool = items.filter { it.enabled }
        // 关键词召回先用宽松的候选量（limit 的 4 倍），给向量融合留出名次空间。
        val keywordHits = MemoryStore.search(
            items = pool,
            query = query,
            limit = (limit * 4).coerceAtLeast(limit),
            tags = tags,
            scope = scope,
        )
        // 实体路：与 BM25、向量三路并行（照 mem0 v3 的 multi-signal retrieval）。
        // 它不需要任何模型，纯名字匹配 + IDF，所以**永远可用** —— 与向量那条路能否算出查询向量无关。
        val entityHits = MemoryStore.entityHits(pool, query, limit = (limit * 4).coerceAtLeast(limit))
        // 这里**不能**靠 hasVector 做智能转换：Kotlin 只对「直接写在条件里的可空变量」生效，
        // 透过一个中间布尔量（hasVector）在 lambda 里读 queryVector.size 会直接编译失败。
        // 先把两个可空入参收敛成非空值（空列表 / 空串即「没有向量路」），后面就可以放心用。
        val qv: List<Float> = queryVector.orEmpty()
        val poolName: String = vectorProvider.orEmpty()
        val hasVector = qv.isNotEmpty() && poolName.isNotEmpty()
        /**
         * 取一条仍然「对得上这版正文」的向量。
         *
         * 编辑正文后 embedText 与 embedSource() 就不再一致，此时旧向量指向的是**编辑前**的内容，
         * 拿去算余弦只会把不相干的条目排到前面。这里返回 null 让它退出向量路（关键词/实体路照旧）。
         * 老库条目 embedText 为空（早期版本没记），视作有效，不做过度惩罚。
         */
        fun freshVector(item: MemoryItem): MemoryVector? {
            val v = item.vector ?: return null
            if (!hasVector || v.provider != poolName || v.dim != qv.size) return null
            if (item.embedText.isNotEmpty() && item.embedText != item.embedSource()) return null
            return v
        }
        val hits = when {
            // 两路都没有：只剩关键词，直接截断（最常见的本地模式路径）。
            entityHits.isEmpty() && !hasVector -> keywordHits.take(limit)
            else -> {
                // 局部取一次：vector 是**另一个模块**的 public 属性，Kotlin 不做跨模块智能转换，
                // 写 `it.vector != null && it.vector.provider...` 会直接编译失败。
                val candidates = (keywordHits.map { it.item } + entityHits.map { it.item } +
                    pool.filter { item -> freshVector(item) != null }
                    ).distinctBy { it.id }
                MemoryStore.fuseRank(
                    keywordHits = keywordHits,
                    entityHits = entityHits,
                    candidates = candidates,
                    vectorScore = { item ->
                        val v = freshVector(item)
                        if (v == null) 0.0
                        else MemoryStore.cosine(v.vector, qv).coerceAtLeast(0.0)
                    },
                    limit = limit,
                )
            }
        }
        if (touchHits) {
            runCatching { touchHits(context, hits.map { it.item.id }) }
                .onFailure { LogStore.w("MEMORY", "记命中失败: " + it.message) }
        }
        return hits
    }

    /**
     * 生成给系统提示注入用的记忆索引文本。
     *
     * 只放「索引行」（id · 标题 · 标签 — 摘要），不放全文：注入的是 4000 字符级的预算，
     * 全文会把提示词吃光；模型需要细节时应改用 mind_search 取回全文（渐进披露）。
     */
    /** 注入索引里最多给「每日回忆」留几行（见 [indexForPrompt] 的排序说明）。 */
    private const val MAX_RECALL_LINES = 3

    fun indexForPrompt(context: Context, maxItems: Int = 24, maxChars: Int = 4000): String {
        val all0 = all(context)
        val items = all0.filter { it.enabled }
        // 记一行日志：这张表决定模型「知不知道」记忆，出问题时必须能从日志里一眼看出是
        // 「库是空的」还是「全被停用了」还是「根本没走到 provider」。
        LogStore.i("MEMORY", "生成记忆索引: 总 " + all0.size + " 条, 启用 " + items.size + " 条")
        if (items.isEmpty()) return ""
        // 排序必须**稳定且与"谁刚被访问"无关**：缓存按内容前缀匹配，索引行顺序一抖，
        // 整段记忆文本就变了，它之后的所有 token 都要重算。
        // 所以排序键固定为「置顶 > 更新时间倒序 > id」——最后一档 id 是为了在
        // updatedAt 相同（同一次批量导入）时也有确定顺序，而不是依赖底层列表顺序。
        //
        // 「每日回忆」条目单独排到最后、且最多占 [MAX_RECALL_LINES] 行：它是**流水**，
        // 每天新增 1~3 条，按 updatedAt 倒序会把常驻偏好（构建命令、代码约定）逐日挤出
        // 24 条 / 4000 字的名额。日记需要时应由模型用 mind_search 检索，不该常驻。
        // 但仍给它留出固定名额（普通条目最多用 maxItems - MAX_RECALL_LINES），
        // 否则偏好一多，最近几天的回忆对模型就是完全不可见的。
        val recallTagged = items.filter { it.tags.any { t -> t.contains("回忆") } }
        val ordinary = items.filter { it !in recallTagged }
        val sorted = ordinary.sortedWith(
            compareByDescending<MemoryItem> { it.pinned }
                .thenByDescending { it.updatedAt }
                .thenBy { it.id },
        )
        val sb = StringBuilder()
        var n = 0
        fun append(item: MemoryItem, budgetChars: Int): Boolean {
            if (n >= maxItems) return false
            val line = MemoryStore.indexLine(item)
            if (sb.length + line.length + 1 > budgetChars) return false
            sb.append(line).append('\n')
            n++
            return true
        }
        val normalBudget = (maxItems - MAX_RECALL_LINES).coerceAtLeast(1)
        // 普通条目不能把 4000 字预算吃满：回忆那 3 行排在**最后**（前缀稳定性要求
        // 变化最频繁的放末尾），若前面的条目把字符用光，append 会直接失败 ——
        // 「固定名额」就只剩名额、没有位置。给回忆预留一段字符预算。
        val recallCharReserve = 600
        // maxChars 很小时（单测会传小预算）不能让预留把普通条目挤成负数，至少留一半给它。
        val normalCharBudget = (maxChars - recallCharReserve).coerceAtLeast(maxChars / 2)
        var normalCount = 0
        for (item in sorted) {
            if (normalCount >= normalBudget) break
            if (!append(item, normalCharBudget)) break
            normalCount++
        }
        for (item in recallTagged.sortedByDescending { it.updatedAt }.take(MAX_RECALL_LINES)) {
            if (!append(item, maxChars)) break
        }
        val text = sb.toString().trimEnd()
        // 截断必须说出来。旧实现超出 maxItems / maxChars 直接 break，被截掉的条目对模型
        // **完全隐形**——它既不知道还有多少条，也就不会想到去 mind_search。库越大越像
        // 「记忆没生效」。这里补一行余量提示，让「看不见」变成「知道有、能查」。
        if (n < items.size) {
            LogStore.i("MEMORY", "记忆索引截断: 已列 " + n + " 条, 共 " + items.size + " 条")
            val note = "（索引已截断：以上 " + n + " 条，共 " + items.size +
                " 条。其余条目未列出，需要时用 mind_search 按内容检索。）"
            return if (text.isEmpty()) note else text + "\n" + note
        }
        return text
    }

    /** 统计信息（界面顶部的「N 条 · M 条已向量化」）。 */
    fun stats(context: Context): MemoryStats {
        val items = all(context)
        return MemoryStats(
            total = items.size,
            enabled = items.count { it.enabled },
            pinned = items.count { it.pinned },
            embedded = items.count { it.vector != null },
            bytes = runCatching { File(File(context.applicationContext.filesDir, DIR_NAME), FILE_NAME).length() }
                .getOrDefault(0L),
        )
    }

    /** 只用于测试 / 配置备份导入后强制重读。 */
    fun invalidate() {
        synchronized(lock) { repo = null }
    }

    private fun bump() {
        version++
        runCatching { onChanged?.invoke() }
            .onFailure { LogStore.w("MEMORY", "变更通知失败: " + it.message) }
    }
}

/** 记忆库统计。 */
data class MemoryStats(
    val total: Int,
    val enabled: Int,
    val pinned: Int,
    val embedded: Int,
    val bytes: Long,
)