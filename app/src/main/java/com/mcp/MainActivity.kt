package com.mcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.mcp.browser.WebBrowser
import com.mcp.deepseek.AuthPrefs
import com.mcp.floatwin.BrowserFloatWindow
import com.mcp.floatwin.OverlayPermission
import kotlinx.coroutines.launch

/**
 * 抽屉「划出即自动刷新会话列表」的最小间隔（ms）。
 *
 * 「拖一半收回、再划开」是常见动作，而 DeepSeek 后端每次刷新都要打一次
 * fetchSessions 网络请求、Web 自动化后端要回页面里重读一遍会话。
 * 不设间隔就等于让用户自己制造请求风暴。手动点刷新按钮不受此限制。
 *
 * 放在文件顶层而非 companion：单测断言 [shouldAutoRefreshDrawer] 时只需加载
 * MainActivityKt，不必触发 Activity 类加载。
 */
internal const val DRAWER_REFRESH_MIN_INTERVAL_MS = 3_000L

/**
 * 抽屉自动刷新的节流判定（纯函数，便于单测）。
 *
 * @param lastRefreshAt 上次刷新的时刻（SystemClock.elapsedRealtime，ms）；0 = 从未刷新。
 * @param now 本次划出时刻（同一时间基准）。
 */
internal fun shouldAutoRefreshDrawer(lastRefreshAt: Long, now: Long): Boolean =
    now - lastRefreshAt >= DRAWER_REFRESH_MIN_INTERVAL_MS

/**
 * 左边缘侧滑是否放行（纯函数，便于单测）。
 *
 * 只有「抽屉模式 + 不在内嵌浏览器的浏览页」才放行：
 * - 非抽屉模式：本来就没有抽屉可拉（底栏模式）。
 * - 内嵌浏览器的**浏览页**（非起始页）：里面是任意第三方网页，表格 / 轮播 / 横向滚动
 *   都靠横滑手势，原生按坐标抢事件必然误伤（用户想横滑却拉出了侧边栏）。
 *   这里直接禁掉，入口改到浏览器菜单里的「侧边栏」按钮（见 setupBrowserFab）。
 * - 内嵌浏览器的**起始页**：内容是自家的 browser_home.html，横滑没有歧义，且页面
 *   左上角本来就有汉堡按钮，保持侧滑与旧行为一致。
 */
internal fun shouldAllowDrawerEdgeGesture(
    drawerMode: Boolean,
    inBrowserTab: Boolean,
    browserOnHome: Boolean,
): Boolean = drawerMode && !(inBrowserTab && !browserOnHome)

/**
 * 会话页顶栏该不该出现「汉堡」导航图标（纯函数，便于单测）。
 *
 * 顶栏一共三种：列表（listToolbar）、聊天窗口（windowToolbar）、登录卡（loginToolbar）。
 * 抽屉模式下三者都必须有汉堡，否则用户在那一屏就没有任何入口打开抽屉 ——
 * 底栏在抽屉模式下是 GONE，页面内部也没有别的出口。
 *
 * 曾经的 bug 正是登录卡漏了这一步：用户选了 DeepSeek 后端但没登录，屏幕上是登录卡，
 * listLayout / windowLayout 都是 GONE，底栏又被隐藏 → 「抽屉打不开、也没有汉堡」，
 * 连设置页都进不去。
 *
 * 底栏模式下会话页顶栏不出汉堡：导航靠底栏，再放一个就是重复入口。
 * （聊天窗口例外，它要显示返回箭头，由 Tabs.applyListNavigationIcon 单独处理。）
 */
internal fun shouldShowSessionNavIcon(drawerMode: Boolean): Boolean = drawerMode

class MainActivity : AppCompatActivity() {

    /**
     * 读主题属性色；取不到就用 fallback（不静默吞掉——那会让「颜色不对」变成无头案）。
     *
     * 底栏曾用它拼 ColorStateList，于是选中色在这里写死了一个紫，与 XML 的
     * ?attr/colorPrimary 各走各的（已删，见 setupTabs 处的说明）。留作通用取色工具。
     */
    private fun resolveAttrColor(attr: Int, fallback: Int): Int {
        return try {
            val tv = android.util.TypedValue()
            if (theme.resolveAttribute(attr, tv, true)) {
                if (tv.resourceId != 0) resources.getColor(tv.resourceId, theme) else tv.data
            } else fallback
        } catch (e: Exception) {
            fallback
        }
    }

    companion object {
        const val PREF_TAB_MODE = "tab_bar_mode"

        /** 进程身份：进程内恒定，跨进程重启变化。日志用它区分「进程重启」与「仅 Activity/页面重建」。 */
        val PROCESS_PID = android.os.Process.myPid()

        /** 内嵌浏览器 Tab（底部导航第 6 项，index=5；无 Fragment，直接显示隐藏的 browser_container）。 */
        const val BROWSER_TAB = 5

        /** 默认首页 Tab（会话）。 */
        const val HOME_TAB_INDEX = 0

        /** 起始页资源地址与底色（底色与 browser_home.html 的 body 背景一致，避免加载瞬间白闪）。 */
        private const val HOME_PAGE_URL = "file:///android_asset/browser_home.html"
        private val HOME_PAGE_BG = 0xFF121018.toInt()

        // 导航模式偏好键（值：drawer / bottom）。默认侧滑抽屉——
        // 抽屉把会话列表与导航入口收进一处，主界面更清爽；底栏作为可选（设置里切换）。
        const val PREF_NAV_MODE = "pref_nav_mode"
        const val NAV_DRAWER = "drawer"
        const val NAV_BOTTOM = "bottom"

        // 外观主题偏好键（值：system / light / dark）
        const val PREF_THEME = "pref_theme"
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
    }

    private lateinit var bottomNav: BottomNavigationView

    /** 侧滑抽屉（导航模式为 drawer 时可见；bottom 模式隐藏抽屉、显示底栏）。 */
    private lateinit var drawerLayout: com.mcp.EdgeDrawerLayout

    /** 抽屉根容器（自定义 LinearLayout，非 NavigationView：中段是动态会话列表）。 */
    private lateinit var navDrawer: android.widget.LinearLayout

    /** 抽屉顶部固定项容器（会话 / 待办，运行时 inflate 填充）。 */
    private lateinit var drawerTopItems: android.widget.LinearLayout

    /** 抽屉内历史会话列表。 */
    private lateinit var drawerSessionList: RecyclerView
    private lateinit var drawerSessionEmpty: View
    /** 抽屉里的会话列表适配器（由 SessionFragment 提供，与主列表同一实例）。 */
    private var drawerSessionAdapter: RecyclerView.Adapter<*>? = null

    /**
     * 归档会话适配器 + 空态提示。
     *
     * 归档条目（`archived = true`，DeepSeek 轮换出来的旧会话、或用户手动归档的会话）
     * 在主列表与抽屉里都不显示，只能从这里进去看 —— 这样"封存"才名副其实，
     * 而不是换个地方继续占着列表。
     */
    private var drawerArchiveAdapter: RecyclerView.Adapter<*>? = null
    private var drawerArchiveSection: View? = null
    private var drawerArchiveList: RecyclerView? = null

    /**
     * 上次「抽屉划出触发刷新」的时刻（SystemClock.elapsedRealtime，ms）；0 = 从未刷新过。
     * 手动点刷新按钮也会更新它，避免刚手动刷完、紧接着划开抽屉又白刷一次。
     */
    private var lastDrawerRefreshAt = 0L

    /** 当前导航模式：NAV_DRAWER / NAV_BOTTOM。默认侧滑抽屉（见 PREF_NAV_MODE 注释）。 */
    private var navMode: String = NAV_DRAWER

    /** 内容区容器（onCreate 绑定；insets 重算时需要，故存为字段）。 */
    private lateinit var contentContainerRef: FrameLayout

    /** 最近一次派发的窗口 insets（[applyContentPadding] 会缓存，供底栏显隐变化后重算）。 */
    private var lastInsets: WindowInsetsCompat? = null

    /** 工具栏原始高度（?attr/actionBarSize，px）。补状态栏内边距时要在此基础上加高。 */
    private val baseToolbarHeight: Int by lazy {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(androidx.appcompat.R.attr.actionBarSize, tv, true)
        android.util.TypedValue.complexToDimensionPixelSize(tv.data, resources.displayMetrics)
    }

    /** 内嵌浏览器 WebView 容器（可见 Tab 时显示，其余隐藏）。入口在会话窗口标题栏右侧按钮。 */
    private lateinit var browserContainer: ViewGroup

    /** 起始页容器（HTML 起始页的宿主，仅主页/起始页可见）。 */
    private lateinit var homeOverlay: FrameLayout

    /** 起始页 WebView：懒创建，见 [ensureHomeWeb]。 */
    private var homeWeb: WebView? = null

    /**
     * 浏览器当前是否停在起始页（由 [updateBrowserHomeState] 维护）。
     * 浏览页要禁掉边缘侧滑，见 [shouldAllowDrawerEdgeGesture]。
     */
    private var browserOnHome = true

    /** 浏览器菜单里的「侧边栏」入口；底栏模式下隐藏（底栏模式导航靠底栏）。 */
    private var browserMenuDrawerItem: View? = null

    /** 当前 Tab（供外部读取）；由 [lastTab] 统一维护，避免恢复路径漏赋值。 */
    private var currentTab: Int
        get() = lastTab
        set(value) { lastTab = value }

    /** 真实存储字段：进程内存活，Activity 重建（配置变更/系统 relaunch）时用来恢复 Tab。
     *  -1 = 尚未确定（onCreate 里会被赋值）。 */
    private var lastTab = -1
    // 五个 Tab Fragment 长驻（add 一次，show/hide 切换）
    private lateinit var fragments: List<Fragment>

