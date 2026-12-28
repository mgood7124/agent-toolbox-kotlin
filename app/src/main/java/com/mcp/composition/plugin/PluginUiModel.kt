package com.mcp.composition.plugin

import com.mcp.serialization.McpJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 插件面板渲染协议 v1 的**数据模型**（纯数据，无 Android 依赖，可直接单测）。
 *
 * 为什么把解析和渲染拆开：解析层要能脱离设备跑测试（截断、降级、未知组件都不该靠
 * 真机验证），渲染层只做「照着模型摆 View」这一件事。协议文档见 docs/plugin-ui-extension.md。
 */
sealed interface PluginUiNode {
    /** 纯文本行。style: label / body / hint。 */
    data class Text(val text: String, val style: String = "body") : PluginUiNode

    /** 强调数值行（大字 + 语义色）。tone: default / ok / warn / danger。 */
    data class Value(val text: String, val tone: String = "default") : PluginUiNode

    /** 细进度条。value 已夹到 0..1。 */
    data class Progress(val value: Float, val text: String = "") : PluginUiNode

    /** 一排小胶囊。 */
    data class Chips(val items: List<String>) : PluginUiNode

    /** 横向一行按钮（最多 3 个）。 */
    data class Row(val items: List<Button>) : PluginUiNode

    /** 按钮：要么回传 press 给插件，要么打开外链。 */
    data class Button(
        val id: String,
        val text: String,
        /** primary / plain / link。 */
        val role: String = "plain",
        /** role=link 时要打开的地址；非 http(s) 一律丢弃。 */
        val url: String? = null,
    ) : PluginUiNode

    /**
     * 表格：一行表头 + 若干数据行。用于「列表型」面板（资产清单、漏洞列表、得分明细）。
     *
     * 为什么不让插件自己排版：一旦允许自由布局，就会演变成「插件自己写 UI」，
     * 尺寸/对齐/暗色模式全部要宿主替它修。表格是「结构化数据」的最小共约数：
     * 列由宿主容器布局，内容由插件给。
     *
     * @param columns 表头（最多 [MAX_COLUMNS] 列，超出截断）
     * @param rows    数据行：每行是一个字符串数组，长度不足补空，超出截断
     */
    data class Table(
        val columns: List<String>,
        val rows: List<List<String>>,
    ) : PluginUiNode

    /**
     * 图片：只接受**插件自己目录内的相对路径**，不接受网址。
     *
     * 为什么不放行 http(s)：面板是本机观测面，放行网址等于给插件一个「无控制外连 + 收集 IP」
     * 的能力，而用户整整一数都不知道。路径由宿主拼到插件根目录内，越界一律丢弃。
     *
     * @param path   相对于插件根目录的路径（如 `shots/xxx.png`）
     * @param caption 图注（可空）
     */
    data class Image(
        val path: String,
        val caption: String = "",
    ) : PluginUiNode

    /** 1dp 分隔线。 */
    object Divider : PluginUiNode
}

/** 一次渲染的内容：标题 + 节点列表。 */
data class PluginUiPanel(
    val title: String,
    val nodes: List<PluginUiNode>,
) {
    val isEmpty: Boolean get() = nodes.isEmpty()
}

/**
 * 协议解析器。所有「坏输入」都在这里被吸收成合法的窄结果 —— 渲染层因此不需要再防。
 *
 * 三条硬规则（对应文档 §4.3 / §6）：
 *  1. 未知 type → 退化成 [PluginUiNode.Text]（把 text 字段原样显示），绝不抛异常、绝不留白；
 *  2. 所有文本截断到 [MAX_TEXT]；chips ≤ [MAX_CHIPS]、row 按钮 ≤ [MAX_ROW_BUTTONS]、节点总数 ≤ [MAX_NODES]；
 *  3. link 按钮的 url 只放行 http/https，其余当作普通按钮。
 */
object PluginUiParser {

    const val MAX_TEXT = 2000
    const val MAX_CHIPS = 8
    const val MAX_ROW_BUTTONS = 3
    const val MAX_NODES = 50
    const val MAX_COLUMNS = 6
    const val MAX_ROWS = 20
    const val MAX_CELL = 80

    /** 解析插件脚本的输出。任何异常都返回 null，由调用方显示错误占位。 */
    fun parse(output: String): PluginUiPanel? {
        val obj = runCatching { McpJson.parseToJsonElement(output).jsonObject }.getOrNull() ?: return null
        val title = str(obj["title"])?.take(MAX_TEXT)
        val nodesRaw = runCatching { obj["nodes"]?.jsonArray }.getOrNull() ?: return null
        val nodes = mutableListOf<PluginUiNode>()
        for (el in nodesRaw) {
            if (nodes.size >= MAX_NODES) break
            val node = runCatching { el.jsonObject }.getOrNull() ?: continue
            parseNode(node)?.let { nodes.add(it) }
        }
        return PluginUiPanel(title = title.orEmpty(), nodes = nodes)
    }

