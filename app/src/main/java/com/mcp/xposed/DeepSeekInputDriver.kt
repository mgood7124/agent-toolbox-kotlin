package com.mcp.xposed

import android.content.res.Resources
import android.provider.Settings
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.util.Log
import java.lang.ref.WeakReference
import kotlin.math.sin

/**
 * 把主 App 返回的文本**写回官方 DeepSeek 的输入框并发送**。
 *
 * 输入框是原生 `CustomEditText`（Compose 里用 AndroidView 嵌的 EditText），
 * 所以写入走 `Editable.replace` 而不是 `TextView.setText` —— 前者会触发 TextWatcher，
 * Compose 的 `TextFieldValue` 才能同步更新；只调 setText 有时界面变了但 state 没变，
 * 点发送会发出旧内容甚至空内容。
 *
 * 发送按钮是 Compose 绘制的，**没有独立 View**，`performClick()` 找不到它。
 * 因此主路是「复用用户真实点过的发送动作」：
 * [learnInputAction] 由 DeepSeekHook 在 `ChatPageInputCapability.executeInputAction`
 * 被回调时记录 capability 与无状态 `InputAction` 单例（通常是 Send）。
 * 用户手动输入第一个任务并点发送时，模块正好学到它，之后的工具结果就走
 * 与用户点击**完全相同**的那条链路发出，不猜类名、不猜按钮坐标。
 *
 * 兜底依次为 IME 的 SEND action、TextView.onEditorAction、回车键事件。
 */
object DeepSeekInputDriver {

    private const val TAG = "XPOSED_INPUT"

    @Volatile private var cachedCapability: Any? = null
    @Volatile private var cachedSendAction: Any? = null

    /** 发光开关：由 applyGlowBranding / clearGlowBranding 置位，dispatchDraw 每帧读取。 */
    @Volatile private var glowEnabled = false
    private var paintCore: Paint? = null
    private var paintSoft: Paint? = null
    /** 语义树锚点缓存（300ms），避免每帧读语义树。 */
    @Volatile private var anchorsCache: List<ComposeTextReader.NodeAnchor> = emptyList()
    @Volatile private var allRectsCache: List<Rect> = emptyList()
    @Volatile private var anchorsAtMs = 0L
    /** framework 无障碍虚拟节点实测出的面板容器矩形（300ms 缓存）。 */
    @Volatile private var a11yPanelRect: Rect? = null

    // ── 跨焦点态 / 键盘态的面板几何复用 ──
    //
    // 官方失焦与聚焦走两套布局（见 ComposeA11yRects.pickPanelRect 逆向说明），
    // 且键盘弹起/收起会 resize 窗口、面板整体上下移动。若直接用缓存的**绝对**
    // 矩形，失焦后会错位；若某帧 a11y 节点不全就清空，又会掉回被 R8 混淆废掉
    // 的语义树兜底（旧版「没聚焦定位不到」的直接原因）。
    //
    // 面板与输入框同属一个 Column，四边相对偏移恒定，与焦点/键盘/窗口尺寸无关。
    // 因此把任意一次成功实测的 (面板矩形, 输入框矩形) 记下来，后续帧用
    // 「当前输入框四边 + 各自相对偏移」实时推导面板矩形：几何来自实测、
    // 位置跟随输入框，且自动适应输入框多行展开/收起导致的高度变化。
    @Volatile private var lastGoodPanelRect: Rect? = null
    @Volatile private var lastGoodEditRect: Rect? = null
    /** 本帧面板矩形是否由相对几何推导（快照诊断用）。 */
    @Volatile private var panelRelayout = false

    // ── 绘制指令采集：**仅诊断**，不再作为半径来源 ──
    //
    // jadx 逆向 DeepSeek 2.7.5 实证：面板背景是 `Modifier.background(color, shape)`
    // （混淆 da8.q → zi0），shape 是 RoundedCornerShape/squircle（yb9/y8a）。Compose
    // 把它转成 Outline 走 **drawPath**，从不调用 `Canvas.drawRoundRect`。因此本采集链
    // 恒 0 笔是**结构性事实**，不是「静态帧只重放显示列表」；旧版缓存到的 82.5px
    // (=22dp) 其实是界面上其他圆角 View 的指令，被错误锁定为面板半径，正是「圆角
    // 一直对不上」的根因。半径现已改用逆向真值 28dp（[PANEL_CORNER_DP]）。
    // 采集数据保留在快照里做核对，仅供诊断，绘制路径不再消费。
    /** 本帧 dispatchDraw 期间为 true。 */
    @Volatile private var collecting = false
    private val roundRects = ArrayList<RoundRectSample>(32)
    @Volatile private var cachedRadiusPx = -1f      // 诊断：缓存到的（误）半径
    @Volatile private var roundRectHits = 0
    @Volatile private var radiusFromDraw = false
    @Volatile private var cachedSampleRect: RectF? = null
    @Volatile private var cachedRadiusFrom = "none"

    /** 一笔 drawRoundRect 指令：矩形（画布/窗口坐标，宿主铺满全窗时两者相等）+ 圆角半径。 */
    private class RoundRectSample(val rect: RectF, val rx: Float, val ry: Float)

    /** dispatchDraw before-hook：开始收集本帧的圆角矩形绘制指令（不清空持久半径缓存）。 */
    fun beginCollect() {
        if (!glowEnabled) return
        collecting = true
        synchronized(roundRects) { roundRects.clear() }
        synchronized(panelPaths) { panelPaths.clear() }
    }

