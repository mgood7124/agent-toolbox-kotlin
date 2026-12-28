package com.mcp.composition.plugin

import com.mcp.LogStore
import com.mcp.agent.AgentEvent
import com.mcp.agent.AgentLifecycle
import com.mcp.agent.AgentStopReason
import com.mcp.toolbox.Toolbox
import com.mcp.toolbox.toolResultIsError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 插件目录下的**事件面包屑**（`<插件根>/.cache/events.jsonl`）。
 *
 * ## 为什么要有它
 *
 * 插件此前只能通过 `hooks[]` 拦到**自己这一次**工具调用（pre-execute），拿到的是
 * 「我要调的这个工具」；它看不到「谁在跑」「刚才发生过什么」。红队那类插件的价值恰恰在于
 * **时序**：预检要知道会话里已经起过几个子 Agent、上一步工具是成功还是失败、谁在并行干活。
 * 这些信息只能在宿主侧观测，模型不会替你把它们写进参数里。
 *
 * 于是照 [PluginSkillSnapshot] 的同一个形态做：宿主把派生数据写进 `<插件根>/.cache/`，
 * 插件脚本自己读文件。**不新增工具位**（模型看不到，少一份工具清单开销）、
 * **不改 script / mcp / static 三种协议**（脚本侧零依赖，读文件即可）。
 *
 * ## 记哪几件事
 *
 * | kind | 来源 | 说明 |
 * | --- | --- | --- |
 * | `agent_start` | [AgentLifecycle] 的 `Start` | 子 Agent 建立（含父会话 id、label、深度） |
 * | `agent_end` | [AgentLifecycle] 的 `End` | 子 Agent 结算（含终态原因） |
 * | `tool_start` | [Toolbox.addExecuteHook] | 工具开始执行 |
 * | `tool_end` | [Toolbox.addResultHook] | 工具执行结束（`ok` 由结果信封判定） |
 *
 * `ProviderRemoved` 故意不落盘：它不是「起停」事件，写进去只会让脚本多一种要忽略的 kind。
 *
 * ## 只写摘要，不写正文
 *
 * 工具入参 / 结果动辄几十 MB（read_file 一个文件、run_bash 一段日志）。**只落摘要**：
 * 工具名 + 参数**键名**（不是值，值里可能有口令）、结果长度 + 首行，统统截到
 * [SUMMARY_MAX_CHARS]。要正文的插件自己去调工具或读它自己写的产物。
 *
 * ## 体积自己管
 *
 * 单文件超过 [MAX_BYTES]（512 KB）就轮换成 `events.jsonl.1`（只留一份旧的，再轮换就覆盖它）。
 * 不做无界增长：插件根在用户目录里，涨到几百 MB 会连带拖慢插件扫描与备份。
 *
 * ## 失败一律吞掉
 *
 * 写盘失败、插件目录不可写、钩子回调里任何异常 → 只 [LogStore.w]，**绝不向上抛**。
 * 和 [PluginSkillSnapshot] 的「派生数据不影响主流程」是同一条原则：
 * 面包屑写不出来，只是插件少看一眼现场，不能因此让用户的工具调用失败。
 *
 * ## 与 `directoryHash` 的关系
 *
 * 落在 `.cache/`：插件重扫用「整目录 SHA-256」判断内容是否变化，那里已显式跳过该目录
 * （见 `PluginManager.directoryHash`）。事件文件每次内容都不同，算进哈希会让插件被
 * 永久判成「已变化」，每次重扫都重新激活一遍。
 */
object PluginEventBreadcrumb {

    /** 事件格式版本。脚本据此判断「这份文件是老宿主写的、字段可能对不上」。 */
    const val VERSION = 1

    /** 事件文件所在的隐藏目录（与技能快照共用，见 [PluginSkillSnapshot.CACHE_DIR]）。 */
    const val CACHE_DIR = PluginSkillSnapshot.CACHE_DIR

    /** 事件文件名。 */
    const val FILE_NAME = "events.jsonl"

    /** 轮换后的旧文件名（只留一份）。 */
    const val ROTATED_NAME = "events.jsonl.1"

    /** 单文件字节上限；超过就在**写新行之前**轮换。 */
    const val MAX_BYTES = 512L * 1024L

