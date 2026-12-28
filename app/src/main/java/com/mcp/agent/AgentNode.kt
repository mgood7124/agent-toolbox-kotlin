package com.mcp.agent

import com.mcp.agent.subagent.ChildSessionIndex

/**
 * 会话列表里一条子 Agent 节点的展示数据（视图模型）。
 *
 * 为什么它读**两个源**：
 * - [AgentChildCatalog]：持久的身份与历史（label / 任务摘要 / 完整结果 / 终态原因）；
 * - [AgentTaskRegistry]：运行中遥测（进度条、进度文案、轮数、耗时、token）。
 *
 * 此前只读台账，于是**跑完 60 秒就没了**——用户点开历史子 Agent 只看到一个空箭头。
 * 两个源各管一段：台账短命但有实时数据，目录长命但只有结算后的静态信息。
 *
 * 纯数据 + 纯函数（[of] / [rowsFor]），不碰 Android，便于单测；
 * 视图层（[com.mcp.Tabs.SessionAdapter]）只负责按它渲染。
 */
data class AgentNode(
    val taskId: Int,
    /**
     * 父会话 id——点进子 Agent 时要知道「回哪个会话的工具调用/待办上下文」。
     *
     * 此前节点不带它，导致 UI 只能就地展开只读文本、无法进入会话视角。
     */
    val parentSessionId: String,
    /**
     * 子会话的**持久 id**（新接缝）。
     *
     * 旧目录用 Int 台账键，新接缝用字符串会话 id——点进去要开的是后者，
     * 没有它就只能就地展开一段只读文本，进不去对话。
     */
    val childId: String = "",
    val title: String,
    /** 状态中文标签：运行中 / 已完成 / 失败 / 已取消 / 等待中 / 已跳过 / 结果被 token 上限截断 … */
    val statusLabel: String,
    /** 是否仍在跑（决定是否显示进度条与转圈）。 */
    val active: Boolean,
    /** 0-100；-1 表示无进度。 */
    val progress: Int,
    /** 第二行摘要：进度描述 / 轮数 / 工具调用 / 耗时 / token / 结果首行。 */
    val summary: String,
    /** 完整结果或错误（点开看；无内容时空串）。 */
    val detail: String,
) {

    companion object {

        /**
         * 单个子会话 → 一个展示节点。
         *
         * @param live 台账里对应的任务（还在跑时非空，提供实时进度）；已清空则为 null。
         * @param expandThreshold 详情超过这个长度就提示「点开看全文」——列表里直接铺开长结果
         *        会把整个会话列表撑爆，而子 Agent 的结果常有上万字。
         */
        fun of(
            d: ChildDescriptor,
            live: AgentTask? = null,
            expandThreshold: Int = 600,
        ): AgentNode {
            val active = d.running
            // 标题：任务摘要 > label > 「类型名 #id」。用户在列表里要认的是
            // 「委派Agent打印你好」，不是「测试Agent #12」。
            val title = d.taskText.lineSequence().firstOrNull { it.isNotBlank() }?.take(60)
                ?: d.label
            val statusText = if (active) {
                if (d.status == AgentTaskStatus.PENDING) "等待中" else "运行中"
            } else {
                stopReasonText(d.stopReason ?: AgentStopReason.ERROR)
            }
            // 实时遥测只有台账里有；台账清了就只剩目录里的静态摘要。
            val stats = live?.let {
                statsFooter(it.rounds, it.toolUseCount, it.durationMs, it.totalTokens).trim()
            }.orEmpty()
            val summary = listOfNotNull(
                live?.progressMessage?.takeIf { it.isNotBlank() },
                stats.ifEmpty { null },
                d.lastSummary.takeIf { it.isNotBlank() },
                d.taskText.lineSequence().firstOrNull { it.isNotBlank() }?.take(60),
            ).joinToString("、")
            val liveDetail = live?.error?.takeIf { it.isNotBlank() } ?: live?.result.orEmpty()
            val rawDetail = liveDetail.ifEmpty { d.fullResult }
            val detail = if (rawDetail.length > expandThreshold) {
                rawDetail.take(expandThreshold) +
                    "\n…[共 " + rawDetail.length + " 字符，完整内容请用 agent_status 查询]"
            } else rawDetail
            return AgentNode(
                taskId = d.taskId,
                parentSessionId = d.parentSessionId,
                title = title,
                statusLabel = statusText,
                active = active,
                progress = live?.progress ?: -1,
                summary = summary,
                detail = detail,
            )
        }

        /**
         * 某会话下的子 Agent 展示节点（按创建顺序），**含已结束的历史条目**。
         *
         * 会话没有子 Agent 时返回空列表——适配器据此决定**不显示展开箭头**，
         * 避免给每个会话都挂一个无用的三角。
         *
         * 目录提供全集（持久的），台账补实时遥测；台账里若有目录没登记的
         * （理论上不会：publish 先于执行发生）也一并补上，避免漏显。
         */
        /**
         * 某父会话下的子 Agent 行。
         *
         * @param index 子会话索引快照。**必须由调用方复用同一份**——
         *        每次调用都现取一份快照，等于把「扫全盘」又做了一遍（这正是抽屉卡顿的成因）。
         *        批量场景用 [rowsForAll]：它内部只扫一次。
         */
        fun rowsFor(
            sessionId: String,
            index: ChildSessionIndex.Snapshot = ChildSessionIndex.snapshot(),
        ): List<AgentNode> {
            if (sessionId.isBlank()) return emptyList()
            val seam = seamRows(sessionId, index)
            if (seam.isNotEmpty()) return seam
            val ordered = LinkedHashMap<Int, ChildDescriptor>()
            AgentChildCatalog.listByParent(sessionId).forEach { ordered[it.taskId] = it }
            // 目录未挂盘时（单测 / 未初始化 context）退回台账，功能不依赖落盘。
            AgentTaskRegistry.listByParent(sessionId).forEach { task ->
                if (!ordered.containsKey(task.id)) {
                    val name = task.displayName()
                    val fallback = ChildDescriptor(
                        taskId = task.id,
                        label = name,
                        agentName = name,
                        agentDisplayName = name,
                        parentSessionId = sessionId,
                        depth = task.depth,
                        createdAt = task.createdAt,
                    )
                    fallback.status = task.status
                    fallback.taskText = task.task
                    fallback.stopReason = AgentStopReason.fromStatus(task.status, task.error)
                    fallback.lastSummary = (task.result ?: task.error ?: "")
                        .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                    fallback.fullResult = task.result.orEmpty()
                    ordered[task.id] = fallback
                }
            }
            return ordered.values.map { d -> of(d, AgentTaskRegistry.get(d.taskId)) }
        }

        /**
         * 批量算多个父会话的子 Agent 行：**只扫一次**索引。
         *
         * 为什么需要它：会话列表刷新时要给列表里的**每一个**父会话算一遍子 Agent 行，
         * 而每一遍此前都要扫一遍 files/subagent 下的全部子会话日志（父会话 N 个 = N 遍，
         * 每遍还扫两轮）。日志动辄几 MB，N 一大就是几十 MB 的读盘 —— 而且全在主线程上。
         *
         * @return 父会话 id → 它的子 Agent 行（没有子 Agent 的父会话对应空列表）。
         */
        fun rowsForAll(sessionIds: List<String>): Map<String, List<AgentNode>> {
            val index = ChildSessionIndex.snapshot()   // 一次扫描，所有父会话共用
            val out = LinkedHashMap<String, List<AgentNode>>(sessionIds.size)
            for (sid in sessionIds) {
                // 空列表也要**如实写进去**：子 Agent 被删光时，旧缓存里那份非空的行
                // 必须被空列表替换掉，否则列表里会一直挂着已经删掉的子会话行。
                out[sid] = rowsFor(sid, index)
            }
            return out
        }

        /**
         * **新接缝**（子 Agent 编排接缝）下的子会话行。
         *
         * 为什么优先用它、而不是旧的 [AgentChildCatalog]：目录与台账都挂在旧委派工具上，
         * 工具面换过一轮之后它们就没人写了——列表里那棵树因此永远是空的，
         * 而子会话其实一直落在 files/subagent 里。
         *
         * 两个源各管一段：在册激活态给**实时**状态（运行中 / 已结束），
         * 落盘索引给**历史**（进程重启后仍在、已结束的也列得出来）。
         */
        private fun seamRows(sessionId: String, index: ChildSessionIndex.Snapshot): List<AgentNode> {
            val rows = ArrayList<AgentNode>()
            val seen = HashSet<String>()
            // 1) 在册的（活的）：状态实时。
            // 快照由调用方复用同一份（rowsForAll 只扫一次全盘），这里不再 index.all() 二次扫描。
            com.mcp.composition.SubagentRegistry.runtimeOrNull()?.listResident()
                ?.filter { it.parentSessionId == sessionId }
                ?.forEach { a ->
                    seen.add(a.childId)
                    rows.add(
                        AgentNode(
                            taskId = a.childId.hashCode() and 0x7FFFFFFF,
                            parentSessionId = sessionId,
                            childId = a.childId,
                            title = a.label.ifBlank { a.childId.take(8) },
                            statusLabel = if (a.isClosing()) "已结束" else "运行中",
                            active = !a.isClosing(),
                            progress = -1,
                            // 摘要只放「用户看不出、又会影响读法」的信息。
                            // provider（spawn / fork / in-process…）与「深度 n」都属实现细节：
                            // 前者只是子会话被哪种方式拉起，后者在这份列表里几乎恒为 1 ——
                            // 每行都挂一遍，除了占地方就只让人以为漏看了什么。
                            // 真需要这些事实时，agent_status 会原样给出。
                            summary = "",
                            detail = "",
                        )
                    )
                }
            // 2) 落盘的（历史）：新接缝接手的子会话都在这儿。
            index.byParent[sessionId].orEmpty()
                .filter { seen.add(it.childId) }
                .forEach { s ->
                    rows.add(
                        AgentNode(
                            taskId = s.childId.hashCode() and 0x7FFFFFFF,
                            parentSessionId = sessionId,
                            childId = s.childId,
                            title = s.label.ifBlank { s.childId.take(8) },
                            // 徽章只说「已结束」。可续聊是**能力**不是状态：
                            // 每个结算过的子会话都能 send_message 冷恢复拉起来，
                            // 所以「可续聊」写在这里等于每行都多一句一样的话，看久了只会被忽略。
                            // 能不能续由 send_message 自己回答（不可续时它会给出明确原因）。
                            statusLabel = "已结束",
                            active = false,
                            progress = -1,
                            // 历史行同样只留「它的结果是什么」：provider 与深度是实现细节，
                            // 在列表里每行都一样的字段等于噪声。
                            summary = s.lastOutput.takeIf { it.isNotBlank() }.orEmpty(),
                            detail = s.lastOutput,
                        )
                    )
                }
            return rows
        }
    }
}