    /**
     * 面板背景几何的**精准来源**（替代 a11y 虚拟节点 / 相对几何基准）：
     *
     * jadx 逆向 + 本次核实——官方面板背景是 `Modifier.background(color, shape)`，
     * shape 是自定义 `CornerBasedShape` 子类（非 `RoundedCornerShape`），Compose 走
     * `createOutline → Outline.Generic → drawPath(outline.path, …)`，**从不调用
     * `Canvas.drawRoundRect`**（旧版 hook drawRoundRect 恒 0 笔的根因）。因此唯一能
     * 稳定拿到面板真实矩形的手段是 hook `Canvas.drawPath` 再用 `Path.computeBounds`
     * 反推——纯几何、不依赖任何类名，且**与焦点 / 键盘 / 窗口 resize 无关**：
     * 未聚焦态 a11y 节点树未必构建、相对几何基准又得先聚焦一次才立得起，这两根拐杖
     * 同时失效时，这条绘制链路每帧都在画，永远有结果。
     */
    private val panelPaths = ArrayList<RectF>(64)
    @Volatile private var panelPathHits = 0
    @Volatile private var cachedPanelFromPath: RectF? = null

    /**
     * Canvas.drawPath hook：仅在收集窗口内记录 FILL 型圆角卡片路径。
     * 面板是最外层近满宽的圆角卡片；里层输入框背景更小、阴影略大——靠
     * 「近满宽 + 包住输入框 + 最紧」三重筛子挑出面板本身（见 [pickPanelPath]）。
     *
     * **坐标系对齐（本方案成立的关键）**：Compose 用 `canvas.translate(nodeX,nodeY)`
     * 给每个节点定位，drawPath 收到的 `Path` 是**节点本地坐标**（约 0,0 起），
     * 不含 canvas 当前矩阵。`computeBounds` 只读控制点、不看矩阵，直接算出来是节点
     * 局部矩形，与输入框在屏幕上的绝对坐标差了节点定位偏移 → 之前的 contains 永远
     * 失效。故此处用 `canvas.getMatrix()` 把 path 变换到**屏幕绝对坐标**再算 bounds，
     * 与 [pickPanelPath] 里的 `editRect`（屏幕全局）对齐。
     */
    fun notePanelPath(canvas: Canvas?, path: Any?, paint: Paint?) {
        if (!collecting) return
        if (paint == null || paint.style != Paint.Style.FILL) return
        val c = canvas ?: return
        val p = path as? Path ?: return
        runCatching {
            // 当前矩阵已含节点定位 translate + 窗口偏移 = 屏幕绝对坐标矩阵。
            val matrix = android.graphics.Matrix().also { @Suppress("DEPRECATION") c.getMatrix(it) }
            val pc = Path(p)            // clone，transform 是就地修改，不能污染原 path
            pc.transform(matrix)
            val rf = RectF()
            // computeBounds(RectF, exact)：exact 已废弃，返回控制点边界；圆角卡片的
            // 四角弧控制点落在矩形内，bounds≈真实矩形，足够定位（圆角半径已是逆向真值 28dp）。
            pc.computeBounds(rf, false)
            if (rf.width() < 40f || rf.height() < 40f) return
            synchronized(panelPaths) { if (panelPaths.size < 256) panelPaths.add(RectF(rf)) }
        }
    }

    /**
     * 从本帧收集的 drawPath 里挑面板矩形：
     *  - 完整包住输入框中心点（[notePanelPath] 已把 path 变换到屏幕坐标，[editRect]
     *    取的是 `getGlobalVisibleRect`，两者同为**屏幕绝对坐标**，直接比对）；
     *  - 宽度 ≥ 屏宽 70%（面板近满宽，排除输入框等内部窄卡片）；
     *  - 宽度 ≤ 屏宽 98%（排除根 / 整屏祖先）；
     *  - 在上述候选里取**面积最小**（最紧）的一笔 = 面板本身，而非其阴影或更大祖先。
     * 返回屏幕绝对坐标矩形，未命中返回 null。
     */
    private fun pickPanelPath(editRect: Rect): Rect? {
        val w = Resources.getSystem().displayMetrics.widthPixels
        val samples = synchronized(panelPaths) { ArrayList(panelPaths) }
        val best = samples
            .filter { it.contains(editRect.centerX().toFloat(), editRect.centerY().toFloat()) }
            .filter { it.width() >= w * 0.7f && it.width() <= w * 0.98f }
            .filter { it.height() >= editRect.height().toFloat() * 0.9f }
            .minByOrNull { it.width().toLong() * it.height().toLong() }
        if (best != null) {
            cachedPanelFromPath = RectF(best)
            panelPathHits++
            // 已是屏幕坐标，原样返回；drawPanelGlow 内部贴边描边时再统一 -loc 转 host 局部。
            return Rect(
                best.left.toInt(), best.top.toInt(),
                best.right.toInt(), best.bottom.toInt(),
            )
        }
        return null
    }

    /**
     * 补充来源：`Outline.setRoundRect(...)` 的 radius（部分 Compose shape/graphicsLayer
     * 走这条路径，与显示列表重放无关）。取参数里最后一个 Float 即半径；只接受
     * 合理范围内的值，避免把按钮等小圆角误当成面板。
     */
    fun noteOutlineRadius(args: Array<Any?>) {
        if (!glowEnabled || radiusFromDraw) return
        runCatching {
            val r = args.filterIsInstance<Float>().lastOrNull() ?: return
            // 面板圆角通常 12~40dp；太小的多是按钮/芯片，忽略。
            val dp = Resources.getSystem().displayMetrics.density
            if (r >= 10f * dp && r <= 48f * dp) {
                cachedRadiusPx = r
                cachedRadiusFrom = "Outline.setRoundRect"
                roundRectHits++
            }
        }
    }

