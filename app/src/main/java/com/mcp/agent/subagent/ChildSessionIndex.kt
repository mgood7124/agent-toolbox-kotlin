package com.mcp.agent.subagent

import com.mcp.data.subagent.SubagentSessionStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 一个子会话在列表里的样子（照抄桌面端目录行：mode + 状态 + 标题 + 用量）。
 */
data class ChildSessionSummary(
    /** 子会话持久 id（= 文件名/日志 id）。 */
    val childId: String,
    /** 父会话 id；空 = 认不出来（不展示，免得挂到错的父会话下面）。 */
    val parentSessionId: String,
    /** 模型委派时自取的 label；空则回落 childId 前 8 位。 */
    val label: String,
    /** 后端名（spawn / fork …）。 */
    val provider: String,
    /** 是否可续接（描述符 mode=continuable）。 */
    val continuable: Boolean,
    /** 委派深度。 */
    val depth: Int,
    /** 最后修改时刻（列表排序用）。 */
    val updatedAt: Long,
    /** 最后一条 assistant 输出的首行（列表摘要；读不出来则空）。 */
    val lastOutput: String,
)

/**
 * 子会话目录的**只读索引**。
 *
 * 会话列表要显示「这个会话派出去过哪些子 Agent」，而子会话日志各自落在
 * @BT@files/subagent/<childId>.jsonl@BT@（与主会话完全不同的格式与目录）。
 *
 * 为什么只读首两行就够：header 行给血缘（父会话 / 深度 / 时间戳），
 * 第一条 descriptor 给身份（label / 后端 / 是否可续接）。
 * 全文冷读会把每个子会话的完整转录都解析一遍——列表滚动一次就是几百 KB 白读。
 */
object ChildSessionIndex {

    private var store: SubagentSessionStore? = null

    /**
     * 文件指纹 → 解析结果缓存。
     *
     * 为什么必须有它：会话列表每刷新一次，就要给**每个父会话**算一遍子 Agent 行，
     * 而每算一个父会话都要扫一遍 files/subagent 下的**全部**子会话日志
     * （[all] 把每份日志整文件读进内存再逐行解析）。父会话一多（实测 24 个），
     * 一次列表刷新就是几十次全量读盘 —— 而这一切都发生在主线程上，
     * 表现就是「抽屉划开即卡死」。
     *
     * 指纹取 (最后修改时间, 字节数)：子会话日志是**只追加**的，追加必然改长度，
     * 于是「内容变了」一定看得见，而没变的文件一次都不用读。
     */
    private data class Stamp(val mtime: Double, val length: Long)

    private val cache = ConcurrentHashMap<String, Pair<Stamp, ChildSessionSummary?>>()

    /** 实际读盘次数（测试用：断言「扫描次数不随父会话数量放大」）。 */
    private val fileReads = AtomicInteger(0)

    fun bind(s: SubagentSessionStore) {
        store = s
        // 换了存储就是换了文件：旧缓存一律作废。
        cache.clear()
    }

    /**
     * 一次扫描的产物：全量 + 按父分组 + 深度表。
     *
     * [byParent] 与 [depths] 都是这次扫描的结果 —— 调用方拿它服务**所有**父会话，
     * 不要再回头调 [all]（那会把扫描重做一遍）。
     */
    class Snapshot(
        val all: List<ChildSessionSummary>,
        val byParent: Map<String, List<ChildSessionSummary>>,
    ) {
        /** childId → 委派深度（列表行要显示「深度 N」）。 */
        val depths: Map<String, Int> = all.associate { it.childId to it.depth }
    }

    /**
     * 扫一次目录，产出快照。
     *
     * **一次扫描服务所有父会话** —— 此前是「每个父会话各扫一次」，
     * 父会话 N 个就扫 N 遍（每遍还扫两轮：[all] 一次 + [byParent] 一次）。
     */
    fun snapshot(): Snapshot {
        val s = store ?: return Snapshot(emptyList(), emptyMap())
        val ids = s.listSessionIds()
        val summaries = ArrayList<ChildSessionSummary>(ids.size)
        val live = HashSet<String>(ids)
        for (id in ids) {
            val stamp = Stamp(s.lastModified(id), s.length(id))
            val hit = cache[id]
            val summary = if (hit != null && hit.first == stamp) {
                hit.second
            } else {
                fileReads.incrementAndGet()
                val fresh = scan(s, id)
                cache[id] = stamp to fresh
                fresh
            }
            if (summary != null) summaries.add(summary)
        }
        // 目录里已删掉的子会话：缓存一并清掉（否则它下次还会被当成「存在」）。
        cache.keys.retainAll(live)
        val sorted = summaries.sortedByDescending { it.updatedAt }
        return Snapshot(sorted, sorted.groupBy { it.parentSessionId })
    }

    /** 全量索引（按最后修改时间倒序）。读失败的单条跳过，不影响其余。 */
    fun all(): List<ChildSessionSummary> = snapshot().all

