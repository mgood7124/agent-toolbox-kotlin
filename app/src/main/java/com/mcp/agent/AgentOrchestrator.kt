package com.mcp.agent

import com.mcp.composition.SessionToolboxes
import android.content.Context
import com.mcp.LogStore
import com.mcp.SessionStateStore
import com.mcp.compaction.ContextCompactor
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.DeepSeekApi
import com.mcp.deepseek.DeepSeekException
import com.mcp.deepseek.MessageEvent
import com.mcp.core.llm.BackendType
import com.mcp.core.llm.FailureKind
import com.mcp.core.llm.TransientFailures
import com.mcp.core.prompt.SystemPromptComposer
import com.mcp.core.skill.SkillRepository
import com.mcp.llm.LLMClient
import com.mcp.llm.LLMClientFactory
import com.mcp.llm.LLMConfig
import com.mcp.llm.LLMRequest
import com.mcp.serialization.McpJson
import com.mcp.toolbox.ToolCompiler
import com.mcp.toolbox.ToolMessages
import com.mcp.toolbox.Toolbox
import com.mcp.toolbox.errorResult
import com.mcp.toolbox.parseToolArguments
import com.mcp.toolbox.ToolArgsParseException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.put
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * 子 Agent 任务状态。
 */
enum class AgentTaskStatus {
    PENDING,    // 等待执行
    RUNNING,    // 执行中
    DONE,       // 已完成
    FAILED,     // 失败
    CANCELLED,  // 已取消
    SKIPPED     // 被跳过（并行关闭时，非首个委派）
}

/**
 * 单个子 Agent 任务的运行时状态。
 */
data class AgentTask(
    val id: Int,
    val task: String,
    val parentSessionId: String,
    val startingDirectory: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** fork 用的主会话服务端会话 id（DeepSeek 消息树同会话）。null = 新建会话。 */
    val forkSessionId: String? = null,
    /** fork 用的主会话续聊锚点（同消息 id 建兄弟分支）。null 表示从会话根开始。 */
    val forkParentMessageId: String? = null,
    /**
     * 委派 label：模型自取的可读名字，供 list_agents / UI / 结算通知展示。
     *
     * 它同时是子 Agent **唯一的身份名**——AgentType 定义层下线后不再有 displayName/role 可用。
     */
    val label: String? = null,
    /** 本任务的委派深度：顶层 0，子 Agent = 父深度 + 1（对齐 harness delegationDepth）。 */
    val depth: Int = 0,
    /** 续聊用的子会话 id：非空表示复用既有子会话（send_message 的 continuable 语义）。 */
    val resumeSessionId: String? = null,
    /**
     * 本次运行的**子会话 id**（新接缝的持久身份；主控链路为 null）。
     *
     * 为什么 AgentTask 要带它：子 Agent 内部调 @BT@send_message@BT@ 时必须能说出
     * 「我是谁」——工具据此认出「目标就是我的父会话」，从而把结果交回去。
     * 而子 Agent 跑在后台作用域里，拿不到前台会话上下文。
     */
    val sessionId: String? = null,
    /** 本次委派的 LLM 路由；null = 继承父级 / 全局默认（对齐 harness agentOptions）。 */
    val llmRoute: ChildLlmRoute? = null,
    /**
     * 要求子 Agent 以 JSON 对象返回（对齐 harness 的 outputSchema 能力位）。
     *
     * 只声明「要 JSON」，**不约束字段与类型** —— :llm 层只透传 response_format=json_object，
     * 没有 json_schema 通路。真正的结构约束得靠任务文本写明；
     * 这个开关的价值是把格式从「祈祷模型听话」变成「协议要求」。
     */
    val outputJson: Boolean = false,
    /**
     * **只读计划模式**：这个子 Agent 只能探索并提方案，不能改任何东西。
     *
     * 两道闸都要有：
     *  1. 工具面里剔掉写类工具（模型根本看不到它们）；
     *  2. 派发层再拦一次（PTC 下子 Agent 走 run_code，程序内部仍能调 tools.write_file）。
     */
    val planOnly: Boolean = false,

    /**
     * 冷恢复时回放的子会话历史（OpenAI 兼容后端用）。
     *
     * 为什么要它：OpenAI 无状态，续聊只能靠把过去的对话重新摆出来。
     * 此前续聊走的是 DeepSeek 的服务端会话态，换后端就断了——而子会话日志
     * 里明明记着自己说过什么。
     *
     * ## 契约（三条都得守，缺一条就会把任务发坏）
     *
     *  1. **null = 全新子会话**，不是「空历史」。
     *     消费端判的是 `seedMessages != null`，给空列表也会被当成「有历史」，
     *     把请求推进冷恢复分支、跳过父会话快照继承。
     *  2. **只放本 turn 之前的事件**。本轮的输入由 `task.task` 单独携带；
     *     混进来就会在 messages 里出现两条一模一样的任务。
     *  3. **工具调用必须成对**（assistant(tool_calls) 紧跟 tool）。
     *     半截调用会让上游直接 400 invalid_request_error，而这条路径本身就是崩溃恢复，
     *     最容易遇到半截 —— 折叠侧已按「call 与 result 都到了才折」把关。
     */
    val seedMessages: List<com.mcp.core.chat.ChatMessage>? = null,
) {
    @Volatile var status: AgentTaskStatus = AgentTaskStatus.PENDING
    @Volatile var result: String? = null
    @Volatile var error: String? = null
    @Volatile var subSessionId: String? = null
    /** 子 Agent 通过 agent_complete 主动声明的最终结果；非空时 runAgent 立即结束并返回该值。 */
    @Volatile var completion: String? = null
    /**
     * 这次停下是**在问人**（`ask_parent`），不是干完了。
     *
     * 为什么不能只看 `completion` 的内容：它俩本来就是同一个字段，靠 startsWith 猜正文
     * 等于把协议建在措辞上 —— 提示词里改一个字，判定就静默失效。这里显式打标，
     * 结算路径据此把终态归成 [AgentStopReason.AWAITING_DECISION]。
     */
    @Volatile var needsDecision: Boolean = false
    /** 子 Agent 通过 agent_progress 推送的进度信息（0-100，或 -1 表示无进度）。 */
    @Volatile var progress: Int = -1
    /** 子 Agent 通过 agent_progress 推送的最新进度描述消息。 */
    @Volatile var progressMessage: String? = null
    /**
     * 已完成轮数与工具调用数、token 用量、耗时——子 Agent 的结构化遥测。
     *
     * 为什么要它：此前委派结果只有一段自然语言，主控与用户都无法回答「这次委派到底花了多少」。
     * 对照 ZCode 的 `agentToolResultSchema`（agentId / totalToolUseCount / totalDurationMs /
     * totalTokens / usage）——本仓不改成结构化信封（那会动工具协议），而是在文本末尾附一行统计，
     * 统计口径由 [statsFooter] 单点产出，delegate_to_agent 与 agent_status 共用同一份。
     */
    @Volatile var rounds: Int = 0

    /**
     * **每轮正文的输出口**：每跑完一轮（含本轮的工具调用）就把该轮的文本回调一次。
     *
     * 为什么必须有它：会话日志此前只在整段 runSubagentLoop **返回之后**写一条 assistant，
     * 于是 13 轮的过程在日志里只剩最后那一句 —— 冷恢复重建的转录是残缺的，
     * 人也看不出它中间想过什么、卡在哪一步（真机现场：10~206 次工具调用只配 1 条 assistant）。
     *
     * 由宿主（OrchestratorAgentFactory）注入，因为「写进哪个会话的哪一轮」是它那边的事，
     * 执行体不该知道 SessionEvent 的存在。null = 没有日志宿主（单测 / 主控链路）。
     */
    @Volatile var onRoundOutput: ((String) -> Unit)? = null

    /** 子 Agent 内部真实执行的工具调用次数（含并行）。 */
    @Volatile var toolUseCount: Int = 0


    /**
     * 这个子 Agent 在看板上占的**临时序号**（负数）；0 = 还没分配。
     *
     * 为什么要存在任务上：实时预览每轮都推，但序号必须始终是同一个，
     * 否则每轮都会在看板上多出一条新行；结算时也要用它就地覆盖成终态。
     */
    @Volatile var usageLiveSeq: Int = 0
    /** 各轮 Usage 累加；上游未返回 usage 时保持 -1（未知），不要谎报 0。 */
    @Volatile var totalTokens: Long = -1L



    /**
     * **失败现场**：最后几次工具调用（名字 + 入参摘要 + 结果摘要）。
     *
     * 为什么要有：子 Agent 结算后只剩一句错误文案 + 一个分类标签，
     * 它卡在哪一步、调了什么、工具报了什么，全部消失。主控只能猜，
     * 而“猜”在调试场景里基本等于重跑一遍。留下现场能直接定位。
     * 成功不写（结果本身就看得到），只失败时留。
     */
    @Volatile var failureTrace: String = ""

    /** 终态耗时（毫秒）。运行中为 -1。 */
    @Volatile var durationMs: Long = -1L

    /**
     * 展示名：委派时模型自取的 label，没取就用「子Agent #id」兜底。
     *
     * AgentType 那一层（displayName / role）已下线，label 是子 Agent 唯一的自报名。
     */
    fun displayName(): String = label?.takeIf { it.isNotBlank() } ?: ("子Agent #" + id)
}

/**
 * 子 Agent 统计摘要的**唯一口径**（纯函数，便于单测）。
 *
 * `totalTokens < 0` 表示上游没返回 usage——整项省略而不是报 0：把「未知」写成 0
 * 就是谎报用量，主控会据此判断「这次委派几乎没花钱」，结论正好反过来。
 */
internal fun statsFooter(rounds: Int, toolUseCount: Int, durationMs: Long, totalTokens: Long): String {
    val parts = mutableListOf<String>()
    if (rounds > 0) parts.add("${rounds} 轮")
    if (toolUseCount > 0) parts.add("$toolUseCount 次工具调用")
    if (durationMs >= 0) parts.add(String.format("%.1fs", durationMs / 1000.0))
    if (totalTokens >= 0) parts.add("$totalTokens tokens")
    return if (parts.isEmpty()) "" else "\n\n—— 子Agent 统计：" + parts.joinToString("、")
}

/**
 * Anthropic 风格前缀缓存断点的 type 值。
 *
 * 只是**打点**用：真正序列化出去由 :llm 的 `LLMConfig.promptCacheEnabled` 把守（默认 false）。
 * 与 ChatBridge.EPHEMERAL_CACHE_CONTROL 同名同值——两处字面量必须一致，故在此显式说明。
 *
 * ⚠️ 它**不开关缓存**：DeepSeek / OpenAI 按内容前缀自动做缓存，命中看响应 usage。
 * 见 docs/prefix-cache.md③。
 */
private const val EPHEMERAL_CACHE_CONTROL = "ephemeral"

/** 同步委派的产物：结果文本 + 任务句柄（任务为 null 表示同类型重复委派被拒，没建任务）。 */
data class DelegateOutcome(val result: String, val task: AgentTask?)

/**
 * 跨 Agent 共享记忆条目：记录某子 Agent 的关键产出摘要，供后续子 Agent 参考复用。
 * 实现「结果缓存 / 共识摘要」，减少不同 Agent 对同一信息的重复探索。
 */
data class AgentMemoryEntry(
    val label: String,
    val taskSummary: String,
    val resultSummary: String,
    val at: Long = System.currentTimeMillis()
)

/**
 * 工具结果是否表示「这次执行被取消了」。
 *
 * 为什么要有它：取消是**终态**（用户按了停止），不是可重试的瞬时错误。
 * 此前它被当成普通错误回灌给模型，模型会立刻重试同一个工具 —— 而每次重试
 * 又撞上同一个取消标志，于是变成「每 2 秒失败一次、连续 25 次、9 分钟空转」，
 * 期间一行有效产出都没有（子 Agent 会话日志实测）。
 *
 * 判据要窄：只认两个明确标记，避免正文里偶然出现「已取消」的正常输出被误判。
 */
internal fun isCancelledToolResult(raw: String): Boolean =
    raw.contains("\"cancelled\":true") || raw.contains("已取消（用户停止生成）")

/**
 * 多 Agent 编排器（Orchestrator）。
 *
 * 主控 LLM 通过委派工具把任务交给子 Agent，编排器负责：
 * 1. 为子 Agent 创建独立的 DeepSeek 会话
 * 2. 注入**与主 Agent 同一份**身份提示词（无角色白名单、无权限天花板）
 * 3. 管理子 Agent 的工具调用循环（自动续聊，最多 N 轮）
 * 4. 收集子 Agent 的最终回复，返回给主控 LLM
 *
 * ⚠️ 子 Agent 就是「另一个会话」，不是「另一个角色」：AgentType 定义层（角色 / 系统提示词 /
 * 工具白名单 / 权限天花板）已整体下线，它跑的是主 Agent 的全套——
 * 同一份系统提示词（SystemPromptComposer.identityBlock）、同一份工具面（toolbox.all()）、
 * 无白名单削减、无权限天花板。委派时只需要一个 label 供展示。
 *
 * 使用方式：
 * ```
 * val orchestrator = AgentOrchestrator(auth, toolbox, context)
 * val result = orchestrator.delegate("搜索所有 .kt 文件", parentSessionId, label = "找 kt 文件")
 * ```
 */