    /** Canvas.drawRoundRect hook：仅在收集窗口内记录（开销为一次 volatile 读）。 */
    fun noteRoundRect(canvas: Canvas?, args: Array<Any?>) {
        if (!collecting) return
        runCatching {
            val paint = args.lastOrNull() as? Paint ?: return
            if (paint.style != Paint.Style.FILL) return
            val rect: RectF
            val rx: Float
            val ry: Float
            val a0 = args.firstOrNull()
            if (a0 is RectF) {
                rect = RectF(a0)
                rx = args.getOrNull(1) as? Float ?: return
                ry = args.getOrNull(2) as? Float ?: return
            } else {
                val l = a0 as? Float ?: return
                val t = args.getOrNull(1) as? Float ?: return
                val r = args.getOrNull(2) as? Float ?: return
                val b = args.getOrNull(3) as? Float ?: return
                rect = RectF(l, t, r, b)
                rx = args.getOrNull(4) as? Float ?: return
                ry = args.getOrNull(5) as? Float ?: return
            }
            if (rect.width() < 40f || rect.height() < 40f) return
            synchronized(roundRects) {
                if (roundRects.size < 256) roundRects.add(RoundRectSample(rect, rx, ry))
            }
        }
    }

    /**
     * 从本帧收集的圆角矩形里挑出输入面板背景：
     * 完整包住输入框可见矩形（含中心点）、且面积最大（面板是最外层的圆角卡片；
     * 里层输入框背景是更小的一笔）。
     *
     * 命中即把真实半径写入 [cachedRadiusPx]：静态帧只重放显示列表、本帧常常 0 笔，
     * 但只要在**任意一次真实布局**（聚焦/键盘弹起/打字）里抓到过一次，半径就永久可用。
     */
    private fun pickPanelSample(editRect: Rect, record: Boolean = true): RoundRectSample? {
        val samples = synchronized(roundRects) { ArrayList(roundRects) }
        val best = samples
            .filter { it.rect.contains(editRect.centerX().toFloat(), editRect.centerY().toFloat()) }
            .filter { it.rect.width() >= editRect.width() * 0.9f }
            .maxByOrNull { it.rect.width().toLong() * it.rect.height().toLong() }
        if (record && best != null && best.rx > 0f) {
            cachedRadiusPx = best.rx
            cachedSampleRect = RectF(best.rect)
            cachedRadiusFrom = "drawRoundRect"
            radiusFromDraw = true
            roundRectHits++
        }
        return best
    }

    private const val BREATH_MS = 1800L

    /**
     * 输入面板圆角半径真值 = **28dp**，来自 jadx 反编译 DeepSeek 2.7.5（不是估算、不是抓包）：
     *
     * - `yz1`（`ChatInputDefaults`, ChatSessionBottomBar.kt:246）里
     *   `a = new y8a(28.0f)`，`c()` 返回它，被 `q23.f`（`ChatInput`）同时用于
     *   `background(color, shape)` 与 `clip(shape)` —— 即外层面板背景形状。
     * - `y8a extends sc3`（CornerBasedShape），构造 `new l04(28.0f)`；
     *   `l04.toString()` = `"CornerSize(size = 28.0.dp)"`，`a()` 走 `Density.toPx`，
     *   单位确认为 dp。阴影层 `wy9` 另用 `qb9.b(28.0f)` = RoundedCornerShape(28.dp) 佐证。
     *
     * 重要：官方 `background(color, shape)` 走 Compose 的 `drawPath`/`Outline`，
     * **从不调用 `Canvas.drawRoundRect`**。所以旧版 hook drawRoundRect 抓「官方真值」
     * 结构性抓不到面板那一笔（快照恒 0 笔），缓存到的 82.5px=22dp 其实是界面上
     * 其他圆角 View，被错误锁定为面板半径 —— 这正是「圆角一直对不上」的根因之一。
     */
    private const val PANEL_CORNER_DP = 28f

    /** 只接受 Kotlin object 单例：带参数的 data class 复用会误发旧内容。 */
    fun learnInputAction(capability: Any, action: Any) {
        cachedCapability = capability
        val isSingleton = runCatching {
            action.javaClass.getField("INSTANCE")
            true
        }.getOrDefault(false)
        if (isSingleton) {
            cachedSendAction = action
            Log.i(TAG, "已学习发送动作: ${action.javaClass.name}")
        }
    }

    fun hasSendAction(): Boolean = cachedCapability != null && cachedSendAction != null

    fun readInput(root: View?): String = findInput(root)?.text?.toString().orEmpty()

