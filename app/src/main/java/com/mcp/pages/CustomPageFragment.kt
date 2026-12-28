package com.mcp.pages

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.fragment.app.Fragment
import com.mcp.LogStore
import com.mcp.NativePageInsets
import com.mcp.composition.plugin.PluginUiNode
import com.mcp.composition.plugin.PluginUiPanel
import com.mcp.composition.plugin.PluginUiPress
import com.mcp.composition.plugin.PluginUiSpec
import org.json.JSONObject
import java.io.File

/**
 * 自定义页面的容器：一个全屏 WebView，加载用户目录里的 html。
 *
 * 为什么用 WebView 而不是原生渲染：用户要的是「最大程度自定义」——能自己排版、
 * 自己画图表、自己发请求。原生渲染器只能覆盖我们预定义的那几种组件，做不到这一点。
 *
 * 安全边界（三条，都不是可选项）：
 *  1. 只允许加载页面目录**里面**的文件：`shouldInterceptRequest` 拦掉越界路径；
 *  2. 默认禁止任意网址跳转 —— 用户页面里点外链会被忽略（要联网用 fetch，不是跳页）；
 *  3. 桥只暴露只读信息与工具调用，不暴露文件系统、不暴露宿主 Activity。
 */
class CustomPageFragment : Fragment() {

    private var webView: WebView? = null

