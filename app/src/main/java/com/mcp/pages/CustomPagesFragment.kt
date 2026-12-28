package com.mcp.pages

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mcp.NativePageInsets
import com.mcp.R
import java.io.File

/**

 * 自定义页面管理：列出、新建、编辑 HTML、删除、打开。
 *
 * 刻意做成「极简工具页」而不是可视化编辑器：用户要的是直接控制 HTML/JS，
 * 一个带等宽字体的文本框 + 保存，比任何可视化搭积木都更符合「最大程度自定义」。
 * 想看效果就点「预览」——跳到 [CustomPageFragment] 真实运行一遍。
 */
class CustomPagesFragment : Fragment(R.layout.fragment_custom_pages) {

    private lateinit var listBox: LinearLayout

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        NativePageInsets.apply(view)
        listBox = view.findViewById(R.id.customPagesList)
        view.findViewById<MaterialButton>(R.id.btnCustomPagesBack).setOnClickListener {
            parentFragmentManager.popBackStack()
        }
        view.findViewById<MaterialButton>(R.id.btnCustomPagesNew).setOnClickListener { askNewId() }
        refresh()
    }

    private fun refresh() {
        val ctx = requireContext()
        listBox.removeAllViews()
        // 插件界面页：插件随时可启用，页面不能等重启才出现。
            runCatching { CustomPage.ensurePluginUiPage(ctx) }
            val pages = CustomPage.list(ctx)
        if (pages.isEmpty()) {
            listBox.addView(hintText("还没有自定义页面。点右上角「新建」开始——\n页面就是一个 html 文件，随便写。"))
            return
        }
        pages.forEach { page -> listBox.addView(row(page)) }
    }

    private fun row(page: CustomPage): View {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setBackgroundResource(R.drawable.bg_custom_page_card)
        }
        box.addView(TextView(ctx).apply {
            text = page.title
            textSize = 15f
            setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
        })
        box.addView(TextView(ctx).apply {
            // 来源写成括号后缀、不与正文用点号连：一排里几个点连起来像句号，
            // 读起来散（用户明确说过不要「·」）。
            // 插件带来的页面和用户手写的混在一起，没有来源标注的话，删掉插件页面后
            // 下次重扫又冒出来，而列表上看不出是谁的。
            val origin = when {
                page.id == CustomPage.PLUGIN_UI_ID -> "内置"
                page.pluginId.isNotBlank() -> "插件 " + page.pluginId
                else -> ""
            }
            val tail = listOf(origin, page.description).filter { it.isNotBlank() }.joinToString("　")
            text = page.id + if (tail.isBlank()) "" else "　" + tail
            textSize = 11.5f
            setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(0, dp(3), 0, dp(8))
        })

        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(smallBtn("打开") { open(page) })
        actions.addView(smallBtn("编辑") { edit(page) })
        // 所有页面都能删，包括早期版本自动生成的那个「插件面板」页。
        //
        // 以前这里对内置页特判「不给删除按钮」，因为删了下次启动又会被重建，
        // 观感是「删不掉」。现在那个自动生成逻辑已经整段移除，
        // 特判也就没有存在理由了 —— 留着反而让人以为删不掉。
        actions.addView(smallBtn("删除") { confirmDelete(page) })
        box.addView(actions)
        return box
    }

    private fun smallBtn(label: String, onClick: () -> Unit): MaterialButton {
        val ctx = requireContext()
        return MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            textSize = 12f
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            setPadding(dp(14), dp(4), dp(14), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) }
            setOnClickListener { onClick() }
        }
    }

    private fun hintText(text: String): TextView {
        val ctx = requireContext()
        return TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(6), dp(20), dp(6), dp(20))
        }
    }

    /** 新建：只让用户输一个 id（目录名/标题），内容用模板。 */
    private fun askNewId() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            hint = "页面目录名，例如 my-dashboard"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("新建自定义页面")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val id = input.text.toString().trim()
                if (!CustomPage.isValidId(id)) {
                    toast("名字只能用字母、数字、下划线或短横线")
                    return@setPositiveButton
                }
                val page = CustomPage.create(ctx, id)
                if (page == null) {
                    toast("目录已存在或创建失败")
                    return@setPositiveButton
                }
                refresh()
                edit(page)
            }
            .show()
    }

    /** 编辑：等宽文本框直接改 html，保存后写回磁盘。 */
    private fun edit(page: CustomPage) {
        val ctx = requireContext()
        val editor = EditText(ctx).apply {
            setText(runCatching { page.entryFile.readText() }.getOrDefault(""))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minLines = 18
            setHorizontallyScrolling(false)
        }
        val scroll = ScrollView(ctx).apply { addView(editor) }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(page.title)
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setNeutralButton("预览") { _, _ -> save(page, editor.text.toString()); open(page) }
            .setPositiveButton("保存") { _, _ -> save(page, editor.text.toString()) }
            .show()
    }

    private fun save(page: CustomPage, html: String) {
        val ok = runCatching { page.entryFile.writeText(html) }.isSuccess
        toast(if (ok) "已保存" else "保存失败")
    }

    private fun confirmDelete(page: CustomPage) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("删除页面")
            .setMessage("将删除目录 " + page.id + " 及其中的全部文件，无法撤销。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                if (CustomPage.delete(requireContext(), page.id)) refresh() else toast("删除失败")
            }
            .show()
    }

    private fun open(page: CustomPage) {
        parentFragmentManager.beginTransaction()
            .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
            .add(R.id.nav_host, CustomPageFragment.newInstance(page.id), "CUSTOM_PAGE_" + page.id)
            .addToBackStack(null)
            .commit()
    }

    private fun toast(msg: String) {
        if (isAdded) Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    /**
     * 从主题属性取颜色（深浅色各有一份）。
     *
     * 这个文件里原来全是写死的深色主题色（标题 #EDE7F6 近白、副标题 #9B91AD 浅灰），
     * 在深色底上没问题，切到浅色主题就变成「浅灰字压在白底上」—— 标题和说明一起糊掉，
     * 用户看到的就是「字体不清晰」。颜色不该由控件自己决定，而该问主题要。
     *
     * 取不到时回落到 M3 的中性前景色（#49454F ≈ colorOnSurfaceVariant 的基线值），
     * 不用纯黑：纯黑在浅色主题的柔和底色上过冲，反而刺眼。
     */
    private fun themeColor(attr: Int): Int {
        val tv = android.util.TypedValue()
        val ctx = requireContext()
        if (!ctx.theme.resolveAttribute(attr, tv, true)) return 0xFF49454F.toInt()
        return if (tv.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(ctx, tv.resourceId)
        } else {
            tv.data
        }
    }
}