    /**
     * 把「呼吸发光紫色」直接画进官方 DeepSeek 的绘制管线。
     *
     * 关键约束：DeepSeek 的底部输入面板（输入框 + 下方「深度思考 / 智能搜索」按钮行）
     * 是 Compose 直接绘制的，**没有对应的原生 View**——既不能 setBackground 到某个
     * 「外层容器」，也不值得再叠一层自建覆盖 View（几何全靠估算、还要处理窗口迁移）。
     *
     * 本版改法（借助已有的注入）：由 [DeepSeekHook] hook `AndroidComposeView.dispatchDraw`，
     * 在官方 Compose 视图**每帧绘制完之后**调 [drawPanelGlow]，把发光描边直接画在同一块
     * 画布上——坐标就是宿主画布的真实坐标，无需覆盖层与窗口偏移换算；逐帧动画由
     * [Choreographer] VSYNC 回调独立驱动（每帧只请求一次重放缓存的 RenderNode
     * 显示列表 + 多画几笔描边，不触发重组），与聚焦/键盘状态无关。呼吸用时间驱动的
     * 正弦相位，无动画器。
     * 调用方负责只在通道启用时调用本方法；禁用时调 [clearGlowBranding]。
     */
    fun applyGlowBranding(root: View?) {
        if (root == null) return
        glowEnabled = true
        // 「鸡生蛋」问题：dispatchDraw 只在有人触发重绘时才执行——静态画面（未聚焦、
        // 无键盘、无打字）没有任何重绘来源，光永远不出现。旧版靠 poll 点火 +
        // drawPanelGlow 内 postInvalidateOnAnimation 自续，但静态帧常被系统合并/吞掉，
        // 链条一断就再没来源（实证「失焦还是框选不了」）。现在改由 [Choreographer]
        // VSYNC 回调每帧主动点火，只要 glowEnabled 就稳定持续，与聚焦/键盘无关。
        //
        // **关键**：启动帧驱动**不依赖 findInput 成功**。空会话 / 未聚焦 / EditText 尚未
        // 就绪时 findInput 可能返回 null，若在此 return 会让 frameDriver 永远起不来——
        // 静止界面没有任何重绘源 → 光不出现、快照不写（实证「聚焦才有、失焦就没」）。
        // 这里直接从 root 找 AndroidComposeView 作为驱动宿主，edit 找不到只影响当帧不画、
        // 续帧不断即可。
        val host = findComposeHost(root)
        if (host != null) startFrameDriver(host)
    }

    /** 从 root 递归找 Compose 渲染宿主（类名含 AndroidComposeView），作为帧驱动目标。 */
    private fun findComposeHost(root: View?): View? {
        if (root == null) return null
        var found: View? = null
        forEachView(root) { v ->
            if (found == null && v.javaClass.name.contains("AndroidComposeView")) found = v
        }
        return found
    }

    // ── Choreographer 独立逐帧驱动 ──
    @Volatile private var frameHost: WeakReference<View>? = null
    @Volatile private var frameDriverRunning = false
    @Volatile private var frameTicks = 0L
    /** 每次启停自增：让 clear 后仍在队列里的旧回调失效，避免复活成双链。 */
    @Volatile private var frameGeneration = 0L