    /** 摘要字段字符上限（给模型/脚本看的一句话，不是正文）。 */
    const val SUMMARY_MAX_CHARS = 200

    /** 事件文件的落点（不看是否存在，只算路径）。 */
    fun fileOf(pluginRoot: File): File = File(File(pluginRoot, CACHE_DIR), FILE_NAME)

    /** 轮换后的旧文件落点。 */
    fun rotatedFileOf(pluginRoot: File): File = File(File(pluginRoot, CACHE_DIR), ROTATED_NAME)

    // ── 运行时状态 ────────────────────────────────────────────────────────────
    //
    // 全部经 [lock] 保护：start/stop 发生在「建运行时 / 销毁运行时」（低频），
    // 事件回调发生在工具热路径（高频并发读）——所以回调只读快照、只做追加写。

    private val lock = Any()

    @Volatile
    private var rootsProvider: (() -> List<File>)? = null

    @Volatile
    private var lifecycleListener: ((AgentEvent) -> Unit)? = null

    @Volatile
    private var undoExecuteHook: (() -> Unit)? = null

    @Volatile
    private var undoResultHook: (() -> Unit)? = null

    /**
     * 代次。每次 start/stop 自增。
     *
     * 为什么需要：`stop()` 摘钩子是「从列表里移除」，但**已经在执行中的**一次回调仍会跑完；
     * 若此时 `start()` 又挂了新钩子，旧回调会用新配置再写一遍 —— 表现为「停止后文件里
     * 还多出一条」。回调捕获自己那一代，代次不符就静默退出。
     */
    @Volatile
    private var generation: Long = 0

    /** 最后一条 agent 事件的父会话 id：工具事件拿不到执行期会话时用它兜底。 */
    @Volatile
    private var lastParentSessionId: String = ""

    /** 累计成功追加的行数（单测据此断言「只写了一份」，不依赖时间）。 */
    private val appended = AtomicLong(0)

    /** 挂当前订阅的那份工具箱（`stop(toolbox)` 据此判断「该不该摘」）。 */
    @Volatile
    private var boundToolbox: Toolbox? = null

    /** 当前是否已接上（诊断与单测用）。 */
    fun isRunning(): Boolean = lifecycleListener != null

    /** 累计追加成功的事件行数（单测用；运行期也可拿来做健康检查）。 */
    fun appendCount(): Long = appended.get()


    // ── 接线 ──────────────────────────────────────────────────────────────────

    /**
     * 接上事件源。**幂等**：重复调用等于「先摘干净再重挂」，不会挂出两份订阅。
     *
     * @param pluginRoots 目标插件根目录（调用方传 `pluginManager.enabledRoots()` 这样的**现取**
     *                    函数，而不是一次性快照 —— 插件随时可能被启用/禁用，快照会让事件写进
     *                    已停用的插件目录，也会让新启用的插件永远收不到事件）。
     * @param toolbox     进程级工具注册表；两个钩子都挂在它上面。
     */
    fun start(pluginRoots: () -> List<File>, toolbox: Toolbox) {
        synchronized(lock) {
            stopLocked()
            val gen = generation
            rootsProvider = pluginRoots
            boundToolbox = toolbox
            // 上一轮遗留的父会话 id 不能带过来：工具事件的 session 兜底靠它，
            // 留着会让「重建后的第一发事件」记到上一个运行时看到过的会话上。
            lastParentSessionId = ""

            val listener: (AgentEvent) -> Unit = { event ->
                // 每一条都自己兜住：生命周期总线的监听者抛错会被总线记日志，
                // 但这里再兜一层，因为 `gen` 判定之后的分支里我们自己也会抛。
                try {
                    if (gen == generation) onAgentEvent(event)
                } catch (t: Throwable) {
                    LogStore.w("PLUGIN", "事件面包屑处理生命周期事件失败（已忽略）: " + t.message)
                }
            }
            lifecycleListener = listener
            AgentLifecycle.subscribeAll(listener)

            // 工具开始：环绕钩子的**前半段**。不调用 next 就返回会吞掉工具执行，
            // 所以这里只做记录、随后原样 next()。
            undoExecuteHook = toolbox.addExecuteHook { toolName, arguments, next ->
                if (gen == generation) {
                    runCatching {
                        emit(
                            kind = KIND_TOOL_START,
                            session = currentSession(),
                            tool = toolName,
                            ok = true,
                            summary = "参数键: " + keysOf(arguments),
                        )
                    }.onFailure { LogStore.w("PLUGIN", "事件面包屑记工具开始失败（已忽略）: " + it.message) }
                }
                next()
            }

            // 工具结束：只读观测钩子（结果已定型，改不了也不改）。
            undoResultHook = toolbox.addResultHook { toolName, arguments, result ->
                if (gen == generation) {
                    runCatching {
                        emit(
                            kind = KIND_TOOL_END,
                            session = currentSession(),
                            tool = toolName,
                            ok = !toolResultIsError(result),
                            summary = "结果 " + result.length + " 字符: " + firstLineOf(result),
                        )
                    }.onFailure { LogStore.w("PLUGIN", "事件面包屑记工具结束失败（已忽略）: " + it.message) }
                }
            }
        }
    }

