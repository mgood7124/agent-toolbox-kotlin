package com.mcp.xposed

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.mcp.MainActivity
import com.mcp.agent.AgentOrchestrator
import com.mcp.composition.SessionToolboxes
import com.mcp.composition.ToolRuntimeHolder
import com.mcp.core.prompt.PresetPromptOverride
import com.mcp.core.prompt.SystemPromptComposer
import com.mcp.core.session.AgentRunLimits
import com.mcp.core.skill.SkillRepository
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.parseToolCallsForHost
import com.mcp.toolbox.ToolMessages
import com.mcp.toolbox.handlerFailureMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Xposed 通道的**主 App 侧引擎**：跑在 `com.mcp` 进程，由 [XposedBridgeProvider] 的
 * `call()` 驱动。官方 DeepSeek App 进程里只留「读屏 + 写输入框」两件事，
 * 协议、工具、运行参数全部在这里，保证与现有 Agent 链路同源。
 *
 * ## 闭环
 * 1. 用户任务（模块从输入框清空事件捕获，或主 App 经 `enqueue_task` 下发）
 *    → [buildOpeningPrompt] 组包出「系统提示词 + 协议指南 + 工具清单 + 任务」→ `send`；
 * 2. 模块把文本写进 DeepSeek 输入框并发送，随后用 `ack` 回报**发送后的屏幕文本**作为基线
 *    （关键：基线里已经含了指南示例，后续增量只剩助手回复，不会把示例误执行）；
 * 3. 模块周期抓屏 → [XposedChannelProtocol.TextStability] 判定本轮生成结束
 *    → [parseToolCallsForHost] 四套协议解析 → [SessionToolboxes] 执行 MCP 工具
 *    → 按**会话协议风格三态**对称封装结果 → `send` 写回输入框；
 * 4. 无工具调用即 done；[AgentRunLimits.verdict] 卡住最大轮数与整体超时，
 *    [AgentRunLimits.continuationDelayMs] 施加任务间隔与抖动。
 *
 * ## 为什么 jitter 恒为 true
 * 这条通道是**文本工具协议**（模型在正文里写调用，宿主解析），与 `DEEPSEEK_REVERSE` /
 * `WEB_AUTOMATION` 同口径，`usesTextToolProtocol` 的判据在这里等价于常量 true。
 * 故设 5s 时实际落在 5~8s（AGENTS.md §4.16），不因「后端枚举里没有 Xposed」而漏掉抖动。
 */
class XposedChannelEngine(private val appContext: Context) {

    private enum class Phase { NEW, WAITING_ACK, WAITING_REPLY, DONE }

    /**
     * 一条 Xposed 通道会话（= 一个 DeepSeek 网页对话）。
     *
     * [roundsUsed] 是**该会话自己**的累计工具续聊轮数，不跨会话合计：
     * 不同 sessionId 各自一个实例，各算各的；同一会话跨任务继续累计（见 [beginTask]）。
     */
    private class Session(val id: String) {
        var phase: Phase = Phase.NEW
        var baseline: String = ""
        var roundsUsed: Int = 0
        var startedAtMs: Long = 0L
        val stability = XposedChannelProtocol.TextStability(XposedChannelContract.STABLE_TICKS)
        val consumedCallIds: MutableSet<String> = mutableSetOf()
        var pendingTask: String? = null
        var lastStyle: String = "line"
        var lastReason: String = ""
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    @Volatile private var runtimeReady = false

    /** 工具箱 / 预设 / 自定义人设的组合根，冷启动由 Provider 首次 call 触发。 */
    private fun ensureRuntime() {
        if (runtimeReady) return
        synchronized(this) {
            if (runtimeReady) return
            // ToolRuntimeFactory.create 内部会 PresetRuntime.bootstrap + SessionToolboxes.bind，
            // 一条调用即可让工具箱、会话预设、自定义人设全部就绪。
            ToolRuntimeHolder.get(appContext, AuthPrefs(appContext))
            runtimeReady = true
        }
    }

    private fun isEnabled(): Boolean = appContext
        .getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
        .getBoolean(PREF_ENABLED, true)

