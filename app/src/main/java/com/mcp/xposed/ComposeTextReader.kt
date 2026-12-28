package com.mcp.xposed

import android.graphics.Rect
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView

/**
 * 读「界面上渲染出来的文字」——官方 DeepSeek App 是 Jetpack Compose，
 * `Text` 不生成 `TextView`，所以 `TextView.getText()` 抓不到助手回复。
 *
 * 三级来源，按优先级互补（按行去重，保持顺序，凑出一份**追加式**全文）：
 *  1. **Compose 语义树**（主路）：`AndroidComposeView.getSemanticsOwner()` →
 *     `rootSemanticsNode` → 遍历 `children` → `SemanticsProperties.Text`。
 *     这就是无障碍读到的、屏幕上真实显示的文本，不碰 Ktor 网络响应。
 *  2. **View 树 TextView**（兜底）：Markdown / 代码块可能走 `AndroidView` 嵌原生 View；
 *     输入框（`CustomEditText`）跳过，避免模块自己写回的文本污染稳定检测。
 *  3. **消息模型缓存**（兜底）：[ModelTextCache] 由 hook Composable 入口写入，
 *     前两路都为空时兜底，见 [DeepSeekHook.installModelFallback]。
 *
 * 反射是为兼容 Compose 版本差异：任一环节取不到就静默退回下一级，
 * 绝不因为「语义树 API 变了」把整个模块打挂（AGENTS.md §1.4：失败要可读、不静默，
 * 这里的可读体现在日志与降级结果上）。
 */
object ComposeTextReader {

    private const val TAG = "XPOSED_READER"
    private const val MAX_DEPTH = 40
    private const val MAX_NODES = 600

    /** 消息模型兜底：hook 到 `AssistantChatMessageContent` 入口时写入，有界去重。 */
    object ModelTextCache {
        private val lines = ArrayDeque<String>()

        @Synchronized
        fun append(text: String) {
            val t = text.trim()
            if (t.isEmpty() || lines.lastOrNull() == t) return
            lines.addLast(t)
            while (lines.size > 200) lines.removeFirst()
        }

        @Synchronized
        fun snapshot(): String = lines.joinToString("\n")

        @Synchronized
        fun clear() = lines.clear()
    }

    fun read(root: View?): String {
        val parts = LinkedHashSet<String>()
        runCatching { readSemantics(root) }
            .onFailure { Log.w(TAG, "语义树读取失败，转 View 树兜底", it) }
            .getOrNull().orEmpty().split('\n').forEach { if (it.isNotBlank()) parts.add(it.trim()) }
        runCatching { readTextViews(root) }
            .onFailure { Log.w(TAG, "View 树兜底失败", it) }
            .getOrNull().orEmpty().split('\n').forEach { if (it.isNotBlank()) parts.add(it.trim()) }
        if (parts.isEmpty()) {
            ModelTextCache.snapshot().split('\n').forEach { if (it.isNotBlank()) parts.add(it.trim()) }
        }
        return parts.joinToString("\n")
    }

    /**
     * 读取语义树里每个**带文字**的节点在窗口坐标系下的矩形（[androidx.compose.ui.geometry.Rect]）。
     * 用于把发光覆盖层精确框住输入面板——尤其是输入框下方的「深度思考 / 智能搜索 / 发送」
     * 按钮行，它们的底边就是面板的底边，比写死按钮行高度准得多（不同字号/密度下都自适应）。
     */
    fun readAnchors(root: View?): List<NodeAnchor> {
        val out = ArrayList<NodeAnchor>()
        val loader = root?.javaClass?.classLoader ?: return out
        val key = semanticsTextKey(loader) ?: return out
        forEachSemanticsNode(root) { node ->
            val cfg = runCatching { node.javaClass.getMethod("getConfig").invoke(node) }.getOrNull() ?: return@forEachSemanticsNode
            val text = readConfigText(cfg, key)
            if (text.isBlank()) return@forEachSemanticsNode
            val rect = nodeRect(node) ?: return@forEachSemanticsNode
            out.add(NodeAnchor(text.trim(), rect))
        }
        return out
    }

    /** 语义节点 + 其在窗口坐标系下的矩形（像素）。 */
    data class NodeAnchor(val text: String, val rect: Rect)

