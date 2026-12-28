package com.mcp.xposed

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeProvider

/**
 * 通过 Android framework 的 [AccessibilityNodeProvider] 读取 Compose 虚拟节点树。
 *
 * 为什么不用反射语义树：DeepSeek 2.7.5 把 Compose 类做了 **R8 全量混淆**
 * （快照实证 `SemanticsOwner` → `tq9`、根节点 getter → `a()`、返回 `qq9`），
 * 按名字反射 `getRootSemanticsNode/getRoot/getConfig/getChildren/getBoundsInWindow`
 * 全部 NoSuchMethodException，且映射随版本变化不可维护。
 *
 * 本类走 framework 公开 API：Compose 的 accessibility delegate 在
 * `AccessibilityManager.isEnabled()` 为 true 时（本项目已用 root 点亮），会通过
 * `AndroidComposeView.getAccessibilityNodeProvider()` 暴露虚拟节点；逐个
 * `createAccessibilityNodeInfo(id)` 即可拿到 `AccessibilityNodeInfo`，其
 * `getBoundsInScreen()` 与 `getText()` 都是 framework 类型、不受混淆影响。
 *
 * 全程 try/catch 隔离 + 300ms 节流；provider 不存在 / 节点读不到时返回空，
 * 由 [DeepSeekInputDriver] 自动退回原生 View 容器实测路径，绝不影响绘制。
 */
object ComposeA11yRects {

    /** Compose semanticsId 是递增整数，扫 0..MAX_ID 覆盖全部节点。 */
    private const val MAX_ID = 256
    private const val THROTTLE_MS = 300L

    data class Node(val id: Int, val rect: Rect, val text: String)

    @Volatile var lastCount: Int = 0
        private set
    @Volatile var lastError: String = ""
        private set
    /** 最近一次归一化用的窗口原点偏移（屏幕绝对 → 窗口相对），快照诊断用。 */
    @Volatile var lastOffsetX: Int = 0
        private set
    @Volatile var lastOffsetY: Int = 0
        private set
    @Volatile private var cache: List<Node> = emptyList()
    @Volatile private var atMs = 0L

    /** 读取全部虚拟节点（带屏幕矩形/文本）；节流内直接返回缓存。 */
    fun read(host: View): List<Node> {
        val now = SystemClock.elapsedRealtime()
        if (now - atMs < THROTTLE_MS) return cache
        atMs = now
        val out = ArrayList<Node>()
        val provider: AccessibilityNodeProvider? = runCatching {
            host.getAccessibilityNodeProvider()
        }.onFailure {
            lastError = "getAccessibilityNodeProvider: ${it.javaClass.simpleName}"
        }.getOrNull()
        if (provider == null) {
            if (lastError.isEmpty()) lastError = "provider=null（Compose delegate 未启用）"
            lastCount = 0
            cache = emptyList()
            return cache
        }
        for (id in 0..MAX_ID) {
            val info = runCatching { provider.createAccessibilityNodeInfo(id) }
                .onFailure { lastError = "id=$id: ${it.javaClass.simpleName}" }
                .getOrNull() ?: continue
            runCatching {
                val r = Rect()
                info.getBoundsInScreen(r)
                val t = info.text?.toString().orEmpty()
                if (!r.isEmpty && r.width() > 1 && r.height() > 1) {
                    out.add(Node(id, Rect(r), t))
                }
            }
        }
        // 坐标系归一化：getBoundsInScreen 返回**屏幕绝对坐标**，而 editRect
        // （getGlobalVisibleRect）、原生 View 树、Compose 画布都是**窗口相对坐标**。
        // 全屏时窗口原点 (0,0)，两者相同；但小窗口 / 分屏 / 自由窗口下 a11y 节点
        // 整体带一个窗口原点偏移（快照实证 dx=409 dy=513，恰好等于根节点 #2 的左上），
        // 会让 pickPanelRect 的 contains(editRect) 全部失败 → a11yPanelRect=null →
        // 退回 native-holder（底边少 120px，表现成「定位不对位」）。
        // 用「尺寸≈宿主视图」的根节点推导偏移，把全部节点平移回窗口坐标系；
        // 找不到根时退回宿主在屏幕上的原点。归一化后节点与 editRect 可直接比较。
        val hw = host.width
        val hh = host.height
        var offX = 0
        var offY = 0
        if (hw > 0 && hh > 0) {
            val root = out.firstOrNull {
                Math.abs(it.rect.width() - hw) <= 4 && Math.abs(it.rect.height() - hh) <= 4
            }
            if (root != null) {
                offX = root.rect.left
                offY = root.rect.top
            } else {
                val loc = IntArray(2)
                runCatching { host.getLocationOnScreen(loc) }
                offX = loc[0]
                offY = loc[1]
            }
            // 护栏：偏移须落在 [0, 宿主尺寸] 内，防止把某个普通节点误当成根。
            if (offX < 0 || offY < 0 || offX > hw || offY > hh) {
                offX = 0
                offY = 0
            }
        }
        lastOffsetX = offX
        lastOffsetY = offY
        val normalized = if (offX != 0 || offY != 0) {
            out.map { Node(it.id, Rect(it.rect).apply { offset(-offX, -offY) }, it.text) }
        } else out
        // 某些实现对未知 id 也回宿主 info，去重避免重复项干扰「最紧容器」筛选。
        cache = normalized.distinctBy { it.rect }
        lastCount = cache.size
        if (lastCount > 0) lastError = ""
        return cache
    }