    /** 某父会话下的子会话。 */
    fun byParent(parentSessionId: String): List<ChildSessionSummary> =
        snapshot().byParent[parentSessionId].orEmpty()

    /** 实际读盘次数（测试用）。 */
    internal fun fileReadCount(): Int = fileReads.get()

    /** 清缓存并把读盘计数归零（测试用）。 */
    internal fun resetForTest() {
        cache.clear()
        fileReads.set(0)
    }

    /**
     * 删掉一个子会话的整份记录。
     *
     * 目录项没有单独的一份索引文件——**日志本身就是全部事实**，删掉它等于删掉这个子 Agent。
     * 调用方必须先确认运行时里没有它（否则它还会往一个已删的文件里追加）。
     */
    fun delete(childId: String): Boolean = store?.deleteSession(childId) ?: false

    /** 某个子会话的原始事件行（供「查看」用；读不出来返回空列表）。 */
    fun rawEvents(childId: String): List<String> {
        val s = store ?: return emptyList()
        val raw = runCatching { s.readRaw(childId) }.getOrNull() ?: return emptyList()
        return raw.lines()
    }

    private fun scan(s: SubagentSessionStore, childId: String): ChildSessionSummary? = runCatching {
        // 流式读：旧实现 readRaw(childId) + lines() 把整份子会话转录读进内存，只为取
        // header / descriptor / 首条 user / 最后一条 assistant 的摘要。子会话日志会持续追加，
        // 轮询每次都会因 mtime/长度变化重新扫——大转录下是实打实的 GC/OOM 压力。
        val reader = s.openReader(childId) ?: return null
        reader.use { r ->
            val headerLine = r.readLine() ?: return null
            val header = Json.parseToJsonElement(headerLine).jsonObject
            val id = header["id"]?.asText().orEmpty().ifBlank { childId }
            val parent = header["parentSession"]?.asText().orEmpty()
            val depth = header["delegationDepth"]?.asText()?.toIntOrNull() ?: 1
            val created = header["createdAt"]?.asText()?.toLongOrNull() ?: 0L
            var lineCount = 1
            var sawDescriptor = false
            var sawUser = false
            var desc: JsonObject? = null
            var firstUser = ""
            var lastAssistant = ""
            while (true) {
                val line = r.readLine() ?: break
                lineCount++
                if (!sawDescriptor && line.contains("subagent/descriptor")) {
                    sawDescriptor = true
                    desc = runCatching {
                        Json.parseToJsonElement(line).jsonObject["data"]?.jsonObject
                    }.getOrNull()
                }
                if (!sawUser && line.contains("user/message")) {
                    sawUser = true
                    firstUser = parseUserLine(line)
                }
                if (line.contains("assistant/message")) {
                    // 与旧 lastAssistantLine 一致：取最后一条 assistant 事件（即便内容解析为空，
                    // 也覆盖前面的结果）。
                    lastAssistant = parseAssistantLine(line)
                }
            }
            if (lineCount < 2) return null
            ChildSessionSummary(
                childId = id,
                parentSessionId = parent,
                // 描述符 label 可能为空（老记录：模型只填了 description 那一档）。
                // 这里退到**首轮任务的首行**——那是它当时真被派去干的事，
                // 比 childId 前 8 位有信息量。绝不退到会话 id。
                label = desc?.get("label")?.asText()?.takeIf { it.isNotBlank() }
                    ?: firstUser.takeIf { it.isNotBlank() }
                    ?: "",
                provider = desc?.get("provider")?.asText().orEmpty(),
                continuable = desc?.get("mode")?.asText() == "continuable",
                depth = depth,
                updatedAt = s.lastModified(childId).toLong(),
                lastOutput = lastAssistant,
            )
        }
    }.getOrNull()

    private fun parseUserLine(line: String): String = runCatching {
        Json.parseToJsonElement(line).jsonObject
            .getValue("data").jsonObject
            .getValue("message").jsonObject
            .getValue("content").asText()
            .lineSequence().firstOrNull { it.isNotBlank() }?.take(60).orEmpty()
    }.getOrDefault("")

    private fun parseAssistantLine(line: String): String = runCatching {
        val text = Json.parseToJsonElement(line).jsonObject
            .getValue("data").jsonObject
            .getValue("message").jsonObject
            .getValue("content").asText()
        text.lineSequence().firstOrNull { it.isNotBlank() }?.take(80).orEmpty()
    }.getOrDefault("")

    private val Json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /**
     * 取标量文本；非标量/缺失一律空串。
     *
     * 不能用 @BT@.jsonPrimitive@BT@：它对 JsonObject/JsonArray 是**抛异常**而非返回 null，
     * 日志行里字段形状不可控，?. 链形同虚设（仓库的 sanity check 就盯着这一条）。
     */
    private fun JsonElement?.asText(): String = (this as? JsonPrimitive)?.content.orEmpty()
}
