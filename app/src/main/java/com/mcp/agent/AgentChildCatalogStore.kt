package com.mcp.agent
    
    import com.mcp.data.replaceFileAtomically
    import java.io.File
    import org.json.JSONArray
    import org.json.JSONObject
    
    /**
     * 子会话目录的**持久化**（对齐 harness 的 catalog 会话事件流，catalog.ts:33-35）。
     *
     * 为什么不落盘：内存目录一进程死就空，于是 continuable 彻底不可用——
     * 子 Agent 的子会话 id 随目录一起消失，[AgentOrchestrator.sendMessageToChild] 只能报
     * 「没有可复用的子会话」。harness 侧子会话目录是**带版本号的会话事件**，
     * 冷恢复（cold resume）后仍可枚举，这是它 continuable 能工作的前提。
     *
     * 口径对齐 harness：
     * - `version`：结构版本，未来改字段时旧数据整体降级为 `unknown`，而不是解析出半截字段；
     * - `mode`：one-shot / continuable / unknown——unknown 表示**知道它存在但接不上**
     *   （保留可发现性，不授予执行能力，见 [AgentChildCatalog]）；
     * - `label`：随 descriptor 一起持久化，枚举时无需回放父会话的工具结果。
     *
     * 落盘时机：每次变更**立即写**整份小文件。目录上限 [AgentChildCatalog.MAX_CHILDREN]
     * 量级很小，全量重写比维护增量日志简单得多，也不会出现「日志写了状态没落」的半截态。
     */
    object AgentChildCatalogStore {
    
        /**
         * 目录结构版本。字段语义变化时 +1，旧版本数据一律降级 unknown。
         *
         * v2：新增 taskText（任务摘要）与 fullResult（完整结果）——
         * 会话列表要展示**历史**子 Agent（台账只留 60s，只有目录是持久的），
         * 而身份与产出必须随目录一起落盘，否则历史只剩一个标题、点开是空的。
         */
        const val VERSION = 3

        /** 落盘的单条完整结果上限：超过截断。目录是给人回看的，不是归档。 */
        const val MAX_FULL_RESULT = 8_000
    
        private const val FILE_NAME = "agent_children.json"
        private const val MAX_PERSISTED = 200
    
        private val lock = Any()
    
        /** 目录快照（纯数据，可直接序列化）。 */
        data class Snapshot(
            val version: Int,
            val entries: List<Entry>,
        ) {
            data class Entry(
                val taskId: Int,
                val label: String,
                val agentName: String,
                val agentDisplayName: String,
                val parentSessionId: String,
                val depth: Int,
                val createdAt: Long,
                val subSessionId: String?,
                val status: String,
                val stopReason: String?,
                val lastSummary: String,
                val mode: String,
                val settledAt: Long,
                /** 任务原文摘要（列表里当标题用，比「类型名 #id」有意义得多）。 */
                /** 标题来源（user/model）：用户改过的名字不被任何自动改名覆盖。 */
                val labelSource: String,
                val taskText: String,
                /** 完整结果（点开详情看；超上限截断）。 */
                val fullResult: String,
                /**
                 * 失败现场（最后几次工具调用）。
                 *
                 * 必须随目录一起落盘：台账（AgentTask）结算后 60 秒就清，
                 * 而“它当初为什么失败”是事后调查才用得上的信息。只放内存等于没留。
                 */
                val failureTrace: String,
            )
        }
    
        private fun file(dir: File): File = File(dir, FILE_NAME)
    
        /**
         * 读回目录。读不到 / 解析失败 / 版本不认识，**一律返回空目录而非抛异常**——
         * 目录是辅助信息，它坏了不该让应用起不来（harness 同理：降级为 unknown 保留可发现性）。
         */
        fun load(dir: File): List<Snapshot.Entry> {
            val f = file(dir)
            if (!f.exists()) return emptyList()
            return try {
                val root = JSONObject(f.readText())
                val version = root.optInt("version", 0)
                if (version != VERSION) return emptyList()
                val arr = root.optJSONArray("entries") ?: return emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val mode = o.optString("mode", "unknown")
                        add(
                            Snapshot.Entry(
                                taskId = o.optInt("taskId"),
                                label = o.optString("label"),
                                agentName = o.optString("agentName"),
                                agentDisplayName = o.optString("agentDisplayName"),
                                parentSessionId = o.optString("parentSessionId"),
                                depth = o.optInt("depth"),
                                createdAt = o.optLong("createdAt"),
                                subSessionId = o.optString("subSessionId").takeIf { it.isNotBlank() },
                                status = o.optString("status", AgentTaskStatus.DONE.name),
                                stopReason = o.optString("stopReason").takeIf { it.isNotBlank() },
                                lastSummary = o.optString("lastSummary"),
                                mode = mode,
                                settledAt = o.optLong("settledAt"),
                                labelSource = o.optString("labelSource", "model"),
                                taskText = o.optString("taskText"),
                                fullResult = o.optString("fullResult"),
                                failureTrace = o.optString("failureTrace"),
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                com.mcp.LogStore.w("AGENT", "子会话目录读取失败（按空目录处理）: ${e.message}")
                emptyList()
            }
        }
    
        /** 原子写：先写临时文件再 rename，避免进程被杀时留下半截 JSON。 */
        fun save(dir: File, entries: List<Snapshot.Entry>) {
            try {
                if (!dir.exists()) dir.mkdirs()
                val trimmed = entries.sortedByDescending { it.createdAt }.take(MAX_PERSISTED)
                val arr = JSONArray()
                trimmed.forEach { e ->
                    arr.put(
                        JSONObject().apply {
                            put("taskId", e.taskId)
                            put("label", e.label)
                            put("agentName", e.agentName)
                            put("agentDisplayName", e.agentDisplayName)
                            put("parentSessionId", e.parentSessionId)
                            put("depth", e.depth)
                            put("createdAt", e.createdAt)
                            put("subSessionId", e.subSessionId ?: "")
                            put("status", e.status)
                            put("stopReason", e.stopReason ?: "")
                            put("lastSummary", e.lastSummary)
                            put("mode", e.mode)
                            put("settledAt", e.settledAt)
                            put("labelSource", e.labelSource)
                            put("taskText", e.taskText)
                            put("fullResult", e.fullResult)
                            put("failureTrace", e.failureTrace)
                        },
                    )
                }
                val root = JSONObject().apply {
                    put("version", VERSION)
                    put("entries", arr)
                }
                val target = file(dir)
                // tmp 名带唯一成分：多个子 Agent 并发结算会同时重写这一份目录文件，
                // 固定名会让它们互相截断对方正在写的临时文件（截断者内容更短时，
                // 先完成 rename 的那个就把半截 JSON 盖上主文件，整份目录读不出来）。
                val tmp = File(dir, "$FILE_NAME.${System.nanoTime()}.tmp")
                tmp.writeText(root.toString())
                if (!replaceFileAtomically(tmp, target)) {
                    // 替换失败（目标被占用等）时退化成覆盖写，宁可牺牲原子性也不丢这次改动。
                    target.writeText(root.toString())
                    tmp.delete()
                }
            } catch (e: Exception) {
                // 落盘失败只记日志：目录丢了不该让子 Agent 的结果交付跟着失败。
                com.mcp.LogStore.w("AGENT", "子会话目录落盘失败（已忽略）: ${e.message}")
            }
        }
    }
    