    /** 最近一次 [pickPanelRect] 命中的层级（快照诊断用）。 */
    @Volatile var lastPickTier: String = "none"
        private set

    /**
     * 在节点矩形里找输入面板容器。
     *
     * 关键：不能只挑「包住输入框且面积最小」——那样命中的是紧贴输入框的
     * 小容器（快照实证选中 [106,2741-1327,2839]，只比输入框高 13px），
     * 而下方「深度思考 / 智能搜索」按钮行（文字实测 y≈2940-3010）根本没被包住。
     *
     * jadx 逆向 ChatSessionBottomBar.kt 实证：失焦（键盘收起）与聚焦走**两套布局**
     * （ClearFocusEffect:1599 / ImeVisibilityEffect:1229 /
     *  BottomInsetsSpacerWithoutIme:1327 ↔ BottomImeInsetsSpacerWithDisclaimerLabel:1347）。
     * 收起态面板会变矮，原先「高度 ≥ 输入框 2 倍、底边 ≥ 输入框底 + 输入框高度」
     * 这套聚焦态硬条件全部失效 → 返回 null → 上层退回被 R8 混淆废掉的语义树兜底，
     * 表现正是「聚焦才框住、没聚焦定位不到」。
     *
     * 改为两级筛选，**全部用相对比例、不引入任何 dp 常数、矩形仍来自实测节点**：
     *  - strict（聚焦/展开态）：完整包住输入框、高度 ≥ 2×editH、
     *    底边 ≥ editBottom+editH、高度 ≤ 半屏、面积更大，取最紧；
     *  - relaxed（失焦/收起态）：完整包住输入框、高度 ≥ 1.25×editH、
     *    底边 ≥ editBottom+0.25×editH、高度 ≤ 半屏，取最紧。
     *    1.25 倍同时排除「紧贴输入框、只高十几 px」的装饰容器（实测仅 1.13 倍）。
     * 两级都不满足返回 null，由 [DeepSeekInputDriver] 的相对几何复用 / 原生容器兜底。
     */
    fun pickPanelRect(editRect: Rect, nodes: List<Node>, screenHeight: Int): Rect? {
        val editArea = editRect.width().toLong() * editRect.height().toLong()
        val editH = editRect.height().coerceAtLeast(1)
        val candidates = nodes.map { it.rect }
            .filter { it.contains(editRect) && it != editRect }
            .filter { it.height() * 2 <= screenHeight }   // 排除占半屏以上的祖先
            .filter { it.width().toLong() * it.height().toLong() > editArea }
        val strict = candidates
            .filter { it.height() >= editH * 2 }
            .filter { it.bottom >= editRect.bottom + editH }
            .minByOrNull { it.width().toLong() * it.height().toLong() }
        if (strict != null) {
            lastPickTier = "strict"
            return strict
        }
        val relaxed = candidates
            .filter { it.height() >= editH + editH / 4 }
            .filter { it.bottom >= editRect.bottom + editH / 4 }
            .minByOrNull { it.width().toLong() * it.height().toLong() }
        lastPickTier = if (relaxed != null) "relaxed" else "none"
        return relaxed
    }
}