class AgentOrchestrator(
    private val auth: AuthPrefs,
    private val toolbox: Toolbox,
    private val context: Context
) {
    /**
     * 工具目录（可选）：子 Agent 要补执行类工具时用。
     *
     * 为什么不直接用 toolbox：toolbox 是**当前预设过滤后**的注册表 —— Router 预设下它
     * 只有派活工具，Worker 从里面什么也补不到。目录才是全集。
     * 允许为空：单测与旧装配点没有目录，此时退回 toolbox（行为与改动前一致）。
     */
    @Volatile
    var catalogRef: com.mcp.composition.ToolCatalog? = null
    companion object {
        /** 设置键：子 Agent 自动续聊的最大轮数。 */
        const val PREF_MAX_ROUNDS = "agent_max_rounds"

        /** 默认值。 */
        const val MAX_ROUNDS_DEFAULT = 8

        // 有意**不设上限**：用户填多少就按多少跑。此前的 MAX_ROUNDS_MAX=50（后改 999）
        // 与 coerceIn 搭配，等于替用户改数字——填 200 被静默写成 50，这才是
        // 「最大续聊轮数改了不生效」的真因。
        //
        // 唯一的硬约束是「必须 > 0」（见 refreshSettings）：轮数循环写作
        // `while (rounds < maxRounds)`，0 会让子 Agent 一轮都不跑、任务凭空消失。

        /** 失败现场的容量上限（约 4KB）：留太多既看不完也占存储。 */
        private const val TRACE_TOTAL_MAX = 4096
        private const val TRACE_ARG_MAX = 200
        private const val TRACE_RESULT_MAX = 300
    }
    /**
     * 后台委派用的执行域：**进程级**（[AgentTaskRegistry.taskScope]），不是实例级。
     *
     * ⚠️ 别改回实例级 scope。挂在实例上的那版，聊天页 Fragment 一销毁
     * （SessionFragment.onDestroy → ChatBridge.destroy → ToolRuntime.destroy → 本类 destroy）
     * 就会把正在跑的后台子 Agent 静默杀掉，模型手里的 task_id 也随之查不到。
     * 来由与完整链路见 AgentTaskRegistry 的 KDoc。
     */
    private val scope = AgentTaskRegistry.taskScope

    /**
     * 子 Agent 的身份段来源：**与主 Agent 同一个** composer。
     *
     * AgentType 那一层下线后，子 Agent 不再有人格，runAgentInner 直接调
     * [SystemPromptComposer.identityBlock] 取主链路的身份文本——提示词分歧随之消失。
     * 放在这里而不是每次现建：identityBlock 会读 assets 并读技能开关，逐轮新建既慢又易分叉。
     */
    private val promptComposer: SystemPromptComposer = SystemPromptComposer(
        context.applicationContext,
        SkillRepository(context.applicationContext),
    )

    /**
     * 当前协程上下文里的子 Agent 任务（agent_complete / agent_progress 写入完成信号用）。
     *
     * ⚠️ 曾经是 `@Volatile var currentTask` —— **单槽设计在并发下会串台**：
     * agent_workflow 同一层的多个步骤是**无条件并发**跑的（`batch.map { async { } }.awaitAll()`），
     * 后写入的任务会覆盖先写的；而 agent_complete / agent_progress 读到的 `currentTask`
     * **不带任务身份**，于是 A 的完成信号会被记到 B 头上（反之亦然）。
     *
     * 为什么是 ThreadLocal + asContextElement 而不是裸 @Volatile / 裸 ThreadLocal：
     * 子 Agent 的工具执行跑在 toolLaunchScope 派生的协程里，协程会**换线程恢复**，
     * 裸 ThreadLocal 会丢值。asContextElement 把值绑到**协程上下文**，跟随 resume 正确流转。
     *
     * 附带效果：主控 Agent 不在 runAgent 的上下文里，读到的恒为 null ——
     * 于是它调 agent_complete 会得到「当前没有正在运行的子 Agent 任务」而不是误杀子任务。
     */
    private val currentTaskTl = ThreadLocal<AgentTask?>()

    /** 当前协程上下文中的子 Agent 任务；主控线程（未进入 runAgent）恒为 null。 */
    private val currentTask: AgentTask? get() = currentTaskTl.get()

    // 任务 ID 分配、任务表、后台 Job 全部下沉到进程级的 AgentTaskRegistry：
    // 它们描述的是「后台子 Agent」，寿命比运行时实例长，挂在实例上会随聊天页销毁一起消失。
    // 下面的新任务 / 查状态 / 列任务 / 取消四个入口都是对 AgentTaskRegistry 的薄转发。

    /** 落盘互斥锁 */
    private val saveMutex = Mutex()

    /** 子 Agent 最大工具调用轮数（防止无限循环） */
    var maxRounds: Int = 8

    /** 子 Agent 超时时间（毫秒），默认 3 分钟 */
    var timeoutMs: Long = 180_000L

    /** 限流重试次数（与主 Agent 共用配置） */
    var retryMax: Int = 3

    /** 限流重试间隔（毫秒，与主 Agent 共用配置） */
    var retryIntervalMs: Long = 3_000L

    /** 子 Agent 并行执行开关（默认 false → 仅执行第一个委派，其余回报开关状态并跳过） */
    var parallelEnabled: Boolean = false

    /**
     * 本会话实际是否允许并行派活。
     *
     * 与 [parallelEnabled] 的区别只有一处：**Super Agent（调度台）预设下强制并行**。
     * 理由：那一层的全部价值就是「同时推进多件事」。并行关掉时它一次只能派一个 Worker，
     * 其余委派当场被判 SKIPPED —— 用户看到的是「调度台只说了一句话，别的活没派出去」，
     * 而界面上又没有任何提示。这不是用户的锅，是分工模型与那个开关冲突了。
     *
     * 普通的「主 Agent + 子 Agent」仍然尊重用户开关：那里并行是优化项，不是必要条件。
     */
    private fun effectiveParallelFor(parentSessionId: String?): Boolean =
        parallelEnabled ||
            // 团队开关意味着「同时推进多件事」是它的常态：并行此时是必要条件而不是优化项
            //（关掉它，派出去的活会被当场判 SKIPPED）。
            com.mcp.ChatBridge.isTeamMode(parentSessionId)

    /**
     * 子 Agent 启动时的团队快照（一次性）：知道队友是谁、板子上在做什么。
     *
     * 为什么放在启动提示里而不是等它自己查：用户反馈「Agent 之间各干各的」——
     * 只写一句「可以用 list_agents」时，模型要主动想到才会查；把当下的板子和在线
     * 队友摆在眼前，它才会意识到「有人在改同一块」并主动开口。快照明确标了不是实时。
     */
    private fun teamStartupSnapshot(parentSessionId: String, selfSessionId: String? = null): String {
        if (parentSessionId.isBlank()) return ""
        if (!com.mcp.ChatBridge.isTeamMode(parentSessionId)) return ""
        if (!com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())) return ""
        return runCatching {
            val teamId = com.mcp.team.TeamRoot.of(parentSessionId)
            val tasks = com.mcp.TeamTaskStore.load(context, teamId)
                .filter { it.status != com.mcp.core.team.TeamTaskStatus.DELETED }
            // ⚠️ 不能用 AgentTaskRegistry：`subagent` 工具走 SubagentManager 激活，不进那张表。
            // 在线判据统一走 TeamPresence（runtime.isRunning + workflow 账本兜底）。
            val active = com.mcp.agent.subagent.ChildSessionIndex.all()
                .filter {
                    it.childId != selfSessionId &&
                        com.mcp.team.TeamRoot.of(it.childId) == teamId &&
                        com.mcp.team.TeamPresence.isRunning(it.childId)
                }
            buildString {
                append("## 团队启动快照（一次性，不是实时）\n")
                if (tasks.isEmpty()) {
                    append("任务板当前为空。\n")
                } else {
                    append("任务板（最多 20 条；最新状态用 team_task_list）：\n")
                    tasks.take(20).forEach { t ->
                        append("- ").append(t.id).append(" [").append(t.status.wire).append("] ")
                        append(t.subject)
                        val owner = t.ownerName ?: t.ownerId?.take(8)
                        append(if (owner == null) "｜无主" else "｜负责人 " + owner)
                        append("｜风险 ").append(t.riskLevel)
                        if (t.reviewMode != com.mcp.core.team.TeamReviewMode.AUTO) {
                            append("·").append(t.reviewMode)
                        }
                        if (t.writeScopes.isNotEmpty()) {
                            append("｜范围 ").append(t.writeScopes.joinToString("、"))
                        }
                        t.progress?.takeIf { it.isNotBlank() }?.let { append("｜做到：").append(it.take(80)) }
                        append("\n")
                    }
                }
                if (active.isEmpty()) {
                    append("当前没有其他在线队友。\n")
                } else {
                    append("当前在线队友（team_say 群发，send_message 点名）：\n")
                    active.take(10).forEach { a ->
                        append("- ").append(a.childId.take(8))
                        append(" ").append(a.label.takeIf { it.isNotBlank() } ?: "子Agent")
                        append("｜running")
                        val owned = tasks.firstOrNull { it.ownerId == a.childId }
                        if (owned != null) {
                            append("｜").append(owned.id)
                            owned.progress?.takeIf { it.isNotBlank() }?.let {
                                append("：").append(it.take(80))
                            }
                        }
                        append("\n")
                    }
                }
                val feed = runCatching {
                    com.mcp.team.TeamTalkTools.recentMessages(context, teamId, 5)
                }.getOrDefault(emptyList())
                if (feed.isNotEmpty()) {
                    append("最近队内消息（team_feed 看更多；team_say 发新消息）：\n")
                    feed.forEach { m ->
                        val who = m.fromName.ifBlank { m.fromId.take(8) }
                        append("- ").append(who).append("：").append(m.text.replace("\n", " ").take(160)).append("\n")
                    }
                }
                append(
                    "（有变化后先 team_task_list / team_feed / list_agents(scope=\"team\") 看最新；" +
                        "报备或交接用 team_say，别各干各的。）",
                )
            }
        }.getOrDefault("")
    }

    /**
     * 某会话实际生效的预设（会话级优先，缺省回退进程级）。
     *
     * 为什么不直接读 PresetRuntime.current：会话级预设（用户给这个会话单独选过模式）
     * 与进程级 current 可能不同；读全局会让这个会话的 PTC 折叠 / 直调门控按另一个模式走。
     *
     * 表现就是「开了团队，却只能一个一个派活」。
     */
    private fun activePresetFor(sessionId: String?): com.mcp.preset.Preset? =
        com.mcp.preset.PresetRuntime.presetFor(sessionId) ?: com.mcp.preset.PresetRuntime.current

    /**
     * 每个子 Agent 一个「连续重复调用」提醒器（照抄 harness guard/repeat-tool-reminder）。
     *
     * 为什么子 Agent 也要：它跑的是同一套循环，卡在大模型身上一样会「读同一个文件 N 次」；
     * 主控有提醒而子 Agent 没有，等于把最容易打转的那一段放空。
     * 按任务 id 隔离：两个子 Agent 各自调同一个工具，不该互相把对方的计数顶高。
     */
    private val repeatReminders = java.util.concurrent.ConcurrentHashMap<Int, com.mcp.toolbox.RepeatToolReminder>()

    /** 任务结算时清掉它的提醒器：一次委派一个，长期跑不清理就会一直涨。 */
    private fun dropRepeatReminder(taskId: Int) {
        repeatReminders.remove(taskId)
    }

    /**
     * 生成「这个队友在任务板上的状态」摘要，附在完成通知后面。
     *
     * 存在的理由：主控派活后只能看到「派活成功」，看不到队友到底碰没碰板子。
     * 实测过三轮，其中两轮子 Agent 完全没调任务板工具，主控却以为活在进行中。
     * 这里把事实摊开：认领了哪条、完成了哪条、还占着哪条 —— 或者一条都没碰。
     *
     * 只在团队模式下产出，普通会话返回空串（零开销、零噪音）。
     */
    private fun teamBoardReport(agentTask: AgentTask): String {
        val parent = agentTask.parentSessionId.takeIf { it.isNotBlank() } ?: return ""
        if (!com.mcp.ChatBridge.isTeamMode(parent)) return ""
        if (!com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())) return ""
        val childSid = agentTask.sessionId?.takeIf { it.isNotBlank() } ?: return ""
        return runCatching {
            val teamId = com.mcp.team.TeamRoot.of(parent)
            val mine = com.mcp.TeamTaskStore.load(context, teamId).filter { it.ownerId == childSid }
            val done = mine.filter { it.status == com.mcp.core.team.TeamTaskStatus.COMPLETED }
            val doing = mine.filter { it.status == com.mcp.core.team.TeamTaskStatus.IN_PROGRESS }
            val reviewing = mine.filter { it.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW }
            buildString {
                append("\n\n<team-board>\n")
                if (mine.isEmpty()) {
                    append("它在任务板上**一条任务都没认领**。")
                    append("可能是直接干活没走流程，也可能派给它的条目根本没被碰。")
                    append("收它的结果之前先 team_task_list 看一眼，别默认板子被推进过。")
                } else {
                    if (done.isNotEmpty()) {
                        append("已完成：").append(done.joinToString("、") { it.id }).append("。")
                    }
                    if (doing.isNotEmpty()) {
                        append("仍占着未标完成：").append(doing.joinToString("、") { it.id })
                        append("（结算后会自动放回待认领，但那条活可能真的没干完）。")
                    }
                    if (reviewing.isNotEmpty()) {
                        append("已提交待独立评审：").append(reviewing.joinToString("、") { it.id })
                        append("（产物写在任务上；按任务的 review_mode 安排主控 / Critic / 人审）。")
                    }
                    if (done.isEmpty() && doing.isEmpty() && reviewing.isEmpty()) {
                        append("曾经认领过任务，但都已不是它名下的了。")
                    }
                }
                append("\n</team-board>")
            }
        }.getOrDefault("")
    }

    /**
     * 子 Agent 结算时，把它认领却没做完的任务放回板子。
     *
     * 为什么必须做：任务板没有「失败」态。子 Agent 超时 / 异常 / 被中断时人已经不在了，
     * 它认领的任务会永远卡在「进行中」—— 板子上显示一个不在的队友在干活，别人也接不了手
     * （claim 会以 ALREADY_CLAIMED 拒掉）。真机事故：一次超时的子 Agent 让 task-10 挂了半小时。
     *
     * 成功路径不受影响：子 Agent 自己标了 complete，任务已不是 in_progress，
     * release 会因状态不对而跳过（这正是我们想要的，不需要先区分成败）。
     */
    private fun releaseTeamTasksOf(agentTask: AgentTask) {
        val ownerId: String = agentTask.sessionId?.takeIf { it.isNotBlank() } ?: return
        val parent: String = agentTask.parentSessionId.takeIf { it.isNotBlank() } ?: return
        if (!com.mcp.ChatBridge.isTeamMode(parent)) return
        if (!com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())) return
        runCatching {
            val teamId = com.mcp.team.TeamRoot.of(parent)
            val released = com.mcp.TeamTaskStore.releaseAllOf(context, teamId, ownerId)
            if (released.isNotEmpty()) {
                LogStore.i(
                    "TEAM",
                    "子 Agent 结算，释放它认领的任务: " + released.joinToString(", ") +
                        "（任务板没有失败态，不放回就没人能接手）",
                )
            }
        }.onFailure { LogStore.w("TEAM", "结算时释放任务失败: " + it.message) }
    }

    /** 并行关闭时的「首个委派」占坑计数：CAS 保证同一时刻只有一个子 Agent 在跑 */
    private val activeDelegateCount = AtomicInteger(0)

    /**
     * 同时运行的子 Agent 上限。
     *
     * ⚠️ 此前 `parallelEnabled=true` 之后**完全不设上限** —— 手机上 10 个子 Agent 同跑
     * 是 OOM（每个子 Agent 一个 LLM 会话 + 自己的 SSE 流）与计费的双重灾难。
     * Claude Code 给的是 20，那是桌面机；本项目跑在 Android 内存受限环境，默认取 4。
     */
    var maxConcurrentSubagents: Int = 4

    /** 当前正在运行的子 Agent 数（[maxConcurrentSubagents] 的计数侧）。 */
    private val runningSubagents = AtomicInteger(0)

    /** 跨 Agent 共享记忆（结果缓存 / 共识摘要），容量受限，供后续子 Agent 参考复用。 */
    private val sharedMemory = ConcurrentLinkedQueue<AgentMemoryEntry>()

    /** 共享记忆最大条数（防止随会话无限膨胀）。 */
    var maxMemoryEntries: Int = 12

    // ──────────────────────────────────────────────
    //  Public API
    // ──────────────────────────────────────────────

    /**
     * 从 SharedPreferences 刷新设置（由 ChatBridge 在 init 和 delegate 前调用）。
     */
    fun refreshSettings() {
        val prefs = context.getSharedPreferences(com.mcp.MainActivity.PREF_TAB_MODE, android.content.Context.MODE_PRIVATE)
        // 归一化口径与**主会话完全一致**：统一交给 core 的 [AgentRunLimits.resolve]。
        // 此前这里与主会话各写一份 coerceIn / 默认值，容易出现「同一份设置，主子会话
        // 生效范围/边界不一致」。现在重试、最大续聊轮数、整体超时、任务间隔共用同一份
        // 归一化结果（纯函数、可单测），主会话 ChatBridge.agentRunLimits() 亦读它。
        val limits = com.mcp.core.session.AgentRunLimits.resolve(
            maxRoundsRaw = prefs.getInt(PREF_MAX_ROUNDS, MAX_ROUNDS_DEFAULT),
            timeoutSecRaw = prefs.getInt("agent_timeout_sec", com.mcp.core.session.AgentRunLimits.DEFAULT_TIMEOUT_SEC),
            taskIntervalSecRaw = prefs.getFloat("task_interval_sec", com.mcp.core.session.AgentRunLimits.DEFAULT_TASK_INTERVAL_SEC),
            retryMaxRaw = prefs.getInt("retry_max", com.mcp.core.session.AgentRunLimits.DEFAULT_RETRY_MAX),
            retryIntervalSecRaw = prefs.getFloat("retry_interval_sec", com.mcp.core.session.AgentRunLimits.DEFAULT_RETRY_INTERVAL_SEC),
        )
        maxRounds = limits.maxRounds
        timeoutMs = limits.timeoutMs
        retryMax = limits.retryMax
        retryIntervalMs = limits.retryIntervalMs
        parallelEnabled = prefs.getBoolean("agent_parallel", false)
        // 并发上限：0 表示不限制。默认 4 —— Android 内存受限，再高容易 OOM。
        maxConcurrentSubagents = prefs.getInt("agent_max_concurrent", 4).coerceIn(0, 16)
        // 委派深度上限（对齐 harness 的 subagent maxDepth）：0 = 子 Agent 不能再委派。
        AgentDepth.fromPrefs(context)
    }

    /**
     * 同步委派任务给子 Agent（阻塞当前协程，等待子 Agent 完成后返回结果）。
     *
     * @param task      任务描述
     * @param parentSessionId 主控会话 ID（用于日志关联）
     * @param label     子 Agent 的展示名（模型自取的可读标签）
     * @return 子 Agent 的最终回复
     */
    suspend fun delegate(
        task: String,
        parentSessionId: String,
        startingDirectory: String? = null,
        label: String? = null
    ): String = delegateWithOutcome(task, parentSessionId, startingDirectory, label).result

    /**
     * 同 [delegate]，但额外回传任务句柄——工具层要附一行统计（轮次/工具调用/耗时/token）时用。
     * 统计口径见 [statsFooter]；不需要统计的调用方继续用 [delegate]。
     */
    suspend fun delegateWithOutcome(
        task: String,
        parentSessionId: String,
        startingDirectory: String? = null,
        label: String? = null
    ): DelegateOutcome {
        refreshSettings()  // 每次委派前刷新设置，确保使用最新配置

        // ⚠️ 这里原本有一次「同类型去重」：同一轮里相同 AgentType 只能委派一次，重复的当场拒。
        // 它是 AgentType 那一层的衍生物——错误文案直接写着「Agent 类型 X 已有正在执行的任务」，
        // 而现在根本没有类型可判。留着它就等于凭空发明一套新的「身份」判据，
        // 那正是这次要消掉的冗余。并发本身另有闸门：maxConcurrentSubagents（排队而非拒绝）。
        val taskId = AgentTaskRegistry.nextId()
        val fork = parentSessionId.takeIf { it.isNotBlank() }?.let { SessionStateStore.forkAnchor(it) }
        val agentTask = AgentTask(
            id = taskId,
            task = task,
            parentSessionId = parentSessionId,
            startingDirectory = startingDirectory,
            forkSessionId = fork?.first,
            forkParentMessageId = fork?.second,
            label = label,
        )
        AgentTaskRegistry.register(agentTask)
        val agentName = agentTask.displayName()

        // 并行关闭时：同一时刻只允许一个子 Agent 在跑（CAS 占坑）。
        // 第一个占坑的成功执行；其余并发委派直接回报开关状态、跳过。
        // 判据按**本次派活的父会话**算：团队开关绑的是会话级预设，不是全局。
        val parallel = effectiveParallelFor(parentSessionId)
        if (!parallel) {
            if (!activeDelegateCount.compareAndSet(0, 1)) {
                val msg = parallelDisabledMessage(agentName)
                agentTask.status = AgentTaskStatus.SKIPPED
                agentTask.error = msg
                LogStore.w("AGENT", "[#$taskId] 并行关闭，跳过非首个委派: $agentName")
                AgentTaskRegistry.scheduleRemoval(taskId)
                return DelegateOutcome(buildParallelDisabledResult(agentName), agentTask)
            }
            return try {
                DelegateOutcome(runDelegated(agentTask, taskId), agentTask)
            } finally {
                activeDelegateCount.set(0)
            }
        }

        return DelegateOutcome(runDelegated(agentTask, taskId), agentTask)
    }

    /**
     * 子 Agent 通过 agent_complete 主动声明任务完成。写入当前任务的 completion 信号，
     * runAgent 检测到后立即结束并返回该结果。
     * @return 写入成功与否的提示（作为工具结果回传给 LLM）
     */
    fun completeCurrentTask(result: String): String {
        val t = currentTask ?: return """{"error": "当前没有正在运行的子 Agent 任务，无法完成"}"""
        t.completion = result
        LogStore.i("AGENT", "[#${t.id}] 子Agent 主动完成任务, 结果长度=${result.length}")
        return """{"ok": true, "info": "任务已完成，结果已回报"}"""
    }

    /**
     * 子 Agent 通过 agent_progress 推送进度信息。不结束任务，仅更新进度字段。
     * @param message 进度描述信息
     * @param progress 进度百分比（0-100），传 -1 表示无进度
     * @return 写入成功与否的提示
     */
    fun updateProgress(message: String, progress: Int): String {
        val t = currentTask ?: return """{"error": "当前没有正在运行的子 Agent 任务，无法更新进度"}"""
        val clampedProgress = if (progress in 0..100) progress else -1
        t.progress = clampedProgress
        t.progressMessage = message
        LogStore.i("AGENT", "[#${t.id}] 子Agent 进度更新: $progress% - $message")
        return """{"ok": true, "progress": $clampedProgress, "message": "$message"}"""
    }

    /**
     * 执行单个子 Agent 委派（被 delegate / delegateAsync / delegateWorkflow 四条路径复用）。
     *
     * 并发闸门在这里：四条路径全部汇入本函数，是唯一收口点（闸门放调用方就要写四遍，迟早漏）。
     *
     * ⚠️ 语义从「超限即拒绝」改为「超限即排队」。原实现 `if (now > limit) return error`，
     * 对 DAG 编排是致命的：`agent_workflow` 按层 `async` 全量并发，同层节点数超过上限时
     * 后面的节点**直接被判失败**，而它们本可以等前面的跑完。实测 5 步工作流里第 5 步
     * 必挂 —— 不是它有问题，是没排上队。
     *
     * 用「轮询等待」而非 Semaphore 的原因：上限来自设置页（agent_max_concurrent），
     * 运行中可改。Semaphore 的 permit 数在构造时固定，改设置要么重建（会泄漏正在持有的
     * permit）要么加一层间接计数；轮询无状态，天然跟随上限变化。
     */
    /**
     * 执行单个子 Agent 并在终态**投递完成通知**。
     *
     * @param notifyParent 是否把结果投进 [AgentResultInbox]（对齐 harness 的 `delivery`）。
     *   `delegate_to_agent` 传 true（模型下一轮收到结果）；`agent_workflow` 传 **false**——
     *   它是 caller 消费方，自己聚合各步结果统一返回，再通知一遍就是重复注入。
     */
    private suspend fun runDelegated(
        agentTask: AgentTask,
        taskId: Int,
        notifyParent: Boolean = true,
    ): String {
        val agentName = agentTask.displayName()
        // 并发上限直接取设置 agent_max_concurrent（0 = 不限制）；团队模式不设地板。
        val limit = maxConcurrentSubagents
        // limit <= 0 = 不限制
        if (limit > 0 && !awaitSubagentSlot(
                taskId = taskId,
                agentName = agentName,
                limit = limit,
            )
        ) {
            return """{"error": "排队等待并发槽位超时"}"""
        }
        try {
            agentTask.status = AgentTaskStatus.RUNNING
            // 不再用 withTimeout(timeoutMs) 把整段子 Agent 执行包成「墙钟总超时」——那样会把
            // 正在执行工具的耗时也算进去，一个在干活（调用工具）的子 Agent 会被误杀。
            // 超时改为 runAgent 内部的「空闲超时」：只在「连续输出正文且未调用任何工具」的
            // 空转期累计，工具执行期间不计时；达到上限由 runAgent 以 {"error": 执行超时} 正常返回。
            val result = runAgent(agentTask)
            agentTask.status = AgentTaskStatus.DONE
            agentTask.result = result
            remember(agentName, agentTask.task, result)
            LogStore.i("AGENT", "[#$taskId] $agentName 完成, 结果长度=${result.length}")
            return result
        } catch (e: Exception) {
            agentTask.status = AgentTaskStatus.FAILED
            val msg = "$agentName 执行失败: ${e.message}"
            agentTask.error = msg
            LogStore.e("AGENT", "[#$taskId] $msg")
            return """{"error": "$msg"}"""
        } finally {
            // 终态耗时在此统一回填：成功/失败/超时三条路径都会经过 finally，
            // 分支里各写一份必然漏掉某条（超时那条当初就没人写）。
            agentTask.durationMs = System.currentTimeMillis() - agentTask.createdAt
            // 用量记账：子 Agent 花掉的 token 要算到**父会话**头上。
            //
            // 为什么放在 finally 最前面：成功/失败/超时/取消四条路径都经过这里，
            // 而「失败的花费」同样是真金白银 —— 放在成功分支里就等于把失败的开销藏起来。
            // 不看团队开关：只要派了子 Agent 就有开销，与是否开团队无关。
            // tokens < 0 表示上游没报，记账入口会自己跳过（不能记 0 冒充已知）。
            recordUsage(agentTask)
            // 完成通知（harness 的 `delivery: 'parent'`）：一次性消费，模型下一轮自动看到。
            // 放在 finally —— 成功/失败/超时/取消四条路径都要通知，漏一条模型就会一直等下去。
            if (notifyParent) {
                // 团队模式下附一段任务板状态：派了活但队友没去认领时，主控原本只看到
                // 「派活成功」，以为在干（真机三轮测试里有两轮就是这样，主控毫无察觉）。
                // 必须在 releaseTeamTasksOf 之前取 —— 那个函数会把 in_progress 放回待认领，
                // 之后再看就永远「没占着任务」了。
                val boardNote = teamBoardReport(agentTask)
                // 失败原因：不能只给一句「执行失败」。主控要据此决定
                // 「重试 / 换个法子 / 拆小重派 / 别重试」，分不清就只能瞎猜。
                val stop = com.mcp.agent.AgentStopReason.of(agentTask)
                val stopNote = if (stop == com.mcp.agent.AgentStopReason.COMPLETED) "" else {
                    "\n\n<stop reason=\"" + stop.wire + "\">" + com.mcp.agent.stopReasonText(stop) + "</stop>"
                }
                val body = (agentTask.result ?: agentTask.error ?: "(无正文)") + stopNote + boardNote
                AgentResultInbox.publish(
                    sessionId = agentTask.parentSessionId,
                    taskId = taskId,
                    agentName = agentName,
                    // 预算用尽不是失败，但也绝不能叫「已完成」—— 主控会以为活干完了。
                    // 队友提问同理：它按 DONE 结算（结果要照常投递），但它**没干完**，
                    // 主控若看到「已完成」就会把这件事划掉 —— 真机上就是这么把话题结掉的。
                    status = when {
                        agentTask.needsDecision -> "等你决定"
                        agentTask.status == AgentTaskStatus.DONE -> "已完成"
                        agentTask.status == AgentTaskStatus.FAILED -> "失败"
                        agentTask.status == AgentTaskStatus.CANCELLED -> "已取消"
                        else -> agentTask.status.name
                    },
                    summary = body,
                )
            }
            // 子会话目录结算（对齐 harness 的 published children 终态登记）：
            // 台账 60s 后就被清掉，但目录要留得住——否则过一会儿 list_agents 就空了，
            // 模型既看不到自己起过什么，也没法 send_message 续聊。
            val settledSummary = (agentTask.result ?: agentTask.error ?: "")
                .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            // 失败时留现场（成功不留：结果本身就看得到）。
            // 哪些情况要留现场：失败、预算用尽、**被中断**（取消）。
            // 中断也要留：“我把它停了”很常见，而它停下时干到哪一步、点了什么，
            // 正是判断“该接手还是重派”的依据。成功则不留（结果本身就看得到）。
            val trace = if (agentTask.status != AgentTaskStatus.DONE) {
                agentTask.failureTrace
            } else {
                ""
            }
            AgentChildCatalog.markSettled(
                id = taskId,
                status = agentTask.status,
                failureTrace = trace,
                summary = settledSummary,
                subSessionId = agentTask.subSessionId,
                // 完整结果随目录落盘：台账 60s 后清空，历史子 Agent 的详情只能靠它。
                fullResult = agentTask.result ?: agentTask.error,
                // 传 of() 而不是让目录自己 fromStatus：只有 of() 认得「它在等我回答」，
                // 否则列表上仍会显示「已完成」，与结算通知的说法当场打架。
                stopReason = AgentStopReason.of(agentTask),
            )
            // 生命周期事件 subagent/end（对齐 harness lifecycle.ts:50）：与 Start 成对，
            // UI 靠它拿到「结束 + 原因」，不必轮询目录。放在 finally 里，四条路径都会发。
            AgentLifecycle.emit(
                AgentEvent.End(
                    taskId = taskId,
                    parentSessionId = agentTask.parentSessionId,
                    label = agentName,
                    agentName = agentName,
                    // 用 of() 而不是 fromStatus：只有 of() 认得「它在等我回答」这一档，
                    // 走 fromStatus 的话界面上仍然显示「已完成」—— 与结算通知的说法打架。
                    stopReason = AgentStopReason.of(agentTask),
                    summary = settledSummary,
                    subSessionId = agentTask.subSessionId,
                ),
            )
            // 未消费的追加指令就地丢弃：子 Agent 都没了，队列留着只会堆内存。
            AgentSteering.clear(taskId)
            // 重复提醒器同理：一次委派一个，任务结算了就该回收。
            dropRepeatReminder(taskId)
            // 它没做完的任务要放回板子：任务板没有失败态，不释放就永远卡在「进行中」。
            releaseTeamTasksOf(agentTask)
            // 释放并发槽（与 awaitSubagentSlot 成功时的 incrementAndGet 配对；
            // await 失败/抛异常时它已自行回滚，不会双减）
            if (limit > 0) runningSubagents.decrementAndGet()
            // 延迟清理（保留一段时间供查询，窗口内 agent_status 仍能查到结果）
            AgentTaskRegistry.scheduleRemoval(taskId)
        }
    }

    /**
     * 子 Agent 结算时把用量记到主控会话。
     *
     * 老路径（runDelegated）与新接缝路径（runSubagentLoop）都要经过这里；团队模式下
     * ChatBridge.subagentUsageTarget 会统一归到团队根（主控），不设预算上限。
     */
    private fun recordUsage(task: AgentTask) {
        com.mcp.ChatBridge.recordSubagentUsage(
            sid = task.parentSessionId,
            tokens = task.totalTokens,
            label = task.displayName(),
            seq = task.usageLiveSeq,
        )
    }

    /** 排队等待一个并发槽位。返回是否拿到槽位。
     *
     * 排队等待窗口复用 [timeoutMs]（设置 `agent_timeout_sec`），团队模式同样适用。
     * 超时返回 false，由调用方回报错误。
     */
    private suspend fun awaitSubagentSlot(taskId: Int, agentName: String, limit: Int): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var waited = false
        while (true) {
            val now = runningSubagents.incrementAndGet()
            if (now <= limit) return true
            runningSubagents.decrementAndGet()

            if (System.currentTimeMillis() >= deadline) {
                val msg = "等待并发槽位超时（上限 $limit，等待 ${timeoutMs / 1000}s 仍排不上）"
                LogStore.w("AGENT", "[#$taskId] $msg")
                return false
            }
            if (!waited) {
                waited = true
                LogStore.i("AGENT", "[#$taskId] $agentName 并发已满（$limit），排队等待")
            }
            kotlinx.coroutines.delay(SLOT_POLL_INTERVAL_MS)
        }
    }

    /**
     * 排队轮询间隔。100ms：槽位通常秒级释放，太长会让排队方多白等一轮。
     *
     * 用普通 val 而非 const：它声明在类体内（不是 companion object），const 在类体内不合法。
     */
    private val SLOT_POLL_INTERVAL_MS = 100L

    /**
     * 并行关闭时，为被跳过的委派生成回报给 LLM 的结果：说明开关状态，并提示仅执行了第一个。
     */
    private fun buildParallelDisabledResult(agentName: String): String {
        return JSONObject().apply {
            put("info", parallelDisabledMessage(agentName))
            put("parallel_enabled", false)
            put("agent", agentName)
        }.toString()
    }

    /** 并行关闭时被跳过委派的说明文案。 */
    private fun parallelDisabledMessage(agentName: String): String {
        return "「Agent 并行」开关当前为关闭状态（agent_parallel = false）。同一时刻仅允许一个子 Agent 运行，" +
            "本回合仅执行了第一个委派任务（$agentName），其余委派未执行。" +
            "如需多个子 Agent 并行执行，请在「设置 → 子 Agent 设置 → Agent 并行」中开启该开关，或改在后续回合逐个委派。"
    }

    /**
     * 当前执行中的子 Agent 深度（顶层主控为 0）。
     *
     * 供委派工具做深度预算判定：与 [AgentDepth.current] 取 max 是为兜住 ThreadLocal
     * 丢失的场景（工具执行会跨协程/线程恢复）。
     */
    fun currentAgentDepth(): Int = currentTaskTl.get()?.depth ?: 0

    /**
     * 当前这次工具执行属于哪个子 Agent 会话（照抄上游 exec.agent 的作用）。
     *
     * 读的是 [currentTaskTl]——它带 asContextElement 下传，工具在哪个线程跑都读得到发起方。
     * 主控链路恒为 null，调用方据此回落到前台会话上下文。
     */
    fun currentAgentSessionId(): String? = currentTaskTl.get()?.sessionId

    /** 当前子 Agent 是否处于只读 plan 模式（工具层据此硬校验评审者不可写）。 */
    fun currentAgentPlanOnly(): Boolean = currentTaskTl.get()?.planOnly == true

    /**
     * 给子 Agent 发消息（对齐 harness 的 send_message）。
     *
     * 两条语义分得很清：
     * - 还在跑 → **steer**：排进 [AgentSteering]，它在下一个轮次边界收到，不打断当前轮；
     * - 已结算 → **continuable**：用同一个子会话 id 再起一轮，等于接着聊。
     *
     * 续聊只在 DeepSeek 逆向后端可行：它有服务端会话态，复用 session id 就能接上历史；
     * OpenAI 兼容后端无状态、本仓也没落盘子会话历史——接不上就直说，不假装能聊。
     */
    fun sendMessageToChild(taskId: Int, text: String): String {
        val message = text.trim()
        if (message.isEmpty()) return """{"error": "消息内容为空"}"""
        val task = AgentTaskRegistry.get(taskId)
        val descriptor = AgentChildCatalog.get(taskId)
        if (task == null && descriptor == null) {
            return """{"error": "子 Agent #$taskId 不存在或已过期（任务台账只保留约 60 秒）"}"""
        }
        val alive = task != null &&
            (task.status == AgentTaskStatus.RUNNING || task.status == AgentTaskStatus.PENDING)
        if (alive) {
            val queued = AgentSteering.send(taskId, message)
            return "已把追加指令排入子 Agent #$taskId（当前待处理 $queued 条）。" +
                "它会在**下一个轮次边界**收到；正在跑的这一轮不会被打断。"
        }
        if (descriptor != null && descriptor.mode == ChildMode.UNKNOWN) {
            return """{"error": "子 Agent #$taskId 当前不可续聊（会话已失效），请重新委派"}"""
        }
        // 续聊能力判定：目录说了算（它才是跨进程的那份真相）。
        val resume = descriptor?.subSessionId ?: task?.subSessionId
        if (descriptor != null && !descriptor.continuable) {
            val why = if (descriptor.mode == ChildMode.UNKNOWN) "会话已失效（目录来自上一次进程）"
            else "当前后端无会话态（OpenAI 兼容后端无法复用子会话）"
            return """{"error": "子 Agent #$taskId 不可续聊：${why}。请重新委派"}"""
        }
        if (resume.isNullOrBlank()) {
            return """{"error": "子 Agent #$taskId 没有可复用的子会话，请重新委派"}"""
        }
        val parent = descriptor?.parentSessionId ?: task?.parentSessionId.orEmpty()
        val childDepth = descriptor?.depth ?: task?.depth ?: 1
        val newId = delegateAsync(
            task = message,
            parentSessionId = parent,
            startingDirectory = task?.startingDirectory,
            label = descriptor?.label ?: task?.label,
            depth = childDepth,
            resumeSessionId = resume,
        )
        return "子 Agent #$taskId 已结算，续聊已作为新任务 #$newId 启动（同一个子会话，结果仍会自动送达）。"
    }

    /**
     * 异步委派任务给子 Agent（立即返回，通过 agent_status 查询进度）。
     */
    fun delegateAsync(
        task: String,
        parentSessionId: String,
        startingDirectory: String? = null,
        label: String? = null,
        depth: Int = 0,
        resumeSessionId: String? = null,
        llmRoute: ChildLlmRoute? = null,
        outputJson: Boolean = false,
    ): Int {
        val taskId = AgentTaskRegistry.nextId()
        // 续聊（send_message）复用既有子会话，**不 fork 父会话**：子会话自己的历史就是
        // 上下文，再 fork 一次等于把父会话整段塞回去。
        val fork = if (resumeSessionId != null) null
        else parentSessionId.takeIf { it.isNotBlank() }?.let { SessionStateStore.forkAnchor(it) }
        val agentTask = AgentTask(
            id = taskId,
            task = task,
            parentSessionId = parentSessionId,
            startingDirectory = startingDirectory,
            forkSessionId = fork?.first,
            forkParentMessageId = fork?.second,
            label = label,
            depth = depth,
            resumeSessionId = resumeSessionId,
            llmRoute = llmRoute,
            outputJson = outputJson,
        )
        AgentTaskRegistry.register(agentTask)
        // 子会话身份登记（对齐 harness 的 published-children catalog）：list_agents 的数据源。
        // 只有 DeepSeek 逆向后端能续聊（有服务端会话态），OpenAI 无状态则诚实地标 one-shot。
        val canResume = auth.getBackend() == BackendType.DEEPSEEK_REVERSE
        AgentChildCatalog.publish(
            taskId, label, parentSessionId, depth,
            continuable = canResume,
            // 任务摘要随目录落盘：会话列表靠它显示「委派Agent打印你好」这种人类可读标题，
            // 而不是「子Agent #12」。
            taskText = task,
        )

        val job = scope.launch {
            // 深度预算随协程下传：子 Agent 内部再委派时 AgentDepth.current() 就是它自己的深度。
            withContext(AgentDepth.element(depth)) {
                refreshSettings()
                // 与 delegateWithOutcome 同一个判据来源（父会话预设 + 用户开关）。
                val parallel = effectiveParallelFor(parentSessionId)
                // 并行关闭时：同一时刻只允许一个子 Agent 在跑（CAS 占坑）。
                if (!parallel && !activeDelegateCount.compareAndSet(0, 1)) {
                    val msg = parallelDisabledMessage(agentTask.displayName())
                    agentTask.status = AgentTaskStatus.SKIPPED
                    agentTask.error = msg
                    LogStore.w("AGENT", "[#$taskId] 并行关闭，跳过异步委派: ${agentTask.displayName()}")
                    AgentTaskRegistry.scheduleRemoval(taskId)
                    return@withContext
                }
                try {
                    runDelegated(agentTask, taskId)
                } finally {
                    // 与上面取坑的判据**必须同源**（effectiveParallel）：
                    // 一边按旧值占坑、另一边按新值放坑，会让计数永久漂移，
                    // 之后所有委派都排不上队。
                    if (!parallel) activeDelegateCount.set(0)
                    AgentTaskRegistry.detachJob(taskId)
                }
            }
        }
        AgentTaskRegistry.attachJob(taskId, job)
        return taskId
    }

    /**
     * 工作流委派：直接执行单个子 Agent（不受「Agent 并行」开关限制）。
     * 供 `agent_workflow` 工具在 DAG 的同一层并发调用多个子 Agent。
     */
    suspend fun delegateWorkflow(
        task: String,
        parentSessionId: String,
        startingDirectory: String? = null,
        label: String? = null
    ): String {
        val taskId = AgentTaskRegistry.nextId()
        val fork = parentSessionId.takeIf { it.isNotBlank() }?.let { SessionStateStore.forkAnchor(it) }
        val agentTask = AgentTask(
            id = taskId,
            task = task,
            parentSessionId = parentSessionId,
            startingDirectory = startingDirectory,
            forkSessionId = fork?.first,
            forkParentMessageId = fork?.second,
            label = label,
        )
        AgentTaskRegistry.register(agentTask)
        // workflow 是 caller 消费方：结果由工作流聚合返回，抑制完成通知（见 runDelegated 的 KDoc）。
        return runDelegated(agentTask, taskId, notifyParent = false)
    }

    /**
     * 把本轮请求的形状压成一行诊断串（后端/模型/工具集/消息序列）。
     *
     * 为什么需要：上游 400 的正文往往只有 `invalid request`，不带任何定位信息；
     * 而子 Agent 的失败**与任务内容无关**、每轮必现，只可能出在请求结构上。
     * 附在错误文本里（AGENTS.md §1.4：错误必须可读），排查就不用再回头捞日志。
     */
    /**
     * 子 Agent 统计摘要（唯一口径）。delegate_to_agent 的结果尾部与 agent_status 都调它。
     * usage 未知时整项省略——报0 等于谎报。
     */
    fun statsFooter(t: AgentTask): String = statsFooter(t.rounds, t.toolUseCount, t.durationMs, t.totalTokens)

    private fun describeRequestShape(
        backend: BackendType,
        tools: List<com.mcp.toolbox.ToolDef>,
        messages: List<com.mcp.llm.ChatMessage>,
    ): String {
        val shape = messages.joinToString(",", "[", "]") { m ->
            val calls = m.toolCalls
            val body = if (!calls.isNullOrEmpty()) "tool_calls=" + calls.size else "len=" + (m.content?.length ?: 0)
            m.role + ":" + body
        }
        val model = if (backend == BackendType.OPENAI) " model=" + auth.getOpenAIModel() else ""
        val toolNames = tools.joinToString(",") { it.name }
        // 结构校验：违规名 + 统计一次给全。上游只回一句 invalid_request_error，
        // 不指出位置；把「哪条规则、哪个下标」带回来，才有一轮定位的机会。
        // 诊断里的 cacheControl 只反映「这次请求会不会带断点字段」；断点开关已随设置页下线，
        // 恒为 false（缓存本身由上游按前缀自动做，与此无关，见 docs/prefix-cache.md）。
        val lint = com.mcp.llm.MessageSequenceLint.diagnose(messages, promptCacheEnabled = false)
        val lintTxt = if (lint.ok) "none" else lint.violations.joinToString(";")
        // tools 的**实际 JSON 体积**与开头片段：上游 400 的第二大类原因是 tools schema
        // （字段名不被接受 / required 不合法 / 体积超限）。只报工具名不够定位。
        val toolsJson = runCatching { com.mcp.toolbox.ToolCompiler.toOpenAiTools(tools) }.getOrElse { "<serialize-failed>" }
        val toolsHead = toolsJson.take(240).replace('\n', ' ')
        // 首条非 system 消息的 role：OpenAI 兼容端点要求以 user 起头，
        // 这一项曾经就是子 Agent 全线 400 的真凶（快照以 assistant(tool_calls) 起头）。
        val firstRole = messages.firstOrNull { it.role != "system" }?.role ?: "none"
        // 双引号会破坏外层 JSON 信封，统一换成单引号。
        return ("backend=" + backend.name + model +
            " tools=[" + toolNames + "] toolsChars=" + toolsJson.length +
            " lint=" + lintTxt +
            " stats=[" + lint.stats.entries.joinToString(" ") { it.key + "=" + it.value } + "]" +
            " msgs=" + messages.size + shape +
            " toolsHead=" + toolsHead).replace('"', '\'')
    }

    /** 查询任务状态 */
    fun getTaskStatus(taskId: Int): AgentTask? = AgentTaskRegistry.get(taskId)

    /** 列出所有活跃任务 */
    fun listActiveTasks(): List<AgentTask> = AgentTaskRegistry.list()

    /** 取消任务（真正取消协程，而非仅修改状态） */
    fun cancelTask(taskId: Int): Boolean {
        val task = AgentTaskRegistry.get(taskId) ?: return false
        if (task.status == AgentTaskStatus.RUNNING || task.status == AgentTaskStatus.PENDING) {
            task.status = AgentTaskStatus.CANCELLED
            task.error = "已取消"
            // 协程取消杀不掉正在跑的 run_code（Rhino 在独立线程上同步执行）。
            // 显式请求**它自己会话**的协作式取消，否则中断后工具还在跑。
            task.subSessionId?.takeIf { it.isNotBlank() }?.let {
                com.mcp.ptc.PtcCancellation.request(it)
            }
            AgentTaskRegistry.detachJob(taskId)?.cancel()
            return true
        }
        return false
    }

    /**
     * 把子 Agent 的关键产出写入共享记忆（FIFO，容量受限）。
     *
     * 条目按 [AgentMemoryEntry.label] 索引——AgentType 那一层下线后，label 是子 Agent
     * 唯一的自报名，也是唯一能说清「这条记忆是谁的」的东西。
     */
    private fun remember(label: String, task: String, result: String) {
        val entry = AgentMemoryEntry(
            label = label,
            taskSummary = task.replace(Regex("\\s+"), " ").trim().take(120),
            resultSummary = result.replace(Regex("\\s+"), " ").trim().take(400)
        )
        sharedMemory.add(entry)
        while (sharedMemory.size > maxMemoryEntries.coerceAtLeast(1)) sharedMemory.poll()
    }

    /** 生成共享记忆的简洁摘要（注入到新委派子 Agent 的系统提示词）。 */
    private fun sharedMemoryBrief(): String {
        val entries = sharedMemory.toList()
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { e ->
            "- [${e.label}] ${e.taskSummary} → ${e.resultSummary}"
        }
    }

    /**
     * 释放运行时实例。
     *
     * ⚠️ 不要再 `scope.cancel()`：scope 已是进程级的 [AgentTaskRegistry.taskScope]，
     * 在这里取消会把**所有**正在跑的后台子 Agent 静默杀掉（包括与本实例无关的那些），
     * 而它们的 task_id 会留在台账里、再也查不到终态——后台委派就此静默失效。
     * 需要提前停止某个后台任务时，唯一入口是 `agent_cancel`。
     */
    fun destroy() {
        LogStore.i("AGENT", "运行时实例已释放；后台子 Agent 为进程级任务，继续运行（台账见 AgentTaskRegistry）")
    }

    // ──────────────────────────────────────────────
    //  Private: Agent Runner
    // ──────────────────────────────────────────────

    /**
     * **新接缝的裸执行入口**（供 `com.mcp.agent.subagent.OrchestratorAgentFactory` 调用）。
     *
     * 只做两件事：检查 DeepSeek 登录、把当前任务登记进 `currentTaskTl`（让
     * `agent_complete` / `agent_progress` 写得到信号），然后原样交给 `runAgentInner`。
     *
     * 刻意**不碰**台账、目录、并发槽、结算通知——那些已经由
     * `com.mcp.core.subagent.SubagentManager` 接管，两边各做一份会打架。
     *
     * ⚠️ 这是新增的**适配入口**，不是对执行体的修改：`runAgentInner` 一行没动。
     * 老的 `delegateAsync` / `delegateWorkflow` 两条路径暂时还在（Phase 6 收口时下线），
     * 它们走各自的台账，互不干扰。
     */
    internal suspend fun runSubagentLoop(task: AgentTask): String {
        val token = auth.getToken()
        if (token.isNullOrEmpty() && auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            return """{"error": "未登录，无法创建子 Agent 会话"}"""
        }
        val prevTask = currentTaskTl.get()
        currentTaskTl.set(task)
        // ⚠️ 深度必须一起下传。
        //
        // 老路径 `delegateAsync` 有 `withContext(AgentDepth.element(depth))`，而这条新接缝
        // 入口当初只写了 currentTaskTl —— 于是子 Agent 里 `AgentDepth.current()` 恒为 0，
        // `parentDepth = 0` → 每次派活都被算成「第一层」，深度上限形同虚设：
        // 子 Agent 可以一路往下派，每一跳都觉得自己是第一层。
        //
        // 团队模式下这个洞更容易被踩到：任务板与 ask_parent 现在真的能用了，
        // 子 Agent 更可能主动去派活。
        try {
            return kotlinx.coroutines.withContext(AgentDepth.element(task.depth)) {
                runAgentInner(task, token.orEmpty())
            }
        } finally {
            currentTaskTl.set(prevTask)
            // subagent 工具走的是这条接缝（SubagentManager 激活），结算时也必须记用量，
            // 否则主控看板只看到实时预览、最终累计永远少这笔。成功/失败/取消都经过 finally。
            recordUsage(task)
        }
    }

    /**
     * 执行子 Agent 的完整工作流：
     * 1. 创建独立 DeepSeek 会话
     * 2. 构建 Agent 专属提示词（系统提示词 + 工具清单 + 任务）
     * 3. 发送消息，消费 SSE 流
     * 4. 遇到工具调用 → 执行 → 续聊 → 直到 LLM 返回最终文本
     */
    private suspend fun runAgent(task: AgentTask): String {
        // DeepSeek 逆向后端依赖服务端会话态，必须有 token；OpenAI 兼容后端无会话态、
        // 凭据只是 Base URL / API Key，不该要求 DeepSeek 登录——否则选 OpenAI 的用户
        // 一委派子 Agent 就会拿到「未登录」。token 在下游只用于 DeepSeek 建会话（见
        // runAgentInner 的 backend 分支），OpenAI 下传空串是安全的。
        val token = auth.getToken()
        if (token.isNullOrEmpty() && auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            return """{"error": "未登录，无法创建子 Agent 会话"}"""
        }

        // 登记当前任务（agent_complete 工具写入完成信号），退出时还原。
        // 存旧值而非直接置 null：将来若出现嵌套委派，外层任务不能被内层的 finally 清掉。
        val prevTask = currentTaskTl.get()
        currentTaskTl.set(task)
        try {
            return runAgentInner(task, token.orEmpty())
        } finally {
            currentTaskTl.set(prevTask)
        }
    }

    /**
     * 本次子 Agent 是否开启思考：**跟随主 Agent 当前会话的开关**。
     *
     * 此前三处硬编码 `thinkingEnabled = false`，由此产生两个真实故障：
     *  1. **出站字段不一致**：fork 快照会回放主会话的 `thinking`（实测某会话 1084 条assistant
     *     里有 8 条带 thinking），而出站只按「消息有没有 reasoning」决定是否发
     *     `reasoning_content` —— 于是在一个**关着思考**的请求里发出思考字段，上游当异常字段拒收，
     *     只回一句 `invalid request`，表现为「无论委派什么任务、所有子 Agent 全部失败」。
     *  2. **能力被偷走**：用户在界面上开了思考，子 Agent 却在无脑模式下干活，复杂审计/推理
     *     任务质量明显下降，而设置项看上去是「生效」的。
     *
     * 跟随主 Agent 同时解决这两点：开了就一起开（出站字段与请求一致），没开就都不开。
     *
     * 取不到会话状态时（子 Agent 由后台任务/渠道发起，没有前台会话）退化为 false——
     * 与旧行为一致，且此时也没有历史 thinking 可回放。
     */
    private fun followMainThinking(parentSessionId: String): Boolean {
        val sid = parentSessionId.takeIf { it.isNotBlank() } ?: return false
        // 内存态优先：用户点开关时立刻同步到这里，它是最新的。
        SessionStateStore.states[sid]?.let { return it.lastThinkingEnabled }
        // 内存里没有这个会话（子 Agent 由后台任务 / 渠道发起，或该会话态已被淘汰）→ 回落**磁盘**。
        //
        // 只读内存会让「主会话明明开着思考、子 Agent 却无脑干活」，且没有任何日志能解释原因——
        // 这类静默降级最难查。ChatSession.thinkingEnabled 是落盘的事实源（见 core 的 ChatSession），
        // 读它才能让「跟随」在冷启动路径上也成立。
        //
        // 读盘失败一律按 false：宁可少思考，也不能因为一次 IO 异常把整次委派搞挂。
        return runCatching {
            val tag = com.mcp.data.LocalStore.backendTag(auth.getBackend())
            com.mcp.data.LocalStore.loadSessions(context, tag)
                .firstOrNull { it.id == sid }
                ?.thinkingEnabled
                ?: false
        }.getOrDefault(false)
    }

    /**
     * 子 Agent 继承**父窗口**的模型偏好。
     *
     * 与 [followMainThinking] 同一口径：父窗口有自己的模型，子 Agent 不该拿全局默认。
     * 取不到（无前台会话 / 父窗口未固化模型）时回落全局 active profile，与旧行为一致。
     */
    /**
     * 父窗口的模型档案：子 Agent 的 model / baseUrl / apiKey 必须同源，
     * 否则会出现「模型是 A 家的、请求打到 B 家网关」（上游报 Model xxx isn't included in ...）。
     */
    private fun profileOfParent(parentSessionId: String): com.mcp.deepseek.OpenAIProfileConfig? {
        val sid = parentSessionId.takeIf { it.isNotBlank() } ?: return null
        val profiles = auth.getOpenAIProfiles()
        val pid = SessionStateStore.states[sid]?.modelProfileId.orEmpty()
        if (pid.isNotBlank()) profiles.firstOrNull { it.id == pid }?.let { return it }
        val name = SessionStateStore.states[sid]?.model.orEmpty()
        if (name.isNotBlank()) profiles.firstOrNull { it.model == name }?.let { return it }
        return null
    }

    /**
     * 本次子 Agent 的思考**强度**（low/medium/high/xhigh）。
     *
     * 与 followMainThinking 正交：那个决定「开不开」，这个决定「开的话开到多猛」。
     * 优先级与模型路由同一口径（见 profileOfParent）：
     *  1. 委派时显式点名（委派工具的 reasoning_effort，经 ChildLlmRoute 传下来）；
     *  2. **换了模型**时新模型所在档案的档位（档位是挂在模型上的旋钮，换模型就该跟着走）；
     *  3. 父窗口档案的档位——子 Agent 跑的是父窗口的活，强度也该同源；
     *  4. 全局 active 档案。
     *
     * 具体取舍放在 [resolveChildReasoningEffort]（纯函数、有单测），这里只负责凑齐四档候选。
     *
     * 换模型但不点名档位时，ChildAgent.resolveChildAgentOptions 会把继承来的值清空
     *（档位是挂在特定模型上的旋钮），此时这里回落到父窗口档位：关闭思考时这个值根本
     * 不下发，开着思考时用父窗口档位也不会把子 Agent 抬得比主控更高。
     */
    private fun followMainReasoningEffort(parentSessionId: String, route: ChildLlmRoute?): String {
        val parentModel = modelOfParent(parentSessionId)
        // 换了模型 → 档位跟着新模型走：优先取**该模型所在档案**的档位。
        // 取不到（模型名不在任何档案里，例如网关别名）才回落全局 active 档案。
        val fromTargetProfile = if (route?.switchesModelFrom(parentModel) == true) {
            auth.getOpenAIProfiles().firstOrNull { it.model == route.model }?.reasoningEffort
        } else null
        return resolveChildReasoningEffort(
            explicit = route?.reasoningEffort,
            targetModelEffort = fromTargetProfile,
            parentEffort = profileOfParent(parentSessionId)?.reasoningEffort,
            globalEffort = auth.getOpenAIReasoningEffort(),
        )
    }

    private fun modelOfParent(parentSessionId: String): String {
        val sid = parentSessionId.takeIf { it.isNotBlank() }
        val perWindow = sid?.let { SessionStateStore.states[it]?.model?.takeIf { v -> v.isNotBlank() } }
        return perWindow ?: auth.getOpenAIModel()
    }

    private suspend fun runAgentInner(task: AgentTask, token: String): String {
        // 子 Agent 的自报名：委派时模型给的 label，没有就用「子Agent #id」。
        // 它取代了此前 AgentType.displayName 的位置——日志、结算通知、UI 都用它。
        val agentName = task.displayName()
        // 工具执行作用域。
        //
        // ⚠️ 关键修复（死锁）：**不能**用 `SupervisorJob(parentJob)` 把工具作用域挂在
        // 当前协程（runDelegated 的 Job）下。原因：
        //   - 结构化并发下，parent 协程「完成」前必须等所有 child 结束；
        //   - runAgentInner 收到 agent_complete 后 `return`，其 parent（runDelegated）要收尾，
        //     而收尾需等 toolLaunchScope 里刚 complete 的 executeFilteredTool 协程退出；
        //   - 该协程又跑在 parent 的调度栈里 → 互相等待 → **永久卡死**。
        // 现象：日志停在「第 N 轮工具完成」后再无输出，子 Agent 结果永远回不到主 Agent。
        //
        // 改为**独立 SupervisorJob**（不与调用方结构化耦合），并由 finally 主动 cancel：
        //  - 工具协程不再阻塞 parent 的 return；
        //  - 正常结束 / 空闲超时 / 异常都会触发 finally → cancel 掉仍在跑的工具协程（不泄漏）；
        //  - SupervisorJob 仍保证单工具失败不影响兄弟工具。
        // ⚠️ asContextElement 必须在这里显式挂上：子 Agent 的工具协程由本 scope 派生，
        // 不挂则它们看不到 currentTaskTl，agent_complete 会误报「没有正在运行的任务」。
        val toolLaunchScope = CoroutineScope(
            currentCoroutineContext() + SupervisorJob() + currentTaskTl.asContextElement() +
                AgentRunSignal.element()
        )

        // 1) 子 Agent 会话：优先 fork 主会话锚点（同会话 + 同消息 id → 服务端消息树建兄弟分支），
        //    于是子 Agent 继承主会话上下文、又不污染主链。拿不到锚点才新建会话（与旧行为一致）。
        val backend = auth.getBackend()
        var subSessionId: String? = null
        var parentMessageId: String? = task.forkParentMessageId
        // fork 锚点（本轮 user 消息 id）。非空 = 走 fork：**首轮必须用 edit_message**，
        // 因为「兄弟分支」只能由「编辑那条 user 消息」表达，见下方调度点注释。
        var forkAnchorId: String? = null
        if (backend == BackendType.DEEPSEEK_REVERSE) {
            // 续聊（send_message 的 continuable 语义）：复用既有子会话，既不 fork 也不新建——
            // 子会话自己的历史就是上下文，重建会话等于把过去那一段丢掉。
            val resume = task.resumeSessionId?.takeIf { it.isNotBlank() }
            val fork = task.forkSessionId?.takeIf { it.isNotBlank() }
            if (resume != null) {
                subSessionId = resume
                parentMessageId = null
                forkAnchorId = null
                LogStore.i("AGENT", "[#${task.id}] $agentName 续聊子会话 $resume, 追加指令: ${task.task.take(80)}")
            } else if (fork != null) {
                subSessionId = fork
                forkAnchorId = parentMessageId
                LogStore.i("AGENT", "[#${task.id}] $agentName fork 主会话 $fork @ ${parentMessageId ?: "-"}, 任务: ${task.task.take(80)}")
            } else {
                subSessionId = DeepSeekApi.createSession(token)
                LogStore.i("AGENT", "[#${task.id}] $agentName 新建会话: $subSessionId, 任务: ${task.task.take(80)}")
            }
        } else {
            LogStore.i("AGENT", "[#${task.id}] $agentName OpenAI 后端, 任务: ${task.task.take(80)}")
        }
        task.subSessionId = subSessionId
        // 生命周期事件 subagent/start（对齐 harness lifecycle.ts:49）：
        // 在子会话真正建立后才发——失败就不该有 start，否则 start/end 配不上对。
        AgentLifecycle.emit(
            AgentEvent.Start(
                taskId = task.id,
                parentSessionId = task.parentSessionId,
                label = agentName,
                agentName = agentName,
                agentDisplayName = agentName,
                depth = task.depth,
                subSessionId = subSessionId,
            ),
        )
        // 2) 构建 Agent 专属系统提示词 + 工具清单（按后端分支：OpenAI 走原生 function calling JSON，
        //    DeepSeek 走行式协议）
        // 工具面：**与主 Agent 同一份**（toolbox.all()）。
        //
        // 此前这里按 AgentType.allowedTools 过滤（如 EXPLORE 只放行 read_file / web_search / …），
        // 于是子 Agent 成了主 Agent 的一个**残缺副本**。活证据：委派「打印你好」跑出来的却是
        // Explore Agent，它想调 run_bash，被白名单当场拒，只能改用 run_code 忙等待。
        // 工具白名单是这次要消掉的第三处冗余；连带把 PTC 折叠下「直调被拒 / run_code 也被拒」
        // 的死局一并消失——那条死局本身就是白名单制造出来的。
        //
        // PTC 呈现折叠：模型直接可见工具只剩 run_code，其余走程序内 tools 对象。
        // 按**这个子 Agent 所属父会话**的预判 PTC（团队模式下会话预设可能与全局不同）：
        // 读全局会让折叠/直调门控按另一个模式走，子 Agent 于是被按错的协议约束。
        val ptcActive = activePresetFor(task.parentSessionId)?.ptc == true
        // 委派深度预算（对齐 harness delegationDepth）：还有剩余层数时，子 Agent 才拿得到委派工具。
        // 此前是靠 allowedTools 白名单「碰巧」没有这些工具——工具凭空消失，模型无从判断
        // 「没这个能力」还是「这一刻不该用」，于是反复试或直接放弃。
        // 工具名必须与新接缝的工具面**逐字一致**：工具面在 a011ff3e 换过一轮，
        // 这里还留着旧名，于是深度预算注入既拿不到新的委派工具，又注入了几个
        // 早已下线的名字（list_subagent_types 已随 AgentType 那一层下线）——
        // 子 Agent 既不能委派，也看不出「为什么不能」。
        val delegationToolNames = setOf(
            "subagent", "agent_workflow", "list_agents",
            "send_message", "agent_status", "interrupt_agent", "wait_agent",
        )
        // ── 子 Agent 的工具面：**继承父会话的组合**，不做任何削减 ──
        //
        // 照抄 harness 的 applyChildComposition：没显式选预设时，
        // childCtx.get("agentPresets")?.composeFrom(childCtx, parent.ctx) ——
        // 也就是「子 Agent 用父 Agent 当前那套组合」，包括预设与工具面。
        //
        // 此前这里塞了一份手挑的执行类白名单（WORKER_EXECUTION_TOOLS）：只有
        // read_file / run_bash / run_code 那二十来个名字，父会话里的技能工具、
        // 插件工具、记忆、待办、浏览器、MCP 一个都拿不到。后果不是「更安全」，
        // 而是「父会话能做的事，子 Agent 做不了」。
        //
        // 现在直接取**父会话自己的桶**：它已经过「用户工具开关 ∩ 本会话预设白名单」，
        // 父会话看到什么，子 Agent 就看到什么；PTC 下就是同一套折叠面。
        val parentSid = task.parentSessionId.takeIf { it.isNotBlank() }
        val parentSurface = parentSid?.let {
            runCatching { com.mcp.composition.SessionToolboxes.forSession(it).all() }.getOrNull()
        }
        val baseTools = (parentSurface?.takeIf { it.isNotEmpty() } ?: toolbox.all()).distinctBy { it.name }
        // 深度预算：还有剩余层数时，把派活工具**补**进来（对齐 harness delegationDepth）。
        // 直接按名字从目录取，而不是「从父会话桶里筛」：父会话没开团队时桶里没有这些工具，
        // 子 Agent 却仍然需要能继续往下分。
        val delegationDefs = if (task.depth < AgentDepth.maxDepth) {
            delegationToolNames.mapNotNull { runCatching { catalogRef?.get(it) }.getOrNull() }
        } else {
            emptyList()
        }
        val depthTools = (baseTools + delegationDefs).distinctBy { it.name }
            // 计划模式：把写类工具从工具面里剔掉。
            //
            // 理由：模型看不到的工具它不会去调。只靠派发层拦，模型会先花一轮去试、碰到拒绝再换路，
            // 既浪费 token 又容易让它以为「这个工具坏了」。两道闸各管一半：
            // 工具面缩小试错，派发层兵底 run_code 里的子调用。
            // 派活工具也要一起剔：它们不写文件，但能派一个不受计划态约束的孙子。
            // 只在派发层拦是不够的：模型看得到就会去试，碰了拒才换路，白烧一轮。
            .let {
                if (!task.planOnly) it
                else it.filterNot { d ->
                    com.mcp.core.tool.ToolGroups.isBlockedInPlanMode(d.name)
                }
            }
        // PTC 下必须能看见 run_code 入口本身（它可能不在父会话桶里，例如父会话是完整模式）。
        val effectiveTools = if (ptcActive && depthTools.none { it.name == com.mcp.ptc.RUN_CODE_TOOL }) {
            depthTools + listOfNotNull(catalogRef?.get(com.mcp.ptc.RUN_CODE_TOOL))
        } else {
            depthTools
        }
        // 子 Agent 上下文：需要 agent_complete/agent_progress 直调（终止/进度协议），传 true。
        // 与主链路同一份稳定化（按名字排序 + 描述去时间戳）：子 Agent 的 system 里放着工具清单，
        // 顺序一变整段前缀就失去缓存，且和主会话的工具序也会对不上。见 docs/prefix-cache.md②。
        // 子 Agent 的提问通道：把 ask_parent 补进工具面。
        //
        // 不靠父会话桶里有没有它（ask_user 在里面，但子 Agent 用不了）；子 Agent 不能问人，
        // 遇到模糊只能瞎猜，猜错了代价比多跑一次大得多。
        val withAsk = if (effectiveTools.any { it.name == "ask_parent" }) effectiveTools
            else effectiveTools + listOfNotNull(catalogRef?.get("ask_parent"))
        // 清单与 SDK 段都在子 Agent 的 system 里：先按名字排序，再抹掉描述里的日期/时刻。
        // 只稳 tools 参数不够 —— 清单顺序随父会话桶插入序、描述随构建时间变化，都会让
        // 整段 system 前缀断掉（见 stableToolDescriptions / docs/prefix-cache.md②）。
        val stableTools = com.mcp.core.tool.stableToolDescriptions(withAsk.sortedBy { it.name })
        val modelFacingTools = com.mcp.core.tool.stableModelTools(
            stableTools, ptcActive, includeAgentControls = true,
        )
        val tools: String
        // 清单列的是「你能用到的工具」，口径是 **withAsk**，不是下发的 modelFacingTools。
        //
        // 为什么：PTC 下 modelFacingTools 只剩 run_code + agent_complete/agent_progress，
        // 而子 Agent 真正能用的是「run_code 程序内 tools.xxx」能调到的那一套 = withAsk。
        // 用 modelFacingTools 会把 ask_parent / 任务板 / read_file 全部从清单里抹掉，模型只能猜。
        val toolInventory = stableTools.joinToString("\n") {
            "- `${it.name}` — ${it.description.replace("\n", " ").take(160)}"
        }
        val systemContent = buildString {
            // 身份段：与主 Agent **同一份**（system_prompt 模板 + Agent.md + 技能清单 + MCP 清单）。
            // 此前这里是 agentDef.systemPrompt —— 每个 AgentType 一份手写人格，与主 Agent 那份
            // 天然分叉；提示词分歧是这次要消掉的第二处冗余。identityBlock 内部转调主链路同一个
            // 函数（AGENTS.md §1.2），不会各写一份。
            // subagentCapable：与工具注册同一口径（[AgentCapability]）。
            // 子 Agent 只会跑在支持委派的后端上（委派工具没注册的地方根本到不了这里），
            // 传 true 让身份段保留「多 Agent 协作」那节 —— 那是子 Agent 自己的分工说明。
            // 身份段不再写入起始目录：目录已在本提示词尾部的「开始目录」段给出。
            // 起始目录每个任务不同，写进身份段会让所有子 Agent 的 system 从那一行起分叉，
            // 彼此（及与主控）都无法复用前缀缓存；移到尾部后身份段逐字节共享。
            append(
                promptComposer.identityBlock(
                    workspaceDir = null,
                    ptcActive = ptcActive,
                    subagentCapable = true,
                    workspaceInSystem = false,
                )
            )
            // 团队协作说明（**队员版**）：主控那一段说的是「你负责拆活派活」，对队员是错的。
            //
            // 这段原先完全缺席：团队说明只注入主控提示词，子 Agent 的另一条组装路径没有它。
            // 后果是队友看得到 team_task_* 工具但不知道那是干什么的 —— 只能靠派活时
            // 在任务描述里手写流程才跑得通；换成用户随口一句话，队友就不会碰任务板。
            //
            // 判据与主控侧同一个（会话级团队开关 + 后端能派活），不另造一份。
            // 失败归类的处置建议：子 Agent 自己也会派活，也需要知道队友倒下后怎么办。
            if (com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())) {
                append("\n\n")
                append(com.mcp.core.prompt.SUBAGENT_STOP_GUIDANCE)
            }
            if (com.mcp.ChatBridge.isTeamMode(task.parentSessionId) &&
                com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())
            ) {
                append("\n\n")
                append(com.mcp.core.prompt.TEAM_MEMBER_POLICY_TEXT)
                val snapshot = teamStartupSnapshot(task.parentSessionId, task.sessionId)
                if (snapshot.isNotBlank()) {
                    append("\n\n")
                    append(snapshot)
                }
            }
            append("\n\n## 你当前可调用的工具（以下为权威清单）\n")
            // 计划态必须有一句明说：否则模型只能从「工具清单里怎么没有 write_file」去猜，
            // 然后猜成「工具坏了」或「我该先问一下」，两种都不是要的结果。
            if (task.planOnly) {
                append("\n\n## 你处于计划模式（只读）\n\n")
                append("你只能读和查：不能改文件、不能跑会落盘的命令、也不能再派活。\n\n")
                append("把你查清楚的事实与你建议的做法写进交付正文，说清每一步要改哪个文件、为什么。\n")
                append("需要真正动手时，交付上去后由主控决定是否执行。\n")
                if (com.mcp.ChatBridge.isTeamMode(task.parentSessionId)) {
                    append("\n若你是被主控派来做**独立评审**的：允许用 `team_review_verdict` 提交 approve / reject " +
                        "（它只改任务评审状态、不改产物）；文件写操作仍然禁止。\n")
                }
            }
            append(toolInventory)
            if (backend == BackendType.OPENAI) {
                // OpenAI：原生 function calling，工具定义经 tools 参数传递，模型按原生协议输出
                tools = ToolCompiler.toOpenAiTools(modelFacingTools)
                append("\n\n工具调用通过原生 function calling 完成：当需要工具时，直接输出 tool_calls（系统已配置 tools 数组），不需要在正文里手写 JSON。拿到工具结果后继续推理，直到任务完成输出最终回复。\n\n")
            } else {
                // DeepSeek：中文四行协议（LINE 档现协议，旧行式已彻底弃用）
                // 清单必须与 effectiveTools 一致：PTC 下只有它含 run_code，照抄 depthTools
                // （全部业务工具）等于教模型去撞 dispatch 的折叠拒绝。
                // 只用「模型可直调」集合：PTC 折叠后 = run_code + 流程控制工具（agent_complete/agent_progress）。
                // 此前用 effectiveTools（含全部业务工具），等于告诉模型「这些都能直调」——
                // 模型于是把 agent_complete 当普通工具（甚至包进 run_code）调用，链路错乱。
                // 与 OpenAI 分支的 modelFacingTools 保持一致。
                tools = ToolCompiler.toProtocolTools(modelFacingTools)
                append("\n\n工具调用格式（中文四行协议）\n\n")
                append("调用时按「中文四行协议」输出：四个标签「这是调用 / 轮次 / 数据 / 作用」各自独占一行、顶格写，值写在标签下一行，不要用 ``` 代码围栏包裹（围栏内的调用一律视为示例、不会执行）。\n")
                append("这是调用\n工具名\n轮次\ncall_1\n数据\n{\"参数名\": 值, ...}\n作用\n一句话说明\n")
                append("「数据」段是**一个完整的参数 JSON 对象**：全部参数都写在这里，按 JSON 规则转义（字符串加双引号、换行用 \\n）；多行内容不要写成「参数名: 值」，也不要用 `<<< >>>` 定界块。\n\n")
                append("规则：\n")
                append("- 只有【真实】的工具调用才输出「这是调用」段；解释、演示、示例里的调用每行前加 // 前缀（如 // 这是调用），带 // 的行不会被系统执行\n")
                append("- 「这是调用」下一行是工具名，必须是工具清单中的工具名；「轮次」下一行是本轮唯一标识（call_1、call_2…），可省略或留空，系统自动补\n")
                append("- 「作用」是给人看的一句说明、不是工具参数、不进 JSON，可整段省略；「数据」段的 JSON 对象写完即止，不要在后面追加参数行\n")
                append("- 决定调用工具时，本轮只输出工具调用，不要同时输出正文\n")
                append("- 互不依赖的多个工具可以并行：连续写多个「这是调用」段，系统会一次性全部执行；存在依赖时必须串行：先调用 A，等系统返回结果（tool_result）后，再决定并调用下一个依赖 A 结果的工具\n")
                append("- 任务完成后，直接输出最终回复，不要再输出工具调用\n\n")
                append("工具结果格式\n\n")
                append("系统执行完工具后，会把结果按工具结果回执回传给你（与调用同属中文四行协议，无闭合定界块）：\n")
                append("```\ntool_result: call_1\n<工具输出原文>\n```\n\n")
                append("- tool_result: 独占一行作起始标记，后面紧跟本轮「轮次」的 id，据此把结果关联到具体调用\n")
                append("- 标记行下一行起是工具返回的原文（JSON 文本或纯文本），原样透传、无信封、无定界块\n")
                append("- 并行调用时会连续回传多个 tool_result 块，顺序与你的调用顺序一致，按 id 认领；块间以 `tool_result:` 标记行分隔\n")
                append("- 工具失败时原文形如 {\"error\": \"…\"}，请据此修正参数重试或改用其它方案，不要假装成功\n")
                append("- 拿到结果后可继续输出新的工具调用（多轮），直到不再需要工具时才输出自然语言最终回复\n\n")
            }
            // ── PTC 分层约束 + 程序内工具 SDK 段（两种后端共用）─────────────
            //
            // ⚠️ 这一段曾经只挂在 DeepSeek 的 `else` 分支里，**OpenAI 分支整段缺席**——
            // 而 SDK 段才是写着「language=javascript 默认，in-JVM 同步、**不支持
            // await/Promise**」「同步返回，不要写 await」的那一段。OpenAI 走原生
            // function calling 的子 Agent 因此完全不知道 await 是保留字，按 Node 习惯写
            // `const r = await tools.write_file(...)`，被 Rhino 当成保留字直接拒：
            // 「语法错误（程序第 N 行）：identifier is a reserved word: await」，
            // 连撞好几次才改回同步写法（真机复现：85859ff9 那轮烧掉 4 次 run_code）。
            //
            // 分支只该管「工具调用怎么发出去」（中文四行文本 vs function calling）；
            //「PTC 是什么、SDK 怎么写」与传输方式无关——故提到 if/else 之外，
            // 两个后端拿同一份文案（§1.2：同一事实只有一处）。
            if (ptcActive) {
                append("**调用约束（PTC 分层，硬规则）**：\n")
                append("- 你**直接**调用的工具只允许 `run_code`、`agent_complete`、`agent_progress`；\n")
                append("- 其余工具（read_file / run_bash / write_file / search_files 等）**必须**在 `run_code` 程序内用 `tools.工具名({ 参数: 值 })` 调用，直接调它们会被拒绝；\n")
                append("- 程序内**禁止**再调用 `run_code`（防嵌套失控）；\n")
                append("- `agent_complete` / `agent_progress` 是**流程控制信号**，必须**直接**调用，**绝不要**包进 run_code。\n\n")
                // SDK 段与主 Agent 同一份（§1.2），不另写文案。
                // sdkSection 只由 tools + language 决定、与 style 无关，故 style 传谁都同值。
                com.mcp.core.prompt.ptcRequestContext(
                    tools = stableTools,
                    ptc = true,
                    style = com.mcp.core.prompt.PtcProtocolStyle.LINE,
                )?.let { append(it.sdkSection).append("\n\n") }
            }
            // 任务跟踪与完成约定（两种后端共用）：
            // 优先 todo_write（一次写完整个清单，对齐 dsh）；细粒度调整再落到 add/update。
            // 完成任务时【必须】调用 agent_complete(result) 显式回报最终结果并结束工作流，而不是只输出文字。
            append("\n任务跟踪与完成\n")
            append("- 多步任务先用 todo_write 一次写完任务清单（整表替换：每次提交完整列表），推进时更新状态；单步小事不用。\n")
            append("- 细粒度调整也可用 list_todos / add_todo / update_todo，便于主控 Agent 与用户跟踪。\n")
            append("- 任务完成后必须调用 agent_complete 工具，传入 result（最终结果的结构化文本），工作流随即结束并将结果回报给主控 Agent。\n")
            if (ptcActive && backend == BackendType.OPENAI) {
                // OpenAI 后端：用**原生 function calling** 直调 agent_complete（不是正文协议！）。
                // 不能复用下面 DeepSeek 的中文四行示例——那会让模型手写正文调用而非发 tool_calls，
                // 与上方「用原生 function calling、不要手写 JSON」自相矛盾。
                append("- **调用方式**：直接发起 `agent_complete` 的 function call（原生 tool_calls），**不要**在正文里写「这是调用」标签、**不要**包进 run_code。\n")
                append("- 参数：`result`（最终结果的结构化文本，必须自包含）。\n")
            } else if (ptcActive) {
                // DeepSeek 后端：中文四行协议格式（与上面的工具调用一致）。
                // agent_complete 是流程控制信号，必须直调、绝不能包进 run_code。
                append("- **调用格式（直调，不要包进 run_code）**：\n")
                append("  这是调用\n")
                append("  agent_complete\n")
                append("  轮次\n")
                append("  call_1\n")
                append("  数据\n")
                append("  {\"result\": \"<最终结果的结构化文本，必须自包含>\"}\n")
                append("  作用\n")
                append("  回报最终结果\n")
            }
            append("- 不要在多轮工具调用中无限循环：完成任务立即 agent_complete；无法完成时如实说明原因后 agent_complete。\n")
            append("- 你的最终结果（agent_complete 的 result）必须自包含：主控 Agent 看不到你的中间过程、工具调用与上下文，请把结论、关键改动、验证结果完整写在 result 里，不要引用对话中未展示的内容。\n")
            append("- **不要请求换模型或改 token 上限**：你的模型与额度由主控和用户决定，你没有这个权限，也不要在任务里建议这么做。\n\n")
            append("开始目录\n\n")
            // 目录由主控显式指定，**不做兜底、不让它自己猜**：
            // harness 那边能省略是因为它有「你的当前目录」可继承，本项目没有。
            val startDir = task.startingDirectory?.takeIf { it.isNotBlank() }
            if (startDir == null) {
                append("⚠ 主控未指定开始目录（异常情况，正常委派必填）。请先用 saf_list_roots 确认哪些宿主目录已授权，再据此选择；都不通就如实回报缺哪个目录，不要反复试路径。\n\n")
            } else {
                append("你本次工作的开始目录（起始工作目录）为：\n")
                append(startDir + "\n\n")
                append("所有文件操作（read_file / read_with_context / list_files / search_files / glob / write_file / edit_file / delete_file 等）应优先在此目录范围内开展；相对路径相对于该目录解析。\n")
                append("若发现该目录不可访问（无权限 / 不存在），**不要原地反复重试**：如实回报「需要主控授权 <路径>」并 agent_complete。\n\n")
            }

            // 跨 Agent 共享记忆：让子 Agent 参考其他子 Agent 已产出的关键结论，减少重复探索
            val memoryBrief = sharedMemoryBrief()
            if (memoryBrief.isNotBlank()) {
                append("\n跨 Agent 共享记忆\n\n")
                append("以下是其他子 Agent 最近的关键产出摘要，供参考复用，避免重复劳动：\n")
                append(memoryBrief)
                append("\n")
            }

            // 委派深度运行时上下文（对齐 harness 的 depth hint）：让模型知道还剩几层；
            // 到顶时明确要求自己把活干完，而不是发现工具凭空消失。
            append("\n委派深度\n\n")
            append(AgentDepth.hint(task.depth))
            append("\n")
        }
        // 子 Agent 系统提示词。
        // OpenAI：工具定义走 `LLMRequest.tools` 原生参数，**不**把 `tools` JSON 拼进 system——
        //   否则模型可能误以为要在正文里输出这段 JSON，与「用原生 function calling」自相矛盾。
        // DeepSeek：无原生 tools 参数，工具清单必须以文本注入 system（这是唯一的工具定义来源）。
        val systemPrompt = buildString {
            append(systemContent)
            if (backend != BackendType.OPENAI) {
                append("\n\n---\n\n")
                append(tools)
            }
            append("\n\n---\n\n")
            append("任务\n\n")
            append(task.task)
        }

        // 统一 LLM 客户端（内部按后端分发：OpenAI 原生 function calling / DeepSeek 逆向协议）
        val llmClient = LLMClientFactory.create(auth)
        // OpenAI 无状态消息缓冲（仅 OPENAI 后端使用；DeepSeek 走服务端会话态）
        val openAIMessages = ArrayList<com.mcp.llm.ChatMessage>()

        // 续聊时首轮**不重发系统提示词**：子会话里已经有了，重发一遍等于让它重新自我介绍，
        // 追加指令会被系统段挤到后面。这一轮只发那条追加指令。
        // 续聊时首轮**不重发系统提示词**：子会话里已经有了，重发一遍等于让它重新自我介绍。
        var currentPrompt = if (!task.resumeSessionId.isNullOrBlank()) task.task else systemPrompt
        // 轮数**按单个子会话**计（不是多个子 Agent 合计）：
        //  - 全新子 Agent：从 0 开始，上限 maxRounds（团队模式无上限）；
        //  - 续聊已有子会话（resumeSessionId 非空）：接着该会话自己的累计轮数往下算，
        //    上限仍是 maxRounds —— 否则每次续聊都重置成 0，等于续聊一次就白送满额轮数。
        // 多个子 Agent 并行时各算各的，互不影响。
        var rounds = if (!task.resumeSessionId.isNullOrBlank()) task.rounds else 0

        // OpenAI 后端的 fork 上下文：无状态后端只能靠「主会话已完成历史当消息前缀」继承上下文。
        // 用 history（不含悬空 tool_call）而非 openAIMessages，否则会被 OpenAI 400。
        //
        // allowedToolNames 传**本子 Agent 实际声明**的工具集（PTC折叠后通常只有
        // run_code + agent_complete/agent_progress）：快照里白名单外的历史 toolCall 会降级为
        // 纯文本，不回放成 function calling 序列。不传白名单时上游会校验「历史里每个
        // tool_call 都必须在 tools 里有定义」而直接 400 invalid_request_error —— 主会话历史里
        // 绝大多数调用（run_bash / read_file / delegate_to_agent …）对折叠后的子 Agent 都是
        // 未定义的，于是**每个**子 Agent 的首轮请求都失败，且失败与任务内容无关（校验发生在
        // 请求解析阶段，模型还没开始生成）。
        val openAIForkContext: List<com.mcp.llm.ChatMessage> =
            if (backend == BackendType.OPENAI && task.seedMessages != null) {
                // 冷恢复：子会话自己的历史就是上下文（它自己的日志里记着自己说过什么）。
                // 走这条时不 fork 父会话——再 fork 一次等于把父会话整段也塞进来。
                // 子会话日志存的是 :core 的消息形状（与主会话共用），
                // 而 OpenAI 请求要用 :llm 的形状——在这里转一次，
                // 不给 :core 的模型塞一个只为本路径存在的字段。
                // 一条 :core 消息若带 toolCall，必须展开成**两条** :llm 消息：
                //   assistant(tool_calls=[...]) → tool(tool_call_id, content=结果)
                // 这是 OpenAI 协议的硬约束 —— assistant 发了 tool_calls，下一条就必须是
                // 对应的 tool 消息，缺一条直接 400 invalid_request_error。
                // 转录里 call 与 result 是成对折出来的（见 transcript()），所以这里必然成对。
                task.seedMessages.flatMap { m ->
                    val call = m.toolCall
                    val head = com.mcp.llm.ChatMessage(
                        role = if (m.isUser) "user" else "assistant",
                        content = m.content,
                        toolCalls = call?.let { c ->
                            listOf(
                                com.mcp.llm.ToolCall(
                                    c.id,
                                    "function",
                                    com.mcp.llm.ToolCallFunction(c.name, c.arguments),
                                )
                            )
                        },
                    )
                    if (call == null) {
                        listOf(head)
                    } else {
                        listOf(
                            head,
                            com.mcp.llm.ChatMessage(
                                role = "tool",
                                content = call.result,
                                toolCallId = call.id,
                            ),
                        )
                    }
                }
            } else if (backend == BackendType.OPENAI && task.parentSessionId.isNotBlank())
                SessionStateStore.openAIContextSnapshot(
                    task.parentSessionId,
                    allowedToolNames = modelFacingTools.mapTo(HashSet()) { it.name },
                )
            else emptyList()

        // 循环外记录「最后一轮的非空文本内容」：达到轮数上限仍未收到 agent_complete 时作为兜底结果。
        // 原实现直接返回 error JSON，会丢失子 Agent 已产出的有用内容。
        var lastContent = ""

        // toolLaunchScope 独立于外层协程（见上方说明），因此必须由本函数在退出时主动清理，
        // 否则空闲超时/异常/提前 return 时仍在跑的工具协程（如长 run_bash）会脱离边界、永久泄漏。
        val followThinking = followMainThinking(task.parentSessionId)
        // 思考**强度**：委派时显式点名 > 父窗口档案 > 全局默认。
        // 开不开仍由 followThinking 说了算（关着思考时档位不下发），
        // 这里只决定「开的话开到多猛」。
        val followEffort = followMainReasoningEffort(task.parentSessionId, task.llmRoute)
        try {
        // 空闲超时（「超时时间」仅作用于子 Agent）：累计的是「**完全没有任何进展**」的时长。
        //
        // 「进展」= 上游仍然活着并往外吐东西：正文增量、思考增量、工具调用、usage。
        // 每收到一个这样的事件就把 [idleSinceMs] 推到现在（见下方的 collect 分支）。
        //
        // 为什么必须这样定义 —— 真机事故：子 Agent 在**单轮里连续生成 39191 字符**
        // （它把整份 keccak.rs 写进了正文），期间没有任何工具调用，旧判据（只认「工具执行完」）
        // 于是把这 213 秒全算成「空闲」，到 180 秒直接裁掉，而它其实一刻没停地在产出。
        // 旧实现在命名与语义上是错位的：它叫「空闲超时」，测的却是「多久没调工具」。
        //
        // 代价（写明，别当成 bug）：模型只要还在吐 token 就不会被这条裁掉。
        // 普通子 Agent 的兜底由 maxRounds 与上游 max_tokens 承担；团队模式不设轮次/空闲上限。
        // 「它在产出却被判超时」是更坏的错误。
        var idleSinceMs = System.currentTimeMillis()

        // 3) 工具调用循环
        while (rounds < maxRounds) {
            rounds++
            task.rounds = rounds
            // 子 Agent 主动完成（agent_complete）→ 立即结束，不再续聊
            task.completion?.let { return it }


            // ── 空闲超时检查：距上次「有进展（调过工具）」已空转超过 timeoutMs 即终止 ──
            // 超时是子 Agent 的**被动结束条件**：不抛错丢结果，而是把已有产出（lastContent）
            // 连同超时说明**被动回报**给主 Agent——与「轮数耗尽」的兜底回报同一格式；
            // 主控拿到产出后自行决定接手、重新委派还是调整任务。
            val nowMs = System.currentTimeMillis()
            // 空闲超时直接取设置 agent_timeout_sec；团队模式同样适用，不设 300s 地板/豁免。
            val idleLimitMs = timeoutMs
            if (nowMs - idleSinceMs >= idleLimitMs) {
                val idleSec = (nowMs - idleSinceMs) / 1000
                LogStore.w("AGENT", "[#${task.id}] $agentName 空闲超时收尾（连续 $idleSec 秒无任何进展），被动回报主 Agent")
                // 终态必须显式落在 task 上。此前这里只 return 一段文本，status 仍是 PENDING/RUNNING，
                // 于是下游只能靠「正文是否以 {"error" 开头」猜它怎么结束的 —— 猜错的直接后果是
                // turn/end 记成 completed、结算通知写「已完成」、主控把一件没干的活当成交付完成。
                // 判据要落在数据上，不要落在措辞上（提示词改一个字就会静默失效）。
                task.status = AgentTaskStatus.FAILED
                task.error = "$agentName 空闲超时（连续 ${idleLimitMs / 1000} 秒无任何进展：" +
                    "既没有输出增量，也没有工具调用）"
                if (lastContent.isBlank()) {
                    return """{"error":"${task.error}，且尚无任何产出"}"""
                }
                return lastContent +
                    "\n\n—— 子 Agent 空闲超时：连续 ${idleLimitMs / 1000} 秒无任何进展" +
                    "（既无输出增量、也无工具调用），按超时条件被动结束，以上为已有产出（共 $rounds 轮）"
            }

            // 主控的追加指令（send_message → steer）在**轮次边界**注入，不打断当前轮：
            // DeepSeek 走服务端会话态，把本轮首条 user 内容换成追加指令即等价于一轮新发言；
            // OpenAI 无状态，得显式追加一条 user 消息。两者都只发一次，不随工具续聊重复。
            val steer = AgentSteering.drain(task.id)
            if (steer.isNotEmpty()) {
                val steerText = steer.joinToString("\n\n") { "【来自主控 Agent 的追加指令】\n$it" }
                LogStore.i("AGENT", "[#${task.id}] 轮次边界注入 ${steer.size} 条追加指令")
                task.progressMessage = "收到主控追加指令（${steer.size} 条）"
                if (backend == BackendType.OPENAI) {
                    openAIMessages.add(com.mcp.llm.ChatMessage(role = "user", content = steerText))
                } else {
                    currentPrompt = steerText
                }
            }
            val toolJobs = LinkedHashMap<String, CompletableDeferred<String>>()
            // OpenAI 侧记录本轮 assistant(tool_calls) 元信息，续聊时按序回填 tool 消息
            val pendingToolMeta = LinkedHashMap<String, Pair<String, String>>()
            var finalContent = ""
            var finalThinking = ""
            var hasToolCalls = false
            var hasDone = false

            // 瞬时故障重试循环（与主 Agent 共用 retry_max / retry_interval_sec 配置）
            //
            // ⚠️ 判据统一走 [TransientFailures]，不再只看「限流」。
            // 早先这里只认 `过于频繁` / `rate_limit`，于是「连接被上游提前关闭」这类
            // 网络抖动**一次都不重试** —— 真机现场是一条裸的
            // `unexpected end of stream on com.android.okhttp.Address@…` 直接交回主 Agent。
            // 同一个错误在主链路里可重试、在这里却致命：不是配置问题，是口径不一致。
            var attempt = 0
            var transientFailure = false
            while (attempt < retryMax) {
                attempt++
                transientFailure = false
                try {
                    // 按后端构造请求
                    val request = if (backend == BackendType.OPENAI) {
                        // 首轮：system + 任务；后续轮：追加 assistant(tool_calls) + tool 结果消息
                        if (rounds == 1) {
                            if (openAIForkContext.isEmpty()) {
                                // cacheControl 只是**打点**：子 Agent 的 system 段逐轮基本不变，是可缓存前缀。
                                // 是否真的发出去由 :llm 的 promptCacheEnabled 把守（默认关= 对不认识
                                // cache_control 的上游零影响）。
                                openAIMessages.add(
                                    com.mcp.llm.ChatMessage(
                                        role = "system",
                                        content = systemPrompt,
                                        cacheControl = EPHEMERAL_CACHE_CONTROL,
                                    )
                                )
                            } else {
                                // fork：system 不带任务 + 主会话已完成历史 + 任务作**末条 user**。
                                // 任务必须移到末条 —— 模型响应的是最后一条消息，留在 system 里它就会
                                // 接着主会话往下聊，而不是执行子任务。
                                // OpenAI：工具定义走 `LLMRequest.tools` 原生参数，**不**在 system 里拼 tools JSON
                                // （与非 fork 路径 systemPrompt 的处理一致；拼进去会让模型误以为要在正文输出它）。
                                openAIMessages.add(
                                    com.mcp.llm.ChatMessage(
                                        role = "system",
                                        content = systemContent,
                                        // 同上：身份/协议段是稳定前缀，打一个缓存断点。
                                        cacheControl = EPHEMERAL_CACHE_CONTROL,
                                    )
                                )
                                openAIMessages.addAll(openAIForkContext)
                                openAIMessages.add(com.mcp.llm.ChatMessage(role = "user", content = task.task))
                            }
                        }
                        // 上下文压缩（对齐 deepseek-harness）：工具结果往往是 token 大户，
                        // 每轮发送前先剪枝，压力超阈值时 LLM 摘要替换旧消息（替换而非追加）
                        if (rounds > 1) {
                            // 按实际发送的工具集估算 token（OpenAI 走 modelFacingTools，不是 depthTools）。
                            compactAgentContext(openAIMessages, llmClient, contextCompactor.estimateToolsTokens(modelFacingTools), task.parentSessionId)
                        }
                        LLMRequest(
                            messages = openAIMessages.toList(),
                            // 用 modelFacingTools 而非 depthTools：OpenAI 原生 function calling 下，
                            // `tools` 参数就是「模型可直接调用的函数集」，必须与 PTC 呈现折叠一致——
                            // PTC 生效时只有 run_code + 流程控制工具（agent_complete/agent_progress）可直调，
                            // 其余业务工具须在 run_code 程序内调。传 depthTools 会把全部业务工具暴露成
                            // 可直接调用，模型于是直调它们、被 modelDirectToolAllowed 拒绝，链路错乱。
                            // 与 DeepSeek 分支的 `toProtocolTools(modelFacingTools)` 保持一致。
                            tools = if (modelFacingTools.isNotEmpty()) modelFacingTools else null,
                            config = LLMConfig(
                                // 路由对齐：显式指定则用它，否则继承父级/ 全局默认。
                                // 只有 OpenAI 分支走到这里——DeepSeek 逆向上游没有模型名概念。
                                // 路由显式指定优先；否则继承父窗口模型，最后才回落全局默认。
                                model = task.llmRoute?.model ?: modelOfParent(task.parentSessionId),
                                // 与 model 同源：子 Agent 跑的是父窗口的活，网关也必须跟着父窗口档案。
                                baseUrlOverride = profileOfParent(task.parentSessionId)?.baseUrl,
                                apiKeyOverride = profileOfParent(task.parentSessionId)?.apiKey,
                                // 温度跟**父窗口档案**走，而不是全局 active 档案：
                                    // 子 Agent 跑的是父窗口的活，采样参数也该同源。只取全局值时，
                                    // 用户给某个档案单独调过温度，子 Agent 却按另一套跑——同一段
                                    // 任务在主控与子 Agent 上表现不一致，且看不出为什么。
                                    // 取不到窗口档案（无前台会话 / 档案已删）才回落全局，与其它字段同口径。
                                    temperature = profileOfParent(task.parentSessionId)?.temperature
                                        ?: auth.getOpenAITemperature(),
                                    maxTokens = task.llmRoute?.maxTokens ?: auth.getOpenAIMaxTokens(),
                                stream = true,
                                // 跟随主 Agent 本会话的思考开关（见 [followMainThinking]）。
                                thinkingEnabled = followThinking,
                                // 强度：显式点名 > 父窗口档位 > 全局默认（见 followMainReasoningEffort）。
                                // 此前只同步了开关、没同步档位，子 Agent 一律按全局默认 high 跑——
                                // 用户在设置里调低档位省钱，子 Agent 却照旧烧。
                                reasoningEffortOverride = followEffort,
                                // outputJson 对齐：要求结构化输出时必须同时声明 json_object，
                                // 否则部分网关会拒收 response_format。
                                responseFormat = if (task.outputJson) "json_object" else null,
                            )
                        )
                    } else {
                        LLMRequest(
                            messages = listOf(com.mcp.llm.ChatMessage(role = "user", content = currentPrompt)),
                            tools = null,
                            config = LLMConfig(
                                sessionId = subSessionId,
                                parentMessageId = parentMessageId,
                                // 同上：跟随主 Agent，而不是硬编码关闭。
                                thinkingEnabled = followThinking,
                                searchEnabled = false
                            )
                        )
                    }
                    // ── fork 首轮必须走 edit_message ──
                    // 真机实测：fork 锚点（本轮 user 消息 id，如 15）被当作
                    // /chat/completion 的 parent_message_id 发出去，服务端直接拒绝：
                    // {"biz_code":2,"biz_msg":"invalid message role"} —— 该字段语义是
                    // 「我在回复谁」，必须是**助手**消息；传 user 消息不合法。
                    // 「兄弟分支」只能由 /chat/edit_message（编辑那条 user 消息）表达 ——
                    // /v1 的分叉路径一直就是这么做的（CompatChatRunner.editMessage）。
                    // 只有首轮需要：拿到新助手 id 后 parentMessageId 已更新，后续照常续聊。
                    val forked = forkAnchorId != null && rounds == 1
                    if (forked) {
                        LogStore.i("AGENT", "[#${task.id}] fork 首轮改用 edit_message 建兄弟分支 @ $forkAnchorId")
                    }
                    val upstream = if (forked) {
                        llmClient.editMessage(request, forkAnchorId)
                    } else {
                        llmClient.sendMessage(request)
                    }
                    upstream.collect { event ->
                        when (event) {
                            is MessageEvent.PowProgress -> { /* 子 Agent 不报告 PoW 进度 */ }
                            // 思考 / 正文增量 = 模型仍在产出 = 有进展，刷新空闲计时。
                            // 少了这两行，「单轮长生成」就会被误判成「空闲」（见 idleSinceMs 的说明）。
                            is MessageEvent.Thinking -> {
                                finalThinking += event.delta
                                idleSinceMs = System.currentTimeMillis()
                            }
                            is MessageEvent.Content -> {
                                finalContent += event.delta
                                idleSinceMs = System.currentTimeMillis()
                            }
                            is MessageEvent.MessageId -> { parentMessageId = event.id }
                            is MessageEvent.Usage -> {
                                // 累加各轮 usage；上游没给就保持 -1（未知），不填 0 冒充已知。
                                task.totalTokens = if (task.totalTokens < 0) event.totalTokens.toLong()
                                else task.totalTokens + event.totalTokens
                                // 实时预览：每轮 usage 到达就把累计推给看板。
                                //
                                // 子 Agent 一跑就是几十秒到几分钟，只在结算时记一次的话，用户盯着「会话累计Token」
                                // 不动会以为没在花钱，直到结束才突然跳一大截。
                                // 序号每任务只分配一次（负数，不碰正式序号），结算时用同一个 seq 覆盖成终态。
                                if (task.usageLiveSeq == 0) {
                                    task.usageLiveSeq = com.mcp.ChatBridge.reserveSubagentSeq(task.parentSessionId)
                                }
                                com.mcp.ChatBridge.pushSubagentUsageLive(
                                    sid = task.parentSessionId,
                                    seq = task.usageLiveSeq,
                                    tokens = task.totalTokens,
                                    label = task.displayName(),
                                )
                            }
                            is MessageEvent.ToolCall -> {
                                hasToolCalls = true
                                LogStore.d("AGENT", "[#${task.id}] 子Agent工具调用: ${event.name}")
                                // 记录元信息（OpenAI 续聊需按序回填 assistant(tool_calls) + tool 消息）
                                pendingToolMeta[event.id] = event.name to event.arguments
                                // 防御：同 callId 重复到达时只执行首次，避免二次执行/覆盖 deferred 挂起
                                if (toolJobs.containsKey(event.id)) {
                                    LogStore.w("AGENT", "[#${task.id}] 忽略重复 ToolCall: ${event.id} ${event.name}")
                                } else {
                                    val deferred = CompletableDeferred<String>()
                                    toolJobs[event.id] = deferred
                                    // 使用 toolLaunchScope（与本函数同生命周期），
                                    // 确保异常/空闲超时收尾时工具协程也一并取消，不逃脱边界
                                    task.toolUseCount++
                                    toolLaunchScope.launch {
                                        executeFilteredTool(event.id, event.name, event.arguments, deferred, task.sessionId ?: task.subSessionId)
                                    }
                                }
                            }
                            is MessageEvent.Done -> {
                                hasDone = true
                            }
                            is MessageEvent.Error -> {
                                val code = (event.throwable as? DeepSeekException)?.httpCode ?: 0
                                val msg = (event.throwable as? DeepSeekException)
                                    ?.let { "HTTP ${it.httpCode}: ${it.message}" }
                                    ?: (event.throwable.message ?: event.throwable.toString())
                                val kind = TransientFailures.classify(msg, code)
                                transientFailure = TransientFailures.isRetryable(msg, code)
                                if (transientFailure && attempt < retryMax) {
                                    LogStore.w("AGENT", "[#${task.id}] 瞬时故障（${kind}），${retryIntervalMs}ms 后重试 ($attempt/$retryMax)")
                                } else {
                                    LogStore.e("AGENT", "[#${task.id}] SSE 错误（${kind}）: ${event.throwable.message}")
                                    throw event.throwable
                                }
                            }
                        
                        else -> {}}
                    }
                    break  // 成功，跳出重试循环
                } catch (e: DeepSeekException) {
                    val msg = "HTTP ${e.httpCode}: ${e.message}"
                    transientFailure = transientFailure || TransientFailures.isRetryable(msg, e.httpCode)
                    if (!transientFailure || attempt >= retryMax) {
                        // 交回主 Agent 的文案里补一句人话：原始 message 可能是裸的英文异常
                        // （现场就是一句 unexpected end of stream），主 Agent 只会原样复述。
                        val kind = TransientFailures.classify(msg, e.httpCode)
                        LogStore.e("AGENT", "[#${task.id}] DeepSeek 异常（${kind}）: ${e.message}")
                        // 同上：状态落数据，而不只是落文案。
                        task.status = AgentTaskStatus.FAILED
                        task.error = "子Agent通信失败（${TransientFailures.explain(kind)}）: ${e.message}"
                        return """{"error": "${task.error}"}"""
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: e.toString()
                    transientFailure = transientFailure || TransientFailures.isRetryable(msg)
                    if (!transientFailure || attempt >= retryMax) {
                        // 错误正文只有一句 invalid request 时无法定位（上游不给细节）。
                        // 把本轮请求的形状一并带进错误文本：一次复现就能分辨是 tools schema、
                        // messages 序列还是 provider 侧限制，不必再写一次性日志去捞。
                        val diag = describeRequestShape(backend, modelFacingTools, openAIMessages)
                        LogStore.e("AGENT", "[#${task.id}] 异常: ${e.message} | $diag")
                        // 终态必须落在 task 上，不能只体现在返回文本里：
                        // 下游（turn/end 的 kind、结算通知、AgentChildCatalog）一律读 task 的状态。
                        // 此前这里只 return，task 还停在 RUNNING，于是 AgentStopReason.of(task)
                        // 把它读成 ABORTED —— 「运行时炸了」被报成「被取消了」，处置动作完全不同。
                        task.status = AgentTaskStatus.FAILED
                        task.error = "子Agent异常: ${e.message}"
                        return """{"error": "子Agent异常: ${e.message}", "diagnostics": "$diag"}"""
                    }
                }
                if (transientFailure && attempt < retryMax) {
                    delay(retryIntervalMs)
                }
            }

            // 本轮非空文本先记下：无论本轮走哪条分支（无工具续聊 / 工具回传续聊 / 之后任何
            // 被动收尾——轮数耗尽、空闲超时），回报主 Agent 时都用它兜底，不丢已有产出。
            // （此前 lastContent 只声明从未更新，「超过最大轮数」的兜底回报实际上永远是空。）
            val roundText = finalContent.ifEmpty { finalThinking }
            lastContent = roundText.ifBlank { lastContent }
            // 本轮正文交给日志宿主落盘。放这里而不是循环末尾：
            // 这是「本轮内容已定稿」的唯一位置，与 lastContent 同源，不会漏也不会重。
            if (roundText.isNotBlank()) task.onRoundOutput?.invoke(roundText)

            if (!hasToolCalls && hasDone) {
                // 关键修复：本轮**没有工具调用**时，绝不能直接判定「完成」并 return。
                //
                // 原实现：`return finalContent.ifEmpty { finalThinking }` —— 子 Agent 只要
                // 输出一段纯文本（哪怕只是「你好」），就被当成任务完成。后果：
                //   1) agent_complete 从未被调用 → 主控收不到结构化结果（表现为「只识别不执行」）；
                //   2) 主控 Agent 侧看不到子 Agent 产出，链路中断。
                //
                // 现改为：把这一轮的文本作为 assistant 输出记入上下文，再注入一条**续聊提示**，
                // 要求子 Agent 显式二选一：任务完成 → 调 agent_complete；未完成 → 继续调工具。
                // 只有 `task.completion`（agent_complete 写入）才真正结束循环。
                LogStore.i("AGENT", "[#${task.id}] $agentName 第 $rounds 轮无工具调用，注入续聊提示等待 agent_complete")
                if (backend == BackendType.OPENAI) {
                    // 无状态后端：把本轮的纯文本输出追加为 assistant 消息，保持上下文连贯
                    openAIMessages.add(
                        com.mcp.llm.ChatMessage(
                            role = "assistant",
                            content = finalContent.ifEmpty { finalThinking }
                        )
                    )
                    openAIMessages.add(
                        com.mcp.llm.ChatMessage(
                            role = "user",
                            content = agentContinuationHint(agentName)
                        )
                    )
                } else {
                    currentPrompt = agentContinuationHint(agentName)
                }
                // 不 return，继续下一轮：只有 agent_complete（task.completion）或轮数上限才结束
            } else if (hasToolCalls) {
                // 等待所有工具执行完成。toolJobs 是 LinkedHashMap，遍历顺序即 tool_calls 顺序，
                // 保证并行调用时回传的 tool 消息顺序与模型给出的调用顺序一致。
                val results = toolJobs.map { (callId, job) -> callId to job.await() }
                // 工具执行完毕 → 空闲期从此刻重新累计（「正在调用不算」：工具执行耗时完全不计入超时）。
                idleSinceMs = System.currentTimeMillis()
                LogStore.d("AGENT", "[#${task.id}] $agentName 第 $rounds 轮工具完成: ${results.size} 个")
                // 取消是**终态**：工具被执行方取消后不再把错误回灌给模型续聊。
                // 此前回灌 → 模型立刻重试同一个工具 → 每次重试又撞上取消标志 →
                // 「每 2 秒失败一次、连续 25 次、9 分钟空转」。
                if (results.any { (_, r) -> isCancelledToolResult(r) }) {
                    task.status = AgentTaskStatus.CANCELLED
                    task.error = "已取消（用户停止生成）"
                    LogStore.w("AGENT", "[#${task.id}] ${agentName} 工具执行被取消，收尾（不续聊、不重试）")
                    return """{"error":"子 Agent 执行被取消（用户停止生成）。"}"""
                }
                // 工具执行期间若子 Agent 已通过 agent_complete 主动完成 → 直接返回结果，不续聊
                task.completion?.let { return it }
                // 兜底：agent_complete 被**包进 run_code** 执行时，其 handler 同样会写 task.completion，
                // 但若因时序/上下文原因没写成功（例如子调用走了另一条 dispatch 链），这里从工具结果里
                // 识别「agent_complete 已成功回报」的信号，避免结果丢失、循环空转。
                // 判据：本轮某个工具结果里出现 agent_complete 的成功响应体（"任务已完成，结果已回报"）。
                val completedViaRunCode = results.any { (_, r) -> r.contains("任务已完成，结果已回报") }
                if (completedViaRunCode) {
                    // completeCurrentTask 刚写入，可能还没被本线程观察到；短等一瞬再取。
                    if (task.completion == null) {
                        kotlinx.coroutines.delay(50)
                    }
                    task.completion?.let { return it }
                    // 仍为空：说明确实没写进 completion。退回把该 run_code 的返回体当结果回报，
                    // 至少不丢链路（主控能拿到「已完成」的迹象）。
                    val fallback = results.firstOrNull { (_, r) -> r.contains("任务已完成，结果已回报") }?.second
                    if (!fallback.isNullOrBlank()) {
                        LogStore.w("AGENT", "[#${task.id}] agent_complete 经 run_code 执行但 completion 为空，用工具结果兜底回报")
                        return fallback
                    }
                }

                // 按后端续聊：
                //  - OpenAI：追加 assistant(tool_calls) + 每条 tool 结果消息（原生 function calling JSON）
                //  - DeepSeek：工具结果以「tool_result: <id>」标记行 + 其下原文回传（无定界块，零转义）
                if (backend == BackendType.OPENAI) {
                    val toolCalls = pendingToolMeta.map { (id, pair) ->
                        com.mcp.llm.ToolCall(id, "function", com.mcp.llm.ToolCallFunction(pair.first, pair.second))
                    }
                    openAIMessages.add(com.mcp.llm.ChatMessage(role = "assistant", toolCalls = toolCalls))
                    val byId = results.toMap()
                    recordToolTrace(task, pendingToolMeta, byId)
                    for ((id, _) in pendingToolMeta) {
                        openAIMessages.add(
                            com.mcp.llm.ChatMessage(
                                role = "tool",
                                content = ToolMessages.extractContent(byId[id] ?: ""),
                                toolCallId = id
                            )
                        )
                    }
                } else {
                    recordToolTrace(task, pendingToolMeta, results)
                    currentPrompt = ToolMessages.lineResults(results)
                }
            } else {
                // 没有工具调用但也没有 Done（异常情况：流中断 / 上游未发 Done 事件）
                // 与「无工具调用有 Done」同样处理：注入续聊提示、继续循环，而不是直接把
                // 半截内容当作最终结果返回（否则 agent_complete 永远不被调用，主控拿不到结果）。
                LogStore.w("AGENT", "[#${task.id}] 第 $rounds 轮无工具调用也无 Done，注入续聊提示")
                if (backend == BackendType.OPENAI) {
                    openAIMessages.add(
                        com.mcp.llm.ChatMessage(
                            role = "assistant",
                            content = finalContent.ifEmpty { finalThinking }
                        )
                    )
                    openAIMessages.add(
                        com.mcp.llm.ChatMessage(
                            role = "user",
                            content = agentContinuationHint(agentName)
                        )
                    )
                } else {
                    currentPrompt = agentContinuationHint(agentName)
                }
                // 不 return，继续下一轮
            }
        }

        // 达到轮数上限仍未收到 agent_complete：把最后一轮内容作为兜底结果返回，
        // 并在日志里明确标注「未显式完成」，便于主控/用户判断。
        LogStore.w("AGENT", "[#${task.id}] $agentName 本会话累计轮数达上限 ($rounds/$maxRounds)，任务可能过于复杂")
        // 与空闲超时同理：终态落数据。轮数耗尽既不是成功也不是「被取消」，
        // 主控要据此判断「该拆小重派」，所以必须能和 completed 分开。
        task.status = AgentTaskStatus.FAILED
        task.error = "$agentName 本会话累计轮数达上限 ($rounds/$maxRounds)，未收到 agent_complete"
        return lastContent.ifEmpty {
            """{"error": "${task.error}，任务可能过于复杂"}"""
        }
        } finally {
            // 无论正常 return / 抛异常 / 空闲超时被动收尾，都回收工具作用域。
            toolLaunchScope.cancel()
        }
    }

    /**
     * 子 Agent 无工具调用时的续聊提示。
     *
     * 背景：原实现把「无工具调用」等同于「任务完成」直接 return，导致子 Agent 输出一句
     * 纯文本就被判定结束、agent_complete 从未被调用，主控拿不到结构化结果。
     * 现在改为注入本提示，让子 Agent 显式二选一，把「是否完成」的决定权交回模型。
     */
    private fun agentContinuationHint(displayName: String): String = buildString {
        append("<continuation-required>\n")
        append("你上一条回复没有调用任何工具。请立即判断当前任务状态并二选一：\n")
        append("1) 任务已完成 → 调用 agent_complete 工具，把最终结果（结论、关键改动、验证结果）完整写入 result 参数；\n")
        append("2) 任务尚未完成 → 继续调用所需工具推进，不要只输出文字说明。\n")
        append("注意：仅输出文字不会被当作完成；必须调用 agent_complete 才能结束并回报结果。\n")
        append("</continuation-required>")
    }

    // ── 子 Agent 上下文压缩（对齐 deepseek-harness dsh-compaction-basic）────────────────
    // 子 Agent 的 OpenAI 无状态消息缓冲会随工具轮数无界增长，
    // 在每轮发送前先做模型无关工具结果剪枝，压力超阈值时 LLM 摘要替换旧消息。

    /** 上下文压缩策略（纯策略，无 Android 依赖）。 */
    private val contextCompactor = ContextCompactor()

    /**
     * 对子 Agent 的 OpenAI 消息缓冲做一次按需压缩（就地修改 [messages]）。
     * 与 ChatBridge 主会话共用同一套策略：模型感知阈值、token 预算保留、
     * tool-pairing 平衡切点、收缩验证、替换而非追加。
     */
    /** 用户手填的上下文窗口（tokens）；0 = 按模型自动推断（设置页「上下文窗口」输入项）。 */
    private fun configuredContextWindow(): Int = auth.getOpenAIContextWindow()

    /** 用户手填的最大输入（tokens）；0 = 不限制（设置页「最大输入」输入项）。 */
    private fun configuredMaxInput(): Int = auth.getOpenAIMaxInput()

    private suspend fun compactAgentContext(messages: ArrayList<com.mcp.llm.ChatMessage>, llmClient: LLMClient, extraTokens: Int = 0, parentSessionId: String = "") {
        contextCompactor.pruneToolResults(messages)
        // 负的 extraTokens 只可能来自调用方笔误（例如把"剩余额度"传了进来）。
        // 就地夹到 0 而不是重赋值：extraTokens 是 val 形参，重赋值本身就是编译错误。
        val extra = extraTokens.coerceAtLeast(0)
        // 输出预算同主会话：子 Agent 的 maxTokens 也占窗口，输入阈值必须给它留位置，
        // 否则输入卡在窗口比例上时再加一份完整输出就超窗（finish_reason=length）。
        //
        // 输出预算与窗口都跟**父窗口档案**走：子 Agent 的模型/窗口/输出上限必须与
        // 它实际调用的那份档案同源。只读全局 active 档案时，父窗口换了供应商就会
        // 「按 A 家窗口算阈值、请求打到 B 家」，压缩触发点整体偏移。
        val parentProfile = profileOfParent(parentSessionId)
        val reservedOutput = parentProfile?.maxOutput ?: auth.getOpenAIMaxTokens()
        val threshold = contextCompactor.thresholdTokens(
            parentProfile?.model ?: auth.getOpenAIModel(),
            parentProfile?.contextWindow ?: configuredContextWindow(),
            parentProfile?.maxInput ?: configuredMaxInput(),
            reservedOutput,
        )
        // 压力 = 消息估算 + 工具定义估算（白名单工具同样全量携带）
        val tokens = contextCompactor.estimateTokens(messages) + extra
        if (tokens <= threshold) return

        val systemMsg = messages.firstOrNull { it.role == "system" }
        val nonSystem = messages.filter { it.role != "system" }
        val retainTokens = contextCompactor.retainTokensFor(
            parentProfile?.model ?: auth.getOpenAIModel(),
            parentProfile?.contextWindow ?: configuredContextWindow(),
            reservedOutput,
        )
        val selection = contextCompactor.selectRetainedTail(nonSystem, retainTokens) ?: return

        val summary = try {
            summarizeAgentContext(selection.shadowed, llmClient, parentSessionId)
        } catch (e: Exception) {
            LogStore.w("AGENT", "子Agent上下文摘要失败，降级截断: ${e.message?.take(80)}")
            messages.clear()
            if (systemMsg != null) messages.add(systemMsg)
            messages.addAll(selection.retained)
            LogStore.i("AGENT", "子Agent上下文降级截断: $tokens → ${contextCompactor.estimateTokens(messages)}")
            return
        }

        // 收缩验证（收敛）：摘要必须比被替换范围小
        val checkpointTokens = contextCompactor.checkpointTokens(summary)
        if (checkpointTokens >= selection.shadowedTokens) {
            LogStore.w("AGENT", "子Agent摘要未收缩（$checkpointTokens ≥ ${selection.shadowedTokens}），降级截断")
            messages.clear()
            if (systemMsg != null) messages.add(systemMsg)
            messages.addAll(selection.retained)
            return
        }

        // 替换（replace）而非追加
        val replacement = contextCompactor.buildCheckpoint(systemMsg, summary, selection.retained)
        messages.clear()
        messages.addAll(replacement)
        LogStore.i("AGENT", "子Agent上下文压缩完成: ${selection.shadowed.size} 条→摘要, 保留 ${selection.retained.size} 条, $tokens → ${contextCompactor.estimateTokens(messages)}")
    }

    /** 调用 LLM 对子 Agent 的旧消息做结构化摘要（渲染为文本 + 压缩指令）。 */
    private suspend fun summarizeAgentContext(
        messages: List<com.mcp.llm.ChatMessage>,
        llmClient: LLMClient,
        parentSessionId: String = ""
    ): String {
        val historyText = contextCompactor.renderForSummary(messages)
        val req = LLMRequest(
            messages = listOf(
                com.mcp.llm.ChatMessage(
                    role = "user",
                    content = "$historyText\n---\n\n${ContextCompactor.COMPACT_INSTRUCTION}"
                )
            ),
            tools = null,
            config = LLMConfig(
                // 摘要跟随父窗口模型：与正文同一档案，避免摘要与正文模型不一致。
                model = modelOfParent(parentSessionId),
                // 摘要与正文同一档案：网关/密钥也必须同源，否则会打到别的供应商。
                baseUrlOverride = profileOfParent(parentSessionId)?.baseUrl,
                apiKeyOverride = profileOfParent(parentSessionId)?.apiKey,
                // 输出预算同父窗口档案：摘要与正文用同一份档案的额度，
                // 否则「小额度档案的正文 + 大额度档案的摘要」会算出两个超窗口径。
                maxTokens = ContextCompactor.summaryMaxTokens(
                    profileOfParent(parentSessionId)?.maxOutput ?: auth.getOpenAIMaxTokens(),
                ),
                stream = true,
                // 摘要请求必须关闭思考模式（thinking 计入 maxTokens，会占满 4096 导致 content 为空）
                thinkingEnabled = false
            )
        )
        val sb = StringBuilder()
        llmClient.sendMessage(req).collect { event ->
            if (event is MessageEvent.Content) sb.append(event.delta)
        }
        val result = sb.toString().trim()
        if (result.isEmpty()) throw IllegalStateException("LLM 摘要结果为空")
        return result
    }

    /**
     * 执行工具调用。
     *
     * ⚠️ 刻意**没有**「这个子 Agent 有没有权限用某个工具」这类闸门。
     * 原来的两道都随 AgentType 定义层一起下线了：
     *   - 工具白名单（AgentType.allowedTools）—— 白名单分歧；
     *   - 权限天花板（AgentPermission.READONLY + AgentCeilingContext）—— 权限分歧。
     * 子 Agent 现在与主 Agent 同一套工具面、同一份提示词，权限分歧正是这次要消掉的第一处冗余。
     * 真要限制子 Agent 的影响面，去改**会话预设的** allowedTools：那是用户自己授权的那一道，
     * 也是唯一剩下来的一道。在这里再加一道隐式闸门，等于把刚拆掉的东西原样装回去。
     *
     * 仍然保留的两道：PTC 折叠的直调拒绝（与主链路同一份 modelDirectToolAllowed）
     * 与执行超时兜底。
     */
    /**
     * 派发一次工具调用，**允许 Worker 用白名单之外的工具**。
     *
     * 为什么需要单独一层：Router 预设把 toolbox 收成只剩派活工具（这正是它的定义），
     * 而 Worker 必须能读写文件、跑命令。它们手里的工具清单已经由 [workerExtraTools] 补全，
     * 但清单只是「模型看得见」——真正执行还得有工具实例，否则每次调用都回 unknown tool。
     *
     * 所以这里在 toolbox 找不到时，从工具目录取一个**一次性**工具箱来执行。
     * 刻意不把它注册进全局 toolbox：那会让主会话下一轮组装请求时就看见它，
     * Router 于是又变回「什么都能干」，这个预设也就没有意义了。
     */
    /**
     * 把本轮工具调用记进「失败现场」。
     *
     * 只在内存里滚动保留最近 [TRACE_MAX_CALLS] 次：写盘是结算时一次做的（见 recordToolTrace），
     * 每轮都写会造成大量无谓 IO，而且成功路径压根不需要它。
     *
     * @param meta 调用 id → (工具名, 入参 JSON)。
     * @param results 调用 id → 结果文本（两种后端类型不同，统一取 toString）。
     */
    private fun recordToolTrace(
        task: AgentTask,
        meta: Map<String, Pair<String, String>>,
        results: Any,
    ) {
        val byId: Map<String, String> = when (results) {
            is Map<*, *> -> results.entries.associate { (k, v) -> k.toString() to v.toString() }
            is List<*> -> results.mapIndexed { i, v -> i.toString() to v.toString() }.toMap()
            else -> emptyMap()
        }
        val sb = StringBuilder()
        for ((id, pair) in meta) {
            val name = pair.first
            val args = clip(pair.second, TRACE_ARG_MAX)
            val res = clip(byId[id] ?: "(无结果)", TRACE_RESULT_MAX)
            sb.append("- ").append(name).append("(").append(args).append(") => ").append(res).append("\n")
        }
        if (sb.isEmpty()) return
        // 滚动保留：超上限就丢掉最老的整段（按行前缀 "- " 切），别让现场无限长。
        val merged = task.failureTrace + sb
        task.failureTrace = if (merged.length > TRACE_TOTAL_MAX) {
            merged.takeLast(TRACE_TOTAL_MAX)
        } else merged
    }

    /** 单行截断：工具入参 JSON 可以几十 KB，整段塞进现场既没用又撑爆存储。 */
    private fun clip(text: String, max: Int): String {
        val oneLine = text.replace("\n", " ").replace("\r", " ")
        return if (oneLine.length <= max) oneLine else oneLine.take(max) + "…"
    }


    private suspend fun dispatchForWorker(
        name: String,
        args: kotlinx.serialization.json.JsonObject,
        parentSessionId: String? = null,
        planOnly: Boolean = false,
    ): String {
        // 计划模式的第二道闸：工具面里已经剔掉写类工具，
        // 但 PTC 下子 Agent 走 run_code，程序内部照样能调 tools.write_file(...)。
        // 所以这里必须再判一次，否则计划模式形同虚设。
        if (planOnly && com.mcp.core.tool.ToolGroups.isBlockedInPlanMode(name)) {
            return """{\"error\":\"计划模式下不允许调用 $name（会改变外部状态或绕过只读约束）。请只做调研，把方案写进交付正文。\"}"""
        }

        // 优先在**父会话的桶**里找：子 Agent 现在与父会话共用同一套工具面（见 runAgentInner），
        // 技能脚本工具、插件工具、远程 MCP 工具只在这个桶里，全局 toolbox 看不到。
        val parentBox = parentSessionId?.takeIf { it.isNotBlank() }
            ?.let { runCatching { com.mcp.composition.SessionToolboxes.forSession(it) }.getOrNull() }
        parentBox?.get(name)?.let { return parentBox.dispatch(name, args) }
        toolbox.get(name)?.let { return toolbox.dispatch(name, args) }
        val def = catalogRef?.get(name) ?: return toolbox.dispatch(name, args)
        return Toolbox().register(def).dispatch(name, args)
    }

    private suspend fun executeFilteredTool(
        callId: String,
        name: String,
        arguments: String,
        deferred: CompletableDeferred<String>,
        sessionId: String? = null
    ) {
        // 子 Agent 自己的会话 id：工具执行期间的会话归属 + 取消标志的归属桶。
        //
        // ⚠️ 优先级必须是 sessionId（持久子会话 id）在前。subSessionId 是 **DeepSeek 服务端**
        // 会话 id，OpenAI 兼容后端根本没这个值 —— 只认它的话，那种后端下 childSid 恒为 null，
        // 工具就完全脱离会话上下文执行：任务板问「你是哪个会话」得到空、run_code 的取消桶
        // 也没人认领。真机表现是「子 Agent 调 team_task_* 全部 TEAM_TASK_UNAUTHORIZED」。
        val childSid = sessionId ?: currentTask?.sessionId ?: currentTask?.subSessionId
        val rawResult = try {
            val args = parseToolArguments(arguments)
            // PTC 折叠：与主链路一致，dispatch 层拒绝直调非 run_code 工具。
            // 同 streamAgent：折叠判据看本子 Agent 所属父会话的预设，不看进程级全局。
            // 先判「工具是否存在」：对没注册的工具，那句「包进 run_code 就行」是误导。
            if (SessionToolboxes.forSession(childSid).get(name) == null) {
                errorResult(com.mcp.core.prompt.ptcUnknownToolRejection(name))
            } else if (!com.mcp.core.prompt.modelDirectToolAllowed(name, activePresetFor(currentTask?.parentSessionId)?.ptc == true)) {
                errorResult(com.mcp.core.prompt.ptcDirectCallRejectionFor(name, auth.getBackend()))
            } else {
                // 工具执行带超时（与主链路 ChatBridge 对齐）：
                //  - run_code 用其声明的 timeout_seconds（默认 300s）；
                //  - 其余工具 120s 兜底。
                // ⚠️ 关键：没有这层超时，工具一旦内部挂起（Rhino 死循环 / 子调用卡住 / 外部进程
                //    waitFor 不返回），deferred 永远不 complete → 子 Agent 的 job.await() 永久挂起，
                //    整个子 Agent 死锁、结果回不到主 Agent。超时后把「执行超时」作为工具结果回传，
                //    让子 Agent 至少能自愈（看到错误、换方案），而不是无声卡死。
                val timeoutMs = runCatching {
                    val raw = (args["timeout_seconds"] ?: args["timeout_sec"]) as? kotlinx.serialization.json.JsonPrimitive
                    raw?.content?.toLongOrNull()?.times(1000)
                }.getOrNull() ?: if (name == com.mcp.ptc.RUN_CODE_TOOL) 300_000L else 120_000L
                val out = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                    // 子 Agent 的工具执行必须带**自己的**会话上下文：
                    // run_code 据此决定「取消标志归谁」（见 JsEngine 的指令观察者）。
                    // 此前这条路径没有 SessionElement，run_code 只能回退到进程级
                    // PtcAudit.current() —— 那是**最后一次 bind 的会话**，父会话优先。
                    // 后果是父会话点「停止」会误杀子 Agent 的 run_code（跨会话互杀），
                    // 而子 Agent 自己的取消标志又永远没人清 → 之后每次 run_code
                    // 一启动就被判「已取消」，工具从此全部失败。
                    if (childSid != null) {
                        kotlinx.coroutines.withContext(com.mcp.ptc.SessionElement(childSid)) {
                            // 与主链路同口径（ChatBridge.executeToolAsync）：新一轮 run_code
                            // 清掉**本会话**的取消标志，别让上一次取消的残留毒死后续调用。
                            if (name == com.mcp.ptc.RUN_CODE_TOOL) {
                                com.mcp.ptc.PtcCancellation.clear(childSid)
                            }
                            dispatchForWorker(name, args, currentTask?.parentSessionId, currentTask?.planOnly == true)
                        }
                    } else {
                        dispatchForWorker(name, args, currentTask?.parentSessionId, currentTask?.planOnly == true)
                    }
                }
                val timedOut = out ?: errorResult(
                    "工具 '$name' 执行超时（${timeoutMs / 1000}s），已中止。" +
                        "请换更小的 timeout_seconds、拆分任务，或改用其它方案。"
                )
                // 连续重复调用提醒（照抄 harness guard/repeat-tool-reminder）：只追加一句提示，
                // 从不阻止调用 —— 阻止是另一套动作，混进来会让子 Agent 直接卡死在原地。
                val reminder = currentTask?.let { t ->
                    repeatReminders.getOrPut(t.id) { com.mcp.toolbox.RepeatToolReminder() }
                }
                val note = reminder?.observe(name, args)
                if (note.isNullOrBlank()) timedOut else timedOut + "\n\n" + note
            }
        } catch (e: Exception) {
            // 解析失败：返回正确转义的错误 JSON（含自愈提示），绝不让工具调用把会话打挂
            val msg = (e as? ToolArgsParseException)?.message
                ?: "工具参数解析失败：${e.message ?: e::class.simpleName}"
            errorResult(msg)
        }

        // ── 待办注入已移除（2026-12，与主控同款）──
        //
        // 待办工具照常给子 Agent 用（todo_write / list_todos 都在），
        // 移除的只是「每次工具返回都自动追加一份 <current-todos>」这层重复注入。
        // 子 Agent 想看待办，自己调 list_todos 就行 —— 它本来就知道自己列了什么。
        val pushMode = false
        // 排除：Agent 工具 + 待办任务工具 + 只读工具（避免重复/递归嵌套）
        val excludedTools = setOf(
            // Agent 工具
            "delegate_to_agent", "list_agents", "agent_status",
            "agent_cancel", "agent_complete", "agent_progress",
            // agent_workflow 的返回体本身就含整条工作流的待办摘要，追加会重复一遍
            "agent_workflow",
            // 待办任务工具（自身已经返回待办信息，追加会重复）
            "todo_write", "list_todos", "add_todo", "update_todo", "import_todos", "delete_todo",
            // 只读工具（不产生副作用，无需追加待办）
            "read_file", "get_block", "search_files", "glob", "grep",
            "search_and_read", "list_files", "saf_list_roots"
        )

        // 获取子 Agent 的 sessionId（用于待办隔离）
        val effectiveSessionId = sessionId ?: currentTask?.subSessionId

        val finalResult = if (pushMode && name !in excludedTools) {
            // 只推进本会话的任务：清单是全局共用的一份，别的会话/子代理写的条目不该
            // 混进这次推进的上下文（否则模型会对别人的任务瞎忙）。主人会话为空时不过滤。
            val todoCtx = com.mcp.TodoStore.toMarkdown(
                context,
                excludeDone = true,
                sessionId = effectiveSessionId,
                onlyOwnerSessionId = effectiveSessionId,
            )
            if (todoCtx.isNotBlank() && todoCtx != "当前没有任何待办任务。") {
                val stats = com.mcp.TodoStore.stats(context, sessionId = effectiveSessionId)
                val openCount = (stats[com.mcp.TodoStatus.PENDING] ?: 0) + (stats[com.mcp.TodoStatus.IN_PROGRESS] ?: 0)
                buildString {
                    append(rawResult)
                    append("\n\n<current-todos>\n")
                    append(todoCtx)
                    append("\n</current-todos>\n")
                    if (openCount > 0) {
                        append("提示：还有 $openCount 个待办步骤未完成。")
                    }
                }
            } else {
                rawResult
            }
        } else {
            rawResult
        }

        val toolResult = buildToolResult(callId, finalResult)
        // 子会话落盘口：主控链路没有挂 sink，这里对它是空操作。
        AgentRunSignal.recordTool(callId, name, arguments, rawResult)
        deferred.complete(toolResult)
    }

    /**
     * 把工具执行结果包装为行式工具结果块：
     *   tool_result: <callId>
     *   <原始工具输出>
     * 与主 Agent 共用同一份 [ToolMessages]，无定界块、零转义。
     */
    private fun buildToolResult(callId: String, rawResult: String): String =
        ToolMessages.lineResult(callId, rawResult)
}
