package com.mcp

import android.content.Context
import com.mcp.core.memory.MemoryItem
import com.mcp.core.memory.MemoryStore
import com.mcp.memory.MemoryEmbedding
import com.mcp.memory.MemoryHub
import com.mcp.memory.MemoryPrefs
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/**
 * LLM 可调用的记忆库工具组（mind_*）。
 *
 * 命名用 `mind_` 而不是 `memory_`：`memory_*` 在检索类工具里常被理解成「内存/进程内存」，
 * 而这里管的是**跨会话长期记忆**。前缀同时决定分组（见 ToolGroups：mind_ → memory 组），
 * 改前缀必须同步改那条规则，否则工具会掉进「其它」组。
 *
 * 三条设计约束：
 *  1. **写入永远先落文本**，向量化是尽力而为的第二步（嵌入服务挂了也要记得住）；
 *  2. **检索默认混合召回**（BM25 + 向量 RRF 融合），嵌入不可用时自动退回纯关键词，不报错；
 *  3. **返回紧凑**：给模型的回执只带 id / 标题 / 摘要，全文要另取（mind_get）——
 *     记忆库一旦上百条，把全文塞进工具结果等于每轮都烧掉几万 token。
 */

/** 记忆库总开关关闭时的统一回执：说清楚为什么没执行、去哪儿打开。 */
private fun memoryDisabledJson(): String =
    errJsonFor("memory_disabled", "记忆库已关闭（工具页 / 记忆页顶部的开关）。打开后模型才能读写长期记忆。")

/** 把错误包成单字段 JSON（转义引号与换行，避免破坏工具结果的 JSON 形状）。 */
private fun errJsonFor(code: String, message: String): String {
    val o = JSONObject()
    o.put("error", message)
    o.put("code", code)
    return o.toString()
}

/** 从参数里取字符串数组（兼容字符串数组与逗号分隔字符串两种写法）。 */
private fun argsStringList(args: kotlinx.serialization.json.JsonObject, key: String): List<String> {
    val el = args[key] ?: return emptyList()
    return runCatching {
        el.jsonArray.mapNotNull { it.jsonPrimitive.content }
    }.getOrElse {
        runCatching { el.jsonPrimitive.content.split(',') }.getOrDefault(emptyList())
    }.map { it.trim() }.filter { it.isNotEmpty() }
}

/**
 * 归一化工具回执里的记忆 id。
 *
 * 索引行给置顶条目加了「★」前缀（`★m_xxx · 标题`），模型照抄时会把星号一起带回来。
 * 查询前统一剥掉，比在错误信息里解释「请去掉星号」更省一轮往返。
 */
private fun normalizeMemoryId(raw: String): String = raw.trim().trimStart('★').trim()

/** 记忆条目 → 给模型看的紧凑 JSON。 */
private fun itemToJson(item: MemoryItem, withContent: Boolean): JSONObject {
    val o = JSONObject()
    o.put("id", item.id)
    o.put("title", item.title)
    if (withContent) o.put("content", item.content) else o.put("summary", item.summary(160))
    o.put("tags", JSONArray(item.tags))
    o.put("tier", item.tier)
    o.put("pinned", item.pinned)
    o.put("enabled", item.enabled)
    o.put("updated_at", item.updatedAt)
    o.put("hits", item.hitCount)
    o.put("has_vector", item.vector != null)
    return o
}

/** 列表 + 检索共用的工具：把命中结果渲染成 {count, items:[...]}。 */
private fun hitsJson(hits: List<com.mcp.core.memory.MemoryHit>, withContent: Boolean): String {
    val arr = JSONArray()
    for (h in hits) {
        val o = itemToJson(h.item, withContent)
        o.put("keyword_score", Math.round(h.keywordScore * 1000.0) / 1000.0)
        o.put("vector_score", Math.round(h.vectorScore * 1000.0) / 1000.0)
        arr.put(o)
    }
    val root = JSONObject()
    root.put("count", arr.length())
    root.put("items", arr)
    return root.toString()
}

/**
 * mind_save：写入/更新一条长期记忆。
 *
 * 何时该写：用户给出**跨会话仍然成立**的偏好、事实、约束（「以后都用中文回答」「这台机器的 Gradle 缓存
 * 在 /data/local/tmp/gradle」）。一次性的上下文不要写 —— 它属于会话历史，不属于记忆。
 *
 * 更新语义：带 `id` 就是更新（只改传入的字段），不带才是新建。为什么必须有这条路：
 * 提示词要求「同主题更新原条目」，但早期只能按「标题 + 正文完全一致」去重 —— 正文一改
 * 就是新条目，同一主题越记越碎，模型照着规范做也做不到。id 从索引行 / mind_search /
 * mind_list 的返回里取，与 [com.mcp.memory.MemoryHub.update] 的局部更新语义一致。
 */
