package com.mcp

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.mcp.LogStore
import com.mcp.core.prompt.modelDirectToolAllowed
import com.mcp.core.prompt.ptcDirectCallRejectionFor
import com.mcp.core.prompt.ptcRequestContext
import com.mcp.core.prompt.ptcUnknownToolRejection
import com.mcp.compaction.CompactionTransaction
import com.mcp.compaction.ContextCompactor
import com.mcp.compaction.ToolResultSpill
import com.mcp.compaction.SurfaceChangedException
import com.mcp.chat.MessageIdSpace
import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ChatSession
import com.mcp.core.chat.LocalMessageTree
import com.mcp.core.chat.ToolCallData
import com.mcp.core.prompt.PresetPromptOverride
import com.mcp.core.prompt.PromptBlockId
import com.mcp.core.prompt.PromptBlockConfig
import com.mcp.core.prompt.SystemPromptComposer
import com.mcp.preset.PromptBlockPrefs
import com.mcp.core.skill.SkillRepository
import com.mcp.core.session.AgentRunLimits
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.DeepSeekApi
import com.mcp.deepseek.DeepSeekException
import com.mcp.deepseek.MessageEvent
import com.mcp.composition.SessionToolboxes
import com.mcp.composition.ToolRuntimeHolder
import com.mcp.composition.plugin.PluginUiNode
import com.mcp.composition.plugin.PluginUiPress
import com.mcp.preset.PresetManager
import com.mcp.preset.PresetRuntime
import com.mcp.data.LocalStore
import com.mcp.core.llm.BackendType
import com.mcp.core.llm.wireReason
import com.mcp.core.llm.backendCredentialsSatisfied
import com.mcp.llm.LLMClient
import com.mcp.llm.LLMClientFactory
import com.mcp.llm.LLMConfig
import com.mcp.llm.LLMRequest
import com.mcp.llm.RawCapture
import com.mcp.llm.OpenAIException
import com.mcp.toolbox.ToolDef
import com.mcp.core.prompt.modelFacingTools
import com.mcp.core.tool.stableModelTools
import com.mcp.core.tool.toolFingerprint
import com.mcp.toolbox.errorResult
import com.mcp.toolbox.parseToolArguments
import com.mcp.toolbox.ToolArgsParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import java.util.Locale
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat

/**
 * WebView 与原 DeepSeek 能力之间的桥接。
 *
 * 前端 chat.html 不再访问网络，而是通过 `window.ChatBridge.*` 调用本类方法，
 * 由 App 内已登录的 token 和当前会话 id 去请求 DeepSeek，再把 SSE 事件流回传给页面。
 */
/** 附件图片预览上限（超出则该图仅在气泡显示占位，不生成 data URL）。 */
private const val MAX_IMAGE_PREVIEW_BYTES = 3L * 1024 * 1024

/** 附件文本内容读取上限（超出则只注入提示，不读完整内容）。 */
private const val MAX_TEXT_ATTACH_BYTES = 512L * 1024

/**
 * 走 Files API 通道的文档扩展名。
 *
 * 这些是**二进制**格式：既不能当图片（image_url 只收图片字节），也不能当文本读
 *（读出来是乱码）。它们的唯一送达方式是 `POST /files` 换 file_id。
 * 纯文本类（md/txt/csv/json/代码…）**不在**这里——它们继续走文本注入通道，
 * 那条路不依赖网关是否实现 /files，兼容性更好。
 */
private val DOCUMENT_EXTENSIONS = setOf(
    "pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "epub", "mobi", "rtf", "odt", "odp", "ods",
)

/**
 * 内部伪工具名集合：由解析器合成、**不是模型真正发起的工具调用**。
 *
 *  - __parse_error__：行式解析失败（未执行），arguments.error 是给模型的改正提示。
 *  - __repair_note__：信封自愈成功（已执行），arguments.error 是「你这次的格式哪里不规范」
 *    的提醒。存在的意义是让模型**感知到**自己格式有误，否则静默修复 = 训练坏习惯。
 *
 * 两者都只走「结果回传模型」的内部通道，**不呈现为工具卡片**（callId 为空，前端对不上）。
 */
private val INTERNAL_TOOL_NAMES = setOf("__parse_error__", "__repair_note__")

class ChatBridge(
    private val auth: AuthPrefs,
    private val context: Context
) {
    /**
     * 当前前台 WebView（会话 WebView 池模式下由宿主在 attach 时更新）。
     * 所有 window.onChatEvent 事件只推给它；为 null 或未挂载时静默丢弃。
     */
    @Volatile internal var frontWebView: WebView? = null

    /**
     * 宿主注入：按会话 id 取该会话**自己的**页面（Tabs 的会话 WebView 池）。
     *
     * 池模式下每个会话有独立 WebView 与 JS 上下文。后台会话的事件投给它自己的页面，
     * 页面就能一直保持最新，不必等切回前台时整页拆掉重建——原先只在事件落在前台会话时
     * 才推送、后台会话一律标脏，切回时 destroy + 重载 chat.html：输入框内容、滚动位置全丢，
     * 并行会话来回切换时最明显。池中没有该页面（未打开 / 已被 LRU 淘汰）时返回 null，
     * 调用方退回「标脏、切回时确定性重建」的老路径。
     */
    @Volatile internal var sessionWebViewProvider: ((sid: String) -> WebView?)? = null

    /**
     * 已被宿主 destroy() 的会话 WebView（身份比较，弱引用避免长期持有页面）。
     *
     * 事件可能从 IO 线程经 wv.post {} 投递，排队期间页面可能已被 LRU 淘汰并 destroy()。
     * 对已销毁的 WebView 调 evaluateJavascript 会打挂渲染进程（并行多会话时切换/淘汰频繁，
     * 命中率不低），故投递前与落地前都要复查。
     */
    /**
     * 「事件投递失败」日志的去重表：sid → 上次已打过日志的 event 名。
     *
     * 为什么要有：投递失败时每帧（thinking 每秒 20+ 条）都打一条日志，179 条刷屏把
     * LogStore 的 200 条环形缓冲挤满 —— 真正的原因日志（teardown / 渲染进程崩溃）
     * 被挤掉，bug.txt 里只剩刷屏、看不到根因（真机现场 01:49）。
     *
     * 规则：同一个 sid 的同一个 event 只打一次；投递成功（或换了 event）才重置。
     * 这样一次故障只留一条日志，恢复后再故障会再打一条。
     */
    private val failedEventLogged = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val destroyedWebViews: MutableSet<WebView> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<WebView, Boolean>())
    )

    /** 宿主销毁某会话页面时调用：摘掉前台指针并登记，杜绝向已销毁的 WebView 投递事件。 */
    internal fun onWebViewDestroyed(wv: WebView) {
        destroyedWebViews.add(wv)
        if (frontWebView === wv) frontWebView = null
    }

    /**
     * 宿主注入：某「不在前台」的会话产生了流更新或流完成（其 WebView 页面已错过这些事件）。
     * 宿主据此把该会话标记为脏，下次换入前台时走确定性重建补齐视图。
     */
    @Volatile internal var onOffstageStreamEvent: ((sid: String) -> Unit)? = null
    /**
     * 宿主注入：任一会话的流开始（active=true）或流结束（active=false）时回调。
     * 会话列表据此显示/隐藏生成中动画（loading.gif）。回调可能来自 IO 线程，宿主需自行切主线程。
     */
    @Volatile internal var onStreamActivityChange: ((sid: String, active: Boolean) -> Unit)? = null

    /**
     * 宿主注入：某会话「是否正在等用户回答 ask_user」发生变化时回调（sid）。
     * 会话列表据此把该条目的「生成中」动画由紫转黄（等待用户输入）并重绘。
     * 与 [onStreamActivityChange] 分开：流还在跑但球在用户手里，是另一种状态。
     */
    @Volatile internal var onAwaitUserInputChange: ((sid: String) -> Unit)? = null

    /**
     * 会话标题被 AI 自动命名后的回调（sid, 新标题）。
     *
     * 会话列表可能正开着，标题在后台被改掉却不通知的话，用户要切走再回来才看得到新名字。
     * 由 :app 在启动时注册，转调 Tabs 刷新列表。
     */
    @Volatile internal var onSessionTitleChanged: ((sid: String, title: String) -> Unit)? = null

    /**
     * 宿主注入：把 emit/emitStream 产生的事件（sid, event, dataJson）转发给 HTTP 桌面端的 SSE 订阅者。
     * 为 null 时仅回传 WebView（原生模式）；桌面端 WebApiServer 启动时注入。
     */
    @Volatile internal var onWebEvent: ((sid: String?, event: String, data: String) -> Unit)? = null

    /**
     * 进程级流事件订阅者（多端同步）。
     *
     * 每个 ChatBridge 实例的 [emitStream] 原本只走自己的 onWebEvent（桌面 SSE 只订阅了
     * WebApiServer 那个实例）和自己的 frontWebView，于是「手机发起的流桌面看不到、桌面发起的
     * 流手机看不到」——运行状态（生成中/停止）与信息流（逐字正文、工具卡片）都不同步。
     * 这里把**流事件**提升为进程级广播：
     *  - WebApiServer 订阅它 → 所有实例的流事件都进 SSE；
     *  - 每个实例订阅它 → 别端发起的流落在自己的前台 WebView 上照样实时渲染。
     *
     * 只扇出流事件（必带 sid）。非流事件（tokenConfig / tokenFlow / tts / 附件回传）仍走实例
     * 自己的 onWebEvent，避免把手机侧会话的看板流水灌进桌面看板。
     */
    internal fun interface StreamListener {
        /**
         * @param origin 事件来源实例的身份标识，订阅方用**引用比较**判断「是不是自己发的」。
         *   类型取 Any? 而非 ChatBridge：单测据此无需构造 ChatBridge（其构造依赖 Android Context）
         *   即可验证扇出语义；生产代码里恒为发事件的 ChatBridge 实例。
         */
        fun onStreamEvent(origin: Any?, sid: String?, event: String, data: String)
    }

    /**
     * 进程级流事件订阅者（见 [StreamListener]）：本实例据此收到**别端**发起的流事件。
     * 用字段持有而不是每次传函数引用——函数引用每次都是新对象，destroy() 里的移除会匹配不上。
     */
    private val foreignStreamListener = StreamListener { origin, sid, event, data ->
        onForeignStreamEvent(origin, sid, event, data)
    }

    /**
     * 进程级通知订阅者（AgentAutoWake / AppSubagentBridge / AgentResultInbox）。
     * 与 [foreignStreamListener] 同理：必须用字段持有，不能每次传 `::方法` 或 lambda 字面量——
     * 函数引用/lambda 每次求值都是新对象，destroy() 里的 removeListener 匹配不上，
     * 于是被销毁的 ChatBridge（连同它的 Activity/WebView/会话状态）永久留在静态监听表里。
     */
    // ⚠️ 返回 Boolean：这条监听被装成**进程级唯一订阅**（见 ensureAutoWakeSubscribed）。
    // AgentAutoWake 只把一次唤醒派发给第一个「接受」的人，N 个实例各自注册时
    // 会让一次任务结束触发 N 轮生成、N 份错误提示。这里表示「本实例接下了」。
    //
    // ⚠️⚠️ 必须转发给 [dispatchWakeToSingleInstance]，**不能**直接调本实例的
    // onAgentAutoWake。这层监听是进程级单例，装它的那个实例（第一个构造的 ChatBridge）
    // 往往早就 destroy 了；destroy() 只从 instances 摘掉自己，**不摘这条监听**。
    // 于是任务结束时唤醒打到一具尸体上：onAgentAutoWake 里 stateFor 仍能建出会话态、
    // autoWakeInFlight 照样置位、sendMessageFor 里 launchSend 用的是已 cancel 的 scope
    // → 协程根本不跑、标志无人复位。现场就是「任务回报卡片出来了，模型一句话都没回」，
    // 而日志显示唤醒"成功"。派发函数每次动态挑存活实例，正是为这种情况准备的 ——
    // 早先写了却没人调它。
    private val autoWakeListener: (String, String) -> Boolean = { sessionId, body ->
        dispatchWakeToSingleInstance(sessionId, body)
    }

    private val backgroundNoticeListener: (String, com.mcp.agent.subagent.AgentNoticeInfo, String) -> Unit =
        { sid0, info, text ->
            onBackgroundNoticeCard(sid0, info, text)
        }


    /**
     * 通知入 Inbox 的接收端（交给 [com.mcp.agent.AgentResultInbox] 保存，而不是 lambda 字面量）。
     *
     * 存成字段的理由与 [resultInboxListener] 同：destroy() 里要能判断「当前 sink 是不是我自己」，
     * 否则旧的 ChatBridge 销毁时会把新实例刚注册的接收端无条件置空，通知从此不再进 durable inbox。
     */
    private val notificationInboxSink = com.mcp.agent.NotificationInboxSink { sid, text, source, summary, originId, notify ->
        enqueueNotificationInbox(sid, text, source, summary, originId, notify)
    }
    private val resultInboxListener: (String, Int, String, String, String) -> Unit =
        { sid0, taskId, agentName, status, summary ->
            onAgentResultNotice(sid0, taskId, agentName, status, summary)
        }

    /** 别端发起的流事件：本实例的前台 WebView 正显示该会话时照样实时渲染，否则标脏待重建。 */
    private fun onForeignStreamEvent(origin: Any?, sid: String?, event: String, data: String) {
        if (origin === this) return
        val terminal = event == "done" || event == "error" || event == "stopped"
        // 会话列表的「生成中」动画/刷新：别端的流同样要反映在本端列表上
        if (sid != null) onStreamActivityChange?.invoke(sid, !terminal)
        // 该会话自己的池中页面若还在，直接投递（后台也保持实时）
        if (sid != null && pushToOwnWebView(sid, event, data)) return
        if (sid == null || sid != currentSessionId) {
            // 本端 WebView 停留的会话不是它：页面已错过这些事件，标脏待回前台时确定性重建
            if (sid != null) onOffstageStreamEvent?.invoke(sid)
            return
        }
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return
        pushToWebView(event, obj)
    }

    /** SSE 流消息 + 续聊作用域（IO 线程，避免阻塞 UI 线程）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Application 级协程作用域，不随 ChatBridge 销毁取消，用于后台流任务。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 工具执行专用作用域（独立 IO，避免工具执行阻塞 SSE 流）。 */
    private val toolScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * history 列表的同步锁（多线程访问：scope/IO、toolScope/IO、主线程 JavascriptInterface）。
     * **进程级共享**：手机桥与桌面桥读写的已是同一份 history（见 [SessionStateStore]），
     * 各持一把锁会让 ChatBridge.addToHistory 的「读上一条 id + 追加」跨实例交错。
     */
    private val historyLock = SessionStateStore.historyLock

    /**
     * 落盘互斥锁，串行化 appendMessage/rebuildMessages，防止并发写使日志交错或消息丢失。
     * **进程级共享**：两端写的是同一份会话日志，跨实例也必须串行（rebuild 是整文件重写）。
     */
    private val saveMutex = SessionStateStore.saveMutex

    /** 重复失败防护（对齐 DeepSeek-Reasonix repeat_failure_guard.go）：同一锚点连续失败 >=2 次阻止重试。 */
    private val repeatGuard = com.mcp.toolbox.RepeatFailureGuard()

    /**
     * `run_root` 的用户授权闸门（默认逐次弹窗确认，设置页可开「允许所有」免确认）。
     *
     * 为什么是**实例字段**而不是全局单例：闸门要 emit 到「本实例的前台会话」，
     * 而同进程可能有多个 ChatBridge（手机聊天桥 + Web 桌面桥），各自的弹窗要落在
     * 自己的 WebView 上。做成单例就得再引一层「按 sid 找实例」的路由，等于把
     * 复杂度搬到别处。台账按 sid 分桶（见 [RootConfirmGate.cancelFor]）解决了跨会话清理。
     *
     * 声明必须在 init 之前：Kotlin 按类体出现顺序初始化字段，lateinit 的 emit 回调
     * 若在 init 之后才赋值，闸门构造时拿到的会是 null。
     */
    private val rootConfirmGate: RootConfirmGate by lazy {
        RootConfirmGate(
            context = context,
            emitConfirm = { sid, data ->
                // emitStream 走进程级扇出（Web 桌面端 SSE 也要收到）。它内部的
                // pushToWebView 自带 Looper 检查，非主线程会走 post 投递，因此这里
                // 不必（也不应）再包一层 withContext(Main)：三个调用入口分处不同线程，
                // 真正需要切线程的场合是入口自己，不该由闸门替它们决定。
                emitStream(sid, "root_confirm", data)
            },
            onAwaitChange = { sid -> onAwaitUserInputChange?.invoke(sid) },
        )
    }

    /**
     * PTC 程序内 `tools.run_root(...)` 的授权处理器。
     *
     * 必须**用字段持有同一个函数对象**：register / unregister 按引用配对，
     * 若在 init 与 destroy 里各写一次 lambda 字面量，每次求值都是新对象，
     * destroy 时的移除会失配——处理器残留在注册表里，被销毁的实例仍会收到弹窗请求。
     * 声明必须在 init 之前（Kotlin 按类体出现顺序初始化，init 早于本属性会注册到 null）。
     */
    private val ptcRootConfirmHandler: suspend (String?, String) -> String? = { sid, payload ->
        // 只能处理「本实例持有该会话」的情况：多实例（手机桥 + 桌面桥）时弹窗要落在
        // 真正发起方那个 WebView 上，无条件接管会把弹窗投到别人的窗口。
        // 返回 null = 本实例不处理，交给其余实例；桥在全部落空时按拒绝处理。
        if (sid == null || state(sid) == null) null
        else rootConfirmGate.authorizePtc(payload, sid)
    }

    // ── 语音播放（TTS 输出） ─────────────────────────
    /** 由宿主 Fragment 注入：拉起系统文件选择器（通用附件上传）的入口。 */
    var onPickAttachmentsRequest: (() -> Unit)? = null

    /** 当前正在播放的 TTS 音频（新播放前先释放旧的）。 */
    private var currentPlayer: MediaPlayer? = null

    /** 系统 TTS 引擎实例（气泡朗读走系统输出时使用，主线程初始化）。 */
    @Volatile private var systemTts: TextToSpeech? = null

    /** 系统 TTS 是否已就绪（onInit 成功）。 */
    @Volatile private var systemTtsReady = false

    /** 系统 TTS 最近一次 speak 的 utteranceId，用于过滤被 QUEUE_FLUSH 打断的旧 onStop 回传。 */
    @Volatile private var currentTtsUtteranceId: String? = null

    /**
     * 待办 markdown 的**当轮快照**。
     *
     * 发送路径（挂起）每轮读一次 TodoStore 并写进这里；OpenAI 易失段
     * [buildOpenAIVolatileContent] 只读这份快照，不再自己同步读盘——
     * 它在 `seedOpenAIMessages` 的调用链上，而 `setHistory` 是 JS 桥同步 API（不能改 suspend），
     * 于是「打开会话 / 重新生成 / 编辑重发」每次都会同步读一遍磁盘。快照让阻塞消失，语义不变。
     */
    @Volatile private var todoMarkdownSnapshot: String? = null

    /**
     * 本实例的「当前会话」。
     *
     * ⚠️ 换会话时必须走这里的 setter：它同时刷新 [SessionState.pageToken]，那是页面
     * `window.__currentSessionId` 是否可信的唯一判据（见 [sessionIdForPage]）。
     * 直接赋值不会刷新 token，页面那边的旧会话 id 就会被当成当前 —— 附件与气泡记错会话。
     */
    @Volatile
    var currentSessionId: String? = null
        set(value) {
            // ⚠️ 值没变就**不换** pageToken：重复点同一会话 → openWindow 会再赋一次同样的 id，
            // 每次都换 token 会让前端 pageSessionId 判「token 变了」→ 清本地 id → 走
            // reloadHistoryForPage → loadHistoryIntoWeb 把 806 条历史整段重灌一遍
            // （日志现场 17:39:16/17/18 连刷三次「OpenAI 历史注入 806 条」）。
            if (field == value) return
            field = value
            value?.let { stateFor(it).pageToken = java.util.UUID.randomUUID().toString() }
            // 登记进程级读取口（供 App.onTrimMemory 在压力让位时保护当前会话）。
            // 只登记一次即可：转发读的是本实例的 field，实例换了也不会读到旧的。
            if (trimSessionIdReader == null) trimSessionIdReader = { field }
        }


    /**
     * 桥就绪前到达的唤醒请求（会话 id + 摘要）。见 [enqueueEarlyWake]。
     *
      * 这是「连桥都没有」时的裸数据，恢复后要重新走一遍 onAgentAutoWake 的约定。
     * 这个存的是「连桥都没有」时的裸数据，恢复后要重新走一遍 onAgentAutoWake 的约定。
     */
    private val earlyWakes = java.util.ArrayDeque<Pair<String, String>>()

    /** 暂存唤醒的条数上限：长期无桥时不能让队列无界增长。 */
    private val MAX_EARLY_WAKE = 64

    /**
     * 单个会话「本轮请求」的 Token 捕获状态。
 *
 * 为什么必须每会话一份：流是**并发**的。用户在 A 会话生成时切到B 会话发消息，
 * 两个 streamLLM 会同时跑——而此前这些字段挂在 ChatBridge 上，于是：
 * - A 刚collect 完请求报文，切到 B 触发新一轮清零，[rawBuffer] 直接丢；
 * - A 的 SSE 帧继续 append进 [respBuilder]，而那里面装的是 B 的请求 → 流水明细弹窗
 *显示的是另一个会话的报文；
 * - A 的 Usage 事件写进全局 prompt 字段，B 的 Usage 事件覆盖它 → A 的流水记上B 的数；
 * - [recorded] 先被A 置位 → B 的 flushTokenFlow 直接 return → **B 这一轮流水凭空消失**。
 *
 * 这些都属于「跨会话串扰」，而用户侧的观感就是「看板数字和另一个会话对不上」、
 *「流水弹窗里是别人的报文」。下沉到会话态是唯一的根治办法：状态与流同生共死。
 */
internal class TokenCapture {
    /** provider 上报的 prompt token（本轮请求的全部输入）。 */
    var prompt = 0
    /** 本轮 completion token。 */
    var completion = 0
    /** reasoning / thinking token，-1 表示上游未携带该字段。 */
    var reasoning = 0
    /** 只有收到 Usage 才能区分零命中与未知。停止时的本地估算不进缓存账本。 */
    var cache = -1
    /** 本轮是否已触发上下文溢出（跨重试保留）。 */
    var overflow = false
    /** 本轮是否被限流（跨重试保留）。 */
    var rateLimited = false
    /** token 分类明细（system / user / tool / tools / content / thinking）。 */
    var categories: com.mcp.compaction.ContextCompactor.TokenCategoryBreakdown? = null
    /** 本轮是否已落过流水（防重复 flush）。 */
    var recorded = false
    /**
     * 本轮在 [SessionStateStore.TokenLedger] 里**预占**的正式序号（0 = 还没占）。
     *
     * 实时预览（status=ing）与终态结算（status=ok/error）必须用同一个号：
     * 前端按 seq upsert，换了号就会在列表里留一行「进行中」孤行 + 一行终态新行，
     * 而「已使用/剩余」又只认最后那条 —— 看板看起来就「多了一条、少了一条」。
     */
    var liveSeq: Long = 0L
    /** 是否已推过「进行中」实时预览。 */
    var liveEmitted = false
    /** 实时预览用的 prompt 估算值。 */
    var promptLive = 0
    /** 实时预览的已生成字符数。 */
    var liveChars = 0
    /** 实时预览的累计字符数（含历史轮）。 */
    var liveAccChars = 0
    /** 本轮开始时刻（毫秒）。 */
    var startedAt = 0L
    /** 本轮原始请求报文（POST body，来自 OpenAIClient rawCapture）。 */
    var rawBuffer: String = ""
    /**
     * 本轮请求体（JSONObject 引用，**不复制**）。
     *
     * 为什么存引用而不是整份 JSON 字符串：70 万 token 上下文的请求体 4.7 MB ——
     * writeBody 为了把文本交给 rawCapture.onRequest，要先抄进 StringBuilder
     * （4.7 MB char[]）再 toString()（9.95 MB）→ 真机 16:31 OOM。
     * 现在 writeBody 只传 body 引用（onRequestBody），落盘时（flushTokenFlow）
     * 再用 JsonStreamWriter 流式序列化。
     */
    @Volatile var requestBody: org.json.JSONObject? = null
    /**
     * 本轮请求体的「保尾裁剪」版（在 onRequest 拿到完整 body 的那一刻算好）。
     *
     * 为什么必须在这里算：OpenAIClient 的 rawCapture 文本上限 256K，抄满就停 ——
     * 传过来的 rawBuffer 是**被截断的非法 JSON**，clipRequestForDisk 解析不了只能退回硬截断，
     * 结果看板详情里只剩开头（instructions + 最早的历史），**最新那段上下文全没了**。
     * 而 onRequest(json, body) 这一刻 body 还是完整 JSONObject，能按「保尾」裁。
     */
    var reqTextTrimmed: String? = null
    @Volatile var requestShape: CacheRequestShape? = null
    /** 本轮原始响应报文累积（SSE 各 data 帧）。 */
    val respBuilder = StringBuilder()

    /**
     * 开启新一轮捕获。
     *
     * 只清本轮字段，**不动** sticky 的 [overflow] / [rateLimited]：这两个标志描述的是
     * 「这条会话的上下文已经溢出了 / 这个 Key 正在被限流」，跨重试继续成立。
     */
    fun reset() {
        prompt = 0
        completion = 0
        reasoning = 0
        cache = -1
        overflow = false
        rateLimited = false
        categories = null
        recorded = false
        liveSeq = 0L
        liveEmitted = false
        promptLive = 0
        liveChars = 0
        liveAccChars = 0
        startedAt = 0L
        rawBuffer = ""
        reqTextTrimmed = null
        requestShape = null
        respBuilder.setLength(0)
    }
}

    /**
     * 每个会话独立的会话态（上下文 + 在途流状态）。
     *
     * 为支持「多会话并发请求」，原先这些单一字段（parentMessageId 锚点、线性历史 history、
     * OpenAI 无状态消息缓冲、系统提示词注入标记、操作历史、在途流 Job/消息 id、工具续聊状态、
     * isBusy/isStopping/isRegenerating/lastThinkingEnabled）全部下沉为按 sessionId 隔离。
     * 否则并行切换会话时上下文会互相覆盖，单一 isBusy 也会阻塞其它会话的发送。
     */


    internal class SessionState {
        var parentMessageId: String? = null
        /**
         * 本轮 **user 消息**的服务端 id（SSE 的 request_message_id）。
         *
         * 与 parentMessageId（本轮 assistant）成对，供**子 Agent fork** 定位兄弟分支。
         * 服务端本来就把两个 id 都发下来了，不要再用「assistant - 1」推算 ——
         * 该假设只在 id 连续的轮次成立，分叉后跳号（实测 …18 → 21/22），推算即指错消息。
         */
        @Volatile var lastUserMessageId: String? = null
        /** DeepSeek 逆向续聊锚点是否已尝试惰性补齐（每会话态一次，防止每次发送都拉远端）。 */
        @Volatile var deepseekAnchorSeeded: Boolean = false

        /**
         * 本轮登记原图的**水位**：本会话缓冲在本轮提问开始时的长度（`openAIRequest` 每轮写入）。
         *
         * `read_image`（OpenAI 后端）把原图登记进 `VisionImageInbox` 时带上它，本轮的工具续聊
         * 只排空水位 ≤ 本值的图 —— 于是「本轮登记的图必属于本轮、不属于本轮的旧图必被丢弃」
         * 成为结构上的保证，而不是「登记的图总会被下一次续聊排空」这种时序假设
         * （用户中途停止、续聊被放弃、上一轮续聊晚于下一轮提问，都会打破那个假设）。
         * 注意这里的「本轮」指**一次提问及其后续工具往返**，不是「下一轮提问」。
         */
        @Volatile var visionCursor: Int = 0

        /** 会话级预设 id（由 openWindow 注入；PTC 折叠/SDK 段按此派生，不用进程级全局）。 */
        @Volatile var presetId: String? = null
        /**
         * 会话级协议风格："line" / "xml" / "json"，**空串 = 尚未解析**。
         *
         * 必须**按会话**存，不能读全局 PresetPromptOverride.protocolStyle——
         * 同一进程内 A(PTC/XML) 与 B(行式/JSON) 会话可并存，用户在 A 流式输出期间切到 B
         * 会改写全局值，导致 A 的返回封装（buildToolResult）与下一轮提示词按 B 的风格走，
         * 出现「教 XML 却回 JSON 结果」的错位。与 presetId / ptcActive(sid) 同源派生。
         * 首次访问播种，之后与全局解耦；用字符串而非布尔，因为协议已有三套口径。
         */
        @Volatile var protocolStyleName: String = ""
        /**
         * DeepSeek 逆向协议：当前会话实际使用的服务端 session ID。
         * 初始 null = 沿用本地 sid（向后兼容）；session rotation 后指向新建的服务端会话。
         * OpenAI 兼容后端不使用此字段（无状态，本地 sid 即足够）。
         */
        @Volatile var serverSessionId: String? = null
        /**
         * 本会话最近一次 provider 上报的 promptTokens（服务端上下文大小的权威口径）。
         *
         * 必须是**会话级**：压缩判定用它描述「这个服务端会话有多满」。原先放在 ChatBridge 上
         * 做全局变量，从大上下文会话切到新会话后，新会话第一条消息就会用上一个会话的数值
         * 误触发 session rotation（新建服务端会话 + 清空锚点 + 塞一段无关摘要）。
         */
        @Volatile var lastPromptTokens: Int = 0
            // 注：会话累计缓存统计（cacheStatPrompt / cacheStatHit）已挪到
            // [SessionStateStore.TokenLedger]（进程级 + 随账本落盘）。
            // 早先它挂在这里（纯内存）—— 冷启动 / 会话态被 LRU 淘汰后归零，
            // 看板的「平均缓存」就显示「—」（2026-12-17 用户报的就是这个）。
            /**
             * 上一轮请求**真正结束**（Done / 失败收尾）的挂钟毫秒；0 = 还没跑过。
             *
             * 用途只有一个：发下一轮之前按它做最小间隔等待，让上游把上一轮的尾部写进缓存。
             *
             * 为什么需要（真机实测，会话 c821c77c）：相邻两轮间隔 <2s 时，上一轮最后
             * 一两个 tool 结果（约 15K token）必然未命中，缺口中位 15,371；间隔 ≥3s 的轮次
             * 缺口 <1K。缺口永远落在 `tool` 消息上、落点位置每轮不同 —— 正是「尾部还在落盘」
             * 的形态，不是我们改坏了前缀。
             */
            @Volatile var lastRequestCompletedAt: Long = 0L

        /**
         * 自适应缓存写入等待的**额外**毫秒数（见 [com.mcp.core.session.CacheWriteGap]）。
         *
         * 本轮 `cacheComparison` 报可复用前缀缺口 `shortfall64 > 0`（append/same 却有上一轮
         * 前缀没命中）时抬一档，满命中后缓慢回落。只加在 [cacheWriteGapMs] 的等待目标上，
         * 不改 `dynamicGapMs` 的静态档位，也不持久化（进程重启后首轮本来就不等待）。
         */
        @Volatile var cacheWriteExtraMs: Long = 0L

        /**
         * 连续「可复用前缀满命中」的轮数；出现 prefix 缺口时清零。
         *
         * 与 [cacheWriteExtraMs] 配套：短暂一次满命中不能立刻降档，否则等待值会在
         * 临界点附近来回振荡，隔轮 miss。纯逻辑见 CacheWriteGap.nextExtraMs 的 cleanRounds。
         */
        @Volatile var cacheWriteCleanRounds: Int = 0

        /** 仅保留上轮出站字段的摘要，按会话隔离，不留第二份报文。 */
        @Volatile var lastCacheShape: CacheRequestShape? = null
        /**
         * 本会话最近一次构造请求用的**稳定工具签名**（只含名字序，不含 handler）。
         *
         * 按会话隔离：多个会话可并发构造请求（后台子会话 / 自动唤醒），全局一份会被
         * 后构造的会话覆盖 → 文档 file_id 失效重建时把别会话的工具集塞回来，
         * tools 数组字节变化，整段前缀缓存作废，甚至工具面与 system 的 PTC 段对不上。
         */
        @Volatile var cachedModelTools: List<ToolDef> = emptyList()
        /**
         * 上一次**真正发出去**的工具集指纹（[toolFingerprint]）。
         *
         * 用途：工具面变化（技能重扫 / MCP 上下线 / 预设切换）时，tools 数组字节变了，
         * 整段前缀从 tools 处失效 —— 但这是**不可避免**的（模型必须看到新工具）。
         * 记下指纹是为了在日志里把「工具面变了」与「别的原因」分开归因，
         * 并给「工具 schema 增量声明」留一个判定锚点：指纹相同 = 工具层贡献了稳定前缀。
         */
        @Volatile var lastSentToolsFingerprint: String = ""
        /**
         * 上一轮**真正发进上下文**的易变段快照（名字 → 正文）。
         *
         * 用途只有一个：只把**这一轮变了的那几段**发出去，没变的段不再重复发。
         * 用户的原话是「变的内容只发变的那一句就好了……每轮都发的话消耗很恐怖」。
         *
         * 为什么这是对的（而不只是省钱）：模型看到的是整段历史，上一轮发过的段已经在历史里、
         * 逐字节相同，再发一遍对它没有任何信息增量。
         *
         * 只记「发出去的」，不记「算出来的」：没发出去的段下一轮仍算变化，必须再发一次
         * （例如某轮因 bare 预设被关掉的段，之后打开时要能补上）。
         */
        val sentVolatileParts = java.util.concurrent.ConcurrentHashMap<String, String>()
        /**
         * 易变段的**内容哈希**快照（对齐 deepseek-harness 的「结构化 section 比对」）。
         *
         * 与 [sentVolatileParts]（存全文）并存的理由：
         *  - 全文比对要先把整段正文算出来（记忆索引 / 插件段动辄上万字），每轮都算一遍；
         *  - 哈希比对同样能判「变没变」，且**跨重启可持久化**（短串，落盘代价可忽略）；
         *  - 全文快照仍是「发出去的内容」的权威记录（行级增量 [VolatileDelta] 要用它做 diff），
         *    所以两个都留，哈希只做「未变 → 跳过」的快速闸。
         *
         * 语义：`sentVolatileHashes[name] == hash(text)` 且 `sentVolatileParts[name] == text`
         * 才算「发过且没变」；任一缺失都按「变化」处理（宁可多发一次，不能静默丢段）。
         */
        val sentVolatileHashes = java.util.concurrent.ConcurrentHashMap<String, String>()
        /**
         * token 估算的 provider 锚点：上一轮 usage 上报的 prompt token 全量值。
         *
         * 有了它，压缩阈值判断就不必把整段历史重新估算一遍——只需在锚点之上
         * 累加新增消息的本地估算（见 [ContextCompactor.estimateTokensWithAnchor]）。
         * 纯启发式（字符数 / 3）会随内容构成漂移，tokenScale 只能纠正整体比例，
         * 纠正不了「某几轮特别重」的局部偏差，于是阈值忽早忽晚。
         *
         * 0 = 无锚点，走纯启发式（冷启动 / provider 不回 usage / DeepSeek 逆向只回总数）。
         * 任何改写 openAIMessages 的操作（压缩、seed、截断）都必须清零——
         * 旧锚点对应的是改写**前**的内容，继续用会让阈值判断失真。
         */
        @Volatile var tokenAnchor: Int = 0

        /**
         * 本会话「本轮请求」的 token / 报文捕获。与流同生共死——
         * 挂在 ChatBridge 上会导致并发流互相覆盖（跨会话串扰）。
         */
        val tokenCapture = TokenCapture()
        /** 锚点对应的 openAIMessages 条数；只有该下标之后的消息参与本地估算。 */
        @Volatile var tokenAnchorIndex: Int = 0
        /**
         * 最近一次「整段重铺历史」（seed）结束时缓冲的条数；0 = 还没铺过。
         *
         * 用途：发消息路径要判断「当前缓冲是否还是同一次铺出来的那一份」——只有同一份，
         * 才允许在末尾追加提问并沿用（压缩成果得以保留）。缓冲被别的路径重建、或意外变短时，
         * 这个数会与之对不上，于是退回重铺，不会拿一份残缺的缓冲继续发。
         */
        @Volatile var compactedSurfaceSize: Int = 0
        /**
         * 最近一次同步进缓冲的**易变段**（记忆索引 / 工作区指令 / 插件段 / 操作记录）正文。
         *
         * 只作观测用（日志 / 调试），不参与任何判定 —— 位置规则见 [syncVolatileSection]：
         * 变了就**追加到缓冲末尾**，旧消息一个字节都不动。
         *
         * ## 为什么不是「固定在索引 1 就地替换」
         *
         * 那是上一版的做法（真机 20ab58e7 之前采用的），已被废掉：缓存按内容前缀匹配，
         * 索引 1 在历史**之前**，那里一替换，后面几万 token 全废。
         * 真机现场（会话 oa-df43cc5a，seq 3486→3487）：插件段进变化段后 msg[1] 被换，
         * 命中 39936 → 9472，一轮白付 48000 token；而旧做法「只发变化段」还会把上一份
         *（记忆索引）从上下文里顶掉。
         *
         * 追加到末尾则两头都保住：旧消息留在原地（前缀继续命中），新段只付它自己的
         * token，旧内容也还在历史里。内容没变时一个字不发（[renderVolatileParts] 的 sent 快照）。
         *
         * 空串 = 还没有记录过。
         */
        @Volatile var volatileContent: String = ""

        /**
         * 上一轮**真正发出去**的首条 system 正文（稳定前缀那一块）。
         *
         * 用来在发请求前判「这轮的前缀是不是突然塌了」。两个真机现场：
         *
         * - 冷启动首轮（seq 1790）：首条 system 从 27075 掉到 3877，只剩记忆索引一段 ——
         *   插件提示词段 [0..23206] 整块消失（[com.mcp.core.prompt.PluginPromptBinding]
         *   还没接线），前缀从第一个字节就与上一轮不同，命中 0，白付 59043 token；
         * - 紧接着的下一轮（seq 1791）：段回来了，但中间那一轮已经把缓存打成另一份。
         *
         * 空串 = 还没发过（首轮不必告警）。
         */
        @Volatile var lastStableSystem: String = ""
        /**
         * 本地消息 id 偏移（本地 id = 服务端 id + idOffset）。见 [MessageIdSpace]。
         * 压缩轮转后服务端消息 id 从 1 重新开始，用偏移把两代 id 隔开，避免撞车。
         */
        @Volatile var idOffset: Long = 0L
        /** 轮转状态是否已从磁盘读取过（每个会话态只读一次）。 */
        @Volatile var rotationLoaded: Boolean = false
        /**
         * 「重新生成 / 编辑重发」截断**之前**的历史快照（回滚点）。
         *
         * 截断会让旧回复从内存与磁盘同时消失，前端也已把对应气泡标 dead 并移除；
         * 本轮若失败（error）必须靠它把整段历史恢复回来，否则用户点一次「重新生成」
         * 失败就永久丢掉原回复。本轮成功定稿后清空。
         *
         * null = 当前没有待回滚的截断（普通发送恒为 null）。
         */
        @Volatile var truncateRollback: List<ChatMessage>? = null
        /**
         * 截断时清空的**工具调用台账**快照（回滚时一并恢复）。
         *
         * 截断会 clear 掉 consumedToolCallIds；回滚若不恢复，旧工具调用 id 会重新变成
         * 「未消费」→ 同一 id 的工具调用可能被重复执行（有副作用的工具会重复写盘/删文件）。
         */
        @Volatile var truncateRollbackToolIds: Set<String>? = null
        /**
         * 本会话的重复失败防护。
         * 原先是 ChatBridge 上的单例——A 会话把某个 edit_file 失败两次后，B 会话里**同样的调用**
         * 会被直接熔断（返回「已连续失败 2 次」），而 B 根本没试过。按会话隔离后不再互相误伤。
         */
        val repeatGuard = com.mcp.toolbox.RepeatFailureGuard()
        /**
         * 连续重复调用提醒（照抄 harness 的 guard/repeat-tool-reminder）。
         *
         * 与 [repeatGuard] 分工不同：那个管「同一锚点反复**失败**」并会阻止调用；
         * 本对象管「同一调用反复**成功**」（读同一个文件、跑同一条命令），从不阻止，
         * 只在结果后追加一句「你在原地打转」。
         */
        val repeatReminder = com.mcp.toolbox.RepeatToolReminder()
        val history = ArrayList<ChatMessage>()
        /**
         * 本轮最后一条用户消息的来源（真人直说 / 排队 / 插话 / 后台通知 / 运行时注入）。
         *
         * 为什么必须有：目标工具要判断「这轮是不是用户亲自要求的」——参考项目的
         * direct-human 闸门（create_goal / update_goal.edit）靠的就是它。
         * 只读历史拿不到这个信息：历史里每条都是干净的用户消息，来源只活在投递那一刻的
         * PendingMessage.source 里，落历史时若不留痕就永远查不回来了。
         * null = 未知（旧会话态 / 尚未投递过）。目标工具的闸门按 **fail-closed** 处理：
         * 未知不等于真人，宁可让模型多问一句，也不凭空造出一个无人授权的自跑目标。
         */
        @Volatile var lastUserSource: com.mcp.core.chat.PendingMessageSource? = null
        /**
         * 无状态后端的消息缓冲（system + 历史 + 工具结果）。
         *
         * 为什么是 CopyOnWriteArrayList 而不是 ArrayList：这张表被**三条线程**同时读写——
         * 流式收集协程（追加 assistant / tool 结果）、发送协程（压缩、重建、发给模型）、
         * 压缩事务（摘要回来后 clear + addAll 整体替换）。此前用裸 ArrayList：
         *   · 遍历时被改 → ConcurrentModificationException（日志里的「发送失败: CME」）；
         *   · 按快照下标写时列表已被清空 → IndexOutOfBoundsException（「Index 44 out of bounds
         *     for length 0」）。
         *
         * 换成写时复制后：遍历拿的是自己的快照（不会 CME），下标写见 [safeSetOpenAIMessage]。
         * 写入频率是「每轮几条消息」，远低于读取，拷贝成本可忽略。
         */
        val openAIMessages: MutableList<com.mcp.llm.ChatMessage> =
            java.util.concurrent.CopyOnWriteArrayList()
        var sessionHistoryLoaded: String? = null
        /**
         * 工具拓扑变更标记：远程 MCP 服务增删、或某服务工具集变化时置 true。
         *
         * 仅对 DeepSeek 逆向协议有意义——它的工具清单是「仅首条消息注入」，
         * 中途变更后模型看不到更新。下一轮发送时若此标记为真，强制重新注入一次
         * （并在注入后清除）。OpenAI 每轮重建 system，不受影响。
         */
        @Volatile var toolTopologyDirty: Boolean = false
        /**
         * 强制重新注入系统提示词的标记（用户输入 /system 时置位）。
         *
         * 为什么不复用 [sessionHistoryLoaded]：那个标记在 DeepSeek 路径上会
         * 被 [ensureDeepSeekAnchor] 在每条消息开头重新置位（远端有历史时它认定
         * 「已加载过」），于是 /system 重置后立刻被覆盖 —— isFirstMessage 永远为 false，
         * 系统提示词永远不再注入（真实现场：点 /system 没任何效果）。
         *
         * 本标记独立于锚点逻辑，只由 /system 置位、注入后清除。
         */
        @Volatile var forceSystemReinject: Boolean = false
        /**
         * **压缩后延迟重建 system 头**的标记（对齐 deepseek-harness 的
         * `2026-11-09-deferred-system-compaction`）。
         *
         * 为什么不在压缩提交时就地改 system：压缩的 replace 已经让前缀从被遮蔽的第一个
         * token 起失效；若同一时刻再把 system 头按「当前活跃来源」重建一遍，就等于把
         * 失效点提前到第 0 个 token —— 连**没被压缩影响的那部分前缀**也一起废掉。
         * dsh 的做法是「压缩只做摘要替换，system 重建留到下一次模型尝试」：
         * 那一次请求本来就要重算（前缀已断），顺带把 system 头换成最新版，代价为零。
         *
         * 本标记在压缩提交时置位，在 [rebuildSystemHeadIfPending] 里消费（下一次出站前）。
         */
        @Volatile var pendingSystemRebuild: Boolean = false
        /**
         * 上一次**实际注入给 DeepSeek 的 system 段指纹**（sha-256 十六进制，空 = 本会话从未注入）。
         *
         * 为什么需要它：以前是「DeepSeek 每轮都注入 system」，理由是「人设/记忆变了要立刻生效」。
         * 代价是每轮把一万多字的固定段重发一遍并写进服务端会话库——四轮就把 prompt token
         * 从 8k 顶到 40k，而用户实际只说了几个字。
         *
         * 现在改成**按内容变化注入**：只有首条、/system 强制、拓扑变更、或这次组包出来的
         * system 段与上次不同（人设 / 记忆 / 技能 / 预设任一变化都会改变它）才注入。
         * 「改了立刻生效」的能力没有丢，只是不再为「什么都没变」付整段重发的代价。
         */
        @Volatile var lastInjectedSystemHash: String = ""
        /**
         * 人设切换后的「站点首轮提示词需重灌」标记，专供 Web 自动化后端。
         *
         * 为什么不复用 [forceSystemReinject]：那个标记在 sendMessage 的通用注入段末尾
         * 会**无条件**清零（见「/system 的强制注入到此已消费完毕」），而 Web 站点的
         * 请求构造发生在其后，等它读时标记早已没了。独立标记只在 webAutoSiteRequest
         * 里消费，不被通用段清掉。
         */
        @Volatile var personaDirty: Boolean = false
        val operationHistory = ArrayDeque<String>()

        /**
         * 「发送权」原子占位锁：isBusy 的检查与置位必须在这把锁内一次完成（见 ChatBridge.claimSend）。
         *
         * 为什么不能只写「先 if (st.isBusy) return、末尾再 st.isBusy = true」：这不是原子操作，
         * 而三条发送入口都跑在 Dispatchers.IO 线程池上（sendMessageFor / regenerateFor /
         * editMessageFor，另有带附件路径），两个请求可以同时读到 false、各起一条流。
         */
        val sendLock = Any()

        @Volatile var isBusy: Boolean = false
        @Volatile var lastThinkingEnabled: Boolean = false
        /** 窗口级推理 / 搜索开关（事实源在 ChatSession，打开窗口时由 applySessionOptions 回填）。 */
        @Volatile var thinkingEnabled: Boolean = false
        @Volatile var searchEnabled: Boolean = false
        /**
         * 会话级「团队」开关（与预设**正交**）。
         *
         * 它只做两件事：给工具面补上派活类工具、给提示词加一段组队说明。
         * **不碰预设** —— 用户开着 PTC 就还是 PTC（照抄 harness：预设管「怎么干活」，
         * 组队管「这次要不要分出去」，绑在一起只会互相顶掉）。
         */
        @Volatile var teamMode: Boolean = false
        /**
         * 窗口级模型名。空串表示跟随全局 active profile.
         *
         * 事实源在 ChatSession.model (会话列表 JSON), Tabs.openWindow 回填;
         * 所有请求构造都经 modelFor 读这里, 避免销毁/重建页面后回落到全局档案.
         */
        @Volatile var model: String = ""
        /** 窗口级模型所属档案 id（供应商+模型 的唯一寻址键）；空串表示按 model 名回退。 */
        @Volatile var modelProfileId: String = ""
        /**
         * 本轮「已选中、待随下一次请求发出」的附件（data URL / 纯文本内容块）。
         *
         * 为什么必须活在会话态里：附件的选择与小图预览是在**页面**上发生的，而真正的读取、
         * 编码与归属由原生决定。若只在页面内存里攒着，一旦页面被池化复用/切会话/重建，
         * 那张图就只剩气泡上的缩略图，请求里一条图都没有 —— 用户以为发了，模型说没收到。
         * 这里在收到 `attachments_picked` 时就把它登记进来，发送时由 [takePreparedAttachments] 领走。
         */
        val pendingAttachments: MutableList<PreparedAttachment> =
            java.util.concurrent.CopyOnWriteArrayList()
        /** 排队消息：整轮结束后逐条发出（对齐 dsh inbox.next-turn）。 */
        val inboxNextTurn: MutableList<com.mcp.core.chat.PendingMessage> =
            java.util.concurrent.CopyOnWriteArrayList()
        /** 插话消息：工具结果回传前拼进同一批请求（对齐 dsh inbox.next-step）。 */
        val inboxNextStep: MutableList<com.mcp.core.chat.PendingMessage> =
            java.util.concurrent.CopyOnWriteArrayList()
        /**
         * 本轮**真正并入请求**的那几条插话（claimSteeringInto 写入，请求发出前清空）。
         *
         * 只为一件事存在：气泡回执要逐条对上「这一轮到底带走了哪几句」。若直接读 inboxNextStep，
         * 期间新到的插话会被算进这一轮的气泡，而它其实要被下一轮带走。
         */
        val steerRound: MutableList<com.mcp.core.chat.PendingMessage> =
            java.util.concurrent.CopyOnWriteArrayList()
        /**
         * 本轮是被用户「停止」收尾的：收尾路径不得自动发出排队消息。
         *
         * 旧行为是停止后仍走 drainNextTurn，排队消息立刻变成新一轮请求 —— 用户点了停止，
         * 界面却继续跑，且那条消息的 user 气泡是自动补的，看起来像「停止无效」。
         * 停止的语义是「这一轮到此为止」，队列留给人自己决定何时发（每条有发送/删除按钮）。
         */
        @Volatile var suppressAutoDrain: Boolean = false
        @Volatile var isRegenerating: Boolean = false
        @Volatile var isStopping: Boolean = false

        /**
         * 当前选中的分支叶子 id（本地 id）。
         *
         * 重新生成 / 编辑重发都是「开新支」，旧分支保留在磁盘上供用户切回；
         * 但喂给模型的上下文只能取一条链，取哪条就看它（见 branchChainOf）。
         * 为空 = 还没选过 / 老会话，此时取列表末尾那条所在的支。
         */
        @Volatile var activeLeafId: String? = null

        /** 本轮分叉时新消息该挂的父 id（重新生成设置，定稿消费后清空）。 */
        @Volatile var branchParentForNext: String? = null

        /**
         * 本轮「是否真的在重新生成 / 编辑重发」。
         *
         * [branchParentForNext] / [activeLeafId] 一旦被这两条入口写成非空，就再没人复位它们；
         * 本轮又因为空回复被停止而被撤销时（见 [rollbackTruncateAsync]），历史实际是「什么都没多」，
         * 但分叉标记还挂着 —— 用户紧接着正常发一条，那条新提问就凭空长出「分支 2/2」。
         * 修法：把分叉标记与「是否在重生成」绑在一起，撤销时一起回滚（见 rememberTruncateRollback）。
         */
        @Volatile var branchIntentActive: Boolean = false

        /** 进入本轮分叉**之前**的 [activeLeafId]，撤销分叉意图时用它复原「当前分支」。 */
        @Volatile var branchPrevLeafId: String? = null

        @Volatile var streamJob: Job? = null
        @Volatile var streamMessageId: String? = null

        /**
         * 「准备阶段」的发送协程句柄：从 sendMessageFor 启动、到真正起流（streamJob 建立）
         * 之前的整条链路 —— 附件转码 / 图片上传、补历史、上下文压缩摘要、请求构造。
         *
         * 为什么必须单独记：这段链路里 streamJob 还是 null、StreamTaskManager 也还没登记，
         * 而 isBusy 已被 claimSend 占住。此时点「停止」，stopStream 找不到任何可取消的对象 ——
         * 停止被静默吞掉，请求照发、isBusy 一直占着，用户紧接着再发就被
         * 「上一条消息尚未完成」挡回（附件越大、压缩越慢越容易撞上）。
         */
        @Volatile var sendJob: Job? = null

        /**
         * 发送轮次代号：claimSend 每占一次发送权就自增。
         *
         * 用途：让「已被停止 / 已被新一轮取代」的旧轮次在收尾时能自我识别，
         * 从而不去复位新一轮的 isBusy、也不把半截前缀插到新一轮的提问后面
         * （否则会出现「B 的提问底下挂着 A 的半截回复」这种错位）。
         */
        @Volatile var roundEpoch: Long = 0
    
            /**
             * 会话级「作废序号」：**只增不减**，每点一次停止 +1。
             *
             * ## 为什么不能只靠 isStopping
             *
             * 起流协程跑在 `withContext(NonCancellable)` 里，`streamJob.cancel()` 打不断它
             * （见起流处的说明）。真正的刹车只有 `isStopping` 一个标记 —— 而 stopStream 的
             * 兜底分支（流协程 1200ms 未收尾）为了把界面解锁，会把 **isStopping 清零**。
             *
             * 那一刻刹车就没了：还在跑的「幽灵流」后续每一处 `if (st.isStopping)` 全部读到
             * false，于是停止后照样执行工具、照样续聊、照样发请求。真机日志形态：
             *
             * ```
             * 22.170 isStopping=true                                   ← 刹车踩下
             * 23.378 ⑤-1 兜底复位 (isStopping=false, streamJob=null)   ← 刹车被拆
             * 32.782 收到 ToolCall ×5                                  ← 幽灵流继续
             * 32.957 Done 5 个工具结果，按后端续聊
             * 33.037 请求 input=23
             * ```
             *
             * 所以停止必须是一份**不可逆**的事实：这里加一个单调序号，停止时 +1；
             * 本轮在 claimSend 时把当时的序号记进 [roundAbortBase]，此后任何检查都用
             * `abortSeq > roundAbortBase` 判定「本轮已被停止」—— 兜底复位清 isStopping
             * 也抹不掉这个判断。新一轮会拿到新的 base，不受影响。
             */
            @Volatile var abortSeq: Long = 0L
    
            /** 本轮起跑时的 [abortSeq] 基线（claimSend 记录）。超过它 = 本轮被停过。 */
            @Volatile var roundAbortBase: Long = 0L
    
            /**
             * 已经发过 stopped 事件的轮次代号（-1 = 还没发过）。
             *
             * ## 为什么需要
             *
             * 停止有两条收尾路径：**兜底**（1200ms 没等到流协程）与**流协程自己**（读到停止标记
             * 后收尾）。加了断连之后，兜底先发的可能性更高了 —— 而流协程随后照样会走到自己的
             * 收尾分支。两条都发 stopped，前端会收到两次「本轮结束」：第二次会把**下一轮**
             * 刚建立的气泡/按钮状态刷掉。
             *
             * 所以 stopped 按轮次去重：谁先发谁登记，后来者看到代号相同就跳过。
             */
            @Volatile var stoppedEpoch: Long = -1L

        /**
         * 已经定稿过「停止前缀」的轮次代号（-1 = 还没定稿过）。
         *
         * 兜底复位之后**不再清 isStopping**（清了幽灵流就以为自己没被停过），
         * 于是幽灵流随后走完自己的收尾分支时，isStopping 仍为真 —— 它会**再定稿一次**，
         * 把同一条半截回复追加进历史两遍（界面上一个回答裂成两个气泡）。
         *
         * 所以定稿按轮次去重：谁先跑谁落盘，后来者直接跳过。
         */
        @Volatile var stopFinalizedEpoch: Long = -1L

        /**
         * 本轮（自用户发出这条消息起）已发起的**自动续聊次数**。
         *
         * 仅作**观测/日志**用，**不再作为闸门**：`agent_max_rounds`（「最大续聊轮数」）
         * 只约束子 Agent 编排（见 AgentOrchestrator），主会话工具续聊不设次数上限——
         * 主 Agent 的长任务（批量改文件、逐项排查）本就该一直跑下去，卡轮数只会半途截断。
         * 由 [claimSend] 在每条新的用户消息处清零，[handleDone] 每次续聊前自增。
         */
        @Volatile var toolRoundsUsed: Int = 0

        /** 本轮用户消息发出的单调时钟起点（[SystemClock.elapsedRealtime]），用于整体超时判定。 */
        @Volatile var roundStartedAtMs: Long = 0L

        /** 本轮原始提问正文（由 innerSendMessage 在取得发送权后写入），供目标续跑判断是否目标轮。 */
        @Volatile var roundUserPrompt: String = ""

        /**
         * 本轮若是目标续跑轮，这里是它的预留凭据（goal id / revision / round）。
         *
         * 为什么要在会话态里留一份：目标工具要判断「complete/blocked 是否有授权」——
         * dsh 的判据是「本轮的 goal 消息来源精确匹配当前目标与轮次」，而本工程的历史里
         * 不存 source 元数据，只能在准入那一刻把凭据记下来。非目标轮三项都是空/0。
         */
        @Volatile var roundGoalId: String = ""
        @Volatile var roundGoalRevision: Int = 0
        @Volatile var roundGoalRound: Int = 0

        /**
         * 目标轮「准入被拒 → 按新目标重排」的重试计数。
         *
         * 只在「预留过期」这一条异常路径上 +1；成功准入即清零。上限 1 次：
         * 目标在毫秒级里连续被改两次是不可能的，真要发生就放弃重排，避免自激。
         */
        @Volatile var goalRebaseCount: Int = 0

        /**
         * 「正在从待发队列里取一条消息去发」的互斥闸。
         *
         * 为什么需要它：出队（removeAt）到 launch 里的 innerSendMessage 真正占住发送权，
         * 中间有一段空窗，那段时间 isBusy 仍是 false。同一轮的两个收尾分支、或连续两次收尾
         * 都会进 drain，于是第二条也被出队并发出 —— 两条请求抢同一份发送权，
         * 后到的那条被拒，屏幕上就凭空冒出「上一条消息尚未完成」（用户什么都没点）。
         *
         * 不能改成「先 claimSend 再出队」：claimSend 会置 isBusy 并自增轮次代号，
         * 这一轮的自动唤醒 / 队列外并发请求会被它误挡（同样报那句「上一条消息尚未完成」）。
         */
        val drainInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * 回执「到货代数」与「已被某轮请求带走代数」。
         *
         * 为什么不是布尔标记：回执的记录进历史是即时的（卡片），但要模型真的接话
         * 得**再发一次请求**；通知到达时若会话正忙，那一刻的唤醒会被有意跳过，
         * 所以收尾时要补一次。早先用的是 `noticeNudgePending: Boolean`，于是产生了一个
         * 死循环式的重复：写卡片置 true → 投递通路唤醒第一轮 → 第一轮跑起来**没清标记**
         * → 收尾一看仍是 true，再补一轮 → 同一件事答两遍（真实现场：连续两条内容几乎相同
         * 的回复）。反过来，在「发起唤醒」那一刻清也不行：唤醒可能因会话忙而失败，
         * 清掉就再也没人补。
         *
         * 代数把「到货」与「已处理」分开，谁也不用猜：
         *  - 写卡片时 [markNoticeArrived]（这次到货还没人处理）；
         *  - 一轮请求真正成型时（claimSteeringInto，两处拼请求都经过它）把
         *    [markNoticesHandled] 追平 —— 那一刻请求里已经带着此前的全部回执；
         *  - 收尾判断只需 [hasUnhandledNotice]：有新到货才补，没到货绝不重复。
         * 中途又来一张卡片自然会被再补一次，语义正好。
         */
        @Volatile private var noticeSeq: Long = 0
        @Volatile private var noticeHandledSeq: Long = 0

        /** 记一次回执到货（写卡片时调用）。 */
        fun markNoticeArrived() { noticeSeq++ }

        /** 这一轮请求已成型：此前的回执都随它进了上下文，不必再补。 */
        fun markNoticesHandled() {
            // 先读 seq 再写 handled：期间新到的会留到下一轮（多补一次可接受，漏补不可接受）。
            noticeHandledSeq = noticeSeq
        }

        /** 是否还有「到了货但没被任何一轮请求带走」的回执。 */
        val hasUnhandledNotice: Boolean get() = noticeSeq > noticeHandledSeq

        /**
         * 「有一轮后台回执唤醒正在跑」。
         *
         * 为什么要它：两个子 Agent 几乎同时结算时，会各自发一次唤醒，
         * 两次都成功就是同一件事回答两遍（真实记录里 seq 59 与 seq 63 各带一句唤醒语，
         * 各跟一条内容几乎相同的回复）。
         * 同一会话同时只允许一轮在跑；第二次的请求直接放弃，回执仍在队列里，
         * 由本轮收尾的补唤醒兜底。
         */
        val autoWakeInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * 「这次唤醒还没开成轮、已延后重试几次」。
         *
         * 唤醒是「抢发送权 → 发请求」两步，抢到不等于发得出去（前一轮收尾没放权、
         * 期间用户自己发了一句…）。失败若只留一行日志就完事，回执卡片会一直躺在会话里
         * 没人接话——用户看到的就是「任务结束了、有卡片，按钮还停在停止、没有回复」。
         * 抢到唤醒槽位时（见 [onAgentAutoWake]）归零，重试有上限，会话长期忙也不会自激。
         */
        @Volatile var wakeRetryAttempts: Int = 0
        /**
         * 本地消息 id 自增序号（**仅 OpenAI 兼容后端使用**）。
         * DeepSeek 逆向协议由服务端分配 id，前端从 `message_id` 事件回填。
         * 见 [nextLocalMessageId] 的说明。
         */
        @Volatile var msgIdSeq: Long = 0

        /** 停止流时，从 StreamTaskManager 快照的已送达前缀（content/thinking），供定稿落盘用。 */
        @Volatile var stoppedPrefixContent: String = ""
        @Volatile var stoppedPrefixThinking: String = ""

        /**
         * 停止定稿时给这条半截回复分配的**本地 id**（空串 = 本轮停止没有产物 / 服务端拥有 id）。
         *
         * 为什么必须记下来：定稿走 [finalizeStoppedPrefix]，它把前缀落盘成一条 assistant 消息，
         * 但**不发 message_id**。于是前端那只气泡永远挂在 id=null 上：进不了消息树（只能靠
         * 「无 id 兜底」显示），点「重新生成 / 编辑重发」也定位不到它；更糟的是下一轮用户
         * 提问的父锚点会退回上一轮回复，两条 user 变成兄弟分支。
         *
         * 停止收尾据此发一次 message_id，把气泡挂回树上。只在「本地拥有 id」的后端
         * （OpenAI 兼容 / Web 自动化）上赋值 —— DeepSeek 逆向的 id 由服务端分配。
         */
        @Volatile var stoppedPrefixLocalId: String = ""

        /** 最近访问时间戳，供有界 LRU 淘汰最久未访问的闲置会话态。 */
        @Volatile var lastAccessAt: Long = 0L

        // ── 以下台账全部并发安全（写入方是流式收集协程，读方是 handleDone / 停止收尾 / UI 线程）──
        //
        // 这些表原先都是裸 LinkedHashMap / LinkedHashSet / mutableListOf，实测会抛
        // ConcurrentModificationException：停止收尾时 clearPendingTools 正在 filterValues 遍历，
        // 而流式回调同时在往里 put/remove；同一份历史还会被「从历史重新播撒无状态缓冲」
        // 重建（clear + addAll），与发送/流式收尾完全并发。CME 一旦抛出，整轮发送被异常捕获
        // 终止 → 用户看到「发送失败」且这一轮的输出直接丢失。
        //
        // 用 ConcurrentHashMap 而不是加锁：这里的读写都是短临界区、且**绝不能阻塞**流式回调
        // （阻塞会让 SSE 处理卡顿）。迭代器弱一致（不抛 CME），正好满足「遍历时可能看到部分更新」。
        val pendingToolJobs = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<String>>()
        val pendingUserInput = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<String>>()

        /**
         * 本会话**正在等用户做决定**的信号源数量（当前只有 root 授权闸门会自增）。
         *
         * 为什么不用 `pendingUserInput` 一张表：root 授权与 ask_user 的**取消语义不同**——
         * 拒绝一条 root 命令会话要继续（模型拿到被拒文案自行收尾），取消一次提问则停止整个会话。
         * 合表必然有一个分支要靠 if 特判，漏掉的那个后果是「拒绝一条命令」被当成「停止会话」。
         *
         * 但**呈现**必须一致：两者都是「球在用户手里」，都该点亮会话列表的黄灯、
         * 都该在后台时抖动导航入口。所以判定函数（[isAwaitingUserInput] /
         * [hasAwaitingUserInputExcept]）要同时看这两处——只看其一，另一种等待就完全无反馈。
         *
         * 用 [AtomicInteger] 而非 volatile Int：闸门在工具协程里增减、UI 在主线程读，
         * 读-改-写不是原子的。
         */
        val awaitingRootConfirm = java.util.concurrent.atomic.AtomicInteger(0)

        val pendingToolMeta = java.util.concurrent.ConcurrentHashMap<String, ToolCallData>()
        /** 本轮 assistant(tool_calls) 的思考内容，供 continueOpenAI 回放时作为 reasoning_content 发回。 */
        @Volatile var pendingToolReasoning: String = ""
        /**
         * 已消费的 tool_call id 台账（跨轮累积）：同一个 id 只消费一次、结果只回传一次。
         * 站点/模型常在后续回复里复读上一次的 tool_call——跨轮后 pendingToolJobs 已清空，
         * 没有这台账就会再次执行、把同一份 tool_result 重复发出去（甚至来回循环）。
         * 重新生成/编辑重发会重置（truncateHistoryAt），那是合法的重跑同一批调用。
         */
        val consumedToolCallIds: MutableSet<String> =
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

        /**
         * 被拒工具调用的警告结果（id → 已封装的 tool_result 文本），在 handleDone 收集时
         * 追加进正常结果一并回传。用于「重复 id / 已消费过」等被拒绝执行的调用：
         * 不再静默丢弃，而是把一条**面向生成该调用的 LLM 的警告**附进结果，
         * 让它下一轮改用唯一 id（自愈），与 ToolCallGuard 的重复 id 分级策略一致。
         * 单独成表是为了不覆盖 pendingToolJobs 中仍挂起的首个正常调用 deferred。
         */
        val rejectedToolResults: MutableList<Pair<String, String>> = java.util.concurrent.CopyOnWriteArrayList()
        /**
         * 被拒工具调用的元信息（id/name/arguments/callIndex）。
         *
         * 被拒调用没有 pendingToolJobs，但 OpenAI 续聊仍要在 assistant(tool_calls) 里
         * 发出这条调用，并紧跟一条 tool 消息带上拒绝原因；否则模型只看到空 assistant，
         * 完全不知道结果没回传，只会重复同一个调用。
         */
        val rejectedToolCalls: MutableList<ToolCallData> = java.util.concurrent.CopyOnWriteArrayList()

        /**
         * 同轮内重复 id 时，第二个及之后的调用改用「唯一内部键」存入 pendingToolJobs，
         * 避免覆盖首个仍挂起的 deferred（否则前一次结果会被丢、只回传最后一次）。
         * toolCallAlias 把内部键映射回原始 id，供 handleDone 把结果按原始 id 回传。
         * 仅去重关闭、且模型发了重复 id（不规范输入）时才会用到；正常唯一 id 不会进这里。
         */
        var dupKeySeq: Int = 0
        val toolCallAlias = java.util.concurrent.ConcurrentHashMap<String, String>()

        /**
         * 本会话正在执行的工具协程（executeToolAsync 经 toolScope 启动的 Job）。
         * 用户主动停止时统一取消，确保 in-flight 的工具真正停掉——仅取消结果 deferred
         * （clearPendingTools 旧行为）拦不住跑在独立协程里的工具本体。
         */
        val activeToolJobs = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Job, Boolean>())

        /**
         * 停止时由 [clearPendingTools] 填充：本轮被中断（尚未执行完成）的工具调用
         * (id → (name, arguments))。停止收尾协程（stream.collect 的 catch / 完成分支）
         * 读取它，给前端气泡里对应的工具卡片回填「已停止」结果，使其从「执行中…」
         * 变为有明确终止态，而不是无限挂起——这正是「停止后前端没反馈」的根因。
         * 单独成表是因为 pendingToolMeta 在 clearPendingTools 里会被清空。
         */
        var stoppedUnfinishedTools: MutableList<Pair<String, Pair<String, String>>> =
            java.util.concurrent.CopyOnWriteArrayList()

        /**
         * 本轮「发送流水线 → 流结束」是否仍在进行（[launchSend] 置位、其 finally 清除）。
         *
         * seed（从历史重播缓冲）必须等到它为 false：缓冲在这一窗口里既装着「刚发出去的提问」
         * （请求已飞、流还没回来），又装着一份还没结算的对话尾部。重建它 = 把用户的提问吞掉。
         */
        @Volatile var pipelineActive: Boolean = false

        /** 有 seed 在 [pipelineActive] 期间被挡下：流结束时补做一次（见 launchSend.finally）。 */
        @Volatile var seedDeferred: Boolean = false

        /**
         * 本会话在**前端页面**上的一个标记：每次切换会话换成新的唯一串，页面侧
         * `window.__currentSessionId` 只有在它落定之后才可信。
         *
         * 为什么需要：池化复用的页面被切到别的会话时，`window.__currentSessionId` 仍是**上一个**
         * 会话 id（没有谁重写它），而切会话本身可能并不触发历史重灌（页面已有内容）。这时用户发的
         * 消息 / 附件会按旧 id 算，与原生 `currentSessionId` 不是同一个会话 —— 表现为「发了张图，
         * 会话记录里没有、模型也没看到」，而输入框已经清空。
         */
        @Volatile var pageToken: String = ""
    }

    /**
     * sid → 会话态。**进程级共享**（见 [SessionStateStore]）：手机桥与桌面桥各持一份会让
     * 同一个会话有两份 history/锚点/isBusy —— 表现为信息流（消息、msgCount）与运行状态
     * （生成中动画、停止按钮）在两端不同步，且模型上下文缺对方轮次。
     */
    private val sessionStates: ConcurrentHashMap<String, SessionState> get() = SessionStateStore.states

    /**
     * 从文件恢复某会话的请求流水并推送给前端。
     * 用于切回已有会话时重新填充 Token 看板流水列表。
     * 仅当 [sid] 仍是前台会话时才回推（调用方须保证在 attachWebView 之后调用，
     * 使 frontWebView 已指向本会话），避免把 A 的流水打到当时仍是前台的 B 看板。
     */
    internal fun restoreTokenFlow(sid: String) {
        // 这里**不能**再用 `if (sid != currentSessionId) return` 挡着。
        // 池化模式下每个会话有自己的页面，恢复事件本来就该投给「该会话自己的页面」，
        // 而不是「当前前台会话」。冷启动时页面加载（onPageFinished）往往早于
        // currentSessionId 被 Tabs.openWindow 赋值（日志实测：53.992 还在 oa-06cc…，
        // 58.044 才切到目标会话），这一句会把恢复整个吞掉，且不留任何日志 ——
        // 表现为「进会话看板全空、发一条消息才恢复」。
        // 串会话的风险已由 emitFor(sid, ...) 按会话定向投递兜住，无需再靠前台判断。
        // 流水文件每行含原始 HTTP 报文（reqText/respText，可达 MB 级）：读盘 + 解析必须在
        // IO 线程做，否则「返回会话列表再进聊天窗口」会在主线程整文件读 + 大 JSON 解析，
        // 造成明显卡顿。读完后仍需是前台会话才回推（读盘期间用户可能已切走）。
        scope.launch {
            // 打开会话就先播一次种（这里已经在 IO 线程）：用户下一步多半就是发消息，
            // 让新写的 seq 从一开始就接在盘上旧行之后，而不是等第一轮 flush 时才发现撞号。
            //
            // 必须**同步**播完：紧接着的 pushTokenConfig 要读播种回来的 cacheStat
            // （异步播的话这一刻还是 0 → 看板「平均缓存」冷启动显示「—」）。
            SessionStateStore.TokenLedger.seed(sid) {
                com.mcp.data.TokenFlowStore(context, LocalStore.backendTag(auth.getBackend()), sid).watermark()
            }
            val tag = LocalStore.backendTag(auth.getBackend())
            // 只读尾部一页：流水按**体积**分片（见 com.mcp.data.TokenFlowStore），单片 10 MB，
            // 而看板只要最近 TOKEN_FLOW_PAGE_SIZE 条。
            // 原实现走 LocalStore.loadTokenFlow —— 一次性 readLines 整个文件，
            // 而单会话流水实测可达 716 MB，点开一次看板就把堆吃满
            val store = com.mcp.data.TokenFlowStore(context, tag, sid)
            val limit = TOKEN_FLOW_PAGE_SIZE
            val lines = store.tail(limit)
            // 一次快照取齐 total/bytes/oldestSeq：分开调会各自重扫一遍全目录。
            val stats = store.stats()
            // 同入口：不再复查 currentSessionId。读完盘就把这份快照投给**该会话自己的页面**，
            // 用户此刻切去哪都不影响这批数据属于哪个会话。
            val arr = JSONArray()
            for (k in lines.indices) {
                runCatching {
                    // 字节级剥掉 reqText/respText 再解析（不 JSONObject(整行)）：
                    // 一行带 2.3 MB 请求体，10 行 = 23 MB 字符串 + 10 个含大字段的 JSONObject。
                    // stripBigFields 截到字段前 + 补 } → 631 字节合法 JSON（实测字段一致）。
                    val e = JSONObject(com.mcp.data.TokenFlowStore.stripBigFields(lines[k].trim()))
                    arr.put(e)
                }
            }
            val payload = JSONObject()
                .put("entries", arr)
                .put("total", stats.count)
                .put("limit", limit)
                .put("hasMore", stats.count > lines.size)
                // 保留水位：前端显示「N / 10 条」（2026-12 起保留策略是条数，不是体积）。
                // bytes 仍带上，仅供展示实际占用，不参与淘汰。
                .put("bytes", stats.bytes)
                .put("maxBytes", stats.keepLines)
                // 现存最老 seq：前端据此判断「还能不能再往前翻」（被淘汰的取不回来了）。
                .put("oldestSeq", stats.oldestSeq)
            // 而 emit 只推 frontWebView。切会话 / 冷启动时 onPageFinished 调到这里，
            // frontWebView 往往还指着旧页面（或为 null），恢复事件就投丢了 ——
            // 表现为「切换会话后看板空白、冷启动也空白，只有发一条消息才有数据」，
            // 因为新一轮的 tokenFlow 是在 currentSessionId 与前台页面都就绪之后才 emit 的。
            emitFor(sid, "tokenFlowRestore", payload)
            LogStore.d("TOKEN_FLOW", "恢复流水 session=$sid entries=${arr.length()} total=${stats.count} bytes=${stats.bytes}")
            pushTokenConfig()
        }
    }

    /**
     * 某会话此刻是否在生成。供后台批处理（每日回忆）判断「这个会话能不能动」。
     *
     * 刻意**不**走 [state]：那会把 lastAccessAt 刷成当前时间，而回忆的轮询每秒一次，
     * 结果是每个被扫到的会话都被钉在 LRU 的「最近访问」端，永不被淘汰。
     * 绑定 [SessionState.isBusy] 与发送前的 claimSend 检查同源，不存在第二套判据。
     */
    fun isSessionBusy(sid: String): Boolean = sessionStates[sid]?.isBusy == true

    /** 取会话态（不存在返回 null），并刷新最近访问时间戳。 */
    private fun state(sid: String?): SessionState? {
        val st = sid?.let { sessionStates[it] } ?: return null
        st.lastAccessAt = System.currentTimeMillis()
        return st
    }

    /**
     * 取或创建会话态（并发安全），并做有界管理：内存中的会话态不允许无界增长。
     * 超过 [MAX_SESSION_STATES] 时，淘汰「最久未访问且无活跃流」的会话态——
     * 有活跃 SSE 流的会话绝不淘汰（否则正在进行的流会丢失 streamJob/前缀定稿锚点）。
     * 消息历史已落盘（append-only 日志），被淘汰的闲置会话下次进入会重新加载历史。
     */
    private fun stateFor(sid: String): SessionState {
        val now = System.currentTimeMillis()
        var fresh = false
        val created = sessionStates.computeIfAbsent(sid) {
            fresh = true
            SessionState().also { it.lastAccessAt = now }
        }
        if (fresh) loadRotationIfNeeded(sid, created)
        // 会话开始边界（对齐 dsh 的 agent/created）：重建出来的会话态一定 disarmed。
        // 只在「新建会话态」时做，不碰正常轮次之间的 armed —— 否则目标每轮都会被自己停掉。
        if (fresh) GoalDriver.onSessionBoundary(sid)
        created.lastAccessAt = now
        evictIdleStatesIfNeeded()
        // 条数上限之外再加一道**字节**预算：16 个长会话各自几十 MB 时条数不超标、堆先爆。
        // 内部有 1s 节流，stateFor 高频调用也不会每次遍历消息估算；闲置会话被淘汰后
        // 下次打开从磁盘日志重建（会话态只是缓存）。
        SessionStateStore.evictOverBudgetIfNeeded(now = now)
        return created
    }

    /**
     * 原子占用某会话的「发送权」（isBusy 的检查 + 置位一次完成）。
     *
     * 为什么必须原子：原先「检查」在 innerSendMessage 开头、「置位」却在同一函数几十行之后
     * （中间隔着 ensureOpenAIContextSeeded / ensureDeepSeekAnchor 这两个耗时步骤），三条入口
     * 各自还有一份检查——同一会话的两个并发请求（手机连点两次发送、手机与桌面端同时发、
     * 前端重试）都能读到 isBusy == false，各起一条 SSE 流：history 交错追加、
     * StreamTaskManager 被后一条覆盖、服务端同一父节点下开出两条分支。
     * 并行多会话时这种「同会话双流」正是消息错乱的主要来源。
     *
     * 取得时机也提前到耗时步骤之前：抢到发送权后再去补历史/拉锚点，这些步骤期间该会话
     * 已标记 busy——重复请求被立刻挡回，且不会被会话态 LRU（只淘汰非 busy）误淘汰。
     *
     * 返回 false 表示已有在途请求，调用方必须放弃且不得再改 isBusy。
     */
    private fun claimSend(st: SessionState): Boolean {
        synchronized(st.sendLock) {
            if (st.isBusy) return false
            st.isBusy = true
            // 新的一轮：清掉上一轮残留的停止标记（否则本轮一进门就被自己的旧 isStopping 拦下），
            // 并换代 —— 上一轮若有收尾在途，会因代号不符而自行跳过（见 [SessionState.roundEpoch]）。
            st.isStopping = false
            // 新一轮的「作废基线」：此后 abortSeq 超过它就是本轮被停过。
            // 必须在这里（而不是发请求前）取，因为准备阶段也可能被停。
            st.roundAbortBase = st.abortSeq
            // 新一轮允许再次发 stopped / 再定稿（上一轮的去重记录作废）。
            st.stoppedEpoch = -1L
            st.stopFinalizedEpoch = -1L
            st.roundEpoch++
            // 「Agent 运行参数」按轮重置：自动续聊计数清零、整体超时重新计时。
            // 放在 claimSend 而非各处发送函数，是因为四条发送入口（发送/重生成/编辑/带附件）
            // 都汇聚到这里，只此一处即可覆盖全部后端。
            st.toolRoundsUsed = 0
            st.roundStartedAtMs = SystemClock.elapsedRealtime()
            // 开跑就告诉页面（反向也要校）。
            // 本函数拿不到 sid（只有 SessionState），所以推给所有已就绪页面；
            // 页面会自己按 window.__currentSessionId 判归属，对不上的不动。
            pushBusyStateToAll()
            return true
        }
    }

    /**
     * 启动一条「发送流水线」并把协程登记到 [SessionState.sendJob]，让 stopStream 能取消它。
     *
     * 登记必须在**启动之前**完成（[CoroutineStart.LAZY]）：否则「launch 协程 → 赋 sendJob」
     * 这段窗口里点停止，会话态还看不到句柄，停止又被吞掉一次。
     *
     * 失败收尾带**归属校验**：若登记已被更新的一轮顶掉（sendJob 不再是本协程），
     * 说明用户在这条流水线收尾前已经发出了新一轮 —— 此时绝不能复位 isBusy，
     * 否则会凭空放行第三条流（同会话双流的老问题）。
     */
    private fun launchSend(sid: String?, block: suspend () -> Unit) {
        val st = sid?.let { stateFor(it) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                block()
            } catch (e: Exception) {
                // sendJob 仍是自己 = 还没被新一轮接管；已被顶掉则只记日志不动状态。
                val owns = st == null || st.sendJob === self
                onSendFailed(sid, e, owns)
            } finally {
                // 正常起流后本协程即结束，交棒给 streamJob；这里只清「准备阶段」的登记。
                // 但**本轮缓冲仍然由这次流独占**：seed 必须等到那条流结束才能重建，
                // 否则会在 data 流入之后、请求还在飞的时候 clear + 从历史重播。
                if (st != null) {
                    if (st.sendJob === self) st.sendJob = null
                    st.pipelineActive = false
                    // 若期间确实有 seed 被挡下（缓冲仍是「本轮 + 没来得及重播」的形态），
                    // 在流水线结束的这一刻补做一次：请求已经构造/发出，缓冲归我们了。
                    //
                    // ⚠️ 这里**不能**再用 !st.isBusy 当门槛。isBusy 覆盖「点发送到流收尾」全周期，
                    // 本 finally 执行时它往往还是 true（流结算在另一条协程里）——旧代码因此
                    // 先清掉 seedDeferred 再被 isBusy 挡下：补做永远不发生，缓冲停在旧形态，
                    // 后续自动续跑要么不发请求、要么发的是上一轮的旧上下文。
                    // 真正的所有权判据是 pipelineActive（上面刚清），不是 isBusy。
                    val pendingSeed = st.seedDeferred
                    st.seedDeferred = false
                    if (pendingSeed && sid != null) {
                        LogStore.i("OPENAI", "补做被推迟的播撒 session=$sid isBusy=" + st.isBusy)
                        seedOpenAIMessages(sid)
                    }
                }
            }
        }
        if (st != null) {
            st.sendJob = job
            st.pipelineActive = true
        }
        job.start()
    }

    /**
     * 「请求还没发出去就点停止」时的收尾：定稿已送达前缀（通常为空）+ 发 stopped + 释放发送权。
     *
     * 幂等：isBusy 已为 false 说明 stopStream 已经收过口（并发/重入），这里只清标志，不再发事件。
     */
    private fun abortBeforeStream(st: SessionState, streamSid: String) {
        // 请求还没发出去就被停止：若本轮已截断（重新生成 / 编辑重发的准备阶段），
        // 没有任何产物值得保留 → 撤销截断，原回复回到页面上。
        //
        // ⚠️ 回滚与「停止定稿」必须**互斥**：finalizeStoppedPrefix 会 clearTruncateRollback，
        // 两条协程并发时定稿先跑就把回滚点清空 → rollbackTruncateIfAny 取不到快照直接放弃，
        // 而截断**已经落盘** → 原回复永久丢失（§4.13「准备期被停止 → 回滚」被绕过）。
        // 所以：准备期已有回滚点时**只回滚、不定稿**（此时也没有半截前缀可定稿）。
        val pendingRollback = st.truncateRollback != null
        if (pendingRollback) rollbackTruncateAsync(streamSid)
        if (!st.isBusy) {
            st.isStopping = false
            return
        }
        LogStore.i("STOP", "收尾-D 请求发出前检测到停止指令，放弃本轮 session=$streamSid")
        toolScope.launch {
            emitStoppedToolResults(st, streamSid)
            // 准备期已截断 → 由回滚路径恢复历史，这里**不能**调 finalizeStoppedPrefix：
            // 它会清掉回滚点（回滚点被清 → 截断不回滚 → 原回复永久丢失），
            // 并把「半截前缀」追加到已恢复的历史上（同一提问两份回答）。
            if (!pendingRollback) finalizeStoppedPrefix(streamSid)
            runCatching { emitStream(streamSid, "stopped", JSONObject()) }
            LogStore.i("STOP", "收尾-D2 已发 stopped 事件 sid=$streamSid")
            // 定稿那条半截回复的 id 必须**排在 stopped 之后**补发（理由见 emitStoppedPrefixId）。
            if (!pendingRollback) emitStoppedPrefixId(streamSid)
        }
        st.isBusy = false
        st.isStopping = false
        st.isRegenerating = false
        st.streamJob = null
        // 状态一变就告诉页面：页面可能因池命中 / 页面重建而错过 "stopped" 事件，
        // 只靠事件它就会一直停在「停止」。这一推是「状态真相」，不依赖任何事件到达。
        runCatching { pushBusyState(streamSid) }
        st.streamMessageId = null
        st.sendJob = null
        StreamTaskManager.complete(streamSid)
        onStreamActivityChange?.invoke(streamSid, false)
        // 本轮彻底结束：补发在生成期间到达、被延后的后台通知（任务回执 / 自动续跑）。
        // 放在最后一行：前面任何一步还在用会话态，此时才真正「空闲」。
    }

    /**
     * 发送流水线（准备阶段）异常 / 被取消的统一收尾。
     *
     * 被「停止」取消（[CancellationException]）**不是**失败：只发 stopped 让前端复位，
     * 绝不能发 error —— 否则用户点完停止还会看到一条红色报错，且和前端 2.5s 看门狗抢状态。
     *
     * @param owns 本协程是否仍是会话当前那一轮（sendJob 未被新一轮顶掉）。
     *           false 时只记日志：状态与前端事件都归新一轮管。
     */
    private fun onSendFailed(sid: String?, e: Throwable, owns: Boolean) {
        if (!owns) {
            LogStore.w("STOP", "发送流水线收尾时已被新一轮接管，忽略 session=$sid")
            return
        }
        val st = state(sid)
        val stopped = e is CancellationException || st?.isStopping == true
        st?.let { s ->
            s.isBusy = false
            s.isStopping = false
            s.isRegenerating = false
            s.streamJob = null
            s.streamMessageId = null
            s.sendJob = null
            // 记下「上一轮到此结束」：下一轮发请求前据此做最小间隔等待，
            // 让上游把本轮的尾部 tool 结果写完缓存（见 lastRequestCompletedAt 的 KDoc）。
            s.lastRequestCompletedAt = System.currentTimeMillis()
            // 同 finalizeStream：失败/停止也要把真相推给页面。
            runCatching { pushBusyState(sid!!) }
            // 唤醒槽位一起放掉：这条流水线若是机器唤醒开出来的，失败后没人再复位，
            // 之后每次结算都被「已有一轮唤醒在跑」挡掉，回执永远叫不醒模型。
            s.autoWakeInFlight.set(false)
        }
        // sid 为空（不该发生）时这两处不接受可空：直接跳过，事件本来也投递不出去。
        if (sid != null) {
            StreamTaskManager.complete(sid)
            onStreamActivityChange?.invoke(sid, false)
            // 本轮失败收尾也算结束：把延后的通知放出去（否则一次失败会让它们永远卡在队列里）。
        }
        if (stopped) {
            LogStore.i("STOP", "发送被用户停止：${e::class.simpleName}")
            // 上面 st?.let 已经放掉唤醒槽位；这里只发停止事件。
            runCatching { emitFor(sid, "stopped", JSONObject()) }
            // 准备阶段（截断已发生、但一个字都还没生成）被停止：没有任何产物值得保留，
            // 按「什么都没发生」处理——撤销截断，原回复回到页面上。
            // 走 scope.launch 而不是就地 suspend：本函数是**非** suspend 的同步收尾（见 KDoc），
            // 且调用它的协程已被取消；新协程顺带保证回滚事件排在刚发的 stopped 之后。
            rollbackTruncateAsync(sid)
            return
        }
        // 非业务异常一律带栈。原因：这类错误以前只记一句 message（如「发送失败: Index 44
        // out of bounds for length 0」），完全看不出是哪个列表、哪一行越界 —— 定位只能靠猜。
        // 业务异常（HTTP 4xx/5xx）没有诊断价值，照旧只记一句话。
        val isDiagnostic = e is ConcurrentModificationException ||
            e is IllegalStateException ||
            e is UnsupportedOperationException ||
            e is IndexOutOfBoundsException ||
            e is NullPointerException ||
            e is ClassCastException
        if (isDiagnostic) {
            val stack = e.stackTrace.take(14).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            // 附上缓冲规模：越界类错误几乎都和「列表在压缩/播撒期间被换掉」有关，
            // 有这两个数字才能判断是「列表空了」还是「下标过期」。
            val buf = st?.let { " openAIMessages=${it.openAIMessages.size} history=${it.history.size}" } ?: ""
            LogStore.e("SEND", "发送失败(需排查): ${e.javaClass.name} msg=${e.message}$buf stack=$stack")
        } else {
            LogStore.e("SEND", "发送失败: ${e.message ?: e::class.simpleName}")
        }
        // 准备阶段就失败（压缩 / 构造请求抛错）同样要撤销本轮的截断，
        // 否则「重新生成 / 编辑重发」失败后原回复就此消失。
        rollbackTruncateAsync(sid)
        runCatching {
            emitFor(sid, "error", JSONObject().put("message", "发送失败: ${e.message ?: e::class.simpleName}"))
        }
    }

    /**
     * 从磁盘恢复会话轮转状态（serverSessionId + idOffset），每个会话态只读一次。
     *
     * 进程被杀后 `serverSessionId` 若只存在内存里，请求会退回**轮转前的旧服务端会话**
     * （仍是满的），本地锚点又属于轮转后的会话——轮转被静默撤销且锚点错配。
     * 偏移同理：丢了它前端气泡 id 与本地换算基准不一致，锚点会被算错。
     */
    private fun loadRotationIfNeeded(sid: String, st: SessionState) {
        if (st.rotationLoaded) return
        st.rotationLoaded = true
        val rotation = runCatching {
            LocalStore.loadSessionRotation(context, LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE), sid)
        }.getOrNull() ?: return
        if (rotation.serverSessionId.isNotBlank()) st.serverSessionId = rotation.serverSessionId
        if (rotation.idOffset > 0L) st.idOffset = rotation.idOffset
        LogStore.i(
            "COMPACT",
            "恢复会话轮转状态 session=$sid serverSessionId=${rotation.serverSessionId.ifBlank { "-" }} idOffset=${rotation.idOffset}"
        )
    }

    // ── 消息 id 命名空间（本地 ↔ 服务端）────────────────────────────────────
    // 前端只看到「本地 id」；st.parentMessageId / 请求参数 / 停止用 id 一律是「服务端 id」。

    /**
     * 服务端消息 id 合法性（1..u32 正整数）；语义与理由见 [MessageIdSpace.isValidServerId]。
     *
     * 非法值落进 st.parentMessageId 后，下一轮请求会被 DeepSeekApi.normalizeMessageId
     * 归一化成 null → 服务端「开新分支」→ 历史全丢；发给前端则让 assignMessageIds 的
     * parseInt 得 NaN、消息树被打散。故每个锚点写入点都必须先过这一关。
     */
    private fun isValidServerMessageId(id: String?): Boolean = MessageIdSpace.isValidServerId(id)

    /** 某会话的 id 偏移（不创建会话态、不刷新访问时间）。 */
    internal fun idOffsetFor(sid: String?): Long = sid?.let { sessionStates[it]?.idOffset } ?: 0L

    /** 服务端 id → 本地 id（跨桥发给前端用）。 */
    internal fun toLocalId(sid: String?, raw: String?): String? =
        MessageIdSpace.toLocal(raw, idOffsetFor(sid))

    /** 本地 id → 服务端 id（前端回传的锚点用）；无效锚点返回 null。 */
    internal fun toRawId(sid: String?, local: String?): String? =
        MessageIdSpace.toRaw(local, idOffsetFor(sid))

    /**
     * 确保会话态已建立（并已从磁盘恢复轮转状态），返回其 id 偏移。
     * 历史装载方（Tabs）在把服务端消息写成 ChatMessage 之前必须调用它：
     * 日志统一存**本地 id**，换算基准就来自这里。
     */
    internal fun ensureAndGetIdOffset(sid: String): Long = stateFor(sid).idOffset

    /** 会话态超阈值时淘汰最久未访问的闲置会话（跳过有活跃流的会话）。 */
    private fun evictIdleStatesIfNeeded() {
        if (sessionStates.size <= MAX_SESSION_STATES) return
        var victim: Pair<String, SessionState>? = null
        for ((sid, st) in sessionStates) {
            if (st.isBusy || st.streamJob != null) continue  // 有活跃流，不可淘汰
            if (victim == null || st.lastAccessAt < victim.second.lastAccessAt) {
                victim = sid to st
            }
        }
        victim?.let { (sid, _) ->
            sessionStates.remove(sid)
            LogStore.d("SESS", "会话态有界淘汰闲置会话 session=$sid")
        }
    }

    /**
     * 设置/清空当前会话的多轮续聊锚点（由外部在加载历史或新建会话后调用）。
     * 同时暴露给 WebView JS，供「重新生成 / 编辑重发」在发送前重定向父消息。
     */
    @JavascriptInterface
    fun setParentMessageId(id: String?) {
        // 前端给的是**本地 id**：换算回服务端 id 再存（轮转后两者不再相等）。
        // 换算失败（无效锚点）等价于清空锚点，绝不能让一个本地 id 当服务端 id 发出去。
        state(currentSessionId)?.parentMessageId = toRawId(currentSessionId, id)
    }

    /**
     * 按 sessionId 精确设置续聊锚点（历史加载回填用，避免依赖 currentSessionId 的切换竞态）。
     *
     * 入参来自 [LocalStore.loadSessions] 的 currentMessageId，而该字段历史上被写入过文件 id
     * （"file-<uuid>"）。非法值在这里就地丢弃——继续用它会让下一轮 parent_message_id 被归一化
     * 成 null（服务端开新分支、历史丢失）；丢弃后 [ensureDeepSeekAnchor] 会重新向服务端取锚点。
     */
    internal fun setParentFor(sessionId: String, id: String?) {
        val st = state(sessionId) ?: return
        if (id == null) {
            st.parentMessageId = null
        } else if (isValidServerMessageId(id)) {
            st.parentMessageId = id
        } else {
            st.parentMessageId = null
            LogStore.w("SESS", "丢弃非法续聊锚点 session=$sessionId anchor=$id（非 1..u32，疑似文件 id）")
        }
    }

    /**
     * 从当前会话的本地消息日志中删除指定 id 的消息（及其之后的消息），
     * 保持 parentId 链完整。由 WebView JS 在「删除消息」时调用。
     */
    @JavascriptInterface
    fun deleteMessage(messageId: String) {
        deleteMessageFor(currentSessionId, messageId)
    }

    /** 指定会话删除消息（Web 桌面端按请求 sessionId 调用）。 */
    internal fun deleteMessageFor(sid0: String?, messageId: String) {
        // 本地历史/日志按**本地 id** 索引（前端给的也是本地 id），无需换算
        val sid = sid0 ?: return
        val tag = LocalStore.backendTag(auth.getBackend())
        // 磁盘语义（LocalStore.deleteMessage）：该条**及其之后**全删。
        LocalStore.deleteMessage(context, tag, sid, messageId)
        // 内存必须与磁盘完全一致：旧实现只 removeAll 掉那一条，尾巴还留在历史里，
        // 后果是重启后被删的消息复活、而 OpenAI 的无状态缓冲里还留着它。
        val st = state(sid)
        val changed = synchronized(historyLock) {
            val s = st ?: return@synchronized false
            val trimmed = LocalMessageTree.deleteFrom(s.history, messageId) ?: return@synchronized false
            replaceHistory(s, trimmed)
            true
        }
        if (changed && auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
            // OpenAI 无状态缓冲：被删的内容必须立刻退出下一轮请求，否则「删除」只是 UI 假象。
            // 有活跃流时不重建（会打断本轮正在用的缓冲），留到下一次 seed 自然收敛。
            if (st != null && st.isBusy) {
                LogStore.w("MSG_ID", "删除消息时该会话正忙，无状态缓冲延后重建 session=$sid")
            } else {
                seedOpenAIMessages(sid)
            }
        }
    }

    /** 当前会话是否有消息正在流式返回；前端与 UI 层靠此禁用重复发送。读写均作用于当前会话态。 */
    var isBusy: Boolean
        get() = state(currentSessionId)?.isBusy ?: false
        internal set(value) { state(currentSessionId)?.isBusy = value }

    /**
     * PTC 子调用 ask_user 的处理器引用：必须用**字段**持有同一个函数对象，register / unregister
     * 才能按引用配对。若在 init 与 destroy 里各写一次 lambda 字面量，每次求值都是新对象，
     * destroy 时的移除会失配——处理器残留在注册表里，被销毁实例的 handlePtcAskUser 仍会被调用。
     * 声明必须在 init 之前：Kotlin 按类体出现顺序初始化，init 早于本属性会让注册到 null。
     */
    private val ptcAskUserHandler: suspend (String?, String) -> String? = { sid, payload -> handlePtcAskUser(sid, payload) }

    init {
        instances.add(this)   // 登记到进程实例表（供 notifyProfileConfigChanged 推送 tokenConfig）
        // 把「在途 tool_call id」查询注入存储层，供 fork 快照避让（见 bindLiveToolCallIds 的 KDoc）。
        bindLiveToolCallIds()
        // 把「账本文件」注入记账层：seq / 累计要独立于流水落盘，
        // 否则「清空流水」会把累计这个参考值一起抹掉（见 TokenLedger 的 KDoc）。
        SessionStateStore.TokenLedger.bindLedgerFile { sid -> ledgerFileOf(sid) }
        // 团队开关的读盘回落：真相表是进程级的，进程重启后第一次问某会话时要能从磁盘补一次
        // （否则「重开 App 团队开关全丢」）。注入而不是让工具层自己碰 Context，理由同上一条。
        SessionStateStore.TeamModeRegistry.bindLoader { sid -> teamModeOnDisk(sid) }
        // 「子会话 → 团队根」的解析口：团队开关挂在根会话上，而子 Agent 有自己的子会话 id
        // （不在 sessions.json 里）。不接这一条，凡是用子会话 id 问「团队开没开」的地方
        // 全部拿到 false —— 任务板工具补不进子 Agent 的桶、写守卫对它永不生效、进度同步不上板。
        // 解析入口只有一个（TeamRoot.of），别处不再各写一份往根上追的逻辑。
        SessionStateStore.TeamModeRegistry.bindRootResolver { sid -> com.mcp.team.TeamRoot.of(sid) }
        // 子 Agent 完成 → 自动续跑一轮（对齐 harness「通知驱动父级生成」）。
        // 唤醒监听走**进程级单订阅**：早先每个 ChatBridge 实例各自 addListener，
        // 而 instances 是一个进程里累积的列表（切页面/重建 Activity 都会多一个），
        // 于是同一次 requestWake 被 N 个桥依次执行 → 同一轮生成开 N 次、同样的错误弹 N 遍。
        // 这也是「错误提示关了又回来」的根因：不是没清掉，是**又被发了一份**。
        ensureAutoWakeSubscribed(autoWakeListener)
        // 异步任务（async_task_submit）进入终态 → 按发起会话投递回执 + 主动唤醒模型。
        // 没有这一行，任务结束就只有 async_task_status 轮询一条路（模型不问就永远不知道）。
        com.mcp.AsyncTaskManager.onFinish = { task -> onAsyncTaskFinished(task) }
        // 桥缺席期间，AgentAutoWake 的请求会落到这里暂存（见 enqueueEarlyWake 的 KDoc）。
        // 注册进进程级 holder：桥换实例时也能把「谁接管早到的唤醒」跟着换过去。
        com.mcp.agent.EarlyWakeHolder.sink = { sid, body -> enqueueEarlyWake(sid, body) }
        // 本实例刚就绪：把之前暂存的补发出去（此时 listeners 已注册，会话态可用）。
        flushEarlyWakes()
        // 后台回执（新接缝：子 Agent 结算 / 后台命令行任务退出）→ 界面上落一张卡片。
        //
        // 为什么模型看得见还不够：易失段是**给模型**的，历史里不留痕、界面上什么都没有，
        // 用户既看不到「有个后台任务刚结束」，也没法回看它产出了什么。
        // 与旧路径的 AgentResultInbox 旁路同一件事、同一张卡片形状。
        com.mcp.agent.subagent.AppSubagentBridge.addListener(backgroundNoticeListener)
        // 冷恢复子会话目录（对齐 harness 的 catalog 落盘）：进程重启后 list_agents 仍有数据。
        // 读回的项一律标 mode=unknown —— 保留可发现性，但不授予续聊能力。
        runCatching {
            com.mcp.agent.AgentChildCatalog.restore(File(context.filesDir, "agent"))
        }.onFailure { LogStore.w("AGENT", "子会话目录冷恢复失败（已忽略）: ${it.message}") }
        // 子 Agent 完成 → 通知也落进对话历史（对齐 harness 的 durable notice）。
        // 此前通知只拼进易变段给模型看：历史里不留痕、界面看不到、用户也无法回看产出。
        // 落成一张工具卡片且 content 留空——卡片不进模型上下文，避免与易变段的通知重复注入。
        com.mcp.agent.AgentResultInbox.addListener(resultInboxListener)

        // 阶段 B：通知入 durable inbox（对齐 harness agent.inject/followup）。
        // ChatBridge 是会话层，负责把 Agent 运行时的通知翻译成带 source 的 PendingMessage。
        com.mcp.agent.AgentResultInbox.setInboxSink(notificationInboxSink)
        addStreamListener(foreignStreamListener)
        // PTC 审计：进程内只订阅一次，把 ptc/call·result 写进会话日志（不进模型历史）
        com.mcp.ptc.PtcAuditSink.ensureSubscribed(context, auth)
        // PTC 子调用 ask_user 弹窗：程序内 tools.ask_user(...) 走 PtcBridge/JsDispatchBridge，
        // 不经过下面 sendMessage 的直调拦截。这里注册处理器，让子调用也能弹窗并挂起等用户回答。
        // 同一进程多个 ChatBridge 实例（手机/桌面）时，按「当前前台会话」路由到对应实例。
        com.mcp.ptc.PtcAskUserBridge.register(ptcAskUserHandler)
        // PTC 程序内 tools.run_root(...) 的授权处理器：与 ask_user 同理，直调拦截
        // （executeToolAsync 里那处）只管模型直调，程序内子调用走的是 JsEngine /
        // PtcBridge 两条独立路径，不注册它们就无人拦截、授权载荷会原样回传给程序。
        com.mcp.ptc.PtcRootConfirmBridge.register(ptcRootConfirmHandler)
    }

    /**
     * 子 Agent 完成通知落盘 + 落卡片。
     *
     * 从 init 里的 lambda 提成方法：lambda 字面量每次求值都是新对象，destroy() 里
     * removeListener 匹配不上，会让已销毁的实例永久留在 [com.mcp.agent.AgentResultInbox] 的静态表里。
     * 现在由字段 [resultInboxListener] 持有，注册与反注册用的是同一个对象。
     */
    private fun onAgentResultNotice(
        sid0: String,
        taskId: Int,
        agentName: String,
        status: String,
        summary: String,
    ) {
        val sid = sid0.takeIf { it.isNotBlank() } ?: return
        // 同一条子 Agent 结算只落一张卡（理由同 onBackgroundNoticeCard 的去重）。
        if (!firstNoticeCard("sub|" + sid + "|" + taskId + "|" + status + "|" + summary.hashCode())) return
        run {
            // 同 onBackgroundNoticeCard：会话态可能已被淘汰，不能因此丢掉落盘。
            val st = stateFor(sid)
            val body = summary.trim().let { s ->
                if (s.length <= 2000) s else s.take(2000) + "\n…[已截断，完整结果用 agent_status 查]"
            }
            val noticeId = LocalMessageTree.uniqueToolCallId(st.history, "agent-notice-$taskId")
            val noticeText = "子 Agent #$taskId $agentName　$status\n\n$body"
            // 工具流进行中：同样走 inboxNextStep（下一个工具完成后的续聊请求带上），
            // 不直接插进历史，避免 live 与冷启动 seed 前缀错位。
            if (st.isBusy) {
                enqueueNotificationInbox(
                    sid, noticeText, com.mcp.core.chat.PendingMessageSource.AGENT_NOTICE,
                    agentName, taskId.toString(), false,
                )
                // 给本轮收尾的「补唤醒」留标记：否则忙时这一批通知若没有后续工具续聊，
                // 会永远滞留在 inboxNextStep 里没人领走。
                st.markNoticeArrived()
                // 界面卡等真正并入请求时由 claimSteeringInto 的 user_bubble 回执统一画，
                // 这里不提前发 tool_call 卡（否则同一张卡在界面出现两次）。
                return@run
            }
            val stored = addToHistory(
                st,
                ChatMessage(
                    isUser = false,
                    content = "",
                    toolCall = ToolCallData(
                        id = noticeId,
                        name = "agent_notice",
                        arguments = "",
                        result = noticeText,
                    ),
                ),
            )
            // 落盘与前端事件都放到进程级作用域：子 Agent 的完成时刻与本桥的生死无关。
            SessionStateStore.toolExecScope.launch {
                runCatching {
                    saveMutex.withLock {
                        LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, stored)
                    }
                }
                withContext(Dispatchers.Main) {
                    runCatching {
                        emitFor(sid, "tool_call", JSONObject().apply {
                            // 同 onBackgroundNoticeCard：必须用落库后的 id。
                            // 并发结算时两个线程会算出同一个候选值，addToHistory 会把第二条
                            // 改成 -r2；事件若仍用候选值，前端就按同 id 覆盖，只剩一张卡。
                            put("id", stored.toolCall?.id ?: noticeId)
                            put("name", "agent_notice")
                            put("result", noticeText)
                        })
                    }
                }
            }
        }
    }

    /**
     * 处理 PTC 程序内 ask_user 子调用：弹出与直调路径相同的对话框，挂起等待用户回答。
     *
     * 与 [sendMessage] 里直调 ask_user 的拦截块共用同一份前端合约（emitStream("ask_user", ...)）：
     * 用户提交后由 [submitUserInputFor] 完成 deferred，返回值即用户回答，写回 guest 程序。
     * 拿不到会话态（无前台会话/会话已销毁）时返回 null，让调用方按普通结果透传。
     *
     * @param sessionId 发起方会话 id（由 run_code 执行链显式透传，见 PtcAskUserBridge）。
     * 拿不到就直接返回 null 不弹窗：**不再回退到任何「推断的当前会话」**——
     * 回退意味着弹到猜的那个窗口上，比不弹更糟（用户在 A 会话提问，弹窗出现在 B，
     * 回答被写进错误的会话）。多实例下 currentSessionId 只是「本实例前台焦点」，
     * 与发起方无关；进程级 PtcAudit.current() 则是「最后一个 bind 的」，并行时同样不可信。
     */
    private suspend fun handlePtcAskUser(sessionId: String?, payloadJson: String): String? {
        val sid = sessionId ?: return null
        val st = state(sid) ?: return null
        val payload = runCatching { JSONObject(payloadJson) }.getOrElse { JSONObject() }
        // callId 需唯一，且要与前端提交时携带的一致；用随机 id 避免与直调 callId 冲突。
        val callId = "ptc-ask-" + java.util.UUID.randomUUID()
        val deferred = CompletableDeferred<String>()
        // 台账是 ConcurrentHashMap，单个 put 本身原子。原先的 synchronized(pendingUserInput)
        // 是「拿数据集合当锁」，而别的写入方（见 stopStream / submitUserInputFor）并没有在同一把
        // 锁下操作，锁根本拦不住竞态，只让人误以为安全。真正需要保护的语义已下沉到
        // 「原子 remove(key, value)」上（见下方两处清理）。
        st.pendingUserInput[callId] = deferred
        // 与直调路径同一份通知：列表里的「生成中」动画转黄，提示球在用户手里
        onAwaitUserInputChange?.invoke(sid)
        // 开始计时：这段「等用户回答」的时长要从 run_code 的超时预算里扣除，
        // 由 withUserWaitAwareTimeout 按 UserInputClock 的累计值折算。
        //
        // 放在 emitStream **之前**（与 RootConfirmGate 同约定）：两者之间隔着一次 WebView post，
        // 那点时间差会让「等待时长」比用户实际看到弹窗的时刻略晚一点起算，
        // 累积下来 run_code 可能先于用户决定到达预算。AskUserWaitBudgetTest 有断言锁住这个次序。
        com.mcp.ptc.UserInputClock.beginWait()
        withContext(Dispatchers.Main) {
            emitStream(sid, "ask_user", JSONObject().apply {
                put("id", callId)
                if (payload.has("questions")) {
                    put("questions", payload.getJSONArray("questions"))
                } else {
                    put("question", payload.optString("question", "请回答："))
                    put("type", payload.optString("type", "text"))
                    if (payload.has("options")) put("options", payload.optString("options"))
                }
                if (payload.has("multi_select")) put("multi_select", payload.optBoolean("multi_select"))
            })
        }
        return try {
            // 按片轮询，而不是裸 deferred.await()。
            //
            // 为什么必须轮询：这个 deferred **不在** st.pendingToolJobs 台账里，stopStream 的
            // clearPendingTools 不会 cancel 它。裸 await 一旦挂起，JsDispatchBridge 里那层
            // `runBlocking { awaitUserInput(sessionId, res) }` 就把一条 ptc-js 线程永久占死——Rhino 指令观察者
            // 再也跑不到检查点，PtcCancellation 形同虚设，整个 run_code 只能干等 JS 的 280s 超时。
            // 表现为「用户没回答、也没点停止，程序永远不返回，停止按钮也按不动」。
            var answer: String? = null
            while (answer == null) {
                answer = kotlinx.coroutines.withTimeoutOrNull(PTC_ASK_POLL_MS) { deferred.await() }
                if (answer == null && com.mcp.ptc.PtcCancellation.isRequested()) {
                    // 用户点了停止：清掉台账并抛取消，让异常穿透 awaitUserInput → runBlocking →
                    // JsDispatchBridge，程序随之终止，而不是把原始 ask_user JSON 当结果继续跑。
                    //
                    // 用 remove(key, value) 而不是 remove(key)：
                    // 否则可能把**用户刚提交的答案**那条 deferred 从台账里抹掉
                    //（submitUserInputFor 已取出并完成它，这里再删一次就是误删），
                    // 后续同 callId 的提交会找不到台账而静默丢弃。
                    st.pendingUserInput.remove(callId, deferred)
                    throw com.mcp.ptc.PtcCancelledException()
                }
            }
            // 用户点了「取消/关闭」：前端提交的是哨兵值 [ASK_USER_CANCEL_MARKER]，
            // submitUserInputFor 不区分它和真实答案，一律包成 {"user_response":"..."} 回填 deferred。
            // 若原样返回，程序会把这串 JSON 当成「用户的回答」继续往下跑（比如拿它去匹配选项），
            // 明明用户什么都没答。这里识别出来并抛 ToolCallException：tools.ask_user() 变成
            // ToolCallError，程序可以 catch 并据此中止，而不会把哨兵当成答案。
            // 只影响 PTC 子调用路径——直调路径的取消语义由 submitUserInputFor 自行处理。
            if (isAskUserCancel(answer)) {
                st.pendingUserInput.remove(callId, deferred)
                throw com.mcp.toolbox.ToolCallException("ask_user", "用户取消了提问（未作答）")
            }
            answer
        } catch (e: com.mcp.ptc.PtcCancelledException) {
            LogStore.w("ASK_USER", "PTC ask_user 等待被用户停止: $callId")
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // deferred 被 cancel：只可能是「用户点了取消」或「会话被销毁」。两者都表示用户
            // 不想继续——必须抛 ToolCallException 让 tools.ask_user() 变成 ToolCallError、
            // 程序据此终止。绝不能走下面的 catch(Exception) 返回 null：那会让 run_code 拿原始
            // ask_user JSON 当结果继续跑完，最终 ChatBridge Done → 续聊，等于没取消。
            LogStore.w("ASK_USER", "PTC ask_user 等待被取消（deferred.cancel）: $callId")
            throw com.mcp.toolbox.ToolCallException("ask_user", "用户取消了提问（未作答）")
        } catch (e: Exception) {
            // 本 try 块内 `if (isAskUserCancel(answer)) throw ToolCallException(...)` 抛的异常**会**
            // 被这里的 catch(Exception) 接住（throw 在 try 内）——若不重新抛出，取消语义就被吞成
            // null，awaitUserInput 返回 null，调用方拿原始 ask_user JSON 当成功继续跑。
            // 故凡是 ToolCallException 一律原样上抛，让它穿透到 JsDispatchBridge 转成 ToolCallError。
            if (e is com.mcp.toolbox.ToolCallException) throw e
            LogStore.w("ASK_USER", "PTC ask_user 等待异常: $callId ${e.message}")
            null
        } finally {
            com.mcp.ptc.UserInputClock.endWait()
        }
    }

    companion object {

        /**
         * 当前会话 id 的**进程级**读取口（供 [App.onTrimMemory] 这类进程级代码用）。
         *
         * 为什么不能直接读 `ChatBridge.currentSessionId`：那是**实例**字段 ——
         * 聊天页一个 ChatBridge、WebApiServer 又一个，实例级字段在进程级回调里根本够不到。
         * 这条转发读的是「最后被设置过的那一个」，语义上等于「用户此刻摆在最前面的会话」，
         * 正是内存压力让位时该保护的那一个。取不到就返回 null，调用方按「都不保护」处理。
         */
        fun currentSessionIdOrNullForTrim(): String? = trimSessionIdReader?.invoke()

        /** 由实例在 setter 里登记，见 [currentSessionId] 的 setter。 */
        @Volatile
        private var trimSessionIdReader: (() -> String?)? = null
        /**
         * 终态 wire → 卡片上的人话（agent_notice / 任务回执共用）。
         *
         * 抽成常量而不是 when 表达式，是为了能直接给「认不出的状态不许说成已完成」加单测——
         * 这类误报会让人以为后台任务成功，实际它失败了。
         */
        /**
         * 同一条后台回执只落一张卡片（最近 200 条）。
         *
         * ## 现场
         *
         * 用户看到「同一件事回报两遍」。库里也确实有两张内容相同的 agent_notice 卡，
         * 第二张的 id 被 uniqueToolCallId 改成了 -r2。
         *
         * ## 根因：进程里有两个 ChatBridge
         *
         * 聊天页（Tabs）建一个，WebApiServer 也建一个；两者都在 init 里
         * addListener(backgroundNoticeListener / resultInboxListener)，
         * 而 AppSubagentBridge 与 AgentResultInbox 的监听表是**静态**的 ——
         * 一次 publish 会被两个实例各画一张卡。
         *
         * 为什么不在监听层改成单订阅：这两个监听器还要把回执写进**各自实例**的会话态与历史，
         * 单订阅会让只有其中一个实例拿到它（另一个的历史里就永远没有这张卡）。
         * 去重放在「落卡片」这一步：谁先到谁落，后到的直接跳过。
         *
         * 键里带正文摘要：同一个子 Agent 续聊后再次结算时正文不同，
         * 那**是新的一次回报**，必须照常再落一张。
         */
        private val noticeCardSeen = java.util.Collections.newSetFromMap(
            object : java.util.LinkedHashMap<String, Boolean>(64, 0.75f, false) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                    size > 200
            },
        )

        /** 这条回执是否第一次见；false = 已经落过卡片，调用方应直接返回。 */
        private fun firstNoticeCard(key: String): Boolean =
            synchronized(noticeCardSeen) { noticeCardSeen.add(key) }
        internal val STATUS_LABELS: Map<String, String> = mapOf(
            "completed" to "已完成",
            "aborted" to "已中止",
            "error" to "失败",
            "max-tokens" to "超出 token 上限",
            "refusal" to "拒绝执行",
            "queue-timeout" to "排队超时",
            "skipped" to "已跳过",
            // 队友停下来问人：既不是「已完成」也不是「失败」。
            // 漏了这一档的后果是卡片上写「已结束」（走 `?: "已结束"` 兜底），
            // 用户看到的就是「它干完了」—— 而它其实在等一个回答。
            "awaiting-decision" to "等你决定",
        )

        /** 流水详情落盘时单个文本字段的上限（字符）。见 [clipForDisk]。 */
        private const val DISK_TEXT_LIMIT = 256 * 1024

        /**
         * 取某会话的 [SessionState]，**不更新** `lastAccessAt`。
         *
         * 与实例方法 [state] 的区别：那个方法顺手续命（表示「用户正在操作这个会话」），
         * 而 UI 的等待态判定不该有副作用——刷新会话列表会遍历所有条目，若顺手续命，
         * 等于让全部后台会话都「看起来刚被访问过」，[evictIdleStatesIfNeeded] 于是永不淘汰。
         *
         * 供 [RootConfirmGate] 增减等待计数时用（它在工具协程上运行，需要跨实例按 sid 直查）。
         */
        /**
         * 目标工具判定「真人直说」用的会话态读取口（工具层与 ChatBridge 同在 com.mcp 包）。
         * 语义等同 peekState：只读、不更新访问时间；会话不存在返回 null。
         */
        internal fun goalRoundStateOf(sid: String?): SessionState? = peekState(sid)
    
            /**
             * 该会话是否开着「团队」。供 [com.mcp.composition.SessionToolboxes] 与
             * 提示词组包使用（无会话态 = 没开过 = false）。
             *
             * 放在 companion 里而不是实例方法：会话桶的构建不持有 ChatBridge 实例，
             * 而「这一会话开没开团队」必须是**同一个判据**，不能两处各读一份。
             */
            internal fun isTeamMode(sid: String?): Boolean =
                sid != null && SessionStateStore.TeamModeRegistry.get(sid)
        internal fun peekState(sid: String?): SessionState? =
            sid?.let { SessionStateStore.states[it] }

        /**
         * 本轮的目标轮凭据（供目标工具判断 complete/blocked 的授权）。
         *
         * dsh 用「本轮的 goal 消息来源精确匹配当前目标与轮次」来判定；本工程历史里不留
         * source 元数据，改在准入那一刻把 {goalId, revision, round} 记进会话态。
         * 非目标轮返回 null。
         */
        internal fun goalRoundTicketOf(sid: String?): GoalDriver.RoundTicket? {
            val st = peekState(sid) ?: return null
            if (st.roundGoalRound <= 0) return null
            return GoalDriver.RoundTicket(st.roundGoalId, st.roundGoalRevision, st.roundGoalRound)
        }

        /**
         * 该会话是否是子 Agent 会话（对齐 dsh 的 `origin === 'subagent'`）。
         *
         * 目标工具一律拒绝子会话：子 Agent 的“用户消息”其实是父 Agent 派的任务，
         * 拿它当 direct-human 授权就等于让模型自己给自己授权建目标。
         */
        internal fun isSubagentSession(sid: String?): Boolean {
            if (sid.isNullOrEmpty()) return false
            return instances.any { it.sessionSources[sid] is SubagentSessionSource }
        }

        /**
         * 当前前台会话 id（跨实例取最后一个存活桥的）。
         *
         * 供**界面**问「用户正在看哪个会话」：原生面板、切 tab 后的定位等。
         * 不能用 [com.mcp.ptc.currentSessionId]——那是**工具执行期**上下文，
         * 站在面板里既没有工具在跑也没有协程上下文，读到的永远是 null，
         * 于是面板会把明明有子 Agent 的会话显示成空的。
         */
        fun foregroundSessionId(): String? = instances.lastOrNull { it.currentSessionId != null }?.currentSessionId

        /**
         * 给一个子 Agent 分配它在看板上的**临时序号**（负数，永不与正式序号冲突）。
         *
         * 为什么用负数：正式 seq 是要写进流水文件的主键。预览阶段就占用正式序号，
         * 一旦这个子 Agent 因为进程被杀而没结算，序号序列里就留下永久空洞 ——
         * 无害但排查时困惑。负数一眼能看出是临时行，且天然不撞正数。
         */
        fun reserveSubagentSeq(sid: String?): Int {
            if (sid.isNullOrBlank()) return 0
            // 序号本身与实例无关（负号只在内存里临时区分「进行中」的行），
            // 放进程级才能保证两个桥不会各自从 -1 数出同一个号。
            return SessionStateStore.TokenLedger.nextTemporarySeq()
        }

        /**
         * 子 Agent 用量的**实时预览**：每轮 usage 到达时推一次。
         *
         * 为什么需要它：累计只能在条目**结算**时加一次（加两次就重复），而子 Agent
         * 一跑就是几十秒到几分钟。用户盯着「会话累计Token」不动，会以为没在花钱，
         * 直到它结束才突然跳一大截。
         *
         * 这里与主控流式完全同一套机制：占一个临时 seq 推行 status=ing，
         * 结算时用同一个 seq 覆盖成终态（前端按 seq upsert）。
         */
        fun pushSubagentUsageLive(sid: String?, seq: Int, tokens: Long, label: String) {
            if (sid.isNullOrBlank() || seq == 0 || tokens <= 0L) return
            val target = subagentUsageTarget(sid) ?: return
            val bridge = instances.firstOrNull { it.sessionStates.containsKey(target) }
                ?: instances.firstOrNull()
                ?: return
            runCatching { bridge.emitSubagentUsageLive(target, seq, tokens, label) }
        }

        /**
         * 子 Agent 用量记到哪个会话。
         *
         * 团队模式：**统一记到团队根（主控）**，不管这个子 Agent 是主控直接派的还是
         * 队友再往下派的；成本不设上限。非团队模式仍记到它的直接父会话。
         */
        fun subagentUsageTarget(sid: String?): String? {
            val id = sid?.takeIf { it.isNotBlank() } ?: return null
            if (!isTeamMode(id)) return id
            return runCatching { com.mcp.team.TeamRoot.of(id) }.getOrDefault(id)
        }

        /**
         * 把**子 Agent 消耗的 token** 计入某个会话的用量（主会话的「会话累计Token」）。
         *
         * 为什么不给子 Agent 单开一套统计：用户要的就是「这条会话花了多少」。子 Agent 是
         * 主控派出去的活，开销天然属于发起它的会话；单开一套指标既多一个界面，又要用户
         * 自己心算相加。所以这里直接走主控**同一份**数据（TokenLedger 的按会话累计 + 会话流水），
         * 不新建文件、不新建字段。
         *
         * 三个细节：
         *  1. **普通模式也记**。不看团队开关 —— 只要派了子 Agent 就有开销，与是否开团队无关。
         *  2. 不区分子 Agent 的成功失败：跑了就烧了 token，失败的花费一样要算进去。
         *  3. 拿不到实例（页面已销毁）时静默跳过：记账不该把结算路径搞挂。
         *
         * @param sid 父会话 id（子 Agent 的 parentSessionId）。
         * @param tokens 该子 Agent 累计消耗；< 0 表示上游没报，**跳过**（不能记 0 冒充已知）。
         * @param label 子 Agent 的名字，写进流水便于分辨「这笔是谁花的」。
         */
        fun recordSubagentUsage(sid: String?, tokens: Long, label: String, seq: Int = 0) {
            if (sid.isNullOrBlank() || tokens < 0L) return
            val target = subagentUsageTarget(sid) ?: return
            // 挑持有该会话状态的实例；都没有（页面已销毁）就退到任一个还活着的桥。
            val bridge = instances.firstOrNull { it.sessionStates.containsKey(target) }
                ?: instances.firstOrNull()
                ?: return
            // 传回预览时占的临时序号：前端按 seq upsert，同一个 seq 就地覆盖成终态，
            // 不会在看板上留下一条「进行中」残行。
            runCatching { bridge.appendSubagentUsage(target, tokens, label, seq) }
        }
    
        /**
         * 会话累计用量的**只读**快照（供结算通知里报「总共花了多少」）。
         *
         * 返回 null = 没有实例可用，调用方不要编一个 0 出来。
         */
        fun cumulativeUsageOf(sid: String): Long? {
            // 累计已是进程级单一账本，不再依赖「哪个实例持有这个会话」。
            return SessionStateStore.TokenLedger.cumulative(sid)
        }
    

        /**
         * 该会话当前是否正在**等用户做决定**（ask_user 提问或 root 授权）。
         *
         * 供会话列表给「生成中」动画选色：紫色 = 模型在生成，黄色 = 球在用户手里。
         * 放 companion 而非实例方法：会话列表的 SessionAdapter 拿不到某个 ChatBridge 实例
         * （同进程有手机/桌面两个桥），而 [SessionStateStore] 是进程级共享的，按 sid 直查即可。
         *
         * **两种等待都要算**：只查 `pendingUserInput`（ask_user）的话，root 授权等待期间
         * 会话列表就是紫色——用户看到模型「还在生成」，完全不知道球在自己手里。
         */
        internal fun isAwaitingUserInput(sid: String?): Boolean {
            val st = sid?.let { SessionStateStore.states[it] } ?: return false
            if (st.awaitingRootConfirm.get() > 0) return true
            // 台账已换成 ConcurrentHashMap（见 SessionState.pendingUserInput 的注释），
            // isNotEmpty 本身就是线程安全的原子视图，不再需要（也不应该）借 pendingUserInput
            // 自身当锁对象——那会把「用数据集合当锁」的坏味道固定下来。
            return st.pendingUserInput.isNotEmpty()
        }

        /**
         * 是否存在**除 [excludeSid] 之外**的会话正在等用户做决定。
         *
         * 供「导航入口抖动」用（见 NavAttentionShake）：正在显示的那个会话，其弹窗
         * 就在用户眼前，再提示就是打扰；只有看不见的那些才需要把用户引过去。
         *
         * 同样要算两种等待——root 授权在后台会话等待时，用户在别的会话，
         * 导航入口必须抖，否则那条 root 命令会一直挂着没人管。
         */
        internal fun hasAwaitingUserInputExcept(excludeSid: String?): Boolean =
            SessionStateStore.states.any { (sid, st) ->
                if (sid == excludeSid) return@any false
                if (st.awaitingRootConfirm.get() > 0) return@any true
                st.pendingUserInput.isNotEmpty()
            }

        private const val MAX_OP_HISTORY = 6

        /** 有副作用的工具白名单前缀：只有这些的「成功」才值得占一行操作记录。 */
        private val WRITE_OP_PREFIXES = listOf(
            "write_file", "edit_file", "multi_edit", "append_file", "delete_file", "move_file",
            "run_bash", "execute", "mkdir", "todo_write", "add_todo", "update_todo", "delete_todo",
        )
        private const val MAX_SESSION_STATES = 16

        /** 「缓存写入下界」开关的偏好键（默认开，见 [cacheWriteGapMs]）。 */
        const val PREF_CACHE_WRITE_GAP = "cache_write_gap_enabled"

        /**
         * PTC ask_user 等待的轮询时间片（毫秒）。
         *
         * 等待期间必须周期性醒来检查 PtcCancellation，否则「停止」对卡在提问上的 run_code 无效。
         * 取值与 [com.mcp.ptc.USER_WAIT_POLL_MS] 同量级：足够及时，又不会把等待变成忙轮询。
         */
        private const val PTC_ASK_POLL_MS = 200L

        /**
         * 前端「取消/关闭提问」提交的哨兵值（见 chat.html 的 closeAskUserAsCancel）。
         * 它不是用户的答案，必须与真实回答区分开。
         */
        private const val ASK_USER_CANCEL_MARKER = "__cancel__"

        /**
         * 前端「关闭提问弹窗」（用户没作答就提交）提交的哨兵值（见 chat.html 的 closeAskUserAsCancel）。
         *
         * 与 [ASK_USER_CANCEL_MARKER] 的语义**完全不同**：
         *  - cancel：用户中止整个会话 → 停止；
         *  - closed：用户只是关掉了提问框，会话继续 → 回传「用户关闭了提问」让模型自行处理。
         */
        private const val ASK_USER_CLOSED_MARKER = "__closed__"

        /**
         * 判断 submitUserInputFor 回填的内容是不是「用户取消」。
         *
         * 必须先把**协议包装**剥掉再解析：deferred 拿到的是 submitUserInputFor 写入的
         * `buildToolResult(...)` 产物，LINE 档工具结果回执形如
         *   tool_result: <id>
         *   {"user_response":"__cancel__"}
         * 直接 JSONObject 解析整串必然抛异常，会被下面的 getOrDefault(false) 吞成「不是取消」——
         * 取消识别静默失效。所以先按会话协议提取 content，再解析；提取失败时退回裸串解析
         * （PTC 路径在部分后端下确实直接给裸 JSON）。
         *
         * 两条兜底都失败时保守地当作「不是取消」：宁可把异常内容透传给程序，
         * 也不要误判成取消而把一次真实的作答丢掉。
         */
        private fun isAskUserCancel(answer: String): Boolean =
            matchesAskMarker(answer, ASK_USER_CANCEL_MARKER)

        /** 判断是不是「用户关闭了提问弹窗」（会话继续）。语义与 [isAskUserCancel] 不同。 */
        private fun isAskUserClosed(answer: String): Boolean =
            matchesAskMarker(answer, ASK_USER_CLOSED_MARKER)

        /** [isAskUserCancel] / [isAskUserClosed] 的公共实现：剥协议包装后比对 user_response。 */
        private fun matchesAskMarker(answer: String, marker: String): Boolean {
            // 形态一：前端直传的**裸哨兵串**（submitUserInputFor 收到的就是它）。
            // 早期实现只认 JSON 形态，导致 submitUserInputFor 里的取消分支从不命中——
            // 取消被当成普通回答回填，工具照常成功、会话照常续聊（实测病征）。
            if (answer.trim() == marker) return true
            // 形态二：已被包成 {"user_response":"..."}（PTC 路径 deferred 拿到的是这个）。
            val candidates = listOf(
                runCatching { com.mcp.toolbox.ToolMessages.extractContent(answer) }.getOrDefault(""),
                answer
            )
            return candidates.any { raw ->
                runCatching {
                    org.json.JSONObject(raw.trim()).optString("user_response") == marker
                }.getOrDefault(false)
            }
        }

        /** 溢出恢复时激进保留的最近消息条数（不含 system）。 */
        private const val OVERFLOW_RETAIN_MESSAGES = 4

        /** 进程内所有存活 ChatBridge 实例（手机聊天页桥 + WebApiServer 桌面桥，最多 2 个）。 */
        private val instances = java.util.concurrent.CopyOnWriteArrayList<ChatBridge>()

        /** 唤醒订阅是否已安装（全进程只装一份，见 [ensureAutoWakeSubscribed]）。 */
        @Volatile
        private var AUTO_WAKE_SUBSCRIBED = false

        /** 安装订阅时的互斥。 */
        private val AUTO_WAKE_LOCK = Any()

        /**
         * 让**所有**存活实例重读 Agent 设置（设置页改完 / 导入配置 / 重置后调用）。
         *
         * 为什么必须有这个入口：`AgentOrchestrator` 是长生命周期对象，`refreshSettings()`
         * 此前只在 `ChatBridge.init` 与 `delegate()` 前被调用 —— 设置页写入 SharedPreferences
         * 之后没有任何人通知它重读，于是「值已落盘、但 maxRounds 仍是构造时的旧值」，
         * 表现为「最大续聊轮数改了不生效 / 看着像没持久化」。
         *
         * 遍历所有实例而不是只取一个：手机聊天页桥与 WebApiServer 桌面桥各有自己的
         * orchestrator，只刷其中一个会让另一条路径继续用旧值。
         */
        fun reloadAgentSettingsEverywhere() {
            for (bridge in instances) {
                runCatching { bridge.applyAgentSettings() }
                    .onFailure { LogStore.w("AGENT", "重载 Agent 设置失败：" + it.message) }
            }
        }

        /** 进程级流事件订阅者（多端同步，见 [StreamListener]）。 */
        private val streamListeners = java.util.concurrent.CopyOnWriteArrayList<StreamListener>()

        internal fun addStreamListener(l: StreamListener) {
            streamListeners.add(l)
        }

        internal fun removeStreamListener(l: StreamListener) {
            streamListeners.remove(l)
        }

        /** 广播一条流事件给进程内所有订阅者；单个订阅者抛错不影响其它订阅者与调用方。 */
        internal fun publishStreamEvent(origin: Any?, sid: String?, event: String, data: String) {
            for (l in streamListeners) runCatching { l.onStreamEvent(origin, sid, event, data) }
        }

        /**
         * 设置页切换 / 编辑 / 删除 OpenAI 配置档案后调用：让所有存活实例立即重推 tokenConfig，
         * 手机页与桌面 Web 的 Token 看板（总窗口/模型/压缩阈值）随当前 active profile 即时刷新，
         * 无需等下一次会话打开或下一轮请求完成。
         */
        fun notifyProfileConfigChanged() {
            for (b in instances) {
                runCatching { if (b.currentSessionId != null) b.pushTokenConfig() }
            }
        }

        /**
         * 待办清单变化（模型工具写入 / 待办页手动勾选）后调用：让各实例的前台页面刷新任务面板。
         *
         * 不按会话过滤：TodoStore 的主清单是全局一份（现有工具都不带 sessionId），
         * 每个实例只要把自己的前台页刷新一次就够；后台页切回时 onHistory 会再刷。
         * 从 IO 线程调用是安全的：pushToWebView 内部会把 evaluateJavascript 投回 UI 线程。
         */
        fun notifyTodosChanged() {
            for (b in instances) {
                runCatching { b.emitStream(null, "todos_changed", JSONObject()) }
                    .onFailure { LogStore.w("TODO", "推送任务面板刷新失败：" + it.message) }
            }
        }

        /**
         * 目标状态变化（模型目标工具写入 / `/goal` 指令 / 自动暂停或阻塞）后调用：
         * 让各实例的前台页面立刻重画目标条。
         *
         * 此前前端只在 `onHistory`、`round_start` 与终态事件里刷新目标条：模型用
         * `create_goal` 建完目标后若终态 `done` 投递失败（WebView 未挂载/被标脏），
         * 页面就一直不显示目标，直到冷重启重载历史才出现。待办已有同类事件，目标此前缺这条。
         * 不按会话过滤：每个实例只刷自己的前台页，读的是该页绑定的会话；后台页切回时
         * `onHistory` 会再刷。从 IO 线程调用安全：pushToWebView 内部投回 UI 线程。
         */
        fun notifyGoalChanged() {
            for (b in instances) {
                runCatching { b.emitStream(null, "goal_changed", JSONObject()) }
                    .onFailure { LogStore.w("GOAL", "推送目标条刷新失败：" + it.message) }
            }
        }

        /**
         * 工具拓扑变更（远程 MCP 服务增删 / 工具集变化）时调用：
         * 把所有存活实例的**全部**会话标记为「提示词需重注入」。
         *
         * 不直接清 sessionHistoryLoaded 是有意为之：那个标记还管着历史加载状态，
         * 清掉会连带触发 OpenAI 路径重新 seed 历史，副作用过大。用独立脏标记
         * 只影响 DeepSeek 的工具清单注入。
         */
        fun notifyToolTopologyChanged() {
            for (b in instances) {
                runCatching { b.markAllSessionsToolTopologyDirty() }
            }
        }

        /**
         * 插件**界面入口**的显隐变了：让所有聊天页重拉一次禁用集合。
         *
         * 为什么必须广播：聊天页与「插件界面」页加载的是同一份垫片源码，但各自有独立的
         * JS 堆与 DshUiHost 实例。在插件页勾掉一个入口之后，聊天页那份集合还是旧的 ——
         * 表现为「关了浮窗，回聊天页它还在」，只有切走再回来才恢复。
         *
         * 与 [notifyToolTopologyChanged] 同一范式：静态入口 + 遍历存活实例，
         * 因为调用方是页面桥（没有会话上下文，拿不到某个具体实例）。
         */
        fun notifyPluginSlotVisibility() {
            for (b in instances) {
                runCatching { b.emit("pluginSlotVisibility", JSONObject()) }
            }
        }

        /**
         * 插件**被启用 / 禁用 / 卸载 / 重扫**了：让所有聊天页把已经跑起来的插件前端卸掉重建。
         *
         * 与 [notifyPluginSlotVisibility] 的区别：那条只管「某个入口显隐变了」，
         * 处理的是**还在的插件**里某一行该不该显示；这条管的是**插件整个没了**。
         *
         * 为什么必须另开一条：插件前端一旦 eval 进 WebView 就常驻 —— 它注册的槽位、
         * 挂上的 style、起的定时器、画出来的浮窗都不受宿主控制。禁用插件时宿主只撤了
         * 自己那一半（工具注销 / 面板移除 / 进程停掉），WebView 里那一半没人动，
         * 于是「插件都关了，浮窗还在」。前端收到这条事件后对已消失的插件调
         * DshUiHost.unload(id) 才算真正卸载。
         */
        fun notifyPluginTopologyChanged() {
            for (b in instances) {
                runCatching { b.emit("pluginTopologyChanged", JSONObject()) }
            }
        }

        /**
         * 切换 / 编辑 / 删除 / 重置人设档案，或导入配置后调用：让所有会话按新人设重建
         * system，使切档即时生效。
         *
         * 为什么只改运行时快照不够：system 是**会话首轮一次性产物**，三条请求构造路径
         * 各有各的「首轮」判据，已建立的会话不会自动重灌：
         *  - DeepSeek 逆向：sendMessage 的 shouldInject 只在首条 / 工具拓扑变更时成立；
         *  - OpenAI / LiteRT / MNN：首条 system 存在 openAIMessages 缓冲里，
         *    ensureOpenAIContextSeeded / openAIRequest 只在缓冲为空时重建；
         *  - Web 自动化：站点请求的首轮判定是 st.history.none { !it.isUser }，
         *    纯看本地历史，与任何内存标记都无关。
         *
         * 因此这里同时做两件事，且**不依赖 instances**：
         *  1. 直接遍历进程级 SessionStateStore.states 打标记（设置页与聊天页可能不同时
         *     存活，只遍历存活实例会整个落空，表现为「切了人设完全没反应」）；
         *  2. 对存活实例立即重建无状态缓冲，不等下一轮请求的惰性判据。
         *
         * 各路径消费哪个标记：DeepSeek 用 forceSystemReinject（通用注入段末尾清零）；
         * Web 用 personaDirty（只在 webAutoSiteRequest 消费，避开通用段清零）；
         * 无状态后端既立即重建、又把 sessionHistoryLoaded 置空作兜底。
         */
        fun notifyPersonaChanged() {
            val states = SessionStateStore.states
            for ((_, st) in states) {
                st.forceSystemReinject = true
                st.sessionHistoryLoaded = null
                st.personaDirty = true
            }
            // 真机可核对：会话数 / 存活实例数 / 五段长度。若长度全 0，说明没查到激活档案，
            // 问题在取档案而不是组包；若会话数为 0，说明标记无处可打。
            LogStore.i(
                "PERSONA",
                "人设已切换：标记 ${states.size} 个会话重注入, 实例=${instances.size}, " +
                    "system=${PresetPromptOverride.customSystemPrompt?.length ?: 0}, " +
                    "agentMd=${PresetPromptOverride.customAgentMd?.length ?: 0}, " +
                    "callStyle=${PresetPromptOverride.customCallStyle?.length ?: 0}, " +
                    "toolList=${PresetPromptOverride.customToolList?.length ?: 0}, " +
                    "toolParser=${PresetPromptOverride.customToolParser?.length ?: 0}",
            )
            for (b in instances) {
                runCatching { b.reseedAllSessions() }
                    .onFailure { LogStore.w("PERSONA", "重建无状态缓冲失败：" + it.message) }
            }
        }

        /**
         * 用户在设置页显式切换工具调用协议风格（LINE/XML）后调用。
         *
         * 已建立的会话在首次解析协议风格后会与全局值**解耦**（见 protocolStyleFor），
         * 以免切会话时被别的会话的全局写入翻转。但用户主动改全局偏好时，语义上应当
         * 对所有会话生效（含正在跑的），故在此强制把新风格广播到各会话缓存。
         */
        fun notifyProtocolStyleChanged() {
            for (b in instances) {
                runCatching { b.refreshProtocolStyleForAllSessions() }
            }
        }

        /**
         * 设置页改了「提示词组成」（开关 / 文本）后调用。
         *
         * 提示词只在首条消息或工具拓扑变更时注入，已建立的会话不会自动重算；
         * 复用 [markAllSessionsToolTopologyDirty] 把它们标记为待重注入，
         * 下一轮消息就会带上新的分块结果，无需重启 App 或新建会话。
         */
        fun notifyPromptBlocksChanged() {
            for (b in instances) {
                runCatching { b.markAllSessionsToolTopologyDirty() }
            }
        }
    }

    /** 这条操作记录是否值得进提示词。
     *
     * 只留**真正发生了什么**的：失败（模型必须知道，否则会重试同一个坑）、改动了文件的、
     * 以及用户明确要求记住的。纯「run_code → ✓ 成功」这种一行既没信息量、又每轮都在变，
     * 却会把易变段整段内容推入缓存失效 —— 它刚好破坏了易变段存在的意义。
     */
    private fun isOperationWorthRecording(summary: String): Boolean = when {
        summary.contains("✗") -> true
        summary.contains("⚠") -> true
        WRITE_OP_PREFIXES.any { summary.startsWith(it) } -> true
        else -> false
    }

    /** 记录一条操作到该会话的历史缓冲区（超出上限自动淘汰最旧的）。 */
    private fun recordOperation(sid: String?, summary: String) {
        if (!isOperationWorthRecording(summary)) return
        val st = state(sid) ?: return
        synchronized(st.operationHistory) {
            if (st.operationHistory.size >= MAX_OP_HISTORY) {
                st.operationHistory.removeFirst()
            }
            st.operationHistory.addLast(summary)
        }
    }

    /** 格式化该会话操作历史为 Markdown 摘要，供注入 system prompt。 */
    private fun formatOperationHistory(sid: String?): String {
        val st = state(sid) ?: return ""
        synchronized(st.operationHistory) {
            if (st.operationHistory.isEmpty()) return ""
            return st.operationHistory.joinToString("\n") { "  - $it" }
        }
    }

    // ── 上下文压缩（Context Compaction）──────────────────────────────────────
    // 策略对齐 deepseek-harness dsh-compaction-basic：
    //   压力阈值 = contextWindow × thresholdRatio（模型感知）；
    //   保留 = contextWindow × retainRatio（token 预算）+ 条数地板；
    //   切点满足 tool-pairing 平衡（不切断 assistant(tool_calls)/tool 结果对）；
    //   摘要必须收缩（收敛验证），替换而非追加；溢出时走溢出恢复路径。

    /** 上下文压缩策略（纯策略，无 Android 依赖，可单元测试）。 */
    private val contextCompactor = ContextCompactor()

    /**
     * 压缩事务（锁 + 异步摘要期间的稳定性复检 + replace 提交）。
     *
     * 必须先有事务层再接线：摘要是异步 LLM 调用（秒级），期间 [SessionState.openAIMessages]
     * 可能增长（用户新消息 / 工具结果 / 子 agent 追加）。若沿用「摘要前快照」直接 clear+addAll，
     * 期间新增的消息会被整段抹掉。事务负责回到最新列表、校验范围未变、并取当前尾部提交。
     */
    private val compactionTransaction = CompactionTransaction(contextCompactor)

    /** 工具定义 token 估算（复用 ContextCompactor，计入压缩压力判断）。 */
    private fun estimateToolsTokens(tools: List<ToolDef>?): Int = contextCompactor.estimateToolsTokens(tools)

    /**
     * 子 Agent 完成后自动发起一轮生成。
     *
     * 流程与三条安全约束：
     *  1. **只在空闲时发起**：正在生成/正在重新生成时直接放弃——那一轮的收尾会把结果带进上下文，
     *     再插一轮只会重复。`sendMessageFor` 自身也会用 claimSend 兜一道。
     *  2. **不伪造用户消息**：`[AUTO_WAKE_PREFIX]` 明确标注这是运行时自述；界面据此标注「自动」，
     *     模型据此知道这不是用户的新指令。
     *  3. **会话状态为空时放弃**：后台委派可能发生在没有前台会话的场景（渠道/自动任务），
     *     那种情况下没有「主控 LLM」可以唤醒。
     *  4. **忙碌改为延后而非丢弃**：任务完成时刻与本轮生成无关，撞上「正在生成」是常态；
     *     早先直接 return 等于把这些通知永久吞掉。现在入队，收尾后由
      * 4. **忙时不再排队动作**：通知本体已进入 durable inbox，在当前轮下一次 claim 时入请求。
     *
     * @param body 子 Agent 的结果摘要（会被收件箱在下一轮 drain 时一并注入易变段）。
     */
    private fun onAgentAutoWake(sessionId: String, body: String) {
        // 用 stateFor 而不是 state：唤醒的语义就是「开一轮新对话」，
        // 而会话态是内存的 —— 进程重启后磁盘上还有调度台会话，内存里却没有它。
        // 原来这里 state() 拿不到就 return，于是「重开 App 后自动接着干」永远不成立：
        // 心跳扫到了、requestWake 也发了，桥这里静默跳过，用户看到的是一条待办永远挂着。
        // 历史不在这里补：发送链路自己有惰性补齐（ensureDeepSeekAnchor /
        // 入口守卫：子会话**不自己开轮**。
        //
        // 团队 = 根会话 + 它的所有子孙（TeamRoot.of）。子孙被叫醒「接着干」时，
        // 拿到的是一张 ChatBridge 常规聊天轮的票（历史走 LocalStore、预设取当前预设），
        // 而子 Agent 的执行语义完全不同（它有自己的会话日志与轮次边界），
        // 开起来就是「子 Agent 被当成主会话」，两套历史互相污染。
        //
        // 回执不能就地丢弃：孙 Agent 的结算投递目标就是它的父（可能是一个子会话），
        // 丢掉等于「派出去有回执、上级永远收不到」。所以转投这棵树的根会话，
        // 那才是用户看得见、能接话的那一条。
        if (isSubagentSession(sessionId)) {
            val root = runCatching { com.mcp.team.TeamRoot.of(sessionId) }.getOrDefault(sessionId)
            if (root.isBlank() || root == sessionId) {
                LogStore.w("AGENT", "子会话唤醒被拒（找不到团队根）session=" + sessionId)
                return
            }
            LogStore.i("AGENT", "子会话唤醒转投团队根 session=" + sessionId + " root=" + root)
            onAgentAutoWake(root, body)
            return
        }

        // ensureOpenAIContextSeeded），唤醒只负责把这一轮开起来。
        val st = stateFor(sessionId)
        //
        // ⚠️ 闸门占位必须**在第一行就做**，且必须先于所有早退分支。
        // 早先 compareAndSet 排在「忙不忙」判断之后：两个回执几乎同时唤醒时，
        // 两条都读到 isBusy=false、都往下走、都通过了后面的 CAS —— 谁先谁后不好说，
        // 但拿到闸门的那条开轮，另一条被 CAS 拒掉后静默返回，回执就此无人接话。
        // 现在的顺序：先抢闸门（CAS 失败 = 已有唤醒在跑，让它去处理），再做其它判断。
        // 抢到之后的所有早退路径都必须把闸门还回去（见下面各分支）。
        if (!st.autoWakeInFlight.compareAndSet(false, true)) {
            // 同一会话同时只允许一轮唤醒在跑：两个子 Agent / 两个后台任务几乎同时结算时，
            // 第二次唤醒会开出第二条几乎相同的回复（真实记录里就是这么重复的）。
            // 回执仍在 durable inbox，本轮收尾的补唤醒会兜住，不会丢。
            LogStore.i("AGENT", "已有一轮唤醒在跑，本次跳过 session=$sessionId")
            return
        }
        // ⚠️ 唤醒的前提是「回执已经在模型看得到的地方」。回执的落点是 inboxNextStep，
        // 而它只有在**又一次拼请求**时才会被 claimSteeringInto 领走。
        // 早先这里不看队列直接开一轮：任务恰好在两条工具调用之间结算时，那一轮请求是
        // 上一轮就已拼好的快照（不含刚到的回执），模型[被告知去读回执，回执却不在请求里]——
        // 用户看到的就是：界面上明明有一张[任务回报 · 失败]的卡片，回复里只字未提。
        // 这里明确记一笔，便于事后对账（唤醒到底带没带上正文）。
        if (st.inboxNextStep.isEmpty()) {
            LogStore.d("AGENT", "自动续跑唤醒：本轮无待投递回执 sid=" + sessionId)
        } else {
            LogStore.i("AGENT", "自动续跑唤醒：待投递回执 " + st.inboxNextStep.size + " 条 sid=" + sessionId)
        }
        if (st.isBusy || st.isRegenerating || st.isStopping) {
            // 阶段 B/C：通知本体已在 durable inbox（inboxNextStep）。
            // 忙时不抢发送权，也不再重复存唤醒 action；当前轮下一次 claim 会带上它。
            //
            // ⚠️ 闸门已经在上面抢到了，这里必须还回去 —— 否则这个会话的 autoWakeInFlight
            // 永远停在 true，之后每次回执唤醒都在 CAS 那一行被静默拒绝，
            // 现场就是「卡片照常出现、模型再也不接话」。
            // 回执仍在 durable inbox，本轮收尾的补唤醒会接上，不会丢。
            st.autoWakeInFlight.set(false)
            LogStore.d("AGENT", "自动续跑跳过（会话忙，通知已在 inbox）sid=$sessionId")
            return
        }
        // 阶段 C：通知已经是 durable inbox 消息，不再靠 peek 猜测它“在上文/下方哪一段”。
        // 唤醒体原本只带摘要、正文归 inbox 那条——**前提是那一轮请求里确实有它**。
        // 实测不然：任务恰好在两条工具调用之间结算时，唤醒开出的那一轮沿用的是上一轮已拼好的
        // 请求快照，inbox 里的回执要等到**再下一次**拼请求才被领走。模型于是「被告知去读回执、
        // 回执却不在请求里」，只会复述上一轮的内容——用户看到的就是界面上有「任务回报 · 失败」
        // 的卡片、回复里只字未提。
        // 兜底补投：如果这条回执此刻已从 durable inbox 被领走（或压根没进去），
        // 就把正文直接拼进唤醒提示词。
        //
        // 调度台自检（RouterPulse）走的是同一条唤醒通路，但正文性质完全不同：
        // 它不是「某个任务交回了」，而是「该看看待办了」。
        // 不在这里分流的话，下面那段「回执已发给你，据此推进」会被原样套上去 ——
        // 模型于是去找一个根本不存在的回执，然后复述上一轮。
        // 两条「程序自己发起」的通路共用同一个分流：调度台自检、文件变动监视。
        // 它们的正文都是完整指令，不能按下面的「回执」口径改写。
        val isProgrammatic = body.startsWith(com.mcp.RouterPulse.PULSE_PREFIX) ||
            body.startsWith(com.mcp.CodeWatch.PREFIX)
        if (isProgrammatic) {
            // 自检正文本身就是完整指令（含待办清单与边界条件），原样下发，一个字都不改写。
            // 闸门在上游已持（本函数入口的 CAS），这里不再重复抢 —— 重复抢必然失败，
            // 因为持有者就是自己，结果会把每一次自检都判成「已有一轮在跑」直接跳过。
            // 注意顺序：先落卡片，再叫醒，理由与 AppSubagentBridge.publish 完全同款。
            //
            // 早先这条通路上根本没有卡片：团队心跳 / 文件监视醒来的那一轮，界面上只留下
            // 一条正文是「这是团队的定时自检（不是用户发来的消息）……」的用户消息。
            // 前端此前认不出这个前缀，把它画成右侧用户气泡；认出来之后气泡被隐藏，
            // 那就变成什么都没有：会话自己冒出几段回复，没有任何解释。卡片补的就是这个解释位。
            //
            // 先落卡再叫醒：requestWake 是异步的，可能在这一行之后就抢到发送权先跑，
            // 而那一轮拼请求读的是当时的历史。卡片没写进去，模型就只看到一段指令，
            // 看不到这一轮是第几次自检、因为什么被叫醒。
            runCatching {
                onBackgroundNoticeCard(
                    sessionId,
                    com.mcp.agent.subagent.AgentNoticeInfo(
                        originId = "router-" + System.currentTimeMillis() / 60_000L,
                        label = if (isWatchBody(body)) "文件变动" else "定时自检",
                        status = "completed",
                        kind = if (isWatchBody(body)) "watch" else "router",
                        summary = body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty(),
                    ),
                    body,
                    // 不记「待跟进回执」：补唤醒的措辞是给回执用的，套到自检轮上会说错话。
                    markNotice = false,
                )
            }.onFailure {
                // 卡片是给人看的，落不下来不能连累唤醒：那一轮该开还得开。
                LogStore.w("ROUTER", "自检卡片落历史失败（已忽略）: " + it.message)
            }
            LogStore.i("ROUTER", "调度台自检开轮 session=" + sessionId)
            sendMessageFor(sessionId, body, thinking = st.lastThinkingEnabled, search = false, autoWake = true)
            return
        }
        // ⚠️ 旁路队列与 durable inbox 的关系（一条回执只能被消费一次）：
        //
        // 回执的**权威入口**是 durable inbox（inboxNextStep）：它会被 claimSteeringInto
        // 落成一条历史消息，模型那一轮请求里看得到，界面也有卡片。旁路队列
        // （AgentResultInbox）只服务于「权威入口没走通」的兜底：唤醒时把正文直接内联进提示词。
        //
        // 两者的分界就在**内联还是引用**：
        //  - 内联：正文已经进了模型可见的那条消息 → 旁路那条必须摘掉，否则下一次 drain 会再注入一遍，
        //    模型对同一件事回答两次（真实记录里就是这个重复）。
        //  - 引用（"已作为上一条消息发给你"）：正文只在旁路队列里 → 绝不能摘，摘了模型就去
        //    找一条根本不存在的消息，然后复述上一轮。
        // 早先这里只 peek 不摘，内联分支于是天然重复；现在按分支决定，一对一。
        val anchor = originIdOf(body)
        val listed = com.mcp.agent.AgentResultInbox.peek(sessionId)
        // 无锚（补唤醒 / 程序化唤醒）时**不给** receipt：用空串去 contains 会命中队列里
        // 第一条无关回执，把它错当成「本次的回执」内联进来，模型就会答错事。
        val receipt = if (anchor.isBlank()) null else listed.firstOrNull { it.contains(anchor) }
        val prompt = if (anchor.isBlank()) {
            // 没有可引用的回执：正文要么已作为卡片落进历史，要么压根没有新内容。
            // 措辞不能写「已作为上一条消息」—— 那句在补唤醒场景里是假话，模型会去找、
            // 找不到就复述上一轮（真实现场：卡片在、回复只字未提）。
            com.mcp.agent.AgentAutoWake.AUTO_WAKE_PREFIX +
                " 上一条后台通知已落进本会话历史，请查看该条通知并据此推进原任务：" +
                "能接着做就直接做，做完了用一句话向用户汇报结论。" +
                "若结果不足以推进，说明还缺什么、需要用户做什么即可。" +
                if (body.isBlank()) "" else "\n\n" + body
        } else if (receipt.isNullOrBlank()) {
            com.mcp.agent.AgentAutoWake.AUTO_WAKE_PREFIX +
                " 后台回执已作为上一条会话消息发给你。请据此继续推进原任务：" +
                "能接着做就直接做，做完了用一句话向用户汇报结论。" +
                "若结果不足以推进，说明还缺什么、需要用户做什么即可。"
        } else {
            // 正文就在下面：不要再让模型「去找上一条」——它找不到就会复述上一轮的内容。
            com.mcp.agent.AgentAutoWake.AUTO_WAKE_PREFIX +
                " 回执可能还没有对应的会话消息，正文全文如下，请直接据此推进原任务：" +
                "能接着做就直接做，做完了用一句话向用户汇报结论；" +
                "若结果不足以推进，说明还缺什么、需要用户做什么即可。\n\n" + receipt
        }
        // 同一会话同时只允许一轮唤醒在跑 —— 闸门已在入口抢到（那里 CAS 失败即返回）。
        if (!receipt.isNullOrBlank()) {
            // 正文已经内联进这一轮的提示词：旁路那条到此为止，避免之后再被注入一次。
            // 只摘命中这一条，同会话排队的其它回执保持原样。
            com.mcp.agent.AgentResultInbox.discard(sessionId, receipt)
        }
        LogStore.i("AGENT", "后台结算触发自动续跑 sid=$sessionId 内联回执=" + !receipt.isNullOrBlank())
        sendMessageFor(sessionId, prompt, thinking = st.lastThinkingEnabled, search = false, autoWake = true)
    }

    /** 唤醒没开成轮时，隔多久再试一次。够短（界面不显得卡住）又够长（让当前轮收尾完）。 */
    private val WAKE_RETRY_DELAY_MS = 2_000L

    /** 单条唤醒最多延后重试几次。上限必须有：会话一直忙时无上限重试就是自激。 */
    private val MAX_WAKE_RETRIES = 3

    /**
     * 一次唤醒**没开成轮**时的延后重试。
     *
     * 为什么必须有它：唤醒是「抢发送权 → 发请求」两步，而抢到不等于发得出去。
     * 早先这一步失败只留一行日志就返回，于是回执卡片躺在会话里、模型从没被告知——
     * 现场表现就是「任务结束了、有卡片，按钮一直停在停止、没有回复」。
     *
     * 重试本身也走同一条 requestWake 通路（不另开一条发请求的旁路），
     * 忙的时候它自己会跳过、由本轮收尾的补唤醒兜住；这里只负责「再叫一次」。
     */
    private fun scheduleWakeRetry(sid: String?) {
        val s = sid?.takeIf { it.isNotBlank() } ?: return
        val st = state(s) ?: return
        // 没有待跟进的东西就不必重试：否则一次误调度会变成一条空转的唤醒轮。
        if (st.inboxNextStep.isEmpty() && !st.hasUnhandledNotice) {
            LogStore.d("AGENT", "唤醒未开成轮，且无待跟进内容，不重试 session=$s")
            return
        }
        if (st.wakeRetryAttempts >= MAX_WAKE_RETRIES) {
            LogStore.w("AGENT", "唤醒重试已达上限，回执留在队列等下一次提问 session=$s")
            return
        }
        st.wakeRetryAttempts++
        val attempt = st.wakeRetryAttempts
        LogStore.i("AGENT", "唤醒没能开轮，" + WAKE_RETRY_DELAY_MS + "ms 后重试（第 " + attempt + " 次）session=$s")
        scope.launch {
            delay(WAKE_RETRY_DELAY_MS)
            // 期间可能有别的通路把它接走了（收尾补唤醒 / 用户自己开口），队列空了就别空转。
            val live = state(s) ?: return@launch
            if (live.inboxNextStep.isEmpty() && !live.hasUnhandledNotice) return@launch
            com.mcp.agent.AgentAutoWake.requestWake(s, "")
        }
    }

    /**
     * 从唤醒体里取出回执的匹配锚（任务 id / 子 Agent 序号）。
     *
     * 唤醒体本身就是回执正文，首行形如「### 任务回报 <label> — <status>」，
     * 而旁路队列里的同一行必然包含它，用它做唯一匹配。
     * 取不到就返回空串——此时 take 恒为 null，唤醒退化成「不内联正文」的老行为。
     */
    private fun originIdOf(body: String): String {
        // 补唤醒（requestWake(sid, "")）与各种程序化唤醒体根本没有「### 标题 — 状态」这一行，
        // 早先一律返回空串 → 下游 receipt 恒为 null → 永远走「回执已作为上一条消息发给你」
        // 那条分支，而那条消息**根本不存在**时模型只能复述上一轮。
        // 空锚必须原样返回空串，由调用方按「无锚」处理（见 onAgentAutoWake 的三分支）。
        if (body.isBlank()) return ""
        val head = body.lineSequence().firstOrNull { it.startsWith("### ") } ?: return ""
        val dash = head.indexOf(" — ")
        if (dash <= 0) return ""
        return head.substring(0, dash).substringAfterLast(" ").trim()
    }

    /**
     * 这条程序化唤醒正文是不是「文件变动」（而不是团队定时自检）。
     *
     * 只用来决定卡片的 kind 与标题措辞，判据与上游分流用同一份常量，
     * 不另写一份前缀判断（两处各写一份，改一处忘一处就会把两种卡片画成同一种）。
     */
    private fun isWatchBody(body: String): Boolean =
        body.startsWith(com.mcp.CodeWatch.PREFIX)

    /**
     * 后台回执落成一张可见卡片（与旧路径的 agent_notice 卡片同形）。
     *
     * 三个动作缺一不可：进历史（可回看）、落盘（跨进程）、推前端事件（立刻可见）。
     * 只做其中一两样，用户就会遇到「模型说了有结果、界面却空空如也」。
     */
    private fun onBackgroundNoticeCard(
        sessionId: String,
        info: com.mcp.agent.subagent.AgentNoticeInfo,
        text: String,
        /** 是否记成「有回执待跟进」，判据见下方 markNoticeArrived 处的说明。 */
        markNotice: Boolean = true,
    ) {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return
        // 同一条回执只落一张卡：进程里有两个 ChatBridge（聊天页 + WebApiServer），
        // 静态监听表会让它们各画一张（见 firstNoticeCard 的注释）。
        if (!firstNoticeCard("bg|" + sid + "|" + info.kind + "|" + info.originId + "|" +
                info.status + "|" + text.hashCode())) return
        // 必须 stateFor 而不是 state：会话态是有界淘汰的（MAX_SESSION_STATES=16），
        // 而后台任务结束的时刻与「用户此刻在哪个会话」毫无关系 —— 完全可能那个会话态
        // 早被淘汰了。state() 拿不到就 return，回执于是**静默不落盘**：
        // 界面上没卡片、历史里没记录，而唤醒指令早就发出去了。
        // 这正是「实际已落盘却没有通知」的另一半原因（另一半在前端判空）。
        // stateFor 会新建会话态；历史本就落盘，这里不额外补，与 onAgentAutoWake 的口径一致。
        val st = stateFor(sid)
        val noticeId = LocalMessageTree.uniqueToolCallId(st.history, "agent-notice-" + info.kind + "-" + info.originId)
        val body = text.trim().let { s ->
            if (s.length <= 2000) s else s.take(2000) + "\n…[已截断，完整结果用 agent_status 查]"
        }
        val title = info.label.ifBlank { info.originId }
        // 卡片标题：任务和子 Agent 措辞必须分开。
        // 早先一律写「子 Agent · xxx」，于是 bash 任务的回执也顶着「子 Agent」的头衔——
        // 模型据此去查 agent_status，用户也以为那是个子 Agent。
        // 分隔符用空格而不是「·」：一行里两个「·」看着像噪音，任务名本身已足够长。
        // 判据是「是不是子 Agent」，而不是「是不是那个特定的 task 值」：
        // 通知来源有 task（异步长任务）、bash-task（后台命令）等多种，此前按白名单
        // 只认 "task"，于是后台命令的回执也顶着「子 Agent」的头衔 —— 它不是子 Agent。
        // 程序自己发起的唤醒（团队定时自检 / 文件变动监视）也走这张卡：
            // 它们此前完全不落卡，界面上只留下一条被画成用户气泡的自述，用户看到的
            // 就是「我突然发了一句内部指令」。kind 是 router / watch，措辞必须分开——
            // 顶着「任务回报」的头衔会让模型去查一个根本不存在的后台任务。
            val cardTitle = when (info.kind) {
                "subagent" -> "子 Agent " + title
                "router" -> "团队自检 " + title
                "watch" -> "文件变动 " + title
                else -> "任务回报 " + title
            }
        val cardText = cardTitle + " " + statusLabel(info.status) + "\n" + body
        val collapsed = cardText.length > 160 || cardText.contains('\n')
        // 工具流进行中（isBusy）：回执卡不进历史 —— 那会插进正在生成的 assistant 之间，
        // 冷启动 seed 又按 display-only 跳过它，live 与重放前缀错位。改为进 inboxNextStep，
        // 本批工具结果续聊时由 claimSteeringInto 落成历史并并入请求（下一个工具完成即插入）。
        if (st.isBusy) {
            enqueueNotificationInbox(
                sid, cardText,
                if (info.kind == "subagent") com.mcp.core.chat.PendingMessageSource.AGENT_NOTICE
                else com.mcp.core.chat.PendingMessageSource.TASK_NOTICE,
                info.label, info.originId, false,
            )
            if (markNotice) st.markNoticeArrived()
            // 卡片等并入请求时由 user_bubble(source=notice) 统一画，避免同一张卡出现两次。
            return
        }
        val stored = addToHistory(
            st,
            ChatMessage(
                isUser = false,
                content = "",
                toolCall = ToolCallData(
                    id = noticeId,
                    name = "agent_notice",
                    arguments = "",
                    result = cardText,
                ),
            ),
        )
        // 记下「这条回执还没被模型处理」：若此刻正在生成，唤醒会被跳过，
        // 由本轮收尾补一次（见 handleDone 末尾）。
        if (markNotice) st.markNoticeArrived()
        // 落盘与前端事件都放到进程级作用域：后台任务的完成时刻与本桥的生死无关。
        SessionStateStore.toolExecScope.launch {
            runCatching {
                saveMutex.withLock {
                    LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, stored)
                }
            }
            withContext(Dispatchers.Main) {
                runCatching {
                    emitFor(sid, "tool_call", JSONObject().apply {
                        // 必须用**落库后**的 id，不能用上面在锁外算出来的那个候选值。
                        // 两个任务几乎同时结算时，两个线程都会算出同一个候选 id
                        //（那时历史里还没有第一条），addToHistory 在锁内把第二条改成了 -r2，
                        // 但事件仍按候选 id 推送 —— 前端 toolCallCards[id] 第二条直接覆盖第一条，
                        // 于是界面上只剩一张卡片（真实现场：提交两个异步任务只显示一个回执）。
                        put("id", stored.toolCall?.id ?: noticeId)
                        put("name", "agent_notice")
                        put("result", cardText)
                        put("collapsed", collapsed)   // 长回执折叠：结论是看点，全文点开
                    })
                }
            }
        }
    }


    // ───────────────────────── 后台任务终态通知 ─────────────────────────

    /**
     * 把一份「等会话空闲再发」的动作排进本会话队列（同一会话内保持到达顺序）。
     *
     * 队列里存 lambda 而不是拼好的文本：回执的最终措辞取决于执行时的会话实况
     * （易失段里到底有没有这条通知、摘要是否要截断），提前拼会写死一个可能已过期的说法。
     */
    /**
     * 把一次唤醒**只**派发给一个存活实例（优先前台、其次任意一个），返回是否派发成功。
     *
     * 为什么必须有这一层：`instances` 是进程内累积的实例表，切页面 / 重建 Activity 都会多一条，
     * 而 [com.mcp.agent.AgentAutoWake] 的监听是一张广播表——若每个实例都注册监听，
     * 一次 requestWake 会被执行 N 次：同一轮生成开 N 遍、同一句错误弹 N 遍，
     * 用户看到的就是「刚关掉的提示又回来了」。
     *
     * 这里是唯一的派发点：先找前台实例（能直接渲染给用户看），找不到再退回任意存活实例
     * （后台实例仍能把回执写进历史 / 落盘，只是不显示）。
     */
    private fun dispatchWakeToSingleInstance(sessionId: String, body: String): Boolean {
        // destroy() 会把自己从 instances 里摘掉，所以表里剩下的就是存活的。
        // 优先挑「正在前台显示某个会话」的那个：唤醒要开一轮生成，只有前台实例的 WebView 能把它显示出来；
        // 都不可用时退回任意一个（后台实例仍能把回执写进历史 / 落盘）。
        val target = instances.firstOrNull { it.currentSessionId != null }
            ?: instances.firstOrNull()
            ?: return false
        target.onAgentAutoWake(sessionId, body)
        return true
    }

    /**
     * 确保进程内**只有一份** AgentAutoWake 订阅（首个实例负责安装）。
     *
     * 订阅体不绑死到某个实例：它每次动态挑一个存活实例派发，所以实例销毁后不需要摘监听，
     * 也不会把监听表撑成「N 个已死对象」。
     */
    private fun ensureAutoWakeSubscribed(listener: (String, String) -> Boolean) {
        synchronized(AUTO_WAKE_LOCK) {
            if (AUTO_WAKE_SUBSCRIBED) return
            com.mcp.agent.AgentAutoWake.addListener(listener)
            AUTO_WAKE_SUBSCRIBED = true
        }
    }



    /**
     * 桥就绪前到达的唤醒请求暂存在这里（[AgentAutoWake.requestWake] 在无监听者时会丢弃）。
     *
     * 为什么需要：任务的完成时刻由后台协程决定，完全可能落在「ChatBridge 还没构造 /
     * 已被销毁」的窗口里。那种时候 requestWake 找不到监听者，通知就被丢了——
     * 用户在界面上看到任务跑完，模型却永远不会被叫醒。桥的 init / 实例登记时冲刷一遍，
     * 这些迟到的唤醒照样送达。
     *
     * 有界：只保留最近 [MAX_EARLY_WAKE] 条，防止长期无桥时无界增长。
     */
    private fun enqueueEarlyWake(sessionId: String, body: String) {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return
        synchronized(earlyWakes) {
            earlyWakes.addLast(sid to body)
            while (earlyWakes.size > MAX_EARLY_WAKE) earlyWakes.removeFirst()
        }
        LogStore.d("AGENT", "唤醒暂存（桥未就绪）session=" + sid + " pending=" + earlyWakes.size)
    }

    /** 桥就绪后把暂存的唤醒补发出去。同步执行一次，避免与 init 中的注册竞争。 */
    private fun flushEarlyWakes() {
        val pending = synchronized(earlyWakes) {
            if (earlyWakes.isEmpty()) return
            val copy = earlyWakes.toList()
            earlyWakes.clear()
            copy
        }
        LogStore.i("AGENT", "补发桥就绪前暂存的唤醒 " + pending.size + " 条")
        for (p in pending) {
            runCatching { onAgentAutoWake(p.first, p.second) }
                .onFailure { LogStore.w("AGENT", "补发暂存唤醒失败: " + it.message) }
        }
    }

    /**
     * 异步任务进入终态（DONE / FAILED / CANCELLED）→ 按**发起会话**投递回执并主动唤醒模型。
     *
     * 为什么需要它：async_task_submit 的原设计是「提交 → 模型自己轮询」，可模型只有被
     * 叫醒才会再发一次请求——于是长任务结束后，除非用户恰好又说了一句话，结果永远送不回去。
     * 这条通路把「任务结束」变成一次通知驱动的续跑（与子 Agent 结算同款机制）。
     *
     * 归不到会话（[AsyncTask.ownerSessionId] 为空）就只记日志：没有主控可唤醒，
     * 不该假装通知成功。
     */
    private fun onAsyncTaskFinished(task: com.mcp.AsyncTask) {
        val sid = task.ownerSessionId.takeIf { it.isNotBlank() }
        if (sid == null) {
            LogStore.d("TASK", "任务 " + task.id + " 结束（无归属会话，不通知）")
            return
        }
        val statusCn = when (task.status) {
            com.mcp.AsyncTaskStatus.DONE -> "已完成"
            com.mcp.AsyncTaskStatus.FAILED -> "失败"
            com.mcp.AsyncTaskStatus.CANCELLED -> "已取消"
            com.mcp.AsyncTaskStatus.RUNNING -> "仍在运行"
        }
        // 正文只留「结论」，且**只有失败/取消**才附日志尾巴：成功的短任务由结果说清了发生什么，
        // 再贴 40 行日志纯属噪音（用户实测「说太多没用的」）。全文仍在任务记录里，
        // 模型要细节自己用 async_task_logs 取 —— 回执是提示，不是搬运。
        val tail = if (task.status == com.mcp.AsyncTaskStatus.DONE) {
            emptyList<String>()
        } else {
            runCatching { com.mcp.AsyncTaskManager.tailLog(task, 15) }.getOrDefault(emptyList())
        }
        val summary = buildString {
            append("后台任务 ").append(task.id)
            if (task.label.isNotBlank()) append("（").append(task.label).append("）")
            // 标题（publishForTask）已经写明 id / label / 状态，正文不再重复一遍。
            val line = com.mcp.AsyncTaskManager.resultLine(task, 600)   // 与卡片同源
            if (line.isNotBlank()) append("　").append(line)
            if (tail.isNotEmpty()) append(" 日志尾部: " + tail.joinToString(" | ").take(1200))
        }
        // 卡片正文与上面这份摘要**同源**：两处各拼一遍，界面和模型上下文迟早说两套话
        // （实测卡片只写「已完成」，模型那边却有 exit_code 与输出尾，用户以为卡片没内容）。
        val cardText = summary
        val wireStatus = when (task.status) {
            com.mcp.AsyncTaskStatus.DONE -> "completed"
            com.mcp.AsyncTaskStatus.FAILED -> "failed"
            else -> "aborted"
        }
        val info = com.mcp.agent.subagent.AgentNoticeInfo(
            originId = task.id,
            label = task.label,
            status = wireStatus,
            kind = "task",
            summary = statusCn,
        )
        // 1) 先落卡片：界面上立刻能看到「有个后台任务结束了」，与子 Agent 回执同形。
        runCatching { onBackgroundNoticeCard(sid, info, cardText) }
            .onFailure { LogStore.w("TASK", "任务回执卡片落库失败 " + task.id + ": " + it.message) }
        // 2) 再进模型视野：收件箱（下一轮易失段可见）+ 主动唤醒（本轮若无人在跑就立刻开跑）。
        //
        // ⚠️ 唤醒**只能由 publish 内部那一次**发起：publish 自己也调了 requestWake，
        // 这里若再补一次 onAgentAutoWake 就是双份请求——忙时第二份进延后队列变成一个
        // 永远不会被消费的重复项，闲时则直接换起两轮生成。
        //
        // ⚠️ 这里**不调** publish：那是「子 Agent 结算」的收件箱 + 唤醒通道。
        // 早先两条都走了一遍，结果同一次任务结束会推两份（收件箱各存一条、唤醒各发一次），
        // 用户看到的就是同一条回执来两遍。任务的回执走 AgentResultInbox 一条通路即可，
        // 它自己负责「入收件箱 + 请求唤醒」，与子 Agent 完全同构但互不重复。
        runCatching { com.mcp.agent.AgentResultInbox.publishForTask(sid, task.id, task.label, statusCn, summary) }
            .onFailure {
                LogStore.w("TASK", "任务回执投递失败 " + task.id + ": " + it.message)
                // 投递挂了 → 收件箱和唤醒都没做，此时才需要兜底唤醒（且只在这里）。
                // 注意：兜底唤醒发出的是一条「自动续跑」提示，本身不是权威回执；
                // 阶段 C 之后权威内容只能来自 inbox，所以这里先把回执补进队列再唤醒，
                // 否则模型会被叫醒、却看不到任何回执正文（只剩唤醒体里的摘要）。
                runCatching {
                    enqueueNotificationInbox(
                        sid, summary, com.mcp.core.chat.PendingMessageSource.TASK_NOTICE,
                        task.label, task.id, false,
                    )
                }
                onAgentAutoWake(sid, summary)
            }
    }

    /** 终态 wire → 卡片上的人话。认不出的归「已结束」——**不编**成「已完成」。 */
    private fun statusLabel(status: String): String = STATUS_LABELS[status] ?: "已结束"

    /**
     * 把「在途 tool_call id」查询注入给 [SessionStateStore]（AGENTS.md §1.3 依赖方向靠注入反转）。
     *
     * 用途：fork 快照的 tool_call id 要避开在途调用——快照会被拼在「当前 user 提问」之前，
     * 与主会话后续消息组成同一次请求；id 重名会让同一次请求里出现两批配对交错的
     * tool_calls/tool，部分网关直接拒（表现为子 Agent 全线 invalid_request_error）。
     *
     * 必须在 ChatBridge 构造时绑定（它拿到的是实例状态），见 init。
     */
    private fun bindLiveToolCallIds() {
        SessionStateStore.liveToolCallIdsProvider = { sid ->
            sessionStates[sid]?.pendingToolMeta?.keys?.toSet().orEmpty()
        }
    }

    /**
     * 会话的模型 / 上下文窗口 / 最大输入一律跟随【当前 active profile】，不保留创建会话时的快照。
     *
     * 早先实现把创建/打开会话时的 profile 值固化为会话级快照（进程锁），本意是避免切换档案后
     * 旧历史被按新（更小）窗口重砍；但会话并不属于某个档案——同一批 OpenAI 兼容档案共用同一份
     * 会话（见 OpenAIProfileAdapter：切换档案不重建会话），且实际发请求的模型/窗口都是每次实时读
     * active profile（LLMConfig model = modelFor(currentSessionId)）。快照固化后一旦切换档案/模型，
     * 看板总窗口与压缩阈值仍按旧模型旧窗口计算，出现「设置 262,144、看板 1,048,576」这类不一致。
     * 因此这里不再做会话级锁定：切换模型后，看板与压缩阈值立即跟随当前 profile。
     */
    internal fun setSessionProfile(sid: String, model: String, contextWindow: Int, maxInput: Int) {
        // 参数保留给 Tabs 调用兼容；窗口/阈值不再按会话快照取值——configured* / effectiveContextWindow
        // 均实时读 active profile。打开会话即把 Token 看板配置推给前端（页面未就绪时 emit 静默
        // 丢弃，首轮 Done 会再推一次）。
        pushTokenConfig()
    }

    // ── Token 看板（DeepSeek 风格请求流水 + 可视化）状态 ──
    //
    // `seq` 与 `cumulative` **不再挂在实例上**：同进程有手机桥与桌面桥两个 ChatBridge，
    // 实例级计数器会让同一份流水文件被两套账本交替写（同 seq 出现两次、累计往回跳），
    // 而前端是按 seq upsert / 按 seq 翻页的。现已提升到 [SessionStateStore.TokenLedger]
    // （进程级唯一 + 按盘上数据播种），与 history/isBusy 的口径一致。
    // 读累计一律直接 `SessionStateStore.TokenLedger.cumulative(sid)`：
    // 不能再包一层实例方法 —— 累计是**按会话**的，而实例方法会让人以为「这个桥有自己的一份账」。

    /** 本会话的账本文件句柄（`<tag>_ledger_<sid>.json`，与流水分片同目录、不同名）。 */
    private fun ledgerFileOf(sid: String): com.mcp.data.TokenLedgerFile? {
        if (sid.isBlank()) return null
        return com.mcp.data.TokenLedgerFile(context, LocalStore.backendTag(auth.getBackend()), sid)
    }

    /**
     * 首次给某会话记账前播一次种（见 [SessionStateStore.TokenLedger.seed]）。
     *
     * 取值优先读**账本文件**，读不到（老会话）才回落到扫流水 —— 后者只是兜底，
     * 因为流水会被「清空流水」删掉，而累计是用户要长期看的参考值。
     *
     * 只读盘、不改盘上的流水：已有的重复 seq 原样保留，播种只让新写的序号接在它们**之后**。
     *
     * 扫描放到 IO 线程自己做掉：一个会话累计 90 MB 分片（实测），顺序扫一遍要几百毫秒，
     * 而调用点（起流路径）在主线程上。幂等，重复调用不会重复扫。
     */
    private fun seedTokenLedger(sid: String) {
        val tag = LocalStore.backendTag(auth.getBackend())
        SessionStateStore.TokenLedger.seedAsync(sid) {
            com.mcp.data.TokenFlowStore(context, tag, sid).watermark()
        }
    }
    // 注：provider 上报的 promptTokens 基线已下沉到 SessionState.lastPromptTokens（会话级）。
    // 全局变量会让「切换会话」继承上一个会话的上下文压力，误触发 DeepSeek session rotation。
    // 本轮请求的捕获状态（token / 原始报文 / 分类明细）**不再是 ChatBridge 的全局变量**，
    // 而是每会话一份 [SessionState.tokenCapture]。原因见该类注释——并发流会互相覆盖。
    //
    // 序号与累计见 [SessionStateStore.TokenLedger]：它们必须**跨会话单调递增**（同 seq 撞车
    // 会让前端 upsert 错位），又不能是实例级（同进程有两个桥），所以提到进程级并落盘播种。
    private val tokenLiveThresholdChars = 12   // 流式实时预览节流阈值（字符）：约 4 token 更新一次

    /**
     * 看板显示的总上下文窗口：实时读当前 active profile 手填的上下文窗口。
     * 未配置（0）时返回 0 → 前端占位 “—”。
     *
     * 不再按会话创建快照取值（见 [setSessionProfile]），也不按模型名猜窗口：模型表规则
     * （gemini→1M、nemotron-3-ultra→1_048_576、gpt-4o→128k…）只是压缩逻辑的内部兜底，与
     * 服务端真实窗口无关。压缩触发侧的模型表回退由 [compactThreshold]（ContextCompactor.
     * thresholdTokens）自行负责，不经过本函数。
     */
    /**
     * 看板「总窗口」。
     *
     * **必须与 [compactThreshold] 同源**：压缩阈值走 [ContextCompactor.thresholdTokens]，
     * 用户没填窗口时它会回落到模型表推断。若这里仍返回 0（未填），会出现
     * 「面板显示 —、但压缩其实已按模型表阈值在触发」——用户看不到压力却突然被压缩。
     * 所以未填时同样回落到模型表，保证分子分母同一口径。
     */
    private fun effectiveContextWindow(): Int {
        val configured = when (auth.getBackend()) {
            BackendType.DEEPSEEK_REVERSE -> auth.getDeepSeekContextWindow()
            BackendType.LITERT -> auth.getLiteRtMaxTokens()
            BackendType.MNN -> auth.getMnnMaxOutput()
            else -> auth.getOpenAIContextWindow()
        }
        if (configured > 0) return configured
        // 未填：与 thresholdTokens 的回落口径一致（模型表推断）。
        return com.mcp.compaction.ContextCompactor.contextWindowFor(configuredModel())
    }
    /**
     * 落一轮请求的 Token 看板流水。
     * @param sid 本轮实际所属的会话（流式协程捕获的 streamSid），务必传调用方持有的真实
     *            会话 id，绝不能用可变的 currentSessionId——否则用户中途切走后，后台流的用量
     *            会被存进「当前前台会话」的文件、并打到其看板，造成会话间数据串扰。
     *            仅当 [sid] 仍是前台会话时才回推前端；后台流只落盘，待切回时由 restoreTokenFlow 恢复。
     */
    /**
         * 把子 Agent 的消耗记进本会话的用量流水。
         *
         * 与 [flushTokenFlow] 的区别：那个记录的是**主控自己跑的一轮**（有请求报文、分类明细、
         * prompt/completion 拆分）；这里只有一个总数 —— 子 Agent 的用量散在它自己的多轮里，
         * 拿不到可靠拆分，硬拆等于编数字。所以只填 total，并把 prompt/completion 留 0，
         * 前端看板的「累计」与「总计」照常正确，明细里能看出这是子 Agent 那一笔（靠 route 字段）。
         *
         * 这一笔**不碰** tokenBoardSeq 之外的东西：不改 lastPromptTokens（那是主控上下文压力的
         * 基线，被子 Agent 的用量污染会让压缩阈值失真）。
         */
    /**
     * 子 Agent 用量的实时预览（与主控流式同一套：临时 seq + status=ing，结算时覆盖）。
     *
     * 序号用**负数**：正式 seq 要写进流水文件当主键，预览阶段占了却因进程被杀没结算，
     * 会在序列里留永久空洞。负数一眼看出是临时行，也天然不撞正数。
     * 累计这里**不预加**，预加之后结算再加一次就重复了。
     */
    private fun emitSubagentUsageLive(sid: String, seq: Int, tokens: Long, label: String) {
        if (tokens <= 0L) return
        val entry = JSONObject().apply {
            put("seq", seq)
            val now = System.currentTimeMillis()
            put("startedAt", now)
            put("ts", now)
            put("sessionId", sid)
            put("route", "subagent/" + label.take(24))
            put("prompt", 0)
            put("uncachedInput", 0)
            put("completion", 0)
            put("reasoning", 0)
            put("cacheHit", 0)
            put("total", tokens)
            put("cumulative", SessionStateStore.TokenLedger.cumulative(sid))
            put("status", "ing")
        }
        if (sid == currentSessionId) emit("tokenFlow", entry)
    }

    private fun appendSubagentUsage(sid: String, tokens: Long, label: String, liveSeq: Int = 0) {
        if (tokens <= 0L) return
        // 子 Agent 常常是本会话「第一笔账」（主控已结算完才轮到这里），同样要播种。
        seedTokenLedger(sid)
        // 有预览序号就沿用它（前端按 seq upsert，同一个 seq 就地覆盖成终态）；
        // 没有就**原子预占**一个新号 —— 不能用 `++字段`：两个桥并发时它们各自自增，
        // 真正落盘的号会撞（这正是设备上那批重复 seq 的成因之一）。
        val seq: Int
        val cumulative: Long
        if (liveSeq != 0) {
            seq = liveSeq
            cumulative = SessionStateStore.TokenLedger.commit(tokens, sid)
        } else {
            val booked = SessionStateStore.TokenLedger.next(tokens, sid)
            seq = booked.first.toInt()
            cumulative = booked.second
        }
        val entry = JSONObject().apply {
            put("seq", seq)
            val now = System.currentTimeMillis()
            put("startedAt", now)
            put("completedAt", now)
            put("ts", now)
            put("sessionId", sid)
            // route 标成 subagent/名字：看板上一眼能认出「这笔是派出去的活花的」。
            put("route", "subagent/" + label.take(24))
            put("prompt", 0)
            put("uncachedInput", 0)
            put("completion", 0)
            put("reasoning", 0)
            put("cacheHit", 0)
            put("total", tokens)
            put("cumulative", cumulative)
            put("status", "subagent")
            // 不填分类明细：子 Agent 的用量没有分类信息，填 0 会被当成「真的没有」。
        }
        val totalBytes = runCatching {
            val tag = LocalStore.backendTag(auth.getBackend())
            com.mcp.data.TokenFlowStore(context, tag, sid).append(entry.toString(), System.currentTimeMillis())
        }.getOrDefault(-1L)
        if (totalBytes >= 0L) {
            entry.put("bytes", totalBytes)
            // 保留上限是**条数**（不是字节）：前端据此显示「N / 10 条」。
            entry.put("maxBytes", com.mcp.data.TokenFlowStore.KEEP_LINES)
        }
        if (sid == currentSessionId) emit("tokenFlow", entry)
        LogStore.d("TOOL", "子 Agent 用量计入会话 sid=" + sid + " tokens=" + tokens + " label=" + label)
    }

    private fun flushTokenFlow(status: String = "ok", sid: String? = currentSessionId) {
        // 捕获态从**流所属会话**读，不再从 ChatBridge 读——并发流下全局变量会被另一个
        // 会话覆盖，导致本会话记上别人的 token / 报文。
        val tc = sid?.let { state(it)?.tokenCapture } ?: return
        val cats = tc.categories ?: return
        // 用户停止的轮次：断 socket 之后上游不会再有 usage，prompt/completion 停在 0。
        // 直接 return 的话这一轮就**只有一条「进行中」预览、没有终态行**：
        // 看板列表里那一行永远转圈，账本序号却已经跳过它（真机现场 383a0af9：
        // 账本 seq=7，流水只有 2 行）。
        //
        // 所以停止路径用本地计量落一条 status=stop 的终态：数字标着「估算」，
        // 但至少不是一行悬空的「进行中」。
        if (tc.prompt <= 0 && tc.completion <= 0) {
            if (status != "stop" || tc.startedAt <= 0L) return
            tc.prompt = tc.promptLive
            tc.completion = ((tc.liveChars / 3.0) * contextCompactor.tokenScaleValue).toInt()
            if (tc.prompt <= 0 && tc.completion <= 0) return
        }
        if (tc.recorded) return
        tc.recorded = true
        // 序号**必须复用实时预览预占的那个**（`tc.liveSeq`）：前端按 seq upsert，
        // 换了号就会留下一条「进行中」孤行 + 一条终态新行。
        // 没预占过（流没走到推送那一步）才现占一个。
        val roundTotal = (tc.prompt + tc.completion).toLong()
        val booked = if (tc.liveSeq > 0) {
            tc.liveSeq to SessionStateStore.TokenLedger.commit(roundTotal, sid)
        } else {
            SessionStateStore.TokenLedger.next(roundTotal, sid)
        }
        // 会话级基线：压缩判定只看本会话的服务端上报值
        state(sid)?.lastPromptTokens = tc.prompt
        // 会话累计命中率：只在 provider 真报了缓存字段时统计（-1 = 上游没这个能力/没报）。
        // 把「没报」当 0 会让命中率凭空掉一半，然后去查一个不存在的问题。
        //
        // 累计值存 [SessionStateStore.TokenLedger]（进程级 + 随账本落盘）：早先挂在 SessionState
        // 上（纯内存），冷启动 / 会话态被淘汰后归零 → 看板「平均缓存」显示「—」。
        if (tc.prompt > 0 && tc.cache in 0..tc.prompt) {
            SessionStateStore.TokenLedger.addCacheStat(sid, tc.prompt.toLong(), tc.cache.toLong())
            val (cp, ch) = SessionStateStore.TokenLedger.cacheStat(sid)
            LogStore.i(
                "TOKEN",
                "本轮前缀缓存: 命中=" + tc.cache + "/" + tc.prompt +
                    String.format(
                        java.util.Locale.US, " 会话累计命中率=%.1f%%",
                        100.0 * ch / cp,
                    ),
            )
        } else if (tc.cache != -1) {
            LogStore.w("TOKEN", "缓存计数无效，保留原始流水，跳过累计 hit=${tc.cache} prompt=${tc.prompt}")
        } else {
            LogStore.d("TOKEN", "上游未报缓存字段，本轮不计入命中率统计")
        }
        val (cachePrompt, cacheHit) = SessionStateStore.TokenLedger.cacheStat(sid)
        val entry = JSONObject().apply {
            put("seq", booked.first)
            put("startedAt", tc.startedAt)
            put("completedAt", System.currentTimeMillis())
            put("ts", System.currentTimeMillis())
            put("sessionId", sid)
            put("route", auth.getBackend().name.lowercase() + "/" + backendModelLabel())
            put("prompt", tc.prompt)
            // 上游没报缓存字段（tc.cache = -1）时，未缓存量是**未知**而不是「全量」：
            // 旧写法 prompt - (-1) = prompt + 1，看板上就成了「未缓存 = 全部输入、命中 0%」——
            // 真机 4500（03:25:38）就是这样被读成 0% 的（实际是 ~100% 命中、只是没上报）。
            put("uncachedInput", if (tc.cache >= 0) (tc.prompt - tc.cache).coerceAtLeast(0) else tc.prompt)
            put("completion", tc.completion)
            put("reasoning", tc.reasoning)
            put("cacheHit", tc.cache)
            put("total", tc.prompt + tc.completion)
            put("cumulative", booked.second)
            put("status", status)
            put("catSystem", cats.system)
            put("catUser", cats.user)
            put("catToolRequest", cats.toolRequest)
            put("catToolResponse", cats.toolResponse)
            put("catTools", cats.tools)
            put("catContent", cats.content)
            put("catThinking", cats.thinking)
            put("catOther", cats.other)
            // 会话级累计缓存统计：跟着每条流水一起下发，前端不必再多问一次配置。
            //
            // 为什么必须由后端算：「平均缓存」要的是**整会话**的命中率，而看板只渲染
            // 最新 10 条流水 —— 前端拿这 10 条自算平均，得到的是「最近 10 轮」，
            // 与压缩日志里那行「会话累计命中率」对不上，用户会对着一真一假两个数发懵。
            put("cacheStatPrompt", cachePrompt)
            put("cacheStatHit", cacheHit)
            // 请求/响应：原始 HTTP 报文（POST 请求体 JSON + SSE 各 data 帧 JSON），来自底层 rawCapture。
            // 响应优先用本轮原始 SSE 帧；未采集时回退到 StreamTaskManager 的纯文本回复（兼容兜底）。
            // **落盘前截断**：真机实测单行 1.9~2.5 MB（整份请求含全部工具 schema 与历史），
            // 不截断的话 10 MB 分片只装得下 4 条、100 MB 总量只留 40 条，看板「最新 10 条」就要占 25 MB。
            // 详情弹窗要的是「能看清这轮发了什么」，不是逐字节存档，所以按字段截断并打标记。
            // reqText 走「保尾」裁剪：超过 256K 时先省 instructions、再从 input 末尾往前塞条目
            //（流水是会话日志之外的第二恢复源，缺的恰恰是最新那一段历史）。
            // 裁不了（非 JSON / 没 input）退回原来的 clipForDisk。
            val session = state(sid)
            val previous = session?.let { st ->
                // 进程重启后内存基线会消失；先回退到上一轮落盘的摘要，
                // 这样首轮也能正确判断 append / history_changed 与 shortfall。
                st.lastCacheShape ?: loadPersistedCacheShape(sid)?.also { st.lastCacheShape = it }
            }
            // 形状基线**只在上游报了有效缓存计数时才推进**：本轮 cache 未知（-1）或无效时
            // 不覆盖上一轮的形状，保留它做下一轮的基线。
            // 否则会出现「基线丢失」：上一轮形状被 null 覆盖 → 下一轮 compare(null) 得到
            // no_baseline，既丢掉归因（append/history_changed 分不出来），也丢掉 shortfall64
            // （自适应写入等待失去输入）。真机 oa-2351928d：seq 13458 cache=-1 把基线清掉，
            // 13463 就报 no_baseline。
            val shape = if (tc.prompt > 0 && tc.cache in 0..tc.prompt) tc.requestShape?.measured(tc.prompt) else null
            if (shape != null) {
                session?.lastCacheShape = shape
                savePersistedCacheShape(sid, shape)
            }
            val comparison = shape?.compare(previous, tc.cache) ?: JSONObject().put("kind", "unknown")
            put("cacheComparison", comparison)
            // 自适应缓存写入等待：只在上轮形状确实是 append/same 且带 shortfall64 口径时调整。
            // 新 token / 冷启动 / 压缩改写没有 shortfall64（或 kind 不是追加），不能拿来
            // 误判成「写盘太慢」，否则会把必然未命中变成永久加长等待。
            val comparisonKind = comparison.optString("kind")
            if (session != null && (comparisonKind == "append" || comparisonKind == "same") &&
                comparison.has("shortfall64")
            ) {
                val shortfall = comparison.optInt("shortfall64", 0)
                val before = session.cacheWriteExtraMs
                val cleanRounds = if (shortfall > 0) {
                    0
                } else {
                    session.cacheWriteCleanRounds + 1
                }
                session.cacheWriteCleanRounds = cleanRounds
                val next = com.mcp.core.session.CacheWriteGap.nextExtraMs(
                    currentExtraMs = before,
                    kind = comparisonKind,
                    shortfall64 = shortfall,
                    hasShortfall = true,
                    cleanRounds = cleanRounds,
                )
                if (next != before) {
                    session.cacheWriteExtraMs = next
                    LogStore.i(
                        "CACHE",
                        "自适应缓存写入等待 ${before}ms → ${next}ms " +
                            "session=$sid kind=$comparisonKind shortfall64=$shortfall",
                    )
                }
            }
            // 把「可复用前缀」的命中单独写进流水：看板/日志可直接区分总输入命中率
            // （含新 token）与前缀命中率（可复用部分）；旧数据仍可从
            // cacheComparison.reference64/shortfall64 复算（scripts/cache_target.py 走这条路）。
            if (comparison.has("reference64") && comparison.has("shortfall64")) {
                val ref = comparison.optInt("reference64")
                val shortfall = comparison.optInt("shortfall64", 0)
                val prefixHit = (ref - shortfall).coerceIn(0, ref)
                put("cachePrefixReference", ref)
                put("cachePrefixHit", prefixHit)
                if (shortfall > 0) {
                    LogStore.d(
                        "CACHE",
                        "可复用前缀缺口 seq=${booked.first} hit=$prefixHit/$ref " +
                            "shortfall=$shortfall kind=$comparisonKind session=$sid",
                    )
                }
            }
            if (tc.prompt >= 50_000 && tc.cache in 0..tc.prompt && tc.prompt - tc.cache > tc.prompt / 100) {
                LogStore.d("CACHE", "本轮未命中超过 1% seq=${booked.first} hit=${tc.cache}/${tc.prompt} $comparison")
            }
            // 原文存盘：不再有「保尾裁剪」那一份，直接用整份请求体。
            // reqTextTrimmed 仍优先（它是 clipRequestForDisk 的产物，语义相同，留着兼容旧路径）。
            //
            // 2026-12：requestBody（JSONObject 引用）优先 —— writeBody 不再抄整份 JSON 字符串
            // （那要 4.7MB char[] + 9.95MB String → 真机 16:31 OOM）。这里**真到要落盘时**
            // 才用 JsonStreamWriter 序列化（一次 2.3MB String，可接受）。
            val reqText = tc.reqTextTrimmed
                ?: tc.requestBody?.let { body ->
                    runCatching {
                        val sb = StringBuilder()
                        com.mcp.llm.JsonStreamWriter.write(body, object : java.io.Writer() {
                            override fun write(cbuf: CharArray, off: Int, len: Int) { sb.append(cbuf, off, len) }
                            override fun flush() {}
                            override fun close() {}
                        }, foldBase64 = true)
                        clipForDisk(sb.toString())
                    }.getOrNull()
                }
                ?: clipForDisk(tc.rawBuffer)
            put("reqText", reqText)
            put("respText", clipForDisk((if (tc.respBuilder.isNotEmpty()) tc.respBuilder.toString()
                else StreamTaskManager.get(sid)?.lastContent) ?: ""))
        }
        val tag = LocalStore.backendTag(auth.getBackend())
        val saveSid = sid
        // 落盘：**流式写**（JsonStreamWriter → TokenFlowStore.appendStream）。
        // 为什么不再 `entry.toString()`：entry 里带 reqText（整份请求体，70 万 token 上下文
        // 实测 2.3 MB）。`toString()` 会分配 4.6 MB 的 char[] + 2.3 MB 的 String ——
        // 真机 15:08 OOM：`Failed to allocate a 4718600 byte allocation`（4.7 MB ≈ 2.3 MB × 2）。
        // 流式写峰值只有 8 KB 缓冲，不再构造整串。
        //
        // 失败（含 OOM）只丢这一条流水，绝不让一次序列化崩掉整个进程。
        val totalBytes = try {
            com.mcp.data.TokenFlowStore(context, tag, saveSid)
                .appendStream(tc.startedAt) { w ->
                    com.mcp.llm.JsonStreamWriter.write(entry, w)
                }
        } catch (e: OutOfMemoryError) {
            LogStore.w("TOKEN", "flushTokenFlow 落盘 OOM，丢弃本次流水 seq=${entry.opt("seq")}")
            -1L
        }
        if (totalBytes >= 0L) {
            entry.put("bytes", totalBytes)
            // 保留上限是**条数**（不是字节）：前端据此显示「N / 10 条」。
            entry.put("maxBytes", com.mcp.data.TokenFlowStore.KEEP_LINES)
        }
        // 仅前台会话的流水回推前端：后台流（用户已切走）不打到当前看板，只落盘待恢复，
        // 否则 A 后台生成会把它本轮用量灌进 B 的看板（会话间串扰）。
        //
        // ⚠️ 回推前**剥掉 reqText/respText**：前端已不再显示原始报文（用户要求），
        // 带着它们 emit 会再序列化 2.3 MB × 2 次（onWebEvent + pushToWebView）。
        // 落盘文件里仍保留全文，详情按 seq 经 getTokenFlowDetail 取回。
        if (sid == currentSessionId) {
            entry.remove("reqText")
            entry.remove("respText")
            emit("tokenFlow", entry)
        }
    }

    /**
     * 落盘前的原始报文字段处理：**只折叠 base64，不截断**。
     *
     * ## 为什么不再截断（2026-12 用户要求「原文存盘」）
     *
     * 以前这里按 256K 字符把 reqText / respText 截成前缀，理由是「单行 1.9~2.5 MB 会把
     * 10 MB 分片、100 MB 总量、看板最新 10 条三个数字全撑爆」。代价是**有损**：
     * 详情弹窗看不到完整历史，`instructions` 与响应正文都可能只剩开头。
     * 用户明确要完整原文，所以取舍改成「保原文、抬容量」：
     *  - 单行回到 MB 级，分片与总量上限相应抬高（见 [TokenFlowStore] 的常量）；
     *  - 淘汰照旧按「旧去新来」，只是每轮占的空间更大了。
     *
     * ## 唯一保留的有损处理：base64 折叠
     *
     * 图片/附件以 data URL 内联在报文里，一张图就是几百 KB 到几 MB 的连续载荷，
     * 而且**同一条记录里可能反复出现**（真机实测 99 MB 请求体来自反复内联的图片）。
     * 折叠把那段换成 `«base64:<n> 字符已折叠»`，仍保留「这里有一张多大、什么类型的图」这个事实，
     * 但请求结构、系统提示、历史、响应正文**逐字节保留**。
     *
     * 折叠必须发生在截断之前的历史原因（两个真实事故，仍有效）：
     *  1) 在 base64 串中间切断会让 reqText 变成**非法 JSON**（43 条里 8 条如此）；
     *  2) 折叠判据太松（只认 `;base64,`）会把正文里的同形文本当载荷，吞掉正文。
     */
    private fun clipForDisk(text: String): String = foldBase64Payloads(text)
    /**
     * 把报文里的 base64 数据块换成 `«base64:<n> 字符已折叠»`。
     *
     * 只动「data:...;base64,」之后的那一段：那是唯一可能上 MB 的连续载荷；
     * 其余结构（模型、工具、历史、attach 标记）原样保留，保证落盘后仍是合法 JSON。
     */
    private fun foldBase64Payloads(text: String): String {
        if (!text.contains(BASE64_MARK)) return text
        // 记下最大的那个载荷：单条记录里出现「几百 KB 的 base64」说明**有人把图当文本塞进了请求**
        // （真机：某轮 prompt=558912 token，其中 99 MB 请求体来自反复内联的图片 base64）。
        // 这条日志是排查「为什么这一轮这么贵」的第一条线索，折叠本身不解决源头。
        rememberLargestPayload(text)
        val sb = StringBuilder(minOf(text.length, 1 shl 16))
        var i = 0
        while (i < text.length) {
            val at = text.indexOf(BASE64_MARK, i)
            if (at < 0) {
                sb.append(text, i, text.length)
                break
            }
            // ⚠️ 只用 `;base64,` 定位是不够的：它也可能出现在**用户文本或代码里**
            // （比如有人把一段 data URL 贴进对话、或工具结果里带一处 base64 说明）。
            // 那种位置的 `\/` 不是「base64 里的斜杠转义」，把它当 `/` 继续吞下去会吃掉正文。
            // 所以先确认这处标记**确实在一个 JSON 字符串的载荷开头**：
            //   - 前面是 `data:<mime>`（`"image\/jpeg` 或 `image/…` 两种转义形态都认）；
            //   - 且更前面是一个未转义的 `"`（即字符串值的起点附近）。
            // 任何一条不满足就原样输出这个标记，指针只前进 1 个字符继续找下一个。
            if (!looksLikePayloadStart(text, at)) {
                sb.append(text, i, at + BASE64_MARK.length)
                i = at + BASE64_MARK.length
                continue
            }
            val start = at + BASE64_MARK.length
            sb.append(text, i, start)
            // 跳过**上一次折叠留下的标记**：clipper 可能对同一段文本跑两次
            // （例如 rawBuffer 已折叠 + 落盘再折叠），从旧标记往后扫会把它的尾巴再折一遍，
            // 落盘结果里就会出现「«base64:0 字符已折叠»«base64:0 字符已折叠»」。
            val foldedAt = text.indexOf(FOLD_MARK, start)
            if (foldedAt == start) {
                val foldedEnd = text.indexOf(FOLD_END, start)
                if (foldedEnd > 0) {
                    i = foldedEnd + FOLD_END.length
                    continue
                }
            }
            // 载荷结尾怎么判 —— 这里**不能**用「遇到非 base64 字符就停」：
            // JSON 里的 data URL 是字符串值，1/3 的概率含 `/`，序列化后写作 `\/`，
            // 而 `\` 不在 base64 字母表里 —— 于是扫描在第一个 `\` 处停下、长度算 0（真实 bug：
            // 落盘出现 «base64:0 字符已折叠» 且 9 MB 原样保留）。
            // 但也不能简单地把 `\/` 当 base64 继续吞：正文（用户贴的代码、工具输出）里
            // 同样会出现 base64 串与其后的 `\"` 等转义，一味吞下去会吃掉正文。
            //
            // 正确的边界由**结构**给出的（它在 JSON 字符串里，见 looksLikePayloadStart）：
            //   - 末尾的 `=` 补位（base64 合法字符）；
            //   - `\/` 与 `\u002B` / `\u002F` / `\u003D` 是载荷的一部分（JSON 转义形态）；
            //   - 遇到 `"`（未转义的引号）或 `\"` 即字符串结束 → 载荷到此处为止；
            //   - 其它任何字符 / 转义 → 不是合法载荷，停止（宁可少折，绝不多吞）。
            var end = start
            var valid = true
            while (end < text.length) {
                val ch = text[end]
                if (ch == '"') break                                  // 字符串收尾
                if (ch == '\\') {
                    if (end + 1 >= text.length) break
                    val next = text[end + 1]
                    when {
                        next == '/' -> { end += 2; continue }           // \/  → '/'
                        next == '"' -> break                            // \" → 字符串收尾
                        next == 'u' && end + 5 < text.length -> {
                            val hex = text.substring(end + 2, end + 6).lowercase()
                            if (hex == "002b" || hex == "002f" || hex == "003d") {
                                end += 6; continue                      // \u002B / \u002F / \u003D
                            }
                            valid = false; break
                        }
                        else -> { valid = false; break }
                    }
                }
                if (!ch.isBase64Char()) { valid = false; break }
                end++
            }
            // 不是合法载荷（位置像、内容不像）→ 原样输出，指针前移，绝不吃掉正文。
            if (!valid || end <= start) {
                sb.append(text, i, start)
                i = start
                continue
            }
            sb.append("«base64:").append(end - start).append(" 字符已折叠»")
            i = end
        }
        return sb.toString()
    }

    /**
     * 判断 `;base64,` 这处标记是不是**真正的 data-URL 载荷起点**（而不是正文里恰好出现的同形文本）。
     *
     * 依据（两条都要满足）：
     *  1. 标记紧跟在 `data:<mime>` 之后 —— mime 允许 `image/jpeg` 与 JSON 转义态 `image\/jpeg`；
     *  2. 这段 `data:` 之前 64 个字符内存在一个**未转义的双引号**（JSON 字符串值的起点）。
     *     请求体里 data URL 永远是某个字符串字段的值；正文里的同形文本（用户贴的代码片段）
     *     多半处在更深的字符串内部，前面也是 `\"`（转义引号），这条就把它排除了。
     */
    private fun looksLikePayloadStart(text: String, markAt: Int): Boolean {
        val dataAt = text.lastIndexOf("data:", markAt)
        if (dataAt < 0 || markAt - dataAt > 80) return false
        // data:<mime> 与 `;base64,` 之间不许有引号 / 空格 / 换行：那说明不是同一个值。
        for (k in dataAt + 5 until markAt) {
            val c = text[k]
            if (c == '"' || c == ' ' || c == '\n' || c == '\r') return false
        }
        // 向前找未转义的引号作为字符串起点。
        var j = dataAt - 1
        var steps = 0
        while (j >= 0 && steps < 64) {
            val c = text[j]
            if (c == '"') {
                // 数一数它前面连续的反斜杠：偶数 = 未转义（真正的字符串边界）。
                var bs = 0
                var p = j - 1
                while (p >= 0 && text[p] == '\\') { bs++; p-- }
                if (bs % 2 == 0) return true
            }
            if (c == '{' || c == '}' || c == '[' || c == ']') return false
            j--; steps++
        }
        return false
    }

    /** 最近一次折叠遇到的最大 base64 载荷长度（字节级字符数）。仅用于日志告警。 */
    private var largestPayloadChars: Int = 0

    /**
     * 扫一遍 base64 载荷尺寸并记住最大值。**只读不写**：不改动传入文本。
     *
     * 为什么单独一趟扫描：折叠路径已经承担了「保住合法 JSON」的职责，不该在这里再混入诊断逻辑；
     * 而「请求里到底有没有把图当文本发出去」是另一个问题，需要独立的、不会改变行为的观测点。
     */
    private fun rememberLargestPayload(text: String) {
        var idx = text.indexOf(BASE64_MARK)
        while (idx >= 0) {
            val start = idx + BASE64_MARK.length
            var end = start
            while (end < text.length) {
                val ch = text[end]
                if (ch == '\\') {
                    if (end + 1 < text.length && (text[end + 1] == '/' || text[end + 1] == '"')) end += 2 else break
                } else if (ch == '"' || !ch.isBase64Char()) break else end++
            }
            if (end - start > largestPayloadChars) largestPayloadChars = end - start
            idx = text.indexOf(BASE64_MARK, maxOf(end, start))
        }
        if (largestPayloadChars >= BAS64_WARN_CHARS) {
            LogStore.w("TOKEN", "请求报文内联了 ${largestPayloadChars} 字符的 base64 载荷（图片被当文本发？）")
        }
    }

    /** 折叠标记的前后缀（幂等扫描用）。 */
    private val FOLD_MARK: String get() = "«base64:"
    private val FOLD_END: String get() = " 字符已折叠»"

    private fun Char.isBase64Char(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '+' || this == '/' || this == '='

    /** 报文里 base64 载荷的起始标记（`data:image/jpeg;base64,` 的后半段）。 */
    private val BASE64_MARK: String get() = ";base64,"

    /** 单条载荷超过这个字符数就在日志里告警（约 256 KB，正常图片 data URL 远大于它）。 */
    private val BAS64_WARN_CHARS: Int get() = 256 * 1024

    /**
     * Token 看板：推送「进行中」条目的实时预览（不落盘、不累加 cumulative、不占正式 seq）。
     * prompt 用校准后的本地计量（请求报文的真实内容），completion 按已生成文本实时计数；
     * 流结束由 [flushTokenFlow] 以 provider 精确值按同一 seq 覆盖。仅前台会话回推
     * （与 flushTokenFlow 同守卫），后台流切回时由 restoreTokenFlow 恢复终态。
     */
    private fun emitTokenFlowLive(sid: String?) {
        // 捕获态按**流所属会话**取，不再读ChatBridge 全局（并发流会互相覆盖）。
        val tc = sid?.let { state(it)?.tokenCapture } ?: return
        val cats = tc.categories ?: return
        val prompt = tc.promptLive
        val completion = ((tc.liveChars / 3.0) * contextCompactor.tokenScaleValue).toInt()
        if (prompt <= 0 && completion <= 0) return
        tc.liveEmitted = true
        // **真占号**（不是 `当前值 + 1`）：预占后记在捕获态上，结算时复用同一个号。
        // 旧写法在两条流并发时给出同一个号，互相覆盖。
        if (tc.liveSeq <= 0L) tc.liveSeq = SessionStateStore.TokenLedger.reserve(sid).first
        val entry = JSONObject().apply {
            put("seq", tc.liveSeq)
            put("startedAt", tc.startedAt)
            put("ts", System.currentTimeMillis())
            put("sessionId", sid)
            put("route", auth.getBackend().name.lowercase() + "/" + backendModelLabel())
            put("prompt", prompt)
            put("uncachedInput", prompt)   // 实时阶段 cache 未知，按未缓存口径
            put("completion", completion)
            put("reasoning", 0)
            put("cacheHit", 0)
            put("total", prompt + completion)
            put("cumulative", SessionStateStore.TokenLedger.cumulative(sid))   // 不预加本轮，避免重复累计
            put("status", "ing")
            put("catSystem", cats.system)
            put("catUser", cats.user)
            put("catToolRequest", cats.toolRequest)
            put("catToolResponse", cats.toolResponse)
            put("catTools", cats.tools)
            put("catContent", cats.content)
            put("catThinking", cats.thinking)
            put("catOther", cats.other)
            // 进行中预览也带上累计值（**不含本轮**）：结算时会用同一个 seq 覆盖成终态。
            // 中途这两个数不变是正常的 —— 本轮还没拿到上游 usage。
            put("cacheStatPrompt", SessionStateStore.TokenLedger.cacheStat(sid).first)
            put("cacheStatHit", SessionStateStore.TokenLedger.cacheStat(sid).second)
        }
        if (sid == currentSessionId) emit("tokenFlow", entry)
    }

    /**
     * 当前后端的「模型显示名」，供 Token 看板与流水 route 复用。
     *
     * DeepSeek 逆向通道没有「模型名」概念：请求体只有 model_type=default，无可选模型。
     * 此前一律取 getOpenAIModel()，会显示 OpenAI profile 里的残留模型名（如 gpt-4o），
     * 与当前请求无关。故按后端分派：DeepSeek 显示固定标识，OpenAI 才取真实模型名。
     */
    private fun backendModelLabel(): String = when (auth.getBackend()) {
        BackendType.DEEPSEEK_REVERSE -> "DeepSeek (逆向)"
        BackendType.LITERT -> auth.getLiteRtModelLabel()
        BackendType.MNN -> auth.getMnnModelLabel()
        // 看板展示当前**窗口**的模型：窗口可能选了与全局默认不同的档案。
        else -> modelFor(currentSessionId)
    }

    /**
     * 构造 Token 看板配置（总上下文/模型/真实压缩阈值），供推送与前端拉取共用。
     *
     * **compactThreshold 由后端算**（[compactThreshold]：min(窗口×比例, 窗口−输出预算, 最大输入)），
     * 前端不再自行用 total×0.8 推算——两处各算一次必然漂移：
     * 看板画的红线与实际触发点不是同一个数，用户看到「过线了却没压缩」却查不出原因。
     * 0 = 未配置窗口（前端退回 total×0.8 的旧口径，仅作占位）。
     */
    private fun buildTokenConfig(): JSONObject = JSONObject()
        .put("totalContext", effectiveContextWindow())
        .put("compactThreshold", compactThreshold())
        .put("model", backendModelLabel())
        .put("backend", auth.getBackend().name)
            // 平均缓存（会话级累计命中率）的原始分母/分子。
            //
            // 只在这里给「已有值」，因为它是**会话维度**的：切会话后必须换成新会话的，
            // 否则看板会拿 A 会话的命中率去描述 B 会话的上下文。
            // 来源是 [SessionState.cacheStatPrompt] / cacheStatHit —— 与压缩日志里那行
            // 「会话累计命中率」同一个来源，两处口径不会打架。
            .put("cacheStatPrompt", SessionStateStore.TokenLedger.cacheStat(currentSessionId).first)
            .put("cacheStatHit", SessionStateStore.TokenLedger.cacheStat(currentSessionId).second)

    /**
     * 构造本会话的压缩开关状态，供前端在看板里如实说明「自动压缩是否开着」。
     *
     * 判据与压缩入口**同一个函数**（[compactionEnabled]）——前端说开着、实际关着，
     * 同样是最难排查的一类不一致。
     */
    private fun buildCompactionState(sid: String?): JSONObject {
        val enabled = compactionEnabled(sid)
        return JSONObject()
            .put("enabled", enabled)
            .put("threshold", compactThreshold())
            .put("reason", if (enabled) "" else "当前预设已关闭自动压缩")
    }

    /**
     * 推送 Token 看板配置到前端（总上下文/模型/真实阈值）。配置只依赖当前 active profile，与具体会话无关。
     * [target] 非 null 时直接评估到该 WebView（用于 onPageFinished 页面就绪后的定向补发，
     * 绕过 frontWebView 字段就绪时序竞态，确保首进即达）；为 null 时退回全局 emit。
     */
    internal fun pushTokenConfig(target: WebView? = null) {
        try {
            val cfg = buildTokenConfig()
            if (target != null) {
                // 定向推给刚加载完成的页面：不依赖 frontWebView 字段时序，首进即可达。
                val js = "window.onChatEvent(\"tokenConfig\", ${cfg.toString()})"
                if (Looper.myLooper() == Looper.getMainLooper()) target.evaluateJavascript(js, null)
                else target.post { target.evaluateJavascript(js, null) }
                return
            }
            emit("tokenConfig", cfg)
        } catch (_: Exception) { /* 前端未就绪时静默 */ }
    }

    /**
     * 推送本会话的压缩开关状态（是否自动压缩 + 真实阈值）。
     * 按会话归属投递（[emitFor]）：不同会话可能绑不同预设（有的关压缩、有的开），
     * 推给全局前端会让 A 会话看到 B 会话的开关状态。
     */
    internal fun pushCompactionState(sid: String?) {
        if (sid == null) return
        try {
            emitFor(sid, "compactionState", buildCompactionState(sid))
        } catch (_: Exception) { /* 前端未就绪时静默 */ }
    }

    /**
     * 前端页面就绪后主动拉取当前 Token 看板配置（pull-on-ready）。
     * 由 chat.html 初始化末尾同步调用，返回 JSON 字符串；彻底规避「原生在页面就绪前
     * 推送、事件被吞」的时序竞态（即冷启动首进看板为空、返回列表再进才有的问题）。
     * 同步返回值直接交由调用方解析，不依赖 evaluateJavascript 的异步时序。
     */
    /**
     * 页面就绪后主动拉取**当前窗口**的推理 / 搜索开关。
     *
     * 推理开关已改成窗口级：存在 ChatSession.thinkingEnabled，由 Tabs.openWindow
     * 同步到本类 SessionState。前端页面可能被池化复用或冷重建，DOM 上的 class="on"
     * 不能当事实源——必须按当前 sessionId 从原生侧拉一次。
     *
     * 用 pull-on-ready 而不是 onPageFinished 推送，理由同 [requestTokenConfig]：
     * 规避「原生在页面就绪前推送、事件被吞」的时序竞态。
     */
    /**
     * 本会话实际下发的模型: 优先窗口级 SessionState.model, 空时回落全局 active profile.
     *
     * LLMConfig 构造点散落十余处, 任何一个漏改都会在页面重建后静默切回全局模型,
     * 所以必须收口到一个函数.
     */
    private fun modelFor(sid: String?): String {
        val st = sid?.let { sessionStates[it] }
        // 优先按档案 id 解析：同名模型可能挂在多个供应商下，只有 id 能唯一定位。
        val byId = st?.modelProfileId?.takeIf { it.isNotBlank() }
            ?.let { id -> auth.getOpenAIProfiles().firstOrNull { it.id == id }?.model }
        if (!byId.isNullOrBlank()) return byId
        // 档案已删 / 旧会话：回退窗口记下的模型名，最后才用全局默认。
        val byName = st?.model?.takeIf { it.isNotBlank() }
        return byName ?: auth.getOpenAIModel()
    }

    /**
     * 本会话要用的模型档案：窗口档案 id > 窗口模型名 > 全局 active profile。
     *
     * **model / baseUrl / apiKey 必须同源**，否则会出现「模型是 A 家的、请求打到 B 家
     * 网关」——上游直接报 Model xxx isn't included in ...。
     */
    private fun profileFor(sid: String?): com.mcp.deepseek.OpenAIProfileConfig? {
        val st = sid?.let { sessionStates[it] }
        val profiles = auth.getOpenAIProfiles()
        st?.modelProfileId?.takeIf { it.isNotBlank() }
            ?.let { id -> profiles.firstOrNull { it.id == id } }
            ?.let { return it }
        st?.model?.takeIf { it.isNotBlank() }
            ?.let { name -> profiles.firstOrNull { it.model == name } }
            ?.let { return it }
        return null
    }

    /**
     * 构造一个**窗口同源**的 LLMConfig：model / baseUrl / apiKey 全部来自同一份档案。
     *
     * 所有请求构造点都应走这里（或至少把三个字段一起填），不要只填 model。
     * 取不到窗口档案时三个字段都留空，由客户端回落到全局 active profile ——
     * 那种情况下三者仍同源（都来自全局）。
     */
    private fun windowLlmConfig(
        sid: String?,
        block: LLMConfig.() -> LLMConfig = { this },
    ): LLMConfig {
        val prof = profileFor(sid)
        return LLMConfig(
            // sessionId 必须在这里给：它是「停止时能断到这条连接」的唯一钥匙
            // （见 ActiveStreamConnections）。漏填的连接会被登记进空串桶，
            // stopStream 按 sid 查不到，socket 就一直开着 —— 表现为「点了停止，
            // SSE 一行没断，兜底要等满 1200ms 才收尾」。
            sessionId = sid,
            model = prof?.model ?: modelFor(sid),
            baseUrlOverride = prof?.baseUrl,
            apiKeyOverride = prof?.apiKey,
        ).block()
    }

    /** 供 Tabs 使用：某会话的窗口级档案 id（不回落全局，空串表示未固化）。 */
    fun sessionProfileIdOf(sid: String): String =
        sessionStates[sid]?.modelProfileId.orEmpty()

    /** 供 Tabs 使用：某会话的窗口级模型（不回落全局，空串表示未固化）。 */
    fun sessionModelOf(sid: String): String =
        sessionStates[sid]?.model.orEmpty()

    /** 前端获取/显示当前窗口模型. */
    @JavascriptInterface
    fun getSessionModel(): String = try { modelFor(currentSessionId) } catch (e: Exception) { "" }

    @JavascriptInterface
    fun requestSessionOptions(): String = try {
        val sid = currentSessionId ?: return "{}"
        JSONObject()
            .put("thinkingEnabled", stateFor(sid).thinkingEnabled)
            .put("searchEnabled", stateFor(sid).searchEnabled)
            // 联网搜索只有 DeepSeek 逆向后端有这条路；其余后端页面据此把「搜索」藏掉，
            // 免得摆一个点了没反应的开关。
            .put("searchAvailable", auth.getBackend() == com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE)
            .put("teamEnabled", teamModeFor(sid))
            .put("teamAvailable", com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend()))
            .put("model", modelFor(sid))
            .toString()
    } catch (e: Exception) { "{}" }

    /**
     * 前端点击推理 / 搜索按钮时回写**当前窗口**的开关，并落盘到 ChatSession。
     *
     * 只改当前会话，不写全局偏好；切到别的窗口再由 [applySessionOptions] 回填。
     * 失败静默：按钮状态已在前端生效，不让一次落盘异常打断聊天。
     */
    @JavascriptInterface
    fun setSessionOptions(thinking: Boolean, search: Boolean) {
        val sid = currentSessionId ?: return
        val st = stateFor(sid)
        st.thinkingEnabled = thinking
        st.searchEnabled = search
        // 工具续聊 / 子 Agent 跟随读的是 lastThinkingEnabled：点按钮后必须同步，
        // 否则「窗口开着推理，工具结果续聊却按关闭思考发」，出站字段与历史不一致。
        st.lastThinkingEnabled = thinking
        persistSessionOptions(sid, thinking, search)
    }

    /** 把窗口级开关落盘到 ChatSession（会话列表整份写，低频点击可接受）。 */
    private fun persistSessionOptions(sid: String, thinking: Boolean, search: Boolean) {
        // 走 updateSessions 而不是「load → 改 → save」：后者与其它写者交错时会丢更新
        //（刚新建的会话被另一份旧列表覆盖，界面里还在、下次启动没了）。
        val tag = LocalStore.backendTag(auth.getBackend())
        val failure = LocalStore.updateSessions(context, tag) { list ->
            val idx = list.indexOfFirst { it.id == sid }
            if (idx < 0) {
                false
            } else {
                // 两个开关都要落：此前只 copy 了 thinkingEnabled，search 参数收下就丢，
                // 于是「开了搜索、切走再回来又关了」（推理却记得）。
                list[idx] = list[idx].copy(thinkingEnabled = thinking, searchEnabled = search)
                true
            }
        }
        if (failure != null) LogStore.w("SESSION_OPT", "窗口开关落盘失败 sid=$sid: ${failure.message}")
    }

    /** 该会话当前是否开着「团队」（纯会话开关，与预设无关）。 */
    private fun teamModeFor(sid: String?): Boolean = isTeamMode(sid)

    /**
     * 输入区「团队」开关：**只动这一件事**，不碰预设、不改工具面。
     *
     * 开关打开后请求里唯一的变化是易变段多一条 `team_policy`（**追加**在缓冲末尾）：
     *  - 工具面（`tools` 数组）、稳定 system、历史消息逐字节不变 —— 前缀缓存照常命中；
     *  - 以前开团队会临时往工具桶里增删工具（补派活工具、剔 `agent_workflow`），
     *    `tools` 在最前面，一变就让后面的 system 与整段历史全部失去缓存（关掉再来一次）。
     *  - 所以改为：工具面只由「预设白名单 ∩ 用户工具开关」决定；开团队前先校验当前预设
     *    是否已有团队工具（见 [com.mcp.composition.SessionToolboxes.missingTeamTools]），
     *    缺了就拒绝并说清怎么补，不靠偷偷改工具集来兜底。
     *
     * 用户开着 PTC 就还是 PTC —— 早先那版把它做成「临时切到调度台预设」，开一次就把
     * 用户的运行模式顶掉，关掉还得回头猜原来是什么，那不是一个开关该有的行为。
     *
     * 后端仍要能派活：DeepSeek 逆向是单线运行的，开了也派不出去，直接拒绝并说清原因。
     *
     * 返回 `{ok, enabled}` 或 `{ok:false, error}`。
     */
    @JavascriptInterface
    fun setTeamMode(on: Boolean): String {
        val sid = currentSessionId
            ?: return JSONObject().put("ok", false).put("error", "当前没有打开的会话").toString()
        return try {
            if (on && !com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())) {
                return JSONObject().put("ok", false)
                    .put("error", "当前后端不支持派活（团队模式需要 OpenAI 兼容后端）")
                    .toString()
            }
            if (on) {
                // 工具面必须**在开关之外**保持稳定（前缀缓存），所以团队所需工具只能来自
                // 当前预设白名单；缺了就说明白，不能靠开团队偷偷补进 tools 数组。
                val missing = com.mcp.composition.SessionToolboxes.missingTeamTools(sid)
                if (missing.isNotEmpty()) {
                    return JSONObject().put("ok", false)
                        .put(
                            "error",
                            "当前预设的工具白名单缺少团队工具：${missing.joinToString("、")}。" +
                                "请切到「完整模式」，或在预设白名单里允许这些工具后再开团队" +
                                "（团队开关不再改动工具面，否则每拨一次都会让整段前缀缓存失效）。",
                        )
                        .toString()
                }
            }
            setTeamModeFor(sid, on)
            JSONObject().put("ok", true).put("enabled", on).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e::class.simpleName).toString()
        }
    }

    /**
     * 给**指定会话**开/关团队（不要求它是当前前台会话）。
     *
     * 供外部入口（WebApiServer 的 /router/say）与后台唤醒路径使用：它们手里的 sid
     * 不是「用户正在看的那个」，走 [setTeamMode] 会改错会话。
     */
    fun setTeamModeFor(sid: String, on: Boolean) {
        // 写**进程级真相表**，而不是只写会话态：会话态是有界淘汰的（16 个），
        // 只写它的话这条会话被挤掉之后团队开关就凭空变回 false（见 TeamModeRegistry 的 KDoc）。
        SessionStateStore.TeamModeRegistry.set(sid, on)
        persistTeamMode(sid, on)
        // ⚠️ 这里**不重建工具桶**：工具面与团队开关正交（按开关增删工具会改 tools 数组
        // 字节，整段前缀缓存当场失效）。团队说明走易变段（只追加、只发变化段），
        // 下一轮组装请求时自然就带上/摘掉了；关掉时追加一条 TEAM_POLICY_OFF_TEXT（只发一次）。
        pushSessionOptions(sid)
    }

    /**
         * 磁盘上这条会话的团队开关；会话不存在 / 读盘失败返回 null（**不**当成 false）。
         *
         * 只给 [SessionStateStore.TeamModeRegistry] 的读盘回落用：进程重启后第一次问某会话时，
         * 内存里啥都没有，必须能从盘上补一次。返回 null 表示「不知道」，调用方据此**不缓存**，
         * 下次还会再问 —— 把一次 IO 失败钉成永久的 false，用户会以为团队被自己关了。
         *
         * 走 IO 线程调用（读会话列表是整文件解析），所以这里用 runCatching 兜住一切异常，
         * 绝不让一次读盘影响组包或工具面派生。
         */
        private fun teamModeOnDisk(sid: String): Boolean? = runCatching {
            val tag = LocalStore.backendTag(auth.getBackend())
            LocalStore.loadSessions(context, tag).firstOrNull { it.id == sid }?.teamMode
        }.getOrNull()
    
        /** 把会话级团队开关落盘（与其它窗口级开关同一条写入路径）。 */
        private fun persistTeamMode(sid: String, on: Boolean) {
        val tag = LocalStore.backendTag(auth.getBackend())
        val failure = LocalStore.updateSessions(context, tag) { list ->
            val idx = list.indexOfFirst { it.id == sid }
            if (idx < 0) {
                false
            } else {
                list[idx] = list[idx].copy(teamMode = on)
                true
            }
        }
        if (failure != null) LogStore.w("SESSION_OPT", "团队开关落盘失败 sid=$sid: " + failure.message)
    }


        /**
         * 把「当前选中的分支叶子」落盘到 ChatSession。
         *
         * 不落盘的话重启后只能退回「末尾那条所在的支」，用户上次特意切回的旧分支选择就丢了。
         * 与 [persistSessionOptions] 同款写法：会话列表全量 load→save，低频操作可接受。
         */
        private fun persistActiveLeaf(sid: String, leafId: String?) {
            runCatching {
                val tag = LocalStore.backendTag(auth.getBackend())
                val list = LocalStore.loadSessions(context, tag)
                val idx = list.indexOfFirst { it.id == sid }
                if (idx < 0) return@runCatching
                val newList = list.toMutableList()
                newList[idx] = newList[idx].copy(activeLeafId = leafId)
                LocalStore.saveSessions(context, tag, newList)
            }.onFailure {
                LogStore.w("BRANCH", "分支选择落盘失败 sid=$sid: ${it.message}")
            }
        }
    
    // ── 排队 / 插话（对齐 dsh inbox）────────────────────────────────

    /**
     * 立刻把某条待发消息发出去（队列行里的「发送」按钮）。
     *
     * 待发消息原本只有两个出口：「排队」等本轮彻底结束、「插入」并进本轮下一次工具回传。
     * 用户中途点「停止」时两条路都不会自己触发（停止走 [stopStreamFor]，既不排队也不续聊），
     * 消息就卡在队列里，只能删掉重打 —— 这才是「停止了以后排队消息没发出去」的真正原因，
     * 不是 bug 而是缺一个出口。
     *
     * 这里补第三个出口：越过排队直接开一轮，语义等同用户手动把这段话发出去。
     * 停止时**不清空**队列（用户可能只是想先停下），每条消息自己带按钮决定去留。
     *
     * @return 空串 = 已发出；非空 = 人话错误（前端直接 toast）
     */
    @JavascriptInterface
    fun sendPendingMessageNow(id: String): String {
        val sid = currentSessionId ?: return "当前没有会话"
        val st = stateFor(sid)
        // 两个队列都找：steer 的在 inboxNextStep，queue 的在 inboxNextTurn
        val queued = st.inboxNextStep.firstOrNull { it.id == id }
            ?: st.inboxNextTurn.firstOrNull { it.id == id }
            ?: return "消息不存在：$id"
        // 先从队列摘掉：发送路径会在历史里落一条真正的 user 消息，
        // 若留在队列里，本轮结束后 drainNextTurn 会把同一段话再发一遍。
        st.inboxNextStep.removeAll { it.id == id }
        st.inboxNextTurn.removeAll { it.id == id }
        persistInbox(sid)
        pushInbox(sid)
        if (queued.text.isBlank()) return "这条消息是空的，已移除"
        if (st.isBusy || st.isStopping || hasActiveStream()) return "当前还在生成，先停止再发送"
        // 与 drainNextTurn 同一条路径：把队列项原样交给 innerSendMessage，由它在**确认发送**
        // 的那一刻补 user 气泡（前端没有参与这次发送）。
        // 不直接走前端 send()：那条路会再次入队/依赖输入框状态，与「队列里的消息」语义冲突。
        //
        // 必须把 queued 传下去（而不是只传正文）：目标轮的目标 id / revision / 轮次就在它身上，
        // 只传正文的话，手动发送会绕过准入栅栏——轮次不记账、complete/blocked 也失去授权。
        LogStore.i("INBOX", "待发消息手动发送 session=$sid len=${queued.text.length}")
        scope.launch {
            runCatching {
                // 附件（图片 / 引用文件）随消息一起带上，队列项里已经存好
                // refFileIds 是「引用文件」id 列表，可能为空：传 null 与传空列表语义相同，这里显式传
                innerSendMessage(
                    sid, queued.text, st.thinkingEnabled, false,
                    imageUrls = queued.imageUrls, refFileIds = queued.refFileIds, queued = queued
                )
            }.onFailure { LogStore.w("INBOX", "待发消息手动发送失败 session=$sid: ${it.message}") }
        }
        return ""
    }

    /**
     * 入队一条待发消息。返回空串表示成功，否则为错误信息。
     *
     * @param mode "queue" = 整轮结束后发；"steer" = 工具结果回传前拼进去发。
     */
    /**
     * 阶段 B：把 Agent 运行时通知写成 durable inbox 消息。
     *
     * 对齐 harness：忙时 inject(next-step, 不唤醒)，闲时 followup(next-turn, 唤醒)。
     * 这里暂仍保留原 AgentResultInbox/唤醒兼容（可由阶段 C 删除），但事实源开始转入 inbox。
     */
    private fun enqueueNotificationInbox(
        sid: String,
        text: String,
        source: com.mcp.core.chat.PendingMessageSource,
        summary: String,
        originId: String,
        notify: Boolean,
    ) {
        val st = stateFor(sid)
        val msg = com.mcp.core.chat.PendingMessage(
            id = java.util.UUID.randomUUID().toString(),
            text = text,
            createdAt = System.currentTimeMillis(),
            source = source,
            sourceSummary = summary,
            sourceOriginId = originId,
        )
        st.inboxNextStep.add(msg)
        persistInbox(sid)
        pushInbox(sid)
        LogStore.i("INBOX", "通知入队 session=$sid source=$source origin=$originId")
        // 闲时唤醒；忙时不抢当前轮发送权，通知在下一步 claim。
        if (notify && !st.isBusy && !st.isStopping && !st.isRegenerating) {
            com.mcp.agent.AgentAutoWake.requestWake(sid, text)
        }
    }

    @JavascriptInterface
    fun enqueueMessage(text: String, mode: String, attachmentsJson: String): String {
        val sid = currentSessionId ?: return "当前没有会话"
        val body = text.trim()
        if (body.isEmpty()) return "消息为空"
        val (images, files) = parseInboxAttachments(attachmentsJson)
        val msg = com.mcp.core.chat.PendingMessage(
            id = java.util.UUID.randomUUID().toString(),
            text = body,
            imageUrls = images,
            refFileIds = files,
            createdAt = System.currentTimeMillis(),
        )
        val st = stateFor(sid)
        if (mode == "steer") st.inboxNextStep.add(msg) else st.inboxNextTurn.add(msg)
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    /** 待发队列快照（插话在前，排队在后）。 */
    @JavascriptInterface
    fun listPendingMessages(): String {
        val sid = currentSessionId ?: return "[]"
        return inboxJson(sid).toString()
    }

    /** 删除一条待发消息（前端点 × 用）。 */
    @JavascriptInterface
    fun removePendingMessage(id: String): String {
        val sid = currentSessionId ?: return "当前没有会话"
        val st = stateFor(sid)
        val removed = st.inboxNextStep.removeAll { it.id == id } or
            st.inboxNextTurn.removeAll { it.id == id }
        if (!removed) return "消息不存在：$id"
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    /**
     * 切换一条待发消息的模式：queue（排队中）↔ steer（待插入）。
     *
     * 默认入队是 queue；用户点「插入」才变 steer。点下去就当场生效：本轮还有请求可发
     * （生成中由 claimSteeringInto 并进下一批工具续聊）时立即交付，本轮已收尾（生成结束、
     * 可以点「插入」的那一刻）则按「现在就发」走一轮真正的提问 —— 见 deliverSteer。
     * 旧版靠 drainNextTurn 在一轮结束时把它转回排队，结果是用户点了插入既没反应也没提示。
     */
    @JavascriptInterface
    fun setPendingMode(id: String, mode: String): String {
        val sid = currentSessionId ?: return "当前没有会话"
        val st = stateFor(sid)
        val fromStep = st.inboxNextStep.firstOrNull { it.id == id }
        val fromTurn = st.inboxNextTurn.firstOrNull { it.id == id }
        val msg = fromStep ?: fromTurn ?: return "消息不存在：$id"
        val wantSteer = mode == "steer"
        // 已经在目标队列里：幂等返回
        if (wantSteer && fromStep != null) return ""
        if (!wantSteer && fromTurn != null) return ""
        st.inboxNextStep.removeAll { it.id == id }
        st.inboxNextTurn.removeAll { it.id == id }
        if (wantSteer) {
            st.inboxNextStep.add(msg)
            // 正在生成：插话要**并进本轮下一次请求**（工具续聊或下一轮提问），所以先留在 step 队列里，
            // 由 claimSteeringInto 在拼请求时领走（它负责把这句话写进那一份快照）。
            // 这里绝不预先写进 openAIMessages：缓冲是跨轮累积的，写早了会改变本轮**下一次请求**
            // 的历史前缀，导致「工具结果之前突然多出一句用户发言」——模型会把它当成工具调用前就说过的话。
            if (st.isBusy || hasActiveStream()) {
                persistInbox(sid)
                pushInbox(sid)
                // 这里**不画气泡**：气泡要等到它真正随请求发出（claimSteeringInto）时才画。
                // 点插入就画的话，界面上它落在第 1 次工具调用之后，可模型要到第 3 次才看到它，
                // 用户看到的就是「插话排在前面、却后发生效」的错位。
                // 此刻的可见性回执由待发队列面板承担（那条消息会显示为「待插入」）。
                // 不打断正在跑的请求：插话只入队，交给**自然领取点**消费。
                //
                // 断开一轮代价很高：已花的算力、已经跑完的工具全部作废，收尾还会在界面上
                // 留下半截残骸（思考卡片、工具卡片），观感就是「同一件事做两遍」。
                // 而「下一次请求」其实总会出现，领取点只有两个、都在既有链路里：
                //  1. claimSteeringInto：拼请求时把 step 队列里的话并进本轮请求（工具续聊轮）；
                //  2. 收尾的 drainNextTurn：把还没被领走的用户插话搬进 next-turn，作为新一轮发出。
                // 因此这里只需把它留在 step 队列里，不做特判、更不主动打断。
                LogStore.i("INBOX", "插话入队，等下一次请求领取 session=$sid len=${msg.text.length}")
                return ""
            }
            // 本轮已收尾：没有可插的请求，当作「现在就发」开一轮真提问。
            return deliverSteer(sid)
        }
        st.inboxNextTurn.add(msg)
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    /** 清空待发队列。 */
    @JavascriptInterface
    fun clearPendingMessages(): String {
        val sid = currentSessionId ?: return "当前没有会话"
        val st = stateFor(sid)
        // 只清「用户写的」待发消息。后台通知（TASK_NOTICE / AGENT_NOTICE）与运行时上下文
        // 也排在同两条队列里，但它们不是用户能重打一遍的东西：一起清掉就等于把
        // 「任务已完成」这个事实从模型视野里永久删除，模型此后只能靠轮询猜。
        st.inboxNextStep.removeAll { it.source == com.mcp.core.chat.PendingMessageSource.USER ||
            it.source == com.mcp.core.chat.PendingMessageSource.QUEUE ||
            it.source == com.mcp.core.chat.PendingMessageSource.STEER }
        st.inboxNextTurn.removeAll { it.source == com.mcp.core.chat.PendingMessageSource.USER ||
            it.source == com.mcp.core.chat.PendingMessageSource.QUEUE ||
            it.source == com.mcp.core.chat.PendingMessageSource.STEER }
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    /**
     * 把插话队列消费进本轮请求（工具结果之后、发请求之前调用）。
     *
     * 每条插话作为**独立的 user 消息**追加，不与其他消息合并：
     * 合并会破坏 tool 消息的结构化关联，模型也分不清「哪句是工具结果、哪句是用户新要求」。
     * 本函数只做「把队列里的话搬进本轮请求」这一件事：不动历史、不伪造前端气泡。
     * 气泡与落盘由调用方按**后端能力**决定（见 deliverSteer）：能立刻续聊的后端才出气泡，
     * 不能的后端（DeepSeek 逆向 / Web 自动化）必须走排队 —— 否则就是「界面上有条发言、
     * 请求里却没有」的谎报。拆开之后调用方还能先试探条数，再决定要不要提交。
     *
     * @return 本轮并入的插话条数（0 = 队列本来就是空的）
     */
    private suspend fun claimSteeringInto(
        st: SessionState,
        sid: String,
        into: MutableList<com.mcp.llm.ChatMessage>,
    ): Int {
        // 请求正在成型：此刻请求里会带上的回执统统算「已处理」。
        // 必须在下面的 early return 之前：没有新回执时也要追平，否则收尾会一直以为
        // 「有回执没处理」而反复补唤醒（同一件事答两遍的真实现场）。
        // 放在函数最前而不是发送成功后：一到这里，这条请求的内容就已经定了，
        // 再往后失败/重试都只是重发同一份内容，不存在「模型没看到」。
        st.markNoticesHandled()
        if (st.inboxNextStep.isEmpty()) return 0
        val claimed = st.inboxNextStep.toList()
        st.inboxNextStep.clear()
        // 快照**追加**而不是覆盖：提问轮领过的那句也要拿到回执（它同样进了这一份请求），
        // 覆盖会让它在界面永远停在「排队中」，而模型其实早就看到了。
        st.steerRound.addAll(claimed)
        // 用户说过的话必须落盘：它就是一条历史消息，请求里那一条只能是它的派生**副本**。
        //
        // 旧实现把插话只塞进本轮临时列表（into），历史/磁盘一个字都不写。结果有两个，都已实测：
        //  1. 下一轮（或任何触发 seed 的路径：删除消息、切回会话、池冷重建）从历史重播缓冲时，
        //     这句话凭空消失 —— 请求流水里有、会话记录里没有，模型下个对话确实就「忘了」；
        //  2. 把它写进 st.openAIMessages 也不是解：那是跨轮增量缓冲，写进去没有任何代码摘除，
        //     下一轮会被整段重放、和同一句话再次配对，模型看到两遍并反复回到旧话题。
        // 唯一自洽的形状：进历史（吃 id/父子链/落盘），缓冲保持「由历史派生」这一条不变量。
        //
        // 落盘先于请求：三步在**同一把锁**内按序完成（分配 id/父链 → 写日志 → 写本轮临时列表），
        // 于是「请求里出现过 ⇒ 磁盘上一定留痕」。反序会重新造出「流水有、会话记录没有」。
        val tag = LocalStore.backendTag(auth.getBackend())
        val storedIds = ArrayList<String>(claimed.size)
        saveMutex.withLock {
            for (m in claimed) {
                // 机器写的回执与用户发言同一条落盘路径，差别只在来源元数据。
                val stored = persistSteerAsHistory(sid, st, m.text, tag, m.source)
                storedIds.add(stored.id)
                into.add(
                    com.mcp.llm.ChatMessage(
                        role = "user",
                        content = m.text,
                        imageUrls = m.imageUrls.takeIf { it.isNotEmpty() },
                        localId = stored.id,
                    )
                )
            }
        }
        // 快照换成「带落盘 id」的副本：收尾/补偿路径据此判重，不再靠正文比对。
        // PendingMessage 的字段是 val（它建模的是「用户写下的意图」，送达结果另存一列），
        // 因此整批替换，而不是就地回填。
        st.steerRound.clear()
        st.steerRound.addAll(claimed.mapIndexed { i, m -> m.copy(storedMessageId = storedIds[i]) })
        // 队列已摘空：立刻落盘 + 回推，前端那几条队列气泡随之消失。
        persistInbox(sid)
        pushInbox(sid)
        // 提问气泡的推送点就在这里——**领取即发出**。
        //
        // 旧实现在用户点「插入」的那一刻就把气泡画上去（见 setPendingMode），可那只是
        // 「记下了」，真正进请求要等到下一次拼请求。中间隔着工具执行、压缩等秒级甚至
        // 分钟级的时间，于是界面上它出现在第 1 次工具调用之后，模型却是第 3 次调用才
        // 看到它——用户看到的就是「我插的话排在前面，可它后来才生效」。
        // 现在统一到领取这一刻：气泡进 DOM 的顺序 == 它进请求的顺序。
        runCatching {
            for ((i, m) in claimed.withIndex()) {
                // 机器写的回执（任务通知 / 运行时上下文）不冒充用户气泡。
                if (isNoticeSource(m.source)) continue
                emitStream(sid, "user_bubble", JSONObject()
                    .put("content", m.text)
                    .put("steer", true)
                    .put("anchor_attached", true)
                    .put("anchorId", storedIds.getOrNull(i) ?: "")
                    .put("source", ""))
            }
        }
        LogStore.i("INBOX", "插话离开队列 session=$sid 条数=${claimed.size}")
        return claimed.size
    }
    
    /**
     * 给「本轮确实随请求发出去了图」的那几条 tool 结果盖上附图章。
     *
     * 为什么盖章必须在这里、而不是在工具返回时：
     *  - 工具返回时图只是**登记**在 [com.mcp.VisionImageInbox] 里，还没进任何请求。此时盖章就是
     *    对模型说一句尚未发生的话 —— 而这轮若不产生续聊（典型：`read_image` 藏在 run_code
     *    里，没有 tool_calls 可供续聊），图会被丢弃，章却留在历史里，模型下一轮据此凭空描述图片。
     *  - 本函数拿到的 [pending] 正是**这一次请求**将要附上的图，所以「盖章」与「发出去」是同一时刻。
     *
     * 落点选择：只盖本轮新增的那几条 tool 结果（从尾部往前找，遇到 user 消息即停）——
     * 上一轮的历史不该被这次附图中途改写。恰好有一张图对应一次调用时按位置点名
     * （[PendingImage.callSeq] 与工具结果里的 `call_seq` 对得上），否则盖在本轮最后一条 tool 上。
     *
     * @return 盖过章的缓冲副本 + 是否真的改动过（调用方据此决定要不要写回会话态）
     */
    private fun visionAttachmentMarks(
        buffer: List<com.mcp.llm.ChatMessage>,
        pending: List<com.mcp.VisionImageInbox.PendingImage>,
    ): VisionStamp {
        if (pending.isEmpty()) return VisionStamp(buffer, stamped = false)
        // 本轮 tool 结果的下标（从尾部数起到最近一条 user 消息为止）。
        val roundToolIdx = ArrayList<Int>()
        for (i in buffer.indices.reversed()) {
            val m = buffer[i]
            if (m.role == "user") break
            if (m.role == "tool") roundToolIdx.add(i)
        }
        if (roundToolIdx.isEmpty()) return VisionStamp(buffer, stamped = false)
        val targets = LinkedHashMap<Int, String>()   // 下标 → 工具名（盖哪个名字）
        if (roundToolIdx.size == pending.size) {
            for (k in roundToolIdx.indices) {
                val idx = roundToolIdx[roundToolIdx.size - 1 - k]
                val seq = pending[k].callSeq
                val name = toolNameForSeq(buffer, idx, seq) ?: "read_image"
                targets[idx] = name
            }
        } else {
            targets[roundToolIdx.first()] = "read_image"
        }
        val out = buffer.toMutableList()
        val attachments = ArrayList<Pair<String, String>>()
        for ((idx, name) in targets) {
            val m = out[idx]
            out[idx] = m.copy(content = withVisionAttachment(m.content ?: "", name))
            m.toolCallId?.takeIf { it.isNotBlank() }?.let { attachments.add(it to name) }
        }
        return VisionStamp(out, stamped = true, attachments = attachments)
    }

    /**
     * 在 tool 结果里找回「发起这次视觉调用的工具名」。
     *
     * 直接调用时结果正文就是 read_image 的信封（含 `call_seq`）；藏在 run_code 里的 PTC 子调用
     * 时，信封被包在 run_code 输出里 —— 对不上序号就退回 null，由调用方用默认名。
     */
    private fun toolNameForSeq(
        buffer: List<com.mcp.llm.ChatMessage>,
        idx: Int,
        seq: Long,
    ): String? {
        val content = buffer[idx].content ?: return null
        val here = content.indexOf("\"call_seq\":$seq")
        if (here < 0) return null
        // 信封里 description 字段就是这次调用的工具名（read_image 直接调用时即本工具；
        // run_code 子调用时被包在程序输出里，取不到就返回 null，由调用方用默认名）。
        val window = content.substring(maxOf(0, here - 400), here)
        return if (window.contains("read_image")) "read_image" else null
    }

    /** [visionAttachmentMarks] 的结果：缓冲副本 + 是否改动过。 */
    private data class VisionStamp(
        val messages: List<com.mcp.llm.ChatMessage>,
        val stamped: Boolean,
        /** 被盖章的 tool_call_id → 工具名；seed 重启后按它恢复同一份 tool 正文字节。 */
        val attachments: List<Pair<String, String>> = emptyList(),
    )
    /**
     * 把队列里那几条插话作为**新一轮提问**发出去（[deliverSteer] 在「本轮已收尾」时用）。
     *
     * 唯一的通道就是普通发送（[innerSendMessage]，prompt 传空）：
     *  - 提问正文由 [openAIRequest] 从 step 队列领走（[claimSteeringInto] 落历史 + 落盘 → 进请求），
     *    `prompt` 再传一遍就成了「同一句话说了两次」；
     *  - 历史落盘、本地 id、锚点、重新生成全部由发送通道负责。
     *
     * 失败不吞：渠道明确报错时 agent 已把话写进历史，吞掉异常就会让界面显示「已插入」而模型其实
     * 什么都没收到。这里把它记成错误并如实告诉前端。
     */
    private suspend fun sendBufferedUserTurn(sid: String) {
        try {
            innerSendMessage(sid, "", stateFor(sid).thinkingEnabled, false)
        } catch (t: java.util.concurrent.CancellationException) {
            throw t
        } catch (t: Throwable) {
            LogStore.e("INBOX", "插话作为新轮发出失败 session=$sid: ${t.message}")
            emitFor(sid, "error", JSONObject().put("message", "插话发送失败：${t.message ?: "未知错误"}"))
        }
    }

    /**
     * 兜住「已经离开队列、却没能走到历史落盘」的那几条插话。
     *
     * 主路径已经保证落盘先于请求（[claimSteeringInto] 在拼请求前就把插话写成历史消息并 append），
     * 本函数只覆盖**认领成功但请求没发出去**的窗口：用户在这一瞬间点停止、或上游直接失败收场。
     * 那几条此刻还在快照里、历史里没有，丢掉就又是「用户说过的话消失了」。
     *
     * 判据是**这条插话有没有落过盘**：认领时记下的 `storedMessageId` 在历史里已经存在 → 跳过
     * （主路径已写过，不能再追加一遍）；不存在才补。
     *
     * 快照在这一刻就摘掉（调用点是停止/收尾，幂等），补写本身跑在协程里：
     * 调用方 [stopStream] 是同步的 JS 桥入口，不能挂起等一次磁盘写。
     */
    private fun persistSteerRoundToHistory(st: SessionState, sid: String) {
        if (st.steerRound.isEmpty()) return
        val delivered = st.steerRound.toList()
        st.steerRound.clear()
        scope.launch {
            val written = ArrayList<ChatMessage>()
            saveMutex.withLock {
                for (m in delivered) {
                    val mid = m.storedMessageId
                    val already = mid != null && synchronized(historyLock) { st.history.any { it.id == mid } }
                    if (already) continue
                    written.add(persistSteerAsHistory(sid, st, m.text, LocalStore.backendTag(auth.getBackend())))
                }
            }
            if (written.isEmpty()) return@launch
            LogStore.i("INBOX", "补偿落盘未发出的插话 session=$sid 条数=${written.size}")
        }
    }
    /**
     * 为本轮已并入请求的插话补一条前端气泡（取「这一轮真正离开队列的那几条」）。
     *
     * 为什么气泡要延后到这里才发：气泡是「用户这句话已经进了模型上下文」的**回执**，
     * 不是「点了按钮」的回执。先发气泡、后构造请求，中间任何一步失败都会留下
     * 「界面上有条发言、请求里却没有」的谎报——那正是这次要根除的现象，不能再用另一种
     * 写法把它造出来。所以调用点必须在请求构造之后、紧邻发出之前。
     */
    private fun emitSteerBubbles(sid: String) {
        val st = stateFor(sid)
        // 发过就摘掉：steerRound 是「本轮已并入请求、等待回执」的快照，回执发出即完成使命。
        // 不摘的话 openAIRequest 与 continueOpenAI 会各发一遍——同一句话在界面出现两次气泡，
        // 而历史里只有一条（用户看到「我说了两遍、模型只答一遍」，比丢了更难解释）。
        // 只给「用户写的」补气泡。后台通知（TASK_NOTICE / AGENT_NOTICE）与运行时上下文
        // 也走同一条 claim 落历史的路径，但它们不是用户说的话：
        // 画成用户气泡会让用户困惑「我没发过这句」，而且与后台回执卡片重复。
        // 机器来源照样发（本事件还负责补 id / 接管轮次），只是带上 source 让前端画折叠卡。
        val bubbles = st.steerRound
        st.steerRound.clear()
        for (m in bubbles) {
            emitStream(sid, "user_bubble", JSONObject()
                .put("content", m.text)
                .put("steer", true)
                .put("anchor_attached", true)
                .put("source", if (isNoticeSource(m.source)) m.source.name.lowercase() else ""))
        }
    }

    /**
     * 交付一批插话（用户点「插入」的那一刻）。
     *
     * 语义分界，这是本轮修复的核心，不要再合并回去：
     *  - **生成本轮回答期间**点「插入」：这时马上要发下一次工具续聊，插话直接进会话缓冲，
     *    它会成为那次请求的一部分（正文就是用户这句话，与手打一句补充说明没有区别）。
     *  - **本轮已经收尾**点「插入」：没有可插的请求。诚实做法是让它**当即成为下一轮提问**
     *    （见 [sendBufferedUserTurn]）——历史里落一条真正的 user 消息，而不是伪造一条
     *    「已插入」的气泡。旧实现把它并进「本轮下一次工具续聊」，而那一刻根本没有续聊，
     *    于是它既不进请求也不落历史，界面还显示「待插入」（issue 里的原现象）。
     *  - **文本协议后端**（DeepSeek 逆向 / Web 自动化）本地没有可累积的 user 对话缓冲，
     *    插话到不了上游 —— 那里只能如实降级为排队，不能静默留在 step 队列里无人消费。
     *
     * @return 空串 = 已按上述语义交付（并入本轮 / 排成下一轮）；非空 = 人话错误，队列保持原样
     */
    private fun deliverSteer(sid: String): String {
        val st = stateFor(sid)
        if (st.inboxNextStep.isEmpty()) return ""
        // 正在生成中由调用方直接入缓冲（见 setPendingMode），不走本函数。
        // 走到这里的唯一前提是「本轮已收尾」，所以 isBusy 必须是空闲；仍在忙只可能是
        // 上一轮的收尾还没把发送权放掉 —— 这时直接开一轮会与它抢同一个会话，如实拒绝。
        if (st.isBusy || hasActiveStream()) return "上一轮还没收尾，请稍候再插入"
        val queued = st.inboxNextStep.toList()
        if (queued.all { it.text.isBlank() }) {
            st.inboxNextStep.clear()
            persistInbox(sid)
            pushInbox(sid)
            return ""
        }
        // 本轮已收尾：插话没有对象可插，但它必须**立刻就发** —— 走 [sendBufferedUserTurn]
        // 开一轮真正的提问，历史落盘 / 锚点 / 重新生成全部由发送通道负责。
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE || auth.getBackend() == BackendType.WEB_AUTOMATION) {
            // 文本协议后端没有可在本地累积的对话缓冲：把用户插话如实降级为排队，下一轮提问发出。
            // 后台通知不搬：它在 DeepSeek 路径本来就会拼进下一次 prompt，搬进 next-turn 会被
            // 当成一条用户提问整段发出去（还会补一条 user 气泡）。
            val userQueued = queued.filter {
                it.source == com.mcp.core.chat.PendingMessageSource.USER ||
                    it.source == com.mcp.core.chat.PendingMessageSource.QUEUE ||
                    it.source == com.mcp.core.chat.PendingMessageSource.STEER
            }
            st.inboxNextStep.clear()
            st.inboxNextStep.addAll(queued - userQueued.toSet())
            st.inboxNextTurn.addAll(queued)   // 前置：userQueued 已从 step 队列摘出，这里只搬用户那几条
            persistInbox(sid)
            pushInbox(sid)
            LogStore.i("INBOX", "文本协议后端无插话通道，已如实降级为排队 session=$sid 条数=${userQueued.size}")
            return ""
        }
        // 这几句话此刻**还没发**：它们在下面那一轮提问的请求构造处（openAIRequest →
        // claimSteeringInto）被领走 —— 那里会先落成历史消息 + 写日志，再进请求。
        // 旧实现在这里先把它们写进缓冲，等于让请求里出现一句「历史里没有」的话；
        // 缓冲的进程也可能与真正发请求的 ChatBridge 不是同一个（Web 桌面端）。
        persistInbox(sid)
        pushInbox(sid)
        LogStore.i("INBOX", "插话本轮已收尾，作为下一轮提问立刻发出 session=$sid 条数=${queued.size}")
        scope.launch {
            // 发送失败必须显形：队列里那几条是用户真说过的话，静默失败就等于把它咽掉。
            // 失败时把原话交还队列（而不是显示「已插入」再无声消失）。
            sendBufferedUserTurn(sid)
        }
        return ""
    }

    // ── 浏览器模式（WebApiServer）用的按 sid 版本 ──

    fun inboxJsonForWeb(sid: String): String = inboxJson(sid).toString()

    fun enqueueMessageForWeb(sid: String, text: String, mode: String, attachmentsJson: String): String {
        val body = text.trim()
        if (body.isEmpty()) return "消息为空"
        val (images, files) = parseInboxAttachments(attachmentsJson)
        val msg = com.mcp.core.chat.PendingMessage(
            id = java.util.UUID.randomUUID().toString(),
            text = body, imageUrls = images, refFileIds = files,
            createdAt = System.currentTimeMillis(),
        )
        val st = stateFor(sid)
        if (mode == "steer") st.inboxNextStep.add(msg) else st.inboxNextTurn.add(msg)
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    fun removePendingForWeb(sid: String, id: String): String {
        val st = sessionStates[sid] ?: return "会话不存在"
        val removed = st.inboxNextStep.removeAll { it.id == id } or
            st.inboxNextTurn.removeAll { it.id == id }
        if (!removed) return "消息不存在：$id"
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    fun setPendingModeForWeb(sid: String, id: String, mode: String): String {
        val st = sessionStates[sid] ?: return "会话不存在"
        val fromStep = st.inboxNextStep.firstOrNull { it.id == id }
        val fromTurn = st.inboxNextTurn.firstOrNull { it.id == id }
        val msg = fromStep ?: fromTurn ?: return "消息不存在：$id"
        val wantSteer = mode == "steer"
        if (wantSteer && fromStep != null) return ""
        if (!wantSteer && fromTurn != null) return ""
        st.inboxNextStep.removeAll { it.id == id }
        st.inboxNextTurn.removeAll { it.id == id }
        if (wantSteer) {
            st.inboxNextStep.add(msg)
            // 与手机桥同一条语义：生成中只排队，由拼请求处（claimSteeringInto）领进那一份快照；
            // 本轮已收尾则由 deliverSteer 当作「现在就发」开一轮真提问。
            if (st.isBusy || hasActiveStream()) {
                persistInbox(sid)
                pushInbox(sid)
                // 立刻补一条 steer 气泡：用户点了「插入」，队列条目随即从待发区消失，
                // 界面上若什么都不留，观感就是「插话没生效 / 消息丢了」。
                // 这只是**可见性回执**：落历史与并入请求仍由 claimSteeringInto 负责。
                emitStream(sid, "user_bubble", JSONObject()
                    .put("content", msg.text)
                    .put("steer", true)
                    .put("anchor_attached", true)
                    .put("source", ""))
                LogStore.i("INBOX", "生成中插入，已排队待并入下一次请求 session=$sid len=${msg.text.length}")
                return ""
            }
            return deliverSteer(sid)
        }
        st.inboxNextTurn.add(msg)
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    fun clearPendingForWeb(sid: String): String {
        val st = sessionStates[sid] ?: return "会话不存在"
        // 与 clearPendingMessages 同一口径：只清用户写的待发消息，后台通知保留。
        st.inboxNextStep.removeAll { it.source == com.mcp.core.chat.PendingMessageSource.USER ||
            it.source == com.mcp.core.chat.PendingMessageSource.QUEUE ||
            it.source == com.mcp.core.chat.PendingMessageSource.STEER }
        st.inboxNextTurn.removeAll { it.source == com.mcp.core.chat.PendingMessageSource.USER ||
            it.source == com.mcp.core.chat.PendingMessageSource.QUEUE ||
            it.source == com.mcp.core.chat.PendingMessageSource.STEER }
        persistInbox(sid)
        pushInbox(sid)
        return ""
    }

    /** 队列 JSON（push 与 pull 共用同一形状）。 */
    private fun inboxJson(sid: String): org.json.JSONArray {
        val st = sessionStates[sid] ?: return org.json.JSONArray()
        val arr = org.json.JSONArray()
        // 插话优先展示：它更「急」。
        // 后台通知（TASK_NOTICE / AGENT_NOTICE）与运行时上下文也排在这两条队列里，
        // 但它们不是「用户待发的消息」：放进队列气泡会出现一条删不掉、发不出去的条目。
        // 这里按 source 过滤，它们的可见形态是回执卡片。
        for (m in st.inboxNextStep) {
            if (m.source == com.mcp.core.chat.PendingMessageSource.TASK_NOTICE ||
                m.source == com.mcp.core.chat.PendingMessageSource.AGENT_NOTICE ||
                m.source == com.mcp.core.chat.PendingMessageSource.RUNTIME_CONTEXT
            ) continue
            arr.put(pendingJson(m, "steering"))
        }
        for (m in st.inboxNextTurn) {
            if (m.source == com.mcp.core.chat.PendingMessageSource.TASK_NOTICE ||
                m.source == com.mcp.core.chat.PendingMessageSource.AGENT_NOTICE ||
                m.source == com.mcp.core.chat.PendingMessageSource.RUNTIME_CONTEXT
            ) continue
            arr.put(pendingJson(m, "queued"))
        }
        return arr
    }

    /**
     * 单条待发消息的前端形状。
     *
     * `attachments` 让队列气泡也能画出附件胶囊（轮廓 / 名称 / 类型）：只给**概要**，
     * 刻意不下发 `url`（大图 base64 会把 inbox 事件撑爆，一条待发消息能到几 MB）。
     * 队列里的胶囊只需要「有个附件、长什么样」，真正的 url 等它发出去之后由消息气泡
     * 自己从消息记录里拿。
     */
    private fun pendingJson(m: com.mcp.core.chat.PendingMessage, mode: String): org.json.JSONObject {
        val o = org.json.JSONObject()
            .put("id", m.id).put("text", m.text).put("mode", mode)
            .put("createdAt", m.createdAt)
        val atts = org.json.JSONArray()
        for (u in m.imageUrls) atts.put(org.json.JSONObject().put("kind", "image"))
        for (id in m.refFileIds) atts.put(org.json.JSONObject().put("kind", "file").put("name", id))
        if (atts.length() > 0) o.put("attachments", atts)
        return o
    }

    /** 主动把队列推给前端（入队 / 删除 / 消费后都要推）。 */
    private fun pushInbox(sid: String) {
        try {
            emitFor(sid, "inbox", JSONObject().put("items", inboxJson(sid)))
        } catch (_: Exception) { /* 前端未就绪时静默，页面 ready 会自己 pull */ }
    }

    /** 把队列落盘到 ChatSession（低频操作，全量 load→save 可接受）。 */
    private fun persistInbox(sid: String) {
        val st = sessionStates[sid] ?: return
        runCatching {
            val tag = LocalStore.backendTag(auth.getBackend())
            val list = LocalStore.loadSessions(context, tag)
            val idx = list.indexOfFirst { it.id == sid }
            if (idx < 0) return@runCatching
            val newList = list.toMutableList()
            newList[idx] = newList[idx].copy(
                inboxNextTurn = st.inboxNextTurn.toList(),
                inboxNextStep = st.inboxNextStep.toList(),
            )
            LocalStore.saveSessions(context, tag, newList)
        }.onFailure { LogStore.w("INBOX", "队列落盘失败 sid=$sid: ${it.message}") }
    }

    /** 打开窗口时把落盘队列恢复到内存。 */
    fun applySessionInbox(
        sid: String,
        nextTurn: List<com.mcp.core.chat.PendingMessage>,
        nextStep: List<com.mcp.core.chat.PendingMessage>,
    ) {
        val st = stateFor(sid)
        st.inboxNextTurn.clear(); st.inboxNextTurn.addAll(nextTurn)
        st.inboxNextStep.clear(); st.inboxNextStep.addAll(nextStep)
        pushInbox(sid)
    }


        /**
         * 回填「当前选中的分支叶子」（打开会话时从 ChatSession 恢复）。
         *
         * 只是恢复选择，不重建上下文 —— 随后的历史装载会按它取链。
         */
        fun applySessionActiveLeaf(sid: String, leafId: String?) {
            val st = stateFor(sid)
            st.activeLeafId = leafId?.takeIf { it.isNotBlank() }
            healStaleLeaf(sid, st, "打开会话")
        }

        /**
         * 陈旧叶子自愈：叶子若停在「只有唯一孩子」的节点上，就沿唯一子链走到末端。
         *
         * ## 为什么每一次写叶子都要过一遍
         *
         * 有三条路径写 [SessionState.activeLeafId]，口径并不一致：
         *
         *  - 原生 advanceActiveLeaf：定稿后取**历史末条**，永远最新；
         *  - 原生 selectBranch：收前端推来的 id；
         *  - 前端 syncActiveBranchToNative：取「最后一条可见消息」。
         *
         * 第三条会**落后**：前端此刻的 messages 里可能还没有刚落盘的那条回复
         * （message_id 事件尚未处理完），于是它推来一个旧节点，把原生刚推进的叶子
         * **覆盖回去**。
         *
         * 真机实测（2026-12-01）：
         *   会话 fdc2753a：历史末条 36，落盘 active_leaf_id = 35   → 漏 1 条助手回复
         *   会话 b3476717：历史末条 725，落盘 active_leaf_id = 688 → 漏 37 条
         * 两条都是「叶子落后于真实链尾」，不是分叉。
         *
         * 所以自愈放在**所有写入口**上：只要从该节点出发只有一个孩子，那段就是追加
         * 延续而非分支，走到底没有歧义。真有分叉时孩子 ≥2，一步都走不动。
         */
        private fun healStaleLeaf(sid: String, st: SessionState, reason: String) {
            runCatching {
                val start = st.activeLeafId ?: return
                val healed = synchronized(historyLock) {
                    val childCount = HashMap<String, Int>()
                    val firstChild = HashMap<String, String>()
                    for (m in st.history) {
                        if (m.id.isBlank()) continue
                        val pid = m.parentId
                        if (pid.isNotBlank()) {
                            val n = (childCount[pid] ?: 0) + 1
                            childCount[pid] = n
                            if (n == 1) firstChild[pid] = m.id
                        }
                    }
                    var cur = start
                    var steps = 0
                    while (steps < st.history.size && childCount[cur] == 1) {
                        cur = firstChild[cur] ?: break
                        steps++
                    }
                    if (steps == 0) null else cur
                } ?: return
                if (healed != st.activeLeafId) {
                    LogStore.i(
                        "BRANCH",
                        "分支叶子陈旧（" + reason + "），沿唯一子链自愈 session=" + sid +
                            " " + start + " -> " + healed,
                    )
                    st.activeLeafId = healed
                    persistActiveLeaf(sid, healed)
                }
            }.onFailure { LogStore.w("BRANCH", "分支叶子自愈失败（已忽略）session=" + sid + ": " + it.message) }
        }
    
        /**
         * 把会话的「当前分支叶子」推进到刚定稿的那条消息。
         *
         * ## 为什么必须显式推进
         *
         * 历史是本地维护的树（appendTagged / finalizeAssistantLocked 都会给新消息挂 id 与父），
         * 但 activeLeafId 只在三条路径上被写：前端 switchBranch、重新生成、编辑重发。
         * **普通追问不会推进它** —— 于是它永远停在用户上次切分支那一刻的节点上。
         *
         * 后果（真机 2026-12-01 实测）：用户切过分支后继续正常聊天，落盘的
         * active_leaf_id 停在 23（一条 user），而历史末尾是 24（它的助手回复）。
         * 每次打开会话都按 23 取链 → 最后那条助手回复整条不进上下文 →
         * 问「看一下你上一条的回复是啥」，模型答不出来。
         *
         * 推进时机就在定稿之后：此刻新消息已经是这条链的末端。
         * 重新生成 / 编辑重发不走这里（它们自己把叶子设成锚点的父，等新回复定稿后再推进）。
         */
        private fun advanceActiveLeaf(sid: String, st: SessionState) {
            val leaf = synchronized(historyLock) {
                st.history.lastOrNull { it.id.isNotBlank() }?.id
            }
            if (leaf.isNullOrBlank() || st.activeLeafId == leaf) return
            st.activeLeafId = leaf
            persistActiveLeaf(sid, leaf)
        }
    /** 解析附件 JSON（[{url}] / [{refFileId}]）。失败按空处理，不阻塞入队。 */
    private fun parseInboxAttachments(json: String?): Pair<List<String>, List<String>> {
        if (json.isNullOrBlank()) return emptyList<String>() to emptyList()
        return runCatching {
            val arr = org.json.JSONArray(json)
            val images = mutableListOf<String>()
            val files = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                o.optString("url").takeIf { it.isNotBlank() }?.let { images.add(it) }
                o.optString("refFileId").takeIf { it.isNotBlank() }?.let { files.add(it) }
            }
            images to files
        }.getOrDefault(emptyList<String>() to emptyList())
    }

    /**
     * 主动把某会话的窗口选项推给前端（池化复用的页面不会重新 pull）。
     *
     * 事件形状与 [requestSessionOptions] 的返回值一致，前端 `applySessionOptions`
     * 两条路径共用同一套解析，不会出现「pull 得到、push 解析不了」。
     */

    /**
     * 把指定会话的**权威忙碌态**推给页面（池命中 / 页面复用后补状态）。
     *
     * 为什么需要「推」而不只是「拉」：
     *
     * 前端的 `syncBusyFromNative()` 挂在**页面脚本顶层**（pull-on-ready 那一段），
     * 只在 `loadUrl` 之后跑一次。而会话切换的**池命中**分支不重载页面 ——
     * 页面还是那张，JS 顶层的代码早跑完了。于是「切走再切回来」这条路，
     * 拉取永远不发生，界面上仍是「发送」按钮，而原生仍在生成。
     *
     * 真机现象就是这个：会话在跑、列表在转，回到聊天页却是发送 + 输入框可打字。
     * 所以池命中这条路径必须由原生主动推一次。
     *
     * 字段名与 [requestBusyState] 逐字一致（`busy` / `stopping`），前端一套解析吃两条通路。
     */

    /** 把当前真相推给所有已就绪页面（用于拿不到 sid 的路径）。 */
    private fun pushBusyStateToAll() {
        runCatching {
            for ((sid, st) in SessionStateStore.states) {
                emitFor(sid, "busyState", JSONObject()
                    .put("sessionId", sid)
                    .put("busy", st.isBusy)
                    .put("stopping", st.isStopping))
            }
        }
    }

    fun pushBusyState(sid: String) {
        try {
            val st = stateFor(sid)
            emitFor(sid, "busyState", JSONObject()
                    .put("sessionId", sid)
                .put("busy", st.isBusy)
                .put("stopping", st.isStopping))
        } catch (_: Exception) { /* 页面未就绪时静默 */ }
    }

    fun pushSessionOptions(sid: String) {
        try {
            emitFor(sid, "sessionOptions", JSONObject()
                .put("thinkingEnabled", stateFor(sid).thinkingEnabled)
                .put("searchEnabled", stateFor(sid).searchEnabled)
                // 与 [requestSessionOptions] 逐字段对齐：push 少给字段，池化复用的页面
                // 就会一直拿着上一次的可见性（搜索项、团队项都是这么丢的）。
                .put("searchAvailable", auth.getBackend() == com.mcp.core.llm.BackendType.DEEPSEEK_REVERSE)
                .put("teamEnabled", teamModeFor(sid))
                .put("teamAvailable", com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend()))
                .put("model", modelFor(sid)))
        } catch (_: Exception) { /* 前端未就绪时静默，页面 ready 会自己 pull */ }
    }

    /**
     * 删除会话时调用：清掉该会话的窗口级开关（推理 / 搜索）。
     *
     * 磁盘侧由 LocalStore.deleteSession 从 <tag>_sessions.json 里移除整条 ChatSession，
     * thinking_enabled 字段随之消失；这里只负责原生内存态，且与 [forgetSession] 的清理
     * 相互独立——两条删除路径（普通会话 / 合并未命名会话）都会走到这里。
     */
    fun clearSessionOptionsForDelete(sid: String) {
        val st = sessionStates[sid] ?: return
        st.thinkingEnabled = false
        st.searchEnabled = false
        st.lastThinkingEnabled = false
        st.model = ""
        st.modelProfileId = ""
    }

    /**
     * Tabs.openWindow 打开/切回某个会话时，把落盘的窗口级开关同步进 SessionState。
     *
     * 必须在页面 pull [requestSessionOptions] 之前调用（Tabs.openWindow 里紧接着
     * applySessionPreset 之后做），否则前端拉到的还是上一次的运行时值。
     */
    fun applySessionOptions(
        sid: String,
        thinking: Boolean,
        search: Boolean,
        model: String = "",
        modelProfileId: String = "",
        team: Boolean = false,
    ) {
        val st = stateFor(sid)
        st.model = model
        st.modelProfileId = modelProfileId
        st.thinkingEnabled = thinking
        st.searchEnabled = search
        // 团队开关同样按会话回填：池化页面与冷重建都靠这条路径恢复按钮状态。
        //
        // 用 seed 而不是 set：这条路径的输入是 Tabs.sessions 里那份**快照**，它落后于
        // 用户在输入区的操作（点开团队只落盘、不改内存列表）。用 set 就会拿陈旧值盖掉刚点的开关，
        // 真机症状正是「开了团队，切走再回来它就自己关了」。
        SessionStateStore.TeamModeRegistry.seed(sid, team)
        // 兼容旧的 lastThinkingEnabled：工具续聊 / 子 Agent 跟随等路径仍读它。
        // 两者语义已统一，统一在这里收口，避免两处各写一份又漂移。
        st.lastThinkingEnabled = thinking
    }

    /**
     * 当前会话此刻是否仍在生成（pull-on-ready）。
     *
     * 为什么需要它：前端会在一堆场景下把 busy 复位成 false —— 切会话的 clear、
     * 迟到的 done、页面重建。而这些场景**都可能正好撞上一个还在跑的后台轮**：
     * 那时原生 SessionState.isBusy 仍是 true、正文还在往里流，界面上却是「发送」按钮、
     * 输入框也能打字，用户以为没在跑，点一下就是「上一条消息尚未完成」。
     *
     * 早先只有「切会话」这一条路径补了状态（Tabs.openWindow 里设 chatBridge.isBusy），
     * 页面自愈重建、池命中、WebView 渲染进程被回收后重载都没有 —— 于是同一个 bug 换条路径又出现。
     * 这里给前端一个**随时可问**的权威来源，让它自己在每个可能误复位的时刻校一次。
     *
     * 判据与发送时的 claimSend 同源（都是 SessionState.isBusy），不另造一份。
     *
     * @return {"busy": bool, "stopping": bool}；无会话时 busy=false。
     */
    @JavascriptInterface
    fun requestBusyState(): String = try {
        val sid = currentSessionId ?: return """{"busy":false,"stopping":false}"""
        val st = state(sid)
        JSONObject()
            .put("busy", st?.isBusy == true)
            .put("stopping", st?.isStopping == true)
            .toString()
    } catch (_: Exception) { """{"busy":false,"stopping":false}""" }

    @JavascriptInterface
    fun requestTokenConfig(): String = try {
        buildTokenConfig().toString()
    } catch (_: Exception) { "{}" }

    // ── 历史分页 API（显示层分页，LLM 层不变）────────────────────────────────
    // 前端初始只加载最近 [HISTORY_PAGE_SIZE] 条消息，向上滚动再按 offset 加载更早的一批；
    // openAIMessages / LLM 上下文策略与本地完整历史不变，仅 WebView 视图层按需渲染。
    // 数据源：优先 st.history（内存缓存），未加载时回退磁盘（LocalStore.loadMessages）。
    //   内存路径避免每次分页都读 JSONL，磁盘路径保证冷启动 / 内存淘汰后仍能分页。

    /** 分页粒度：前端初次拉取与每页向上加载的条数。 */
    private val HISTORY_PAGE_SIZE: Int get() = 50

    /**
     * Token 看板显示条数：**只保留最新 10 条**。
     *
     * 这是产品语义（看板是「最近发生了哪几轮」的速览），不是分页粒度：
     * 首屏推 10 条；更早的记录通过「加载更早」按钮按 seq 往前拉，但前端列表**始终只渲染
     * 最新 10 条**（见 chat.html / chat_desktop.html 的 trimTokenLogList）。
     * 原值 50 会让看板 DOM 与 JS 列表无界增长。
     */
    private val TOKEN_FLOW_PAGE_SIZE: Int get() = 10

    /**
     * 前端拉取当前会话 id（供调用 [getMessagesPage] / [getTokenFlowPage] 时定位会话）。
     * ChatBridge 在单例下由 Tabs.openWindow 设置 currentSessionId；此处仅做只读返回。
     * 注意：不能命名为 getCurrentSessionId()，否则与属性 currentSessionId 的 getter 冲突。
     */
    @JavascriptInterface
    fun getCurrentSessionIdForJs(): String = currentSessionId ?: ""

    /**
     * 当前会话在**页面**上的标记（见 [SessionState.pageToken]）。
     *
     * 页面把它连同 `window.__currentSessionId` 一起记下；之后问 [sessionIdForPage] 必须带上它，
     * 才能区分「页面手里那个 id 仍然属于当前会话」与「会话已经被切走、页面还是旧的」。
     */
    @JavascriptInterface
    fun currentSessionTokenForJs(): String = currentSessionId?.let { stateFor(it).pageToken } ?: ""

    /** 指定会话的页面 token（Tabs 注入历史时写进 `window.__sessionToken`）。 */
    internal fun sessionTokenFor(sid: String): String = stateFor(sid).pageToken

    /**
     * 页面请求「把最新历史重灌一遍」。池化复用的页面切了会话却还显示旧内容时由前端调用。
     *
     * 不存在的话前端只能二选一：要么拿旧气泡继续聊（消息归到错的会话），要么把旧内容当新会话的。
     * 这里把请求转给宿主（Tabs 负责真正读盘 + evalFor），原生侧不自己拼历史 JSON ——
     * 那套分页 / PTC sidecar 装配只应该有一份实现。
     */
    @JavascriptInterface
    fun reloadHistoryForPage(sid: String) {
        if (sid.isEmpty() || sid != currentSessionId) return
        onReloadHistoryRequest?.invoke(sid)
    }

    /** 宿主注入：重灌某会话的历史到页面（Tabs.loadHistoryIntoWeb）。 */
    var onReloadHistoryRequest: ((String) -> Unit)? = null

    /**
     * 页面上报「我按这个会话算」。原生据此把焦点切回去 —— 只有在页面确实属于该会话时才会被接受。
     *
     * 存在的理由：页面被池化复用到另一个窗口时，`window.__currentSessionId` 是它自己的会话，
     * 而 ChatBridge.currentSessionId 可能已经指向别处；发送前先把两边对齐，附件才不会记到错的会话上。
     * 传入的 token 与 [SessionState.pageToken] 不一致就当没发生（页面拿的是过期 token）。
     *
     * @return 实际生效的会话 id；拒绝时返回空串。
     */
    @JavascriptInterface
    fun bindPageSession(sid: String, token: String): String {
        if (sid.isEmpty()) return ""
        val st = stateFor(sid)
        if (token.isEmpty() || token != st.pageToken) {
            LogStore.w("SESS", "页面会话绑定被拒 sid=$sid token=${token.take(8)}")
            return ""
        }
        if (currentSessionId != sid) {
            LogStore.i("SESS", "页面会话与原生焦点不一致，按页面切回 sid=$sid（原=${currentSessionId ?: "<null>"}）")
            currentSessionId = sid
        }
        return sid
    }

    /**
     * 前端诊断日志出口：JS 侧的 `console.log` 在真机上取不到（需要 eruda），
     * 排查「数据到了却没渲染」这类问题时完全没有证据。这里让页面能把关键节点直接写进 LogStore，
     * 日志页与 logcat 都能看到（tag 统一前缀 `JS_`，便于过滤）。
     */
    @JavascriptInterface
    fun jsLog(tag: String, msg: String) {
        runCatching { LogStore.d("JS_" + tag.take(24), msg.take(500)) }
    }

    /**
     * 本页视角下的会话 id —— **专门为「页面自己是谁」这个问题提供**。
     *
     * 与 [getCurrentSessionIdForJs] 的区别（这是看板冷启动空白的根因）：
     * `currentSessionId` 是 ChatBridge 的**实例字段**，代表「本实例前台焦点」，
     * 页面初始化那一刻它往往还没被 Tabs.openWindow 赋值（loadUrl 早于赋值），
     * 于是所有依赖它的拉取（看板流水 / 概览数字）拿到空串后直接 return，
     * 而历史消息走的是 evalFor(sid, ...) 的**显式** sid，所以历史正常、看板空白。
     * 表现就是：进会话看板全空，发一条消息后新一轮 tokenFlow 推过来才「恢复」。
     *
     * 这里改为「本实例前台会话 → 否则退回进程内最近活跃的会话」，保证冷启动首帧也有值。
     *
     * @param token 页面手上那个 token（`window.__sessionToken`）。与 [SessionState.pageToken]
     *   一致才说明「页面以为自己属于当前会话」这件事仍然成立；不一致（会话刚被切走、页面还是旧
     *   会话的内容）就返回空串，让前端重新问一次并**先切回页面自己的会话**再发。
     *   这条判据不是锦上添花：附件与 user 气泡都按这个 id 归属，错了就是「发了张图，会话记录里
     *   没有、模型也没看到」，而输入框已经清空。
     */
    @JavascriptInterface
    fun sessionIdForPage(token: String? = null): String {
        val sid = currentSessionId ?: return SessionStateStore.states.keys.lastOrNull() ?: ""
        // 页面没带 token（老页面 / 冷启动首帧）→ 仍按旧语义返回，不能把看板打空。
        if (token.isNullOrEmpty()) return sid
        return if (token == stateFor(sid).pageToken) sid else ""
    }

    // ───────────────────────── 分支选择状态持久化（◀ 分支 k/N ▶ 箭头） ─────────────────────────

    /**
     * 前端保存当前会话的分支选择状态（分叉点 ◀/▶ 箭头选中的分支）。
     *
     * 前端 `activeTurn` / `userSwitched` 原本只活在 WebView 内存：切走或重启后回退到
     * 「最新一轮」，用户手动切到的旧分支丢失。这里按会话落盘，[loadBranchState] 回填。
     *
     * @param json 形如 `{"activeTurn":{"<pid>":1},"userSwitched":{"<pid>":true}}`
     */
    @JavascriptInterface
    fun saveBranchState(json: String) {
        val sid = currentSessionId ?: return
        val tag = LocalStore.backendTag(auth.getBackend())
        LocalStore.saveBranchState(context, tag, sid, json)
    }


        /**
         * 切换当前会话的选中分支（前端点「◀ 分支 k/N ▶」时调用）。
         *
         * 只记选择、不改历史：旧分支仍在磁盘上，随时能切回来。下一次发消息时
         * [seedOpenAIMessages] 会按新的 activeLeafId 取链重建上下文，模型立刻按新分支继续。
         *
         * @param leafId 目标分支的叶子消息 id（本地 id）；空串 = 清空选择（回到末尾那条所在的支）
         */
        @JavascriptInterface
        fun selectBranch(leafId: String?) {
            val sid = currentSessionId ?: return
            val st = stateFor(sid)
            val target = leafId?.takeIf { it.isNotBlank() }
            if (st.activeLeafId == target) return
            val prevLeaf = st.activeLeafId
            st.activeLeafId = target
            persistActiveLeaf(sid, target)
            // 前端推来的叶子可能**落后**（它的 messages 里还没有刚落盘的回复），
            // 不修就会把原生刚推进的叶子覆盖回去、下一轮少喂几条。见 healStaleLeaf。
            healStaleLeaf(sid, st, "selectBranch")
            // ⚠️ 「叶子变了」≠「换了分支」：前端每次重算可见性都会把最后一条可见消息推过来，
            // 新 user 消息只是上一条 final answer 的后代 ⇒ 同一条链 ⇒ 不重铺（见 BranchLeafGuard）。
            val newLeaf = st.activeLeafId
            if (prevLeaf != null && newLeaf != null &&
                BranchLeafGuard.isDescendant(historySnapshot(st), prevLeaf, newLeaf)
            ) {
                LogStore.i("BRANCH", "叶子沿同一条链前移（$prevLeaf → $newLeaf），不重铺 session=$sid")
                return
            }
            // 选择变了，上下文必须跟着换：否则下一次请求还带着旧分支的内容。
            // seed 只读历史不动历史，切分支不产生任何写入。
            seedOpenAIMessages(sid)
            LogStore.i("BRANCH", "切换选中分支 session=$sid leaf=${target ?: "<末尾>"}")
        }
    
        /** 当前选中分支的叶子 id（前端加载后对齐 UI 用）；空串 = 未指定。 */
        @JavascriptInterface
        fun getActiveBranchLeaf(): String = state(currentSessionId)?.activeLeafId ?: ""
    
    /** 读取当前会话的分支选择状态；无则返回空串（前端按默认「最新」处理）。 */
    @JavascriptInterface
    fun loadBranchState(): String {
        val sid = currentSessionId ?: return ""
        val tag = LocalStore.backendTag(auth.getBackend())
        return LocalStore.loadBranchState(context, tag, sid)
    }

    /** 按指定会话 id 保存分支状态（WebApiServer 浏览器模式用；不受 currentSessionId 影响）。 */
    fun saveBranchStateFor(sid: String, json: String) {
        if (sid.isBlank()) return
        val tag = LocalStore.backendTag(auth.getBackend())
        LocalStore.saveBranchState(context, tag, sid, json)
    }

    /** 按指定会话 id 读取分支状态（WebApiServer 浏览器模式用）。 */
    fun loadBranchStateFor(sid: String): String {
        if (sid.isBlank()) return ""
        val tag = LocalStore.backendTag(auth.getBackend())
        return LocalStore.loadBranchState(context, tag, sid)
    }

    /** 某会话的消息总数（含 system/工具消息）。用于前端判断是否还有更早历史可加载。 */
    @JavascriptInterface
    fun getMessageCount(sessionId: String): Int {
        val st = stateFor(sessionId)
        synchronized(historyLock) {
            if (st.history.isNotEmpty()) return st.history.size
        }
        val tag = LocalStore.backendTag(auth.getBackend())
        return runCatching { LocalStore.loadMessages(context, tag, sessionId).size }.getOrDefault(0)
    }

    /**
     * 分页拉取某会话的 [limit] 条历史（按 offset 从新到旧倒数第 offset 条开始）。
     *
     * 返回 JSON：{"messages": [...], "total": N, "offset": Int, "limit": Int, "hasMore": Boolean}。
     * 前端把 messages 追加到 DOM 顶部并平移现有消息索引（详见 chat.html 的 onHistory 分页路径）。
     * [offset] = 从最新一条往回数第几条（0 = 最新一批，50 = 更早的 50 条…）。
     */
    @JavascriptInterface
    fun getMessagesPage(sessionId: String, offset: Int, limit: Int): String =
        historyPageJson(sessionId, offset, limit, beforeId = null)

    /**
     * 按锚点取**更早**的历史消息（上拉分页的首选路径）。
     *
     * 与 [getMessagesPage] 的 offset 口径区别：offset 是「从末尾倒数」，翻页期间会话
     * 只要继续增长（正常聊天的新消息、流式回复落盘），同一个 offset 返回的窗口就会
     * 向新方向漂移、与已加载页重叠；前端把重叠消息再次注册成同 id 节点 → `turnsOf`
     * 判出「同父多轮」→ 每个气泡凭空长出「分支 2/2」。
     * 锚点口径取「[beforeId] 那条之前的一页」，边界由 id 决定，与 total 增长无关。
     */
    @JavascriptInterface
    fun getMessagesBefore(sessionId: String, beforeId: String, limit: Int): String =
        historyPageJson(sessionId, 0, limit, beforeId = beforeId)

    /** 供 WebApiServer 的 HTTP 分页接口使用（不受 currentSessionId 影响，支持锚点口径）。 */
    fun getMessagesPageBefore(sessionId: String, offset: Int, limit: Int, beforeId: String?): String =
        historyPageJson(sessionId, offset, limit, beforeId)

    private fun historyPageJson(sessionId: String, offset: Int, limit: Int, beforeId: String?): String {
        try {
            val st = stateFor(sessionId)
            val tag = LocalStore.backendTag(auth.getBackend())
            val all: List<ChatMessage>
            // PTC 子调用只存在于磁盘日志里（内存 history 是领域模型，不带展示字段）。
            // 与消息取自同一次扫描：分两次读会拿到两份不一致的快照，白解码一遍整份日志。
            val ptcCalls: Map<String, List<com.mcp.data.persistence.PtcToolPayload>>
            synchronized(historyLock) {
                if (st.history.isNotEmpty()) {
                    all = st.history.toList()
                    ptcCalls = runCatching { LocalStore.loadHistory(context, tag, sessionId).ptcCalls }
                        .getOrDefault(emptyMap())
                } else {
                    val hist = runCatching { LocalStore.loadHistory(context, tag, sessionId) }
                        .getOrNull()
                    all = hist?.messages ?: emptyList()
                    ptcCalls = hist?.ptcCalls ?: emptyMap()
                }
            }
            return messagesPageJson(
                all, offset.coerceAtLeast(0), limit.coerceAtLeast(1), ptcCalls, beforeId,
            )
        } catch (_: Exception) {
            return JSONObject().put("messages", JSONArray()).put("total", 0).toString()
        }
    }

    /** 「展开全文」单次最多回吐的字符数：外置原文可能几十 MB，无上限地塞进 WebView 等于把 OOM 再演一遍。 */
    private val spillViewMaxChars = 256 * 1024

    /**
     * 取回落盘层外置的工具原文（见 [com.mcp.data.persistence.SessionLogShrink]）。
     *
     * 历史里的超长工具输出在写盘时被换成了「引用串 + 1.2 KB 预览」，前端默认只渲染预览，
     * 用户点「展开全文」时才走这里。超过 [spillViewMaxChars] 的部分会被截断（前端有提示）。
     *
     * 归属校验：引用串里的目录必须属于 [sessionId]，防止拿别的会话的引用串越权读取。
     *
     * @return 原文（超限已截断）；引用无效、不属于该会话、或文件已清理时返回空串。
     */
    @JavascriptInterface
    fun getSpill(sessionId: String, reference: String): String {
        return try {
            val tag = LocalStore.backendTag(auth.getBackend())
            val expectedDir = com.mcp.data.persistence.SessionLogShrink.spillRelDir(tag, sessionId)
            if (!reference.contains(expectedDir + "/")) {
                ""
            } else {
                LocalStore.loadSpill(context, tag, reference, spillViewMaxChars) ?: ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 把全量历史列表按 [offset]（从新到旧倒数）+ [limit] 切片并序列化成前端 onHistory 可用的
     * JSON payload（格式与 Tabs.messagesToHistoryJson 完全一致，见 Tabs.kt）。
     */

    private fun messagesPageJson(
        all: List<ChatMessage>,
        offset: Int,
        limit: Int,
        ptcCalls: Map<String, List<com.mcp.data.persistence.PtcToolPayload>> = emptyMap(),
        beforeId: String? = null,
    ): String {
        val total = all.size
        // 切片口径见 [com.mcp.core.chat.HistoryPage]：优先按锚点（已加载的最老消息 id），
        // 这样翻页期间会话增长也不会让窗口漂移、与上一页重叠（重叠会被前端当成「分支 2/2」）。
        // 锚点不在历史里（消息被删 / 分支重建）时直接返回空窗口：退回 offset 口径会把
        // 「最新一页」再发一遍，前端去重后一条也插不进去，滚动时反复请求同一页。
        val win = if (!beforeId.isNullOrBlank()) {
            com.mcp.core.chat.HistoryPage.byAnchor(all, beforeId, limit)
                ?: com.mcp.core.chat.HistoryPage.Window(total, total, false)
        } else {
            com.mcp.core.chat.HistoryPage.byOffset(total, offset, limit)
        }
        val start = win.start
        val end = win.end
        val slice = if (start < end) all.subList(start, end) else emptyList()
        val arr = JSONArray()
        for (m in slice) {
            val obj = JSONObject()
                .put("isUser", m.isUser)
                .put("content", m.content)
                .put("thinking", m.thinking)
                // 日志里存的就是**本地 id**（写入时按当时的偏移换算过），原样交给前端
                .put("id", m.id)
                .put("parentId", m.parentId)
                // 来源（空串 = 用户亲手打的）：前端据此把后台回执渲染成折叠卡，
                // 而不是一条以用户身份说话的普通气泡。
                .put("source", m.source)
            m.toolCall?.let { tc ->
                obj.put("toolCall", JSONObject()
                    .put("id", tc.id)
                    .put("name", tc.name)
                    .put("arguments", tc.arguments)
                    .put("result", tc.result))
            }
            // PTC 子调用：折叠在消息事件上的旁路数据（v2）。宿主通常是 run_code 卡片（一次程序
            // 运行就是卡片里那一次调用），也可能是普通助手消息（v1 折叠兜底），两者都要带上。
            // ⚠️ 键是 m:<id>（见 PersistenceCoordinator.ptcMsgKey）—— 裸 m.id 永远取不到，
            // 分页历史（上拉加载更早）会丢 ptcCalls。
            val ptc = ptcCalls[com.mcp.data.persistence.ptcMsgKey(m.id)]
            if (!ptc.isNullOrEmpty()) obj.put("ptcCalls", ptcCallsJson(ptc))
            arr.put(obj)
        }
        return JSONObject()
            .put("messages", arr)
            .put("total", total)
            .put("offset", offset)
            .put("limit", limit)
            // 窗口越过最旧一条时切片为空：必须报 hasMore=false，
            // 否则前端拿到「空列表 + hasMore=true」的矛盾元数据。
            .put("hasMore", win.hasMore)
            .toString()
    }

    /** PTC 子调用列表 → 前端卡片用的 JSON（见 chat.html 的 renderHistoryPtcCalls）。 */
    internal fun ptcCallsJson(calls: List<com.mcp.data.persistence.PtcToolPayload>): JSONArray {
        val arr = JSONArray()
        for (c in calls) {
            arr.put(
                JSONObject()
                    .put("name", c.name)
                    .put("description", c.description)
                    .put("arguments", c.arguments)
                    .put("result", c.result)
                    .put("error", c.error ?: JSONObject.NULL)
                    .put("durationMs", c.durationMs)
                    .put("depth", c.depth)
            )
        }
        return arr
    }

    /** Token 流水总条数。无流水返回 0。 */
    @JavascriptInterface
    fun getTokenFlowCount(sessionId: String): Int {
        val tag = LocalStore.backendTag(auth.getBackend())
        // count() 只顺序扫字节数换行，不构造任何行字符串。
        // 原实现走 loadTokenFlow.size —— 为了拿一个计数把整个文件读成 List<String>。
        return runCatching {
            com.mcp.data.TokenFlowStore(context, tag, sessionId).count()
        }.getOrDefault(0)
    }

    /**
     * 分页拉取 Token 流水：取 **seq < [beforeSeq]** 的最新 [limit] 条（最新的在前）。
     *
     * 为什么用 seq 而不是 offset：容量淘汰会删掉最老的分片，全局行号随之**整体前移**，
     * 拿 offset 翻页会重复或漏条；seq 是写入时定死的会话内单调值，淘汰不影响它。
     * [beforeSeq] <= 0 表示从最新开始（首屏）。
     *
     * 返回 JSON：{"entries": [...], "total": N, "limit": Int, "hasMore": Boolean,
     *            "oldestSeq": Long, "bytes": Long, "maxBytes": Long}。
     * 与 [getMessagesPage] 对称——restoreTokenFlow 只推最近一页，前端滚到顶部再拉更早。
     */
    @JavascriptInterface
    fun getTokenFlowPage(sessionId: String, beforeSeq: Long, limit: Int): String {
        try {
            val tag = LocalStore.backendTag(auth.getBackend())
            val store = com.mcp.data.TokenFlowStore(context, tag, sessionId)
            val lines = store.pageBefore(beforeSeq.takeIf { it > 0 }, limit)
            val arr = JSONArray()
            for (line in lines) {
                runCatching {
                    // 同 restoreTokenFlow：字节级剥掉 reqText/respText 再解析（不 JSONObject(整行)）
                    val e = JSONObject(com.mcp.data.TokenFlowStore.stripBigFields(line))
                    arr.put(e)
                }
            }
            // 一次快照取齐所有元信息：count/bytes/oldestSeq 各自都会重扫目录，
            // 分开调就是 4 遍全目录扫描（每遍都要逐字节数换行）。
            val stats = store.stats()
            LogStore.d("TOKEN_API", "getTokenFlowPage sid=$sessionId beforeSeq=$beforeSeq limit=$limit rows=${lines.size} total=${stats.count}")
            // 还有更早的：本页取满了，且本页最老那条之上仍有未被淘汰的数据。
            val lastSeq = lines.lastOrNull()?.let { seqOf(it) } ?: 0L
            return JSONObject()
                .put("entries", arr)
                .put("total", stats.count)
                .put("limit", limit)
                .put("bytes", stats.bytes)
                .put("maxBytes", stats.keepLines)
                .put("hasMore", lines.size >= limit && lastSeq > stats.oldestSeq)
                .put("oldestSeq", stats.oldestSeq)
                .toString()
        } catch (_: Exception) {
            return JSONObject().put("entries", JSONArray()).put("total", 0).toString()
        }
    }

    /** 从一行流水 JSON 里取 seq（取不到给 0，前端据此退化为「不显示」而不是错位）。 */
    private fun seqOf(line: String): Long {
        // 行首扫描（不 JSONObject(整行)）：seq 是写入方放在最前面的字段，
        // 解析 2.3 MB 的整行只为一个数字不值得（restoreTokenFlow 已改字节级剥离，这里同理）。
        val at = line.indexOf("\"seq\":")
        if (at < 0 || at > 256) return 0L
        var i = at + 6
        while (i < line.length && line[i] == ' ') i++
        val start = i
        while (i < line.length && line[i] in '0'..'9') i++
        if (i == start) return 0L
        return line.substring(start, i).toLongOrNull() ?: 0L
    }
    /**
     * 按 **seq** 取回某条 Token 流水的完整原文（含 reqText/respText 原始报文）。
     * 分页/恢复 payload 已剥离这两个大字段，前端「查看」详情弹窗按 seq 在此按需拉取。
     * 运行在 WebView 的 JS 桥线程（非主线程），耗时不会卡 UI。
     *
     * 已淘汰的 seq 返回 {"gone": true}：前端据此提示「该条已被容量淘汰」，
     * 而不是像行号那样悄悄取到**别的轮次**的报文（那比报错更糟）。
     */
    @JavascriptInterface
    fun getTokenFlowDetail(sessionId: String, seq: Long): String {
        return try {
            val tag = LocalStore.backendTag(auth.getBackend())
            // 只读这一行：原实现先把整个文件 readLines 进内存再取下标，
            // 单会话流水数百 MB 时点一次「查看」就 OOM（实测 growth limit 512MB 已崩过）。
            val line = com.mcp.data.TokenFlowStore(context, tag, sessionId).findBySeq(seq)
            if (line == null) "{\"gone\":true}" else line.trim().ifEmpty { "{}" }
        } catch (_: Exception) { "{}" }
    }

    /**
     * 清空某会话的全部请求流水（删除该会话目录下所有体积分片 + 旧格式文件）。
     * 返回 {ok: true} 或 {ok: false, error: ...}。
     */
    @JavascriptInterface
    fun clearTokenFlow(sessionId: String): String {
        return try {
            val sid = sessionId.trim().ifEmpty { currentSessionId ?: "" }
            if (sid.isEmpty()) {
                JSONObject().put("ok", false).put("error", "sessionId 为空").toString()
            } else {
                val tag = LocalStore.backendTag(auth.getBackend())
                val store = com.mcp.data.TokenFlowStore(context, tag, sid)
                store.deleteAll()
                // 旧格式文件新代码不再读，但删会话/清流水时顺手带走，
                // 否则那种几百 MB 的历史文件会永久留在磁盘上。
                com.mcp.data.TokenFlowStore.deleteLegacyTokenFlowFiles(context, tag, sid)
                // 账本文件（<tag>_ledger_<sid>.json）**刻意不删**：
                // 累计是用户长期看的参考值，清掉明细小票不该把总账也抹了。
                // 只有「删会话」才会连账本一起删（见 LocalStore.deleteSession 走 deleteRecursively）。
                JSONObject().put("ok", true).put("sessionId", sid).toString()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "clear failed").toString()
        }
    }

    /** 当前后端手填的上下文窗口（tokens）；0 = 未配置（压缩内部再按模型表兜底）。 */
    private fun configuredContextWindow(): Int = when (auth.getBackend()) {
        BackendType.DEEPSEEK_REVERSE -> auth.getDeepSeekContextWindow()
        BackendType.LITERT -> auth.getLiteRtMaxTokens()
        BackendType.MNN -> auth.getMnnMaxOutput()
        else -> auth.getOpenAIContextWindow()
    }

    /** 当前后端手填的最大输入（tokens）；0 = 不限制。 */
    private fun configuredMaxInput(): Int = when (auth.getBackend()) {
        BackendType.DEEPSEEK_REVERSE -> auth.getDeepSeekMaxInput()
        BackendType.LITERT -> auth.getLiteRtMaxInput()
        BackendType.MNN -> auth.getMnnMaxOutput()
        else -> auth.getOpenAIMaxInput()
    }

    /** 当前后端的模型名（OpenAI = active profile 模型；DeepSeek = 固定 deepseek-chat 供窗口表匹配）。 */
    private fun configuredModel(): String = when (auth.getBackend()) {
        BackendType.DEEPSEEK_REVERSE -> "deepseek-chat"
        // 本地模型不参与云端窗口表匹配：窗口已由用户显式配置
        BackendType.LITERT -> auth.getLiteRtModelLabel()
        BackendType.MNN -> auth.getMnnModelLabel()
        // 压缩阈值按窗口模型推断窗口大小：用全局默认会让阈值与真实请求模型对不上。
        else -> modelFor(currentSessionId)
    }

    /**
     * 本轮请求的**输出预算**（token）：压缩阈值必须给它留位置。
     *
     * 输入卡在窗口 0.8 处时，再加上一份完整输出就会超出窗口，provider 直接以
     * finish_reason=length 截断——内容丢了，且不是本地能拦的。上游 dsh 用
     * reservedCompletionTokens 表达同一件事，这里按后端取实际会发出去的 max_tokens。
     *
     * DeepSeek 逆向协议不发送 max_tokens（输出由服务端自定），故返回 0 = 不预留。
     */
    private fun configuredReservedOutputTokens(): Int = when (auth.getBackend()) {
        BackendType.DEEPSEEK_REVERSE -> 0
        BackendType.LITERT -> auth.getLiteRtMaxOutput()
        BackendType.MNN -> auth.getMnnMaxOutput()
        else -> auth.getOpenAIMaxTokens()
    }

    /** 当前会话对应的压缩触发阈值（token）：min(窗口×比例, 窗口−输出预算, 最大输入)。 */
    private fun compactThreshold(): Int =
        contextCompactor.thresholdTokens(
            configuredModel(),
            configuredContextWindow(),
            configuredMaxInput(),
            configuredReservedOutputTokens(),
        )

    /** 当前会话对应的保留预算（token），用户手填窗口优先。 */
    private fun compactRetainTokens(): Int =
        contextCompactor.retainTokensFor(
            configuredModel(),
            configuredContextWindow(),
            configuredReservedOutputTokens(),
        )

    /**
     * 摘要调用的生成预算（token）：跟随用户设置的最大输出 token，不低于 4096 保底。
     * 此前固定 4096：长会话的检查点必然写不完，finish_reason=length → 压缩失败，只能走降级截断。
     */
    private fun compactSummaryMaxTokens(): Int =
        ContextCompactor.summaryMaxTokens(
            if (auth.getBackend() == BackendType.LITERT) auth.getLiteRtMaxOutput()
            else auth.getOpenAIMaxTokens()
        )

    /**
     * Step 2: 调用 LLM 对旧消息做结构化摘要，返回摘要文本。
     * 将消息渲染为文本再追加压缩指令，避免工具调用对/reasoning 字段的结构约束；
     * 渲染由 ContextCompactor.renderForSummary 完成（工具结果先经过剪枝，内容完整保留）。
     */
    /**
     * 生成压缩摘要（对齐 deepseek-harness `summarizer.ts`）。
     *
     * 三个关键点：
     * 1. **prefix-cache 对齐**：把会话自己的 system + 被阴影化的消息**原样结构化重放**，
     *    摘要指令作为**最后一条 user message** 追加。这样辅助请求是上一次路由请求的
     *    真前缀，provider 的 KV cache 可直接复用（dsh summarizer.ts:24-30 明确的设计意图）。
     *    改造前把消息 `renderForSummary` 压平成纯文本塞进单条 user 消息，与上次请求
     *    零前缀重合，每次压缩都要从冷 cache 重新 prefill，白烧 token 且更慢。
     * 2. **截断即失败**：`finish_reason=length` 视为失败（对齐 dsh `finishError` 的
     *    max-tokens 分支："incomplete checkpoint"）。装一个被截断的检查点会让后续对话
     *    永久丢失后半段章节，且不报错——比压缩失败本身更糟。
     * 3. 关闭思考模式：thinking 计入 maxTokens，深度模型思考可达上万 tokens，会占满
     *    生成预算导致 content 为空（日志中「摘要结果为空」的根因）。
     *
     * @param messages 被阴影化（待摘要）的消息序列，已保证 tool-pairing 平衡。
     * @param systemForPrefix 会话的 system 消息，用于前缀对齐；无则传 null。
     */
    private suspend fun summarizeViaLLM(
        messages: List<com.mcp.llm.ChatMessage>,
        systemForPrefix: com.mcp.llm.ChatMessage? = null,
        sid: String? = null,
        /**
         * 会话当前的工具定义（前缀缓存对齐用）。
         *
         * 摘要请求要成为「上一次已路由请求的前缀扩展」才能复用 provider 的 KV cache ——
         * 工具 schema 是已缓存 token 序列的一部分，省略它们会让后续每个 token 失去对齐
         * （dsh: 「tools 会一同带上，即便摘要器从不调用任何工具」）。
         */
        tools: List<com.mcp.toolbox.ToolDef>? = null,
    ): String {
        // DeepSeek 逆向协议只发最后一条消息的 content，需渲染为纯文本一次性发送
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            return summarizeViaLLMDeepSeek(messages, systemForPrefix)
        }
        val prefix = if (systemForPrefix != null) listOf(systemForPrefix) else emptyList()
        val req = LLMRequest(
            // 结构化重放：system + 原文消息 + 末尾指令。不再压平成纯文本。
            messages = prefix + messages + com.mcp.llm.ChatMessage(
                role = "user",
                content = ContextCompactor.COMPACT_INSTRUCTION
            ),
            tools = tools,
            config = LLMConfig(
                // 摘要属于该会话：必须用**它的**档案，不能用全局 currentSessionId，
                // 否则后台会话压缩会把请求发到前台会话的网关。
                // sessionId 也要填：ActiveStreamConnections 按它登记在途连接，
                // 不填 → 用户点「停止」时这条摘要连接断不掉（日志「在建连接没有 sessionId」）。
                sessionId = sid,
                model = modelFor(sid),
                baseUrlOverride = profileFor(sid)?.baseUrl,
                apiKeyOverride = profileFor(sid)?.apiKey,
                maxTokens = compactSummaryMaxTokens(),
                stream = true,
                thinkingEnabled = false
            )
        )
        val sb = StringBuilder()
        var truncated = false
        client().sendMessage(req).collect { event ->
            when (event) {
                is MessageEvent.Content -> sb.append(event.delta)
                is MessageEvent.Done -> truncated = event.truncated
                else -> {}
            }
        }
        val result = sb.toString().trim()
        if (result.isEmpty()) throw IllegalStateException("LLM 摘要结果为空")
        if (truncated) throw IllegalStateException(
            "摘要被 max_tokens(${compactSummaryMaxTokens()}) 截断，检查点不完整，拒绝安装"
        )
        return result
    }

    /**
     * DeepSeek 逆向协议摘要：渲染消息为纯文本，一次性发给临时服务端会话。
     *
     * DeepSeekReverseClient 只发 messages.lastOrNull()?.content，不支持多消息结构化重放。
     * 因此将 system + 待摘要消息渲染为文本，追加 COMPACT_INSTRUCTION，
     * 作为单条 user prompt 发给新建的临时会话获取摘要。
     */
    private suspend fun summarizeViaLLMDeepSeek(
        messages: List<com.mcp.llm.ChatMessage>,
        systemForPrefix: com.mcp.llm.ChatMessage?
    ): String {
        val token = auth.getToken() ?: throw IllegalStateException("未登录（DeepSeek 摘要需要 token）")
        val tempSession = try {
            com.mcp.deepseek.DeepSeekApi.createSession(token)
        } catch (e: Exception) {
            throw IllegalStateException("DeepSeek 摘要：临时会话创建失败: ${e.message?.take(80)}")
        }

        // 渲染为纯文本（与 renderCompactedSummary 共用结构化渲染：工具调用不会被丢掉）
        val sb = StringBuilder()
        if (systemForPrefix != null) {
            sb.append("[系统] ").append(systemForPrefix.content.orEmpty()).append("\n\n")
        }
        sb.append(contextCompactor.renderForSummary(messages, includeSystem = false))
        sb.append("\n").append(ContextCompactor.COMPACT_INSTRUCTION)

        val req = LLMRequest(
            listOf(com.mcp.llm.ChatMessage(role = "user", content = sb.toString())),
            null,
            LLMConfig(
                sessionId = tempSession,
                // 摘要请求跟随该窗口的模型；tempSession 是临时 sid，取不到时回落全局默认。
                model = modelFor(tempSession),
                // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                baseUrlOverride = profileFor(tempSession)?.baseUrl,
                apiKeyOverride = profileFor(tempSession)?.apiKey,
                maxTokens = compactSummaryMaxTokens(),
                stream = true,
                thinkingEnabled = false
            )
        )
        val resultSb = StringBuilder()
        var truncated = false
        client().sendMessage(req).collect { event ->
            when (event) {
                is MessageEvent.Content -> resultSb.append(event.delta)
                is MessageEvent.Done -> truncated = event.truncated
                else -> {}
            }
        }
        val result = resultSb.toString().trim()
        if (result.isEmpty()) throw IllegalStateException("LLM 摘要结果为空")
        if (truncated) throw IllegalStateException(
            "摘要被 max_tokens(${compactSummaryMaxTokens()}) 截断，检查点不完整，拒绝安装"
        )
        LogStore.d("COMPACT", "DeepSeek 摘要完成: 临时会话 $tempSession, ${result.length} 字符")
        return result
    }

    /** 模型无关降级：保留选中尾部（摘要失败 / 摘要不收缩时使用），并记录原因。 */
    private fun fallbackTruncate(
        sid: String,
        st: SessionState,
        systemMsg: com.mcp.llm.ChatMessage?,
        selection: ContextCompactor.RetainedSelection,
        reason: String,
        beforeTokens: Int
    ): Int {
        LogStore.w("COMPACT", "$reason session=$sid")
        st.openAIMessages.clear()
        invalidateTokenAnchor(st)
        if (systemMsg != null) st.openAIMessages.add(systemMsg)
        st.openAIMessages.addAll(selection.retained)
        // 降级截断同样把全部非首 system（易变段）摘掉了；不清 sent 快照，
        // 下一轮 renderVolatileParts 会误判「已经发过」，记忆索引/工作区指令永久缺失。
        st.sentVolatileParts.clear()
        st.volatileContent = ""
        // 磁盘槽位快照同步作废：缓冲已被替换（易变段没了），旧下标已失效；
        // 不清的话重启后 reinsertVolatileFromDiskSlots 会按旧下标把它插进历史中间。
        persistVolatileSlots(st, sid)
        // 压缩后延迟重建 system 头（dsh deferred-system-compaction）：
        // 前缀已因替换而断，下一次出站前把 system 头换成「当前活跃来源」的最新版。
        st.pendingSystemRebuild = true
        val afterTokens = contextCompactor.estimateTokens(st.openAIMessages)
        LogStore.i("COMPACT", "降级截断 session=$sid: $beforeTokens tokens → $afterTokens tokens")
        // 返回截断后的估算：调用方要把它推给看板，否则圆环会一直停在压缩前的大数上。
        return afterTokens
    }

    /**
     * Step 2+3: 上下文压缩主流程（对齐 deepseek-harness compaction-basic）。
     * 1) 模型无关工具结果剪枝（prune）；2) 压力超过阈值（模型窗口 × 比例）时，
     *    按 token 预算 + 条数地板 + tool-pairing 平衡切点选出保留尾部；
     * 3) LLM 结构化摘要被替换范围；4) 收缩验证（摘要必须比被替换范围小）；
     * 5) 替换（replace）而非追加——system + <compacted-summary> 检查点 + 保留尾部；
     * 6) 收敛：替换后仍超阈值且有重试预算 → 对替换后的表面再压一轮（合并旧检查点）。
     */
    /**
     * 作废当前会话的 token 锚点。
     *
     * 凡是改写 [st.openAIMessages] 的地方都必须调用：锚点记录的是「某下标处的消息
     * 对应多少 provider token」，一旦消息被删除、插入或整体重建，这个对应关系就断了。
     * 不断的后果不是偏小而是**偏大**——拿旧锚点当基线去估一段更短的新历史，会提前
     * 触发压缩，白白丢上下文。所以这里宁可多清不可漏清。
     */
    private fun invalidateTokenAnchor(st: SessionState) {
        st.tokenAnchor = 0
        st.tokenAnchorIndex = 0
    }

    /**
     * 作废「服务端实报的 prompt token」基线（[SessionState.lastPromptTokens]）。
     *
     * 与 [invalidateTokenAnchor] 的区别：锚点跟着「消息下标」走，换掉末尾那一条的内容不必清；
     * 而这个基线描述的是**整份请求有多大**，一旦请求被整体换掉（压缩提交、降级截断、
     * 溢出恢复），它描述的就是一个已经不存在的过去。
     *
     * 不清的后果很具体：压缩把 65 万压成 5 万，基线还停在 65 万，下一轮判定立刻「超阈值」
     * 再压一次，第二轮压的时候历史才 5 万、只能压出个空摘要 —— 用户看到的就是
     * 「发一句话，连着压缩」。
     */
    private fun resetRealPromptBaseline(st: SessionState) {
        st.lastPromptTokens = 0
    }

    /**
     * 清掉「续聊时临时塞进缓冲」的工具消息。
     *
     * 缓冲里可能残留着「上一轮的 tool 结果」——续聊要求 function calling 的 tool 消息
     * 紧跟在发起它的 assistant 之后，而 seed 是从历史派生的，两者一旦错位就成了孤儿 tool 消息。
     * 留着它们的代价很实在：
     *  · 下一次压力估算把整段工具输出再算一遍（多算一次输入，阈值提前触发）；
     *  · seed 从历史重铺时它被原样清掉，于是「上一条 assistant(tool_calls) 带 id X」
     *    与「下一轮的 tool 消息 id Y」对不上 —— 严格校验 tool-pairing 的上游会直接 400；
     *  · 压缩事务快照里夹着一堆与本轮请求无关的消息，稳定性复检更容易判成「上下文已变化」。
     *
     * 只删**尾部连续**的那一段且必须含 role=tool 的消息：有 assistant 配对在前、
     * 又已被后续内容隔开的正常工具往返不会被误裁（它们不在尾部）。压缩检查点不参与该判定。
     */
    private fun trimEphemeralToolMessages(sid: String, st: SessionState) {
        val list = st.openAIMessages
        if (list.isEmpty()) return
        val before = list.size
        // 尾部的易变段（system）不属于「续聊残留」，**跳过而不是删掉**：
        // 它固定挂在缓冲末尾，位置与内容由 rewriteVolatileInPlace 维护。
        // 不跳过的话，下面那个 while 第一条就 break —— 残留工具消息永远清不掉。
        var tailEnd = before
        while (tailEnd > 1 && list[tailEnd - 1].role == "system") tailEnd--
        var start = tailEnd
        while (start > 0) {
            val m = list[start - 1]
            if (m.role == "tool") {
                start--
                continue
            }
            if (m.role != "assistant") break
            // ⚠️ 闭合回复必须把整段留住。
            //
            // 一段工具往返是 `assistant(tool_calls) → tool → …`，它有两种收场：
            //   · 正常收尾：handleDone 在这段之后**又 append 了一条正文回复**；
            //   · 被打断：段尾停在 tool / assistant(tool_calls) 上，没有后续正文。
            //
            // 旧实现不分这两种，一路往回扫 assistant 与 tool，把闭合回复连同整段
            // 工具往返一起 clear 掉。真机现场（2026-12-01，会话 383a0af9）：
            // 模型上一轮答到 81，用户接着说「继续」—— 缓冲里那条 260 字回复恰好
            // 落在工具往返之后，被 trim 连根拔掉。模型于是看不到自己刚答过什么，
            // 重新从 23 开始数（它的思考原文就是「上一轮说到 22」）。
            //
            // 这一删没有任何补偿：磁盘历史里明明有它，但缓冲非空就不会 seed，
            // 缺失会一直延续到下一次整段重铺。所以必须按「有无闭合回复」分开处理。
            val hasCalls = !m.toolCalls.isNullOrEmpty()
            if (!hasCalls && !(m.content ?: "").isBlank()) break
            start--
        }
        if (start >= tailEnd) return
        // 这一段全是 assistant（本轮回复已经写到缓冲里）时不动：那不是续聊残留，
        // 只是 seed 之后又被 append 了一条回复——删掉会把正常上下文啃掉。
        if (list.subList(start, tailEnd).none { it.role == "tool" }) return
        // 只清 [start, tailEnd)：尾部那条易变段原地保留。
        list.subList(start, tailEnd).clear()
        // 改写了缓冲内容，锚点对应的下标已失效
        invalidateTokenAnchor(st)
        LogStore.w(
            "COMPACT",
            "清理被中断的工具往返 " + (tailEnd - start) + " 条（无闭合回复）session=" + sid,
        )
    }

    /**
     * 按**快照下标**改写一条缓冲消息，越界时静默跳过。
     *
     * 为什么需要：压缩的 plan 是按快照算出的下标，apply 时列表可能已被别的线程重建
     * （会话切换 / 历史重新播撒 / 压缩提交 clear+addAll）。两种情形必须分清：
     *   · 下标已越界 → 说明那条消息根本不存在了，跳过是对的（旧实现会在这里抛
     *     IndexOutOfBoundsException，把整轮发送打断）；
     *   · 下标在但内容已换 → 只做占位替换，语义上仍然安全（外置只是把长结果换成
     *     指路文本，换成另一条长结果同样成立）。
     * 统计值用于日志：跳过着多少，能直接看出压缩与重建是否在打架。
     */
    private fun safeSetOpenAIMessage(
        list: MutableList<com.mcp.llm.ChatMessage>,
        index: Int,
        msg: com.mcp.llm.ChatMessage,
    ): Boolean {
        if (index < 0 || index >= list.size) return false
        return runCatching { list[index] = msg; true }.getOrDefault(false)
    }

    /**
     * N5 microcompact：压力型把「已 spill 但正文仍内联 8KB 预览」的旧 tool 结果换成一行占位。
     *
     * 与 Step 1 硬截断的分工：截断**丢信息**（头 4096 + 尾 1024），外置**不丢**（占位符里有
     * 工具名 / 原始大小 / `spill/...` 定位符，模型可 read_file 取回）。所以先外置再截断。
     * 只改 provider 可见投影：transcript 与 session 存储不动，重新投影即可恢复。
     * 触发与参数口径见 [com.mcp.compaction.Microcompact] 的 KDoc。
     */
    private fun microcompactToolResults(sid: String, st: SessionState): Boolean {
        val threshold = compactThreshold()
        if (threshold <= 0) return false
        val tokenOf: (String) -> Int = { s ->
            contextCompactor.rawEstimateTokens(listOf(com.mcp.llm.ChatMessage(role = "tool", content = s)))
        }
        // 下面三行各自都是**独立快照**：plan 算的是快照下标，apply 再按快照改一次。
        // 中间若被别的线程 clear（会话重建 / 压缩提交），旧实现会拿过期下标去改已被缩短的
        // 列表 —— 这正是日志里 `Index N out of bounds for length 0` 的来源。
        // 现在 openAIMessages 是 CopyOnWriteArrayList：遍历的是自己的快照，
        // 按下标写不会越界（越界会被 safeSet 静默跳过并计数）。
        val snapshot = st.openAIMessages.toList()
        val current = contextCompactor.estimateTokens(snapshot)
        val plan = com.mcp.compaction.Microcompact.plan(snapshot, current, threshold, tokenOf)
            ?: return false
        val replaced = com.mcp.compaction.Microcompact.apply(st.openAIMessages, plan)
        LogStore.i(
            "MICROCOMPACT",
            "外置 ${plan.count} 条旧工具结果 session=$sid: ${plan.triggerTokens} → ${plan.projectedTokens} tokens（省 ${plan.savedTokens}）" +
                if (replaced < plan.externalized.size) {
                    "；${plan.externalized.size - replaced} 条因缓冲被并发重建而跳过"
                } else ""
        )
        return true
    }

    private suspend fun compactOpenAIIfNeeded(
        sid: String, st: SessionState, extraTokens: Int = 0,
        retriesLeft: Int = ContextCompactor.DEFAULT_COMPACTION_RETRIES,
        force: Boolean = false,
        /**
         * 是否在压缩前清掉尾部「续聊临时工具消息」。
         *
         * 默认 true（提问/重生成路径：尾部是 user，trim 天然无害）。**续聊路径必须传 false**：
         * 那里 `continueOpenAI` 刚把本轮的 assistant(tool_calls) + tool(result) append 到尾部，
         * 紧接着调用压缩，若这里再 trim 就会把**本轮刚加的工具往返当场删掉** —— 请求里没有
         * 工具结果，模型看不到自己上一步做了什么，于是原地重复同一个工具调用（日志表现为
         * `清理续聊残留工具消息 2 条` 每轮刷一次、messages/tokens 恒定不变、completion 只有
         * 几十 token 且全是同一个 run_code）。续聊路径改为在 **append 之前**自行清理上一轮残留。
         */
        trimEphemeral: Boolean = true,
    ) {
        // Web 自动化：站点会话自己维护上下文，本地 openAIMessages 缓冲只作簿记、从不发给站点。
        // 压缩摘要若走 client() 会被当成普通消息**打字进站点对话**（表现为站点里反复出现
        // 长段提示词/摘要文本）——该后端直接跳过本地压缩。
        if (auth.getBackend() == BackendType.WEB_AUTOMATION) return
        // 预设关闭常规压缩（`compaction:false`，如极简模式）：跳过按阈值触发的压缩，保住长会话状态。
        // 只对**非 force** 生效：force 路径（DeepSeek 前置压缩 / 溢出自救）是逃出窗口的最后手段，
        // 一起关掉会让长会话直接失败。
        if (!force && !compactionEnabled(sid)) {
            LogStore.i("COMPACT", "预设关闭常规压缩，跳过 session=$sid")
            return
        }
        // 压缩状态推送：仅最外层调用推送，避免递归调用导致闪烁中断
        val isOutermost = retriesLeft == ContextCompactor.DEFAULT_COMPACTION_RETRIES
        /**
         * 压缩后的上下文估算（含工具定义）。-1 = 本次没有真的缩小。
         *
         * 存在的唯一目的：压缩一结束就把它推给看板。
         *
         * 为什么需要：看板的圆环读的是 `lastPromptTokens`，而那个值只有
         * **[pushTokenFlow] 终态流水**会写（`lastPromptTokens = entry.prompt`）。
         * 压缩发生在请求**之前**，此刻还没有任何 usage —— 圆环只能停在压缩前的大数上，
         * 一直等到本轮请求跑完、流水到达才回缩。用户看到的就是「压完了没反应，
         * 说完一句话才掉下去」。
         *
         * 压缩本身已经算出了 after（estimateTokens + extraTokens），直接带出去即可。
         */
        var compactedUsed = -1
        if (isOutermost) emitFor(sid, "compacting", JSONObject().put("active", true))
        try {
            // Step 0（前）: 先清掉「上一轮为续聊临时塞进缓冲的工具消息」。
            // 理由见 [trimEphemeralToolMessages]：它们只对那一次续聊请求有意义，
            // 留在缓冲里会让下一轮的压力估算、seed 的整段重铺、压缩事务的快照全都虚高
            // —— 日志里「发一条压一次」的另一条来源。
            // ⚠️ 续聊路径（continueOpenAI）传 trimEphemeral=false：它已在本轮工具往返
            // **append 之前**自行清理过，这里再清就会把本轮刚加的工具往返删掉，模型
            // 看不到工具结果 → 原地重复调用（见参数 KDoc）。
            if (trimEphemeral) trimEphemeralToolMessages(sid, st)
            // Step 0: N5 microcompact（压力型外置，零 LLM 开销）。放在硬截断**之前**：
            // 截断是不可逆的信息丢弃，而外置后模型仍能 read_file 取回全文。
            microcompactToolResults(sid, st)
            // Step 1: 模型无关的工具结果处理（无需 LLM，先释放大头）
            // 顺序刻意是「先外置、后剪枝」：外置完全可逆且零 LLM 成本，
            // 剪枝是真丢信息。只做剪枝会把可恢复的内容一次丢掉；
            // 只做外置又清不掉已经短到没占位的那些。
            //
            // ⚠️ 这里**只**跑 prune，不再调 ContextCompactor.microcompactToolResults：
            // 那是同一概念的第二份实现，既不看压力阈值、也不要求 spill 定位符，
            // 且调用方不传 artifactDir → 占位符写着「已外置」却没有任何可回溯路径，
            // 与 §4.10 硬约束 3（没有定位符绝不外置）直接冲突，且每次发送都会执行。
            // 外置只走上面 Step 0 的 Microcompact：压力触发 + 定位符 + 省够 token 三道闸。
            val prunedBefore = contextCompactor.estimateTokens(st.openAIMessages)
            contextCompactor.pruneToolResults(st.openAIMessages)
            // 剪枝改写了缓冲内容，锚点对应的「第 N 条 = 多少 token」已经失效。
            // 不清的话下一轮会拿含原工具输出的锚点 + 已被截断的尾部去估，压力系统性偏高
            // —— 正是「发一条压一次、明明没到阈值」的一条来源。
            if (contextCompactor.estimateTokens(st.openAIMessages) != prunedBefore) invalidateTokenAnchor(st)
            val threshold = compactThreshold()
            // 压力 = 消息估算 + 工具定义估算（tools 参数每次请求都全量携带，可能数万 tokens）
            // 估算优先走 provider 锚点：usage 里报的是本轮全部输入的权威值，比纯启发式
            // 准得多（启发式只有字符数 / 3，且 tokenScale 只能纠正整体比例）。
            // 无锚点时 estimateTokensWithAnchor 内部自动退回纯启发式，行为不变。
            // 两个加项各有分工，不能合并：
            //  · toolsTokens —— 供「锚点采信判断」用。锚点是扣掉工具定义后的值，须与含工具
            //    的全量估算同口径比较，否则工具定义占三成时会被误判成「不可比」而退回全量估算。
            //  · extraTokens —— 真正的计入。它返回的只是「消息 + 工具」，工具定义还得加这一次。
            val tokens = contextCompactor.estimateTokensWithAnchor(
                st.openAIMessages, st.tokenAnchor, st.tokenAnchorIndex, toolsTokens = extraTokens,
                authorityTokens = st.lastPromptTokens,
            ) + extraTokens
            // 诊断三元组：估算 / 服务端实报 / 差值。只有把三者放一起看，才能一眼分出是
            // 「本轮真的涨了」还是「估算一直偏低」—— 后者才是「发一句话就压缩」的元凶。
            val authority = st.lastPromptTokens
            val drift = if (authority > 0) authority - tokens else 0
            LogStore.i(
                "COMPACT",
                "压力判定 session=$sid tokens=$tokens threshold=$threshold " +
                    "anchor=${st.tokenAnchor}@${st.tokenAnchorIndex}/${st.openAIMessages.size} extra=$extraTokens " +
                    "real=$authority delta=$drift scale=" +
                    String.format(java.util.Locale.US, "%.3f", contextCompactor.tokenScaleValue) +
                    " force=$force"
            )
            // 判定只用 [tokens] 一个口径。
            //
            // 这里曾用 `minOf(tokens, lastPromptTokens + extraTokens)` 给估算封顶，已撤掉：
            // `lastPromptTokens` 每轮被覆盖成最新值，内容一涨它就跟着涨，等于一把会长高的尺子，
            // 封不住；更糟的是某轮请求很小时它会缩到一个很小的数，把真实压力也一起压下去，
            // 变成「该压的时候不压，请求直接超窗」。而「估算虚高」这件事已经有专门的口径去治
            // （见 [ContextCompactor.estimateTokensWithAnchor] 的采信条件），不需要第二层补丁。
            if (!force && tokens <= threshold) return

            // Step 2+3: 走压缩事务——锁、异步摘要、稳定性复检、收缩验证、replace 提交一体完成。
            // 绝不能在此处自己「取快照 → 摘要 → clear+addAll」：摘要是秒级异步调用，
            // 期间 openAIMessages 若增长，旧快照提交会把新增消息整段抹掉。
            val outcome = try {
                compactionTransaction.run(
                    snapshot = { st.openAIMessages.toList() },
                    apply = { replacement ->
                        st.openAIMessages.clear()
                        st.openAIMessages.addAll(replacement)
                        // ⚠️ 易变段快照必须一起清 —— 这是「压一次废三轮」的根因之一。
                        //
                        // 压缩事务用 `splitSystem` 把**全部** system 消息从对话体里摘掉，
                        // 只保留首条当 header（见 CompactionTransaction.splitSystem）。
                        // 而易变段（记忆索引 / 工作区指令 / 插件段）本身也是 role=system、
                        // 位置在历史之后 —— 压缩后它们**整段消失**了。
                        //
                        // 而 `sentVolatileParts` 还记着「这些段我已经发过了」，于是
                        // `renderVolatileParts` 判「没变化」→ 一个字都不补发。
                        // 结果是压缩后的请求里**永久缺了这几段**，直到它们自身再变一次。
                        //
                        // 真机现场（session c821c77c, seq 4639→4640）：
                        //   catSystem 18363 → 5944，正好少了 12419 的易变段内容；
                        //   而 prompt 只降了 14532 —— 这一次压缩几乎没腾出空间，
                        //   却因为前缀整体变了让其后 3 轮全部重算（156 万 token）。
                        //
                        // 清掉快照后，下一轮 renderVolatileParts 会把它们当作「本轮变化」
                        // 重新补发一次 —— 宁可多付一次这几千 token，也不能让模型永久丢上下文。
                        st.sentVolatileParts.clear()
                        // 易变段快照一并作废（观测用，不参与任何判定）。
                        st.volatileContent = ""
                        // 磁盘槽位快照同步作废（缓冲已替换，旧下标失效）。
                        persistVolatileSlots(st, sid)
                        // 压缩后延迟重建 system 头（dsh deferred-system-compaction）。
                        st.pendingSystemRebuild = true
                        // 摘要替换掉一整段历史，旧锚点已失效
                        invalidateTokenAnchor(st)
                    },
                    summarize = { shadowed, system -> summarizeViaLLM(shadowed, system, sid, modelTools(sid)) },
                    retainTokens = compactRetainTokens()
                )
            } catch (e: SurfaceChangedException) {
                // 正常竞态：摘要期间上下文变了。本轮放弃即可，下次请求会自然再压——这不是故障。
                LogStore.w("COMPACT", "压缩期间上下文已变化，放弃本轮 session=$sid: ${e.message?.take(80)}")
                return
            } catch (e: CompactionTransaction.BusyException) {
                LogStore.w("COMPACT", "压缩锁已被占用，跳过本轮 session=$sid")
                return
            } catch (e: CancellationException) {
                // 用户点了「停止」：不能降级截断后继续往下发请求。CancellationException
                // 是 IllegalStateException 的子类，会被下面两个 catch 吞掉 —— 那正是
                // 「停止无效、请求照发、紧接着再发提示上一条信息尚未完成」的成因。
                throw e
            } catch (e: IllegalArgumentException) {
                compactedUsed = fallbackTruncateNow(sid, st, "摘要未收缩，降级截断: ${e.message?.take(80)}", tokens)
                return
            } catch (e: Exception) {
                compactedUsed = fallbackTruncateNow(sid, st, "LLM 摘要失败，降级截断: ${e.message?.take(80)}", tokens)
                return
            }
            if (outcome == null) return

            // Step 4: 收敛——替换后（含工具定义）仍超阈值且有重试预算 → 再压一轮（旧检查点会被合并）
            val after = contextCompactor.estimateTokens(st.openAIMessages) + extraTokens
            if (after > threshold && retriesLeft > 0) {
                LogStore.i("COMPACT", "压缩后仍超阈值 ($after > $threshold)，递归再压 session=$sid")
                // trimEphemeral 必须透传：递归这一层若回落成默认 true，就会把本轮
                // 续聊刚 append 的工具往返在第二次压缩时再删一遍（与首次调用同样的死循环）。
                compactOpenAIIfNeeded(sid, st, extraTokens, retriesLeft - 1, trimEphemeral = trimEphemeral)
                return
            }
            compactedUsed = after
            LogStore.i("COMPACT", "上下文压缩完成 session=$sid: ${outcome.shadowedCount} 条→摘要, 检查点约 ${outcome.summaryTokens} tokens, $tokens tokens → $after tokens")
            // 压缩后真实值必然变小（服务端下一轮会重新报）；不清掉的话，下一轮判定会拿
            // 「压缩前那个大数」当基线，第一次判定就必然再次越阈值 —— 连压两轮的经典成因。
            resetRealPromptBaseline(st)
            // 把检查点写进会话日志（对齐 deepseek-harness 的 compaction/summary + surfaceOp replace）。
            //
            // 这是「压了等于白压」的根治点：压缩原先只改内存里这一次要发的内容，存档不动，
            // 于是每次发消息从历史重铺都会把压掉的两千多条原样搬回来。落盘以后，重铺时按这条
            // 记录还原「摘要 + 保留尾部」的形态，压缩成果就能跨轮存活。
            // 只追加一行、不改任何历史消息行，因此老会话完全不受影响。
            persistCompactionCheckpoint(sid, st, outcome)
            // 压缩后把检查点写进**历史**并通知前端 —— 否则界面上看不到摘要卡片，
            // 只有冷启动（installHistory → adoptSteerOrphansFromBuffer）才补进历史才显示。
            adoptCompactionIntoHistory(sid, st, outcome)
        } finally {
            // 压缩完成（或失败/提前返回）：仅最外层调用通知前端恢复正常样式。
            //
            // 带上 used = 压缩后的上下文估算：前端据此**立刻**把圆环挪到新位置。
            // 不带的话圆环会停在压缩前的大数上，一直等本轮请求跑完、流水到达才回缩
            //（用户的原话：「压缩后没自己动，对话后才回缩」）。
            // 递归再压那一层会 return，used 留在 -1，只有真正压完的最外层才推值。
            if (isOutermost) {
                val payload = JSONObject().put("active", false)
                if (compactedUsed > 0) payload.put("used", compactedUsed)
                emitFor(sid, "compacting", payload)
            }
        }
    }

    /**
     * 降级截断：用**当前最新**状态重新选择保留尾部（而非沿用摘要前的旧快照）。
     * 摘要失败 / 未收缩 / 参数异常时走此路径，保证上下文至少被缩减。
     */
    private fun fallbackTruncateNow(sid: String, st: SessionState, reason: String, beforeTokens: Int): Int {
        val current = st.openAIMessages.toList()
        val systemMsg = current.firstOrNull { it.role == "system" }
        val nonSystem = current.filter { it.role != "system" }
        // 护栏：本次压缩**本来就没到阈值**（例如摘要在异步期间失败、或上下文在摘要窗口内
        // 被改动导致事务放弃）时，绝不能顺手把一整段历史截掉。
        //
        // 这正是「明明没到阈值，却随便压缩」的来源：调用方只要捕获到摘要异常就无条件调这里，
        // 而摘要失败与「压力是否真的到了」是两件独立的事。压缩的语义是「为了腾空间」，
        // 压力没到就没有腾空间的理由 —— 放弃本轮，下一轮自然会再判一次。
        val pressureNow = contextCompactor.estimateTokensWithAnchor(
            st.openAIMessages, st.tokenAnchor, st.tokenAnchorIndex,
            authorityTokens = st.lastPromptTokens,
        )
        if (pressureNow <= compactThreshold()) {
            LogStore.i(
                "COMPACT",
                "$reason，但压力未达阈值（$pressureNow ≤ ${compactThreshold()}），不截断 session=$sid"
            )
            return -1
        }
        // 保留预算直接用 profile 配置（contextWindow × 0.16），不另设独立上限：
        // 万一降级后请求仍被网关拒收（如 SenseNova 的 "inference request is invalid"），
        // 由 isContextWindowExceededError 命中后的溢出恢复兜底（只留最近 OVERFLOW_RETAIN_MESSAGES 条 + 重试）。
        val selection = contextCompactor.selectRetainedTail(nonSystem, compactRetainTokens())
        if (selection == null) {
            LogStore.w("COMPACT", "$reason，但已无可安全压缩范围 session=$sid")
            return -1
        }
        return fallbackTruncate(sid, st, systemMsg, selection, reason, beforeTokens)
    }

    /**
     * 溢出恢复（对齐 deepseek-harness overflow-recovery）：provider 已确认上下文窗口溢出，
     * 绕过正常压力阈值，剪枝后做一次激进平衡头部缩减（保留最近 [OVERFLOW_RETAIN_MESSAGES] 条）。
     * 摘要失败时降级为模型无关截断；返回是否已产生可用缩减（供上层决定是否重试）。
     */
    private suspend fun forceCompactForOverflow(sid: String, st: SessionState, extraTokens: Int = 0): Boolean {
        val beforePruneTokens = contextCompactor.estimateTokens(st.openAIMessages)
        contextCompactor.pruneToolResults(st.openAIMessages)
        // 剪枝改写了内容：锚点已不对应原缓冲，继续沿用会把「剪枝前」的长度当成现在的大小。
        if (contextCompactor.estimateTokens(st.openAIMessages) != beforePruneTokens) invalidateTokenAnchor(st)
        val before = contextCompactor.estimateTokens(st.openAIMessages)
        val outcome = try {
            compactionTransaction.run(
                snapshot = { st.openAIMessages.toList() },
                apply = { replacement ->
                    st.openAIMessages.clear()
                    st.openAIMessages.addAll(replacement)
                    // 与常规压缩同一条：splitSystem 会摘掉尾部易变段，快照必须作废，
                    // 否则下一轮不会补发，模型永久看不到记忆索引/工作区指令。
                    st.sentVolatileParts.clear()
                    st.volatileContent = ""
                    // 磁盘槽位快照同步作废（缓冲已替换，旧下标失效）。
                    persistVolatileSlots(st, sid)
                    // 压缩后延迟重建 system 头（dsh deferred-system-compaction）。
                    st.pendingSystemRebuild = true
                    invalidateTokenAnchor(st)
                },
                summarize = { shadowed, system -> summarizeViaLLM(shadowed, system, sid, modelTools(sid)) },
                // 激进保留：预算传 Int.MAX_VALUE = 「永不满足」= 预算不限，
                // 保留量完全由 minRetain 条数地板决定。
                //
                // selectRetainedTail 现在用 budgetIdx = -1 明确表示「预算未满足」，
                // 这种情形直接采用地板值，不会再出现「minOf(0, floor) = 0 → 返回 null」。
                retainTokens = Int.MAX_VALUE,
                minRetain = OVERFLOW_RETAIN_MESSAGES,
                // 溢出恢复的目标是「无论代价先逃出溢出」，摘要即使没变小也必须替换，
                // 因此跳过常规压缩的收缩验证（否则可能因"摘要不够小"而恢复失败）。
                requireShrink = false
            )
        } catch (e: SurfaceChangedException) {
            LogStore.w("COMPACT", "溢出恢复期间上下文已变化，放弃 session=$sid: ${e.message?.take(80)}")
            return false
        } catch (e: CompactionTransaction.BusyException) {
            LogStore.w("COMPACT", "压缩锁已被占用，溢出恢复跳过 session=$sid")
            return false
        } catch (e: CancellationException) {
            // 取消必须上抛：吞掉它会让本协程「正常结束」，而正常结束路径不复位 isBusy，
            // 会话就此永久卡在 busy（用户表现为停止后再也发不出消息）。
            throw e
        } catch (e: Exception) {
            LogStore.w("COMPACT", "溢出恢复摘要失败，模型无关截断: ${e.message?.take(80)} session=$sid")
            fallbackTruncateNow(sid, st, "溢出恢复降级截断", before)
            return true
        }
        if (outcome == null) {
            LogStore.w("COMPACT", "溢出恢复：无可安全压缩范围，保留全部 session=$sid")
            return false
        }
        LogStore.i("COMPACT", "溢出恢复完成 session=$sid: ${outcome.shadowedCount} 条→摘要, $before → ${contextCompactor.estimateTokens(st.openAIMessages)} tokens")
        return true
    }

    /**
     * DeepSeek 逆向协议：前置压缩 + session rotation。
     *
     * DeepSeek 服务端维护会话上下文，本地无法直接裁剪。当**本会话**的
     * [SessionState.lastPromptTokens]（服务端上报的 prompt tokens = 完整上下文）达到
     * [compactThreshold] 时：
     * 1. 从本地历史 seed openAIMessages（去掉 OpenAI-only 守卫，复用同一套播撒逻辑）；
     * 2. 调 [compactOpenAIIfNeeded] 做 LLM 摘要压缩（与 OpenAI 路径完全复用）；
     * 3. 渲染压缩后的 openAIMessages 为文本摘要检查点；
     * 4. [DeepSeekApi.createSession] 新建服务端会话，更新 [SessionState.serverSessionId]；
     * 5. 重置 parentMessageId = null（新会话无父节点）；
     * 6. 返回摘要前缀文本，供 sendMessage 拼接到用户消息前发给新会话。
     *
     * 若未配置上下文窗口（0）、或 token 未超阈值、或压缩失败 → 返回 null（不干预）。
     *
     * @param force 手动触发（`/compress`）：跳过阈值判断。**不**跳过窗口检查 ——
     *   `lastPromptTokens` 之外的判断（摘要预算、旋转后落盘）都依赖它，缺了只会做出
     *   一半的动作。未配置窗口时如实返回 null，由调用方给出可读提示。
     */
    private suspend fun compactDeepSeekIfNeeded(sid: String, st: SessionState, force: Boolean = false): String? {
        val window = configuredContextWindow()
        if (window <= 0) return null                    // 未配置窗口 → 不监控、不压缩
        val threshold = compactThreshold()
        if (threshold <= 0) return null
        // 服务端最近一次上报的 prompt tokens（= 完整服务端上下文大小），**按会话取**
        val lastPrompt = st.lastPromptTokens
        // 手动触发不看阈值：用户点「压缩」就是要现在压，与自动那条"到点才动"是两回事。
        if (!force && !contextCompactor.shouldRotateDeepSeek(lastPrompt, threshold)) return null

        LogStore.i("COMPACT", "DeepSeek session rotation 触发: prompt=$lastPrompt threshold=$threshold session=$sid")
        // 1. 从本地历史播撒 openAIMessages（复用 seedOpenAIMessages 但不经过 OpenAI 守卫）
        seedOpenAIMessagesForDeepSeek(sid, st)
        // 2. 压缩（LLM 摘要 → replace openAIMessages）
        try {
            compactOpenAIIfNeeded(sid, st, extraTokens = 0, force = true)
        } catch (e: CancellationException) {
            // 用户在压缩阶段点了停止：必须上抛，否则会「跳过 rotation」继续往下发请求，
            // 停止被完全吞掉（catch(Exception) 会接住 CancellationException）。
            throw e
        } catch (e: Exception) {
            LogStore.w("COMPACT", "DeepSeek 前置压缩失败，跳过 session rotation: ${e.message?.take(80)}")
            return null
        }
        // 3. 渲染压缩后的消息为文本摘要
        val summaryText = renderCompactedSummary(st)
        if (summaryText.isBlank()) {
            LogStore.w("COMPACT", "DeepSeek 压缩后摘要为空，跳过 session rotation session=$sid")
            return null
        }
        // 4. 新建服务端会话
        val token = auth.getToken() ?: return null
        val newServerSession = try {
            com.mcp.deepseek.DeepSeekApi.createSession(token)
        } catch (e: Exception) {
            LogStore.e("COMPACT", "DeepSeek 新建服务端会话失败: ${e.message?.take(120)}")
            return null
        }
        // 5. 更新会话状态并写回本地文件（服务端会话 id + id 偏移 + 作废旧锚点）
        persistRotation(sid, st, newServerSession)
        LogStore.i("COMPACT", "DeepSeek session rotation 完成: $sid → 服务端 $newServerSession, 摘要 ${summaryText.length} 字符")
        // 6. 返回摘要前缀
        return ContextCompactor.COMPACT_CHECKPOINT_PREAMBLE + "\n\n" + summaryText
    }

    /**
     * 轮转（或溢出恢复轮转）后把新的服务端会话状态**写回本地文件**。
     *
     * 三件事必须一起做：
     *  1. 记住新的 serverSessionId —— 否则进程被杀后退回旧的（已满的）服务端会话，轮转被静默撤销；
     *  2. 推进 idOffset —— 新会话的消息 id 从 1 重新开始，必须与本地已有气泡 id 隔开，
     *     否则 truncate/delete 按 id 定位会命中旧消息（编辑一条新消息却删掉大半段历史）；
     *  3. 清掉旧的续聊锚点 —— 旧锚点属于旧会话，留着会被当成新会话的父节点。
     *
     * 基线（lastPromptTokens）同时清零：服务端新会话的第一次上报到达前，不能再按旧数值轮转。
     */
    private fun persistRotation(sid: String, st: SessionState, newServerSessionId: String) {
        // 先把旧服务端会话**归档**再轮转：轮转后旧会话 id 只存在于这条归档记录里，
        // 不记下来就再也找不到那段历史了（DeepSeek 侧它还在，本地却无指针）。
        archiveServerSession(sid, st.serverSessionId)
        val lastRaw = maxOf(
            st.parentMessageId?.toLongOrNull() ?: 0L,
            (synchronized(historyLock) {
                st.history.mapNotNull { it.id.toLongOrNull() }.maxOrNull() ?: 0L
            }) - st.idOffset
        )
        st.serverSessionId = newServerSessionId
        st.parentMessageId = null
        st.lastPromptTokens = 0
        st.idOffset = MessageIdSpace.advance(st.idOffset, lastRaw.toString())
        val tag = LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE)
        runCatching {
            LocalStore.saveSessionRotation(context, tag, sid, LocalStore.SessionRotation(newServerSessionId, st.idOffset))
            LocalStore.saveSessionCurrentId(context, tag, sid, null)
        }
        LogStore.i(
            "COMPACT",
            "轮转状态已落盘 session=$sid 服务端会话=$newServerSessionId idOffset=${st.idOffset}（旧锚点已作废）"
        )
    }

    /**
     * 把一轮轮换前的服务端会话**归档**成会话列表里的一条只读条目。
     *
     * 为什么必须在轮转**之前**做：轮转后 `SessionState.serverSessionId` 被覆盖成新会话，
     * 旧 id 只剩这条记录能指过去。归档条目用 `sid@<旧服务端id>` 作本地 id ——
     *  - 目录独立：不和主会话抢同一份消息日志（主会话那条已经是新一轮的历史）；
     *  - 天然幂等：同一段旧历史重复归档只会覆盖同一条目；
     *  - 可识别：`@` 后缀一眼能看出它是「服务端会话快照」而不是普通会话。
     *
     * 归档条目标 archived = true，因此不出现在会话列表 / 抽屉里，只能从「归档」入口进。
     * 它**不写消息**：内容仍由服务端会话持有，打开时按该服务端 id 拉历史即可。
     */
    private fun archiveServerSession(sid: String, oldServerSessionId: String?) {
        val serverSid = oldServerSessionId?.takeIf { it.isNotBlank() } ?: return
        if (serverSid == sid) return   // 还没轮转过：服务端 id 就是本地 id，没有可归档的旧会话
        val tag = LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE)
        val archiveId = "$sid@$serverSid"
        runCatching {
            val list = LocalStore.loadSessions(context, tag)
            val title = (list.firstOrNull { it.id == sid }?.title ?: "").ifBlank { "未命名会话" }
            val entry = ChatSession(
                id = archiveId,
                title = "$title（归档）",
                pinned = false,
                updatedAt = System.currentTimeMillis() / 1000.0,
                presetId = list.firstOrNull { it.id == sid }?.presetId,
                archived = true,
            )
            LocalStore.saveSessions(context, tag, list.filter { it.id != archiveId } + entry)
            LogStore.i("COMPACT", "旧服务端会话已归档: $archiveId")
        }.onFailure {
            // 归档失败不能挡住轮转：轮转本身才是让会话能继续聊下去的那一步。
            LogStore.w("COMPACT", "归档旧服务端会话失败 sid=$sid server=$serverSid: ${it.message}")
        }
    }

    /**
     * DeepSeek session rotation（或溢出恢复轮转）后的首条消息拼装。
     *
     * **新服务端会话是空的**：它的第一条消息必须自带 system + 中文四行协议指南 + 工具清单，
     * 否则模型在这个会话的余下生命周期里都看不到协议与工具清单——工具调用会静默退化
     * （只会输出普通文本），而且因为 `sessionHistoryLoaded` 已置位，后续消息也不会补注入。
     *
     * 触发轮转的通常是「非首条消息」（上下文是聊满的），此时 [isFirstMessage] 为 false、
     * [userPrompt] 里并没有 system 段，必须在这里重新注入；若恰好是首条消息，
     * [userPrompt] 已含注入结果，直接拼摘要即可，避免重复注入。
     */
    private fun deepSeekRotatedPrompt(
        sid: String,
        summaryPrefix: String,
        userPrompt: String,
        isFirstMessage: Boolean
    ): String {
        val body = "$summaryPrefix\n\n---\n\n$userPrompt"
        val sessionToolbox = SessionToolboxes.forSession(sid)
        if (!contextCompactor.rotationNeedsSystemReinject(isFirstMessage, sessionToolbox.all().isNotEmpty())) return body
        return promptComposer.composeDeepSeek(
            sessionToolbox, body, workspacePath(sid),
            ptcRequestContext(sessionToolbox.all(), ptcActive(sid), style = currentPtcStyle(sid)),
            override = PresetRuntime.overrideFor(sid),
            blocks = promptBlockConfig(),
        )
    }

    /** 从本地历史播撒 openAIMessages（DeepSeek 专用，不经过 OpenAI-only 守卫）。 */
    private fun seedOpenAIMessagesForDeepSeek(sid: String, st: SessionState) {
        // 同上：铺缓冲时要还原磁盘上的外置引用。
        val tag = LocalStore.backendTag(auth.getBackend())
        st.openAIMessages.clear()
        // 整段重铺 = 历史从头再讲一遍，上一轮发过的易变段快照随之作废。
        // 不清的后果：重建后缓冲里已经没有那些段，快照却还记着「发过了」，
        // 于是下一轮 renderVolatileParts 认为「没变化」→ 一个字都不发，
        // 模型从此看不到记忆索引 / 工作区指令，直到那些段本身再变一次为止。
        st.sentVolatileParts.clear()
        // 易变段快照一并作废（观测用，不参与任何判定）。
        st.volatileContent = ""
        // 磁盘槽位快照同步作废（缓冲已重铺，旧下标失效）。
        persistVolatileSlots(st, sid)
        invalidateTokenAnchor(st)
        st.pendingToolMeta.clear()
        st.openAIMessages.add(
            com.mcp.llm.ChatMessage(
                role = "system",
                content = buildOpenAISystemContent(sid),
                cacheControl = EPHEMERAL_CACHE_CONTROL
            )
        )
        // 同样只铺当前选中分支（磁盘保留所有分支，见 [branchChainOf]）。
        val branchChain = branchChainWithTail(st)
        synchronized(historyLock) {
            for (h in branchChain) {
                if (h.toolCall != null) {
                    st.openAIMessages.add(com.mcp.llm.ChatMessage(
                        role = "assistant",
                        reasoning = h.thinking.takeIf { it.isNotBlank() },
                        toolCalls = listOf(com.mcp.llm.ToolCall(
                            id = h.toolCall!!.id,
                            function = com.mcp.llm.ToolCallFunction(
                                h.toolCall!!.name,
                                // 入参与结果走同一套还原：落盘层对两者一视同仁地外置，
                                // 只还原结果会让 `arguments` 变成一个引用串（模型看到不是 JSON）。
                                resolveStoredReference(h.toolCall!!.arguments, tag),
                            )
                        ))
                    ))
                    st.openAIMessages.add(com.mcp.llm.ChatMessage(
                        role = "tool",
                        content = resolveToolResultText(h.toolCall!!.result, tag),
                        toolCallId = h.toolCall!!.id
                    ))
                } else {
                    st.openAIMessages.add(com.mcp.llm.ChatMessage(
                        role = if (h.isUser) "user" else "assistant",
                        content = if (h.isUser) expandStoredSkillCommand(h.content) else h.content,
                        reasoning = if (h.isUser) null else h.thinking.takeIf { it.isNotBlank() },
                        // 用户消息里的图片引用必须还原成 data URL：历史正文存的是
                        // `«blob:<rel>#<mime>#<len>»`（见 SessionLogShrink.spillBinary），
                        // 缓冲要的是真图。不还原就等于「下个对话模型看不到这张图」。
                        imageUrls = if (h.isUser) imageUrlsOf(h.content) else null,
                        localId = h.id.takeIf { it.isNotEmpty() }
                    ))
                }
            }
        }
        contextCompactor.pruneToolResults(st.openAIMessages)
        // 同上：缓冲被重新播撒并剪枝过，旧锚点对应的是剪枝前的内容，必须作废。
        invalidateTokenAnchor(st)
        LogStore.i("COMPACT", "DeepSeek 播撒无状态缓冲: ${st.openAIMessages.size} 条消息")
    }

    /**
     * 渲染压缩后的 openAIMessages 为纯文本摘要（system 跳过，其余按角色拼接）。
     *
     * 复用 [ContextCompactor.renderForSummary]：assistant(tool_calls) 会渲染成
     * 「[助手-工具调用] name(args)」。原实现只取 content/reasoning，**工具调用被整条丢掉**——
     * 摘要里只剩工具结果，模型看不出当时调用了什么、参数是什么，rotation 后容易重复调用或误判进度。
     */
    private fun renderCompactedSummary(st: SessionState): String =
        contextCompactor.renderForSummary(st.openAIMessages, includeSystem = false).trim()

    /** Markdown 技能仓库（按需注入到会话上下文）。 */
    private val skillRepo = SkillRepository(context.applicationContext)

    /**
     * 由组合根统一提供工具运行时和提示词组合器，ChatBridge 只负责会话协议与 WebView 事件转发。
     */
    private val toolRuntime = ToolRuntimeHolder.get(context, auth)
    private val toolbox = toolRuntime.toolbox
    private val agentOrchestrator = toolRuntime.agentOrchestrator
    // 提示词注入点（MCP 清单）与 Web 自动化驱动都在 [com.mcp.composition.ServiceWiring] 统一注册，
    // 这里不再赋值。曾经这里是 `apply { mcpContextProvider = {...} }` + 一个 init 块赋值 ——
    // 问题不在实现，而在「注册」散落在每个构造点上：微信 responder、Xposed 通道、设置页预览
    // 各有自己的一份，加第 6 个注入点时没人提醒你补齐。
    // ServiceWiring 由 `App.onCreate` 调用（早于本类构造），composer 每次组包现取（`PromptSeams`）。
    private val promptComposer = SystemPromptComposer(context.applicationContext, skillRepo)

    /**
     * 组包时读取用户配置的分块快照。
     *
     * 一次性读出整份配置再传进 composeDeepSeek（而不是在组包内部逐块反查），
     * 避免用户正在设置页改配置时，同一次组包前半段读旧值、后半段读新值。
     * 微信等非会话渠道走 core 的 buildInjectedPrompt，用默认配置，不受此开关影响。
     */
    private fun promptBlockConfig(): PromptBlockConfig = PromptBlockPrefs.snapshot(context.applicationContext)

    /** 按当前设置（DeepSeek 逆向 / OpenAI 兼容 / Web 自动化）构造对应的 LLM 客户端。 */
    private fun client(): LLMClient = LLMClientFactory.create(auth)

    init {
        applyAgentSettings()
        skillRepo.discover()
        // 后台预热 system_prompt.txt，避免首次消息时同步 IO 阻塞 WebView 桥线程
        scope.launch { promptComposer.preload() }
    }

    /** 从 SharedPreferences 读取 Agent 设置并应用到编排器。 */
    fun applyAgentSettings() {
        agentOrchestrator.refreshSettings()
    }

    /**
     * 读取并归一化「Agent 运行参数」——**主会话 + 子会话、所有后端共用的唯一口径**。
     *
     * 归一化交给 core 的 [AgentRunLimits.resolve]：主会话续聊闸门、请求重试、任务间隔，
     * 与子 Agent 编排（`AgentOrchestrator.refreshSettings`）读同一份值、同一套夹取规则，
     * 不再各写一份 coerceIn，避免「同一设置对不同后端 / 主子会话生效范围不一致」。
     */
    private fun agentRunLimits(): AgentRunLimits.Limits {
        val p = context.getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
        return AgentRunLimits.resolve(
            maxRoundsRaw = p.getInt(
                com.mcp.agent.AgentOrchestrator.PREF_MAX_ROUNDS,
                AgentRunLimits.DEFAULT_MAX_ROUNDS
            ),
            timeoutSecRaw = p.getInt("agent_timeout_sec", AgentRunLimits.DEFAULT_TIMEOUT_SEC),
            taskIntervalSecRaw = p.getFloat("task_interval_sec", AgentRunLimits.DEFAULT_TASK_INTERVAL_SEC),
            retryMaxRaw = p.getInt("retry_max", AgentRunLimits.DEFAULT_RETRY_MAX),
            retryIntervalSecRaw = p.getFloat("retry_interval_sec", AgentRunLimits.DEFAULT_RETRY_INTERVAL_SEC),
        )
    }

    /**
     * 恢复当前会话是否有活跃的流任务（用于退出再进入时接上进度）。
     * 返回 StreamTaskManager.StreamTask?，调用方可据此恢复 UI 状态。
     */
    fun getActiveStream(): StreamTaskManager.StreamTask? {
        val sid = currentSessionId ?: return null
        return StreamTaskManager.get(sid)
    }

    /** 检查当前会话是否有活跃流（轻量查询）。 */
    fun hasActiveStream(): Boolean {
        val sid = currentSessionId ?: return false
        return StreamTaskManager.hasActiveTask(sid)
    }

    // ── 本地消息 id（OpenAI 兼容后端的消息树锚点）──────────────────────────────
    //
    // 背景：DeepSeek 逆向协议的服务端维护一棵消息树，每轮回传真实 message_id，
    // 前端 assignMessageIds() 据此给气泡编号并串起父子关系——「重新生成」与
    //「编辑重发」正是靠这套 id 定位锚点的。
    //
    // OpenAI 兼容后端没有服务端状态：SSE 永远不会下发 message_id，历史里的
    // ChatMessage.id 恒为空串。于是前端 doRegenerate() 在 `if (!cid)` 处直接
    // toast「这条回复缺少服务端消息 id」并放弃，doEditResend() 也退化成
    // 「改父锚点后当新消息发」的老路径——两个功能在该后端上等同缺失。
    //
    // 修法：在无服务端状态的后端上**本地合成一棵等价的线性消息树**，编号沿用
    // DeepSeek 逆向协议的约定（每轮 user = 2k-1、assistant = 2k，即 assistant = user + 1），
    // 这样前端 `uId = assistantId - 1` 的反推与 `parentId = 上一条消息 id` 的链式结构
    // 全部照旧成立，前端改动量降到最小（只需新增 truncate 事件 + 让 dead 节点不参与树）。

    /** 取下一个本地消息 id（单调递增；截断丢弃的 id 不再复用，避免分叉节点撞车）。 */
    private fun nextLocalMessageId(st: SessionState): String = (++st.msgIdSeq).toString()

    /**
     * 给待入库消息打上本地 id 与父子链。
     *
     * DeepSeek 后端（或已带 id 的历史消息）原样返回——它的 id 由服务端分配、
     * 由前端回填，本地不得越权改写，否则会把服务端消息树打散。
     */
    /** 本地 id 由服务端分配的后端（DeepSeek 逆向）——本地不得越权改写 id 体系。 */
    private fun serverOwnsIds(): Boolean = auth.getBackend() == BackendType.DEEPSEEK_REVERSE

    /** 用纯函数算出的新列表整体替换会话历史（调用方必须持有 historyLock）。 */
    private fun replaceHistory(st: SessionState, list: List<ChatMessage>) {
        st.history.clear()
        st.history.addAll(list)
    }

    /** 历史快照（供截断回滚点 / 全量落盘用）。 */
    private fun historySnapshot(st: SessionState): List<ChatMessage> =
        synchronized(historyLock) { st.history.toList() }

    /**
     * 助手消息定稿：追加或覆盖（调用方必须持有 historyLock）。
     *
     * 覆盖**只允许 DeepSeek 逆向**：它的服务端保留了旧分支，本地线性日志只留最新一版。
     * OpenAI 兼容后端的「重新生成」已由 [truncateHistoryAt] 把锚点连同其后全删，
     * 此处再允许覆盖，就会在 PTC 工具轮里把「工具卡片」（同样是非 user 消息）当成旧回复
     * 顶掉、复用它的 id，并把这份缺了工具记录的残缺历史整盘写回磁盘。
     */

        /**
         * 取走「本轮分叉的父锚点」（重新生成设置、定稿消费一次即清）。
         * 不清会污染后续普通发送：那些消息本该接在末条之后。
         */
        private fun takeBranchParent(st: SessionState): String? {
            val p = st.branchParentForNext
            st.branchParentForNext = null
            return p
        }
    
    private fun finalizeAssistantLocked(
        st: SessionState,
        msg: ChatMessage,
        parentOverride: String? = null,
    ): LocalMessageTree.WriteResult {
        val serverOwns = serverOwnsIds()
        val res = LocalMessageTree.finalizeAssistant(
            history = st.history,
            msg = msg,
            serverOwnsIds = serverOwns,
            allowOverwrite = st.isRegenerating && serverOwns,
            // 重新生成：新回复挂在「原回复的父」下（与旧回复并列，分支器才能切）；
            // 常规轮次不传，退回「接在末条之后」。
            parentOverride = parentOverride,
            nextId = { nextLocalMessageId(st) },
        )
        replaceHistory(st, res.history)
        return res
    }

    /**
     * 往本地线性历史追加一条消息，并（在 OpenAI 兼容后端下）分配本地 id 与父子链。
     *
     * 集中在这里是为了保证 id 分配只有一个入口：任何新增历史的代码路径
     * （用户提问 / 助手回复 / 工具卡片 / ask_user / 停止定稿）都不会漏掉锚点，
     * 也就不会再出现「能重新生成但锚点错位」这类半残状态。
     *
     * @return 真正入库的那条（可能已带 id/parentId）；调用方应拿它去落盘。
     */
    private fun addToHistory(
        st: SessionState,
        msg: ChatMessage,
        parentOverride: String? = null,
    ): ChatMessage {
        // 取值 + 追加必须在同一把锁内完成：否则「读到的上一条 id」可能已被并发的
        // 追加改写，父子链会接错。判定与拼装在纯函数里做（可单测），
        // 计数器 nextId 的闭包仍留在本类，回写由 historyLock 保护。
        //
        // parentOverride：编辑重发 / 重新生成要在「锚点的父」下开兄弟分支，
        // 必须显式指定；不传才退回「接在历史末条之后」的常规追加。
        return synchronized(historyLock) {
            val res = LocalMessageTree.appendTagged(st.history, msg, serverOwnsIds(), parentOverride) {
                nextLocalMessageId(st)
            }
            replaceHistory(st, res.history)
            res.stored
        }
    }

    /**
     * 把本地线性历史截断到锚点消息**之前**（锚点及其之后的全部丢弃）。
     *
     * 这是「重新生成 / 编辑重发」在无服务端状态的 OpenAI 后端上的等效实现：
     * 服务端实现是在锚点消息的父节点下开一条兄弟分支，本地线性日志没有分支概念，
     * 截断到锚点前即可保证「被丢弃的那条回复不会再进入后续上下文」。
     *
     * 新消息随后由 [addToHistory] 追加，其 parentId 自动取截断后的末条 id
     * —— 也就是被丢弃锚点原本的 parentId，树形因此保持连续。
     *
     * @return 是否找到锚点。找不到时调用方应报错退出，
     *   而不是退化成「追加到对话末尾」——那会把编辑/重生成静默变成一次普通追问。
     */
    private fun truncateHistoryAt(st: SessionState, messageId: String): Boolean {
        synchronized(historyLock) {
            val trimmed = LocalMessageTree.truncateBefore(st.history, messageId) ?: return false
            replaceHistory(st, trimmed)
            // 重新生成/编辑重发是合法重跑：同一批 id 允许再消费，故清台账
            st.consumedToolCallIds.clear()
            return true
        }
    }

    /**
     * 为缺失 id 的存量历史补齐本地 id 与父子链（**仅 OpenAI 兼容后端**）。
     *
     * 本地 id 机制上线前创建的会话，所有消息的 id 都是空串，前端同样拿不到锚点。
     * 历史加载后就地回填一次并落盘，老会话立刻可用，无需用户重开。
     *
     * @return 是否发生了回填（true 时调用方需回写磁盘，否则下次加载仍是无 id 的旧数据）。
     */
    private fun backfillLocalIds(st: SessionState): Boolean {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) return false
        synchronized(historyLock) {
            // 只补「缺失/不可达」，**不改已有 parentId**：旧实现无条件改写成「前一条的 id」，
            // 于是磁盘上真实存在的分叉（同一提问下的两条回复）会在每次打开会话时被拉平，
            // 分支切换器再也出不来，而且拉平后的链还会被写回磁盘。
            val res = LocalMessageTree.backfillIds(st.history) { nextLocalMessageId(st) }
            if (!res.changed) return false
            replaceHistory(st, res.history)
            return true
        }
    }

    /** 把本地 id 序号推进到历史中已有 id 之后，保证新发 id 不与历史撞车（会话态被 LRU 淘汰后重建时必需）。 */
    private fun syncLocalIdSeq(st: SessionState) {
        val max = synchronized(historyLock) { LocalMessageTree.maxNumericId(st.history) }
        if (st.msgIdSeq < max) st.msgIdSeq = max
    }

    /**
     * 登记「重新生成 / 编辑重发」的截断回滚点，并**立即把截断结果落盘**。
     *
     * 两个缺陷一起修掉：
     *  - 截断只改内存、磁盘还留着旧尾巴：append-only 日志冷启动会把被重新生成掉的
     *    旧分支读回来，seedOpenAIMessages 于是把同一提问的两份回答一起发给模型
     *    （表现：切走再切回 / 重启后突然多出一条重复回复）；
     *  - 没有回滚点：本轮失败时前端已把旧气泡标 dead 并移除，原回复彻底消失。
     *
     * @param before 截断**之前**的历史（失败时按它整体恢复）
     */
    private suspend fun rememberTruncateRollback(
        st: SessionState,
        sid: String,
        before: List<ChatMessage>,
        toolCallIds: Set<String> = emptySet(),
    ) {
        st.truncateRollback = before
        // 工具调用台账一并快照：截断时台账被清空，回滚若不恢复，旧工具调用 id 会重新
        // 变成「未消费」→ 同一 id 的工具调用可能被重复执行（有副作用的工具会重复写盘/删文件）。
        st.truncateRollbackToolIds = toolCallIds.toSet()
        val trimmed = historySnapshot(st)
        val tag = LocalStore.backendTag(auth.getBackend())
        saveMutex.withLock {
            LocalStore.rebuildMessages(context, tag, sid, trimmed)
            // 回滚点**落盘**：截断已落盘，若此时进程被杀，内存里的快照会丢 →
            // 原回复永久消失。落盘后即使进程被杀，重启加载时也能恢复到截断前的状态。
            LocalStore.saveTruncateRollback(context, tag, sid, before)
        }
        LogStore.i("MSG_ID", "截断已落盘（${before.size} → ${trimmed.size} 条），登记回滚点 session=$sid")
    }

    /** 本轮成功定稿（或用户主动停止）后：截断已生效，不再需要回滚点。 */
    private fun clearTruncateRollback(st: SessionState, sid: String) {
        st.truncateRollback = null
        st.truncateRollbackToolIds = null
        // 本轮已到终态（成功定稿 / 用户主动停止），分叉意图也随之确认，不再回滚。
        st.branchIntentActive = false
        st.branchPrevLeafId = null
        // 同步删掉落盘的回滚点：这一轮已到终态，重启时不该再被回滚。
        LocalStore.saveTruncateRollback(context, LocalStore.backendTag(auth.getBackend()), sid, null)
    }

    /**
     * 在**非 suspend** 的收尾路径上异步撤销截断（准备阶段失败 / 准备阶段被停止）。
     *
     * 用 scope.launch 而不是就地调用：本函数必须是同步的（它的调用方是同步收尾），
     * 而且失败/取消那一刻调用方协程往往已被取消，就地 suspend 会抛 CancellationException。
     * 新协程也顺带保证 history_reset 排在刚发出的 stopped / error 之后。
     */
    private fun rollbackTruncateAsync(sid: String?) {
        if (sid == null) return
        val s = state(sid) ?: return
        if (s.truncateRollback == null) return
        scope.launch {
            runCatching { rollbackTruncateIfAny(s, sid) }
                .onFailure { LogStore.w("MSG_ID", "异步回滚截断失败 session=$sid: ${it.message}") }
        }
    }

    /**
     * 失败回滚：把本轮「重新生成 / 编辑重发」的截断整体撤销，并让前端按恢复后的历史重建。
     *
     * 前端那边**不能**靠改 style.display 复活气泡：truncate 事件已把它们标 dead
     * （恒隐藏、不参与消息树），随后 purgeDeadMessages 还会从 DOM 里删掉。
     * 唯一确定性的恢复方式是整体重放——发 history_reset，前端清空后按 onHistory 重建。
     *
     * 只在**失败**（error）时回滚：用户主动停止（stopped）时半截回复已经落定，
     * 回滚等于把用户刚看到的内容也抹掉。
     */
    private suspend fun rollbackTruncateIfAny(st: SessionState, sid: String): Boolean {
        val before = st.truncateRollback ?: return false
        st.truncateRollback = null
        // 工具调用台账一并恢复：截断时被清空的那些 id 要回到「已消费」状态，
        // 否则回滚后同一 id 的工具调用会被当成新调用再执行一遍。
        st.truncateRollbackToolIds?.let { ids ->
            synchronized(historyLock) { st.consumedToolCallIds.addAll(ids) }
            st.truncateRollbackToolIds = null
        }
        synchronized(historyLock) { replaceHistory(st, before) }
        // 分叉意图一并撤销。
        //
        // 「重新生成 / 编辑重发」会把 activeLeafId 前移到锚点的父，并给 branchParentForNext 赋值；
        // 一旦本轮什么都没产出就失败/被撤销，历史其实回到了「重生成之前」的状态，
        // 但这两个标记还挂着 —— 用户紧接着正常发一条，那条新提问就会**凭空多出一条兄弟分支**
        //（界面上冒「分支 2/2」），而用户从没做过任何编辑重发操作。
        // 撤销时必须把「当前分支」和「下一条挂哪个父」都还原成进入本轮之前的样子。
        if (st.branchIntentActive) {
            st.activeLeafId = st.branchPrevLeafId
            persistActiveLeaf(sid, st.activeLeafId)
            st.branchParentForNext = null
            st.branchIntentActive = false
            st.branchPrevLeafId = null
            LogStore.i("MSG_ID", "分叉意图已随回滚撤销，当前分支复原 session=$sid")
        }
        val tag = LocalStore.backendTag(auth.getBackend())
        saveMutex.withLock {
            LocalStore.rebuildMessages(context, tag, sid, before)
            // 回滚点已消费：删掉落盘副本，避免下次加载把这一轮又恢复回去。
            LocalStore.saveTruncateRollback(context, tag, sid, null)
        }
        // OpenAI 无状态缓冲同样要回到截断前的状态，否则下一轮仍会把被删掉的尾巴发出去
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) seedOpenAIMessages(sid)
        LogStore.w("MSG_ID", "本轮失败，已回滚截断前的 ${before.size} 条历史 session=$sid")
        withContext(Dispatchers.Main) { emitStream(sid, "history_reset", JSONObject()) }
        return true
    }


    /**
     * 把新分配的本地消息 id 回传前端（**仅 OpenAI 兼容后端**）。
     *
     * 复用前端已有的 `message_id` 事件：DeepSeek 后端由服务端事件触发，
     * OpenAI 后端由这里合成触发，前端 assignMessageIds() 无需区分来源。
     * 工具续聊轮里工具卡片也会占用一个 id，事件随即把它推进到下一轮的助手 id——
     * 前端 assignMessageIds() 有「气泡已有 id 则只推进不重挂父」的分支，正好兼容。
     */
    private suspend fun emitLocalMessageId(sid: String, messageId: String) {
        if (messageId.isBlank()) return
        syncMessageIdState(sid, messageId)
        withContext(Dispatchers.Main) {
            emitStream(sid, "message_id", JSONObject().put("id", toLocalId(sid, messageId)))
        }
    }

    /**
     * 把本轮 **user 消息**的本地 id 回传前端（**仅 OpenAI 兼容后端**，DeepSeek 由服务端分配）。
     *
     * 走独立的 `user_id` 事件而非 `message_id`：`message_id` 的前端语义是「助手消息锚点」，
     * 塞进 user id 会污染 assignMessageIds 的成对回填（见那里的说明）。
     *
     * **为什么必须单独发、且必须早于助手 message_id**：
     *  1. 本地 id 由 [nextLocalMessageId] 单调分配，而**工具卡片也占号**。PTC 一轮里
     *     user=k、run_code 卡片=k+1、assistant=k+2，前端按「assistantId - 1」反推用户气泡
     *     拿到的是**工具卡片的 id** —— 点「编辑重发」时 truncateHistoryAt 命中卡片而非提问，
     *     原提问留在上下文里，表现为「编辑重发没替换原消息、新旧两个问题都在」。
     *     该反推只在 DeepSeek 逆向的服务端 id 空间成立（user/assistant 成对 +1）。
     *  2. 早发还覆盖了「本轮没有助手 id」的三条路径：空回复、用户中途停止、出错。
     *     这三种情况下一条 message_id 都不会到达，用户气泡若只在那时才拿 id 就永远没有锚点，
     *     「编辑重发」只能退回「改父锚点当普通消息发」的老路（无编辑条、不分叉）。
     */
    private suspend fun emitLocalUserId(sid: String, userMessageId: String) {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) return
        if (userMessageId.isBlank()) return
        withContext(Dispatchers.Main) {
            emitStream(sid, "user_id", JSONObject().put("id", toLocalId(sid, userMessageId)))
        }
    }

    /**
     * 通知前端：本地历史已在锚点处截断，请把该锚点及其之后的气泡一并作废。
     *
     * 前端自己只隐藏了被重生成/被编辑的那一条（`oldRow.style.display = "none"`），
     * 它后面的气泡仍在 DOM 里。不通知的话，重新生成中间某条回复后会看到
     * 「新回复插在中间、旧尾巴还挂在下头」，直到切走再切回才恢复。
     * 这里发 truncate 事件让前端把这些节点标 dead（不参与消息树、恒隐藏），
     * 比整页重建 onHistory 轻得多，也不会打断正在进行的流。
     */
    private suspend fun emitTruncateFrom(sid: String, messageId: String) {
        withContext(Dispatchers.Main) {
            // 入参就是**本地 id**（本地历史与前端气泡同处一个 id 空间）
            emitStream(sid, "truncate", JSONObject().put("id", messageId))
        }
    }

    /** 同步 st.parentMessageId / streamMessageId（与 DeepSeek 后端的 MessageId 分支保持一致的状态副作用）。 */
    private fun syncMessageIdState(sid: String, messageId: String) {
        val st = state(sid) ?: return
        st.parentMessageId = messageId
        st.streamMessageId = messageId
    }

    /**
     * 灌入历史（加载成功后调用）。
     * @param persist 是否全量回写日志：远端拉取的历史（DeepSeek）需要落盘同步；
     *   从本地日志读出的内容与磁盘同源，回写是纯冗余，传 false 跳过
     *   （旧格式迁移已下沉到 PersistenceCoordinator.load 内完成，不再依赖这趟往返）。
     */
    fun setHistory(sessionId: String, list: List<ChatMessage>, persist: Boolean = true) {
        installHistory(sessionId, list, persist, null)
    }

    private fun installHistory(sessionId: String, list: List<ChatMessage>, persist: Boolean, ownerEpoch: Long?) {
        val sid = sessionId
        val st = stateFor(sid)
        val tag = LocalStore.backendTag(auth.getBackend())
        // 崩溃恢复：上一轮「重新生成 / 编辑重发」的截断**已经落盘**，但那一轮没走到终态
        // （成功会 clear 回滚点、失败会回滚、停止会定稿）→ 回滚点文件还在，说明这一轮没完成。
        // 此时磁盘上已是截断后的历史，不恢复就等于原回复永久消失（进程被杀/崩溃场景）。
        // 恢复成截断**前**的样子最贴近事实：那一轮什么都没产出。
        val rollbackSnapshot = LocalStore.loadTruncateRollback(context, tag, sid)
        val restored = rollbackSnapshot != null && rollbackSnapshot.isNotEmpty()
        val effective = if (restored) rollbackSnapshot else list
        val snapshot: List<ChatMessage>
        synchronized(historyLock) {
            st.history.clear()
            st.history.addAll(effective)
            snapshot = st.history.toList()
        }
        if (restored) {
            // 落盘恢复结果并清掉回滚点文件（这一轮已作废，别再恢复第二次）
            scope.launch {
                saveMutex.withLock {
                    LocalStore.rebuildMessages(context, tag, sid, snapshot)
                    LocalStore.saveTruncateRollback(context, tag, sid, null)
                }
            }
            LogStore.i("MSG_ID", "检测到未完成的截断（进程曾被杀），已恢复到截断前 ${snapshot.size} 条 会话=$sid")
        }
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
            // ⚠️ 顺序有讲究：必须**先把计数器推到历史已有最大 id 之后**，再回填缺失的 id。
            // 反了的话（混合历史：部分消息带 id、部分不带）新分配的 id 会从 1 重新开始，
            // 与已有 id 直接撞车——撞车后按 id 定位的重新生成 / 删除会作用到**另一条**消息上。
            syncLocalIdSeq(st)
            // 补齐存量会话缺失的本地 id（老数据全部为空串），让「重新生成 / 编辑重发」
            // 立刻有锚点可用；回填过就必须落盘，否则下次加载又退回无 id 状态。
            if (backfillLocalIds(st)) {
                val fixTag = LocalStore.backendTag(auth.getBackend())
                val fixed = synchronized(historyLock) { st.history.toList() }
                scope.launch {
                    saveMutex.withLock { LocalStore.rebuildMessages(context, fixTag, sid, fixed) }
                }
                LogStore.i("OPENAI", "存量会话补齐本地消息 id: ${fixed.size} 条, 会话=$sid")
            }
            // 回填可能又消耗了几个 id，再推一次保证后续新发 id 一定在历史之后
            syncLocalIdSeq(st)
            // OpenAI 兼容后端：用已加载的历史重新播撒无状态消息缓冲，恢复多轮上下文
            seedOpenAIMessages(sid, ownerEpoch = ownerEpoch)
            // 播撒完再补：老会话缓冲里那几条「当年只进缓冲、没落盘」的插话，必须在它们被下一次
            // seed 冲掉之前变回历史消息（否则又是「请求流水有、会话记录没有」）。
            adoptSteerOrphansFromBuffer(sid, st, tag)
        }
        if (!persist) return
        scope.launch { saveMutex.withLock { LocalStore.rebuildMessages(context, tag, sid, snapshot) } }
    }

    /**
     * 把「缓冲里有、历史里没有」的插话补回历史并落盘（老会话读回时的自愈）。
     *
     * 旧实现把插话只写进无状态缓冲、从不落盘：那些会话的每一份历史重播都靠内存缓冲撑着，
     * 一旦 seed（删除消息 / 切回会话 / 池冷重建）就永久丢失 —— 请求流水里有、会话记录里没有。
     * 现在插话一律走 claimSteeringInto 落成历史消息，但已经这样丢过的老会话需要一次回补：
     * 缓冲里带 `localId` 的那几条就是**历史派生**的（seed/播撒出来的），不带 `localId` 才是当年
     * 直接塞进去的旁路插话 —— 只有后者需要补，补完从缓冲摘掉，避免同一句话在请求里出现两遍。
     *
     * 回补位置是历史末尾（就是它当年「说到一半插进去」的位置），父链由 addToHistory 正常续接。
     */
    private fun adoptSteerOrphansFromBuffer(sid: String, st: SessionState, tag: String) {
        // 历史里已有的正文不再补：吸附的判据只有「user + 没有 localId」，而**压缩检查点**
        // 恰好也满足这两条 —— 它由 seedOpenAIMessages 依据 compaction 事件重建进缓冲，
        // 天生没有 localId。不判重的话，每打开一次会话就把它当插话补进历史末尾再落盘：
        // 实测同一个摘要在日志里堆了 9 份，用户看到一大段自己没打过的话。
        //
        // 为什么不在判据里直接排除检查点：那条吸附路径是检查点**唯一**能进历史消息的通道，
        // 堵掉它，压缩后界面上就一张摘要卡片都没有（前端只认 message 事件，不认 compaction 事件）。
        // 所以这里只做「已经补过就不再补」，卡片照常出现一次。
        val alreadyInHistory = synchronized(historyLock) {
            st.history.mapNotNull { it.content }.toHashSet()
        }
        val orphans = st.openAIMessages.filter {
            it.role == "user" && it.localId == null && !it.content.isNullOrBlank() &&
                // 只对**检查点**判重，不对普通插话判重。
                // 普通插话按内容判重会误伤真人：「编译debug包」这种话用户真的会连打三次，
                // 三次都是独立发言，第三、四次被当成重复吞掉就是丢消息。
                // 而检查点是系统生成的、内容相同的多份必然是同一次压缩留下的，判重才对。
                !(isCheckpointContent(it.content) && it.content in alreadyInHistory)
        }.map { it.content!! }
        if (orphans.isEmpty()) return
        // 先从缓冲摘掉：它们已经由历史接管，留着会让同一次请求里出现两遍。
        // 只摘真正补进去的那几条（orphans）：已经被判重跳过的检查点要留在缓冲里，
        // 它正是「这份缓冲已压缩过」的标记（isCheckpointMessage 靠它判断要不要沿用），
        // 摘掉会让下一轮从磁盘整段重铺，压缩成果白做。
        val orphanSet = orphans.toHashSet()
        st.openAIMessages.removeAll {
            it.role == "user" && it.localId == null && !it.content.isNullOrBlank() && it.content in orphanSet
        }
        // 落盘跑在协程里：调用点 [setHistory] 是同步的（Tabs 的后台线程 / WebApiServer），
        // 不能挂起等磁盘；顺序仍是「先进历史、再落盘」，与主路径一致。
        scope.launch {
            saveMutex.withLock {
                for (text in orphans) {
                    persistSteerAsHistory(sid, st, text, tag)
                }
            }
            LogStore.w("INBOX", "缓冲里未落盘的插话已补进历史 session=$sid 条数=${orphans.size}")
        }
    }

    /**
     * 惰性补齐 OpenAI 兼容会话的上下文缓冲（system + 完整历史）。
     *
     * 无状态缓冲只在本 ChatBridge 实例的内存态里累积；会话历史通常由手机端 Tabs 打开会话时
     * 经 setHistory 灌入。WebApiServer 使用独立的 ChatBridge（无 WebView/无 Tabs），冷启动后
     * 缓冲为空——此时 openAIRequest 只会补 system + 当前 user，整段历史丢失，表现为
     * 「Web 请求构造不带历史记录」。本方法在发送/重新生成/编辑前惰性补一次（幂等，仅一次）：
     * 磁盘有该会话消息日志就整体读回并播撒缓冲。
     */
    private fun ensureOpenAIContextSeeded(sid: String, ownerEpoch: Long? = null) {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) return
        val st = stateFor(sid)
        if (st.sessionHistoryLoaded == sid) return   // 本实例已加载过（Tabs 打开或上次惰性补齐）
        val tag = LocalStore.backendTag(auth.getBackend())
        val local = runCatching {
            // 当前后端的命名空间（Web 自动化是 wa）——写死 oa 会让 wa 会话每次请求都丢历史
            LocalStore.loadMessages(context, tag, sid)
        }.getOrElse { e ->
            // 读盘失败**绝不置位** sessionHistoryLoaded：置了本进程就永久跳过补种，
            // 之后每条请求只剩 system + 当前消息（整段历史丢失，即「冷启动不带上下文」）。
            // 不置位则下次发送自动重试。与 DeepSeek 路径「仅 hist>0 才置位」的守卫同源。
            LogStore.w("OPENAI", "冷启动补历史读盘失败（不置位，下次发送重试）sid=$sid: ${e.message?.take(120)}")
            return
        }
        if (local.isNotEmpty()) {
            // 桌面冷启动可能没有 Tabs 回填 activeLeafId。已有内存选择优先，避免切到磁盘末支。
            val savedLeaf = if (st.activeLeafId == null) runCatching {
                LocalStore.loadSessions(context, tag).firstOrNull { it.id == sid }?.activeLeafId
            }.onFailure { LogStore.w("BRANCH", "读取会话分支失败：${it.javaClass.simpleName}") }.getOrNull() else null
            if (ownerEpoch != null && (ownerEpoch != st.roundEpoch || roundAborted(st))) {
                throw CancellationException("冷启动加载期间请求已停止或被取代")
            }
            if (!savedLeaf.isNullOrBlank() && local.any { it.id == savedLeaf } && st.activeLeafId == null) {
                st.activeLeafId = savedLeaf
            }
            installHistory(sid, local, persist = false, ownerEpoch = ownerEpoch)
        }
        // 读盘成功才置位（含空历史：新会话本就无需播撒；「为空但实际有历史」只会由读失败造成，
        // 已在上方 return 阻断）。
        st.sessionHistoryLoaded = sid
    }

    /**
     * 惰性补齐 DeepSeek 逆向协议的续聊锚点（current_message_id → st.parentMessageId）。
     *
     * DeepSeek 是服务端消息树，续聊请求必须带 parent_message_id；缺省会被服务端当成
     * 「开新分支」，模型看不到任何历史（表现为「Web 请求不带历史记录」）。手机端由
     * Tabs 打开会话时经 getHistoryMessages 设锚点；WebApiServer 的独立 ChatBridge（无 Tabs）
     * 冷启动后从未拉取，这里在发送前惰性取一次并落 st.parentMessageId。
     *
     * ⚠️ 关键守卫：只有当服务端返回的消息数确实 > 0 时才把 sessionHistoryLoaded = sid。
     *    仅有 anchor 存在不够——新会话在个别时序下可能拿到 current_message_id 但 hist
     *    仍为空（首条 message 刚写入、列表快照尚未生成）。此时若强行标 loaded，
     *    ChatBridge.sendMessage 会把首发用户消息当非首发处理，跳过 composeDeepSeek
     *    的行式 system/tools 注入——模型不知自身角色也看不到工具清单，表现为「新会话
     *    下模型完全不肯发 tool_call」。此处与 Tabs.kt 中
     *    if (list.isNotEmpty()) markSessionHistoryLoaded 的守卫同源（commit 86f86192）。
     *
     * 拉取失败或 hist 为空两种情形：都不置位 sessionHistoryLoaded，仅置 deepseekAnchorSeeded
     * 阻断下次重入的 API 调用（避免每条消息都去打远端），同时保留 isFirstMessage=true
     * 让首发用户消息仍能走系统提示词注入。
     */
    /**
     * 这条消息是不是压缩留下的**检查点块**（`<compacted-summary>` 摘要）。
     *
     * 用它判断「当前缓冲是否已经是压缩后的形态」：若是，发新消息时就该在它后面接着写，
     * 而不是从存档历史整段重铺（那会把刚压掉的内容原样铺回来，压缩变成白做）。
     */
    private fun isCheckpointMessage(msg: com.mcp.llm.ChatMessage): Boolean =
        msg.role == "user" && isCheckpointContent(msg.content)

    /**
     * 正文是不是压缩检查点。
     *
     * 只看正文标记，不看来源：检查点由压缩层直接塞进缓冲，那条消息没有 source；
     * 而已经泄漏进历史的老数据（被孤儿吸附当成插话补进去的那些）同样只有标记。
     * 两个消费点共用这一个判据：换缓冲时认得它，吸附插话时排除它。
     */
    private fun isCheckpointContent(text: String?): Boolean =
        text?.contains("<compacted-summary>") == true

    /**
     * 把一次成功的压缩写成会话日志里的一条**检查点事件**。
     *
     * 记三件事：摘要原文、被替换掉多少条对话消息、尾部保留了多少条。三者足以在任何时候
     * 把「压缩后的形态」重建出来，而不必改动任何一条历史消息行（老会话因此零风险）。
     *
     * 只对无状态后端（OpenAI 兼容）生效：DeepSeek 逆向的压缩是服务端会话轮换，语义不同。
     */
    private fun persistCompactionCheckpoint(sid: String, st: SessionState, outcome: CompactionTransaction.Outcome) {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) return
        val summary = outcome.checkpointSummary
        if (summary.isBlank()) return
        runCatching {
            val start = com.mcp.compaction.CheckpointAnchor.locate(
                historySnapshot(st), outcome.messages, outcome.retainedCount,
            )
            if (start == null) LogStore.w("COMPACT", "保留起点无法确认，重建时将保留完整历史")
            com.mcp.data.LocalStore.appendCompactionCheckpoint(
                context,
                com.mcp.data.LocalStore.backendTag(auth.getBackend()),
                sid,
                summary,
                outcome.shadowedCount,
                outcome.retainedCount,
                retainedStart = start,
            )
            LogStore.i("COMPACT", "压缩检查点已落盘 session=$sid 替换 ${outcome.shadowedCount} 条, 保留 ${outcome.retainedCount} 条")
        }.onFailure { LogStore.w("COMPACT", "压缩检查点落盘失败 session=$sid: ${it.message?.take(80)}") }
    }

    /**
     * 压缩后把检查点（摘要）写进**历史**并通知前端显示摘要卡片。
     *
     * 为什么必须做：压缩只把检查点塞进 openAIMessages（内存缓冲，给模型看），历史里没有它。
     * 前端只认历史消息（renderHistoryMessage → isCompactCheckpoint → addHistoryCompactRow），
     * 于是「压缩后界面上看不到摘要卡片」—— 只有冷启动时 installHistory 里
     * [adoptSteerOrphansFromBuffer] 顺手把检查点补进历史，才显示出来（用户原话：
     * 「压缩了上下文，上下文摘要怎么没显示，冷启动才显示」）。
     *
     * 与 adoptSteerOrphansFromBuffer 的判重一致：历史里已有同内容摘要就不再补
     * （否则每压一次就堆一份）。
     */
    private fun adoptCompactionIntoHistory(sid: String, st: SessionState, outcome: CompactionTransaction.Outcome) {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) return
        val summary = outcome.checkpointSummary
        if (summary.isBlank()) return
        val text = ContextCompactor.COMPACT_CHECKPOINT_PREAMBLE +
            "\n\n<compacted-summary>\n" + summary + "\n</compacted-summary>"
        runCatching {
            val already = synchronized(historyLock) {
                st.history.any { it.content == text }
            }
            if (already) return
            val stored = synchronized(historyLock) {
                addToHistory(st, ChatMessage(isUser = true, content = text, source = ContextCompactor.COMPACT_SOURCE))
            }
            val tag = LocalStore.backendTag(auth.getBackend())
            LocalStore.appendMessage(context, tag, sid, stored)
            // 通知前端插一张摘要卡片（前端 addHistoryCompactRow）。
            // 只插卡不动 busy：压缩发生在请求发出前，此刻「发送中」状态不能被 history_reset 那种
            // 「复位按钮」的事件打断。
            emitFor(sid, "compact_summary", JSONObject().put("text", text).put("id", stored.id))
            LogStore.i("COMPACT", "压缩摘要已写进历史并通知前端 session=$sid id=${stored.id}")
        }.onFailure { LogStore.w("COMPACT", "压缩摘要写进历史失败 session=$sid: ${it.message?.take(80)}") }
    }

    private fun ensureDeepSeekAnchor(sid: String) {
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) return
        val st = stateFor(sid)
        if (st.deepseekAnchorSeeded || st.parentMessageId != null) return
        val token = auth.getToken()
        if (token.isNullOrEmpty()) return
        // 轮转后真正的服务端会话是 st.serverSessionId；拿本地 sid 去拉会读到**旧会话**的
        // 锚点与历史，把新会话的 parent 指回旧会话（服务端会开新分支，历史丢失）。
        val serverSid = st.serverSessionId ?: sid
        val anchorPair = try {
            DeepSeekApi.getHistoryMessages(token, serverSid)
        } catch (e: Exception) {
            // 网络/服务异常：不置位 seeded，下一条消息自动重试
            LogStore.w("NET", "DeepSeek 冷启动取锚点失败 sid=$sid serverSid=$serverSid: ${e.message?.take(120)}")
            return
        }
        val anchor = anchorPair.first
        val histSize = anchorPair.second.size
        if (anchor.isNullOrBlank() || histSize == 0) {
            // 新会话（anchor 空 或 hist 空 任一成立）：回退本地持久化的 currentMessageId（App/Weixin 同款兜底）
            val local = runCatching {
                LocalStore.loadSessions(context, LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE))
                    .firstOrNull { it.id == sid }?.currentMessageId
            }.getOrNull()
            // 本地持久化的锚点可能已被脏值污染（历史 bug 把文件 id 写进 current_message_id）。
            // 非 1..u32 的锚点一律不采用：留空让服务端回退到「新分支」，也比发一个错父强。
            if (isValidServerMessageId(local)) {
                st.parentMessageId = local
            } else if (!local.isNullOrBlank()) {
                LogStore.w("NET", "本地锚点非法（非 1..u32，疑似文件 id），已忽略 sid=$sid anchor=$local")
            }
            // 服务端会话是空的 = 新的服务端会话：它的 system 段还没被注入过，
            // 旧指纹（属于上一个服务端会话）必须作废，否则「新会话首条」会被误判成
            // 「系统段没变 → 跳过注入」，模型在这一整个会话里都看不到工具协议。
            st.lastInjectedSystemHash = ""
            st.deepseekAnchorSeeded = true
        } else {
            // 已有历史会话：远端确认非空 hist —— 才认定「已加载过」
            st.parentMessageId = if (isValidServerMessageId(anchor)) anchor else null
            if (st.parentMessageId == null) {
                LogStore.w("NET", "服务端返回的锚点非法（非 1..u32），已丢弃 sid=$sid anchor=$anchor")
            }
            st.sessionHistoryLoaded = sid
            st.deepseekAnchorSeeded = true
            // B9：锚点落盘（per-session 小文件）。远端仍是权威，但离线/后续冷启动可直接复用，
            // 不必每次都拉整棵历史（多端同时聊天时以远端为准，故不做 local-first）。
            runCatching {
                LocalStore.saveSessionCurrentId(
                    context, LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE), sid, st.parentMessageId
                )
            }
            LogStore.i("NET", "DeepSeek 冷启动补齐续聊锚点 session=$sid anchor=$anchor histSize=$histSize")
        }
    }

    /** 用加载到该会话历史缓冲的本地历史重新构造 OpenAI 后端的无状态消息缓冲。 */

        /**
         * 当前分支链：从 [SessionState.activeLeafId] 回溯到根的那一支。
         *
         * 本地日志保留全部兄弟分支（重新生成 / 编辑重发都是「开新支」，旧的留在磁盘上供用户切回），
         * 但喂给模型的只能是一条链 —— 否则同一提问的两条回答会同时进入上下文，
         * 模型会看到自己"说过两次"，表现为答非所问或自我矛盾。
         *
         * 没有选中记录（老会话 / 首轮）时取列表末尾那条所在的支。
         */
        private fun branchChainOf(st: SessionState): List<ChatMessage> = synchronized(historyLock) {
            val chain = com.mcp.core.chat.LocalMessageTree.pathToLeaf(st.history, st.activeLeafId)
            // 叶子已删除时仍只取末条所在的路径。无本地 id 的旧历史保留线性回退。
            chain.ifEmpty {
                LocalMessageTree.pathToLeaf(st.history, null).ifEmpty { st.history.toList() }
            }
        }

        /**
         * 取链 + **兜底补齐尾巴**：任何「链没有走到历史末条、但末条可以从链尾唯一地接上」的情况，
         * 都在这里补回来。
         *
         * 与 seedOpenAIMessages 里那段补链是同一件事的两个时机：
         *  - 那里是「整段重铺」时补（走的是种子路径）；
         *  - 这里是「每轮取上下文」时补（工具续聊 / 溢出重试都走这里，不一定重铺）。
         *
         * 判据只看「唯一孩子」：历史是树，只有分叉点才有多个孩子。从链尾出发沿唯一孩子
         * 走到的所有节点，都属于同一条对话的延续，不存在选错分支的可能。
         */
        private fun branchChainWithTail(st: SessionState): List<ChatMessage> = synchronized(historyLock) {
            val chain = branchChainOf(st)
            val extended = LocalMessageTree.extendUniqueTail(st.history, chain)
            if (extended.size > chain.size) {
                LogStore.i("OPENAI", "分支链尾巴缺失，已补齐 ${extended.size - chain.size} 条")
            }
            extended
        }
    
        private fun seedOpenAIMessages(
            sid: String, tools: List<ToolDef>? = null, ownerEpoch: Long? = null, throughId: String? = null,
        ) {
        val st = stateFor(sid)
        // 铺缓冲时要把磁盘上的外置引用还原成原文（见 [resolveStoredReference]）。
        val tag = LocalStore.backendTag(auth.getBackend())
        // 正在跑的流是**同一份缓冲的当前尾部**：整段 clear + 从历史重播会把「刚发出、还没落盘的
        // 这一轮提问」抹掉，请求于是只剩上一轮 —— 模型答的是上一句（「发第 6 次却回第 5 次」）。
        // 这不是防并发，是所有权：流在跑 = 缓冲归它；重建要等在跑的这一轮结算完。
        //
        // 判据用 [SessionState.sendJob]（发送/上传/构造请求这一整段流水线的句柄），不是 isBusy：
        // isBusy 覆盖「从点击发送到 done」的整个周期，可这一窗口内**缓冲里已经有本轮提问了**
        // （openAIRequest 把它加进去之后才发请求），此时重建才是真正的破坏。
        // 而 sendJob 还在跑、请求还没构造出来时，重建反而是无害的（本轮提问尚未入缓冲）。
        // 旧写法拿 isBusy 当判据，导致每一条消息都跳过 seed，日志里刷满「流仍在跑，跳过播撒」
        // —— 那是一条永远不会自己消失的噪声，也掩盖了「到底哪次真的需要跳过」。
        // 本轮发送者在组装请求前主动重建。外部刷新仍需等待。
        if (ownerEpoch != null && (ownerEpoch != st.roundEpoch || roundAborted(st))) {
            throw CancellationException("本轮请求已停止或被取代")
        }
        if (st.pipelineActive && ownerEpoch == null) {
            // 记下「这次被挡下了」：等这条流水线结束、流也收尾之后必须补做，
            // 否则缓冲会一直停在「本轮 + 没重播」的形态（下一轮又是同一个坑）。
            st.seedDeferred = true
            LogStore.w("OPENAI", "发送流水线仍在跑，跳过播撒无状态缓冲（已登记补做）session=$sid")
            return
        }
        // 精确锚点先校验再改缓冲，不能把旧回复作为唯一后代重新接入。
        val (selected, branchChain) = synchronized(historyLock) {
            st.activeLeafId to if (throughId == null) branchChainWithTail(st)
                else LocalMessageTree.pathThroughAnchor(st.history, throughId)
        }
        val explicitLeaf = throughId != null || !selected.isNullOrBlank()
        // 重铺前快照：易变段要按**原位**插回（见 [reinsertVolatileAtOldSlots]）。
        // 真机 oa-29dd552b seq 4173→4174：冷启动首轮 [system, 记忆索引, user] 被重铺成
        // [system, user, 记忆索引]，同一份索引从下标 1 搬到下标 2 → 整轮 0 命中
        //（10637 token 全价）。插回原位后新缓冲与旧缓冲逐字节一致，前缀不断。
        val oldSurface = st.openAIMessages.toList()
        val oldSentParts = HashMap(st.sentVolatileParts)
        st.openAIMessages.clear()
        // 与 [seedOpenAIMessagesForDeepSeek] 同理：重铺后缓冲里没有任何易变段，
        // 快照必须一起清，否则下一轮会误判「这些段已经发过」。
        st.sentVolatileParts.clear()
        // 易变段快照一并作废（观测用，不参与任何判定）。
        st.volatileContent = ""
        // ⚠️ 这里**不能**清磁盘槽位快照：本函数后面（reinsertVolatileFromDiskSlots）
        // 还要读它把易变段按原下标插回；清了就插不回，前缀从原槽位处断开。
        invalidateTokenAnchor(st)
        st.pendingToolMeta.clear()
        st.openAIMessages.add(
            com.mcp.llm.ChatMessage(
                role = "system",
                content = buildOpenAISystemContent(sid),
                cacheControl = EPHEMERAL_CACHE_CONTROL
            )
        )
        // 仅无显式选择时允许补全末条 user。选中分支已有唯一后代补链。
        //
        // 反例（真机）：activeLeafId 落在当前提问之前（前端切过分支、或树里出现旁支），
        // 链止步于上一轮 → 请求里根本没有这一句，模型答的是上一句（「发第 6 次却回第 5 次」）。
        // 这里不放宽成「全量历史」（那会让兄弟分支一起进上下文），只把尾巴接到真实末条 user 上。
        val tailUser = if (explicitLeaf) null else synchronized(historyLock) {
            st.history.lastOrNull { it.isUser && it.content.isNotBlank() }
        }
        val effectiveChain = if (tailUser != null && branchChain.none { it.id == tailUser.id }) {
            // ⚠️ 只把 tailUser 一条接到链尾是不够的：链停在上一轮提问、而末尾这条提问
            // 是在中间那条助手回复之后追加的，中间的助手消息会被整条跳过。
            //
            // 真机现场（2026-12-01）：用户问「看一下你上一条的回复是啥」，请求里
            // 17(user) 直接接 19(user)，id=18 那条 516 字的助手回复整条不见 ——
            // 模型于是答不出上一条是什么。落盘的 active_leaf_id=23 恰好是一条 user，
            // 下次打开会话还会再丢它的助手回复 24。
            //
            // 正确做法：从 tailUser 沿 parentId 往上回溯，直到撞上链里已有的 id，
            // 把这段**路径**整体补到链尾（反序后追加）。中间不管夹几条助手消息、
            // 几条工具卡片都不会漏。成环脏数据由 seen 集合挡住。
            val byId = synchronized(historyLock) {
                val m = HashMap<String, ChatMessage>(st.history.size * 2)
                for (h in st.history) if (h.id.isNotBlank()) m[h.id] = h
                m
            }
            val have = HashSet<String>(branchChain.size * 2)
            for (h in branchChain) if (h.id.isNotBlank()) have.add(h.id)
            val missing = ArrayList<ChatMessage>()
            val seen = HashSet<String>()
            var cur: ChatMessage? = tailUser
            while (cur != null && cur.id.isNotBlank() && !have.contains(cur.id) && seen.add(cur.id)) {
                missing.add(cur)
                val pid = cur.parentId
                cur = if (pid.isBlank()) null else byId[pid]
            }
            if (cur != null && cur.id == branchChain.lastOrNull()?.id) {
                missing.reverse()
                LogStore.w("OPENAI", "分支链未包含最新提问，已补齐 ${missing.size} 条 session=$sid")
                branchChain + missing
            } else branchChain
        } else branchChain
        // ── 显式指定的分支叶子：整段重铺时必须按它收链 ────────────────────────
        //
        // 复现（真机 2026-11）：「前端切换选中分支」→ 紧接着队列里的消息出队发送。
        // selectBranch 已经正确设了 activeLeafId 并重建过一次缓冲，但排队消息那次发送
        // 又走了一遍 seed：它先把「末条 user」补到链尾，接着下面的检查点还原按
        // 「历史链长度 − retained」重算切点，等于把链换回**末尾那条支**的内容。
        // 最终请求里既有旧支的正文、又有新支的提问 —— 日志表现为
        // `分支链未包含最新提问 id=606，已补到链尾` 与 `切换选中分支 leaf=605` 前后打架。
        //
        // 判据：activeLeafId 非空 = 用户显式选过某条支，此时「末条 user 在链上」不是必要条件
        // （那条提问可能属于另一条支）。保留越界补链作为兜底，但不再让它改写检查点切点。
        // ── 压缩检查点还原：让「压缩成果」跨过整段重铺存活 ────────────────────
        //
        // 本地历史是 append-only 的完整树，压缩只改了内存缓冲 + 落一条旁路检查点。
        // 此前 [loadCompactionCheckpoint] **没有任何调用方**（只写不读），于是任何一次整段
        // 重铺（切分支 / 重生成 / 启动加载 / seedDeferred 补做）都会把被摘要掉的历史原样铺回来，
        // 压力立刻回到压缩前 → 下一轮再压一次 → 日志里「压完接着压、压完还是超」。
        // 从固定的历史锚点重放。按当前长度倒数会丢掉压缩后每次追加挤出的旧消息。
        val ckpt = if (throughId != null || auth.getBackend() == BackendType.DEEPSEEK_REVERSE) null else runCatching {
            com.mcp.data.LocalStore.checkpointForBranch(
                context,
                com.mcp.data.LocalStore.backendTag(auth.getBackend()),
                sid,
                effectiveChain,
            )
        }.getOrNull()
        var seedFrom = 0
        var ckptSummary: String? = null
        if (ckpt != null) {
            val (summary, start) = ckpt
            val leafOnChain = !explicitLeaf || branchChain.any { it.id == selected }
            if (leafOnChain && summary.isNotBlank() && start in 1 until effectiveChain.size) {
                seedFrom = start
                ckptSummary = summary
            }
        }
        // 自动唤醒正文是 live 缓冲里有、历史正文里没有的模型上下文；按锚点补回，
        // 否则 app 重启后的第一次 seed 会在它出现的位置和 live 分叉，整段前缀失效。
        //
        // 旁路记录写在请求发出**之前**：若那一轮随后失败 / 被停止（锚点之后根本没有落盘的
        // 助手回复），把记录注入会在历史中间凭空多出一条无人回复的 user 消息。只认
        // 「锚点后（跳过同轮插话/通知）紧邻的那条历史消息属于助手侧（非 user）」的记录 ——
        // 那才证明这一轮真的产生了回复。
        val autoWakeRecords = loadAutoWakePromptRecords(sid)
        val autoPromptsByAnchor = autoWakeRecords.groupBy { it.anchorId }
        val autoWakeAnchorsWithReply = HashSet<String>()
        run {
            val seededChain = effectiveChain.drop(seedFrom)
            for (i in 0 until seededChain.size - 1) {
                val anchor = seededChain[i].id.takeIf { it.isNotBlank() } ?: continue
                var j = i + 1
                // 自动唤醒轮可能同时领到插话/后台通知：它们会落成 source 非空的历史 user 消息。
                // 只跳过这些同轮插话；普通用户提问（source 为空）不跳，避免把下一轮问答误判成回复。
                while (j < seededChain.size && seededChain[j].isUser && seededChain[j].source.isNotEmpty()) j++
                if (j < seededChain.size && !seededChain[j].isUser) autoWakeAnchorsWithReply.add(anchor)
            }
        }
        val visionAttachmentStamps = loadVisionAttachmentStamps(sid)
        synchronized(historyLock) {
            fun injectAutoPrompts(anchorId: String) {
                if (anchorId.isBlank() || anchorId !in autoWakeAnchorsWithReply) return
                autoPromptsByAnchor[anchorId]?.forEachIndexed { idx, record ->
                    st.openAIMessages.add(
                        com.mcp.llm.ChatMessage(
                            role = "user",
                            content = record.content,
                            // 非空 localId：seed 的孤儿插话回收只处理 null，不能把
                            // 自动唤醒正文误补成一条历史用户消息。
                            localId = "auto-wake:$anchorId:$idx",
                        )
                    )
                }
            }
            // 检查点两条（摘要 + 承接语）必须由同一份构造生成，否则 isCheckpointMessage 匹配不上。
            if (ckptSummary != null) {
                st.openAIMessages.addAll(contextCompactor.checkpointPair(ckptSummary))
                LogStore.i(
                    "COMPACT",
                    "按压缩检查点重建缓冲 session=$sid 摘要 ${ckptSummary.length} 字，跳过前 $seedFrom 条历史，" +
                        "保留 ${effectiveChain.size - seedFrom} 条"
                )
            }
            for (batch in ToolBatchReplay.batches(effectiveChain.drop(seedFrom))) {
                val h = batch.first()
                // ⚠️ 跳过历史里的压缩检查点消息（<compacted-summary>）：
                //    ckptSummary != null 时上面已经用 checkpointPair 重建了一份摘要；
                //    历史里还留着 adoptCompactionIntoHistory 写进去的那条（source=compaction），
                //    以及更早被 adoptSteerOrphansFromBuffer 吸附进去的旧摘要（source=steer）。
                //    不跳过 → 上下文里同时有 3 份摘要（ckpt 重建 + 旧 + 新），且旧新内容冲突
                //    （真机 oa-8a2adc48：982 是 14.7KB 旧摘要、1086 是 19.2KB 新摘要，两份都进了
                //    seed 后的缓冲）。
                //    只在 ckptSummary != null 时跳过：没有 ckpt 时历史里的检查点是唯一的摘要。
                if (ckptSummary != null && h.isUser && isCheckpointContent(h.content)) continue
                if (h.toolCall != null) {
                    // 与续聊一致：一批调用共用 assistant，再按原调用顺序重放全部结果。
                            // 后台回执卡片只在 UI 历史里存在；live 缓冲从来没有这张
                            // display-only 工具卡，模型看到的是自动唤醒正文。所有这类卡
                            // 都跳过：没有自动唤醒记录的旧卡在 live 里同样不存在。
                            val records = batch.map { it.toolCall!! }
                        .filterNot {
                            // PTC 内 ask_user 的持久化卡片是界面折叠卡；live 请求里
                            // 用户回答已经随 run_code 结果返回，单独回放这张卡只会
                            // 在重启后多出一对 function_call/output，把后续前缀顶开。
                            it.id.startsWith("ptc-ask-") ||
                                com.mcp.llm.DisplayOnlyToolCalls.isDisplayOnly(it.id)
                        }
                    if (records.isNotEmpty()) {
                        st.openAIMessages.add(
                            com.mcp.llm.ChatMessage(
                                role = "assistant",
                                reasoning = h.thinking.takeIf { it.isNotBlank() },
                                toolCalls = ToolBatchReplay.calls(records) { resolveStoredReference(it, tag) },
                            )
                        )
                        for (record in records) {
                            // 原文超过 ToolResultSpill 阈值时，live 发给模型的是固定头尾预览；
                            // 历史引用可能因内存上限读不全，优先从 spill 文件直接重建同一份预览，
                            // 保证 seed 后的 tool 消息与上一轮前缀逐字节一致。
                            val preview = ToolResultSpill.replayPreviewFromFile(
                                context.filesDir, sid, record.id, record.name,
                            )
                            val rawContent = if (preview != null) preview else {
                                val raw = resolveToolResultText(record.result, tag)
                                ToolResultSpill.replayContent(context.filesDir, sid, record.id, record.name, raw)
                            }
                            val content = visionAttachmentStamps[record.id]?.let { toolName ->
                                withVisionAttachment(rawContent, toolName)
                            } ?: rawContent
                            st.openAIMessages.add(com.mcp.llm.ChatMessage(
                                role = "tool",
                                content = content,
                                toolCallId = record.id,
                            ))
                        }
                    }
                } else {
                    st.openAIMessages.add(
                        com.mcp.llm.ChatMessage(
                            role = if (h.isUser) "user" else "assistant",
                            content = if (h.isUser) expandStoredSkillCommand(h.content) else h.content,
                            reasoning = if (h.isUser) null else h.thinking.takeIf { it.isNotBlank() },
                            // 图片引用还原成 data URL（理由见 seedOpenAIMessagesForDeepSeek 同名分支）。
                            imageUrls = if (h.isUser) imageUrlsOf(h.content) else null,
                            // 文档附件：历史里存的是**本地路径**，请求要的是 file_id。
                            // 走 FileIdCache 复用上一次的上传结果 —— 每轮重新上传会拿到新 id，
                            // 历史中间这条消息的字节就每轮都变，它后面的整段对话都失去前缀缓存。
                            // 未命中（首次 / 文件已改 / 上次被服务端判失效）时保持 null：
                            // 由 :llm 在发送前统一上传并回填（那里才看得见 baseUrl / apiKey / 开关）。
                            documentPaths = if (h.isUser) documentPathsOf(h.content) else null,
                            documentFileIds = if (h.isUser) cachedFileIdsFor(h.content) else null,
                            // 派生自哪条历史消息：判断「缓冲里这条是不是已经落过盘」的唯一依据。
                            localId = h.id.takeIf { it.isNotEmpty() }
                        )
                    )
                }
                for (anchorMsg in batch) injectAutoPrompts(anchorMsg.id)
            }
        }
        // 旧会话历史里可能残留同 id 的 tool_call（旧版本未在入口改名 / 模型跨轮复读）。
        // seed 时做一次确定性去重，避免重启后第一轮就 400 duplicate tool call ID；
        // 每次 seed 对同一历史得到同一组新 id，seed/live 前缀仍逐字节一致。
        val dedupedSeed = com.mcp.llm.DuplicateToolCallIds.dedupeAll(st.openAIMessages)
        if (dedupedSeed !== st.openAIMessages) {
            val beforeSize = st.openAIMessages.size
            st.openAIMessages.clear()
            st.openAIMessages.addAll(dedupedSeed)
            LogStore.w("OPENAI", "seed 发现重复 tool call id，已确定性改写 session=$sid 条数=$beforeSize")
        }
        // 把易变段按**原下标**插回去：不插的话，任何一次 seed 都让前缀从第一个易变段的
        // 位置断开（历史越长越贵）。判据不成立（历史真变了）时它什么都不做。
        if (!reinsertVolatileAtOldSlots(st, sid, oldSurface, oldSentParts)) {
            // 进程被杀后重启的第一次 seed：oldSurface（进程内快照）是空的，plan 判据不成立。
            // 这时用磁盘上的槽位快照（下标 + 正文）直接把易变段插回原位 —— 否则它会被
            // appendVolatileSection 追加到末尾，前缀从原槽位处断开（seq 5924：99.85% → 62.78%）。
            reinsertVolatileFromDiskSlots(st, sid)
        }
        LogStore.i("OPENAI", "从历史重新播撒无状态缓冲: ${st.openAIMessages.size} 条消息")
        // 记下「这份缓冲配的是哪套工具」：后续若有路径只换消息不换工具（file_id 失效重传），
        // 靠它把重建后的缓冲原样再播一遍，不会与真正发出的工具集错位。
        st.cachedModelTools = tools ?: st.cachedModelTools
        // 变化段（待办 / 操作记录 / 记忆索引）追加在**整段历史之后**（缓冲末尾）。
        // 不能拼进首条 system：system 一旦逐轮变化，它后面的全部内容都会失去缓存。
        // 也不能排到提问之后：缓存单元落在用户输入结束位置，排到后面会让第二轮的前缀
        // 多出一段、完整匹配失败（详见 [appendVolatileSection] 与 [rewriteVolatileInPlace]）。
        // 这里先放一次，是为了让那些「播撒完不发请求」的路径（切会话后只是看）也有变化段；
        // 真正发请求前的逐轮刷新由 [rewriteVolatileInPlace] 就地完成，不搬位置。
        appendVolatileSection(st, sid)
        // 只做**模型无关**的工具结果剪枝：它压缩的是冗余输出，不丢任何一轮问答。
        //
        // 剪枝**必须**紧跟一次锚点作废：这条路径（以及 openAIRequest 里的同名调用）会在
        // 发消息前重建整段缓冲，剪枝又把其中的超长工具输出截短了。若继续沿用「截短之前」
        // 那一轮 provider 报的 prompt token，下一轮判定就是「按截短前的长度算压力、发出去的是
        // 截短后的内容」—— 号越压越高，表现为「没到阈值却发一条压一次」。
        // 剪枝只能作用于**工具结果**，绝不能碰压缩检查点：检查点是「已压缩」的唯一标记，
        // 发消息路径靠它判断「要不要沿用这份压缩后的缓冲」。剪枝顺手把检查点截断/删掉，
        // 压缩成果就会在下一轮被整段重铺抹平 —— 那正是「压了等于白压」的复发路径。
        val beforePruneTokens = contextCompactor.estimateTokens(st.openAIMessages)
        contextCompactor.pruneToolResults(st.openAIMessages)
        if (contextCompactor.estimateTokens(st.openAIMessages) != beforePruneTokens) invalidateTokenAnchor(st)
        st.compactedSurfaceSize = st.openAIMessages.size
        //
        // 这里曾有一段「token 超阈值就按平衡切点截断 + 插入『注：历史已截断…』/『好的，请继续。』」
        // 的**静默降级**，现已删除。它是「磁盘正确但模型答非所问」的根源：
        //  1. 只改 st.openAIMessages，**不碰 st.history、也不落盘、不通知前端** ——
        //     于是本地记录是对的，实际发给模型的上下文却被悄悄换成了「尾部若干条」；
        //  2. 那两段伪造的 user/assistant 对等于告诉模型「前面的对话已被折叠成一句话」，
        //     模型据此作答就表现为**撤回到上一次的总结 / 接着旧话题往下编**；
        //  3. 在编辑重发与重新生成路径上，seed 先把缓冲削短，紧随其后的
        //     compactOpenAIIfNeeded 再算 token 时「已经不超阈值了」，
        //     于是**真正的 LLM 摘要压缩被跳过** —— 降级方案把正规机制饿死了；
        //  4. 前端全程无感知（连 compacting 事件都没有），只有日志里一行 COMPACT。
        //
        // 超阈值交给 [compactOpenAIIfNeeded]：它走压缩事务、收缩校验、替换提交，
        // 并 emitFor("compacting") 通知页面，且四条发送路径（普通发送 / 工具续聊 /
        // 重新生成 / 编辑重发）都会紧接调用它。剪枝 + 正规压缩足够把请求压进窗口。
    }

    /** 切换会话时清空当前会话的累积列表（避免残留上一会话的消息），并重置历史加载标记。 */
    fun clearHistory() {
        val st = state(currentSessionId) ?: return
        synchronized(historyLock) { st.history.clear() }
        st.openAIMessages.clear()
        st.pendingToolMeta.clear()
        st.sessionHistoryLoaded = null
        st.isRegenerating = false
        synchronized(st.operationHistory) { st.operationHistory.clear() }
        LogStore.d("TOOL", "ChatBridge 清空历史 + 操作记录")
    }

    /**
     * 会话被**删除**时清空它在内存中的一切痕迹（磁盘文件由调用方删除）。
     *
     * 只删磁盘是不够的：内存里的 SessionState 仍在（isBusy / streamJob / history / 锚点），
     * 还在跑的流会继续把消息写进**已删除**会话的日志（deleteRecursively 之后目录又被重建），
     * 表现为「列表里没有这个会话，后台却在持续消耗 token」的幽灵会话。
     * 同时把该会话的待输入 deferred 取消，避免 ask_user 悬挂；待授权的 root 命令同理——
     * 不取消的话，弹窗会一直挂在一个已删除的会话上，用户答了也无处投递。
     */
    internal fun forgetSession(sid: String) {
        // 团队板随会话回收。**放在早退之前**：sessionStates 里没有这条（进程重启过、
        // 或这条会话从没进过内存）时也会走到这里，而板子文件可能还在磁盘上。
        //
        // 只清「以它为根」的板子：子 Agent 会话被删时团队根是主会话，那块板子是主会话的活，
        // 不能连坐。TeamRoot.of 对主会话返回它自己，对子会话返回父链的根 —— 两者天然区分开。
        runCatching {
            val root = com.mcp.team.TeamRoot.of(sid)
            if (root == sid) com.mcp.TeamTaskStore.clearBoardOf(context, sid)
        }
        // 账本随会话一起作废。**同样放在早退之前**：进程重启过的会话在 sessionStates 里
        // 没有条目，但它的 `<tag>_ledger_<sid>.json` 还躺在磁盘上 —— 不删就永远留着。
        // 注意这与「清空流水」是两种语义：那个只撕明细、保留总账，见 clearTokenFlow。
        runCatching { com.mcp.agent.AgentResultInbox.forget(sid) }
        runCatching { com.mcp.agent.subagent.AppSubagentBridge.forget(sid) }
        runCatching { com.mcp.VisionImageInbox.clear(sid) }
        runCatching { sessionSources.remove(sid) }
        runCatching { SessionStateStore.TokenLedger.forget(sid) }
        // 团队开关的进程级缓存同理：不清的话，日后重建同 id 会话会继承旧开关。
        runCatching { SessionStateStore.TeamModeRegistry.forget(sid) }
        val st = sessionStates.remove(sid) ?: return
        // 窗口级推理 / 搜索开关：磁盘上随 ChatSession 条目一起被删，
        // 这里再显式归零内存态——避免任何持有旧 SessionState 引用的并发路径
        // 在删除后仍读到「上一个窗口开着推理」。
        st.thinkingEnabled = false
        st.searchEnabled = false
        st.lastThinkingEnabled = false
        st.model = ""
        st.modelProfileId = ""
        runCatching {
            st.streamJob?.cancel()
            // 先快照再 clear 再逐个 cancel：ConcurrentHashMap 虽然弱一致不抛 CME，
            // 但「边遍历边 clear」会让部分 deferred 漏取消，等待方永远挂起。
            val awaiting = st.pendingUserInput.values.toList()
            st.pendingUserInput.clear()
            awaiting.forEach { it.cancel() }
        }
        // root 授权挂起也必须撤：弹窗会一直挂在一个已删除的会话上，用户答了也无处投递。
        // 交给闸门按 sid 取消（它自己分桶），这里不碰它的表。
        rootConfirmGate.cancelFor(sid)
        synchronized(historyLock) { st.history.clear() }
        st.openAIMessages.clear()
        st.pendingToolMeta.clear()
        StreamTaskManager.complete(sid)
        // 释放该会话在 LiteRT 侧的 Conversation（含 KV cache）。
        // 不加后端判断：被删的会话可能是在「切到别的后端之前」用 LiteRT 建的，
        // 此时 auth.getBackend() 已变，判断当前后端会漏掉它。
        // releaseSession 幂等（sid 不在表里就是无操作），非 LiteRT 后端下零副作用。
        runCatching { com.mcp.litert.LiteRtEngineHolder.releaseSession(sid) }
        LogStore.i("SESS", "已清理被删除会话的内存态 session=$sid")
    }

    /** 清空全部会话态（切换 LLM 后端时调用：旧后端 sessionId 全部失效，避免历史/openAI 缓冲残留占内存）。 */
    internal fun clearAllSessionStates() {
        sessionStates.clear()
        // 切后端时卸载 LiteRT 引擎与全部 Conversation。
        // 不这么做的话，从 LITERT 切走（或切到 LITERT 再切走）会留下：
        //   - Engine 持有的模型权重（设备端 3~4 GB 常驻）
        //   - 每个会话的 Conversation KV cache（maxNumTokens 越大越可观）
        // 直到进程被杀才释放。closeAll() 幂等，非 LiteRT 场景下是空操作。
        runCatching { com.mcp.litert.LiteRtEngineHolder.closeAll() }
        LogStore.d("TOOL", "ChatBridge 清空全部会话态")
    }

    /**
     * 标记会话已加载过历史消息，防止重复注入系统提示词。
     * 当从列表点开一个已有会话时，历史加载完成后调用此方法。
     */
    fun markSessionHistoryLoaded(sessionId: String) {
        stateFor(sessionId).sessionHistoryLoaded = sessionId
        LogStore.d("TOOL", "标记会话 $sessionId 已加载历史，后续发消息不再注入系统提示词")
    }

    /**
     * 取该会话的内存缓存历史快照（WebView 池冷重建时宿主优先用它，免磁盘重读）。
     * 仅当历史已加载过（sessionHistoryLoaded 标记在位）且非空时返回，否则 null。
     */
    internal fun cachedHistory(sessionId: String): List<ChatMessage>? {
        // 外部存储来源（子 Agent 会话）优先：它的日志不在 LocalStore 里，
        // 而页面/历史加载这一整条链路只认 cachedHistory —— 这里是**唯一**的接入点，
        // 不需要另做一套页面或另一座桥。
        sessionSources[sessionId]?.history()?.takeIf { it.isNotEmpty() }?.let { return it }
        val st = state(sessionId) ?: return null
        synchronized(historyLock) {
            if (st.sessionHistoryLoaded == sessionId && st.history.isNotEmpty()) {
                return st.history.toList()
            }
        }
        return null
    }


    /**
     * 从用户消息正文里还原图片（`«blob:<rel>#<mime>#<len>»` → data URL）。
     *
     * @deprecated 新写入的历史只存地址（`«image:<path>»`），图片靠 `read_image` 等工具按路径读取；
     * 这个函数只为**已经落过去的旧引用串**保留还原能力（读得到就还原，读不到就跳过）。
     *
     * 为什么图片要这样存：历史正文直接内联 base64 会把会话日志撑到百 MB 级（每次 rebuild 整份重写），
     * 而图又必须能从历史还原进模型上下文 —— 否则「下个对话模型看不到这张图」。
     * 外置文件与工具结果共用 `log-shrink/<tag>/<sid>/`（内容寻址，重复发送同一张只落一份）。
     *
     * 文件已被清理 / 读不出来时返回空：那是**这张图这回拿不到**，不是整个会话坏了；
     * 调用方仍会发出其余内容（正文里还留着引用串，模型看得见「这里原本有张图」）。
     */
    private fun imageUrlsOf(content: String?): List<String>? {
        if (content.isNullOrEmpty()) return null
        val tag = LocalStore.backendTag(auth.getBackend())
        val backend = com.mcp.data.persistence.JsonlPersistenceBackend(context.filesDir, tag)
        val legacyUrls = if (content.contains(com.mcp.data.persistence.SessionLogShrink.BINARY_MARK)) {
            val refs = com.mcp.data.persistence.SessionLogShrink.binaryRefs(content)
            refs.mapNotNull { ref ->
                val b64 = backend.readSpill(ref.rel)
                // 引用串在、文件却不在：这张图**这一轮拿不到**。必须留痕，否则「模型说没收到图」
                // 在日志里查不到任何线索（引用串本身长得像普通文本）。
                if (b64 == null) {
                    LogStore.w("ATTACH", "历史里的图片引用读不到原文件：${ref.rel}（图未能进请求）")
                    return@mapNotNull null
                }
                val url = "data:" + ref.mime + ";base64," + b64
                // 文件名：旧格式引用里只有 spill 相对路径（如 ab/12.b64），取末段当名字。
                com.mcp.llm.JsonStreamWriter.registerDataUrlName(url, ref.rel.substringAfterLast('/'))
                url
            }
        } else emptyList()
        // 新格式历史把图片地址作为纯路径行追加在用户正文末尾（见 innerSendMessage 的
        // histContent）。live 请求同时带路径行 + imageUrls；seed 必须把同一批路径重新
        // 读成 data URL，否则 user 消息的 imageUrls 变空，前缀从这条消息处断开。
        val pathLines = trailingImageAttachmentPaths(content)
        val pathUrls = pathLines.mapNotNull { path ->
            val f = File(path)
            if (!f.isFile) {
                LogStore.w("ATTACH", "历史图片文件不存在，已跳过：$path")
                return@mapNotNull null
            }
            val mime = java.net.URLConnection.guessContentTypeFromName(f.name)
                ?: "image/jpeg"
            runCatching {
                readImageDataUrl(AttachmentMeta(path = path, name = f.name, mime = mime, kind = "image"))
            }.onFailure {
                LogStore.w("ATTACH", "历史图片读取失败：$path (${it.message?.take(80)})")
            }.getOrNull()
        }
        val urls = legacyUrls + pathUrls
        if (urls.isEmpty()) return null
        LogStore.i("ATTACH", "历史还原图片：旧引用=${legacyUrls.size} 路径=${pathUrls.size} 成功=${urls.size}")
        return urls
    }

    /**
     * seed 重放历史里的 `/skill <name> ...` 时，还原成 live 当时发送的技能正文。
     *
     * 历史与界面仍保存用户原始命令（不能把整份技能文档塞进用户气泡），但 live 的
     * OpenAI user 消息是展开后的正文；重放若只回 `/skill ...`，该消息处字节不同，
     * 后续整段前缀缓存失效，模型也会丢失技能说明。
     */
    private fun expandStoredSkillCommand(text: String): String {
        if (!text.startsWith("/skill ")) return text
        // 图片路径行由 imageUrlsOf 单独还原、文档路径由 documentPathsOf 还原；
        // 技能命令正文里不能带着这些附件行重新展开，否则 seed 会比 live 多出路径行。
        val attachmentLines = trailingHistoryAttachmentLines(text)
        val commandText = if (attachmentLines.isEmpty()) text else {
            val lines = text.lines()
            lines.subList(0, lines.size - attachmentLines.size).joinToString("\n")
        }
        if (!commandText.startsWith("/skill ")) return text
        val rest = commandText.substring("/skill ".length).trim()
        val firstSpace = rest.indexOf(' ')
        val skillName = if (firstSpace >= 0) rest.substring(0, firstSpace) else rest
        if (skillName.isBlank()) return text
        val skill = skillRepo.getSkill(skillName) ?: return text
        val userMsg = if (firstSpace >= 0) rest.substring(firstSpace + 1).trim() else ""
        return skill.content + if (userMsg.isNotBlank()) "\n\n---\n\n$userMsg" else ""
    }

    /** 用户正文末尾连续的附件引用行（图片路径 / `[文档：path]`，顺序与 `histContent` 追加一致）。 */
    private fun trailingHistoryAttachmentLines(content: String): List<String> {
        val prefix = File(context.filesDir, "attachments").absolutePath + File.separator
        fun isAttachmentLine(line: String): Boolean {
            val t = line.trim()
            return t.startsWith("[文档：") || t.startsWith(prefix)
        }
        val lines = content.lines()
        var start = lines.size
        while (start > 0 && isAttachmentLine(lines[start - 1])) start--
        return lines.subList(start, lines.size).map { it.trim() }
    }

    /** 用户正文末尾连续的附件图片路径；文档行不混入 imageUrls。 */
    private fun trailingImageAttachmentPaths(content: String): List<String> {
        val prefix = File(context.filesDir, "attachments").absolutePath + File.separator
        return trailingHistoryAttachmentLines(content).filter { it.startsWith(prefix) }
    }

    /** 跨进程保存上一轮请求形状，重启后的首轮也能给出 append/shortfall 归因。 */
    private fun cacheShapeFile(sid: String): File {
        val tag = LocalStore.backendTag(auth.getBackend())
        return File(LocalStore.sessionDirOf(context, tag, sid), "${tag}_cache_shape_$sid.json")
    }

    /**
     * 旁路小文件（请求形状 / 附图标记）读写的进程内互斥。
     *
     * 同一会话可能有多条并行流（自动续跑与工具续聊交错，见 18:02 真机日志）同时
     * flushTokenFlow / continueOpenAI：`.tmp` 与 jsonl 都是共享文件，不互斥会互相截断。
     */
    private val bypassFileLock = Any()

    private fun loadPersistedCacheShape(sid: String): CacheRequestShape? = synchronized(bypassFileLock) {
        val file = cacheShapeFile(sid)
        if (!file.isFile) return@synchronized null
        runCatching {
            CacheRequestShape.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
        }.onFailure {
            LogStore.w("CACHE", "读取持久化请求形状失败 session=$sid: ${it.message}")
        }.getOrNull()
    }

    private fun savePersistedCacheShape(sid: String, shape: CacheRequestShape) {
        runCatching {
            synchronized(bypassFileLock) {
                val file = cacheShapeFile(sid)
                file.parentFile?.mkdirs()
                // 唯一临时名：并行流同时保存时不能互相覆盖同一个 .tmp。
                val tmp = File(file.parentFile, file.name + "." + System.nanoTime() + ".tmp")
                try {
                    tmp.writeText(shape.toJson().toString(), Charsets.UTF_8)
                    // 先写临时文件再替换：进程被终止时不能让半个 JSON 变成下一轮的基线。
                    if (!tmp.renameTo(file)) {
                        file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }
        }.onFailure {
            LogStore.w("CACHE", "保存请求形状失败 session=$sid: ${it.message}")
        }
    }

    /** read_image 的 `attached_tool` 标记只在 live 缓冲里；靠旁路落盘让重启 seed 恢复同一字节。 */
    private fun visionStampFile(sid: String): File {
        val tag = LocalStore.backendTag(auth.getBackend())
        return File(LocalStore.sessionDirOf(context, tag, sid), "${tag}_vision_stamps_$sid.jsonl")
    }

    private fun loadVisionAttachmentStamps(sid: String): Map<String, String> = synchronized(bypassFileLock) {
        val file = visionStampFile(sid)
        if (!file.isFile) return@synchronized emptyMap()
        runCatching {
            val out = LinkedHashMap<String, String>()
            file.readLines(Charsets.UTF_8).forEach { line ->
                if (line.isBlank()) return@forEach
                runCatching {
                    val obj = JSONObject(line)
                    val id = obj.optString("toolCallId")
                    val name = obj.optString("toolName")
                    if (id.isNotBlank() && name.isNotBlank()) out[id] = name
                }.onFailure {
                    LogStore.w("VISION", "跳过损坏的附图标记行 session=$sid")
                }
            }
            out
        }.onFailure {
            LogStore.w("VISION", "读取附图标记失败 session=$sid: ${it.message}")
        }.getOrDefault(emptyMap())
    }

    private fun recordVisionAttachmentStamps(sid: String, attachments: List<Pair<String, String>>) {
        if (attachments.isEmpty()) return
        val file = visionStampFile(sid)
        runCatching {
            synchronized(bypassFileLock) {
                file.parentFile?.mkdirs()
                val line = attachments.joinToString("\n") {
                    JSONObject().put("toolCallId", it.first).put("toolName", it.second).toString()
                }
                file.appendText(line + "\n", Charsets.UTF_8)
            }
        }.onFailure {
            LogStore.w("VISION", "记录附图标记失败 session=$sid: ${it.message}")
        }
    }

    /**
     * 被拒绝的工具调用也要落一张历史 tool 卡。
     *
     * live 续聊会把它作为 assistant(tool_calls)+tool(result) 发给模型；历史里若没有，
     * 重启 seed 后这批调用凭空消失，后面的所有消息都会与前缀错位。
     *
     * 返回值是**真正入历史的那张卡**：`addToHistory` 会对撞历史的 tool_call id 做唯一化
     *（`uniqueToolCallId` → `X-r2`）。调用方必须拿改名后的 id 作为 live 批次的 id，
     * 否则 live 发 `X`、seed 重放 `X-r2`，整批工具消息从这一处起永久失配。
     *
     * 落盘必须同步：异步写会让这张卡落到后面 assistant / 下一轮 user 之后，磁盘顺序与
     * 内存父子链不一致；且后端 tag 必须在调用当刻取，不能等协程真正执行时再读 auth。
     */
    private suspend fun recordRejectedToolHistory(
        st: SessionState,
        sid: String,
        call: ToolCallData,
        warning: String,
    ): ToolCallData {
        // 本批第一张卡（callIndex=0）承载整批 assistant 的思考。被拒卡同样是
        // assistant(tool_calls) 的一员：若它排第一（整批都被拒，或首个事件就被拒），
        // 这里不快照本轮流思考，live（continueOpenAI 取 pendingToolReasoning）与
        // seed（取 batch.first().thinking）就会对不上。
        if (call.callIndex == 0) {
            st.pendingToolReasoning = StreamTaskManager.get(sid)?.lastThinking ?: ""
        }
        val stored = addToHistory(
            st,
            com.mcp.core.chat.ChatMessage(
                isUser = false,
                content = "",
                thinking = if (call.callIndex == 0) st.pendingToolReasoning else "",
                toolCall = call.copy(result = warning),
            ),
        )
        val storedCall = stored.toolCall ?: call.copy(result = warning)
        val tag = LocalStore.backendTag(auth.getBackend())
        withContext(NonCancellable) {
            saveMutex.withLock {
                runCatching {
                    LocalStore.appendMessage(context, tag, sid, stored)
                }.onFailure {
                    LogStore.w("TOOL", "被拒工具卡落盘失败 session=$sid: ${it.message}")
                }
            }
        }
        return storedCall
    }

    /**
     * 自动唤醒轮次的用户正文（`[后台任务回报] ...`）只进入无状态缓冲、不写历史；
     * 进程重启后 seed 会把它丢掉，前缀就在这条消息处断开。
     *
     * 这里把它作为模型上下文旁路记录（按先前历史消息 id 锚定）落进会话目录，
     * seed 时按原位置补回；不进历史 UI、不参与用户消息定位，因此不影响编辑/重发。
     */
    private data class AutoWakePromptRecord(
        val anchorId: String,
        val content: String,
    )

    private fun autoWakePromptFile(sid: String): File {
        val tag = LocalStore.backendTag(auth.getBackend())
        return File(
            LocalStore.sessionDirOf(context, tag, sid),
            "${tag}_autowake_${sid}.jsonl",
        )
    }

    private fun loadAutoWakePromptRecords(sid: String): List<AutoWakePromptRecord> {
        val file = autoWakePromptFile(sid)
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8).mapNotNull { line ->
                if (line.isBlank()) return@mapNotNull null
                runCatching {
                    val obj = JSONObject(line)
                    val content = obj.optString("content")
                    if (content.isBlank()) null else AutoWakePromptRecord(
                        anchorId = obj.optString("anchorId"),
                        content = content,
                    )
                }.onFailure {
                    LogStore.w("OPENAI", "跳过损坏的自动唤醒记录行 session=$sid")
                }.getOrNull()
            }.distinctBy { it.anchorId to it.content }
        }.getOrElse {
            LogStore.w("OPENAI", "读取自动唤醒上下文失败 session=$sid: ${it.message}")
            emptyList()
        }
    }

    /**
     * 在 live 请求构造前登记一条自动唤醒正文。
     *
     * 只对无状态 OpenAI 缓冲路径记录；DeepSeek / Web 自动化没有 seed 重放这回事。
     * 记录放在 `saveMutex` 下，重试时同锚点同正文不重复追加。
     */
    private suspend fun recordAutoWakePrompt(sid: String, st: SessionState, content: String) {
        if (content.isBlank()) return
        val anchorId = synchronized(historyLock) {
            branchChainWithTail(st).lastOrNull()?.id.orEmpty()
        }
        // 连锚点消息都没有（空历史 / 旧历史无本地 id）时记了也永远无法注入，不写无效行。
        if (anchorId.isBlank()) return
        val file = autoWakePromptFile(sid)
        saveMutex.withLock {
            runCatching {
                file.parentFile?.mkdirs()
                val exists = file.isFile && file.readLines(Charsets.UTF_8).any { raw ->
                    if (raw.isBlank()) false else runCatching {
                        val obj = JSONObject(raw)
                        obj.optString("anchorId") == anchorId && obj.optString("content") == content
                    }.getOrDefault(false)
                }
                if (!exists) {
                    val line = JSONObject()
                        .put("anchorId", anchorId)
                        .put("content", content)
                        .toString()
                    file.appendText(line + "\n", Charsets.UTF_8)
                }
            }.onFailure {
                LogStore.w("OPENAI", "记录自动唤醒上下文失败 session=$sid: ${it.message}")
            }
        }
    }

    /**
     * 把一条插话写成真正的历史消息并**立即落盘**（[claimSteeringInto] 用）。
     *
     * 单独抽出来的原因有两个：
     *  - 它是 suspend 的（[emitLocalUserId] 要切主线程回传锚点），而领取发生在
     *    suspend 的请求构造里、也发生在非 suspend 的收尾路径里，调用点各自处理挂起与否；
     *  - 「分配 id/父链 → 写日志 → 回传 id」这三步必须始终成套，散落在多处迟早漏一步。
     *
     * 调用方必须已持有 [saveMutex]：落盘与「进请求」要在同一次写事务里，反序会造出
     * 「请求流水有、会话记录没有」。
     */
    /** 机器写的注入（回执 / 运行时上下文）：模型侧仍是 user 消息，界面上不得冒充用户气泡。
     *  三处消费（落盘、气泡、队列搬运）共用这一判据，避免新增来源时默认当用户消息。 */
    private fun isNoticeSource(source: com.mcp.core.chat.PendingMessageSource): Boolean =
        source == com.mcp.core.chat.PendingMessageSource.TASK_NOTICE ||
            source == com.mcp.core.chat.PendingMessageSource.AGENT_NOTICE ||
            source == com.mcp.core.chat.PendingMessageSource.RUNTIME_CONTEXT

    private suspend fun persistSteerAsHistory(
        sid: String,
        st: SessionState,
        text: String,
        tag: String,
        source: com.mcp.core.chat.PendingMessageSource = com.mcp.core.chat.PendingMessageSource.STEER,
    ): ChatMessage {
        // 父链在 historyLock 内取：此刻本轮 assistant 还没定稿，父就是本轮那条 user 提问，
        // 之后定稿的 assistant 也落在它下面 —— 一条提问一条回答，不再是兄弟分支。
        //
        // 带上真实来源：模型侧仍是 user 消息，会话记录据此渲染折叠卡而非用户气泡。
        val stored = synchronized(historyLock) {
            addToHistory(
                st,
                ChatMessage(isUser = true, content = text, source = source.name.lowercase()),
            )
        }
        // 前端气泡已经画过（deliverSteer/emitSteerBubbles），这里补 id：
        // 没有 id 的话前端按序号临时编号，会和历史 id 撞车（编辑重发/删除定位到别的消息）。
        // 后台通知与运行时上下文也会走本条落盘路径：它们同样需要 id（编辑/删除/重新生成按 id 定位），
        // 但前端气泡只给用户消息补（见 emitSteerBubbles 的 source 过滤），所以这里不必区分。
        emitLocalUserId(sid, stored.id)
        LocalStore.appendMessage(context, tag, sid, stored)
        return stored
    }

    /**
     * 从指定消息锚点**分叉**出一个新会话（对齐 dsh core/session `fork(boundary)`）。
     *
     * 把源会话 [boundaryMessageId] 及其之前的历史复制到新会话，新会话因此带一份
     * 独立的 lineage；之后在新会话里续聊不会污染源会话，实现「同一前置下多条探索路径」。
     * 仅对本地管理历史的无状态后端（OpenAI 兼容）生效——DeepSeek 逆向协议的分叉由服务端
     * 按 message_id 完成，本端不做。
     *
     * @return 新会话 id；失败（锚点不存在 / 非本地后端 / 持久化错误）返回 null。
     * @see forkSession 前端的 JS 桥，内部调用本方法。
     */
    fun forkSessionAt(boundaryMessageId: String): String? {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            LogStore.w("FORK", "分叉仅支持 OpenAI 兼容后端（本地历史）；当前后端=${auth.getBackend()}")
            return null
        }
        val srcSid = currentSessionId ?: run {
            LogStore.w("FORK", "分叉时无当前会话")
            return null
        }
        val src = stateFor(srcSid)
        val boundaryIndex = synchronized(historyLock) {
            src.history.indexOfFirst { it.id == boundaryMessageId }
        }
        if (boundaryIndex < 0) {
            LogStore.w("FORK", "分叉锚点不存在：messageId=$boundaryMessageId 会话=$srcSid")
            return null
        }
        val copied: List<ChatMessage> = synchronized(historyLock) {
            src.history.subList(0, boundaryIndex + 1).map { it.copy() }
        }
        val tag = LocalStore.backendTag(BackendType.OPENAI)
        val newSid = "oa-${java.util.UUID.randomUUID()}"
        // 派生命名：取锚点前最近的 user 消息前若干字作为分支标题
        val title = synchronized(historyLock) {
            copied.asReversed().firstOrNull { it.isUser && !it.content.isNullOrBlank() }
                ?.content?.take(20)?.replace("\n", " ")?.trim() ?: "分支　${boundaryMessageId.take(8)}"
        }
        val session = com.mcp.core.chat.ChatSession(
            newSid, "⑂ $title", false, System.currentTimeMillis() / 1000.0,
            model = modelFor(currentSessionId),
            // 分支会话继承原窗口档案 id：否则新分支会按模型名反查，同名模型可能指错供应商。
            modelProfileId = sessionProfileIdOf(currentSessionId ?: ""),
            contextWindow = auth.getOpenAIContextWindow(), maxInput = auth.getOpenAIMaxInput()
        )
        return try {
            // 1)+2) 落盘新会话的消息历史并写入会话列表（historyLock 同 history 写保护），
            //    否则返回列表看不到该会话。
            synchronized(historyLock) {
                LocalStore.rebuildMessages(context, tag, newSid, copied)
                val list = LocalStore.loadSessions(context, tag).toMutableList()
                list.add(session)
                LocalStore.saveSessions(context, tag, list)
            }
            // 3) 在内存中播撒新会话的无状态缓冲（含 openAIMessages 重建 + id 回填），
            //    persist=false：消息已在上一步全量落盘，勿重复回写。
            setHistory(newSid, copied, persist = false)
            LogStore.i("FORK", "已分叉会话 $srcSid → $newSid（锚点=$boundaryMessageId，复制 ${copied.size} 条）")
            onForkedSession?.invoke(newSid)
            newSid
        } catch (e: Exception) {
            LogStore.e("FORK", "分叉会话失败：${e.message}")
            null
        }
    }

    /**
     * 前端「分支」按钮调用：从某条消息分叉出新会话（JS 桥，方法名即 JS 侧 `ChatBridge.forkSession`）。
     * @return 新会话 id；失败返回空串（前端据此提示）。
     */
    @JavascriptInterface
    fun forkSession(messageId: String): String = forkSessionAt(messageId) ?: ""

    /**
     * 分叉完成后由宿主（Tabs）接收新会话 id 并切换窗口的回调。
     * ChatBridge 不直接持有 UI，fork 成功后通知宿主打开新会话。
     */
    var onForkedSession: ((sid: String) -> Unit)? = null

    /**
     * 侧滑抽屉桥：由 chat.html 的触摸判断在「可开抽屉」时调用。
     *
     * 为什么要前端判断而不是原生拦边缘：聊天页里满是可横滑的东西（表格、代码块、
     * 长公式），原生只按坐标判定会把「用户其实想横滑表格」误判成开抽屉。
     * 前端知道自己摸到了什么，所以让它决策、原生只执行。
     * 宿主（SessionFragment）注册 [onOpenNavDrawer] 执行实际动作。
     */
    /** 前端手势判定日志（诊断用）。 */
    /**
     * 列出可切换的模型档案，返回 JSON 数组：
     *   [{"id":"...","model":"gpt-4o","group":"默认分组"}, ...]
     *
     * 数据源是 OpenAI 档案列表（每个档案 = 一套 baseUrl/apiKey/model）。
     * 前端在 token 看板左侧渲染成快捷切换入口。
     */
    /**
     * 当前后端是否支持「多档案模型切换」。
     *
     * 只有 OpenAI 兼容后端才有档案概念（每份档案 = 一套 baseUrl/apiKey/model）。
     * DeepSeek 逆向后端模型固定为 deepseek-chat，LiteRT/MNN 是本地单模型，
     * Web 自动化也不走这条路径 —— 它们都不该显示切换入口。
     */
    @JavascriptInterface
    fun supportsModelSwitch(): Boolean {
        return auth.getBackend() == BackendType.OPENAI
    }

    @JavascriptInterface
    fun listModelProfiles(): String {
        val profiles = auth.getOpenAIProfiles()
        val arr = org.json.JSONArray()
        profiles.forEach { prof ->
            arr.put(org.json.JSONObject().apply {
                put("id", prof.id)
                put("model", prof.model)
                // 供应商（分组名）：同名模型可能挂在多个网关上，只显示模型名无法区分。
                // 与设置页分组头同一口径（groupNameOf：自定义名 > 主机名）。
                put("group", auth.groupNameOf(prof))
                put("baseUrl", prof.baseUrl)
            })
        }
        return arr.toString()
    }

    /**
     * 当前窗口选中的模型档案 id。
     *
     * 注意：设置页的「当前」只代表**新建窗口的默认档案**，不是全局强制值。
     * 已有窗口各自记自己的偏好；这里按当前 sid 返回窗口级 model 对应的档案 id。
     */
    @JavascriptInterface
    fun getActiveModelProfileId(): String {
        val sid = currentSessionId ?: return auth.getActiveOpenAIProfileId().orEmpty()
        val st = stateFor(sid)
        // 窗口记了档案 id 就直接用：同名模型在不同供应商下也能唯一定位。
        st.modelProfileId.takeIf { it.isNotBlank() }?.let { id ->
            if (auth.getOpenAIProfiles().any { it.id == id }) return id
        }
        val model = st.model.takeIf { it.isNotBlank() } ?: return auth.getActiveOpenAIProfileId().orEmpty()
        return auth.getOpenAIProfiles().firstOrNull { it.model == model }?.id
            ?: auth.getActiveOpenAIProfileId().orEmpty()
    }

    /**
     * 切换**当前窗口**的模型偏好。返回空串表示成功，否则为错误信息。
     *
     * 不写 [AuthPrefs.setActiveOpenAIProfileId]：那只是新建窗口的默认值，
     * 改它会把所有旧窗口一起带到同一个模型，正是要避免的「全局都一样」。
     * 这里只更新 SessionState.model 并把 ChatSession.model 落盘到当前会话。
     */
    @JavascriptInterface
    fun setActiveModelProfile(id: String): String {
        val prof = auth.getOpenAIProfiles().firstOrNull { it.id == id }
            ?: return "档案不存在：$id"
        val sid = currentSessionId ?: return "当前没有会话"
        val st = stateFor(sid)
        st.model = prof.model
        st.modelProfileId = prof.id
        persistSessionModel(sid, prof.model, prof.id)
        // 看板总窗口 / 压缩阈值按模型推断：切模型后必须重算并推给前端，
        // 否则「换了模型但看板还显示旧窗口」。
        setSessionProfile(sid, prof.model, auth.getOpenAIContextWindow(), auth.getOpenAIMaxInput())
        android.util.Log.i("MCP_MODEL", "窗口 $sid 切换模型为 ${prof.model}（档案 $id）")
        return ""
    }

    /**
     * 落盘前截断原始报文。
     *
     * 真机实测单行可达 1.9~2.5 MB（整份请求含全部工具 schema 与历史）。
     * 不截断的话 10 MB 分片只装得下 4 条、100 MB 总量只留 40 条，
     * 「最新 10 条」就要占 25 MB。详情弹窗要的是「能看清这轮发了什么」，
     * 不是逐字节存档，所以按字段截断并在尾部打标记。
     */
    private fun clipForDisk(text: String, limit: Int = DISK_TEXT_LIMIT): String =
        if (text.length <= limit) text else text.substring(0, limit) + "\n…[已截断 " + (text.length - limit) + " 字符]"

    /** 把窗口级模型落盘到 ChatSession.model。 */
    private fun persistSessionModel(sid: String, model: String, profileId: String) {
        runCatching {
            val tag = LocalStore.backendTag(auth.getBackend())
            val list = LocalStore.loadSessions(context, tag)
            val idx = list.indexOfFirst { it.id == sid }
            if (idx < 0) return@runCatching
            val newList = list.toMutableList()
            newList[idx] = newList[idx].copy(model = model, modelProfileId = profileId)
            LocalStore.saveSessions(context, tag, newList)
        }.onFailure {
            LogStore.w("SESSION_MODEL", "窗口模型落盘失败 sid=$sid: ${it.message}")
        }
    }

    @JavascriptInterface
    fun openNavDrawer() {
        onOpenNavDrawer?.invoke()
    }

    /** 宿主注入：打开侧滑抽屉（不注册则忽略，用于非抽屉模式）。 */
    var onOpenNavDrawer: (() -> Unit)? = null

    /**
     * 前端读取当前主题偏好：system / light / dark。
     * 与 MainActivity 共用 "tab_bar_mode" 偏好文件，键为 MainActivity.PREF_THEME。
     */
    @JavascriptInterface
    fun getTheme(): String {
        val prefs = context.getSharedPreferences("tab_bar_mode", Context.MODE_PRIVATE)
        return prefs.getString("pref_theme", "system") ?: "system"
    }

    /**
     * 前端页面加载后调用，返回 JSON：
     * { "ok": true, "hasToken": true/false, "sessionReady": true/false, "sessionId": "..." }
     */
    @JavascriptInterface
    fun checkHealth(): String {
        val sid = currentSessionId
        // OpenAI 兼容后端同样无需 DeepSeek token。若仍按 token 判定，前端会弹
        // 「尚未登录，请在会话页完成登录」的误导横幅，把一个完全可用的会话判成不可用。
        val authorized = hasCredentials()
        return JSONObject().apply {
            put("ok", authorized)
            put("hasToken", authorized)
            put("loggedIn", authorized)
            put("sessionReady", authorized && !sid.isNullOrEmpty())
            put("sessionId", sid)
        }.toString()
    }

    /** 返回可用技能列表（JSON 数组），前端用于 /skill <TAB> 补全或展示。 */
    @JavascriptInterface
    fun listSkills(): String {
        // 每次查询前刷新，确保新导入的技能立即可见
        skillRepo.discover()
        val arr = org.json.JSONArray()
        // 按名字排序：allSkills() 是插入序（目录扫描顺序），UI 列表每次打开都可能不同序。
        // 这份清单是给人看的，但顺序稳定本身也是「同一份数据两次渲染逐字节相同」的一部分。
        for (s in skillRepo.allSkills().sortedBy { it.name }) {
            arr.put(JSONObject().apply {
                put("name", s.name)
                put("description", s.description)
                put("version", s.version)
                put("files", org.json.JSONArray(s.files))
            })
        }
        return arr.toString()
    }

    /**
     * 重置系统提示词注入标记。
     * 用户输入 /system 时调用，效果是让下一条用户消息重新注入 system_prompt + 工具清单。
     */
    @JavascriptInterface
    fun resendSystemPrompt() {
        val st = state(currentSessionId)
        if (st == null) {
            // 会话状态尚未建立（极少见）：不能静默成功，前端会弹「已重置」但实际没效果。
            LogStore.w("SYSTEM", "/system 失败：当前会话状态未建立 sid=$currentSessionId")
            emit("error", JSONObject().put("message", "当前会话未就绪，请重新打开会话后再试"))
            return
        }
        // 两条路径的语义不同：
        //  - DeepSeek：靠 forceSystemReinject（sessionHistoryLoaded 会被锚点逻辑覆盖）
        //  - OpenAI：靠 sessionHistoryLoaded 触发重新播撒缓冲（system 每轮现建，本身不需重置）
        st.forceSystemReinject = true
        st.sessionHistoryLoaded = null
        LogStore.i("SYSTEM", "已置位 forceSystemReinject，下一条消息将重新注入系统提示词")
    }

    /**
     * 手动压缩当前会话上下文（前端 `/compress` 指令的入口）。
     *
     * 走的是与自动压缩**同一条**路径，force = true 让它跳过阈值判断，
     * 因此「还没到阈值也能手动压」。各后端按自己的压缩语义走，入口不改变语义：
     *  - OpenAI / LiteRT / MNN：microcompact 外置 → 剪枝 → LLM 摘要 → 压缩事务提交；
     *    只改 provider 可见投影（st.openAIMessages），消息历史 / 存储不动（AGENTS.md §4.10）；
     *  - DeepSeek 逆向：session rotation（换服务端会话 + 摘要作为下一条消息前缀）。
     *    这是该后端压缩的固有形态 —— 自动压缩同样会换会话，手动只是把触发点
     *    从「promptTokens 到阈值」换成用户点击，并跳过阈值判断。
     *  - Web 自动化：上下文由站点维护，本端无法压缩，如实拒绝。
     */
    @JavascriptInterface
    fun manualCompact() {
        manualCompactFor(currentSessionId)
    }

    /** 指定会话手动压缩（Web 桌面端按请求 sessionId 调用）。 */
    internal fun manualCompactFor(sid0: String?) {
        val sid = sid0 ?: return
        scope.launch {
            val st = stateFor(sid)
            if (st.isBusy) {
                emitCompactResult(sid, false, 0, 0, "当前会话正在生成中，请等本轮结束后再压缩")
                return@launch
            }
            when (auth.getBackend()) {
                // DeepSeek 的压缩是 session rotation（服务端会话态，本地裁不掉）：
                // 与自动压缩**同一条**链路，只是触发点从「promptTokens 到阈值」换成用户点击。
                // 会话结构变化是这个后端固有的语义，不是手动入口引入的 —— 自动压缩一样会换。
                BackendType.DEEPSEEK_REVERSE -> {
                    if (configuredContextWindow() <= 0) {
                        emitCompactResult(sid, false, 0, 0, "未配置 DeepSeek 上下文窗口，无法压缩（请到设置里填写窗口大小）")
                        return@launch
                    }
                    val before = st.lastPromptTokens
                    val summary = compactDeepSeekIfNeeded(sid, st, force = true)
                    if (summary == null) {
                        emitCompactResult(sid, false, before, before, "本轮没有可压缩的内容（上下文已是最短，或摘要未生效）")
                    } else {
                        // 轮换后服务端上下文已清空，精确的「压缩后大小」要等下一轮上报；
                        // 这里如实给出摘要字符数，不编一个 token 数骗用户。
                        emitCompactResult(
                            sid, true, before, 0,
                            "已压缩上下文（服务端会话已轮换，旧对话已归档，摘要 ${summary.length} 字符将在下一条消息生效）",
                        )
                    }
                    return@launch
                }
                BackendType.WEB_AUTOMATION -> {
                    emitCompactResult(sid, false, 0, 0, "网页自动化会话的上下文由站点维护，无法在本端压缩")
                    return@launch
                }
                else -> {}
            }
            val before = contextCompactor.estimateTokens(st.openAIMessages)
            compactOpenAIIfNeeded(sid, st, force = true)
            val after = contextCompactor.estimateTokens(st.openAIMessages)
            if (after >= before) {
                // 没有变小：要么本来就没什么可压的，要么摘要没压过阈值——如实说，
                // 不能报「压缩成功」让用户以为省了 token。
                emitCompactResult(sid, false, before, after, "本轮没有可压缩的内容（上下文已是最短或摘要未生效）")
            } else {
                emitCompactResult(sid, true, before, after, "已压缩上下文")
            }
        }
    }

    /** 手动压缩的结果事件（独立于 error / 流终态，避免被前端当成一次失败的请求）。 */
    private fun emitCompactResult(sid: String, ok: Boolean, before: Int, after: Int, message: String) {
        val data = JSONObject()
            .put("ok", ok)
            .put("before", before)
            .put("after", after)
            .put("message", message)
        scope.launch { withContext(Dispatchers.Main) { emitStream(sid, "compact_result", data) } }
    }

    /** 异步执行一个工具调用，完成后通过 deferred 通知调用方。超时默认 120 秒，超时后返回错误。 */
    private fun executeToolAsync(
        sid: String?,
        call: ToolCallData,
        deferred: CompletableDeferred<String>,
        /** 本轮 assistant(tool_calls) 的思考；落在历史工具卡上，seed 重放才能逐字节一致。 */
        reasoning: String = "",
    ) {
        val (callId, name, arguments) = call
        val st = state(sid)
        // 等待协程挂**进程级** toolExecScope（不是实例级 toolScope）：工具本体在独立线程/进程里跑，
        // 不随实例销毁而停。若挂实例级，Activity finishing（返回键退出聊天页）时 destroy() 取消它，
        // 工具跑完了结果也回不来（deferred 永不 complete）。用户主动停止仍走 clearPendingTools 显式取消。
        val job = SessionStateStore.toolExecScope.launch {
            // 立即登记到本会话的工具协程集合：run_code 等工具在 dispatch 期间就在跑，
            // 用户停止时 activeToolJobs 必须已含本协程，否则 PtcCancellation 不会被请求、工具停不下来。
            // 用协程自身 Job（coroutineContext[Job]）而非常量 job 变量——后者在 lambda 内尚为未赋值状态。
            st?.activeToolJobs?.add(coroutineContext[Job]!!)
            // ── 重复失败防护：同一锚点连续失败 >=2 次则阻止重试，引导重建锚点 ──
            val preArgs = runCatching { parseToolArguments(arguments) }.getOrNull()
            val blockMsg = if (st != null && preArgs != null) st.repeatGuard.shouldBlock(name, preArgs) else null
            if (blockMsg != null) {
                recordOperation(sid, "$name → ✗ 已阻止（重复失败）")
                deferred.complete(buildToolResult(callId, errorResult(blockMsg), sid))
                return@launch
            }

            // ── 同参数重复成功达到阈值 → 执行前阻止（2026-12 加）──
            // 实测（oa-5ebf784d）：同参数 run_code 连续 5 次、一轮内连续 15 次 run_code ——
            // 只追加提醒模型无视（RepeatToolReminder 原来只 observe 不阻止）。
            // 这里在**执行前**拦（shouldBlock），阈值 8 且只在「结果没变」时累加
            // （轮询场景结果每轮不同 → 计数重置，不误伤）。
            val repeatBlock = if (st != null && preArgs != null) st.repeatReminder.shouldBlock(name, preArgs) else null
            if (repeatBlock != null) {
                recordOperation(sid, "$name → ✗ 已阻止（同参数重复）")
                deferred.complete(buildToolResult(callId, errorResult(repeatBlock), sid))
                return@launch
            }

            // ── 工具执行带超时 ──
            // P0-C 修复：ChatBridge 曾只识别 `timeout_sec`（http_request 沿用），
            // 导致 run_code 声明的 `timeout_seconds`（上限 3600）永远落到 120s 兜底，
            // 用户以为能开 1 小时实际 2 分钟就切。现在两种参数名都认：
            //   `timeout_seconds`：run_code 使用（默认 300、上限 3600）
            //   `timeout_sec`：其余工具/http_request 使用
            // 未显式提供时的兜底仍是 120s（原行为）。
            val timeoutMs = runCatching {
                val raw = (preArgs?.get("timeout_seconds")
                    ?: preArgs?.get("timeout_sec")) as? kotlinx.serialization.json.JsonPrimitive
                raw?.content?.toLongOrNull()?.times(1000)
            }.getOrNull()
                // run_code 的工具级默认是 300s（timeout_seconds 上限 3600），外层兜底必须一致，
                // 否则模型不传参时会被 120s 提前切断（声明与行为不符）。
                ?: if (name == com.mcp.ptc.RUN_CODE_TOOL) 300_000L else 120_000L

            // 工具调用开始：立即通知前端创建「待返回」气泡（灰色），不等执行完毕；
            // 结果到达后由 tool_call 事件按 callId 一一对应填充并着色（绿=成功/红=失败）。
            // 内部伪工具（__parse_error__ / __repair_note__）是解析器合成的假调用，callId 为空，
            // 不是真工具调用：发 tool_call_start 会在前端建一个永远填不上的「待返回」气泡。
            // 其提示本身仍通过下方 deferred.complete(toolResult) 回给模型，与 UI 事件无关 ——
            // 所以这里只掐呈现，不掐通道。
            if (name !in INTERNAL_TOOL_NAMES) {
                withContext(Dispatchers.Main) {
                    emitStream(sid, "tool_call_start", JSONObject().apply {
                        put("id", callId)
                        put("name", name)
                        put("arguments", arguments)
                    })
                }
            }

            var rawResult = try {
                // 内部伪工具通道：__parse_error__ / __repair_note__ 的 arguments 已是正确转义的
                // JSON（形如 {"error":"..."}），直接取出 error 字段作为工具结果回传（模型可见改正提示），
                // 不走真实工具 dispatch。
                if (name in INTERNAL_TOOL_NAMES) {
                    parseToolArguments(arguments).let { args ->
                        (args["error"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                            ?: errorResult("工具参数解析失败")
                    }
                } else {
                    // 用用户等待感知的超时：ask_user 等用户回答的时长不计入预算，
                    // 否则用户在弹窗上多花点时间，run_code 就到点返回「工具执行超时」，
                    // 刚提交的回答被丢弃。语义与 withTimeoutOrNull 一致（超时返回 null）。
                    com.mcp.ptc.withUserWaitAwareTimeout(timeoutMs) {
                        val args = preArgs ?: parseToolArguments(arguments)
                        // PTC 折叠：dispatch 层兑现「只能直调 run_code」，模型无视提示词直调其它工具会在此被拒。
                        // 先判「有没有这个工具」，再判「能不能直调」：后者的话术是「包进 run_code 就行」，
                        // 对「压根不存在」的工具是误导 —— 模型照改只会拿到 undefined，再换一个工具试。
                        if (SessionToolboxes.forSession(sid).get(name) == null) {
                            errorResult(ptcUnknownToolRejection(name))
                        } else if (!modelDirectToolAllowed(name, ptcActive(sid))) {
                            errorResult(ptcDirectCallRejectionFor(name, auth.getBackend(), currentPtcStyle(sid)))
                        } else {
                            // 工具执行期间绑定会话（**保存/恢复**，嵌套安全）：
                            //  - 子 Agent 委派（delegate_to_agent / agent_workflow）据此拿到主会话 id 做 fork。
                            //  （PTC 嵌套事件的审计落盘不再依赖这个全局绑定：事件自带 sessionId，
                            //    多会话并发时全局单值会被别的会话 bind 覆盖。）
                            // 必须保存/恢复而非 bind(null)：PTC 模式下 delegate 是 run_code 的**内部**子调用，
                            // 内层 unbind 置 null 会让外层 run_code 后续执行丢掉绑定。
                            val prevAudit = com.mcp.ptc.PtcAudit.current()
                            try {
                                com.mcp.ptc.PtcAudit.bind(sid)
                                // 仅 run_code 清取消标志：非 run_code 工具若也清，会在用户点「停止」后
                                // 被 run_code 内部的子调用误清，停止随之失效。
                                if (name == com.mcp.ptc.RUN_CODE_TOOL) com.mcp.ptc.PtcCancellation.clear(sid)
                                // 写入执行期会话上下文（工具据此取会话级状态，如持久 shell / 预设）：
                                // 多会话并发时 PtcAudit 这个进程级单值会被别的会话 bind 覆盖，不能作为路由依据。
                                withContext(com.mcp.ptc.SessionElement(sid)) {
                                SessionToolboxes.forSession(sid).dispatch(name, args)
                                }
                            } finally {
                                com.mcp.ptc.PtcAudit.bind(prevAudit)
                            }
                        }
                        // 带上工具名：原先只说「工具执行超时（超过 300 秒）」，模型看不出
                        // 超时的是整段 run_code 还是内部某次子调用，也就无从判断该缩短程序还是换命令。
                    } ?: errorResult("工具执行超时（${name} 超过 ${timeoutMs / 1000} 秒）")
                }
            } catch (e: CancellationException) {
                // 用户停止 / 会话取消：**不是**工具失败。
                // 旧实现落到下面的 catch(Exception) → handlerFailureMessage → 产出
                // 「工具 'run_code' 执行失败：StandaloneCoroutine was cancelled。请检查输入是否合理…」
                // —— 用户点「取消」后界面上会多出一张莫名其妙的英文报错卡（与 stopStream 回填的
                // 「已停止（用户中断）」并存）。取消就是取消：原样上抛，让停止收尾接管。
                throw e
            } catch (e: Exception) {
                // ⚠️ 这个 try 从参数解析一直包到 dispatch 整段，任何异常都会落进来。
                // 旧实现把**一切**异常都标成「工具参数解析失败」，于是 schema 校验失败、
                // 超时基础设施异常、协程取消包装全被贴上「你的参数写法有问题」的标签 ——
                // 模型会照这个错误方向反复重写参数。错误分类错误比信息缺失更糟。
                val msg = when {
                    e is ToolArgsParseException -> "工具参数解析失败：${e.message ?: "arguments 不是合法 JSON"}。请重新输出该工具调用，确保 arguments 是合法 JSON。"
                    else -> com.mcp.toolbox.handlerFailureMessage(name, e)
                }
                errorResult(msg)
            }

            // ── root 授权闸门：run_root 请求用户授权，批准后闸门内真正执行该命令 ──
            // 与 ask_user 的区别不在位置而在语义：这里不是向模型提问，而是向用户要授权，
            // 批准后必须**真的执行**并把结果回给模型，不能只回一句「已批准」。
            //
            // 整个流程（判请求 / 弹窗 / 等决定 / 执行 / 出文案）在 [RootConfirmGate] 内；
            // 这里只把改写后的结果交还下游，**不重写**落盘与 emit——否则同一段工具出口
            // 会有两个副本，日后改「工具卡片怎么记」必然只改一处。
            //
            // 位置紧跟 dispatch（早于失败记录 / 待办注入 / 结果封装）：rawResult 一旦被改写，
            // 下游全部自动基于真实执行结果，不必再各自判断「这是不是还只是一条授权请求」。
            val rootOutcome = rootConfirmGate.authorize(rawResult, sid)
            val rootDenied = rootOutcome?.denied == true
            if (rootOutcome != null) rawResult = rootOutcome.result

            // ── 失败防护记录 / 成功清除（写工具成功按路径清除非锚点类失败历史）──
            val executedArgs = runCatching { parseToolArguments(arguments) }.getOrNull()
            if (executedArgs != null) {
                val execPath = (executedArgs["path"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val guard = st?.repeatGuard
                if (guard != null && com.mcp.toolbox.toolResultIsError(rawResult)) {
                    guard.recordFailure(name, executedArgs, rawResult, execPath)
                } else if (guard != null && name != "read_file" && name != "get_block" && name != "search_files" && name != "search_and_read") {
                    guard.clearAfterMutation(name, executedArgs, execPath)
                }
            }

            // 状态注入：记录操作摘要（提取关键参数，截断长内容）
            val argsBrief = try {
                val args = parseToolArguments(arguments)
                // 提取关键字段：path / file / pattern / content_pattern / name_pattern
                val path = args["path"]?.toString()?.trim('"') ?: args["file"]?.toString()?.trim('"') ?: args["directory"]?.toString()?.trim('"') ?: ""
                val pattern = args["content_pattern"]?.toString()?.trim('"') ?: args["name_pattern"]?.toString()?.trim('"') ?: ""
                val extra = if (path.isNotEmpty() && pattern.isNotEmpty()) " ($path, 关键词: ${pattern.take(40)})"
                    else if (path.isNotEmpty()) " ($path)"
                    else if (pattern.isNotEmpty()) " (关键词: ${pattern.take(40)})"
                    else ""
                "$name$extra"
            } catch (e: Exception) { name }
            // 从结果中提取关键信息
            val resultBrief = if (rawResult.contains("\"ok\":true") || rawResult.contains("\"ok\": true")) "✓ 成功"
                else if (com.mcp.toolbox.toolResultIsError(rawResult)) "✗ 失败"
                else if (rawResult.contains("\"count\"")) "✓ 返回结果"
                else "✓ 完成"
            recordOperation(sid, "$argsBrief → $resultBrief")

            // ── 待办注入已移除（2026-12）──
            //
            // 待办本身还在（todo_* 工具与 todo 面板照常用），移除的是「每次工具调用
            // 都往结果尾巴塞一份 <current-todos>」这一层自动注入：
            //  - 它每调一次工具就重复一遍，同一份清单在一轮里出现十几次；
            //  - 待办是会话私人的执行计划，模型自己随时能用 list_todos 读到，
            //    不需要外力代它往上下文里灌；
            //  - 真正需要「自动推进」的是团队任务板（有归属/依赖/验收），那条已由
            //    RouterPulse.teamTasks 承担。
            val pushMode = false

            // 排除：Agent 工具 + 待办任务工具 + 只读工具（避免干扰纯读取场景）
            val excludedTools = setOf(
                // Agent 工具
                "delegate_to_agent", "list_agents", "agent_status",
                "agent_cancel", "agent_complete", "agent_progress", "agent_workflow",
                // 待办任务工具（自身已经返回待办信息，追加会重复）
                "todo_write", "list_todos", "add_todo", "update_todo", "import_todos", "delete_todo",
                // 只读工具（不产生副作用，无需追加待办）
                "read_file", "get_block", "search_files", "glob", "grep",
                "search_and_read", "list_files", "saf_list_roots"
            )

            val finalResult = if (pushMode && name !in excludedTools) {
                // 每次工具调用后追加的待办快照也只给「本轮这条对话」的任务：
                // 全局清单里有别的对话/子代理的条目，混进来会让模型去推进不属于它的活。
                // 用外层这个工具所属的会话（recordOperation 用的同一个 sid），
                // 不用前台焦点会话：后台会话执行工具时前台可能已经切走。
                val todoCtx = withContext(Dispatchers.IO) {
                    TodoStore.toMarkdown(
                        context,
                        excludeDone = true,
                        onlyOwnerSessionId = sid,
                        markSession = true,
                    )
                }
                if (todoCtx.isNotBlank() && todoCtx != "当前没有任何待办任务。") {
                    val stats = TodoStore.stats(context, onlyOwnerSessionId = sid)
                    val openCount = (stats[TodoStatus.PENDING] ?: 0) + (stats[TodoStatus.IN_PROGRESS] ?: 0)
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

            // ── 连续重复调用提醒（照抄 harness 的 guard/repeat-tool-reminder）──
            //
            // 位置刻意放在**最终结果之后**：它是一条附加说明，不改变工具本身的成败；
            // 也刻意放在待办追加之后：先给事实，再给提示。
            // 2026-12 起：传 resultText（finalResult）—— 结果没变才计数（原地打转）；
            // 结果变了（轮询外部状态）→ 计数重置，不误伤。达到 BLOCK_THRESHOLD 由
            // 执行前的 shouldBlock 阻止（见上）。
            val repeatNote = st?.repeatReminder?.observe(
                name,
                runCatching { parseToolArguments(arguments) }.getOrNull(),
                finalResult,
            )
            val withRepeats = if (repeatNote.isNullOrBlank()) finalResult else finalResult + "\n\n" + repeatNote

            // ── ask_user 特殊处理：拦截结果，弹出对话框等待用户输入 ──
            // 透传工具产出的完整提问结构（单问题字段，或 questions 数组、multi_select 等），
            // 与 AskUserTool / 前端 renderAskUser 共用同一份合约；中间层不再逐字段抽取，
            // 避免 questions 数组、multi_select 布尔被正则抽取逻辑丢弃导致三方耦合错位。

            if (rawResult.trimStart().startsWith("""{"action":"ask_user"""")) {
                val payload = runCatching { JSONObject(rawResult) }.getOrElse { JSONObject() }
                st?.pendingUserInput?.set(callId, deferred)
                // 列表动画转黄（等待用户回答），并让会话列表立刻重绘。
                // sid 可空（无归属会话的调用）：此时没有列表条目可更新，跳过。
                sid?.let { onAwaitUserInputChange?.invoke(it) }
                withContext(Dispatchers.Main) {
                    emitStream(sid, "ask_user", JSONObject().apply {
                        put("id", callId)
                        if (payload.has("questions")) {
                            put("questions", payload.getJSONArray("questions"))
                        } else {
                            put("question", payload.optString("question", "请回答："))
                            put("type", payload.optString("type", "text"))
                            if (payload.has("options")) put("options", payload.optString("options"))
                        }
                        if (payload.has("multi_select")) put("multi_select", payload.optBoolean("multi_select"))
                    })
                }
                // deferred 会在 submitUserInput() 中被 complete
                return@launch
            }

            val toolResult = buildToolResult(callId, withRepeats, sid)

            // 用 NonCancellable 包裹「落盘 + 回传前端 + complete deferred」：
            // 用户停止时 clearPendingTools 会取消本协程，但 run_code 经 PtcCancellation 中断后是「正常返回 err」
            // 而非崩溃，结果仍需回传前端，否则卡片卡在「执行中…」。NonCancellable 屏蔽取消，确保这段一定跑完。
            withContext(NonCancellable) {
            // IO 线程：更新历史 + 追加落盘（不阻塞主线程）
            //
            // __parse_error__ 例外：它不是工具调用，只是解析器合成的**内部错误通道**。
            // 落盘会让翻历史时又从 onHistory 的 m.toolCall 分支渲染出一张名为 __parse_error__
            // 的工具卡片（现场气泡已在上方掐掉，卡片会从历史里"复活"）。跳过落盘是安全的：
            // 模型靠 pendingToolJobs 拿结果续聊（见 handleDone 的 results），不读这张卡片；
            // 且 DEEPSEEK_REVERSE 路径本就不调用 emitLocalMessageId，卡片没有树记账作用。
            if (sid != null && st != null && name !in INTERNAL_TOOL_NAMES) {
                // 工具结果以「卡片」形态入库：content 留空，避免把 JSON 透出到气泡；
                // 渲染时由 onHistory 的 m.toolCall 分支还原成工具卡片。作为事件追加落盘。
                val toolMsg = addToHistory(
                    st,
                    ChatMessage(
                        isUser = false,
                        content = "",
                        thinking = reasoning,
                        toolCall = call.copy(result = toolResult)
                    )
                )
                saveMutex.withLock {
                    LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, toolMsg)
                    // run_code 结束 = 一次程序运行结束：把本轮累积的子调用折叠进这张卡片行。
                    // 在 NonCancellable 段内：用户中途停止也能留下已完成的那部分痕迹。
                    if (name == com.mcp.ptc.RUN_CODE_TOOL) {
                        runCatching { com.mcp.ptc.PtcCallSink.flush(context, auth, sid, toolMsg.id) }
                    }
                }
                // ⚠️ 这里**不**回传 message_id：工具卡片不是独立树节点，它是「本轮助手回复」的一部分，
                // 在前端 messages[] 里以 role="ai" 渲染（追加到当前助手气泡内）。
                // 若在此 emitLocalMessageId，前端会把工具卡片的 id 当成助手消息 id 回填，
                // 导致后续真正的助手 message_id 到达时命中「气泡已有 id → 只推进」分支，
                // 而 assignMessageIds 的成对回填又假设「末尾两条 = user + ai」——
                // 工具卡片打破了该假设（末尾变成 ai + ai），user 气泡的 id 永远不被赋值。
                // 后果：点「编辑重发」时 entry.id 为空 → 退回「改父锚点当新消息发」的老路径，
                // 表现为「没替换原消息、没开分支、新旧两条都在上下文里」。
            }

            // 从 emit 切到主线程（轻量操作，evaluateJavascript 必须在主线程）
            // 同上：内部伪工具不呈现为工具卡片（callId 为空，前端无法与任何调用对上）
            if (name !in INTERNAL_TOOL_NAMES) {
                withContext(Dispatchers.Main) {
                    emitStream(sid, "tool_call", JSONObject().apply {
                        put("id", callId)
                        put("name", name)
                        put("arguments", arguments)
                        put("result", toolResult)
                        // 用户主动停止导致 run_code 中断：把结果标红，否则 isToolError 把纯文本判为 ok（绿色），
                        // 与「被中断」语义相反。仅在 isStopping 期间完成的 run_code 标红，正常超时不受影响。
                        if (name == com.mcp.ptc.RUN_CODE_TOOL && st?.isStopping == true) put("error", true)
                        // root 被拒 / 授权超时：同样标红。否则卡片显示绿色「✓ 成功」，
                        // 用户会以为那条 root 命令真跑过了——而它一行都没执行。
                        if (rootDenied) put("error", true)
                    })
                }
            }
            runCatching { deferred.complete(toolResult) }
            }
        }
        job.invokeOnCompletion { st?.activeToolJobs?.remove(job) }
    }

    /**
     * 前端点击发送时调用。App 负责完成 PoW 并流式接收 SSE，
     * 通过 evaluateJavascript("window.onChatEvent(...)") 把事件推回页面。
     */
    @JavascriptInterface
    fun sendMessage(prompt: String, thinking: Boolean, search: Boolean) {
        // 会话 id 在**入口同步捕获一次**，之后整条异步链路只用它。
        // currentSessionId 是可变全局：Web 桌面端每个 HTTP 请求都会改写它，多会话并发时
        // 协程里再读会把 A 的提问/事件写进 B（“多会话链路不协调”的根因之一）。
        val sid = currentSessionId
        // 子 Agent 会话：同一条页面、同一个桥，只是「消息从哪来回」不同。
        // 此前为它另做了一套页面 + 三十几个桥桩方法，那是**第二条链路**——
        // 字段名对不上就弹「尚未登录」，删个记录还得重写一遍删除流程。
        if (sid != null && sessionSources.containsKey(sid)) {
            sendToSource(sid, prompt)
            return
        }
        sendMessageFor(sid, prompt, thinking, search)
    }

    /**
     * 把一条消息交给「外部存储来源」（子 Agent 会话）并把它的产出推回同一条页面。
     *
     * 事件形状必须与主会话**逐字一致**：chat.html 的 `content` 只认 `delta`，
     * 工具卡片只认 `tool_call_start` + `tool_call` 这一对。字段名对不上时前端不报错，
     * 只是把 `undefined` 拼进正文——这正是此前子会话正文恒为 undefined 的原因。
     *
     * 轮询而非订阅：子 Agent 的事件流在另一个协程域里，没有回调可挂。
     * 用游标扫它的转录，每条新记录按类型补成对应事件（正文 / 工具卡片），
     * 直到安静够久或来源自报收工才收尾——不能推一轮就 return：子 Agent 一个回合里
     * 会多轮产出（工具调用 → 续想 → 最终答复），推一轮等于后面全丢。
     */
    private fun sendToSource(sid: String, prompt: String) {
        val source = sessionSources[sid] ?: return
        SessionStateStore.toolExecScope.launch {
            // fromCursor = 0：发送场景下页面只渲染了本次之前的历史？不——
            // 页面已经渲染过全部历史，所以**两条路径都必须从末尾起**，
            // 否则历史会被重新推一遍、在页面上重复出气泡。
            val start = runCatching { source.history().size }.getOrDefault(0)
            runCatching { source.send(prompt) }
                .onFailure { emitStream(sid, "error", JSONObject().put("message", it.message ?: "投递失败")) }
            deliverSource(sid, source, fromCursor = start, sendDone = true)
        }
    }

    /**
     * 打开一个**正在跑**的子 Agent 会话时启动跟随，让它的后续产出实时上屏。
     *
     * 为什么需要它：[sendToSource] 只在用户发消息时启动跟随，而「点进一个正在生成的
     * 子会话」这条路上没人扫 jsonl —— 页面停在打开那一瞬的快照，之后写进日志的内容
     * 一条都看不到（真机现象：明明还在生成，界面只有历史内容）。
     *
     * 不违反「离开即销毁」：WebView 照旧由 Tabs 的 teardownIfLeavingSubAgent 销毁，
     * 这里只是**在前台期间**读它的日志。子 Agent 本身继续跑（forget 只在用户确认
     * 删除时调用），结果照常落盘，下次打开照样能接着看。
     *
     * 已在跟随时直接返回：重复启动会让两份循环各推一遍，页面上出现重影。
     */
    fun followRunningSource(sid: String) {
        val source = sessionSources[sid] ?: return
        if (!source.isActive()) return
        if (!followingSids.add(sid)) return
        LogStore.d("SESS", "子 Agent 仍在跑，启动日志跟随以补上后续产出 session=$sid")
        SessionStateStore.toolExecScope.launch {
            try {
                // 从**历史末尾**起：页面已经渲染过这些，重推会重复出气泡。
                val start = runCatching { source.history().size }.getOrDefault(0)
                deliverSource(sid, source, fromCursor = start)
            } finally {
                followingSids.remove(sid)
            }
        }
    }

    /**
     * 跟随循环：轮询来源的转录，把新增记录按类型补成前端事件，直到它收工。
     *
     * @param fromCursor 从第几条开始推（调用方负责算——页面已渲染的条数）。
     * @param sendDone 收尾时是否发 `done`。**跟随场景传 false**：
     *   跟随可能因为用户切走而提前结束，此时发 done 会让前端把这一轮标成「已完成」、
     *   解锁输入框，而子 Agent 其实还在跑 —— 状态说谎比不显示更糟。
     */
    private suspend fun deliverSource(
        sid: String,
        source: SessionSource,
        fromCursor: Int,
        sendDone: Boolean = false,
    ) {
        // 事件驱动（对齐主 Agent：LLM 的 SSE 回调直接 emitStream）。
        // 此前是每 400ms 全量重读 jsonl —— 既慢（平均白等 200ms）又贵（每次把整个
        // 日志重新解析一遍，O(n) 变 O(n²)）。现在由 SubagentEventBus 在写事件的
        // 唯一入口上打信号，事件一到就推。
        //
        // **没有轮询兜底**：与主 Agent 同构 —— 信号丢了就是丢了。留着轮询只会让
        // 「信号有时不来」这个 bug 变得看不见。
        // ⚠️ cursor 必须活在闭包**外面** —— 它是跨调用的持久进度。
        // 曾经写成 `val pump = { var cursor = fromCursor; ... }`，于是每调一次 pump()
        // 游标就重置回起点、把全部历史重推一遍；而 pump() 会被调几十次（每条事件通知
        // 一次 + 收尾检查每秒一次）—— 真机现象：同一段答复在页面上重复了几十次。
        var cursor = fromCursor
        // pump() 可能被两个线程同时调用：事件回调跑在子 Agent 写事件的线程上，
        // 收尾判据跑在本协程上。两边同时读改cursor 会跳号（漏推）或重推（重复）。
        val pumpLock = Any()
        val pump = {
            synchronized(pumpLock) {
                val history = runCatching { source.history() }.getOrDefault(emptyList())
                var progressed = false
                while (cursor < history.size) {
                    val m = history[cursor]
                    cursor++
                    val call = m.toolCall
                    // 内部伪工具（__parse_error__ / __repair_note__）不是真调用：
                    // 重放历史时若不过滤，翻回去就会看到一张名为 __parse_error__ 的卡片，
                    // 而现场气泡早已在 emit 处被掐掉——同一件事两种呈现，用户会以为工具真的跑过。
                    if (call != null && call.name !in INTERNAL_TOOL_NAMES) {
                        // 工具卡片：start 建「待返回」气泡，call 按 id 回填结果并着色。
                        // 两个事件连发即可，前端 toolCallCards[callId] 天然配对。
                        val card = JSONObject()
                            .put("id", call.id)
                            .put("name", call.name)
                            .put("arguments", call.arguments)
                        emitStream(sid, "tool_call_start", card)
                        emitStream(sid, "tool_call", card.put("result", call.result))
                        progressed = true
                    } else if (!m.isUser && m.content.isNotBlank()) {
                        emitStream(sid, "content", JSONObject().put("delta", m.content + "\n\n"))
                        progressed = true
                    }
                }
                progressed
            }
        }
        // 先补一轮：订阅之前可能已经有新事件落盘了（冷启动那段静默期最典型）。
        pump()
        onStreamActivityChange?.invoke(sid, true)
        val unsubscribe = source.onAppend {
            // 回调跑在子 Agent 写事件的线程上：只做 emitStream（走 evaluateJavascript
            // 的主线程投递），不阻塞写盘。
            runCatching { pump() }
        }
        try {
            // 收尾判据**保留**：它兼着两件事 —— 通知页面「这轮结束了」（否则输入框
            // 永远锁着），以及在用户切走时收敛掉跟随。事件驱动只改了「什么时候检查」，
            // 判据本身仍需要：推送不会告诉你「子 Agent 跑完了」。
            val idleQuietMs = 8_000L
            var lastProgressAt = System.currentTimeMillis()
            var everDelivered = false
            while (true) {
                delay(followPollIntervalMs)
                // 顺带确认还有没有在产出：没有新内容且来源已收工，才算真结束。
                val more = runCatching { pump() }.getOrDefault(false)
                if (more) {
                    everDelivered = true
                    lastProgressAt = System.currentTimeMillis()
                    continue
                }
                val idleMs = System.currentTimeMillis() - lastProgressAt
                // 已产出过东西：安静够久即收尾；还没产出：得等来源自报不活跃，
                // 否则子 Agent 冷启动那段静默会被误判成已结束。
                val settled = if (everDelivered) idleMs > idleQuietMs
                    else (!source.isActive() && idleMs > idleQuietMs)
                if (settled) break
            }
            if (sendDone) emitStream(sid, "done", JSONObject().put("silent", true))
            onStreamActivityChange?.invoke(sid, false)
        } finally {
            // 必须退订：漏了就是子 Agent 一直往一个没人看的页面推事件。
            runCatching { unsubscribe?.invoke() }
        }
    }

    /**
     * 登记一个「消息存放在别处」的会话。
     *
     * 子 Agent 的会话就是这种：日志是 @BT@files/subagent/<id>.jsonl@BT@ 的事件流，
     * 不是 LocalStore 的消息表。把它注册进来之后，**页面、历史加载、发送、
     * 重命名、删除全部复用主会话那条链路**——不再有第二套实现要维护。
     */
    fun bindSessionSource(sessionId: String, source: SessionSource) {
        sessionSources[sessionId] = source
    }

    fun unbindSessionSource(sessionId: String) {
        sessionSources.remove(sessionId)
    }

    /** 会话 id 是否挂着外部存储来源（界面据此把它当普通会话对待）。 */
    fun isExternalSession(sessionId: String): Boolean = sessionSources.containsKey(sessionId)

    /**
     * 当前会话是否**只读**（子 Agent 会话 / 归档会话）。页面据此封掉输入框。
     *
     * 走同步桥而不是事件推送：只读状态由「打开哪个会话」决定，而历史注入本身就是
     * 一次同步 evaluateJavascript（window.onHistory），跟在它后面发指令最省事，
     * 也不会与 clear/session 切换事件抢顺序。
     *
     * 判据是「这条会话挂着外部存储来源」：它的消息不在本会话的消息表里，
     * 而是**由别的执行体**在写（子 Agent 的 jsonl / 归档的快照）。这种会话里
     * 直接打字发出去没有意义 —— 页面这一侧的发送链路走的是主会话那一套，
     * 它既不会把用户的输入投给子 Agent 的收件箱，也不会落进子会话日志。
     *
     * ## 想跟子会话接着聊，就走工具，不走输入框
     *
     * `send_message(agent_id=<子会话 id>, message=...)`：
     * 在跑的 steer 进去、已结算的冷恢复拉起来 —— 那是**主控**对子 Agent 说话的正规通道，
     * 会进它的收件箱、算进它的轮次、结果照常回执。
     * 页面输入框没有这些语义，放开只会让人以为「我说了但它没收到」。
     */
    @JavascriptInterface
    fun isCurrentSessionReadOnly(): Boolean {
        val sid = currentSessionId ?: return false
        return sessionSources.containsKey(sid)
    }

    /** 当前是否有正在等待外部产出的会话；关闭会话时用它决定要不要停表。 */
    fun externalSourceOf(sessionId: String): SessionSource? = sessionSources[sessionId]

    /**
     * OpenAI 兼容端点的对话入口：复用本桥的会话链，把「无状态全量 messages」翻译成
     * DeepSeek 有状态的「单条 prompt + parentMessageId」。
     *
     * 为什么必须走这里而不是直接调 LLMClient：
     *  - DeepSeek 逆向是**服务端会话态**协议，续聊靠 parent_message_id 串链；
     *    直接调 LLMClient 会绕过 ensureDeepSeekAnchor 与 st.parentMessageId 的维护，
     *    每轮 parent 都是 null → 服务端开新分支 → 模型看不到历史（「不延续」）。
     *  - 本方法在发送前惰性补齐锚点，发送后由 streamLLM 内部的 MessageId 分支
     *    自动更新 st.parentMessageId，链路与 App 内聊天完全一致。
     *
     * @param sid      归属会话（外部请求无会话概念，由 WebApiServer 解析后传入）
     * @param prompt   要发送的正文（取外部 messages 最后一条 user 的 content）
     * @param thinking 是否开启深度思考
     * @param onEvent  事件回调（在流式协程内被调用，用于把 MessageEvent 转成 OpenAI 帧）
     * @param onFinish 结束回调（成功或失败都调一次）
     */
    internal fun openAiCompatChat(
        sid: String,
        prompt: String,
        thinking: Boolean,
        onEvent: (com.mcp.deepseek.MessageEvent) -> Unit,
        onFinish: (error: Throwable?) -> Unit,
    ) {
        if (sid.isEmpty()) {
            onFinish(IllegalStateException("未指定会话"))
            return
        }
        scope.launch(Dispatchers.IO) {
            var err: Throwable? = null
            try {
                val st = stateFor(sid)
                // 惰性补齐 DeepSeek 续聊锚点（冷启动 / Web 桌面端无 Tabs 时必需）
                ensureDeepSeekAnchor(sid)
                ensureOpenAIContextSeeded(sid)
                val backend = auth.getBackend()

                val request = LLMRequest(
                    messages = listOf(com.mcp.llm.ChatMessage(role = "user", content = prompt)),
                    tools = null,
                    config = LLMConfig(
                        sessionId = if (backend == BackendType.DEEPSEEK_REVERSE) {
                            st.serverSessionId ?: sid
                        } else sid,
                        model = modelFor(sid),
                        // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                        baseUrlOverride = profileFor(sid)?.baseUrl,
                        apiKeyOverride = profileFor(sid)?.apiKey,
                        parentMessageId = st.parentMessageId,
                        thinkingEnabled = thinking,
                        searchEnabled = false,
                    )
                )

                streamLLM(
                    request = request,
                    emitThinking = true,
                    onDone = { _, _ -> /* OpenAI 端点不触发工具续聊，仅回传事件 */ },
                    sid = sid,
                    onEventOverride = onEvent,
                )
            } catch (e: Throwable) {
                err = e
            } finally {
                onFinish(err)
            }
        }
    }

    /**
     * 指定会话发送消息（Web 桌面端按请求携带的 sessionId 调用，不依赖全局 currentSessionId）。
     */
    internal fun sendMessageFor(
        sid0: String?,
        prompt: String,
        thinking: Boolean,
        search: Boolean,
        /**
         * 这一轮是**机器发起**的（后台回执唤醒），不是用户点发送。
         *
         * 区别在于「谁负责让界面进入生成中」：用户点发送时前端自己会置忙；
         * 机器发起时前端毫不知情，必须由后端补一个信号（见 innerSendMessage 的 round_start）。
         * 早先没补：唤醒开出的这一轮正文都流完了，界面上按钮仍写着「发送」、
         * 侧边栏也不转圈，用户以为根本没在跑。
         */
        autoWake: Boolean = false,
        /**
         * 提问是用户按按钮发起的（每日回忆），只是没经过聊天页输入框。
         *
         * 传 true 时这一轮**照常写历史、落盘、补提问气泡**（不像 autoWake 那样只补一个
         * round_start）：回忆载体会话要么正被用户看着（手动模式），要么事后要在
         * 「过程」里能对上每一轮的输入 —— 缺了提问，历史就是一堆孤立的助手回答。
         */
        notifyUser: Boolean = false,
    ) {
        // 新的一轮提问 = 上下文变了：之前「同一调用连续 N 次」的链到这里就该断。
        // 用户换了问题之后模型再调同一个工具不算原地打转，提醒只会是噪声。
        sid0?.let { s -> stateFor(s).repeatReminder.reset() }
        if (sid0.isNullOrEmpty()) {
            emit("error", JSONObject().put("message", "未选择会话"))
            return
        }
        // JS 桥线程只负责启动：整个发送流程（含上下文压缩的 LLM 摘要网络调用）放到 IO 协程执行。
        // 原实现在 JS 桥线程同步 runBlocking 等摘要（可达 30s+），会阻塞 WebView Java Bridge 线程
        // 导致整页卡顿；异步化后 JS 桥立即返回，压缩在网络 IO 线程完成。
        if (state(sid0)?.isBusy == true) {
            // 机器发起的唤醒撞上「正在生成」是**常态**，不是错误：
            // 子 Agent 结算 / 后台任务完成的时刻与用户这一轮毫无关系，撞上很正常。
            // 此时绝不能弹「上一条消息尚未完成」——用户什么都没点，突然一条红字，
            // 只会以为是自己操作出了问题（真实现场就是这个）。
            // 通知本体已在 durable inbox，本轮收尾会把它带进下一次请求，等就是了。
            if (autoWake) {
                LogStore.i("AGENT", "自动唤醒撞上生成中，静默跳过（回执已在队列）session=$sid0")
                // ⚠️ autoWakeInFlight 必须在这里放掉：抢到发送权后它才由 handleDone 复位，
                // 而这条路径根本没开跑 —— 不复位就一直挂着 true，之后每次结算都被
                // 「已有一轮唤醒在跑」挡掉，回执永远没人接话（按钮也就一直停在停止）。
                state(sid0)?.autoWakeInFlight?.set(false)
                return
            }
            // 用户点发送被拒才是真错误：按会话归属回传，后台会话的报错
            // 绝不能弹到当前前台会话的页面上。
            emitFor(sid0, "error", JSONObject().put("message", "上一条消息尚未完成"))
            return
        }
        // launchSend：登记 sendJob，让「准备阶段」的停止能真正取消这条流水线
        // （见 [SessionState.sendJob]）。
        launchSend(sid0) {
            if (autoWake) {
                // 唤醒轮必须在**这里**抢发送权：等到 innerSendMessage 里再抢，
                // 「登记 sendJob → 抢到发送权」之间有一段空窗，会话收尾的 drainNextTurn
                // 可能正好插进来开一轮，唤醒请求被 claimSend 挡回、直接静默返回，
                // autoWakeInFlight 却没人复位 —— 之后所有结算都被「已有一轮唤醒在跑」挡掉，
                // 界面表现就是：后台任务结束了、回执卡片也在，按钮却一直停在停止、没有回复。
                val st = stateFor(sid0)
                if (!claimSend(st)) {
                    st.autoWakeInFlight.set(false)
                    LogStore.i("AGENT", "唤醒抢发送权失败（已有在途轮次），回执留在队列 session=$sid0")
                    // ⚠️ 抢不到发送权就等于「这一轮不存在」：抢到发送权的那一轮已经在拼请求
                    // （回执那时还没到），而它收尾时的补唤醒又可能被并发的第二条唤醒吃掉——
                    // 回执从此再没人接话（现场就是「回执卡片一直躺着、模型没被叫醒」）。
                    // 留一次延后重试兜住它：会话空闲才会真的发出，忙就继续等。
                    scheduleWakeRetry(sid0)
                    return@launchSend
                }
                // 这一轮真的开起来了：重试计数归零（回执已被接走，之后再卡住可重新获得额度）。
                st.wakeRetryAttempts = 0
            }
            innerSendMessage(sid0, prompt, thinking, search, auto = autoWake, notifyUser = notifyUser, claimLock = !autoWake)
        }
    }

    /** 从用户消息生成会话标题（OpenAI 本地会话自动命名用）。
     * 取首行、压缩空白、截 24 字符；/skill 命令优先用其后的用户消息。
     */
    private fun suggestTitle(prompt: String): String {
        var t = prompt.trim()
        // /skill 命令：优先用命令后的用户消息，没有则退回技能名
        if (t.startsWith("/skill ")) {
            val rest = t.removePrefix("/skill ").trim()
            val firstSpace = rest.indexOf(' ')
            val skillName = if (firstSpace >= 0) rest.substring(0, firstSpace) else rest
            val userMsg = if (firstSpace >= 0) rest.substring(firstSpace + 1).trim() else ""
            t = userMsg.ifEmpty { "/skill " + skillName }
        }
        val firstLine = t.lineSequence().firstOrNull { it.isNotBlank() } ?: return "新会话"
        return firstLine.trim().replace(Regex("\\s+"), " ").take(24)
    }

    /**
     * 当前后端是否具备发出请求的凭据。
     *
     * DeepSeek 逆向后端依赖服务端会话态，必须有 token；OpenAI 兼容后端无状态、
     * 凭据只是 Base URL / API Key，**不需要也不应该要求 DeepSeek 登录**——否则选了
     * OpenAI 后端的用户即使已经把端点配好，也会被「未登录或未选择会话」挡在门外。
     */
    private fun hasCredentials(): Boolean =
        backendCredentialsSatisfied(auth.getBackend(), !auth.getToken().isNullOrEmpty())

    /**
     * @param claimLock 是否由本函数自己占用发送权。带附件的发送入口会**先**占用再转码上传
     *   （上传可能几十秒，见 [sendMessageWithAttachmentsFor]），此时传 false 跳过重复占用。
     */
    private suspend fun innerSendMessage(
        sid: String?,
        prompt: String,
        thinking: Boolean,
        search: Boolean,
        imageUrls: List<String> = emptyList(),
        refFileIds: List<String>? = null,
        claimLock: Boolean = true,
        /**
         * 与 [imageUrls] 一一对应的**本机文件路径**，只用于在历史里留一行地址。
         *
         * 必须由调用方在**取走附件的那一刻**一起交进来：附件预读结果在发送流水线里是
         * 一次性领用的（takePreparedAttachments 会清空会话态），等进了本函数再去读
         * SessionState.pendingAttachments 只会读到空表 —— 于是历史里静默没有地址。
         * 这正是「第 10 次那条约 12.6MB 的图只有文本」的成因。
         */
        imagePaths: List<String> = emptyList(),
        /**
         * 本轮文档附件（PDF / docx / pptx …）的本机路径。
         *
         * 与 [imagePaths] 并列但**不共用通道**：图片走 image_url / ref_file_ids，文档只能
         * 走 `POST /files` 换 file_id（Chat 用 file 块、Responses 用 input_file）。
         * 上传本身由 OpenAIClient 在发送前完成，这里只负责把路径交到底。
         */
        documentPaths: List<String> = emptyList(),
        /**
         * 这一轮是**从待发队列里取出来的**（插话转新一轮 / 排队消息 / 后台回执），不是用户点发送。
         *
         * 为什么必须传进来而不是在 drainNextTurn 里先推气泡：前端画气泡与本地落盘必须**同序**，
         * 而且落盘在前。旧写法先 emit user_bubble、再 launch 发送（落盘在后面），
         * 一旦发送被拒或落盘失败，界面就多出一条「本地记录里根本不存在的提问」。
         * 传进来以后，气泡的推送点被挪到 addToHistory 之后，顺序由这一处统一保证。
         */
        queued: com.mcp.core.chat.PendingMessage? = null,
        /** 机器发起的一轮（后台回执唤醒）：本轮要通知前端「开跑了」，但不补用户气泡。 */
        auto: Boolean = false,
        /**
         * 由用户按钮发起、但没经过聊天页输入框的一轮（每日回忆）。
         *
         * 与 [auto] 的区别：那一条要落历史、要补提问气泡，否则用户点完「立即回忆」
         * 跳过来只看到模型对着空气自说自话，磁盘上的会话也缺了每轮的提问。
         */
        notifyUser: Boolean = false,
    ) {
        if (sid.isNullOrEmpty() || !hasCredentials()) {
            // 机器发起的唤醒走这里时用户什么都没点：绝不能弹红字（那会被当成「我操作错了」），
            // 但要放掉唤醒槽位 —— 否则后续所有回执都被「已有一轮唤醒在跑」挡掉。
            if (auto) {
                sid?.takeIf { it.isNotBlank() }?.let { runCatching { state(it)?.autoWakeInFlight?.set(false) } }
            } else {
                emitFor(sid, "error", JSONObject().put("message", "未登录或未选择会话"))
            }
            // 排队的这一轮没发出去，退回队首等下次，不要凭空消失。
            queued?.let { q ->
                if (!sid.isNullOrEmpty()) runCatching {
                    val s = state(sid) ?: return@runCatching
                    s.inboxNextTurn.add(0, q)
                    persistInbox(sid)
                    pushInbox(sid)
                }
            }
            return
        }
        val st = stateFor(sid)
        // 发送权必须在进入补历史/拉锚点这些耗时步骤之前原子取得（见 claimSend / sendLock）：
        // 先占位，这些步骤期间重复请求才会被挡回；否则第二个请求读到的仍是尚未置位的旧值。
        if (claimLock && !claimSend(st)) {
            // 发送被拒有两条成因，**都必须收尾**，否则发送权/唤醒标志会留在「占用中」：
            //  - 其它入口占着发送权却没在跑（准备期异常、排队轮被丢弃）→ 会话永久卡在
            //    「上一条消息尚未完成」，用户之后每一句都被弹回；
            //  - 机器唤醒占着 autoWakeInFlight 却没开成轮 → 之后所有回执都叫不醒模型。
            // 这里不改写「谁占着」的事实（那是该轮自己的责任），只保证失败这一侧不留残渣。
            LogStore.w("INBOX", "发送被拒（上一轮未收尾）session=$sid 来源=${if (prompt.isEmpty()) "<空>" else prompt.take(20)}")
            if (auto) {
                st.autoWakeInFlight.set(false)
                // 回执还在 durable inbox 里：这一轮没发出去就再排一次，别让它等下一次偶然的提问。
                scheduleWakeRetry(sid)
                return
            }
            emitFor(sid, "error", JSONObject().put("message", "上一条消息尚未完成"))
            return
        }
        // ── 目标轮准入（对齐 dsh 的 agent/pre-step 栅栏）────────────────────
        // 排队时只「预留」了一个轮次号；真正要进请求的这一刻再核对 goal id / revision /
        // 是否仍 active+armed。任何一项不符（用户中途 edit、pause、clear、停止）都说明
        // 这条提示已经过期：整轮丢弃，不写历史、不计轮次、不发请求。
        var goalTicketRevision = 0
        if (queued != null && queued.goalRound > 0) {
            val admitted = GoalDriver.admitRound(context, sid, queued)
            if (admitted == null) {
                LogStore.w(
                    "GOAL",
                    "目标轮准入被拒（目标已变更/未武装），丢弃本轮 session=$sid goal=${queued.goalId} " +
                        "r${queued.goalRevision} round=${queued.goalRound}",
                )
                st.isBusy = false
                // 预留过期的常见成因是「目标被 edit 了」：dsh 的做法是让在途 Round 失效、
                // 驱动器继续新修订。这里按新目标重排一条，否则目标会一直停到用户下次开口。
                // 不能就地 drain：本轮的 drainInFlight 还没释放，会被自己挡回去。
                if (st.goalRebaseCount < 1 && reserveGoalRound(sid, st)) {
                    st.goalRebaseCount++
                    scope.launch {
                        delay(GOAL_REBASE_DELAY_MS)
                        drainNextTurn(sid)
                    }
                } else {
                    st.goalRebaseCount = 0
                }
                return
            }
            goalTicketRevision = admitted.revision
            st.goalRebaseCount = 0
        }
        // 目标续跑防自激的唯一事实源：本轮用户原话。只在所有正常发送入口的汇聚点记录，
        // 工具结果续聊不重写它，收尾时即可分清「目标轮」与「用户真正开的新一轮」。
        st.roundUserPrompt = prompt
        // 本轮的目标轮凭据（非目标轮清空）：目标工具据此判断 complete/blocked 是否有授权。
        // revision 取**准入之后**的那一版（记账本身会 +1），否则工具核对永远是过期引用。
        st.roundGoalId = if (goalTicketRevision > 0) queued?.goalId.orEmpty() else ""
        st.roundGoalRevision = goalTicketRevision
        st.roundGoalRound = if (goalTicketRevision > 0) (queued?.goalRound ?: 0) else 0
        // 本轮代号：起流前的收尾要比对它（见 [SessionState.roundEpoch]）——
        // 用户在这段准备期点过停止时，请求不能照发，更不能占着 isBusy 不放。
        val roundEpoch = st.roundEpoch
        // OpenAI 无状态缓冲缺失历史时（如 Web 桌面端独立 ChatBridge 冷启动）先按磁盘历史补齐
        ensureOpenAIContextSeeded(sid, roundEpoch)
        // DeepSeek 逆向续聊需要 current_message_id 锚点：冷启动（Web 桌面/重启/状态淘汰）惰性取一次，
        // 否则 parent=null 会被服务端当成开新分支、丢失前文
        ensureDeepSeekAnchor(sid)
        // 记录本轮思考开关，供工具结果续聊（sendToolResultBatch / continueOpenAI）复用
        st.lastThinkingEnabled = thinking
        st.thinkingEnabled = thinking
        // isBusy 已在 claimSend 中原子置位，此处不再重复检查/置位（旧写法是竞态源头）
        // 消息不能为空——但「只有图片附件、无用户文字」是合法的多模态场景：
        // 此时 finalPrompt 会被下游渲染成 `[图片: xxx]` / `[语音: xxx]` 等占位或空串，
        // 而真正的视觉/音频内容通过 imageUrls / refFileIds 通道送达模型。
        // 「只发缓冲里已有的提问」（见 sendBufferedUserTurn）是一种合法形态：prompt 为空，但真正要问的话
        // 已经在会话缓冲尾部。判据取「这次请求到底有没有内容」，而不是形参 prompt 是否为空 ——
        // 否则这条通道会在第一道门就被判成「消息不能为空」。
        //
        // 判据必须落在**历史**上：插话现在一律落成历史消息（见 claimSteeringInto），随后进入缓冲。
        // 若只看缓冲尾部，一旦插话被 seed/重播进了缓冲而历史末尾不是提问，这条通道就会放行一次
        // 空轮 —— openAIRequest 不追加 user、handleDone 因正文为空直接 return，isBusy 永远不释放。
        val bufferAsksQuestion = synchronized(historyLock) {
            st.history.lastOrNull()?.let { it.isUser && it.content.isNotBlank() } == true
        }
        if (prompt.isBlank() && imageUrls.isEmpty() && documentPaths.isEmpty() && refFileIds.isNullOrEmpty() && !bufferAsksQuestion) {
            st.isBusy = false   // 释放发送权：否则该会话被永久卡在「上一条消息尚未完成」
            emitFor(sid, "error", JSONObject().put("message", "消息不能为空"))
            return
        }

        // ── /skill <name> 命令 ───────────────────────────────────
        // 格式: /skill <name> [用户消息]
        val skillInjected: String?
        var finalPromptBase = prompt
        if (prompt.startsWith("/skill ")) {
            val rest = prompt.substring("/skill ".length).trim()
            val firstSpace = rest.indexOf(' ')
            val skillName = if (firstSpace >= 0) rest.substring(0, firstSpace) else rest
            val userMsg = if (firstSpace >= 0) rest.substring(firstSpace + 1).trim() else ""

            if (skillName.isBlank()) {
                emitFor(sid, "error", JSONObject().put("message",
                    "用法: /skill <名称> [消息]。可用: ${skillRepo.skillNames().joinToString(", ")}"))
                st.isBusy = false
                // 唤醒槽位一起放掉：机器发起的这一轮没开成，不放开的话后续回执都叫不醒模型。
                st.autoWakeInFlight.set(false)
                return
            }
            val skill = skillRepo.getSkill(skillName)
            // 与 system prompt 注入同一开关口径：禁用的技能不允许 /skill 直注绕过
            if (skill != null && !com.mcp.core.skill.SkillPreferences
                    .isEnabled(context, skillName)) {
                LogStore.w("SKILL", "技能已禁用，拒绝注入: $skillName")
                emitFor(sid, "error", JSONObject().put("message",
                    "技能「$skillName」已在设置中禁用。可在 技能管理 页开启后再用。"))
                st.isBusy = false
                // 唤醒槽位一起放掉：机器发起的这一轮没开成，不放开的话后续回执都叫不醒模型。
                st.autoWakeInFlight.set(false)
                return
            }
            if (skill != null) {
                LogStore.i("SKILL", "注入技能: $skillName (${skill.content.length} chars)")
                finalPromptBase = skill.content + if (userMsg.isNotBlank()) "\n\n---\n\n$userMsg" else ""
                skillInjected = skillName
            } else {
                LogStore.w("SKILL", "技能不存在: $skillName, 可用: ${skillRepo.skillNames()}")
                emitFor(sid, "error", JSONObject().put("message",
                    "未知技能: $skillName。可用: ${skillRepo.skillNames().joinToString(", ")}"))
                st.isBusy = false
                // 唤醒槽位一起放掉：机器发起的这一轮没开成，不放开的话后续回执都叫不醒模型。
                st.autoWakeInFlight.set(false)
                return
            }
        } else if (prompt.trim() == "/skill") {
            emitFor(sid, "error", JSONObject().put("message",
                "用法: /skill <名称> [消息]。可用: ${skillRepo.skillNames().joinToString(", ")}"))
            st.isBusy = false
            st.autoWakeInFlight.set(false)
            return
        } else {
            skillInjected = null
        }

        // 发送权已在 claimSend 中取得（isBusy 此时已为 true），不再重复置位。
        // 先把用户这条消息计入本地累积列表，并作为事件即时追加落盘（append-only）。
        // 流式进行中若切走再切回，本地历史需已包含本轮提问，否则 chat.html 的 onHistory
        // 会因末条是 AI、reuseLastAi=true 而把正在生成的新回复误覆盖到上一条助手气泡上。
        // OpenAI 兼容后端由 addToHistory 分配本地 id（父 = 上一条消息），
        // 前端的「编辑重发」正是拿这个 id 当锚点。
        // 空 prompt 的这一轮（见 sendBufferedUserTurn）不能落一条空正文的 user 消息：
        // 那句话本身已经在缓冲里，历史里再补一条空的，就是凭空多一条「用户什么都没说」。
        // 图片 bytes 只在**本轮请求**里用一次（[imageUrls] 直接进 LLMRequest）；
        // 落进历史的只有一行地址。理由：
        //  - 历史是模型上下文的唯一来源，但**图片不靠它重放**（见 imageUrlsOf 的注释与
        //    read_image 的契约：读图永远走工具，而不是让历史里躺一份 base64）；
        //  - 把 data URL 内联进 history 会撑爆会话日志（单张 6.9MB jpg ≈ 9MB base64，
        //    每次 rebuild 整份重写），也会让每轮请求把同一张图重复上传。
        // 历史里就写一行**纯路径**（`image:/data/…/attachments/xxx.jpg`）：
        // 上传与请求照常（本轮那张图仍然作为多模态附图直传），只是不再把 base64 留在日志里；
        // 模型想知道图在哪，照着这行地址用 read_image 去读即可。
        // 不套《》之类装饰：地址本身要能被复制、被工具直接解析，包一层反而多一步剥壳。
        // 附件路径由调用方在**领走附件时**一起传进来（见参数 imagePaths 的注释）。
        // 数量对不上说明有图没有对应文件：记一条告警，历史里只写能确认的那些地址 ——
        // 宁可少一行，也不指错图；但**绝不静默**（第 10 次就是这样无声无息丢了地址）。
        val imageRefs = imagePaths.filter { it.isNotBlank() }.take(imageUrls.size)
        if (imageRefs.size != imageUrls.size) {
            LogStore.w(
                "ATTACH",
                "历史地址不全 session=$sid 图=${imageUrls.size} 地址=${imageRefs.size}" +
                    "（有图没有对应文件，历史里只写了能确认的那几条）"
            )
        }
        // 本轮真正写进历史的用户消息（下面是内存登记，磁盘与气泡在起流前一刻才落）。
        var sentUserMsg: com.mcp.core.chat.ChatMessage? = null
        // 历史里保存的用户正文（含图片路径行）也要成为 OpenAI 请求里的 user 正文，
        // 否则 live 缓冲只有原话、seed 重放却多出图片路径行，图片消息处前缀必然断开。
        // /skill 展开后的正文与历史故意不同（UI 存原始命令），不在此列。
        var historyContentForOpenAI: String? = null
        // auto 轮（后台回执唤醒）的正文是**运行时驱动语**，不是用户说的话：
        // 不写历史、不落盘、不推气泡。
        //
        // 写进去会怎样：真实记录里能直接看到 —— 每来一次回执就落一条
        // 「[后台任务回报] 后台回执已作为上一条会话消息发给你…」的"用户发言"，
        // 模型把它当成用户又说了一遍，于是同样的话回答第二遍，
        // 界面上就是两条一模一样的回复。
        // 图片-only 的一轮也要留下历史：OpenAI live 会发送 image_url，若历史不记录
        // 这条 user 消息，下一次 seed 直接把它丢掉，图片及其后的前缀全部失效。
        if ((prompt.isNotBlank() || imageRefs.isNotEmpty() || documentPaths.isNotEmpty()) && !auto) {
            val histContent = buildString {
                append(prompt)
                if (imageRefs.isNotEmpty()) {
                    if (prompt.isNotBlank()) append("\n")
                    append(imageRefs.joinToString("\n"))
                }
                // 文档路径必须进历史：seed 只能从正文引用串还原 documentPaths，
                // 再由 FileIdCache 取回稳定 file_id。只存文件名（documentsInventoryText）
                // 会让重启后这条 user 消息没有文档块，历史前缀从该消息起全部失配。
                if (documentPaths.isNotEmpty()) {
                    if (prompt.isNotBlank() || imageRefs.isNotEmpty()) append("\n")
                    append(documentPaths.joinToString("\n") { "[文档：$it]" })
                }
            }
            if (skillInjected == null) historyContentForOpenAI = histContent
            // 旧分支上的追问接在选中链尾。磁盘末条可能属于另一条分支。
            val userMsg = synchronized(historyLock) {
                val parent = if (!serverOwnsIds() && !st.activeLeafId.isNullOrBlank() &&
                    st.activeLeafId != st.history.lastOrNull()?.id
                ) branchChainWithTail(st).lastOrNull()?.id else null
                addToHistory(st, ChatMessage(isUser = true, content = histContent), parent)
            }
            // 来源：排队轮沿用原来源（插话 / 排队 / 后台回执），真人点发送才是 USER。
            // 目标工具的 direct-human 闸门读这里——把排队轮误标成 USER，模型就能自己建目标。
            // 回忆轮（notifyUser）同理不能标成 USER：那一轮的指令是程序拼的提示词，
            // 只是恰好由用户按了按钮，不代表用户亲口要求「建目标」这类动作。
            // 标成 RUNTIME_CONTEXT（而不是 null）：null 在工具侧是 fail-closed 的「未知」，
            // 这里其实是明确的「机器写的提示词」，标对了语义才不会靠「碰巧不是 USER」生效。
            st.lastUserSource = if (notifyUser) com.mcp.core.chat.PendingMessageSource.RUNTIME_CONTEXT
            else queued?.source ?: com.mcp.core.chat.PendingMessageSource.USER

            // 本地记录（内存）在此登记，磁盘写入与前端的提问气泡**不在这里做**：
            // 它们被挪到「确认要发请求」的那一刻（见下方 streamLLM 之前）。
            // 理由：先落盘/先推气泡、再隔几秒才真正发出去（中间还有压缩、请求构造），
            // 一旦中途失败，本地记录与界面上就多出一条「根本没发出去的提问」。
            // 反过来只写内存则是安全的：构造请求要用它，而磁盘与前端要等确认发送。
            sentUserMsg = userMsg
        } else if (auto) {
            // 后台回执唤醒（auto）不写历史，也就没有「本轮用户原话」可读。
            // 不显式覆盖的话 lastUserSource 会停留在上一轮的值——上一轮若是真人提问，
            // 模型就能在一条机器唤醒的轮次里拿到 direct-human 授权（凭空建目标）。
            st.lastUserSource = com.mcp.core.chat.PendingMessageSource.RUNTIME_CONTEXT
        }

        // 会话列表元数据（仅 OpenAI 本地会话）：刷新活跃时间 + 首条消息自动命名。
        // 异步 IO 落盘，不阻塞发送路径；saveMutex 防止与消息落盘并发写坏 JSON。
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
            val metaSid = sid
            val metaPrompt = prompt
            scope.launch {
                saveMutex.withLock {
                    // 会话元数据必须写进**当前后端**的列表：写死 oa 时，Web 自动化会话
                    // 既不会出现在会话列表里，也拿不到标题与更新时间。
                    val tag = LocalStore.backendTag(auth.getBackend())
                    val list = LocalStore.loadSessions(context, tag)
                    val idx = list.indexOfFirst { it.id == metaSid }
                    if (idx >= 0) {
                        val cur = list[idx]
                        val generated = cur.title.isBlank()
                        val title = if (generated) suggestTitle(metaPrompt) else cur.title
                        val now = System.currentTimeMillis() / 1000.0
                        // 用 suggestTitle 生成的标题必须标 AUTO：它语义上是「系统生成、非用户意志」，
                        // 应当允许被后续的 AI 起标题覆盖。漏标会保持默认的 UNKNOWN，而 UNKNOWN 被
                        // isTitleOverridable 判为不可覆盖 → maybeAutoTitle 提前 return → AI 标题永不触发。
                        // （这正是「OpenAI 新会话没有 AI 生成标题」的根因。）
                        // 标题非空时不改 titleSource：那是既有来源（用户命名/AI 生成），不能被降级。
                        val newSource = if (generated) com.mcp.core.chat.TitleSource.AUTO else cur.titleSource
                        val updated = list.toMutableList().apply {
                            set(idx, cur.copy(title = title, titleSource = newSource, updatedAt = now))
                        }
                        LocalStore.saveSessions(context, tag, updated)
                    }
                }
            }
        }

        // ── 首次消息：并行发出 AI 标题请求（不等待，不阻塞主请求）──────────────
        // 判据在内存判定（历史里只有这一条 user、且还没有 assistant），
        // **不能**用 isFirstMessage——那个标记由 ensureOpenAIContextSeeded 在方法开头就置位。
        // 整套「生成 + 落盘」封装在 SessionTitleCoordinator：它不读文件判可覆盖，
        // 写盘在 saveMutex 内完成，与其它会话列表写操作串行，无时序竞争。
        // 上下文隔离由 SessionTitleGenerator 保证（自建 messages，不读也不写会话缓冲）。
        val onlyThisUser = synchronized(historyLock) {
            st.history.count { it.isUser } == 1 && st.history.none { !it.isUser }
        }
        if (onlyThisUser && auth.getBackend() == BackendType.OPENAI && auth.isAutoTitleEnabled()) {
            val titleSid = sid
            val titlePrompt = prompt
            val titleTag = LocalStore.backendTag(auth.getBackend())
            // 标题与正文必须**同源**：model / baseUrl / apiKey 取自同一份档案。
            // 只取全局 baseUrl+apiKey 再配窗口模型，就会拼出「模型是 A 家的、请求打到 B 家网关」，
            // 上游直接回 400 `Model xxx isn't included in ...`（实测 sensenova 网关就是这样报的）。
            // windowLlmConfig 的表达力正好够用：取不到窗口档案时三个 override 全空，
            // 由 LLMClient 整体回落到全局 active profile —— 三者依旧同源。
            val titleCfg = windowLlmConfig(sid)
            val titleBaseUrl = titleCfg.baseUrlOverride ?: auth.getOpenAIBaseUrl()
            val titleApiKey = titleCfg.apiKeyOverride ?: auth.getOpenAIApiKey()
            // 标题跟随本窗口模型：同一窗口的标题与正文用同一档案，避免模型能力不一致。
            val titleModel = titleCfg.model
            val titleInsecure = auth.getOpenAIInsecureSkipVerify()
            // 思考设置跟随本窗口：与正文同源（开了就一起开、档位也一致）。
            // 硬编码关思考会让标题请求在推理模型上被思考吃光 max_tokens，
            // 表现为 finish_reason=length、content 为空、标题永远生成不出来。
            // 用本轮实际生效的开关（thinking 形参），而不是会话里可能滞后的 lastThinkingEnabled：
            // 标题与这次正文必须完全同源。
            val titleThinking = thinking
            val titleReasoning = auth.getOpenAIReasoningEffort()
            scope.launch {
                runCatching {
                    val outcome = SessionTitleCoordinator.maybeAutoTitle(
                        ctx = context,
                        saveMutex = saveMutex,
                        sid = titleSid,
                        backendTag = titleTag,
                        isFirstMessage = true,
                        firstUserMessage = titlePrompt,
                        baseUrl = titleBaseUrl,
                        apiKey = titleApiKey,
                        model = titleModel,
                        insecureSkipVerify = titleInsecure,
                        thinkingEnabled = titleThinking,
                        reasoningLevel = titleReasoning,
                    )
                    if (outcome is SessionTitleCoordinator.Outcome.Applied) {
                        withContext(Dispatchers.Main) { onSessionTitleChanged?.invoke(titleSid, outcome.title) }
                    }
                }.onFailure { e ->
                    LogStore.w("TITLE", "自动命名失败（忽略）：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }

        // 注入策略：仅首次消息注入 system_prompt。
        // - DeepSeek 逆向协议不支持原生 function calling，由组合器统一生成中文四行工具协议提示词（「数据」段为参数 JSON 对象）。
        // - OpenAI 兼容协议走原生 function calling：工具经 tools 参数传递、系统提示词由 composeOpenAiSystemContent
        //   单独构造（不含正文调用协议），故首条用户消息不注入 DeepSeek 协议指南，避免正文协议越界污染 OpenAI 上下文。
        // forceSystemReinject：用户点了 /system，必须重新注入一次（独立于锚点逻辑，
        // 否则 ensureDeepSeekAnchor 会把 sessionHistoryLoaded 重新置位，注入被跳过）。
        val isFirstMessage = st.sessionHistoryLoaded != sid || st.forceSystemReinject
        // 工具拓扑脏标记：远程 MCP 服务增删 / 工具集变化后，即使不是首条消息也要重注入，
        // 否则模型看到的工具清单停留在变更前的旧版本（DeepSeek 无原生 tools 参数，
        // 清单只能靠提示词下发）。
        val topologyDirty = st.toolTopologyDirty
        // 工具集按会话取：本会话的预设决定它能看到 / 能调哪些工具（多会话互不干扰）。
        val sessionToolbox = SessionToolboxes.forSession(sid)
        val hasTools = sessionToolbox.all().isNotEmpty()
        val isOpenAI = auth.getBackend() != BackendType.DEEPSEEK_REVERSE
        // 以前只在首条消息注入 system，之后靠服务端记住上下文。问题是：人设 / 记忆 /
        // 提示词任何一处变了，模型那边还是旧的那份 —— 用户看到的就是「改了没反应」。
        // 现在改为**每轮都注入**（DeepSeek 逆向的 prompt 就是全部上下文，附在用户话前即可），
        // 代价是每轮多几千 token，换来的是「改了立刻生效」且不需要用户手动 /system。
        // ── DeepSeek 注入策略：按「内容是否变化」注入，而不是每轮都注入 ──
            //
            // 曾经的写法是 shouldInject = hasTools（每轮必注入），理由是「人设/记忆一改立刻生效」。
            // 实测代价：每轮把 1.7 万字的固定段重发一次并写进服务端会话库，四轮 prompt token
            // 就从 8k 涨到 40k，用户实际只说了几个字——这正是「发出去的是全量」的观感来源。
            //
            // 现在的判据：先算出这次**应该**注入的完整段，再用它的指纹与「上次真正注入过的」比对。
            //  - 首条 / 用户点了 /system / 工具拓扑变更 → 必注入（不受指纹影响）；
            //  - 否则只有指纹变化（人设、记忆、技能、预设、工作区路径任一变化）才注入；
            //  - 指纹相同 → 只发用户这一句，服务端会话里已有的 system 段继续生效。
            // 「改了立刻生效」没丢：任何一处变化都会改指纹，下一条消息自动带上新版本。
            val canInject = hasTools && !isOpenAI
            var finalPrompt = finalPromptBase
            if (canInject) {
                val ovDbg = PresetRuntime.overrideFor(sid)
                val candidate = promptComposer.composeDeepSeek(
                    sessionToolbox, finalPromptBase, workspacePath(sid),
                    ptcRequestContext(sessionToolbox.all(), ptcActive(sid), style = currentPtcStyle(sid)),
                    override = ovDbg,
                    blocks = promptBlockConfig(),
                )
                // 指纹只算「系统段本身」，不含用户原文：否则每句话都会改指纹，等于又变成每轮注入。
                val systemOnly = candidate.removeSuffix(finalPromptBase)
                val hash = sha256Hex(systemOnly)
                val systemChanged = st.lastInjectedSystemHash != hash
                val mustInject = isFirstMessage || topologyDirty || st.forceSystemReinject || systemChanged
                if (mustInject) {
                    LogStore.i(
                        "PRESET",
                        "组包 sid=" + sid + " preset=" + PresetRuntime.presetFor(sid)?.id +
                            " complete=" + ovDbg.complete + " hasOverride=" + (ovDbg.current != null) +
                            " tools=" + sessionToolbox.all().size + " ptc=" + ptcActive(sid),
                    )
                    LogStore.i(
                        "TOOL",
                        "ChatBridge 注入 DeepSeek system/tools, 会话=" + sid +
                            "（首条=" + isFirstMessage + ", 拓扑变更=" + topologyDirty +
                            ", 系统段变更=" + systemChanged + ", 用户原文=" + finalPromptBase.length +
                            " 字, 系统段=" + systemOnly.length + " 字, 注入后=" + candidate.length + " 字）",
                    )
                    st.lastInjectedSystemHash = hash
                    finalPrompt = candidate
                } else {
                    LogStore.d(
                        "TOOL",
                        "ChatBridge 跳过 system 注入（系统段未变化），只发用户原文 " +
                            finalPromptBase.length + " 字, 会话=" + sid,
                    )
                }
            } else {
                if (!hasTools && !isOpenAI) {
                    LogStore.d("TOOL", "ChatBridge 无工具，跳过 system 注入, prompt=${prompt.take(100)}, 会话=$sid")
                }
            }
    
            // 注入后清除拓扑脏标记（无论走哪条分支都清，避免标记永久悬空）。
        st.toolTopologyDirty = false
        // 首次注入后立即标记已加载，防止本会话第二条消息重复注入。
        // ⚠️ 仅限 DeepSeek：该标记在无状态后端（OpenAI / Web 自动化 / LiteRT / MNN）的语义是
        //   「上下文已从磁盘播撒」，只能由 ensureOpenAIContextSeeded / setHistory / Tabs 置位。
        //   若无状态后端也在这里置位，ensure 读盘失败后标记会被顺手补上，
        //   后续发送永远跳过补种 —— 整段历史丢失（即「冷启动后请求不带上下文」）。
        if (isFirstMessage && auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            st.sessionHistoryLoaded = sid
        }
        // /system 的强制注入到此已消费完毕，清掉标记（否则每条消息都会重注入）。
        if (st.forceSystemReinject) st.forceSystemReinject = false

        // ── 待办上下文 ──────────────────────────────────────────────────
        // 两件事分开：
        //   1. 每轮刷新快照（pushMode 决定有没有），供 OpenAI 易失段使用；
        //   2. 快照只在**本次请求**确实要带上时补进 prompt（见下方补注入段），
        //      不再先拼进 finalPromptWithTodo 累计多轮——旧实现每次续聊都再拼一遍，
        //      同一段待办在同一请求里出现 N 次，既费 token 又破坏前缀缓存。
        // 待办注入已移除：快照不再生成，todoMarkdownSnapshot 恒为 null。
        // 待办工具与面板不受影响。
        val pushMode = false
        var todoOpenCount = 0
        if (pushMode) {
            // 这里曾经是 runBlocking：外层 innerSendMessage 本身就是 suspend，
            // runBlocking 会把当前线程整个占住（读文件 + 解析全部待办），
            // 同线程上排队的其它工具/流事件全部延迟。同类坑见 PtcBridge 的线程模型 KDoc。
            val (todoCtx, openCount) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                // 归属 = 本次发送的会话（函数入参 sid），不是拿「前台焦点会话」——
                // 后台会话发消息时前台可能是另一个会话，用 currentSessionId 会把待办
                // 归属到错误的那一条上。
                val owner = sid
                val markdown = TodoStore.toMarkdown(
                    context,
                    excludeDone = true,
                    onlyOwnerSessionId = owner,
                    markSession = true,
                )
                val stats = TodoStore.stats(context, onlyOwnerSessionId = owner)
                markdown to ((stats[com.mcp.TodoStatus.PENDING] ?: 0) + (stats[com.mcp.TodoStatus.IN_PROGRESS] ?: 0))
            }
            todoMarkdownSnapshot = todoCtx.takeIf { it.isNotBlank() && it != "当前没有任何待办任务。" }
            todoOpenCount = openCount
        } else {
            todoMarkdownSnapshot = null
        }

        // 阶段 C：通知已由 AgentResultInbox / AppSubagentBridge 写入 durable inbox
        // （inboxNextStep），在构造请求时由 claimSteeringInto() 先落历史再并入 messages。
        // 这里不再 drain 易失段——同一通知只走一条模型入口，避免“请求有、历史无”和双投。
        // 待办只在**本次确实要带上**时补进 prompt（DeepSeek 路径的 prompt 就是全部上下文，
        // 拼进来等于塞给模型；OpenAI 路径由易失段承载，这里不重复）。
        val backend = auth.getBackend()
        val todoSnapshot = todoMarkdownSnapshot
        // ⚠️ 这里必须用 finalPrompt（注入 system 之后的结果），不是 finalPromptBase（用户原话）。
        // 曾经取错变量：组包日志一切正常、记忆/人设都「取到了」，但发出去的 prompt 只有
        // 用户那一句 —— 模型当然说「我没有记忆」。这类 bug 在日志里看不出异常，只有
        // 「prompt长度」这个数字能露馅，所以发送侧的日志不要省。
        // 团队说明**不注入 DeepSeek 路径**：这个后端一次只推一路流，压根派不出活；
        // 注入一段「你可以派给队友」只会让模型去调根本不存在的工具、白烧 token。
        // 团队开关在这种后端上本来就是被拒绝打开的（见 setTeamMode 的后端判定）。
        val promptForRequest = if (backend == BackendType.DEEPSEEK_REVERSE && todoSnapshot != null) {
            buildString {
                append(finalPrompt)
                append("\n\n<current-todos>\n").append(todoSnapshot).append("\n</current-todos>\n")
                if (todoOpenCount > 0) {
                    append("提示：还有 ").append(todoOpenCount)
                    append(" 个待办步骤未完成。每完成一步立即用 update_todo 标记 done；全部完成后输出最终回复。\n")
                }
            }
        } else finalPrompt

        // 按当前后端构造请求：DeepSeek 逆向协议只发最新 prompt（服务端维护上下文），
        // OpenAI 兼容协议发送完整消息列表（无状态，system + 历史 + 当前用户消息）。
        var requestRefresher: (() -> LLMRequest)? = null
        val request = if (backend != BackendType.DEEPSEEK_REVERSE) {
            val openAIUserContent = historyContentForOpenAI ?: finalPromptBase
            // auto 轮正文不写历史；不登记的话进程重启 seed 会丢掉这条 user，前缀从此断开。
            if (auto && !com.mcp.core.llm.usesTextToolProtocol(backend) &&
                openAIUserContent.isNotBlank()
            ) {
                recordAutoWakePrompt(sid, st, openAIUserContent)
            }
            val (req, refresh) = openAIRequest(
                sid, openAIUserContent, thinking, imageUrls, documentPaths,
            )
            requestRefresher = refresh
            req
        } else {
            // DeepSeek 逆向协议：前置压缩检查（session rotation）
            val summaryPrefix = compactDeepSeekIfNeeded(sid, st)
            val effectiveSid = st.serverSessionId ?: sid
            // 文本协议后端（DeepSeek 逆向）没有可累积的本地对话缓冲，但 inboxNextStep 里的
            // 回执/插话必须被消费：否则 busy 时入队的后台通知永远滞留在队列里（既不进请求、
            // 也不落历史）。这里与 OpenAI 路径同一条处理：先 claimSteeringInto 落成历史消息
            // 并落盘，再把它们的正文拼进本次 prompt（服务端只收这一条最新 prompt）。
            st.steerRound.clear()
            val roundExtras = mutableListOf<com.mcp.llm.ChatMessage>()
            claimSteeringInto(st, sid, roundExtras)
            val promptText = if (summaryPrefix != null)
                deepSeekRotatedPrompt(sid, summaryPrefix, promptForRequest, isFirstMessage)
            else promptForRequest
            val deepSeekPrompt = if (roundExtras.isEmpty()) promptText else buildString {
                append(promptText)
                for (m in roundExtras) {
                    append("\n\n")
                    append(m.content ?: "")
                }
            }
            // 插话确实进了这一份请求 → 补气泡回执（与 OpenAI 提问轮同一语义）。
            if (roundExtras.isNotEmpty()) emitSteerBubbles(sid)
            // 溢出恢复用：从当前 openAIMessages 动态重建 prompt（压缩后内容会变）
            requestRefresher = {
                val summaryText = renderCompactedSummary(st)
                val prompt = if (summaryText.isNotBlank())
                    deepSeekRotatedPrompt(sid, summaryText, promptForRequest, isFirstMessage)
                else promptForRequest
                val promptWithExtras = if (roundExtras.isEmpty()) prompt else buildString {
                    append(prompt)
                    for (m in roundExtras) {
                        append("\n\n")
                        append(m.content ?: "")
                    }
                }
                LLMRequest(
                    listOf(com.mcp.llm.ChatMessage(role = "user", content = promptWithExtras)),
                    null,
                    LLMConfig(
                        sessionId = st.serverSessionId ?: effectiveSid,
                        model = modelFor(effectiveSid),
                        // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                        baseUrlOverride = profileFor(effectiveSid)?.baseUrl,
                        apiKeyOverride = profileFor(effectiveSid)?.apiKey,
                        parentMessageId = st.parentMessageId,
                        thinkingEnabled = thinking,
                        searchEnabled = search,
                        refFileIds = refFileIds?.takeIf { it.isNotEmpty() }
                    )
                )
            }
            LLMRequest(
                listOf(com.mcp.llm.ChatMessage(role = "user", content = deepSeekPrompt)),
                null,
                LLMConfig(
                    sessionId = effectiveSid,
                    model = modelFor(effectiveSid),
                    // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                    baseUrlOverride = profileFor(effectiveSid)?.baseUrl,
                    apiKeyOverride = profileFor(effectiveSid)?.apiKey,
                    parentMessageId = st.parentMessageId,
                    thinkingEnabled = thinking,
                    searchEnabled = search,
                    refFileIds = refFileIds?.takeIf { it.isNotEmpty() }
                )
            )
        }
        // DeepSeek 逆向协议：消息 id 连续递增，每一轮服务端会新建两条消息——用户消息(+1) 与
        // 助手消息(+1)，故"当前正在生成的助手消息"(即要停止的 message_id) = 上一条消息 id(parentMessageId) + 2。
        // 初始无上一条时 parentMessageId 为 null，视作 0 → message_id = 2（首条用户=1、首条助手=2）。
        // 该值在发送时即可由 parentMessageId 确定，无需等待 SSE 的 response_message_id；
        // SSE 若回传不同值（修正）会覆盖它。
        if (backend == BackendType.DEEPSEEK_REVERSE) {
            val prev = st.parentMessageId?.toLongOrNull() ?: 0
            st.streamMessageId = if (prev in 0..UInt.MAX_VALUE.toLong()) (prev + 2).toString() else "2"
        }
        // ── 确认发送：磁盘落盘 → 前端提问气泡 → 起流，三者紧挨着，顺序不可交换 ──
        //
        // 为什么不在前面几十行的「写历史」处顺手落盘：那里离真正发请求还隔着压缩、
        // 请求构造等秒级步骤，中途任何一个失败分支都会让「本地记录 / 界面」多出一条
        // 根本没发出去的提问。放到这里，落盘即发送，发送即落盘。
        //
        // 磁盘写入改为**同步等待**（原来扔给 scope.launch 异步写）：异步写仍在排队时
        // 请求已经发出去了，前端能看到的提问与磁盘上的记录之间就有了时间差 ——
        // 用户下一次打开会话才会发现记录不同步。
        sentUserMsg?.let { um ->
            withContext(NonCancellable) {
                saveMutex.withLock {
                    runCatching {
                        LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, um)
                    }.onFailure { LogStore.w("SEND", "提问落盘失败 session=$sid: ${it.message}") }
                }
            }
            // 提问的本地 id 紧随其后：它是「编辑重发」的锚点，且必须早于助手 message_id
            //（工具卡片占号，前端无法反推）。
            emitLocalUserId(sid, um.id)
            // 机器发起的一轮（后台回执唤醒 / 每日回忆）：前端完全不知情，必须补一个
            // 「开跑了」信号，否则这一轮的正文流完之后按钮仍写着「发送」、侧边栏也不转圈
            //（用户以为没在跑）。
            // 只推状态、不建气泡：唤醒词是运行时注入，不该冒充用户发言。
            //
            // ⚠️ 条件里**不能再要求 queued == null**。后台回执走「排队轮」是常态
            // （会话收尾、inbox 有待投递回执时会进队列），旧条件把这条路径整个排除了：
            // 于是排队轮从头到尾都不发 round_start，界面按钮一直是「发送」，
            // 用户既看不到在跑、也点不到停止 —— 正是这个 bug 的现场。
            //
            // notifyUser（每日回忆）与 auto 的区别：那一轮的提问**是用户按了按钮发起的**，
            // 只是没经过聊天页的输入框。所以它既要像 auto 一样补 round_start，
            // 也要像排队轮一样补提问气泡 —— 少了气泡，用户点完「立即回忆」跳过来，
            // 看到的是模型对着空气自说自话。
            if (auto || notifyUser) {
                // 记一笔：这一行没出现，就说明前端根本没收到「开跑了」信号。
                LogStore.i("AGENT", "推送 round_start（排队轮=" + (queued != null) + "）session=" + sid)
                // autoWake 的载荷别名叫 autoWake：没写进去，页面只能从 auto 反推这一轮是不是机器发起的。
                runCatching {
                    emitStream(sid, "round_start", JSONObject()
                        .put("auto", auto)
                        .put("autoWake", auto)
                        .put("anchorId", lastAnchorFor(sid)))
                }
            }
            // 排队轮（插话 / 排队 / 后台回执）的前端没参与这次发送，才需要补提问气泡；
            // 真人点发送时前端自己已经画过，不能重复推。
            //
            // ⚠️ 机器唤醒的轮次（autoWake）也**必须**补一条：那一轮会落进历史（prompt 非空、auto=false），
            // 缺了它，请求里按「上一条就是用户消息」领回来的回执在页面上找不到归属 ——
            // 用户看到的是「任务回报卡片之后，回复凭空冒出来、按钮还停在停止」。
            // 来源保持空串：这条气泡的内容就是唤醒词本身（页面对空来源按普通气泡渲染，
            // 与其它「排队轮 / 唤醒轮」一致）。标成 runtime_context 会被前端当成不落盘的通知
            // 注入去渲染，反而把这一句真正的提问藏起来。
            if (queued != null || notifyUser || auto) {
                val bubbleSource = if (queued != null && isNoticeSource(queued.source))
                    queued.source.name.lowercase() else ""
                LogStore.i("BUBBLE", "补发提问气泡 session=" + sid + " len=" + um.content.length +
                    " queued=" + (queued != null) + " auto=" + auto + " anchor=" + lastAnchorFor(sid))
                runCatching {
                    emitStream(sid, "user_bubble", JSONObject()
                        .put("content", um.content)
                        .put("anchorId", lastAnchorFor(sid))
                        .put("source", bubbleSource))
                }
            }
        }

        // 服务端前缀缓存写入等待：DeepSeek 逆向同样按内容前缀复用缓存，
        // 不能只在 OpenAI 路径补下界（见 cacheWriteGapMs 的实测说明）。
        // 同一会话首次请求 lastRequestCompletedAt=0，不会平白等待。
        if (backend == BackendType.DEEPSEEK_REVERSE) {
            val wait = cacheWriteGapMs(st)
            if (wait > 0) {
                LogStore.d(
                    "CACHE",
                    "DeepSeek 轮间间隔不足 ${wait}ms，补足到 " +
                        "${dynamicGapMs(st.lastPromptTokens) + st.cacheWriteExtraMs}ms 再发 session=$sid",
                )
                delay(wait)
            }
        }

        streamLLM(
            request,
            emitThinking = true,
            onDone = { ev, epoch -> handleDone(ev, sid, epoch) },
            requestRefresher = requestRefresher,
            sid = sid,
            roundEpoch = roundEpoch,
        )
    }

    /**
     * 前端点击「重新生成」时调用。
     *
     * 与 [sendMessage] 的本质区别：**不重发 prompt**。DeepSeek 服务端维护着一棵消息树，
     * 重新生成走专用端点 `POST /chat/regenerate`，只需给出被重生成的那条助手消息 id
     * （child_message_id），服务端便在其父节点下追加一个兄弟分支。
     *
     * 旧实现用 completion 重发一遍用户 prompt，会在服务端额外插入一条用户消息，
     * 导致「客户端以为是同级分支、服务端却是新一轮对话」的错位——这正是切换分支时
     * 总是显示最后一条回复的根因。
     *
     * @param childMessageId 被重新生成的助手消息 id（前端消息树里该气泡的 id）
     */
    @JavascriptInterface
    fun regenerate(childMessageId: String, thinking: Boolean, search: Boolean) {
        regenerateFor(currentSessionId, childMessageId, thinking, search)
    }

    /** 指定会话重新生成（Web 桌面端按请求 sessionId 调用，不依赖全局 currentSessionId）。 */
    internal fun regenerateFor(sid0: String?, childMessageId: String, thinking: Boolean, search: Boolean) {
        if (sid0.isNullOrEmpty()) return
        // 前端给的是**本地 id**：本地历史按它定位，服务端的 child_message_id 用换算后的服务端 id
        val rawId = toRawId(sid0, childMessageId)
        // JS 桥线程只负责启动（理由同 sendMessage）：请求构造含上下文压缩网络调用，放到 IO 协程执行
        launchSend(sid0) {
            innerRegenerate(sid0, childMessageId, rawId, thinking, search)
        }
    }

    private suspend fun innerRegenerate(
        sid: String?,
        childMessageId: String,
        childServerMessageId: String?,
        thinking: Boolean,
        search: Boolean
    ) {
        if (sid.isNullOrEmpty() || !hasCredentials()) {
            emitFor(sid, "error", JSONObject().put("message", "未登录或未选择会话"))
            return
        }
        val st = stateFor(sid)
        // 发送权先原子取得，再进入耗时的 ensureOpenAIContextSeeded（见 claimSend）。
        if (!claimSend(st)) {
            emitFor(sid, "error", JSONObject().put("message", "上一条消息尚未完成"))
            return
        }
        val roundEpoch = st.roundEpoch
        // OpenAI：重新生成/编辑要在本地历史里找锚点，先确保该实例已载入完整历史（Web 桌面端冷启动场景）
        ensureOpenAIContextSeeded(sid, roundEpoch)
        // 记录思考开关，供工具结果续聊复用
        st.lastThinkingEnabled = thinking
        st.thinkingEnabled = thinking
        val backend = auth.getBackend()
        if (backend == BackendType.DEEPSEEK_REVERSE && childServerMessageId.isNullOrEmpty()) {
            st.isBusy = false   // 释放发送权，否则该会话被永久卡住
            emitFor(sid, "error", JSONObject().put("message", "无法重新生成：该回复缺少服务端消息 id"))
            return
        }
        st.isRegenerating = true
        LogStore.i("SSE", "重新生成: child_message_id=$childMessageId 会话=$sid 后端=$backend")

        var requestRefresher: (() -> LLMRequest)? = null
        val request = if (backend != BackendType.DEEPSEEK_REVERSE) {
            // OpenAI 无服务端状态：以被重新生成的那条助手消息 id 为锚点，把本地线性历史
            // 截断到它之前（等价服务端「在其父节点下开兄弟分支」），再用截断后的历史
            // 整体重建无状态缓冲后原样发一次。
            //
            // 旧实现按 role 从缓冲尾部弹到 user 为止，有两个硬伤：
            //  1. 工具续聊轮的尾部是 tool 消息，弹到 user 时会在中间留下
            //     assistant(tool_calls) 而丢掉它的 tool 结果 —— 未闭合的工具调用
            //     直接触发 OpenAI 400；
            //  2. 完全不碰 st.history，新旧两条回复都留在本地日志里，
            //     切走再切回就会看到两条助手消息叠在同一提问下。
            // 以 id 为锚点还可精确定位「重新生成中间某一条」的场景
            // （按 role 弹永远只能重生成最后一条）。
            // 重新生成 = **开新分支**，不是删旧内容。
            //
            // 旧实现走 truncateHistoryAt：把锚点及其之后从内存和磁盘一起抹掉。那意味着用户
            // 再也切不回上一版回答，刷新即永久丢失 —— 与「保留历史、随时切回」的语义相反。
            // 现在：旧回复原样留在历史里（它和新回复是同一个父下的兄弟），只把「当前分支」
            // 指向新的那条；喂给模型的上下文由 branchChainOf 按 activeLeafId 取一支。
            val branchParent = synchronized(historyLock) {
                com.mcp.core.chat.LocalMessageTree.branchParentOf(st.history, childMessageId)
            }
            if (branchParent == null) {
                LogStore.w("SSE", "重新生成找不到锚点 id=$childMessageId 会话=$sid")
                emitFor(sid, "error", JSONObject().put("message", "无法重新生成：找不到该回复（可能已被上下文压缩合并）"))
                st.isBusy = false
                st.isRegenerating = false
                return
            }
            // 新分支从锚点的父长出来：请求上下文只保留到父为止（旧回复及其下文不进上下文，
            // 但仍留在磁盘上，用户切回旧分支时还能接着聊）。
            val beforeBranch = historySnapshot(st)
            val beforeBranchLeaf = st.activeLeafId   // 撤销分叉意图时要复原到它
            st.activeLeafId = branchParent.takeIf { it.isNotBlank() }
            persistActiveLeaf(sid, st.activeLeafId)   // 选中分支要跨重启保留
            st.branchIntentActive = true          // 标记本轮是分叉意图，失败/空产出被撤销时一起回滚
            st.branchPrevLeafId = beforeBranchLeaf   // 撤销时用它把「当前分支」复原
            // 新回复要挂在「原回复的父」下（与旧回复并列），定稿时用它
            st.branchParentForNext = branchParent.takeIf { it.isNotBlank() }
            // 新回复挂到锚点的父下（服务端分支锚点用服务端 id；本地的父子链由 addToHistory 按锚点取）
            st.parentMessageId = toRawId(sid, branchParent.takeIf { it.isNotBlank() })
            if (st.parentMessageId == null) st.parentMessageId = null
            rememberTruncateRollback(st, sid, beforeBranch, emptySet())
            seedOpenAIMessages(sid, ownerEpoch = roundEpoch, throughId = branchParent)
            val tools = modelTools(sid)
            compactOpenAIIfNeeded(sid, st, extraTokens = estimateToolsTokens(tools))
            val cfg = LLMConfig(
                sessionId = st.serverSessionId ?: sid,
                model = modelFor(sid),
                // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                baseUrlOverride = profileFor(sid)?.baseUrl,
                apiKeyOverride = profileFor(sid)?.apiKey,
                temperature = auth.getOpenAITemperature(),
                maxTokens = auth.getOpenAIMaxTokens(),
                stream = true,
                thinkingEnabled = thinking
            )
            if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
                // 站点会话自身有上下文：重发这条提问原文即可（首轮注入语义见 webAutoSiteRequest）
                val req = webAutoSiteRequest(cfg, sid, st.openAIMessages)
                requestRefresher = { req }
                req
            } else {
                requestRefresher = { LLMRequest(st.openAIMessages.toList(), tools, cfg) }
                LLMRequest(st.openAIMessages.toList(), tools, cfg)
            }
        } else {
            LLMRequest(
                emptyList(),
                null,
                LLMConfig(
                    sessionId = st.serverSessionId ?: sid,
                    model = modelFor(sid),
                    // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                    baseUrlOverride = profileFor(sid)?.baseUrl,
                    apiKeyOverride = profileFor(sid)?.apiKey,
                    parentMessageId = st.parentMessageId,
                    thinkingEnabled = thinking,
                    searchEnabled = search
                )
            )
        }
        // 重新生成的新消息 id 由服务端分配（无法像 sendMessage 那样按 +2 推算），
        // 置空即可：SSE 结束时的 message_id 事件会补上；期间点「停止」仍能靠取消协程断流。
        st.streamMessageId = null
        streamLLM(
            request,
            emitThinking = true,
            onDone = { ev, epoch -> handleDone(ev, sid, epoch) },
            // 服务端按 child_message_id 开兄弟分支：传服务端 id（OpenAI 无服务端状态，换算恒等）
            channel = StreamChannel.Regenerate(childServerMessageId ?: childMessageId),
            requestRefresher = requestRefresher,
            sid = sid,
            roundEpoch = roundEpoch
        )
    }

    /**
     * 前端提交「编辑重发」时调用。
     *
     * 走 `POST /chat/edit_message`：以被编辑的用户消息 id 为锚点，在其父节点下原位
     * 分叉出「新提问 + 新回复」，原提问及其后续对话保留为另一分支。
     *
     * 旧实现只是把新文案填回输入框当普通消息发出，结果接在整段对话的末尾而非原位，
     * 树形因此错位。注意与 [regenerate] 的分工：编辑作用于**用户**卡片、
     * 重新生成作用于**助手**卡片。
     *
     * @param messageId 被编辑的用户消息 id
     * @param prompt    编辑后的新文案
     */
    @JavascriptInterface
    fun editMessage(messageId: String, prompt: String, thinking: Boolean, search: Boolean) {
        editMessageFor(currentSessionId, messageId, prompt, thinking, search)
    }

    /** 指定会话编辑重发（Web 桌面端按请求 sessionId 调用，不依赖全局 currentSessionId）。 */
    internal fun editMessageFor(
        sid0: String?,
        messageId: String,
        prompt: String,
        thinking: Boolean,
        search: Boolean
    ) {
        if (sid0.isNullOrEmpty()) return
        // 前端给的是**本地 id**：本地历史按它定位；服务端的 edit_message 用换算后的服务端 id
        val rawId = toRawId(sid0, messageId)
        // JS 桥线程只负责启动（理由同 sendMessage）：请求构造含上下文压缩网络调用，放到 IO 协程执行
        launchSend(sid0) {
            innerEditMessage(sid0, messageId, rawId, prompt, thinking, search)
        }
    }

    private suspend fun innerEditMessage(
        sid: String?,
        messageId: String,
        serverMessageId: String?,
        prompt: String,
        thinking: Boolean,
        search: Boolean
    ) {
        if (sid.isNullOrEmpty() || !hasCredentials()) {
            emitFor(sid, "error", JSONObject().put("message", "未登录或未选择会话"))
            return
        }
        val st = stateFor(sid)
        // 发送权先原子取得，再进入耗时的 ensureOpenAIContextSeeded（见 claimSend）。
        if (!claimSend(st)) {
            emitFor(sid, "error", JSONObject().put("message", "上一条消息尚未完成"))
            return
        }
        val roundEpoch = st.roundEpoch
        // OpenAI：重新生成/编辑要在本地历史里找锚点，先确保该实例已载入完整历史（Web 桌面端冷启动场景）
        ensureOpenAIContextSeeded(sid, roundEpoch)
        // 记录思考开关，供工具结果续聊复用
        st.lastThinkingEnabled = thinking
        st.thinkingEnabled = thinking
        if (prompt.isBlank()) {
            st.isBusy = false   // 释放发送权，否则该会话被永久卡住
            emitFor(sid, "error", JSONObject().put("message", "消息不能为空"))
            return
        }
        val backend = auth.getBackend()
        if (backend == BackendType.DEEPSEEK_REVERSE && serverMessageId.isNullOrEmpty()) {
            st.isBusy = false   // 释放发送权
            emitFor(sid, "error", JSONObject().put("message", "无法编辑：该消息缺少服务端消息 id"))
            return
        }
        LogStore.i("SSE", "编辑重发: message_id=$messageId 会话=$sid 后端=$backend")

        // 编辑重发 = **开新分支**，不是删旧内容。
        //
        // 旧实现会 truncateHistoryAt：把被编辑提问及其之后从内存和磁盘一起抹掉，
        // 用户再也切不回原对话。现在改为：新提问挂在「被编辑提问的父」下（与它并列），
        // 原提问及其整段后续原样保留在磁盘上；上下文按 activeLeafId 只取选中那一支。
        // DeepSeek 逆向后端本身按消息 id 在服务端分叉，本地同样只追加、不删。
        val beforeBranch = historySnapshot(st)
        val beforeBranchLeaf = st.activeLeafId   // 撤销分叉意图时要复原到它
        // 新提问的父 = 被编辑提问的父（与它并列的另一支）。
        //
        // 找不到锚点时**必须报错中止**：早先这里是 `editParent?.takeIf { ... }`，null 会静默
        // 退化成「追加到末尾」—— 实测把新提问挂到了被编辑提问的**后续回复**下面
        //（U43 < A36，而正确父应是 A33），界面上既看不到分支器、原对话也成了一串挂错父的节点。
        // 与 regenerate 路径保持一致：锚点没了就是没了，说清楚而不是悄悄换个位置写。
        val editParent = synchronized(historyLock) {
            com.mcp.core.chat.LocalMessageTree.branchParentOf(st.history, messageId)
        }
        if (editParent == null) {
            LogStore.w("SSE", "编辑重发找不到锚点 id=$messageId 会话=$sid")
            emitFor(sid, "error", JSONObject().put("message", "无法编辑重发：找不到被编辑的消息（可能已被上下文压缩合并）"))
            st.isBusy = false
            st.isRegenerating = false
            return
        }
        st.activeLeafId = editParent.takeIf { it.isNotBlank() }
        persistActiveLeaf(sid, st.activeLeafId)   // 选中分支要跨重启保留
        st.branchIntentActive = true             // 标记本轮是分叉意图，失败时一起回滚
        st.branchPrevLeafId = beforeBranchLeaf   // 撤销时用它把「当前分支」复原
        // 追加改后的提问（OpenAI 后端由 addToHistory 分配本地 id，父 = 被编辑提问的父；
        // DeepSeek 的 id 由服务端在 SSE 里回传，本地不分配）。
        // 这一句**统一覆盖**了原先 DeepSeek 分支里的那次 st.history.add —— 同一句 prompt
        // 曾被写两遍，内存历史与落盘日志因此各多出一条重复提问。
        // 关键：把算好的父锚点传下去。不传的话 appendTagged 会接在历史末条之后，
        // 新提问就挂到被编辑提问的**后续回复**下面（实测 U43 < A36），分支器出不来。
        val editedUserMsg = addToHistory(st, ChatMessage(isUser = true, content = prompt), editParent)
        // 登记回滚点：本轮失败时把新加的这一支摘掉（旧分支本来就还在，不需要恢复）。
        rememberTruncateRollback(st, sid, beforeBranch, emptySet())
        // 与 [innerSendMessage] 同理：改后提问的本地 id 立刻下发。
        // 它不能等本轮助手 message_id —— 那条 id 是**助手**的，且本地计数器被工具卡片占号，
        // 靠 assignMessageIds 反推会落到工具卡片上（原提问留在上下文里，编辑不生效）。
        emitLocalUserId(sid, editedUserMsg.id)
        // 注意：这里**不**为新提问单独回传 message_id（该事件的语义是「助手消息锚点」），
        // 改后提问的 id 走上面的 `user_id` 事件独立下发。

        var requestRefresher: (() -> LLMRequest)? = null
        val request = if (backend != BackendType.DEEPSEEK_REVERSE) {
            // 编辑后只取到新提问，避免旧摘要或旧回答进入新分支。
            seedOpenAIMessages(sid, ownerEpoch = roundEpoch, throughId = editedUserMsg.id)
            val tools = modelTools(sid)
            compactOpenAIIfNeeded(sid, st, extraTokens = estimateToolsTokens(tools))
            val cfg = LLMConfig(
                sessionId = st.serverSessionId ?: sid,
                model = modelFor(sid),
                // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                baseUrlOverride = profileFor(sid)?.baseUrl,
                apiKeyOverride = profileFor(sid)?.apiKey,
                temperature = auth.getOpenAITemperature(),
                maxTokens = auth.getOpenAIMaxTokens(),
                stream = true,
                thinkingEnabled = thinking
            )
            if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
                // 站点会话自身有上下文：重发这条提问原文即可（首轮注入语义见 webAutoSiteRequest）
                val req = webAutoSiteRequest(cfg, sid, st.openAIMessages)
                requestRefresher = { req }
                req
            } else {
                requestRefresher = { LLMRequest(st.openAIMessages.toList(), tools, cfg) }
                LLMRequest(st.openAIMessages.toList(), tools, cfg)
            }
        } else {
            LLMRequest(
                listOf(com.mcp.llm.ChatMessage(role = "user", content = prompt)),
                null,
                LLMConfig(
                    sessionId = st.serverSessionId ?: sid,
                    model = modelFor(sid),
                    // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                    baseUrlOverride = profileFor(sid)?.baseUrl,
                    apiKeyOverride = profileFor(sid)?.apiKey,
                    parentMessageId = st.parentMessageId,
                    thinkingEnabled = thinking,
                    searchEnabled = search
                )
            )
        }
        // 新消息 id 由服务端分配，等 SSE 的 message_id 事件回填
        st.streamMessageId = null
        streamLLM(
            request,
            emitThinking = true,
            onDone = { ev, epoch -> handleDone(ev, sid, epoch) },
            // 服务端按被编辑消息 id 原位分叉：传服务端 id（OpenAI 无服务端状态，换算恒等）
            channel = StreamChannel.Edit(serverMessageId ?: messageId),
            requestRefresher = requestRefresher,
            sid = sid,
            roundEpoch = roundEpoch
        )
    }

    /**
     * 停止正在进行的流式生成（前端「停止」按钮调用）。
     * 转调 [stopStream]，作用于当前前台会话。
     */
    @JavascriptInterface
    fun stopGeneration() {
        // 前端点击的**第一现场**：先记一笔再转调。若日志里连这一行都没有，说明点击没到原生
        //（页面卡死 / 桥没注入 / 按钮被别的元素盖住），问题不在停止逻辑本身。
        LogStore.i(
            "STOP",
            "⓪ 前端点击停止（JS 桥） sid=${currentSessionId ?: "（空）"} " +
                "busy=${isSessionBusy(currentSessionId ?: "")}",
        )
        stopGenerationFor(currentSessionId)
    }

    /** 指定会话停止生成（Web 桌面端按请求 sessionId 调用；后台会话也能停）。 */
    internal fun stopGenerationFor(sid: String?) {
        if (sid == null) {
            LogStore.w("STOP", "stopGeneration 无当前会话，忽略")
            return
        }
        LogStore.i("STOP", "⓪-2 转调 stopStream sid=$sid")
        stopStream(sid)
    }

    /**
     * 停止指定会话的流式生成（跨会话后台流停止入口）。
     * 1) 先快照已送达前缀到 SessionState，再取消该会话的 SSE 收集协程（断开 HTTP 流）；
     *    协程 catch 中检测到 [SessionState.isStopping] 会调 [finalizeStoppedPrefix] 定稿前缀并发 "stopped" 事件。
     * 2) best-effort 通知服务端停止（POST /chat/stop_stream，message_id 取当前正在生成的消息 id）；
     *    DeepSeek 逆向协议支持，OpenAI 兼容协议为空实现。
     */
    /** Web 自动化远程停止的等待上限：等采集循环点站点停止按钮并自然收尾的最长时间。 */
    private val REMOTE_STOP_WAIT_MS = 15_000L

    /**
     * 普通流（OpenAI 兼容 / DeepSeek 逆向）停止后的**收尾宽限期**。
     *
     * 起流协程跑在 NonCancellable 里，停止靠 isStopping 标记协作收尾。它自查的点在
     * 「发请求前 / 重试循环 / collect 收尾」，正常情况几十毫秒内就会发 stopped。
     * 但若它正卡在不响应取消的同步段（历史重播 / 压缩估算），就可能迟迟不回头 ——
     * 这条宽限期到点后由 stopStream 自己兜底发 stopped 并复位，保证用户点了停止一定有响应。
     * 取值要大于「正常收尾耗时」、又必须小于前端 2.5s 看门狗，否则兜底永远轮不到。
     */
    private val STREAM_STOP_GRACE_MS = 1_200L

    /** 首次消息的 AI 标题请求等待上限：超时即跳过标题，继续发主请求（不拖慢主流程）。 */
    private val AUTO_TITLE_TIMEOUT_MS = 8_000L

    /**
     * 清空会话的「待执行工具」台账，并取消其 deferred。
     *
     * 用户点停止时必须调用。否则下一轮 handleDone 会看到残留的 pendingToolJobs，
     * await 陈旧 deferred 并用旧工具结果续聊——表现为「停止后工具结果回不来、
     * 会话却继续、还要等上一个工具排队」。
     *
     * 先 cancel deferred（唤醒挂起的 await，让它抛 CancellationException），
     * 再清空映射。顺序反了会让 await 方短暂看到空引用。
     */
    /**
     * 清空「本轮待执行工具」台账并取消相关协程。
     *
     * @param sid 归属会话：仅用于清空 ask_user 待回答台账后通知会话列表重绘（见 onAwaitUserInputChange）。
     */
    private fun clearPendingTools(st: SessionState, sid: String? = null) {
        // 收集本轮尚未执行完成的工具（deferred 仍挂起、未 complete），供停止收尾时回填「已停止」结果。
        // 必须在 cancel 之前快照：cancel 会立刻把 deferred 置为 completed(cancelled)，之后无法区分。
        val unfinished = st.pendingToolJobs
            .filterValues { !it.isCompleted }
            .mapNotNull { (key, _) ->
                // key 可能是 internalKey（同轮重复 id 时为 "id#dupN"），而 pendingToolMeta
                // 按原始 id 存；alias 命中时取原始 id，取不到再退回 key 本身。
                val rawId = st.toolCallAlias[key] ?: key
                st.pendingToolMeta[rawId]?.let { rawId to (it.name to it.arguments) }
            }
            .toMutableList()
        st.stoppedUnfinishedTools = unfinished
        val jobs = st.pendingToolJobs.values.toList()
        st.pendingToolMeta.clear()
        st.pendingToolReasoning = ""
        st.pendingToolJobs.clear()
        st.rejectedToolResults.clear()
        st.rejectedToolCalls.clear()
        st.toolCallAlias.clear()
        jobs.forEach { runCatching { it.cancel() } }
        // 取消本会话仍在跑的工具协程：上面只取消了「结果 deferred」，工具本体（run_code / http_request /
        // 等）仍跑在独立协程里。不显式取消，用户停止后工具会继续执行到结束。run_code 还会被
        // PtcCancellation 在检查点中断，root 类由 RunRootProcessRegistry 强杀，这里兜底其余协程。
        st.activeToolJobs.forEach { runCatching { it.cancel() } }
        st.activeToolJobs.clear()
        // ask_user 的待回答台账也要清：它的 deferred 不在 pendingToolJobs 里（见 handlePtcAskUser
        // 的注释），不清就会在停止后残留成「永远等用户输入」——会话列表里的动画会一直
        // 是黄色，且下一轮新提问的判断也建立在脏状态上。取消会让各条等待链按
        // CancellationException / ToolCallException 收敛（等同于用户回答了「取消」）。
        // ConcurrentHashMap 的 values 是弱一致视图，边遍历边 clear 不会抛 CME；
        // 先取快照再逐条 cancel，避免 clear 之后还在遍历取消。
        val pendingSnapshot = st.pendingUserInput.values.toList()
        val hadPendingInput = pendingSnapshot.isNotEmpty()
        st.pendingUserInput.clear()
        pendingSnapshot.forEach { runCatching { it.cancel() } }
        if (hadPendingInput && sid != null) onAwaitUserInputChange?.invoke(sid)
        // root 授权挂起同理：它也不在 pendingToolJobs 里，不清就会在停止后残留成
        // 「永远在等用户点允许」——会话列表一直是黄色，且用户不知道发生了什么。
        if (rootConfirmGate.cancelFor(sid) > 0 && sid != null) onAwaitUserInputChange?.invoke(sid)
    }

    /**
     * 停止收尾：给被中断、尚未完成的工具回填一条「已停止（用户中断）」结果，让前端气泡里
     * 的工具卡片从「执行中…」变为有明确终止态。必须在发 `stopped` 事件之前调用——
     * 前端收到 stopped 后 currentAi 会被清空，再发 tool_call 回填就找不到卡片了。
     * emit 需在主线程（WebView 投递），用 withContext(Dispatchers.Main) 保证。
     */
    private suspend fun emitStoppedToolResults(st: SessionState, sid: String?) {
        val tools = st.stoppedUnfinishedTools
        LogStore.i("STOP", "收尾-1 回填被中断工具 sid=$sid count=${tools.size}")
        if (tools.isEmpty()) return
        // 必须 NonCancellable：本方法在「用户停止」路径被调用，此时协程已被 cancel；
        // 裸 withContext(Dispatchers.Main) 会立刻抛 CancellationException，
        // 导致工具卡片永远停在「执行中…」，且后续的 finalizeStoppedPrefix / stopped 事件
        // 一并被跳过——这正是「停止后工具无结果、按钮不反转」的根因。
        withContext(NonCancellable + Dispatchers.Main) {
            for ((id, meta) in tools) {
                runCatching {
                    emitStream(sid, "tool_call", JSONObject().apply {
                        put("id", id)
                        put("name", meta.first)
                        put("arguments", meta.second)
                        put("result", "已停止（用户中断）")
                        put("error", true)
                    })
                }
            }
        }
        LogStore.i("STOP", "已回填 ${tools.size} 个被中断工具的「已停止」结果到前端")
    }

    /**
     * 停止「发送准备阶段」：附件转码 / 图片上传 / 压缩摘要 / 构造请求这段里**还没有 streamJob**，
     * StreamTaskManager 也没登记，只看 streamJob 等于什么也没停。
     *
     * 不停它的后果正是用户报的形态：整条准备流水线跑完、把请求照发出去，
     * isBusy 一直占着 —— 用户紧接着再发就被「上一条消息尚未完成」挡回。
     *
     * @return true 表示「本轮已无可取消的在途协程、发送权已就地释放」，调用方应直接返回。
     */
    private fun stopPrepareStage(st: SessionState, sid: String, stopT0: Long = System.currentTimeMillis()): Boolean {
        val sendJob = st.sendJob
        LogStore.i(
            "STOP",
            "②-1 准备阶段检查 t=${System.currentTimeMillis() - stopT0}ms sendJob=${sendJob != null} " +
                "streamJob=${st.streamJob != null} busy=${st.isBusy}",
        )
        if (sendJob != null) {
            LogStore.i("STOP", "取消发送准备阶段协程 sid=$sid t=${System.currentTimeMillis() - stopT0}ms")
            runCatching { sendJob.cancel() }
            // ⚠️ 取消是**异步**的：cancel() 只打标记，协程要跑到下一个挂起点才真正退出。
            // 若在这里 return false 把复位交给 onSendFailed，那段时间 isBusy 仍为 true ——
            // 用户紧接着再发就被「上一条消息尚未完成」挡回（真实现场）。
            // 所以：已经决定不再发请求了，就**立刻**释放发送权。
            // 后续 onSendFailed 会因 owns 判定（sendJob 已清空）而只记日志、不再动状态，
            // 幂等，不会把新一轮的 isBusy 误清。
            st.isBusy = false
            st.isStopping = false
            st.isRegenerating = false
            st.sendJob = null
            StreamTaskManager.complete(sid)
            onStreamActivityChange?.invoke(sid, false)
        }
        // 还有正在跑的流：交给下方正常停止路径处理（那里会 cancel streamJob 并收口）。
        if (st.streamJob != null) return false
        if (sendJob != null) return true
        // 只剩残留标志（没有在途协程可取消）：就地释放发送权，否则会话被永久卡住，
        // 前端按钮已复位却再也发不出去。
        LogStore.w("STOP", "stopStream 无在途协程，就地释放发送权 sid=$sid")
        st.isBusy = false
        st.isStopping = false
        st.isRegenerating = false
        st.streamJob = null
        st.streamMessageId = null
        st.sendJob = null
        StreamTaskManager.complete(sid)
        onStreamActivityChange?.invoke(sid, false)
        return true
    }

    /**
     * 本轮是否已被用户停止（**不可逆**判定）。
     *
     * 与 isStopping 的区别：那个会被 stopStream 的兜底分支清零（为了解锁界面），
     * 清零之后还在跑的幽灵流就以为自己没被停过。这里用单调的 abortSeq 判定，
     * 一旦停过就永远为 true，直到下一次 claimSend 刷新基线。
     */
    private fun roundAborted(st: SessionState): Boolean = st.abortSeq > st.roundAbortBase
    
        /**
         * 按轮次去重地发 stopped：同一轮只允许发一次，返回是否真的发了。
         *
         * 停止有两条收尾路径（兜底 / 流协程自查），加了断连之后两条都可能跑到。
         * 重复的 stopped 会把**下一轮**刚建立的气泡与按钮状态刷掉 —— 那比不发更糟。
         */
        private suspend fun emitStoppedOnce(sid: String, st: SessionState): Boolean {
            val epoch = st.roundEpoch
            synchronized(st) {
                if (st.stoppedEpoch == epoch) return false
                st.stoppedEpoch = epoch
            }
            // 停止的轮次也要有终态流水：上游被断 socket，usage 永远不来，
            // 不在这里补一条，看板就会留一行永远转圈、账本序号却已经跳过它。
            runCatching { flushTokenFlow("stop", sid) }
            withContext(NonCancellable + Dispatchers.Main) {
                runCatching { emitStream(sid, "stopped", JSONObject()) }
            }
            return true
        }

    internal fun stopStream(sid: String) {
        // 停止全链路的时间线起点。用户报的「网页停了原生没停」「停止后按钮不反转」这类问题，
        // 光看结果日志分不清是「没收到点击」「收到了但没东西可取消」「取消了但收尾没跑到」，
        // 所以每一步都带耗时打点（tag=STOP，日志页按 STOP 过滤即可看完整时间线）。
        val stopT0 = System.currentTimeMillis()
        try {
            val st = state(sid)
            if (st == null) {
                LogStore.w("STOP", "stopStream 无会话态，忽略 sid=$sid")
                return
            }
            LogStore.i(
                "STOP",
                "① 收到停止 sid=$sid t=0ms busy=${st.isBusy} stopping=${st.isStopping} " +
                    "regen=${st.isRegenerating} streamJob=${st.streamJob != null} " +
                    "sendJob=${st.sendJob != null} activeTools=${st.activeToolJobs.size} " +
                    "pendingTools=${st.pendingToolJobs.size} epoch=${st.roundEpoch} " +
                    "msgId=${st.streamMessageId}",
            )
            // 放宽守卫：只要还有在途工具（run_code / run_root 等长任务），即使流已进入收尾
            // 把 isBusy 置 false，也必须允许停止——否则用户点「停止」被静默忽略，长任务打不断。
            // sendJob 同理：准备阶段（转码 / 上传 / 压缩）尚未建立 streamJob，靠它兜底。
            // 停止一律先把「作废序号」++ —— 它不可逆，后面所有形式的「还要不要继续」都用它判。
            //
            // 放在守卫之**前**：即使守卫判断「没东西可停」而提前 return，这次点击也已经算一次停止。
            // 真实场景：兜底复位已经把 isBusy 清成 false，用户又点一次停止——
            // 此时守卫会退化成「无活跃流」直接忽略，而幽灵流还在跑。
            st.abortSeq++
            if (!st.isBusy && st.sendJob == null &&
                st.activeToolJobs.isEmpty() && st.pendingToolJobs.isEmpty()
            ) {
                LogStore.w("STOP", "stopStream 无活跃流且无在途工具，忽略 sid=$sid")
                return
            }
            // 目标语义（对齐 dsh 的取消策略）：取消**绝不**自动重启目标轮。
            //  - 被停的这一轮本身就是目标轮 → 目标转 paused，等人决定；
            //  - 与目标无关的一轮被停 → 只撤销 armed，phase 保持 active。
            // 放在准备阶段之前、所有后端分支之前：Web 自动化和「还在准备就停了」都会提前
            // return，挂在后面等于那两条路径上目标仍然 armed，下一轮又自己跑起来。
            // 落盘（pause / disarm 的日志）不放在 JS 桥线程上：停止按钮要立刻响应，
            // 目标状态晚几十毫秒改完不影响本轮已经取消的事实。
            val stoppedGoalRound = GoalDriver.isGoalRoundMessage(null, st.roundUserPrompt)
            LogStore.i(
                "STOP",
                "①-2 目标轮判定 t=${System.currentTimeMillis() - stopT0}ms goalRound=$stoppedGoalRound",
            )
            scope.launch(Dispatchers.IO) {
                runCatching { GoalDriver.onStopped(context, sid, stoppedGoalRound) }
                    .onFailure { LogStore.w("GOAL", "停止后更新目标状态失败 sid=$sid: ${it.message}") }
            }
            val prepareDone = stopPrepareStage(st, sid, stopT0)
            LogStore.i(
                "STOP",
                "② 准备阶段处理完成 t=${System.currentTimeMillis() - stopT0}ms " +
                    "handled=$prepareDone streamJob=${st.streamJob != null}",
            )
            if (prepareDone) return
            // Web 自动化：**先让远程停下，本地才能停**。置位远程停止标记，采集循环（500ms 周期）
            // 发现后点站点停止按钮 → 信号消失 → 做最后一次读取 → 经 Done 自然收尾
            // （handleDone 正常落历史，停止前最后一段内容不丢）。等不到自然收尾再回退取消。
            // 整个过程在 toolScope 里等待，不阻塞 JS 桥线程；期间不置 isStopping——
            // 让流以普通 Done 结束，避免与 finalizeStoppedPrefix 双重落历史。
            if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
                // 注意：走到这里说明要么已有流（sendJob 为 null），要么仍在准备阶段（sendJob 已被取消）。
                // 两种情况都不与下方「等流以 Done 自然收尾」冲突。
                val job = st.streamJob
                // 与普通分支一致：先请求协作式取消，让 run_code 在检查点中断；
                // 并清台账 / 取消工具协程 / 杀 run_root，否则 Web 自动化下「停止」只停流不停工具。
                st.isStopping = true
                if (st.activeToolJobs.isNotEmpty() || st.pendingToolJobs.isNotEmpty()) {
                    com.mcp.ptc.PtcCancellation.request(sid)
                }
                clearPendingTools(st, sid)
                runCatching { com.mcp.ptc.RunRootProcessRegistry.killAllForcibly() }
                toolScope.launch {
                    com.mcp.WebAutomationDriverImpl.requestRemoteStop()
                    val finished = withTimeoutOrNull(REMOTE_STOP_WAIT_MS) {
                        while (job?.isActive == true) delay(200)
                        true
                    }
                    if (finished != true) {
                        LogStore.w("STOP", "远程停止超时，回退取消本地流 sid=$sid")
                        st.stoppedPrefixContent = StreamTaskManager.get(sid)?.lastContent ?: ""
                        st.stoppedPrefixThinking = StreamTaskManager.get(sid)?.lastThinking ?: ""
                        job?.cancel()
                    }
                }
                return
            }
            val token = auth.getToken()
            val msgId = st.streamMessageId
            LogStore.i("STOP", "stopStream: isBusy=true sid=$sid msgId=$msgId job=${st.streamJob != null}")
            st.isStopping = true
            LogStore.i(
                "STOP",
                "③ 进入正常停止路径 t=${System.currentTimeMillis() - stopT0}ms backend=${auth.getBackend()}",
            )
            // 用户主动停止：请求 run_code 的协作式取消（Rhino 指令观察者在检查点抛出并中断死循环/长任务）。
            // 原判断 `PtcAudit.current() == sid` 不可靠：PtcAudit 是全局可变 var，停止动作由 JavaBridge 线程发起，
            // 读到的并非 run_code 执行线程绑定的 sid，导致 request() 从未被调用、纯 busy wait 的 run_code 停不下来。
            // 改为「本会话有在途工具」即请求：pendingToolJobs 在 dispatch 前就登记，故即便 activeToolJobs 尚未登记也能命中。
            if (st.activeToolJobs.isNotEmpty() || st.pendingToolJobs.isNotEmpty()) {
                com.mcp.ptc.PtcCancellation.request(sid)
                LogStore.i("STOP", "请求 run_code 协作式取消: sid=$sid activeToolJobs=${st.activeToolJobs.size} pendingToolJobs=${st.pendingToolJobs.size}")
            }

            // 停止 = 用户要把这一轮停下来。此时**不能**把还没发出去的队列消息自动发出去：
            // 旧实现在收尾末尾调 drainNextTurn，用户点停止后排队消息立刻变成新一轮请求，
            // 观感就是「停止了却还在跑」。这里把「本次停止是否已抢占」记进会话态，
            // 收尾路径据此跳过自动 drain，只把队列留给人自己决定（每条都有「发送 / 删除」按钮）。
            st.suppressAutoDrain = true

            // 停止前把「本轮已经送达模型的插话」落进历史：它们此刻确实在缓冲里、模型也看到了，
            // 但插话按设计不进历史树 —— 一旦用户在这里点停止，本轮就不会再有 assistant 落盘，
            // 那句话于是从会话记录里凭空消失（请求流水里有、会话记录里没有）。
            // 落历史放在取消协程之前、且用同一个 addToHistory：父子链与普通提问完全一致。
            persistSteerRoundToHistory(st, sid)

            // 先快照已送达前缀到 SessionState，再取消协程。否则 finalizeStoppedPrefix 在协程
            // 取消后从 StreamTaskManager 取值会遇到竞态（invokeOnCompletion 可能已把任务移除），
            // 导致前缀定稿静默丢失。快照使定稿来源确定，不依赖 Manager 是否仍持有任务。
            val task = StreamTaskManager.get(sid)
            st.stoppedPrefixContent = task?.lastContent ?: ""
            st.stoppedPrefixThinking = task?.lastThinking ?: ""

            // 优先从 streamJob 取消，如果为空则从 Manager 获取
            LogStore.i(
                "STOP",
                "④ 快照前缀并取消流 t=${System.currentTimeMillis() - stopT0}ms " +
                    "prefixLen=${st.stoppedPrefixContent.length} thinkLen=${st.stoppedPrefixThinking.length} " +
                    "streamJob=${st.streamJob != null} managerTask=${task != null}",
            )
            if (st.streamJob != null) {
                LogStore.i(
                    "STOP",
                    "⑤-0 开始取消流任务 t=${System.currentTimeMillis() - stopT0}ms " +
                        "streamJobActive=${st.streamJob?.isActive}",
                )
                // 第一刀：**直接断 socket**。
                //
                // cancel() 只打标记：起流协程跑在 NonCancellable 里打不断，
                // 而读循环是阻塞的 readLine()，只有断开底层连接才能让它立刻抛
                // SocketException 并走 isStopping 分支收尾。不断连的后果就是
                // 「点了停止，SSE 一行没断，工具照执行、续聊照发」。
                val droppedConns = runCatching {
                    com.mcp.llm.ActiveStreamConnections.disconnectAll(sid)
                }.getOrDefault(0)
                // 计数必须**无条件**打日志：0 条也有诊断价值。
                //
                // 真机 12:25 那次停止：停止生效了（工具被拦、续聊被拦、298ms 收尾），
                // 但没有「已断开」这行 —— 说明登记表里根本没有这条连接：建连时
                // request.config.sessionId 是 null（几个请求构造点漏填），连接被登记进了
                // 空串桶，而这里按 sid 查自然查不到。没有这行日志就查不出这一层。
                LogStore.i(
                    "STOP",
                    "⑤-0a 断开在途连接=$droppedConns 条 sid=$sid " +
                        "（0 说明建连时没登记上：检查请求的 LLMConfig.sessionId 是否漏填）",
                )
                st.streamJob?.cancel()
                LogStore.i(
                    "STOP",
                    "⑤ 已 cancel streamJob t=${System.currentTimeMillis() - stopT0}ms " +
                        "（注意：起流协程现在跑在 NonCancellable 里，cancel 不会打断它；" +
                        "真正的停止靠 isStopping 标记，收尾由流协程自查后执行）",
                )
                // 起流协程改成 NonCancellable 之后，cancel() 不再能打断它 —— 停止完全靠
                // [SessionState.isStopping] 这个协作式标记。但「卡在不响应取消的同步段」这条
                // 老问题必须有人兜底：标记置了却迟迟没人执行收尾，前端就只能等看门狗。
                // 这里起一条**有超时**的兜底协程：等流协程自己收尾（它会发 stopped 并复位），
                // 超时还没结束就由本方法直接补发 stopped + 复位，保证用户点了停止一定有响应。
                val jobRef = st.streamJob
                toolScope.launch {
                    val finished = withTimeoutOrNull(STREAM_STOP_GRACE_MS) {
                        jobRef?.join()
                        true
                    }
                    if (finished == true) {
                        LogStore.i("STOP", "流协程已在宽限期内自行收尾 sid=$sid")
                        return@launch
                    }
                    // 宽限期到仍未收尾：直接兜底，不等它了。
                    LogStore.w(
                        "STOP",
                        "⑤-1 流协程 ${STREAM_STOP_GRACE_MS}ms 内未收尾，直接兜底复位 sid=$sid " +
                            "busy=${st.isBusy} stopping=${st.isStopping}",
                    )
                    withContext(NonCancellable) {
                        runCatching { emitStoppedToolResults(st, sid) }
                        runCatching { finalizeStoppedPrefix(sid) }
                        runCatching {
                            withContext(NonCancellable + Dispatchers.Main) {
                                emitStream(sid, "stopped", JSONObject())
                            }
                        }
                        LogStore.i("STOP", "⑤-2 兜底已发 stopped 事件 sid=$sid")
                        runCatching { emitStoppedPrefixId(sid) }
                    }
                    st.isBusy = false
                    // ⚠️ **不清 isStopping**。
                    //
                    // 旧写法在这里把 isStopping 清 false，为的是「解锁界面」。但那一刻
                    // 幽灵流还在跑（起流协程跑在 NonCancellable 里，断连之前 cancel 打不断它），
                    // 它后面每一处 `if (st.isStopping)` 都会读到 false：工具照执行、Done 照续聊。
                    // 真机日志形态就是「兜底复位后 9 秒又发了两轮请求」。
                    //
                    // 现在停止是不可逆的（abortSeq 只增不减，见 roundAborted）：
                    // 清 isStopping 已经没有意义 —— 幽灵流查 roundAborted 就知道自己被停过；
                    // 而真流走完 isStopping 分支时会把半截正文定稿入库，那是有价值的收尾。
                    st.streamJob = null
                    st.streamMessageId = null
                    StreamTaskManager.complete(sid)
                    onStreamActivityChange?.invoke(sid, false)
                    runCatching { pushBusyState(sid) }
                    LogStore.i("STOP", "⑤-3 兜底复位完成（busy=false）sid=$sid")
                }
            } else if (task != null) {
                LogStore.i("STOP", "从 StreamTaskManager 恢复并取消流任务 session=$sid")
                task.job.cancel()
                StreamTaskManager.complete(sid)
                // 手动 complete 不会走 invokeOnCompletion，这里补一次通知，
                // 否则「停止」后会话列表的生成中动画不会消失（前端 stopped 事件管不到它）。
                onStreamActivityChange?.invoke(sid, false)
            }

            // 关键：清空「待执行工具」台账 + 取消其 deferred。
            // 只取消 streamJob 不够——工具在独立 toolScope 里跑，台账不清的话，
            // 下一轮 handleDone 看到 pendingToolJobs 非空，会 await 陈旧 deferred 并用
            // 旧结果续聊，表现为「停止后工具结果回不来、会话却继续、还要等上一个工具排队」。
            clearPendingTools(st, sid)

            // 强制结束所有活跃的 run_root 宿主侧 su 进程。
            //
            // 上面的 clearPendingTools 只 cancel 了工具结果 deferred，工具本身跑在独立的
            // toolScope.launch 里、那个协程并未被取消；而 PtcCancellation 只在 run_code 内
            // 才置位。两条取消链都到不了 executeRoot 里阻塞的 su 进程——若不显式杀，
            // su/sleep 会在用户停止后继续跑（还拖慢后续 root 调用）。注册表与取消机制解耦，
            // 直调 / 嵌套 / run_code 内调用全覆盖。
            runCatching { com.mcp.ptc.RunRootProcessRegistry.killAllForcibly() }

            // 通知服务端停止（与取消解耦，失败不影响前端收尾）。
            // Web 自动化已在上方走「远程先停」分支（提前 return），不会到达这里。
            if (token != null && !msgId.isNullOrEmpty()) {
                val serverSid = st.serverSessionId ?: sid
                toolScope.launch {
                    runCatching { client().stopStream(token, serverSid, msgId) }
                        .onSuccess {
                            LogStore.i(
                                "STOP",
                                "⑦ 已通知服务端停止 t=${System.currentTimeMillis() - stopT0}ms serverSid=$serverSid msgId=$msgId",
                            )
                        }
                        .onFailure {
                            LogStore.w("STOP", "服务端停止通知失败（不影响本地收尾）: ${it.message}")
                        }
                }
            } else {
                LogStore.i(
                    "STOP",
                    "⑦ 跳过服务端停止通知 t=${System.currentTimeMillis() - stopT0}ms " +
                        "token=${token != null} msgId=$msgId",
                )
            }
            LogStore.i("STOP", "⑥ stopStream 主干完成 t=${System.currentTimeMillis() - stopT0}ms sid=$sid")
        } catch (e: Exception) {
            LogStore.e("STOP", "stopStream 异常: ${e.message ?: e::class.simpleName}")
            state(sid)?.isStopping = false
            runCatching { emitStream(sid, "error", JSONObject().put("message", "停止失败: ${e.message ?: e::class.simpleName}")) }
        }
    }

    /**
     * 停止流式生成时，把已送达用户的前缀内容（StreamTaskManager 累积的 content/thinking）
     * 定稿为一条 AI 消息并追加落盘（对齐 deepseek-harness 的 cancelled-stream-prefix-finalize）。
     * 否则停止后切走再切回，这段用户已看到的半截回复会从历史消失，后续追问也缺上下文。
     * 重新生成的停止覆盖尾部旧回复，其余场景追加一条新消息。
     */
    /**
     * 停止定稿前，把前缀里未完成的工具调用/结果信封（如「这是调用 / run_code / 数据 / {"code": ...」）
     * 截掉，只保留助手真实正文。停止常发生在模型刚吐出信封的途中，此时 StreamTaskManager 累积的
     * lastContent 混有协议文本，直接落盘会让历史里出现一段原始协议串。
     */
    private fun stripToolProtocolTail(content: String): String {
        // 三套协议的「信封起点」都要认。停止常发生在信封刚吐到一半时，
        // 半截 JSON（{"name":"t","argum）括号都不闭合，精确剥离器按平衡括号扫不到它，
        // 只能退回「按起点截断」这条兜底——所以起点标记必须覆盖全部三套，
        // 否则半截 DSML / JSON 会原样落盘成历史里的一段协议串（XML 此前就漏着）。
        // 中文四行协议用独占一行的「这是调用」标签作起点；旧 tool_call: 起点已随行式协议删除。
        // 自定义「工具解析器」模板生效时，模型按模板约定的起点行开头输出调用，同样要认，
        // 否则半截自定义调用段会原样落盘。startMarker 只在模板首行是独占字面标记时返回正则；
        // regex: 模板 / 以占位符开头的模板没有可靠起点，返回 null，此时宁可残留也不误截正文。
        val markers = listOfNotNull(
            Regex("(?m)^这是调用[ \\t]*\\r?$"),
            Regex("tool_result\\s*:"),
            Regex("<\\s*[|｜]{2}\\s*DSML", RegexOption.IGNORE_CASE),
            com.mcp.toolbox.CustomToolParser.startMarker(PresetPromptOverride.customToolParser),
        )
        var cut = Int.MAX_VALUE
        for (re in markers) {
            val m = re.find(content) ?: continue
            if (m.range.first < cut) cut = m.range.first
        }
        // JSON：只有 name 与 arguments 在附近同时出现才认定是调用信封。
        // 不能只认「以 name 开头」——用户让它输出 JSON（如 {"name":"Bob"}）时，
        // 正常回答会被误当协议串截断，那是**永久丢内容**，比留一段半截协议更糟。
        val nameIdx = Regex("\\{\\s*\"name\"\\s*:").find(content)?.range?.first
        if (nameIdx != null) {
            val argIdx = content.indexOf("\"arguments\"", nameIdx)
            if (argIdx >= 0 && argIdx - nameIdx <= 200 && nameIdx < cut) cut = nameIdx
        }
        return if (cut == Int.MAX_VALUE) content else content.substring(0, cut).trimEnd()
    }

    private suspend fun finalizeStoppedPrefix(sid: String) {
        val st = stateFor(sid)
        // 按轮次去重：兜底与流协程自查现在**都可能**跑到这里（兜底不再清 isStopping），
        // 不去重就会把同一条半截回复追加两遍，界面上一个回答裂成两个气泡。
        synchronized(st) {
            if (st.stopFinalizedEpoch == st.roundEpoch) {
                LogStore.i("STOP", "收尾-2 跳过重复定稿（本轮已定稿）sid=$sid")
                return
            }
            st.stopFinalizedEpoch = st.roundEpoch
        }
        // 停止是**用户主动**的：半截前缀就是最终结果，截断不回滚（回滚等于把用户刚看到的
        // 内容也抹掉）。无论本次是否真有前缀可落（空回复会提前 return），都要作废回滚点——
        // 否则流收尾的兜底回滚会把这一轮的截断错误地撤销掉。
        clearTruncateRollback(st, sid)
        // 上一轮停止留下的 id 先作废：本轮若没有产物，前端绝不能拿到一个指向旧消息的 id。
        st.stoppedPrefixLocalId = ""
        // 从 SessionState 读取停止前快照的前缀（stopGeneration 在取消协程前落定），
        // 不读 StreamTaskManager——协程取消后其 invokeOnCompletion 可能已把任务移除。
        val rawContent = st.stoppedPrefixContent
        // 停止常发生在模型刚吐出工具调用信封（这是调用 / run_code / 数据 / {...）的途中，
        // 此时 lastContent 里混着**协议文本而非助手正文**。直接落盘会变成历史里一段原始协议串，
        // 回看即见「这是调用 / run_code / 数据 / {"code":」。截到第一个信封标记之前，只保留真正的正文。
        val content = stripToolProtocolTail(rawContent)
        val thinking = st.stoppedPrefixThinking
        // 空前缀（模型还没吐字就被停止）不落助手消息：
        // 落了会在冷启动时渲染成一个空白气泡，比「少一条」更糟。
        // 由此带来的「前端拿不到助手 id」由 resolveAnchorId 的兜底解决
        //（它现在会退到任意带 id 的可见消息，包括 user）。
        if (content.isBlank() && thinking.isBlank()) return
        val msg = ChatMessage(isUser = false, content = content, thinking = thinking)
        val write = synchronized(historyLock) { finalizeAssistantLocked(st, msg, takeBranchParent(st)) }
        val stored = write.stored
        val appended = write.appended
        // 协程已被 cancel（stopGeneration 触发），落盘需在 NonCancellable 域内避免直接抛 CancellationException
        withContext(NonCancellable) {
            saveMutex.withLock {
                if (appended) {
                    LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, stored)
                } else {
                    val snap = synchronized(historyLock) { st.history.toList() }
                    LocalStore.rebuildMessages(context, LocalStore.backendTag(auth.getBackend()), sid, snap)
                }
            }
            // 停止定稿同样要给 id：否则这条半截回复在前端树上没有锚点，无法再被重新生成。
            // ⚠️ 这里**不能**直接 emitLocalMessageId：本方法跑在「停止收尾」协程里，而调用方
            // 紧接着就要发 stopped。message_id 一旦抢在 stopped 之前到达，前端会把它当成
            // **上一轮**的 id 回填（assignMessageIds 里「末尾两条不是 (user, ai)」的分支会去改
            // 上一轮那条回复的气泡）—— 表现为「停止后上一条回复的 id 被顶掉、分支错乱」。
            // 正确顺序是 stopped 先收尾、再补 id（见 emitStoppedPrefixId），所以这里只记下 id。
            st.stoppedPrefixLocalId =
                if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) stored.id else ""
        }
        // ── 定稿之后还必须写回**无状态缓冲** ───────────────────────────────
        //
        // 缓冲是**增量**模型：只有 handleDone 会 append 助手回复。而停止走的不是
        // handleDone，于是这条半截回复只进了历史、没进缓冲。
        //
        // 而 seed 的触发条件是「缓冲为空 / 首条非 system」—— 缓冲非空就不重建，
        // 这个缺口会一直延续到下一次整段重铺为止。
        //
        // 真机现场（2026-12-01，会话 383a0af9「数字接续输出」）：
        //   id=8  答到 64 被停止；
        //   id=10 从 65 接着答到 96，又被停止；
        //   id=12 的思考原文仍然是「上一轮结束在 64（我上一轮从 23 重列到 64）」——
        //   它**看不见 65..96**，于是又从 65 数了一遍。
        // 磁盘历史里三条都在，唯独缓冲里缺中间那条。
        //
        // 追加在缓冲**末尾**（包括尾部易变段之后），与 handleDone 的正常定稿保持同一顺序。
        // 上一轮请求真正发出去的是 [...历史, 本轮提问, 尾部易变段]；把停止的助手回复
        // 放到易变段之前，会让下一轮请求在这一条处与已落盘前缀错位，白白丢掉易变段及其
        // 之后的缓存（旧注释「追加到易变段后会断前缀」方向反了：旧易变段本来就应该
        // 留在历史里作为缓存前缀的一部分，新变化由 rewriteVolatileInPlace 再追加到末尾）。
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE && content.isNotBlank()) {
            val entry = com.mcp.llm.ChatMessage(
                role = "assistant",
                content = content,
                reasoning = thinking.takeIf { it.isNotBlank() },
                localId = stored.id.takeIf { it.isNotEmpty() },
            )
            synchronized(historyLock) {
                val list = st.openAIMessages
                var at = list.size
                while (at > 1 && list[at - 1].role == "system") at--
                // 幂等：同一轮重复定稿已被 stopFinalizedEpoch 挡住，这里再防一次「已有同正文末尾」
                val already = at > 0 && list[at - 1].role == "assistant" && list[at - 1].content == content
                if (!already) {
                    list.add(entry)
                    invalidateTokenAnchor(st)
                    LogStore.i("STOP", "定稿已写回无状态缓冲 session=" + sid + " len=" + content.length)
                }
            }
        }
        // 停止定稿同样是一条「链的新末端」：叶子必须跟着走。
        //
        // handleDone 那条路径已经调了 advanceActiveLeaf；停止这条没有，于是被停止的
        // 回复永远进不了「下次打开会话时取的那条链」（现场 383a0af9：叶子停在 11，
        // 而历史末条是 12）。见 advanceActiveLeaf 的 KDoc。
        advanceActiveLeaf(sid, st)
        LogStore.i(
            "STOP",
            "收尾-2 定稿已送达前缀 session=$sid len=${content.length} thinkLen=${thinking.length} " +
                "appended=$appended id=${st.stoppedPrefixLocalId.ifBlank { "（服务端 id / 无）" }} " +
                "content=${content.take(40)}",
        )
    }

    /**
     * 停止收尾的**最后一步**：把定稿那条半截回复的 id 补给前端。
     *
     * 顺序不能反：必须等 stopped 事件把前端那一轮收尾（busy 复位、currentAi 结算）之后
     * 再发 message_id。抢在 stopped 之前发，前端会按「末尾两条不是 (user, ai)」的分支
     * 把 id 回填到**上一轮**那条回复上（停止后上一条回复的 id 被顶掉、分支错乱）。
     *
     * 没有产物（空前缀）时什么都不发 —— 前端那只气泡保持无 id，靠 resolveAnchorId 兜底。
     */
    private suspend fun emitStoppedPrefixId(sid: String) {
        val st = state(sid) ?: return
        val id = st.stoppedPrefixLocalId
        st.stoppedPrefixLocalId = ""
        LogStore.i("STOP", "收尾-3 补发定稿 id sid=$sid id=${id.ifBlank { "（无产物，不发）" }}")
        if (id.isBlank()) return
        withContext(NonCancellable + Dispatchers.Main) {
            runCatching { emitStream(sid, "message_id", JSONObject().put("id", toLocalId(sid, id))) }
        }
    }

    /**
     * 处理 SSE Done 事件。
     * 如果有待处理的工具调用，等待所有异步工具执行完成后按后端协议续聊：
     *  - DeepSeek 逆向协议：把工具结果拼成一条新 prompt 续聊。
     *  - OpenAI 兼容协议：追加 assistant(tool_calls) + tool 结果消息后续聊。
     */
    private suspend fun handleDone(event: MessageEvent.Done, sid: String?, myEpoch: Long) {
        if (sid == null) return
        val st = stateFor(sid)
        // 轮次归属校验：Done 可能是旧轮（被停止 / 已被新一轮取代）迟到的收尾。
        // 新一轮 claimSend 会重置 roundAbortBase，单靠 roundAborted 已判不出旧轮；
        // 代号不符说明状态、台账、缓冲全归新一轮，绝不能在此收尾/续聊/复位 isBusy。
        if (st.roundEpoch != myEpoch) {
            LogStore.w(
                "STOP",
                "handleDone 时轮次已被取代，丢弃旧轮收尾 session=$sid (发起=$myEpoch 当前=${st.roundEpoch})",
            )
            return
        }
        // 「上一轮请求到此结束」的时间戳：**每个流结束都记**，不是只在一轮彻底收尾时记。
        //
        // 续聊链（continueOpenAI）里每一轮都要拿它算 [cacheWriteGapMs]：
        // 只在「本轮正常收尾」（无工具结果）那条分支记的话，工具链中间那些轮的
        // lastRequestCompletedAt 一直停在上一次彻底收尾（可能几分钟前）→ wait 恒为 0，
        // 下界等于没加。真机 oa-df43cc5a：工具续聊轮之间实测只有 100~500ms
        //（设置项 task_interval_sec=0）；间隔不足 2.5s 的轮次 15%~18% 出现 ≥1k 的额外未命中。
        st.lastRequestCompletedAt = System.currentTimeMillis()
        // 防御：用户已点停止时不再走工具续聊。正常路径下 stopStream 的 clearPendingTools
        // 已清空台账，这里不会命中；但 Done 事件可能在停止信号之前就已入队，补兜底。
        if (roundAborted(st)) {
            LogStore.i("STOP", "handleDone 检测到本轮已作废（停止），跳过工具续聊 session=$sid")
            st.pendingToolJobs.clear()
            st.pendingToolMeta.clear()
            st.pendingToolReasoning = ""
            st.rejectedToolResults.clear()
            st.rejectedToolCalls.clear()
            st.toolCallAlias.clear()
            return
        }
        // 正常工具结果 + 被拒警告合并回传：被拒调用（重复 id 等）虽未执行，但必须将面向 LLM 的
        // 警告附进结果，否则模型收不到反馈、只会不停复读同一 id。正常结果在前、警告在后，保持调用顺序。
        val rejected = st.rejectedToolResults.toList()
        val results = buildList {
            val merged = LinkedHashMap<String, String>()
            fun addResult(id: String, result: String) {
                val old = merged[id]
                merged[id] = if (old == null) result else old + "\n\n" + result
            }
            if (st.pendingToolJobs.isNotEmpty()) {
                // 等待所有异步工具执行完成（挂起但不阻塞 SSE 消费——Done 是最后一个事件，无需继续消费）。
                // pendingToolJobs 是 LinkedHashMap，遍历顺序即本轮 tool_calls 顺序；用 List<Pair> 承载
                // 而非 Map，让「结果顺序 == 调用顺序」由类型保证，避免下游误传无序 Map 导致并行归属错乱。
                st.pendingToolJobs.forEach { (k, job) ->
                    addResult(st.toolCallAlias[k] ?: k, job.await())
                }
            }
            // 同一 id 的正常结果与重复警告合并：被拒调用没有 job，单独作为结果送回；
            // 去重关闭时同一 id 已执行过，警告必须贴在那条 tool 结果后而不是另起一条。
            rejected.forEach { (id, result) -> addResult(id, result) }
            addAll(merged.map { it.key to it.value })
        }
        // ── 主会话**不设**续聊轮数上限（有意为之，别再加回来）──
        //
        // 「Agent 运行参数」里的 agent_max_rounds / agent_timeout_sec 只约束**子 Agent**
        // 编排（AgentOrchestrator 的 while(rounds < maxRounds) 与空闲超时）。主会话的工具
        // 续聊是无限轮：主 Agent 的长任务（批量改文件、逐项排查、多步构建）本就该跑到底，
        // 卡轮数只会把它半途截断，且用户几乎无法预判该填多大。
        // 主会话真正的刹车是用户点「停止」（st.isStopping）与上游请求失败，不靠计数。
        //
        // st.toolRoundsUsed 仍然自增，但只用于日志观测，不参与任何判定。
        val limitNotice: String? = null
        // 「任务执行间隔」仍读同一份 Agent 运行参数（主会话与子 Agent 共用节奏设置）。
        val runLimits = agentRunLimits()
        if (results.isNotEmpty()) {
            // await 工具结果期间可能已换代（用户停止后又发了新一轮）：
            // 此刻台账/缓冲/isBusy 全归新一轮，绝不能清台账、复位状态或发起续聊。
            if (st.roundEpoch != myEpoch) {
                LogStore.i(
                    "STOP",
                    "handleDone 续聊前轮次已被取代，丢弃 ${results.size} 个工具结果且不碰新一轮状态 session=$sid " +
                        "(发起=$myEpoch 当前=${st.roundEpoch})",
                )
                return
            }
            // 本轮确实要发起一次续聊，计入轮数（首轮=0，与子 Agent while(rounds<maxRounds) 同义）。
            st.toolRoundsUsed++
            st.pendingToolJobs.clear()
            st.rejectedToolResults.clear()
            st.toolCallAlias.clear()
            LogStore.i("TOOL", "ChatBridge Done: ${results.size} 个工具结果回传（含 ${rejected.size} 条被拒警告），按后端续聊")
            // 关键：await 期间用户可能刚好点了停止——开头的 isStopping 检查已经越过，
            // 而 results 是 await 后构建的局部快照，clearPendingTools 清台账对它无效。
            // 若不在发请求前最后再查一次，就会出现「工具执行完毕准备续聊时点停止，请求仍然发出去」。
            if (roundAborted(st)) {
                LogStore.i("STOP", "handleDone 续聊前检测到本轮已作废（停止），丢弃 ${results.size} 个工具结果，不发起续聊 session=$sid")
                st.pendingToolMeta.clear()
                st.rejectedToolCalls.clear()
                st.pendingToolReasoning = ""
                st.isStopping = false
                st.isBusy = false
                st.isRegenerating = false
                st.streamJob = null
                st.streamMessageId = null
                // 续聊没发出去 → 本轮缓冲里的插话没有送达，快照必须作废：
                // 留着它，下一轮会把它当成「已经发过的发言」再补一次气泡；清掉才是真相。
                st.steerRound.clear()
                // 丢弃了工具结果就没人再续聊 → 会话已空闲，把延后的后台通知放出去。
                return
            }
            // 不设 isBusy=false，续聊方法会立即设为 true，避免窗口期
            // 三路续聊统一带上「任务执行间隔」：所有后端都遵守同一份 Agent 运行参数。
            // 文本协议后端（DeepSeek 逆向 / Web 自动化）**额外**叠加 [0, 3s] 随机抖动：
            // 判据复用 usesTextToolProtocol（与「协议风格」显隐、工具结果封装同一口径），
            // 设 5s 即落在 5~8s，避免固定节奏被上游识别；OpenAI 兼容 / 本地模型仍是固定间隔。
            val backend = auth.getBackend()
            val jitterEnabled = com.mcp.core.llm.usesTextToolProtocol(backend)
            val taskIntervalMs = AgentRunLimits.continuationDelayMs(
                taskIntervalMs = runLimits.taskIntervalMs,
                jitterEnabled = jitterEnabled,
                randomMs = kotlin.random.Random.Default.nextLong(AgentRunLimits.JITTER_MAX_MS + 1),
            )
            LogStore.i(
                "TOOL",
                "续聊间隔: 基础=${runLimits.taskIntervalMs}ms 实际=${taskIntervalMs}ms " +
                    "抖动=${taskIntervalMs - runLimits.taskIntervalMs}ms backend=$backend session=$sid",
            )
            if (backend == BackendType.DEEPSEEK_REVERSE) {
                sendToolResultBatch(sid, results, taskIntervalMs, myEpoch)
            } else if (backend == BackendType.WEB_AUTOMATION) {
                continueWebAutomation(sid, results, taskIntervalMs, myEpoch)
            } else {
                continueOpenAI(sid, results, taskIntervalMs, myEpoch)
            }
        } else {
            // 若收尾前轮次已被取代（旧轮 Done 晚到 / 中途换代）：正文与状态归新一轮，本轮不得再落盘。
            if (st.roundEpoch != myEpoch) {
                LogStore.i(
                    "STOP",
                    "handleDone 收尾前轮次已被取代，跳过正文定稿 session=$sid (发起=$myEpoch 当前=${st.roundEpoch})",
                )
                return
            }
            // 被「Agent 运行参数」闸门拦下（results 非空但已达轮数/超时上限）：
            // 不再续聊，把上限提示并入本轮助手正文前端展示，并清掉未回传的工具台账，
            // 避免下一轮误用残留的 pendingToolMeta / pendingToolReasoning。
            if (results.isNotEmpty()) {
                // 与正常续聊分支对称：清干净本轮所有工具台账，避免残留污染下一轮
                // （results 已从 pendingToolJobs / rejectedToolResults 快照构建，此处仅清引用）。
                st.pendingToolJobs.clear()
                st.pendingToolMeta.clear()
                st.pendingToolReasoning = ""
                st.rejectedToolResults.clear()
                st.rejectedToolCalls.clear()
                st.toolCallAlias.clear()
                LogStore.i("TOOL", "本轮工具续聊结束（主会话不设轮数上限）session=$sid roundsUsed=${st.toolRoundsUsed}")
            }
            // 助手正文的「非法协议残渣」清洗 —— 在**所有消费点之前**做一次。
            //
            // 病征：工具调用的闭合标签漏进了正文（模型或上游的偶发错乱）。
            // 它不是本仓库任何协议的一部分；若不清洗，会同时污染三处：
            //   1. st.openAIMessages（OpenAI 后端的对话缓冲）→ 下一轮直接发给模型；
            //   2. doneContent（前端展示）→ 用户看到莫名其妙的标签；
            //   3. newMsg（历史落盘）→ 永久留在会话里。
            //
            // 判据刻意**极窄**：只认那个标签本身，不碰工具结果信封与定界符 ——
            // 后者在讨论协议时是正常内容（本项目大量文档/回复都在讨论这些字面量），
            // 宽判据必然误伤。
            val protoCleaned = event.content
                .replace("<" + "/parameter>", "")
                .replace("<" + "parameter>", "")
            if (protoCleaned != event.content) {
                LogStore.w("PROTO", "助手正文含非法闭合标签，已剥离")
            }
            // 本轮提问时带上的插话：已经在**这一轮的请求**里送达模型了，气泡在这里补（回执），
            // 同时作废快照 —— 它已经完成使命，不能留到下一轮再交付一次。
            // 旧版把气泡发在「塞进请求之前」，且快照从不清理，于是同一句话会既当回执又当新提问。
            if (st.steerRound.isNotEmpty()) {
                emitSteerBubbles(sid)
                st.steerRound.clear()
            }
            val doneContent = protoCleaned.trim().let { c ->
                c.replace(Regex("^```[a-zA-Z]*\n?"), "").replace(Regex("\n?```$"), "").trim()
            }
            // IO 线程：更新历史 + 落盘（append-only 事件日志）
            //
            // 顺序很关键：必须先落历史、再（OpenAI 后端）合成 message_id、最后才发 done。
            // 前端的 done 处理器会执行 `pendingRegen = null; pendingEditIds = null; currentAi = null`，
            // 一旦 done 先到，本轮的 message_id 就赶不上 assignMessageIds 的
            // 「重新生成 / 编辑重发」分支，新回复会被当成普通消息挂到 lastId 下——
            // 表现就是「重新生成出来的回复变成了原回复的子节点」。
            // DeepSeek 后端天然满足这个顺序（服务端在流中途就下发 message_id）。
            // 落盘前再确认轮次仍归本轮（期间可能被停止并开了新一轮）：归新一轮则什么都不写。
            if (st.roundEpoch != myEpoch) {
                LogStore.i(
                    "STOP",
                    "handleDone 落盘前轮次已被取代，跳过正文定稿 session=$sid (发起=$myEpoch 当前=${st.roundEpoch})",
                )
                return
            }
            if (event.content.isNotEmpty() || event.thinking.isNotEmpty()) {
                val newMsg = ChatMessage(isUser = false, content = protoCleaned, thinking = event.thinking)
                // 普通回复 → 追加一条事件；重新生成（覆盖尾部）→ 历史被改写，需全量重建。
                //
                // 覆盖旧回复**只对 DeepSeek 逆向开放**（服务端保留旧分支，本地线性日志只留最新一版）。
                // OpenAI 兼容后端的「重新生成」已在 innerRegenerate 里把历史截断到锚点之前，
                // 必须一律追加：旧实现的覆盖判定只看了「末条是非 user 消息」，
                // 而 PTC 工具轮截断后末条正是**工具卡片**——于是新回复把它顶掉、复用它的 id，
                // 还把这份缺了工具记录的残缺历史整盘写回磁盘。
                val write = synchronized(historyLock) { finalizeAssistantLocked(st, newMsg, takeBranchParent(st)) }
                val stored = write.stored
                // 使用刚分配的本地 id，压缩后能精确定位保留的回复，正文相同也不混淆。
                if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE && event.content.isNotEmpty()) {
                    st.openAIMessages.add(com.mcp.llm.ChatMessage(
                        role = "assistant", content = protoCleaned, reasoning = event.thinking.takeIf { it.isNotBlank() },
                        localId = stored.id.takeIf { it.isNotBlank() },
                    ))
                }
                val appended = write.appended
                saveMutex.withLock {
                    if (appended) {
                        LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, stored)
                    } else {
                        val snap = synchronized(historyLock) { st.history.toList() }
                        LocalStore.rebuildMessages(context, LocalStore.backendTag(auth.getBackend()), sid, snap)
                    }
                }
                // OpenAI 兼容后端：把本地合成的助手消息 id 回传前端，供「重新生成 / 编辑重发」定位
                if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) emitLocalMessageId(sid, stored.id)
                // 本轮定稿 = 这条链有了新末端：把「当前分支叶子」推进到它。
                // 不推进的话叶子会永远停在用户上次切分支那一刻（普通追问不写这个字段），
                // 重新打开会话时按旧叶子取链，末条助手回复整条不进上下文。
                advanceActiveLeaf(sid, st)
                // 本轮定稿 = 截断已生效（重生成/编辑重发不再需要回滚）
                clearTruncateRollback(st, sid)
            }
            // 尾部落盘可能挂起过 IO：期间若已被停止并换代，done 事件与状态复位会打进新一轮，
            // 直接退出（streamJob / isBusy 已归新一轮管理，不能在此清）。
            if (st.roundEpoch != myEpoch) {
                LogStore.i(
                    "STOP",
                    "handleDone 收尾前轮次已被取代，跳过 done 事件与状态复位 session=$sid " +
                        "(发起=$myEpoch 当前=${st.roundEpoch})",
                )
                return
            }
            // 本轮正常收尾：被领走的插话此刻已经在历史里（claimSteeringInto 落盘先于请求），
            // 快照到此为止，避免下一轮把它当成「待回执」再补一次气泡 / 再写一遍。
            st.steerRound.clear()
            // 使用 NonCancellable 防止协程已取消时 withContext 抛出 CancellationException
            withContext(NonCancellable + Dispatchers.Main) {
                emitStream(sid, "done", JSONObject().apply {
                    put("thinking", event.thinking)
                    // 达上限时把提示拼到本轮正文末尾，让用户知道为何自动续聊停止。
                    put("content", if (limitNotice != null && doneContent.isNotEmpty())
                        "$doneContent\n\n$limitNotice" else (limitNotice ?: doneContent))
                })
            }
            // 本轮到此为止：图是「本轮附件」，窗口关了就必须作废 ——
            // 不会留在箱里等下一轮，也不会以「上一轮的旧图」身份被下一个续聊附上去。
            // 这里留下日志，是为了让「调过 read_image 却没看到图」这件事在日志里可查。
            if (com.mcp.VisionImageInbox.clear(sid)) {
                LogStore.w("VISION", "本轮结束，未附的图已作废（图只随本轮请求发出）session=$sid")
            }
            st.isRegenerating = false
            st.isBusy = false
            st.isStopping = false
            // 记下「上一轮到此结束」：下一轮发请求前据此做最小间隔等待，
            // 让上游把本轮的尾部 tool 结果写完缓存（见 lastRequestCompletedAt 的 KDoc）。
            st.lastRequestCompletedAt = System.currentTimeMillis()
            // 本轮生成彻底结束（无待续聊工具），清理在途流引用
            st.streamJob = null
            st.streamMessageId = null
            // 从全局 Manager 移除
            StreamTaskManager.complete(sid)
            onStreamActivityChange?.invoke(sid, false)
            // 标题已在主请求**发出之前**生成（见 innerSendMessage 首次消息分支），
            // 此处不再触发——原 maybeAutoTitle 已内联到发送路径。
            // 流在后台完成：其页面停在旧快照上，标记脏待回前台重建
            if (sid != currentSessionId) onOffstageStreamEvent?.invoke(sid)
            // 排队（dsh inbox.next-turn）：本轮**彻底结束**（无待续聊工具）后取队首一条开新一轮。
            // 放在最后：此时 isBusy 已释放、done 已发、历史已落盘，新一轮的锚点是干净的。
            // 先 drainNextTurn（用户主动排队的消息优先），再补发后台通知——
            // 两者都会抢发送权，先到先得；用户意图不该被机器回执插队。
            // 用户点过停止：不自动发出排队消息（见 SessionState.suppressAutoDrain），
            // 只清标志、把队列留给用户自己决定。
            if (st.suppressAutoDrain) {
                LogStore.i("STOP", "本轮由停止收尾，跳过自动发出排队消息 session=$sid 队列=${st.inboxNextTurn.size}")
                st.suppressAutoDrain = false
            } else {
                // 目标自动续跑（唯一接入点）：只在正常收尾、队列无目标轮、本轮非目标轮时排一条，
                // 再交给既有 drainNextTurn 消费；用户排队消息天然排在队首，优先于目标轮。
                reserveGoalRound(sid, st)
                drainNextTurn(sid)
                // 还没被领走的**通知类回执**（任务完成 / 子 Agent 结算 / 运行时上下文）：
                // 它们躺在 next-step 队列里等「下一次请求」来领，而这一轮已经结束、
                // 用户也没再提问 —— 没有下一次请求了，于是永远送不到模型手上。
                // 现场表现就是：界面上「任务回报 xx 已完成」的卡片明明在，模型却只字未提。
                //
                // drainNextTurn 不搬通知（它们不该被当成一条用户提问整段发出去），
                // 所以这里改用「唤醒」：让模型开一轮新请求，claimSteeringInto 会在拼请求时
                // 把这条回执带进上下文。回执被领走后队列清空，不会重复唤醒。
                // 唤醒跑到这里就算结束：放行下一次唤醒，否则后续回执永远叫不醒。
                st.autoWakeInFlight.set(false)
                // 回执已经落在历史里（卡片），但模型还没被叫醒处理它：补一次唤醒。
                // 通知到达时会话多半正忙，那一刻的唤醒被有意跳过（不抢当前轮的发送权），
                // 所以必须在这里补 —— 不补，卡片就永远躺在历史里没人接话。
                if (!st.isBusy && st.hasUnhandledNotice) {
                    // 不在这里清标记：真正该清的时刻是「下一轮请求成型」（claimSteeringInto）。
                    // 在此清会让「唤醒失败/被跳过」变成永久丢失。
                    //
                    // durable inbox 里已有通知时，本轮 auto 请求的 claimSteeringInto 会把它
                    // 原样落成 user 消息送进模型。这里再把它拼进唤醒正文，同一段回执会在
                    // 请求里出现两遍（真机日志已见「任务回报」重复）；因此只传空串让唤醒
                    // 只说「去看通知」，并把旁路队列里的对应回执摘掉防止之后错认。
                    val inboxNotice = st.inboxNextStep.firstOrNull { isNoticeSource(it.source) }
                    val pendingBody = runCatching {
                        if (inboxNotice != null) {
                            val key = inboxNotice.sourceOriginId.ifBlank { inboxNotice.sourceSummary }
                            if (key.isNotBlank()) {
                                com.mcp.agent.AgentResultInbox.peek(sid)
                                    .firstOrNull { it.contains(key) }
                                    ?.let { com.mcp.agent.AgentResultInbox.discard(sid, it) }
                            }
                            ""
                        } else {
                            com.mcp.agent.AgentResultInbox.peek(sid).lastOrNull() ?: ""
                        }
                    }.getOrDefault("")
                    LogStore.i(
                        "INBOX",
                        "本轮结束补一次唤醒：有回执待跟进 session=$sid 正文长度=" + pendingBody.length
                    )
                    com.mcp.agent.AgentAutoWake.requestWake(sid, pendingBody)
                }
            }
        }
    }

    /**
     * 消费一条排队消息，作为新一轮发出。
     *
     * 只取**一条**（对齐 dsh `claim('next-turn')` 的语义）：每条排队消息独占一轮，
     * 而不是一次性把整队拼成一条 —— 那样模型会把多个独立请求当成一段连续对话。
     * 剩余的在下一轮结束时由本函数自己继续消费。
     */
    /** 当前会话的续聊锚点（本地 id），供前端把补发的 user 气泡挂到正确父节点。 */
    private fun lastAnchorFor(sid: String): String? {
        val st = sessionStates[sid] ?: return null
        val last = synchronized(historyLock) { st.history.lastOrNull { !it.isUser } }
        return last?.id
    }

    /** 目标轮重排的固定延迟：等本轮 drain 的 drainInFlight 释放，否则新消息立刻发不出去。 */
    private val GOAL_REBASE_DELAY_MS = 80L

    /**
     * 本地斜杠命令白名单（**不产生请求**的那几个）。
     *
     * 加新命令时必须同步三处，缺一处就会表现成「命令被当成提问发给模型」：
     *  1. 这里；
     *  2. 前端 `dispatchLocalCommand`（chat.html / chat_desktop.html 各一份）；
     *  3. 前端命令提示表（`/` 自动补全的那份）。
     *
     * ⚠️ `/skill` 不在这里：它会真的发一条带技能上下文的请求，本来就该排队。
     */
    private val LOCAL_COMMANDS = setOf("/goal", "/compress", "/system")

    /**
     * 预留一条目标续跑轮。
     *
     * 唯一入口：正常收尾（handleDone）与「准入被拒后的重排」都走这里，避免两处各写一份
     * 入队 + 落盘 + 推送，漏一处就会出现「队列里有、磁盘上没有」。
     *
     * @return true = 已入队
     */
    private fun reserveGoalRound(sid: String, st: SessionState): Boolean {
        // 会话已经又忙起来（重复的收尾回调 / 用户抢先发了一轮）：不要在这个缝隙里再排一条，
        // 否则同一会话会出现两条目标轮，轮次预算被双倍消耗。
        if (st.isBusy || st.isStopping) return false
        return GoalDriver.afterSuccessfulRound(
            context, sid,
            st.inboxNextStep.toList() + st.inboxNextTurn.toList(),
        ) { msg ->
            st.inboxNextTurn.add(msg)
            persistInbox(sid)
            pushInbox(sid)
            LogStore.i("GOAL", "目标轮已预留 session=$sid goal=${msg.goalId} round=${msg.goalRound}")
        }
    }

    /**
     * 出队项若是**本地斜杠命令**，就地按命令语义执行并返回 true（调用方据此不再发送）。
     *
     * ## 为什么需要它
     *
     * 前端已把本地命令提到忙判断之前（见 chat.html 的 dispatchLocalCommand），新输入的命令不会再
     * 进队列。但**存量队列**里可能还躺着升级前排进去的命令：它们在队首，每轮 drain 都会取出来，
     * 当成用户提问发给模型 —— 模型收到字面量 "/compress"，只会回一句困惑。
     *
     * ## 为什么按「命令表」而不是正则猜
     *
     * 判定必须是**白名单**：普通用户消息里完全可能出现以 "/" 开头的内容（贴一条路径、
     * 引用一条命令）。只有本函数明确认识的那几个才当命令执行，其余一律照常发送。
     *
     * ## 与前端那份命令表的重复
     *
     * 这是**有意**的两份：前端管「用户刚打的」，native 管「已经躺在队列里的」。
     * 两侧执行的是同一组原生方法（goalCommand / manualCompact / resendSystemPrompt），
     * 所以语义不会漂移；漂移风险只在「哪些算命令」这份名单上，见 [LOCAL_COMMANDS]。
     *
     * @return true = 已作为命令处理（不发请求）
     */
    private fun runDequeuedLocalCommand(sid: String, text: String): Boolean {
        val line = text.trim()
        if (!line.startsWith("/")) return false
        val head = line.substringBefore(' ').lowercase()
        if (head !in LOCAL_COMMANDS) return false
        return try {
            when (head) {
                "/goal" -> {
                    // goalCommand 只认 currentSessionId：把会话对准再调，否则命令会打到别的会话上。
                    // （drain 处理的是 sid，而 currentSessionId 可能是用户在界面上切过去的另一个会话。）
                    val prev = currentSessionId
                    currentSessionId = sid
                    try { goalCommand(line) } finally { currentSessionId = prev }
                    true
                }
                "/compress" -> { manualCompactFor(sid); true }
                "/system" -> {
                    // 同样是 currentSessionId 口径：定向到这条会话。
                    val st = stateFor(sid)
                    st.forceSystemReinject = true
                    st.sessionHistoryLoaded = null
                    LogStore.i("SYSTEM", "队列中的 /system 已按命令执行 sid=$sid")
                    true
                }
                else -> false
            }
        } catch (e: Throwable) {
            // 命令失败也不退回队列：留着它只会在下一轮重复失败、挡住宿主的正常消息。
            LogStore.w("INBOX", "队列中的本地命令执行失败（已丢弃）sid=$sid line=$line: " + (e.message ?: ""))
            true
        }
    }

    private fun drainNextTurn(sid: String) {
        LogStore.i("INBOX", "drain 进入 sid=" + sid + " step=" + (sessionStates[sid]?.inboxNextStep?.size ?: -1) + " turn=" + (sessionStates[sid]?.inboxNextTurn?.size ?: -1) + " busy=" + (sessionStates[sid]?.isBusy ?: false) + " stopping=" + (sessionStates[sid]?.isStopping ?: false))
        val st = sessionStates[sid] ?: return
        if (st.isBusy || st.isStopping) {
            LogStore.i("INBOX", "drain 跳过：busy=${st.isBusy} stopping=${st.isStopping} sid=$sid step=${st.inboxNextStep.size} turn=${st.inboxNextTurn.size}")
            return
        }
        // 本轮已收尾：被领走的插话已经在历史里（落盘先于请求），快照作废。
        st.steerRound.clear()
        // 本轮已无工具可续聊 → 插话队列不会再被 claimSteeringInto 消费。
        // 把「用户写的」插话搬进排队队列，避免「发了插话却永远发不出去」。
        //
        // 后台通知（TASK_NOTICE / AGENT_NOTICE）与运行时上下文**不搬**：它们的内容是
        // 「任务已完成」这类事实，搬进 next-turn 会被当成一条用户提问整段发出去，
        // 还会被补一条 user 气泡。留在 next-step 更准确：下一次真正发请求时由 claim 带走，
        // 而且不会打断用户此刻的对话节奏。
        val userSteps = st.inboxNextStep.filter { !isNoticeSource(it.source) }
        if (userSteps.isNotEmpty()) {
            st.inboxNextStep.removeAll(userSteps)
            st.inboxNextTurn.addAll(0, userSteps)
            persistInbox(sid)
            pushInbox(sid)
        }
        val next = st.inboxNextTurn.firstOrNull() ?: return
        // 用独立的「正在出队」闸挡住重入，而不是提前 claimSend。
        //
        // 出队（removeAt）到 launch 里真正占住发送权之间有一段空窗，那段时间 isBusy 仍是 false。
        // 同一轮的两个收尾分支、或连续两次收尾都会进 drain，于是第二条也被出队并发出 ——
        // 两条请求抢同一份发送权，后到的被拒，屏幕上就凭空冒出「上一条消息尚未完成」（用户什么都没点）。
        //
        // 提前调 claimSend 能挡住这个窗口，但它会置 isBusy 并自增轮次代号，
        // 同一时刻的自动唤醒 / 并发发送会被它误挡 —— 照样报那句「上一条消息尚未完成」。
        // 所以这里只锁「出队」这一小步，发送权仍由 innerSendMessage 自己按原语义去取。
        if (!st.drainInFlight.compareAndSet(false, true)) {
            LogStore.i("INBOX", "drain 已在途，跳过本次 session=$sid")
            return
        }
        st.inboxNextTurn.removeAt(0)
        persistInbox(sid)
        pushInbox(sid)
        //
        // 本地斜杠命令**不能当提问发出**。
        //
        // 它们改的是本端状态（目标 / 上下文 / system 标记），不产生请求。
        // 一旦被当成用户提问交给 innerSendMessage，模型收到的就是字面量 "/goal 修 bug"，
        // 而用户的意图是「设个目标」—— 两件事完全不同。
        //
        // 为什么会在队列里：旧版前端把 `if (busy) 入队` 写在命令分派之前，
        // 生成中打的命令全被排了进来。前端已改成「命令优先」，这条是给**存量队列**兜底的：
        // 升级那一刻队列里可能还躺着几条命令，不放它们出来就会永远卡在队首，
        // 每轮 drain 都取它、都当提问发、都被模型当成胡话。
        //
        // 执行顺序放在出队**之后**：命令如果执行失败也不该回到队首重试 ——
        // 目标是「把它从队列里清掉并按命令语义处理」。
        if (runDequeuedLocalCommand(sid, next.text)) {
            st.drainInFlight.set(false)
            // 命令没有产生新一轮，队列里若还有下一条，继续推进（不递归，交给下一次收尾）。
            LogStore.i("INBOX", "排队项是本地命令，已按命令执行而非发送 session=$sid")
            return
        }
        LogStore.i("INBOX", "排队消息出队开新一轮 session=$sid len=${next.text.length}")
        // 提问的来源登记、提问气泡、磁盘落盘都不在这里做：它们随 queued 交给
        // innerSendMessage，由它在**确认发送的那一刻**统一完成（落盘 → 推气泡 → 起流）。
        // 反序（先推气泡/先落盘，再隔几秒才发）会在中途失败时留下一条根本没发出去的提问。
        scope.launch {
            try {
                innerSendMessage(sid, next.text, st.thinkingEnabled, false, queued = next)
            } catch (e: Throwable) {
                // 已知的「并发重建」类失败（列表被别的线程抽空后按下标访问）不是内容问题：
                // 历史那边用 safeReplace 兜住，消息本身完全没发出去，重试一次就能成功。
                // 只重试一次：再失败就按原样退回队列，避免在异常路径上自激成死循环。
                val retried = if (isConcurrentRebuildFailure(e)) {
                    LogStore.w("INBOX", "出队发送遇到并发重建，重试一次 session=$sid: ${e.message}")
                    runCatching { innerSendMessage(sid, next.text, st.thinkingEnabled, false, queued = next) }.isSuccess
                } else false
                if (retried) {
                    // 重试成功：消息已经发出，不要再退回队列（否则会发两遍）。
                    st.drainInFlight.set(false)
                    return@launch
                }
                // 发不出去就退回队首，别让它消失：这是机器自己排的队，用户没义务重打一遍。
                runCatching {
                    st.inboxNextTurn.add(0, next)
                    persistInbox(sid)
                    pushInbox(sid)
                }
                LogStore.w(
                    "INBOX",
                    "排队消息发送失败，已退回队列 session=$sid: " + describeSendFailure(e) +
                        if (isConcurrentRebuildFailure(e)) "（已重试一次，仍失败）" else ""
                )
            } finally {
                // 闸只覆盖「出队 → 发送流程走完」，之后由 isBusy 接管互斥。
                st.drainInFlight.set(false)
            }
        }
    }

    /**
     * 是否是「共享列表被并发重建后按下标访问」这类失败。
     *
     * 典型消息：`length=0; index=1`（CopyOnWriteArrayList 被 clear() 后仍按下标取值）。
     * 这类异常与消息内容无关 —— 消息根本没发出去，重试一次即可；
     * 和「参数非法 / 认证失败」这类必须原样退回的失败要区分开。
     */
    private fun isConcurrentRebuildFailure(e: Throwable): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 8) {
            val msg = cur.message.orEmpty()
            if (cur is ArrayIndexOutOfBoundsException || cur is IndexOutOfBoundsException ||
                cur is java.util.ConcurrentModificationException ||
                msg.contains("length=0; index=")
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * 拼出「用户能看懂 + 日志能定位」的发送失败描述。
     *
     * 之前日志只有 `${e.message}`，`length=0; index=1` 这种对用户毫无意义 ——
     * 既看不出是哪类问题，也不知道该不该重发。这里补上异常类型与是否可重试。
     */
    private fun describeSendFailure(e: Throwable): String {
        val type = e::class.simpleName ?: "异常"
        val msg = e.message?.takeIf { it.isNotBlank() } ?: "无详细信息"
        val hint = when {
            isConcurrentRebuildFailure(e) -> "；上下文正在重建，可稍后重发"
            e is kotlinx.coroutines.CancellationException -> "；发送被取消"
            e is java.io.IOException -> "；网络或磁盘读写失败"
            else -> ""
        }
        return "$type: $msg$hint"
    }

    /** 会话 id → 外部存储来源（子 Agent 会话）。见 [bindSessionSource]。 */
    private val sessionSources = java.util.concurrent.ConcurrentHashMap<String, SessionSource>()

    /**
     * 正在跟随日志的外部会话 id。
     *
     * 存在的理由：重复启动跟随会让两份循环各推一遍，页面上出现重影 ——
     * 而「点开子会话 → 切走 → 再点开」这条路很容易重复触发。
     */
    private val followingSids = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 收尾判据的检查间隔（毫秒）。
     *
     * 事件驱动后它**不再负责拉内容**（那是 [SubagentEventBus] 的事），只负责判断
     * 「子 Agent 跑完了没有」—— 推送不会告诉你这个。间隔可以放大：宁可晚 1 秒解锁
     * 输入框，也不要为了「早点知道收工」把日志全量重扫一遍。
     */
    private val followPollIntervalMs = 1_000L

    /** 把事件安全地回传给前台页面。自动确保 evaluateJavascript 在主线程执行。 */
    private fun emit(event: String, data: JSONObject) {
        onWebEvent?.invoke(null, event, data.toString())
        pushToWebView(event, data)
    }

    /**
     * 按会话归属回传非流事件（错误 / 工具卡片回填 / 附件等）。
     *
     * 为什么必须带 sid：emit 只推 frontWebView，后台会话的报错会弹在当前前台会话的页面上
     * （A 会话发送失败 → B 会话弹出「发送失败」）；桌面端多标签同理，sid=null 时 SSE 侧的
     * 「envSid !== currentSid()」过滤失效，事件会落到所有标签。
     * 路由顺序：该会话自己的池中页面 → 该会话正是前台时的前台页面 → 否则丢弃。
     */
    private fun emitFor(sid: String?, event: String, data: JSONObject) {
        onWebEvent?.invoke(sid, event, data.toString())
        val own = sid?.let { sessionWebViewProvider?.invoke(it) }
        if (own != null && pushToWebView(own, event, data, allowDetached = true)) return
        // own 不存在或投递失败：退到前台指针（sid 归属相符时才行）。
        // 早先 own != null 就直接 return —— 哪怕投递失败。于是队列快照（inbox 事件）
        // 这类「只推一次、不落盘」的事件会永久丢失，界面上的排队卡片再也不出现。
        if ((sid == null || sid == currentSessionId) && pushToWebView(event, data)) return
        // 队列状态没有别的恢复路径（页面 ready 时会自己 pull 一次），所以这里只记日志；
        // 正文类事件由 [emitStream] 负责标脏重建。
        if (event == "inbox") {
            LogStore.w("EVENT", "队列快照未投出（页面未就绪，等它自己 pull）session=" + sid)
        }
    }

    /** 推给当前前台页面（等价于 pushToWebView(frontWebView, ...)）。 */
    private fun pushToWebView(event: String, data: JSONObject) = pushToWebView(frontWebView, event, data)

    /**
     * 把事件投给指定页面；[allowDetached]=true 时允许「在池中但未挂在容器里」的后台页面
     * （它没被销毁，只是不在屏幕上）：后台会话据此保持实时，切回前台零重建。
     *
     * @return 是否真的投出去了。false = 页面不存在 / 已销毁 / 未挂载。
     *         调用方必须自己决定兜底，**绝不能把这当成「投过了」** ——
     *         那正是「排队消息发出后界面什么都不出现、重载页面才看见」的成因。
     */
    private fun pushToWebView(
        wv: WebView?,
        event: String,
        data: JSONObject,
        allowDetached: Boolean = false,
    ): Boolean {
        if (wv == null || destroyedWebViews.contains(wv)) return false
        if (!allowDetached && wv.parent == null) return false
        val js = "window.onChatEvent(\"$event\", ${data.toString()})"
        // evaluateJavascript 必须在创建 WebView 的线程（UI 线程）调用。
        // 大部分 emit 已通过 withContext(Dispatchers.Main) 在主线程，直接调用省一个消息队列周期；
        // 从 @JavascriptInterface 后台线程调用时才用 post 投递。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (destroyedWebViews.contains(wv)) return false
            wv.evaluateJavascript(js, null)
            return true
        }
        wv.post {
            // post 落地前页面可能已被 LRU 淘汰并 destroy()：必须复查，
            // 否则会命中已销毁的 WebView（并行多会话下切换/淘汰频繁）。
            if (!destroyedWebViews.contains(wv)) wv.evaluateJavascript(js, null)
        }
        return true
    }

    /**
     * 会话自己的池中页面若存在则投递事件，返回是否已投递。
     *
     * 后台会话据此保持实时更新（不必等切回前台整页重建）；池中没有该页面
     * （未打开 / 已被 LRU 淘汰）时返回 false，调用方走标脏重建路径。
     * 多会话并行时事件与页面的对应关系由 sid 决定，绝不按「谁在前台」猜。
     */
    private fun pushToOwnWebView(sid: String, event: String, dataJson: String): Boolean {
        val own = sessionWebViewProvider?.invoke(sid) ?: return false
        val obj = runCatching { JSONObject(dataJson) }.getOrNull() ?: return false
        // 必须透传真实结果：页面在池里但已被登记销毁时 pushToWebView 会返回 false，
        // 早先这里无条件 return true，等于把「没投出去」谎报成「投过了」——
        // 调用方于是既不重试也不标脏，事件就此消失（表现为「消息发出去了，
        // 界面一直没反应，重载页面才看到」）。
        return pushToWebView(own, event, obj, allowDetached = true)
    }

    /**
     * 带会话过滤的事件回传。
     *
     * 后台流（用户已切到别的会话）仍会在 appScope 里继续跑。派发规则：
     *  1. 该会话自己的页面还在池中（sessionWebViewProvider 命中）→ 直接投给它，
     *     后台页面对应的气泡照常实时增长，切回前台零重建；
     *  2. 页面不在池中（未打开 / 已被 LRU 淘汰）→ 标脏（onOffstageStreamEvent），
     *     内容已增量累积进 StreamTaskManager（lastContent / lastThinking），
     *     待用户切回该会话时由 onHistory 的 resume 第二参数确定性恢复。
     *
     * 若不在这一层按会话区分，A 会话后台流的 content / done 会打到 B 会话的页面：
     *   - content / thinking 会被追加进 B 的 currentAi，污染 B 的气泡；
     *   - done / error / stopped 是终态事件，前端越过 currentAi 判空直接复位，会把 B
     *     的「停止→发送」按钮与顶部横幅提前复位。
     */
    /**
     * 重试倒计时横幅的人话文案。
     *
     * reason 取值来自 [com.mcp.core.llm.FailureKind.wireReason]（rate_limit / network / timeout /
     * upstream / quota / auth / rejected / unknown）。未知值回落到通用措辞，
     * 保证「新加一类失败类别」不会让横幅变成空白。
     */
    private fun retryWaitText(reason: String, delayMs: Long): String {
        val sec = delayMs / 1000
        val what = when (reason) {
            "rate_limit" -> "请求过于频繁"
            "network" -> "网络连接中断"
            "timeout" -> "等待上游超时"
            "upstream" -> "上游服务暂时不可用"
            else -> "请求失败"
        }
        return what + "，" + sec + " 秒后自动重试"
    }

    /**
     * 构造「限流/重试等待」的**非终态**事件负载（event = "retry"）。
     *
     * 为什么不能复用 error：两个前端都把 done/error/stopped 当作「流已彻底结束」——
     * 收到 error 会立刻把「停止」按钮复位成「发送」并 currentAi = null。后果是
     * ① 重试等待期间用户按不到停止；② 重试成功后回来的正文因没有 currentAi 被整段丢弃。
     * retry 期间前端只刷倒计时横幅，busy 与「停止」按钮保持原样。
     *
     * @param attempt 已经失败的轮次（从 1 起）；前端据此显示「第 attempt/max 次」。
     */
    private fun retryWaitPayload(
        reason: String,
        attempt: Int,
        retryMax: Int,
        delayMs: Long
    ): JSONObject = JSONObject().apply {
        put("reason", reason)
        put("attempt", attempt)
        put("max", retryMax)
        put("delayMs", delayMs)
        // 文案必须按 reason 分支：早先一律写「服务限流（HTTP 429）」，
        // 于是一次「连接被上游提前关闭」的自动重试也被播报成限流 ——
        // 用户据此以为账号被风控，实际只是网络抖动。
        put("message", retryWaitText(reason, delayMs))
    }

    private fun emitStream(sid: String?, event: String, data: JSONObject) {
        // 流事件统一走**进程级扇出**（[StreamListener]）：
        //  - Web 桌面端（SSE）要拿到所有会话、**所有实例**的事件（手机发起的流桌面也该看到）；
        //  - 每个实例据 origin 判断是不是自己发的，别端的事件补推给自己的前台 WebView。
        // 这里不再单独调 onWebEvent：那会让本源事件经「onWebEvent + 扇出」重复投递两次
        // （前端表现为正文重复追加）。
        publishStreamEvent(this, sid, event, data.toString())
        if (sid != null && sid != currentSessionId) {
            // 后台会话：它自己的页面若还在池中就直接投递（后台保持实时，切回零重建）；
            // 池中没有（未打开 / 已被 LRU 淘汰）才标脏，待其回到前台时确定性重建
            // （Tabs 侧的 onOffstageStreamEvent）。
            if (!pushToOwnWebView(sid, event, data.toString())) {
                onOffstageStreamEvent?.invoke(sid)
            } else {
                // 投递恢复：清掉去重记录。
                failedEventLogged.remove(sid)
            }
            return
        }
        // 前台会话：**先按会话定向投递**，再退前台指针。
        //
        // 只推 frontWebView 是不够的：frontWebView 在切会话 / detach / 重建窗口期可能是
        // null，或者是个还没挂进容器的页面（此时 `wv.parent == null` 会被直接丢掉）。
        // 排队消息出队正好撞在这个窗口上 —— 上一轮刚 done、页面状态正在翻，
        // 于是 user_bubble / content / done 全被静默丢弃：界面既不出现提问气泡、
        // 也看不到回复，而磁盘上一切都对，重载页面（从历史重铺）才看见。
        //
        // 定向投递走 allowDetached=true，池里的页面即使暂时没挂在容器上也能收到。
        if (sid != null && pushToOwnWebView(sid, event, data.toString())) {
            // 投递恢复了：清掉去重记录，下次再失败会重新打一条日志。
            failedEventLogged.remove(sid)
            return
        }
        if (pushToWebView(event, data)) {
            if (sid != null) failedEventLogged.remove(sid)
            return
        }
        // 两条都没投出去：**不能再静默**。标脏让它在切回该会话时确定性重建，
        // 否则这一整轮的事件就这么没了（用户只会看到「发了没反应」）。
        if (sid != null) {
            // 去重：同一个 sid 的同一个 event 只打一条（否则每帧一条 → 179 条刷屏，
            // 把 LogStore 的 200 条环形缓冲挤满 → 根因日志被挤掉）。
            if (failedEventLogged.put(sid, event) != event) {
                LogStore.w("EVENT", "事件投递失败，已标脏待重建 session=" + sid + " event=" + event)
            }
            onOffstageStreamEvent?.invoke(sid)
        }
    }

    /**
     * 把工具执行结果包装为 function calling 的「tool 角色消息」：
     *   {"role":"tool","tool_call_id":<callId>,"content":<原始工具输出>}
     * 这是 OpenAI function calling 协议里工具结果的标准载体；不再使用 MCP 的 JSON-RPC 2.0 信封。
     * [rawResult] 为工具返回的原文（可能是 JSON 文本或纯文本），原样作为 content 透传。
     */
    /**
     * Web 自动化的工具续聊：站点回复里的 tool_call 已由 [com.mcp.deepseek.parseToolCallFromText]
     * （与 DeepSeek 后端同一套解析器，XML 优先、行式回退）解析并执行，
     * 这里把工具结果按**与调用一致的协议**发回站点继续：
     *  - XML 协议风格：<｜｜DSML｜｜ result name="id">原文</...>
     *  - 其余（行式 / 中文四行）：tool_result: <id> 标记行 + 其下原文（无定界块）
     * 站点会话自身有上下文，不重发历史。
     */
    private suspend fun continueWebAutomation(
        sid: String,
        results: List<Pair<String, String>>,
        taskIntervalMs: Long,
        myEpoch: Long,
    ) {
        val st = stateFor(sid)
        // 轮次归属校验：旧轮（已被新一轮取代）绝不能拿新一轮的台账续聊，也不能复位其 busy。
        if (st.roundEpoch != myEpoch) {
            LogStore.i(
                "STOP",
                "continueWebAutomation 轮次已被取代，放弃续聊 session=$sid (发起=$myEpoch 当前=${st.roundEpoch})",
            )
            return
        }
        // 发请求前最后一道闸：用户可能在 handleDone 构建 results 后才点停止。
        if (roundAborted(st)) {
            LogStore.i("STOP", "continueWebAutomation 检测到本轮已作废（停止），放弃续聊 session=$sid")
            st.pendingToolMeta.clear()
            st.rejectedToolCalls.clear()
            st.pendingToolReasoning = ""
            st.isStopping = false
            st.isBusy = false
            return
        }
        st.isBusy = true
        // 续聊是新一轮流：上一轮停止残留的定稿 id 到此作废（同 streamLLM 起流前的清理）。
        st.stoppedPrefixLocalId = ""
        // 三套口径各按会话风格回传；JSON 带上工具名（模型侧按 name 对照）
        val names = (st.pendingToolMeta.values + st.rejectedToolCalls).associate { it.id to it.name }
        val prompt = when (protocolStyleFor(sid)) {
            PresetPromptOverride.ProtocolStyle.XML -> com.mcp.toolbox.ToolMessages.xmlResults(results)
            PresetPromptOverride.ProtocolStyle.JSON -> com.mcp.toolbox.ToolMessages.jsonResults(results, names)
            PresetPromptOverride.ProtocolStyle.LINE -> com.mcp.toolbox.ToolMessages.lineResults(results)
        }
        // 文本协议后端（Web 自动化）同样没有本地对话缓冲：inboxNextStep 里的插话/回执
        // 必须被消费，否则 busy 时入队的后台通知会永远滞留（既不进请求、也不落历史）。
        st.steerRound.clear()
        val roundExtras = mutableListOf<com.mcp.llm.ChatMessage>()
        claimSteeringInto(st, sid, roundExtras)
        val promptWithExtras = if (roundExtras.isEmpty()) prompt else buildString {
            append(prompt)
            for (m in roundExtras) {
                append("\n\n")
                append(m.content ?: "")
            }
        }
        // 插话确实进了这一份请求 → 补气泡回执（与 OpenAI 续聊同一语义）。
        if (roundExtras.isNotEmpty()) emitSteerBubbles(sid)
        st.pendingToolMeta.clear()
        st.rejectedToolCalls.clear()
        LogStore.i("TOOL", "Web自动化续聊: 发送 ${results.size} 个工具结果")
        // 用进程级作用域：续聊是工具执行链的下游，不应被实例销毁掐断（否则工具结果白回传）。
        SessionStateStore.toolExecScope.launch {
            val req = LLMRequest(
                listOf(com.mcp.llm.ChatMessage(role = "user", content = promptWithExtras)),
                null,
                LLMConfig(
                    sessionId = st.serverSessionId ?: sid,
                    model = modelFor(sid),
                    // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                    baseUrlOverride = profileFor(sid)?.baseUrl,
                    apiKeyOverride = profileFor(sid)?.apiKey,
                    temperature = auth.getOpenAITemperature(),
                    maxTokens = auth.getOpenAIMaxTokens(),
                    stream = true,
                    thinkingEnabled = st.lastThinkingEnabled
                )
            )
            // emitThinking=true：续聊轮的思考也要推给前端（前端按工具卡片之后线性渲染）
            // 「任务执行间隔」统一交给 streamLLM 施加（此前 Web 自动化续聊完全不读该参数）。
            streamLLM(
                req, emitThinking = true, onDone = { ev, epoch -> handleDone(ev, sid, epoch) }, sid = sid,
                roundEpoch = myEpoch,
                continuationDelayMs = taskIntervalMs,
            )
        }
    }

    /**
     * 把工具执行结果包装为「后端各自协议」：
     *  - DeepSeek：行式块 tool_result: <id> 标记行 + 其下原文（无定界块，零转义）；
     *    XML 协议风格用 <｜｜DSML｜｜ result name="id">原文</...>，与调用格式对称
     *  - OpenAI：function calling 的 tool 消息 {"role":"tool","tool_call_id":...,"content":...}
     * [rawResult] 为工具返回的原文（可能是 JSON 文本或纯文本），原样透传。
     */
    private fun buildToolResult(callId: String, rawResult: String, sid: String? = null): String {
        // 判据是「文本协议后端」而非「是否 DeepSeek」：Web 自动化同样用文本协议
        // （与设置页「协议风格」项的显隐判据同源，见 usesTextToolProtocol）
        val textProtocol = com.mcp.core.llm.usesTextToolProtocol(auth.getBackend())
        return when {
            !textProtocol ->
            com.mcp.toolbox.ToolMessages.resultJson(callId, rawResult)
            // 按**会话**风格封结果：不能读全局，否则 A 会话的工具结果会被 B 会话的
            // 风格静默改写（见 SessionState.protocolStyleName 注释）。
            protocolStyleFor(sid) == PresetPromptOverride.ProtocolStyle.XML ->
            com.mcp.toolbox.ToolMessages.xmlResult(callId, rawResult)
            // JSON 结果带上工具名（与调用里的 name 对称，模型可直接对照）
            protocolStyleFor(sid) == PresetPromptOverride.ProtocolStyle.JSON ->
            com.mcp.toolbox.ToolMessages.jsonResult(callId, rawResult, toolNameFor(sid, callId))
            else ->
                com.mcp.toolbox.ToolMessages.lineResult(callId, rawResult)
        }
    }

    /**
     * 从工具结果封装中提取纯文本 content，兼容三种形状：
     *  - 行式（DeepSeek / 中文四行）：tool_result: <id> 标记行 + 其下原文（无定界块）
     *  - function calling（OpenAI）：{"role":"tool","tool_call_id":...,"content":...}
     *  - 旧（JSON-RPC 2.0）：{"jsonrpc":"2.0","id":...,"result":{"content":[{"type":"text","text":...}]},"error":...}
     */
    /**
     * 从历史消息正文里还原**文档附件**的本地路径。
     *
     * 用户附文档时，正文里会带上引用串（含本地绝对路径），历史只存正文、不存附件字段；
     * 重播无状态缓冲时必须把路径还原出来，否则下一轮这条消息就"没有附件"了 ——
     * 模型看不见、请求体里也没有，用户却以为自己发过。
     *
     * @return 路径列表（无附件 / 无引用串时为 null，表示"这条消息没有文档"）
     */
    /**
     * `:llm` 报告「某份文档的 file_id 被服务端判失效、已重新上传」后的收尾。
     *
     * 为什么需要回调而不是让 :llm 自己改：请求里的消息只是**本轮的副本**。会话缓冲
     * （`openAIMessages`）才是跨轮累积的那一份，历史消息又在它上游。不把新 id 写回去，
     * 下一轮 seed 出来还是旧 id → 又失效一次 → 又拿到**另一个**新 id，每轮都换，
     * 前缀缓存永远命中不了（这正是这次要解决的原始问题）。
     *
     * 三步，缺一不可：
     *  1. 历史消息正文里的引用串**不含 id**（只有路径），所以历史不必改；
     *  2. 缓冲按 [seedOpenAIMessages] 重建 —— 它会用 [cachedFileIdsFor] 从缓存取新 id
     *     （重建时守卫会自动跳过「正在发送」的窗口，那没关系：本轮请求已经带着新 id 发出去了）；
     *  3. 打日志：这是可见的失败回退路径，不能静默。
     *
     * @param pathToId 本地路径 → 刚上传得到的新 file_id
     */
    private fun onStaleDocumentIds(sid: String, pathToId: Map<String, String>) {
        if (pathToId.isEmpty()) return
        LogStore.w(
            "OPENAI",
            "文档 file_id 失效已重新上传 session=$sid 份数=${pathToId.size}，新 id 已写入复用缓存"
        )
        // 重建只在「没有正在跑的发送流水线」时进行：正在发送时缓冲归那条流水线所有，
        // 此刻 clear + 重播会把本轮提问吞掉（见 seedOpenAIMessages 的守卫）。
        // 流水线结束时 seedDeferred 会被消费，届时自然带上新 id。
        val st = stateFor(sid)
        if (!st.pipelineActive) seedOpenAIMessages(sid, st.cachedModelTools)
    }

    /**
     * 从历史正文里还原文档附件引用串的**唯一**正则（见 [documentPathsOf]）。
     *
     * 之所以要正则而不是结构化字段：历史只存正文（附件字段不落库），引用串是唯一的载体。
     */
    private val DOC_REF_REGEX = Regex("[【\\[]文档[：:]\\s*([^】\\]\\n]+)[】\\]]")

    private fun documentPathsOf(content: String?): List<String>? {
        if (content.isNullOrEmpty()) return null
        val paths = DOC_REF_REGEX.findAll(content)
            .map { it.groupValues[1] }
            .filter { it.isNotBlank() && java.io.File(it).exists() }
            .distinct()
            .toList()
        return paths.ifEmpty { null }
    }

    /**
     * 从历史消息正文还原的文档路径，去查已经上传过的 file_id。
     *
     * 为什么要在 seed 里就查：历史中间那条带文档的消息如果每次重建都换成新 id，
     * 它后面的整段对话都无法命中前缀缓存。复用上次的 id 能让这条消息的字节跨轮稳定。
     * 未命中（首次 / 文件已改 / 上次被服务端判失效）返回 null，交给 :llm 发送前上传回填。
     */
    private fun cachedFileIdsFor(content: String?): List<String>? {
        val paths = documentPathsOf(content) ?: return null
        val ids: List<String> = paths.map { p ->
            // 只读缓存，不触发上传：上传要在 :llm 里做（那里才看得见 baseUrl / apiKey / 开关）。
            com.mcp.llm.FileIdCache.get(p, java.io.File(p))?.fileId?.takeIf { it.isNotBlank() }
        }.filterNotNull()
        // 只要有一份没命中就整体回 null：部分命中会让「哪条消息带几份文档」与渲染侧
        // 的切片对不上（渲染按 documentPaths 的顺序逐条报错，缺一项就是请求非法）。
        return if (ids.size == paths.size) ids else null
    }

    private fun extractToolContent(wrapped: String): String =
        com.mcp.toolbox.ToolMessages.extractContent(wrapped)

    /**
     * 历史里的 `toolCall.result` → 可进请求的 tool 消息正文。
     *
     * ## 顺序必须是「先还原外置引用、再抽 content」
     *
     * 落盘层（SessionLogShrink）把大结果外置时，写进 spill 文件的是**整段包装**
     * `{"role":"tool","tool_call_id":…,"content":"…"}`，不是 content 本身。
     * 旧写法 `resolveStoredReference(extractToolContent(result), tag)` 先抽后还原：
     * 对引用串 extract 无事可做（引用串不是 JSON），还原回来的又是包装壳 ——
     * content 于是变成整段 JSON。
     *
     * 真机 oa-29dd552b seq 4563（04:01）：seed 后 12 条 tool 消息的正文变成包装壳，
     * 前缀从第 6 条消息起断开 —— hit 8192 / 416931 = 1.96%（该轮 prompt 还因丢失
     * reasoning 少了 3 万 token）。
     */
    private fun resolveToolResultText(result: String?, tag: String): String =
        extractToolContent(resolveStoredReference(result, tag))

    /**
     * 把落盘层外置出来的引用串（Mark = «spill:…»）还原成发送前的完整原文。
     *
     * ## 为什么必须在铺缓冲时就还原
     *
     * SessionLogShrink 在**写盘时**把超过 8 KB 的工具入参/结果换成「引用串 + 1.2 KB 预览」，
     * 那是为了解决 OOM，不是为了省 token。而 seedOpenAIMessages 是**从磁盘重铺缓冲**的 ——
     * 不还原就等于把磁盘表示直接当成请求内容。
     *
     * 后果是真机上量到的一类缓存断裂：上一轮请求里第 N 条还是完整原文，本轮 seed 之后
     * 同一条变成「«spill:…» + 预览」，从第 N 条起整段前缀作废。实测「历史中段被改写」
     * 占全部**可避免**未命中的四成以上，单次断链的代价随上下文增长（几万 token 起）。
     *
     * ## 边界
     *
     * - 非引用串原样返回，一个字节都不改（逐字节稳定是前缀缓存的前提）。
     * - 文件已被清理 / 读不出来时返回**原引用串**：那是「这条取不回来了」，不是整轮失败。
     * - 上限 [REF_RESOLVE_MAX_CHARS]：外置本来就是为了避免几十 MB 同时进内存，还原也不能无界。
     *   超限时按上限截断并显式标注，绝不静默。
     */
    private fun resolveStoredReference(text: String?, tag: String): String {
        if (text.isNullOrEmpty()) return text.orEmpty()
        if (!com.mcp.data.persistence.SessionLogShrink.isReference(text)) return text
        val full = runCatching {
            LocalStore.loadSpill(context, tag, text, REF_RESOLVE_MAX_CHARS)
        }.getOrNull()
        if (full == null) {
            LogStore.w("SEED", "历史引用取不回原文（可能已清理），保持引用串进缓冲: " + text.take(80))
            return text
        }
        return if (full.length >= REF_RESOLVE_MAX_CHARS) {
            full + "\n…（原文超过 " + REF_RESOLVE_MAX_CHARS + " 字符，已按上限截断）"
        } else full
    }

    /**
     * 单条历史引用还原的上限（字符）。见 [resolveStoredReference] 的边界说明。
     *
     * 必须覆盖 ToolResultSpill 的 512 KiB 内联边界（再加包装 JSON 的余量）：
     * 256 KiB 时一个 300 KiB 的普通工具结果在 seed 后会被截断，与上一轮 live
     * 发送的完整正文不同，重启/编辑重发后的前缀缓存会从这条消息处断开。
     */
    private val REF_RESOLVE_MAX_CHARS = 512 * 1024 + 32 * 1024

    /** 从 JSON 字符串中提取指定字段的原始值（简单实现，不依赖完整解析）。 */
    /**
     * 前端提交用户输入给 ask_user 工具（由 JS 端在用户输入后调用）。
     * 该方法会完成对应的 deferred，使工具调用链继续执行。
     */
    @JavascriptInterface
    fun submitUserInput(callId: String, response: String) {
        submitUserInputFor(currentSessionId, callId, response)
    }

    /**
     * 前端提交 root 命令的授权结果（由 chat.html 的确认弹窗调用）。
     *
     * @param callId 确认弹窗的 id（`root-` 前缀 UUID），与 [submitUserInput] 传的不是同一批 id。
     * @param note 用户填写的执行注解；**空串表示拒绝**。
     *
     * 为什么不用 submitUserInput：那条路径的语义是「模型提问 → 用户作答」，
     * 取消会**停止整个会话**；这里拒绝只是不批准这一条命令，会话应当继续。
     * 共用一个入口就必须靠哨兵值再分叉，等于把两种语义塞进一个函数——迟早写错。
     *
     * 注解为空则拒绝：前端已强制必填（不填不给点「允许」），这里是第二道闸，
     * 防止被改过的前端或 Web 桌面端绕过必填直接批准。
     */
    @JavascriptInterface
    fun submitRootConfirm(callId: String, approved: Boolean) {
        // 全部委托给闸门：台账、取消、找不到待授权项的处理都在它那边，
        // 这里不复述任何一条规则——两处各写一遍，漏掉一条就是静默的授权绕过。
        rootConfirmGate.submit(callId, approved)
    }

    /** 指定会话提交 ask_user 的输入（Web 桌面端按请求 sessionId 调用）。 */
    internal fun submitUserInputFor(sid0: String?, callId: String, response: String) {
        if (sid0.isNullOrEmpty()) {
            LogStore.w("ASK_USER", "submitUserInput 无会话，忽略 callId=$callId")
            return
        }
        val deferred = state(sid0)?.pendingUserInput?.remove(callId)
        // 用户已作答（或取消/关闭）：等待态解除，列表动画转回紫色。
        // 放在 return 之前：cancel 分支同样走这里，先解除等待再走停止收尾。
        onAwaitUserInputChange?.invoke(sid0)
        if (deferred == null) {
            LogStore.w("ASK_USER", "未找到待处理的用户输入: $callId")
            return
        }
        LogStore.i("ASK_USER", "收到用户输入: callId=$callId response=${response.take(100)}")
        // 用户点了「取消/关闭」：前端提交哨兵值 __cancel__，语义是**中止会话**，不是「回答了一个叫 __cancel__ 的内容」。
        // 若照常 complete(deferred)，工具结果会被当成用户答案回给模型并触发续聊——
        // 明明用户什么都没答，会话却继续跑下去。这里改为走停止语义：
        //   1. 不 complete deferred（工具链到此为止，不续聊）；
        //   2. 调 stopStream 收尾（清台账、中断流、发 stopped 事件给前端，复位按钮/横幅）。
        if (isAskUserCancel(response)) {
            LogStore.i("ASK_USER", "用户取消了提问，按停止处理: callId=$callId")
            // 必须显式中断 deferred：它已被 remove，若不 complete/cancel 就永久挂起，
            // 等它的那条链路（PTC 的 handlePtcAskUser / 直调的 executeToolAsync）会僵住——
            // 表现为「点了取消，界面关了但会话卡在半路」。cancel 让 await 抛 CancellationException，
            // 由各自的 catch 收敛（PTC 终止程序、直调按停止收尾）。
            runCatching { deferred.cancel() }
            stopStream(sid0)
            return
        }
        // 用户「关闭」了提问弹窗（没作答就提交）：语义是会话**继续**——把「用户关闭了提问」
        // 作为结果回传，让模型据此继续提问或自行处理，而不是把 __closed__ 原样当答案。
        val closedByUser = isAskUserClosed(response)
        val resultPayload = if (closedByUser) {
            """{"user_response":"用户关闭了提问，未作答。请自行继续或改做其他处理。","user_closed":true}"""
        } else {
            """{"user_response":${JsonPrimitive(response)}}"""
        }
        // 用进程级作用域：用户输入的结果回传与工具等待同性质，不应被实例销毁牵连。
        SessionStateStore.toolExecScope.launch {
            val sid = sid0
            val toolResult = buildToolResult(callId, resultPayload, sid)
            val st = state(sid) ?: return@launch
            // 直接 ask_user 的卡片必须沿用原 tool_call 的参数 / batchId / callIndex，
            // 否则 seed 重建 assistant(tool_calls) 时参数变成空串，重启后立即前缀失配。
            val originalCall = st.pendingToolMeta[callId]
            val askCall = originalCall?.copy(result = toolResult)
                ?: ToolCallData(id = callId, name = "ask_user", arguments = "", result = toolResult)
            val askMsg = addToHistory(
                    st,
                    ChatMessage(
                        isUser = false,
                        content = "",
                        thinking = if (askCall.callIndex == 0) st.pendingToolReasoning else "",
                        toolCall = askCall
                    )
                )
            saveMutex.withLock { LocalStore.appendMessage(context, LocalStore.backendTag(auth.getBackend()), sid, askMsg) }
            // ⚠️ 不在这里 emitLocalMessageId：ask_user 的结果入库形态是**工具卡片**，
            // 不是助手消息。把它的 id 当助手锚点下发，会让前端 ai 气泡提前挂上卡片 id，
            // 随后真正的助手 message_id 只能命中「已有 id → 只推进」分支；
            // 且 syncMessageIdState 会把卡片 id 写进 st.parentMessageId 污染续聊锚点。
            // 工具卡片一律不发 message_id（与 executeToolAsync 的工具结果路径同源）。
            withContext(Dispatchers.Main) {
                emitFor(sid, "tool_call", JSONObject().apply {
                    put("id", callId)
                    put("name", "ask_user")
                    put("result", toolResult)
                })
            }
            deferred.complete(toolResult)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════
    //  LLM 客户端统一流式驱动（适配 DeepSeek 逆向 / OpenAI 兼容）
    // ═══════════════════════════════════════════════════════════════════════════════

    /**
     * 本次流式调用走哪个端点。三者响应同构，仅请求语义不同：
     *  - [Send] 追加新一轮对话
     *  - [Regenerate] 换一个回复（作用于助手卡片）
     *  - [Edit] 改问题重问（作用于用户卡片）
     */
    private sealed interface StreamChannel {
        data object Send : StreamChannel
        data class Regenerate(val childMessageId: String) : StreamChannel
        data class Edit(val messageId: String) : StreamChannel
    }

    /**
     * 统一驱动一次 LLM 流式调用：内置限流重试，并把 [MessageEvent] 派发回前端。
     * 同时累积待续聊工具调用的元信息（[pendingToolMeta]），供 OpenAI 后端构造 assistant(tool_calls)。
     *
     * @param emitThinking 是否向用户展示思考过程（首轮与工具续聊轮均为 true，前端线性渲染）。
     * @param onDone Done 事件回调（负责工具续聊或收尾）。第二个参数是本流所属轮次代号：
     *   回调内据此校验「本轮是否已被新一轮取代」，旧轮绝不能拿新一轮的台账续聊。
     * @param channel 走哪个流式端点：普通发送 / 重新生成 / 编辑重发（见 [StreamChannel]）。
     */
    private fun streamLLM(
        request: LLMRequest,
        emitThinking: Boolean,
        onDone: suspend (MessageEvent.Done, Long) -> Unit,
        channel: StreamChannel = StreamChannel.Send,
        /** 溢出恢复用：用压缩后的当前缓冲重建请求（仅 OpenAI 无状态后端提供）。 */
        requestRefresher: (() -> LLMRequest)? = null,
        /**
         * 事件旁路：非空时，每个 [MessageEvent] 都额外喂给该回调。
         *
         * OpenAI 兼容端点用它把流事件转成 OpenAI SSE 帧——它是**旁路**，
         * 原有分发（前端 emitStream / Token 看板 / 锚点更新）一律照常执行，
         * 因此会话链（parentMessageId）与 App 内聊天完全一致。
         */
        onEventOverride: ((com.mcp.deepseek.MessageEvent) -> Unit)? = null,
        /**
         * 本流的会话 id。**必须由调用方显式传入**（在入口同步捕获）：
         * 流式协程会跨多个异步阶段运行，而 currentSessionId 是可变全局——Web 桌面端
         * 每个 HTTP 请求都会改写它，协程内再读会把本会话的内容/事件/落盘写到错误会话。
         */
        sid: String? = null,
        /**
         * 本轮代号（见 [SessionState.roundEpoch]）。由发起本轮的入口传入；
         * 工具续聊等「同一轮内的后续请求」传 null，表示跟随会话当前代号。
         *
         * 作用：准备阶段被用户停止、用户又发了新一轮时，旧协程即便侥幸跑到这里，
         * 也会因代号不符而直接退出 —— 不会把上一轮的请求发出去，更不会误伤新一轮。
         */
        roundEpoch: Long? = null,
        /**
         * 「任务执行间隔」（毫秒）：仅**自动续聊轮**由 [handleDone] 传入，发请求前统一停顿。
         * 此前只有 DeepSeek 续聊读 task_interval_sec，OpenAI / Web 两路不读；现在三路续聊
         * 都经 streamLLM，收口到此处一次施加，所有后端一致。首轮/外部端点为 0，不停顿。
         */
        continuationDelayMs: Long = 0L,
    ) {
        val streamSid = sid ?: currentSessionId ?: run {
            LogStore.e("SSE", "streamLLM 无当前会话，取消流式")
            return
        }
        val st = stateFor(streamSid)
        // 本轮 token / 报文捕获挂在**本会话**上（此前是 ChatBridge 全局变量，
        // 并发流——用户切会话再发消息——会互相覆盖，导致流水记上别人的数、
        // 报文弹窗显示别的会话内容，甚至先落盘的那条把另一条挤掉）。
        val tc = st.tokenCapture
        tc.reset()
        seedTokenLedger(streamSid)
        // 「Agent 运行参数」统一读取：重试次数、重试间隔与子 Agent 编排同口径归一化。
        val runLimits = agentRunLimits()
        val retryMax = runLimits.retryMax
        val retryIntervalMs = runLimits.retryIntervalMs
        st.streamJob = appScope.launch streamLaunch@ {
            // 本轮代号：收尾（catch / 正常结束）都要先比对它，否则旧轮的「停止收尾」
            // 会复位新一轮的 isBusy、还会把新一轮的气泡也刷成已停止。
            val myEpoch = roundEpoch ?: st.roundEpoch
            // 起流打点：停止链路要能对上「点击那一刻这条流跑到哪了」。
            LogStore.i(
                "STOP",
                "起流 sid=$streamSid epoch=$myEpoch roundEpoch=$roundEpoch stopping=${st.isStopping}",
            )
            // ⚠️ 起流协程**必须**用 NonCancellable 包住整段：
            //
            // 旧实现把 `st.streamJob = appScope.launch { … }` 直接登记成可取消协程，而
            // stopStream 会 `st.streamJob.cancel()`。问题在于**取消点落在哪**完全取决于当时
            // 挂起在哪：若正挂在 okhttp 的 read 上，取消能立刻让 read 抛 CancellationException；
            // 但若正挂在**不响应取消的**同步段里（本地历史重播 seedOpenAIMessages / 记忆索引 /
            // 易变段拼装 / 压缩估算——实测这一段要几百毫秒到数秒），cancel 只是打个标记，
            // 要等它跑到下一个挂起点（真正发出 HTTP 请求之后）才抛出来。
            // 真实现场：点停止后 7.5 秒才收到 stopped，前端 2.5s 看门狗先兜底复位 ——
            // 用户看到的就是「点了停止没反应，过一会儿才恢复」。
            //
            // 改成 NonCancellable 后，取消**不再**靠打断协程，而是靠 [SessionState.isStopping]
            // 这个协作式标记：下面每个阶段（发请求前 / 重试循环 / collect 收尾）都自查它，
            // 一旦置位就立刻走停止收尾。这样停止的响应时间不再受「卡在哪个同步段」影响。
            //
            // 注意：withContext 是 suspend 函数，里面不能用 `return@streamLaunch`（编译期禁止），
            // 所以整段再包一层 `run body@ { … }` 具名 lambda，原来的 return@streamLaunch 全部改成
            // return@body —— 语义完全一致（都是「结束本轮起流协程」）。
            withContext(NonCancellable) {
            run body@ {
            if (roundEpoch != null && st.roundEpoch != roundEpoch) {
                LogStore.w(
                    "STOP",
                    "起流时轮次已被取代，放弃本次请求 session=$streamSid " +
                        "(发起=$roundEpoch 当前=${st.roundEpoch})",
                )
                return@body
            }
            // 起跑前再查一次停止标记：准备阶段（附件上传 / 压缩摘要 / 构造请求）
            // 用户点过停止时，请求**不能**照发 —— 那正是「消息发出去了、还没上传好，
            // 点停止后再次发送却提示上一条信息尚未完成」的成因。
            if (st.isStopping) {
                abortBeforeStream(st, streamSid)
                return@body
            }
            // 起流前把上一轮停止留下的「定稿本地 id」作废：各条停止收尾分支都会在发完
            // stopped 之后调 emitStoppedPrefixId 自行清空，这里再兜一次 —— 任何一条提前
            // return 的路径都不该把它带到下一轮（会把新气泡挂到旧 id 上）。
            st.stoppedPrefixLocalId = ""
            st.isStopping = false
            // 「任务执行间隔」：所有后端的自动续聊在发请求前统一停顿（此前仅 DeepSeek 一路）。
            // 放在本流协程内而非 SSE collect 回调里，不阻塞上一轮流的收尾；协程被取消时
            // delay 立即抛出 CancellationException，停止按钮仍能即时打断间隔。
            if (continuationDelayMs > 0) delay(continuationDelayMs)
            // 一个流的一组调用共享标识，接收时编号，不依赖并发完成顺序或哈希桶。
            val toolBatchId by lazy { java.util.UUID.randomUUID().toString() }
            var nextCallIndex = 0
            // 本轮流内已拒绝过的**原始** tool_call id：同一批里同 id 重复被拒时只落一张卡、
            // 只回传一条警告（否则会拼出重复 tool_call id，上游直接按非法请求拒掉）。
            val rejectedThisTurn = HashSet<String>()
            var attempt = 0
            /**
             * 本轮失败是否值得退避重试（由 [com.mcp.core.llm.TransientFailures] 判定）。
             *
             * 与 rateLimited 分开：限流只是「可重试」里的一类，前端要看的是「是不是 429」
             *（决定倒计时文案），而退避条件要看「能不能再试」。早先两者共用一个变量，
             * 于是网络抖动即使被判可重试也不会等 —— 立刻重发同一份请求，注定再失败一次。
             */
            var retryableThisRound = false
            /** 本轮已做过一次溢出恢复（每轮最多一次，避免循环压缩）。 */
            var overflowRecovered = false
            // 当前轮实际发送的请求：溢出恢复压缩后会被 requestRefresher 重建。
            // 声明在 while 循环**外**——若在循环内声明，每轮迭代会重新初始化为原始 request，
            // 把上一轮溢出恢复重建的请求丢弃，导致重试仍带满的旧会话 id 发出，
            // 服务端再次 context_length_exceeded（commit 2ce5c9c7 引入的 bug）。
            var currentRequest = request
            retryLoop@ while (attempt < retryMax) {
                retryableThisRound = false
                // 协程结束时自动从 Manager 移除（正常结束 / 异常 / 取消都算）
                //
                // 原先只在 cause != null 时清理，是漏掉「会话停了动画还在转」的根因：
                // 绝大多数出错路径都把异常**吃掉**后 break 出重试循环（Error 帧、非限流异常、
                // 压缩失败…），协程是**正常结束**的，cause 为 null → 任务永远留在 Manager 里，
                // hasActiveTask 恒为 true。清理条件放宽到「无条件，但只清属于自己的那条」
                // （completeIfOwnedBy）：工具续聊会在旧 Job 结束前注册新 Job 的任务，
                // 无条件清会把新流的动画误删。
                if (attempt == 0) {
                    val jobRef = st.streamJob
                    jobRef?.invokeOnCompletion { cause ->
                        if (StreamTaskManager.completeIfOwnedBy(streamSid, jobRef)) {
                            onStreamActivityChange?.invoke(streamSid, false)
                            LogStore.i(
                                "STREAM_TASK",
                                "流任务结束清理 session=$streamSid " +
                                    "cause=${cause?.message ?: "正常结束"}"
                            )
                        }
                    }
                    // 提前注册流任务，确保页面重载时能通过 onHistory resume 参数恢复
                    if (jobRef != null) {
                        StreamTaskManager.register(
                            StreamTaskManager.StreamTask(
                                sessionId = streamSid,
                                messageId = "pending",  // 临时 ID，等 MessageId 来再更新
                                job = jobRef,
                                backend = auth.getBackend()
                            )
                        )
                        LogStore.i("STREAM_TASK", "流提前注册任务 session=$streamSid (pending)")
                        onStreamActivityChange?.invoke(streamSid, true)
                    }
                }
                attemptLoop@ while (true) {
                attempt++
                var rateLimited = false
                /**
                 * 本轮 attempt 是否已收到正常 `Done`（[handleDone] 已收尾；工具续聊会另起一条流）。
                 *
                 * 成功收尾后**必须退出整个重试循环**。旧代码让末尾的 `else { break }` 只跳出
                 * `attemptLoop`，外层 `while (attempt < retryMax)` 随即拿同一份 currentRequest
                 * 再发一遍 —— 一条用户消息最多被重发 retryMax 次：
                 * 真机 oa-3c40f11b 一条「4」得到 4 份回复，流水一行 respText 里出现两个 response
                 * （resp_c848「1」+ resp_f9c242「2」），模型被重复历史带偏后连原生
                 * function calling 都不用了（吐纯文本 `<run_code>`）。
                 */
                var doneThisAttempt = false
                /**
                 * 本轮 attempt 是否收到过 `MessageEvent.Error`。
                 *
                 * 必须有它：上游在错误流末尾仍会补发一个 `Done`（`consumeResponsesStream` /
                 * Chat Completions 路径都在流尾 channel.send(finish())），若只看 Done 就把
                 * 「出错后补的 Done」当成成功收尾 → 可重试的错误反而不重试了。
                 */
                var erroredThisAttempt = false
                /** duplicate tool call id 本地自愈成功后允许再发一次（见下方 Error 分支）。 */
                var healedToolCallRetry = false
                /** 上下文窗口溢出待处理标记（Error 帧/异常置位，collect 结束后统一压缩重试）。 */
                var overflowPending = false
                var overflowMsg: String? = null
                var streamRegistered = true  // 已在 attempt==0 时注册，无需 Content 事件再注册
                tc.startedAt = System.currentTimeMillis()
                tc.categories = contextCompactor.rawEstimateTokensByCategory(currentRequest.messages, currentRequest.tools)
                // Token 看板：请求发出即推「进行中」条目——prompt 用校准后的本地计量（实时可得），
                // completion 随流式 delta 实时增长；流结束时由 flushTokenFlow 以 provider 精确值同 seq 覆盖。
                tc.liveEmitted = false
                tc.liveChars = 0
                tc.liveAccChars = 0
                tc.promptLive = contextCompactor.estimateTokens(currentRequest.messages) +
                    (contextCompactor.rawEstimateToolsTokens(currentRequest.tools) * contextCompactor.tokenScaleValue).toInt()
                emitTokenFlowLive(streamSid)
                try {
                    // 抓取本轮原始 HTTP 报文（请求体 JSON + SSE 响应帧），供 Token 看板明细展示
                    val cl = client().apply {
                        rawCapture = object : RawCapture {
                            override fun onRequest(json: String) {
                                tc.rawBuffer = json
                                tc.requestShape = null
                            }
                            override fun onRequest(json: String, body: JSONObject) {
                                onRequest(json)
                                tc.requestShape = runCatching { CacheRequestShape.capture(body) }.getOrNull()
                                // 原文存盘：这里不再「保尾裁剪」，整份请求体原样落盘
                                // （instructions 全文 + input 全量）。留空即让落盘走 rawBuffer。
                                tc.reqTextTrimmed = null
                            }
                            /**
                             * writeBody 现在**只传 body 引用**（不再抄整份 JSON 字符串）。
                             *
                             * 为什么：70 万 token 请求体 4.7 MB —— 抄进 StringBuilder + toString()
                             * 要 4.7 MB char[] + 9.95 MB String → 真机 16:31 OOM。
                             * 这里只存引用（不复制）；flushTokenFlow 时再用 JsonStreamWriter
                             * 流式序列化（真到要落盘那一刻才做）。
                             */
                            override fun onRequestBody(body: JSONObject) {
                                tc.requestBody = body
                                tc.requestShape = runCatching { CacheRequestShape.capture(body) }.getOrNull()
                                tc.reqTextTrimmed = null
                                // rawBuffer 不再存整份（避免 2.3MB String 常驻）；置空表示「走 requestBody」。
                                tc.rawBuffer = ""
                            }
                            override fun onResponseChunk(json: String) {
                                // 原文存盘：不再按 20000 字符停止累积（那会把正文 delta 丢掉）。
                                // 仍然**先瘦身再入账**：Responses 的 response.created 帧会把整份请求回声
                                // （instructions + tools 实测 2~4 万字符）带回来一遍。这不是限流，
                                // 是去重 —— 同一份请求体已经在 reqText 里逐字节存了一份，
                                // 在响应流里再存一遍纯属重复（真机事故 oa-94aa2c12 / a1ed13d6：
                                // 不剥掉时 respText 只剩首帧回声，回复正文一个字都没有）。
                                val frame = condenseStreamFrame(json)
                                if (tc.respBuilder.isEmpty()) tc.respBuilder.append(frame)
                                else tc.respBuilder.append("\n").append(frame)
                            }
                        }
                    }
                    val stream = when (channel) {
                        is StreamChannel.Send -> cl.sendMessage(currentRequest)
                        is StreamChannel.Regenerate -> cl.regenerate(currentRequest, channel.childMessageId)
                        is StreamChannel.Edit -> cl.editMessage(currentRequest, channel.messageId)
                    }
                    var staleLogged = false
                    stream.collect { event ->
                        // 轮次归属守卫：用户停止后旧流仍可能因 NonCancellable 继续吐出事件；
                        // 若期间已开启新一轮（claimSend 已换代），旧流的思考/正文/工具调用/Done
                        // 绝不能再作用于共享的会话状态与前端气泡 —— 直接丢弃。
                        if (st.roundEpoch != myEpoch) {
                            if (!staleLogged) {
                                staleLogged = true
                                LogStore.w(
                                    "STOP",
                                    "事件到达时轮次已被取代，丢弃旧轮剩余事件 session=$streamSid " +
                                        "(发起=$myEpoch 当前=${st.roundEpoch})",
                                )
                            }
                            return@collect
                        }
                        when (event) {
                            is MessageEvent.PowProgress -> {
                                if (emitThinking) withContext(Dispatchers.Main) {
                                    emitStream(streamSid, "pow", JSONObject().apply {
                                        put("tried", event.tried)
                                        put("total", event.total)
                                    })
                                }
                            }
                            is MessageEvent.Thinking -> {
                                onEventOverride?.invoke(event)
                                // Token 看板：思考内容计入 completion 实时量（与 emitThinking 解耦，token 照消耗）
                                tc.liveChars += event.delta.codePointCount(0, event.delta.length)
                                tc.liveAccChars += event.delta.codePointCount(0, event.delta.length)
                                if (tc.liveAccChars >= tokenLiveThresholdChars) { emitTokenFlowLive(streamSid); tc.liveAccChars = 0 }
                                if (emitThinking) {
                                    // 累积思考内容到全局 Manager（用于恢复时追显）
                                    val existing = StreamTaskManager.get(streamSid)?.lastThinking ?: ""
                                    StreamTaskManager.updateThinking(streamSid, existing + event.delta)
                                    withContext(Dispatchers.Main) {
                                        emitStream(streamSid, "thinking", JSONObject().put("delta", event.delta))
                                    }
                                }
                            }
                            is MessageEvent.ThinkingReplace -> {
                                // 整段替换（Web 自动化站点重渲染）：覆盖而非追加，
                                // 避免非前缀变化那一轮的新增内容丢失
                                if (emitThinking) {
                                    StreamTaskManager.updateThinking(streamSid, event.full)
                                    withContext(Dispatchers.Main) {
                                        emitStream(streamSid, "thinking_replace", JSONObject().put("full", event.full))
                                    }
                                }
                            }
                            is MessageEvent.Content -> {
                                onEventOverride?.invoke(event)
                                // 累积内容并更新到全局 Manager（用于恢复时追显）
                                // 流任务已由 attempt==0 块提前注册，此处不再重复注册
                                val existing = StreamTaskManager.get(streamSid)?.lastContent ?: ""
                                val newContent = existing + event.delta
                                StreamTaskManager.updateContent(streamSid, newContent)
                                // Token 看板：正文 delta 计入 completion 实时量（节流 emit）
                                tc.liveChars += event.delta.codePointCount(0, event.delta.length)
                                tc.liveAccChars += event.delta.codePointCount(0, event.delta.length)
                                if (tc.liveAccChars >= tokenLiveThresholdChars) { emitTokenFlowLive(streamSid); tc.liveAccChars = 0 }
                                withContext(Dispatchers.Main) {
                                    emitStream(streamSid, "content", JSONObject().put("delta", event.delta))
                                }
                            }
                            is MessageEvent.ContentReplace -> {
                                // 整段替换（Web 自动化站点重渲染 / Markdown 标记回改）：
                                // 覆盖当前段，避免增量模型无法表达的「改写」导致缺字
                                StreamTaskManager.updateContent(streamSid, event.full)
                                withContext(Dispatchers.Main) {
                                    emitStream(streamSid, "content_replace", JSONObject().put("full", event.full))
                                }
                            }
                            is MessageEvent.MessageId -> {
                                if (!isValidServerMessageId(event.id)) {
                                    // DeepSeek 服务端消息 id 必须是 1..u32。file-<uuid> 之类脏值落进
                                    // st.parentMessageId 会让下一轮 parent_message_id 被 normalizeMessageId
                                    // 归一化成 null（服务端开新分支、历史全丢），发给前端则让
                                    // assignMessageIds 的 parseInt 得 NaN、消息树打散。
                                    // DeepSeekApi 已在源头校验，这里是最后一道闸门。
                                    LogStore.w("MSG_ID", "丢弃非法服务端消息 id session=$streamSid id=${event.id}")
                                } else {
                                // 服务端 id 存内部状态（请求/停止都用它）；发给前端的一律换算成本地 id
                                st.parentMessageId = event.id
                                st.streamMessageId = event.id
                                // 同时记下**本轮 user 消息 id**（真实值），供子 Agent fork 用
                                event.requestId?.takeIf { isValidServerMessageId(it) }?.let {
                                    st.lastUserMessageId = it
                                }
                                // B9：把续聊锚点持久化，冷启动/离线时无需再拉整棵历史
                                runCatching {
                                    LocalStore.saveSessionCurrentId(
                                        context, LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE),
                                        streamSid, event.id
                                    )
                                }
                                // 把真实助手消息 id 回传前端，用于维护消息树（重新生成 / 编辑重发）
                                withContext(Dispatchers.Main) {
                                    emitStream(streamSid, "message_id", JSONObject().put("id", toLocalId(streamSid, event.id)))
                                }
                                // 更新已注册任务的 messageId（任务已在 attempt==0 时注册）
                                val task = StreamTaskManager.get(streamSid)
                                if (task != null) {
                                    // 更新 messageId
                                    val updatedTask = task.copy(messageId = event.id)
                                    StreamTaskManager.register(updatedTask)
                                    LogStore.i("STREAM_TASK", "更新流任务 messageId session=$streamSid msgId=${event.id}")
                                } else {
                                    // 防御：如果任务不存在（理论上不会），用旧逻辑注册
                                    if (st.streamJob != null) {
                                        StreamTaskManager.register(
                                            StreamTaskManager.StreamTask(
                                                sessionId = streamSid,
                                                messageId = event.id,
                                                job = st.streamJob!!,
                                                backend = auth.getBackend()
                                            )
                                        )
                                        LogStore.i("STREAM_TASK", "fallback 注册流任务 session=$streamSid msgId=${event.id}")
                                    }
                                }
                                }
                            }
                            is MessageEvent.ToolCall -> {
                                onEventOverride?.invoke(event)
                                LogStore.i("TOOL", "ChatBridge 收到 ToolCall: id=${event.id} name=${event.name}")
                                var id = event.id
                                // 用户已主动停止：不再启动新工具执行，避免「停止后工具还在跑 / 还被触发」。
                                // in-flight 工具由 clearPendingTools 取消协程 + PtcCancellation / killAllForcibly 兜底。
                                if (roundAborted(st)) {
                                    LogStore.w("TOOL", "本轮已作废（用户停止），跳过工具调用: id=${event.id} name=${event.name}")
                                    return@collect
                                }
                                // id 缺失自愈：模型偶尔漏写 id。补一个本轮内唯一、且不撞历史台账的 call_N，
                                // 并记一条面向 LLM 的提示（随结果回传，让它下次显式给 id）。
                                // 不补位的话，空 id 会让 pendingToolJobs/别名映射全部落在同一个 key 上，
                                // 多个无 id 调用互相覆盖、结果错乱。
                                var idFixWarn: String? = null
                                if (id.isBlank()) {
                                    var n = 1
                                    // 用显式 containsKey / containsValue：ConcurrentHashMap 上的
                                    // `in`（contains）语义是 containsValue，会导致这里永远为 false。
                                    while (st.consumedToolCallIds.contains("call_$n") ||
                                        st.pendingToolJobs.containsKey("call_$n") || st.toolCallAlias.containsValue("call_$n")) n++
                                    id = "call_$n"
                                    idFixWarn = "工具调用 id 缺失，已自动补为 $id；下次请为每个 tool_call 显式给定唯一且非空的 id（例如 id: call_1）。"
                                    LogStore.w("TOOL", "工具调用 id 缺失，已补位: $id name=${event.name}")
                                }
                                // 重复判定：本轮已出现（pendingToolJobs 仍挂着首个调用）、跨轮已消费过、
                                // 或历史/缓冲里已有同 id（重启后 consumed 台账为空，必须查历史）。
                                //
                                // 顺序敏感：必须**先判定、后登记**。此前在判定之前就 `add(id)`，
                                // 导致 `consumedToolCallIds.contains(id)` 对刚写入的 id 恒为 true——
                                // 任何 id（含全新 id）第一次出现就被误判为「历史已出现重复」：
                                // 去重开时会拒绝执行全部工具，去重关时每个调用都附一条重复警告。
                                val originalId = id
                                val reuseInTurn = originalId.isNotEmpty() && st.pendingToolJobs.containsKey(originalId)
                                val isDup = originalId.isNotEmpty() && toolCallIdInUse(st, originalId)
                                // 撞号在**入口**就改成唯一 id：否则历史经 addToHistory 改名为 X-r2、
                                // live 仍用 X（或续聊另改 call_gen_1），seed 与 live 永久失配。
                                if (isDup) id = freshToolCallId(st, originalId)
                                // 参数为工具结果信封的自愈提示。
                                //
                                // 判据必须严格：只认 arguments 开头就是信封前缀，
                                // 绝不能用含定界符的松散判据 —— 实测会把涉及协议
                                // 字面量的合法参数全部误杀。
                                val argsHead = event.arguments.trimStart()
                                // 三套协议的信封前缀都要认：行式 tool_result: / DSML ｜｜DSML｜｜ /
                                // JSON {"tool_results":[...]}（McpJson 输出无空格，紧贴前缀）。
                                // 漏掉 JSON 会让模型把上一轮结果当参数回灌进来。
                                val argsIsEnvelope =
                                    argsHead.startsWith("tool_result:") ||
                                        argsHead.startsWith("｜｜DSML｜｜") ||
                                        argsHead.startsWith("{\"tool_results\":")
                                if (argsIsEnvelope) {
                                    val msg = "工具调用被拒绝：arguments 是上一轮的工具结果信封，不是本工具的合法参数。"
                                    val warning = buildToolResult(id, errorResult(msg), streamSid)
                                    if (rejectedThisTurn.add(originalId)) {
                                        if (!st.pendingToolMeta.containsKey(id) && !st.pendingToolJobs.containsKey(id)) {
                                            val rejectedCall = ToolCallData(
                                                id = id, name = event.name, arguments = event.arguments,
                                                batchId = toolBatchId, callIndex = nextCallIndex++,
                                            )
                                            // 落历史时 id 可能被 uniqueToolCallId 改名（撞历史），
                                            // live 批次必须跟着用改名后的 id，否则 seed 重放对不上。
                                            val storedCall = recordRejectedToolHistory(st, streamSid, rejectedCall, warning)
                                            st.rejectedToolCalls.add(storedCall)
                                            st.rejectedToolResults.add(storedCall.id to warning)
                                        } else {
                                            // 本轮同 id 已有正常调用：警告合并到那条调用的结果里（键用原始 id）
                                            st.rejectedToolResults.add(id to warning)
                                        }
                                        LogStore.w("TOOL", "参数为工具结果信封，已拒绝: id=$originalId")
                                    }
                                    return@collect
                                }
                                // 判定完成后才登记：跨轮台账只记录真正消费过的 id，供后续轮次识别复读。
                                if (originalId.isNotEmpty()) st.consumedToolCallIds.add(originalId)
                                if (id.isNotEmpty()) st.consumedToolCallIds.add(id)
                                // 去重开关的两档语义：
                                //  - 开：重复 id 直接**拒绝执行**，把拒绝理由回传 LLM（自愈）；
                                //  - 关：不拦截，**照常执行**，但把重复警告贴到工具输出后面（仍提示 LLM 改唯一 id）。
                                val where = if (reuseInTurn) "本轮内" else "历史已出现"
                                if (auth.isToolDedupEnabled() && isDup) {
                                    val dupMsg = "工具调用被拒绝：id '${originalId}' ${where}重复，重复 id 不会再次执行。" +
                                        "请为每个工具调用分配唯一 id 后重试。"
                                    // 同轮重复：当前批里已有同 id 调用，警告合并到那条结果；
                                    // 跨轮重复：当前批没有这条调用，补上 metadata 才能把拒绝结果送回去。
                                    val warning = buildToolResult(id, errorResult(dupMsg), streamSid)
                                    if (rejectedThisTurn.add(originalId)) {
                                        if (!st.pendingToolMeta.containsKey(id) && !st.pendingToolJobs.containsKey(id)) {
                                            val rejectedCall = ToolCallData(
                                                id = id, name = event.name, arguments = event.arguments,
                                                batchId = toolBatchId, callIndex = nextCallIndex++,
                                            )
                                            // 落历史时 id 可能被 uniqueToolCallId 改名，live 批次跟着用改名后的 id。
                                            val storedCall = recordRejectedToolHistory(st, streamSid, rejectedCall, warning)
                                            st.rejectedToolCalls.add(storedCall)
                                            st.rejectedToolResults.add(storedCall.id to warning)
                                        } else {
                                            st.rejectedToolResults.add(id to warning)
                                        }
                                        LogStore.w("TOOL", "ToolCall id 重复，已拒绝执行: id=$originalId name=${event.name}")
                                    }
                                } else {
                                    val call = ToolCallData(
                                        id = id, name = event.name, arguments = event.arguments,
                                        batchId = toolBatchId, callIndex = nextCallIndex++,
                                    )
                                    st.pendingToolMeta[id] = call
                                    // 捕获本轮思考，供 continueOpenAI 回放 assistant(tool_calls) 时原样发回
                                    // （DeepSeek 思考模式 + function calling 的硬性要求）。
                                    st.pendingToolReasoning = StreamTaskManager.get(streamSid)?.lastThinking ?: ""
                                    // 同轮重复时改用唯一内部键，避免覆盖首个仍挂起的 deferred（两个都会执行）；
                                    // 结果按原始 id 回传（toolCallAlias 映射回原始 id）。
                                    // 入口已撞号改名为唯一 id 时，新 id 本身不会覆盖首个调用，直接用 id。
                                    val internalKey = if (reuseInTurn && id == originalId) {
                                        val k = "${id}#dup${++st.dupKeySeq}"
                                        st.toolCallAlias[k] = id
                                        k
                                    } else id
                                    val deferred = CompletableDeferred<String>()
                                    st.pendingToolJobs[internalKey] = deferred
                                    // 异步执行工具，不阻塞 SSE 消费
                                    // 只把思考落在每批第一张工具卡上：seed 按 batch.first() 取
                                    // assistant(tool_calls) 的 reasoning，逐卡复制会成倍放大日志。
                                    executeToolAsync(
                                        streamSid, call, deferred,
                                        if (call.callIndex == 0) st.pendingToolReasoning else "",
                                    )
                                    // 去重关 + 重复：照常执行，但把警告贴在结果后（提示 LLM 改用唯一 id）。
                                    if (!auth.isToolDedupEnabled() && isDup) {
                                        val warn = "工具调用已照常执行，但 id '${originalId}' ${where}重复。请为每个工具调用分配唯一 id，" +
                                            "否则结果归属可能错乱。"
                                        st.rejectedToolResults.add(id to buildToolResult(id, errorResult(warn), streamSid))
                                        LogStore.w("TOOL", "重复 id 已照常执行并附警告: id=$originalId(实际=$id) name=${event.name}")
                                    }
                                    // id 缺失补位的提示同样随结果回传（无论去重开关），让 LLM 下次显式给 id。
                                    idFixWarn?.let { w ->
                                        st.rejectedToolResults.add(id to buildToolResult(id, errorResult(w), streamSid))
                                        LogStore.i("TOOL", "已回传 id 缺失补位提示: id=$id")
                                    }
                                }
                            }
                            is MessageEvent.Usage -> {
                                // provider 上报的真实 prompt token（route-priced）→ 校准本地启发式估算。
                                // 分母必须用**未校准**口径（rawEstimate*），否则比值恒为 1，校准自我抵消。
                                // 校准放在这里而不是 Done 之后：下一轮发送前阈值就已收敛。
                                //
                                // 例外：DeepSeek 逆向 SSE 只回传总数（accumulated_token_usage），
                                // prompt/completion 拆分是本地估算（providerUsageOnly=true）。用推算值
                                // 校准会把噪声灌进 tokenScale（0.5~3.0、EMA 30%），污染整个压缩阈值体系，
                                // 危害大于看板数字不精确——故跳过校准，看板仍照常记录 total 与估算拆分。
                                val heuristic = contextCompactor.rawEstimateTokens(currentRequest.messages) +
                                    contextCompactor.rawEstimateToolsTokens(currentRequest.tools)
                                if (!event.providerUsageOnly) {
                                    contextCompactor.calibrate(event.promptTokens, heuristic)
                                    // 记录 token 锚点：usage 里的 promptTokens 是「本轮请求
                                    // 全部输入」的权威值，含 system + tools + 此前历史。
                                    // 压缩判定下一轮就能在它之上只估新增部分，不必重算全量。
                                    // 必须记 currentRequest.messages.size 而非当前缓冲长度——
                                    // usage 事件到达时缓冲可能已被 clearPending 动过。
                                    //
                                    // 成本取**不含 tools 的估算**：promptTokens 里已经含 tools 定义，
                                    // 而消费端 `tokens = anchor + tail估算 + extraTokens(工具估算)`——
                                    // 若锚点再带一遍工具估算，工具定义就被重复计入一次（每轮 +工具 tokens，
                                    // 实测可到数万）。后果正是「1M 窗口、才用了几十万就提前压缩」。
                                    // 工具估算走 tokenScale 而同一条请求里 raw 口径未乘，带系数的反推会让
                                    // 误差随系数放大，故这里取不加权的裸值，宁可少扣不可多扣。
                                    val toolsRaw = contextCompactor.rawEstimateToolsTokens(currentRequest.tools)
                                    val anchorAt = currentRequest.messages.size
                                    if (anchorAt <= st.openAIMessages.size) {
                                        st.tokenAnchor = (event.promptTokens - toolsRaw).coerceAtLeast(0)
                                        st.tokenAnchorIndex = anchorAt
                                    }
                                }
                                // Token 看板：捕获本轮用量明细（Usage 事件即落流水，无需等待 Done）
                                tc.prompt = event.promptTokens
                                tc.completion = event.completionTokens
                                tc.reasoning = if (event.reasoningTokens >= 0) event.reasoningTokens else 0
                                tc.cache = event.cacheReadTokens
                                flushTokenFlow(sid = streamSid)
                                // T2：reasoning_tokens 与 cache hit 可观测。
                                // cacheReadTokens>0 即证明 provider 暖缓存被复用——直接验证 A1
                                // 「前缀缓存友好化」是否真命中（字节前缀稳定 ≠ 一定命中，还要看计费口径/路由）。
                                val cacheHit = if (event.cacheReadTokens > 0) " cacheHit=${event.cacheReadTokens}" else ""
                                val reasoning = if (event.reasoningTokens >= 0) " reasoning=${event.reasoningTokens}" else ""
                                if (event.cacheReadTokens > 0) {
                                    LogStore.i("TOKEN", "前缀缓存命中：provider 复用暖缓存 cacheReadTokens=${event.cacheReadTokens}/${event.promptTokens}")
                                } else if (event.cacheReadTokens == 0 && event.promptTokens > 0) {
                                    // 「上游明确回了 0」与「上游没给这个字段（-1）」必须分开记：
                                    // 前者说明前缀确实没被复用（该查是什么让前缀变了），后者只是没这个能力。
                                    // 两者都当成「没命中」写日志，会把「网关不报」误判成「缓存失效」。
                                    LogStore.d("TOKEN", "前缀缓存未命中：cacheReadTokens=0 promptTokens=${event.promptTokens}")
                                }
                                // 最终出站配置和历史的变化由 flushTokenFlow 在裁剪前比较。
                                LogStore.d(
                                    "TOKEN",
                                    "usage: prompt=${event.promptTokens} completion=${event.completionTokens} " +
                                        // Locale.US 固定小数分隔符：默认 locale 为德语/法语区时
                                        // "%.3f" 会输出 "1,234"，日志里的校准系数会被误读成两个字段
                                        "启发式=$heuristic 校准系数=" +
                                        String.format(java.util.Locale.US, "%.3f", contextCompactor.tokenScaleValue) +
                                        reasoning + cacheHit
                                )
                            }
                            is MessageEvent.Done -> {
                                onEventOverride?.invoke(event)
                                onDone(event, myEpoch)
                                // 错误流末尾也会补一个 Done（handleDone 已跳过落盘）：
                                // 有 Error 时不能算「成功收尾」，否则可重试的错误不再重试。
                                if (!erroredThisAttempt) doneThisAttempt = true
                                // Token 看板：本轮请求流水追加（Done 兜底：若 Usage 阶段未落流水则补写）
                                flushTokenFlow(
                                    when {
                                        event.truncated -> "trunc"      // 输出被 max_tokens 截断
                                        tc.overflow -> "over"          // 上下文窗口溢出（压缩后重试）
                                        tc.rateLimited -> "rate"       // 429 限流
                                        else -> "ok"
                                    },
                                    sid = streamSid
                                )
                                pushTokenConfig() // 刷新模型/窗口（首轮前若页面未就绪则此时补齐）
                                return@collect
                            }
                            is MessageEvent.Error -> {
                                erroredThisAttempt = true
                                flushTokenFlow("error", sid = streamSid)
                                val msg = formatError(event.throwable)
                                // 上下文窗口溢出（对齐 deepseek-harness overflow-recovery）：
                                // 置位等待 collect 结束后压缩当前缓冲并重建请求重试，不立即复位 isBusy。
                                val isOverflow = requestRefresher != null &&
                                    ContextCompactor.isContextWindowExceededError(msg) &&
                                    !overflowRecovered
                                if (isOverflow) {
                                    overflowPending = true
                                    tc.overflow = true   // Token 看板：标记本轮为上下文溢出
                                    overflowMsg = msg
                                    LogStore.i("COMPACT", "检测到上下文窗口溢出，等待压缩后重试: ${msg.take(120)}")
                                } else if (isDuplicateToolCallError(msg)) {
                                    // 上游 400 `duplicate tool call ID xxx`：报文里有两个同 id 的 tool_call，整单被拒。
                                    // 不在这里修的话，这条同 id 条目已随上一条 assistant 消息写进缓冲/历史，
                                    // **每轮重发、永久 400**（与「两个 null id」是同一类线上事故，只是这次 id 非空）。
                                    // 就地改写 + 一次性重试；修完仍报错说明是别的来源，按普通错误交后续收尾。
                                    val healed = attempt < retryMax && dedupeToolCallIds(st, msg)
                                    if (healed) {
                                        healedToolCallRetry = true
                                        // ⚠️ 必须重建当前请求：currentRequest 是起流前的快照，
                                        // 只改缓冲不重取 = 重试仍把旧的重复 id 报文原样再发一次，
                                        // 上游再次 400，自愈形同虚设（真机现场 oa-9089d62f）。
                                        requestRefresher?.let { currentRequest = it.invoke() }
                                        LogStore.w("OPENAI", "上游报重复 tool call id，已就地改写，本轮按未出错重试: ${msg.take(160)}")
                                    } else {
                                        LogStore.e("OPENAI", "消息序列含重复 tool call id，本地无法再修，本轮放弃: ${msg.take(160)}")
                                        withContext(Dispatchers.Main) {
                                            emitStream(streamSid, "error", JSONObject().put("message", msg))
                                        }
                                        st.isBusy = false
                                        st.isRegenerating = false
                                    }
                                    // 注意：这里**不能**用 continue@attemptLoop —— 标签在本循环体外层，
                                    // Kotlin 不允许跨循环边界跳转（编译期即报错）。
                                    // 修复成功时**不置 overflowPending / rateLimited**，collect 正常结束后
                                    // 落到下方分支的 `else -> break`，回到上层 while 立即重发一次。
                                } else {
                                    // 统一判定（含网络抖动 / 5xx / 超时），不再只看 429。
                                    val kind = com.mcp.core.llm.TransientFailures.classify(
                                        msg, (event.throwable as? OpenAIException)?.httpCode ?: 0,
                                    )
                                    rateLimited = kind == com.mcp.core.llm.FailureKind.RATE_LIMIT
                                    val retryable = com.mcp.core.llm.TransientFailures.isRetryable(
                                        msg, (event.throwable as? OpenAIException)?.httpCode ?: 0,
                                    )
                                    if (retryable) retryableThisRound = true
                                    if (rateLimited) tc.rateLimited = true   // Token 看板：标记本轮为 429 限流
                                    if (retryable && attempt < retryMax) {
                                        LogStore.i("TOOL", "限流重试 ($attempt/$retryMax), ${retryIntervalMs}ms 后重试")
                                        // 非终态通告：绝不能发 error，否则前端会复位「停止」按钮并清空 currentAi
                                        withContext(Dispatchers.Main) {
                                            emitStream(streamSid, "retry", retryWaitPayload(kind.wireReason(), attempt, retryMax, retryIntervalMs))
                                        }
                                    } else {
                                        withContext(Dispatchers.Main) {
                                            emitStream(streamSid, "error", JSONObject().put("message", msg))
                                        }
                                        st.isBusy = false
                                        st.isRegenerating = false
                                    }
                                }
                            }
                        
                        else -> {}}
                    }
                    // stream.collect 正常完成（可能 SSE 流已读完），但用户可能已点击停止
                    // 代号已变 = 用户停掉本轮后又发了新一轮：状态归新一轮管，本轮直接退出。
                    // 绝不能在这里发 stopped —— 前端会把**新一轮**的气泡/按钮一起刷掉。
                    if (st.roundEpoch != myEpoch) {
                        LogStore.w("STOP", "collect 收尾时轮次已被取代，跳过 stopped session=$streamSid")
                        return@body
                    }
                    if (st.isStopping) {
                        LogStore.i("STOP", "收尾-A stream.collect 正常完成后检测到本轮已作废（停止），发送 stopped 事件 sid=$streamSid")
                        // 整段收尾必须 NonCancellable：本协程可能已被 stopStream cancel，
                        // 收尾步骤（回填工具结果 / 定稿 / 发 stopped）任一被取消都会让前端卡住。
                        withContext(NonCancellable) {
                        // 顺序：先定稿前缀，再发 stopped。
                        // 前端的 stopped 处理器会执行 `pendingRegen = null; pendingEditIds = null`，
                        // 而定稿过程（OpenAI 后端）要合成 message_id —— 必须先到，
                        // 否则 assignMessageIds 退回「用 lastId 反推 uId = aId - 1」的分支，
                        // 而重新生成/编辑重发后的 id 并不连续，会把新回复挂到错误的父节点下
                        // （表现为刚生成的半截回复直接不可见）。
                        // 先给被中断的工具回填「已停止」结果，再定稿、再发 stopped：
                        // 回填必须在 stopped 之前，否则前端 currentAi 已清空，卡片找不到。
                        emitStoppedToolResults(st, streamSid)
                        finalizeStoppedPrefix(streamSid)
                            if (emitStoppedOnce(streamSid, st)) {
                                LogStore.i("STOP", "收尾 已发 stopped（本轮首次）sid=$streamSid")
                            } else {
                                LogStore.i("STOP", "收尾 跳过重复 stopped（兜底已发过）sid=$streamSid")
                            }
                            LogStore.i("STOP", "收尾-A2 已发 stopped 事件 sid=$streamSid")
                            // 定稿那条半截回复的 id 排在 stopped 之后补发（理由见 emitStoppedPrefixId）。
                            emitStoppedPrefixId(streamSid)
                        }
                        st.isBusy = false
                        st.isStopping = false
                        st.isRegenerating = false
                        st.streamJob = null
                        st.streamMessageId = null
                        LogStore.i("STOP", "收尾-A3 状态已复位（busy=false）sid=$streamSid")
                        return@body
                    }
                } catch (e: Exception) {
                    // 代号已变 = 停掉本轮后用户又发了新一轮：状态与事件都归新一轮管。
                    // 本轮不再发 stopped（会把新气泡刷掉），也不复位新一轮的 isBusy。
                    if (st.roundEpoch != myEpoch) {
                        LogStore.w(
                            "STOP",
                            "catch 收尾时轮次已被取代，跳过收尾 session=$streamSid cause=${e::class.simpleName}",
                        )
                        return@body
                    }
                    if (st.isStopping) {
                        // 用户主动停止：不报错误，通知前端收尾（气泡定格 + 按钮复位）
                        // 整段收尾必须包在 NonCancellable 里：本协程正是被 stopStream cancel 的，
                        // 裸 suspend（emitStoppedToolResults 内的 withContext(Dispatchers.Main) 已自行 NonCancellable）
                        // 之外的挂起点都会立刻抛 CancellationException，导致 stopped 事件发不出去、
                        // 前端按钮停在红色停止态不反转。
                        LogStore.i("STOP", "收尾-B catch 到异常(${e::class.simpleName})，检测到 isStopping，发送 stopped 事件 sid=$streamSid")
                        withContext(NonCancellable) {
                            // 先给被中断的工具回填「已停止」结果，再定稿、再发 stopped：
                            // 回填必须在 stopped 之前，否则前端 currentAi 已清空，卡片找不到。
                            emitStoppedToolResults(st, streamSid)
                            // 先定稿再发 stopped，理由同上：定稿内含 OpenAI 后端合成的 message_id，
                            // 必须赶在前端清掉 pendingRegen / pendingEditIds 之前送达。
                            finalizeStoppedPrefix(streamSid)
                            if (emitStoppedOnce(streamSid, st)) {
                                LogStore.i("STOP", "收尾 已发 stopped（本轮首次）sid=$streamSid")
                            } else {
                                LogStore.i("STOP", "收尾 跳过重复 stopped（兜底已发过）sid=$streamSid")
                            }
                            LogStore.i("STOP", "收尾-B2 已发 stopped 事件 sid=$streamSid")
                            // 定稿那条半截回复的 id 排在 stopped 之后补发（理由见 emitStoppedPrefixId）。
                            emitStoppedPrefixId(streamSid)
                        }
                        // 唤醒在途标记必须一起放开：卡住的话之后所有回执都叫不醒模型。
                        st.autoWakeInFlight.set(false)
                        st.isBusy = false
                        st.isStopping = false
                        st.isRegenerating = false
                        st.streamJob = null
                        st.streamMessageId = null
                        LogStore.i("STOP", "收尾-B3 状态已复位（busy=false）sid=$streamSid")
                        return@body
                    }
                    // 如果 handleDone 已处理完成（isBusy=false），忽略后续异常，防止覆盖 done 内容
                    if (!st.isBusy && st.streamJob == null) {
                        LogStore.w("STOP", "忽略异常(${e::class.simpleName})，handleDone 已完成处理: ${e.message?.take(100)}")
                        st.isStopping = false
                        st.isRegenerating = false
                        return@body
                    }
                    val msg = formatError(e)
                    // 上下文窗口溢出异常 → 与 Error 帧同一路径：压缩后重试
                    val isOverflow = requestRefresher != null &&
                        ContextCompactor.isContextWindowExceededError(msg) &&
                        !overflowRecovered
                    if (isOverflow) {
                        overflowPending = true
                        tc.overflow = true   // Token 看板：标记本轮为上下文溢出
                        overflowMsg = msg
                        LogStore.i("COMPACT", "检测到上下文窗口溢出异常，等待压缩后重试: ${msg.take(120)}")
                    } else {
                        // 判据统一走 TransientFailures：早先这里只认「限流」，
                        // 于是「连接被上游提前关闭」这类网络抖动被判成致命错误直接上屏，
                        // 而同一个错误在 OpenAICompatEndpoint 里却是可重试的（口径不一致）。
                        val kind = com.mcp.core.llm.TransientFailures.classify(msg)
                        rateLimited = kind == com.mcp.core.llm.FailureKind.RATE_LIMIT
                        val retryable = com.mcp.core.llm.TransientFailures.isRetryable(msg)
                        retryableThisRound = retryable
                        if (rateLimited) tc.rateLimited = true   // Token 看板：标记本轮为 429 限流
                        if (!retryable || attempt >= retryMax) {
                            withContext(Dispatchers.Main) {
                                emitStream(streamSid, "error", JSONObject().put("message", msg))
                            }
                            st.isBusy = false
                            st.isRegenerating = false
                            st.streamJob = null
                            st.streamMessageId = null
                        } else {
                            // 异常路径的重试此前**完全静默**（前端只看到按钮卡住，没有任何提示）：
                            // 同样补一条非终态 retry，让前端显示倒计时并保持「停止」可点。
                            // reason 按类别给，别一律写 rate_limit —— 前端文案会跟着变。
                            withContext(Dispatchers.Main) {
                                emitStream(streamSid, "retry", retryWaitPayload(kind.wireReason(), attempt, retryMax, retryIntervalMs))
                            }
                        }
                    }
                }
                // 成功收尾（Done 已处理）：**必须退出整个重试循环**，否则外层 while 会把
                // 同一份请求再发一遍（见 doneThisAttempt 的说明）。
                if (doneThisAttempt) {
                    break@retryLoop
                }
                // 上下文窗口溢出恢复：压缩当前缓冲并重建请求后重试（每轮最多一次）
                if (overflowPending && requestRefresher != null) {
                    if (attempt >= retryMax) {
                        // 已到重试上限：保留原始溢出错误，复位状态
                        overflowPending = false
                        withContext(Dispatchers.Main) {
                            emitStream(streamSid, "error", JSONObject().put("message", overflowMsg ?: "上下文窗口溢出"))
                        }
                        st.isBusy = false
                        st.isRegenerating = false
                        break@retryLoop
                    }
                    // DeepSeek：溢出恢复前从本地历史播撒 openAIMessages（正常流程未填充）
                    if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
                        seedOpenAIMessagesForDeepSeek(streamSid, st)
                    }
                    val compacted = withContext(Dispatchers.IO) {
                        forceCompactForOverflow(
                            streamSid, st,
                            extraTokens = estimateToolsTokens(modelTools(streamSid)),
                        )
                    }
                    if (compacted) {
                        // DeepSeek：溢出恢复后做 session rotation（服务端旧会话仍满，必须换新会话）
                        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
                            val token = auth.getToken()
                            if (token != null) {
                                runCatching {
                                    val newSession = com.mcp.deepseek.DeepSeekApi.createSession(token)
                                    // 与前置压缩轮转同一条落盘路径：记住新会话 id + 推进 id 偏移 + 作废旧锚点
                                    persistRotation(streamSid, st, newSession)
                                    LogStore.i("COMPACT", "溢出恢复 session rotation: → 服务端 $newSession")
                                }
                            }
                        }
                        currentRequest = requestRefresher.invoke()
                        tc.categories = contextCompactor.rawEstimateTokensByCategory(currentRequest.messages, currentRequest.tools)
                        overflowRecovered = true
                        overflowPending = false
                        LogStore.i("COMPACT", "上下文溢出压缩完成，重试 ($attempt/$retryMax)")
                        withContext(Dispatchers.Main) {
                            emitStream(streamSid, "compacting", JSONObject().put("message", "上下文已满，已压缩，正在重试…"))
                        }
                    } else {
                        // 压缩失败：保留原始溢出错误
                        overflowPending = false
                        withContext(Dispatchers.Main) {
                            emitStream(streamSid, "error", JSONObject().put("message", overflowMsg ?: "上下文窗口溢出，且压缩失败"))
                        }
                        st.isBusy = false
                        st.isRegenerating = false
                        break@retryLoop
                    }
                } else if (retryableThisRound && attempt < retryMax) {
                    // 重试等待必须可被「停止」打断：这段 delay 在 try/catch 之外，
                    // 被 stopStream 取消时会抛 CancellationException 直接掀掉整条协程，
                    // 前端收不到 stopped → 按钮永远停在「停止」态。显式接住并走停止收尾。
                    val aborted = try {
                        delay(retryIntervalMs)
                        false
                    } catch (e: CancellationException) {
                        LogStore.i("STOP", "收尾-C 限流重试等待中被停止，发送 stopped 事件 sid=$streamSid")
                        true
                    }
                    if (aborted) {
                        withContext(NonCancellable) {
                            emitStoppedToolResults(st, streamSid)
                            finalizeStoppedPrefix(streamSid)
                            if (emitStoppedOnce(streamSid, st)) {
                                LogStore.i("STOP", "收尾 已发 stopped（本轮首次）sid=$streamSid")
                            } else {
                                LogStore.i("STOP", "收尾 跳过重复 stopped（兜底已发过）sid=$streamSid")
                            }
                            LogStore.i("STOP", "收尾-C2 已发 stopped 事件 sid=$streamSid")
                            // 定稿那条半截回复的 id 排在 stopped 之后补发（理由见 emitStoppedPrefixId）。
                            emitStoppedPrefixId(streamSid)
                        }
                        st.isBusy = false
                        st.isStopping = false
                        st.isRegenerating = false
                        st.streamJob = null
                        st.streamMessageId = null
                        return@body
                    }
                } else if (healedToolCallRetry && attempt < retryMax) {
                    // 本地自愈成功：什么都不做，落回 attemptLoop 再发一次（原语义）。
                } else {
                    // 致命错误 / 重试耗尽：退出整个重试循环，不再重复发送。
                    break@retryLoop
                }
                }   // ← attemptLoop（本地自愈重试，见 duplicate tool call ID 分支）
            }
            // 走到这里说明本轮是「重试耗尽 / 非重试错误」收场：既没经过 done 的定稿
            // （定稿会 clearTruncateRollback），也没经过停止收尾（finalizeStoppedPrefix 会 clear）。
            // 于是凡还挂着回滚点的，都是「重新生成 / 编辑重发」失败——把截断撤销，
            // 让原回复回到页面上，否则用户点一次「重新生成」失败就永久丢掉它。
            if (st.truncateRollback != null) {
                runCatching { rollbackTruncateIfAny(st, streamSid) }
                    .onFailure { LogStore.w("MSG_ID", "失败回滚出错 session=$streamSid: ${it.message}") }
            }
            }   // ← run body@：本轮起流的整段逻辑（return@body = 结束本轮）
            }   // ← withContext(NonCancellable)：起流协程整体不可取消，停止靠 isStopping 协作
        }
    }

    /**
     * 把异常格式化为**用户可操作**的错误信息（兼容 OpenAI / DeepSeek 异常）。
     *
     * ⚠️ 原文必须完整保留在前面：[ContextCompactor.isContextWindowExceededError] 对这段文本做
     * `contains` 匹配（CONTEXT_OVERFLOW_PATTERNS 全是英文短语），追加指引不影响它，
     * 但**覆盖或改写**原文会破坏上下文溢出恢复路径。
     *
     * 此前兜底是 `t.message ?: t.toString()` —— message 为 null 时把
     * SocketTimeoutException / NullPointerException 这类**内部类名**直接显示给用户。
     */
    private fun formatError(t: Throwable): String {
        // 状态码 <= 0 表示「根本没拿到 HTTP 状态码」（握手失败、连接被拒、读写超时…），
        // 这时拼成「HTTP -1: …」只会让人以为服务端返回了 -1 —— 实际并不存在这个状态码。
        // 只保留正文。
        val raw = when (t) {
            is OpenAIException -> if (t.httpCode > 0) "HTTP ${t.httpCode}: ${t.message}" else t.message
            is DeepSeekException -> if (t.httpCode > 0) "HTTP ${t.httpCode}: ${t.message}" else t.message
            else -> t.message
        }
        if (raw.isNullOrBlank()) {
            // 兜底也要说人话：异常没有 message 时，把类型名与调用栈第一帧带出来。
                // 用户据此就能对上日志页那一条，而不是拿一句「后端未提供原因」去猜。
                // 历史：早先直接把类名甩给用户，后来改成这句空话 —— 两种都没帮上忙。
                val where = t.stackTrace.firstOrNull()
                    ?.let { "，位置 ${it.fileName ?: "?"}:${it.lineNumber}" } ?: ""
                LogStore.e("ERROR", "无消息异常 " + t::class.java.name + where)
                // 无 message 的异常（EOFException 是典型）正是最该说人话的一类，
                // 所以也走同一张原因表；真认不出来时才退回「类名 + 行号 + 日志页」。
                val briefNoMsg = briefCause("", t, httpCodeOf(t))
                return if (briefNoMsg == "请求失败") {
                    "$briefNoMsg（" + t::class.java.simpleName + where + "），详情见日志页。"
                } else {
                    briefNoMsg
                }
        }
        val hint = httpGuidance(t)
        // 气泡第一行只给一句人话原因，原文压到「详情」。
        // 用户的原话是「你这些描述都是英文，而且没直接说明原因」——
        // 四层 emoji 链式英文（error decoding response body → … → os error 110）
        // 对用户等于零信息，但它对排障仍有价值，所以原样保留在后面而不是删掉。
        val tail = mutableListOf<String>()
        if (hint.isNotBlank()) tail.add(hint)
        tail.add("详情：$raw")
        return (listOf(briefCause(raw, t, httpCodeOf(t))) + tail).joinToString("\n")
    }

    /**
     * 常见网络 / 上游故障的**一句话中文原因**（高频在前，先命中先返回）。
     *
     * 只换措辞，不参与「能不能重试」的判定 —— 判定仍只走 [com.mcp.core.llm.TransientFailures]
     *（那边认的是英文原文，所以原文一句都不能丢，由调用方作为「详情」附在后面）。
     */
    private fun briefCause(raw: String, t: Throwable, code: Int): String {
        // 有状态码的先按状态码说事：比任何关键词都准。
        when (code) {
            in 500..599 -> return "服务端错误（HTTP $code）"
            429 -> return "请求过于频繁（HTTP 429）"
            401, 403 -> return "鉴权未通过（HTTP $code）"
            404 -> return "接口地址不存在（HTTP 404）"
            413 -> return "请求体过大（HTTP 413）"
        }
        val m = raw.lowercase()
        return when {
            // 中转网关（reqwest 栈）等最终模型超时后把自己的 errno 原文透传上来：
            // os error 110 = Linux ETIMEDOUT。用户这边网络其实是好的。
            m.contains("os error 110") || m.contains("timed out") ||
                m.contains("timeout") || t is java.net.SocketTimeoutException -> "上游请求超时"
            // 响应体读到一半连接没了（gzip/分块解码时缺字节），okio 侧就是 EOFException。
            m.contains("error decoding response body") || m.contains("error reading a body") ||
                m.contains("unexpected end of stream") || m.contains("premature close") ||
                m.contains("error sending request") || t is java.io.EOFException ->
                "上游返回的数据不完整（解码失败）"
            t is java.net.UnknownHostException -> "域名解析失败"
            t is java.net.ConnectException -> "连不上后端"
            else -> "请求失败"
        }
    }

    /** 取出异常携带的 HTTP / 业务状态码；拿不到（拒绝、握手失败、读写超时）时为 0。 */
    private fun httpCodeOf(t: Throwable): Int = when (t) {
        is OpenAIException -> t.httpCode
        is DeepSeekException -> t.httpCode
        else -> 0
    }

    /** 按 HTTP 状态码给终端用户一条「下一步该做什么」（对齐 CapabilitySeam 的权限提示范式）。 */
    private fun httpGuidance(t: Throwable): String = when (val code = when (t) {
        is OpenAIException -> t.httpCode
        is DeepSeekException -> t.httpCode
        else -> 0
    }) {
        401, 403 -> "提示：请检查「设置 → 后端」里的 API Key / 后端地址与该密钥的权限是否匹配。"
        404 -> "提示：请求地址不存在。请检查 Base URL 是否多写了路径段（如误加 /v1 之后的资源名）。"
        413 -> "提示：请求体过大。请减少上下文长度或附件大小。"
        429 -> "提示：请求过于频繁或额度已用尽。请稍后重试，或在设置里更换模型。"
        in 500..599 -> "提示：服务端错误。可稍后重试；若持续出现请更换模型或后端。"
        else -> if (t is java.net.SocketTimeoutException ||
            t is java.net.UnknownHostException ||
            t is java.net.ConnectException
        ) {
            "提示：网络不可达。请确认设备联网、代理设置正确，以及后端地址在当前网络下可访问。"
        } else ""
    }

    /**
     * 构造 OpenAI 兼容后端的请求：维护无状态消息缓冲（system + 历史 + 当前用户消息），
     * 并附带工具定义（原生 function calling）。每次调用会向缓冲追加一条 user 消息。
     * @return 请求本身 + 溢出恢复用重建函数（用压缩后的当前缓冲重建等价请求）。
     */
    @Suppress("LongParameterList")   // 参数都是「本轮随信内容」，拆成 data class 只会多一层转手
    private suspend fun openAIRequest(sid: String,
        userContent: String,
        thinking: Boolean,
        imageUrls: List<String> = emptyList(),
        /** 本轮要交给模型的**文档**本地路径（PDF / docx / pptx …），与图片是两条独立通道。 */
        documentPaths: List<String> = emptyList(),
    ): Pair<LLMRequest, () -> LLMRequest> {
        val st = stateFor(sid)
        // 本轮提问轮同样是「插话的发送轮」：队列里还挂着的几句在这一刻被领走，
        // 与工具续聊走**同一条**处理（claimSteeringInto：先落成历史消息 + 写日志，再进本轮请求）。
        // 旧实现只把它塞进请求快照、历史一个字不写，于是任何一次 seed 都会让它凭空消失；
        // 快照也因此不再承担「待回执」职责 —— 回执在领取成功后就地发出。
        st.steerRound.clear()
        val roundExtras = mutableListOf<com.mcp.llm.ChatMessage>()
        claimSteeringInto(st, sid, roundExtras)
        // 快照保留 claimSteeringInto 记下的那几条，交给本轮收尾路径消费：
        // 请求正常发出 → handleDone 不再需要它们（已在历史里）；
        // 请求半途被停止/失败丢掉 → persistSteerRoundToHistory 兜住落盘，一句话都不会只剩在内存里。
        // 上一轮工具期登记、但没走到续聊就被打断的注入图：新提问轮开始即作废。
        // 图的语义是「本轮工具结果的附图」，跨轮滞留只会让模型看到来历不明的旧图。
        com.mcp.VisionImageInbox.clear(sid)
        if (st.openAIMessages.isEmpty() || st.openAIMessages.firstOrNull()?.role != "system") {
            st.openAIMessages.clear()
            invalidateTokenAnchor(st)
            // 首条 system = 逐字节稳定的缓存前缀根基。断点只在 promptCacheEnabled 打开时
            // 才序列化出去；真正的缓存由上游按内容前缀自动完成（DeepSeek / OpenAI 都如此），
            // 命中与否看响应 usage 的 cached 字段，见 docs/prefix-cache.md。
            st.openAIMessages.add(
                com.mcp.llm.ChatMessage(
                    role = "system",
                    content = buildOpenAISystemContent(sid),
                    cacheControl = EPHEMERAL_CACHE_CONTROL
                )
            )
        }
        // 变化段（待办 / 操作记录）逐轮刷新：无状态缓冲是增量的（上一轮的 assistant / tool
        // 已在缓冲里），若只在 seed 时插一次，之后每轮都读不到最新的待办。
        //
        // 只做**就地重写**，不再整份重建：首条 system 是稳定前缀，变化段固定在缓冲末尾，
        // 重写它等于只换一条短消息。旧实现在这里 clear + addAll 整份缓冲，等于每发一条消息
        // 都把上下文重建一次 —— 压缩事务的稳定性复检（快照与当前缓冲必须一致）于是频繁判成
        // 「上下文已变化」，压缩白跑一轮、下一轮再来一次，日志里就是「压完接着压」。
        //
        // 锚点（tokenAnchor）必须原样保住：它记的是「下标 N 之前的消息共多少 token」，
        // 只换末尾那一条的内容不会推翻这个对应关系；作废它反而让压力退回纯字符估算，越发不准。
        //
        // ⚠️ 刷新点必须在**本轮提问与插话都追加之后**（见下方 visionCursor 那里）：
        // 易变段要从「历史末尾」挪到新的末尾，挪早了它后面又会多出消息，等于没挪。
        // 空正文的这一轮不追加 user 条目：它的提问已经在缓冲尾部（见 sendBufferedUserTurn），
        // 再追加一条空的，模型会看到「用户说了句空话」，历史/缓存前缀也会多一条噪声。
        if (userContent.isNotBlank() || imageUrls.isNotEmpty()) {
            // localId = 这条提问在历史里的本地 id（按正文反查）。seedOpenAIMessages 给历史派生的
            // 条目也带 localId，adoptSteerOrphansFromBuffer 才能分清「缓冲里哪些 user 已经落过盘」。
            // 缺了它，本轮带图的消息会被当成「历史里缺的插话」在 seed 之后**再追加一遍**（图也再来）。
            st.openAIMessages.add(
                com.mcp.llm.ChatMessage(
                    role = "user",
                    content = userContent,
                    imageUrls = imageUrls.ifEmpty { null },
                    // 文档同理：不进 imageUrls（那是图片通道），单独标在消息上，
                    // 由 OpenAIClient 在发送前统一上传换 file_id。
                    documentPaths = documentPaths.ifEmpty { null },
                    localId = synchronized(historyLock) {
                        st.history.lastOrNull { it.isUser && it.content.startsWith(userContent.take(64)) }?.id
                            ?.takeIf { it.isNotEmpty() }
                    },
                )
            )
        }
        // 插话（若有）紧跟在提问之后：它们此刻已经是历史里位于该提问之后的连续 user 消息，
        // 顺序与 seed 从历史派生的顺序一致（否则下一轮重放出来的顺序会和本轮看到的不同）。
        if (roundExtras.isNotEmpty()) {
            st.openAIMessages.addAll(roundExtras)
            // 回执气泡：用户那几句话此刻**确实**在这一份请求里（落盘已完成，见 claimSteeringInto）。
            // emitLocalUserId 是 suspend（切主线程投递 user_id 事件），本函数是 suspend 函数，可以直接 await。
            for (m in roundExtras) {
                m.localId?.let { emitLocalUserId(sid, it) }
            }
            emitSteerBubbles(sid)
        }
        // 本轮登记水位 = 此刻缓冲末尾下标。read_image 登记原图时带上它，续聊只排空
        // 「水位 ≤ 本值」的图（见 VisionImageInbox.drain），于是「本轮登记的图必属于本轮、
        // 不属于本轮的旧图必被丢弃」成为结构保证，不再依赖「登记的图总会被下一次续聊排空」
        // 这种时序假设。图的语义是**本轮附件**（随本轮请求发一次），不是留给下一轮的内容。
        //
        // 取值必须在**提问消息入缓冲之后**：会话首轮时缓冲里只有 system，若此刻取 size=1，
        // 而续聊时缓冲已涨到 5 条，整轮登记的图都会被判成「上一轮的旧图」直接丢弃 ——
        // 图不是没附上，而是被自己扮成旧图扔了（这正是原实现「登记了却谁也没见过图」的一条成因）。
        //
        // 下界取本轮提问的终点：水位是单调的，「本轮」从这一次提问开始，后续续聊的缓冲只会更长。
        // 与上一轮的旧值取并集（不取更小的值），是为了让「本轮」跨越多批续聊时始终自洽。
        st.visionCursor = maxOf(st.visionCursor, st.openAIMessages.size)
        // ── 轮间最小间隔：等上游把上一轮的尾部写进缓存 ──────────────────
        //
        // 真机实测（会话 c821c77c，259 轮）：相邻两轮间隔 <2s 时，上一轮最后
        // 一两个 tool 结果（约 15K token）必然未命中，缺口中位 15,371；
        // 间隔 ≥3s 的轮次缺口 <1K。缺口永远落在 `tool` 消息上、每轮落点不同，
        // 是「尾部还在落盘」的形态，不是我们改坏了前缀。
        //
        // 代价明确：每轮最多多等 2 秒。259 轮 × 2s ≈ 8 分钟总时长，
        // 换回约 0.5 个百分点的输入成本。这是全项目唯一「用等待换命中率」的地方。
        //
        // 只对**同一会话的连续轮次**生效：换会话、冷启动时 lastRequestCompletedAt=0，
        // 不会平白拖慢首轮。
        //
        // ── 间隔按前缀规模动态调整 ────────────────────────────────────
        //
        // 固定 2500ms 只够写 20 万 token 级别的前缀。真机实测（会话 c821c77c）：
        // 35 万 token 的前缀在 2.5s 间隔下，新建缓存连续 5 轮跟不上（seq 4867-4875），
        // 命中率一路 3% / 2.7% / 2.7% / 99.6% / 2.7% / 6.9%，直到 4876 才恢复。
        //
        // 大前缀写盘耗时与 token 数近似线性，所以间隔也按档位抬：
        //   20 万以下 2.5s（原值）、40 万以下 4s、40 万以上 6s。
        // 代价是每轮多等几秒，收益是「新前缀有机会写完」—— 比事后重算 35 万便宜得多。
        val minGapMs = dynamicGapMs(st.lastPromptTokens) + st.cacheWriteExtraMs
        val wait = cacheWriteGapMs(st)
        if (wait > 0) {
            LogStore.d(
                "CACHE",
                "轮间间隔不足 ${wait}ms，补足到 ${minGapMs}ms 再发 " +
                    "session=$sid lastPrompt=${st.lastPromptTokens}"
            )
            kotlinx.coroutines.delay(wait)
        }
        // 变化段（待办 / 操作记录 / 记忆索引）刷到缓冲**末尾**：它必须排在本轮提问与插话之后，
        // 否则下一轮开头会多出一段上一轮没有的内容，前缀从那里断掉。
        // 缓存按内容前缀匹配，一段变化只废它自己及其之后 —— 排末尾时「之后」什么都没有，
        // 前面整段 system 与历史照常命中（详见 rewriteVolatileInPlace 的 KDoc）。
        rewriteVolatileInPlace(st, sid)
        val tools = modelTools(sid)
        // 发送前压缩：工具定义估算计入压力（tools 每次请求全量携带），先剪枝，仍超阈值时 LLM 摘要并替换
        compactOpenAIIfNeeded(sid, st, extraTokens = estimateToolsTokens(tools))
        val cfg = LLMConfig(
            sessionId = st.serverSessionId ?: sid,
            model = modelFor(sid),
            // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
            baseUrlOverride = profileFor(sid)?.baseUrl,
            apiKeyOverride = profileFor(sid)?.apiKey,
            temperature = auth.getOpenAITemperature(),
            maxTokens = auth.getOpenAIMaxTokens(),
            stream = true,
            thinkingEnabled = thinking
        )
        // 提问轮不排空图箱：本轮还没有任何工具结果，任何已登记的图都属于「后面那一批」。
        // 这里的快照就是缓冲本身，附图由工具续聊（continueOpenAI）在真带上图之后盖章。
        //
        // ⚠️ 出站前必须校验**这一轮的提问真的在请求里**：缓冲可能刚被任何一条 seed 路径重建过
        // （切会话 / 读盘补种 / 压缩），一旦这条 user 被覆盖或漏掉，模型收到的是上一句提问，
        // 表现就是「我发第 6 次，它回第 5 次」。这里把它钉死：缺什么就补什么（正文、图片），
        // 不是兜底——请求里带着用户没说过的话才是更大问题，反过来「用户说了却没带」同样不可接受。
        fun promptSnapshot(): MutableList<com.mcp.llm.ChatMessage> {
            val msgs = st.openAIMessages.toList().toMutableList()
            val lastUserIdx = msgs.indexOfLast { it.role == "user" }
            val thisTurnPresent = lastUserIdx >= 0 &&
                (msgs[lastUserIdx].content ?: "").trim() == userContent.trim()
            if (!thisTurnPresent) {
                LogStore.w(
                    "OPENAI",
                    "请求里没有本轮提问，已补到缓冲尾部 session=$sid 本轮=${userContent.take(30)}" +
                        " 缓冲末条 user=${msgs.getOrNull(lastUserIdx)?.content?.take(30) ?: "<无>"}"
                )
                // 同一份历史派生出来的图（seed 还原的 + 本轮传进来的），一起补齐。
                val imgs = if (imageUrls.isNotEmpty()) imageUrls else null
                msgs.add(
                    com.mcp.llm.ChatMessage(
                        role = "user",
                        content = userContent,
                        imageUrls = imgs,
                        documentPaths = documentPaths.ifEmpty { null },
                    )
                )
            } else if (imageUrls.isNotEmpty() && msgs[lastUserIdx].imageUrls.isNullOrEmpty()) {
                // 正文对上了但图丢了（缓冲里的那条是 seed 出来、图片文件读不到或旧版本写入的）：
                // 用本轮手里真实的 data URL 补上，别让模型对着一张空气作答。
                LogStore.w("OPENAI", "本轮提问缺图，已用本轮附件补上 session=$sid 张数=${imageUrls.size}")
                msgs[lastUserIdx] = msgs[lastUserIdx].copy(imageUrls = imageUrls)
            }
            val firstUser = msgs.indexOfFirst { it.role == "user" }
            if (firstUser >= 0 && msgs[firstUser].onStaleDocumentIds == null) {
                msgs[firstUser] = msgs[firstUser].copy(
                    onStaleDocumentIds = { pathToId -> onStaleDocumentIds(sid, pathToId) },
                )
            }
            return msgs
        }
        val promptMessages = promptSnapshot()
        LogStore.i("OPENAI", "构造请求: messages=${promptMessages.size} tools=${tools?.size ?: 0} model=${cfg.model}")
        // ── 出站前校正：易变段必须独立成条，不能嵌在首条 system 里 ────────
        //
        // 真机实测（本会话 oa-94aa2c12）：记忆索引被拼在首条 system 的下标 23207 处，
        // 于是「存一条记忆」= 首条 system 从 27075 涨到 27091（+16 字节），
        // 其后 59438 token 的历史整段失去缓存，该轮命中率 14.7%（seq 1791）。
        //
        // 设计本意是「索引进易变段、追加在历史末尾」（见 syncVolatileSection），但那条路只在
        // 「内容变了」时插一条，而拼进首条 system 的这份是组包器顺手带出来的 —— 两条路各写一半。
        // 与其猜是哪一半漏了，不如在**唯一出站口**上做一次位置校正：幂等，内容没动时零副作用。
        // 压缩后延迟重建 system 头（dsh deferred-system-compaction）：
        // 压缩只置位标记，真正重建留到这里 —— 这一次请求本来就要重算（前缀已断），
        // 顺带把 system 头换成当前活跃来源的最新版，代价为零。
        rebuildSystemHeadIfPending(st, sid)
        val stable = volatileOutboundSurface(promptMessages, sid)
        warnIfStablePrefixCollapsed(st, sid, stable)
        val request = LLMRequest(stable, tools, cfg, documentPaths = documentPaths)
        // 溢出/重复 id 修复后必须从**当前缓冲**重建，才能把压缩结果与 id 改写带进重试请求；
        // 本轮提问/插话/附图都已在缓冲里（promptSnapshot 补齐），不会丢。
        val refresher: () -> LLMRequest = {
            // 压缩/溢出后易变段快照被清空，重建请求前按当前缓冲重新追加变化段。
            rebuildSystemHeadIfPending(st, sid)
            rewriteVolatileInPlace(st, sid)
            LLMRequest(volatileOutboundSurface(promptSnapshot(), sid), tools, cfg, documentPaths = documentPaths)
        }
        // Web 自动化：站点会话自身有上下文，不能把整段本地历史拍平重发（会重复灌上下文）。
        // 与 DeepSeek 后端同一套语义：**只有本地首轮**注入系统提示词+技能+MCP+工具清单+行式
        // 调用说明（复用 composeDeepSeek 同一段组合），之后每轮只发新消息原文；
        // 站点回复里的 tool_call 行由 WebAutomationClient 用同一套解析器解析执行。
        if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
            val siteReq = webAutoSiteRequest(cfg, sid, st.openAIMessages)
            return siteReq to { siteReq }
        }
        return request to refresher
    }

    /**
     * Web 自动化的站点请求：收敛为**单条 user 消息**。
     * 首轮判定从本地历史推导（历史里还没有助手回复 = 首轮未送达）：注入 DeepSeek 组合器产出的
     * 完整提示词（系统提示词 + 技能 + MCP + 工具清单 + 行式调用说明）；之后只发新消息原文——
     * 站点侧上下文由站点会话自己维护，重发历史等于重复灌上下文。
     */
    private fun webAutoSiteRequest(cfg: LLMConfig, sid: String, messages: List<com.mcp.llm.ChatMessage>): LLMRequest {
        val st = stateFor(sid)
        val userText = messages.lastOrNull { it.role == "user" }?.content.orEmpty()
        // 首轮判定从历史推导（有助手回复=已送达）；personaDirty 由切档置位、只消费一次。
        val needFirstPrompt = st.history.none { !it.isUser } || st.personaDirty
        val sitePrompt = if (needFirstPrompt) {
            if (st.personaDirty) {
                st.personaDirty = false
                LogStore.i("PERSONA", "Web 站点请求按当前人设重新注入首轮提示词, 会话=$sid")
            }
            promptComposer.composeDeepSeek(
                // 走本会话桶，与 OpenAI 路径的 modelTools() 口径一致（见其注释）。
                SessionToolboxes.forSession(sid), userText, workspacePath(sid),
                ptcRequestContext(SessionToolboxes.forSession(sid).all(), ptcActive(sid), style = currentPtcStyle(sid)),
                override = PresetRuntime.overrideFor(sid),
                blocks = promptBlockConfig(),
            )
        } else userText
        return LLMRequest(listOf(com.mcp.llm.ChatMessage(role = "user", content = sitePrompt)), null, cfg)
    }

    /**
     * 传给模型的工具集：PTC 呈现折叠下只暴露 `run_code`（其余工具经程序内 `tools.xxx()` 调用），
     * 与系统提示词里的 collapseSection / SDK 段保持一致。无工具时返回 null。
     */
    private fun modelTools(sid: String): List<ToolDef>? {
        // 必须走**本会话**的桶（SessionToolboxes.forSession），而不是全局 toolbox：
        // 全局 toolbox 是「当前预设」的共享 base，会被设置里的全局切预设改写；
        // 已有会话的预设在创建/打开时已快照，其工具桶保持冻结。若这里读全局 toolbox，
        // 旧 PTC 会话会被「切到极简」连带改成空工具集（facing=0），模型收不到 run_code。
        //
        // 必须用调用方的 sid（不是 currentSessionId）：后台会话 / 自动唤醒 / 子会话
        // 构造请求时，用户正看着的可能是另一个会话。取错桶不仅工具面错，还会让
        // system 的 PTC SDK 段与实际 tools 不一致、前缀从 tools 处整体失效。
        val box = SessionToolboxes.forSession(sid)
        val ptc = ptcActive(sid)
        // 按**名字**排序后下发：注册表是插入序，技能重扫 / 远程 MCP 上下线都会改动它，
        // 而工具顺序一变，后面几万 token 的 system 与历史就全部失去前缀缓存（且无任何功能症状）。
        // 判据与子 Agent 共用一份（com.mcp.core.tool.stableModelTools），见 docs/prefix-cache.md②。
        // 再抹一遍描述里的日期/时刻：指纹稳定只说明签名没变，真正发出去的字节才是缓存比对的对象。
        val facing = com.mcp.core.tool.stableToolDescriptions(stableModelTools(box, ptc))
        LogStore.i(
            "OPENAI",
            "modelTools: toolbox=${box.all().size} facing=${facing.size} ptc=$ptc " +
                "fingerprint=${toolFingerprint(facing)}"
        )
        // 记下这份工具签名：文档 file_id 失效重传后要重建缓冲，重建需要同一份工具集。
        // 到了那一步再重算工具目录，就有「两次不同快照」的风险（且白算一遍）。
        state(sid)?.cachedModelTools = facing
        val st = state(sid)
        // 工具面指纹：与上一轮不同 → 工具层变了（前缀从 tools 处断，属不可避免）；
        // 相同 → 工具层贡献了稳定前缀。只记日志，不改任何内容。
        val fp = toolFingerprint(facing)
        val prevFp = st?.lastSentToolsFingerprint.orEmpty()
        if (prevFp.isNotEmpty() && prevFp != fp) {
            LogStore.i(
                "OPENAI",
                "工具面变化 session=$sid fingerprint $prevFp → $fp（tools 数组字节变了，前缀从 tools 处断）",
            )
        }
        st?.lastSentToolsFingerprint = fp
        return facing
    }

    /**
     * 为什么这里**没有**实现「工具 schema 增量声明」（对齐 harness 的
     * `2026-09-20-dynamic-tool-updates`）—— 查证结论，别再试一次。
     *
     * harness 的做法：`tool-addition` / `tool-removal` 以 **developer 消息**追加，
     * 工具声明一次（`defer_loading: true`），之后只发增删 block。它依赖两个前提：
     *  - **Anthropic Messages API** 的 `mid-conversation-tool-changes-2026-07-01` beta
     *    （`anthropic-beta` header，见 harness `llm-deepseek/src/messages-api.ts`）；
     *  - 或 **DeepSeek Messages API** 的同名 beta（system-role `tool_addition` block）。
     *
     * 我们的后端没有一个具备这个前提：
     *  - `OPENAI`（Chat Completions）：`tools` 是顶层数组，**没有** `defer_loading`、
     *    没有 `tool_addition` / `tool_removal` block、没有 developer 消息语义
     *    （role 只有 system/user/assistant/tool）。硬塞自定义字段会被上游忽略或 400。
     *  - `OPENAI`（Responses API）：`flattenTools` 同样只认 `type=function`，无 defer。
     *  - `DEEPSEEK_REVERSE`：走 `/chat/completion` 的 `prompt` 文本协议（`DeepSeekApi`），
     *    请求体里**根本没有 tools 字段**（工具清单是拼进 system 文本的），
     *    所以「tools 数组字节变化」这件事在它身上不存在，也就没有增量可言。
     *  - `LITERT` / `MNN`：本地模型，工具 schema 由适配层自己处理。
     *
     * 结论：**协议层不支持，硬做会破坏协议**。能做的只有归因 —— 见上面
     * [SessionState.lastSentToolsFingerprint] 的指纹日志：工具面变化时打一行
     * 「工具面变化 fingerprint a → b」，把「工具层变了」与「别的原因」分开归因。
     *
     * 若将来接入支持该 beta 的后端（Anthropic / DeepSeek Messages），再做增量声明；
     * 那时判据是「后端能力 + 已声明工具集」，不是这里的内存指纹。
     */
    @Suppress("unused")
    private fun toolIncrementalDeclarationUnsupportedNote() = Unit

    /**
     * 前缀缓存断点类型。ephemeral = 由上游按前缀复用，可被淘汰（5 分钟 TTL 量级）。
     * ChatBridge 内唯一的断点字面量——发出去的 cache_control 一律用它，别处不再硬编码。
     *
     * 用 val 而非 const：ChatBridge 是普通 class，const 只允许顶层/伴生对象。
     */
    private val EPHEMERAL_CACHE_CONTROL = "ephemeral"

    /**
     * 两次请求之间的最小间隔（毫秒），**基准值**。实际间隔见 [dynamicGapMs]。
     *
     * 上游把「上一轮请求的末尾」写进缓存需要时间；实测 <2s 就会丢掉尾部约 15K token。
     * 取 2500 而不是 2000：给出一点余量，且 2.5s 用户几乎感知不到（一轮生成本身要 8~20s）。
     */
    private val MIN_REQUEST_GAP_MS = 2_500L

    /**
     * 按上一轮的 prompt 规模给出合适的轮间间隔。
     *
     * 固定 2500ms 只够写 20 万 token 级别的前缀。35 万 token 时，新建缓存连续几轮
     * 都写不完就被下一轮覆盖 —— 真机现场（c821c77c, seq 4867-4875）：
     *
     * ```
     * 4867  3.2%    4869  2.7%    4871  2.7%
     * 4872 99.6%    4873 99.6%
     * 4874  2.7%    4875  6.9%    4876 98.5%
     * ```
     *
     * 写盘耗时与 token 数近似线性，所以间隔分三档抬升。代价是每轮多等几秒，
     * 收益是「35 万 token 的新前缀有机会写完」—— 比事后整单重算 35 万便宜得多。
     *
     * 阈值取自实测：20 万以内 2.5s 从未出问题；40 万以上在 2.5s 下写不完。
     */
    private fun dynamicGapMs(lastPromptTokens: Int): Long = when {
        lastPromptTokens > 400_000 -> 6_000L
        lastPromptTokens > 200_000 -> 4_000L
        else -> MIN_REQUEST_GAP_MS
    }

    /**
     * 距上一轮结束还差多少毫秒才够 [dynamicGapMs] 要求的间隔（已够则为 0）。
     *
     * 这个下界**不能只在用户提问那一轮生效**：真机会话 oa-df43cc5a 整场只有一条
     * 用户消息，其后全是工具续聊（continueOpenAI）—— 设置页把「任务执行间隔」
     * 调成 0 之后，续聊请求之间的间隔实测只有 100~500ms。按间隔分档：
     *   <1s 的轮次平均多未命中 ~2400 token（约 1/5 的轮次 ≥1k），
     *   1~2.5s 的只有 ~470（约 1/10）。
     * 也就是说：不兜这条下界，等于把上面那段「尾部还没写完就被下一轮盖掉」的老问题
     * 放回了占比最大的那条路径上。
     */
    private fun cacheWriteGapMs(st: SessionState): Long {
        // 设置页开关（默认开）：关掉则完全不等待，续聊间隔只剩「任务执行间隔」。
        // 默认开是因为实测：<2.5s 间隔的轮次尾部 tool 结果（约 15K token）常来不及写进
        // 上游前缀缓存，下一轮重算；代价是每轮多等 1~3 秒。
        if (!cacheWriteGapEnabled()) return 0L
        val lastDone = st.lastRequestCompletedAt
        if (lastDone <= 0L) return 0L
        val extra = st.cacheWriteExtraMs.coerceIn(0L, com.mcp.core.session.CacheWriteGap.MAX_EXTRA_MS)
        return (dynamicGapMs(st.lastPromptTokens) + extra - (System.currentTimeMillis() - lastDone))
            .coerceAtLeast(0L)
    }

    /** 「缓存写入下界」开关（设置页「Agent 运行参数」）：默认开。 */
    private fun cacheWriteGapEnabled(): Boolean = runCatching {
        context.getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
            .getBoolean(PREF_CACHE_WRITE_GAP, true)
    }.getOrDefault(true)

    /**
     * 记忆索引段的标题字面量。
     *
     * 与 [com.mcp.core.prompt.MemoryPromptGuide.indexSection] 里那行标题必须逐字节一致 ——
     * 这里拿它做「索引是不是还躺在首条 system 里」的判据。改成别的说法校正就失效，
     * 而失效的表现是「命中率偶发掉到 1x%」，没有任何报错。
     */
    private val MEMORY_INDEX_MARKER = "## 长期记忆（索引）"


    /**
     * 构造 OpenAI 兼容后端的 system 消息内容（system_prompt + Agent.md + 技能 + MCP 清单 + PTC 协议段）。
     * `bare` 预设（极简模式）下后四段一律不注入，只剩系统提示词；工具定义走原生 function
     * calling 的 tools 参数，不在 system message 中重复注入。
     * 推进模式待办与操作记录**不在这里**（每轮都变，会毁掉缓存前缀），见 [buildOpenAIVolatileContent]。
     */
    private fun buildOpenAISystemContent(sid: String): String = buildString {
        // 只拼**逐字节稳定**的内容：system_prompt / Agent.md / 技能 / MCP 清单 / PTC 协议段
        // （bare 预设由会话级快照关掉除 system_prompt 外的附加段）。
        // 待办与操作记录每轮都变，进了 system 就会把整条 system 判为「变了」，
        // 连带前面几万 token 的稳定前缀一起失去缓存——故由 [buildOpenAIVolatileContent]
        // 渲染成独立消息，位置放在历史之后（见 seedOpenAIMessages）。
        // ⚠️ override 必须传会话级快照：bare / complete / 自定义人设都挂在这份快照上，
        // 用默认全局值会让「某会话选极简」在 OpenAI 路径静默失效。
        append(
            promptComposer.composeOpenAiSystemContent(
                workspaceDir = workspacePath(sid),
                // 同样走本会话桶：保持与 modelTools() 一致的「会话级工具集」口径，
                // 否则 system 里的 PTC SDK 段（run_code）与真正下发的 tools 对不上。
                ptc = ptcRequestContext(SessionToolboxes.forSession(sid).all(), ptcActive(sid), style = currentPtcStyle(sid)),
                override = PresetRuntime.overrideFor(sid),
                // 设置页「注入明细」的逐块开关：人格段（complete 默认关）也在这份配置里，
                // 不传就等于用户打开的开关对 system 完全无效。
                blocks = promptBlockConfig(),
                // 工作目录是会话专属路径：留在首条 system 里会让每个会话的 system
                // 从那一行起分叉，跨会话缓存永远命中不到；改由易变段 `workspace_dir` 送达。
                // 这样同一预设 / 人设 / 技能 / MCP 下的 system 在所有会话逐字节一致。
                workspaceInSystem = false,
            ),
        )
        // 防呆提示（队友停下怎么处置）：**固定文本**，只随后端能不能派活，不随任何开关，
        // 所以可以待在稳定前缀里（进了 system 就逐字节不变）。
        //
        // ⚠️ 团队协作说明（TEAM_POLICY_TEXT）**不许**放这里：它随「团队」开关翻转，
        // 而 system 是缓存前缀的根基 —— 拨一下开关，整段历史前缀全部重算。
        // 它挂在易变段（buildOpenAIVolatileContent 的 team_policy 段）上：开关只管追加。
        // 见 ChatBridge.kt 里 buildOpenAIVolatileContent 的同名注释。
        if (com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())) {
            append("\n\n---\n\n")
            append(com.mcp.core.prompt.SUBAGENT_STOP_GUIDANCE)
        }
    }

    /**
     * OpenAI 路径的**变化段**（当前待办 + 最近操作记录），作为独立消息插在历史之后。
     *
     * 为什么必须是独立消息：它们每轮都变。拼进 system message 会让 system 的字节
     * 发生变化，缓存按内容前缀匹配 —— system 一变，**它后面全部内容**（含逐轮增长的
     * 历史）都重新计费，缓存收益归零。拆成尾部短消息后，前缀（system + 历史）
     * 可持续命中，只有最后这条是新的。
     *
     * @return 文本；无内容时返回空串（调用方据此不追加消息）。
     */
    /**
     * 把变化段（待办 / 操作记录）作为独立 system 消息放到缓冲**末尾**。
     *
     * 无状态缓冲是**增量**的：上一轮的 assistant 消息与 tool 结果都已在里面。所以变化段
     * 不能只在 seed 时插一次——那样它会夹在历史中间，每轮都读不到最新的待办与操作记录。
     * 本函数先移除上一轮追加的那条（缓冲里 role=system 且非首条的那条），再追加新的，
     * 使其始终紧贴当前提问、且内容是最新的。
     *
     * 首条 system（[buildOpenAISystemContent]）**不动**：它是逐字节稳定的缓存前缀根基，
     * 任何改动都会让整段历史失去缓存。
     *
     * 注意：**逐轮刷新变化段请用 [rewriteVolatileInPlace]**，不要用这个——本函数会整份
     * rebuild 缓冲，只在 seed / 新会话首轮「本来就从零拼」的时机才该调。
     */
    /**
     * 把**本轮变化的那几段**追加到缓冲末尾；一段都没变就什么都不做。
     *
     * ## 只发变化的部分
     *
     * `buildOpenAIVolatileContent` 用会话级快照 [SessionState.sentVolatileParts] 逐段比对，
     * 只渲染这一轮真正变了的段（[renderVolatileParts]）。没变的段已经在历史里、逐字节相同，
     * 模型看得见 —— 再发一遍没有任何信息增量，还会把这段永久钉在「每轮重算」的位置上。
     *
     * ## 一段都没变就一个字都不发
     *
     * 这种情况（记忆没动、待办没动、没开团队）在真机上是多数轮次。此时**不动缓冲**：
     * 既不加消息、也不拿占位盖掉上一条 —— 上一条是模型真正需要的那份内容，
     * 用占位覆盖等于把已发出的规矩从上下文里抽走。
     *
     * ## 变了就追加，不改写
     *
     * 旧的那条留在原地当历史（它的字节一个都没变，前面的前缀继续命中）。
     * 若就地改写它，它之后的一切都不能复用。
     */
    private fun rewriteVolatileInPlace(st: SessionState, sid: String) {
        syncVolatileSection(st, sid)
    }

    /**
     * 把「记忆索引」从首条 system 尾部切出来，改成紧随其后的独立 system 消息。
     *
     * ## 切什么、为什么只切这一段
     *
     * 首条 system 里严格来说只有 [MEMORY_INDEX_MARKER] 那段**每轮可能变**：
     * 记忆一存一删一停用，索引行就变；而它前面那几万字符（项目约定 / 技能清单 / 插件说明）
     * 除非用户动设置，否则逐字节稳定。混在一条消息里，缓存按内容前缀匹配 ——
     * 后面这 16 字节一变，前面几万 token 也随之作废。
     *
     * ## 切完之后形状
     *
     * ```
     * [0] system  稳定前缀（逐字节不变）   ← 永远命中
     * [1] system  记忆索引（低频变化）     ← 只有它变时才断
     * [2..] 历史 ……
     * ```
     *
     * ## 幂等
     *
     * [0] 里没有标记就原样返回（绝大多数轮次走这条），不复制列表、不动指针。
     *
     * @return 校正后的消息列表；无需校正时返回**同一个**列表实例。
     */
    private fun splitVolatileOutOfSystemHead(
        msgs: List<com.mcp.llm.ChatMessage>,
        sid: String,
    ): List<com.mcp.llm.ChatMessage> {
        if (msgs.size < 2) return msgs
        val head = msgs[0]
        if (head.role != "system") return msgs
        val text = head.content ?: return msgs
        val at = text.indexOf(MEMORY_INDEX_MARKER)
        // 位置太靠前说明整条都是易变段（组包空态：system 只剩索引，见真机 seq 1790），
        // 这种形态切了也没有稳定前缀可保，原样放着，由下一个守卫（system 骤降）负责报警。
        if (at <= 0) return msgs
        // 切点回退到分隔符：组包用的是「\n\n---\n\n」，把分隔符整段留给前面的稳定块。
        var cut = at
        val sep = "\n\n---\n\n"
        if (cut >= sep.length && text.substring(cut - sep.length, cut) == sep) cut -= sep.length
        val keep = text.substring(0, cut)
        val tail = text.substring(cut).trimStart().removePrefix("---").trimStart()
        if (keep.isBlank() || tail.isBlank()) return msgs
        val out = ArrayList<com.mcp.llm.ChatMessage>(msgs.size + 1)
        out.add(head.copy(content = keep))
        out.add(com.mcp.llm.ChatMessage(role = "system", content = tail))
        out.addAll(msgs.subList(1, msgs.size))
        // 快照跟上（观测用）：记下最近一次切出来的易变段正文。
        state(sid)?.let { st ->
            st.volatileContent = tail
            invalidateTokenAnchor(st)
        }
        LogStore.w(
            "CACHE",
            "首条 system 里嵌着记忆索引，已切出为独立消息 session=" + sid +
                " 稳定段=" + keep.length + " 索引=" + tail.length +
                "（不切则存一条记忆就废掉其后整段前缀）",
        )
        return out
    }

    /**
     * 出站最后一道闸：同一份易变段只留最新一条（见 [VolatileSlotReinsert.dedupeVolatileSlots]）。
     *
     * 为什么必须在出口而不只在 [syncVolatileSection] 里：那里只在「本轮要发这段」时运行，
     * 而事故会话（oa-314432d3）缓冲里**已经堆了多份**，且落盘历史里也有。
     * 缓冲要不要就地修是另一回事，先保证发出去的那一份是对的：
     * 否则模型在历史中间读到 `[user, system, assistant, user, system, …]`，
     * 会把「工作目录 / 记忆索引」当成对话内容，表现为答非所问。
     */
    private fun dedupeVolatileSlotsOutbound(
        msgs: List<com.mcp.llm.ChatMessage>,
        sid: String,
    ): List<com.mcp.llm.ChatMessage> {
        val (out, dropped) = VolatileSlotReinsert.dedupeVolatileSlots(msgs)
        if (dropped > 0) {
            LogStore.w("VOLATILE", "出站摘掉重复易变段 $dropped 条 session=$sid")
        }
        return out
    }

    /**
     * 请求出口的**唯一**易变段校正点：先按位置校正（[splitVolatileOutOfSystemHead]），
     * 再去重（[dedupeVolatileSlotsOutbound]）。顺序不能反 —— 切出嵌在首条 system 里的索引后
     * 才会出现「与历史里那条重复」的候选，先去重就漏掉了它。
     *
     * 四个出口（提问轮 / 续聊轮 / 两个刷新器）都走这里，避免只修好一条路径。
     */
    private fun volatileOutboundSurface(
        msgs: List<com.mcp.llm.ChatMessage>,
        sid: String,
    ): List<com.mcp.llm.ChatMessage> =
        dedupeVolatileSlotsOutbound(splitVolatileOutOfSystemHead(msgs, sid), sid)

    /**
     * 稳定前缀塌缩告警：本轮首条 system 比上一轮显著变短时，把成团消失的那几段点出来。
     *
     * ## 为什么值得单独一条日志
     *
     * 「命中率突然掉到 0」在客户端有四种成因（上游丢片 / 尾部没落盘 / 我们自己改坏了前缀 /
     * 组包空态），其中**只有最后一种能在发请求前发现**。而它的代价最大：
     * 真机 seq 1790 白付 59043 token，原因仅仅是「插件段还没接线，组包少了 23KB」。
     *
     * 事后归因（[CacheRequestShape]）要等 usage 回来才知道；这条在请求出去之前就能喊。
     *
     * ## 判据
     *
     * 长度跌到上一轮的 60% 以下才算塌缩。阈值放宽是有意的：
     * 用户真去关掉技能清单 / 换极简预设时，system 本来就会大幅缩短，那是**正常**变化 ——
     * 这条日志写成 WARN 只是让它出现在日志里，不阻断发送、也不改任何内容。
     */
    private fun warnIfStablePrefixCollapsed(
        st: SessionState,
        sid: String,
        msgs: List<com.mcp.llm.ChatMessage>,
    ) {
        val head = msgs.firstOrNull { it.role == "system" }?.content.orEmpty()
        if (head.isBlank()) return
        val prev = st.lastStableSystem
        st.lastStableSystem = head
        if (prev.isBlank()) return
        if (head.length * 10 >= prev.length * 6) return
        // 逐段比一遍，指出具体少了哪几段 —— 只说「变短了」等于没说。
        val markers = listOf(
            "<project_instructions>" to "项目约定段",
            "## 已启用的知识技能" to "技能清单",
            "## 已启用的插件" to "插件说明",
            "## 调用约束" to "PTC 调用约束",
            "### 程序内工具 SDK" to "PTC SDK 段",
            // 团队说明**不在这里**：它在易变段（team_policy），不在稳定 system 里。
        )
        val lost = markers.filter { (k, _) -> prev.contains(k) && !head.contains(k) }.map { it.second }
        LogStore.w(
            "CACHE",
            "稳定前缀塌缩：首条 system " + prev.length + " -> " + head.length +
                "（跌 " + (100 - head.length * 100 / prev.length) + "%）session=" + sid +
                (if (lost.isEmpty()) " 段位齐全，疑似组包内容变化" else " 丢失段=" + lost.joinToString("/")),
        )
    }

    /**
     * 把**本轮变化的那几段易变段**追加到缓冲末尾（不改写已有消息）。
     *
     * ## 为什么是追加到末尾，而不是「固定在下标 1 原地替换」
     *
     * 缓存按**内容前缀**匹配：消息列表中间任何一处字节变了，它**之后**的一切都作废。
     * 下标 1 在历史之前 —— 那里一替换，后面几万 token 的历史整段重算。
     * 真机现场（会话 oa-df43cc5a, seq 3486→3487）：dsh-purge 的插件段（23207 字）
     * 进了变化段之后，msg[1] 整条被换掉，命中从 39936 掉到 9472（只剩 instructions），
     * 一轮白付 48000 token。
     * 而且「只发变化段」在替换语义下会**丢内容**：msg[1] 换成新段后，上一份
     *（记忆索引）就从上下文里消失了。
     *
     * 追加到末尾两头都保住：旧消息留在原地（字节没变，前缀继续命中），新段只付
     * 它自己那点 token；旧内容也还在历史里，模型看得到。
     * 内容没变时一个字都不动（`renderVolatileParts` 的 sent 快照说了算）。
     */
    /**
     * **压缩后延迟重建 system 头**（对齐 deepseek-harness 的 deferred-system-compaction）。
     *
     * 压缩提交时只置位 [SessionState.pendingSystemRebuild]，不立刻改 system；
     * 下一次出站前（本函数）才按「当前活跃来源」重建首条 system。
     *
     * 为什么延迟：压缩的 replace 已经让前缀从被遮蔽的第一个 token 起失效。
     * 若压缩当场再改 system 头，失效点会提前到第 0 个 token —— 把「压缩没影响到的
     * 那部分前缀」也一起废掉。留到下一次模型尝试（那次本来就要重算）代价为零。
     *
     * 重建语义（与 dsh 一致）：
     *  - 首条 system 换成 [buildOpenAISystemContent] 的**当前**结果（活跃来源的最新版）；
     *  - 已退役来源 / 过渡通知不保留（它们只存在于旧头里，换成当前版即消失）；
     *  - 重建后清标记，并作废 token 锚点（头变了，锚点对应关系失效）。
     *
     * 幂等：标记为 false 时什么都不做（绝大多数轮次走这条）。
     */
    private fun rebuildSystemHeadIfPending(st: SessionState, sid: String) {
        if (!st.pendingSystemRebuild) return
        st.pendingSystemRebuild = false
        val list = st.openAIMessages
        if (list.isEmpty()) return
        if (list[0].role != "system") return
        val fresh = buildOpenAISystemContent(sid)
        if (fresh.isBlank()) return
        if (list[0].content == fresh) {
            LogStore.d("COMPACT", "延迟重建 system 头：内容未变，跳过 session=$sid")
            return
        }
        val oldLen = list[0].content?.length ?: 0
        list[0] = list[0].copy(content = fresh)
        invalidateTokenAnchor(st)
        LogStore.i(
            "COMPACT",
            "延迟重建 system 头 session=$sid $oldLen → ${fresh.length} 字（压缩后下一次模型尝试）",
        )
    }

    private fun syncVolatileSection(st: SessionState, sid: String) {
        val list = st.openAIMessages
        if (list.isEmpty()) return
        // 首条必须是 system；否则说明缓冲形态不对（不该发生），不动它。
        if (list[0].role != "system") return
        val delta = buildOpenAIVolatileContent(sid)
        // 本轮没有任何段变化 → 一个字都不发，缓冲原样不动。
        if (delta.isBlank()) return
        // ⚠️ 落位与去重在 [VolatileSlotReinsert.emitVolatile] 里，两条契约：
        //  1. **首份基线放在系统头**（首条 system 之后、对话之前）：模型第一轮就把它读成
        //     system 上下文（真机 oa-68621acc 的「被当成用户发言」不再复发）。
        //  2. **之后的变化只追加到缓冲末尾、绝不插入下标 1**：插在下标 1 会把整段历史
        //     往后顶一位，前缀缓存从下标 1 起全废（易变段一变、几万 token 重算）。
        //     追加到末尾旧消息逐字节不变，上一轮请求是新一轮的完整前缀 → 可复用前缀 100%。
        //     同一份正文已在缓冲里也不再发（seed 清快照后重复渲染的幂等闸）。
        val changed = VolatileSlotReinsert.emitVolatile(list, delta)
        st.volatileContent = delta
        if (changed) {
            // 首份基线插在系统头会改变其后所有消息下标；末尾追加虽不改旧下标，
            // 但缓冲总长度变了，锚点对应的「压力基准」失效 —— 统一作废重估。
            invalidateTokenAnchor(st)
        }
        LogStore.d(
            "VOLATILE",
            "易变段" + (if (changed) "已放到系统头" else "位置未变") +
                " session=$sid len=${delta.length} slot=" + VolatileSlotReinsert.volatileSlotIndex(list),
        )
        // 槽位快照落盘：进程被杀后重启时 seed 能按原下标把易变段插回（见 persistVolatileSlots）。
        persistVolatileSlots(st, sid)
    }

    /**
     * seed 重铺之后，把**上一份缓冲里的易变段按原下标插回去**。
     *
     * ## 为什么
     *
     * 重铺产出的形状是 `[system] + 历史 + 末尾一份易变段`；而真实缓冲是「易变段在会话中途
     * 被追加过」的形状（真机 oa-29dd552b：`[system, user, 记忆索引, assistant, tool, …]`，
     * 索引在下标 2）。于是**只要发生一次 seed**（进程重启 / 会话态 LRU 淘汰 / 编辑重发 /
     * 删除消息 / file_id 失效 / 推迟的补做），前缀就从第一个易变段的位置断开 —— 后面
     * 几万 token 全部重算。真机现场 seq 4173→4174：索引从下标 1 被搬到下标 2，
     * 该轮 0 命中（10637 token 全价），4175 才恢复。
     *
     * 判据与下标计算在纯函数 [VolatileSlotReinsert] 里（无 Android 依赖，可直接单测）：
     * 只有「新缓冲以去掉易变段的旧缓冲开头」才插回；历史真变了（分支切换 / 删除 / 压缩检查点 /
     * 剪枝改过正文）就返回空方案 —— 照旧把当前易变段补在末尾。
     *
     * 插回之后把 `sentVolatileParts` 恢复成重铺前的快照：内容没变 → 增量是空串 →
     * 一个字都不再发；内容变了 → 只把变化的那几段追加到末尾（与平时完全一样）。
     *
     * @return 是否按原位插回。
     */
    private fun reinsertVolatileAtOldSlots(
        st: SessionState,
        sid: String,
        oldSurface: List<com.mcp.llm.ChatMessage>,
        oldSentParts: Map<String, String>,
    ): Boolean {
        // Responses 不发 ChatMessage.reasoning；Chat Completions 只在开启思考时回传。
        val compareReasoning = auth.getBackend() != BackendType.OPENAI ||
            (st.lastThinkingEnabled && !auth.getOpenAIUseResponsesApi())
        val slots = if (compareReasoning) {
            VolatileSlotReinsert.plan(oldSurface, st.openAIMessages)
        } else {
            VolatileSlotReinsert.plan(oldSurface, st.openAIMessages, compareReasoning = false)
        }
        if (slots.isEmpty()) return false
        VolatileSlotReinsert.apply(st.openAIMessages, slots)
        st.sentVolatileParts.clear()
        st.sentVolatileParts.putAll(oldSentParts)
        st.volatileContent = slots.last().second.content ?: ""
        invalidateTokenAnchor(st)
        LogStore.i(
            "VOLATILE",
            "易变段按原位插回（seed 不再搬位）session=$sid 槽位=" +
                slots.joinToString(",") { it.first.toString() },
        )
        return true
    }


    /**
     * 把当前缓冲里的**易变段槽位**（下标 + 正文）落盘，供进程被杀后重启时按原位插回。
     *
     * 为什么需要：seed 重铺时 [reinsertVolatileAtOldSlots] 用的 oldSurface 是**进程内**快照
     * （st.openAIMessages.toList()）—— 进程被杀（SwipeUpClean / 系统回收）后重启就没了，
     * 插回判据不成立，易变段被追加到缓冲末尾 → 前缀从原槽位处断开。
     * 真机 oa-f09410ee seq 5924：记忆索引从绝对下标 886 被搬到 1360，命中率 99.85% → 62.78%。
     *
     * 落盘时机：每次易变段被追加到缓冲末尾之后（[syncVolatileSection]）。
     * 只存槽位（下标 + 正文），不存整份缓冲 —— 槽位只有几 KB。
     */


    /**
     * 进程被杀后重启的第一次 seed：用磁盘上的易变段槽位快照，把易变段按原下标插回缓冲。
     *
     * 与 [reinsertVolatileAtOldSlots] 的区别：那条路要拿 oldSurface 与 rebuilt 逐条比对
     * （[VolatileSlotReinsert.plan]），而 restart 后 oldSurface 是空的 —— 判据不成立。
     * 这里走「快照里记着槽位下标」这条路：直接按下标插回（[VolatileSlotReinsert.apply]）。
     *
     * 安全闸：
     *  - 快照为空 → 什么都不做；
     *  - 下标越界（历史被删短了）→ 不插；
     *  - rebuilt 里已经存在同正文的 system 段（上一轮已经插过）→ 不重复插。
     */
    private fun reinsertVolatileFromDiskSlots(st: SessionState, sid: String): Boolean {
        val snap = runCatching {
            com.mcp.data.LocalStore.loadVolatileSlots(context, LocalStore.backendTag(auth.getBackend()), sid)
        }.getOrNull() ?: return false
        if (snap.isEmpty()) return false
        val rebuilt = st.openAIMessages
        val slots = ArrayList<Pair<Int, com.mcp.llm.ChatMessage>>()
        for (s0 in snap) {
            if (s0.index <= 0 || s0.index > rebuilt.size) continue
            // 已经存在同正文的易变段（上一轮已插过）→ 跳过，避免重复
            if (rebuilt.any { it.role == "system" && it.content == s0.content }) continue
            slots.add(s0.index to com.mcp.llm.ChatMessage(role = "system", content = s0.content))
        }
        if (slots.isEmpty()) return false
        VolatileSlotReinsert.apply(rebuilt, slots)
        invalidateTokenAnchor(st)
        // 快照同步：sentVolatileParts 在 seed 开头被清空了。这里只把**磁盘槽位里确实
        // 存在正文的段**记为「已发过」。
        //
        // ⚠️ 不能直接调 buildOpenAIVolatileContent 填成“当前值”：那会把休眠期间变化过的段
        // 也标成已发，下一轮 renderVolatileParts 判「无变化」→ 新内容静默丢失。
        // 只认槽位里找得到的正文：没变的段不必重发（保持前缀），变了的段下一轮自然追加。
        runCatching {
            val slotText = slots.joinToString("\n") { it.second.content.orEmpty() }
            for (p in collectVolatileParts(sid)) {
                if (p.text.isNotBlank() && slotText.contains(p.text)) {
                    st.sentVolatileParts[p.name] = p.text
                }
            }
        }
        LogStore.i(
            "VOLATILE",
            "易变段按磁盘槽位插回（重启后首次 seed）session=$sid 槽位=" +
                slots.joinToString(",") { it.first.toString() },
        )
        return true
    }

    private fun persistVolatileSlots(st: SessionState, sid: String) {
        runCatching {
            val slots = ArrayList<com.mcp.data.VolatileSlotSnapshot>()
            val list = st.openAIMessages
            for (i in 1 until list.size) {
                val m = list[i]
                if (VolatileSlotReinsert.isVolatileSlot(i, m)) {
                    slots.add(com.mcp.data.VolatileSlotSnapshot(i, m.content ?: ""))
                }
            }
            com.mcp.data.LocalStore.saveVolatileSlots(
                context, LocalStore.backendTag(auth.getBackend()), sid, slots,
            )
        }.onFailure { LogStore.w("VOLATILE", "易变段槽位快照落盘失败 session=$sid: ${it.message?.take(80)}") }
    }

    // （旧的 appendOrReplaceVolatileTail 已删除：易变段改为「只发变化段、追加进历史」，
    //  见 rewriteVolatileInPlace。留一段尸体比留一条注释更容易误导下一个人。）

    /**
     * seed 之后补一条易变段，让「播撒完不发请求」的路径（切会话后只是看）也有它。
     *
     * 这里**只追加**、不删旧：seed 刚把整段历史重铺出来，末尾本来就没有易变段，
     * 追加一条即可。真正的逐轮刷新由 [rewriteVolatileInPlace] 在发请求前就地完成。
     *
     * 早期这里会 clear + addAll 整份缓冲只为摘掉上一条易变段 —— 那等于每次会话加载
     * 都把整段历史重建一遍（锚点作废、压缩事务判「上下文已变化」）。
     */
    private fun appendVolatileSection(st: SessionState, sid: String) {
        // 与 [rewriteVolatileInPlace] 同一条路：内容变了就**追加到缓冲末尾**，
        // 不改写已有消息（见 [syncVolatileSection] 的 KDoc）。
        //
        // 旧版曾把易变段固定在下标 1 原地替换：一变就把它之后的整段历史废掉
        //（真机 oa-df43cc5a seq 3487：48000 token 白付）。不要再改回去。
        syncVolatileSection(st, sid)
    }


    /**
     * 本会话的工作目录段（易变段的一部分）。
     *
     * 以前它在稳定 system 里；挪出来是为了让不同会话的稳定 system 逐字节相同，
     * 从而共用同一份前缀缓存。每会话只发一次（renderVolatileParts 的 sent 快照），
     * 之后逐轮命中。
     */
    private fun workspaceContextSection(sid: String): String = runCatching {
        promptComposer.workspaceContext(workspacePath(sid))
    }.getOrElse { e ->
        LogStore.w("PROMPT", "工作目录上下文读取失败 session=" + sid + ": " + e.message)
        ""
    }

    /**
     * 本会话工作区里的模板文件指令（AGENTS.md / CLAUDE.md）。
     *
     * 每次现扫：只扫会话工作区，浅得很，成本可忽略；换来的是「用户改完下一轮就生效」，
     * 不用管什么时候该刷新。内容没变时，易变段的相等判断会直接跳过重写。
     *
     * 失败静默：读不到就当没有指令文件，不能因为一个可选的注入拖垮整轮发送。
     */
    private fun workspaceInstructions(sid: String): String = runCatching {
        val root = LocalStore.ensureSessionWorkspace(
            context, LocalStore.backendTag(auth.getBackend()), sid,
        )
        com.mcp.prompt.WorkspaceInstructions.collect(root)
    }.getOrElse { e ->
        LogStore.w("PROMPT", "工作区指令读取失败 session=" + sid + ": " + e.message)
        ""
    }

    /**
     * 易变段的一个组成部分。
     *
     * 为什么要有这个结构（而不是几个字符串直接 concat）：
     *
     * 1. **来源标记**：出问题时"这一大坨里哪一段是谁放的"完全看不出来。
     *    以前排查"模型怎么突然知道了 X"，只能靠通读拼接处猜。带上名字后，
     *    日志里一眼能看到本轮注入了哪几段、各多少字符。
     * 2. **字节预算**：注入全是"有则拼上去"，没人管上限。某次待办写了几百条、
     *    或团队说明被改长，就会静默吃掉几万 token——而且每轮都付。
     *    有界才敢用：超了就截断，并明说截了多少、去哪看全文。
     *
     * @param name 稳定的英文短名（日志 / 排查用，不进提示词）。
     * @param text 本节正文；空白表示本节不注入。
     * @param budgetChars 字符上限；<= 0 表示不限。超限截断并追加告知。
     */
    // 易变段各部分的字符预算。
    //
    // 选值依据：这些段**每轮都要付 token**，而它们本来都应该是短消息。
    // 一旦某段被写成几万字（待办堆积、团队说明被改长），代价不是一次性的——
    // 是每一轮都重复付。有界才敢用：超了就截断，并明说截了多少、去哪看全文。
    //
    // 定得宽一点：预算是「防止极端」而不是「常态截断」。正常内容不应被砍。
    // 易变段**一律不设字符预算**。
    //
    // 这里原本有一组常数（20k / 6k / 1.5k / 20k），把每段都截到上限。
    // 实测的后果：dsh-purge 注册的 2 万字提示词段被砍掉 6791 字，
    // 界面上还显示「提示词段 3 段」，模型收到的却是残篇 —— 而且它不知道。
    //
    // 判断依据：这些段里装的都是**用户或插件写的规矩**。规矩是不能截的，
    // 截了模型就按半截规矩行动。真要控制长度，该做的是让用户去删内容，
    // 而不是在组包时偷偷砍。
    //
    // 所以 [VolatilePart.budgetChars] 仍然保留（默认 0 = 不限），
    // 但调用处已经没有任何一处传正数了。
    private val VOLATILE_SECTIONS_BUDGET = 20_000
    /**
     * 插件提示词段**不截断**。
     *
     * 理由见调用处：插件段的长度由插件/用户决定，截一半会让模型按半截规则行动，
     * 而它并不知道自己看到的是残篇 —— 这比「上下文大一点」危险得多。
     *
     * 留这条注释是为了挡住下一次「顺手加个上限」的改动：加上去很容易，
     * 但它会退回到那个难查的状态（界面上显示 3 段、模型只收到半段）。
     */
    private val PLUGIN_SECTIONS_BUDGET_UNLIMITED = 0



    private class VolatilePart(
        val name: String,
        val text: String,
        val budgetChars: Int = 0,
    )

    /**
     * 把若干易变段渲染成一条消息正文。
     *
     * 顺序即拼接顺序，调用方负责按「变化频率从低到高」排——缓存按内容前缀匹配，
     * 一段变化只让它自己及其**之后**失效，所以稳定的要放前面。
     *
     * 缓存代价：只付**本轮变化的那几段**（见 [renderVolatileParts] 的 sent 快照）；
     * 它们作为一条新的 system 消息**追加在缓冲末尾**（见 [syncVolatileSection]），
     * 旧消息一个字节都不动 —— 前面整段 system 与历史照常命中缓存。
     */
    /**
     * 子 Agent 实时进度汇总（团队模式的易变段）。
     *
     * 为什么需要：子 Agent 调 `agent_progress` 只把 progressMessage 写进台账 / 任务板文件，
     * 主控要主动 `team_task_list` 或 `list_agents` 才看得见 —— 而提示词又禁止轮询，
     * 于是主控「不知道它在干嘛」。这里把「还在跑的子 Agent 的最新一句进度」汇总成一段，
     * 由 renderVolatileParts 按「只发变化段」的规则投递：内容没变一个字都不发。
     *
     * 非团队模式返回空串（零开销、零噪音）。
     */
    private fun teamProgressText(sid: String): String {
        if (!isTeamMode(sid)) return ""
        return runCatching {
            val rows = com.mcp.agent.AgentTaskRegistry.listByParent(sid)
                .filter { it.progressMessage?.isNotBlank() == true }
            val teamId = com.mcp.team.TeamRoot.of(sid)
            val boardTasks = com.mcp.TeamTaskStore.load(context, teamId)
            val reviews = boardTasks.filter { it.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW }
            val rowSessions = rows.mapNotNull { it.sessionId }.toSet()
            val boardProgress = boardTasks.filter {
                it.status == com.mcp.core.team.TeamTaskStatus.IN_PROGRESS &&
                    !it.progress.isNullOrBlank() &&
                    (it.ownerId == null || it.ownerId !in rowSessions)
            }
            // subagent 工具走 SubagentManager 激活，不进 AgentTaskRegistry；在线判据统一走
            // TeamPresence（真实激活 + workflow 台账），主控才不会漏看正在跑的队友。
            val runningPeers = com.mcp.agent.subagent.ChildSessionIndex.all().filter {
                com.mcp.team.TeamRoot.of(it.childId) == teamId &&
                    com.mcp.team.TeamPresence.isRunning(it.childId)
            }
            val covered = HashSet<String>()
            rows.forEach { it.sessionId?.let(covered::add) }
            boardProgress.forEach { it.ownerId?.let(covered::add) }
            val silentRunning = runningPeers.filter { it.childId !in covered }
            if (rows.isEmpty() && boardProgress.isEmpty() && silentRunning.isEmpty() && reviews.isEmpty()) {
                return@runCatching ""
            }
            buildString {
                if (rows.isNotEmpty() || boardProgress.isNotEmpty() || silentRunning.isNotEmpty()) {
                    append("## 队友实时进度\n")
                    for (t in rows) {
                        append("- ").append(t.displayName())
                        val pct = t.progress
                        if (pct in 0..100) append("（").append(pct).append("%）")
                        append("：").append(t.progressMessage?.trim())
                        append('\n')
                    }
                    for (t in boardProgress) {
                        append("- ").append(t.id).append(" ").append(t.subject)
                        t.ownerName?.let { append("（").append(it).append("）") }
                        append("：").append(t.progress?.trim())
                        append('\n')
                    }
                    for (c in silentRunning) {
                        append("- ").append(c.label.ifBlank { c.childId.take(8) })
                        append("（running）\n")
                    }
                }
                if (reviews.isNotEmpty()) {
                    append("## 待处理评审\n")
                    reviews.take(10).forEach { t ->
                        append("- ").append(t.id).append(" ").append(t.subject)
                        append("｜risk=").append(t.riskLevel).append("｜review_mode=").append(t.reviewMode)
                        append("｜").append(
                            when {
                                com.mcp.core.team.TeamReviewMode.humanRequired(t.riskLevel, t.reviewMode) ->
                                    "请用户在团队任务页审批"
                                com.mcp.core.team.TeamReviewMode.normalize(t.reviewMode) ==
                                    com.mcp.core.team.TeamReviewMode.MAIN ->
                                    "主控可直接 approve/reject（team_task_update）"
                                else -> "系统已自动派只读 Critic；若没派成再手动 subagent mode=\"plan\" 补派，" +
                                    "用 team_review_verdict 裁决"
                            },
                        )
                        append("\n")
                    }
                }
            }
        }.getOrDefault("")
    }

    /** 易变段内容哈希（SHA-256 前 16 位十六进制，够判等且短）。 */
    private fun volatileHash(text: String): String = try {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val d = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) sb.append(String.format("%02x", d[i]))
        sb.toString()
    } catch (e: Exception) {
        // 拿不到摘要算法（理论上不会）→ 用长度 + 首尾字符兜底，绝不抛。
        "${text.length}:${text.take(8)}:${text.takeLast(8)}"
    }

    private fun renderVolatileParts(
        parts: List<VolatilePart>,
        sent: MutableMap<String, String>,
        hashes: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap(),
    ): String {
        val rendered = ArrayList<String>(parts.size)
        val changedNames = ArrayList<String>(parts.size)
        for (p in parts) {
            val previous = sent[p.name]
            // 哈希快速闸（对齐 dsh 的结构化 section 比对）：内容哈希没变且全文快照也在
            // → 这一段本轮一个字都不用发。哈希缺失（老数据 / 重启后未落盘）时退回全文比对，
            // 不会因为「哈希没有」就误判成变化。
            val h = volatileHash(p.text)
            if (previous == p.text && hashes[p.name] == h) continue
            if (p.text.isBlank()) {
                // 长期记忆索引从有到无时补一句清空通知：否则旧索引留在历史里，
                // 模型会继续以为那些记忆还有效（renderVolatileParts 不再重发空段）。
                if (p.name == "volatile_sections" && !previous.isNullOrBlank()) {
                    changedNames.add(p.name)
                    rendered.add("## 长期记忆（索引）\n（当前没有启用的记忆条目。）")
                    sent[p.name] = ""
                    hashes[p.name] = volatileHash("")
                    LogStore.d("VOLATILE", "长期记忆索引已清空，已追加清空通知")
                }
                continue
            }
            // **只发变了的段**。上一轮发过的段已经逐字节躺在历史里，模型看得见，
            // 再发一遍没有任何信息增量 —— 而每一轮重发同一坨 payload，等于把这段
            // 永久钉在「每轮都要重算」的位置上。
            //
            // 注意快照记录的是**发出去的**内容，不是算出来的：没发出去的段下一轮仍算变化，
            // 必须再发一次（例如某轮因 bare 预设被关掉、之后又打开的段）。
            if (sent[p.name] == p.text) continue
            // 大段（记忆索引 / 队友进度）只小改几行时，发「行级增量」而不是整段重发：
            // 整段重发每次都付几千 token；旧副本仍在历史里，增量消息短得多。
            // 变化过大 / 无法对齐 / 首次出现都回退整段（安全优先）。
            val deltaTitle = when (p.name) {
                "volatile_sections" -> "## 长期记忆（索引）更新"
                "team_progress" -> "## 队友实时进度更新"
                else -> null
            }
            if (deltaTitle != null && !previous.isNullOrBlank()) {
                val delta = com.mcp.core.prompt.VolatileDelta.render(previous, p.text, deltaTitle)
                if (delta != null) {
                    changedNames.add(p.name)
                    rendered.add(delta.text)
                    sent[p.name] = p.text
                    hashes[p.name] = h
                    LogStore.d(
                        "VOLATILE",
                        "段 ${p.name} 发送行级增量（新增 ${delta.added} 行，删除 ${delta.removed} 行）",
                    )
                    continue
                }
            }
            changedNames.add(p.name)
            rendered.add(p.text)
            sent[p.name] = p.text
            hashes[p.name] = h
        }
        if (rendered.isEmpty()) return ""
        LogStore.d("VOLATILE", "本轮变化段=" + changedNames.joinToString(",") + " 合计=" + rendered.sumOf { it.length })
        return rendered.joinToString("\n\n---\n\n")
    }

    /**
     * 插件声明自带的提示词段，拼成一段文本。
     *
     * 来源：PluginPromptBinding（JSON 能力声明的 promptSections + dsh 插件用
     * ctx.systemPrompt.section 注册的段，两条路已在 PluginManager 合并）。
     *
     * 取不到就返回空串 —— 插件问题绝不能让整轮对话失败。
     */
    private fun pluginPromptSections(): String = runCatching {
        // **唯一**的插件段注入点。以前这一份与 composeOpenAiVolatileSections 内部那份
        // 同时存在，同一批正文被拼两次。现在 core 那个函数改成吃参数（默认空），
        // 由这里承担 —— 因为独立成段能用 [renderVolatileParts] 的「只发变化」快照，
        // 插件段稳定时发过一次就不再进请求；混进 volatile_sections 则每次别人变它都跟着重发。
        com.mcp.core.prompt.PluginPromptBinding.registeredSections()
            // **全部**插件段（stable 与 !stable 都在这里）：stable 那批以前进首条 system，
            // 但插件启停会改它 → 整段前缀（几十万 token 的历史）失去缓存。
            // 现在统一走易变段：插件段没变时「只发变化段」一个字都不发；变了只追加
            // 自己那一条（它后面没有别的内容，代价最小）。
            //
            // 破甲 #66 SYSTEM_PROMPT_RENDER_GUARD 的对应物。
            //
            // 那一版做的是：dsh 的 renderPrompt 里 `section.text` 可能是 undefined，
            // 直接 .length 会抛，整段提示词渲染失败 → 模型收到空系统提示。
            // 本机的对应风险是「某个插件注册了一段 text 为 null 的 section」：
            // kotlinx 的 String 非空，但插件桥过来的 JSON 可以塞 null，
            // 到 map { it.second.text } 时会炸在 runCatching 里 ——
            // 结果是**所有插件段一起消失**，而不是只丢坏的那一段。
            //
            // 改成逐段兜底：坏段跳过并记一条日志，好段照常注入。
            .mapNotNull { entry ->
                val text = runCatching { entry.second.text }.getOrNull()
                if (text.isNullOrBlank()) {
                    LogStore.w("PROMPT", "插件提示词段为空，已跳过: " + entry.first)
                    null
                } else {
                    text
                }
            }
            .joinToString("\n\n")
    }.getOrDefault("")

    /**
     * 易变段里的「插件说明」：每个启用插件一行（id + 说明 + 它提供的工具 / 技能 / MCP）。
     *
     * 与插件提示词段一起放在易变段而不是 system：它们随插件启停 / 安装 / 重扫变化，
     * 进 system 会让整段前缀（几十万 token 的历史）失去缓存（实测启停一次插件，
     * 下一轮命中率从 99.9% 掉到接近 0）。
     */
    private fun pluginSectionTextForVolatile(): String = runCatching {
        com.mcp.core.prompt.PluginPromptBinding.current().trim()
    }.getOrDefault("")

    private fun collectVolatileParts(sid: String): List<VolatilePart> {
        // 待办注入已移除：todoContext 恒为 null。
        // 待办本身仍在（todo_* 工具与面板），模型需要时调 list_todos 即可。
        val pushMode = false
        val todoContext = if (pushMode) {
            // 只读当轮快照，不在这里读盘（原因见 [todoMarkdownSnapshot]）。
            // 快照缺失只发生在「本进程还没发过任何消息就先点重新生成」，记一条日志而不是静默注入空段。
            todoMarkdownSnapshot ?: run {
                LogStore.w("OPENAI", "待办快照缺失（本进程尚未发送过消息），本次易失段不注入待办")
                null
            }
        } else {
            null
        }
        val built = promptComposer.composeOpenAiVolatileSections(
            todoContext = todoContext,
            operationHistory = formatOperationHistory(sid),
            // 阶段 C：通知不再从易失段 drain；已由 durable inbox claim 成历史 user 消息。
            agentResults = "",
            // 易失段同样要读会话级快照：complete / bare 预设（极简模式）默认不注入待办与操作记录。
            // 但「默认」二字很关键：记忆索引不受它连坐（见 PromptBlockConfig.volatileEnabled）。
            override = PresetRuntime.overrideFor(sid),
            // 设置页的逐块开关：四个易变段各有独立开关，用户关掉哪一段就不再注入。
            // 不传这份快照，设置页的开关对易变段就是摆设。
            blocks = promptBlockConfig(),
            // 插件段**不从这里注入**：下面有独立的 [VolatilePart]("plugin_sections", …)。
            // 两边都取会让同一份正文拼两次（旧实现就是这样，真机实测同一条 system 里
            // `[MODE: UNRESTRICTED SANDBOX` 出现两次，中间隔着记忆索引）。
        )
        // 易变段为空是常见且正常的：待办（非推送模式）/ 操作记录 / 子 Agent 通知都可能不注入，
        // 记忆索引在库里没有条目时也是空串。这条日志原先按「异常」打 WARN，于是每轮都刷一行
        // 看似故障的告警 —— 报警器天天响就没人看报警器了。降成 debug，文案改成陈述事实。
        // 团队协作说明挂在这条**易变段**上（不是 system）——
        //  - 它随「团队」开关翻转，而 system 是缓存前缀的根基：拨一下开关就是整段重算；
        //  - 挂易变段则只**追加**一条短消息到缓冲末尾，前面的 system 与历史逐字节不变；
        //  - 只发变化段（sent 快照）：开一次发一次，之后内容没变就不再发。
        // 只有能派活的后端才注入：DeepSeek 逆向 / Web 自动化一次只推一路流，
        // 团队开关在那边根本打不开，这里再判一次是为了防「先开后切后端」的历史数据。
        // 关掉时补一条「已关闭」短消息（只发一次）：不补的话，历史里那句「本次会话开着团队」
        // 还留在上下文里，模型会继续往任务板上写。
        // 队友停下处置建议（SUBAGENT_STOP_GUIDANCE）仍在稳定 system 里：它只随后端能力、
        // 不随任何开关，属于逐字节稳定的文本。
        // 待验收清单已随人工验收一起下线（团队任务完成即终态）。
        // 按「变化频率从低到高」排：缓存按内容前缀匹配，一段变化只让它自己及其之后失效。
        // 越稳定的越要放前面，别让它被后面的变化连累。
        val teamCapable = com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())
        val teamOn = isTeamMode(sid) && teamCapable
        val sentTeam = state(sid)?.sentVolatileParts?.get("team_policy").orEmpty()
        val teamText = when {
            teamOn -> com.mcp.core.prompt.TEAM_POLICY_TEXT
            // 之前发过团队说明（sent 里留着它）→ 追加一条退役说明，只发一次。
            sentTeam.isNotBlank() && sentTeam != com.mcp.core.prompt.TEAM_POLICY_OFF_TEXT ->
                com.mcp.core.prompt.TEAM_POLICY_OFF_TEXT
            else -> ""
        }
        val parts = listOf(
            // 工作目录：会话专属路径，但本会话内永不变化（稳定度最高，排最前）。
            VolatilePart("workspace_dir", workspaceContextSection(sid)),
            // 团队说明：只在开关切换时变，是易变段里最稳定的一段。
            VolatilePart("team_policy", teamText),
            // 工作区指令（AGENTS.md / CLAUDE.md）：用户改了才变，但改完应当下一轮就生效。
            // 放易变段而不是 system：它随目录内容变，进 system 会让整段前缀失效。
            // 工作区指令（AGENTS.md / CLAUDE.md）与团队说明都不截。
            //
            // 这两段是**用户自己写的规矩**。规矩被砍一半，模型就按半截规矩做事，
            // 而用户看不出被砍了 —— 这比超预算危险。
            VolatilePart("workspace_instructions", workspaceInstructions(sid)),
            // 底下这几段由 composeOpenAiVolatileSections 产出，已是个整体，单独给一个预算。
            // 插件声明的提示词段单独成段：
            //
            // 它们以前混在 volatile_sections 里，与记忆/待办共用 20k 预算 ——
            // 于是一个写了 2 万字的插件段会把记忆索引整段挤掉（截断发生在后面）。
            // 现在各自独立：插件段超预算只截它自己，不连坐别人。
            // 插件提示词段**不设预算**（budgetChars = 0 表示不限）。
            //
            // 为什么单独开这个口子：插件段的长度不由我们决定 —— 它可能是用户自己写的
            // AGENTS.md、也可能是插件作者精心写的一整份规范。截掉一半的后果不是「省了
            // token」，是模型按半截规则行动，而且它不知道另一半存在。
            //
            // 代价要认：这确实可能撑大上下文。所以它只影响**用户主动启用**的插件，
            // 出问题时能一眼定位到「是哪个插件塞了这么多」—— list_plugins 会报字数。
            // 受设置页 PLUGIN 分块开关控制：以前插件段在 system 里，由 composeOpenAiSystemContent
            // 判 blocks.isEnabled(PromptBlockId.PLUGIN)；挪到易变段后判据要跟过来，
            // 否则用户关掉「插件说明」开关，它仍然每轮注入。
            VolatilePart(
                "plugin_sections",
                if (promptBlockConfig().isEnabled(PromptBlockId.PLUGIN)) {
                    listOf(pluginSectionTextForVolatile(), pluginPromptSections())
                        .filter { it.isNotBlank() }.joinToString("\n\n")
                } else "",
            ),
            // 这里原本还有个 20k 预算，我去掉了。
            //
            // 原因：里面装的是记忆索引、待办、操作记录 —— 用户自己攒的内容。
            // 截掉一半的后果是模型「按半截记忆办事」，而且它不知道有另一半；
            // 比起多花几千 token，这个错更难发现。
            //
            // 真嫌太长，该做的是让用户去删记忆/清待办，而不是在这里偷偷砍。
            VolatilePart("volatile_sections", built),
            // 子 Agent 实时进度（团队模式）：主控此前只能主动 team_task_list / list_agents 才看得见
            // —— 而提示词又禁止轮询，于是「不知道它在干嘛」。这里把 progressMessage 汇总成一段，
            // 只在内容变化时才发（renderVolatileParts 判 changed），所以不刷缓存前缀。
            VolatilePart("team_progress", teamProgressText(sid)),
        )
        return parts
    }

    private fun buildOpenAIVolatileContent(sid: String): String {
        val parts = collectVolatileParts(sid)
        val st = state(sid)
        val sent = st?.sentVolatileParts ?: java.util.concurrent.ConcurrentHashMap()
        val hashes = st?.sentVolatileHashes ?: java.util.concurrent.ConcurrentHashMap()
        return renderVolatileParts(parts, sent, hashes)
    }

    /** 当前会话的工作目录绝对路径（惰性创建会话目录与 Workspace，供系统提示词注入）。 */
    internal fun workspacePath(sid: String): String =
        LocalStore.ensureSessionWorkspace(context, LocalStore.backendTag(auth.getBackend()), sid).absolutePath

    /** 前端获取当前会话工作区路径（浏览器模式下显示与快捷注入）。 */
    @JavascriptInterface
    fun getSessionWorkspacePath(): String {
        val sid = currentSessionId ?: return ""
        return workspacePath(sid)
    }

    /**
     * 输入框「@ 角色」用的清单：这个会话里已经有谁（子 Agent），以及他们的状态。
     *
     * 只读目录，不拉转录：@ 一下是「把这件事交给它」，正文由模型自己决定怎么说；
     * 页面在这儿读全套输出既慢、又会让一句话变得很重。
     */
    @JavascriptInterface
    fun listAgentRoles(): String {
        val sid = currentSessionId ?: return "[]"
        val arr = JSONArray()
        try {
            // 事实源是子会话日志索引（ChildSessionIndex），不是旧的 AgentChildCatalog ——
            // 后者随旧工具面下线，读它永远只会得到空列表（「@ 一个角色都弹不出来」就是这个原因）。
            for (c in com.mcp.agent.subagent.ChildSessionIndex.byParent(sid)) {
                arr.put(
                    JSONObject()
                        .put("id", c.childId)
                        .put("name", c.label.ifBlank { c.childId.take(8) })
                        .put("provider", c.provider)
                        .put("continuable", c.continuable)
                        .put("depth", c.depth)
                        // 摘要就是它最后一条输出——够判断「这个角色现在有没有东西可说」
                        .put("summary", c.lastOutput),
                )
            }
        } catch (e: Exception) {
            LogStore.w("AGENT", "读子会话目录失败：" + e.message)
        }
        return arr.toString()
    }
    /**
     * 再重新请求（原生 function calling 回合）。
     * OpenAI 兼容后端工具续聊：把助手发起的 tool_calls 与工具结果作为标准消息追加到无状态缓冲，
     */
    /**
     * 上游 400 `duplicate tool call ID <id>` 的判据。
     *
     * 这是**可自愈**的一类：报文里两个 tool_call 撞了同一个非空 id（同一批调用被重复登记、
     * 或 Responses 事件被重放累积时会出现）。空 id 的同类问题由 MessageSequenceRepair 在出口补号，
     * 非空重复则必须在会话层改写——出口只有一份报文，改它不解决存储里的重复，下一轮照样重发。
     */
    private fun isDuplicateToolCallError(msg: String): Boolean =
        msg.contains("duplicate tool call id", ignoreCase = true) ||
            msg.contains("duplicate tool_call id", ignoreCase = true)

    /** 该 tool_call id 是否已被历史 / 缓冲 / 本轮台账占用。 */
    private fun toolCallIdInUse(st: SessionState, id: String): Boolean {
        if (id.isBlank()) return false
        if (st.consumedToolCallIds.contains(id) ||
            st.pendingToolMeta.containsKey(id) ||
            st.pendingToolJobs.containsKey(id) ||
            st.toolCallAlias.containsValue(id)
        ) return true
        synchronized(historyLock) {
            if (st.history.any { it.toolCall?.id == id }) return true
        }
        return st.openAIMessages.any { m ->
            m.toolCalls?.any { it.id == id } == true || m.toolCallId == id
        }
    }

    /**
     * 为撞号的 incoming tool_call 分配唯一 id（`X-r2` / `call_N`）。
     *
     * 必须在**入历史与执行之前**做：`addToHistory` 的 appendTagged 也会把撞历史的工具卡
     * 改成 `X-r2`，若 live 侧仍用 `X`（或在续聊时另改成 `call_gen_1`），磁盘/seed 与 live
     * 缓冲就会从这批 tool_call 处永久失配。统一在入口改名，两边拿到同一个新 id。
     */
    private fun freshToolCallId(st: SessionState, wanted: String): String {
        val used = HashSet<String>()
        synchronized(historyLock) {
            st.history.forEach { it.toolCall?.id?.takeIf { id -> id.isNotBlank() }?.let(used::add) }
        }
        st.openAIMessages.forEach { m ->
            m.toolCalls?.forEach { if (it.id.isNotBlank()) used += it.id }
            m.toolCallId?.takeIf { it.isNotBlank() }?.let { used += it }
        }
        used.addAll(st.consumedToolCallIds)
        used.addAll(st.pendingToolMeta.keys)
        used.addAll(st.pendingToolJobs.keys.map { it.substringBefore("#dup") })
        used.addAll(st.toolCallAlias.values)
        if (wanted.isNotBlank()) {
            var n = 2
            while (!used.add("$wanted-r$n")) n++
            return "$wanted-r$n"
        }
        var n = 1
        while (!used.add("call_$n")) n++
        return "call_$n"
    }

    /**
     * 把缓冲里**非空但重复**的 tool_call id 就地改写成本轮内唯一的新 id（成对改写 tool 消息），
     * 修完返回 true 表示可以重试；找不到该 id 或没有重复可修时返回 false（按普通错误收尾，不空转重试）。
     *
     * 只改**第二次及以后**出现的那份：首份保留原 id，认领它的 tool 消息仍能配上；
     * 多出来的副本换新 id 后，若它自己没有 tool 消息，出口修复会补一条骨架，序列依然合法。
     * 新 id 由「原 id + 序号」派生而不是随机串：同样的坏缓冲重放时得到同样的新 id，前缀缓存不被无谓打掉。
     */
    private fun dedupeToolCallIds(st: SessionState, msg: String): Boolean {
        val target = com.mcp.llm.DuplicateToolCallIds.targetOf(msg) ?: return false
        // CopyOnWriteArrayList：按下标回写整条消息（不 clear/addAll），流式回调往尾部追加不受影响。
        val buf = st.openAIMessages
        val plan = com.mcp.llm.DuplicateToolCallIds.plan(buf, target) ?: return false
        // 下标可能因并发裁剪而越界：只写仍存在的槽位，不把整份缓冲覆盖掉。
        for ((i, m) in plan.replacements) {
            if (i < buf.size) buf[i] = m
        }
        LogStore.w("OPENAI", "重复 tool call id 已改写 ${plan.rewrittenCount} 处: $target")
        return true
    }

    private suspend fun continueOpenAI(
        sid: String,
        results: List<Pair<String, String>>,
        taskIntervalMs: Long,
        myEpoch: Long,
    ) {
        val st = stateFor(sid)
        // 轮次归属校验：旧轮（已被新一轮取代）绝不能拿新一轮的台账续聊，也不能复位其 busy。
        if (st.roundEpoch != myEpoch) {
            LogStore.i(
                "STOP",
                "continueOpenAI 轮次已被取代，放弃续聊 session=$sid (发起=$myEpoch 当前=${st.roundEpoch})",
            )
            return
        }
        // 发请求前最后一道闸：用户可能在 handleDone 构建 results 后才点停止。
        if (roundAborted(st)) {
            LogStore.i("STOP", "continueOpenAI 检测到本轮已作废（停止），放弃续聊 session=$sid")
            st.pendingToolMeta.clear()
            st.rejectedToolCalls.clear()
            st.pendingToolReasoning = ""
            // 本轮 read_image 登记的注入图一并作废：工具结果都不发了，图不能孤零零
            // 滞留到下一轮突然冒出来。
            com.mcp.VisionImageInbox.clear(sid)
            // 同理：本轮缓冲里的插话也没送达，快照作废，别让下一轮替它补气泡。
            st.steerRound.clear()
            st.isStopping = false
            st.isBusy = false
            return
        }
        // 续聊链从发起到流结束全程占用会话：显式置 busy（此前依赖「handleDone 不置 false」
        // 的隐式约定，一旦上游分支动过 isBusy 就会在 compress/发请求窗口漏进第二条流）。
        st.isBusy = true
        // Step 0：**这里刻意不再 trim**（旧实现在此调 trimEphemeralToolMessages）。
        //
        // 为什么删掉：trim 从尾部删连续的 assistant/tool，而续聊路径的尾部永远正是
        // 「上几轮的工具往返」。删了会有两个连锁后果：
        //  1. 模型看不到更早的工具结果，只能重复同一个调用（多步任务原地打转）；
        //  2. trim 内部调 invalidateTokenAnchor → 每轮把 provider 权威锚点清零，
        //     压力判定退回「全量字符启发式 × 全局校准系数」。这就是日志里
        //     `anchor=0@0/37` 恒定、tokens 每轮小幅抖动、估算与真实值靠一个
        //     scale 硬凑的根因。而锚点失效又让估算虚高，虚高又"证明"该 trim ——
        //     恶性循环。
        // 不 trim 后，缓冲自然累积（每轮 +2 条），锚点存活，压力 = 真实 prompt + 增量，
        // 准确性回到 provider 口径。工具往返本就是真实历史（历史上也有 toolCall.result，
        // seed 重铺能还原），留着不会产生孤儿消息；量级由压缩阈值统一兜底。
        // 第 2 步：先补回助手那条 assistant(tool_calls)（content 为空），保持 messages 合法
        // 被拒调用同样要进 assistant(tool_calls) 批次，后面才有对应的 tool 消息回传拒绝原因。
        val batch = (st.pendingToolMeta.values + st.rejectedToolCalls).sortedBy { it.callIndex }
        val toolCalls = ToolBatchReplay.calls(batch) { it }
        st.openAIMessages.add(com.mcp.llm.ChatMessage(role = "assistant", toolCalls = toolCalls, reasoning = st.pendingToolReasoning.takeIf { it.isNotBlank() }))
        // 插话在此刻领取，但**先不写进缓冲**：它必须落在本批 tool 消息之后，
        // 否则「assistant(tool_calls) → 插话 → tool(result)」会把调用与结果拆开，
        // 按位置配对的上游直接判坏结构（ResponsesApi.repairToolPairing 只能事后挪条目，会丢语气与顺序）。
        val roundExtras = mutableListOf<com.mcp.llm.ChatMessage>()
        claimSteeringInto(st, sid, roundExtras)
        // 第 4 步：为每个 tool_call 追加一条 tool 消息，顺序与 tool_calls 一致，靠 tool_call_id 归属。
        // 必须按 pendingToolMeta（即 toolCalls 的来源）遍历而非按 results：OpenAI 要求
        // assistant.tool_calls 与后续 tool 消息严格一一对应，缺一条即 400，故结果缺失时也补空串占位。
        val byId = results.toMap()
        for (meta in batch) {
            val id = meta.id
            // 取出 function calling 工具结果的纯文本 content，作为 tool 消息正文
            val wrapped = byId[meta.id] ?: ""
            val raw = extractToolContent(wrapped)
            // T4：超长结果 spill 落盘，正文替换为头/尾预览 + 定位符（best-effort，写盘失败保留原样）。
            // 完整文本仍留在 history 的 toolCall.result 中，重载会话时由 seedOpenAIMessages 还原，不丢数据。
            val spilled = ToolResultSpill.maybeSpill(context, sid, id, meta.name, raw)
            if (spilled.spilled) {
                LogStore.i("SPILL", "工具结果落盘: 工具=${meta.name} 调用=$id 会话=$sid")
            }
            st.openAIMessages.add(com.mcp.llm.ChatMessage(role = "tool", content = spilled.content, toolCallId = id))
        }
        st.pendingToolMeta.clear()
        st.rejectedToolCalls.clear()
        // 插话已由 claimSteeringInto 落成历史消息（落盘先于请求）。**必须同时追加进缓冲**：
        // 缓冲是「由历史派生」的投影，下一轮请求/重启 seed 都会带着这条 user；
        // 若只塞进本轮请求快照，下一轮续聊的缓冲里就没有它 —— 模型只看到一轮，
        // 且 live 与 seed 前缀从这一条开始分叉，后续整段缓存失效。
        // 位置在整批 tool 消息之后（坐在 assistant(tool_calls) 与 tool 之间会被上游判坏结构）。
        if (roundExtras.isNotEmpty()) {
            st.openAIMessages.addAll(roundExtras)
            // 插话确实进了**这一份请求**，此刻才补「用户说过这句话」的气泡（回执）。
            // 顺序不能反：先出气泡再拼请求，请求一旦没发出去，界面就留下一条从未送达模型的发言。
            emitSteerBubbles(sid)
        }
        // read_image（OpenAI 后端）登记的原图：作为**本轮**的附图发出 —— 与用户附件走同一条
        // 通道（user 消息的 imageUrls → Chat 的 image_url / Responses 的 input_image）。
        // 唯一的形态差异：附件挂在用户提问那条消息上，而工具调用中途要不到「用户消息」，
        // 所以追加一条附带图的 user 消息排在 tool 结果之后（tool 消息是纯文本，承载不了图），
        // 结构与插话同位、协议上合法。
        //
        // 「本轮」是硬边界，不是「攒到下一次请求」：
        //  - 图只随**本次**请求发出一次，本轮收尾（handleDone）即作废；
        //  - 绝不写进 st.openAIMessages：本方法是「每轮从缓冲重放」的模型，写进去的那条
        //    附图消息会被此后**每一个**请求重发一次（真实现场：调过一次 read_image 之后，
        //    每轮请求都带同一张 data URL，几百 KB ～ 数 MB base64，直到会话被压缩/重播才清掉）。
        //    与插话（roundExtras）同一条铁律：「本轮的东西只放进本轮快照」。
        //
        // 位置不变（本轮无插话时的内层形态）：assistant(tool_calls) → tool(result) → user(附图)。
        // 有插话时两者同属「本轮追加」，统一排在 roundMessages（缓冲 + 插话）之后。
        val visionImages = com.mcp.VisionImageInbox.drain(sid, upto = st.visionCursor)
        /** 即将随本次请求发出的图（一张都没有时为空）。 */
        val visionUrls: List<String> = visionImages.map { it.dataUrl }
        val visionExtras: List<com.mcp.llm.ChatMessage> = if (visionUrls.isEmpty()) emptyList() else {
            LogStore.i("VISION", "本轮附图注入: session=$sid 张数=${visionUrls.size}（只随本轮请求发出）")
            listOf(
                com.mcp.llm.ChatMessage(
                    role = "user",
                    content = "（附上 read_image 读到的 ${visionUrls.size} 张原图，请直接查看图片内容作答）",
                    imageUrls = visionUrls
                )
            )
        }
        // 插话与附图同属「本轮追加」，只进本轮请求快照（下方 roundMessages），不进缓冲 ——
        // 原因见上方领取处的注释。回执气泡已在领取成功后立刻发出（那里落盘先于请求）。
        // 工具续聊前压缩：工具结果往往是 token 大户，先裁剪再按需 LLM 摘要（工具定义估算计入压力）
        val tools = modelTools(sid)
        // trimEphemeral=false：上一轮残留已在本方法开头、append 之前清过；这里再清会连
        // 本轮刚 append 的工具往返一起删掉（死循环根因）。详见该参数 KDoc。
        compactOpenAIIfNeeded(sid, st, extraTokens = estimateToolsTokens(tools), trimEphemeral = false)
        val cfg = LLMConfig(
            sessionId = st.serverSessionId ?: sid,
            model = modelFor(sid),
            // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
            baseUrlOverride = profileFor(sid)?.baseUrl,
            apiKeyOverride = profileFor(sid)?.apiKey,
            temperature = auth.getOpenAITemperature(),
            maxTokens = auth.getOpenAIMaxTokens(),
            stream = true,
            thinkingEnabled = st.lastThinkingEnabled
        )
        // 两张快照，同一时刻算出来：
        //  - roundMessages：本轮真正发出去的那一份（插话 + 附图，缓冲保持不变）；
        //  - stampedBuffer：把「已附图」章盖到本轮 tool 结果后的缓冲（落回会话态，供下一轮重放）。
        // 盖章只能在这里做：本轮提问轮的缓冲是增量累积的，工具结果此刻才在缓冲尾部，
        // 早一步（工具返回时）算「给哪个 tool_call 盖章」就是在预言还没发生的事。
        // 先把变化追加到本轮缓冲，再取出站快照，否则已登记的变化要到下一轮才送达。
        rewriteVolatileInPlace(st, sid)
        val visionStamp = visionAttachmentMarks(st.openAIMessages.toList(), visionImages)
        // 插话已在上面追加进缓冲；此处只保留缓冲快照（+ 本轮附图）。
        val roundMessages = visionStamp.messages
        if (visionStamp.stamped) {
            // 章要落回会话态：下一轮重放这段历史时看到的 tool 结果必须与模型当时看到的一致。
            st.openAIMessages.clear()
            st.openAIMessages.addAll(visionStamp.messages)
            recordVisionAttachmentStamps(sid, visionStamp.attachments)
        }
        // 附图只能排在**本批全部 tool 消息之后**：插在本批 tool 与下一批调用之间会成为
        // DeepSeek 按位置配对判定的楔子（会被出站修复挪走，图静默消失）。
        val roundMessagesWithVision = if (visionExtras.isEmpty()) roundMessages else roundMessages + visionExtras
        val req = LLMRequest(volatileOutboundSurface(roundMessagesWithVision, sid), tools, cfg)
        LogStore.i("OPENAI", "工具续聊: messages=${roundMessagesWithVision.size} toolCalls=${toolCalls.size} 本轮插话=${roundExtras.size} 附图=${visionExtras.size}")
        // emitThinking=true：续聊轮的思考也要推给前端（前端按工具卡片之后线性渲染）
        // 「任务执行间隔」统一交给 streamLLM 施加（与 DeepSeek / Web 两路同口径），所有后端一致。
        streamLLM(
            req, emitThinking = true, onDone = { ev, epoch -> handleDone(ev, sid, epoch) },
            // 溢出 / 重复 id 修复后从**当前缓冲**重建（插话已在缓冲里），
            // 本轮附图不进缓冲，仍需拼回请求快照。
            requestRefresher = {
                rewriteVolatileInPlace(st, sid)
                val base = st.openAIMessages.toList()
                val withVision = if (visionExtras.isEmpty()) base else base + visionExtras
                LLMRequest(volatileOutboundSurface(withVision, sid), tools, cfg)
            },
            sid = sid,
            roundEpoch = myEpoch,
            // 「任务执行间隔」之外还要兜一个**缓存写入下界**（[cacheWriteGapMs]）：
            // 上一轮结束到本轮发出若短于 dynamicGapMs，尾部还没落进前缀缓存 → 那一截重算。
            // task_interval_sec 调到 0 时，续聊路径就只剩这条下界了。
            continuationDelayMs = maxOf(taskIntervalMs, cacheWriteGapMs(st)),
        )
    }

    /**
     * 把工具结果作为 function calling 的 tool 角色消息发给逆向 API 续聊。
     * prompt 即该 tool 消息本身（单条对象 / 多条数组），严格符合 function calling 协议，
     * 不再拼成带标注的裸文本。收到 LLM 回复后，若有新工具调用，继续异步执行 + 批量发送。
     */
    private suspend fun sendToolResultBatch(
        sid: String,
        results: List<Pair<String, String>>,
        taskIntervalMs: Long,
        myEpoch: Long,
    ) {
        val st = stateFor(sid)
        // 轮次归属校验：旧轮（已被新一轮取代）绝不能拿新一轮的台账续聊，也不能复位其 busy。
        if (st.roundEpoch != myEpoch) {
            LogStore.i(
                "STOP",
                "sendToolResultBatch 轮次已被取代，放弃续聊 session=$sid (发起=$myEpoch 当前=${st.roundEpoch})",
            )
            return
        }
        val token = auth.getToken()
        if (token.isNullOrEmpty()) {
            LogStore.e("TOOL", "sendToolResultBatch 失败: token=${token?.take(4) ?: "null"} sid=$sid")
            withContext(Dispatchers.Main) {
                emitFor(sid, "error", JSONObject().put("message", "自动续聊失败：未登录或无会话"))
            }
            st.isBusy = false
            return
        }
        // 发请求前最后一道闸：用户可能在 handleDone 构建 results 后才点停止。
        if (roundAborted(st)) {
            LogStore.i("STOP", "sendToolResultBatch 检测到本轮已作废（停止），放弃续聊 session=$sid")
            st.pendingToolMeta.clear()
            st.rejectedToolCalls.clear()
            st.pendingToolReasoning = ""
            st.isStopping = false
            st.isBusy = false
            return
        }
        st.isBusy = true
        // 把工具结果作为 function calling 的 tool 角色消息发给逆向 API（prompt 即该消息本身）：
        //   单条 -> {"role":"tool","tool_call_id":id,"content":...}；多条 -> [{"role":"tool",...}, ...]
        // 三套口径各按会话风格回传（JSON 带工具名，口径与 buildToolResult 同源）
        val names = (st.pendingToolMeta.values + st.rejectedToolCalls).associate { it.id to it.name }
        val prompt = when (protocolStyleFor(sid)) {
            PresetPromptOverride.ProtocolStyle.XML -> com.mcp.toolbox.ToolMessages.xmlResults(results)
            PresetPromptOverride.ProtocolStyle.JSON -> com.mcp.toolbox.ToolMessages.jsonResults(results, names)
            PresetPromptOverride.ProtocolStyle.LINE -> com.mcp.toolbox.ToolMessages.lineResults(results)
        }
        // 文本协议后端没有本地对话缓冲，但 inboxNextStep 里的插话/回执必须被消费：
        // 与 OpenAI 续聊同一条处理（claimSteeringInto 落历史 + 落盘），再把正文拼进本批 prompt。
        st.steerRound.clear()
        val roundExtras = mutableListOf<com.mcp.llm.ChatMessage>()
        claimSteeringInto(st, sid, roundExtras)
        val promptWithExtras = if (roundExtras.isEmpty()) prompt else buildString {
            append(prompt)
            for (m in roundExtras) {
                append("\n\n")
                append(m.content ?: "")
            }
        }
        // 插话确实进了这一份请求 → 补气泡回执（与 OpenAI 续聊同一语义）。
        if (roundExtras.isNotEmpty()) emitSteerBubbles(sid)
        st.pendingToolMeta.clear()
        st.rejectedToolCalls.clear()
        LogStore.i("TOOL", "ChatBridge 批量续聊: 发送 ${results.size} 个工具结果(tool 消息), parent=${st.parentMessageId}")

        // 续聊也要维护**变化段**（待办 / 操作记录 / 长期记忆索引）。
        //
        // 之前只有 openAIRequest 里做了这两步，而工具续聊走的是本函数：自己拼一个 LLMRequest
        // 直接 streamLLM，**绕过了 openAIRequest**。结果是续聊轮的缓冲里那条易变段停在
        // seed 时的旧位置、内容也从不刷新 —— 实测表现就是「记忆库里有两条，模型一整轮都不知道」，
        // 因为长会话里几乎每一轮都是续聊（用户提问那一轮只占很小一部分）。
        //
        // 就地刷新，**不要**用 appendVolatileSection：后者会 clear + addAll 整份缓冲（只为挪一条
        // system 段），并把 provider 锚点一并作废。而续聊正是每批工具结果都走这里 ——
        // 锚点一清，压力判定就退回「全量字符估算 × 混合系数」，表现为「没到阈值也压一次」。
        //
        // 位置固定在**缓冲末尾**（整段历史之后）：缓存按内容前缀匹配，一段变化只废它自己
        // 及其之后 —— 排末尾时「之后」是空的，前面整段 system 与历史照常命中。
        rewriteVolatileInPlace(st, sid)

        // 用进程级作用域：续聊是工具执行链的下游，不应被实例销毁掐断（否则工具结果白回传）。
        SessionStateStore.toolExecScope.launch {
            val req = LLMRequest(
                listOf(com.mcp.llm.ChatMessage(role = "tool", content = promptWithExtras)),
                null,
                LLMConfig(
                    sessionId = st.serverSessionId ?: sid,
                    model = modelFor(sid),
                    // 网关/密钥必须与 model 同源，否则请求会打到别的供应商。
                    baseUrlOverride = profileFor(sid)?.baseUrl,
                    apiKeyOverride = profileFor(sid)?.apiKey,
                    parentMessageId = st.parentMessageId,
                    thinkingEnabled = st.lastThinkingEnabled,
                    searchEnabled = false
                )
            )
            // emitThinking=true：续聊轮的思考也要推给前端（前端按工具卡片之后线性渲染）
            // 「任务执行间隔」之外还要兜一个缓存写入下界（与 OpenAI 续聊同口径）。
            streamLLM(
                req, emitThinking = true, onDone = { ev, epoch -> handleDone(ev, sid, epoch) }, sid = sid,
                roundEpoch = myEpoch,
                continuationDelayMs = maxOf(taskIntervalMs, cacheWriteGapMs(st)),
            )
        }
    }

    // ───────────────────────── 语音播放（朗读） ─────────────────────────

    /** 气泡底部「朗读」：把文本合成语音并播放。
     *  设置「使用系统文字转语音」开启时走 Android 系统 TTS（离线）；否则复用 text_to_speech 工具，
     *  由其中配置决定走 DeepSeek 原生 /v1/tools/tts（或系统离线 TTS）。
     *  异步执行（合成 + 播放），失败经 "tts_error" 事件回传前端，避免阻塞 JS 线程。 */
    @JavascriptInterface
    fun speak(text: String): String {
        if (text.isBlank()) return JSONObject().put("error", "文本为空").toString()
        // 同一时刻只允许一路朗读（2026-12 用户报：点第一个气泡开始播，再点第二个 →
        // 两个一起播）。旧实现只在前端「重复点同一个气泡」时才调 stopAudio；
        // 换气泡时前端直接 speak 新的，旧的那路（流式 AudioTrack / MediaPlayer / 系统 TTS）
        // 没人去停，于是叠在一起。这里在**每次开播前**统一停掉正在播的那一路。
        stopAudioInternal()
        stopSystemTts()
        if (auth.isAudioUseSystemTts()) {
            toolScope.launch { speakWithSystemTts(text) }
        } else {
            speakViaTts(text)
        }
        return JSONObject().put("ok", true).toString()
    }

    /** 复用 text_to_speech 工具的 handler 合成并播放（协议由设置决定），失败经 tts_error 事件回传前端。
     *  直接调 handler 而不走 toolbox.dispatch：朗读是内置能力，用户关掉「多模态」工具组、
     *  或会话 preset 收窄工具集时，dispatch 会报 unknown tool，朗读却不该因此失效。 */
    private fun speakViaTts(text: String) {
        // ⚠️ 整个函数必须在 toolScope 里跑。
        //
        // [speak] 是 @JavascriptInterface，跑在 WebView 的 JS 桥线程上；
        // 而 [TtsStreamPlayer.start] 里要 `conn.responseCode` —— 那是一次真实
        // 的 HTTP 往返（connect 15s / read 20s 的上限）。放在桥线程上会**冻住整个
        // 页面**：按钮按下没反应，其它 JS 调用也全排队。
        //
        // 旧实现的落盘路径本来就在 toolScope 里，是接流式时把网络调用挪到了线程外部，
        // 这里连同回退判断一起收进协程。
        toolScope.launch {
            // ── 先试流式：首包到达就开始出声，不必等整段合成完成 ──────────────
            // 上游本来就在流（边合成边返回），旧路径 readBytes() 把流攒干才播，
            // 于是长文本的等待 = 整段合成时间。见 [TtsStreamPlayer] 的说明。
            //
            // 返回 true 表示已开始出声 —— 这时直接返回，回调负责 tts_done / tts_error。
            // 返回 false 表示一个字节都没播（鉴权失败、连不上、网关把 pcm 改回 wav…），
            // 继续走下面的落盘 + MediaPlayer 老路：那里能吃 wav 与 base64，慢但不会失效。
            val streamed = runCatching {
                TtsStreamPlayer.start(
                    auth = auth,
                    text = text,
                    onFirstByte = { ms -> LogStore.i("TTS", "流式首包到达 ${ms}ms（此后边收边播）") },
                    onDone = { emit("tts_done", JSONObject()) },
                    onError = { msg -> emit("tts_error", JSONObject().put("error", msg)) },
                )
            }.getOrDefault(false)
            if (streamed) return@launch
            LogStore.i("TTS", "流式不可用（协议不支持或首包前失败），回退落盘播放")

            val raw = runCatching {
                com.mcp.textToSpeechTool(context, auth).handler(buildJsonObject { put("text", text) })
            }.getOrElse { e -> """{"error":"${e.message ?: e::class.simpleName}"}""" }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val audioPath = obj?.optString("audio_path", "") ?: ""
            if (audioPath.isNotBlank()) {
                val playObj = runCatching {
                    playAudioInternal(audioPath) { emit("tts_done", JSONObject()) }
                }.getOrNull()
                if (playObj != null && playObj.optString("error").isNotBlank()) {
                    emit("tts_error", JSONObject().put("error", playObj.optString("error")))
                }
            } else {
                emit("tts_error", JSONObject().put("error", obj?.optString("error") ?: "语音合成失败"))
            }
        }
    }

    /** 用 Android 系统 TTS 朗读文本（主线程初始化 + 播放，不依赖任何后端端点）。
     *  初始化成功后先设置语言（中文优先）；引擎不可用时回退到 DeepSeek 在线合成，避免朗读直接失败。 */
    private suspend fun speakWithSystemTts(text: String) {
        withContext(Dispatchers.Main) {
            val tts = systemTts
            if (tts != null && systemTtsReady) {
                startSystemTtsUtterance(tts, text)
                return@withContext
            }
            // 首次：主线程创建 TTS，onInit 成功后再设置语言并立即朗读
            val t = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    systemTtsReady = true
                    configureSystemTtsLanguage()
                    systemTts?.let { startSystemTtsUtterance(it, text) }
                } else {
                    systemTtsReady = false
                    emit("tts_notice", JSONObject().put("message", "系统文字转语音不可用（status=$status），已改用在线语音合成"))
                    speakViaTts(text)
                }
            }
            attachSystemTtsListener(t)
            systemTts = t
        }
    }

    /** 生成 utteranceId 并朗读；记录到 currentTtsUtteranceId 以便过滤被打断的旧回调。 */
    private fun startSystemTtsUtterance(tts: TextToSpeech, text: String) {
        val uid = "bubble_${System.currentTimeMillis()}"
        currentTtsUtteranceId = uid
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid)
    }

    /** 监听系统 TTS 播放进度：正常结束/出错/被停止时回传 tts_done，让前端复位「朗读中」状态。 */
    private fun attachSystemTtsListener(tts: TextToSpeech) {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { emitTtsDoneIfCurrent(utteranceId) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { emitTtsDoneIfCurrent(utteranceId) }
            override fun onError(utteranceId: String?, errorCode: Int) { emitTtsDoneIfCurrent(utteranceId) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { emitTtsDoneIfCurrent(utteranceId) }
        })
    }

    private fun emitTtsDoneIfCurrent(utteranceId: String?) {
        if (utteranceId == currentTtsUtteranceId) emit("tts_done", JSONObject())
    }

    /** 为系统 TTS 选择可用语言：中文优先，其次跟随系统默认，最后回退英文。 */
    private fun configureSystemTtsLanguage() {
        val tts = systemTts ?: return
        val candidates = listOf(
            Locale.SIMPLIFIED_CHINESE,
            Locale.CHINA,
            Locale.TRADITIONAL_CHINESE,
            Locale.getDefault(),
            Locale.US
        )
        for (loc in candidates) {
            val r = tts.setLanguage(loc)
            if (r == TextToSpeech.LANG_AVAILABLE ||
                r == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
                r == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE) {
                return
            }
        }
    }

    /** 播放本地音频（TTS 输出闭环），仅限应用私有目录，避免越界读取。 */
    @JavascriptInterface
    fun playAudio(path: String): String {
        return playAudioInternal(path, null).toString()
    }

    /** 播放本地音频，可选在自然播放结束时回调（TTS 朗读用于回传 tts_done）。 */
    private fun playAudioInternal(path: String, onComplete: (() -> Unit)?): JSONObject {
        val err = validateAudioPath(path)
        if (err != null) return JSONObject().put("error", err)
        var fis: java.io.FileInputStream? = null
        return runCatching {
            stopAudioInternal()
            val mp = MediaPlayer()
            // 用 FileDescriptor 而非文件路径：应用私有目录的文件在部分机型上
            // setDataSource(path)+prepare() 会抛 "Prepare failed.: status=0x1"；
            // 走 fd 是 Android 读私有文件的推荐方式，MediaPlayer 会自行 dup fd。
            fis = java.io.FileInputStream(path)
            mp.setDataSource(fis.fd)
            mp.prepare()
            // prepare 完成后源 fd 可安全关闭（MediaPlayer 已持有自己的副本）。
            runCatching { fis?.close() }
            fis = null
            if (onComplete != null) {
                mp.setOnCompletionListener { onComplete() }
            }
            mp.start()
            currentPlayer = mp
            JSONObject().put("ok", true).put("duration", mp.duration)
        }.getOrElse { e ->
            JSONObject().put("error", e.message ?: e.toString())
        }.also {
            runCatching { fis?.close() }
        }
    }

    /** 停止正在播放的音频；同时释放系统 TTS 引擎（不占用）。 */
    @JavascriptInterface
    fun stopAudio(): String {
        stopAudioInternal()
        stopSystemTts()
        return JSONObject().put("ok", true).toString()
    }

    /** 停止并关闭系统 TTS，置空实例，使下次朗读重新初始化，避免长期占用引擎。 */
    private fun stopSystemTts() {
        runCatching { systemTts?.stop() }
        runCatching { systemTts?.shutdown() }
        systemTts = null
        systemTtsReady = false
        currentTtsUtteranceId = null
    }

    private fun validateAudioPath(path: String): String? {
        if (path.isBlank()) return "音频路径为空"
        val f = File(path)
        if (!f.exists() || !f.isFile) return "音频文件不存在"
        val root = context.filesDir.canonicalPath.trimEnd('/')
        val target = f.canonicalPath
        return if (target != root && !target.startsWith("$root/")) "路径越界" else null
    }

    private fun stopAudioInternal() {
        // 流式播放不走 MediaPlayer（那边是 AudioTrack + 后台线程），必须单独停：
        // 否则「再点一次朗读」只会停掉落盘路径，流式还在继续出声。
        runCatching { TtsStreamPlayer.stop() }
        runCatching {
            currentPlayer?.let { p ->
                if (p.isPlaying) p.stop()
                p.release()
            }
        }
        currentPlayer = null
    }

    // ───────────────────────── 附件上传（通用附件：图片/音频/文本/其他） ─────────────────────────

    /** 附件元数据（前端持有，发送时回传；仅元数据，内容发送时由原生重读）。 */
    private data class AttachmentMeta(val path: String, val name: String, val mime: String, val kind: String)

    /**
     * 一个「已经由原生读取并编码好、等着随下一次请求发出」的附件。
     *
     * 内容是**在原生侧算好**的（data URL / 转写文本）：页面只认路径是不行的 ——
     * 那些路径随时可能被系统回收（`content://` 尤其），而图片必须按原字节进请求。
     * 它按会话登记（[SessionState.pendingAttachments]），发送时由 [takePreparedAttachments] 领走。
     */
    internal data class PreparedAttachment(
        val path: String,
        val name: String,
        val mime: String,
        val kind: String,
        /** 图片：`data:image/…;base64,…`；音频：转写文本；文本：文件内容。 */
        val content: String,
    )

    /** 前端点「附件」按钮：请求宿主 Fragment 拉起系统文件选择器（多选）。 */
    @JavascriptInterface
    fun pickAttachments(): String {
        onPickAttachmentsRequest?.invoke()
        return JSONObject().put("status", "pending").toString()
    }

    /** 由宿主 Fragment 在文件选择结果回调注入：逐个处理选中 uri，回传元数据给前端。 */
    fun onAttachmentsPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        // 回调发生在文件选择器返回之后，此刻**没有任何页面参与**：
        // 用 emit（只推 frontWebView）会让元数据投给「当下恰好在前台的那个会话」。
        // 用户在 A 会话点附件、选择期间切到 B，附件就会被塞进 B 的输入条；
        // 而 B 里发出去时 currentSessionId 已是 B —— 图片落在错的会话，A 那边什么都没收到。
        // 这里把出发时的会话钉住，回传也定向投给它。
        val sid = currentSessionId
        appScope.launch {
            val arr = JSONArray()
            val prepared = ArrayList<PreparedAttachment>()
            for (uri in uris) {
                val meta = processAttachment(uri) ?: continue
                arr.put(meta)
                // 内容在原生这边就算好并登记进会话态：页面只拿到「有个附件」的元数据，
                // 真正随请求发出的是这里的字节。页面被复用/重建都不会让图消失。
                try {
                    prepared += prepareAttachment(meta)
                } catch (e: Exception) {
                    LogStore.w("ATTACH", "附件预处理失败 $meta: ${e.message}")
                    // 预处理失败就不该让它出现在输入条上：宁可当场报错，也不要给用户一张发不出去的图。
                    emitFor(sid, "attachment_error", JSONObject()
                        .put("sessionId", sid ?: "").put("message", e.message ?: "附件读取失败"))
                    return@launch
                }
            }
            // sessionId 随载荷下发：页面据此核对归属（它可能已被切到别的会话）。
            if (arr.length() > 0) {
                sid?.let { stateFor(it).pendingAttachments.addAll(prepared) }
                LogStore.i("ATTACH", "附件就绪 session=$sid 条数=${arr.length()}")
                emitFor(sid, "attachments_picked", JSONObject().put("sessionId", sid ?: "").put("attachments", arr))
            } else {
                LogStore.w("ATTACH", "附件全部处理失败 session=$sid 选中=${uris.size}")
                emitFor(sid, "attachment_error", JSONObject().put("sessionId", sid ?: "").put("message", "没有可用的附件"))
            }
        }
    }

    /** 把附件元数据读成「可直接进请求」的内容（图片 data URL / 语音转写 / 文本正文）。 */
    private suspend fun prepareAttachment(meta: JSONObject): PreparedAttachment {
        val att = AttachmentMeta(
            path = meta.optString("path"),
            name = meta.optString("name").ifBlank { "附件" },
            mime = meta.optString("mime"),
            kind = meta.optString("kind").ifBlank { "other" },
        )
        val content = when (att.kind) {
            "image" -> {
                // 图片内容（base64 data URL）延迟到发送时再读：选完不发的图不再常驻一整份
                // base64（用户连选几张 8MB 图后放弃，旧实现会一直占到发下一轮）。
                // 原件已在 processAttachment 拷贝到应用私有目录，发送时读不会丢；
                // 这里仍提前校验文件存在/非空，保持「选完就能发现坏图」的及时失败。
                val f = File(att.path)
                if (!f.isFile) throw IllegalStateException("图片「${att.name}」不存在（${att.path}）")
                if (f.length() <= 0L) throw IllegalStateException("图片「${att.name}」是空文件")
                ""
            }
            "audio" -> transcribeAttachment(att.path)
            // 文档不在这里读字节：它要整份上传换 file_id，读成字符串既浪费内存又没用
            //（PDF/docx 是二进制）。原件留在磁盘上由 OpenAIClient 上传。
            "document" -> ""
            else -> readTextAttachment(att.path)
        }
        return PreparedAttachment(att.path, att.name, att.mime, att.kind, content)
    }

    /**
     * 领走本会话待发的附件。
     *
     * 领走 = 从会话态删除，语义与插话队列一致：一个附件只随一条请求发出一次，
     * 用户若重发要重新选。这样「请求里带图」与「输入条上的图」始终是同一批东西。
     */
    private fun takePreparedAttachments(sid: String): List<PreparedAttachment> {
        val st = stateFor(sid)
        val all = st.pendingAttachments.toList()
        st.pendingAttachments.clear()
        return all
    }

    /** 把选中的 content uri 拷贝到应用私有目录并生成附件元数据；小图附带 data URL 预览。 */
    private fun processAttachment(uri: Uri): JSONObject? {
        return try {
            LogStore.d("ATTACH", "处理附件 uri=$uri")
            val mime = context.contentResolver.getType(uri) ?: guessMimeByUri(uri)
            val name = queryDisplayName(uri) ?: "附件"
            val kind = classifyAttachment(mime, name)
            val dir = File(context.filesDir, "attachments").apply { mkdirs() }
            val out = File(dir, "${System.currentTimeMillis()}_${sanitizeFileName(name)}")
            // 流式落盘：旧实现先 readBytes() 把整份附件读进 Java 堆再写盘 —— 一个几百 MB 的
            // 视频/压缩包附件就会直接 OOM（附件本可以是任意大小）。这里边读边写，内存只占缓冲。
            val copied = try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                } ?: return null
            } catch (e: Exception) {
                runCatching { out.delete() }
                throw e
            }
            if (copied <= 0L) {
                runCatching { out.delete() }
                return null
            }

            val o = JSONObject()
                .put("path", out.absolutePath)
                .put("name", name)
                .put("mime", mime)
                .put("kind", kind)
                .put("size", copied)
            if (kind == "image" && copied <= MAX_IMAGE_PREVIEW_BYTES) {
                // 只有小图才需要 data URL 预览；此时文件已落盘，按上限读回即可。
                val previewBytes = runCatching { out.readBytes() }.getOrNull()
                if (previewBytes != null && previewBytes.isNotEmpty()) {
                    o.put("preview", "data:$mime;base64," + Base64.encodeToString(previewBytes, Base64.NO_WRAP))
                }
            }
            o
        } catch (e: Exception) {
            LogStore.w("ATTACH", "处理附件失败: ${e.message}")
            null
        }
    }

    /** 发送带附件的消息：图片作为多模态 image_url、文本文件读取内容注入、音频转写后注入；
     *  其余二进制仅附占位说明。DeepSeek 逆向协议走 file/upload_file → ref_file_ids 通道，
     *  OpenAI 兼容协议走 image_url 数组通道。 */
    @JavascriptInterface
    fun sendMessageWithAttachments(prompt: String, thinking: Boolean, search: Boolean, attachmentsJson: String): String =
        // 显式告诉原生「这条是带附件的」：附件送不达时必须报错，不能静默降级成一条纯文字消息。
        // 判据不是 attachmentsJson 非空 —— 页面可能只选中了一个已被系统回收的文件 uri，
        // 解析出来是空列表，而用户的意图仍然是「发表」。
        sendMessageWithAttachmentsFor(currentSessionId, prompt, thinking, search, attachmentsJson, expectAttachments = true)

    /** 指定会话发送带附件的消息（同 [sendMessageFor]：会话 id 入口捕获一次）。 */
    internal fun sendMessageWithAttachmentsFor(
        sid0: String?,
        prompt: String,
        thinking: Boolean,
        search: Boolean,
        attachmentsJson: String,
        expectAttachments: Boolean = false,
    ): String {
        if (sid0.isNullOrEmpty()) return JSONObject().put("ok", false).put("error", "未选择会话").toString()
        // 发送权在此处就占用（而不是等到 innerSendMessage 开头）：附件转码 / 图片上传可能耗时几十秒，
        // 那段时间里 isBusy 仍为 false 的话，点「停止」会被 stopStream 的守卫静默忽略，
        // 上传照跑、请求照发，用户紧接着再发就被「上一条消息尚未完成」挡回。
        val st = stateFor(sid0)
        if (!hasCredentials()) {
            emitFor(sid0, "error", JSONObject().put("message", "未登录或未选择会话"))
            return JSONObject().put("ok", false).put("error", "未登录或未选择会话").toString()
        }
        if (!claimSend(st)) {
            emitFor(sid0, "error", JSONObject().put("message", "上一条消息尚未完成"))
            return JSONObject().put("ok", false).put("error", "上一条消息尚未完成").toString()
        }
        // 附件在任何异步动作之前**先解析出来**：这一步失败（页面挂了附件、原生一条也读不到，
        // 典型是 uri 已被系统回收）属于**同步拒绝**，必须当场把 ok=false 还给页面。
        // 旧实现在协程里解析，同步侧永远回 ok=true，页面于是清空附件条、收起输入框，
        // 而那条消息可能一条附件都没带上 —— 用户看到自己的图发出去了，模型却说没收到。
        val attachments = try {
            parseAttachments(attachmentsJson)
        } catch (e: Exception) {
            // 会话态里还有原生预读好的附件时，页面这份 JSON 坏了不影响本次发送：
            // 真正的字节来自 prepared，页面这份只是清单。若没有预读结果，才如实拒绝。
            if (st.pendingAttachments.isEmpty()) {
                st.isBusy = false   // 发送权刚拿到，解码失败就必须还回去
                return JSONObject().put("ok", false).put("error", e.message ?: "附件解析失败").toString()
            }
            LogStore.w("ATTACH", "附件清单解析失败但原生已有预读结果 session=$sid0: ${e.message}")
            emptyList()
        }
        // 判据是「原生手里到底有没有图」：页面回传为空但会话态里有预读结果，照样可以发
        // （页面被复用/重建后它记不住之前选过什么，而原生记得）。两边都空才是真没送达。
        if (expectAttachments && attachments.isEmpty() && st.pendingAttachments.isEmpty()) {
            st.isBusy = false
            val why = "附件没有送达：没能读取到任何文件（文件可能已被系统回收，请重新选择）"
            emitFor(sid0, "error", JSONObject().put("message", why))
            return JSONObject().put("ok", false).put("error", why).toString()
        }
        // launchSend 登记 sendJob：转码 / 上传这段「还没有 streamJob」的窗口里，
        // 停止靠这个句柄才能真正打断（见 [SessionState.sendJob]）。
        launchSend(sid0) {
            val imageUrls = mutableListOf<String>()
            val parts = mutableListOf<String>()   // 附件内容注入块（文本/音频转写）
            val imagePaths = mutableListOf<Pair<String, String>>()   // (path, name) 仅 DEEPSEEK 分支用
            // 文档附件（PDF / docx / pptx …）：OpenAI 兼容分支走 Files API 上传换 file_id，
            // 与图片是两条独立通道——图片走 image_url，不需要上传，也不会被这个开关影响。
            val documentPaths = mutableListOf<String>()
            val isDeepSeek = auth.getBackend() == BackendType.DEEPSEEK_REVERSE
            val isOpenAIBackend = auth.getBackend() == BackendType.OPENAI
            // 真正的图来自**会话态**里预读好的那一批（onAttachmentsPicked 已登记），
            // 不再按页面回传的 path 现场重读：页面被复用/路径被系统回收时，那次重读会静默落空，
            // 于是「界面上挂着图、请求里一条图都没有」——正是这轮反复出现的事故。
            val preparedNow = takePreparedAttachments(sid0)
            LogStore.i("ATTACH", "发送附件 session=$sid0 已就绪=${preparedNow.size} 页面回传=${attachments.size}")

            // 附件「送不达」必须当场失败，不能降级成一条纯文字消息。
            // 旧实现每个分支都用 runCatching / ?:null 兜住（fileToDataUrl 吞异常、readTextAttachment
            // 吞异常、上传失败返回 null），于是图片读不出来时它**什么都不加**，请求照发 ——
            // 用户看到自己的图挂在气泡上、输入框已清空，模型却回答「我没收到任何图片」。
            // 那是拿一个静默降级换掉了一个真实的读取错误，正是要消除的那类兜底。
            // 先消费预读结果：它是**原生此刻已持有字节**的那一份，与输入条上的图一一对应。
            for (p in preparedNow) {
                when (p.kind) {
                    "image" -> {
                        val imageContent = if (p.content.isNotBlank()) {
                            p.content
                        } else {
                            // prepareAttachment 对图片只登记路径；发送这一刻才编码，
                            // 请求序列化完即可释放，不再在会话态里常驻。
                            readImageDataUrl(
                                AttachmentMeta(path = p.path, name = p.name, mime = p.mime, kind = p.kind)
                            )
                        }
                        imageUrls.add(imageContent)
                        if (isDeepSeek) imagePaths.add(p.path to p.name)
                    }
                    "audio" -> parts += "\n\n【语音转写：${p.name}】\n${p.content}"
                    "document" -> documentPaths.add(p.path)
                    else -> if (p.content.isNotBlank()) parts += "\n\n【附件文件：${p.name}】\n${p.content}"
                }
            }
            // 页面回传里的条目只在「没有预读结果」时才走现场读取（例如页面缓存了上一轮未登记的附件）。
            for (att in if (preparedNow.isEmpty()) attachments else emptyList()) {
                when (att.kind) {
                    "image" -> {
                        // 图片本身已作为真正的多模态输入送达模型（OpenAI: image_url；DeepSeek: ref_file_ids），
                        // 不再往 prompt 文本里插 [图片: xxx] 占位——那样会让模型在只有图片、
                        // 无用户文字时把占位符当成唯一可见内容并复述给用户。
                        imageUrls.add(readImageDataUrl(att))
                        if (isDeepSeek) imagePaths.add(att.path to att.name)
                    }
                    "audio" -> parts += "\n\n【语音转写：${att.name}】\n${transcribeAttachment(att.path)}"
                    "document" -> documentPaths.add(att.path)
                    "text" -> {
                        val text = readTextAttachment(att.path)
                        if (text.isNotBlank()) parts += "\n\n【附件文件：${att.name}】\n$text"
                    }
                    else -> {
                        // 二进制里也可能有可读文本（脚本、配置、日志）；真的读不出可读内容时
                        // 这条附件没有任何承载通道，只能如实报错。
                        val text = readTextAttachment(att.path)
                        if (text.isNotBlank()) parts += "\n\n【附件文件：${att.name}】\n$text"
                        else throw IllegalStateException("附件「${att.name}」无法读取内容（不是文本，也不是图片/音频）")
                    }
                }
            }


            val finalPrompt = buildString {
                append(prompt)
                if (parts.isNotEmpty()) append("\n" + parts.joinToString("\n"))
                // 图片本身通过 imageUrls / refFileIds 通道送达，模型已"看到"图像；
                // 此处**不要**再插入 [图片: xxx] 占位——模型会把占位符当成唯一可见内容，
                // 直接复述给用户（DeepSeek 实测：prompt="[图片: xxx]" 时回复就是 "[图片: xxx]"）。
                // 若 prompt 为空且无其它注入，给一个默认视觉指令兜底，避免 completion 拿到空 prompt。
                if (isBlank() && imagePaths.isNotEmpty()) append("描述这张图片的内容。")
            }.ifEmpty { prompt }

            // DeepSeek 逆向协议：图片走 upload_file + ref_file_ids；先在这里同步上传/解析，
            // 得到 file_id 列表后交给 innerSendMessage 塞进 LLMConfig.refFileIds。
            // 附件发送同样含上下文压缩网络调用：在 IO 协程里执行，不在主线程同步等待。
            // 上传失败同样如实抛出：之前的 catch 把异常压成 null，于是「图没传上去」被静默变成
            // 「发一条没有图的提问」，模型自然说没见过图。停止（CancellationException）继续穿透。
            val refFileIds: List<String>? = if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE && imagePaths.isNotEmpty()) {
                uploadImagesForDeepSeek(imagePaths)
            } else null

            // 发送权已在上方占用，这里不能再抢（claimLock = false），否则必然 claim 失败。
            // 附件地址在**这里**交进去（prepare 出来的那些文件的 path）：进了 innerSendMessage
            // 再去读会话态只会读到空表（takePreparedAttachments 已经领走），历史里就会只剩正文。
            val attachPaths = if (preparedNow.isNotEmpty()) {
                preparedNow.filter { it.kind == "image" }.map { it.path }
            } else {
                // 页面回传路径（旧缓存 / 未登记到 pendingAttachments 的兜底）同样要写进历史，
                // 否则 seed 重放时这条图片消息的路径行缺失，imageUrls 也还原不回来。
                attachments.filter { it.kind == "image" }.map { it.path }
            }
            // 文档路径则**原样**往下交（不在这里上传）：上传要用到 baseUrl / apiKey / 档案开关，
            // 那三样只有 OpenAIClient 看得见；这里上传会让"用哪个网关的 key"出现第二个真相源。
            if (documentPaths.isNotEmpty() && !isOpenAIBackend) {
                // DeepSeek 逆向协议没有 Files API 通道，文档只能作为文本注入——
                // 而 PDF/docx 是二进制，读不出正文。与其静默丢掉，不如当着用户的面失败。
                throw IllegalStateException(
                    "当前后端不支持文档附件（${documentPaths.size} 个）：" +
                        "仅 OpenAI 兼容后端可发送 PDF / Word / PPT 等文档。",
                )
            }
            // 文档名清单并入正文：file / input_file 块里只有 file_id，模型看不见文件名，
            // 多份文档时无法在回答里指向「哪一份」。清单顺序与 documentPaths 严格同序，
            // 因而与协议块的顺序一致（见 documentsInventoryText 的已知限制说明）。
            // 空路径列表时返回空串，不改动正文——对无文档的每一轮零影响。
            val withDocs = if (documentPaths.isEmpty()) finalPrompt
                           else finalPrompt + documentsInventoryText(documentDisplayNames(documentPaths))
            innerSendMessage(
                sid0, withDocs, thinking, search, imageUrls, refFileIds,
                claimLock = false,
                imagePaths = attachPaths,
                documentPaths = documentPaths,
            )
        }
        // 附件读不出 / 上传失败会作为异常从 launchSend 抛出，经 onSendFailed 统一收尾：
        // 释放发送权、emitFor("error") 把原因告诉前端。这里不再单独兜一层 ——
        // 两处收尾会互相覆盖，而「谁负责把 isBusy 放回去」只能有一个答案。
        return JSONObject().put("ok", true).toString()
    }

    /**
     * 本轮随附文档的**纯文本清单**（模型在 file / input_file 块里只看得到 file_id，看不到文件名）。
     *
     * 为什么由 ChatBridge 侧追加而不是客户端侧：清单属于「给模型的话」，与用户提问同一条消息；
     * 客户端只负责把 file_id 渲染成协议块，不该往正文里塞字（那会让同一份请求体随协议变化）。
     *
     * 已知限制：file_id 在 OpenAIClient 上传后才存在，而这里有上传前就要定稿 prompt。
     * 因此清单**不含 file_id**，只给文件名与「按顺序对应」的承诺——
     * 块顺序与清单顺序必须一致，否则模型会张冠李戴。
     */
    private fun documentsInventoryText(names: List<String>): String {
        if (names.isEmpty()) return ""
        val sb = StringBuilder("\n\n【本轮随附文档】")
        for ((i, n) in names.withIndex()) {
            sb.append("\n- ").append(n).append("（第 ").append(i + 1).append(" 份）")
        }
        return sb.toString()
    }

    /**
     * 文档附件的显示名（按 [documentPaths] 同序）。
     *
     * 只取文件名不取全路径：全路径会暴露用户目录结构，且对模型判断「这是哪份文档」毫无增益。
     */
    private fun documentDisplayNames(paths: List<String>): List<String> =
        paths.map { java.io.File(it).name }
    /**
     * 批量把图片附件上传到 DeepSeek 并等待解析完成，返回 file_id 列表（顺序与入参一致）。
     * 任何一张失败则整体失败。
     *
     * 并发上限 3：每张图各自申请独立的 PoW 挑战，天然可并行；但 PoW 是纯 CPU 暴力搜索
     *（difficulty=144000），并发过高会互相抢占、总时长反而变长，也容易触发服务端限流。
     * 按 concurrency 分批提交，保证同时在途最多 concurrency 张。
     */
    private suspend fun uploadImagesForDeepSeek(images: List<Pair<String, String>>): List<String> {
        val token = auth.getToken()
            ?: throw IllegalStateException("DeepSeek 图片上传需先登录")
        if (images.isEmpty()) return emptyList()
        val concurrency = 3
        return coroutineScope {
            images.chunked(concurrency).flatMap { batch ->
                batch.map { (path, name) ->
                    async { uploadOneImageForDeepSeek(token, path, name) }
                }.awaitAll()
            }
        }
    }

    /** 上传单张图片并等待服务端解析完成；返回 file_id。 */
    private suspend fun uploadOneImageForDeepSeek(token: String, path: String, name: String): String {
        val f = java.io.File(path)
        if (!f.exists() || !f.isFile) throw IllegalStateException("图片文件不存在：$path")
        val fileId = com.mcp.deepseek.DeepSeekApi.uploadImage(token, f)
        val tokens = com.mcp.deepseek.DeepSeekApi.waitForFileReady(token, fileId)
        LogStore.i("ATTACH", "DeepSeek 图片已上传：$name → $fileId" +
            (if (tokens >= 0L) "（token_usage=$tokens）" else ""))
        return fileId
    }

    /**
     * 解析前端传来的附件列表。**解析失败要抛**，不能返回空列表。
     *
     * 旧实现用 runCatching 兜成空列表：格式一旦不对（字段改名、或多端版本不一致），页面以为
     * 「后端收到了附件」，后端其实拿到了空数组 —— 于是发出一版没有任何附件的普通提问，
     * 用户看到的却是自己那张图。返回空列表还剥夺了调用方分辨「没附件」与「附件解析坏了」的能力。
     */
    private fun parseAttachments(json: String): List<AttachmentMeta> {
        if (json.isBlank()) return emptyList()
        val arr = JSONArray(json)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                    ?: throw IllegalStateException("附件列表第 ${i + 1} 项不是对象：$json".take(300))
                val path = o.optString("path")
                if (path.isBlank()) throw IllegalStateException("附件列表第 ${i + 1} 项缺少 path")
                add(
                    AttachmentMeta(
                        path = path,
                        name = o.optString("name").ifBlank { "附件" },
                        mime = o.optString("mime"),
                        kind = o.optString("kind").ifBlank { "other" }
                    )
                )
            }
        }
    }

    /**
     * 读一张图片并编码成 data URL。
     *
     * 读不出来就抛：调用方（[sendMessageWithAttachmentsFor]）已经把「附件必须送达」当成前置条件，
     * 在这里返回 null 会让那条图片从请求里凭空消失，用户却以为发出去了。
     */
    /**
     * data URL 缓存（path|size|mtime → dataUrl 字符串），**有上限**（IMAGE_URL_CACHE_BYTES）。
     *
     * 为什么必须有：seed 重建缓冲时（imageUrlsOf）每张历史图片都要读盘 + base64 编码一次，
     * 每次得到一份**新的** 1MB 级 String；同一张图在「多次 seed / 多次请求」后堆里就留下
     * 多份独立副本（hprof 实测：3ca42c11 的 21 张图曾留下 153 份 base64 串 ≈ 108MB，堆
     * 512MB 直接被填满 → 20:04 OOM）。缓存后同一张图只有一份 String，所有
     * ChatMessage.imageUrls 共用它。
     *
     * 正确性：key 带 size + mtime —— 文件被改过就是 miss，重新编码。
     * 淘汰：LRU，累计超过 IMAGE_URL_CACHE_BYTES 就丢最老的（宁可重编码，也不能让缓存自身吃满堆）。
     */
    /** data URL 缓存上限（字符）：超过就 LRU 淘汰。4 张 1.1MB 图 ≈ 4.4M 字符的 4 倍 → 取 8M。 */
    private val IMAGE_URL_CACHE_BYTES: Long = 8L * 1024 * 1024

    private val imageDataUrlCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {}
    private var imageDataUrlCacheBytes = 0L

    private fun cachedReadImageDataUrl(att: AttachmentMeta, f: File): String? {
        val key = att.path + "|" + f.length() + "|" + f.lastModified()
        synchronized(imageDataUrlCache) {
            val hit = imageDataUrlCache[key]
            if (hit != null) return hit
        }
        return null
    }

    private fun rememberImageDataUrl(att: AttachmentMeta, f: File, url: String) {
        val key = att.path + "|" + f.length() + "|" + f.lastModified()
        synchronized(imageDataUrlCache) {
            if (imageDataUrlCache.containsKey(key)) return
            while (imageDataUrlCacheBytes + url.length > IMAGE_URL_CACHE_BYTES && imageDataUrlCache.isNotEmpty()) {
                val it = imageDataUrlCache.entries.iterator()
                val e = it.next()
                imageDataUrlCacheBytes -= e.value.length
                it.remove()
            }
            imageDataUrlCache[key] = url
            imageDataUrlCacheBytes += url.length
        }
    }

    private fun readImageDataUrl(att: AttachmentMeta): String {
        val f = File(att.path)
        if (!f.isFile) throw IllegalStateException("图片「" + att.name + "」不存在（" + att.path + "）")
        if (f.length() <= 0L) throw IllegalStateException("图片「" + att.name + "」是空文件")
        // 缓存命中直接返回同一份 String（所有引用方共享它，不再各造一份 1MB 副本）。
        cachedReadImageDataUrl(att, f)?.let {
            com.mcp.llm.JsonStreamWriter.registerDataUrlName(it, att.name)
            return it
        }
        val mime = att.mime.ifBlank {
            java.net.URLConnection.guessContentTypeFromName(att.name) ?: "image/jpeg"
        }
        // 流式 Base64：旧实现 readBytes()（原图一份）+ encodeToString（base64 一份）+
        // 字符串拼接（又一份）三份同时在堆。这里只保留 base64 输出缓冲与最终 String，
        // 图片再大也不再多出一份原图字节数组。
        val prefix = "data:$mime;base64,"
        val est = ((f.length() + 2L) / 3L) * 4L
        if (est > Int.MAX_VALUE - prefix.length.toLong()) {
            throw IllegalStateException("图片「${att.name}」过大，无法编码为 data URL")
        }
        val out = java.io.ByteArrayOutputStream(prefix.length + est.toInt())
        out.write(prefix.toByteArray(Charsets.UTF_8))
        f.inputStream().use { input ->
            android.util.Base64OutputStream(out, Base64.NO_WRAP).use { b64 ->
                input.copyTo(b64, 48 * 1024)
            }
        }
        val url = out.toString("US-ASCII")
        rememberImageDataUrl(att, f, url)
        // 登记 data URL → 文件名：落盘流水折叠标记要带名字（同尺寸的截图光看字符数分不清）。
        com.mcp.llm.JsonStreamWriter.registerDataUrlName(url, att.name)
        return url
    }

    /**
     * 读一个附件的文本内容（脚本 / 配置 / 日志这类）。读不出来就抛，理由同上。
     *
     * 超限仍返回「未读取内容」的说明而不是抛错：文件**确实读到了**，只是按设计不整份注入 ——
     * 这与「文件消失」是两件事，不能混成同一个静默分支。
     */
    private fun readTextAttachment(path: String): String {
        val f = File(path)
        if (!f.isFile) throw IllegalStateException("附件不存在（$path）")
        // 先看长度再决定读不读：旧实现总是 readBytes() 整份进堆，再判断是否超过 512KB。
        if (f.length() > MAX_TEXT_ATTACH_BYTES) {
            return "（文件过大，超出 ${MAX_TEXT_ATTACH_BYTES / 1024}KB，未读取内容）"
        }
        val bytes = f.readBytes()
        return if (bytes.size > MAX_TEXT_ATTACH_BYTES) {
            "（文件过大，超出 ${MAX_TEXT_ATTACH_BYTES / 1024}KB，未读取内容）"
        } else {
            bytes.toString(Charsets.UTF_8)
        }
    }

    /** 语音转写：转不出来就抛（附件没送达就是没送达，不能静默丢一句「语音」）。 */
    private suspend fun transcribeAttachment(path: String): String {
        val raw = toolbox.dispatch("transcribe_audio", JSONObject().put("path", path).toString())
        val obj = JSONObject(raw)
        return obj.optString("text", "").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("语音转写失败：" + obj.optString("error", raw.take(200)))
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndex(OpenableColumns.DISPLAY_NAME)) else null
        }
    } catch (e: Exception) { null }

    private fun guessMimeByUri(uri: Uri): String {
        val ext = queryDisplayName(uri)?.substringAfterLast('.', "")?.lowercase() ?: ""
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").take(120).ifBlank { "file" }

    private fun classifyAttachment(mime: String, name: String): String = when {
        mime.startsWith("image/") -> "image"
        mime.startsWith("audio/") -> "audio"
        mime.startsWith("text/") -> "text"
        // 文档：二进制且只能靠 Files API 交给模型。在 mime 之后、扩展名文本白名单之前判定，
        // 因为 PDF 的 mime 是 application/pdf、docx 是 application/vnd.openxmlformats-…，
        // 都会落进 else 分支被当成 "other" 去读文本（读出来是乱码或空）。
        name.substringAfterLast('.', "").lowercase() in DOCUMENT_EXTENSIONS -> "document"
        else -> when (name.substringAfterLast('.', "").lowercase()) {
            "md", "markdown", "txt", "json", "xml", "yaml", "yml", "csv", "log",
            "kt", "java", "py", "js", "ts", "tsx", "jsx", "html", "css", "sh",
            "properties", "gradle", "ini", "toml", "rst", "sql" -> "text"
            else -> "other"
        }
    }

    // ────────────── 预设（运行模式）切换 ──────────────

    /**
     * 列出所有可用预设（含默认 FULL）。前端顶栏下拉初始化时调用一次。
     * 返回 JSON 数组：`[{ id, name, description }]`。
     */
    @JavascriptInterface
    fun listPresets(): String {
        val arr = JSONArray()
        PresetManager.list().forEach { p ->
            arr.put(JSONObject()
                .put("id", p.id)
                .put("name", p.name)
                .put("description", p.description))
        }
        return arr.toString()
    }

    /**
     * 当前会话目标的**结构化**状态，供前端目标条渲染。
     *
     * 为什么不让前端解析 [GoalStore.toMarkdown]：那是给人看的文案，措辞一变按钮就错位。
     * 按钮可用性属于状态机，必须由后端按 phase / activation 直接给出（commands）。
     *
     * 返回 `{goal: {...}|null, commands: [...], corrupt?: true, error?: string}`。
     * 注意这里**不调用 stateFor**：刷新状态是只读动作，不能顺手创建会话态——
     * 创建会话态会触发「会话开始边界 → disarm」，等于每刷一次目标条就撤销一次续跑授权。
     */
    private fun goalStateJson(sid: String): JSONObject {
        fun empty() = JSONObject().put("goal", JSONObject.NULL).put("commands", JSONArray())
        val armed = GoalStore.isArmed(sid)
        val g = try {
            GoalStore.get(context, sid)
        } catch (e: GoalStore.GoalCorruptException) {
            return empty().put("corrupt", true)
                .put("message", e.message ?: "目标记录已损坏")
        } catch (e: Exception) {
            return empty().put("error", e.message ?: "目标记录读取失败")
        }
        if (g == null) return empty()

        // 可用动作 = 状态机允许的转换，前端不自行推断。
        val commands = JSONArray()
        when (g.phase) {
            GoalStore.PHASE_ACTIVE -> {
                commands.put("edit")
                commands.put(if (armed) "pause" else "resume")
                commands.put("complete")
                commands.put("clear")
            }
            GoalStore.PHASE_PAUSED, GoalStore.PHASE_BLOCKED -> {
                commands.put("edit")
                commands.put("resume")
                commands.put("clear")
            }
            GoalStore.PHASE_COMPLETE -> commands.put("clear")
        }

        val goal = JSONObject()
            .put("id", g.id)
            .put("revision", g.revision)
            .put("objective", g.objective)
            .put("phase", g.phase)
            .put("activation", if (armed) GoalStore.ACTIVATION_ARMED else GoalStore.ACTIVATION_DISARMED)
            .put("roundsStarted", g.roundsStarted)
            .put("maxGoalRounds", g.maxGoalRounds)
            .put("createdAt", g.createdAt)
            .put("updatedAt", g.updatedAt)
        if (g.blockedReasonCode != null || g.blockedReasonMessage != null) {
            goal.put(
                "blockedReason",
                JSONObject()
                    .put("code", g.blockedReasonCode ?: "")
                    .put("message", g.blockedReasonMessage ?: ""),
            )
        }
        return JSONObject().put("goal", goal).put("commands", commands)
    }

    /**
     * 目标条刷新入口（只读）。
     *
     * @param sidHint 前端所属会话（`window.__currentSessionId`）。多窗口/多端同步时，
     *   一个后台会话也会收到 round_start/done 并刷新自己的目标条，此时全局
     *   `currentSessionId` 可能已经指向别的窗口——不按页面会话读，就会把 A 的目标
     *   画到 B 的界面上。空串表示「按当前会话」。
     */
    @JavascriptInterface
    fun goalState(sidHint: String): String = try {
        val sid = safeSessionId(sidHint) ?: currentSessionId
        if (sid == null) JSONObject().put("goal", JSONObject.NULL).toString()
        else goalStateJson(sid).toString()
    } catch (e: Exception) {
        JSONObject().put("goal", JSONObject.NULL)
            .put("error", e.message ?: "读取目标失败").toString()
    }

    /**
     * 任务面板刷新入口（只读）。
     *
     * 对齐 dsh 的 `conversation.input.dock`：任务清单常驻在输入框上方，空列表不渲染。
     * 只读：不调用 stateFor、不创建工作区、不碰任何会话态。
     *
     * 数据源是**主清单**（TodoStore 不带 sessionId）：现有 5 个待办工具写入的就是这一份，
     * 待办页展示的也是这一份。这里刻意不做 dsh 投影的「下一轮开始清空」——
     * 本工程的清单是用户与模型共用的长期待办，清掉只会让人以为任务丢了。
     *
     * 返回 `{todos:[{id,content,status}], counts:{pending,inProgress,completed,failed,skipped,total}}`。
     * status 用 dsh 的三态命名；failed / skipped 是本工程多出来的两态，见 [TodoStatus.wire]。
     */
    @JavascriptInterface
    fun todoState(): String = try {
        // 前端只显示**当前会话**的任务：切到别的对话时，输入框上方不该还挂着
        // 上一个对话的清单。归属由执行侧写入（TodoStore.resolveOwnerSession），
        // 这里只做过滤，不写任何数据。
        // 无归属的老条目（升级前写的）一律保留：它们没有会话信息，藏起来等于丢任务。
        val current = currentSessionId
        val tasks = TodoStore.load(context).filter { t ->
            t.sessionId == null || current == null || t.sessionId == current
        }
        var pending = 0
        var inProgress = 0
        var completed = 0
        var failed = 0
        var skipped = 0
        val arr = JSONArray()
        tasks.forEach { t ->
            when (t.status) {
                TodoStatus.PENDING -> pending++
                TodoStatus.IN_PROGRESS -> inProgress++
                TodoStatus.DONE -> completed++
                TodoStatus.FAILED -> failed++
                TodoStatus.SKIPPED -> skipped++
            }
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("content", t.title)
                    .put("status", t.status.wire),
            )
        }
        JSONObject()
            .put("todos", arr)
            .put(
                "counts",
                JSONObject()
                    .put("pending", pending)
                    .put("inProgress", inProgress)
                    .put("completed", completed)
                    .put("failed", failed)
                    .put("skipped", skipped)
                    .put("total", tasks.size),
            )
            .toString()
    } catch (e: Exception) {
        // 读盘失败也要回一个合法空态：前端拿到 error 后只隐藏面板，不弹错误气泡。
        JSONObject().put("todos", JSONArray())
            .put("error", e.message ?: "读取任务失败").toString()
    }

    // ───────────────── 插件前端（浏览器端 bundle） ─────────────────
    //
    // 聊天页原先只认 `ui[]` 声明式面板，插件自带的浏览器端代码（dsh 那套
    // __ModuleLoader__ + ctx.slots）在聊天页里完全没有入口 —— 于是 dsh-purge
    // 的红队控制台只能跑到「插件界面」这个独立页里，聊天页看起来「插件没界面」。
    //
    // 下面三个方法把「页面桥」已有的能力平移到聊天页，让聊天页也能：
    //   · 问有哪些插件带前端；
    //   · 取某个插件的前端代码；
    //   · 取界面垫片（迷你 React + 模块加载器 + 槽位）。
    //
    // 为什么不复用 CustomPageFragment 的实现：那一份挂在页面桥的匿名对象上，
    // 绑定了页面自己的 runtime()；聊天页的运行时来自 ToolRuntimeHolder，
    // 两者取法不同。复制三行取值逻辑，比把页面桥抽成公共依赖更安全 ——
    // 页面桥与聊天桥的生命周期、线程模型都不一样。

    /**
     * 有浏览器端代码的插件清单。
     *
     * `hasClient=false` 的也会列出来：用户看到「插件启用了但界面里没有」，
     * 需要知道是「这个包本来就没前端」还是「我们没加载」。
     */
    @JavascriptInterface
    fun clientBundles(): String = try {
        val mgr = ToolRuntimeHolder.current()?.pluginManager
            ?: return JSONObject().put("error", "插件运行时未就绪").toString()
        val arr = JSONArray()
        for (b in mgr.enabledBundles()) {
            val dir = mgr.rootOf(b.id)
            val found = dir?.let { com.mcp.composition.plugin.DshClientBundles.find(it) }
            arr.put(
                JSONObject()
                    .put("id", b.id)
                    .put("name", mgr.displayName(b.id))
                    .put("hasClient", found != null)
                    .put("file", found?.name ?: "")
                    .put("bytes", found?.length() ?: 0L),
            )
        }
        JSONObject().put("bundles", arr).toString()
    } catch (e: Throwable) {
        JSONObject().put("error", e.message ?: "读取前端 bundle 失败").toString()
    }

    /**
     * 取某个插件的前端代码原文。
     *
     * 页面只能访问自己目录内的文件，插件代码在 plugins/ 下跨不过去，所以只能走桥。
     */
    @JavascriptInterface
    fun clientBundleCode(pluginId: String): String = try {
        val mgr = ToolRuntimeHolder.current()?.pluginManager
            ?: return JSONObject().put("error", "插件运行时未就绪").toString()
        val bundle = mgr.enabledBundles().firstOrNull { it.id == pluginId }
            ?: return JSONObject().put("error", "插件未启用: " + pluginId).toString()
        val dir = mgr.rootOf(bundle.id)
            ?: return JSONObject().put("error", "找不到插件目录: " + pluginId).toString()
        val found = com.mcp.composition.plugin.DshClientBundles.find(dir)
            ?: return JSONObject().put("error", "这个插件没有前端 bundle").toString()
        val code = com.mcp.composition.plugin.DshClientBundles.readClientCode(pluginId, found) { path ->
            context.assets.open(path).bufferedReader().use { it.readText() }
        }
        JSONObject().put("id", pluginId).put("file", found.name).put("code", code).toString()
    } catch (e: Throwable) {
        JSONObject().put("error", e.message ?: "读取前端代码失败").toString()
    }

    /**
     * 把聊天页发来的 POST 转给插件自己注册的回环 HTTP 路由（与页面桥的 dshWebPost 同契约）。
     *
     * 页面是 file:// 打开的，插件前端写的 fetch('/redteam/api') 会变成 file:///redteam/api
     * 被 WebView 拦掉 —— 只能由宿主代发。
     */
    @JavascriptInterface
    fun dshWebPost(path: String, body: String): String = try {
        com.mcp.composition.plugin.DshRuntime.webPost(path, body)
    } catch (e: Throwable) {
        JSONObject().put("error", e.message ?: "转发失败").toString()
    }

    /** 池中多页共用 ChatBridge，异步响应必须回到发起请求的页面。 */
    internal fun bindPluginHttp(view: WebView) {
        com.mcp.composition.plugin.DshWebPostBridge.attach(view) { it !in destroyedWebViews }
    }

    /** 界面垫片源码（assets/dsh/dsh_client_host.js）。 */
    @JavascriptInterface
    fun dshClientHost(): String = try {
        context.assets.open("dsh/dsh_client_host.js").bufferedReader().use { it.readText() }
    } catch (e: Throwable) {
        JSONObject().put("error", e.message ?: "读取界面垫片失败").toString()
    }

    /**
     * 已关闭的界面入口（聊天页的垫片用）。与页面桥的 disabledSlots() 同契约。
     *
     * 两个页面都要能读到同一份偏好：插件界面页与聊天页各自加载同一份垫片，
     * 数据源必须是宿主的偏好存储，否则「在插件页关掉的浮窗，聊天页照样冒出来」。
     */
    @JavascriptInterface
    fun dshDisabledSlots(): String = try {
        // 不看插件清单，直接扫偏好：写端用模块 id（dsh-purge），读端用包名
        // （dsh-purge-community），按清单过滤会把用户刚写的记录滤掉 → 勾选框弹回去。
        val arr = org.json.JSONArray()
        for (k in com.mcp.composition.plugin.PluginGranular.allDisabledSlotKeysFromPrefs(context)) arr.put(k)
        JSONObject().put("keys", arr).toString()
    } catch (e: Throwable) {
        JSONObject().put("keys", org.json.JSONArray()).toString()
    }

    /** 设置某个界面入口的显隐（见 [dshDisabledSlots]）。 */
    @JavascriptInterface
    fun dshSetSlotEnabled(pluginId: String, slot: String, entryId: String, enabled: Boolean): String =
        try {
            val changed = com.mcp.composition.plugin.PluginGranular
                .setSlotAllowed(context, pluginId, slot, entryId, enabled)
            JSONObject().put("ok", true).put("changed", changed).toString()
        } catch (e: Throwable) {
            JSONObject().put("error", e.message ?: "写入失败").toString()
        }

    /** 聊天页的安全区避让量（px）。与页面桥的 safeArea() 同契约。 */
    @JavascriptInterface
    fun safeArea(): String = try {
        com.mcp.pages.SafeAreaGate.currentJson()
    } catch (e: Throwable) {
        JSONObject().put("top", 0).put("bottom", 0).put("left", 0).put("right", 0).toString()
    }

    /**
     * 插件面板清单（只读）。
     *
     * 只说「有哪些面板、放在哪个插槽、多久刷一次」，不带内容：
     * 内容由 [pluginPanel] 在展开时现拉 —— 一次页面初始化不该触发所有插件的脚本。
     * 未启用插件不会出现在这里（面板与工具、钩子共用同一道授权门控）。
     */
    @JavascriptInterface
    fun pluginPanelList(): String = try {
        val runtime = ToolRuntimeHolder.current()
        val arr = JSONArray()
        runtime?.pluginManager?.activePanels()?.forEach { (pluginId, spec) ->
            arr.put(
                JSONObject()
                    .put("pluginId", pluginId)
                    .put("id", spec.id)
                    .put("title", spec.title.ifBlank { spec.id })
                    .put("slot", spec.slot)
                    .put("refreshMs", spec.refreshMs),
            )
        }
        JSONObject().put("panels", arr).toString()
    } catch (e: Exception) {
        JSONObject().put("panels", JSONArray()).put("error", e.message ?: "读取面板失败").toString()
    }

    /**
     * 拉一块面板的内容（只读）。
     *
     * 这个方法是 **suspend 的**，WebView 的 `@JavascriptInterface` 不能挂起，因此实际入口是
     * 下面那个把结果投递回主线程的 [pluginPanelAsync]；两者都保留，方便测试直接调挂起版。
     *
     * @return 成功时是协议 JSON（`{title, nodes}`），失败时是 `{error:...}`。
     */
    suspend fun pluginPanel(pluginId: String, panelId: String, buttonId: String? = null): String {
        val manager = ToolRuntimeHolder.current()?.pluginManager
            ?: return JSONObject().put("error", "插件系统未就绪").toString()
        val press = buttonId?.takeIf { it.isNotBlank() }?.let { PluginUiPress(panelId, it) }
        val panel = manager.loadPanel(pluginId, panelId, press)
            ?: return JSONObject().put("error", "面板取数失败").toString()
        val nodes = JSONArray()
        panel.nodes.forEach { node -> nodes.put(uiNodeToJson(node)) }
        return JSONObject()
            .put("title", panel.title)
            .put("nodes", nodes)
            .toString()
    }


    /**
     * 取插件面板里的图片，返回 `data:` URL（找不到 / 越界 / 太大一律返回空串）。
     *
     * 为什么要原生转 base64，而不是让前端直接 `` 或让插件给绝对路径：
     * WebView 的 file:// 页面**读不到** `/data/user/0/<pkg>/files/plugins/...`（沙箱不同），
     * 而把这台机器的绝对路径直接写进 DOM，等于把应用私有目录结构暴露给页面脚本。
     * 于是入口只认「插件 id + 插件内的相对路径」，原生负责拼路径、校验越界、编码。
     *
     * 上限 [PLUGIN_PANEL_IMAGE_MAX_BYTES]：面板是观测面，不是图库；
     * 一张几十 MB 的图转成 base64 再塞进 evaluateJavascript 会把页面卡死。
     */
    @JavascriptInterface
    fun pluginPanelImage(pluginId: String, path: String): String = try {
        val manager = ToolRuntimeHolder.current()?.pluginManager ?: return ""
        val root = manager.rootOf(pluginId) ?: return ""
        val rel = path.trim()
        if (rel.isBlank() || rel.startsWith("/") || rel.contains("..")) return ""
        val f = java.io.File(root, rel)
        val rootPath = root.canonicalPath
        val filePath = f.canonicalPath
        if (!filePath.startsWith(rootPath + java.io.File.separator)) return ""
        if (!f.isFile || f.length() <= 0L || f.length() > PLUGIN_PANEL_IMAGE_MAX_BYTES) return ""
        val bytes = f.readBytes()
        val mime = when (f.extension.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "application/octet-stream"
        }
        "data:" + mime + ";base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    } catch (e: Exception) {
        LogStore.w("PLUGIN", "面板图片读取失败 plugin=$pluginId path=$path: " + (e.message ?: ""))
        ""
    }

    /** 面板图片的字节上限（4 MB）。超过不返回，让前端显示不出来的那格留空。 */
    private val PLUGIN_PANEL_IMAGE_MAX_BYTES: Long get() = 4L * 1024 * 1024

    /**
     * 给前端工具卡片的图片预览：按 `read_image` 结果里的 `path` 返回 data URL。
     *
     * 只做只读预览，不进模型请求、不改工具结果。走 [resolveTarget]，与 read_image
     * 共用同一套路径解析 / 敏感文件拒绝 / SAF 可见性；超过 16MB 或不是图片时返回空串，
     * 前端保留纯文本路径不显示破图。
     */
    @JavascriptInterface
    fun readImagePreview(path: String): String {
        return try {
            val raw = path.trim()
            if (raw.isEmpty()) return ""
            val (target, err) = resolveTarget(context, raw)
            if (err != null) return ""
            val bytes = when (target) {
                is FileTarget.FileRef -> {
                    val f = target.file
                    if (!f.isFile || f.length() <= 0L || f.length() > MAX_IMAGE_PREVIEW_BYTES) return ""
                    f.readBytes()
                }
                is FileTarget.SafRef -> {
                    if (target.doc.length() <= 0L || target.doc.length() > MAX_IMAGE_PREVIEW_BYTES) return ""
                    context.contentResolver.openInputStream(target.doc.uri)?.use { it.readBytes() } ?: return ""
                }
                is FileTarget.None -> return ""
            }
            if (bytes.isEmpty() || bytes.size > MAX_IMAGE_PREVIEW_BYTES) return ""
            val mime = when {
                bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
                bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
                bytes.size >= 4 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "image/gif"
                bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" -> "image/webp"
                else -> "image/jpeg"
            }
            "data:" + mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            LogStore.w("IMAGE", "图片预览读取失败: " + (e.message ?: ""))
            ""
        }
    }

    /** 聊天图片预览的字节上限（16 MB）。 */
    private val MAX_IMAGE_PREVIEW_BYTES: Long get() = 16L * 1024 * 1024
    /**
     * WebView 用的同步入口（`@JavascriptInterface` 不能挂起）。
     *
     * 超时 8 秒：面板脚本本身 timeout 默认 10 秒，但这里是**在主线程被 JS 阻塞调用**的，
     * 等太久会卡住整个聊天页，所以宁可先返回错误，让用户看到「面板暂无数据」。
     */
    @JavascriptInterface
    fun pluginPanelJson(pluginId: String, panelId: String, buttonId: String?): String = try {
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                pluginPanel(pluginId, panelId, buttonId)
            } ?: JSONObject().put("error", "面板取数超时").toString()
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "面板取数失败").toString()
    }

    /** 把渲染模型转回协议 JSON（前端拿到后原样渲染，不关心 Kotlin 类型）。 */
    private fun uiNodeToJson(node: PluginUiNode): JSONObject = when (node) {
        is PluginUiNode.Text -> JSONObject().put("type", "text").put("text", node.text).put("style", node.style)
        is PluginUiNode.Value -> JSONObject().put("type", "value").put("text", node.text).put("tone", node.tone)
        is PluginUiNode.Progress -> JSONObject().put("type", "progress").put("value", node.value).put("text", node.text)
        is PluginUiNode.Chips -> JSONObject().put("type", "chips").put("items", JSONArray(node.items))
        is PluginUiNode.Row -> JSONObject().put("type", "row").put(
            "items",
            JSONArray(node.items.map { buttonToJson(it) }),
        )
        is PluginUiNode.Table -> JSONObject().put("type", "table").put("columns", JSONArray(node.columns)).put("rows", org.json.JSONArray().apply {
            node.rows.forEach { r -> put(JSONArray(r)) }
        })
        is PluginUiNode.Image -> JSONObject().put("type", "image").put("path", node.path).put("caption", node.caption)
        is PluginUiNode.Button -> buttonToJson(node)
        PluginUiNode.Divider -> JSONObject().put("type", "divider")
    }

    private fun buttonToJson(b: PluginUiNode.Button): JSONObject = JSONObject()
        .put("type", "button")
        .put("id", b.id)
        .put("text", b.text)
        .put("role", b.role)
        .put("url", b.url ?: JSONObject.NULL)

    /**
     * 合法的会话 id（目标文件名直接拼 sid，不能放任路径分隔符进来）。
     * 只做字符白名单，不校验「会话是否存在」——读一个不存在的 sid 就是「没有目标」。
     */
    private fun safeSessionId(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > 64 || s.contains("..")) return null
        return if (s.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }) s else null
    }

    /**
     * 改目标内容 / 轮数上限（目标条编辑器用）。
     *
     * 单独一条通道而不是塞进 `/goal edit`：轮数上限是**恢复卡死目标的唯一手段**——
     * 轮次用尽会 block，resume 又要求「先 edit 提高 maxGoalRounds」，如果编辑入口
     * 只能改内容，用户就永远出不来。命令语法保持简洁（只改内容），结构化入口带上限。
     *
     * @param maxGoalRounds <= 0 表示不改上限
     */
    @JavascriptInterface
    fun goalEdit(sidHint: String, objective: String, maxGoalRounds: Int): String {
        val sid = safeSessionId(sidHint) ?: currentSessionId
            ?: return JSONObject().put("error", "当前没有会话").toString()
        stateFor(sid)
        return try {
            applyGoalEdit(sid, objective, maxGoalRounds.takeIf { it > 0 }).toString()
        } catch (e: Exception) {
            val o = JSONObject().put("error", e.message ?: "目标更新失败")
            runCatching { o.put("state", goalStateJson(sid)) }
            o.toString()
        }
    }

    /**
     * 写入目标内容（可选同时改轮次上限），返回 `{markdown, state}`。
     *
     * `/goal edit` 与 [goalEdit] 共用这一份：两处各写一遍「无目标就新建、已完成就新建」
     * 迟早会分叉，而分叉的后果是同一个操作在命令与按钮里得到不同结果。
     */
    private fun applyGoalEdit(sid: String, objective: String, maxRounds: Int?): JSONObject {
        val obj = objective.trim()
        require(obj.isNotEmpty()) { "目标内容不能为空" }
        val cur = GoalStore.get(context, sid)
        if (cur != null && cur.phase != GoalStore.PHASE_COMPLETE) {
            GoalStore.edit(context, sid, cur.id, cur.revision, obj, maxRounds)
        } else {
            // 没有目标 / 目标已完成：编辑等价于新建（completed 的目标允许被替换）。
            GoalStore.create(context, sid, obj, maxRounds ?: 256)
        }
        // 写入已落盘：让其它窗口 / 桌面端即时重画目标条（当前页本身也会用返回的 state 重画）。
        runCatching { ChatBridge.notifyGoalChanged() }
        return JSONObject()
            .put("markdown", GoalStore.toMarkdown(context, sid))
            .put("state", goalStateJson(sid))
    }

    /**
     * `/goal` 斜杠指令：查看 / 设置当前会话目标。
     *
     * 语法对齐 dsh 的 command-goal：`/goal [<目标>|clear|edit <目标>|pause|resume]`。
     *  - 空 / view：查看状态（含 activation 与当前可用命令）；
     *  - 任意其它文本：就是目标内容。已有未完成目标时**拒绝**（dsh 同款），
     *    避免「我只是想改一句话，结果轮次与阻塞原因全被抹掉」；
     *  - edit：改内容并保留 phase / 轮次；目标已完成时等价于新建；
     *  - complete：dsh 的语法里没有这一条（完成是模型在目标轮里的动作），
     *    这里保留为用户显式结束的兼容入口——把「停止不再续跑」交给人本来就该有。
     * 返回 JSON：{markdown, state} 或 {error, state}。
     *
     * 成功与失败都带上 state：前端点完按钮只需要这一次往返就能重画目标条，
     * 不必再猜「刚才那下到底成没成」。
     */
    @JavascriptInterface
    fun goalCommand(line: String): String {
        fun stateOf(sid: String): JSONObject = try {
            goalStateJson(sid)
        } catch (e: Exception) {
            JSONObject().put("goal", JSONObject.NULL).put("commands", JSONArray())
        }
        fun err(msg: String): String {
            val o = JSONObject().put("error", msg)
            currentSessionId?.let { o.put("state", stateOf(it)) }
            return o.toString()
        }
        fun md(s: String): String {
            // 命令走完就通知各端刷新目标条（`/goal` 也可能是桌面端 / 命令行发起，
            // 当前页未必是发起方）。只在成功路径触发，失败走 err 不动 UI。
            runCatching { ChatBridge.notifyGoalChanged() }
            val o = JSONObject().put("markdown", s)
            currentSessionId?.let { o.put("state", stateOf(it)) }
            return o.toString()
        }
        val sid = currentSessionId ?: return err("当前没有会话")
        // 先确保会话态存在：新建会话态会触发「会话开始边界 → disarm」，
        // 若等 /goal 创建（arm）之后才第一次建态，刚建好的目标会被自己的边界逻辑撤销。
        stateFor(sid)
        val input = line.trim().removePrefix("/goal").trim()
        val control = input.lowercase()
        return try {
            // 损坏的记录要能被「看见」：只在 clear 分支里把它降级成可自救的删除，
            // 其它分支必须原样抛出去（不能悄悄当成「没有目标」）。
            var corrupt: GoalStore.GoalCorruptException? = null
            val g: GoalStore.GoalSnapshot? = try {
                GoalStore.get(context, sid)
            } catch (e: GoalStore.GoalCorruptException) {
                corrupt = e
                null
            }
            if (corrupt != null && control != "clear") corrupt?.let { throw it }

            fun needGoal(action: String): GoalStore.GoalSnapshot =
                g ?: throw IllegalStateException("当前没有目标，/goal $action 需要先有目标")
            when {
                input.isEmpty() || control == "view" -> md(GoalStore.toMarkdown(context, sid))
                control == "clear" -> {
                    if (corrupt != null) {
                        GoalStore.reset(context, sid)
                        md("目标记录已损坏，已删除；可以重新 /goal <目标> 创建。")
                    } else if (g == null) {
                        md("当前没有目标可清除。")
                    } else {
                        GoalStore.clear(context, sid, g.id, g.revision)
                        md("目标已清除。")
                    }
                }
                control == "pause" -> {
                    val cur = needGoal("pause")
                    GoalStore.pause(context, sid, cur.id, cur.revision)
                    md(GoalStore.toMarkdown(context, sid))
                }
                control == "resume" -> {
                    val cur = needGoal("resume")
                    GoalStore.resume(context, sid, cur.id, cur.revision)
                    md(GoalStore.toMarkdown(context, sid))
                }
                control == "complete" -> {
                    val cur = needGoal("complete")
                    GoalStore.complete(context, sid, cur.id, cur.revision)
                    md(GoalStore.toMarkdown(context, sid))
                }
                control == "edit" -> err("用法：/goal edit <目标内容>")
                control.startsWith("edit ") -> {
                    val objective = input.substring(5).trim()
                    if (objective.isEmpty()) return err("用法：/goal edit <目标内容>")
                    if (g == null) return err("当前没有目标，先 /goal <目标内容> 创建")
                    // 与目标条编辑器同一条写入路径；命令这里不动轮数上限。
                    applyGoalEdit(sid, objective, null).toString()
                }
                else -> {
                    // 任意其它输入都是目标内容（dsh 的 parseGoalCommand 也是这条兜底）。
                    if (g != null && g.phase != GoalStore.PHASE_COMPLETE) {
                        return err(
                            "已有目标（${g.phase}）：用 /goal edit <内容> 修改，" +
                                "或 /goal clear 后再新建",
                        )
                    }
                    GoalStore.create(context, sid, input)
                    md(GoalStore.toMarkdown(context, sid))
                }
            }
        } catch (ex: Exception) {
            err(ex.message ?: ex::class.simpleName ?: "目标操作失败")
        }
    }

    /** 当前生效的预设 id（无预设返回空串）。 */
    @JavascriptInterface
    fun getPreset(): String = PresetRuntime.current?.id ?: ""

    /**
     * 切换预设并立即生效（工具集 / 提示词 / 能力接缝一起更新）。
     * 传入 `""` 恢复完整模式。切换成功后返回 `{ok, id, name}`，失败返回 `{ok:false, error}`。
     *
     * 切换会重新注册工具；模型下一轮就能看到新工具集。UI 侧应提示用户「切换后生效」，
     * 避免历史会话消息里出现的工具被误认为现在仍可用。
     *
     * 同时把选择**持久化到当前会话**的 `presetId` 字段：切换会话时会由
     * [Tabs.openWindow] 读回并同步，避免「会话 A 切极简、切回会话 B 仍是极简」的跨会话泄漏。
     */
    @JavascriptInterface
    fun setPreset(presetId: String): String {
        return try {
            val id = presetId.trim().ifEmpty { null }
            val p = toolRuntime.setPreset(id)
            persistSessionPreset(id)  // 落盘到当前会话（失败不影响预设切换本身）
            // 会话级状态同步：压缩开关（PTC/极简的 compaction:false）就是按它判定的，
            // 不同步的话「切了预设但压缩开关还是旧的」，前端看板也会显示错的开关状态。
            currentSessionId?.let { stateFor(it).presetId = id }
            pushCompactionState(currentSessionId)
            // 预设直接决定「团队」项的状态（调度台就是团队模式）与「搜索」是否可见，
            // 从预设下拉里切完必须把选项一起推一次，否则输入区还显示上一个模式。
            currentSessionId?.let { pushSessionOptions(it) }
            JSONObject().put("ok", true)
                .put("id", p?.id ?: "")
                .put("name", p?.name ?: "完整")
                .toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e::class.simpleName).toString()
        }
    }

    /**
     * 把当前会话的 `preset_id` 字段落盘。失败只记日志，不影响预设切换本身。
     *
     * 实现走 LocalStore.loadSessions / saveSessions 全量更新，O(N) 但会话数通常小、
     * 且预设切换低频（每次调用一次），可接受。若要 O(1) 可参照 [saveSessionCurrentId]
     * 走 per-session 小文件，但会增加两处合并读取路径。
     */
    private fun persistSessionPreset(presetId: String?) =
        persistSessionPresetFor(currentSessionId, presetId)

    /** 同 [persistSessionPreset]，但显式指定会话（团队开关按会话切，未必落在前台会话上）。 */
    private fun persistSessionPresetFor(sid: String?, presetId: String?) {
        if (sid == null) return
        runCatching {
            val tag = LocalStore.backendTag(auth.getBackend())
            val list = LocalStore.loadSessions(context, tag)
            val idx = list.indexOfFirst { it.id == sid }
            if (idx < 0) {
                // 本地列表没有该会话时无法落盘（历史 bug：DeepSeek 新建会话未写本地列表，
                // 导致预设切换静默失效、徽章停在「完整」）。至少留痕，便于定位。
                LogStore.w("PRESET", "会话预设落盘跳过：本地无此会话 sid=$sid presetId=$presetId")
                return
            }
            val updated = list[idx].copy(presetId = presetId)
            val newList = list.toMutableList()
            newList[idx] = updated
            LocalStore.saveSessions(context, tag, newList)
        }.onFailure {
            LogStore.w("PRESET", "会话预设持久化失败 sid=$sid presetId=$presetId: ${it.message}")
        }
    }

    /**
     * 把 [Tabs.openWindow] 传入的会话 `presetId` 同步到 [PresetRuntime]。
     *
     * **不改写全局用户偏好**：走 [ToolRuntime.activatePreset]，只切换运行时（current / 工具集 /
     * 提示词 / 能力接缝），不写 [PresetPrefs]。否则打开任意会话都会覆盖用户偏好，新建会话随之回落。
     *
     * 幂等：若目标 id 与 [PresetRuntime.current] 一致则直接返回，避免
     * 每次切换会话都重扫工具箱、重扫技能脚本、切换持久 shell 接缝（[PresetRuntime.apply]
     * 是"清工具箱 + 重注册"的完整操作，成本较高）。
     *
     * 特殊处理：null 与 "full" 语义等价（都是全量模式），但 [PresetRuntime.current?.id]
     * 可能是 null（未选）或 "full"（显式选 FULL 预设）。这里做短路判断，不做归一化——
     * 若两者语义等价但字面不等（如 current=FULL, target=null），仍会走一次 apply()
     * 把 current 归零。这是正确行为（下一轮 prompt 用同一语义），只是多一次开销。
     * 失败静默：预设切换失败不应阻塞会话打开，用户会看到当前 preset 仍生效。
     */
    fun applySessionPreset(sid: String?, presetId: String?) {
        var target = presetId?.trim()?.takeIf { it.isNotEmpty() }
        // 兼容升级：旧会话的 presetId 可能还是已下线的「调度台」预设。
        // 那一档现在不存在了（团队能力改由会话开关提供），presetFor 会拿到 null
        // 而被当成「全量模式」——工具面就退回到「什么都能干」，但**团队开关**要补上，
        // 否则老会话会从「会派活」变成「不会派活」，等于悄悄丢了能力。
        if (target == RouterPulse.ROUTER_PRESET_ID) {
            if (sid != null) SessionStateStore.TeamModeRegistry.set(sid, true)
            target = null
        }
        // 会话级记录：PTC 折叠 / SDK 段 / 直调门控都按它派生，避免进程级全局状态跨会话串味
        if (sid != null) stateFor(sid).presetId = target
        // 临时诊断：确认预设同步链路各层的实际值。
        val beforeId = PresetRuntime.presetFor(sid)?.id
        val ovBefore = PresetRuntime.overrideFor(sid)
        LogStore.i(
            "PRESET",
            "apply sid=" + sid + " target=" + target + " before=" + beforeId +
                " ovComplete=" + ovBefore.complete + " ovCurrent=" + (ovBefore.current != null),
        )
        // 已是目标预设则无需重算（重算会白白重建一次会话工具箱）。
        //
        // ⚠️ 不能用 presetFor(sid) 做短路判据：它在会话尚未登记时会**回落到全局 current**。
        // 于是 presetFor(sid)?.id 恰好等于目标时，这里就提前 return，bindSession 永远不执行，
        // 会话永远不被登记 —— 之后它的预设就一直跟着全局 current 漂。
        // 真机现象：会话明明设成了 PTC，用户切一下全局预设，它就变了。
        //
        // 正确的短路判据是「本会话自己登记的值」：没登记就一定要登记一次。
        if (PresetRuntime.sessionPresetIdOf(sid) == target) {
            // 预设没变，但压缩开关状态仍要推一次：会话刚打开时前端还没拿到过这个状态。
            pushCompactionState(sid)
            return
        }
        // bindSession 而非 setPreset/activatePreset：只改**本会话**的工具箱与提示词快照，
        // 既不写全局用户偏好，也不改其它会话的预设——多会话各用各的预设。
        runCatching { PresetRuntime.bindSession(context, toolRuntime, sid, target) }
            .onFailure { LogStore.w("PRESET", "会话预设同步失败 presetId=$target: ${it.message}") }
        // 切到受限预设（白名单不含团队工具）而团队还开着时，自动关掉团队并同步按钮：
        // 不能再按团队开关往工具桶补工具（那会改 tools 数组、整段前缀缓存失效）。
        if (sid != null && isTeamMode(sid) &&
            com.mcp.composition.SessionToolboxes.missingTeamTools(sid).isNotEmpty()
        ) {
            LogStore.w("TEAM", "切换预设后工具面缺少团队工具，自动关闭团队 session=$sid preset=$target")
            setTeamModeFor(sid, false)
        }
        // 预设决定压缩开关（compaction:false 的预设不压），切换后立刻把状态告诉前端。
        pushCompactionState(sid)
    }

    /**
     * 当前会话应使用的 PTC 协议风格（PTC 下的 run_code 入口语法）。
     *
     * 来源：会话级三态协议风格（[protocolStyleFor]，已由 PresetRuntime 按
     * 「用户偏好 / 预设声明」二级规则解析完毕），再经 core 的 [ptcStyleOf] 映射到 PTC 域。
     * 非 PTC 会话下返回值无意义（不会被消费）。
     *
     * 这里必须走**三态**映射而不是「XML / 非 XML」二值判断：二值版本会让 JSON 会话
     * 静默拿到中文四行指南（设置里选了 JSON，提示词却教中文四行）。
     */
    private fun currentPtcStyle(sid: String?): com.mcp.core.prompt.PtcProtocolStyle =
        com.mcp.core.prompt.ptcStyleOf(protocolStyleFor(sid))

    /**
     * 会话级协议风格（三态）。
     *
     * 首次访问该会话时从全局 [PresetPromptOverride.protocolStyle] 播种——
     * 全局值由 PresetRuntime.applyPromptOverride 按「用户偏好 / 预设声明」二级规则算出，
     * 作为**该会话建立时**的初始风格是正确口径（此后与全局解耦）。
     * 之后不再回读全局：否则用户切到别的会话会改写全局值，本会话的风格被静默翻转。
     *
     * @param sid 会话 id；null 时直接回退全局（无会话上下文的一次性调用）。
     */
    private fun protocolStyleFor(sid: String?): PresetPromptOverride.ProtocolStyle {
        if (sid == null) return PresetPromptOverride.protocolStyle
        val st = stateFor(sid)
        if (st.protocolStyleName.isEmpty()) st.protocolStyleName = styleName(PresetPromptOverride.protocolStyle)
        return styleFromName(st.protocolStyleName)
    }

    // 注：原协议StyleXmlFor（会话级「是否 XML」）已删除——它只有 PTC 一处调用者，
    // 而 PTC 现按三态走 currentPtcStyle。留着这个二值判定只会诱导后来者把 JSON 折进行式分支。

    /** 某次调用对应的工具名（供 JSON 结果带上 name）；台账里查不到时返回 null。 */
    private fun toolNameFor(sid: String?, callId: String): String? {
        if (sid == null) return null
        val st = stateFor(sid)
        return st.pendingToolMeta[callId]?.name ?: st.pendingToolMeta[st.toolCallAlias[callId]]?.name
    }

    private fun styleName(s: PresetPromptOverride.ProtocolStyle): String = when (s) {
        PresetPromptOverride.ProtocolStyle.XML -> "xml"
        PresetPromptOverride.ProtocolStyle.JSON -> "json"
        PresetPromptOverride.ProtocolStyle.LINE -> "line"
    }

    private fun styleFromName(name: String): PresetPromptOverride.ProtocolStyle = when (name) {
        "xml" -> PresetPromptOverride.ProtocolStyle.XML
        "json" -> PresetPromptOverride.ProtocolStyle.JSON
        else -> PresetPromptOverride.ProtocolStyle.LINE
    }

    /**
     * 用户**显式切换**协议风格时，把新风格广播给所有已建立的会话。
     *
     * 设置页切换后 PresetRuntime.apply 会重算全局值，但已建立的会话因「解析一次后解耦」
     * 不会自动跟随。用户改的是全局偏好，语义上应当对所有会话生效（含正在跑的），
     * 故在此强制刷新各会话的缓存值。
     */
    internal fun refreshProtocolStyleForAllSessions() {
        val name = styleName(PresetPromptOverride.protocolStyle)
        for (st in sessionStates.values) {
            st.protocolStyleName = name
        }
    }

private fun ptcActive(sid: String?): Boolean =
        PresetRuntime.isPtc(state(sid)?.presetId ?: currentSessionId?.let { state(it)?.presetId })

    /**
     * 指定会话是否允许**常规**上下文压缩：按该会话的 presetId 判定（判据同 [ptcActive]）。
     *
     * `compaction:false` 的预设（极简）不压；溢出自救与 DeepSeek 前置压缩（force 路径）不经此判定。
     */
    private fun compactionEnabled(sid: String?): Boolean =
        PresetRuntime.isCompactionEnabled(state(sid)?.presetId ?: currentSessionId?.let { state(it)?.presetId })

    /** 把本实例所有会话标记为「工具拓扑已变」，下轮 DeepSeek 发送时重注入。 */
    internal fun markAllSessionsToolTopologyDirty() {
        // sessionStates 是 ConcurrentHashMap，弱一致遍历即可；每个 flag 是 @Volatile。
        for (st in sessionStates.values) st.toolTopologyDirty = true
        LogStore.d("MCP", "已标记全部会话工具拓扑变更，下轮消息将重注入工具清单")
    }

    /**
     * 立即按当前快照重建所有无状态会话的消息缓冲（首条 system 随之换新）。
     *
     * 为什么不交给惰性判据：ensureOpenAIContextSeeded 只有磁盘历史非空时才 setHistory，
     * openAIRequest 也只在缓冲为空 / 首条非 system 时重建；正在聊的会话两条都不满足，
     * 光打标记仍会拿着旧 system。seedOpenAIMessages 从 st.history 重建完整缓冲，
     * 不读盘、不丢历史，是当前唯一能「立刻换掉首条 system」的入口。
     *
     * DeepSeek 逆向与 Web 自动化不走这条：前者由 forceSystemReinject 在下一轮
     * composeDeepSeek，后者由 personaDirty 在 webAutoSiteRequest 重新注入站点首轮提示词；
     * 给它们重建缓冲反而可能把站点那条待发 user 消息冲掉。
     */
    internal fun reseedAllSessions() {
        val backend = auth.getBackend()
        if (backend == BackendType.DEEPSEEK_REVERSE || backend == BackendType.WEB_AUTOMATION) return
        for ((sid, _) in sessionStates) {
            runCatching { seedOpenAIMessages(sid) }
                .onFailure { LogStore.w("PERSONA", "会话 $sid 重建缓冲失败：" + it.message) }
        }
        LogStore.i("PERSONA", "已按当前人设重建 ${sessionStates.size} 个会话的无状态缓冲")
    }

    /** 清理协程，在 Fragment onDestroyView 时调用。 */
    fun destroy() {
        instances.remove(this)
        removeStreamListener(foreignStreamListener)
        // 反注册进程级通知监听：注册时用的是字段持有着的同一对象，这里才能匹配上。
        // 此前 init 里传的是 `::onAgentAutoWake` 和两个 lambda 字面量，每次求值都是新对象，
        // removeListener 永远匹配不上 → 被销毁的 ChatBridge（连同 Activity/WebView/会话状态）
        // 永久留在静态监听表里，每开关一次聊天页就多一份，是典型的 Activity 级内存泄露。
        // 单订阅由 [ensureAutoWakeSubscribed] 持有，销毁实例时**不**摘——
        // 摘掉会让还活着的其它实例（或稍后重建的实例）收不到唤醒。
        // 订阅体本身按「当前前台实例」动态派发，实例死了自然跳过（见该函数）。
        com.mcp.AsyncTaskManager.onFinish = null
        com.mcp.agent.EarlyWakeHolder.sink = null
        // ⚠️ 本实例销毁 → 把它名下所有会话的唤醒闸门放掉。
        //
        // sessionStates 是**进程级**的（SessionStateStore），实例死了它还在；而
        // autoWakeInFlight 是个只进不出的占位标志：一旦某个会话在「已抢到闸门、
        // 但本实例的 scope 已被 cancel」的窗口里收尾，它就永远停在 true。
        // 之后每次后台回执唤醒都在 compareAndSet 那一行被静默拒绝 ——
        // 现场就是「回执卡片照常出现，模型再也不接话」。
        // 死亡实例的闸门没有持有者，这里统一放掉是幂等且安全的。
        runCatching {
            for (st in sessionStates.values) st.autoWakeInFlight.set(false)
        }.onFailure { LogStore.w("AGENT", "销毁时放行唤醒闸门失败（已忽略）: " + it.message) }
        com.mcp.agent.subagent.AppSubagentBridge.removeListener(backgroundNoticeListener)
        com.mcp.agent.AgentResultInbox.removeListener(resultInboxListener)
        com.mcp.agent.AgentResultInbox.clearInboxSink(notificationInboxSink)
        // 反注册 PTC ask_user 处理器：本实例销毁后不再接收子调用弹窗（其他实例会重新注册）。
        com.mcp.ptc.PtcAskUserBridge.unregister(ptcAskUserHandler)
        // 同上：反注册 root 授权处理器，否则被销毁的实例仍会收到弹窗请求。
        // 残留的后果比 ask_user 更隐蔽——ask_user 是弹窗没人接，root 是「本该拦的没拦」。
        com.mcp.ptc.PtcRootConfirmBridge.unregister(ptcRootConfirmHandler)
        stopAudioInternal()
        stopSystemTts()
        scope.cancel()
        // 只取消**实例级** toolScope（停止/收尾类协程该随实例走）。
        // 不取消 SessionStateStore.toolExecScope（进程级）：工具等待协程挂在那里，
        // 实例销毁（返回键退出聊天页等）不应让已跑完的工具结果回不来。
        // 用户主动停止工具由 clearPendingTools → activeToolJobs 显式取消，是唯一入口。
        toolScope.cancel()
        toolRuntime.destroy()
    }

    /** 系统段指纹：只用于「这次的 system 与上次注入的是否相同」，不参与任何安全判定。 */
    private fun sha256Hex(text: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}
