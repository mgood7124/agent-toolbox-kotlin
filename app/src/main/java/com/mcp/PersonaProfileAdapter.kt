package com.mcp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.mcp.deepseek.AuthPrefs
import com.mcp.persona.PersonaProfile

/** 长按文本选择菜单里追加的操作项 id（避开 android.R.id.* 段，也不会撞系统默认项）。 */
private const val MENU_COPY_ALL = 10_001
private const val MENU_PASTE = 10_002
private const val MENU_CLEAR = 10_003
private const val MENU_RESTORE_PARSER = 10_004

/**
 * 人设档案「文件夹」列表适配器 —— 与 [WebAutomationProfileAdapter] 同构。
 *
 * - 单击档案行：设为当前生效人设（active），下一次组包即用该档案的五段提示词。
 * - 长按档案行：展开/收起该档案的内联编辑器（名称 + 系统提示词 / Agent.md /
 *   调用方式 / 工具列表形式 / 工具解析器）。
 * - 左右滑动删除由 SettingsFragment 的 ItemTouchHelper 处理。
 *
 * ## 与运行模式预设的关系
 *
 * 人设档案与预设（极简 / 完整 / PTC）**解耦**：预设管会话组合（工具白名单、协议风格），
 * 人设管「模型是谁」。两者可叠加生效。切预设不会动人设，切人设也不会动预设。
 *
 * ## 切档为什么只刷新运行时、不重建会话
 *
 * 人设五段是 system 的**静态文本**，且已落盘到 AuthPrefs；组包时按当前激活档案实时取
 * （[PresetRuntime.bootstrap] 冷启动恢复、[PresetPromptOverride.setCustomPrompts] 热切换），
 * 因此切档在下一次请求即自动生效，无需拆毁任何会话。
 *
 * ## 协议节（调用方式 / 工具列表形式 / 工具解析器）的专属性
 *
 * 这三段只在**文本协议后端**（DeepSeek 逆向 / Web 自动化）生效：OpenAI 走原生
 * function calling、本地模型不走文本协议，组包时不读这三段。[isProtocolActive] 由宿主
 * 按当前后端注入，**只用来控制「仅 DeepSeek/Web 生效」说明卡的显隐**。
 *
 * ## 为什么不对输入框做任何屏蔽
 *
 * 早先这三段在非文本后端会被 `isEnabled = false` 置灰。那是**控件级**屏蔽：连长按、
 * 文本选区手柄、复制/全选菜单一起吞掉，用户连已经填好的模板都复制不出来。而输入框
 * 长按本来就是系统自带能力，也没有任何交互逻辑与它冲突——「不生效」只需要一条如实
 * 说明，不该剥夺交互。
 *
 * 现在五段在任何后端都能照常编辑、长按、选词、复制、拖动扩选；说明卡负责告知「切到
 * DeepSeek/Web 才会参与组包」。同时给长按菜单补上「复制全文 / 粘贴 / 清空 / 恢复默认
 * 解析模板」——长按不是空手势，正经给它一份交互逻辑。这些改动只写在输入框里，
 * 不点「保存」不会落盘，随时可重新展开读回原值。
 *
 * 注意宿主里 ItemTouchHelper 仍关闭长按拖拽（isLongPressDragEnabled = false）：它关的是
 * **列表行的空拖拽**（dragDirs = 0，本就没实现拖拽排序），正是为了不把长按事件从输入框
 * 手里抢走；列表行的长按交互由 header 的「展开/收起编辑」承担，两处不矛盾。
 */
