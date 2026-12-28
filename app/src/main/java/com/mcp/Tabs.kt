package com.mcp

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup

import android.widget.TextView
import android.widget.Toast
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.JsResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import android.widget.ProgressBar
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import com.mcp.deepseek.AuthPrefs
import com.mcp.core.llm.BackendType
import com.mcp.preset.PresetManager
import com.mcp.preset.PresetRuntime
import com.mcp.core.chat.ChatSession
import com.mcp.deepseek.DeepSeekApi
import com.mcp.deepseek.DeepSeekException
import com.mcp.deepseek.isAuthInvalid
import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.SessionMarkdown
import com.mcp.core.chat.ToolCallData
import com.mcp.data.LocalStore
import com.mcp.serialization.McpJson
import com.mcp.toolbox.Toolbox
import kotlin.concurrent.thread
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.lifecycleScope
import com.mcp.browser.WebBrowser
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 把「磁盘读到的会话列表」与「此刻内存里的会话列表」合成最终要显示的列表。
 *
 * 为什么需要它：会话列表的加载是**异步**的（读盘在后台线程），而这期间
 * 用户可能新建了会话、也可能删掉了会话。直接把磁盘结果整份盖上去会：
 * - 盖掉刚新建的会话（它此刻在内存里，而磁盘快照是它创建之前读的）
 *   → 用户刚建的会话从列表里消失；
 * - 把刚删掉的会话复活（磁盘快照是删除之前读的）→ 删了还在列表里。
 *
 * 规则（磁盘是事实，但只对「加载开始之前就存在」的会话生效）：
 * - 加载开始之后**新建**的会话：保留（内存里有、磁盘快照里没有）；
 * - 加载开始之后**删掉**的会话：丢弃（磁盘快照里有、内存里没了）；
 * - 其余：以磁盘快照为准。
 *
 * @param fromDisk 磁盘上读到的列表（已含认领/找回的记账）。
 * @param current 此刻内存里的列表。
 * @param idsAtLoadStart 加载开始时内存里已有的会话 id。
 */
internal fun mergeLoadedSessions(
    fromDisk: List<ChatSession>,
    current: List<ChatSession>,
    idsAtLoadStart: Set<String>,
): List<ChatSession> {
    val currentIds = current.map { it.id }.toSet()
    val removed = idsAtLoadStart - currentIds
    val out = ArrayList<ChatSession>(fromDisk.size + current.size)
    for (s in fromDisk) if (s.id !in removed) out.add(s)
    val seen = out.map { it.id }.toSet()
    for (s in current) {
        // 加载期间新建的：磁盘快照里没有它（内存为准）。
        if (s.id !in idsAtLoadStart && s.id !in seen) out.add(s)
    }
    return out
}

/**
 * 把**单个**会话增量写进磁盘列表：读磁盘当前内容 → 按 id 替换或追加 → 写回。
 *
 * 为什么不能直接用内存的 `sessions` 整份 `saveSessions`：
 * `sessions` 是**上次加载的快照**，与磁盘之间有时间差。新建会话时若列表还没
 * 加载完（冷启动后立刻点「+」、或加载线程尚未回填），`sessions` 可能是空的或
 * 缺条目的 —— 整份覆盖会把磁盘上已有的会话一并抹掉，表现为「新建一个会话，
 * 以前的会话全不见了」。
 *
 * 读盘放在这里同步做：调用点都在主线程且只在「新建」这一低频路径上，
 * 列表文件很小；换来的是一条不依赖内存状态的确定性写入。
 *
 * @param session 要写入的会话（同 id 已存在则整体替换，保留其最新字段）
 */
internal fun upsertSessionOnDisk(ctx: Context, tag: String, session: ChatSession) {
    // 走 updateSessions 而不是「load → 改 → save」：三段式与其它写者交错时会丢更新
    //（刚新建的会话在磁盘上被另一份旧列表覆盖，界面里还在、下次启动没了）。
    val failure = LocalStore.updateSessions(ctx, tag) { list ->
        val idx = list.indexOfFirst { it.id == session.id }
        if (idx >= 0) list[idx] = session else list.add(0, session)
        true
    }
    if (failure != null) {
        // 写盘失败必须留痕：否则「新建了但下次启动就没了」只能靠猜。
        LogStore.e("NET", "新建会话落盘失败 sid=" + session.id + " tag=" + tag + "：" + failure.message)
    }
}

/**
 * Web 自动化本地会话的 id 前缀：`wa-<uuid>`。
 *
 * 历史教训：曾用 `web:<网页列表序号>` 当本地 id，而站点侧边栏会按活跃度重排，
 * 下标一漂移就把历史写进别的会话文件。现在 id 用**稳定 UUID**，与网页会话的绑定
 * 改走 [com.mcp.core.chat.ChatSession.siteKey]（站点稳定标识，回退会话名）。
 */
const val WA_SESSION_PREFIX = "wa-"

/**
 * 「未命名会话唯一」：在候选会话里挑出可复用的未命名会话，没有则返回 null。
 *
 * 抽成顶层纯函数而不是 inline 在 createNewSession 里：这条规则本身值得被单测钉住
 * （挑谁、什么算未命名、有标题的会不会被误选），而 Fragment 方法要 Activity 才能跑。
 *
 * @param sessions 当前后端命名空间下的会话列表（已按 updatedAt 排序的更稳妥，
 *                但这里不依赖顺序，按 updatedAt 自行取最大）。
 * @return 标题为空（未命名）的会话；没有则 null。
 */
internal fun pickReusableUnnamedSession(sessions: List<ChatSession>): ChatSession? =
    sessions
        .filter { it.title.isBlank() }
        // updatedAt 最大的优先：它是最近活跃的那个。网页会话 updatedAt 恒为 0，
        // 排在最后，等于「有本地时间的优先」，这正是用户刚用过的那条路径。
        .maxByOrNull { it.updatedAt }
/**
 * 会话页：基于 DeepSeek 逆向协议（deepseek-android-reverse）的客户端外壳。
 * 三态：登录 -> 会话列表 -> 会话窗口。
 * 聊天窗口由 WebView（chat.html）作为主力，通过 ChatBridge 与原生层通信。
 */
class SessionFragment : Fragment(R.layout.fragment_session) {

    private lateinit var auth: AuthPrefs
    private val sessions = mutableListOf<ChatSession>()
    /**
     * 归档会话（[ChatSession.archived]）。与 [sessions] 分开存：
     *  - 主列表 / 抽屉会话区的适配器直接拿 [sessions]，天然看不到归档；
     *  - 归档区的适配器拿这份，天然只有归档。
     * 两个列表都从同一份磁盘列表切出来（见 [applySessionList]），不存在第二份真相。
     */
    private val archivedSessions = mutableListOf<ChatSession>()
    private lateinit var adapter: SessionAdapter

    // 三态容器
    private lateinit var loginCard: View
    private lateinit var listLayout: View
    private lateinit var windowLayout: View

    /** 导航模式是否为侧滑抽屉。默认 true（抽屉模式）——
     *  必须与 MainActivity 的 NAV_DRAWER 默认保持一致，否则 onViewCreated 里
     *  showList() 会先按相反模式进页面，之后才被 applyNavMode 纠正，产生闪跳。 */
    private var drawerMode = true
    private var listToolbar: MaterialToolbar? = null
    private var windowToolbar: MaterialToolbar? = null
    /** 上次推给网页的 --topbar-h 高度（px）；见 setupWindow 的布局监听。 */
    private var lastToolbarHeightPx: Int = -1
    /** 登录卡的工具栏（未登录时屏幕上唯一的顶栏，见 [applyListNavigationIcon] 的兜底注释）。 */
    private var loginToolbar: MaterialToolbar? = null

    /** 两个工具栏的导航图标，包了抖动能力（后台会话在等回答时用）。见 [refreshNavAttention]。 */
    private var listShakeIcon: ShakeableDrawable? = null
    private var windowShakeIcon: ShakeableDrawable? = null

    // 聊天窗口：每会话一个 WebView 的池。打开过的会话常驻内存，切换只换入换出视图，
    // 不再整页重载 chat.html —— 销毁重建 JS 上下文正是切换出视图 bug 的根源。
    // 池有上限 [MAX_WEBVIEWS]，LRU 淘汰最久未用的闲置会话（有活跃流的不淘汰）。
    private lateinit var webContainer: ViewGroup
    private var chatBridge: ChatBridge? = null
    private val webViewPool = LinkedHashMap<String, WebView>(8, 0.75f, true)

    /** 待 onPageFinished 注入历史的挂起参数：sid -> (session, isNew)。 */
    private val pendingLoads = HashMap<String, Pair<ChatSession, Boolean>>()

    /**
     * 页面已就绪（chat.html 加载完成、可接收 onHistory/onAnchor）的会话 → 其 WebView。
     *
     * 用 ConcurrentHashMap 而非 HashSet：ChatBridge 的事件投递在 IO 线程上按会话查页面
     * （sessionWebViewProvider），主线程则在 onPageFinished / 淘汰里增删——普通 HashSet
     * 跨线程读写会读到损坏的桶结构。
     */
    private val readyWebViews = java.util.concurrent.ConcurrentHashMap<String, WebView>()

    /** 当前挂在容器里的前台 WebView。 */
    private var activeWebView: WebView? = null