    /**
     * 读取语义树里**所有**节点在窗口坐标系下的矩形（不限带文字）。
     * Compose 的容器（Surface/Card/Column 等）没有文字但也有语义节点，
     * 它们的 bounds 就是布局的真实轮廓——输入面板的容器节点恰好包住
     * 「输入框 + 下方按钮行」，用它定位发光面板比文字锚点 + 经验边距精确得多。
     */
    fun readAllRects(root: View?): List<Rect> {
        val out = ArrayList<Rect>()
        forEachSemanticsNode(root) { node ->
            nodeRect(node)?.let(out::add)
        }
        return out
    }

    /**
     * 语义树诊断：逐级统计「找到 AndroidComposeView / 拿到 SemanticsOwner /
     * 拿到根节点 / 遍历到节点 / 节点能取矩形」的数量，回调 [stage]：
     * 0=composeView 1=owner 2=root 3=node 4=rect。
     * 用于快照文件里定位「文字锚点为空」断在哪一环。
     */
    fun diagnoseSemantics(root: View?, stage: (Int) -> Unit) {
        if (root == null) return
        forEachView(root) { v ->
            if (!v.javaClass.name.contains("AndroidComposeView")) return@forEachView
            stage(0)
            val owner = runCatching { v.javaClass.getMethod("getSemanticsOwner").invoke(v) }.getOrNull()
                ?: return@forEachView
            stage(1)
            val rootNode = rootNodeOf(owner) ?: run {
                // 断在这里时把 owner 真实类名与全部无参方法名导出，直接看 API 长什么样。
                val methods = runCatching {
                    owner.javaClass.methods
                        .filter { it.parameterTypes.isEmpty() }
                        .joinToString(",") { "${it.returnType.simpleName} ${it.name}()" }
                }.getOrDefault("枚举失败")
                lastDiagErr = "owner=${owner.javaClass.name} methods=[$methods] reflectErr=$lastReflectErr"
                return@forEachView
            }
            stage(2)
            walkSemantics(rootNode, { node ->
                stage(3)
                if (nodeRect(node) != null) stage(4)
            }, 0, intArrayOf(0))
        }
    }

    /** 最近一次语义树诊断断点处的异常原文（快照诊断用）。 */
    @Volatile var lastDiagErr: String = ""
        private set
    @Volatile private var lastReflectErr: String = ""

    /**
     * 取语义树根节点，方法名跨 Compose 版本兼容：
     * 旧版 `SemanticsOwner.rootSemanticsNode`（getter `getRootSemanticsNode`），
     * 新版改名为 `root`（getter `getRoot`）。都试一遍，失败原因记入 [lastReflectErr]。
     */
    private fun rootNodeOf(owner: Any): Any? {
        for (name in arrayOf("getRootSemanticsNode", "getRoot")) {
            val r = runCatching { owner.javaClass.getMethod(name).invoke(owner) }
                .onFailure { lastReflectErr = "$name: ${it.javaClass.simpleName}" }
                .getOrNull()
            if (r != null) return r
        }
        return null
    }

    private fun readSemantics(root: View?): String {
        if (root == null) return ""
        val loader = root.javaClass.classLoader ?: return ""
        val key = semanticsTextKey(loader) ?: return ""
        val out = ArrayList<String>()
        val counter = intArrayOf(0)
        forEachView(root) { v ->
            if (!v.javaClass.name.contains("AndroidComposeView")) return@forEachView
            val owner = runCatching { v.javaClass.getMethod("getSemanticsOwner").invoke(v) }.getOrNull()
                ?: return@forEachView
            val rootNode = rootNodeOf(owner) ?: return@forEachView
            collectSemantics(rootNode, key, out, 0, counter)
        }
        return out.joinToString("\n")
    }

    private fun forEachSemanticsNode(root: View?, visit: (Any) -> Unit) {
        if (root == null) return
        val counter = intArrayOf(0)
        forEachView(root) { v ->
            if (!v.javaClass.name.contains("AndroidComposeView")) return@forEachView
            val owner = runCatching { v.javaClass.getMethod("getSemanticsOwner").invoke(v) }.getOrNull()
                ?: return@forEachView
            val rootNode = rootNodeOf(owner) ?: return@forEachView
            walkSemantics(rootNode, visit, 0, counter)
        }
    }

