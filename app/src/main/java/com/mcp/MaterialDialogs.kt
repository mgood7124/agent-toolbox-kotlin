package com.mcp

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.Locale

/**
 * 统一的对话框构件 —— 让「删除 / 添加 / 移除」这类操作在视觉与交互上一致。
 *
 * 设计要点：
 *  - 用 MaterialAlertDialogBuilder（Material3 圆角、留白、按钮排版）；
 *  - 破坏性操作用主题 colorError 色按钮，明确后果；
 *  - 输入表单用 TextInputLayout（浮动标签 + 错误提示），不再用裸 EditText + hint。
 *
 * 四种形态，覆盖全 App 的全部弹窗诉求 —— 不要在业务代码里直接 new
 * AlertDialog.Builder / MaterialAlertDialogBuilder，样式会飘：
 *
 *   confirmDestructive  破坏性确认（删除 / 移除 / 清空）
 *   confirm             普通确认（继续 / 保存），确认键用主色
 *   prompt              单个文本输入（重命名 / 添加待办 / 新建配置）
 *   choose              列表选择（会话操作 / 窗口切换）
 *   alert               纯提示（JS alert / 校验警告），只有「知道了」
 */
object MaterialDialogs {

    // ─────────────────────── 内部工具 ───────────────────────

    /**
     * 从主题解析颜色（优先 colorError / colorPrimary 这类语义色，不写死色值）。
     *
     * 之前破坏性按钮写的是 android.R.color.holo_red_dark，浅色主题下过暗、
     * 深色主题下对比度不足，和界面其余部分不搭。改走主题属性，深浅色自动适配。
     */
    private fun themeColor(context: Context, attrRes: Int, fallback: Int): Int {
        val tv = android.util.TypedValue()
        if (!context.theme.resolveAttribute(attrRes, tv, true)) return fallback
        return if (tv.resourceId != 0) androidx.core.content.ContextCompat.getColor(context, tv.resourceId)
        else tv.data
    }