fun mindSave(context: Context): ToolDef = tool("mind_save") {
    description = "写入或更新一条**跨会话仍然成立**的信息（用户偏好 / 项目事实 / 踩过的坑）。" +
        "**更新已有条目时传 id**（从索引行 / mind_search / mind_list 取），只改传入的字段；" +
        "不传 id 则新建，此时 title 与 content 必填。" +
        "写文本与向量化是两步：向量化失败也照样记得住，只是暂时只能靠关键词检索。";
    string("id") {
        description = "要更新的记忆 id（形如 m_xxx）；省略表示新建。更新时只改传入的字段";
        required = false;
    }
    string("title") {
        description = "一句话标题，检索时权重最高，写具体（「构建命令」优于「一些笔记」）。新建必填，更新时可省略";
        required = false;
        maxLength = 80;
    }
    string("content") {
        description = "正文。可以是 Markdown；写清前因后果，未来只有它自己能被读到。新建必填，更新时可省略";
        required = false;
        multiLine = true;
    }
    // 注意：非 OBJECT 的 array 不会执行后面的 block —— required / description 必须写在参数里
    // （同 TeamTaskTools 的 blocked_by）。写成 block 里会让 tags 变成「必填且无说明」，
    // 模型首次调用不带 tags 就被参数校验拒掉（mind_search 每次首调失败的根因）。
    array(
        "tags", com.mcp.toolbox.ParamType.STRING, required = false,
        description = "标签（可选），检索时可当过滤条件，如 [\"构建\",\"gradle\"]",
    )
    string("tier") {
        description = "重要度分级：episode（关键经历，排序权重 1.5）/ fact（默认，事实 1.0）/ note（琐记 0.5）";
        required = false;
        enumValues = MemoryItem.TIERS;
    }
    boolean("embed") {
        description = "是否立刻向量化（默认 true）。向量化失败不影响落库";
        required = false;
    }
    handler { args ->
        if (!MemoryPrefs.isEnabled(context)) return@handler memoryDisabledJson()
        withContext(Dispatchers.IO) {
            try {
                val id = normalizeMemoryId(args["id"]?.jsonPrimitive?.content.orEmpty())
                val titleArg = args["title"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                val contentArg = args["content"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                // 传了 tags（哪怕空数组）就替换标签；没传则保持原样 —— 「省略」与「清空」是两回事。
                val tagsArg = if (args.containsKey("tags")) argsStringList(args, "tags") else null
                val tierArg = args["tier"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                val wantEmbed = args["embed"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true

                if (id.isNotEmpty()) {
                    if (titleArg == null && contentArg == null && tagsArg == null && tierArg == null) {
                        return@withContext errJsonFor(
                            "invalid_args",
                            "更新记忆至少要传 title / content / tags / tier 之一；不传 id 才是新建。",
                        )
                    }
                    var textChanged = false
                    val updated = MemoryHub.update(context, id) { prev ->
                        val merged = prev.copy(
                            title = titleArg ?: prev.title,
                            content = contentArg ?: prev.content,
                            tags = tagsArg?.let { MemoryStore.normalizeTags(it) } ?: prev.tags,
                            tier = tierArg?.let { MemoryItem.normalizeTier(it) } ?: prev.tier,
                        )
                        textChanged = merged.title != prev.title || merged.content != prev.content
                        // 正文变了但这次不重算向量：主动清掉旧向量，别让 has_vector 显示成「有向量」。
                        // 检索侧本来就会跳过过期向量（embedText 不一致），这里只是让状态如实。
                        if (!wantEmbed && textChanged) merged.copy(vector = null, embedText = "") else merged
                    } ?: return@withContext errJsonFor(
                        "not_found",
                        "没有这条记忆：" + id + "（用 mind_search / mind_list 找准确 id；不传 id 才是新建）",
                    )
                    var embedError: String? = null
                    val needsEmbed = textChanged || updated.vector == null || updated.embedText != updated.embedSource()
                    if (wantEmbed && needsEmbed) {
                        val res = MemoryEmbedding.embedItem(context, updated)
                        if (res is MemoryEmbedding.Result.Err) embedError = res.message
                    }
                    val o = itemToJson(MemoryHub.find(context, updated.id) ?: updated, withContent = false)
                    o.put("ok", true)
                    o.put("created", false)
                    o.put("updated", true)
                    if (embedError != null) {
                        o.put("vector_warning", "已更新，但向量化失败（暂时只能关键词检索）：" + embedError)
                    }
                    return@withContext o.toString()
                }

                val title = titleArg ?: return@withContext errJsonFor("invalid_args", "新建记忆必须传 title。")
                val content = contentArg ?: return@withContext errJsonFor("invalid_args", "新建记忆必须传 content。")
                val tags = tagsArg ?: emptyList()
                val tier = tierArg ?: MemoryItem.TIER_FACT
                val (item, created) = MemoryHub.save(
                    context, title, content, tags,
                    source = MemoryItem.SOURCE_TOOL,
                    tier = tier,
                )
                var embedError: String? = null
                if (wantEmbed) {
                    val res = MemoryEmbedding.embedItem(context, item)
                    if (res is MemoryEmbedding.Result.Err) embedError = res.message
                }
                val o = itemToJson(MemoryHub.find(context, item.id) ?: item, withContent = false)
                o.put("ok", true)
                o.put("created", created)
                if (embedError != null) {
                    o.put("vector_warning", "已保存，但向量化失败（暂时只能关键词检索）：" + embedError)
                }
                o.toString()
            } catch (e: Exception) {
                errJsonFor("save_failed", "写入记忆失败：" + (e.message ?: e.toString()));
            }
        }
    }
}

/** mind_search：混合检索（BM25 + 向量 RRF）。嵌入不可用时静默降级为纯关键词。 */
fun mindSearch(context: Context): ToolDef = tool("mind_search") {
    description = "检索长期记忆库，返回最相关的若干条（默认只给摘要，需要全文用 mind_get）。" +
        "检索是关键词 + 向量的混合召回；向量不可用时会自动只用关键词，不报错。";
    string("query") { description = "检索内容，用自然语言描述你要找什么" }
    integer("limit") {
        description = "返回条数，默认 5，最多 20";
        required = false;
    }
    // 同 mind_save：STRING 数组的 required / description 必须作为 array() 参数传，
    // 写在 block 里不会生效（会被当成必填且丢掉说明）。
    array(
        "tags", com.mcp.toolbox.ParamType.STRING, required = false,
        description = "按标签过滤（可选，要求全部命中）",
    )
    boolean("with_content") {
        description = "是否连全文一起返回（默认 false，只给摘要）";
        required = false;
    }
    handler { args ->
        if (!MemoryPrefs.isEnabled(context)) return@handler memoryDisabledJson()
        withContext(Dispatchers.IO) {
            try {
                val query = args.requireStr("query", "mind_search")
                val limit = (args["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5).coerceIn(1, 20)
                val tags = argsStringList(args, "tags");
                val withContent = args["with_content"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                // 查询向量尽力而为：拿不到就退化成纯 BM25，绝不因为嵌入挂了让检索失败。
                // 连「它实际属于哪个池」一起取回：降级时池名会变（neural → hash），
                // 用配置值去猜会让库里整批向量对不上而被全部跳过。
                val q = if (MemoryPrefs.isConfigured(context)) {
                    MemoryEmbedding.embedQueryWithProvider(context, query)
                } else null
                val hits = MemoryHub.search(
                    context, query, limit = limit, tags = tags,
                    queryVector = q?.first,
                    vectorProvider = q?.second,
                    touchHits = true,
                )
                if (hits.isEmpty()) {
                    val root = JSONObject()
                    root.put("count", 0)
                    root.put("items", JSONArray())
                    root.put("hint", "没有匹配的记忆。要么确实没记过，要么换个更贴近原文的说法。")
                    return@withContext root.toString()
                }
                hitsJson(hits, withContent)
            } catch (e: Exception) {
                errJsonFor("search_failed", "检索记忆失败：" + (e.message ?: e.toString()));
            }
        }
    }
}

/** mind_list：按更新时间列最近条目（不带查询）。 */
fun mindList(context: Context): ToolDef = tool("mind_list") {
    description = "按更新时间倒序列出记忆条目（默认只给摘要），用于浏览记忆库里都有什么。";
    integer("limit") {
        description = "返回条数，默认 20，最多 100";
        required = false;
    }
    string("tag") {
        description = "只列带某个标签的条目（可选）";
        required = false;
    }
    boolean("include_disabled") {
        description = "是否包含被停用的条目，默认 false";
        required = false;
    }
    handler { args ->
        if (!MemoryPrefs.isEnabled(context)) return@handler memoryDisabledJson()
        withContext(Dispatchers.IO) {
            try {
                val limit = (args["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 20).coerceIn(1, 100)
                val tag = args["tag"]?.jsonPrimitive?.content?.trim().orEmpty()
                val includeDisabled = args["include_disabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                val items = MemoryHub.all(context)
                    .filter { includeDisabled || it.enabled }
                    .filter { tag.isEmpty() || it.tags.contains(tag) }
                    .sortedByDescending { it.updatedAt }
                    .take(limit)
                val arr = JSONArray()
                for (it2 in items) arr.put(itemToJson(it2, withContent = false))
                val root = JSONObject()
                root.put("count", arr.length())
                root.put("total", MemoryHub.all(context).size)
                root.put("items", arr)
                root.toString()
            } catch (e: Exception) {
                errJsonFor("list_failed", "列出记忆失败：" + (e.message ?: e.toString()));
            }
        }
    }
}

/** mind_get：按 id 取全文。 */
fun mindGet(context: Context): ToolDef = tool("mind_get") {
    description = "按 id 读取一条记忆的完整内容。id 从 mind_search / mind_list 的返回里取。";
    string("id") { description = "记忆 id，形如 m_xxx"; }
    handler { args ->
        if (!MemoryPrefs.isEnabled(context)) return@handler memoryDisabledJson()
        withContext(Dispatchers.IO) {
            val id = normalizeMemoryId(args.requireStr("id", "mind_get"))
            val item = MemoryHub.find(context, id)
                ?: return@withContext errJsonFor("not_found", "没有这条记忆：" + id + "（用 mind_search 找准确 id）")
            itemToJson(item, withContent = true).toString()
        }
    }
}

/** mind_forget：删除或停用一条记忆。 */
fun mindForget(context: Context): ToolDef = tool("mind_forget") {
    description = "删除一条记忆；或先停用（disable=true）保留内容但不再参与检索。" +
        "记错了就删，暂时不想用就停用 —— 停用比删除更容易反悔。";
    string("id") { description = "记忆 id" }
    boolean("disable") {
        description = "true = 只停用不删除（默认 false，即真的删除）";
        required = false;
    }
    handler { args ->
        if (!MemoryPrefs.isEnabled(context)) return@handler memoryDisabledJson()
        withContext(Dispatchers.IO) {
            val id = normalizeMemoryId(args.requireStr("id", "mind_forget"))
            val disable = args["disable"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            val root = JSONObject()
            if (disable) {
                val updated = MemoryHub.update(context, id) { it.copy(enabled = false) }
                if (updated == null) return@withContext errJsonFor("not_found", "没有这条记忆：" + id)
                root.put("ok", true)
                root.put("disabled", true)
                root.put("id", id)
            } else {
                val ok = MemoryHub.delete(context, id)
                if (!ok) return@withContext errJsonFor("not_found", "没有这条记忆：" + id)
                root.put("ok", true)
                root.put("deleted", true)
                root.put("id", id)
            }
            root.toString()
        }
    }
}

/**
 * mind_stats：记忆库概览 + 向量配置状态。
 *
 * 单独做成工具而不是塞进 mind_list：模型需要知道「我到底有没有向量能力」来决定
 * 是搜语义还是搜关键词，这个判断与列表内容无关。
 */
fun mindStats(context: Context): ToolDef = tool("mind_stats") {
    description = "记忆库概览：条目数、已向量化条数、向量由本地还是本机网关计算、向量是否过期。" +
        "（向量默认在设备本地计算，不需要联网，也不依赖任何第三方服务。）";
    handler {
        withContext(Dispatchers.IO) {
            val stats = MemoryHub.stats(context)
            // 报「实际池」而不是「配置池」：neural 模式模型没就绪时 embed() 会降级成 hash，
            // 旧实现报 neural 会让模型以为库里有语义向量，实际一条都用不上。
            val provider = MemoryPrefs.activeProvider(context)
            val last = MemoryPrefs.lastProvider(context)
            val o = JSONObject()
            o.put("enabled", MemoryPrefs.isEnabled(context))
            o.put("total", stats.total)
            o.put("enabled_items", stats.enabled)
            o.put("pinned", stats.pinned)
            o.put("embedded", stats.embedded)
            o.put("bytes", stats.bytes)
            o.put("inject_into_prompt", MemoryPrefs.shouldInject(context))
            o.put("embedding_model", MemoryPrefs.model(context))
            // 后端与端点分开报：本地模式下根本没有端点，写 null 会让模型误以为「没配好」。
            o.put("embedding_backend", MemoryPrefs.backend(context))
            o.put(
                "embedding_endpoint",
                if (!MemoryPrefs.isRemote(context)) "local"
                else MemoryPrefs.resolveEndpoint(context) ?: JSONObject.NULL,
            )
            o.put("embedding_configured", MemoryPrefs.isConfigured(context))
            o.put("vector_pool", provider)
            o.put("vector_stale", last.isNotBlank() && last != provider)
            o.toString()
        }
    }
}

/** 记忆工具组（目录注册用）。 */
fun memoryTools(context: Context): List<ToolDef> = listOf(
    mindSave(context),
    mindSearch(context),
    mindList(context),
    mindGet(context),
    mindForget(context),
    mindStats(context),
)