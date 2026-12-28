package com.mcp.memory

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mcp.R
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.OpenAIProfileConfig

/**
 * 模型选择器：前端那种「两行一项目 + 右侧勾选」的列表弹窗。
 *
 * 为什么不用 [com.mcp.MaterialDialogs.choose] / `AlertDialog.setItems`：
 * 它们只能放**一段纯文本**，于是模型 id 和来源被拼成
 * 「deepseek-flash · https://api.deepseek.com/v1」这种长串 —— 实机截图里
 * 一行折成两行、一屏只看得见五六个，选模型变成了翻电话簿。
 *
 * 这里把信息拆成两行：**主行只放模型 id**（用户真正在选的东西），副行放来源，
 * 且来源按「档案分组名 > 裸域名」取值，**不出现 scheme / www / 路径**——
 * 那些字符对「选哪个模型」没有任何决策价值，只占宽度。
 */
object ModelPicker {

    /**
     * 来源的展示文案。
     *
     * 顺序：用户给分组起的名字 > 主机名（去掉 www.）> 「未设置地址」。
     * 需求原话是「OpenAI 档案的名称，没有就是简简单单的域名」，这正是这个顺序。
     */
    fun sourceLabel(auth: AuthPrefs, profile: OpenAIProfileConfig): String {
        val group = runCatching { auth.groupNameOf(profile) }.getOrDefault("")
        if (group.isNotBlank()) return group
        return hostLabel(profile.baseUrl)
    }

    /** 从 baseUrl 里取裸域名：去 scheme、去 www.、去路径与端口。解析不出来就原样返回。 */
    fun hostLabel(baseUrl: String): String {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) return "未设置地址"
        val noScheme = raw.substringAfter("://", raw)
        val host = noScheme.substringBefore('/').substringBefore(':')
        return host.removePrefix("www.").ifBlank { raw }
    }

    /** 一个可选项：档案 + 它的副标题。 */
    data class Option(val profile: OpenAIProfileConfig, val source: String)

    /**
     * 弹出选择框。
     *
     * @param includeFollow 是否在最上面加一项「跟随当前模型」（编辑记忆时可跟随；
     *        向量设置里必须落到具体档案，故不传）
     * @param selectedId    当前选中的档案 id（null 且 [includeFollow] 为 true 时表示「跟随」）
     * @param onPick        选中回调；pick 为 null 表示用户选了「跟随当前」
     */
    fun show(
        context: Context,
        title: String,
        options: List<Option>,
        selectedId: String?,
        includeFollow: Boolean = true,
        followLabel: String = "跟随当前模型",
        onPick: (OpenAIProfileConfig?) -> Unit,
    ) {
        val rows = ArrayList<Row>()
        if (includeFollow) {
            rows.add(Row(followLabel, "下次请求用当前激活的那份档案", selectedId == null))
        }
        for (o in options) {
            rows.add(Row(o.profile.model, o.source, o.profile.id == selectedId))
        }

        val view = LayoutInflater.from(context).inflate(R.layout.dialog_list, null)
        view.findViewById<TextView>(R.id.tvListTitle).text = title
        val list = view.findViewById<RecyclerView>(R.id.rvDialogList)
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(view)
            .setNegativeButton("取消", null)
            .create()
        dialog.show()

        list.layoutManager = LinearLayoutManager(context)
        list.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_model_pick, parent, false)
                return object : RecyclerView.ViewHolder(v) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val row = rows[position]
                val v = holder.itemView
                v.findViewById<TextView>(R.id.tvModelName).text = row.name
                val tvSource = v.findViewById<TextView>(R.id.tvModelSource)
                tvSource.text = row.source
                tvSource.visibility = if (row.source.isBlank()) View.GONE else View.VISIBLE
                v.findViewById<View>(R.id.ivModelCheck).visibility =
                    if (row.checked) View.VISIBLE else View.INVISIBLE
                v.setOnClickListener {
                    dialog.dismiss()
                    // 第 0 行（跟随项）在 includeFollow 时对应 null；其余按偏移取 options。
                    val offset = if (includeFollow) 1 else 0
                    onPick(if (position < offset) null else options[position - offset].profile)
                }
            }

            override fun getItemCount() = rows.size
        }
    }

    /** 列表行模型（与布局一一对应）。 */
    private data class Row(val name: String, val source: String, val checked: Boolean)
}