class PersonaProfileAdapter(
    private val context: Context,
    private val auth: AuthPrefs,
    /** 切档回调：传入当前激活档案（删光时为 null），宿主据此刷新运行时快照。 */
    private val onActivated: (PersonaProfile?) -> Unit,
    /** 列表需刷新回调（保存 / 删除后重建行列表）。 */
    private val onChanged: () -> Unit,
    /** 协议节当前是否**生效**（仅控制说明卡显隐，不限制任何控件交互）：仅文本协议后端为 true。 */
    protocolActive: Boolean = true,
) : RecyclerView.Adapter<PersonaProfileAdapter.VH>() {

    var profiles: MutableList<PersonaProfile> = mutableListOf()
        private set
    var activeId: String? = null
        private set
    var expandedId: String? = null
        private set

    /** 协议节是否生效（随后端切换刷新，见 [setProtocolActive]）。 */
    var isProtocolActive: Boolean = protocolActive
        private set

    val currentList: List<PersonaProfile> get() = profiles

    fun submit(list: List<PersonaProfile>, activeId: String?) {
        this.profiles = list.toMutableList()
        this.activeId = activeId
        notifyDataSetChanged()
    }

    /** 后端切换时刷新说明卡显隐；**不改输入框的可编辑性**，长按/复制等交互一律保留。 */
    fun setProtocolActive(active: Boolean) {
        if (isProtocolActive == active) return
        isProtocolActive = active
        notifyDataSetChanged()
    }

    /** 某行是否为档案行；是则返回其档案，否则 null（滑删用）。 */
    fun profileAt(position: Int): PersonaProfile? =
        profiles.getOrNull(position)

    override fun getItemCount(): Int = profiles.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_persona_profile, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val p = profiles[position]
        holder.bind(p, p.id == activeId, p.id == expandedId)
    }

    /**
     * 给输入框的**长按文本选择菜单**追加操作项：长按不是空手势，正经给它一份交互逻辑。
     *
     * 关键是走 `setCustomSelectionActionModeCallback` 而不是 `setOnLongClickListener`——
     * 后者返回 true 会消费掉长按，反而把系统选区手柄吞掉（正是要避免的）；前者只在长按
     * 已经唤起选区之后往菜单里加项，手柄、选词、拖动扩选、系统自带复制全部照常。
     * `onCreateActionMode` 返回 true，系统才会继续追加「全选 / 复制 / 剪切」等默认项。
     */
    private fun attachLongPressActions(et: EditText, withRestoreParser: Boolean) {
        // ⚠️ 长按选词手柄（拖动选择用的水滴形把手）由系统 ActionMode 自己管理，
        // 前提是 EditText 的文本选择机制正常工作。这里**不能**动
        // setTextIsSelectable / setOnLongClickListener / setOnTouchListener：
        // 任何一个都会把系统的手柄拖动逻辑顶掉，表现成「长按能选中但手柄拖不动」。
        // 我们只挂 customSelectionActionModeCallback，往系统菜单里**追加**项，
        // 不拦截触摸事件，手柄照常工作。
        et.setTextIsSelectable(true)
        et.customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_COPY_ALL, 100, "复制全文")
                menu.add(Menu.NONE, MENU_PASTE, 101, "粘贴")
                menu.add(Menu.NONE, MENU_CLEAR, 102, "清空")
                if (withRestoreParser) {
                    menu.add(Menu.NONE, MENU_RESTORE_PARSER, 103, "恢复默认解析模板")
                }
                // 返回 true 才会继续追加系统的「全选 / 复制 / 剪切」等默认项。
                // 返回 false 会让系统认为「本次不创建 ActionMode」，连带把手柄也关掉。
                return true
            }

            // 返回 false 才会让系统保留 onCreate 阶段加好的菜单；返回 true 会触发
            // invalidate → 再次回调本方法，某些 ROM 上会无限刷新。
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                when (item.itemId) {
                    MENU_COPY_ALL -> {
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText("提示词", et.text?.toString().orEmpty())
                        )
                        Toast.makeText(context, "已复制全文", Toast.LENGTH_SHORT).show()
                    }
                    MENU_PASTE -> {
                        val clip = clipboard.primaryClip
                        val text = clip?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        if (text.isNotEmpty()) {
                            val editable = et.text
                            if (editable != null) {
                                val a = et.selectionStart.coerceAtLeast(0)
                                val b = et.selectionEnd.coerceAtLeast(0)
                                editable.replace(minOf(a, b), maxOf(a, b), text)
                            } else {
                                et.append(text)
                            }
                        }
                    }
                    MENU_CLEAR -> et.setText("")
                    MENU_RESTORE_PARSER -> {
                        et.setText(com.mcp.toolbox.CustomToolParser.DEFAULT_TEMPLATE)
                        Toast.makeText(context, "已恢复默认解析模板，点「保存」生效", Toast.LENGTH_SHORT).show()
                    }
                    else -> return false // 系统默认项（全选/复制/剪切）交回系统处理
                }
                mode.finish()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {}
        }
    }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val header = itemView.findViewById<View>(R.id.persona_header)
        private val tvName = itemView.findViewById<TextView>(R.id.persona_name)
        private val tvSub = itemView.findViewById<TextView>(R.id.persona_subtitle)
        private val badge = itemView.findViewById<TextView>(R.id.persona_active_badge)
        private val editor = itemView.findViewById<View>(R.id.persona_editor)
        private val etName = itemView.findViewById<EditText>(R.id.persona_et_name)
        private val etSystem = itemView.findViewById<EditText>(R.id.persona_et_system)
        private val etAgentMd = itemView.findViewById<EditText>(R.id.persona_et_agent_md)
        private val etCallStyle = itemView.findViewById<EditText>(R.id.persona_et_call_style)
        private val etToolList = itemView.findViewById<EditText>(R.id.persona_et_tool_list)
        private val etToolParser = itemView.findViewById<EditText>(R.id.persona_et_tool_parser)
        /** 用户追加上下文：原样追加进 system 末尾，不替换任何段。 */
        private val etUserContext = itemView.findViewById<EditText>(R.id.persona_et_user_context)
        // 说明卡是「图标 + 文案」的中性提示容器，只切整块显隐；文案本身在布局里静态声明。
        private val protocolNotice = itemView.findViewById<View>(R.id.persona_protocol_locked)
        private val btnSave = itemView.findViewById<View>(R.id.persona_btn_save)

        fun bind(p: PersonaProfile, isActive: Boolean, isExpanded: Boolean) {
            tvName.text = p.name.ifBlank { "未命名人设" }
            // 副标题：标出已配置了几段，方便分辨「填了内容的」与「空壳」。
            val filled = listOf(p.systemPrompt, p.agentMd, p.callStyle, p.toolList, p.toolParser, p.userContext)
                .count { it.isNotBlank() }
            tvSub.text = if (filled == 0) "尚未配置任何提示词段" else "已配置 $filled 段提示词"
            badge.visibility = if (isActive) View.VISIBLE else View.GONE
            editor.visibility = if (isExpanded) View.VISIBLE else View.GONE

            if (isExpanded) {
                etName.setText(p.name)
                etSystem.setText(p.systemPrompt)
                etAgentMd.setText(p.agentMd)
                etCallStyle.setText(p.callStyle)
                etToolList.setText(p.toolList)
                etToolParser.setText(p.toolParser)
                etUserContext.setText(p.userContext)

                // 只提示「当前后端不生效」，**不屏蔽任何输入框**：
                // 五段一律可编辑、可长按、可选中复制，交互能力与后端无关。
                protocolNotice.visibility = if (isProtocolActive) View.GONE else View.VISIBLE
            }
        }

        private fun rowProfile(): PersonaProfile? =
            bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { profiles.getOrNull(it) }

        init {
            // 五个输入框都给长按装上操作菜单；「工具解析器」额外给「恢复默认解析模板」。
            // 放在 init 里按 ViewHolder 装一次，避免 bind 时反复重建 ActionMode.Callback。
            listOf(etName, etSystem, etAgentMd, etCallStyle, etToolList, etUserContext)
                .forEach { attachLongPressActions(it, withRestoreParser = false) }
            attachLongPressActions(etToolParser, withRestoreParser = true)

            header.setOnClickListener {
                val p = rowProfile() ?: return@setOnClickListener
                auth.setActivePersonaId(p.id)
                activeId = p.id
                notifyItemRangeChanged(0, profiles.size)
                // 切档即时生效：宿主把该档案五段灌入运行时快照
                onActivated(p)
            }
            header.setOnLongClickListener {
                val p = rowProfile() ?: return@setOnLongClickListener true
                expandedId = if (expandedId == p.id) null else p.id
                notifyItemChanged(bindingAdapterPosition)
                true
            }

            btnSave.setOnClickListener {
                val p = rowProfile() ?: return@setOnClickListener
                val updated = p.copy(
                    name = (etName.text?.toString()?.trim().orEmpty()).ifBlank { p.name },
                    systemPrompt = etSystem.text?.toString().orEmpty(),
                    agentMd = etAgentMd.text?.toString().orEmpty(),
                    callStyle = etCallStyle.text?.toString().orEmpty(),
                    toolList = etToolList.text?.toString().orEmpty(),
                    toolParser = etToolParser.text?.toString().orEmpty(),
                    userContext = etUserContext.text?.toString().orEmpty(),
                )
                auth.upsertPersonaProfile(updated)
                // 改的就是当前生效档案：运行时一并刷新
                if (p.id == auth.getActivePersonaId()) onActivated(updated)
                onChanged()
            }
        }
    }
}
