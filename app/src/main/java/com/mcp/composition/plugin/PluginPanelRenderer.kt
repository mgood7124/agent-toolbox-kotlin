package com.mcp.composition.plugin

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.mcp.R

/**
 * 把 [PluginUiPanel] 渲染成原生 View（协议见 docs/plugin-ui-extension.md §4.3）。
 *
 * 设计要点：
 *  - **无状态**：只做「模型 → View」的翻译，不持有面板数据、不管刷新；
 *  - **不抛异常**：任何组件渲染失败都跳过该条（解析层已保证模型合法，这里是最后一道兜底）；
 *  - **点击回传**：按钮只调用 [onPress]，由上层决定是否回插件取新数据；
 *    `link` 按钮的 url 已由解析层过滤为 http(s)，这里直接交给 [onOpenUrl]。
 */
object PluginPanelRenderer {

    /**
     * 渲染一块面板。
     *
     * @param onPress 点击了带 id 的按钮（非 link）
     * @param onOpenUrl 点击了 link 按钮（url 已保证是 http/https）
     */
    fun render(
        context: Context,
        panel: PluginUiPanel,
        onPress: (String) -> Unit,
        onOpenUrl: (String) -> Unit,
        pluginRoot: java.io.File? = null,
    ): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        for (node in panel.nodes) {
            val v = runCatching { renderNode(context, node, onPress, onOpenUrl, pluginRoot) }.getOrNull() ?: continue
            root.addView(v)
        }
        return root
    }

    private fun renderNode(
        context: Context,
        node: PluginUiNode,
        onPress: (String) -> Unit,
        onOpenUrl: (String) -> Unit,
        pluginRoot: java.io.File?,
    ): View? = when (node) {
        is PluginUiNode.Text -> textView(context, node.text, sizeSp = 13f, bold = false,
            alpha = if (node.style == "hint") 0.7f else if (node.style == "label") 0.85f else 1f)

        is PluginUiNode.Value -> textView(context, node.text, sizeSp = 20f, bold = true,
            color = toneColor(context, node.tone))

        is PluginUiNode.Progress -> {
            val wrap = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = (node.value * 100).toInt()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 4))
            }
            wrap.addView(bar)
            if (node.text.isNotBlank()) {
                wrap.addView(textView(context, node.text, sizeSp = 11f, bold = false, alpha = 0.75f))
            }
            wrap
        }

        is PluginUiNode.Chips -> {
            if (node.items.isEmpty()) null else {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(context, 2), 0, dp(context, 2))
                }
                for (t in node.items) {
                    val chip = TextView(context).apply {
                        text = t
                        textSize = 11f
                        setTextColor(ContextCompat.getColor(context, R.color.plugin_panel_chip_text))
                        setBackgroundResource(R.drawable.bg_plugin_panel_chip)
                        setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
                    }
                    row.addView(chip, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(context, 6) })
                }
                row
            }
        }

        is PluginUiNode.Row -> {
            if (node.items.isEmpty()) null else {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(context, 6), 0, 0)
                }
                for (b in node.items) {
                    row.addView(button(context, b, onPress, onOpenUrl))
                }
                row
            }
        }

        is PluginUiNode.Table -> table(context, node)

        is PluginUiNode.Image -> image(context, node, pluginRoot)

        is PluginUiNode.Button -> button(context, node, onPress, onOpenUrl)

        PluginUiNode.Divider -> View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.plugin_panel_divider))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
                .apply { topMargin = dp(context, 6); bottomMargin = dp(context, 6) }
        }
    }


    /**
     * 表格：表头一行（加粗、淡底）+ 数据行，每行水平平分宽度。
     *
     * 为什么不用 RecyclerView：面板最多 [PluginUiParser.MAX_ROWS] 行，套一层滚动视图足够；
     * 引 RecyclerView 会让这块渲染带上 Adapter 生命周期，收益远小于复杂度。
     */
    private fun table(context: Context, node: PluginUiNode.Table): View? {
        if (node.columns.isEmpty()) return null
        val wrap = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun rowView(cells: List<String>, header: Boolean) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in node.columns.indices) {
                val txt = cells.getOrElse(i) { "" }
                val tv = textView(
                    context, txt,
                    sizeSp = if (header) 11.5f else 12f,
                    bold = header,
                    alpha = if (header) 0.85f else 1f,
                )
                tv.maxLines = 3
                tv.ellipsize = android.text.TextUtils.TruncateAt.END
                tv.setPadding(dp(context, 4), dp(context, 3), dp(context, 4), dp(context, 3))
                row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            wrap.addView(row)
        }
        rowView(node.columns, header = true)
        for (r in node.rows) rowView(r, header = false)
        return wrap
    }

    /**
     * 图片：**只接受插件根目录内的相对路径**。
     *
     * 越界（绝对路径 / ../ / 解析后不在插件根下）一律不渲染 —— 面板数据来自插件脚本，
     * 而脚本是外部输入，不能让它把 /data/data/... 下的任意文件画到界面上。
     */
    private fun image(context: Context, node: PluginUiNode.Image, pluginRoot: java.io.File?): View? {
        val root = pluginRoot ?: return null
        val f = java.io.File(root, node.path)
        val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return null
        val filePath = runCatching { f.canonicalPath }.getOrNull() ?: return null
        if (!filePath.startsWith(rootPath + java.io.File.separator)) return null
        if (!f.isFile) return null
        val wrap = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val iv = android.widget.ImageView(context).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_START
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val bitmap = runCatching { android.graphics.BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            ?: return null
        iv.setImageBitmap(bitmap)
        wrap.addView(iv)
        if (node.caption.isNotBlank()) {
            wrap.addView(textView(context, node.caption, sizeSp = 11f, bold = false, alpha = 0.7f))
        }
        return wrap
    }
    private fun button(
        context: Context,
        b: PluginUiNode.Button,
        onPress: (String) -> Unit,
        onOpenUrl: (String) -> Unit,
    ): View {
        val btn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = b.text
            isAllCaps = false
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(context, 6) }
        }
        if (b.role == "link" && b.url != null) {
            // 外链只交给系统浏览器：面板本身没有权限做别的事。
            btn.setOnClickListener { onOpenUrl(b.url) }
        } else {
            btn.setOnClickListener { onPress(b.id) }
        }
        return btn
    }

    private fun textView(
        context: Context,
        text: String,
        sizeSp: Float,
        bold: Boolean,
        alpha: Float = 1f,
        color: Int? = null,
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = sizeSp
        this.alpha = alpha
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setTextColor(color ?: ContextCompat.getColor(context, R.color.plugin_panel_text))
        setLineSpacing(0f, 1.15f)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 2); bottomMargin = dp(context, 2) }
    }

    private fun toneColor(context: Context, tone: String): Int = ContextCompat.getColor(
        context,
        when (tone) {
            "ok" -> R.color.plugin_panel_ok
            "warn" -> R.color.plugin_panel_warn
            "danger" -> R.color.plugin_panel_danger
            else -> R.color.plugin_panel_text
        },
    )

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}