    /**
     * 统一的按钮着色 —— Material3 的 alert dialog 里有三种按钮槽位。
     *
     * 必须在 show() 之后调用，否则 getButton 返回 null（按钮尚未创建）。
     */
    private fun tintButtons(
        dialog: AlertDialog,
        context: Context,
        positiveIsDestructive: Boolean = false,
    ) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
            if (positiveIsDestructive) {
                themeColor(context, androidx.appcompat.R.attr.colorError, 0xFFB3261E.toInt())
            } else {
                themeColor(context, androidx.appcompat.R.attr.colorPrimary, 0xFF6750A4.toInt())
            }
        )
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(
            themeColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF49454F.toInt())
        )
    }

    /** 标题 + 正文的共用内容视图（间距与字号统一在 dialog_confirm.xml 里）。 */
    private fun titleMessageView(context: Context, title: String, message: String): View {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_confirm, null)
        view.findViewById<TextView>(R.id.tvConfirmTitle).text = title
        view.findViewById<TextView>(R.id.tvConfirmMessage).text = message
        return view
    }

    /**
     * 破坏性操作确认框。
     *
     * @param confirmText 确认按钮文案（如「删除」「移除」）
     * @param onConfirm   确认回调
     */
    fun confirmDestructive(
        context: Context,
        title: String,
        message: String,
        confirmText: String,
        // 这两个带默认值，想改文案或接取消回调时用命名参数传入即可；
        // onConfirm 放在最后，好让调用方用尾随 lambda 写确认逻辑。
        cancelText: String = "取消",
        onCancel: (() -> Unit)? = null,
        onConfirm: () -> Unit,
    ) {
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(titleMessageView(context, title, message))
            .setNegativeButton(cancelText) { _, _ -> onCancel?.invoke() }
            .setPositiveButton(confirmText) { _, _ -> onConfirm() }
            .setOnCancelListener { onCancel?.invoke() }
            .create()
        dialog.show()
        tintButtons(dialog, context, positiveIsDestructive = true)
    }

    /**
     * 普通确认框（非破坏性）。
     *
     * 与 [confirmDestructive] 的唯一差别是确认键用主色，适用于「继续 / 保存 / 确定」
     * 这类不造成数据丢失的动作（如引导页的「仍然继续」）。
     *
     * @param onCancel 「取消」按钮的回调。**默认 null 只适用于纯 UI 场景**；
     *   凡是背后挂着必须被消费的外部状态（最典型的是 WebView 的 JsResult ——
     *   JS 的 confirm() 在等一个结果），都**必须**传它，否则取消 = 那个状态永远悬着：
     *   页面侧表现为「点了取消就卡住」，且此后同页面所有 confirm/alert 都不再回调。
     */
    fun confirm(
        context: Context,
        title: String,
        message: String,
        confirmText: String = "确定",
        cancelText: String = "取消",
        onConfirm: () -> Unit,
        onCancel: (() -> Unit)? = null,
    ) {
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(titleMessageView(context, title, message))
            .setNegativeButton(cancelText) { _, _ -> onCancel?.invoke() }
            .setPositiveButton(confirmText) { _, _ -> onConfirm() }
            .create()
        dialog.show()
        tintButtons(dialog, context)
    }

    /**
     * 单输入框弹窗（重命名 / 添加待办 / 新建配置共用）。
     *
     * 用 dialog_prompt.xml：一个 TextInputLayout + 一个 TextInputEditText，
     * 与表单弹窗同一套浮动标签样式，不再出现裸 EditText 撑在对话框里。
     *
     * @param hint        浮动标签文案
     * @param value       初始值
     * @param confirmText 确认按钮文案
     * @param required    为空时是否拦截并提示
     * @param onValidated 校验通过后回调（已 trim）
     */
    fun prompt(
        context: Context,
        title: String,
        hint: String,
        value: String = "",
        confirmText: String = "确定",
        required: Boolean = true,
        onValidated: (String) -> Unit,
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_prompt, null)
        val til = view.findViewById<TextInputLayout>(R.id.tilPrompt)
        val et = view.findViewById<TextInputEditText>(R.id.etPrompt)
        til.hint = hint
        et.setText(value)
        et.setSelection(et.text?.length ?: 0)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton(confirmText, null)  // 先不设回调，show 后接管以支持校验拦截
            .create()
        dialog.show()
        tintButtons(dialog, context)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = et.text?.toString()?.trim().orEmpty()
            if (required && text.isEmpty()) {
                til.error = "不能为空"
                return@setOnClickListener
            }
            til.error = null
            dialog.dismiss()
            onValidated(text)
        }
    }

    /**
     * 列表选择弹窗（会话操作 / 窗口切换共用）。
     *
     * 用 dialog_list.xml 承载选项：标题固定在顶部，列表可滚动且带最大高度，
     * 选项行高与颜色统一 —— 不再用 AlertDialog 内置 setItems（那套排版由系统决定，
     * 深浅色与圆角容易和其他弹窗不一致）。
     *
     * @param items     选项文案
     * @param destructiveIndexes 需要标红的选项下标（如「删除」那一项）
     * @param onSelect  选中回调
     */
    fun choose(
        context: Context,
        title: String,
        items: List<String>,
        destructiveIndexes: Set<Int> = emptySet(),
        onSelect: (Int) -> Unit,
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_list, null)
        view.findViewById<TextView>(R.id.tvListTitle).text = title
        val list = view.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvDialogList)
        val errorColor = themeColor(context, androidx.appcompat.R.attr.colorError, 0xFFB3261E.toInt())
        val normalColor = themeColor(context, com.google.android.material.R.attr.colorOnSurface, 0xFF1C1B1F.toInt())

        val dialog = MaterialAlertDialogBuilder(context)
            .setView(view)
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        tintButtons(dialog, context)

        list.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
        list.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): androidx.recyclerview.widget.RecyclerView.ViewHolder {
                val row = LayoutInflater.from(parent.context).inflate(R.layout.item_dialog_choice, parent, false)
                return object : androidx.recyclerview.widget.RecyclerView.ViewHolder(row) {}
            }

            override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {
                val tv = holder.itemView as TextView
                tv.text = items[position]
                tv.setTextColor(if (position in destructiveIndexes) errorColor else normalColor)
                tv.setOnClickListener {
                    dialog.dismiss()
                    onSelect(position)
                }
            }

            override fun getItemCount() = items.size
        }
    }

    /**
     * 纯提示弹窗（JS alert / 校验警告共用）。
     *
     * 只有一个「知道了」按钮，且按钮用主色 —— 与确认类弹窗视觉一致，
     * 但语义上明确「这不是个要你二选一的框」。
     *
     * @param cancelable 是否允许返回键/点外部关闭（JS alert 需传 false 以同步结果）
     */
    /**
     * 多选列表弹窗（拉取模型列表后勾选要导入的模型）。
     *
     * 与 [choose] 的区别：那个是「选一项立即关框」，这个是「勾若干项再确认」，
     * 因此需要独立一份实现 —— 用 [choose] 逐项点选没法表达「多选集合」。
     *
     * 交互细节：
     *  - 每行一个 MaterialCheckBox，点击整行切换勾选（不要求精确点中小方块）；
     *  - 顶部固定标题 + 已选计数 + 全选/清空，模型动辄上百个时不用手点到底；
     *  - 确认键在未勾选任何项时提示且不关框（避免导入了 0 个还显示成功）。
     *
     * @param preselect 初始已勾选项的文案集合（用于把已存在的模型预先勾上）
     * @param onConfirm 确认回调，参数为按**原始顺序**排列的已勾选文案
     */
    fun chooseMulti(
        context: Context,
        title: String,
        items: List<String>,
        preselect: Set<String> = emptySet(),
        confirmText: String = "导入",
        onConfirm: (List<String>) -> Unit,
    ) {
        if (items.isEmpty()) {
            alert(context, title, "没有可选项")
            return
        }
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_multi_choice, null)
        view.findViewById<TextView>(R.id.tvMultiTitle).text = title
        val tvCount = view.findViewById<TextView>(R.id.tvMultiCount)
        val btnAll = view.findViewById<TextView>(R.id.tvMultiSelectAll)
        val btnNone = view.findViewById<TextView>(R.id.tvMultiSelectNone)
        val list = view.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvMultiList)

        val checked = BooleanArray(items.size) { items[it] in preselect }

        val dialog = MaterialAlertDialogBuilder(context)
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton(confirmText, null)
            .create()
        dialog.show()
        tintButtons(dialog, context)

        fun updateCount() {
            tvCount.text = "已选 ${checked.count { it }} / ${items.size}"
        }

        list.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context)
        val adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): androidx.recyclerview.widget.RecyclerView.ViewHolder {
                val row = LayoutInflater.from(parent.context).inflate(R.layout.item_dialog_multi, parent, false)
                return object : androidx.recyclerview.widget.RecyclerView.ViewHolder(row) {}
            }

            override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {
                val cb = holder.itemView.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.cbMultiItem)
                val tv = holder.itemView.findViewById<android.widget.TextView>(R.id.tvMultiItem)
                tv.text = items[position]
                // 先清监听再设值：RecyclerView 复用行时 setChecked 会触发旧监听，
                // 把别的下标的勾选状态改掉（经典复用 bug）。
                cb.setOnCheckedChangeListener(null)
                cb.isChecked = checked[position]
                cb.setOnCheckedChangeListener { _, isChecked ->
                    checked[position] = isChecked
                    updateCount()
                }
                // 整行可点（复选框本身设了 clickable=false，点击统一由整行接管，
                // 避免「点方框」和「点文字」两条路径状态不同步）。
                holder.itemView.setOnClickListener { cb.isChecked = !cb.isChecked }
            }

            override fun getItemCount() = items.size
        }
        list.adapter = adapter
        updateCount()

        btnAll.setOnClickListener {
            for (i in checked.indices) checked[i] = true
            adapter.notifyDataSetChanged()
            updateCount()
        }
        btnNone.setOnClickListener {
            for (i in checked.indices) checked[i] = false
            adapter.notifyDataSetChanged()
            updateCount()
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val picked = items.filterIndexed { i, _ -> checked[i] }
            if (picked.isEmpty()) {
                android.widget.Toast.makeText(context, "请至少选择一个模型", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            onConfirm(picked)
        }
    }

    /**
     * 新建 OpenAI 配置对话框：Base URL + API Key + 「获取模型」+ 模型名。
     *
     * 为什么单开一个方法而不复用 [prompt]：
     *  - 需要三个输入 + 一个网络按钮，prompt 只承载单输入；
     *  - 拉取失败时**不能关框**（用户要改了 URL 再试），而 prompt 的确认键语义是「校验通过即关框」；
     *  - 拉取成功走 [chooseMulti]，多选结果回填到「模型名」输入框（逗号分隔展示），
     *    让用户看得见自己选了什么，也允许手动微调。
     *
     * @param onFetchModels 由调用方提供拉取实现（IO + 错误处理在那边），
     *        返回 null 表示失败（本方法会保留对话框）。
     * @param onConfirm 确认回调：baseUrl / apiKey / 模型名列表（至少一个）
     */
    fun newOpenAIProfile(
        context: Context,
        initialBaseUrl: String = "",
        initialApiKey: String = "",
        onFetchModels: (baseUrl: String, apiKey: String, onResult: (List<String>?, String?) -> Unit) -> Unit,
        onConfirm: (baseUrl: String, apiKey: String, models: List<String>) -> Unit,
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_openai_new_profile, null)
        val tilUrl = view.findViewById<TextInputLayout>(R.id.tilNewBaseUrl)
        val tilModel = view.findViewById<TextInputLayout>(R.id.tilNewModel)
        val etUrl = view.findViewById<TextInputEditText>(R.id.etNewBaseUrl)
        val etKey = view.findViewById<TextInputEditText>(R.id.etNewApiKey)
        val etModel = view.findViewById<TextInputEditText>(R.id.etNewModel)
        val btnFetch = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNewFetchModels)

        etUrl.setText(initialBaseUrl)
        etKey.setText(initialApiKey)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.settings_new_profile_title))
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定", null)  // show 后接管，以便校验拦截
            .create()
        dialog.show()
        tintButtons(dialog, context)

        btnFetch.setOnClickListener {
            val baseUrl = etUrl.text?.toString()?.trim().orEmpty()
            if (baseUrl.isEmpty()) {
                tilUrl.error = context.getString(R.string.settings_new_need_url)
                return@setOnClickListener
            }
            tilUrl.error = null
            btnFetch.isEnabled = false
            btnFetch.text = context.getString(R.string.settings_fetch_models_loading)
            // 对话框在拉取期间保持打开：失败时用户能直接改 URL 重试
            onFetchModels(baseUrl, etKey.text?.toString().orEmpty()) { models, error ->
                btnFetch.isEnabled = true
                btnFetch.text = context.getString(R.string.settings_fetch_models)
                if (models == null) {
                    MaterialDialogs.alert(
                        context,
                        context.getString(R.string.settings_fetch_models),
                        context.getString(R.string.settings_fetch_models_failed, error ?: "未知错误"),
                    )
                    return@onFetchModels
                }
                chooseMulti(
                    context = context,
                    title = context.getString(R.string.settings_fetch_models_title),
                    items = models,
                ) { picked ->
                    // 回填到模型名输入框：让用户看见选了哪些，且允许手动改成别的
                    etModel.setText(picked.joinToString(","))
                }
            }
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val baseUrl = etUrl.text?.toString()?.trim().orEmpty()
            if (baseUrl.isEmpty()) {
                tilUrl.error = context.getString(R.string.settings_new_need_url)
                return@setOnClickListener
            }
            tilUrl.error = null
            // 模型名支持逗号分隔（拉取会回填成逗号串，也可手写多个）
            val models = etModel.text?.toString().orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (models.isEmpty()) {
                tilModel.error = context.getString(R.string.settings_new_need_model)
                return@setOnClickListener
            }
            tilModel.error = null
            dialog.dismiss()
            onConfirm(baseUrl, etKey.text?.toString().orEmpty(), models)
        }
    }
    fun alert(
        context: Context,
        title: String,
        message: String,
        confirmText: String = "知道了",
        cancelable: Boolean = true,
        onDismiss: (() -> Unit)? = null,
    ) {
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(titleMessageView(context, title, message))
            .setPositiveButton(confirmText, null)
            .setCancelable(cancelable)
            .create()
        dialog.show()
        tintButtons(dialog, context)
        // 用统一入口接管点击：无论是点按钮还是返回键取消，都走同一个收尾回调
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.dismiss()
            onDismiss?.invoke()
        }
        dialog.setOnDismissListener { onDismiss?.invoke() }
    }

    /** 表单可选复选框定义。 */
    data class CheckboxSpec(val label: String, val checked: Boolean = false)

    /** 表单字段定义。 */
    data class Field(
        val hint: String,
        val value: String = "",
        val required: Boolean = false,
        val helper: String = "",
    )

    /**
     * 表单输入对话框（最多 3 个字段，对应 dialog_mcp_add.xml 的布局）。
     *
     * @param onValidated 校验通过后回调，参数为各字段值（按顺序）
     */
    fun form(
        context: Context,
        title: String,
        hint: String?,
        fields: List<Field>,
        confirmText: String,
        /**
         * 可选复选框：非 null 时在字段下方显示一个勾选项，
         * 其初始值即为 [CheckboxSpec.checked]，结果经 onValidated 第二参回传。
         *
         * 之所以给 form 加这个能力而非另起一个对话框：带勾选项的表单是常见形态
         * （如「信任自签名证书」），单独实现会导致样式与校验逻辑各写一份。
         */
        checkbox: CheckboxSpec? = null,
        onValidated: (List<String>, Boolean) -> Unit,
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_mcp_add, null)
        val tvHint = view.findViewById<TextView>(R.id.tvFormHint)
        if (hint.isNullOrBlank()) tvHint.visibility = View.GONE else {
            tvHint.visibility = View.VISIBLE
            tvHint.text = hint
        }

        val tils = listOf<TextInputLayout>(
            view.findViewById(R.id.tilField1),
            view.findViewById(R.id.tilField2),
            view.findViewById(R.id.tilField3),
        )
        val ets = listOf<TextInputEditText>(
            view.findViewById(R.id.etField1),
            view.findViewById(R.id.etField2),
            view.findViewById(R.id.etField3),
        )

        // 按 fields 数量显示/隐藏，避免空框残留
        tils.forEachIndexed { i, til ->
            val f = fields.getOrNull(i)
            if (f == null) {
                til.visibility = View.GONE
            } else {
                til.visibility = View.VISIBLE
                til.hint = f.hint
                til.helperText = f.helper.takeIf { it.isNotBlank() }
                ets[i].setText(f.value)
            }
        }

        // 可选复选框：按 spec 决定显示与初值
        val cb = view.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.cbTrustSelfSigned)
        if (checkbox == null) {
            cb.visibility = View.GONE
        } else {
            cb.visibility = View.VISIBLE
            cb.text = checkbox.label
            cb.isChecked = checkbox.checked
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton(confirmText, null)  // 先不设回调，show 后接管以支持校验拦截
            .create()
        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            // 校验：必填项不能为空；错误直接显示在对应输入框下方（不弹 Toast）
            var ok = true
            fields.forEachIndexed { i, f ->
                if (!f.required) return@forEachIndexed
                if (ets[i].text.isNullOrBlank()) {
                    tils[i].error = "不能为空"
                    ok = false
                } else {
                    tils[i].error = null
                }
            }
            if (!ok) return@setOnClickListener
            val values = fields.indices.map { i -> ets[i].text?.toString().orEmpty().trim() }
            val checked = checkbox != null && cb.isChecked
            dialog.dismiss()
            onValidated(values, checked)
        }
    }
    /**
     * 阻塞式进度对话框：用于「耗时长、必须让用户看到在动」的任务（导入大文件会话）。
     *
     * 为什么不能只靠 Toast：导入几十 MB 要读盘 + 解析 + 落盘，几秒到几十秒；
     * 期间没有任何反馈，用户会以为界面死了并反复点击（重复导入 → 两路并发写同一份列表）。
     *
     * @param title 标题，例如「正在导入会话」。
     * @param message 初始文案，例如「正在读取文件…」。
     * @return 句柄；主线程调用 [ProgressHandle.update] / [ProgressHandle.dismiss]。
     */
    fun progress(context: Context, title: String, message: String = ""): ProgressHandle {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val label = TextView(context).apply {
            text = message
            textSize = 13f
            setPadding(dp(20), dp(16), dp(20), 0)
        }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            setPadding(dp(20), dp(10), dp(20), 0)
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            )
            addView(
                bar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            )
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .create()
        dialog.show()
        return ProgressHandle(dialog, label, bar)
    }

}