    /** 摘掉订阅与两个钩子。重复调用安全。 */
    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    /**
     * **只摘掉挂在 [toolbox] 上的那一份**。重复调用安全，传错实例则什么都不做。
     *
     * 为什么需要带参版本：运行时是「实例级」的（`ToolRuntimeHolder` 会销毁并重建），
     * 而本单例是进程级的。老实例 `destroy()` 时若无条件 `stop()`，
     * 会把**新实例刚接好的订阅**一起摘掉 —— 表现为重建一次之后面包屑就再也不写了，
     * 而且日志里什么异常都没有。带 toolbox 判定是零成本的：比较的是引用。
     */
    fun stop(toolbox: Toolbox) {
        synchronized(lock) {
            if (boundToolbox !== toolbox) return
            stopLocked()
        }
    }

    /** 摘干净（调用方必须已持 [lock]）。 */
    private fun stopLocked() {
        // 先抬代次：让「已经在跑的回调」自行退出，再摘钩子。
        generation++
        lifecycleListener?.let { listener ->
            runCatching { AgentLifecycle.unsubscribeAll(listener) }
                .onFailure { LogStore.w("PLUGIN", "事件面包屑退订失败（已忽略）: " + it.message) }
        }
        lifecycleListener = null
        undoExecuteHook?.let { undo -> runCatching { undo() } }
        undoExecuteHook = null
        undoResultHook?.let { undo -> runCatching { undo() } }
        undoResultHook = null
        rootsProvider = null
        boundToolbox = null
    }