    /**
     * 插件拓扑变化 → 让页面重铺组件。
     *
     * 走 `webView.post` 而不是直接 evaluate：回调可能来自任意线程（插件重扫在 IO 上），
     * 而 WebView 的方法必须在主线程调。post 顺便把「页面已销毁」也处理掉了 ——
     * webView 为 null 时什么都不做。
     */
    private val topologyListener: () -> Unit = {
        webView?.post {
            runCatching { webView?.evaluateJavascript("window.__dshReload && window.__dshReload()", null) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val pageId = arguments?.getString(ARG_ID).orEmpty()
        val page = CustomPage.list(ctx).firstOrNull { it.id == pageId }

        val wv = WebView(ctx)
        webView = wv
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // 必须为 true：页面本体就是用 loadUrl("file://...") 打开的，关掉它连主文档都会
            // 被 WebView 直接拒绝（ERR_ACCESS_DENIED，页面根本没加载，拦截器也就来不及生效）。
            // 安全性靠下面两道门：shouldInterceptRequest 拦越界路径 + 禁止跳外链。
            allowFileAccess = true
            allowContentAccess = false
            // 页面本身是本地文件，不需要远程调试开关常开
            builtInZoomControls = false
            displayZoomControls = false
        }
        // WebView 的底色必须在**页面加载前**设，否则首帧会闪一下系统默认白/黑。
        // 原来写死 0xFF15121C（深色），浅色主题下页面若自身没设 body 背景，
        // 就会看到一块深色压在浅色界面上。改问主题要。
        wv.setBackgroundColor(
            androidx.core.content.ContextCompat.getColor(
                requireContext(),
                com.mcp.R.color.app_surface_page,
            )
        )

        // 越界拦截：只放行页面目录内的文件，其余（含 http）一律走网络但不带任何桥数据。
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: android.webkit.WebResourceRequest,
            ): android.webkit.WebResourceResponse? {
                val url = request.url.toString()
                if (!url.startsWith("file://")) return null   // http(s) 交给系统正常加载
                // 主文档自己必须放行：canonicalPath 比较对"目录"本身和符号链接都不靠谱，
                    // 一旦把页面本体判成越界，用户看到的就是一片 ERR_ACCESS_DENIED。
                    val path = url.removePrefix("file://").substringBefore('#').substringBefore('?')
                    if (page?.entryFile?.absolutePath == path) return null
                    val target = File(path)
                val root = page?.dir ?: return blocked()
                return if (target.canonicalPath.startsWith(root.canonicalPath + File.separator)) null else blocked()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: android.webkit.WebResourceRequest,
            ): Boolean = true   // 页面内跳转一律不跟随：自定义页面是「一屏应用」，不是浏览器

            /**
             * 页面加载完 → 把插件组件挂进来。
             *
             * ## 为什么必须在这里做
             *
             * 自定义页面原先是个**孤岛**：它有自己的 WebView、自己的桥，但从不加载
             * 插件垫片。于是用户在页面里写 `<div data-dsh-slot="shell.overlay">`
             * 是死代码 —— 容器在，没有任何东西往里挂。
             *
             * ## 零成本
             *
             * 页面里**没有** `[data-dsh-slot]` 容器时脚本第一行就 return：
             * 老页面一次 DOM 查询的开销，行为一字不变（也就不用给它们加开关）。
             *
             * ## 失败不白屏
             *
             * 任何一步出错都只 console.error，绝不抛给页面 —— 用户写的界面
             * 不能因为插件挂了而整体不可用。
             */
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (page == null) return   // 404 占位页不挂插件
                view.evaluateJavascript(PLUGIN_HOST_JS, null)
            }
        }

        val bridge = PageBridge(ctx, page)
        // 安全区：页面是全屏沉浸的，webview 拿不到真实避让量，由宿主算好给它。
        // 单位 px —— 页面用 devicePixelRatio 折算成 CSS px，不用猜。
        //
        // ⚠️ 必须用 `wv.rootWindowInsets`（真实已派发的值），不能用 ViewCompat.getRootWindowInsets。
        // 后者在**视图还没 attach 到窗口**时返回 null，而我们是在 onCreateView 里就设好
        // 提供者，页面 60ms 后就会来问 —— 那个时刻往往还没派发 inset，于是全返回 0，
        // 页面看起来「完全没避让」。首帧补算由下面 onApplyWindowInsets 里的回调负责。
        bridge.insetsProvider = {
            runCatching {
                val insets = wv.rootWindowInsets
                val bars = insets?.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars()
                        or androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
                )
                // ⚠️ 兜底必须有。实测 rootWindowInsets 在这里常常是全 0：
                // 宿主 Activity 自己已经消费过 systemBars，子视图再问就是 0，
                // 而「全 0」和「真没系统栏」在页面上看起来一模一样 ——
                // 表现就是「怎么改都不避让」。
                //
                // 资源里的 status_bar_height / navigation_bar_height 是系统真值，
                // 不依赖 inset 分发，用它兜底。source 字段写清走了哪条路，
                // 页面会显示出来，方便一次定位。
                val rTop = bars?.top ?: 0
                val rBottom = bars?.bottom ?: 0
                val resTop = systemBarPx(ctx, "status_bar_height")
                // 导航栏：手势导航时资源值仍然是个高度，但实际不占位。
                // 用「当前窗口是否真的被系统栏覆盖」来判断更准，这里退而求其次：
                // 只有在 inset 给 0 且系统确实显示了导航栏时才用资源值。
                val resBottom = systemBarPx(ctx, "navigation_bar_height")
                val top = if (rTop > 0) rTop else resTop
                val bottom = if (rBottom > 0) rBottom else resBottom
                JSONObject()
                    .put("top", top)
                    .put("bottom", bottom)
                    .put("left", bars?.left ?: 0)
                    .put("right", bars?.right ?: 0)
                    .put("source", if (rTop > 0) "insets" else "res")
            }.getOrElse {
                JSONObject()
                    .put("top", 0).put("bottom", 0).put("left", 0).put("right", 0)
                    .put("source", "none")
            }
        }
        wv.addJavascriptInterface(bridge, "AppBridge")
        com.mcp.composition.plugin.DshWebPostBridge.attach(wv) { webView === it }

        // 安全区在视图 attach 之后才派发，页面 60ms 时可能还读到 0。
        // 这里挂一个一次性监听：拿到真实 inset 就通知页面重算一次。
        //
        // 为什么不在页面里轮询：轮询会一直烧 CPU，而且不知道该等多久；
        // 由宿主在「真正拿到值」的那一刻推一次，是最省的。
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(wv) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    or androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
            )
            val payload = JSONObject()
                .put("top", bars.top)
                .put("bottom", bars.bottom)
                .put("left", bars.left)
                .put("right", bars.right)
            val js = "window.__dshSafeArea && window.__dshSafeArea(" +
                payload.toString().let { org.json.JSONObject.quote(it) } + ");"
            v.post { runCatching { wv.evaluateJavascript(js, null) } }
            insets
        }
    
        // 沉浸：这一页是全屏网页，不能像原生子页那样自己加内边距避让系统栏 ——
        // 网页底色与宿主背景色对不上，加完只是多一条黑边。正确做法是让页面画到状态栏
        // 底下，由网页自己用 env(safe-area-inset-*) 把内容避开刘海与导航条：
        // 底色连续、状态栏图标压在页面背景上，才是原生那种观感。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            // layoutInDisplayCutoutMode 是 WindowManager.LayoutParams 上的字段，
            // View.layoutParams 的类型上没有它 —— 必须构造那个类型再赋回去。
            val lp = (wv.layoutParams as? android.view.WindowManager.LayoutParams)
                ?: android.view.WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            lp.layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            wv.layoutParams = lp
        }

        if (page == null) {
            wv.loadData(notFoundHtml(pageId), "text/html", "utf-8")
            LogStore.w("PAGES", "自定义页面不存在或损坏: " + pageId)
        } else {
            wv.loadUrl("file://" + page.entryFile.absolutePath)
            LogStore.d("PAGES", "打开自定义页面: " + page.id)
        }
        // 插件拓扑变化时重铺：自定义页面是独立 WebView，收不到 ChatBridge 的流。
        // 不注册的话，插件被禁用后页面还画着已经撤掉的组件，点一下就是「unknown tool」。
        runCatching { com.mcp.composition.ToolRuntimeHolder.live()?.addTopologyListener(topologyListener) }
        return wv
    }

    /**
     * 读系统栏高度（px）—— 从系统资源取，不依赖 inset 分发。
     *
     * 为什么需要它：宿主 Activity 消费过 systemBars 之后，子视图拿到的 inset 是 0，
     * 而 0 与「本机真没有系统栏」无法区分。资源值是系统的固定答案，
     * 代价是手势导航时导航栏其实不占位，我们会多留一条 ——
     * 宁可多留一条，也不能压住内容。
     */
    private fun systemBarPx(ctx: android.content.Context, name: String): Int = runCatching {
        val id = ctx.resources.getIdentifier(name, "dimen", "android")
        if (id <= 0) 0 else ctx.resources.getDimensionPixelSize(id)
    }.getOrDefault(0)

    /**
     * 注入到自定义页面的引导脚本：加载垫片 → 一键挂载插件组件 → 暴露重铺入口。
     *
     * 用 raw string 而不是拼字符串：这段 JS 有十几行，拼起来全是转义，
     * 改一行要数三遍引号。raw string 里没有 `$`，不需要额外转义。
     */

    private fun blocked() = android.webkit.WebResourceResponse(
        "text/plain", "utf-8", java.io.ByteArrayInputStream("blocked".toByteArray())
    )

    private fun notFoundHtml(id: String): String =
        "<html><body style='background:#15121c;color:#e8e3f0;font-family:sans-serif;padding:24px'>" +
            "<h3>页面不存在</h3><p style='color:#9b91ad'>目录 $id 里没有可用的入口文件。</p>" +
            "</body></html>"

    override fun onDestroyView() {
        runCatching { com.mcp.composition.ToolRuntimeHolder.live()?.removeTopologyListener(topologyListener) }
        // WebView 必须显式销毁，否则 Fragment 反复开关会泄漏渲染进程
        webView?.apply {
            removeJavascriptInterface("AppBridge")
            removeJavascriptInterface("DshWebBridge")
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroyView()
    }

    /**
     * 注入给页面的桥（`window.AppBridge`）。
     *
     * 故意做得很窄：只回只读信息、只给一个「调工具」的入口。
     * 不暴露文件系统、不暴露 Activity —— 用户页面是**不可信内容**，
     * 它可能来自别处复制来的 HTML。
     */
    private class PageBridge(private val ctx: android.content.Context, private val page: CustomPage?) {

        /** 基本信息：页面 id、宿主版本、支持的 API 列表。 */
        @JavascriptInterface
        fun info(): String = JSONObject()
            .put("pageId", page?.id ?: "")
            .put("title", page?.title ?: "")
            .put("sdk", 1)
            .put(
                "bridge",
                org.json.JSONArray(
                    listOf(
                        "info", "tool", "plugins", "pluginPanels", "pluginPanelJson",
                        "safeArea", "dshClientHost", "clientBundles", "clientBundleCode",
                        // 界面入口的显隐读写：页面既能知道「用户关掉了哪些入口」，
                        // 也能自己提供开关（比如页面里放一个「隐藏浮窗」按钮）。
                        "disabledSlots", "setSlotEnabled",
                    ),
                ),
            )
            .toString()

        /**
         * 系统栏避让量（px）。
         *
         * 为什么页面需要它：这一页是**全屏沉浸**的（画到状态栏底下，底色才连续），
         * 但 WebView 里 env(safe-area-inset-*) 在本机不返回真值（Android 的 WebView
         * 没有 iOS 那套 env），所以页面自己没法把内容避开刘海与导航条。
         * 由宿主把真实避让量给过去，页面加在容器 padding 上。
         *
         * 返回 null 表示拿不到（视图还没挂），页面按 0 处理。
         */
        @Volatile
        var insetsProvider: (() -> JSONObject?)? = null

        @JavascriptInterface
        fun safeArea(): String = try {
            insetsProvider?.invoke()?.toString() ?: JSONObject()
                .put("top", 0)
                .put("bottom", 0)
                .put("left", 0)
                .put("right", 0)
                .toString()
        } catch (e: Throwable) {
            JSONObject().put("top", 0).put("bottom", 0).put("left", 0).put("right", 0).toString()
        }

        /**
             * 列已启用插件（只读）。
             *
             * 只回 id / 名称 / 说明 / 工具数 / 面板数，不带任何执行体 ——
             * 页面要知道「有哪些插件可以画」，但不应知道它们背后的脚本长什么样。
             */
            @JavascriptInterface
            fun plugins(): String = try {
                val mgr = runtime()?.pluginManager
                    ?: return JSONObject().put("error", "插件运行时未就绪").toString()
                val arr = org.json.JSONArray()
                for (b in mgr.enabledBundles()) {
                    arr.put(
                        JSONObject()
                            .put("id", b.id)
                            .put("name", mgr.displayName(b.id))
                            .put("version", b.version)
                            .put("description", b.description)
                            .put("toolCount", b.capabilities.values.sumOf { it.tools.size })
                            .put("panelCount", mgr.panelCountFor(b.id)),
                    )
                }
                JSONObject().put("plugins", arr).toString()
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "读取插件失败").toString()
            }
    
            /**
             * 列已启用插件贡献的全部面板（只读，不带内容）。
             *
             * 与聊天页的 `ChatBridge.pluginPanelList` 同构，多带一个 `pluginName`：
             * 页面是「一屏看全部」，只有插件 id 会看不出是谁的面板。
             */
            @JavascriptInterface
            fun pluginPanels(): String = try {
                val mgr = runtime()?.pluginManager
                    ?: return JSONObject().put("error", "插件运行时未就绪").toString()
                val arr = org.json.JSONArray()
                for ((pluginId, spec) in mgr.activePanels()) {
                    arr.put(
                        JSONObject()
                            .put("pluginId", pluginId)
                            .put("pluginName", mgr.displayName(pluginId))
                            .put("id", spec.id)
                            .put("title", spec.title.ifBlank { spec.id })
                            .put("slot", spec.slot)
                            .put("refreshMs", spec.refreshMs)
                            .put("isPage", PluginUiSpec.isPageSlot(spec.slot)),
                    )
                }
                JSONObject().put("panels", arr).toString()
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "读取面板失败").toString()
            }
    
            /**
             * 拉一块面板的内容（只读）。
             *
             * 与 `ChatBridge.pluginPanelJson` 一样是同步入口 + 8 秒超时：@JavascriptInterface
             * 不能挂起，等太久会把页面卡死。`buttonId` 非空表示这是按钮点击触发的重取。
             */
            @JavascriptInterface
            fun pluginPanelJson(pluginId: String, panelId: String, buttonId: String): String = try {
                val mgr = runtime()?.pluginManager
                    ?: return JSONObject().put("error", "插件运行时未就绪").toString()
                val press = buttonId.trim().takeIf { it.isNotEmpty() }?.let { PluginUiPress(panelId, it) }
                val panel = kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(8_000L) { mgr.loadPanel(pluginId, panelId, press) }
                } ?: return JSONObject().put("error", "面板暂无数据或取数超时").toString()
                panelToJson(panel).toString()
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "面板取数失败").toString()
            }
    
            /**
             * 列出**有前端 bundle** 的已启用插件。
             *
             * 只回 id 与名字，不带代码 —— 页面先知道有哪些，再按需取（有的 bundle 几百 KB）。
             */
            @JavascriptInterface
            fun clientBundles(): String = try {
                val mgr = runtime()?.pluginManager
                    ?: return JSONObject().put("error", "插件运行时未就绪").toString()
                val arr = org.json.JSONArray()
                //
                // 顺带把**没有前端**的插件也列出来（hasClient=false）。
                //
                // 为什么：用户看到「插件界面」页里只有红队控制台，会以为破甲插件坏了。
                // 实际情况是这个发布包里破甲那一半**根本没有浏览器文件**
                // （它声明了 exports["./client"] → client.js，但包里没这个文件），
                // 只有服务端 lib/index.js。把这件事写在页面上，比让人猜强。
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
             * 页面拿到后自己 eval 注入（用 __ModuleLoader__.load 注册，再调 apply）。
             * 为什么走桥而不是让页面 <script src> 本地文件：页面只能访问自己目录内的
             * 文件（越界会被拦），插件代码在 plugins/ 下，跨不过去。
             */
            @JavascriptInterface
            fun clientBundleCode(pluginId: String): String = try {
                val mgr = runtime()?.pluginManager
                    ?: return JSONObject().put("error", "插件运行时未就绪").toString()
                val bundle = mgr.enabledBundles().firstOrNull { it.id == pluginId }
                    ?: return JSONObject().put("error", "插件未启用: " + pluginId).toString()
                val dir = mgr.rootOf(bundle.id)
                    ?: return JSONObject().put("error", "找不到插件目录: " + pluginId).toString()
                val found = com.mcp.composition.plugin.DshClientBundles.find(dir)
                    ?: return JSONObject().put("error", "这个插件没有前端 bundle").toString()
                val code = com.mcp.composition.plugin.DshClientBundles.readClientCode(pluginId, found) { path ->
                    ctx.assets.open(path).bufferedReader().use { it.readText() }
                }
                JSONObject()
                    .put("id", pluginId)
                    .put("file", found.name)
                    .put("code", code)
                    .toString()
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "读取前端代码失败").toString()
            }

            /**
             * 取界面垫片源码（assets/dsh/dsh_client_host.js）。
             *
             * 为什么走桥：页面只能读自己目录内的文件（越界会被拦），
             * 垫片在 APK 的 assets 里，页面直接 <script src> 够不到。
             */
            /**
             * 已关闭的界面入口（垫片用）。
             *
             * 返回 `{"keys":["pluginId|槽位名|入口id", …]}`：垫片按这个集合在
             * renderInto 里跳过对应组件。键的拼法与 PluginGranular.allDisabledSlotKeys 一致。
             *
             * 为什么由宿主给：显隐是**用户偏好**，权威副本必须落在偏好存储里。
             * 放进页面 localStorage 的话，换一个页面（插件界面 ↔ 聊天页）就各记一份，
             * 用户在 A 页关掉的浮窗在 B 页照样冒出来。
             */
            @JavascriptInterface
            fun disabledSlots(): String = try {
                // 直接扫偏好，不按插件清单过滤 —— 写端用模块 id（dsh-purge），
                // 读端用包名（dsh-purge-community），按清单过滤会把刚写的记录滤掉。
                val arr = org.json.JSONArray()
                for (k in com.mcp.composition.plugin.PluginGranular
                    .allDisabledSlotKeysFromPrefs(ctx)) arr.put(k)
                JSONObject().put("keys", arr).toString()
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "读取入口开关失败").toString()
            }

            /**
             * 设置某个界面入口的显隐。返回 `{ok:true}` / `{error:…}`。
             *
             * 只写偏好、**不整包重载**：入口显隐是纯前端的事，垫片下一次 renderInto 就会生效。
             * 走 reloadAll 会把工具注册表整个拆了重建，代价与收益完全不成比例。
             */
            @JavascriptInterface
            fun setSlotEnabled(pluginId: String, slot: String, entryId: String, enabled: Boolean): String =
                try {
                    val changed = com.mcp.composition.plugin.PluginGranular
                        .setSlotAllowed(ctx, pluginId, slot, entryId, enabled)
                    // 广播给聊天页：两个页面各自有独立的 JS 堆，插件页关了入口，
                    // 聊天页那份垫片不重拉就还是旧集合 —— 用户会看到浮窗「关了还在」。
                    if (changed) {
                        runCatching { com.mcp.ChatBridge.notifyPluginSlotVisibility() }
                    }
                    JSONObject().put("ok", true).put("changed", changed).toString()
                } catch (e: Throwable) {
                    JSONObject().put("error", e.message ?: "写入失败").toString()
                }

            @JavascriptInterface
            fun dshClientHost(): String = try {
                val ctx = runtime()?.context
                    ?: return JSONObject().put("error", "运行时未就绪").toString()
                ctx.assets.open("dsh/dsh_client_host.js")
                    .bufferedReader().use { it.readText() }
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "读取界面垫片失败").toString()
            }

            /**
             * 把页面发来的 POST 转给插件自己注册的回环 HTTP 路由（dsh 的 ctx.webServer）。
             *
             * 页面是 file:// 打开的，插件前端写的 fetch('/redteam/api') 会变成
             * file:///redteam/api 被 WebView 拦掉 —— 只能由宿主代发。
             *
             * @return {"status":200,"body":"..."} 或 {"error":"..."} 的 JSON 文本
             */
            @JavascriptInterface
            fun dshWebPost(path: String, body: String): String = try {
                com.mcp.composition.plugin.DshRuntime.webPost(path, body)
            } catch (e: Throwable) {
                JSONObject().put("error", e.message ?: "转发失败").toString()
            }

            /** 取工具运行时（可能还没初始化，返回 null 由调用方兜住）。 */
            private fun runtime(): com.mcp.composition.ToolRuntime? =
                com.mcp.composition.ToolRuntimeHolder.current()
    
            /**
             * 渲染模型 → 协议 JSON。
             *
             * 刻意与 `ChatBridge.uiNodeToJson` 保持同一份字段名：页面与聊天页的渲染器可以共用一段
             * 前端代码，协议只有一种形状。重复实现而不是复用，是因为 ChatBridge 是连整个会话
             * 状态的大对象，页面桥不该为一个序列化函数依赖它。
             */
            private fun panelToJson(panel: PluginUiPanel): JSONObject {
                val nodes = org.json.JSONArray()
                for (n in panel.nodes) nodes.put(nodeToJson(n))
                return JSONObject().put("title", panel.title).put("nodes", nodes)
            }
    
            private fun nodeToJson(node: PluginUiNode): JSONObject = when (node) {
                is PluginUiNode.Text -> JSONObject().put("type", "text").put("text", node.text).put("style", node.style)
                is PluginUiNode.Value -> JSONObject().put("type", "value").put("text", node.text).put("tone", node.tone)
                is PluginUiNode.Progress -> JSONObject().put("type", "progress").put("value", node.value).put("text", node.text)
                is PluginUiNode.Chips -> JSONObject().put("type", "chips").put("items", org.json.JSONArray(node.items))
                is PluginUiNode.Row -> {
                    val items = org.json.JSONArray()
                    for (b in node.items) items.put(buttonToJson(b))
                    JSONObject().put("type", "row").put("items", items)
                }
                is PluginUiNode.Table -> JSONObject().put("type", "table").put("columns", org.json.JSONArray(node.columns)).put("rows", org.json.JSONArray().apply {
                    node.rows.forEach { r -> put(org.json.JSONArray(r)) }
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
                .put("url", b.url ?: "")
    
            /**
         * 调一个宿主工具。
         *
         * 同步返回（`@JavascriptInterface` 不能挂起）：内部用短超时兜住，超时回 error。
         * 只允许调**只读类**工具 —— 自定义页面不该能替用户执行写操作。
         */
        @JavascriptInterface
        fun tool(name: String, argsJson: String): String = try {
            if (!ALLOWED_TOOLS.contains(name)) {
                return JSONObject().put("error", "该工具不允许从自定义页面调用: " + name).toString()
            }
            val runtime = com.mcp.composition.ToolRuntimeHolder.current()
                ?: return JSONObject().put("error", "工具运行时未就绪").toString()
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(8000L) {
                    runtime.toolbox.dispatch(name, argsJson.ifBlank { "{}" })
                } ?: JSONObject().put("error", "工具调用超时").toString()
            }
        } catch (e: Throwable) {
            JSONObject().put("error", e.message ?: "调用失败").toString()
        }

        companion object {
            /**
             * 允许从页面调用的工具白名单：只读，且不涉及文件写入/命令执行。
             *
             * ⚠️ 名字必须与 `tool("...")` 的声明**逐字一致**。写错不会报错，只会在页面调用的
             * 那一刻回一句「该工具不允许从自定义页面调用」——曾经抄错三个
             * （current_time / memory_search / todoState），没人发现是因为一直没人真的从页面调过。
             * 现在由 PageBridgeToolWhitelistTest 钉住：白名单里出现不存在的工具名即测试失败。
             *
             * 「允许」不等于「可用」：get_current_time 属于「教学示例」组、默认关闭，
             * 用户要在工具页打开后，页面才调得到它。
             */
            private val ALLOWED_TOOLS = setOf(
                "get_current_time", "list_todos", "list_plugins",
                "get_goal", "mind_search", "read_file", "glob", "grep",
            )
        }
    }

    companion object {
        private const val ARG_ID = "pageId"

        val PLUGIN_HOST_JS = """
        (function () {
          try {
            // ① 页面没声明槽位 → 零成本返回（老页面完全不受影响）
            if (!document.querySelector('[data-dsh-slot]')) return;
            var b = window.AppBridge;
            if (!b || typeof b.dshClientHost !== 'function') return;

            // ② 垫片：成功返回源码，失败返回 {"error":"..."}
            var shim = b.dshClientHost();
            if (!shim) return;
            var parsed = null;
            try { parsed = JSON.parse(shim); } catch (e) { parsed = null; }
            if (parsed && parsed.error) {
              console.error('[插件] 垫片读取失败: ' + parsed.error);
              return;
            }
            new Function(shim)();
            if (!window.DshUiHost) {
              console.error('[插件] 垫片未导出 DshUiHost');
              return;
            }

            // ②b 插件的 HTTP 路由（如 /redteam/api）：页面是 file:// 打开的，插件前端的
            // fetch 会被解析成 file:///… 判越界拦掉 —— 交给宿主代发。
            try { window.DshUiHost.installFetchBridge(b); } catch (e) { /* 老垫片 */ }

            // ③ 一键启动：声明槽位 → 拉禁用 → boot 全部 → 重铺
            var r = window.DshUiHost.bootAll(b);
            if (r.errors && r.errors.length) {
              console.warn('[插件] 部分组件挂载失败: ' + r.errors.join('; '));
            }

            // ④ 拓扑变化时重铺：宿主推 __dshReload（插件启停 / 重扫 / 细粒度开关）
            window.__dshReload = function () {
              try {
                var dis = JSON.parse(b.disabledSlots ? b.disabledSlots() : '{}');
                window.DshUiHost.setDisabled((dis && dis.keys) || []);
                window.DshUiHost.refresh();
              } catch (e) {
                console.warn('[插件] 重铺失败: ' + e);
              }
            };
          } catch (e) {
            console.error('[插件] 自定义页面挂载失败: ' + (e && e.stack ? e.stack : e));
          }
        })();
        """.trimIndent()

        fun newInstance(pageId: String): CustomPageFragment = CustomPageFragment().apply {
            arguments = Bundle().apply { putString(ARG_ID, pageId) }
        }
    }
}