    private fun walkSemantics(node: Any, visit: (Any) -> Unit, depth: Int, counter: IntArray) {
        if (depth > MAX_DEPTH || counter[0] > MAX_NODES) return
        counter[0]++
        visit(node)
        val children = runCatching { node.javaClass.getMethod("getChildren").invoke(node) }.getOrNull()
        if (children is Iterable<*>) {
            children.forEach { child -> if (child != null) walkSemantics(child, visit, depth + 1, counter) }
        }
    }

    /** 取语义节点在窗口坐标系下的矩形；优先 [getBoundsInWindow]，退回 positionInWindow+size。 */
    private fun nodeRect(node: Any): Rect? {
        runCatching {
            val r = node.javaClass.getMethod("getBoundsInWindow").invoke(node) ?: return@runCatching
            val left = r.javaClass.getMethod("getLeft").invoke(r) as Float
            val top = r.javaClass.getMethod("getTop").invoke(r) as Float
            val right = r.javaClass.getMethod("getRight").invoke(r) as Float
            val bottom = r.javaClass.getMethod("getBottom").invoke(r) as Float
            return Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
        }.onFailure { /* 退回下一方案 */ }
        runCatching {
            val pos = node.javaClass.getMethod("getPositionInWindow").invoke(node) ?: return@runCatching
            val size = node.javaClass.getMethod("getSize").invoke(node) ?: return@runCatching
            val x = pos.javaClass.getMethod("getX").invoke(pos) as Float
            val y = pos.javaClass.getMethod("getY").invoke(pos) as Float
            val w = size.javaClass.getMethod("getWidth").invoke(size) as Int
            val h = size.javaClass.getMethod("getHeight").invoke(size) as Int
            return Rect(x.toInt(), y.toInt(), (x + w).toInt(), (y + h).toInt())
        }.onFailure { /* 放弃 */ }
        return null
    }

    private fun collectSemantics(node: Any, key: Any, out: MutableList<String>, depth: Int, counter: IntArray) {
        if (depth > MAX_DEPTH || counter[0] > MAX_NODES) return
        counter[0]++
        val cfg = runCatching { node.javaClass.getMethod("getConfig").invoke(node) }.getOrNull()
        if (cfg != null) {
            val text = readConfigText(cfg, key)
            if (text.isNotBlank()) out += text
        }
        val children = runCatching { node.javaClass.getMethod("getChildren").invoke(node) }.getOrNull()
        if (children is Iterable<*>) {
            children.forEach { child -> if (child != null) collectSemantics(child, key, out, depth + 1, counter) }
        }
    }

    /** `SemanticsProperties` 是 Kotlin object：优先 INSTANCE.getText()，再试静态字段。 */
    private fun semanticsTextKey(loader: ClassLoader): Any? {
        val cls = runCatching {
            Class.forName("androidx.compose.ui.semantics.SemanticsProperties", false, loader)
        }.getOrNull() ?: return null
        runCatching {
            val instance = cls.getField("INSTANCE").get(null)
            val k = cls.getMethod("getText").invoke(instance)
            if (k != null) return k
        }
        runCatching {
            val k = cls.getField("Text").get(null)
            if (k != null) return k
        }
        return null
    }

    /** `SemanticsConfiguration.get(key)`；key 不存在时该方法会抛，交给 runCatching 降级。 */
    private fun readConfigText(config: Any, key: Any): String {
        val cfgClass = config.javaClass
        val keyClass = runCatching {
            Class.forName("androidx.compose.ui.semantics.SemanticsPropertyKey", false, cfgClass.classLoader)
        }.getOrNull() ?: return ""
        val getter = runCatching { cfgClass.getMethod("get", keyClass) }.getOrNull() ?: return ""
        val value = runCatching { getter.invoke(config, key) }.getOrNull() ?: return ""
        return if (value is Iterable<*>) value.joinToString("") { it?.toString().orEmpty() } else value.toString()
    }

    private fun readTextViews(root: View?): String {
        if (root == null) return ""
        val out = ArrayList<String>()
        forEachView(root) { v ->
            if (v is EditText) return@forEachView
            if (v is TextView) {
                val t = v.text?.toString().orEmpty()
                if (t.isNotBlank()) out += t
            }
        }
        return out.joinToString("\n")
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