    /** 生命周期事件 → 一行。 */
    private fun onAgentEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.Start -> {
                // 工具事件拿不到执行期会话（工具页手动执行、主控链路无 SessionElement）时用它兜底。
                lastParentSessionId = event.parentSessionId
                emit(
                    kind = KIND_AGENT_START,
                    session = event.parentSessionId,
                    tool = "",
                    ok = true,
                    summary = "起 " + labelOf(event.label, event.subSessionId) +
                        "（" + event.agentDisplayName + "，深度 " + event.depth + "）",
                    at = event.at,
                )
            }
            is AgentEvent.End -> {
                lastParentSessionId = event.parentSessionId
                emit(
                    kind = KIND_AGENT_END,
                    session = event.parentSessionId,
                    tool = "",
                    // 「正常做完」才算 ok；预算用尽 / 被截断都算没做完（与 stopReasonText 的口径一致）。
                    ok = event.stopReason == AgentStopReason.COMPLETED,
                    summary = "停 " + labelOf(event.label, event.subSessionId) +
                        "（" + event.stopReason.wire + "）" + event.summary,
                    at = event.at,
                )
            }
            // 后端下线不是「起停」，落进面包屑只会让脚本多一种要忽略的 kind。
            is AgentEvent.ProviderRemoved -> Unit
        }
    }

    // ── 渲染与落盘 ─────────────────────────────────────────────────────────────

    /**
     * 把一条事件追加到**每个**已启用插件根下。
     *
     * 供单测与内部调用；运行期由 [start] 装上的钩子/监听者触发。
     *
     * @param summary 摘要（会被截到 [SUMMARY_MAX_CHARS]；**不要**传完整入参/结果正文）。
     */
    fun emit(
        kind: String,
        session: String,
        tool: String,
        ok: Boolean,
        summary: String,
        at: Long = System.currentTimeMillis(),
    ) {
        val roots = runCatching { rootsProvider?.invoke().orEmpty() }.getOrElse { emptyList() }
        if (roots.isEmpty()) return
        val line = render(kind, at, session, tool, ok, summary)
        for (root in roots) appendLine(root, line)
    }

    /** 渲染一行 JSON（不含换行）。字段顺序固定，方便脚本按行 diff。 */
    fun render(
        kind: String,
        at: Long,
        session: String,
        tool: String,
        ok: Boolean,
        summary: String,
    ): String = buildJsonObject {
        put("v", VERSION)
        put("ts", at)
        put("kind", kind)
        put("session", session)
        put("tool", tool)
        put("ok", ok)
        put("summary", clip(summary))
    }.toString()

    /**
     * 追加一行到单个插件根。
     *
     * 目录不存在就**不写**（不 mkdirs 凭空造插件目录 —— 与 [PluginSkillSnapshot] 同一条约束：
     * 凭空造出的空目录会让下次扫描多出一个插件）。
     */
    private fun appendLine(root: File, line: String) {
        if (!root.isDirectory) return
        try {
            val cache = File(root, CACHE_DIR)
            if (!cache.isDirectory && !cache.mkdirs() && !cache.isDirectory) return
            val file = File(cache, FILE_NAME)
            rotateIfNeeded(file)
            file.appendText(line + "\n", Charsets.UTF_8)
            appended.incrementAndGet()
        } catch (t: Throwable) {
            // 包含「目录不可写」：权限、只读挂载、磁盘满都在这里被吃掉。
            LogStore.w("PLUGIN", "事件面包屑写入失败（已忽略）: " + root.absolutePath + " / " + t.message)
        }
    }

    /**
     * 体积闸：超过 [MAX_BYTES] 就轮换成 `events.jsonl.1`（只留一份旧的，再轮换覆盖它）。
     *
     * 先删后改名：`renameTo` 在目标已存在时的行为是平台相关的（Linux 覆盖、部分挂载点失败），
     * 显式删掉更稳定。改名失败（少数挂载点不允许）就退回「清空」，宁可丢旧档也不能让它无界增长。
     */
    internal fun rotateIfNeeded(file: File) {
        try {
            if (!file.isFile || file.length() <= MAX_BYTES) return
            val rotated = File(file.parentFile, ROTATED_NAME)
            if (rotated.exists()) rotated.delete()
            if (!file.renameTo(rotated)) {
                runCatching { file.writeText("", Charsets.UTF_8) }
            }
        } catch (t: Throwable) {
            LogStore.w("PLUGIN", "事件面包屑轮换失败（已忽略）: " + file.absolutePath + " / " + t.message)
        }
    }

    // ── 小工具 ────────────────────────────────────────────────────────────────

    /** 摘要截断：换行压成空格（一行一条），超长直接截断（不写省略号，节省字节）。 */
    fun clip(text: String, max: Int = SUMMARY_MAX_CHARS): String {
        val one = text.replace('\n', ' ').replace('\r', ' ').trim()
        return if (one.length <= max) one else one.substring(0, max)
    }

    /**
     * 参数的**键名**，不落值。
     *
     * 值里可能有口令、手机号、一整段正文：插件要的是「这次调用大概在干什么」，
     * 键名足够（`read_file` + `path` 就能猜到意图），值属于会话隐私。
     */
    private fun keysOf(arguments: JsonObject): String =
        if (arguments.isEmpty()) "（无）" else arguments.keys.joinToString(",")

    private fun firstLineOf(result: String): String =
        result.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    private fun labelOf(label: String, subSessionId: String?): String =
        label.ifBlank { subSessionId?.take(8).orEmpty() }.ifBlank { "?" }

    /** 当前执行所属会话；拿不到时回落到最后一条子 Agent 事件的父会话。 */
    private fun currentSession(): String {
        val now = runCatching { com.mcp.ptc.currentSessionId() }.getOrNull().orEmpty()
        return now.ifBlank { lastParentSessionId }
    }

    internal const val KIND_AGENT_START = "agent_start"
    internal const val KIND_AGENT_END = "agent_end"
    internal const val KIND_TOOL_START = "tool_start"
    internal const val KIND_TOOL_END = "tool_end"
}