/**
 * [MaterialDialogs.progress] 的句柄：喂进度、关窗。
 *
 * 之所以给句柄而不是直接给 `AlertDialog`：使用方（导入会话）在后台线程干活，
 * 只该拿到「更新 / 关闭」两个动作，不该自己去摸 view。
 */
class ProgressHandle internal constructor(
    private val dialog: AlertDialog,
    private val label: TextView,
    private val bar: ProgressBar,
) {
    /**
     * 按「条数」喂进度（重建向量这类按条计的任务）。
     *
     * 不能复用 [update]：它把参数当**字节**走 human() 格式化，
     * 传条数（1..30）会被格式化成 "0 KB / 0 KB" —— 看起来像进度没动。
     */
    fun updateCount(done: Int, total: Int) {
        if (!dialog.isShowing) return
        if (total > 0) {
            bar.isIndeterminate = false
            bar.progress = ((done.toLong() * 100) / total).toInt().coerceIn(0, 100)
            label.text = done.toString() + " / " + total + " 条"
        } else {
            bar.isIndeterminate = true
            label.text = done.toString() + " 条"
        }
    }

    /**
     * 喂一次进度（字节口径）。
     *
     * @param readBytes 已处理字节。
     * @param totalBytes 总字节；小于等于 0 表示未知，保持不确定态、只更新文案。
     */
    fun update(readBytes: Long, totalBytes: Long) {
        if (!dialog.isShowing) return
        if (totalBytes > 0) {
            bar.isIndeterminate = false
            bar.progress = ((readBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
            label.text = human(readBytes) + " / " + human(totalBytes)
        } else {
            bar.isIndeterminate = true
            label.text = human(readBytes)
        }
    }

    /** 关窗；幂等，调用方可以在 try/finally 里放心再调一次。 */
    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    private fun human(v: Long): String = when {
        v >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", v / 1073741824.0)
        v >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", v / 1048576.0)
        else -> String.format(Locale.US, "%.0f KB", v / 1024.0)
    }
}