    private fun parseNode(node: JsonObject): PluginUiNode? {
        val type = str(node["type"])?.lowercase()
        return when (type) {
            "text" -> PluginUiNode.Text(str(node["text"]).orEmpty().take(MAX_TEXT), str(node["style"]) ?: "body")
            "value" -> PluginUiNode.Value(str(node["text"]).orEmpty().take(MAX_TEXT), str(node["tone"]) ?: "default")
            "progress" -> {
                val v = (num(node["value"]) ?: 0.0).coerceIn(0.0, 1.0)
                PluginUiNode.Progress(v.toFloat(), str(node["text"]).orEmpty().take(MAX_TEXT))
            }
            "chips" -> {
                val items = runCatching { node["items"]?.jsonArray }.getOrNull() ?: return PluginUiNode.Chips(emptyList())
                val texts = items.mapNotNull { str(it)?.take(MAX_TEXT) }.take(MAX_CHIPS)
                PluginUiNode.Chips(texts)
            }
            "row" -> {
                val items = runCatching { node["items"]?.jsonArray }.getOrNull() ?: return PluginUiNode.Row(emptyList())
                val buttons = items.mapNotNull { parseButton(it) }.take(MAX_ROW_BUTTONS)
                PluginUiNode.Row(buttons)
            }
            "table" -> {
                val cols = runCatching { node["columns"]?.jsonArray }.getOrNull()
                    ?.mapNotNull { str(it)?.take(MAX_CELL) }?.take(MAX_COLUMNS) ?: emptyList()
                // 行内单元格也按**列数**截断并补齐：前端按下标取格子，长短不齐会让表格错位。
                // 先截列是一回事，这里再按 cols.size 归一 —— 插件多给或少给格子都不会画歪。
                val rows = runCatching { node["rows"]?.jsonArray }.getOrNull()
                    ?.mapNotNull { rowEl ->
                        val cells = runCatching { rowEl.jsonArray }.getOrNull() ?: return@mapNotNull null
                        val one = cells.map { str(it).orEmpty().take(MAX_CELL) }.take(MAX_COLUMNS)
                        if (one.size >= MAX_COLUMNS) one
                        else one + List(MAX_COLUMNS - one.size) { "" }
                    }?.take(MAX_ROWS) ?: emptyList()
                // 没有表头的表格没意义：降级成纯文本，而不是留一个空壳。
                if (cols.isEmpty()) {
                    val t = rows.joinToString("\n") { it.joinToString(" | ") }
                    if (t.isBlank()) null else PluginUiNode.Text(t.take(MAX_TEXT), "hint")
                } else {
                    PluginUiNode.Table(cols, rows)
                }
            }
            "image" -> {
                val path = str(node["path"])?.trim().orEmpty()
                // 只收相对路径：绝对路径与 ../ 都会越出插件根，在渲染层拼路径时再次校验。
                val safe = path.isNotBlank() && !path.startsWith("/") && !path.contains("..")
                if (!safe) null else PluginUiNode.Image(path, str(node["caption"]).orEmpty().take(MAX_TEXT))
            }
            "button" -> parseButton(node)
            "divider" -> PluginUiNode.Divider
            else -> {
                // 未知 type：能拿到 text 就显示出来，拿不到就整条忽略（不能因为是未知组件就空白一片）。
                val text = str(node["text"])
                if (text.isNullOrBlank()) null else PluginUiNode.Text(text.take(MAX_TEXT), "hint")
            }
        }
    }

    private fun parseButton(el: JsonElement): PluginUiNode.Button? {
        val obj = runCatching { el.jsonObject }.getOrNull() ?: return null
        val id = str(obj["id"])?.takeIf { it.isNotBlank() } ?: return null
        val text = str(obj["text"])?.take(MAX_TEXT) ?: id
        val role = str(obj["role"]) ?: "plain"
        val rawUrl = str(obj["url"])
        // 只放行 http(s)：file:// / javascript: 之类绝不能进浏览器打开链路。
        val url = rawUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        return PluginUiNode.Button(id, text, role, url)
    }

    private fun str(el: JsonElement?): String? {
        if (el == null) return null
        val p = runCatching { el.jsonPrimitive }.getOrNull() ?: return null
        return runCatching { p.content }.getOrNull()
    }

    private fun num(el: JsonElement?): Double? {
        if (el == null) return null
        val p = runCatching { el.jsonPrimitive }.getOrNull() ?: return null
        return p.content.toDoubleOrNull()
    }
}

/**
 * 选中「哪块面板 + 哪个按钮」的一次交互，由渲染层回传给插件。
 *
 * 单独成类型是为了让渲染层不依赖 Android 也能描述交互（单测只测这份数据），
 * 也避免把 Bundle / View 之类的东西渗进协议层。
 */
data class PluginUiPress(
    val panelId: String,
    val buttonId: String,
)