    /** 与 ChatBridge.agentRunLimits / AgentOrchestrator.refreshSettings 完全同一组 key。 */
    private fun runLimits(): AgentRunLimits.Limits {
        val p = appContext.getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
        return AgentRunLimits.resolve(
            maxRoundsRaw = p.getInt(AgentOrchestrator.PREF_MAX_ROUNDS, AgentRunLimits.DEFAULT_MAX_ROUNDS),
            timeoutSecRaw = p.getInt("agent_timeout_sec", AgentRunLimits.DEFAULT_TIMEOUT_SEC),
            taskIntervalSecRaw = p.getFloat("task_interval_sec", AgentRunLimits.DEFAULT_TASK_INTERVAL_SEC),
            retryMaxRaw = p.getInt("retry_max", AgentRunLimits.DEFAULT_RETRY_MAX),
            retryIntervalSecRaw = p.getFloat("retry_interval_sec", AgentRunLimits.DEFAULT_RETRY_INTERVAL_SEC),
        )
    }

    private fun styleOf(s: Session): PresetPromptOverride.ProtocolStyle =
        PresetPromptOverride.snapshotFor(s.id).protocolStyle

    fun handle(method: String, extras: Bundle?): Bundle {
        val out = Bundle()
        if (!isEnabled()) {
            out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_STOP)
            out.putString(XposedChannelContract.KEY_REASON, "disabled")
            return out
        }
        return try {
            ensureRuntime()
            when (method) {
                XposedChannelContract.METHOD_HELLO -> hello(out)
                XposedChannelContract.METHOD_STATUS -> status(out, extras)
                XposedChannelContract.METHOD_RESET -> {
                    extras?.getString(XposedChannelContract.KEY_SESSION_ID)?.let { sessions.remove(it) }
                    idle(out)
                }
                XposedChannelContract.METHOD_ENQUEUE_TASK -> {
                    val s = session(sessionIdOf(extras))
                    val task = extras?.getString(XposedChannelContract.KEY_TASK).orEmpty()
                    synchronized(s) {
                        s.pendingTask = task.ifBlank { null }
                        if (s.pendingTask != null && (s.phase == Phase.NEW || s.phase == Phase.DONE)) {
                            beginTask(out, s)
                        } else idle(out)
                    }
                }
                XposedChannelContract.METHOD_ACK -> {
                    val sid = sessionIdOf(extras)
                    val s = session(sid)
                    synchronized(s) {
                        s.baseline = extras?.getString(XposedChannelContract.KEY_TEXT).orEmpty()
                        s.stability.reset()
                        s.phase = Phase.WAITING_REPLY
                        idle(out)
                    }
                }
                XposedChannelContract.METHOD_SUBMIT -> {
                    val sid = sessionIdOf(extras)
                    val s = session(sid)
                    synchronized(s) { submit(out, s, extras) }
                }
                else -> {
                    out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_STOP)
                    out.putString(XposedChannelContract.KEY_REASON, "unknown_method:$method")
                    out
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "handle($method) 失败", e)
            out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_STOP)
            out.putString(XposedChannelContract.KEY_REASON, "error:" + (e.message ?: e.javaClass.simpleName))
            out
        }
    }

    private fun hello(out: Bundle): Bundle {
        out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_IDLE)
        out.putBoolean(XposedChannelContract.KEY_ENABLED, true)
        out.putInt(XposedChannelContract.KEY_VERSION, XposedChannelContract.ENGINE_VERSION)
        out.putLong(XposedChannelContract.KEY_POLL_MS, XposedChannelContract.DEFAULT_POLL_MS)
        // 语义树增强开关（默认开）：模块侧据此用 root 启用占位无障碍服务，
        // 让官方 DeepSeek 的 Compose 维护语义树（否则语义树读屏/面板几何实测全失效）。
        out.putBoolean(
            XposedChannelContract.KEY_SEMANTICS_BOOST,
            appContext.getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
                .getBoolean(PREF_SEMANTICS_BOOST, true),
        )
        return out
    }

    private fun status(out: Bundle, extras: Bundle?): Bundle {
        val s = sessions[sessionIdOf(extras)]
        out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_IDLE)
        out.putInt(XposedChannelContract.KEY_ROUNDS, s?.roundsUsed ?: 0)
        out.putString(XposedChannelContract.KEY_LAST_STYLE, s?.lastStyle ?: "line")
        out.putString(XposedChannelContract.KEY_REASON, s?.lastReason.orEmpty())
        return out
    }

    private fun idle(out: Bundle): Bundle {
        out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_IDLE)
        return out
    }

    private fun sessionIdOf(extras: Bundle?): String =
        extras?.getString(XposedChannelContract.KEY_SESSION_ID)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_SESSION_ID

    private fun session(id: String): Session = sessions.computeIfAbsent(id) { Session(it) }

    private fun submit(out: Bundle, s: Session, extras: Bundle?): Bundle {
        val screenText = extras?.getString(XposedChannelContract.KEY_TEXT).orEmpty()
        val taskFromInput = extras?.getString(XposedChannelContract.KEY_TASK)

        // 只有空闲态才接受「用户刚在 DeepSeek 里发了一条新消息」。
        // WAITING_REPLY 阶段输入框的清空是模块自己写回工具结果造成的，绝不能当新任务。
        if (!taskFromInput.isNullOrBlank() && (s.phase == Phase.NEW || s.phase == Phase.DONE)) {
            s.pendingTask = taskFromInput
            return beginTask(out, s)
        }
        return when (s.phase) {
            Phase.NEW, Phase.DONE, Phase.WAITING_ACK -> idle(out)
            Phase.WAITING_REPLY -> onReplyTick(out, s, screenText)
        }
    }

    private fun beginTask(out: Bundle, s: Session): Bundle {
        val task = s.pendingTask.orEmpty()
        s.pendingTask = null
        // 轮数按**会话**算，不按「任务」算：这里清零的话，同一条 DeepSeek 对话里
        // 每发一条新消息就白送满额轮数，续聊上限形同虚设。
        // 会话被销毁（METHOD_RESET 移除 Session 实例）时才真正归零。
        // 注意：不同 sessionId 是不同 Session 实例，各自计数、互不合计。
        if (s.startedAtMs == 0L) s.roundsUsed = 0
        s.startedAtMs = SystemClock.elapsedRealtime()
        s.consumedCallIds.clear()
        s.baseline = ""
        s.stability.reset()
        s.lastReason = ""
        val prompt = buildOpeningPrompt(s, task)
        s.phase = Phase.WAITING_ACK
        return send(out, prompt, delayMs = 0L)
    }

    /**
     * 首轮文本：直接复用 [SystemPromptComposer.composeDeepSeek]，它会按会话协议风格
     * 挑 line / xml / json 指南，并输出与之匹配的工具清单（`toProtocolTools`），
     * 同时带上自定义人设、`bare` 极简模式、`allowedTools` 白名单、MCP 清单。
     * 这就是「工具调用格式化」的模型侧：不另写一套指南，也不锁死单一解析器。
     */
    private fun buildOpeningPrompt(s: Session, task: String): String {
        // 注入点（MCP 清单等）已由 ServiceWiring 在 App.onCreate 统一注册，composer 每次组包现取，
        // 这里不必再赋一次值 —— 原先这里也是「每多一条渠道就多写一份赋值」的现场之一。
        val composer = SystemPromptComposer(appContext, SkillRepository(appContext))
        return composer.composeDeepSeek(
            toolbox = SessionToolboxes.forSession(s.id),
            userText = task,
            override = PresetPromptOverride.snapshotFor(s.id),
        )
    }

    private fun onReplyTick(out: Bundle, s: Session, screenText: String): Bundle {
        if (!s.stability.observe(screenText)) {
            out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_WAIT)
            out.putLong(XposedChannelContract.KEY_DELAY_MS, XposedChannelContract.DEFAULT_POLL_MS)
            return out
        }
        val style = styleOf(s)
        s.lastStyle = style.name.lowercase()
        val delta = XposedChannelProtocol.visibleTextDelta(s.baseline, screenText)
        // 解析与执行后基线前移到本轮屏幕文本，下一轮只读新增部分。
        s.baseline = screenText

        val calls = parseToolCallsForHost(delta)
            .filter { (callId, _, _) -> callId.isBlank() || s.consumedCallIds.add(callId) }
        if (calls.isEmpty()) return stop(out, s, "done")

        val limits = runLimits()
        val elapsed = SystemClock.elapsedRealtime() - s.startedAtMs
        when (AgentRunLimits.verdict(s.roundsUsed, elapsed, limits)) {
            AgentRunLimits.Verdict.MAX_ROUNDS -> return stop(out, s, "max_rounds")
            AgentRunLimits.Verdict.TIMEOUT -> return stop(out, s, "timeout")
            AgentRunLimits.Verdict.ALLOW -> Unit
        }

        val names = HashMap<String, String>()
        val results = ArrayList<Pair<String, String>>(calls.size)
        for ((callId, name, argumentsJson) in calls) {
            val raw = executeWithRetry(s, name, argumentsJson, limits)
            names[callId] = name
            results += callId to wrapResult(callId, raw, style, name)
        }
        // 与调用侧对称的批量结果：三态各自走 ToolMessages，JSON 带工具名。
        val prompt = when (style) {
            PresetPromptOverride.ProtocolStyle.XML -> ToolMessages.xmlResults(results)
            PresetPromptOverride.ProtocolStyle.JSON -> ToolMessages.jsonResults(results, names)
            PresetPromptOverride.ProtocolStyle.LINE -> ToolMessages.lineResults(results)
        }
        s.roundsUsed++
        s.phase = Phase.WAITING_ACK
        // 文本协议后端同口径：基础间隔 + [0,3s] 抖动（设 5s → 5~8s，含 8s 上界）。
        val delay = AgentRunLimits.continuationDelayMs(
            taskIntervalMs = limits.taskIntervalMs,
            jitterEnabled = true,
            randomMs = Random.Default.nextLong(AgentRunLimits.JITTER_MAX_MS + 1),
        )
        Log.i(TAG, "第 ${s.roundsUsed} 轮：${calls.size} 个工具调用，间隔 ${delay}ms，风格 ${s.lastStyle}")
        return send(out, prompt, delay)
    }

    /** 工具执行：Binder 线程上同步等待，失败按 Agent 运行参数的 retry 口径重试。 */
    private fun executeWithRetry(
        s: Session,
        name: String,
        argumentsJson: String,
        limits: AgentRunLimits.Limits,
    ): String {
        var lastError = ""
        repeat(limits.retryMax) { attempt ->
            try {
                val raw = runBlocking {
                    withTimeout(TOOL_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            SessionToolboxes.forSession(s.id).dispatch(name, argumentsJson)
                        }
                    }
                }
                return XposedChannelProtocol.clampResult(raw)
            } catch (e: Exception) {
                lastError = handlerFailureMessage(name, e)
                Log.w(TAG, "工具 $name 第 ${attempt + 1} 次失败：$lastError")
                if (attempt < limits.retryMax - 1) Thread.sleep(limits.retryIntervalMs)
            }
        }
        return XposedChannelProtocol.clampResult("工具执行失败：$name：$lastError")
    }

    private fun wrapResult(
        callId: String,
        raw: String,
        style: PresetPromptOverride.ProtocolStyle,
        name: String,
    ): String = when (style) {
        PresetPromptOverride.ProtocolStyle.XML -> ToolMessages.xmlResult(callId, raw)
        PresetPromptOverride.ProtocolStyle.JSON -> ToolMessages.jsonResult(callId, raw, name)
        PresetPromptOverride.ProtocolStyle.LINE -> ToolMessages.lineResult(callId, raw)
    }

    private fun send(out: Bundle, payload: String, delayMs: Long): Bundle {
        out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_SEND)
        out.putString(XposedChannelContract.KEY_PAYLOAD, payload)
        out.putLong(XposedChannelContract.KEY_DELAY_MS, delayMs)
        return out
    }

    private fun stop(out: Bundle, s: Session, reason: String): Bundle {
        s.lastReason = reason
        s.phase = Phase.DONE
        out.putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_STOP)
        out.putString(XposedChannelContract.KEY_REASON, reason)
        return out
    }

    companion object {
        private const val TAG = "XPOSED_CHANNEL"
        /** 设置页与 Provider 共用同一个 key，避免两处拼字符串分叉（AGENTS.md §1.2）。 */
        const val PREF_ENABLED = "xposed_channel_enabled"
        const val PREF_SEMANTICS_BOOST = "xposed_semantics_boost"
        private const val DEFAULT_SESSION_ID = "xposed-default"
        private const val TOOL_TIMEOUT_MS = 120_000L
    }
}
