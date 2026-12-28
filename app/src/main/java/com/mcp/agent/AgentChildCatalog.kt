package com.mcp.agent

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 子会话身份模式（对齐 harness descriptor 的 mode，descriptor.ts:55）。
 *
 * 三态与 harness 一致：
 * - ONE_SHOT：一次性委派，跑完即止；
 * - CONTINUABLE：可续聊（harness 有 continuable 子会话 + send_message 续接）；
 * - UNKNOWN：知道它存在，但当前运行时接不上（后端变了、子会话被清理、
 *   目录数据来自上一次进程）。仍然列得出来，但不授予续聊能力——
 *   可发现性保留、执行能力不授予，这正是 harness 降级到 mode='unknown' 的理由。
 */
enum class ChildMode(val wire: String) {
    ONE_SHOT("one-shot"),
    CONTINUABLE("continuable"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun of(wire: String?): ChildMode = when (wire) {
            "one-shot" -> ONE_SHOT
            "continuable" -> CONTINUABLE
            else -> UNKNOWN
        }
    }
}

/**
 * 子会话标题的来源（对齐主会话的 [com.mcp.core.chat.TitleSource]）。
 *
 * 为什么要区分：主会话靠它决定「AI 自动命名能不能覆盖用户改过的名字」。
 * 子 Agent 同样的坑——用户把「测试Agent #7」改成「登录流程回归」之后，
 * 任何自动改名都得让路，否则用户改的名字会被悄悄冲掉。
 *
 * 注意：用户明确说了**不需要 AI 命名**，所以本项目只有 USER / MODEL 两种，
 * 没有任何自动命名入口会写这个字段；保留它是为了将来真要做时不必改数据结构。
 */
enum class ChildLabelSource(val wire: String) {
    /** 模型在委派时自取的 label。 */
    MODEL("model"),

    /** 用户手动改的——不可被自动改名覆盖。 */
    USER("user"),
}

/**
 * 一个子会话的身份与终态（对齐 harness 的 published-children catalog）。
 *
 * 为什么要它：AgentTaskRegistry 的任务终态只保留 60 秒，之后连结果都查不到；
 * 而模型需要「我起过哪些子 Agent、它们叫什么、还活着吗」这个视图长期有效，
 * 还要能对已结束的那个继续说话（continuable）。所以身份与台账分开存，
 * 并且独立落盘（AgentChildCatalogStore）——进程重启后目录仍在，continuable 才成立。
 */
data class ChildDescriptor(
    val taskId: Int,
    /** 可变：用户可改名（[AgentChildCatalog.rename]）。 */
    @Volatile var label: String,
    /** 标题来源；用户改过之后为 [ChildLabelSource.USER]。 */
    @Volatile var labelSource: ChildLabelSource = ChildLabelSource.MODEL,
    val agentName: String,
    val agentDisplayName: String,
    val parentSessionId: String,
    val depth: Int,
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** 子会话 id（DeepSeek 服务端会话态）；续聊靠它复用上下文。 */
    @Volatile var subSessionId: String? = null

    /** 最新状态（与 AgentTaskStatus 同口径）。 */
    @Volatile var status: AgentTaskStatus = AgentTaskStatus.PENDING

    /** 终态原因（对齐 harness SubagentStopReasonMap）；未结算时为 null。 */
    @Volatile var stopReason: AgentStopReason? = null

    /** 终态首行摘要，供 list_agents 一眼看出「它到底干了什么」。 */
    @Volatile var lastSummary: String = ""

    /**
     * 任务摘要——会话列表里当标题用。
     *
     * 为什么不用 label 兜底：label 不填时是「测试Agent #12」这种机器名，
     * 用户在列表里看到的是一串编号，而不是「委派Agent打印你好」。
     */
    @Volatile var taskText: String = ""

    /**
     * 完整结果（点开详情用）。
     *
     * 台账 60s 就清，历史详情只能靠这里；不落盘的话列表里点开历史子 Agent 是空的。
     */
    @Volatile var fullResult: String = ""

    /**
     * **失败现场**：最后几次工具调用的名字/入参/结果摘要。
     *
     * 只失败时写。存在的理由：只有一个 stopReason 标签时，
     * 主控知道「网络断了」却不知道它在哪一步断的、已经干了什么。
     * 有了现场，下一步该重试、该换法、该人工接手，能直接判断。
     */
    @Volatile var failureTrace: String = ""

    @Volatile var mode: ChildMode = ChildMode.ONE_SHOT

    @Volatile var settledAt: Long = 0L

    /**
     * running = 正在干活；inactive = 现在没在干活。
     *
     * 二值口径对齐 harness（tool-subagent-control/list-agents.ts）：
     * 模型真正需要的问题只有「它还在跑吗」，终态细节另有 agent_status 与完成通知。
     */
    val running: Boolean
        get() = status == AgentTaskStatus.PENDING || status == AgentTaskStatus.RUNNING

    /** 是否允许 send_message 续聊。 */
    val continuable: Boolean
        get() = mode == ChildMode.CONTINUABLE && !subSessionId.isNullOrBlank()
}