    /** 隐藏期间发生过流更新/完成的会话（页面已错过事件），回前台时需确定性重建。 */
    private val staleSids: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // 附件选择（通用附件上传）：多选任意文件，结果交给 ChatBridge 处理并回传前端
    private val attachmentPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> chatBridge?.onAttachmentsPicked(uris) }

    // 导入会话：长按「新建会话」按钮触发 → 选一个 .md 导出文件 → 还原成新会话。
    // 用 OpenDocument（单文件）而不是 GetContent：系统会给出「最近」与云盘入口，
    // 且通过 SAF 授权读取，不需要任何存储权限。
    private val sessionImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) importSessionFromUri(uri) }
    private var currentSessionId: String? = null

    /** 会话条数变化回调（由 MainActivity 注入，用于刷新抽屉列表）。 */
    var onSessionCountChanged: ((Int) -> Unit)? = null

    /**
     * 子 Agent 节点缓存：**主列表与抽屉两个适配器共用同一份**。
     *
     * 为什么要共用：子 Agent 行是由这份缓存拼出来的（[SessionAdapter.rows]）。
     * 抽屉另 new 一个适配器、缓存各有一份时，只有主列表会被 applyAgentNodes 刷新，
     * 抽屉那份永远是空的 —— 同一份会话内容，主列表下面挂着子会话行、抽屉下面不挂。
     */
    private val agentNodesCache = mutableMapOf<String, List<com.mcp.agent.AgentNode>>()

    /** 子 Agent 行刷新是否正在跑：防止同一时刻叠多轮后台扫描。 */
    private val agentNodeRefreshRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 当前会话页面是否已就绪（池中存在且 chat.html 已加载完成）。 */
    private fun webLoaded(sid: String?): Boolean = sid != null && readyWebViews.containsKey(sid)

    /** 打开/新建会话后待发送的提示词：页面未就绪时排队，锚点就绪后随对应会话 flush。 */
    private var pendingPrompt: String? = null
    private var pendingPromptSessionId: String? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        android.util.Log.i("MCP_LIFE", "SessionFragment.onViewCreated pid=${android.os.Process.myPid()} savedInstanceState=${savedInstanceState != null}", Throwable("MCP_LIFE"))
        auth = AuthPrefs(requireContext())
        // 订阅「登录态失效」：网关在后台线程发现 token 过期时无法直接操作 UI，
        // 只能清掉 token 并广播，由这里切回登录页。
        // 不订阅的话，用户看到的是 500 错误、界面停在聊天窗口，点重试还是同一个过期 token。
        AuthPrefs.setOnAuthExpired {
            runOnUi {
                if (!isAdded) return@runOnUi
                Toast.makeText(requireContext(), "登录已过期，请重新登录", Toast.LENGTH_LONG).show()
                showLogin()
            }
        }

        loginCard = view.findViewById(R.id.loginCard)
        listLayout = view.findViewById(R.id.listLayout)
        windowLayout = view.findViewById(R.id.windowLayout)

        // 登录卡的汉堡：未登录时 listLayout / windowLayout 都是 GONE，屏幕上只有登录卡。
        // 抽屉模式下底栏也被隐藏，若登录卡没有自己的导航图标，用户就彻底没有入口
        // 打开抽屉（抽屉里有「更多 → 设置」）。点了同样是 openNavDrawer。
        loginToolbar = view.findViewById<MaterialToolbar>(R.id.loginToolbar).also { tb ->
            (activity as? MainActivity)?.let { drawerMode = it.isDrawerNavMode() }
            tb.setNavigationOnClickListener {
                (activity as? MainActivity)?.openNavDrawer()
            }
        }
        applyListNavigationIcon()

        setupLogin(view)
        setupList(view)
        setupWindow(view)

        // 主题切换会触发 Activity 重建：若此前正处于「会话窗口」，重建后自动恢复该会话
        val restore = savedInstanceState?.let { b ->
            if (b.getBoolean("inWindow", false) && !b.getString("sessionId").isNullOrEmpty()) {
                b.getString("sessionId")!! to (b.getString("sessionTitle") ?: "")
            } else null
        }
        if (restore != null) {
            // 页面销毁/重建时不能裸构造一个空 ChatSession：
            // 那样 model / thinking_enabled / preset_id 全丢，openWindow 会按默认值
            // 重新套全局 active profile —— 正是「重新打开聊天界面会切回全局那个」的根因。
            // 先从内存列表找，找不到再从磁盘会话列表按 sid 捞一份完整快照。
            val sid = restore.first
            val restored = sessions.firstOrNull { it.id == sid }
                ?: runCatching {
                    LocalStore.loadSessions(requireContext(), LocalStore.backendTag(auth.getBackend()))
                        .firstOrNull { it.id == sid }
                }.getOrNull()
                ?: ChatSession(sid, restore.second, false, 0.0)
            openWindow(restored.copy(title = restore.second.ifBlank { restored.title }), isNew = false)
        } else if (canEnterSessionList()) {
            showList()
        } else {
            showLogin()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("inWindow", windowLayout.visibility == View.VISIBLE)
        outState.putString("sessionId", currentSessionId)
        outState.putString(
            "sessionTitle",
            windowLayout.findViewById<TextView>(R.id.tvWindowTitle).text?.toString() ?: ""
        )
    }

    /**
     * Tab 切换是 show/hide（不重建、不触发 onResume），切回会话页在这里自动刷新网页会话列表：
     * 先读一次；读不到（浮窗没开/页面还没加载完）→ 弹出浮窗、等页面**彻底加载完成**再补读一次。
     * 成功才覆盖列表（失败静默只记日志），避免每次切页都打扰。
     */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden || !isAdded || !this::auth.isInitialized) return
        if (auth.getBackend() != BackendType.WEB_AUTOMATION) return
        if (listLayout.visibility != View.VISIBLE) return
        val selector = auth.getWebAutomationConfig().sessionListSelector
        if (selector.isBlank()) return
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            var res = readWebSessions(selector)
            if (res.error != null || res.items.isEmpty()) {
                (activity as? MainActivity)?.showAutomationWindow()
                WebBrowser.awaitAutomationPageLoaded(timeoutMs = 15_000)
                kotlinx.coroutines.delay(1000)   // SPA 侧边栏渲染晚于 onPageFinished，留个稳定窗口
                res = readWebSessions(selector)
            }
            if (!isAdded || res.error != null || res.items.isEmpty()) return@launch
            val web = mergeWebSessions(res.items)
            LocalStore.saveSessions(ctx, LocalStore.backendTag(auth.getBackend()), web)
            applySessionList(web)
        }
    }

    // ───────────────────────── 登录态 ─────────────────────────
    private fun setupLogin(root: View) {
        val etMobile = root.findViewById<TextInputEditText>(R.id.etMobile)
        val etPassword = root.findViewById<TextInputEditText>(R.id.etPassword)
        val etDeviceId = root.findViewById<TextInputEditText>(R.id.etDeviceId)
        val btnLogin = root.findViewById<MaterialButton>(R.id.btnLogin)
        val tvStatus = root.findViewById<TextView>(R.id.tvLoginStatus)

        auth.getMobile()?.let { etMobile.setText(it) }
        auth.getManualDeviceId().takeIf { it.isNotEmpty() }?.let { etDeviceId.setText(it) }

        btnLogin.setOnClickListener {
            val mobile = etMobile.text.toString().trim()
            val password = etPassword.text.toString()
            if (mobile.isEmpty() || password.isEmpty()) {
                tvStatus.text = "请填写手机号和密码"
                return@setOnClickListener
            }
            val manualDeviceId = etDeviceId.text.toString().trim()
            tvStatus.text = getString(R.string.session_status_logging_in)
            btnLogin.isEnabled = false
            LogStore.i("AUTH", "登录中 mobile=$mobile")
            thread {
                // device_id 三级回退：手动填入 > 官方 App 数美指纹（su 读取）> 本地 Lds2 算法。
                // 读官方数据要 fork su，故放后台线程；AuthPrefs 构造时已预热，通常瞬时返回。
                val deviceId = auth.resolveDeviceId(manualDeviceId)
                if (deviceId.isEmpty()) {
                    runOnUi {
                        btnLogin.isEnabled = true
                        tvStatus.text = "无法获取 device_id：未 root 且本地算法不可用，请在输入框填入真实值"
                    }
                    return@thread
                }
                try {
                    val r = DeepSeekApi.login(mobile, password, deviceId)
                    auth.saveToken(r.token)
                    auth.saveMobile(mobile)
                    LogStore.i("AUTH", "登录成功")
                    runOnUi {
                        btnLogin.isEnabled = true
                        showList()
                    }
                } catch (e: Exception) {
                    runOnUi {
                        btnLogin.isEnabled = true
                        val msg = if (e is DeepSeekException) "HTTP ${e.httpCode}: ${e.message}" else (e.message ?: e.toString())
                        tvStatus.text = if (msg.contains("RISK_DEVICE_DETECTED")) {
                            getString(R.string.session_login_risk)
                        } else {
                            getString(R.string.session_login_fail, msg)
                        }
                        LogStore.e("AUTH", "登录失败：$msg")
                    }
                }
            }
        }
    }

    // ───────────────────────── 列表态 ─────────────────────────
    /**
     * 由 MainActivity 在导航模式切换时调用：抽屉模式下会话列表显示汉堡按钮。
     *
     * 视图可能尚未创建（Fragment 常驻但 View 生命周期独立），此时只记状态，
     * 等 setupList 执行时由 [applyListNavigationIcon] 应用。
     */
    fun setDrawerMode(enabled: Boolean) {
        val changed = drawerMode != enabled
        drawerMode = enabled
        applyListNavigationIcon()
        // 模式变了，网页的底部避让值必须跟着换：WebView 池在切换时**不重建**
        // （不整页重载正是池化的目的，见类注释），onPageFinished 那次注入留的
        // 还是旧模式的值。不重推就会出现「底栏模式下网页仍在避让小白条」。
        refreshSafeBottomInset()
        if (!changed) return
        // 模式切换后按新规则重排会话页：
        //   切到抽屉 → 列表归抽屉，主界面进聊天窗口
        //   切到底栏 → 回到列表态（底栏模式下列表在主页）
        // 前置条件：视图已 inflate、已登录（否则应停留在登录卡）。
        if (!this::listLayout.isInitialized) return
        if (!isAdded || !canEnterSessionList()) return
        if (loginCard.visibility == View.VISIBLE) return
        // 已进入过某个状态才重排；onCreate 期间（两态都 GONE）交给 onViewCreated 自己决定
        if (windowLayout.visibility == View.VISIBLE || listLayout.visibility == View.VISIBLE) showList()
    }

    /**
     * 当前应注入网页的底部安全区高度（px）。
     *
     * 底栏模式恒为 0：底部已被底栏占住（底栏自己已避让小白条），网页再留一次
     * 就是双重留白。抽屉模式底栏 GONE、WebView 贴着屏幕底边，才需要网页自己让出。
     */
    private fun currentSafeBottomPx(): Int = (activity as? MainActivity)?.navBarBottomPx() ?: 0

    /**
     * 聊天页顶栏总高度（含状态栏内边距，px）。
     *
     * 会话窗口的顶栏是**覆盖式**的（fragment_session.xml 的 windowLayout 是 FrameLayout，
     * windowToolbar 叠在 WebView 之上、背景透明）：网页按这个高度给 #messages 加顶部内边距，
     * 并在同一高度铺一块 backdrop-filter 毛玻璃（chat.html 的 #topGlass）——
     * 消息从顶栏后面滚过时被糊掉，才是「透明毛玻璃」的观感。
     */
    private fun currentTopbarHeightPx(): Int {
        val raw = windowToolbar?.takeIf { it.height > 0 }?.height
            ?: (activity as? MainActivity)?.windowTopbarHeightPx() ?: 0
        // 物理 px → CSS px：WebView 里 1 CSS px = 1dp（meta viewport width=device-width），
        // 直接把 View 的物理高度写进 --topbar-h 会放大 density 倍
        //（真机 density=3.75 → 毛玻璃铺了半屏高，见 2026-12-25 现场）。
        //
        // ⚠️ 不能直接读 `resources`（Fragment.getResources() 内部调 requireContext()）——
        // MainActivity.onCreate → applyNavMode → setDrawerMode → refreshSafeBottomInset
        // 这一路发生在 Fragment 还没 attach 的时机（onCreate 里），requireContext 会抛
        // IllegalStateException，表现为**启动即闪退**（2026-12-25 04:10 真机崩溃栈）。
        // 用可空的 context/activity 取密度；都取不到就退回系统资源密度（系统密度与
        // 显示密度在绝大多数机型上一致，只影响这一次注入的 px 换算精度）。
        val d = (context ?: activity)?.resources?.displayMetrics?.density
            ?: android.content.res.Resources.getSystem().displayMetrics.density
        return if (d > 0f) ((raw / d) + 0.5f).toInt() else raw
    }

    /** 把 [currentSafeBottomPx] 写进页面的 `--safe-bottom`，由 #composer 的 padding 消费。 */
    private fun injectSafeBottom(wv: WebView?) {
        val px = currentSafeBottomPx()
        //
        // 顺手把完整避让量写进进程级快照：聊天页的插件浮层要自己算
        // 「别盖住系统栏」，而它拿到的只有 ChatBridge.safeArea()。
        //
        // 顶部这里只能给 0 —— 聊天页的 WebView 已经被原生顶离状态栏（见 MainActivity
        // 的说明），网页自己不需要再让一次。真正需要顶部的场景是插件浮层铺满整屏时，
        // 那种情况由浮层容器自己读 safeArea() 处理。
        com.mcp.pages.SafeAreaGate.update(
            top = 0,
            bottom = px,
            left = 0,
            right = 0,
            source = "native",
        )
        wv?.evaluateJavascript(
            "document.documentElement.style.setProperty('--safe-bottom', '" + px + "px')",
            null
        )
        injectTopbarHeight(wv)
    }

    /** 把 [currentTopbarHeightPx] 写进页面的 `--topbar-h`（并切 html.has-topbar）。 */
    private fun injectTopbarHeight(wv: WebView?) {
        val h = currentTopbarHeightPx()
        wv?.evaluateJavascript(topbarHeightJs(h), null)
        // 页面（重新）加载后旧的玻璃片已随 DOM 重建消失，按当前控件矩形补推一次。
        pushTopbarGlassShapes(wv)
    }

    private fun topbarHeightJs(h: Int): String =
        "(function(){var d=document.documentElement;" +
            "d.style.setProperty('--topbar-h','" + h + "px');" +
            "d.classList.toggle('has-topbar'," + (h > 0) + ");})()"

    /**
     * 向池内所有页面重推 `--safe-bottom`，供导航模式切换时调用。
     *
     * 只靠 onPageFinished 注入是不够的：池化 WebView 在模式切换时不重建，于是
     * 「抽屉模式打开会话 → 切到底栏模式」后网页仍按抽屉的值留白（底栏模式下表现
     * 为输入区上方多一截空白）；反向切换则会让输入区直接压到小白条下面。
     *
     * 正在加载中的页面写不进去也无妨：它的 onPageFinished 会按当时模式重新注入。
     */
    private fun refreshSafeBottomInset() {
        val js = "document.documentElement.style.setProperty('--safe-bottom', '" +
            currentSafeBottomPx() + "px')"
        val topJs = topbarHeightJs(currentTopbarHeightPx())
        // values 先复制一份再遍历：回调/异常路径可能改动池本身。
        for (wv in webViewPool.values.toList()) {
            runCatching { wv.evaluateJavascript(js, null) }
            runCatching { wv.evaluateJavascript(topJs, null) }
        }
    }

    /**
     * 按当前导航模式显隐会话页工具栏的汉堡按钮。
     *
     * 两个工具栏都要管：会话列表（listToolbar）与聊天窗口（windowToolbar）。
     * 底栏模式下隐藏，避免「底栏 + 汉堡」双入口并存。
     */
    /**
     * 父窗口的模型偏好；取不到时回落设置页默认（= 新建窗口的默认模型）。
     *
     * 子 Agent 会话用它初始化自己的 model，避免「父窗口换了模型、子 Agent 还在跑全局默认」。
     */
    /** 父窗口的档案 id；取不到返回空串（子 Agent 会话据此回退按模型名寻址）。 */
    private fun parentProfileIdOf(parentSessionId: String): String =
        chatBridge?.sessionProfileIdOf(parentSessionId).orEmpty()

    private fun parentModelOf(parentSessionId: String): String =
        chatBridge?.sessionModelOf(parentSessionId)?.takeIf { it.isNotBlank() }
            ?: auth.getOpenAIModel()

    private fun applyListNavigationIcon() {
        // 用 context 而非 requireContext：applyNavMode 可能在 onCreate 里、Fragment 尚未
        // attach 到 Activity 时被调用（那时 requireContext 会抛 IllegalStateException）。
        // 此时工具栏还没 inflate（listToolbar/windowToolbar 为 null），本就无需设图标。
        val ctx = context ?: return
        // ⚠️ 兜底：抽屉模式下登录卡自己也必须带汉堡。
        //
        // 此前只设 listToolbar / windowToolbar 两个图标，而它们分别挂在 listLayout /
        // windowLayout 里 —— 未登录时这两个容器都是 GONE，屏幕上是 loginCard，它没有
        // 工具栏、没有导航图标；同时 applyNavMode 又按要求隐藏了底栏。
        // 结果：DeepSeek 后端未登录时「没有汉堡 + 底栏也没了 + 登录卡没有返回路径」，
        // 用户被彻底困在登录卡上，连设置都进不去（表现为「抽屉打不开、也没有汉堡」）。
        // 所以登录卡在抽屉模式下必须有自己的一份导航图标，点击同样是 openNavDrawer。
        loginToolbar?.navigationIcon = if (shouldShowSessionNavIcon(drawerMode)) {
            NavAttentionShake.wrap(ctx, androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_menu))
        } else {
            null
        }
        // 列表工具栏：抽屉模式显示汉堡，底栏模式不显示（底栏自身就是导航入口）。
        // 图标统一经 NavAttentionShake.wrap 包一层：后台会话在等用户回答时要靠它抖动提示。
        listShakeIcon = if (shouldShowSessionNavIcon(drawerMode)) {
            NavAttentionShake.wrap(ctx, androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_menu))
        } else {
            null
        }
        listToolbar?.navigationIcon = listShakeIcon
        // 窗口工具栏：两种模式**都要有图标**——抽屉模式是汉堡（开抽屉），
        // 底栏模式是返回箭头（回列表）。之前统一设 null，导致底栏模式下
        // 聊天窗口没有任何返回入口。
        windowShakeIcon = if (drawerMode) {
            NavAttentionShake.wrap(ctx, androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_menu))
        } else {
            NavAttentionShake.wrap(
                ctx,
                androidx.core.content.ContextCompat.getDrawable(ctx, androidx.appcompat.R.drawable.abc_ic_ab_back_material),
            )
        }
        windowToolbar?.navigationIcon = windowShakeIcon
        // 图标换了实例要重新选目标，否则会对着已被替换掉的旧 Drawable 空抖。
        refreshNavAttention()
    }

    /**
     * 「后台会话正在等你回答」的导航入口提示刷新。
     *
     * 状态是**每次重新算**的（除当前会话外是否还有会话在等回答），而不是靠事件累积：
     * 这样「切到那个会话」「回答完成」「出错中止」等所有终止路径都自然收敛，
     * 不必在每条路径上各补一次取消 —— 事件驱动的写法最容易漏掉其中一条。
     *
     * 抖哪个入口：同一时刻只抖**当前可见**的那个。抽屉模式抖顶栏导航图标
     *（窗口可见时抖汉堡/返回箭头，列表可见时抖列表的汉堡）；底栏模式底栏才是入口，
     * 交给 [MainActivity.bottomNavSessionIcon]。页面整体不可见（用户停在工具/设置页）
     * 且处于抽屉模式时无处可抖 —— 此时底栏是 GONE，抖它没有意义。
     */
    fun refreshNavAttention() {
        val act = activity as? MainActivity
        val need = ChatBridge.hasAwaitingUserInputExcept(currentSessionId)
        val drawerModeNow = act?.isDrawerNavMode() ?: drawerMode
        // Fragment 用 show/hide 切换标签页：布局 visibility 不会变，必须用 isVisible。
        val pageVisible = isVisible
        val windowVisible = pageVisible && this::windowLayout.isInitialized &&
            windowLayout.visibility == View.VISIBLE
        val listVisible = pageVisible && this::listLayout.isInitialized &&
            listLayout.visibility == View.VISIBLE
        val target = when {
            drawerModeNow && windowVisible -> windowShakeIcon
            drawerModeNow && listVisible -> listShakeIcon
            else -> act?.bottomNavSessionIcon()
        }
        // 顺序要紧：先换目标再开抖，否则可能对着刚被替换掉的旧 Drawable 抖。
        NavAttentionShake.setTarget(target)
        NavAttentionShake.setActive(need && target != null)
    }

    private fun setupList(root: View) {
        val rv = root.findViewById<RecyclerView>(R.id.rvSessions)
        val fab = root.findViewById<FloatingActionButton>(R.id.fabNew)
        val btnRefresh = root.findViewById<MaterialButton>(R.id.btnRefresh)
        val toolbar = root.findViewById<MaterialToolbar>(R.id.listToolbar)
        listToolbar = toolbar
        // 主动同步当前导航模式（applyNavMode 可能早于本视图创建）
        (activity as? MainActivity)?.let { drawerMode = it.isDrawerNavMode() }
        toolbar.setTitle("会话")
        // 汉堡按钮：仅在抽屉模式下作为导航入口（底栏模式下导航靠底栏，留着会误导）
        toolbar.setNavigationOnClickListener {
            (activity as? MainActivity)?.openNavDrawer()
        }
        applyListNavigationIcon()

        adapter = SessionAdapter(sessions, onClick = { s ->
            // 子 Agent 已平铺在父会话下方，点击主会话**直接进入**（不再有两段式展开）。
            openWindow(s, isNew = false)
            // Web 自动化的会话来自网页：点它 = 进本地聊天窗口（气泡展示/发送/回复获取都在窗口里），
            // 同时在后台把站点切到那条会话——先开窗口不等人，切站点结果用 Toast 回执
            if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
                openWindow(s, isNew = false)
                switchToWebSession(s)
            } else {
                openWindow(s, isNew = false)
            }
        }, onLongPress = { showSessionActions(it) }, agentNodes = agentNodesCache)
        // 第 5 个参数（agentNodes）**不能省**：走默认值就会自带一份私有缓存，
        // 而抽屉那个适配器拿的是 agentNodesCache —— 两份各填各的，同一屏内容两个样。
        // 上一轮只改了 buildSessionAdapter、漏了这里直接 new 的这条，结果反了：
        // 主列表正常、抽屉永远空。子 Agent 树是**一个事实**（§1.2），两个入口共用一份缓存。
        // 点子 Agent → 按它自己的会话身份打开（continuable 走独立会话，one-shot 走只读展示）。
        adapter.onChildClick = { node -> openChildAgent(node) }
        // 长按子 Agent → 改名 / 删除（主会话有，子 Agent 也必须有：它同样在列表里占一行）。
        adapter.onChildLongClick = { node -> showChildActions(node) }
        rv.adapter = adapter
        // 子 Agent 进度轮询：只在会话页可见时跑（不可见就停），每 2s 一次。
        // 读的是内存 ConcurrentHashMap，开销可忽略；变化时才刷新列表（applyAgentNodes
        // 内部比对），所以无子 Agent 的会话列表**完全不会闪烁**。
        viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(2_000)
                if (!isAdded || listLayout.visibility != View.VISIBLE) continue
                scheduleAgentNodeRefresh()
            }
        }

        fab.setOnClickListener { createNewSession() }
        // 长按「+」= 导入会话（单击仍是新建，不给高频操作加一步）。
        // 与项目既有范式一致：长按是快捷方式，菜单是正式入口。
        fab.setOnLongClickListener {
            promptImportSession()
            true
        }
        btnRefresh.setOnClickListener { loadSessions() }
    }

    /**
     * 子 Agent 行变化后的**唯一**刷新入口：**后台算、主线程应用**。
     *
     * 为什么必须拆成两步：算的过程要扫 files/subagent 下的子会话日志（实测几 MB 读盘），
     * 而抽屉每次划开都会触发一次 —— 放在主线程就是那一下卡死。
     *
     * 抽屉与主列表是**两个适配器实例**（共用同一份 [agentNodesCache]，见 buildSessionAdapter）。
     * [SessionAdapter.applyAgentNodes] 只 notify 它自己那一个——抽屉那份不会被通知，
     * 于是「删了子会话，抽屉里那几行纹丝不动」，要等抽屉下次整体重绘才认出来。
     *
     * 抽屉唯一的重绘通道是 [onSessionCountChanged]（applySessionList / refreshSessionList 都走它，
     * MainActivity 那边转成 drawerSessionAdapter.notifyDataSetChanged）。这里复用它，
     * **不另造第二条刷新通路**——两条通路必然有一处漏改，那处就是下一次「删了不刷新」。
     *
     * 只在**内容真的变了**时才通知：子 Agent 进度轮询每 2s 调一次，无条件 notify 会让
     * 抽屉周期性闪烁（而抽屉此刻多半是开着的，用户正在看）。
     */
    private fun scheduleAgentNodeRefresh() {
        if (!::adapter.isInitialized) return
        // 会话 id 快照：后台线程不去碰 sessions（它随时可能被后台线程改）。
        val ids = sessions.map { it.id }
        if (ids.isEmpty()) return
        // 上一轮还在算就不再起一轮：算的是同一份数据，多起只是白烧 CPU 与读盘。
        if (!agentNodeRefreshRunning.compareAndSet(false, true)) return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val fresh = try {
                    adapter.computeAgentNodes(ids)
                } catch (e: Exception) {
                    LogStore.w("NET", "子 Agent 行刷新失败：" + e.message)
                    null
                }
                withContext(Dispatchers.Main) {
                    if (!isAdded || fresh == null) return@withContext
                    if (adapter.applyAgentNodes(fresh)) {
                        val cb = onSessionCountChanged
                        if (cb != null) cb(sessions.size)
                        else (activity as? MainActivity)?.onSessionListChanged(sessions.size)
                    }
                }
            } finally {
                // 闸门必须在任何出口都放开：协程被取消（Fragment 销毁）时若卡住 true，
                // 这个 Fragment 之后就再也刷不动子 Agent 行了。
                agentNodeRefreshRunning.set(false)
            }
        }
    }

    /** 会话长按菜单：重命名 / 置顶/取消置顶 / 删除（仅 OpenAI 本地会话可管理；DeepSeek 远端会话不支持本地侧操作）。 */
    internal fun showSessionActions(session: ChatSession) {
        // Web 自动化：会话在网页那边，本地只是记录 → 改名/置顶/删除都不该在本地做
        if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
            Toast.makeText(
                requireContext(),
                "网页会话请到站点里管理（本地只是记录）",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        // 仅 OpenAI 后端支持本地会话管理，DeepSeek 后端长按无操作
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) return

        val ctx = requireContext()
        val tag = LocalStore.backendTag(auth.getBackend())
        val pinText = if (session.pinned) "取消置顶" else "置顶"
        // 「合并所有未命名会话」只在**确有重复**且长按的正是其中一条时出现：
        // 它是清理历史竞态残留的一次性动作，不该常驻菜单占位；
        // 也不该在长按有标题的会话时冒出来（那会儿用户想的是这条会话本身）。
        val unnamedCount = sessions.count { it.title.isBlank() }
        val showMerge = session.title.isBlank() && unnamedCount > 1
        val items = buildList {
            add("重命名")
            add(pinText)
            add("导出")
            add(if (session.archived) "取消归档" else "归档")
            add("删除")
            if (showMerge) add("合并所有未命名会话（$unnamedCount 个）")
        }
        val archiveIdx = 3
        val deleteIdx = 4
        val mergeIdx = if (showMerge) 5 else -1
        MaterialDialogs.choose(
            context = ctx,
            title = if (session.title.isNotEmpty()) session.title else "会话操作",
            items = items,
            destructiveIndexes = setOf(deleteIdx),
        ) { which ->
            when (which) {
                0 -> showRenameDialog(session, tag)
                1 -> {
                    LocalStore.toggleSessionPinned(ctx, tag, session.id)
                    loadSessions()
                }
                2 -> exportSessionToMarkdown(session, tag)
                archiveIdx -> toggleSessionArchived(session, tag)
                deleteIdx -> confirmDeleteSession(session, tag)
                mergeIdx -> mergeUnnamedSessions()
            }
        }
    }

    /**
     * 合并重复的未命名会话：只保留一条，其余删除。
     *
     * 为什么需要它：冷启动竞态（loadSessions 异步 vs createNewSession 同步）历史性地
     * 造出过多个标题为空的会话，列表里显示成一堆一模一样的「(未命名会话)」。
     * 竞态已修（新建前会等列表落定 + 磁盘兜底判定），但**已经产生的**重复条目不会
     * 自己消失 —— 它们是真实落盘的会话，可能带着对话内容，不能像垃圾一样静默清掉。
     *
     * 保留谁：
     *  - 优先保留**有消息内容**的那条（按 messageMtime > 0 判定）；多条都有则取最新的；
     *  - 都没有内容时取 updatedAt 最新的（即用户最近碰过的那条）。
     * 这与 pickReusableUnnamedSession 的取向一致：复用最近活跃的，而不是随便挑一个。
     *
     * 删除走与 confirmDeleteSession 相同的落盘路径（LocalStore.deleteSession），
     * 内存态同步移除，最后重载列表 —— 不另造一套删除逻辑。
     */
    internal fun mergeUnnamedSessions() {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            Toast.makeText(requireContext(), "DeepSeek 会话由服务端管理，本地无法合并", Toast.LENGTH_SHORT).show()
            return
        }
        if (auth.getBackend() == BackendType.WEB_AUTOMATION) {
            Toast.makeText(requireContext(), "网页会话请到站点里管理", Toast.LENGTH_SHORT).show()
            return
        }
        val ctx = requireContext()
        val tag = LocalStore.backendTag(auth.getBackend())
        val unnamed = sessions.filter { it.title.isBlank() }
        if (unnamed.size <= 1) {
            Toast.makeText(ctx, "没有重复的未命名会话", Toast.LENGTH_SHORT).show()
            return
        }
        // 有内容的优先，其次 updatedAt 最新
        val keeper = unnamed.maxWithOrNull(
            compareBy<ChatSession> { LocalStore.messageMtime(ctx, tag, it.id) > 0.0 }
                .thenBy { it.updatedAt }
        ) ?: return
        val victims = unnamed.filter { it.id != keeper.id }
        MaterialDialogs.confirmDestructive(
            context = ctx,
            title = "合并未命名会话",
            message = "共 ${unnamed.size} 个未命名会话，将保留最新的 1 个，删除其余 ${victims.size} 个。\n\n" +
                "保留：${keeper.id}" +
                (if (LocalStore.messageMtime(ctx, tag, keeper.id) > 0.0) "（有对话内容）" else "（空会话）") +
                "\n\n被删除会话的消息文件会一并清除，此操作不可恢复。",
            confirmText = "合并",
        ) {
            var deleted = 0
            for (v in victims) {
                runCatching {
                    LocalStore.deleteSession(ctx, tag, v.id)
                    chatBridge?.clearSessionOptionsForDelete(v.id)
                    sessions.removeAll { it.id == v.id }
                    com.mcp.compaction.ToolResultSpill.clearSession(ctx, v.id)
                    chatBridge?.forgetSession(v.id)
                    staleSids.remove(v.id)
                    if (webViewPool.containsKey(v.id)) teardownWebView(v.id)
                    if (v.id == currentSessionId) {
                        currentSessionId = null
                        chatBridge?.currentSessionId = null
                    }
                    deleted++
                }.onFailure {
                    LogStore.w("SESS", "合并删除未命名会话失败 sid=${v.id}: ${it.message}")
                }
            }
            LogStore.i("SESS", "合并未命名会话：保留 ${keeper.id}，删除 $deleted/${victims.size} 个")
            if (deleted > 0) notifySessionListMutation()
            Toast.makeText(ctx, "已合并，保留 1 个、删除 $deleted 个", Toast.LENGTH_SHORT).show()
            loadSessions()
        }
    }

    /**
     * 导出会话为 Markdown 文件（写盘 + 复制到剪贴板）。
     *
     * 格式见 [com.mcp.core.chat.SessionMarkdown]——**可逆**：导出的文件能再导入回来。
     */
    private fun exportSessionToMarkdown(session: ChatSession, tag: String) {
        val ctx = requireContext()
        lifecycleScope.launch {
            val res = runCatching { SessionTransfer.exportSession(ctx, session, tag) }.getOrNull()
            if (res == null) {
                Toast.makeText(ctx, "该会话没有可导出的内容", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val extra = if (res.copiedToClipboard) "\n内容已复制到剪贴板" else ""
            Toast.makeText(ctx, "已导出到 " + res.file.absolutePath + extra, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 导入会话：先确认后端支持，再拉起系统文件选择器。
     *
     * 只支持 OpenAI 兼容后端：DeepSeek 逆向的会话上下文在**服务端**（消息树 + 锚点），
     * 本地导入的 Markdown 没有任何服务端 id，导进来的是一堆「没有父节点」的孤儿消息，
     * 续聊会直接开新分支、历史全丢——这种情况必须明确拒绝，而不是导个半残进来。
     */
    private fun promptImportSession() {
        val ctx = requireContext()
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
            sessionImportLauncher.launch(arrayOf("text/markdown", "text/plain", "application/octet-stream"))
            return
        }
        Toast.makeText(ctx, "导入仅支持 OpenAI 兼容后端（DeepSeek 的会话历史在服务端）", Toast.LENGTH_LONG).show()
    }

    /** 导入是否在进行中：挡住二次触发（两路并发会写同一份会话列表，进度框也会互相顶掉）。 */
    private var importingSession = false

    /**
     * 读取用户选中的导出文件并还原成新会话。
     *
     * 三个「不做就会卡死 / 黑屏」的约束：
     *  1. **读 + 解析 + 落盘全部在 [Dispatchers.IO]**：`lifecycleScope` 默认跑在主线程，
     *     老实现把 `readText()` 和整份正则解析都压在主线程，几十 MB 的文件直接 ANR；
     *  2. **流式读取解析**（[SessionTransfer.parseImportedStream]）：不再把整份文件读成
     *     一个 String，也不做 `replace("\r\n")` 的全文副本，内存峰值只剩单条消息；
     *  3. **必须有进度且不可重复触发**：导入要几秒到几十秒，没有反馈用户会当卡死乱点。
     */
    private fun importSessionFromUri(uri: Uri) {
        val ctx = requireContext()
        if (importingSession) {
            Toast.makeText(ctx, "正在导入上一个文件，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        importingSession = true
        val progress = MaterialDialogs.progress(ctx, "正在导入会话", "正在读取文件…")
        lifecycleScope.launch {
            try {
                // 解析完成后 progress 里只剩最后一帧，先关窗再切会话，避免进度框盖在新页面上
                val parsed = withContext(Dispatchers.IO) {
                    SessionTransfer.parseImportedStream(ctx, uri) { p ->
                        // 回调发生在 IO 线程，摸 view 必须切回主线程
                        activity?.runOnUiThread { progress.update(p.readBytes, p.totalBytes) }
                    }
                }
                if (parsed == null) {
                    Toast.makeText(ctx, "导入失败：读不出内容，或这不是会话导出文件", Toast.LENGTH_LONG).show()
                    return@launch
                }
                val tag = LocalStore.backendTag(auth.getBackend())
                val id = tag + "-" + java.util.UUID.randomUUID()
                val now = System.currentTimeMillis() / 1000.0
                val session = ChatSession(
                    id = id,
                    title = parsed.title.ifBlank { "导入的会话" },
                    pinned = false,
                    updatedAt = now,
                    model = auth.getOpenAIModel(),
                    contextWindow = auth.getOpenAIContextWindow(),
                    maxInput = auth.getOpenAIMaxInput(),
                )
                // 消息先落盘再进列表：顺序反了会出现「列表里有会话、打开却是空的」。
                // 落盘同样走 IO —— rebuildMessages 要拼整份会话日志，放主线程会和 WebView 渲染抢帧。
                withContext(Dispatchers.IO) {
                    LocalStore.rebuildMessages(ctx, tag, id, parsed.messages)
                    val list = LocalStore.loadSessions(ctx, tag).toMutableList()
                    list.add(0, session)
                    LocalStore.saveSessions(ctx, tag, list)
                }
                progress.dismiss()
                loadSessions()
                openWindow(session, isNew = false)
                Toast.makeText(ctx, "已导入 " + parsed.messages.size + " 条消息", Toast.LENGTH_SHORT).show()
                LogStore.i("SESS", "导入会话 " + id + " (" + parsed.messages.size + " 条)")
            } catch (e: Exception) {
                LogStore.e("SESS", "导入会话失败: " + e.message)
                Toast.makeText(ctx, "导入失败：" + (e.message ?: e::class.simpleName), Toast.LENGTH_LONG).show()
            } finally {
                importingSession = false
                progress.dismiss()
            }
        }
    }

    private fun showRenameDialog(session: ChatSession, tag: String) {
        val ctx = requireContext()
        MaterialDialogs.prompt(
            context = ctx,
            title = "重命名会话",
            hint = "会话标题",
            value = session.title,
            confirmText = "保存",
        ) { title ->
            LocalStore.renameSession(ctx, tag, session.id, title)
            loadSessions()
        }
    }

    private fun confirmDeleteSession(session: ChatSession, tag: String) {
        val ctx = requireContext()
        MaterialDialogs.confirmDestructive(
            context = ctx,
            title = "删除会话",
            message = "确定删除「${if (session.title.isNotEmpty()) session.title else session.id}」？此操作不可恢复。",
            confirmText = "删除",
        ) {
                LocalStore.deleteSession(ctx, tag, session.id)
                // 窗口级推理 / 搜索开关：磁盘上已随 ChatSession 条目删除，
                // 内存态也同步归零，避免池化页/并发续聊读到旧窗口的开关。
                chatBridge?.clearSessionOptionsForDelete(session.id)
                // 内存态同步移除：否则「加载期间被删掉的会话」判定不出来 ——
                // 正在飞行的列表加载会把它的磁盘快照又塞回列表（删了还在）。
                sessions.removeAll { it.id == session.id }
                notifySessionListMutation()
                // 子 Agent 会话挂着一个外部存储来源（它的日志不在 LocalStore 里）：
                // 走**同一个**删除流程，但要多删一份——先让它彻底出册，再删它自己的日志。
                // 早前为子 Agent 另写了一套删除，于是「删不掉」：只删了文件，
                // 它还在运行时的在册表里，行又冒出来。
                chatBridge?.externalSourceOf(session.id)?.let { src ->
                    lifecycleScope.launch {
                        val ok = runCatching { src.delete() }
                            .onFailure { LogStore.w("SESS", "删除子会话失败 session=" + session.id + ": " + it.message) }
                            .getOrDefault(false)
                        chatBridge?.unbindSessionSource(session.id)
                        LogStore.i("SESS", "子会话删除结果 session=" + session.id + " ok=" + ok)
                    }
                }
                // T4：同步清理该会话的 spill 落盘目录，避免大文件无限堆积。
                com.mcp.compaction.ToolResultSpill.clearSession(ctx, session.id)
                // 内存态同样要清：否则仍在该会话上跑的流会把消息写回已删除的日志（幽灵会话），
                // 池化的 WebView 也会一直占着内存。
                chatBridge?.forgetSession(session.id)
                staleSids.remove(session.id)
                if (webViewPool.containsKey(session.id)) teardownWebView(session.id)
                // 若删除的是当前活跃会话，关闭窗口回到列表
                if (session.id == currentSessionId) {
                    currentSessionId = null
                    chatBridge?.currentSessionId = null
                    showList()
                }
            loadSessions()
        }
    }

    /**
     * Web 自动化：从**网页**读会话列表（源头是站点自己的侧边栏），本地只落一份记录供离线展示。
     *
     * 只在初次打开会话页时读一次（刷新按钮可手动重读）：先秒出本地记录，
     * 若网页读不到则把自动化浮窗弹出来，**等页面彻底加载完成**（onPageFinished 信号）
     * 再自动刷新一次——不再固定间隔盲轮询，读早了列表不完整，读晚了干等。
     * 仍失败则保留本地记录并把原因明确说出来（没开浮窗 / 未登录 / 选择器失配）。
     *
     * @param quiet 抽屉「划出即刷新」这类后台自动刷新传 true：**不弹浮窗、不等页面重试、不 Toast**。
     *              用户只是划开抽屉看一眼列表，强制弹浮窗 + 最长 15s 等待会直接打断手势；
     *              读不到就沿用先前已加载的列表。手动点刷新按钮走默认 false。
     */
    private fun loadWebAutomationSessions(ctx: Context, tag: String, quiet: Boolean = false) {
        val selector = auth.getWebAutomationConfig().sessionListSelector
        viewLifecycleOwner.lifecycleScope.launch {
            // 本地记录也要读盘 → 不能在主线程做（抽屉划出时这里就走在主线程上）。
            val local = withContext(Dispatchers.IO) { LocalStore.loadSessions(ctx, tag) }
            // 先秒出本地记录（本地只是记录），再去网页取最新列表覆盖它——
            // 这样"网页还没加载好"时列表也不是空的。
            applySessionList(local)
            var res = readWebSessions(selector)
            // quiet（抽屉自动刷新）跳过「弹浮窗 + 等页面加载完再读一遍」：理由见 @param quiet。
            if (!quiet && (res.error != null || res.items.isEmpty())) {
                // 初次打开：确保浮窗弹出让站点开始加载，等它**彻底加载完**再读一次（仅此一次）
                (activity as? MainActivity)?.showAutomationWindow()
                WebBrowser.awaitAutomationPageLoaded(timeoutMs = 15_000)
                kotlinx.coroutines.delay(1000)   // SPA 侧边栏渲染通常晚于 onPageFinished，留个稳定窗口
                res = readWebSessions(selector)
            }
            if (!isAdded) return@launch
            if (res.error != null || res.items.isEmpty()) {
                val why = res.error ?: "网页里没有读到会话（可能未登录，或选择器指向的容器里没有条目）"
                if (sessions.isEmpty()) {
                    listLayout.findViewById<TextView>(R.id.tvListEmpty).text = "读不到网页会话：$why"
                } else if (!quiet) {
                    // quiet 时不打扰：列表内容没变化，原因只留在下面的日志里。
                    Toast.makeText(ctx, "网页会话读取失败（当前显示本地记录）：$why", Toast.LENGTH_LONG).show()
                }
                LogStore.w("NET", "网页会话列表读取失败：$why")
                return@launch
            }
            // 整段「读当前列表 → 合并 → 写盘」必须在**同一段不可挂起**的代码里完成。
            //
            // 这里此前是 mergeWebSessions(...) → saveSessions(...) → applySessionList(...)，
            // 而 loadWebAutomationSessions 本身是 suspend 协程：上面两次 readWebSessions /
            // awaitAutomationPageLoaded 都可能挂起数秒。若这期间 ChatBridge 新建了会话、
            // 或设置页写入了条目，saveSessions(web) 会把它们整份覆盖掉 —— 表现是
            // 「刚建的会话/刚改的标题过一会儿自己没了」。
            //
            // 现在：mergeWebSessions 读的是**当前内存列表**（sessions），写盘与上屏在同一段
            // 同步代码里，中间没有挂起点，外部写入要么在这次之前、要么在这次之后。
            val web = mergeWebSessions(res.items)
            LocalStore.saveSessions(ctx, tag, web)   // 本地只作记录
            applySessionList(web)
            LogStore.i("NET", "网页会话列表：" + web.size + " 条")
        }
    }

    /**
     * 网页条目 → 本地会话列表：**按稳定绑定键合并**，不再用网页下标当本地 id。
     *
     * 旧实现把网页列表下标直接当本地 id（web:0/1/2…），而站点侧边栏会按活跃度重排——
     * 下标一漂移，历史就写进别的会话文件，记录全乱。现在：
     *  - 本地 id 用稳定 UUID（`wa-<uuid>`），只在首次见到该站点会话时分配，之后永不改；
     *  - 绑定键 siteKey 优先站点稳定标识（data-id / href 里的 cid），无则回退会话名；
     *  - 已绑定但网页里消失的会话 → 视为站点已删除，不再保留；
     *  - 本地新建、站点尚未命名的会话（siteKey 为空）→ 与未匹配网页条目对号入座（优先当前会话），
     *    站点出名字后即完成回填。
     */
    private fun mergeWebSessions(items: List<WebBrowser.WebSessionItem>): List<ChatSession> {
        val existing = sessions.toList()
        val consumedLocal = HashSet<String>()
        val result = mutableListOf<ChatSession>()
        val unmatched = mutableListOf<WebBrowser.WebSessionItem>()

        // 第一轮：按 siteKey 匹配已有本地会话，保留其本地 id
        for (item in items) {
            val key = item.siteKey.ifEmpty { item.title }
            val match = existing.firstOrNull {
                it.id !in consumedLocal && !it.siteKey.isNullOrEmpty() && key.isNotEmpty() && it.siteKey == key
            }
            if (match != null) {
                consumedLocal.add(match.id)
                result.add(match.copy(title = item.title.ifEmpty { match.title }, pinned = item.active, siteKey = key))
            } else {
                unmatched.add(item)
            }
        }

        // 第二轮：本地新建（siteKey 为空）的会话与未匹配网页条目对号入座
        existing.filter { it.siteKey.isNullOrEmpty() && it.id !in consumedLocal }.forEach { local ->
            val item = unmatched.firstOrNull { it.active } ?: unmatched.firstOrNull()
            consumedLocal.add(local.id)
            if (item != null) {
                unmatched.remove(item)
                val key = item.siteKey.ifEmpty { item.title }
                result.add(local.copy(title = item.title.ifEmpty { local.title }, pinned = item.active, siteKey = key))
            } else {
                // 站点还没出现这条（刚新建、首条消息未发出）：保留，等待回填
                result.add(local)
            }
        }

        // 第三轮：仍未匹配的网页条目 → 分配新的稳定本地 id
        for (item in unmatched) {
            result.add(ChatSession(
                id = WA_SESSION_PREFIX + java.util.UUID.randomUUID(),
                title = item.title,
                pinned = item.active,
                siteKey = item.siteKey.ifEmpty { item.title },
            ))
        }
        return result
    }

    /** 读一次网页会话列表（异常也转成带原因的结果，调用方只关心 error/items）。 */
    private suspend fun readWebSessions(selector: String): WebBrowser.WebSessionList =
        runCatching { WebBrowser.readAutomationSessions(selector) }
            .getOrElse { WebBrowser.WebSessionList(emptyList(), it.message ?: it.javaClass.simpleName) }

    /** 把一份会话列表灌进会话页（网页来源与本地来源共用）。 */
    private fun applySessionList(list: List<ChatSession>) {
        val sorted = list.sortedWith(
            compareByDescending<ChatSession> { it.pinned }.thenByDescending { it.updatedAt }
        )
        sessions.clear()
        sessions.addAll(sorted.filter { !it.archived })
        // 归档只从**同一份**磁盘列表里切出来，不另存一份数据（§1.2）。
        // 主列表 / 抽屉会话区拿 sessions（天然无归档），归档区拿 archivedSessions。
        archivedSessions.clear()
        archivedSessions.addAll(sorted.filter { it.archived })
        adapter.notifyDataSetChanged()
        adapter.markNotified(adapter.rowsSnapshot().size)
        // 会话列表与**子 Agent 树是一起出来的**：子节点走 AgentNode.rowsFor（读 files/subagent），
        // 与列表本身是两条独立的数据路。此前只在轮询与四个子操作回调里重算，于是冷加载 /
        // 切回会话页之后 agentNodes 还是空的，展开箭头不出现——用户得手动刷新才看得见。
        // 这里补上：列表换一批条目，箭头就该跟着一起重算。
        // **不能同步算**：算子 Agent 行要扫 files/subagent 下的子会话日志（几 MB 读盘），
        // 同步做就是「抽屉划开即卡死」—— 改成后台算、主线程应用（见 scheduleAgentNodeRefresh）。
        scheduleAgentNodeRefresh()
        // 抽屉里的会话列表与主列表共用同一份 [sessions]（见 buildSessionAdapter），
        // 这里只需通知它刷新，不必再传数据、更不必维护第二份列表。
        //
        // 用 onSessionCountChanged 回调而不是 (activity as? MainActivity)：
        // applySessionList 可能在 Fragment 尚未 attach 到 Activity 时被调用（activity 为 null），
        // 那时直接取 activity 会静默丢失通知。回调由 SessionFragment.onAttach 时挂上，
        // 只要宿主在，通知就不会丢。
        val cb = onSessionCountChanged
        if (cb != null) cb(sessions.size)
        else (activity as? MainActivity)?.onSessionListChanged(sessions.size)
    }

    /**
     * 直接改内存 [sessions] 后的同步通知（删除会话 / 合并未命名会话）。
     *
     * 必须立刻同步两个适配器：`loadSessions()` 是异步的，等在途布局先看到新的
     * sessions 长度而 RecyclerView 仍停在旧 mItemCount，会在布局阶段抛
     * 「Inconsistency detected」直接闪退。
     */
    private fun notifySessionListMutation() {
        if (!::adapter.isInitialized) return
        adapter.notifyDataSetChanged()
        adapter.markNotified(adapter.rowsSnapshot().size)
        val cb = onSessionCountChanged
        if (cb != null) cb(sessions.size)
        else (activity as? MainActivity)?.onSessionListChanged(sessions.size)
    }

    /**
     * Web 自动化：把站点切到全新会话（点「新建对话」按钮；没配按钮则回站点首页）。
     * 由「新建会话」触发并立即生效——驱动发消息时不再做任何会话准备。
     */
    private fun prepareSiteNewChat(ctx: Context) {
        val cfg = auth.getWebAutomationConfig()
        viewLifecycleOwner.lifecycleScope.launch {
            (activity as? MainActivity)?.showAutomationWindow()
            WebBrowser.awaitAutomationPageLoaded(timeoutMs = 10_000)
            val msg = when {
                cfg.newChatSelector.isNotBlank() -> {
                    val clicked = runCatching { WebBrowser.clickAutomation(cfg.newChatSelector) }
                        .getOrElse { "点击新建失败：${it.message ?: it.javaClass.simpleName}" }
                    if (clicked == null || com.mcp.toolbox.toolResultIsError(clicked)) {
                        "新建按钮点击失败（选择器：${cfg.newChatSelector}），可在设置里校正"
                    } else "已在站点打开新会话"
                }
                cfg.siteUrl.isNotBlank() ->
                    runCatching { WebBrowser.navigateAutomation(cfg.siteUrl) }
                        .getOrElse { "导航失败：${it.message ?: it.javaClass.simpleName}" }
                else -> "未配置「新建对话选择器」和站点地址，无法在站点新建会话"
            }
            if (isAdded) Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            LogStore.i("NET", "新建会话 → 站点新建：$msg")
        }
    }

    /** 点网页会话：弹出自动化浮窗（不 toggle）并把站点切过去，成功后把最新的「当前会话」刷回列表。 */
    private fun switchToWebSession(session: ChatSession) {
        val ctx = context ?: return
        val selector = auth.getWebAutomationConfig().sessionListSelector
        if (selector.isBlank()) {
            Toast.makeText(ctx, "未配置「会话列表（选择器）」，无法切换网页会话", Toast.LENGTH_LONG).show()
            return
        }
        val siteKey = session.siteKey.orEmpty()
        // 站点尚未给这条会话命名（新建后首条消息还没发出）：它本来就是站点当前会话，无需切换。
        if (siteKey.isBlank()) {
            LogStore.i("NET", "网页会话尚未命名（新建待回填），不切换站点：${session.title}")
            return
        }
        // 乐观更新：先把「当前会话」标记挪到点中的条目，不等网页回读（ChatSession 不可变，整表重建）
        applySessionList(sessions.map { it.copy(pinned = (it.id == session.id)) })
        (activity as? MainActivity)?.showAutomationWindow()
        viewLifecycleOwner.lifecycleScope.launch {
            // 刚弹出浮窗时站点可能还在加载（选择器没渲染出来），读不到就重试几次
            var msg = ""
            for (attempt in 0 until 3) {
                if (attempt > 0) kotlinx.coroutines.delay(1500)
                // 按稳定 siteKey 定位；命中不了就报错不点（宁可不切也不切错会话）
                msg = runCatching { WebBrowser.switchAutomationSession(selector, siteKey = siteKey, title = session.title) }
                    .getOrElse { "切换失败：${it.message ?: it.javaClass.simpleName}" }
                val transient = msg.contains("超时") || msg.contains("找不到该选择器") || msg.startsWith("切换失败")
                if (!transient) break
            }
            if (isAdded) Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            LogStore.i("NET", "切换网页会话 key=$siteKey → $msg")
            if (!msg.startsWith("已切换") || !isAdded) return@launch
            // 切换成功：等站点渲染出新的选中态后重读网页列表，刷新「当前会话」/顺序（本地只作记录）
            kotlinx.coroutines.delay(1200)
            val fresh = readWebSessions(selector)
            if (!isAdded || fresh.error != null || fresh.items.isEmpty()) return@launch
            val web = mergeWebSessions(fresh.items)
            LocalStore.saveSessions(ctx, LocalStore.backendTag(auth.getBackend()), web)
            applySessionList(web)
        }
    }

    /**
     * 加载会话列表（主列表与抽屉共用同一份 [sessions]，结果统一走 [applySessionList]）。
     *
     * @param quiet 抽屉「划出即刷新」这类后台自动刷新传 true：失败回退本地缓存时不弹 Toast
     *              （用户只是划开抽屉看一眼，不需要被提示），错误只写日志；
     *              手动点刷新按钮走默认 false，保留完整反馈。
     */
    /**
     * 加载会话列表。
     *
     * @param onReady 列表**已落定**（applySessionList 执行完）后回调，主线程。
     *   冷启动路径靠它解决「唯一未命名会话」的竞态：showList() 里 loadSessions() 是异步的，
     *   而 createNewSession() 同步紧跟其后，此刻 sessions 还是空的 → pickReusableUnnamedSession
     *   判定「没有可复用的」→ 又建一个新的，磁盘上原有的未命名会话随后被 merge 合并进来，
     *   于是每次冷启动都多一个「(未命名会话)」。
     */
    private fun loadSessions(quiet: Boolean = false, onReady: (() -> Unit)? = null) {
        val ctx = requireContext()   // 主线程、已 attached 时捕获，供后台/UI 复用
        val backend = auth.getBackend()
        val tag = LocalStore.backendTag(backend)

        // Web 自动化：会话列表以**网页**为准（本地 wa_sessions.json 退化为记录/离线缓存）。
        if (backend == BackendType.WEB_AUTOMATION) {
            loadWebAutomationSessions(ctx, tag, quiet)
            onReady?.let { runOnUi { it() } }
            return
        }

        // OpenAI 兼容协议：无远端会话列表概念，纯本地管理，不调用任何远端会话 API。
        if (backend != BackendType.DEEPSEEK_REVERSE) {
            // 纯本地 ≠ 没有开销：这一段全是磁盘 I/O（读列表 JSON、逐会话读续聊锚点、
            // 扫消息目录、写回列表）。放主线程就是抽屉划开时的一次卡顿 ——
            // 与下面 DeepSeek 分支的 thread{} 保持同一口径。
            // 加载是**异步**的：这段时间用户可能新建/删除了会话。
            // 磁盘快照不能整份盖上去（会盖掉刚建好的），也不能整份写回去
            // （会把刚建好的抹掉、把刚删掉的复活）—— 合并规则见 mergeLoadedSessions。
            val idsAtLoadStart = sessions.map { it.id }.toSet()
            thread {
                try {
                    val local = LocalStore.loadSessions(ctx, tag)
                    // 一次性认领：历史上非 DeepSeek 后端的本地会话一律被写进 OpenAI 命名空间
                    // （oa_sessions.json），而列表按当前后端的命名空间读 → Web 自动化会话"列表里看不见"。
                    // 判据很硬：该会话在**当前**命名空间里确实有消息文件才认领，不会把 OpenAI 的会话误收进来。
                    val openAiTag = LocalStore.backendTag(BackendType.OPENAI)
                    val adopted = if (tag != openAiTag) {
                        val known = local.map { it.id }.toSet()
                        LocalStore.loadSessions(ctx, openAiTag)
                            .filter { it.id !in known && LocalStore.messageMtime(ctx, tag, it.id) > 0.0 }
                    } else emptyList()
                    if (adopted.isNotEmpty()) {
                        LogStore.i("NET", "认领 ${adopted.size} 个误存在 OpenAI 命名空间的本后端会话 → $tag")
                    }
                    // 再兜一层：命名空间里有消息日志、但列表条目缺失的会话（历史 bug 会漏写/覆盖列表文件）。
                    // 标题取该会话第一条用户消息，与"新建会话后自动命名"的口径一致。
                    val recovered = LocalStore.sessionIdsWithMessages(ctx, tag)
                        .filter { id -> (local + adopted).none { it.id == id } }
                        // 不再 .take(8)：那条限制本意是控制单次读盘量，但配合「列表文件被覆盖」
                        // 这类真实事故就是「丢 16 个只回来 8 个」，用户得反复点刷新才凑齐
                        // （每轮只补 8 个）。读的只是每个会话的第一条用户消息，量很小；
                        // 且找回结果会立即落盘，下一轮就不会重复做这件事。
                        .map { id ->
                            val firstUser = LocalStore.loadMessages(ctx, tag, id)
                                .firstOrNull { it.isUser && !it.content.isNullOrBlank() }
                                ?.content?.take(20)?.replace("\n", " ")?.trim()
                                .orEmpty()
                            ChatSession(id, firstUser, false, LocalStore.messageMtime(ctx, tag, id))
                        }
                    if (recovered.isNotEmpty()) {
                        LogStore.i("NET", "从消息日志找回 ${recovered.size} 个缺失列表条目的会话 → $tag")
                    }
                    // 历史遗留会话 updatedAt 可能为 0（列表显示「未知」）：回退到本地消息文件 mtime，
                    // 并回写一次持久化，后续加载直接走 updatedAt。
                    var mtimeBackfilled = false
                    val merged = (local + adopted + recovered).map { s ->
                        if (s.updatedAt <= 0.0) {
                            val mtime = LocalStore.messageMtime(ctx, tag, s.id)
                            if (mtime > 0.0) {
                                mtimeBackfilled = true
                                s.copy(updatedAt = mtime)
                            } else s
                        } else s
                    }
                    // 只有「认领/找回/回填时间」这种记账性改动才落盘：
                    // 普通刷新把整份快照写回去，会覆盖这段时间里发生的增删。
                    //
                    // mtimeBackfilled 必须算进来：上面注释写着「回写一次持久化，后续加载直接走
                    // updatedAt」，但此前 needsPersist 只看认领/找回 —— 回填只发生在内存里，
                    // 下次加载又要为每个 updatedAt=0 的会话各读一次消息日志。而 updatedAt=0
                    // 恰恰是老会话的常态（OpenAI 本地会话创建时就是 0），于是列表越老越慢，
                    // 回填永远不生效，列表里也长期显示「未知」时间。
                    val needsPersist = adopted.isNotEmpty() || recovered.isNotEmpty() || mtimeBackfilled
                    // 统一走 applySessionList：它会刷新主列表 adapter、通知抽屉、维护空态。
                    // （这里曾直接操作 sessions + adapter，导致抽屉那份适配器收不到通知）
                    // applySessionList 会改 sessions —— 必须回主线程做。
                    runOnUi {
                        val final = mergeLoadedSessions(merged, sessions, idsAtLoadStart)
                        applySessionList(final)
                        if (needsPersist) LocalStore.saveSessions(ctx, tag, final)
                        LogStore.i("NET", "本地会话列表加载 backend=$tag 共 ${final.size} 条")
                        onReady?.invoke()
                    }
                } catch (e: Exception) {
                    LogStore.e("NET", "本地会话列表加载失败：" + e.message)
                }
            }
            return
        }

        val token = auth.getToken()
        if (token == null) { showLogin(); return }

        thread {
            try {
                val list = DeepSeekApi.fetchSessions(token)
                // 合并本地持久化的 current_message_id（离线续聊锚点）与 presetId（会话级预设）。
                // presetId 仅本地有（DeepSeek 服务端无此概念），必须从本地回填，
                // 否则每次刷新都把会话预设抹成 null → 徽章恒显示「完整」、重开丢模式。
                val localMap = LocalStore.loadSessions(ctx, tag).associateBy { it.id }
                // 远端返回空列表时**不能**直接落盘：服务端偶发返回空数组（限流、抖动、
                // 账号刚登录还没同步完）会把本地整份列表覆盖成空 —— 表现就是「会话全没了」，
                // 而消息文件其实都还在。这种情况只提示、不写盘，也不抹掉内存列表。
                if (list.isEmpty() && localMap.isNotEmpty()) {
                    LogStore.w("NET", "服务端返回 0 条，本地有 " + localMap.size + " 条：保留本地列表不落盘")
                    runOnUi {
                        applySessionList(mergeLoadedSessions(
                            localMap.values.toList(), sessions, sessions.map { it.id }.toSet()
                        ))
                        if (!quiet) {
                            Toast.makeText(ctx,
                                "服务端未返回会话，已显示本地缓存的 " + localMap.size + " 个会话",
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@thread
                }
                val merged = list.map { s ->
                    val local = localMap[s.id] ?: return@map s
                    s.copy(
                        currentMessageId = local.currentMessageId ?: s.currentMessageId,
                        presetId = local.presetId ?: s.presetId,
                        // 远端只有 title / updated_at 两个字段可用，其余全是本地独有：
                        //  - pinned：置顶是本地操作，不回填就会被每次刷新打回未置顶；
                        //  - titleSource：丢掉后用户手改的标题会退成 UNKNOWN（不可被 AI 覆盖），
                        //    而 AUTO/AI 标记丢失会让自动命名对这批会话永久失效；
                        //  - 上下文窗口快照：丢一次就退回全局 active profile，历史会被按新窗口重砍；
                        //  - siteKey：Web 自动化会话与站点的绑定键，丢了就再也对不上网页条目。
                        pinned = local.pinned,
                        titleSource = local.titleSource,
                        model = s.model.ifEmpty { local.model },
                        maxInput = if (s.maxInput != 0) s.maxInput else local.maxInput,
                        contextWindow = if (s.contextWindow != 0) s.contextWindow else local.contextWindow,
                        siteKey = s.siteKey ?: local.siteKey,
                        // 归档标记是**本地独有**的（服务端没有这个概念）：不回填就会被每次刷新
                        // 打回 false，归档条目重新混进主列表，或者干脆丢失归档状态。
                        archived = local.archived,
                    )
                }
                LocalStore.saveSessions(ctx, tag, merged)
                runOnUi {
                    // 统一走 applySessionList：它负责排序、刷新主列表与抽屉、维护空态。
                    // 此前这里手写 clear/addAll/notifyDataSetChanged，只刷新了主列表，
                    // 导致抽屉里的会话列表永远空白（DeepSeek 后端下尤其明显）。
                    applySessionList(merged)
                    LogStore.i("NET", "会话列表加载成功 ${merged.size} 条")
                    onReady?.invoke()
                }
            } catch (e: Exception) {
                // 网络失败：回退到本地持久化会话列表（无网络也有内容）。
                //
                // 读盘必须在**后台**做完再上 UI：runOnUi 是 runOnUiThread，
                // 把 loadSessions 放进去等于在主线程读 JSON + 逐会话读锚点小文件
                // （每个会话一次 readText），会话多时就是一次明显的掉帧。
                val local = runCatching { LocalStore.loadSessions(ctx, tag) }.getOrDefault(emptyList())
                runOnUi {
                    applySessionList(local)
                    onReady?.invoke()
                    val emptyView = listLayout.findViewById<TextView>(R.id.tvListEmpty)
                    if (sessions.isEmpty()) {
                        emptyView.visibility = View.VISIBLE
                        emptyView.text = if (e is DeepSeekException && e.isAuthInvalid) {
                            // isAuthInvalid 同时覆盖 HTTP 401/403 与业务码 40003（token 过期）。
                            // 此前只比 401/403，而 DeepSeek 逆向的过期走 40003，永不命中 →
                            // token 留着不清、用户每次重试都撞同一堵墙。
                            auth.clearToken()
                            LogStore.e("NET", "会话列表加载失败：code=${e.httpCode}（已清除 token，等待重新登录）")
                            showLogin()
                            return@runOnUi
                        } else {
                            "加载失败：${if (e is DeepSeekException) "code=${e.httpCode}: ${e.message}" else e.message}"
                        }
                    } else {
                        emptyView.visibility = View.GONE
                        // quiet（抽屉自动刷新）：列表内容没变化，别弹 Toast 打断划手势的用户。
                        if (!quiet) {
                            Toast.makeText(ctx,
                                "离线：已显示本地缓存的 ${sessions.size} 个会话", Toast.LENGTH_SHORT).show()
                        }
                        LogStore.w("NET", "离线：显示本地缓存 ${sessions.size} 条")
                    }
                }
            }
        }
    }

    /**
     * 由设置页切换 LLM 后端时调用：清空当前会话（避免旧后端 sessionId 串到新后端），
     * 并按新后端重新渲染会话列表（DeepSeek 逆向拉远端、OpenAI 读本地 oa_ 列表）。
     */
    internal fun reloadSessionsForBackend() {
        if (!isAdded) return
        currentSessionId = null
        chatBridge?.currentSessionId = null
        chatBridge?.clearAllSessionStates()
        // 旧后端的活跃 SSE 流若仍在跑，其 Job 与累积内容会常驻全局 StreamTaskManager：
        // 切后端等同放弃旧会话，一并取消并清空，避免资源与内容泄漏。
        StreamTaskManager.clearAll()
        // 旧后端的会话页面全部作废：清空 WebView 池，避免池命中复用旧上下文
        for (sid in webViewPool.keys.toList()) teardownWebView(sid)
        loadSessions()
    }

    /**
     * 新建会话。
     *
     * 「未命名会话唯一」：标题为空的会话全局只允许存在一个，新建时先复用它。
     * 原因是未命名会话在 UI 上显示为同一个「(未命名会话)」——存在多个时列表里出现
     * 几个一模一样、无法区分的条目，用户既认不出该点哪个，也没法把其中一个丢掉。
     * 复用而不是合并/删除：多出来的未命名会话可能已经带着真实对话内容
     *（AI 自动命名失败、或用户手动清空过标题），删掉等于丢用户数据。
     *
     * 复用时按 [isNew] = false 打开：该会话在服务端/本地已有状态（可能有历史消息、
     * 可能有正在跑的流），必须走恢复路径，不能当成全新会话把锚点归零。
     */
    private fun createNewSession() {
        val ctx = requireContext()   // 主线程捕获，与 loadSessions 保持一致风格

        // 复用判定优先看内存列表；内存为空（冷启动列表还没回填）时同步查一次磁盘。
        //
        // 为什么要有磁盘兜底：showList() 已经改成等 onReady 再调这里，但 createNewSession
        // 还有别的调用方（工具栏「+」、后端切换后的重建）。只要有一次调用发生在列表
        // 落定之前，pickReusableUnnamedSession(sessions) 就会因为空列表返回 null，
        // 于是又造一个未命名会话 —— 这正是不该依赖调用时机的地方。
        //
        // 读盘很小（列表 JSON），且「新建会话」是低频用户操作，同步读可接受。
        val candidates = if (sessions.isEmpty()) {
            runCatching {
                LocalStore.loadSessions(ctx, LocalStore.backendTag(auth.getBackend()))
            }.getOrDefault(emptyList())
        } else sessions
        val reusable = pickReusableUnnamedSession(candidates)
        if (reusable != null) {
            LogStore.i(
                "NET",
                "新建会话：复用已有未命名会话 id=${reusable.id}（未命名会话只允许存在一个）"
            )
            openWindow(reusable, isNew = false)
            return
        }

        // 非 DeepSeek 后端（OpenAI 兼容 / Web 自动化）都是"本地会话"：id 前缀与命名空间
        // 都跟随**当前后端**。
        // 旧实现一律写进 OpenAI 命名空间（oa_sessions.json），而会话列表按当前后端命名空间读，
        // 于是 Web 自动化下"新建会话后列表还是空的"——会话被存到了 oa 里，wa 里什么都没有。
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
            val tag = LocalStore.backendTag(auth.getBackend())
            val id = "$tag-${java.util.UUID.randomUUID()}"
            val session = ChatSession(id, "", false, 0.0, model = auth.getOpenAIModel(), modelProfileId = auth.getActiveOpenAIProfileId().orEmpty(), contextWindow = auth.getOpenAIContextWindow(), maxInput = auth.getOpenAIMaxInput(), presetId = PresetRuntime.userPreferredId(ctx))
            LogStore.i("NET", "新建本地会话 backend=$tag id=$id")
            sessions.add(session)
            // 落盘必须基于**磁盘当前内容**做增量，不能用内存的 [sessions] 整份覆盖。
            //
            // 此前是 saveSessions(tag, sessions)：sessions 是上次加载的快照，
            // 列表还没加载完（或加载线程尚未回填）时它可能是空的 —— 新建一个会话
            // 就把磁盘上原有的会话全部抹掉，表现为「新建后以前的会话全不见了」。
            upsertSessionOnDisk(ctx, tag, session)
            openWindow(session, isNew = true)
            // Web 自动化：新建会话要**立即**在站点上新开一段对话（点「新建对话」按钮；
            // 没配按钮则回站点首页——多数站点根地址即新会话态）。会话定位归会话层，
            // 驱动发消息不再碰会话，否则第一条消息会发进站点当前停着的旧会话里。
            if (auth.getBackend() == BackendType.WEB_AUTOMATION) prepareSiteNewChat(ctx)
            return
        }

        val token = auth.getToken() ?: return
        thread {
            try {
                val id = DeepSeekApi.createSession(token)
                LogStore.i("NET", "新建会话 id=$id")
                runOnUi {
                    val session = ChatSession(id, "", false, 0.0, presetId = PresetRuntime.userPreferredId(requireContext()))
                    // 立即落盘：persistSessionPreset 按 id 定位，本地无此会话会静默跳过，
                    // 导致新会话的预设切换永远不生效（徽章停在「完整」）。
                    val dsTag = LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE)
                    if (sessions.none { it.id == id }) sessions.add(session)
                    // 同本地后端：增量写盘，避免用内存快照整份覆盖掉磁盘上的既有会话。
                    upsertSessionOnDisk(requireContext(), dsTag, session)
                    openWindow(session, isNew = true)
                }
            } catch (e: Exception) {
                // 登录态失效（token 过期）：必须清 token + 回登录页，否则用户点「重试」
                // 时 auth.getToken() 仍返回同一个过期 token，永远撞 40003，表现为「啥也做不了」。
                // 注意用 isAuthInvalid 而不是比 401/403 —— DeepSeek 逆向的过期是业务码 40003。
                if (e is DeepSeekException && e.isAuthInvalid) {
                    auth.clearToken()
                    LogStore.e("NET", "新建会话失败：code=${e.httpCode}（登录态失效，已清除 token）")
                    runOnUi {
                        Toast.makeText(ctx, "登录已过期，请重新登录", Toast.LENGTH_LONG).show()
                        showLogin()
                    }
                    return@thread
                }
                runOnUi {
                    val msg = if (e is DeepSeekException) "code=${e.httpCode}: ${e.message}" else (e.message ?: e.toString())
                    Toast.makeText(ctx, "新建会话失败：$msg", Toast.LENGTH_LONG).show()
                    LogStore.e("NET", "新建会话失败：$msg")
                }
            }
        }
    }

    // ───────────────────────── 窗口态（聊天） ─────────────────────────
    /**
     * 会话窗口顶栏的三个元素各自成形（用户要求）：
     *  - 左侧汉堡/返回：**圆形**按钮（圆形底 + 内缩图标）；
     *  - 标题：**省略胶囊**（单行 + 尾部省略号，超长省略）；
     *  - 右侧浏览器：**圆形**按钮，与标题胶囊分开（各自独立、不连成一条）。
     *
     * 三个控件都**不铺底色**：标题在 fragment_session.xml 里透明，导航按钮是 AppCompat
     * Toolbar 自己建的 ImageButton（没有 id），遍历子 View 给它套「只有圆形水波纹、
     * 无实色底」的 ripple。毛玻璃统一由网页按它们的实际布局矩形画在背后
     * （[pushTopbarGlassShapes] → chat.html 的 .topbar-glass）——原生实色底会盖掉玻璃。
     */
    private fun applyWindowToolbarStyle(toolbar: MaterialToolbar) {
        val ctx = context ?: return
        val round = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.bg_topbar_round)
        // 三件套统一 40dp 高（与 btnBrowser / 标题胶囊一致）
        val size = (40 * (ctx.resources?.displayMetrics?.density ?: 1f)).toInt()
        for (i in 0 until toolbar.childCount) {
            val c = toolbar.getChildAt(i)
            if (c is android.widget.ImageButton) {
                c.background = round
                val lp = c.layoutParams
                if (lp != null && size > 0) {
                    lp.width = size
                    lp.height = size
                    c.layoutParams = lp
                }
            }
        }
    }

    /**
     * 把顶栏三个控件（导航圆钮 / 标题胶囊 / 浏览器圆钮）的实际布局矩形推给网页，
     * 由网页在每个矩形处各画一块 backdrop-filter 毛玻璃；顶栏其余区域保持透明。
     *
     * 坐标换算成 CSS px（物理 px / density），与 `--topbar-h` 同一口径；
     * 相对 WebView（即 [webContainer]）左上角。控件尚未布局时推空列表，布局后再推。
     */
    private fun pushTopbarGlassShapes(wv: WebView? = null) {
        val toolbar = windowToolbar ?: return
        if (!::webContainer.isInitialized) return
        val anchor = webContainer.takeIf { it.isAttachedToWindow } ?: return
        val d = (context ?: activity)?.resources?.displayMetrics?.density ?: return
        if (d <= 0f) return
        val baseLoc = IntArray(2).also { anchor.getLocationOnScreen(it) }
        val shapes = ArrayList<String>(3)
        fun add(view: View?) {
            if (view == null || view.visibility != View.VISIBLE) return
            if (view.width <= 0 || view.height <= 0) return
            val loc = IntArray(2).also { view.getLocationOnScreen(it) }
            val x = (loc[0] - baseLoc[0]) / d
            val y = (loc[1] - baseLoc[1]) / d
            val w = view.width / d
            val h = view.height / d
            val r = minOf(w, h) / 2f
            shapes.add(
                "{\"x\":$x,\"y\":$y,\"w\":$w,\"h\":$h,\"r\":$r}"
            )
        }
        // 导航按钮是 Toolbar 自动创建的 ImageButton（无 id）；btnBrowser 也是 ImageButton，
        // 但它有 id，避免重复收集同一矩形。
        for (i in 0 until toolbar.childCount) {
            val c = toolbar.getChildAt(i)
            if (c is android.widget.ImageButton && c.id != R.id.btnBrowser) add(c)
        }
        add(toolbar.findViewById<View>(R.id.tvWindowTitle))
        add(toolbar.findViewById<View>(R.id.btnBrowser))
        val js = "(function(){var f=window.__setTopGlassShapes;if(f)f(" +
            shapes.joinToString(",", "[", "]") + ");})()"
        val targets = if (wv != null) listOf(wv) else webViewPool.values.toList()
        for (t in targets) runCatching { t.evaluateJavascript(js, null) }
    }

    private fun setupWindow(root: View) {
        val toolbar = root.findViewById<MaterialToolbar>(R.id.windowToolbar)
        // 聊天窗口顶栏的导航按钮按模式分流：
        //   - 抽屉模式：汉堡 → 开抽屉（列表在抽屉里，没有「返回列表」这回事）
        //   - 底栏模式：返回箭头 → 回会话列表（底栏模式下没有抽屉，汉堡点了没反应，
        //     必须有返回路径，否则用户被困在聊天窗口里）
        windowToolbar = toolbar
        // 顶栏盖在 WebView 之上后，--topbar-h 要跟着它的真实高度走（状态栏 inset 变了 /
        // 旋转 / 主题重建都会变）。高度没变就不推，避免每次布局都 evaluateJavascript。
        toolbar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h != lastToolbarHeightPx) {
                lastToolbarHeightPx = h
                refreshSafeBottomInset()
            }
        }
        (activity as? MainActivity)?.let { drawerMode = it.isDrawerNavMode() }
        toolbar.setNavigationOnClickListener {
            if (drawerMode) {
                (activity as? MainActivity)?.openNavDrawer()
            } else {
                // 底栏模式：返回会话列表（showList 内部按模式分流到列表态）
                showList()
            }
        }
        applyListNavigationIcon()
        applyWindowToolbarStyle(toolbar)
        // 内嵌浏览器入口（会话名称右侧）：点击进入浏览器视图（底栏切回）；长按弹成可拖拽浮窗
        root.findViewById<android.widget.ImageButton>(R.id.btnBrowser).apply {
            setOnClickListener {
                (activity as? MainActivity)?.switchToTab(MainActivity.BROWSER_TAB)
            }
            setOnLongClickListener {
                (activity as? MainActivity)?.popOutBrowser()
                true
            }
        }
        webContainer = root.findViewById(R.id.webContainer)
        // 顶栏三块毛玻璃跟随控件实际位置：标题文字变长/变短、旋转、状态栏 inset 变化
        // 都会改布局矩形，任一控件 bounds 变化就重推给网页。
        val glassListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            if (l != ol || t != ot || r != or_ || b != ob) pushTopbarGlassShapes()
        }
        toolbar.addOnLayoutChangeListener(glassListener)
        root.findViewById<View>(R.id.tvWindowTitle).addOnLayoutChangeListener(glassListener)
        root.findViewById<View>(R.id.btnBrowser).addOnLayoutChangeListener(glassListener)
        setupWebView()
        // 前端触摸判断认定「可以开抽屉」时回调这里。
        // 仅抽屉模式生效：底栏模式下开着抽屉会与底栏导航双入口并存。
        chatBridge?.onOpenNavDrawer = {
            val act = activity as? MainActivity
            if (act != null && drawerMode) act.runOnUiThread { act.openNavDrawer() }
        }
    }

    private fun setupWebView() {
        // 视图重建（旋转 / 主题切换 / 切页签导致的视图销毁）时**复用已有 ChatBridge**：
        // 池里的会话 WebView 是在它身上通过 addJavascriptInterface 注入的 JS 桥，
        // 换新实例会让老页面调不到原生能力（发送/停止/附件全部失效）。
        if (chatBridge == null) chatBridge = ChatBridge(auth, requireContext().applicationContext)

        // 附件选择入口：拉起系统文件选择器（通用附件上传）
        chatBridge?.onPickAttachmentsRequest = {
            attachmentPickerLauncher.launch(arrayOf("*/*"))
        }
        // 后台会话有流更新/完成 → 标记脏（其 WebView 页面已错过事件，回前台时需重建）
        chatBridge?.onOffstageStreamEvent = { sid -> staleSids.add(sid) }
        // 页面发现「我以为的会话」与原生焦点不一致时，请求把当前会话的历史重灌一遍。
        // 不接这个钩子，池化复用的页面会一直拿旧会话 id 发消息：附件与气泡记到别的会话上，
        // 用户看到的是「图发出去了，模型却说没收到」。
        chatBridge?.onReloadHistoryRequest = { sid ->
            runOnUi {
                val s = sessions.firstOrNull { it.id == sid } ?: return@runOnUi
                staleSids.remove(sid)
                loadHistoryIntoWeb(s)
            }
        }
        // 事件直投：按会话取它自己的页面（只暴露**已就绪**的）。后台会话因此一直保持实时，
        // 切回前台零重建；页面不在池中（未打开 / 已被淘汰）时 ChatBridge 退回标脏重建路径。
        chatBridge?.sessionWebViewProvider = { sid -> readyWebViews[sid] }
        // 流开始/结束 → 刷新会话列表，让「生成中」动画随状态显隐
        chatBridge?.onStreamActivityChange = { sid, _ ->
            // 保活：流开始/结束都会走到这里，用它把前台服务状态与会话真实状态对齐
            // （全部流结束后服务自动停，避免常驻耗电）。
            runCatching { KeepAliveService.refresh(requireContext()) }
            // 忙碌态必须在这里推：这是**所有**收尾路径的唯一汇合点。
            //
            // 之前把 pushBusyState 加在少数几个收尾函数里，而**正常完成**那条路径漏了 ——
            // 用户看到的就是「回复跑完了，按钮还是停止，切一下才恢复」。
            // 挂在这里就不用逐个收尾函数去补，也不会再漏。
            if (sid.isNotEmpty()) runCatching { chatBridge?.pushBusyState(sid) }
            // 只按 sid 精确重绑那一条会话行（且状态没变就不刷）——
            // 流事件每帧都会走到这里，不能重绑整个列表。
            runOnUi { refreshSessionList(sid) }
        }
        // ask_user 等待态变化 → 同样要重绘：动画只是从紫色换成黄色，条目本身没变，
        // 不通知的话用户要切走再回来才看得到「轮到我回答了」。
        chatBridge?.onAwaitUserInputChange = { sid -> runOnUi { refreshSessionList(sid); refreshNavAttention() } }
        // AI 自动命名会话标题后刷新列表。
        //
        // 注意不能只调 refreshSessionList()：它只 notifyDataSetChanged，重绑的仍是内存里
        // 那份旧 sessions（标题是 ChatBridge 在后台**直接写盘**改的，内存未同步），
        // 界面看起来「没更新」。这里必须重新读盘、替换内存列表，再刷新。
        chatBridge?.onSessionTitleChanged = { sid, title ->
            runOnUi {
                val idx = sessions.indexOfFirst { it.id == sid }
                if (idx >= 0) {
                    // 就地替换该条：比整表重载便宜，也不会打乱列表顺序/滚动位置
                    sessions[idx] = sessions[idx].copy(title = title)
                    // 标题变了但动画状态没变 —— 状态守卫会跳过，必须 force。
                    refreshSessionList(sid, force = true)
                } else {
                    refreshSessionList(sid, force = true)
                }
            }
        }

        // T5：fork 完成后切换到新分支会话（fork 仅 OpenAI 后端，落盘 tag 恒为 OPENAI）
        chatBridge?.onForkedSession = { sid ->
            val tag = LocalStore.backendTag(BackendType.OPENAI)
            val session = LocalStore.loadSessions(requireContext(), tag).firstOrNull { it.id == sid }
            if (session != null) {
                if (sessions.none { it.id == sid }) sessions.add(session)
                runOnUi { openWindow(session, isNew = false) }
            } else {
                LogStore.w("FORK", "fork 回调找不到会话 $sid")
            }
        }

        // 各会话 WebView 由 openWindow 惰性创建（见 createChatWebView）：
        // 设置/客户端/JS 桥都在创建时配置，URL 也由 openWindow 统一加载，避免 onPageFinished 竞态。
    }

    /** 新建一个配置好的聊天 WebView（设置 / 客户端 / JS 桥），不加载 URL。 */
    private fun createChatWebView(): WebView {
        val wv = WebView(requireContext())
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            // 允许 file:// 页面加载同目录下的本地 JS 依赖（marked / highlight.js）
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = true
            // 不开启跨域访问：file:// 页面不需要访问任意 URL（http/https/content://）
            // 开启此项会允许潜在 XSS 通过 file:// 读取 filesDir 下的所有文件（含 token）
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        // 禁止 WebView 整体 overscroll（边缘橡皮筋）：配合 chat.html 内 #messages 的
        // min-height:0 + overscroll-behavior:contain，避免消息滚到底后继续滑动拖动整个页面。
        wv.overScrollMode = WebView.OVER_SCROLL_NEVER
        // 恢复 WebView 原生文本选区：长按消息即弹出系统自带的拖动手柄（选词 / 复制）。
        // 页面外壳仍保持 user-select:none（防误选整页），但消息气泡已在 chat.html 内
        // 放开 user-select:text，故原生选区可正常作用于气泡正文。
        // 「重新生成 / 编辑重发 / 复制」改由气泡右上角「⋯」按钮触发（见 chat.html addRowMenu）。
        wv.isLongClickable = true
        wv.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        // 渲染进程优先级：默认策略下「不可见」的页面随时可被回收，
        // 而本应用把聊天页池化常驻 —— 一进后台就被系统掐掉渲染进程，
        // 回来只能整页重载（真机日志：Killing sandboxed_process0 isolated not needed）。
        // IMPORTANT 让它排在浏览器类之后回收。
        // 它只是「别第一个杀我」，拦不住系统真正内存紧张时回收，所以不能替代保活。
        runCatching {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }.onFailure { LogStore.w("SESS", "设置渲染优先级失败: " + it.message) }
        wv.webViewClient = PoolWebViewClient()
        wv.addJavascriptInterface(chatBridge!!, "ChatBridge")
        chatBridge!!.bindPluginHttp(wv)
        // 给聊天 WebView 补 WebChromeClient：JS 的 confirm()/alert() 在无此客户端时会被直接吞掉
        //（confirm 恒返回 false），导致删除功能的确认弹窗永远无法触发。
        //
        // ⚠️ 每个 JS 对话框都**必须**走到 result.confirm() 或 result.cancel()，且只能走一次：
        // WebView 把「还有未消费的 JsResult」记在内部状态里，漏掉一次之后同页面后续的
        // confirm/alert 全部不再回调（表现为「点删除没反应」「点了取消就卡住」）。
        // 旧实现在「取消」按钮上什么都没接（setNegativeButton 传 null），取消 = JsResult 永不消费。
        wv.webChromeClient = object : WebChromeClient() {
            /** 同一时刻只允许一个 JS 对话框（WebView 本身也是串行的）。 */
            private var handled = false

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                if (handled || result == null) return false
                handled = true
                // 两个按钮都必须消费 JsResult：确定 → confirm()，取消 → cancel()。
                // 对话框本身不可取消（返回键 / 点外部不生效），保证回调一定会来。
                MaterialDialogs.confirm(
                    context = requireContext(),
                    title = "网页提示",
                    message = message.orEmpty(),
                    confirmText = "确定",
                    cancelText = "取消",
                    onConfirm = {
                        handled = false
                        runCatching { result.confirm() }
                    },
                    onCancel = {
                        handled = false
                        runCatching { result.cancel() }
                    },
                )
                return true
            }
            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                if (handled || result == null) return false
                handled = true
                // 网页 alert：只有一个「知道了」，但同样不可取消（要保证 result 被 consume）
                MaterialDialogs.alert(
                    context = requireContext(),
                    title = "网页提示",
                    message = message.orEmpty(),
                    cancelable = false,
                ) {
                    handled = false; result.confirm()
                }
                return true
            }
        }
        return wv
    }

    /**
     * 池内所有 WebView 共用的客户端：onPageFinished 按 view.tag（sessionId）区分归属，
     * 各自注入锚点/历史，互不串扰。
     */
    private inner class PoolWebViewClient : WebViewClient() {
        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            val sid = view?.tag as? String ?: return
            android.util.Log.i("MCP_LIFE", "onPageFinished sid=$sid hasPending=${pendingLoads.containsKey(sid)} url=$url", Throwable("MCP_LIFE"))
            // 池里已经不是这个 WebView（LRU 淘汰 / 标脏重建进行中）：继续注入历史会对着
            // 已 destroy() 的页面 evaluateJavascript，直接打挂渲染进程。
            if (webViewPool[sid] !== view) return
            val pending = pendingLoads.remove(sid)
            if (pending == null) {
                // 没有 pendingLoads 记录 = 这次加载不是 openWindow 发起的：系统回收渲染进程后
                // WebView 自我重载、或页面被 reload。此时 DOM 是空的，若不重灌历史，
                // 表现就是「切回来整窗消息都没了」。仅在页面确实为空时才补，避免重复追加。
                //
                // 但「页面就绪」这件事仍必须登记：旧实现在这里直接 return，于是这张页面
                // 永远不在 readyWebViews 里 —— emitFor 走 sessionWebViewProvider 查不到它，
                // 只能靠前台指针兜底；而会话 id / token 也可能还是上一次注入的旧值
                // （页面重载后 window.__currentSessionId 已经丢了）。两者叠加的表现是
                // 「进得去、但一条消息都不显示，也不报错」。
                readyWebViews[sid] = view
                injectSafeBottom(view)
                injectPageSession(view, sid)
                view.let { rescueBlankPage(it, sid) }
                return
            }
            val (session, isNew) = pending
            // 登记「页面就绪 + 对应 WebView」：事件路由按会话投递时只认就绪页面
            readyWebViews[sid] = view
            // 注入底部安全区高度：Android WebView 的 env(safe-area-inset-*)
            // 在大多数机型上恒为 0（WebView 拿不到窗口 inset），所以由原生把
            // 实际值写进 CSS 变量，网页用它给输入区留出小白条的位置。
            injectSafeBottom(view)
            if (isNew) {
                chatBridge?.setParentFor(session.id, null)
                // 新会话：锚点归零，前端消息 id 从 1 重新计数
                view.evaluateJavascript("window.onAnchor(null)", null)
                // 页面就绪：发送排队中的提示词（外部触发新建会话的场景）
                flushPendingPrompt(session.id)
            } else {
                // 有活跃后台流且本会话仍在前台：恢复 Kotlin 侧 isBusy（让前端显示停止按钮）。
                // 流内容快照由 loadHistoryIntoWeb 在调用 onHistory 时以第二参数确定性下发。
                StreamTaskManager.get(sid)?.let {
                    LogStore.i("STREAM_TASK", "待恢复活跃流 session=${it.sessionId} msgId=${it.messageId} contentLen=${it.lastContent.length}")
                    if (sid == currentSessionId) chatBridge?.isBusy = true
                }
                // 加载历史（onHistory 第二参数携带活跃流快照，完成确定性恢复）
                loadHistoryIntoWeb(session)
            }
            // 修复冷启动圆环丢失：openWindow 在 loadUrl 之前调用了 setSessionProfile，
            // pushTokenConfig 的 evaluateJavascript 早于 chat.html 加载，事件被吞。
            // 这里在页面就绪后补发一次，确保看板入口可见。
            chatBridge?.setSessionProfile(
                session.id,
                chatBridge?.sessionModelOf(session.id)?.takeIf { it.isNotBlank() } ?: auth.getOpenAIModel(),
                auth.getOpenAIContextWindow(),
                auth.getOpenAIMaxInput()
            )
            // 页面已就绪：定向把 tokenConfig 推给刚加载完的这个 WebView，绕过 frontWebView
            // 字段的就绪时序竞态，修复「首次进入看板无数据、返回会话列表再进才有」的问题。
            view.let { chatBridge?.pushTokenConfig(it) }
            // 压缩开关状态同理补发：applySessionPreset 发生在页面加载前，那次推送会被吞掉，
            // 导致看板看不到「自动压缩已关闭」这个提示。
            chatBridge?.pushCompactionState(session.id)
            // 冷加载完成、页面可交互后恢复该会话的 token 流水（池命中分支在 openWindow 已处理）。
            // 此处补发确保冷启动进入的会话也能正确回填看板流水，不串到其它会话。
            // 不按 isNew 过滤：新会话同样可能有流水（重开已有会话被判定为 new / 上次没跑完等）。
            // 恢复本身按 sid 定向投递，多调一次无副作用。
            chatBridge?.restoreTokenFlow(session.id)
            // 窗口级推理 / 搜索 / 模型：openWindow 里的 applySessionOptions 早于页面加载，
            // 那次只写内存、页面还没法 pull；这里在页面就绪后补推一次。
            chatBridge?.pushSessionOptions(session.id)

        }

        /**
         * 渲染进程没了：旧 WebView 已经不可用，必须先把它从池里摘掉再交给系统销毁。
         *
         * 为什么不能像内嵌浏览器那样直接 return false：那边的 WebView 是一次性抓取器，
         * 页面没了下次重建即可；这边的池项被别处引用着（readyWebViews / frontWebView / 事件路由），
         * 留着就是一颗雷 —— 后续 evaluateJavascript 全打到死页面上，表现为「消息在跑、界面一动不动」。
         *
         * 这里只作废、不重建：重建要等用户回到这个会话时由 openWindow 冷加载完成，
         * 否则会在后台凭空拉起一个 WebView（正是我们要避免的内存占用）。
         */
        override fun onRenderProcessGone(
            view: WebView?,
            detail: android.webkit.RenderProcessGoneDetail?,
        ): Boolean {
            val sid = view?.tag as? String
            val crashed = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                detail?.didCrash() == true else false
            LogStore.w("SESS", "聊天页渲染进程退出 sid=" + sid + " crashed=" + crashed)
            // 返回 true = 本回调已处理，系统不再动这个 WebView；因此必须自己销毁。
            // 先摘引用再 destroy：destroy 会触发 onWebViewDestroyed，顺序反了会让路由层短暂拿到正在销毁的页面。
            if (sid != null) {
                readyWebViews.remove(sid)
                pendingLoads.remove(sid)
                staleSids.add(sid)   // 下次打开走冷加载重建
                webViewPool.remove(sid)
            }
            chatBridge?.frontWebView = null
            if (activeWebView === view) activeWebView = null
            runCatching {
                (view?.parent as? android.view.ViewGroup)?.removeView(view)
                view?.let { chatBridge?.onWebViewDestroyed(it) }
                view?.destroy()
            }.onFailure { LogStore.w("SESS", "销毁失效 WebView 失败: " + it.message) }
            return true
        }

        override fun onReceivedSslError(
            view: WebView?,
            handler: android.webkit.SslErrorHandler?,
            error: android.net.http.SslError?
        ) {
            CertBypass.onWebViewSslError(view, handler, requireContext())
        }
    }

    // ───────────────────── 会话 WebView 池 ─────────────────────

    /**
     * 页面状态探针（rescueBlankPage 用）。
     *
     * 返回值形如 `"行数,总子元素数"`：
     *  - 行数 = `.row` 的个数（**只有真实消息行**，不含「上拉加载更早」哨兵等脚手架节点）；
     *  - 总子元素数仅用于日志排查（能看出「只有哨兵」这种既不是 0 也不是有消息的状态）。
     *
     * `-1,0` 表示 `#messages` 还没建出来。
     */
    private val PAGE_STATE_PROBE_JS: String =
        "(function(){var e=document.getElementById('messages');" +
            "if(!e)return '-1,0';" +
            "return e.querySelectorAll('.row').length+','+e.childElementCount;})()"
    
    companion object {
        /** 同时常驻的会话 WebView 数上限；超出按 LRU 淘汰闲置会话（有活跃流的不淘汰）。 */
        const val MAX_WEBVIEWS = 3

        /**
         * 当前活跃的聊天页（弱引用）。
         *
         * 为什么需要它：[App.onTrimMemory] 是进程级回调，拿不到任何 Fragment 实例，
         * 而 WebView 池是 Tabs 的**实例**字段。用弱引用登记一个转发点，
         * 既能让进程级代码够到池，又不会把已销毁的页留成泄漏。
         * 池淘汰本身有铁律：不碰当前会话、不碰正在生成的流。
         */
        // ⚠️ 类名是 SessionFragment（本文件叫 Tabs.kt 是历史名），不是 Tabs。
        private var activeTabsRef: java.lang.ref.WeakReference<SessionFragment>? = null

        /**
         * 进程级入口：内存压力下淘汰闲置 WebView 池项（供 App.onTrimMemory 调用）。
         *
         * 页面已销毁时返回 0 —— 那时池本身也跟着没了，没什么可淘汰的。
         */
        fun evictPoolUnderPressure(): Int {
            val tabs = activeTabsRef?.get() ?: return 0
            return tabs.evictPoolUnderPressure()
        }
    }

    /**
     * 离开某个**子 Agent 会话**时销毁它的 WebView；主 Agent 会话一律不动。
     *
     * 为什么只针对子 Agent：子会话的页面是一次性查看用的（看它跑成什么样、要不要接着聊），
     * 而主 Agent 会话是长期在前台的常驻页面，还可能挂着进行中的流。池上限只有 3 个
     * （MAX_WEBVIEWS），几个子会话把主 Agent 的位置挤掉，表现为「回到主会话被重建」。
     *
     * 判据用 ChatBridge.isExternalSession —— 它认的是「消息存在别处」这个事实
     * （子 Agent 的转录在 files/subagent），而不是「id 长得像子会话」。
     */
    private fun teardownIfLeavingSubAgent(fromSid: String?, toSid: String?) {
        val sid = fromSid?.takeIf { it.isNotBlank() && it != toSid } ?: return
        if (chatBridge?.isExternalSession(sid) != true) return
        LogStore.d("SESS", "离开子 Agent 会话，销毁其 WebView session=$sid")
        teardownWebView(sid)
    }
    /** 把 [sid] 的 WebView 换入前台容器，并告知 ChatBridge 后续事件只推给它。 */
    private fun attachWebView(sid: String) {
        val wv = webViewPool[sid] ?: return
        if (activeWebView === wv && wv.parent != null) return
        webContainer.removeAllViews()
        webContainer.addView(wv, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        activeWebView = wv
        chatBridge?.frontWebView = wv
    }

    /** 池满时淘汰最久未用的闲置会话（LinkedHashMap accessOrder=true 首项即 LRU）。 */
    /**
     * 内存压力下淘汰池里的闲置 WebView（保留当前会话与有活跃流的会话）。
     *
     * ## 与 [evictPoolIfNeeded] 的分工
     *
     * 那个是**容量**驱动（池满 3 个才淘汰），这个是**压力**驱动：池里只有 1 个、
     * 但系统已经只剩几百 MB 时也要求让位。两者共同调用 [teardownWebView]，
     * 语义一致（摘引用 → 移除视图 → 通知桥 → destroy）。
     *
     * ## 为什么敢销毁
     *
     * 会话历史与消息都在 [ChatBridge] 一侧，WebView 只是渲染器。销毁后回到该会话
     * 走冷加载重建页面，历史从内存缓存/磁盘回灌 —— 代价是一次重载，收益是一整个
     * Chromium 渲染进程的常驻开销。
     *
     * ⚠️ 正在流式生成的会话**绝不销毁**：WebView 一死，增量事件就投递不到，
     * 表现为「生成到一半界面卡住」。
     *
     * @return 销毁掉的池项数
     */
    private fun evictPoolUnderPressure(): Int {
        var n = 0
        for (sid in webViewPool.keys.toList()) {
            // 保护当前会话与有活跃流的会话：WebView 一死，增量事件就投递不到。
            if (sid == currentSessionId) continue
            if (StreamTaskManager.hasActiveTask(sid)) continue
            teardownWebView(sid)
            n++
        }
        if (n > 0) LogStore.i("SESS", "内存压力下销毁闲置 WebView 池项 n=$n 剩余=${webViewPool.size}")
        return n
    }

    private fun evictPoolIfNeeded(keepSid: String?) {
        while (webViewPool.size >= MAX_WEBVIEWS) {
            val victim = webViewPool.entries.firstOrNull { (sid, _) ->
                sid != currentSessionId && sid != keepSid && !StreamTaskManager.hasActiveTask(sid)
            }?.key ?: break
            teardownWebView(victim)
        }
    }

    /**
     * 彻底销毁某会话的 WebView。ChatBridge 侧的会话态（历史/缓冲）保留——
     * 重开该会话时 loadHistoryIntoWeb 会优先用内存缓存，免磁盘重读。
     */
    private fun teardownWebView(sid: String) {
        readyWebViews.remove(sid)
        pendingLoads.remove(sid)
        staleSids.remove(sid)
        val wv = webViewPool.remove(sid) ?: return
        LogStore.d("SESS", "淘汰会话 WebView session=$sid")
        wv.stopLoading()
        wv.clearCache(true)
        wv.removeJavascriptInterface("ChatBridge")
        wv.removeJavascriptInterface("DshWebBridge")
        (wv.parent as? ViewGroup)?.removeView(wv)
        if (activeWebView === wv) activeWebView = null
        // 通知 ChatBridge：摘掉前台指针（否则残留已销毁 WebView），并登记为「已销毁」——
        // 后台线程可能刚 wv.post 了一条事件投递，落地前必须能识别并丢弃。
        chatBridge?.onWebViewDestroyed(wv)
        wv.destroy()
    }

    /** 向指定会话自己的 WebView 下发 JS（池中不存在则忽略）。 */
    private fun evalFor(sid: String, js: String) {
        val wv = webViewPool[sid]
        if (wv == null) {
            // 旧实现是 `webViewPool[sid]?.evaluateJavascript(...)`：页面不在池里时**什么都不做**，
            // 连日志都没有。历史注入是后台线程读盘、再 runOnUi 投递的，这中间页面完全可能
            // 已被 LRU 淘汰 —— 那次注入就此人间蒸发，表现是「进会话一条消息都没有」，
            // 而日志里一片安静，只能靠猜。放弃必须可读（AGENTS.md §1.4）。
            LogStore.w("SESS", "JS 投递丢弃：页面不在池中 session=$sid poolSize=${webViewPool.size}")
            return
        }
        wv.evaluateJavascript(js, null)
    }



    /**
     * 在网页模式下加载某个已有会话的历史消息，并通过 window.onHistory 注入 WebView。
     * 同时把会话锚点设置为下一轮 parent_message_id，保证 WebView 内多轮续聊。
     * 加载成功会把历史灌入 ChatBridge 累积列表并落盘；失败则回退本地缓存（离线可用）。
     *
     * 注意：用户消息可能包含注入的 system_prompt + tools.md 前缀（由 ChatBridge
     * 在首次发消息时自动拼接），此处自动检测并剥离所有包含该前缀的消息，
     * 确保历史显示只包含用户原始输入。同时尝试从 AI 回复中提取工具调用卡片。
     */
    /** JS 字符串转义：把 Kotlin 字符串安全放进单引号 JS 字符串字面量。 */
    private fun escJs(s: String): String =
        s.replace("\\", "\\\\\\\\").replace("'", "\\\\'").replace("\n", "\\\\n")

    /**
     * 构造 onHistory 第二参数：指定会话活跃流的最新快照（content/thinking/msgId）。
     * 无活跃流时返回 "null"（前端据此复位为「发送」状态）。
     *
     * 不再通过 window._pendingStreamResume 全局变量接力——恢复数据在调用 onHistory 的
     * 同一时刻构造并作为参数确定性地下发，避免异步 onHistory 与 SSE 持续产生新内容之间
     * 存在竞态（旧实现靠再次 pushPendingStreamResume 打补丁）。
     */
    private fun activeStreamResumeJson(sid: String?): String {
        val t = sid?.let { StreamTaskManager.get(it) } ?: return "null"
        // msgId 交给前端当气泡 id：必须是本地 id（与 message_id 事件同一口径）
        val localMsgId = chatBridge?.toLocalId(sid, t.messageId) ?: t.messageId
        return "{ content: '${escJs(t.lastContent)}', thinking: '${escJs(t.lastThinking)}', msgId: '${escJs(localMsgId)}' }"
    }

    /** 当前 WebView 是否仍停留在 [sessionId]（防异步历史回包注入到已切走的会话）。 */
    private fun isCurrentSession(sessionId: String): Boolean =
        chatBridge?.currentSessionId == sessionId

    /** 页面/历史/锚点就绪后，发送排队中的提示词（仅当仍属于 [sessionId]，防止串到其它会话）。 */
    private fun flushPendingPrompt(sessionId: String) {
        if (pendingPromptSessionId != sessionId) return
        // 会话已切走：保留排队，待其再次成为前台时（openWindow 池命中路径）补发，
        // 否则 sendMessage 会把提示词发进当前前台会话，造成串会话。
        if (currentSessionId != sessionId) return
        val p = pendingPrompt ?: return
        pendingPrompt = null
        pendingPromptSessionId = null
        // 显式带上会话 id：不再依赖全局 currentSessionId（多会话并发时它可能已被改写）
        chatBridge?.sendMessageFor(sessionId, p, false, false)
    }

    /**
     * 空页面兜底：页面被系统重建/重载后 DOM 里一条消息都没有时，按池中 sid 重新灌一次历史。
     *
     * 触发场景：WebView 渲染进程被系统回收后自我重载（onPageFinished 再次回调，但这次
     * 不是 openWindow 发起的，pendingLoads 里没有记录）；旧逻辑在此直接 return，
     * 于是页面永远停在空白 —— 用户看到的就是「消息都不见了」。
     *
     * **判据必须数「真实消息行」，不能数 childElementCount**：`#messages` 里除了消息行，
     * 还有 [onHistory] 无条件插入的「上拉加载更早消息」哨兵（chat.html 里
     * olderMessagesSentinel，默认 display:none）。数子元素时它算 1，于是「只有哨兵、
     * 一条消息都没有」的页面会被判成「非空」，重灌永远不发生 —— 用户对着一片空白，
     * 而代码认为自己什么也不用做。这类会话在进程存活期内会一直打不开（池命中不重灌），
     * 只有杀掉进程才会恢复。
     *
     * 三个出口都必须留日志：旧实现在这里全是静默 return，出问题时日志里一片安静，
     * 只能靠猜（AGENTS.md §1.4：错误/放弃必须可读）。
     */
    private fun rescueBlankPage(view: WebView, sid: String, known: ChatSession? = null) {
        if (!isAdded) {
            LogStore.d("SESS", "空页兜底跳过：Fragment 已 detach session=$sid")
            return
        }
        view.evaluateJavascript(PAGE_STATE_PROBE_JS) { r ->
            // -1 = #messages 还不存在（页面正在加载或已异常），由 onPageFinished 兜底，
            // 这里不动：此刻重灌会与随后的正常注入重复追加气泡。
            val raw = r?.trim()?.trim('"') ?: ""
            val rows = raw.substringBefore(',').toIntOrNull() ?: -1
            if (rows < 0) {
                LogStore.d("SESS", "空页兜底跳过：#messages 未就绪 session=$sid raw=$raw")
                return@evaluateJavascript
            }
            if (rows > 0) {
                // 真有消息，不动（重复追加气泡的代价比空页更大）。
                return@evaluateJavascript
            }
            val ctx = context ?: run {
                LogStore.w("SESS", "空页兜底放弃：context 为空 session=$sid")
                return@evaluateJavascript
            }
            // 优先用调用方手里已有的 session：openWindow 的 restore 分支传入的是临时构造的
            // ChatSession（不在 sessions 列表里），再按 id 回查会查不到而放弃重灌。
            val session = known
                ?: sessions.firstOrNull { it.id == sid }
                ?: LocalStore.loadSessions(ctx, LocalStore.backendTag(auth.getBackend()))
                    .firstOrNull { it.id == sid }
                ?: run {
                    LogStore.w("SESS", "空页兜底放弃：找不到会话 session=$sid（消息行=0，即将重灌但缺 ChatSession）")
                    return@evaluateJavascript
                }
            // 页面确实是空的：这张页面此刻还没有历史，把它登记成就绪页面，
            // 否则后续 emitFor 走 sessionWebViewProvider 会查不到它，只能靠前台指针兜底。
            readyWebViews[sid] = view
            injectPageSession(view, sid)
            LogStore.i("SESS", "页面为空（消息行=0），重灌历史 session=$sid probe=$raw")
            loadHistoryIntoWeb(session)
        }
    }

    /**
     * 把「本页面属于哪个会话」写进页面：`window.__currentSessionId` + `window.__sessionToken`。
     *
     * 两个值必须**成对**更新。页面用 token 判断自己手里的会话 id 是否还属于当前会话
     * （见 chat.html 的 pageSessionId / sessionIdForPage）：只写 id 不写 token，页面会认定
     * 自己已经过期；只写 token 不写 id，页面仍会拿旧 id 归属附件与气泡 —— 两种都表现为
     * 「消息/图片发出去却记到了别处」。
     */
    private fun injectPageSession(view: WebView, sid: String) {
        val token = chatBridge?.sessionTokenFor(sid) ?: ""
        view.evaluateJavascript(
            "window.__currentSessionId = '$sid'; window.__sessionToken = '$token';", null
        )
    }

    private fun loadHistoryIntoWeb(session: ChatSession) {
        val ctx = requireContext()   // 主线程捕获，供后台/UI 复用
        // OpenAI 兼容协议：无远端会话历史概念，读本地消息缓存注入 WebView。
        if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
            // 长会话的消息日志可达数 MB：磁盘读 + JSON 构造放后台线程，
            // 否则冷进会话时 onPageFinished 里同步读盘会卡主线程（进入聊天窗口卡顿）。
            thread {
                // 整段兜住：裸线程里任何异常都会静默吞掉线程，后续 onAnchor 照常发出，
                // 于是页面停在欢迎页且**没有任何日志线索**（读盘失败、JSON 构造失败都长这样）。
                // 这里补 runCatching：失败就记日志，下次切回时 rescueBlankPage 仍会重试。
                runCatching {
                // 读**当前后端**的命名空间（旧实现写死 OpenAI，Web 自动化下永远读不到自己的历史）
                val tag = LocalStore.backendTag(auth.getBackend())
                // 内存优先：池冷重建的会话若 ChatBridge 里还有缓存历史，直接用，免磁盘重读；
                // 也免 setHistory 的全量回写（内容与磁盘同源；旧格式迁移已在 Coordinator.load 内做）。
                val cached = chatBridge?.cachedHistory(session.id)
                // PTC 子调用只存在于磁盘日志（领域模型不带展示字段），所以即使命中内存缓存
                // 也要从磁盘取一次 sidecar；它与 setHistory 用的消息同源，不会出现两份不一致。
                val disk = LocalStore.loadHistory(ctx, tag, session.id)
                val local = cached ?: disk.messages.also {
                    if (it.isNotEmpty()) chatBridge?.setHistory(session.id, it, persist = false)
                }
                if (local.isNotEmpty()) {
                    if (cached == null) chatBridge?.markSessionHistoryLoaded(session.id)
                    val histJson = messagesHistoryJsonPaginated(local, disk.ptcCalls)
                    // 会话 token：页面据此判断「我手里的 __currentSessionId 是否仍然属于当前会话」。
                    // 池化复用的页面被切到别的窗口时，这两个值不写进页面，前端就只能继续用旧 id
                    // 发送 —— 附件与气泡会记到旧会话上（「发了张图，记录里没有、模型也没看到」）。
                    val sToken = chatBridge?.sessionTokenFor(session.id) ?: ""
                    runOnUi {
                        if (isAdded) evalFor(session.id, "window.__currentSessionId = '${session.id}'; window.__sessionToken = '$sToken'; window.onHistory($histJson, ${activeStreamResumeJson(session.id)})")
                    }
                } else {
                    // 空历史也要留下痕迹：此前这里直接跳过，日志页与 logcat 都看不出
                    // 「进会话时到底读到了多少」，排障时只能靠猜。
                    LogStore.w("SESS", "OpenAI 历史为空（读到 0 条）session=${session.id} tag=$tag")
                }
                chatBridge?.setParentFor(session.id, session.currentMessageId)
                // OpenAI 本地历史注入：把会话当前锚点告知前端（OpenAI 实际忽略 parent，但保持前端计数一致）。
                // 锚点在本地是服务端 id，发给前端要换算成本地 id。
                val localAnchor1 = chatBridge?.toLocalId(session.id, session.currentMessageId)
                val a1 = if (localAnchor1 != null) "\"$localAnchor1\"" else "null"
                runOnUi {
                    evalFor(session.id, "window.onAnchor($a1)")
                    flushPendingPrompt(session.id)
                }
                LogStore.i("NET", "OpenAI 历史注入 ${local.size} 条${if (cached != null) "（内存缓存）" else ""}")
                }.onFailure { e ->
                    LogStore.e("SESS", "OpenAI 历史注入失败 session=${session.id}: ${e.message ?: e::class.simpleName}")
                }
            }
            return
        }

        val token = auth.getToken() ?: return
        thread {
            try {
                val (curId, hist) = DeepSeekApi.getHistoryMessages(token, session.id)
        // 代际守卫：拉取期间用户可能已切走，丢弃结果避免历史串进别的会话窗口
                if (!isCurrentSession(session.id)) return@thread
                // 服务端消息 id 换算成**本地 id** 再写日志：压缩轮转后新服务端会话的 id 从 1
                // 重新开始，本地用偏移隔开两代，日志/前端气泡始终处在同一个 id 空间。
                val idOffset = chatBridge?.ensureAndGetIdOffset(session.id) ?: 0L
                val list = hist.map { m ->
                    if (m.role == "USER") {
                        var text = m.fragments.firstOrNull { it.first == "REQUEST" }?.second ?: ""
                        // 对所有用户消息都尝试剥离系统提示词前缀
                        text = stripInjectionPrefix(text)
                        // 工具结果是以 prompt 形式回传的，服务端会把它记成一条 USER 消息。
                        // 若原样当作用户发言渲染，聊天记录里就会出现用户"发"了一坨
                        // {"role":"tool",...} JSON 的怪象，故先识别并还原成工具卡片。
                        val toolResults = com.mcp.toolbox.ToolMessages.parseResults(text)
                        if (toolResults != null) {
                            // 保持与服务端消息 1:1（messageId 是前端锚点与分支的依据，不能重复）：
                            // 并行调用的多个结果原样存回 result，由前端在同一张卡片里分条展示。
                            ChatMessage(
                                isUser = false,
                                content = "",
                                toolCall = ToolCallData(
                                    // 单条用其 tool_call_id；并行多条无单一归属，留空避免误导
                                    id = toolResults.singleOrNull()?.first ?: "",
                                    // 历史里只剩结果，工具名与参数已无从回溯，留空由前端按占位渲染
                                    name = "",
                                    arguments = "",
                                    result = text
                                ),
                                id = com.mcp.chat.MessageIdSpace.toLocal(m.messageId, idOffset) ?: "",
                                parentId = com.mcp.chat.MessageIdSpace.toLocal(m.parentId, idOffset) ?: ""
                            )
                        } else ChatMessage(
                            isUser = true,
                            content = text,
                            id = com.mcp.chat.MessageIdSpace.toLocal(m.messageId, idOffset) ?: "",
                            parentId = com.mcp.chat.MessageIdSpace.toLocal(m.parentId, idOffset) ?: ""
                        )
                    } else {
                        val responseText = m.fragments.firstOrNull { it.first == "RESPONSE" }?.second ?: ""
                        // 尝试从 RESPONSE 中提取工具调用卡片
                        val toolCall = tryExtractToolCall(responseText)
                        ChatMessage(
                            isUser = false,
                            content = responseText,
                            thinking = m.fragments.firstOrNull { it.first == "THINK" }?.second ?: "",
                            toolCall = toolCall,
                            id = com.mcp.chat.MessageIdSpace.toLocal(m.messageId, idOffset) ?: "",
                            parentId = com.mcp.chat.MessageIdSpace.toLocal(m.parentId, idOffset) ?: ""
                        )
                    }
                }
                // 灌入 WebView 桥接的累积列表并落盘（供离线重载）
                chatBridge?.setHistory(session.id, list)
                // 标记此会话已加载过历史（已注入过系统提示词），防止二次注入。
                // ⚠️ 关键守卫：仅当远端确实有历史时才标记；新会话（list 空）绝不能标记。
                //   原因：ChatBridge.sendMessage 用 st.sessionHistoryLoaded != sid 判定
                //   "是否首发"，只有首发 + 非 OpenAI 分支才会把 DeepSeek 行式 system/
                //   tools 协议指南（含工具清单、function calling 语法）拼进 prompt。
                //   如果新会话被误标为 loaded，服务端会话第一条 prompt 就是纯用户文本，
                //   模型既不知自己是啥人、也看不见有哪些工具可用，表现为"什么工具都不发"。
                //   （与上方 OpenAI 分支 local.isNotEmpty() 的守卫保持一致。）
                if (list.isNotEmpty()) chatBridge?.markSessionHistoryLoaded(session.id)
                // PTC 子调用只存在于本地日志：与消息同源读一次，供历史回放画工具卡片。
                val histJson = messagesHistoryJsonPaginated(
                    list,
                    LocalStore.loadHistory(ctx, LocalStore.backendTag(auth.getBackend()), session.id).ptcCalls
                )
                runOnUi {
                    if (isAdded) {
                        // 在 onHistory 的同一时刻用最新内容构造 resume 参数，随历史一次性确定性下发
                        evalFor(session.id, "window.__currentSessionId = '${session.id}'; window.onHistory($histJson, ${activeStreamResumeJson(session.id)})")
                    }
                }
                chatBridge?.setParentFor(session.id, curId ?: session.currentMessageId)
                // 把服务端 current_message_id 作为前端锚点，使后续新消息的 id 与服务器连续。
                // 前端只认本地 id：压缩轮转后服务端 id 与本地 id 有偏移，必须换算。
                val localAnchor2 = chatBridge?.toLocalId(session.id, curId?.takeIf { it.isNotEmpty() } ?: session.currentMessageId)
                val a2 = if (localAnchor2 != null) "\"$localAnchor2\"" else "null"
                runOnUi {
                    evalFor(session.id, "window.onAnchor($a2)")
                    flushPendingPrompt(session.id)
                }
                LogStore.i("NET", "网页模式历史加载成功 ${hist.size} 条，锚点=$curId")
            } catch (e: Exception) {
                val msg = if (e is DeepSeekException) "HTTP ${e.httpCode}: ${e.message}" else (e.message ?: e.toString())
                LogStore.w("NET", "网页模式历史加载失败，回退本地缓存：$msg")
                // 离线回退：用本地持久化的消息通过 window.onHistory 注入 WebView
                val tag = LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE)
                val local = LocalStore.loadMessages(ctx, tag, session.id)
                if (local.isNotEmpty()) {
                    // 内容与磁盘同源，persist=false 跳过冗余全量回写
                    chatBridge?.setHistory(session.id, local, persist = false)
                    chatBridge?.markSessionHistoryLoaded(session.id)
                    runOnUi {
                        if (isAdded) {
                            val histJson = messagesHistoryJsonPaginated(
                                local,
                                LocalStore.loadHistory(ctx, tag, session.id).ptcCalls
                            )
                            evalFor(session.id, "window.__currentSessionId = '${session.id}'; window.onHistory($histJson, ${activeStreamResumeJson(session.id)})")
                        }
                    }
                }
                chatBridge?.setParentFor(session.id, session.currentMessageId)
                val localAnchor3 = chatBridge?.toLocalId(session.id, session.currentMessageId)
                val a3 = if (localAnchor3 != null) "\"$localAnchor3\"" else "null"
                runOnUi {
                    evalFor(session.id, "window.onAnchor($a3)")
                    flushPendingPrompt(session.id)
                }
            }
        }
    }

    /**
     * 剥离用户消息中注入的 system 提示词（{"role":"system","content":...} JSON）+ tools（OpenAI tools 数组）前缀。
     * 注入格式：{system_json}\n\n---\n\n{tools_json}\n\n---\n\n{user_text}
     * 若 system 提示词为空，则为：{tools_json}\n\n---\n\n{user_text}
     *
     * 健壮的实现：
     * 1. 找第一个分隔符 --- 后面的内容
     * 2. 如果后面还有 --- 分隔符，说明是完整注入（system + tools），继续找第二个
     * 3. 如果只有一个 --- 分隔符，说明只注入了 tools（system 为空）
     */
    private fun stripInjectionPrefix(text: String): String {
        val delim = "\n\n---\n\n"
        val firstDelimIndex = text.indexOf(delim)
        
        // 没有分隔符，说明没有注入前缀，直接返回
        if (firstDelimIndex < 0) return text
        
        // 找到第一个分隔符后的内容
        val afterFirst = firstDelimIndex + delim.length
        
        // 检查是否存在第二个分隔符（完整注入的标志）
        val secondDelimIndex = text.indexOf(delim, afterFirst)
        
        return if (secondDelimIndex < 0) {
            // 仅注入 tools.md（system_prompt 为空）：格式是 {tools}\n\n---\n\n{user_text}
            // 所以第一个 --- 之后就是用户文本
            text.substring(afterFirst)
        } else {
            // 完整注入（system_prompt + tools.md）：格式是 {system_prompt}\n\n---\n\n{tools}\n\n---\n\n{user_text}
            // 第二个 --- 之后才是用户文本
            text.substring(secondDelimIndex + delim.length)
        }
    }

    /**
     * 尝试从 AI 回复（RESPONSE 片段）中提取工具调用卡片信息，兼容两种形状：
     *  - function calling 的 tool 消息：{"role":"tool","tool_call_id":...,"content":...}
     *  - 旧 JSON-RPC 2.0 信封：{"jsonrpc":"2.0","id":...,"result":{...},"error":{...}}
     *
     * 注意：工具结果是以 prompt 形式回传的，正常情况下只会出现在 **USER** 侧
     * （见上方历史映射中的 ToolMessages.parseResults 分支），不会出现在 RESPONSE 里。
     * 此处仅作为兜底，兼容早期把结果写进 RESPONSE 的历史数据，别误以为这是主路径。
     */
    private fun tryExtractToolCall(responseText: String): ToolCallData? {
        return try {
            // 用 McpJson（ignoreUnknownKeys + coerceInputValues + isLenient）宽松解析
            // 工具调用结果；相比 org.json 严格解析，对稍不规范的 JSON 更鲁棒。
            val obj = McpJson.parseToJsonElement(responseText.trim()).jsonObject
            val id = runCatching {
                (obj["id"] ?: obj["tool_call_id"])?.jsonPrimitive?.content
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null

            // function calling 形状：role 为 tool
            if (obj["role"]?.jsonPrimitive?.content == "tool") {
                return ToolCallData(
                    id = id,
                    name = "tool_call",  // 从历史回复中无法得知确切的工具名，此处为占位
                    arguments = "",      // 从历史回复中无法回溯确切参数
                    result = responseText
                )
            }

            // 检查是否是 JSON-RPC 工具调用响应（包含 result 或 error）
            if (!obj.containsKey("result") && !obj.containsKey("error")) return null

            ToolCallData(
                id = id,
                name = "tool_call",  // 从历史回复中无法得知确切的工具名，此处为占位
                arguments = "",      // 从历史回复中无法回溯确切参数
                result = responseText
            )
        } catch (e: Exception) {
            // 不是 JSON 格式，说明不是工具调用响应
            null
        }
    }

    /** 历史消息初始分页大小（与 ChatBridge.HISTORY_PAGE_SIZE 保持一致）。 */
    private val HISTORY_INITIAL_PAGE_SIZE: Int = 50

    /**
     * 构造 window.onHistory 用的分页 JSON：只包含「最新 [HISTORY_INITIAL_PAGE_SIZE] 条」，
     * 附 total/hasMore 供前端识别是否还有更早历史可加载（前端向上滚动再拉取）。
     *
     * 与 [messagesToHistoryJson] 的 messages 结构完全一致，仅多 3 个元数据字段。
     */
    private fun messagesHistoryJsonPaginated(
        list: List<ChatMessage>,
        // 顶层键是 **seq**（与事件日志的游标一一对应），值是 seq → 明细 的映射；
        // ChatMessage 没有 seq 字段，只能由本函数沿切片往回推算（见下方 baseSeq）。
        ptcCallsBySeq: Map<String, List<com.mcp.data.persistence.PtcToolPayload>> = emptyMap()
    ): String {
        val total = list.size
        val limit = HISTORY_INITIAL_PAGE_SIZE
        val slice = if (total <= limit) list else list.subList(total - limit, total)
        // 分页切片的起始 seq：日志按 append-only 追加，seq 从 1 连续分配，故第 i 条（0-based）事件的 seq = baseSeq + i。
        // 少了这条换算，spill 掉 id 的老消息（只能靠 seq 找 PTC 明细）在分页里永远配不上自己的子调用。
        val baseSeq = (total - slice.size).toLong() + 1L
        val arr = org.json.JSONArray()
        for ((i, m) in slice.withIndex()) {
            arr.put(org.json.JSONObject().apply {
                put("isUser", m.isUser)
                put("content", m.content)
                put("thinking", m.thinking)
                // 本地日志统一存**本地 id**（写入时已按当时偏移换算），原样交给前端
                put("id", m.id)
                put("parentId", m.parentId)
                // 来源：空串 = 用户亲手打的。前端据此决定画成用户气泡还是折叠卡
                // （后台回执 / 运行时上下文 / 压缩检查点都是机器写的，不得冒充用户发言）。
                // 与 messagesToHistoryJson 必须一致 —— 这条链路漏了它，分页加载出来的历史
                // 会把所有机器消息都画成用户气泡。
                put("source", m.source)
                m.toolCall?.let { tc ->
                    put("toolCall", org.json.JSONObject().apply {
                        put("id", tc.id)
                        put("name", tc.name)
                        put("arguments", tc.arguments)
                        put("result", tc.result)
                    })
                }
                // PTC 子调用：宿主通常是 run_code 卡片（一次程序运行 = 卡片里那次调用），
                // 也可能是普通助手消息（v1 折叠兜底），两者都要带上。
                // 兜底：工具结果被外置（spill）过的消息体积小、id 保留，按 id 就能命中；
                // 只有 id 被清空的老日志才需要退回 seq 锚定（键前缀 m: / s:，见 PersistenceCoordinator）。
                // ⚠️ id 有值就**只**查 m: 键 —— 查不到就是「这条没有 ptcCalls」。
                // 旧写法用 `?:` 兜底：m: 键取不到（null）也走 seq 兜底，而 baseSeq 是
                // 「按位置推算的 seq」（假设 seq 从 1 连续），实测 seq 从 0 开始且有空洞 →
                // 推算错位 → 正文消息（无 toolCall）拿到别人（run_code 卡片）的 ptcCalls →
                // 前端走 renderHistoryPtcCalls → 正文后面多出一张「程序内调用」独立卡片。
                // 真机：02:47 截图「要我直接安装吗?」后面挂 gradle_build；
                // 复现：seq 1854（id 1851）被错挂 s:1851 的 list_agents。
                // seq 兜底只留给 id 为空的老日志（当前 noid=0，用不上）。
                val ptc = if (m.id.isNotEmpty()) {
                    ptcCallsBySeq[com.mcp.data.persistence.ptcMsgKey(m.id)]
                } else {
                    ptcCallsBySeq[com.mcp.data.persistence.ptcSeqKey(baseSeq + i)]
                }
                if (!ptc.isNullOrEmpty()) {
                    put("ptcCalls", org.json.JSONArray().apply {
                        ptc.forEach { c ->
                            put(org.json.JSONObject().apply {
                                put("name", c.name)
                                put("description", c.description)
                                put("arguments", c.arguments)
                                put("result", c.result)
                                put("error", c.error ?: org.json.JSONObject.NULL)
                                put("durationMs", c.durationMs)
                                put("depth", c.depth)
                            })
                        }
                    })
                }
            })
        }
        return org.json.JSONObject()
            .put("messages", arr)
            .put("total", total)
            .put("offset", 0)
            .put("limit", limit)
            .put("hasMore", total > limit)
            .toString()
    }

    /** 把 ChatMessage 列表序列化为 window.onHistory 所需的 JSON 字符串。 */
    private fun messagesToHistoryJson(list: List<ChatMessage>): String {
        val arr = org.json.JSONArray()
        for (m in list) {
            arr.put(org.json.JSONObject().apply {
                put("isUser", m.isUser)
                put("content", m.content)
                put("thinking", m.thinking)
                put("id", m.id)
                put("parentId", m.parentId)
                put("source", m.source)   // 空串 = 用户亲手打的；后台回执据此渲染成折叠卡
                m.toolCall?.let { tc ->
                    put("toolCall", org.json.JSONObject().apply {
                        put("id", tc.id)
                        put("name", tc.name)
                        put("arguments", tc.arguments)
                        put("result", tc.result)
                    })
                }
            })
        }
        return org.json.JSONObject().put("messages", arr).toString()
    }

    /**
     * 打开会话窗口。打开过的会话 WebView 常驻池中：命中直接换入前台（零重建），
     * 未命中才新建页面冷加载（历史优先取 ChatBridge 内存缓存，其次磁盘日志）。
     * @param isNew true=刚新建的会话（首条 parent=null）；false=从列表点开的已有会话，
     *              需先拉 history_messages 取 current_message_id 作为续聊锚点并还原历史气泡。
     */

    /**
     * 打开一个子 Agent（对齐 deepseek-harness 的 childId 语义）。
     *
     * harness 的做法：本地 spawn/fork 子级**保留持久会话**，其 childId 就是子会话身份；
     * 外部后端（ACP / Codex / Claude Code）执行一次、没有本地子会话——对应我们的 one-shot。
     * 父子关系只体现在「谁在列表里挂着谁」，**不体现在共享窗口**。
     *
     * 所以这里没有「视角」这层自造机制：
     * - 可继续（CONTINUABLE）：按它自己的 subSessionId 走 [openWindow]，与点普通会话同一条路；
     * - 一次性（ONE_SHOT，如 OpenAI 后端）：没有子会话可开，如实告知而不是假装能进。
     *
     * @param node 子 Agent 展示节点（parentSessionId 只用于列表归属与文案）。
     */
    /**
     * 子 Agent 长按菜单：重命名 / 删除。
     *
     * 为什么主会话有、子 Agent 却没有：子 Agent 现在平铺在列表里、同样占一行，
     * 用户对它的诉求跟对主会话一样——「这名字没信息量我要改」「这条记录不要了」。
     * 缺失不是设计，是当时只做了只读展示、没跟上管理能力。
     *
     * 与主会话的差异：**不做 AI 命名**（用户明确不需要）。标题来源只有两种——
     * 模型委派时自取的 label，或用户手动改的；后者会标记 [ChildLabelSource.USER]，
     * 永远不被自动改名覆盖。
     */
    internal fun showChildActions(node: com.mcp.agent.AgentNode) {
        val ctx = context ?: return
        // 新接缝的子会话（childId 非空）：旧目录里根本没有这一条，
        // 早前直接去查目录就得到「记录不存在」——记录明明在 files/subagent 里。
        // 这里按新接缝的口径给菜单：**没有重命名**（label 来自委派时的描述符，
        // 日志是 append-only，改它等于伪造它当初是怎么被派出去的）。
        if (node.childId.isNotBlank()) {
            MaterialDialogs.choose(
                context = ctx,
                title = node.title.ifBlank { "子 Agent" },
                items = listOf("打开会话", if (node.active) "停止" else "唤醒", "查看原始日志", "删除这条子会话"),
                destructiveIndexes = setOf(3),
            ) { which ->
                when (which) {
                    0 -> openChildAgent(node)
                    1 -> childControl(node)
                    2 -> showChildRawLog(node)
                    3 -> confirmDeleteSeamChild(node)
                }
            }
            return
        }
        val descriptor = com.mcp.agent.AgentChildCatalog.get(node.taskId)
        if (descriptor == null) {
            Toast.makeText(ctx, "该子 Agent 记录已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val running = node.active
        MaterialDialogs.choose(
            context = ctx,
            title = node.title.ifBlank { "子 Agent #${node.taskId}" },
            items = listOf("重命名", "删除"),
            destructiveIndexes = setOf(1),
        ) { which ->
            when (which) {
                0 -> showChildRenameDialog(descriptor)
                1 -> confirmDeleteChild(descriptor, running)
            }
        }
    }

    /** 新接缝子会话的停止/唤醒。 */
    private fun childControl(node: com.mcp.agent.AgentNode) {
        val ctx = context ?: return
        val runtime = com.mcp.composition.SubagentRegistry.runtimeOrNull()
        if (runtime == null) {
            Toast.makeText(ctx, "子 Agent 运行时未就绪", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            runCatching {
                if (node.active) {
                    runtime.interrupt(
                        node.childId,
                        com.mcp.core.subagent.SubagentInterruptAuthority.User(node.parentSessionId),
                    )
                } else {
                    runtime.sendMessage(node.parentSessionId, node.childId, "请继续上一个任务并给出结论。")
                }
            }.onFailure {
                LogStore.w("AGENT", "子 Agent " + node.childId + " 操作失败: " + it.message)
            }
            scheduleAgentNodeRefresh()
        }
    }

    /** 新接缝子会话的原始事件（不给它另造一套解析：直接看日志行）。 */
    private fun showChildRawLog(node: com.mcp.agent.AgentNode) {
        val ctx = context ?: return
        val text = com.mcp.agent.subagent.ChildSessionIndex.rawEvents(node.childId)
            .joinToString("\n")
            .take(20000)
        runCatching {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                .setTitle(node.title.ifBlank { "子 Agent 原始日志" })
                .setMessage(if (text.isBlank()) "（这个子会话还没有任何事件）" else text)
                .setPositiveButton("关闭", null)
                .show()
        }.onFailure { Toast.makeText(ctx, "日志读取失败", Toast.LENGTH_SHORT).show() }
    }

    /**
     * 删除一个子会话（连同它的日志）。
     *
     * 正在跑的先停再删：直接删文件只会让它变成「查不到的孤儿」——
     * 运行时还持有它的句柄，还在往一个已经不存在的文件里追加。
     */
    private fun confirmDeleteSeamChild(node: com.mcp.agent.AgentNode) {
        val ctx = context ?: return
        val name = node.title.ifBlank { "该子会话" }
        val extra = if (node.active) "\n\n它正在运行，删除会先中止它。" else ""
        MaterialDialogs.confirmDestructive(
            context = ctx,
            title = "删除子会话",
            message = "确定删除「" + name + "」的完整记录？此操作不可恢复。" + extra,
            confirmText = "删除",
        ) {
            lifecycleScope.launch {
                // 顺序是契约：**先让它彻底出册，再删文件**。
                // 反过来会留下一个还在往已删文件里追加句柄的孤儿，而列表行
                // 会从在册表里再冒出来——用户看到的就是「删不掉」。
                val forgot = runCatching {
                    com.mcp.composition.SubagentRegistry.runtimeOrNull()?.forget(node.childId) ?: false
                }.onFailure {
                    LogStore.w("AGENT", "释放子 Agent " + node.childId + " 失败: " + it.message)
                }.getOrDefault(false)
                val removed = runCatching {
                    com.mcp.agent.subagent.ChildSessionIndex.delete(node.childId)
                }.onFailure {
                    LogStore.w("AGENT", "删除子会话文件失败: " + it.message)
                }.isSuccess
                scheduleAgentNodeRefresh()
                // 成功**不弹提示**：那几行子会话从列表里消失本身就是回执，再弹一个系统 Toast
                // 只是把同一件事说两遍。失败才要说——静默失败会让「没删掉」变成无头案（§1.4/§1.5）。
                if (!removed) {
                    Toast.makeText(ctx, "删除失败：日志文件未删掉", Toast.LENGTH_SHORT).show()
                } else {
                    LogStore.i(
                        "AGENT",
                        "已删除子会话 " + node.childId + "（" + name + "）文件已删=" + removed +
                            " 运行中已出册=" + forgot
                    )
                }
            }
        }
    }

    /** 子 Agent 改名。 */
    private fun showChildRenameDialog(descriptor: com.mcp.agent.ChildDescriptor) {
        val ctx = requireContext()
        MaterialDialogs.prompt(
            context = ctx,
            title = "重命名子 Agent",
            hint = "给它一个能认出来的名字",
            value = descriptor.label,
            confirmText = "保存",
        ) { title ->
            if (!com.mcp.agent.AgentChildCatalog.rename(descriptor.taskId, title)) {
                Toast.makeText(ctx, "名字不能为空", Toast.LENGTH_SHORT).show()
                return@prompt
            }
            // 列表缓存里还是旧标题，强制重算，否则要等下一轮轮询才刷新。
            scheduleAgentNodeRefresh()
        }
    }

    /**
     * 子 Agent 删除确认。
     *
     * 正在跑的子 Agent 不让静默删——它还占着并发槽位、还在往目录写结果，
     * 直接删目录项只会让它变成「查不到的孤儿」。所以先取消再删。
     */
    private fun confirmDeleteChild(
        descriptor: com.mcp.agent.ChildDescriptor,
        running: Boolean,
    ) {
        val ctx = requireContext()
        val name = descriptor.label
        val extra = if (running) "\n\n它正在运行，删除会先中止它。" else ""
        MaterialDialogs.confirmDestructive(
            context = ctx,
            title = "删除子 Agent",
            message = "确定删除「$name」？此操作不可恢复。$extra",
            confirmText = "删除",
        ) {
            if (running) {
                // 走编排器的取消入口：它会停协程并走正常的结算路径，
                // 而不是 kill 进程那种粗暴方式。
                runCatching {
                    com.mcp.composition.ToolRuntimeHolder.get(ctx, auth)
                        .agentOrchestrator
                        .cancelTask(descriptor.taskId)
                }.onFailure {
                    com.mcp.LogStore.w("AGENT", "取消子 Agent #${descriptor.taskId} 失败（仍继续删除）: ${it.message}")
                }
            }
            if (!com.mcp.agent.AgentChildCatalog.remove(descriptor.taskId)) {
                Toast.makeText(ctx, "删除失败：记录已不存在", Toast.LENGTH_SHORT).show()
                return@confirmDestructive
            }
            scheduleAgentNodeRefresh()
            Toast.makeText(ctx, "已删除「$name」", Toast.LENGTH_SHORT).show()
        }
    }
    private fun openChildAgent(node: com.mcp.agent.AgentNode) {
        // 新接缝的子会话（childId 非空）：开**子 Agent 对话页**——
        // 能对话（追加一轮）、能暂停（停止）、能查看（原始事件），
        // 与主会话是同一种「拿它当一个会话看待」的体验。
        if (node.childId.isNotBlank()) {
            // 子 Agent 就是**一个会话**：同一套页面、同一座桥、同一套历史加载与删除流程，
            // 差别只在「消息存哪儿」——由 SessionSource 接上（AGENTS.md §1.3 注入反转）。
            // 此前为它另做了一套页面 + 三十几个桥桩，那就是第二条链路，
            // 字段名对不上会弹「尚未登录」，删除还得再写一遍。
            chatBridge?.bindSessionSource(node.childId, SubagentSessionSource(node.childId, node.parentSessionId))
            val childSession = ChatSession(
                id = node.childId,
                title = node.title.ifBlank { node.childId.take(8) },
                updatedAt = System.currentTimeMillis() / 1000.0,
                // 子 Agent 会话继承父窗口模型：它跑的是父窗口的活，不该拿全局默认。
                model = parentModelOf(node.parentSessionId),
                modelProfileId = parentProfileIdOf(node.parentSessionId),
                contextWindow = auth.getOpenAIContextWindow(),
                maxInput = auth.getOpenAIMaxInput(),
                presetId = PresetRuntime.userPreferredId(requireContext()),
            )
            // 必须先切到会话页再开窗口：switchToTab 用的是 show/hide、视图不重建，
            // 而本Fragment 在别的标签页是隐藏状态 —— 不切页的话窗口确实开了、
            // WebView 也加载了，用户却什么都看不到，表现为「点了没反应」。
            // 下方旧分支（continuable catalog 那条）同样有这个调用，两路必须同口径。
            (activity as? MainActivity)?.switchToTab(0)
            openWindow(childSession, isNew = false)
            // 打开一个**仍在跑**的子会话时启动日志跟随：历史是打开那一瞬的快照，
            // 之后写进 jsonl 的内容没人读，界面就停在快照上（真机现象：明明还在生成，
            // 只看得到历史内容）。跟随只在前台期间读日志 —— 离开时的 WebView 销毁照旧
            // 由 teardownIfLeavingSubAgent 负责，两者互不冲突。
            chatBridge?.followRunningSource(node.childId)
            return
        }
        val descriptor = com.mcp.agent.AgentChildCatalog.get(node.taskId)
        if (descriptor == null) {
            com.mcp.LogStore.w("AGENT", "子 Agent #${node.taskId} 不在目录里（可能已被淘汰）")
            context?.let { Toast.makeText(it, "该子 Agent 记录已不存在", Toast.LENGTH_SHORT).show() }
            return
        }
        // 一次性子级：harness 同款限制——「外部子级执行一次，没有本地子Session，也不接受后续输入」，
        // 但「释放后仍可发现」。这里保持一致：可发现，但点进去只能看它留下的产出。
        if (!descriptor.continuable) {
            val why = if (descriptor.mode == com.mcp.agent.ChildMode.UNKNOWN) {
                "该子会话已失效（来自上一次进程），无法打开"
            } else {
                "该子 Agent 是一次性执行，没有独立会话（当前后端无会话态）"
            }
            showChildResultOnly(descriptor, node)
            com.mcp.LogStore.i("AGENT", "子 Agent #${node.taskId} 不可继续：$why")
            return
        }
        val subSid = descriptor.subSessionId
        if (subSid.isNullOrBlank()) {
            context?.let { Toast.makeText(it, "该子 Agent 没有可复用的会话", Toast.LENGTH_SHORT).show() }
            return
        }
        // 子 Agent 就是独立会话：用它自己的 sid 打开，与普通会话完全同路。
        // 不塞进 sessions 列表（那是用户的会话列表），只借 openWindow 的窗口/历史机制。
        val childSession = ChatSession(
            id = subSid,
            title = descriptor.taskText.lineSequence().firstOrNull { it.isNotBlank() }?.take(60)
                ?: descriptor.label,
            updatedAt = System.currentTimeMillis() / 1000.0,
            // 子 Agent 会话继承父窗口模型（同 followMainThinking 的口径）。
            model = parentModelOf(descriptor.parentSessionId),
            modelProfileId = parentProfileIdOf(descriptor.parentSessionId),
            contextWindow = auth.getOpenAIContextWindow(),
            maxInput = auth.getOpenAIMaxInput(),
            presetId = PresetRuntime.userPreferredId(requireContext()),
        )
        // 必须先切到会话页再开窗口：switchToTab 用的是 show/hide、视图不重建，
        // 而本 Fragment 在别的标签页是隐藏状态 —— 不切页的话窗口确实开了、WebView 也加载了，
        // 用户却什么都看不到，表现为「点了没反应」。抽屉里点**主会话**条目一直带着
        // switchToTab(0)（见 MainActivity 的 drawerSessionAdapter.onClick），子 Agent 这条路漏了。
        (activity as? MainActivity)?.switchToTab(0)
        openWindow(childSession, isNew = false)
    }

    private fun showChildResultOnly(
        descriptor: com.mcp.agent.ChildDescriptor,
        node: com.mcp.agent.AgentNode,
    ) {
        val ctx = context ?: return
        val task = descriptor.taskText.trim()
        val result = descriptor.fullResult.trim()
        val body = buildString {
            append("【任务】\n").append(task.take(400))
            append("\n\n【结果】\n")
            append(if (result.isEmpty()) "（没有留下结果）" else result.take(1500))
            if (result.length > 1500) append("\n…[已截断]")
        }
        val title = if (descriptor.mode == com.mcp.agent.ChildMode.UNKNOWN) {
            "${node.title}（会话已失效）"
        } else {
            "${node.title}（一次性执行）"
        }
        runCatching {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton("知道了", null)
                .show()
        }.onFailure { com.mcp.LogStore.w("AGENT", "展示子 Agent 产出失败（已忽略）: ${it.message}") }
    }

    /**
     * 解析并固化本窗口的模型档案，返回 (model, profileId)。
     *
     * 设置页「当前」只是新建窗口的默认值；已有窗口按 `modelProfileId` 定位，
     * 找不到再按模型名，最后才回落全局。旧会话首次打开时把结果写回 ChatSession 落盘，
     * 此后不再跟随全局默认。
     */
    private fun pinWindowModel(session: ChatSession): Pair<String, String> {
        val profiles = auth.getOpenAIProfiles()
        val prof = profiles.firstOrNull { it.id == session.modelProfileId }
            ?: profiles.firstOrNull { it.model == session.model }
            ?: profiles.firstOrNull { it.id == auth.getActiveOpenAIProfileId() }
        val model = prof?.model?.takeIf { it.isNotBlank() }
            ?: session.model.takeIf { it.isNotBlank() } ?: auth.getOpenAIModel()
        val profileId = prof?.id.orEmpty()
        if (session.model.isBlank() || session.modelProfileId.isBlank()) {
            val updated = session.copy(model = model, modelProfileId = profileId)
            val idx = sessions.indexOfFirst { it.id == session.id }
            if (idx >= 0) sessions[idx] = updated
            upsertSessionOnDisk(requireContext(), LocalStore.backendTag(auth.getBackend()), updated)
        }
        return model to profileId
    }

    private fun openWindow(session: ChatSession, isNew: Boolean = false) {
        // ⚠️ 重复点同一会话 = 无操作。
        //
        // 不加这道守卫的话，每次点会话都会把整条 openWindow 流水再跑一遍：
        //   applySessionPreset / restoreTokenFlow（读盘+推流水）/ pushBusyState / …
        // 而 currentSessionId 的 setter 每次都会换 pageToken → 前端判「token 变了」→
        // reloadHistoryForPage → loadHistoryIntoWeb 把 806 条历史整段重灌（真机日志
        // 17:39:16/17/18 连刷三次「OpenAI 历史注入 806 条」）。
        //
        // 判据用「同一会话 + 窗口已显示」：isNew 的新会话 id 不同不会命中；
        // 主题重建后 currentSessionId 为 null 也不会命中。
        if (!isNew && currentSessionId == session.id && this::windowLayout.isInitialized &&
            windowLayout.visibility == View.VISIBLE) return
        // 离开上一个会话：若它是子 Agent 会话，就地销毁它的 WebView（主 Agent 会话不动）。
        teardownIfLeavingSubAgent(currentSessionId, session.id)
        currentSessionId = session.id
        chatBridge?.currentSessionId = session.id
        // 切到新会话：若之前是「别的会话在等回答」，那条抖动提示对该用户已无意义
        // （真轮到这条会话提问时，弹窗会直接出现在眼前）。重新推导一次即可收敛。
        refreshNavAttention()
        // 会话窗口/阈值跟随当前 active profile（实际请求也用它，见 LLMConfig model = auth.getOpenAIModel()），
        // 不再保留会话创建时的快照——避免切换档案/模型后，看板与压缩阈值仍按旧模型旧窗口显示/计算。
        // 看板/压缩阈值按**本窗口**模型算：窗口可能选了与全局默认不同的模型，
        // 用全局值会让阈值与真实请求模型对不上。
        chatBridge?.setSessionProfile(
            session.id,
            chatBridge?.sessionModelOf(session.id)?.takeIf { it.isNotBlank() } ?: auth.getOpenAIModel(),
            auth.getOpenAIContextWindow(),
            auth.getOpenAIMaxInput()
        )
        // 同步会话级预设：会话 A 的极简/PTC 模式不会泄漏到会话 B。
        // applySessionPreset 幂等——目标 id 与当前一致时短路，不做工具箱重扫。
        chatBridge?.applySessionPreset(session.id, session.presetId)
        // 窗口级推理 / 搜索 / 模型：从 ChatSession 回填到 SessionState。
        // 设置页「当前」只是新建窗口的默认值；已有窗口按档案 id 固化，不跟随全局。
        val pinned = pinWindowModel(session)
        chatBridge?.applySessionOptions(
            session.id, session.thinkingEnabled, session.searchEnabled, pinned.first, pinned.second,
            session.teamMode,
        )
        // 排队 / 插话队列：从落盘恢复（进程重启后仍在，对齐 dsh durable inbox）。
        chatBridge?.applySessionInbox(session.id, session.inboxNextTurn, session.inboxNextStep)
        // 当前选中的分支叶子：从落盘恢复。不恢复的话重启后只能退回「末尾那条所在的支」，
        // 用户上次切回的旧分支选择就白费了（旧分支本身还在磁盘上，但选不回去）。
        chatBridge?.applySessionActiveLeaf(session.id, session.activeLeafId)

        // 隐藏期间有流更新/完成的会话，页面已错过事件：先拆掉旧页，落到下方冷加载分支
        // 确定性重建（历史优先取 ChatBridge 内存缓存 + resume 快照，无磁盘重读）。
        if (webViewPool.containsKey(session.id) && staleSids.remove(session.id)) {
            teardownWebView(session.id)
        }
        val pooled = webViewPool[session.id]
        if (pooled != null) {
            // 池命中：JS 上下文、DOM 会话树与流式状态（currentAi/busy）都仍在，直接换入前台。
            // 不能整页重载或重复 onHistory：会在非空 DOM 上重复追加气泡，并把 busy 复位为
            // 「发送」，后台仍在跑的 SSE 因 currentAi 错位而不再显示（「流式没有恢复和继续生成」）。
            attachWebView(session.id)
            // 池命中：页面不会重新走 pull-on-ready，必须主动推一次窗口选项，
            // 否则池化复用的页面会残留上一个窗口的推理开关 / 模型下拉选中项。
            // 放在 rescueBlankPage 之前：重灌历史会重建 DOM，先推状态再重灌，
            // 页面重建后 applySessionOptions 的结果不会被历史重放覆盖。
            chatBridge?.pushSessionOptions(session.id)
            // 池命中 ≠ DOM 还在。WebView 可能已被系统回收渲染进程后自行重载成空白页，
            // 此时 attachWebView 只是把一张空页面换到前台，表现为「切换会话停在欢迎页」。
            // rescueBlankPage 原本只挂在 onPageFinished 的「非 openWindow 加载」分支上，
            // 切换会话的池命中路径完全走不到 —— 两条导航（抽屉汉堡 / 底栏标签）都经这里，
            // 所以两种方式都会复现。DOM 为空则确定性重灌历史（幂等：非空时不动）。
            if (!isNew) rescueBlankPage(pooled, session.id, session)
            // 池命中也必须把「本页面属于哪个会话」重新写一遍：页面被复用后
            // window.__currentSessionId 可能仍是它上一次被注入的那个会话，而会话 token 换了之后
            // 前端会判定「我不是当前会话」并拒绝发送。不重写，用户在这个窗口里发消息/发图会被
            // 记到别的会话上（附件与气泡一起走丢）。
            injectPageSession(pooled, session.id)
            // 页面已就绪：若此前有排队中的提示词（页面加载期间切走又切回），此时补发
            flushPendingPrompt(session.id)
            // 恢复该会话的请求流水（从本地文件）：须在 attachWebView 之后调用，
            // 此时 frontWebView 已指向本会话，避免把 A 的流水打到当时仍是前台的 B 看板。
            // 不按 isNew 过滤：新会话同样可能有流水（重开已有会话被判定为 new / 上次没跑完等）。
            // 恢复本身按 sid 定向投递，多调一次无副作用。
            chatBridge?.restoreTokenFlow(session.id)
            // 忙碌态也必须主动推：池命中不重载页面，前端顶层的 pull-on-ready
            // （syncBusyFromNative）不会再执行 —— 不推，切回来就是「发送」。
            chatBridge?.pushBusyState(session.id)
        } else {
            evictPoolIfNeeded(keepSid = session.id)
            val wv = createChatWebView()
            wv.tag = session.id
            webViewPool[session.id] = wv
            pendingLoads[session.id] = session to isNew
            attachWebView(session.id)
            wv.loadUrl("file:///android_asset/chat.html")
            // 冷加载：页面尚未就绪，流水恢复推迟到 onPageFinished（页面就绪后）统一处理。
        }

        val titleView = windowLayout.findViewById<TextView>(R.id.tvWindowTitle)
        titleView.text = if (session.title.isNotEmpty()) session.title else getString(R.string.session_window_title_default)
        showWindow()
    }

    /**
     * 由外部（如 TodoFragment 推进模式）调用：打开或复用当前会话并发送消息。
     */
    fun sendPrompt(prompt: String) {
        if (currentSessionId == null) {
            // 无活跃会话，新建一个
            if (auth.getBackend() != BackendType.DEEPSEEK_REVERSE) {
                // 非 DeepSeek 后端：本地生成会话 id（前缀与命名空间都跟随当前后端），不调远端 createSession。
                val tag = LocalStore.backendTag(auth.getBackend())
                val id = "$tag-${java.util.UUID.randomUUID()}"
                val session = ChatSession(id, "", false, 0.0, model = auth.getOpenAIModel(), modelProfileId = auth.getActiveOpenAIProfileId().orEmpty(), contextWindow = auth.getOpenAIContextWindow(), maxInput = auth.getOpenAIMaxInput(), presetId = PresetRuntime.userPreferredId(requireContext()))
                sessions.add(session)
                LocalStore.saveSessions(requireContext(), tag, sessions)
                openWindow(session, isNew = true)
                pendingPrompt = prompt
                pendingPromptSessionId = session.id
            } else {
                val token = auth.getToken() ?: return
                thread {
                    try {
                        val sessionId = DeepSeekApi.createSession(token)
                        runOnUi {
                            openWindow(ChatSession(sessionId, "", false, 0.0, presetId = PresetRuntime.userPreferredId(requireContext())), isNew = true)
                            pendingPrompt = prompt
                            pendingPromptSessionId = sessionId
                        }
                    } catch (e: Exception) {
                        // 空 catch 的后果是「点了发送什么都没发生」：会话没建出来、气泡不出现、
                        // 提示词也不进待发队列，用户只能反复点，而 logcat 里一片安静（违反 §1.4）。
                        // 这条路径只在「无活跃会话 + 服务端建会话」时走，失败基本都是网络/登录过期。
                        LogStore.e("NET", "创建服务端会话失败，本次发送已取消：" + (e.message ?: e::class.simpleName))
                        runOnUi {
                            Toast.makeText(
                                requireContext(),
                                "创建会话失败，请检查网络后重试",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            }
        } else if (webLoaded(currentSessionId)) {
            // 已有活跃会话且页面已就绪，直接发送（显式带会话 id，不依赖全局）
            chatBridge?.sendMessageFor(currentSessionId, prompt, false, false)
        } else {
            // 页面仍在加载：排队，待锚点就绪后 flush（替代固定 500ms 延迟）
            pendingPrompt = prompt
            pendingPromptSessionId = currentSessionId
        }
    }

    /**
     * 进入会话页：告诉保活服务「聊天页活着」。
     *
     * 起因是真机日志：切后台后系统 wm_destroy_activity reason=low-mem 把整页 Activity
     * 销毁，回来时 WebView 池已随之消失 —— 表现为「切一下后台就重载」。
     * 进程优先级抬到前台是唯一不依赖厂商白名单的防法（见 KeepAliveService）。
     */
    override fun onResume() {
        super.onResume()
        // 登记为「当前活跃的聊天页」：App.onTrimMemory 拿不到 Fragment 实例，
        // 只能靠这个进程级引用转发「压力下淘汰池项」。弱引用避免把已销毁的页留成泄漏。
        activeTabsRef = java.lang.ref.WeakReference(this)
        com.mcp.KeepAliveService.chatVisible = true
        runCatching {
            com.mcp.KeepAliveService.refresh(requireContext().applicationContext)
        }.onFailure { LogStore.w("KEEPALIVE", "聊天页保活刷新失败: " + it.message) }
    }

    override fun onPause() {
        super.onPause()
        com.mcp.KeepAliveService.chatVisible = false
        runCatching {
            com.mcp.KeepAliveService.refresh(requireContext().applicationContext)
        }.onFailure { LogStore.w("KEEPALIVE", "聊天页保活刷新失败: " + it.message) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // 解订阅：视图没了就不该再收登录失效通知（否则会对已销毁的 Fragment 弹 Toast）。
        AuthPrefs.setOnAuthExpired(null)
        android.util.Log.w("MCP_LIFE", "SessionFragment.onDestroyView pid=${android.os.Process.myPid()}", Throwable("MCP_LIFE"))
        // ⚠️ 这里**不销毁 WebView 池、也不销毁 ChatBridge**。
        //
        // 视图销毁（切底部页签 / 旋转 / 主题重建）只意味着「暂时不在屏幕上」：池里的会话页面
        // 连同它们的 DOM、输入框内容、正在生成的流都还在。原先在此处 teardown 整个池 + destroy
        // 桥，回来只能冷加载，多会话时表现为「来回切换后消息都不见了 / 白屏」。
        //
        // 只摘掉**会触碰视图**的钩子（否则视图没了还会被回调去 refreshSessionList / openWindow）：
        chatBridge?.frontWebView = null
        chatBridge?.onStreamActivityChange = null
        chatBridge?.onAwaitUserInputChange = null
        // 抖动必须在这里停：ValueAnimator 持有目标 Drawable，而目标由已销毁的视图树
        // 持有 —— 视图没了动画还在跑，既是泄漏也会对着一张不可见的图持续 invalidate。
        NavAttentionShake.setActive(false)
        NavAttentionShake.setTarget(null)
        chatBridge?.onSessionTitleChanged = null
        chatBridge?.onPickAttachmentsRequest = null
        chatBridge?.onForkedSession = null
        // onOffstageStreamEvent 仅往 fragment 级 staleSids 塞 id（不碰视图），必须保留：
        // 视图销毁期间错过的流事件要标记为脏，回本页重开该会话时才会确定性重建。
        webContainer.removeAllViews()
        activeWebView = null
    }

    override fun onDestroy() {
        super.onDestroy()
        android.util.Log.w("MCP_LIFE", "SessionFragment.onDestroy pid=${android.os.Process.myPid()} finishing=${activity?.isFinishing} removing=$isRemoving added=$isAdded", Throwable("MCP_LIFE"))
        // 真正结束（Activity 关闭 / Fragment 被移除）才释放池与桥，避免 WebView 泄漏。
        // 切页签/旋转只走 onDestroyView，不会到这里。
        // ⚠️ 「!isAdded」不能单独当释放条件。
        //
        // 系统在低内存时会把整页 Activity 销毁再重建（真机日志：
        // wm_destroy_activity reason=low-mem，紧跟 wm_on_create_called）。那一刻 Fragment
        // 通常已经 detach，isAdded 是 false —— 旧判据于是把整个 WebView 池连同桥一起销毁，
        // Activity 重建起来时池是空的，只能冷加载 chat.html，用户看到的就是「切一下后台就重载」。
        //
        // 重建是可预期的，判据里必须把这两种情况排掉：
        //  - isChangingConfigurations：配置变更（主题/字号）导致的 recreate；
        //  - activity 已被系统销毁但没 finishing（低内存回收的典型形态）：这种情况 Activity 还会回来。
        val finishing = activity?.isFinishing == true
        val rebuilding = activity?.isChangingConfigurations == true
        if (finishing && !rebuilding) {
            for (sid in webViewPool.keys.toList()) teardownWebView(sid)
            webViewPool.clear()
            chatBridge?.destroy()
            chatBridge = null
            LogStore.d("SESS", "释放会话 WebView 池与桥（finishing=" + finishing + " removing=" + isRemoving + "）")
        }
    }

    // ───────────────────────── 状态切换 ─────────────────────────

    /**
     * 是否可直接进入会话列表（而不是被迫停在登录卡）。
     *
     * OpenAI 兼容后端不需要 DeepSeek 账号——会话与历史都在本地（见 [loadSessions] 的
     * OPENAI 分支），凭据只有 Base URL / API Key。若仍按 token 判定，选了这个后端的用户
     * 会被挡在一张永远登不上的 DeepSeek 登录卡前，App 直接不可用。
     * DeepSeek 逆向后端仍然必须登录（服务端会话态依赖 token）。
     */
    private fun canEnterSessionList(): Boolean =
        auth.getBackend() != BackendType.DEEPSEEK_REVERSE || auth.isLoggedIn()

    private fun showLogin() {
        loginCard.visibility = View.VISIBLE
        listLayout.visibility = View.GONE
        windowLayout.visibility = View.GONE
    }

    /**
     * 按 id 打开会话窗口（抽屉里点历史会话用）。
     *
     * 找不到就退回列表页：抽屉的列表可能比主列表稍旧（比如刚删除），
     * 静默失败会让用户点了个寂寞。
     */
    /** 新建会话（抽屉里的 + 按钮调用）。 */
    fun newSessionFromDrawer() {
        if (isAdded) createNewSession()
    }

    /**
     * 导入会话（抽屉里的 + 按钮**长按**调用）。
     *
     * 与主列表 FAB 的长按同义：单击新建、长按导入，两个入口行为必须一致——
     * 抽屉模式下列表整体搬进抽屉、主界面直接进聊天窗口，主列表那个 FAB 用户根本看不到，
     * 抽屉里的 + 是唯一能碰到的入口。此前它只绑了单击，长按无反应。
     */
    fun importSessionFromDrawer() {
        if (isAdded) promptImportSession()
    }

    /**
     * 刷新会话列表（抽屉里的刷新按钮、以及抽屉划出时的自动刷新都走这里）。
     *
     * @param quiet 见 [loadSessions]：自动刷新传 true，避免弹窗/Toast 打断用户。
     */
    fun refreshSessionsFromDrawer(quiet: Boolean = false) {
        if (isAdded) loadSessions(quiet)
    }

    /**
     * 为**一个源会话**建一个临时回忆载体会话，返回会话 id。
     *
     * 为什么一源一载体：同一天 40 个会话串在**同一个**会话里，上下文会线性膨胀 ——
     * 每轮最多 3 万字素材，到第 10 个就是 30 万字，128K 窗口的模型从第 4~5 个起
     * 不停触发压缩（每次压缩再调一次模型），速度与成本双崩；「只处理这一个会话」
     * 的指令也会被淹没。独立载体让每轮上下文恒定在单会话大小，且失败只影响这一轮。
     *
     * 载体是**临时**的：跑完由 [deleteRecallSession] 删掉（见 RecallRun 的收尾逻辑）。
     * 标题带「（3/8）」只为过程日志可读，也方便出问题时在列表里辨认是哪一轮的残留。
     *
     * @param open true = 打开窗口让用户看过程（手动模式）；false = 只在后台建（自动模式）。
     */
    fun createRecallCarrier(dateLabel: String, index: Int, total: Int, open: Boolean): String? {
        if (!isAdded) return null
        val ctx = requireContext()
        val tag = LocalStore.backendTag(auth.getBackend())
        val title = com.mcp.memory.MemoryRecall.carrierTitle(dateLabel) +
            "（" + index + "/" + total + "）"
        val pid = com.mcp.memory.MemoryPrefs.recallProfileId(ctx)
        val prof = runCatching { auth.getOpenAIProfiles().firstOrNull { it.id == pid } }.getOrNull()
        val session = ChatSession(
            id = tag + "-" + java.util.UUID.randomUUID(),
            title = title,
            updatedAt = System.currentTimeMillis() / 1000.0,
            model = prof?.model ?: auth.getOpenAIModel(),
            modelProfileId = prof?.id ?: auth.getActiveOpenAIProfileId().orEmpty(),
            contextWindow = auth.getOpenAIContextWindow(),
            maxInput = auth.getOpenAIMaxInput(),
            presetId = PresetRuntime.userPreferredId(ctx),
        )
        // 必须走 updateSessions（锁内读改写），不能用 `saveSessions(disk + session)`：
        // disk 是旧快照，与用户此刻新建会话的写入交错时会把对方覆盖掉
        //（表现就是「刚新建的会话下次启动没了」）。
        upsertSessionOnDisk(ctx, tag, session)
        if (sessions.none { it.id == session.id }) sessions.add(session)
        primeRecallSession(session)
        if (open) openWindow(session, isNew = true)
        return session.id
    }

    /**
     * 把载体会话的模型 / 预设 / 窗口选项灌进 ChatBridge。
     *
     * 不打开窗口就不走 [openWindow] 那套初始化，这些必须自己做：少了 preset，工具集里
     * 可能根本没有 `mind_save`；少了 profile，请求会用全局模型 ——「回忆模型」就白选了。
     *
     * 注意模型只认 [ChatBridge.applySessionOptions] 里的 model/modelProfileId：
     * [ChatBridge.setSessionProfile] 现在只推 token 看板配置，窗口/阈值一律实时读 active profile，
     * 调它并不会把「回忆模型」钉到会话上。
     */
    private fun primeRecallSession(session: ChatSession) {
        val bridge = chatBridge ?: return
        val pinned = pinWindowModel(session)
        bridge.applySessionPreset(session.id, session.presetId)
        bridge.applySessionOptions(
            session.id, session.thinkingEnabled, session.searchEnabled, pinned.first, pinned.second,
            session.teamMode,
        )
    }

    /**
     * 静默删除回忆载体会话（跑完清理，不弹确认）。
     *
     * 收尾要跟主删除流程一致：不清 SessionState / WebView 池 / spill 目录，
     * 删掉的会话会在下一次自动续聊里「复活」成幽灵窗口。
     *
     * @param refresh 是否立刻刷新会话列表。回忆批处理一次会删很多个载体，
     *        每个都 loadSessions 会把主线程拖住；批量场景传 false，由调用方最后刷一次。
     */
    fun deleteRecallSession(sid: String, refresh: Boolean = true) {
        if (!isAdded || sid.isBlank()) return
        val ctx = requireContext()
        val tag = LocalStore.backendTag(auth.getBackend())
        LocalStore.deleteSession(ctx, tag, sid)
        chatBridge?.clearSessionOptionsForDelete(sid)
        sessions.removeAll { it.id == sid }
        notifySessionListMutation()
        com.mcp.compaction.ToolResultSpill.clearSession(ctx, sid)
        chatBridge?.forgetSession(sid)
        staleSids.remove(sid)
        if (webViewPool.containsKey(sid)) teardownWebView(sid)
        if (sid == currentSessionId) {
            currentSessionId = null
            chatBridge?.currentSessionId = null
            showList()
        }
        if (refresh) loadSessions()
    }

    /**
     * 往指定会话发一条消息（回忆批处理用）。会话正忙时返回 false，**不排队**：
     * 排队会让「一次只处理一个」的语义消失，也会让模型读到一个还在变的上下文。
     *
     * notifyUser=true 而不是 autoWake=true：这一轮的提问是用户按「立即回忆」发起的，
     * 必须照常写历史、落盘、补提问气泡。用 autoWake 会走「后台回执」那条口径——
     * 提问不落盘，手动模式下用户跳过来只看到模型对着空气回答，事后回看也没有每轮的输入。
     */
    fun sendToSession(sid: String, prompt: String): Boolean {
        if (!isAdded) return false
        val bridge = chatBridge ?: return false
        if (bridge.isSessionBusy(sid)) return false
        bridge.sendMessageFor(sid, prompt, false, false, autoWake = false, notifyUser = true)
        return true
    }

    /** 某会话是否在生成（回忆批处理判断「能不能动它」用）。 */
    fun isSessionBusy(sid: String): Boolean = chatBridge?.isSessionBusy(sid) == true

    /** 某会话是否正被打开（回忆跑完要不要当场删载体用）。 */
    fun isSessionOpen(sid: String): Boolean = currentSessionId == sid

    fun openSessionById(sessionId: String) {
        val s = sessions.firstOrNull { it.id == sessionId }
        if (s == null) {
            showList()
            return
        }
        openWindow(s, isNew = false)
    }

    /**
     * 进入会话页。
     *
     * 列表态已取消（会话列表整体搬进侧滑抽屉），所以这里不再显示 listLayout，
     * 而是直接保证「有一个打开着的会话窗口」：
     *   - 已有活跃会话（currentSessionId）→ 回到它
     *   - 没有 → 自动新建一个
     * 未登录时仍由调用方走 showLogin()（登录卡留在主界面，不进抽屉）。
     */
    private fun showList() {
        // 兜底：登录卡还开着就是「未登录」状态，此时进列表没有意义。
        //
        // 之前 drawerMode 分支不看登录态，登录成功后是 ok 的，但一旦有路径（切后端、
        // 登录态过期、冷启动时序）在未登录时调到 showList，它就会把 loginCard 藏掉、
        // 转而新建会话 → 屏幕上什么都不剩，抽屉里也全是空列表，用户既没登录入口也没导航。
        if (!canEnterSessionList()) {
            showLogin()
            return
        }
        if (drawerMode) {
            // 抽屉模式：列表在抽屉里，主界面直接进聊天窗口（无活跃会话则新建一个）
            loginCard.visibility = View.GONE
            listLayout.visibility = View.GONE
            if (currentSessionId != null) {
                // 已有活跃会话：立刻回窗口，不必等列表（列表照常在后台加载刷新抽屉）。
                loadSessions()
                showWindow()
                return
            }
            // 没有活跃会话 → 需要判断「是否该复用已有未命名会话」，而那个判断依赖 sessions。
            //
            // ⚠️ 不能紧跟在 loadSessions() 后面同步调 createNewSession()：loadSessions 是异步的
            //（thread + runOnUi 回填），此刻 sessions 还是空的，pickReusableUnnamedSession
            // 必然返回 null → 又新建一个未命名会话；随后磁盘上原有的那个被 mergeLoadedSessions
            // 合并进来，列表里就出现两个「(未命名会话)」，每次冷启动多一个。
            //
            // 现在改为：等列表落定（onReady，主线程）再决定「复用还是新建」。
            loadSessions(onReady = {
                if (!isAdded) return@loadSessions
                // 加载期间用户可能已经点开了某个会话，别把人家拽走。
                if (currentSessionId != null) {
                    showWindow()
                } else {
                    createNewSession()
                }
            })
            return
        }
        // 底栏模式：保留原来的「列表态」，否则用户在聊天窗口里没有返回路径
        loadSessions()
        loginCard.visibility = View.GONE
        windowLayout.visibility = View.GONE
        listLayout.visibility = View.VISIBLE
        // 返回列表 = 离开当前会话。子 Agent 会话的 WebView 在这里就地销毁，
        // 主 Agent 会话保留（它还可能在流式生成，拆了看板就没了）。
        teardownIfLeavingSubAgent(currentSessionId, null)
    }

    private fun showWindow() {
        loginCard.visibility = View.GONE
        listLayout.visibility = View.GONE
        windowLayout.visibility = View.VISIBLE
    }

    /** 安全切回主线程（fragment 已 detach 时自动忽略）。 */
    private fun runOnUi(block: () -> Unit) {
        val act = activity ?: return
        act.runOnUiThread {
            if (!isAdded) return@runOnUiThread
            block()
        }
    }

    /**
     * 刷新会话列表（流开始/结束、ask_user 等待态变化时调用，让「生成中」动画同步）。
     *
     * 同时通知抽屉：抽屉里的会话列表是**另一个适配器实例**（同一份 sessions，见
     * buildSessionAdapter），只刷主列表的话抽屉里的动画/颜色会停在旧状态。
     */
    private fun refreshSessionList(sid: String? = null, force: Boolean = false) {
        if (!isAdded || !::adapter.isInitialized) return
        // 增量刷新：只重绑「生成中状态/颜色可能变了」的会话行，不整表 notifyDataSetChanged。
        //
        // 整表刷会重绑所有条目 → 条目脱离再挂载（onViewRecycled → ivLoading.stop()）→
        // 下次 bind 再 start() → 8 圆点动画相位归零，观感就是「抽搐/重新播放」。
        // 而本方法被流活动回调（含跨端 SSE 每帧）频繁调用，整表刷的代价被放大。
        //
        // 这里只按 sid 定位会话行（子 Agent 行不受影响，它们的刷新走 applyAgentNodes），
        // 用 notifyItemChanged 精确重绑。
        val rows = adapter.rowsSnapshot()
        // ⚠️ 行数变了不能走增量 notifyItemChanged：RecyclerView 的 mItemCount 还是旧值
        //   → 布局时 validateViewHolderForOffsetPosition 越界（真机 02:02 崩溃）。
        //   子 Agent 节点增删会让 rows() 的行数变（applyAgentNodes 那条路已单独守）；
        //   这里再守一次：refreshSessionList 可能在 applyAgentNodes 之前跑。
        if (adapter.lastNotifiedCount >= 0 && adapter.lastNotifiedCount != rows.size) {
            adapter.notifyDataSetChanged()
            adapter.markNotified(rows.size)
            return
        }
        var changed = false
        for (i in rows.indices) {
            val row = rows[i]
            if (row !is SessionAdapter.Row.SessionRow) continue
            val s = row.session
            if (sid != null && s.id != sid) continue
            val active = StreamTaskManager.hasActiveTask(s.id)
            val awaiting = active && ChatBridge.isAwaitingUserInput(s.id)
            // 守卫：动画状态没变就什么都不做。
            // 流式生成期间本方法会被反复调用（跨端 SSE 每帧、续聊每轮、各收尾路径），
            // 若每次都重绑会话行，等于每帧重绑整个可见列表（用户看到「LLM 一交互列表就刷」），
            // 而且重绑会让条目脱离再挂载 → ivLoading.stop() → 下次 bind start() → 动画归零。
            if (!force && adapter.loadingStateOf(s.id) == (active to awaiting)) continue
            adapter.setLoadingState(s.id, active, awaiting)
            adapter.notifyItemChanged(i)
            changed = true
        }
        if (changed) {
            adapter.markNotified(rows.size)
            onSessionCountChanged?.invoke(sessions.size)
        }
    }

    // ───────────────────────── 列表适配器 ─────────────────────────

    /**
     * 构造一个用**主列表同款**渲染的适配器，供侧滑抽屉使用。
     *
     * 为什么不在 MainActivity 另写一个：会话条目的渲染规则不少（模式标签、置顶点、
     * 网页会话的时间特判、生成中动画），两处各写一份必然漂移。这里直接复用同一个
     * [SessionAdapter] 与 item_session.xml，只是承载它的 RecyclerView 在抽屉里。
     */
    fun buildSessionAdapter(
        onClick: (ChatSession) -> Unit,
        onLongPress: (ChatSession) -> Unit,
        itemLayout: Int = R.layout.item_session,
        /**
         * true = 归档区（只列 archived 条目）。默认 false = 主列表 / 抽屉会话区，
         * **一律不显示归档**：封存的意义就是不占地方，只留一个入口。
         */
        archived: Boolean = false,
    ): RecyclerView.Adapter<*> =
        SessionAdapter(
            // ⚠️ 必须传**同一个列表对象**，不能传 filter 出来的副本：
            // 适配器的 items 是构造时的引用，applySessionList 之后改的是 sessions /
            // archivedSessions 本身；传副本等于把它钉死在装配那一刻 ——
            // 抽屉里永远只有打开抽屉时那一批会话（新建的、刚加载出来的都看不到）。
            // 过滤 archived 的工作已经由 applySessionList 分到两个列表里做掉了。
            items = if (archived) archivedSessions else sessions,
            onClick = onClick,
            onLongPress = onLongPress,
            itemLayout = itemLayout,
            agentNodes = agentNodesCache,
            // 归档区不画子 Agent 行：那条链路是活的（会轮询、会 notify），
            // 而归档会话不该再有任何"活"的表现。
            showAgentNodes = !archived,
        ).apply {
            // 子 Agent 行的点击 / 长按。
            //
            // 这两个是**构造之后**才设的 var（主列表在 onViewCreated 里赋过一次），
            // 所以每交出一个适配器都得再赋一次——漏了就是「抽屉里点子会话没反应、长按也没菜单」。
            // 放在这里而不是让调用方各自赋值：漏一处就是一个死按钮，没人会在运行时发现。
            // 点击要关抽屉：会话窗口会被整个盖住，表现为「点了没反应」。
            // 与主会话条目同口径（它的 onClick 里也自带 closeDrawer）。
            onChildClick = { node ->
                (activity as? MainActivity)?.closeNavDrawer()
                openChildAgent(node)
            }
            // 长按**不关**：弹的是对话框（独立窗口，本来就盖在抽屉之上），
            // 收了抽屉只会让用户没法接着长按下一个。主会话的长按同样不关，保持一致。
            onChildLongClick = { node -> showChildActions(node) }
        }

    /** 当前已加载的会话数（装配抽屉后用于立即同步空态）。 */
    fun sessionCount(): Int = sessions.size

    /** 归档会话数（抽屉归档区标题上的计数）。 */
    fun archivedCount(): Int = archivedSessions.size

    /**
     * 打开一条**归档**会话：只读查看旧对话。
     *
     * 与 [openSessionById] 的区别是**不接管**：
     *  - 不设为 currentSessionId，不发消息、不落任何新历史（归档就该是只读的）；
     *  - DeepSeek 归档条目按 `sid@<旧服务端id>` 取后端那段历史并渲染成只读气泡；
     *  - 本地归档条目（OpenAI 侧手动归档）直接读本地消息日志。
     *
     * 失败一律 Toast 说明，不静默空屏。
     */
    /** 归档会话的长按菜单：只留「从归档移除」（看得到、删得掉，但不能改写）。 */
    /**
     * 手动归档 / 取消归档一条会话（长按菜单里的「归档」）。
     *
     * 只改会话列表里的一个标记位：消息日志、续聊锚点、轮转状态一律不动。
     * 因此「取消归档」能让会话**原样**回到列表，历史一条不少。
     *
     * 归档条目不显示在主列表与抽屉会话区（见 applySessionList 的拆分），
     * 只能从抽屉底部的「归档会话」入口进去看——这正是「封存」的语义。
     *
     * DeepSeek 侧另有轮换时的自动归档（archiveServerSession），走同一条可见性规则；
     * 但**不**允许手动归档 DeepSeek 会话：它的历史在服务端会话树上，封存本地条目
     * 并不能省掉那边的上下文，反而会让人以为「压过了」。压缩才是那边的入口。
     */
    private fun toggleSessionArchived(session: ChatSession, tag: String) {
        if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE) {
            Toast.makeText(
                requireContext(),
                "DeepSeek 会话请用 /compress 压缩（会轮换服务端会话并把旧对话归档）",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val ctx = requireContext()
        val target = !session.archived
        runCatching {
            val list = LocalStore.loadSessions(ctx, tag)
            LocalStore.saveSessions(ctx, tag, list.map {
                if (it.id == session.id) it.copy(archived = target) else it
            })
        }.onFailure {
            Toast.makeText(ctx, "操作失败：${it.message?.take(80)}", Toast.LENGTH_SHORT).show()
            return
        }
        // 取消归档时顺手解绑只读来源：它之前可能被归档区打开过（挂着 ArchivedSessionSource），
        // 不解绑的话这条会话回到列表后仍然是「只读」—— 输入框封着，用户以为坏了。
        if (!target) chatBridge?.unbindSessionSource(session.id)
        // 归档 = 移出主列表；取消归档 = 放回列表。两者都靠重新加载让列表按新标记重排。
        Toast.makeText(ctx, if (target) "已归档，可在抽屉「归档会话」里查看" else "已取消归档，会话已回到列表", Toast.LENGTH_SHORT).show()
        loadSessions()
    }

    /**
     * 归档条目的长按菜单。
     *
     * 分两种归档，能做的操作不同：
     *  - **手动归档**的普通会话（`archived = true`，id 里没有 `@`）：可以「取消归档」——
     *    它本来就是一条完整的本地会话，翻回列表接着聊是合理的；
     *  - **轮换封存**的旧服务端会话（id 形如 `sid@<服务端id>`）：只能从入口移除，**不能**
     *    取消归档。那条历史属于已经换掉的服务端会话，翻回列表也没法续聊（新消息会写到
     *    新会话上），只会造成「这条怎么发不出消息」的困惑。
     */
    internal fun showArchivedActions(session: ChatSession) {
        val ctx = requireContext()
        val tag = LocalStore.backendTag(auth.getBackend())
        val isServerArchive = session.id.indexOf('@') > 0
        val items = if (isServerArchive) listOf("从归档移除") else listOf("取消归档", "从归档移除")
        MaterialDialogs.choose(
            context = ctx,
            title = session.title.ifBlank { "归档会话" },
            items = items,
            destructiveIndexes = setOf(items.lastIndex),
        ) { which ->
            if (!isServerArchive && which == 0) {
                // 取消归档：只翻标记位，历史原样回到列表。
                runCatching {
                    val list = LocalStore.loadSessions(ctx, tag)
                    LocalStore.saveSessions(ctx, tag, list.map {
                        if (it.id == session.id) it.copy(archived = false) else it
                    })
                }.onFailure {
                    Toast.makeText(ctx, "取消归档失败：${it.message?.take(80)}", Toast.LENGTH_SHORT).show()
                    return@choose
                }
                chatBridge?.unbindSessionSource(session.id)
                Toast.makeText(ctx, "已取消归档，会话已回到列表", Toast.LENGTH_SHORT).show()
                loadSessions()
                return@choose
            }
            // 从归档移除：只删这条入口记录。服务端那段历史仍在（DeepSeek 侧不删会话），
            // 本地消息日志也不动 —— 这一步纯粹是把「入口」收起来。
            runCatching {
                val list = LocalStore.loadSessions(ctx, tag)
                LocalStore.saveSessions(ctx, tag, list.filter { it.id != session.id })
                archivedSessions.removeAll { it.id == session.id }
                chatBridge?.unbindSessionSource(session.id)
            }.onFailure {
                Toast.makeText(ctx, "移除失败：${it.message?.take(80)}", Toast.LENGTH_SHORT).show()
            }
            loadSessions()
        }
    }

    fun openArchivedSession(session: ChatSession) {
        val ctx = requireContext()
        val at = session.id.indexOf('@')
        viewLifecycleOwner.lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { loadArchivedMessages(ctx, session, at) }
            if (list == null) {
                Toast.makeText(ctx, "读取归档会话失败，详见日志", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (list.isEmpty()) {
                Toast.makeText(ctx, "该归档会话已没有可读消息", Toast.LENGTH_SHORT).show()
                return@launch
            }
            openArchivedReadOnly(session, list)
        }
    }

    /**
     * 读归档会话的消息。`sid@<服务端id>` 形态说明内容是 DeepSeek 服务端持有的旧会话
     * （压缩/轮换封存下来的那段），其余形态是纯本地归档，直接读本后端命名空间的消息日志。
     *
     * 返回 null = 读取失败（与「读到空列表」区分开：空是正常结果，失败要提示用户）。
     */
    private fun loadArchivedMessages(ctx: Context, session: ChatSession, at: Int): List<ChatMessage>? {
        val tag = LocalStore.backendTag(auth.getBackend())
        val local = LocalStore.loadMessages(ctx, tag, session.id)
        if (at <= 0) return local
        val token = auth.getToken()
        if (token.isNullOrBlank()) return local.ifEmpty { null }
        val serverSid = session.id.substring(at + 1)
        val remote = runCatching { com.mcp.deepseek.DeepSeekApi.getHistoryMessages(token, serverSid) }
            .onFailure { LogStore.w("SESS", "读归档会话失败 ${session.id}: ${it.message?.take(120)}") }
            .getOrNull() ?: return local.ifEmpty { null }
        val (_, msgs) = remote
        // 服务端那段历史的展示形态与主会话一致：REQUEST 段当用户消息、RESPONSE 段当助手消息。
        // id 直接用服务端 id（归档会话不参与本地的 id 偏移换算，避免污染主链的换算基准）。
        return msgs.map { m ->
            val req = m.fragments.firstOrNull { it.first == "REQUEST" }?.second ?: ""
            val resp = m.fragments.firstOrNull { it.first == "RESPONSE" }?.second ?: ""
            ChatMessage(
                isUser = req.isNotBlank(),
                content = if (req.isNotBlank()) req else resp,
                thinking = m.fragments.firstOrNull { it.first == "THINK" }?.second ?: "",
                toolCall = if (req.isNotBlank()) null else tryExtractToolCall(resp),
                id = m.messageId,
                parentId = m.parentId ?: "",
            )
        }
    }

    /**
     * 把归档会话渲染成**只读**窗口。
     *
     * 复用主会话窗口（chat.html）而不是另做一套页面：同一套渲染管线、同一套分页。
     * 只读靠 [ChatBridge.bindSessionSource] + 一个只读 [SessionSource] 实现 ——
     * `isCurrentSessionReadOnly()` 认的就是「挂着外部来源」，页面据此封掉输入框。
     * 归档会话因此**发不出消息**：它的历史既不该被追加，也不该被当成活会话续聊。
     */
    private fun openArchivedReadOnly(session: ChatSession, list: List<ChatMessage>) {
        val bridge = chatBridge ?: return
        bridge.bindSessionSource(session.id, ArchivedSessionSource(session.id, session.title, list))
        val s = session.copy(archived = false)
        openWindow(s, isNew = false)
    }

    internal class SessionAdapter(
        private val items: List<ChatSession>,
        private val onClick: (ChatSession) -> Unit,
        private val onLongPress: (ChatSession) -> Unit,
        /** 条目布局：主列表用卡片式 item_session，抽屉用紧凑 item_session_drawer。
         *  两者控件 id 一致，因此适配器逻辑无需分叉。 */
        private val itemLayout: Int = R.layout.item_session,
        /**
         * 子 Agent 节点缓存。**主列表与抽屉必须共用同一份**（见 [buildSessionAdapter]）。
         *
         * 曾经它是本类的私有字段，于是抽屉那份适配器永远拿不到子 Agent ——
         * 主列表有子会话行、抽屉没有，同一屏内容两套样。现在缓存提到外面传入。
         */
        private val agentNodes: MutableMap<String, List<com.mcp.agent.AgentNode>> = mutableMapOf(),
        /** 是否渲染子 Agent 行。归档区传 false：那里只该有静态的旧会话条目。 */
        private val showAgentNodes: Boolean = true,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {


        /**
         * 「点子节点」回调（按子会话身份打开）。由外部注入——Adapter 不该自己开窗口。
         */
        var onChildClick: ((com.mcp.agent.AgentNode) -> Unit)? = null

        /** 「长按子节点」回调（改名 / 删除）。 */
        var onChildLongClick: ((com.mcp.agent.AgentNode) -> Unit)? = null

        /**
         * 每条会话的「生成中动画状态」快照：sid → (hasActiveTask, isAwaitingUserInput)。
         *
         * 为什么要有：refreshSessionList 会被流事件反复调用（跨端 SSE 每帧、续聊每轮），
         * 若每次都 notifyItemChanged，等于每帧重绑整个可见列表（用户看到「LLM 一交互列表就刷」），
         * 而且重绑会让条目脱离再挂载 → ivLoading.stop() → 下次 bind start() → 动画归零。
         * 有了这份快照，状态没变就跳过 —— 流事件里绝大多数帧并不改变这两个值。
         */
        private val loadingStates = HashMap<String, Pair<Boolean, Boolean>>()

        /** 取该会话上次登记的动画状态（未登记视为 (false,false)）。 */
        internal fun loadingStateOf(sid: String): Pair<Boolean, Boolean> =
            loadingStates[sid] ?: (false to false)

        /** 登记该会话的动画状态。 */
        internal fun setLoadingState(sid: String, active: Boolean, awaiting: Boolean) {
            loadingStates[sid] = active to awaiting
        }

        /**
         * 会话 id → 子 Agent 节点缓存。
         *
         * 为什么要缓存：[items] 是构造时传入的快照，而子 Agent 状态**每时每刻都在变**。
         * 轮询若每次都重建行，RecyclerView 会整表刷新并打断正在进行的滚动动画。
         * 只在 [applyAgentNodes] 被调用时重算（轮询命中 / 用户点了展开）。
         */


        /**
         * **算**：一批父会话的子 Agent 节点。
         *
         * 这一步要扫 files/subagent 下的子会话日志（冷缓存下是几 MB 的读盘），
         * 所以它**必须在后台线程**跑 —— 放在主线程就是抽屉划开时的那次冻屏。
         *
         * @param sessionIds 父会话 id 列表。调用方在主线程取好快照传进来：
         *        会话列表随时可能被后台线程改，后台线程直接读它会撞上并发修改。
         */
        fun computeAgentNodes(sessionIds: List<String>): Map<String, List<com.mcp.agent.AgentNode>> =
            com.mcp.agent.AgentNode.rowsForAll(sessionIds)

        /**
         * **应用**：把算好的节点并进缓存，**只在内容真的变了**时才刷新列表。
         *
         * 只能由主线程调用：它会改缓存（主列表与抽屉共用的那一份）并通知列表。
         *
         * @return 是否有变化（无变化不该动 UI，否则轮询会造成周期性闪烁）
         */
        fun applyAgentNodes(fresh: Map<String, List<com.mcp.agent.AgentNode>>): Boolean {
            var changed = false
            for ((sid, nodes) in fresh) {
                if (agentNodes[sid] != nodes) {
                    agentNodes[sid] = nodes
                    // 真变了就重画——**不再看什么折叠态**。
                    //
                    // 这里原先是 `if (s.id in expanded) changed = true`，而子节点早就改成
                    // **平铺**渲染了（见 rows()：恒定跟在父会话后面，没有箭头、没有折叠），
                    // 于是 expanded 永远为空 → changed 永远 false → notifyDataSetChanged 一次不跑。
                    // 表现为「删了子会话，屏幕上那几行纹丝不动」。
                    // 防闪烁靠的是上一行的 != ：轮询空转时 fresh 与缓存相等，压根进不来。
                    changed = true
                }
            }
            val live = items.map { it.id }.toSet()
            val stale = agentNodes.keys.filter { it !in live }
            if (stale.isNotEmpty()) {
                stale.forEach { agentNodes.remove(it) }
                changed = true
            }
            if (changed) notifyChangedRows()
            return changed
        }

        /**
         * 增量刷新：**只**重绑真正变化的行，绝不 notifyDataSetChanged。
         *
         * 为什么必须增量：notifyDataSetChanged 会整表重绑，条目脱离再挂载
         * （onViewRecycled → ivLoading.stop()），下次 bind 再 start()，
         * 于是「生成中」的 8 圆点动画被反复归零 —— 用户看到的就是列表每 2 秒抽搐一次。
         * 子 Agent 轮询每 2s 就会走到这里（遥测一变就 changed=true），整表刷的代价被放大了。
         *
         * 行序：会话行后紧跟它的子 Agent 行（见 rows()），所以某个 sid 的子节点变了，
         * 受影响的是这个 sid 的会话行（childCount 徽标）以及它后面的那些子节点行。
         */
        private fun notifyChangedRows() {
            // 行缓存里存的是「上一帧的行表」：先取一份当前行表用于定位。
            // rows() 的缓存命中只看引用（items 元素 / agentNodes[sid] 的引用），
            // 而 applyAgentNodes 已经替换了 agentNodes[sid] 的引用 → 缓存必然失效，
            // 这里直接重建即可。
            // ⚠️ 行数变化必须先 notifyDataSetChanged：
            //   applyAgentNodes 增删子 Agent 节点时 rows() 的行数会变（子 Agent 行增删）。
            //   只 notifyItemChanged(i) 的话 RecyclerView 的 mItemCount 还是旧值 →
            //   布局时 validateViewHolderForOffsetPosition 越界 →
            //   「Inconsistency detected. Invalid view holder adapter position」。
            //   真机 02:02 崩溃栈（main 线程）：
            //     RecyclerView$Recycler.validateViewHolderForOffsetPosition → IndexOutOfBoundsException
            //     drawer_session_list / SessionFragment$SessionAdapter
            //   行数没变（只是内容变）才走增量 notifyItemChanged。
            val freshRows = rows()
            if (lastNotifiedCount >= 0 && lastNotifiedCount != freshRows.size) {
                // 行数变了：整表刷新（代价大但正确；只在子 Agent 节点增删时发生）
                notifyDataSetChanged()
                markNotified(freshRows.size)
                return
            }
            val dirty = HashSet<Int>()
            for (i in freshRows.indices) {
                when (val row = freshRows[i]) {
                    is Row.AgentRow -> dirty.add(i)
                    is Row.SessionRow -> {
                        // 会话行的 childCount 徽标可能变（子节点增删）→ 也要重绑
                        val kids = if (showAgentNodes) agentNodes[row.session.id].orEmpty() else emptyList()
                        if (kids.size != row.childCount) dirty.add(i)
                    }
                }
            }
            if (dirty.isEmpty()) {
                // 没有子节点行（或只有会话行）：退化为按 sid 找会话行重绑
                for (i in freshRows.indices) {
                    val row = freshRows[i]
                    if (row is Row.SessionRow) dirty.add(i)
                }
            }
            for (i in dirty) notifyItemChanged(i)
            markNotified(freshRows.size)
        }

        /** 树形行：会话行或子 Agent 行。 */
        internal sealed class Row {
            data class SessionRow(val session: ChatSession, val childCount: Int) : Row()
            data class AgentRow(val node: com.mcp.agent.AgentNode) : Row()
        }

        /** 行缓存（见 [rows]）：避免布局期间反复重建整张表。 */
        private var rowCache: List<Row>? = null

        /**
         * 上次 notify 时 RecyclerView 认到的行数（= 它内部 mItemCount）。
         *
         * 为什么要记：子 Agent 行增删会让 rows() 的行数变，而 RecyclerView 的 mItemCount
         * 只有 notify 之后才更新。若用 notifyItemChanged(新索引) 越过旧 mItemCount →
         * 「Inconsistency detected. Invalid view holder adapter position」直接崩（真机 02:02）。
         * 行数变了必须 notifyDataSetChanged。
         */
        internal var lastNotifiedCount: Int = -1
            private set

        /** 记下这次 notify 后 RecyclerView 认到的行数（见 [lastNotifiedCount]）。 */
        internal fun markNotified(count: Int) { lastNotifiedCount = count }

        /**
         * 外部（共享 [items] 列表被改）调用：行数变化时整表 notify，否则只重绑会话行。
         *
         * 抽屉会话列表此前直接对 [rowsSnapshot] 循环 notifyItemChanged，没有先同步
         * RecyclerView 的 mItemCount；删除会话使行数 17→16 时，布局遍历到 position 16
         * 直接 IndexOutOfBoundsException（drawer_session_list）。
         */
        internal fun notifyExternalListChanged() {
            val fresh = rows()
            if (lastNotifiedCount < 0 || lastNotifiedCount != fresh.size) {
                notifyDataSetChanged()
                markNotified(fresh.size)
                return
            }
            for (i in fresh.indices) {
                if (fresh[i] is Row.SessionRow) notifyItemChanged(i)
            }
            markNotified(fresh.size)
        }

        /** 缓存对应的会话条目 / 子 Agent 节点（按引用比对，见 [rowsCacheHit]）。 */
        private var rowCacheItems: Array<Any?>? = null
        private var rowCacheKids: Array<Any?>? = null

        /** 当前可见行：会话 + 已展开会话下的子 Agent。 */
        private fun rows(): List<Row> {
            // 缓存：rows() 在一次布局里会被反复调用（getItemCount / getItemViewType / bind 各来一遍），
            // 每次重建整张表就是 O(行数) 分配 × 调用次数。命中判定只看**引用**：
            // 会话对象换了（列表换了批）或子 Agent 节点换了（缓存被更新）才重建。
            val cached = rowCache
            if (cached != null && rowsCacheHit()) return cached
            val out = ArrayList<Row>(items.size + 8)
            for (s in items) {
                val kids = if (showAgentNodes) agentNodes[s.id].orEmpty() else emptyList()
                out.add(Row.SessionRow(s, kids.size))
                // **平铺**：子 Agent 直接跟在它的父会话后面，不再等用户点箭头展开。
                // 折叠会让「子 Agent 还在跑」这件事默认不可见——而那正是用户最需要看到的状态。
                kids.forEach { out.add(Row.AgentRow(it)) }
            }
            rowCache = out
            rowCacheItems = Array<Any?>(items.size) { items[it] }
            rowCacheKids = Array<Any?>(items.size) { agentNodes[items[it].id] }
            return out
        }

        /** 当前行表快照（供 SessionFragment.refreshSessionList 做增量 notify 定位用）。 */
        internal fun rowsSnapshot(): List<Row> = rows()

        /** 缓存命中判定：会话条目与子 Agent 节点都没被换过。 */
        private fun rowsCacheHit(): Boolean {
            val prevItems = rowCacheItems ?: return false
            val prevKids = rowCacheKids ?: return false
            if (prevItems.size != items.size) return false
            for (i in items.indices) {
                if (prevItems[i] !== items[i]) return false
                if (prevKids[i] !== agentNodes[items[i].id]) return false
            }
            return true
        }

        class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
            val tvTime: TextView = itemView.findViewById(R.id.tvTime)
            val tvMode: TextView = itemView.findViewById(R.id.tvMode)
            val pinDot: View = itemView.findViewById(R.id.pinDot)
            val ivLoading: RoundDotLoadingView = itemView.findViewById(R.id.ivLoading)
            // 徽标是可选控件：findViewById 对缺失 id 返回 null，用安全调用而不是 NPE。
            val tvChildBadge: TextView? = itemView.findViewById<View>(R.id.tvChildBadge) as? TextView
        }

        /** 子 Agent 行的视图Holder（独立布局：缩进/字号/状态色与会话行不同）。 */
        class AgentVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val dot: View = itemView.findViewById(R.id.agentDot)
            val tvTitle: TextView = itemView.findViewById(R.id.tvAgentTitle)
            val tvStatus: TextView = itemView.findViewById(R.id.tvAgentStatus)
            val pb: ProgressBar = itemView.findViewById(R.id.pbAgent)
            val tvSummary: TextView = itemView.findViewById(R.id.tvAgentSummary)
        }

        private companion object {
            const val TYPE_SESSION = 0
            const val TYPE_AGENT = 1
        }

        override fun getItemViewType(position: Int): Int =
            if (rows()[position] is Row.AgentRow) TYPE_AGENT else TYPE_SESSION

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_AGENT) {
                AgentVH(inflater.inflate(R.layout.item_session_agent, parent, false))
            } else {
                VH(inflater.inflate(itemLayout, parent, false))
            }
        }

        override fun getItemCount(): Int = rows().size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows()[position]) {
                is Row.AgentRow -> bindAgent(holder as AgentVH, row.node)
                is Row.SessionRow -> bindSession(holder as VH, row)
            }
        }

        private fun bindAgent(holder: AgentVH, node: com.mcp.agent.AgentNode) {
            val ctx = holder.itemView.context
            holder.tvTitle.text = node.title
            holder.tvStatus.text = node.statusLabel
            holder.tvSummary.text = node.summary.ifEmpty { "(无进度描述)" }
            // 状态圆点：运行中用主色、完成绿、失败红、其余灰——一眼扫出谁还在跑。
            holder.dot.setBackgroundColor(when {
                node.statusLabel == "运行中" || node.statusLabel == "等待中" ->
                    resolveAccent(ctx)
                node.statusLabel == "已完成" -> android.graphics.Color.parseColor("#4CAF50")
                node.statusLabel == "失败" -> android.graphics.Color.parseColor("#F44336")
                else -> android.graphics.Color.parseColor("#9E9E9E")
            })
            // 进度条只在子 Agent 真的报了进度时显示：-1 时给个 0% 的空条反而像卡住了。
            if (node.progress in 0..100) {
                holder.pb.visibility = View.VISIBLE
                holder.pb.progress = node.progress
            } else {
                holder.pb.visibility = View.GONE
            }
            // 点子节点 = 按它自己的会话身份打开；长按 = 改名 / 删除。
            // 此前是就地展开一段只读文本——看得到结果却没法管理，等于半残。
            holder.itemView.setOnClickListener { onChildClick?.invoke(node) }
            holder.itemView.setOnLongClickListener {
                onChildLongClick?.invoke(node)
                true
            }
        }

        private fun bindSession(holder: VH, row: Row.SessionRow) {
            val s = row.session
            // 有子 Agent 才显示数量徽标：给每个会话都挂个 0 反而是噪声。
            // 平铺后不再有展开/折叠态，所以徽标只报数、不带箭头。
            holder.tvChildBadge?.let { badge ->
                if (row.childCount > 0) {
                    badge.visibility = View.VISIBLE
                    badge.text = row.childCount.toString()
                } else {
                    badge.visibility = View.GONE
                }
            }
            holder.tvTitle.text = if (s.title.isNotEmpty()) s.title else "(未命名会话)"
            // 网页会话没有本地时间（updatedAt 恒为 0），显示来源/当前态，避免一律「时间未知」
            holder.tvTime.text = if (s.id.startsWith(WA_SESSION_PREFIX)) {
                if (s.pinned) "当前会话" else "网页会话"
            } else {
                formatTimeSafe(s.updatedAt, holder.tvTime)
            }
            holder.pinDot.visibility = if (s.pinned) View.VISIBLE else View.GONE
            // 会话运行模式小标：按会话 presetId 显示（完整模式 / 极简模式 / PTC 编程模式）
            holder.tvMode.text = presetNameOf(s.presetId)
            // 会话生成中：条目右侧显示 8 圆点环形动画；否则隐藏
            if (StreamTaskManager.hasActiveTask(s.id)) {
                holder.ivLoading.visibility = View.VISIBLE
                // 等用户回答 ask_user 时改成黄色：流还在跑，但球在用户手里
                //（紫色=等模型，黄色=等我回答，用户该做的动作完全不同）。
                // 必须在每次 bind 都设：条目会复用，忘了就会把上一条会话的颜色带过来。
                holder.ivLoading.setAwaitingUserInput(ChatBridge.isAwaitingUserInput(s.id))
                holder.ivLoading.start()
            } else {
                holder.ivLoading.stop()
                holder.ivLoading.setAwaitingUserInput(false)
                holder.ivLoading.visibility = View.GONE
            }
            holder.itemView.setOnClickListener { onClick(s) }
            holder.itemView.setOnLongClickListener { onLongPress(s); true }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            // 子 Agent 行没有动画控件，回收时不需要额外清理；会话行要停掉 8 圆点动画，
            // 否则复用后残留上一条会话的转圈（条目会复用，忘了就会带过来）。
            if (holder is VH) holder.ivLoading.stop()
            super.onViewRecycled(holder)
        }

        /** 取主题强调色（拿不到就退回紫色）：只用于「运行中」圆点，取不到不该崩列表。 */
        private fun resolveAccent(ctx: android.content.Context): Int =
            runCatching {
                val ta = ctx.theme.obtainStyledAttributes(intArrayOf(android.R.attr.colorAccent))
                val c = ta.getColor(0, 0)
                ta.recycle()
                if (c != 0) c else android.graphics.Color.parseColor("#7C6BFF")
            }.getOrDefault(android.graphics.Color.parseColor("#7C6BFF"))

        private fun presetNameOf(id: String?): String {
            val key = id?.trim().orEmpty()
            if (key.isNotEmpty()) PresetManager.get(key)?.let { return it.name }
            // 未带 presetId 的历史会话 = 完整模式（与 PresetRuntime 的 null/full 等价语义一致）
            return PresetRuntime.FULL.name
        }

        private fun formatTimeSafe(ts: Double, tv: TextView): String {
            if (ts <= 0.0) return tv.context.getString(R.string.session_time_unknown)
            return try {
                val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                sdf.format(Date((ts * 1000).toLong()))
            } catch (e: Exception) {
                tv.context.getString(R.string.session_time_unknown)
            }
        }
    }
}