    /** 在主线程注册一次帧循环；重复调用不会重复注册。 */
    private fun startFrameDriver(host: View) {
        frameHost = WeakReference(host)
        if (frameDriverRunning) return
        frameDriverRunning = true
        val gen = ++frameGeneration
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!glowEnabled || gen != frameGeneration) {
                    frameDriverRunning = false
                    return
                }
                frameHost?.get()?.let { v ->
                    // 直接 invalidate（主线程）而非 postInvalidateOnAnimation：后者依赖
                    // 动画帧，静止界面（未聚焦、无键盘、无打字）会被系统合并/吞掉，
                    // 导致 dispatchDraw 不被持续调用、光与快照都只在聚焦（有键盘动画）
                    // 时才出现。invalidate 强制标记脏并重绘，与聚焦/键盘无关。
                    if (v.isAttachedToWindow) v.invalidate()
                }
                frameTicks++
                // 重新注册，形成 VSYNC 逐帧循环（不依赖 dispatchDraw 是否被调用）。
                runCatching { Choreographer.getInstance().postFrameCallback(this) }
                    .onFailure { frameDriverRunning = false }
            }
        }
        // Choreographer.getInstance() 依赖主线程 Looper；applyGlowBranding 可能从
        // worker 线程触发，统一 post 到主线程注册，避免静默失败。
        Handler(Looper.getMainLooper()).post {
            runCatching { Choreographer.getInstance().postFrameCallback(cb) }
                .onFailure { frameDriverRunning = false }
        }
    }

    /** 停止发光（通道禁用或停止时调用）；下一帧起不再画、也不再请求逐帧重绘。 */
    fun clearGlowBranding() {
        glowEnabled = false
        ++frameGeneration
        frameDriverRunning = false
        frameHost = null
        cachedRadiusPx = -1f
        radiusFromDraw = false
        roundRectHits = 0
        cachedSampleRect = null
        cachedRadiusFrom = "none"
        a11yPanelRect = null
        lastGoodPanelRect = null
        lastGoodEditRect = null
        panelRelayout = false
        lastPanelPath = "none"
    }

    /**
     * dispatchDraw hook 的落点：官方 Compose 视图画完自己之后，把发光描边叠上去。
     *
     * 面板**矩形**的获取优先级：
     *  1. **官方真实绘制捕获**（[pickPanelPath]：每帧 `Canvas.drawPath` + `Path.computeBounds`
     *     反推圆角卡片矩形，纯几何、与焦点/键盘/窗口 resize 无关——未聚焦态也能稳定命中，**主路**）；
     *  2. **framework 无障碍虚拟节点实测**（[ComposeA11yRects]，不受 R8 混淆影响，
     *     能测到含按钮行的面板容器轮廓——绘制捕获漏抓时的兜底主路）；
     *  3. **相对几何复用**（[lastGoodPanelRect] + [lastGoodEditRect] 四边偏移，键盘弹起/收起后贴合）；
     *  4. 原生 View 树容器 / 语义树容器 / 输入框外扩常量（逐级兜底）。
     *
     * **圆角半径与矩形解耦**：静态帧只重放显示列表、每帧 0 笔是常态，所以半径一旦
     * 命中过一次（drawRoundRect 或 Outline.setRoundRect）就存进 [cachedRadiusPx] 长期复用，
     * 绝不退回硬编码 18dp。描边整体内缩贴边、柔光收窄，避免四角糊成一团。
     * 逐帧重绘由 [Choreographer] VSYNC 回调独立驱动，与聚焦/键盘无关。
     */
    fun drawPanelGlow(host: View, canvas: Canvas) {
        if (!glowEnabled) return
        val edit = findInput(host)
        // 无论本轮画不画得出，都先续上逐帧重绘：任何一轮提前 return（找不到输入框、
        // 绘制暂不可读等瞬态）都不能让自续循环断掉——断了就只剩 poll 点火，
        // 静态画面（失焦、无键盘）下会表现成「光消失/定位不到」。
        host.invalidate()
        if (edit == null) return
        collecting = false   // 本帧绘制已结束，停止收集绘制指令
        runCatching {
            val now = SystemClock.elapsedRealtime()
            val dp = Resources.getSystem().displayMetrics.density
            val editRect = Rect().also { edit.getGlobalVisibleRect(it) }
            val loc = IntArray(2)
            host.getLocationInWindow(loc)
            // 主路：官方**真实绘制**捕获（drawPath + computeBounds），纯几何、与焦点 /
            // 键盘 / 窗口 resize 无关——未聚焦态 a11y 节点树未必构建、相对几何基准又得
            // 先聚焦一次才立得起，这两条同时失效时这条每帧都在画，永远有结果。
            val pathRect = pickPanelPath(editRect)
            val windowRect: Rect
            if (pathRect != null) {
                windowRect = pathRect
                // 命中即刷新稳定基准：键盘弹起/收起后输入框四边平移，相对推导仍贴合，
                // 且下一帧若短暂漏抓 drawPath 也能靠基准兜底，不至于闪断。
                lastGoodPanelRect = Rect(pathRect)
                lastGoodEditRect = Rect(editRect)
                lastPanelPath = "drawPath"
                panelRelayout = true
            } else {
                if (now - anchorsAtMs > 300L) {
                    anchorsCache = ComposeTextReader.readAnchors(host)
                    allRectsCache = ComposeTextReader.readAllRects(host)
                    // 语义树类被 R8 混淆，按名字反射全废；改走 framework 无障碍虚拟节点树，
                    // 不受混淆影响，能实测含按钮行的面板容器真实轮廓（未聚焦态可能不全）。
                    val picked = ComposeA11yRects.pickPanelRect(
                        editRect, ComposeA11yRects.read(host),
                        Resources.getSystem().displayMetrics.heightPixels,
                    )
                    if (picked != null) {
                        // 命中才刷新实测几何基准。picked==null **不清空** a11yPanelRect：
                        // 失焦/收起态节点树瞬时不全时，旧实现直接置 null 掉到失效兜底，
                        // 正是「没聚焦定位不到」。保留最后一次有效值，配合下面的相对推导。
                        a11yPanelRect = picked
                        lastGoodPanelRect = Rect(picked)
                        lastGoodEditRect = Rect(editRect)
                    }
                    anchorsAtMs = now
                }
                // 矩形：以「实测面板相对输入框的四边偏移」为准，跨焦点态/键盘态实时推导。
                // 面板与输入框同属一个 Column，四边偏移恒定；直接复用缓存的绝对矩形会在
                // 键盘弹起/收起（窗口 resize）后错位，而跟随 editRect 四边平移则始终贴合，
                // 且输入框多行展开/收起时面板高度自动跟随（左右/上下各自独立）。
                val goodPanel = lastGoodPanelRect
                val goodEdit = lastGoodEditRect
                windowRect = if (goodPanel != null && goodEdit != null) {
                    panelRelayout = true
                    lastPanelPath = "a11y-relayout(${ComposeA11yRects.lastPickTier})"
                    Rect(
                        editRect.left + (goodPanel.left - goodEdit.left),
                        editRect.top + (goodPanel.top - goodEdit.top),
                        editRect.right + (goodPanel.right - goodEdit.right),
                        editRect.bottom + (goodPanel.bottom - goodEdit.bottom),
                    )
                } else {
                    panelRelayout = false
                    lastPanelPath = "fallback"
                    computePanelRect(edit, anchorsCache, allRectsCache)
                }
            }
            val radius = (PANEL_CORNER_DP * dp).coerceAtMost(
                windowRect.height().coerceAtMost(windowRect.width()) / 2f,
            )

            // 时间驱动呼吸：1.8s 一周期，0..1。
            val phase = (now % BREATH_MS) / BREATH_MS.toFloat()
            val breath = 0.5f + 0.5f * sin(phase * 2f * Math.PI.toFloat())

            ensurePaints()
            // 描边贴边：把粗描边的**中心线向内收敛半个最大线宽**，让整条描边落在
            // 面板轮廓内侧，不再一半画在边界外、四角糊成一团（旧版圆角看着不对的主因）。
            val softW = (4f + 3f * breath) * dp       // 外层柔光，比旧版 8+6 收窄一半
            val coreW = (2f + 1.5f * breath) * dp    // 内芯
            val inset = softW / 2f + 1f * dp
            val left = windowRect.left - loc[0] + inset
            val top = windowRect.top - loc[1] + inset
            val right = windowRect.right - loc[0] - inset
            val bottom = windowRect.bottom - loc[1] - inset
            // 内缩后圆角半径也要同步减小，否则四角会显得比面板更圆。
            val drawRadius = (radius - inset).coerceAtLeast(2f * dp)

            // 外层柔光（--accent-soft #C9B6FF）：宽而淡，随呼吸变宽。
            paintSoft!!.alpha = (60 + 90 * breath).toInt()
            paintSoft!!.strokeWidth = softW
            canvas.drawRoundRect(
                left, top, right, bottom, drawRadius, drawRadius, paintSoft!!,
            )
            // 内芯描边（--accent #7F52FF）：细而实，随呼吸明暗。
            paintCore!!.alpha = (150 + 105 * breath).toInt()
            paintCore!!.strokeWidth = coreW
            canvas.drawRoundRect(
                left, top, right, bottom, drawRadius, drawRadius, paintCore!!,
            )
            // 保持逐帧重绘（重放显示列表 + 本描边，无重组）；glowEnabled=false 后自动停。
            host.invalidate()
            dumpLayoutSnapshot(host, edit, anchorsCache, windowRect)
        }.onFailure { Log.w(TAG, "发光面板绘制失败", it) }
    }

    private fun ensurePaints() {
        if (paintCore == null) {
            paintCore = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = 0xFF7F52FF.toInt()   // HTML --accent
            }
            paintSoft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = 0xFFC9B6FF.toInt()   // HTML --accent-soft
            }
        }
    }

    /**
     * 把「输入面板定位」相关的全部实测元素写成一个快照文件，供人工校准 [computePanelRect]
     * 的三个经验常数（padX / padY / padBelowBtn）与锚点筛选条件。
     *
     * 为什么不交给外部工具：uiautomator dump 等只看得到**原生 View**，而 DeepSeek 的
     * 输入面板（输入框 + 深度思考 / 智能搜索按钮行）是 Compose 直绘、没有对应原生 View——
     * 恰恰是唯一需要测量的部分外部工具全都看不见。本快照同时导出：
     *  1. 屏幕尺寸 / 密度（换算 dp 用）；
     *  2. 输入框 [EditText] 的全局可见矩形（横向外扩的基准）；
     *  3. **Compose 语义树全部带文字节点 + 窗口坐标矩形**（按钮行真实底边来源）；
     *  4. 全量原生 View 树（类名 + 矩形，排查是否真有可借用的外层容器）；
     *  5. 当前算出的面板矩形（与截图对比即可看出偏差方向）。
     *
     * 写入官方 App 的外部私有目录（root 可读）：
     * `/sdcard/Android/data/com.deepseek.chat/files/ds_layout_dump.txt`（覆盖写）。
     * 3 秒节流（诊断期缩短，便于确认未聚焦态也在持续写；稳定后可回 10 秒）。
     */
    private fun dumpLayoutSnapshot(host: View, edit: EditText, anchors: List<ComposeTextReader.NodeAnchor>, panelRect: Rect) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastDumpAtMs < 3_000L) return
        lastDumpAtMs = now
        runCatching {
            val ctx = host.context
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir ?: return
            val sb = StringBuilder()
            val dm = Resources.getSystem().displayMetrics
            sb.appendLine("=== DeepSeek 布局快照 ===")
            sb.appendLine("screen: ${dm.widthPixels}x${dm.heightPixels} density=${dm.density} (${dm.densityDpi}dpi)")
            val er = Rect(); edit.getGlobalVisibleRect(er)
            sb.appendLine("editText(globalRect): [$er]  size=${er.width()}x${er.height()}")
            sb.appendLine("panelRect(computed):  [$panelRect]  size=${panelRect.width()}x${panelRect.height()}  path=$lastPanelPath")
            runCatching {
                val sample = pickPanelSample(er, record = false)
                val total = synchronized(roundRects) { roundRects.size }
                sb.appendLine("drawRoundRectSample: ${sample?.rect} rx=${sample?.rx} ry=${sample?.ry} (本帧共 $total 笔圆角矩形)")
            }
            // 圆角/帧驱动诊断：radius 为逆向真值 28dp；drawRoundRect/Outline 采集仅诊断。
            sb.appendLine("glow: panelRadius=28dp(逆向 ChatInputDefaults=${PANEL_CORNER_DP}dp) cachedRadiusPx=$cachedRadiusPx from=$cachedRadiusFrom sampleRect=$cachedSampleRect hits=$roundRectHits pathHits=$panelPathHits fromPath=$cachedPanelFromPath frameDriver=$frameDriverRunning frameTicks=$frameTicks editFocused=${edit.isFocused} relayout=$panelRelayout pickTier=${ComposeA11yRects.lastPickTier} a11yPanelRect=$a11yPanelRect goodPanel=$lastGoodPanelRect goodEdit=$lastGoodEditRect path=$lastPanelPath")
            sb.appendLine()
            // 语义树诊断：锚点为空时必须能看出是哪一环断了（owner / root / key / rect）。
            runCatching {
                var composeViews = 0
                var ownerOk = 0
                var rootOk = 0
                var nodeCount = 0
                var rectOk = 0
                ComposeTextReader.diagnoseSemantics(host) { stage ->
                    when (stage) {
                        0 -> composeViews++; 1 -> ownerOk++; 2 -> rootOk++; 3 -> nodeCount++; 4 -> rectOk++
                    }
                }
                sb.appendLine("semantics: composeViews=$composeViews ownerOk=$ownerOk rootOk=$rootOk nodes=$nodeCount rectOk=$rectOk anchors=${anchors.size}")
                sb.appendLine("semanticsBoost: ${SemanticsBoost.status}")
                // 三层诊断：设置值（全局）→ 系统绑定状态（AccessibilityManager）
                // → 本进程感知（isEnabled）。哪一层断了直接看哪层。
                runCatching {
                    val am = ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                    val bound = am?.getEnabledAccessibilityServiceList(-1)
                        ?.joinToString("|") { it.resolveInfo.serviceInfo.name } ?: "null"
                    val enabledFlag = Settings.Secure.getString(
                        ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED,
                    )
                    sb.appendLine("a11y: setting=$enabledFlag managerEnabled=${am?.isEnabled} boundServices=[$bound]")
                }.onFailure { sb.appendLine("a11y 诊断失败: ${it.message}") }
                if (ComposeTextReader.lastDiagErr.isNotEmpty()) {
                    sb.appendLine("semantics 诊断断点: ${ComposeTextReader.lastDiagErr}")
                }
                // framework 无障碍虚拟节点树（不受 R8 混淆影响）诊断。
                runCatching {
                    val aNodes = ComposeA11yRects.read(host)
                    val picked = a11yPanelRect
                    sb.appendLine("a11yNodes=${aNodes.size} providerErr=${ComposeA11yRects.lastError} a11yPanelRect=$picked pickTier=${ComposeA11yRects.lastPickTier} winOffset=(${ComposeA11yRects.lastOffsetX},${ComposeA11yRects.lastOffsetY})")
                    // 标注所有「包住输入框」的候选及其相对编辑框的高度/底边差，
                    // 失焦态快照据此一眼看出 strict/relaxed 两级筛选为何命中或落空。
                    aNodes.forEach { n ->
                        val mark = if (picked != null && n.rect == picked) "  <= 面板容器" else ""
                        val cand = if (n.rect.contains(er) && n.rect != er) {
                            "  <=候选 h=${n.rect.height()} editH=${er.height()} dBottom=${n.rect.bottom - er.bottom}"
                        } else ""
                        sb.appendLine("  #${n.id} [${n.rect}] \"${n.text.take(20)}\"$mark$cand")
                    }
                }.onFailure { sb.appendLine("a11yNodes 诊断失败: ${it.message}") }
                val rects = ComposeTextReader.readAllRects(host)
                sb.appendLine("allRects=${rects.size}")
                rects.take(40).forEach { sb.appendLine("  [$it]") }
            }.onFailure { sb.appendLine("semantics 诊断失败: ${it.message}") }
            sb.appendLine()
            sb.appendLine("--- Compose 语义树带文字节点（text | rect）---")
            anchors.forEach { sb.appendLine("  \"${it.text.take(24)}\" | [${it.rect}]") }
            sb.appendLine()
            sb.appendLine("--- 原生 View 树（缩进=层级）---")
            dumpViewTree(host, 0, sb)
            java.io.File(dir, "ds_layout_dump.txt").writeText(sb.toString())
            Log.i(TAG, "布局快照已写入: ${java.io.File(dir, "ds_layout_dump.txt").absolutePath}")
        }.onFailure { Log.w(TAG, "布局快照写入失败", it) }
    }

    private fun dumpViewTree(v: View, depth: Int, sb: StringBuilder) {
        if (depth > 30) return
        val r = Rect()
        v.getGlobalVisibleRect(r)
        val vis = when (v.visibility) { View.VISIBLE -> "V"; View.INVISIBLE -> "I"; else -> "G" }
        sb.appendLine("  ${"  ".repeat(depth)}${v.javaClass.simpleName.ifEmpty { v.javaClass.name.substringAfterLast('.') }} $vis [${r.left},${r.top},${r.right},${r.bottom}] ${r.width()}x${r.height()}")
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = runCatching { v.getChildAt(i) }.getOrNull() ?: continue
                dumpViewTree(c, depth + 1, sb)
            }
        }
    }

    @Volatile private var lastDumpAtMs = 0L

    /** 本帧面板矩形实际走的定位路径（快照诊断用）。 */
    @Volatile var lastPanelPath: String = "none"

    /**
     * 计算输入面板在屏幕上的矩形（绘制指令实测 → 原生容器实测 → 语义树 → 常量兜底）：
     *
     * 主路 A：在全部语义节点矩形里找「完整包住输入框、且面积最小（最紧）」的容器——
     * Compose 面板容器（Surface/Column）本身有语义节点，其 bounds 就是面板真实轮廓，
     * 横向、纵向、按钮行高度全部自动对齐，不依赖任何经验常数。
     * 面板之外还有更大的祖先（根节点、整个聊天列），用「面积最小」+「高度 < 屏高 45%」
     * 两道筛子把它们排除。
     *
     * 兜底：找不到容器时沿用旧估算（输入框外扩 + 文字锚点测按钮行底边）。
     */
    private fun computePanelRect(edit: EditText, anchors: List<ComposeTextReader.NodeAnchor>, allRects: List<Rect>): Rect {
        val r = Rect()
        edit.getGlobalVisibleRect(r)
        val dm = Resources.getSystem().displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        // 主路 A：最紧的「包住输入框」语义容器节点。
        val editArea = r.width().toLong() * r.height().toLong()
        val container = allRects
            .filter { it.contains(r) && it != r }
            .filter { it.height() * 2 <= h }          // 排除占半屏以上的祖先
            .filter { it.width().toLong() * it.height().toLong() > editArea }
            .minByOrNull { it.width().toLong() * it.height().toLong() }
        if (container != null) {
            lastPanelPath = "semantics-container"
            return Rect(container.left, container.top, container.right, container.bottom)
        }
        // 主路 B：原生 View 树容器实测。快照实证面板内层容器 =
        //   ViewFactoryHolder → WorkaroundFocusSearchLayout → CustomEditText，
        //   官方自己嵌的原生 ViewGroup，边界每帧可得。用它 + 校准常数外扩成面板：
        //   快照反推 holder 左右→面板 = 14dp、顶 = 6dp、holder 底→面板底 = 32.5dp。
        val holder = findNativeHolderRect(edit)
        if (holder != null) {
            lastPanelPath = "native-holder"
            val padX = (14f * dm.density).toInt()
            val padTop = (6f * dm.density).toInt()
            val padBottom = (32.5f * dm.density).toInt()
            return Rect(
                (holder.left - padX).coerceAtLeast(0),
                (holder.top - padTop).coerceAtLeast(0),
                (holder.right + padX).coerceAtMost(w),
                (holder.bottom + padBottom).coerceAtMost(h),
            )
        }
        // 兜底：旧估算路径。常量按真机快照（1440x3200 @600dpi）实测校准：
        // edit.bottom→面板底 ≈ 36dp（按钮行 29dp + 底部间隙），面板顶间隙 ≈ 6dp。
        val padX = (14f * dm.density).toInt()      // 面板水平内边距（快照横向已验证贴合）
        val padY = (6f * dm.density).toInt()        // 面板与输入框的上下间隙
        // 按钮行底到面板底的间隙：语义锚点只测到「深度思考/智能搜索」**文字**的底边，
        // 芯片还有 icon + 垂直内边距，「+/语音」图标按钮也无文字测不到。
        val padBelowBtn = (18f * dm.density).toInt()
        // 输入框下方、且与输入框水平重叠的语义节点里，最靠下的那个底边 = 按钮行底边。
        val below = anchors.filter {
            it.rect.bottom > r.centerY() && it.rect.left < r.right && it.rect.right > r.left
        }
        val bottom = below.maxByOrNull { it.rect.bottom }?.rect?.bottom?.plus(padBelowBtn)
            ?: (r.bottom + (36f * dm.density).toInt())   // 读不到锚点时退回实测校准值
        val left = (r.left - padX).coerceAtLeast(0)
        val top = (r.top - padY).coerceAtLeast(0)
        val right = (r.right + padX).coerceAtMost(w)
        val b = bottom.coerceAtMost(h)
        lastPanelPath = "constants-estimate"
        return Rect(left, top, right, b)
    }



    /**
     * 在原生 View 树里找包住输入框的官方面板内层容器（快照实证）：
     * `ViewFactoryHolder → WorkaroundFocusSearchLayout → CustomEditText`。
     * 取「包住 [edit] 的全局矩形、名字命中、且不是输入框本身」的最外层命中；
     * 找不到返回 null，由后续路径兜底。
     */
    private fun findNativeHolderRect(edit: EditText): Rect? {
        val er = Rect()
        edit.getGlobalVisibleRect(er)
        var best: Rect? = null
        forEachView(edit.rootView) { v ->
            if (v === edit) return@forEachView
            val name = v.javaClass.simpleName
            if (name != "WorkaroundFocusSearchLayout" && name != "ViewFactoryHolder") return@forEachView
            val vr = Rect()
            if (!runCatching { v.getGlobalVisibleRect(vr) }.getOrDefault(false)) return@forEachView
            if (vr.contains(er) && vr != er) best = Rect(vr)
        }
        return best
    }

    fun send(root: View?, text: String): Boolean {
        val edit = findInput(root) ?: run {
            Log.w(TAG, "未找到输入框，发送失败")
            return false
        }
        writeText(edit, text)
        if (invokeCapability()) return true
        if (editorAction(edit)) return true
        if (keyEnter(edit)) return true
        Log.w(TAG, "三种发送方式都未成功，请确认官方 App 版本")
        return false
    }

    private fun writeText(edit: EditText, text: String) {
        runCatching {
            val editable = edit.text
            if (editable != null) {
                editable.replace(0, editable.length, text)
                edit.setSelection(editable.length)
            } else {
                edit.setText(text)
                edit.setSelection(text.length)
            }
        }.onFailure { Log.w(TAG, "写入输入框失败", it) }
    }

    private fun invokeCapability(): Boolean {
        val cap = cachedCapability ?: return false
        val action = cachedSendAction ?: return false
        return runCatching {
            val m = cap.javaClass.methods.firstOrNull {
                it.name == "executeInputAction" && it.parameterTypes.size == 1
            } ?: return false
            m.invoke(cap, action)
            true
        }.onFailure { Log.w(TAG, "复用发送动作失败", it) }.getOrDefault(false)
    }

    private fun editorAction(edit: EditText): Boolean = runCatching {
        val info = EditorInfo()
        val ic = edit.onCreateInputConnection(info)
        if (ic != null && ic.performEditorAction(EditorInfo.IME_ACTION_SEND)) {
            true
        } else {
            val m = edit.javaClass.getMethod("onEditorAction", Int::class.javaPrimitiveType)
            m.invoke(edit, EditorInfo.IME_ACTION_SEND)
            true
        }
    }.getOrDefault(false)

    private fun keyEnter(edit: EditText): Boolean = runCatching {
        edit.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        edit.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        true
    }.getOrDefault(false)

    /**
     * 找真正的消息输入框。关键：欢迎页（空会话）界面上有**两个**可编辑框——
     * 中部「欢迎回来，想从哪里开始?」大卡片和底部「发消息或按住说话」输入框，
     * 深度优先遍历会先命中中间那张卡，导致发光/写回/发送全部作用错对象。
     * 消息输入恒在底部：取所有可见 [EditText] 中 top 最大（最靠下）的那个。
     */
    private fun findInput(root: View?): EditText? {
        if (root == null) return null
        var best: EditText? = null
        var bestTop = Int.MIN_VALUE
        forEachView(root) { v ->
            if (v is EditText && v.visibility == View.VISIBLE && v.top > bestTop) {
                best = v
                bestTop = v.top
            }
        }
        return best
    }

    private fun forEachView(root: View?, visit: (View) -> Unit) {
        if (root == null) return
        visit(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = runCatching { root.getChildAt(i) }.getOrNull() ?: continue
                forEachView(child, visit)
            }
        }
    }
}