/**
 * 进程级子会话目录：按父会话分区，供 list_agents / send_message 查询，并落盘。
 *
 * 生命周期：restore 在应用启动时把落盘数据读回（冷恢复）；每次 publish / markSettled
 * 都立即落盘；读回的数据一律标 UNKNOWN（上一进程的子会话未必还能接上）。
 */
object AgentChildCatalog {

    /** 目录上限：超出后按创建时间淘汰最老的（目录是给人看的历史，不是台账）。 */
    const val MAX_CHILDREN = 200

    private val children = ConcurrentHashMap<Int, ChildDescriptor>()

    /** 落盘目录；null = 不落盘（单测或未初始化 context）。 */
    @Volatile
    private var persistDir: File? = null

    /** 登记一次委派，返回登记好的描述符。 */
    fun publish(
        taskId: Int,
        label: String?,
        parentSessionId: String,
        depth: Int,
        continuable: Boolean = false,
        taskText: String = "",
    ): ChildDescriptor {
        // 没有 agentType 了：子 Agent 的自报名只有 label，没取就用「子Agent #id」。
        // agentName / agentDisplayName 都填同一个值——它们是落盘/UI 的历史字段，
        // 内容随之退化是刻意的，不要为了「填点别的」再造一个假的角色名。
        val name = label?.takeIf { it.isNotBlank() } ?: ("子Agent #" + taskId)
        val descriptor = ChildDescriptor(
            taskId = taskId,
            label = name,
            agentName = name,
            agentDisplayName = name,
            parentSessionId = parentSessionId,
            depth = depth,
        )
        descriptor.mode = if (continuable) ChildMode.CONTINUABLE else ChildMode.ONE_SHOT
        descriptor.taskText = taskText.trim().take(200)
        children[taskId] = descriptor
        evictIfNeeded()
        persist()
        return descriptor
    }

    fun get(id: Int): ChildDescriptor? = children[id]

    /** 某父会话下的全部子会话，按创建顺序。 */
    fun listByParent(parentSessionId: String): List<ChildDescriptor> {
        if (parentSessionId.isBlank()) return emptyList()
        return children.values.filter { it.parentSessionId == parentSessionId }.sortedBy { it.createdAt }
    }

    /**
     * 登记终态。所有结束路径（成功/失败/取消/超时/跳过）都要过这里。
     *
     * @param fullResult 完整结果（可有可无；给了才会落盘，供会话列表回看）。
     */
    fun markSettled(
        id: Int,
        status: AgentTaskStatus,
        summary: String,
        subSessionId: String?,
        fullResult: String? = null,
        /** 失败现场；传空 = 不改。 */
        failureTrace: String? = null,
        /**
         * 调用方已知的终态原因（可选）。
         *
         * 为什么必须能传：`fromStatus` 只认得「完成 / 失败 / 取消」这三档，
         * 而「队友停下来问你」是个 DONE —— 不传的话目录里会一直显示「已完成」，
         * 与结算通知说的「等你决定」打架，用户点开列表只会更困惑。
         */
        stopReason: AgentStopReason? = null,
    ) {
        val descriptor = children[id] ?: return
        descriptor.status = status
        descriptor.lastSummary = summary.take(240)
        if (!fullResult.isNullOrBlank()) {
            descriptor.fullResult = fullResult.take(AgentChildCatalogStore.MAX_FULL_RESULT)
        }
        if (!failureTrace.isNullOrBlank()) {
            descriptor.failureTrace = failureTrace.take(8192)
        }
        if (!subSessionId.isNullOrBlank()) descriptor.subSessionId = subSessionId
        descriptor.settledAt = System.currentTimeMillis()
        descriptor.stopReason = stopReason ?: AgentStopReason.fromStatus(status, null)
        // 声称可续聊却没有可复用子会话（如 OpenAI 后端）就诚实降级，避免模型反复试。
        if (descriptor.subSessionId.isNullOrBlank() && descriptor.mode == ChildMode.CONTINUABLE) {
            descriptor.mode = ChildMode.ONE_SHOT
        }
        persist()
    }

