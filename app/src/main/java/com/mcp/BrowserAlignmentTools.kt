package com.mcp
    
    import android.content.Context
    import com.mcp.browser.WebBrowser
    import com.mcp.toolbox.ToolDef
    import com.mcp.toolbox.tool
    import kotlinx.coroutines.Dispatchers
    import kotlinx.coroutines.withContext
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.jsonPrimitive
    
    /**
     * 对齐 browser-use 1.0 的新增工具（WebView 主引擎）。
     *
     * 为什么单独一个文件而不是塞进 [BrowserTools]：那边已经 30 个工具、单文件数百行，
     * 再往里加会让「核心动作」和「精细原子」混成一锅。这里只放**上游有、本仓库此前没有**
     * 的那几个 helper 的 WebView 实现，一一对应见 [com.mcp.browser.BrowserCapabilityMap]。
     *
     * 五个工具：
     *  - [browserAxTreeTool]   ← Accessibility.getFullAXTree（上游首选的元素定位方式）
     *  - [browserClickAtTool]  ← click_at_xy（按视口坐标点，走 WebView 真实触摸）
     *  - [browserFillTool]     ← fill_input（原生 setter + input 事件，受控组件也生效）
     *  - [browserLinkListTool] ← js("...links...")（页面链接清单）
     *  - [browserFrameTool]    ← iframe_target（列出/切入 iframe）
     *
     * ⚠️ 上游的 `cdp(Domain.method)` 在 WebView 上没有对等物：不开 adb 就没有 CDP 端点。
     * 这不是「还没做」，是「做不到」——需要底层能力时请用 browser_evaluate 直接跑页面 JS API。
     */
    fun browserAlignmentTools(context: Context): List<ToolDef> {
        val appContext = context.applicationContext
        return listOf(
            browserAxTreeTool(appContext),
            browserClickAtTool(appContext),
            browserFillTool(appContext),
            browserLinkListTool(appContext),
            browserFrameTool(appContext),
        browserRunProgramTool(appContext),
        browserCdpTool(appContext),
        )
    }
    
    /**
     * 无障碍树：给页面元素打上 role/name/坐标，用于「按语义找元素」。
     *
     * 对齐上游 `cdp("Accessibility.getFullAXTree")` 的用途（不是实现）：
     * 上游拿浏览器的原生 AX 树；WebView 没有暴露 AX 树的 API，这里用 JS 按
     * **ARIA 角色 + 可达名字**重建一棵等价物——覆盖 button/link/textbox/checkbox/
     * combobox/heading/img 等常见角色，够 agent 定位用。
     *
     * 为什么比 browser_snapshot 更值得优先用：snapshot 给的是「可交互元素编号」，
     * 编号在页面变化后失效、且大页面会截断；AX 树按 role 过滤，稳定且省 token。
     */
    private fun browserAxTreeTool(appContext: Context): ToolDef = tool("browser_ax_tree") {
        description = "读取页面的无障碍树（对齐 browser-use 的 Accessibility.getFullAXTree）：" +
            "按 ARIA 角色收集元素，返回 role / name / 中心坐标 / 是否可见。" +
            "这是**首选的元素定位方式**——比 browser_snapshot 的编号稳定（编号在页面变化后失效），" +
            "也比截图省 token。定位到目标后用 browser_click（按文本）或 browser_click_at（按坐标）操作。" +
            "注意：WebView 无原生 AX 树，这里是 JS 按 ARIA 角色重建的等价物，canvas/自绘控件覆盖不到。"
        string("role") {
            description = "只保留该角色：button / link / textbox / checkbox / combobox / heading / img / 留空=全部"
            required = false
        }
        integer("max") {
            description = "最多返回条数，默认 60，最大 200"
            required = false
        }
        tabParams()
        handler { args ->
            withContext(Dispatchers.IO) {
                WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
                val (tab, tabUrl) = args.tabArgs()
                val role = args["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val max = (args["max"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 60).coerceIn(1, 200)
                WebBrowser.axTree(tab, tabUrl, role, max)
            }
        }
    }
    
    /**
     * 按视口坐标点击（对齐 `click_at_xy`）。
     *
     * 与 [tool("browser_click")] 的区别：那个按选择器/编号点，遇到无法定位的元素就没辙；
     * 这个是「坐标兜底」——先从 browser_ax_tree 拿到中心坐标，再点过去。
     *
     * 实现走 JS 合成 PointerEvent 而不是 WebView.dispatchTouchEvent：后者要构造 MotionEvent、
     * 还得处理滚动偏移与缩放，容易点偏；elementFromPoint + 完整事件序列在实测中更稳。
     * 代价是 isTrusted=false，强校验站点可能拒绝——这种情况请改用真实手势（用户自己点）。
     */
    private fun browserClickAtTool(appContext: Context): ToolDef = tool("browser_click_at") {
        description = "按视口坐标点击页面元素（对齐 browser-use 的 click_at_xy）。" +
            "典型用法：先 browser_ax_tree 拿到元素的 x/y，再点过来。" +
            "坐标是**视口坐标**（含滚动偏移），不是页面绝对坐标。" +
            "注意：合成事件 isTrusted=false，多数站点可用，强校验站点可能拒绝。"
        integer("x") { description = "视口 X 坐标（元素中心）" }
        integer("y") { description = "视口 Y 坐标（元素中心）" }
        tabParams()
        handler { args ->
            withContext(Dispatchers.IO) {
                WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
                val (tab, tabUrl) = args.tabArgs()
                val x = args["x"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?: return@withContext """{"error":"缺少 x 参数"}"""
                val y = args["y"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?: return@withContext """{"error":"缺少 y 参数"}"""
                WebBrowser.clickAt(tab, tabUrl, x, y)
            }
        }
    }
    
    /**
     * 填输入框（对齐 `fill_input`）。
     *
     * 与 [tool("browser_type")] 的区别：type 是「向当前焦点逐字输入」（触发每个键的事件，
     * 适合搜索联想框）；fill 是「一次性把值写进去」（走原生 value setter + input/change 事件），
     * 对 React/Vue 等受控组件也生效，但**不触发逐键逻辑**（自动补全列表可能不弹）。
     */
    private fun browserFillTool(appContext: Context): ToolDef = tool("browser_fill") {
        description = "把文本一次性写入输入框（对齐 browser-use 的 fill_input）：" +
            "走原生 value setter + input/change 事件，React/Vue 受控组件也生效。" +
            "与 browser_type 的区别：type 会逐字触发按键事件（适合搜索联想框），" +
            "fill 不触发逐键逻辑（自动补全可能不弹）。填完会回读 value 供核对。"
        string("selector") { description = "输入框的 CSS 选择器，如 #search、input[name=q]" }
        string("text") { description = "要写入的文本（传空串表示清空）" }
        boolean("clear_first") {
            description = "先清空再写，默认 true"
            required = false
        }
        tabParams()
        handler { args ->
            withContext(Dispatchers.IO) {
                WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
                val (tab, tabUrl) = args.tabArgs()
                val sel = args["selector"]?.jsonPrimitive?.contentOrNull
                    ?: return@withContext """{"error":"缺少 selector 参数"}"""
                val text = args["text"]?.jsonPrimitive?.contentOrNull ?: ""
                val clearFirst = args["clear_first"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: true
                WebBrowser.fillInput(tab, tabUrl, sel, text, clearFirst)
            }
        }
    }
    
    /**
     * 页面链接清单（对齐上游用 `js` 取链接的常见写法）。
     *
     * 为什么单独做工具：这是一等公民的读取需求（爬站点结构、找入口），
     * 每次都让模型手写一段 DOM 遍历 JS 既费 token 又容易写错。
     */
    private fun browserLinkListTool(appContext: Context): ToolDef = tool("browser_links") {
        description = "列出页面上的链接（标题 + href + 是否外链），可按文本或域名过滤。" +
            "适合「这个站点有哪些入口」「找某个功能的入口链接」这类任务，比让模型手写 JS 更省事。"
        string("filter") {
            description = "过滤词：匹配链接文本或 href（不区分大小写），留空=全部"
            required = false
        }
        integer("max") {
            description = "最多返回条数，默认 60，最大 300"
            required = false
        }
        boolean("external_only") {
            description = "只返回外链（跨域名），默认 false"
            required = false
        }
        tabParams()
        handler { args ->
            withContext(Dispatchers.IO) {
                WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
                val (tab, tabUrl) = args.tabArgs()
                val filter = args["filter"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val max = (args["max"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 60).coerceIn(1, 300)
                val extOnly = args["external_only"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
                WebBrowser.linkList(tab, tabUrl, filter, max, extOnly)
            }
        }
    }
    
    /**
     * iframe 列表与切换（对齐 `iframe_target`）。
     *
     * 为什么值得单独做：iframe 里的元素用普通选择器找不到，模型会反复试错。
     * 这里先列清楚有几个 iframe、各自 src/尺寸，再按需切进指定那个。
     * 跨源 iframe 的 DOM 访问会被浏览器拒绝——本工具会明确报出这个限制，不让模型猜。
     */
    private fun browserFrameTool(appContext: Context): ToolDef = tool("browser_frame") {
        description = "列出页面里的 iframe（src / 尺寸 / 是否同源）或切进指定 iframe 执行后续操作。" +
            "iframe 内的元素用普通选择器找不到，先 list 看清楚再 target。" +
            "跨源 iframe 的 DOM 访问会被浏览器拒绝，此时只能对其坐标操作（browser_click_at）。"
        string("action") {
            description = "list（默认，列 iframe）/ target（切进指定 iframe，后续 evaluate 在其上下文执行）"
            enumValues = listOf("list", "target")
            default("list")
        }
        string("target") {
            description = "action=target 时的目标：iframe 的 CSS 选择器或 src 片段"
            required = false
        }
        tabParams()
        handler { args ->
            withContext(Dispatchers.IO) {
                WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
                val (tab, tabUrl) = args.tabArgs()
                val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "list"
                val target = args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
                WebBrowser.frames(tab, tabUrl, action, target)
            }
        }
    }

/**
 * 在页面里跑一段 JS 程序（对齐 browser-use 的持久 REPL）。
 *
 * 为什么它是「便利性对齐」的关键：逐个工具调用时「滚动 10 次、每次收集条目」要 20 次往返；
 * 这里一次调用写完循环，变量还能跨调用留着（window.__mcpState）。
 */
private fun browserRunProgramTool(appContext: Context): ToolDef = tool("browser_run_program") {
    description = "在**页面上下文**里跑一段 JS 程序，可循环、可等待、可把中间变量存到 window.__mcpState 跨调用复用。" +
        "页面里预装了原语 window.__mcp：scroll(dy,dx) / clickAt(x,y) / find(selOrText) / fill(sel,text,clearFirst) /" +
        " ax(role) / info() / state（可存的变量袋）。" +
        "这让「滚 10 次每次收集条目」这类任务一次调用完成，不必模型来回 20 次。" +
        "写法：函数体，最后 return 一个可 JSON 化的值。例：" +
        " var out=[]; for(var i=0;i<10;i++){ __mcp.scroll(800); out.push(__mcp.info().sy); } return out;" +
        "注意：页面跳转/刷新后 __mcpState 会丢（文档级），工具会自动重装原语但要重新取值；" +
        "死循环会撞超时，此时用 browser_reload 恢复。"
    string("code") {
        description = "JS 语句体（像函数体那样写），最后 return 结果"
    }
    integer("maxLen") {
        description = "返回值最多回传多少字符，默认 8000"
        required = false
    }
    tabParams()
    handler { args ->
        withContext(Dispatchers.IO) {
            val code = args["code"]?.jsonPrimitive?.contentOrNull
                ?: return@withContext """{"error":"缺少 code 参数"}"""
            val maxLen = args["maxLen"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 8000
            WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
            val (tab, tabUrl) = args.tabArgs()
            try {
                WebBrowser.runProgram(tab, tabUrl, code, maxLen)
            } catch (e: Exception) {
                "页面程序执行失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}

/**
 * 原生 CDP 调用（对齐 browser-use 的 cdp(method, **params)）。
 *
 * 为什么这个工具能存在：设备 root 后可以连 WebView 的 devtools abstract socket，
 * 由 CdpBridge 转发成本地端口，于是 App 能对**内置浏览器里的那个 WebView** 发任意 CDP 命令。
 * 与 browser_run_program 的区别：那个是注入 JS（受页面 CSP 约束、事件 isTrusted=false），
 * 这个是真正的浏览器协议层——触摸事件可信、可拦网络、可精细截图。
 */
private fun browserCdpTool(appContext: Context): ToolDef = tool("browser_cdp") {
    description = "对内置浏览器执行**原生 CDP** 命令（需要设备已 root）。" +
        "method 形如 Page.captureScreenshot / Runtime.evaluate / Network.enable / Input.dispatchTouchEvent；" +
        "params 是参数对象 JSON（可省略）。" +
        "与 browser_evaluate 的区别：这里走真协议层——能拦网络、能发 isTrusted 触摸、能拿到协议级返回。" +
        "无 root 时会明确报错，改用 browser_run_program。"
    string("method") {
        description = "CDP 方法名，如 Page.captureScreenshot"
    }
    string("params") {
        description = "参数对象 JSON 字符串，如 {\"format\":\"png\"}；无参数可省略"
        required = false
    }
    integer("timeout_ms") {
        description = "单条命令超时毫秒，默认 15000"
        required = false
    }
    string("target_id") {
        description = "直接指定 CDP target id（从 browser_cdp 的 method=Target.getTargets 里取）；留空自动匹配当前页面"
        required = false
    }
    tabParams()
    handler { args ->
        withContext(Dispatchers.IO) {
            val method = args["method"]?.jsonPrimitive?.contentOrNull
                ?: return@withContext """{"error":"缺少 method 参数"}"""
            val params = args["params"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val timeout = args["timeout_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 15_000L
            WebBrowser.ensureStarted(appContext)?.let { return@withContext "浏览器不可用：$it" }
            val (tab, tabUrl) = args.tabArgs()
            try {
                val explicit = args["target_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                WebBrowser.cdpDirect(tab, tabUrl, method, params, timeout, explicit)
            } catch (e: Exception) {
                "CDP 调用失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}