    // SAF 目录选择器
    private val safDirPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        SafManager.handlePickerResult(uri)
    }

    /**
     * 每次回到前台都检查一次「每日回忆」的欠账（只补今天之前的日期）。
     *
     * 放在这里而不是记忆页：用户很可能一整天都不打开记忆页，那功能就等于没有。
     * 不碰今天：今天可能才聊了一半，提前总结会把一个会话切成两半，
     * 后半段明天不会再被处理（该日期已标记完成）。
     * 延后 1.2 秒是因为冷启动时 TAB0 可能还没 attach（回忆要通过它建会话、发消息）；
     * 真没就绪也没关系 —— 下次回前台还会再来一次，RecallLauncher 自己会挡住并发的第二轮。
     */
    override fun onResume() {
        super.onResume()
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) com.mcp.memory.RecallLauncher.maybeAutoRun(this)
        }, 1200)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        android.util.Log.i("MCP_LIFE", "MainActivity.onCreate pid=$PROCESS_PID savedInstanceState=${savedInstanceState != null} tab=$currentTab", Throwable("MCP_LIFE"))
        // 先按保存的主题偏好应用 DayNight，再 inflate 视图，避免闪一下默认主题
        applyAppTheme()
        EdgeToEdge.apply(this)

        // 应用「信任所有证书」开关（若用户在设置中开启，则全局跳过 HTTPS 校验）
        CertBypass.apply(this)

        // WebView 进程级预热：Android 的 WebView 首次 new 时要加载 Chromium native
        // 库并初始化数据目录，耗时明显。若某个弹窗（如 Markdown 查看器）是进程里
        // 第一个创建 WebView 的地方，onPageFinished / evaluateJavascript 的时序会不稳，
        // 表现为「必须先打开聊天窗口（那里也建 WebView）才正常」。
        // 但**必须放在主线程**：WebView 的构造只能在 UI 线程调用。在后台线程 new 会让
        // WebViewChromium 的工厂停在「posted」状态，之后进程内任何 WebView 构造都会在
        // addJavascriptInterface 处抛
        //   IllegalStateException: AwContents must be created if we are not posting!
        // 外层包成 InflateException: Error inflating class android.webkit.WebView 直接 FATAL。
        // 表现为「Markdown 查看器弹窗一打开就崩」。预热本身仍然保留，只是改为在首帧之后
        // 由主线程执行（见下方 setContentView 之后的 post）。

        // 初始化 SAF 管理器
        SafManager.init(applicationContext)
        SandboxMounts.init(applicationContext)
        SafManager.onRequestPicker = { safDirPicker.launch(null) }

        // 后台清扫一次私有目录里「只增不减」的过程产物（浏览器截图/下载、录音、
        // 附件、run_code 失败目录）。放 IO 线程、runCatching 兜底，绝不影响启动。
        AppScope.launch {
            runCatching { StorageJanitor.sweep(applicationContext) }
        }

        // 给「历史遗留的百 MB 级会话日志」瘦身：新写入的日志已经在落盘前做了大字段外置
        // （见 SessionLogShrink），但磁盘上已有的巨型文件不会自己变小，而打开那种会话时
        // readText + split + 全量解码会把 512 MB 堆打满（真实 OOM 崩溃）。
        // 同样放 IO 线程、runCatching 兜底：只处理 >8 MB 的文件，流式重写，失败不动原文件。
        AppScope.launch {
            runCatching { com.mcp.data.LocalStore.compactLargeSessions(applicationContext) }
        }

        // 保活前台服务：进主界面时对齐一次状态。进程若曾在后台被杀又拉起（START_STICKY），
        // 或用户刚授予通知权限，这里补一次判断，避免该保活时没保活。
        runCatching { KeepAliveService.refresh(applicationContext) }

        setContentView(R.layout.activity_main)

        // WebView 预热：必须主线程 + 首帧之后（理由见上方 onCreate 开头的注释）。
        // 注意别在 Activity 创建过程中同步 new WebView——冷启动时系统还会恢复
        // Markdown 查看器这类 DialogFragment，两边同时构造 WebView 更容易撞上工厂未就绪。
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { android.webkit.WebView(applicationContext).destroy() }
        }

        // === 内嵌浏览器 WebView 挂载到页面区（browser_content；主页覆盖层/FAB/菜单悬浮其上）===
        browserContainer = findViewById(R.id.browser_container)
        // 普通浮窗显示时 NORMAL 会话的 WebView 由浮窗持有，不能抢回全屏区；
        // 否则用 reattachContainer 把浏览器区设为容器——它会连已有会话一起搬回来。
        // 注意：isShowing 现仅指**普通浮窗**；自动化浮窗持有的是 AUTOMATION 会话，
        // 与 browser_content 无关，所以这里无需考虑它。
        if (!BrowserFloatWindow.isNormalShowing) {
            WebBrowser.reattachContainer(findViewById(R.id.browser_content))
        }
        // Activity 重建（旋转 / 主题切换 / 低内存回收）后重新绑定宿主与「回全屏」回调。
        // 两个浮窗实例的回调都必须换成新 Activity 的 lambda，否则从悬浮球展开时会去操作已销毁的 Activity。
        BrowserFloatWindow.onActivityCreated(
            this,
            { restoreBrowserFromFloat() },
            { switchToTab(BROWSER_TAB) }
        )
        homeOverlay = findViewById<FrameLayout>(R.id.home_overlay)
        // 开发者工具（Eruda 抓包）由 AI 通过 browser_devtools 工具开关，默认关闭
        setupBrowserHome()
        // 页面状态变化 → 切换主页态/浏览态（地址栏仅主页可见）。
        // 必须按用途过滤：自动化会话的导航此前会把浏览器 Tab 顶成起始页/浏览页（还会顺带新建 homeWeb）。
        //
        // 主页态一律由 updateBrowserHomeState() 自己去读 WebBrowser.visibleUrl() 判定，不吃传进来的 url：
        // 导航的窗口未必是用户眼前那个窗口（工具可后台导航别的窗口），吃 url 就会把主页态带跑。
        WebBrowser.onPageChanged = { _, purpose ->
            if (purpose == com.mcp.browser.SessionPurpose.NORMAL) {
                runOnUiThread { updateBrowserHomeState() }
            }
        }
        // 换窗口 / 关窗口不改页面，onPageChanged 不响，但主页态必须跟着换——
        // 否则浏览页仍放行左边缘侧滑（浏览页的横滑手势被抢），或起始页划不出抽屉。
        WebBrowser.onVisibleSessionChanged = { _, purpose ->
            if (purpose == com.mcp.browser.SessionPurpose.NORMAL) {
                runOnUiThread { updateBrowserHomeState() }
            }
        }
        setupBrowserFab()

        // === 视图 ===
        bottomNav = findViewById(R.id.bottom_nav)
        drawerLayout = findViewById(R.id.root)
        navDrawer = findViewById(R.id.nav_drawer)
        contentContainerRef = findViewById(R.id.content_container)

        // === 经典底栏选中 ===
        // 底栏保持 Material 默认的 labelVisibilityMode="auto"：只给选中项显示文字，
        // 并伴随「图标上移 + 选中指示条」动效。改成 labeled 会让五行文字同时常驻，
        // 代价就是这个动效消失——两者不可兼得，默认更符合平台预期。
        //
        // 图标颜色**只有一个来源**：@color/bottom_nav_tint（选中 = ?attr/colorPrimary）。
        // 两个坑都踩过：
        // 1) 图标 vector 里写死 android:tint="?attr/colorControlNormal" —— 第二个来源，
        //    会盖掉 itemIconTint，表现是「选中不变色」。五个底栏图标的那份已删（2026-10）。
        // 2) 完全交给主题（Material3 动态取色）—— selected 取到近黑的 onSecondaryContainer，
        //    压在浅紫指示条上像没变色。所以显式给一份。
        // 图标字形本身不要动：会话用的双气泡是既有设计，不是"不一致"。
        //
        // 颜色最终在**代码里**钉一次：Material3 的 NavigationBarView 样式自带一套图标
        // tint（选中 = onSecondaryContainer），动态取色下取到近黑色；
        // 而文字走 itemTextColor 所以变了、图标没变 —— 同一个 ColorStateList 出两种结果，
        // 正是因为图标那一路被样式接管了。代码里 set 才是最后说了算的那一层。
        //
        // ⚠️ 这里 set 的**值必须还是那一份资源**，不能再写死颜色：
        // 之前直接写 0xFF7F52FF，于是底栏选中色与全 App 主色（?attr/colorPrimary）
        // 各走各的——主题里没人覆盖 colorPrimary，它取的是 M3 基色，跟 #7F52FF 不是同一个紫。
        // 代码赢了、于是「选中颜色不对」。同一个判断写两处（AGENTS.md §1.2），必有一处是错的。
        val navTint = ContextCompat.getColorStateList(this, R.color.bottom_nav_tint)
            ?: error("底栏配色资源 @color/bottom_nav_tint 读不到，底栏会退回主题默认色")
        bottomNav.itemIconTintList = navTint
        bottomNav.itemTextColor = navTint
        bottomNav.setOnItemSelectedListener { item ->
            val index = when (item.itemId) {
                R.id.nav_session  -> 0
                R.id.nav_todo     -> 1
                R.id.nav_tools    -> 2
                R.id.nav_log      -> 3
                R.id.nav_settings -> 4
                else -> return@setOnItemSelectedListener false
            }
            switchToTab(index)
            true
        }

        // === 侧滑抽屉：顶部固定项（会话 / 待办）===
        // 抽屉不再是 NavigationView：中段要塞动态历史会话列表，menu 撑不起这种混合结构，
        // 所以顶部两项在代码里 inflate 成普通条目，点击直接 switchToTab。
        drawerTopItems = findViewById(R.id.drawer_top_items)
        // 只放「待办」：下方就是完整的会话列表（点条目直达会话），
        // 再放一个「会话」入口纯属重复——它只是切到会话页，而会话页的内容这里已经全有了。
        addDrawerNavItem(drawerTopItems, R.drawable.ic_todo, "待办", 1)

        // === 抽屉中段：历史会话列表 ===
        drawerSessionList = findViewById(R.id.drawer_session_list)
        drawerSessionEmpty = findViewById(R.id.drawer_session_empty)
        drawerSessionList.layoutManager = LinearLayoutManager(this)

        // === 抽屉中段：归档会话（默认折叠，点标题展开）===
        drawerArchiveSection = findViewById(R.id.drawer_archive_section)
        drawerArchiveList = findViewById(R.id.drawer_archive_list)
        drawerArchiveList?.layoutManager = LinearLayoutManager(this)
        findViewById<View>(R.id.drawer_archive_header).setOnClickListener {
            val l = drawerArchiveList ?: return@setOnClickListener
            l.visibility = if (l.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        // 适配器在 fragments 建好之后才装配（依赖 SessionFragment 实例），见 onCreate 末尾。

        // 抽屉会话区的「新建 / 刷新」：与主列表的 FAB、工具栏刷新同义，
        // 都转发给 SessionFragment，避免在这里重写一套会话管理逻辑。
        val drawerBtnNew = findViewById<View>(R.id.drawer_btn_new)
        // 长按 = 导入会话，与主列表 FAB 同义（单击仍是新建）。
        //
        // 为什么抽屉里也要有：抽屉模式下列表整体搬进抽屉、主界面直接进聊天窗口，
        // 主列表那个 fabNew 用户根本看不到 —— 此前只有它绑了长按，抽屉的 + 长按无反应。
        // 先关抽屉再触发：导入在 DeepSeek 后端会被拒绝并弹 LENGTH_LONG 提示，
        // 抽屉开着时提示容易被盖住/位置尴尬。
        drawerBtnNew.setOnLongClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            if (::fragments.isInitialized) {
                // 同单击：必须先切到会话页，否则 Fragment 处于 hide 状态，
                // 文件选择器回来后即使导入成功，用户也看不到任何变化。
                switchToTab(0)
                (fragments.getOrNull(0) as? SessionFragment)?.importSessionFromDrawer()
            }
            true
        }
        drawerBtnNew.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            // fragments 是 lateinit 且在本段代码之后才赋值；点击发生在运行时，
            // 正常情况下已就绪。加 isInitialized 守卫避免极端时序下抛异常。
            if (::fragments.isInitialized) {
                // 必须先切到会话页再新建：抽屉是**全局**导航，从任意页签（浏览器/待办/工具…）
                // 划出都能点到这个按钮。不切页签的话，newSessionFromDrawer 只在
                // SessionFragment 内部把 windowLayout 置为 VISIBLE，而该 Fragment 此刻是
                // hide 状态（switchToTab 用的是 show/hide，视图不重建）——于是会话确实建好了、
                // WebView 也加载了，用户却**看不到任何变化**，表现为「点了没反应」。
                // 抽屉里的会话条目点击已有同样处理（见下方 onClick 的 switchToTab(0)），
                // 这里必须对齐，否则两个入口行为不一致。
                switchToTab(0)
                (fragments.getOrNull(0) as? SessionFragment)?.newSessionFromDrawer()
            }
        }
        findViewById<View>(R.id.drawer_btn_refresh).setOnClickListener {
            // force：用户明确要求刷新，不受自动刷新的节流限制。
            refreshDrawerSessionList(force = true)
        }

        // === 抽屉划出 → 自动刷新会话列表 ===
        // 会话随时可能在别处变化（聊天里新建/改名/删除、流结束后自动命名），
        // 而抽屉里的历史会话是它们的**唯一入口**：每次划出都该看到当下状态，
        // 而不是上一次打开时的快照。
        //
        // 挂在 DrawerListener 而不是各个打开入口上：onDrawerOpened 覆盖全部打开路径
        // （汉堡按钮 openNavDrawer、EdgeDrawerLayout 边缘手势、DrawerLayout 自带拖拽），
        // 只挂一处就不会漏，新增入口时也不会漏改。
        // 布局里只有左侧这一个抽屉（nav_drawer，layout_gravity=start），故无需再判方向。
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                refreshDrawerSessionList(force = false)
            }
        })

        // === 抽屉底部：「更多」（工具 / 日志 / 设置）===
        findViewById<View>(R.id.drawer_more_item).setOnClickListener {
            MaterialDialogs.choose(
                context = this,
                title = getString(R.string.drawer_more),
                items = listOf("工具", "日志", "设置")
            ) { which ->
                drawerLayout.closeDrawer(GravityCompat.START)
                switchToTab(2 + which)   // 2=工具 3=日志 4=设置
            }
        }

        // === 导航模式：抽屉 / 底栏（设置里切换，默认抽屉）===
        navMode = getSharedPreferences(PREF_TAB_MODE, Context.MODE_PRIVATE)
            .getString(PREF_NAV_MODE, NAV_DRAWER) ?: NAV_DRAWER

        // === 系统窗口边距（含软键盘 IME） ===
        // 底栏为全宽、贴合屏幕底部（无侧边/底部留缝）；底部预留空间直接取底栏「真实测量高度(px)」，
        // 不再用硬编码的 96dp 估值，避免底部被顶出过大空白（之前大到能停航母）。
        // root 现在是 DrawerLayout（原 FrameLayout），类型必须跟着改——
        // findViewById<T> 的 T 是擦除的，写错类型编译期不报错，运行时才 ClassCastException。
        val rootView = drawerLayout

        // 最近一次派发的 insets 与「按 insets 重算内容区 padding」的逻辑已提升为成员
        // （lastInsets / applyContentPadding），以便 applyNavMode 在底栏显隐切换后重算。
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            applyContentPadding(insets)
            // 消费软键盘（IME）的 inset：不要让系统因 IME 自动缩小 root，
            // 否则 BottomNavigationView（layout_gravity=bottom）会被顶到键盘上方。
            // 改为由上面手动给内容区加 padding 来实现「内容上移、底栏留在原位（被键盘覆盖）」。
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            insets.inset(0, 0, 0, ime.bottom)
        }

        // 底部预留依赖 bottomNav.height，而首帧派发时它还是 0 —— 顶部用的是 systemBars.top
        // （纯 inset 值，首帧就准确），底部却依赖测量结果，这种不对称正是「顶部正常、内容贴住底栏」的由来。
        //
        // 原先只在 post 里兜底一次，且取的是 getRootWindowInsets()：视图尚未 attach 时它返回 null，
        // 兜底就静默失效，而 insets 不变也不会再派发，底部预留便永久停在 0。
        // 改为监听底栏高度变化、用缓存的 insets 重算，测量一到就修正。
        bottomNav.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                lastInsets?.let { applyContentPadding(it) }
            }
        }
        bottomNav.post { lastInsets?.let { applyContentPadding(it) } }
        // 兜底触发一次派发，保证 lastInsets 至少被填充一次
        ViewCompat.requestApplyInsets(rootView)

        // 导航模式在 insets 接线之后再应用（它内部会读 lastInsets 重算 padding）
        applyNavMode(navMode)
        // 工具栏 inset 依赖 fragments 与它们的视图，此时才就绪；
        // applyContentPadding 在 onCreate 早期跑过一次，那次 fragments 还没建好。
        lastInsets?.let { applyToolbarTopInset(it.getInsets(WindowInsetsCompat.Type.systemBars()).top) }

        // === 初始化各 Tab Fragment（确保各页面状态常驻，切 Tab 不重建）===
        // 取/建：首次新建并 add 到 nav_host；重建时从 FragmentManager 取回系统已恢复的实例（按 tag），避免旋转后重复 add。
        fragments = listOf(
            supportFragmentManager.findFragmentByTag("TAB0") ?: SessionFragment(),
            supportFragmentManager.findFragmentByTag("TAB1") ?: TodoFragment(),
            supportFragmentManager.findFragmentByTag("TAB2") ?: ToolsFragment(),
            supportFragmentManager.findFragmentByTag("TAB3") ?: LogFragment(),
            supportFragmentManager.findFragmentByTag("TAB4") ?: SettingsFragment()
        )
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().apply {
                fragments.forEachIndexed { i, f -> add(R.id.nav_host, f, "TAB$i") }
            }.commit()
        }
        // 恢复当前 Tab。优先级：系统 Bundle → 进程内记忆（lastTab）→ 首启默认会话页。
        // 注意：系统在后台挂起后 relaunch Activity 时，savedInstanceState 可能整体为空
        // （MIUI 等 ROM 常见），此时必须靠进程内的 lastTab 兜底，否则会「跳回首页」。
        val restored = savedInstanceState?.getInt("currentTab", -1) ?: -1
        val remembered = lastTab
        lastTab = when {
            restored in fragments.indices -> restored
            remembered in fragments.indices -> remembered
            else -> HOME_TAB_INDEX
        }
        // currentTab 是 lastTab 的视图，后续（onSaveInstanceState / switchToTab）都基于它计算。
        applyTabVisibility(currentTab)

        // fragments 就绪后再应用一次导航模式：
        // 上面那次调用时 fragments 还是 lateinit 未初始化，SessionFragment 的汉堡按钮状态没同步到。
        applyNavMode(navMode)

        // === 抽屉会话列表：装配适配器（须在 fragments 建好之后）===
        // 适配器由 SessionFragment 提供：抽屉与主列表**同一个适配器实例**（同一份 sessions）。
        // 之前这里另写 DrawerSessionAdapter，导致条目渲染规则要维护两份（模式标签、置顶点、
        // 网页会话时间特判…），必然漂移。改为复用后，渲染规则只有一处。
        // 点击：关抽屉 → 切到会话页 → 打开该会话窗口。
        // 长按：沿用会话页的长按菜单（重命名/置顶/删除）。
        val sessionFrag = fragments.getOrNull(0) as? SessionFragment
        if (sessionFrag != null) {
            drawerSessionAdapter = sessionFrag.buildSessionAdapter(
                onClick = { session ->
                    drawerLayout.closeDrawer(GravityCompat.START)
                    switchToTab(0)
                    sessionFrag.openSessionById(session.id)
                },
                onLongPress = { session -> sessionFrag.showSessionActions(session) },
                // 抽屉窄，用紧凑条目；主列表（底栏模式）仍用卡片式 item_session。
                // 两者控件 id 相同，共用同一套适配器逻辑。
                itemLayout = R.layout.item_session_drawer
            )
            drawerSessionList.adapter = drawerSessionAdapter
            // 挂上「会话数变化」回调：SessionFragment 那边一有列表更新就走这里刷新抽屉。
            // 用回调而不是让它自己找 Activity，是因为它可能在未 attach 时更新列表。
            sessionFrag.onSessionCountChanged = { count -> onSessionListChanged(count) }
            // 归档区：同一份会话数据、同一套渲染规则，只是过滤 archived。
            // 点进去 = 只读查看（不发送、不改历史），所以点击处理与主列表不同：
            // 不走 openSessionById（那会把它当成活会话接管，后续消息会写进归档的日志）。
            drawerArchiveAdapter = sessionFrag.buildSessionAdapter(
                onClick = { session ->
                    drawerLayout.closeDrawer(GravityCompat.START)
                    switchToTab(0)
                    sessionFrag.openArchivedSession(session)
                },
                onLongPress = { session -> sessionFrag.showArchivedActions(session) },
                itemLayout = R.layout.item_session_drawer,
                archived = true,
            )
            drawerArchiveList?.adapter = drawerArchiveAdapter
            // 归档区**首次装配时**就把展开状态定下来：没有归档时点开也是空列表，
            // 标题上的计数会告诉用户有几条；这里不预先展开，保持与「默认折叠」一致。
            // 立即同步一次：数据可能早于本装配就已加载完（那时回调还没挂上），
            // 不补这一次抽屉会一直空白。
            onSessionListChanged(sessionFrag.sessionCount())
        }
    }

    // ═══════════════════════════════════════════
    //  公共方法
    // ═══════════════════════════════════════════

    /**
     * 应用已保存的主题偏好。
     *
     * 正常路径下 App.onCreate 已经设好，这里再调一次只是兜底（同值不会重复设置、
     * 也不会触发重建）。**不要**在这里做「第一次设置 → 触发 recreate」的事：
     * 那正是之前「抽屉浅底浅字、需要点进会话重建一次才正常」的成因。
     */
    private fun applyAppTheme() {
        App.applySavedNightMode(this)
    }

    /** 设置外观主题并持久化；值变化时会触发 Activity 重建以全局生效（会话状态由 SessionFragment 恢复）。 */
    fun setAppTheme(theme: String) {
        getSharedPreferences(PREF_TAB_MODE, Context.MODE_PRIVATE)
            .edit().putString(PREF_THEME, theme).apply()
        App.applyNightMode(theme)
    }

    // ═══════════════════════════════════════════
    //  内部逻辑
    // ═══════════════════════════════════════════

    /**
     * 依据当前窗口 insets 与底栏真实高度，计算内容区/浏览器容器的内边距。
     *
     * 原为 onCreate 内的局部函数；提升为成员是为了让 [applyNavMode] 在底栏显隐切换后
     * 能用同一份 insets 重算底部预留（否则底栏 GONE 后那段高度会一直占着）。
     */
    private fun applyContentPadding(insets: WindowInsetsCompat) {
        lastInsets = insets
        val systemBars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars()
                    or WindowInsetsCompat.Type.displayCutout()
        )
        // 软键盘（IME）高度：边到边模式下框架不再自动 adjustResize/adjustPan，需手动处理。
        // 仅 API 30+（已 setDecorFitsSystemWindows(false)）需要手动处理；旧版本交给框架 adjustResize。
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val imeBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ime.bottom else 0
        // 底栏先避让系统导航栏（补底部内边距），**再**读它的高度——否则读到的是加 padding
        // 之前的旧高度，内容区底部预留会偏小，内容被底栏压住一截。
        if (::bottomNav.isInitialized) {
            val want = if (navMode == NAV_BOTTOM) systemBars.bottom else 0
            if (bottomNav.paddingBottom != want) {
                bottomNav.setPadding(bottomNav.paddingLeft, bottomNav.paddingTop, bottomNav.paddingRight, want)
            }
        }
        // 底栏实际占据的高度。抽屉模式下底栏是 GONE，高度按 0 计——否则底栏刚隐藏、
        // height 尚未重测为 0 的那一帧会在底部留下假空白。
        val barHeight = if (navMode == NAV_BOTTOM) bottomNav.height else 0

        // ── 沉浸式延展 ──
        // 顶部完全铺满（padding 0）：状态栏区域由原生工具栏自己让出（applyToolbarTopInset），
        // WebView 内部则由网页用 env(safe-area-inset-*) 避让。若在这里加 top padding，
        // WebView 不贴边 → env() 恒为 0，网页那套适配反而失效。
        //
        // 底部同理：抽屉模式下完全铺满，让背景色一路延展到屏幕边缘（避免出现异色带）；
        // 底栏模式必须让出底栏高度，否则内容被底栏压住。
        // 键盘弹出时让出 IME —— IME 是遮挡而非安全区，网页感知不到，只能原生上移。
        // 底部避让只做一件事：**底栏模式让出底栏高度**；抽屉模式完全铺满。
        //
        // 为什么抽屉模式不在这里让出系统导航栏（小白条）：
        //   1. WebView 一旦被 padding 顶离屏幕底边，网页里的 env(safe-area-inset-bottom)
        //      就恒为 0，chat.html 的 #composer 避让随之失效；
        //   2. 若原生替它留白，露出的又是容器背景色（与网页背景不同）→ 一条异色带。
        // 正确分工：原生保证 WebView 贴满屏幕，避让交给网页自己（只有它能用对的背景色）。
        //
        // 键盘弹出是例外：IME 是遮挡不是安全区，网页感知不到，必须原生上移。
        val contentBottom = if (imeBottom > 0) imeBottom else barHeight
        contentContainerRef.setPadding(0, 0, 0, contentBottom)
        browserContainer.setPadding(0, 0, 0, contentBottom)
        // 原生工具栏让出状态栏（内容区已铺满，工具栏是顶部第一个原生控件）
        applyToolbarTopInset(systemBars.top)
        // 抽屉：DrawerLayout 的抽屉视图**不参与**内容区的 insets 派发，必须单独设。
        // 否则抽屉内容会顶到状态栏下面（fitsSystemWindows=false 时尤其明显）。
        //
        // 底部：抽屉模式下底栏是 GONE，需要自己让出系统导航栏；底栏模式下
        // 抽屉不可用（已锁死手势），padding 无所谓，但仍按同一规则算，保持一致。
        // 左右不设：抽屉宽度按屏幕 70% 自适应（见 applyDrawerWidth），加左右内边距会挤压条目内容。
        if (::navDrawer.isInitialized) {
            navDrawer.setPadding(0, systemBars.top, 0, systemBars.bottom)
            applyDrawerWidth()
        }
    }

    /**
     * 抽屉宽度 = 屏幕宽度 70%（自适应，取代原来的固定 290dp）。
     * 屏幕旋转 / 分屏导致宽度变化时由 applyContentPadding 再次调用。
     */
    private fun applyDrawerWidth() {
        if (!::navDrawer.isInitialized) return
        val lp = navDrawer.layoutParams ?: return
        val w = (resources.displayMetrics.widthPixels * 0.7f).toInt()
        if (w > 0 && lp.width != w) {
            lp.width = w
            navDrawer.layoutParams = lp
        }
    }

    /**
     * 给各页面顶栏补状态栏高度的顶部内边距（沉浸式布局下内容区已铺满）。
     *
     * 只处理工具栏本身，不动 Fragment 根布局——否则 WebView 又被缩回去，
     * 沉浸式延展就白做了。
     */
    private fun applyToolbarTopInset(topPx: Int) {
        if (!::fragments.isInitialized) return
        fragments.forEach { f ->
            val root = f.view ?: return@forEach
            val ids = listOf(
                // loginToolbar：未登录时屏幕上唯一的顶栏（抽屉模式下没有底栏），同样要让出状态栏
                R.id.loginToolbar, R.id.listToolbar, R.id.windowToolbar,
                R.id.todoToolbar, R.id.toolsToolbar, R.id.logToolbar,
                // 注意：从待办/工具页 push 出来的子页（团队任务、MCP、技能、记忆、终端…）
                // **不在这里**。本函数只遍历上面那个 5 个 tab 的固定列表，子页压根不在其中，
                // 写进来是死代码。子页自己调 NativePageInsets.apply(view) 补安全区。
                R.id.settingsToolbar
            )
            ids.forEach { id ->
                val tb = root.findViewById<androidx.appcompat.widget.Toolbar>(id) ?: return@forEach
                // 关键：工具栏高度是固定的 ?attr/actionBarSize（56dp），只在内部加 padding
                // 会把图标/标题挤扁甚至裁掉（表现为汉堡「消失」）。
                // 必须「高度 + topPx」并把 paddingTop 设为 topPx，才能既让出状态栏、
                // 又保持内容区 56dp 的正常高度。
                val lp = tb.layoutParams ?: return@forEach
                val wantedHeight = baseToolbarHeight + topPx
                if (lp.height != wantedHeight || tb.paddingTop != topPx) {
                    lp.height = wantedHeight
                    tb.layoutParams = lp
                    tb.setPadding(tb.paddingLeft, topPx, tb.paddingRight, tb.paddingBottom)
                }
            }
        }
    }

    /**
     * 应用导航模式：
     * - drawer：隐藏底栏（GONE，不再占高度），抽屉可用；会话页顶栏出现汉堡按钮。
     * - bottom：显示底栏，抽屉禁用（手势不再滑出，避免两套导航同时在场）。
     *
     * 两种模式共用同一套 Fragment 与 [switchToTab]，只是入口不同，因此切换不需要重建页面。
     */
    fun applyNavMode(mode: String) {
        navMode = if (mode == NAV_BOTTOM) NAV_BOTTOM else NAV_DRAWER
        val drawerMode = navMode == NAV_DRAWER
        // 底栏：GONE 而非 INVISIBLE —— 后者仍占高度
        bottomNav.visibility = if (drawerMode) View.GONE else View.VISIBLE
        // 抽屉手势：
        //   drawer 模式 → 解锁边缘滑动（DrawerLayout 自带，起手在屏幕最左/最右的窄边内即可拉出）；
        //   bottom 模式 → 锁死，避免与底栏导航双入口并存。
        //
        // 与前端判断的关系：chat.html 里的触摸逻辑是**补充**——当用户摸到可横滑的
        // 表格/代码块时主动通知原生不要开抽屉；而正常情况下用系统手势更顺手
        // （前端那套要求起手点极靠边，只靠它会出现「划不出来」）。
        drawerLayout.setDrawerLockMode(
            if (drawerMode) DrawerLayout.LOCK_MODE_UNLOCKED else DrawerLayout.LOCK_MODE_LOCKED_CLOSED
        )
        // 边缘手势：是否放行由 applyDrawerEdgeGesture 统一判定（除抽屉模式外，
        // 还要看浏览器当前是不是浏览页——那里禁用手势，入口在浏览器菜单里）。
        applyDrawerEdgeGesture()
        if (!drawerMode) drawerLayout.closeDrawer(GravityCompat.START, false)
        // 浏览器菜单的「侧边栏」入口与抽屉开关同生共死：底栏模式没有抽屉可开。
        browserMenuDrawerItem?.visibility = if (drawerMode) View.VISIBLE else View.GONE
        // 底栏显隐改变后重算内容区底部预留（applyContentPadding 读 navMode 决定 barHeight）
        if (::contentContainerRef.isInitialized) lastInsets?.let { applyContentPadding(it) }
        // 导航模式换了，抖动目标也换（底栏「会话」标签 ↔ 顶栏汉堡/返回箭头）。
        refreshNavAttentionOfSessionTab()
        // 各页顶栏汉堡按钮显隐（底栏模式下隐藏，避免「底栏 + 汉堡」双入口并存）。
        // fragments 在 onCreate 后段才初始化，故用 isInitialized 守卫
        // （onCreate 里首次调用 applyNavMode 时它还没赋值；重建/设置切换时才有值）。
        if (::fragments.isInitialized) {
            fragments.forEach { f ->
                when (f) {
                    is SessionFragment -> f.setDrawerMode(drawerMode)
                    is TodoFragment    -> f.setDrawerMode(drawerMode)
                    is ToolsFragment   -> f.setDrawerMode(drawerMode)
                    is LogFragment     -> f.setDrawerMode(drawerMode)
                    is SettingsFragment -> f.setDrawerMode(drawerMode)
                }
            }
        }
    }

    /**
     * 左边缘侧滑的统一入口：切页 / 换导航模式 / 浏览器起始页状态变化都走这里。
     *
     * 判定规则见 [shouldAllowDrawerEdgeGesture]。注意 EdgeDrawerLayout 的开关会同时
     * 关掉它自己的坐标判定与 DrawerLayout 内部 ViewDragHelper 的系统级边缘拖拽，
     * 所以这里只调一次即可，浏览页的横滑手势不会被抽屉抢走。
     */
    private fun applyDrawerEdgeGesture() {
        if (!::drawerLayout.isInitialized) return
        drawerLayout.setEdgeGestureEnabled(
            shouldAllowDrawerEdgeGesture(navMode == NAV_DRAWER, currentTab == BROWSER_TAB, browserOnHome),
        )
    }

    /**
     * 往抽屉顶部容器加一个固定导航条目（图标 + 文字）。
     *
     * 不用 NavigationView 的 menu 是因为抽屉中段是动态会话列表；这里用同一套
     * [switchToTab] 索引语义（0=会话 1=待办 2=工具 3=日志 4=设置）保持与底栏一致。
     */
    private fun addDrawerNavItem(
        parent: android.widget.LinearLayout,
        iconRes: Int,
        title: String,
        tabIndex: Int
    ) {
        val item = layoutInflater.inflate(R.layout.item_drawer_nav, parent, false)
        item.findViewById<android.widget.ImageView>(R.id.ivIcon).setImageResource(iconRes)
        item.findViewById<android.widget.TextView>(R.id.tvTitle).text = title
        item.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            switchToTab(tabIndex)
        }
        parent.addView(item)
    }

    /**
     * 刷新抽屉里的会话列表（委托 SessionFragment；抽屉与主列表共用同一份 sessions）。
     *
     * @param force 手动点刷新按钮 → true；抽屉自动划出 → false，受
     *              [DRAWER_REFRESH_MIN_INTERVAL_MS] 节流（理由见该常量注释）。
     */
    private fun refreshDrawerSessionList(force: Boolean) {
        // fragments 是 lateinit，在 onCreate 后段才赋值；抽屉可能在此之前就被划开。
        if (!::fragments.isInitialized) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && !shouldAutoRefreshDrawer(lastDrawerRefreshAt, now)) return
        lastDrawerRefreshAt = now
        // quiet：自动刷新不该用弹窗/Toast 打扰用户（详见 SessionFragment.loadSessions 的 quiet 参数）。
        (fragments.getOrNull(0) as? SessionFragment)?.refreshSessionsFromDrawer(quiet = !force)
    }

    /**
     * 会话列表变化回调（由 SessionFragment.applySessionList 调用）。
     *
     * 抽屉与主列表是两个适配器实例（同一份 sessions、同一份子 Agent 缓存），
     * 所以这里只需要让它重绘并同步空态，不必再传数据。
     *
     * 顺序上它由 applySessionList 在 refreshAgentNodes **之后**调用——抽屉重绘时
     * 缓存已经填好，否则会画出一帧没有子会话行的列表。
     */
    fun onSessionListChanged(count: Int) {
        // 增量刷新：只重绑会话行（子 Agent 行由 applyAgentNodes 自己增量刷新）。
        // 整表 notifyDataSetChanged 会重绑所有条目 → 条目脱离再挂载 →
        // ivLoading.stop() → 下次 bind start() → 8 圆点动画相位归零（抽搐）。
        // 这里只对「会话行」逐条 notifyItemChanged；但行数变化时必须先
        // notifyDataSetChanged（RecyclerView 的 mItemCount 还停在旧值，直接
        // notifyItemChanged 新下标会在布局时抛 Inconsistency detected）。
        (drawerSessionAdapter as? SessionFragment.SessionAdapter)?.let { ad ->
            ad.notifyExternalListChanged()
        }
        if (::drawerSessionEmpty.isInitialized) {
            drawerSessionEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
        }
        // 归档区：同一份数据源，随会话列表一起刷新。
        // 计数显示在标题右侧；没有归档时整块隐藏（归档入口不该常驻占地方）。
        // fragments 是 lateinit：它在 onCreate 末尾才赋值，而 onSessionListChanged 可能在
        // 那之前被调用（列表加载早于装配）。不加守卫就是一个 UninitializedPropertyAccessException，
        // 会把这个方法整个打断 —— 抽屉列表不刷新、空态不更新、归档区也不出现。
        val archived = if (::fragments.isInitialized) {
            (fragments.getOrNull(0) as? SessionFragment)?.archivedCount() ?: 0
        } else 0
        (drawerArchiveAdapter as? SessionFragment.SessionAdapter)?.let { ad ->
            ad.notifyExternalListChanged()
        }
        // 入口常显：归档区折叠时不占地方，但用户得能看见「归档」在哪。
        // 之前用 archived == 0 整块 GONE —— 从没压过缩的用户永远找不到这个入口。
        drawerArchiveSection?.visibility = View.VISIBLE
        findViewById<View?>(R.id.drawer_archive_count)?.let { tv ->
            (tv as? android.widget.TextView)?.text = if (archived > 0) "$archived" else ""
            tv.visibility = if (archived > 0) View.VISIBLE else View.GONE
        }
    }

    /**
     * 当前系统导航方式是否为**手势导航（小白条）**。
     *
     * 判据是「手势区有高度、且比导航栏本身矮」：手势机 systemGestures.bottom ≈ 24dp、
     * systemBars.bottom ≈ 24dp 左右且两者接近，而三键机手势区通常为 0（或等于整条导航栏）。
     * 更可靠的判据是设置里的字符串，但读它要 BIND 权限；这里用 insets 形状兜底，
     * 拿不准时按三键处理（多留一点只会多一点留白，少留则按钮会被压住）。
     */
    fun isGestureNav(): Boolean {
        val insets = lastInsets ?: return false
        val gestures = insets.getInsets(WindowInsetsCompat.Type.systemGestures()).bottom
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
        // 手势导航：有手势区，且导航栏总高没有明显超过它（三键机通常是手势区 0）。
        return gestures > 0 && bars <= gestures + (2 * resources.displayMetrics.density).toInt()
    }

    /**
     * 网页需要避让的底部高度（px）。
     *
     * 分三种情况，别再把它写成一个值：
     *  - **底栏模式**：返回 0 —— 底部已被底栏占住（底栏自己补了导航栏内边距），
     *    网页再避让一次就是双重留白（表现是输入区上方空一大截）；
     *  - **抽屉 + 手势导航**：小白条是悬浮在内容之上的半透明条，内容本就应该延伸进去，
     *    只需留一点点余量，否则输入区会被顶高一整条（截图里输入框下面那一大截空白）；
     *  - **抽屉 + 三键导航**：底部是实体按键栏，必须完整避让，否则发送按钮被压住。
     *
     * 早先这里只有「完整避让」一条路，手势机上于是白留了 20 多 dp；后来一度反过来
     * 一律只留 4dp，三键机上按钮就压在导航条上。两次都是因为没区分导航方式。
     */
    fun navBarBottomPx(): Int {
        if (navMode == NAV_BOTTOM) return 0
        val insets = lastInsets ?: return 0
        // 手势导航（小白条）：半透明悬浮条，内容本该延伸到它下面。
        //
        // 4px：按「物理像素」算，不是 dp —— 用户是按截图里那点像素距离提的要求。
        // 小白条画在内容之上，这点余量只是让输入框下沿离开小白条一点点，不会被压住。
        // 留 0 时输入区整个贴到底，视觉上过于拥挤。
        if (isGestureNav()) return 4   // px
        // 三键导航：底部是实体按键栏，必须完整避让，否则发送按钮被压在导航条下沿。
        return insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
    }

    /** 当前是否抽屉模式（供各页面在视图创建时查询，避免错过 applyNavMode 的通知）。 */
    fun isDrawerNavMode(): Boolean = navMode == NAV_DRAWER

    /**
     * 会话页顶栏的总高度（baseToolbarHeight + 状态栏 inset，px）。
     *
     * 会话窗口的顶栏是覆盖式（FrameLayout 叠在 WebView 上、背景透明），网页要用它给
     * #messages 让位并铺同高毛玻璃（chat.html 的 --topbar-h / #topGlass）。
     * Tabs 在 sdk 视图尚未布局时（height==0）先拿这个值兜底。
     */
    fun windowTopbarHeightPx(): Int {
        val top = lastInsets?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )?.top ?: 0
        return baseToolbarHeight + top
    }

    /** 打开侧滑抽屉（会话页顶栏汉堡按钮调用）；非抽屉模式忽略。 */
    fun openNavDrawer() {
        if (navMode == NAV_DRAWER) drawerLayout.openDrawer(GravityCompat.START)
    }

    /**
     * 关闭侧滑抽屉（抽屉里的**会话行 / 子 Agent 行**被点按时调用）。
     *
     * 为什么要单独给一个出口：抽屉里点会话条目走的是 onClick，自带 closeDrawer；
     * 而子 Agent 行走 onChildClick → openChildAgent，那条路上原本**没有**关抽屉这一步——
     * 表现为「点了子会话，抽屉还开着，会话窗口被它盖住，等于没点」。
     *
     * 只给点击用，**长按不要调**：长按弹的是对话框（独立窗口，本来就盖在抽屉之上），
     * 关掉抽屉只会让用户没法接着长按下一个。主会话的长按同样不关，保持一致。
     *
     * 非抽屉模式直接忽略（那时底栏根本没有这个面板）。
     */
    fun closeNavDrawer() {
        if (navMode == NAV_DRAWER && drawerLayout.isDrawerOpen(GravityCompat.START)) {
            drawerLayout.closeDrawer(GravityCompat.START)
        }
    }

    /**
     * 取（并缓存）底栏「会话」标签的可抖动图标，供后台会话等回答时抖动提示。
     *
     * 只在**底栏模式**返回非null：抽屉模式下底栏是 GONE（见 [applyNavMode]），
     * 抖一个不可见的视图纯属白费力气，那种情况由 Tabs 去抖顶栏的汉堡/返回箭头。
     * 菜单第 0 项固定是「会话」（见 res/menu/bottom_nav_menu.xml）。
     */
    fun bottomNavSessionIcon(): ShakeableDrawable? {
        if (!::bottomNav.isInitialized || navMode == NAV_DRAWER) return null
        val item = bottomNav.menu.getItem(0) ?: return null
        return NavAttentionShake.wrap(this, item.icon)?.also { item.icon = it }
    }

    /** 点击/底栏选中时：切换页面。仅 show/hide，不重建 Fragment；浏览器视图直接切换容器可见性。 */
    /**
     * 浏览器页面沉浸式：进入内嵌浏览器时隐藏状态栏，退出时恢复。
     *
     * 只隐藏 statusBars（状态栏），不动 navigationBars——底部导航栏是系统手势区，
     * 隐藏它会改变用户的返回/回主页操作习惯。
     *
     * BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE：隐藏后从顶部下滑可临时唤出状态栏，
     * 避免用户彻底看不到时间/电量。
     */
    private fun setBrowserStatusBarHidden(hidden: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (hidden) {
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
            // 恢复显示后重设图标亮暗：隐藏/显示会重置系统栏外观，需按当前主题重新应用
            EdgeToEdge.applySystemBarIconAppearance(window)
        }
    }

    fun switchToTab(index: Int) {
        if (index == currentTab) return
        if (index != BROWSER_TAB && (index < 0 || index >= fragments.size)) return

        val prev = currentTab
        currentTab = index

        // 通知 DrawerLayout 当前页面是否「网页自己判断手势」：
        //   聊天页（index 0）→ true。页面里有表格/代码块/长公式，只有网页知道摸到了什么，
        //                      所以由 chat.html 判断后经 ChatBridge.openNavDrawer 调桥。
        //   其余页面（待办/工具/日志/设置/内嵌浏览器）→ false，由原生直接拦截。
        //
        // 内嵌浏览器（BROWSER_TAB）为何不走网页判断：它显示的是**任意第三方网站**，
        // 我们注入不了判断脚本，只能原生按坐标处理。
        drawerLayout.setWebViewContentMode(index == 0)
        // 切页后重算边缘手势（浏览器浏览页禁滑，其它页照旧，见 applyDrawerEdgeGesture）。
        applyDrawerEdgeGesture()

        if (index == BROWSER_TAB) {
            // 全屏浏览器与浮窗互斥：进全屏前先收掉浮窗（WebView 容器交还 browser_content）
            BrowserFloatWindow.close()
            // 浏览器视图：隐藏所有 Fragment，显示 WebView 容器
            supportFragmentManager.beginTransaction().apply {
                fragments.forEach { hide(it) }
            }.commit()
            browserContainer.visibility = View.VISIBLE
            // 沉浸式：进入浏览器隐藏状态栏（退出时在 else 分支恢复）
            setBrowserStatusBarHidden(true)
        // 懒初始化 WebView（无工具调用时容器为空）+ 地址栏/主页态同步当前页
            lifecycleScope.launch {
                WebBrowser.ensureStarted(applicationContext)
                // 起始页是否显示由当前**可见**窗口的 URL 决定（原生地址栏已换成 assets/browser_home.html）。
                // 原先读 listTabs().first()：多窗口下那是池内第一个，未必是用户眼前这个。
                updateBrowserHomeState()
            }
        } else {
            // 退出浏览器视图：恢复状态栏（进入时隐藏）
            if (prev == BROWSER_TAB) setBrowserStatusBarHidden(false)
            // show/hide：Fragment 视图常驻，切走再切回不丢失状态（输入框、列表、正在流的 SSE 等）。
            // prev 可能是 BROWSER_TAB（从浏览器视图切回）：所有 Fragment 已隐藏，只 show 目标即可，避免 fragments[5] 越界
            supportFragmentManager.beginTransaction().apply {
                show(fragments[index])
                if (prev != BROWSER_TAB) hide(fragments[prev])
                if (prev == BROWSER_TAB) browserContainer.visibility = View.GONE
            }.commit()
        }

        if (index < bottomNav.menu.size()) {
            bottomNav.menu.getItem(index).isChecked = true
        }
        // 标签页切换后「当前可见的导航入口」变了（会话页 ↔ 工具/日志/设置页），
        // 重新推导一次抖动目标，否则会对着一张不可见的图持续抖。
        refreshNavAttentionOfSessionTab()
    }

    /** 让会话页重新推导「后台会话等回答」的抖动目标（切标签页 / 换导航模式后调用）。 */
    private fun refreshNavAttentionOfSessionTab() {
        if (isFinishing || isDestroyed) return
        val sessionTab = supportFragmentManager.findFragmentById(R.id.nav_host)
            ?.let { it as? SessionFragment }
            ?: return
        sessionTab.refreshNavAttention()
    }

    /**
     * 起始页（主页）：原生地址栏整体换成 assets/browser_home.html（深色卡片式起始页），
     * 页面唯一的原生交互是 [HomeBridge]：输入内容交回原生解析，网址直接打开、其余当搜索词。
     */
    private fun setupBrowserHome() {
        // 起始页的显示/隐藏由 onPageChanged → updateBrowserHomeState 统一控制，这里无需额外接线。
    }

    /**
     * 确保起始页 WebView 已创建并挂进 home_overlay（幂等）。
     *
     * 懒创建 + 代码里 new WebView 的原因：冷启动时系统可能同时在恢复 Markdown 查看器这类
     * DialogFragment，两边同时构造 WebView 容易撞上「WebView 工厂未就绪」（见 onCreate 注释），
     * 所以不在 XML 里写 WebView，只在真正要显示起始页时才建。
     */
    private fun ensureHomeWeb(): WebView {
        homeWeb?.let { return it }
        val web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isVerticalScrollBarEnabled = false
        web.setBackgroundColor(HOME_PAGE_BG) // 与起始页底色一致，避免加载完成前白闪
        web.addJavascriptInterface(HomeBridge(), "McpHome")
        web.loadUrl(HOME_PAGE_URL)
        homeOverlay.addView(
            web,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        homeWeb = web
        return web
    }

    /** 起始页（browser_home.html）调用原生的唯一入口；JS 侧用 window.McpHome.go(...) 调用。 */
    inner class HomeBridge {
        /**
         * 打开侧滑抽屉（起始页左上角汉堡按钮调用）。
         * 仅抽屉模式生效 —— 底栏模式下没有抽屉可开。
         */
        /**
         * 当前是否抽屉模式。
         * 起始页据此决定左上角汉堡是否显示 —— 底栏模式下导航靠底栏，
         * 再放个汉堡就是重复入口。
         */
        @JavascriptInterface
        fun isDrawerMode(): Boolean = navMode == NAV_DRAWER

        @JavascriptInterface
        fun openDrawer() {
            runOnUiThread { openNavDrawer() }
        }

        /**
         * 提交输入内容：
         * - 带协议（http/https）→ 原样打开；
         * - 形如域名（含点、无空格）→ 补 https；
         * - 其余 → 当搜索词（Bing；换搜索引擎只改这一行）。
         */
        @JavascriptInterface
        fun go(input: String) {
            // 解析规则与 WebBrowser 会话里的起始页共用一份实现（com.mcp.browser.resolveHomeInput）
            val target = com.mcp.browser.resolveHomeInput(input) ?: return
            runOnUiThread {
                lifecycleScope.launch {
                    WebBrowser.ensureStarted(applicationContext)?.let { err ->
                        Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    WebBrowser.navigate(target, null, null)
                }
            }
        }
    }

    /**
     * 菜单在「没有 translation」时的左边缘。
     *
     * 为什么不直接用 menu.left：View 的 left 是**上一次 layout 的结果**，而我们在同一帧里
     * 反复设 translation —— 一旦某次 layout 把 translation 也算进 left（或菜单被重新布局），
     * 基准就会漂移，表现为「越拖越偏、只挪一点点」。这里直接从 layout_gravity 与 margin 反推，
     * 几何关系是确定的、与当前状态无关。
     */
    private fun menuBaseLeft(menu: View, container: View): Int {
        val lp = menu.layoutParams as? FrameLayout.LayoutParams
        val gravity = lp?.gravity ?: (android.view.Gravity.BOTTOM or android.view.Gravity.END)
        val marginEnd = lp?.marginEnd ?: 0
        return if ((gravity and android.view.Gravity.END) != 0) container.width - marginEnd - menu.width
        else if ((gravity and android.view.Gravity.CENTER_HORIZONTAL) != 0) (container.width - menu.width) / 2
        else lp?.marginStart ?: 0
    }

    /** 菜单在「没有 translation」时的上边缘（同上，按 layout_gravity 反推）。 */
    private fun menuBaseTop(menu: View, container: View): Int {
        val lp = menu.layoutParams as? FrameLayout.LayoutParams
        val gravity = lp?.gravity ?: (android.view.Gravity.BOTTOM or android.view.Gravity.END)
        val marginBottom = lp?.bottomMargin ?: 0
        return if ((gravity and android.view.Gravity.BOTTOM) != 0) container.height - marginBottom - menu.height
        else if ((gravity and android.view.Gravity.CENTER_VERTICAL) != 0) (container.height - menu.height) / 2
        else lp?.topMargin ?: 0
    }

    /**
     * 把菜单摆到 FAB 上方并夹在容器内。
     *
     * 为什么不能固定右下角：FAB 是可拖动的（用户把它挪到顺手的位置），菜单却永远从
     * 右下角弹出，两者就成了互不相干的两块浮层 —— 手指在左上，眼睛得跑到右下找菜单。
     *
     * 摆放规则：
     *  - 垂直：优先贴 FAB 上方 12dp；上方放不下时翻到 FAB 下方；
     *  - 水平：菜单右边缘对齐 FAB 右边缘，再夹进容器留白内（不越界）；
     *  - 都用 translationX/Y 表达，不改 layoutParams —— FAB 本身也是这么定位的，
     *    两套坐标混用会出现「拖一次就漂移」。
     */
    private fun positionMenuAboveFab(menu: View, fab: View, container: View) {
        val gap = (12 * resources.displayMetrics.density).toInt()
        val margin = (8 * resources.displayMetrics.density).toInt()
        // 先量一次：首次展开时 menu 还没测过，width/height 为 0，直接算会摆错位置。
        if (menu.width == 0 || menu.height == 0) {
            menu.measure(
                View.MeasureSpec.makeMeasureSpec(container.width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(container.height, View.MeasureSpec.AT_MOST),
            )
            menu.layout(0, 0, menu.measuredWidth, menu.measuredHeight)
        }
        //
        // 用**绝对坐标**换算，而不是「当前 left + 偏移」。
        //
        // 菜单在布局里是 layout_gravity="bottom|end"，它开局就带着一段由 gravity 算出的
        // left/top；再加上 translation 才是实际位置。旧实现拿 menu.left 当基准去凑目标，
        // 那个基准本身还含着上一次的 translation 影响，于是「拖了很远、菜单只挪一点点」——
        // 现象就是用户说的「不跟随」。这里改成：先求目标绝对位置，再减去布局位置得到 translation。
        //
        // FAB 同理：它也是 bottom|end，实际右边缘 = 容器宽 - marginEnd + translationX（负数）。
        val fabRight = (container.width - fab.translationX).toInt()
        val fabTop = (container.height - fab.translationY - fab.height).toInt()
        val fabBottom = (container.height - fab.translationY).toInt()

        // 水平：菜单右边缘对齐 FAB 右边缘，夹进容器留白内。
        val maxLeft = (container.width - menu.width - margin).coerceAtLeast(margin)
        val targetLeft = (fabRight - menu.width).coerceIn(margin, maxLeft)
        //
        // 关键：translation 是**相对布局位置**的偏移。布局位置（menu.left）里已经含了
        // gravity 与 margin，所以这里必须每次都用「当前 left」反推，而不能累积上次的值。
        // 用 translationX 表达而不是改 layoutParams：与 FAB 一致，混用两套坐标会漂移。
        menu.translationX = (targetLeft - menuBaseLeft(menu, container)).toFloat()

        // 垂直：优先上方；放不下则落到下方（并保证不超底边）。
        val aboveTop = fabTop - menu.height - gap
        val maxTop = (container.height - menu.height - margin).coerceAtLeast(margin)
        val targetTop = if (aboveTop >= margin) aboveTop
            else (fabBottom + gap).coerceAtMost(maxTop)
        menu.translationY = (targetTop - menuBaseTop(menu, container)).toFloat()
    }


    /** 浏览器可拖动 FAB + 展开菜单（后退/前进/刷新/窗口切换/开发者工具/回到起始页）。 */
    private fun setupBrowserFab() {
        val fab = findViewById<FloatingActionButton>(R.id.browser_fab)
        val menu = findViewById<View>(R.id.browser_menu)
        val container = findViewById<FrameLayout>(R.id.browser_content)
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        // ── 可拖动 FAB：拖动移动位置；原地点击展开/收起菜单 ──
        var downX = 0f
        var downY = 0f
        var origX = 0f
        var origY = 0f
        fab.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    origX = fab.translationX
                    origY = fab.translationY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    // 边界限制（初始位置在容器右下角，translation 为相对偏移）
                    val m = (16 * resources.displayMetrics.density).toInt()
                    val maxX = (container.width - fab.width - m).coerceAtLeast(0)
                    val maxY = (container.height - fab.height - m).coerceAtLeast(0)
                    fab.translationX = (origX + dx).coerceIn(-maxX.toFloat(), 0f)
                    fab.translationY = (origY + dy).coerceIn(-maxY.toFloat(), 0f)
                    // 菜单开着就实时跟手：否则拖到一半时菜单停在原地，看上去像两块无关的浮层。
                    if (menu.visibility == View.VISIBLE) positionMenuAboveFab(menu, fab, container)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dist = kotlin.math.hypot(event.rawX - downX, event.rawY - downY)
                    if (dist < touchSlop) {
                        if (menu.visibility == View.VISIBLE) {
                            menu.visibility = View.GONE
                        } else {
                            positionMenuAboveFab(menu, fab, container)
                            menu.visibility = View.VISIBLE
                        }
                    }
                    true
                }
                else -> false
            }
        }

        // 统一执行浏览器操作（suspend），并收起菜单
        fun runBrowser(block: suspend () -> Unit) {
            lifecycleScope.launch {
                WebBrowser.ensureStarted(applicationContext)?.let { return@launch }
                block()
            }
            menu.visibility = View.GONE
        }

        menu.findViewById<View>(R.id.menu_back).setOnClickListener {
            runBrowser { WebBrowser.history("back", null, null) }
        }
        menu.findViewById<View>(R.id.menu_forward).setOnClickListener {
            runBrowser { WebBrowser.history("forward", null, null) }
        }
        menu.findViewById<View>(R.id.menu_reload).setOnClickListener {
            runBrowser { WebBrowser.reload(null, null) }
        }
        menu.findViewById<View>(R.id.menu_home).setOnClickListener {
            runBrowser { WebBrowser.navigate("about:blank", null, null) }
        }

        // 侧边栏入口：浏览页禁掉了左边缘侧滑（网页横滑优先），导航改由这里显式发起。
        // 底栏模式下没有抽屉可开，按钮隐藏（显隐由 applyNavMode 维护）。
        menu.findViewById<View>(R.id.menu_drawer).apply {
            visibility = if (navMode == NAV_DRAWER) View.VISIBLE else View.GONE
            setOnClickListener {
                menu.visibility = View.GONE
                openNavDrawer()
            }
        }

        // 自动化窗口：把 Web 自动化会话弹成专属浮窗（独立会话，不影响当前浏览）
        menu.findViewById<View>(R.id.menu_automation).setOnClickListener {
            menu.visibility = View.GONE
            popOutAutomationWindow()
        }

        // 窗口切换：列出所有会话供选择
        menu.findViewById<View>(R.id.menu_windows).setOnClickListener {
            lifecycleScope.launch {
                WebBrowser.ensureStarted(applicationContext)?.let { return@launch }
                val tabs = WebBrowser.listTabs()
                menu.visibility = View.GONE
                if (tabs.isEmpty()) {
                    Toast.makeText(this@MainActivity, "当前没有窗口", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val names = tabs.map { "[${it.index}] ${it.title.ifEmpty { it.url }}" }
                MaterialDialogs.choose(
                    context = this@MainActivity,
                    title = "窗口切换",
                    items = names,
                ) { which -> WebBrowser.switchSession(which) }
            }
        }

        // 开发者工具：打开/收起 Eruda 调试面板。
        // 用户与 AI 都能开关抓包注入（AI 走 browser_devtools）；用户点这个入口 = 明确要抓包，
        // 所以会开启注入并展开面板，长按则关闭注入。标签实时反映当前状态，避免"点了没反应"。
        val devBtn = menu.findViewById<View>(R.id.menu_devtools)
        val devDot = menu.findViewById<View>(R.id.menu_devtools_dot)
        var panelVisible = false
        // 状态圆点取代原来的「（开启抓包）」后缀：后缀会让行宽抖动，
        // 而抓包是持续状态，用一个小圆点表达比改文案更安静也更好扫。
        fun updateDevLabel() {
            devDot.visibility = if (WebBrowser.devToolsEnabled) View.VISIBLE else View.GONE
        }
        updateDevLabel()
        devBtn.setOnClickListener {
            menu.visibility = View.GONE
            if (!WebBrowser.devToolsEnabled) {
                WebBrowser.setDevToolsEnabled(true)
                panelVisible = true
                updateDevLabel()
                WebBrowser.showDevToolsPanel(true)
                Toast.makeText(
                    this@MainActivity,
                    "已开启抓包并展开开发者工具面板（长按此按钮可关闭抓包）",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            panelVisible = !panelVisible
            updateDevLabel()
            WebBrowser.showDevToolsPanel(panelVisible)
            Toast.makeText(
                this@MainActivity,
                if (panelVisible) "已打开开发者工具面板" else "已收起开发者工具面板",
                Toast.LENGTH_SHORT
            ).show()
        }
        devBtn.setOnLongClickListener {
            menu.visibility = View.GONE
            WebBrowser.setDevToolsEnabled(false)
            panelVisible = false
            updateDevLabel()
            Toast.makeText(
                this@MainActivity,
                "已关闭抓包注入（刷新页面后恢复干净加载）",
                Toast.LENGTH_LONG
            ).show()
            true
        }
        updateDevLabel()
    }

    /** 切换主页态/浏览态：起始页（about:blank / 空 URL）显示 HTML 起始页，浏览页隐藏（页面全屏）。 */
    private fun updateBrowserHomeState() {
        // 事实源是「当前**可见**会话」，不是回调参数、也不是池内第一个（见 WebBrowser.visibleUrl）。
        val url = WebBrowser.visibleUrl()
        val isHome = url.isBlank() || url.startsWith("about:")
        if (isHome) ensureHomeWeb()
        homeOverlay.visibility = if (isHome) View.VISIBLE else View.GONE
        // 起始页 ↔ 浏览页切换要跟着换边缘手势（浏览页禁滑），故同步状态并重算。
        browserOnHome = isHome
        applyDrawerEdgeGesture()
    }

    /** 统一设置各 Tab 可见性（activity 创建 / 重建后调用），并同步底栏选中态。 */
    private fun applyTabVisibility(active: Int) {
        currentTab = active
        if (::drawerLayout.isInitialized) {
            // 只有聊天页（0）交由网页判断手势；其余含内嵌浏览器均由原生拦截
            drawerLayout.setWebViewContentMode(active == 0)
        }
        applyDrawerEdgeGesture()
        if (active == BROWSER_TAB) {
            supportFragmentManager.beginTransaction().apply {
                fragments.forEach { hide(it) }
            }.commit()
            browserContainer.visibility = View.VISIBLE
        } else {
            if (active < 0 || active >= fragments.size) return
            browserContainer.visibility = View.GONE
            supportFragmentManager.beginTransaction().apply {
                fragments.forEachIndexed { i, f ->
                    if (i == active) show(f) else hide(f)
                }
            }.commit()
        }

        // 浏览器视图时无底栏选中项（浏览器不在底栏 5 项中），其余 Tab 同步高亮
        if (active < bottomNav.menu.size()) {
            bottomNav.menu.getItem(active).isChecked = true
        }
    }

    // ───────────────────────── 浏览器浮窗（长按会话窗口的浏览器入口弹出） ─────────────────────────

    /**
     * 长按会话窗口标题栏的浏览器入口：把内嵌浏览器弹成可拖拽浮窗。
     * 有悬浮窗权限 → 系统级浮窗（可盖在其他 App 之上）；无权限 → 自动降级为应用内小窗。
     */
    fun popOutBrowser() {
        if (BrowserFloatWindow.isShowing) {
            restoreBrowserFromFloat()
            return
        }
        lifecycleScope.launch {
            WebBrowser.ensureStarted(applicationContext)?.let { err ->
                Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                return@launch
            }
            val tip = BrowserFloatWindow.show(this@MainActivity) { restoreBrowserFromFloat() }
            when {
                tip == null -> Toast.makeText(
                    this@MainActivity,
                    getString(R.string.float_browser_open_tip),
                    Toast.LENGTH_SHORT
                ).show()

                // 没有悬浮窗权限：已降级为应用内小窗，用对话框给一条明确的开启路径
                !OverlayPermission.granted(this@MainActivity) -> MaterialDialogs.confirm(
                    context = this@MainActivity,
                    title = getString(R.string.float_browser_perm_title),
                    message = tip,
                    confirmText = getString(R.string.float_browser_perm_go),
                    cancelText = getString(R.string.float_browser_perm_later),
                    onConfirm = { OverlayPermission.request(this@MainActivity) }
                )

                // 有权限但打开失败等其它提示
                else -> Toast.makeText(this@MainActivity, tip, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 弹出 Web 自动化专属浮窗：显示模型正在操作的页面。
     *
     * 与普通浮窗的关键区别：搬运的是 AUTOMATION 会话（独立 WebView），
     * 因此不会打断/覆盖用户当前在浏览器 Tab 看的页面；反之亦然。
     * 主要用于观察自动化进度、或在该页面里手动登录站点。
     */
    /**
     * 确保自动化浮窗已显示（**不 toggle**）。
     *
     * 会话页点「网页会话」时用：那里只关心"把站点切到那条会话"，不能因为浮窗已显示就把它收掉。
     */
    fun showAutomationWindow() {
        if (!BrowserFloatWindow.isAutomationShowing) popOutAutomationWindow()
    }

    fun popOutAutomationWindow() {
        // 已显示时再点 = 收起（与普通浮窗的 toggle 语义一致），
        // 这样「关掉后想再打开」不会卡死在「已在显示」的提示上。
        if (BrowserFloatWindow.isAutomationShowing) {
            BrowserFloatWindow.closeAutomation()
            return
        }
        lifecycleScope.launch {
            val waCfg = AuthPrefs(this@MainActivity).getWebAutomationConfig()
            // UA 模式放在最前面：它是**全局**的，先应用就能让随后新建的会话直接用正确 UA，
            // 不必"先建再 reload"。旧实现是异步销毁旧会话等重建，且排在导航之后，
            // 结果下一次导航仍用旧 UA（用户看到的就是"开关没影响 UA"）。
            WebBrowser.setDesktopUaMode(waCfg.desktopMode)
            // 顺序很重要：**先弹浮窗**（showAutomation 内部会 attachAutomationContainer），
            // 再建自动化会话。反过来会在没有容器时创建 WebView——部分 ROM 上 loadUrl 静默无回调，
            // 表现就是"自动化打不开/一直加载中"。
            val floatTip = BrowserFloatWindow.showAutomation(this@MainActivity) {
                // 自动化浮窗的「回全屏」：切到浏览器 Tab 看自动化页面
                switchToTab(BROWSER_TAB)
            }
            WebBrowser.ensureAutomationStarted(applicationContext)?.let { err ->
                Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                return@launch
            }
            // 再导航到配置的站点：自动化会话刚创建时是空白页，
            // 用户需要看到站点界面才能登录（这是该后端能工作的前提）。
            // 只在**不在该站点上**时才导航（按 scheme+host 判断，不比路径）——
            // 会话页 URL 随选中会话变化，按前缀比会把用户从选定的会话里踢回新会话页。
            val siteUrl = waCfg.siteUrl
            if (siteUrl.isNotBlank()) {
                if (!WebBrowser.automationOnSite(siteUrl)) {
                    WebBrowser.navigateAutomation(siteUrl)
                }
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "未配置站点地址，请到「设置 → LLM 后端 → Web 自动化」填写",
                    Toast.LENGTH_LONG,
                ).show()
            }
            if (floatTip != null) Toast.makeText(this@MainActivity, floatTip, Toast.LENGTH_LONG).show()
        }
    }

    /** 浮窗「回全屏」：收掉浮窗（WebView 交还 browser_content）并切到浏览器 Tab。 */
    fun restoreBrowserFromFloat() {
        BrowserFloatWindow.close()
        switchToTab(BROWSER_TAB)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        android.util.Log.i("MCP_LIFE", "MainActivity.onSaveInstanceState pid=$PROCESS_PID tab=$currentTab", Throwable("MCP_LIFE"))
        // 保存当前 Tab，重建（如旋转）后由 onCreate 恢复，配合 add+show/hide 保留各页面状态
        outState.putInt("currentTab", currentTab)
    }

    /**
     * 配置变更（旋转 / 深色模式 / 分辨率 / 分屏 / 语言…）不再重建 Activity。
     *
     * 系统默认行为是 destroy + recreate：WebView 会被销毁，前端页面、输入框、滚动位置全部丢失，
     * 且每次重建都要重新加载 chat.html——对长会话是灾难（也放大了内存压力）。
     * Manifest 已声明对应 configChanges，这里只需把变化交给视图层自行适配。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        android.util.Log.i("MCP_LIFE", "MainActivity.onConfigurationChanged pid=$PROCESS_PID tab=$currentTab", Throwable("MCP_LIFE"))
        // 系统栏图标明暗跟随主题，不需要重建即可生效
        runCatching { com.mcp.EdgeToEdge.applySystemBarIconAppearance(window) }
    }

    override fun onDestroy() {
        super.onDestroy()
        android.util.Log.w("MCP_LIFE", "MainActivity.onDestroy pid=$PROCESS_PID isFinishing=$isFinishing isChangingConfigurations=$isChangingConfigurations", Throwable("MCP_LIFE"))
        // 应用内浮窗随 Activity 一起消失；系统级浮窗继续存活（这正是它存在的意义）
        BrowserFloatWindow.onActivityDestroyed(this, isFinishing)
        WebBrowser.onPageChanged = null
        WebBrowser.onVisibleSessionChanged = null
        // 起始页 WebView 是 Activity 自己 new 的，不销毁就随每次重建泄漏（它还持有 McpHome 桥）
        homeWeb?.let { w ->
            runCatching { homeOverlay.removeView(w) }
            runCatching { w.destroy() }
        }
        homeWeb = null
        // 真正退出（用户返回/结束）时释放进程级浏览器资源；重建（配置变更、系统 relaunch）必须保留会话。
        // 判定必须排除 isChangingConfigurations：部分 ROM 的 relaunch 路径会把 isFinishing 置 true，
        // 单看 isFinishing 会把前端 WebView 一起 destroy，导致「挂后台回来页面没了」。
        // 但有浮窗存活时**不能**销毁——系统级浮窗不随 Activity 销毁，WebView 被 destroy 后浮窗会永久空白，
        // 且 container/appContext 被清空后浮窗的兜底导航会抛「未初始化」。
        val reallyExiting = isFinishing && !isChangingConfigurations
        if (reallyExiting && !BrowserFloatWindow.isNormalShowing && !BrowserFloatWindow.isAutomationShowing) {
            WebBrowser.destroy()
        }
    }

}