    /**
     * 改名（用户手动）。
     *
     * 为什么允许改而不是只读：子 Agent 在列表里与主会话同级展示，
     * 一个「测试Agent #7」对用户毫无信息量——他需要能把它改成「登录流程回归」。
     *
     * @return 是否真的改了（不存在或新名字为空则 false）。
     */
    fun rename(id: Int, newLabel: String): Boolean {
        val clean = newLabel.trim().take(60)
        if (clean.isEmpty()) return false
        val descriptor = children[id] ?: return false
        if (descriptor.label == clean) return true
        descriptor.label = clean
        // 手动改过名字就等于用户接管了这个标题，AI 不该再覆盖它。
        descriptor.labelSource = ChildLabelSource.USER
        persist()
        return true
    }

    /**
     * 删除一条子会话记录。
     *
     * 同时清掉台账里的任务与待注入的追加指令——否则 steer 队列会永远留着，
     * 而目录里已经查不到它了，成了没人认领的孤儿数据。
     *
     * @return 是否确实删掉了。
     */
    fun remove(id: Int): Boolean {
        val existed = children.remove(id) != null
        AgentTaskRegistry.remove(id)
        AgentSteering.clear(id)
        if (existed) persist()
        return existed
    }

    /** 标成「存在但接不上」：仍可列出，但不再授予续聊能力。 */
    fun markUnknown(id: Int) {
        children[id]?.mode = ChildMode.UNKNOWN
        persist()
    }

    /** 设置落盘目录（应用启动时调一次）。 */
    fun attachPersistDir(dir: File) {
        persistDir = dir
    }

    /**
     * 冷恢复：把落盘目录读回内存。
     *
     * 读回项一律 UNKNOWN —— 上一进程建立的子会话在本进程未必还能接上，
     * 保留可发现性但不授予执行能力（harness 同理降级到 mode='unknown'）。
     *
     * @return 恢复的条目数。
     */
    fun restore(dir: File): Int {
        attachPersistDir(dir)
        val entries = AgentChildCatalogStore.load(dir)
        var restored = 0
        entries.forEach { e ->
            if (children.containsKey(e.taskId)) return@forEach
            val status = runCatching { AgentTaskStatus.valueOf(e.status) }
                .getOrDefault(AgentTaskStatus.DONE)
            val descriptor = ChildDescriptor(
                taskId = e.taskId,
                label = e.label,
                agentName = e.agentName,
                agentDisplayName = e.agentDisplayName,
                parentSessionId = e.parentSessionId,
                depth = e.depth,
                createdAt = e.createdAt,
            )
            descriptor.subSessionId = e.subSessionId
            descriptor.status = status
            descriptor.stopReason = e.stopReason?.let { wire ->
                AgentStopReason.entries.firstOrNull { it.wire == wire }
            }
            descriptor.lastSummary = e.lastSummary
            descriptor.settledAt = e.settledAt
            descriptor.labelSource = runCatching {
                ChildLabelSource.valueOf(e.labelSource)
            }.getOrDefault(ChildLabelSource.MODEL)
            descriptor.taskText = e.taskText
            descriptor.fullResult = e.fullResult
            descriptor.failureTrace = e.failureTrace
            descriptor.mode = ChildMode.UNKNOWN
            children[e.taskId] = descriptor
            restored++
        }
        return restored
    }

    /** 全量落盘。失败只记日志（见 store 内注释）。 */
    private fun persist() {
        val dir = persistDir ?: return
        AgentChildCatalogStore.save(dir, children.values.map { c ->
            AgentChildCatalogStore.Snapshot.Entry(
                taskId = c.taskId,
                label = c.label,
                labelSource = c.labelSource.wire,
                agentName = c.agentName,
                agentDisplayName = c.agentDisplayName,
                parentSessionId = c.parentSessionId,
                depth = c.depth,
                createdAt = c.createdAt,
                subSessionId = c.subSessionId,
                status = c.status.name,
                stopReason = c.stopReason?.wire,
                lastSummary = c.lastSummary,
                mode = c.mode.wire,
                settledAt = c.settledAt,
                taskText = c.taskText,
                fullResult = c.fullResult,
                failureTrace = c.failureTrace,
            )
        })
    }

    private fun evictIfNeeded() {
        if (children.size <= MAX_CHILDREN) return
        val overflow = children.size - MAX_CHILDREN
        children.values.sortedBy { it.createdAt }.take(overflow).forEach { children.remove(it.taskId) }
    }
}