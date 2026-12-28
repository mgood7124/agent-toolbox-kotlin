package com.mcp

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 待办任务管理页：列表 + 状态切换 + 新增 + 删除。
 *
 * 任务数据由 [TodoStore] 持久化；同时注册为 LLM 工具：
 * 模型侧主入口是 [todo_write]（整表替换，对齐 dsh），细粒度调整走
 * [list_todos] / [add_todo] / [update_todo] 等。
 */
class TodoFragment : Fragment(R.layout.fragment_todo) {

    // ⚠️ 不要用 Fragment 级自建 scope 跑轮询：
    //   1) 它在 onDestroyView 里 cancel 之后就永久死了 —— Activity 重建后 findFragmentByTag
    //      取回同一个实例，onViewCreated 里的 scope.launch 不再执行（轮询停摆）；
    //   2) 反过来若 Fragment 实例没被复用（每次重建都 new 一个），旧实例的 scope 没人 cancel，
    //      while(true) 轮询协程就永久泄漏 —— 每重建一次多一个，最终 OOM
    //      （真机栈：TodoFragment$onViewCreated$2.invokeSuspend → delay → OutOfMemoryError）。
    // 一律改用 viewLifecycleOwner.lifecycleScope：视图销毁自动取消，视图重建自动重新起。
    private val adapter = TodoAdapter()
    private var lastVersion = -1L

    /** 导航模式是否为抽屉：true 时顶栏显示汉堡按钮。默认 false（底栏），
     *  与 MainActivity 默认一致，避免首帧显示汉堡再被隐藏。 */
    private var drawerMode = false
    private var toolbar: com.google.android.material.appbar.MaterialToolbar? = null

    /** 由 MainActivity 在导航模式切换时调用（底栏模式隐藏汉堡，避免双入口）。 */
    fun setDrawerMode(enabled: Boolean) {
        drawerMode = enabled
        applyDrawerIcon()
    }

    private fun applyDrawerIcon() {
        // 用 context 而非 requireContext：applyNavMode 可能在 Fragment attach 之前被调用。
        // 此时 toolbar 为 null 会先返回，加上判空是双保险。
        val ctx = context ?: return
        val tb = toolbar ?: return
        tb.navigationIcon = if (drawerMode) {
            androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_menu)
        } else null
    }


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<RecyclerView>(R.id.rvTodos).adapter = adapter
        view.findViewById<FloatingActionButton>(R.id.fabAddTodo).setOnClickListener { showAddDialog() }
        // 顶栏汉堡：打开侧滑抽屉（抽屉模式下才有意义；底栏模式点了无副作用）
        toolbar = view.findViewById(R.id.todoToolbar)
        toolbar?.setNavigationOnClickListener { (activity as? MainActivity)?.openNavDrawer() }
        // 标题右侧的「团队任务」入口：进团队共享任务板的只读视图。
        // 为什么放在待办页顶栏：两者是同一件事的两种形态 ——
        // 待办是「你给自己排的活」，团队任务板是「AI 把活拆给队友之后的状态」，
        // 用户想确认「它现在在干嘛」时，视线本来就在这一页。
        toolbar?.inflateMenu(R.menu.todo_menu)
        toolbar?.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_team_tasks) {
                parentFragmentManager.beginTransaction()
                    .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
                    // 与 ToolsFragment 的子页面同款：add 叠加，返回时 popBackStack 回到本页，
                    // 用 replace 会把 tab 页从容器里摘掉，返回就回不来了。
                    .add(R.id.nav_host, TeamTasksFragment(), "EXT_TEAM_TASKS")
                    .addToBackStack(null)
                    .commit()
                true
            } else {
                false
            }
        }
        // 主动同步当前模式（applyNavMode 可能早于本视图创建）
        (activity as? MainActivity)?.let { drawerMode = it.isDrawerNavMode() }
        applyDrawerIcon()

        // 启动时立即刷新，并每 2 秒检查版本号变化。
        // 用 viewLifecycleOwner.lifecycleScope：视图销毁自动取消（不会像自建 scope 那样
        // 「cancel 后永久死」或「没人 cancel 而泄漏」）。
        viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                val v = TodoStore.version
                if (v != lastVersion) {
                    lastVersion = v
                    reload(view)
                }
                kotlinx.coroutines.delay(2000)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        view?.let { reload(it) }
    }

    private fun reload(root: View) {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx   = requireContext()
            val tasks = withContext(Dispatchers.IO) { TodoStore.load(ctx) }
            val stats = withContext(Dispatchers.IO) { TodoStore.stats(ctx) }

            val empty  = root.findViewById<TextView>(R.id.tvTodoEmpty)
            val rv     = root.findViewById<RecyclerView>(R.id.rvTodos)
            val tvSum  = root.findViewById<TextView>(R.id.tvTodoSummary)

            if (tasks.isEmpty()) {
                empty.visibility = View.VISIBLE
                rv.visibility    = View.GONE
                tvSum.visibility = View.GONE
            } else {
                empty.visibility = View.GONE
                rv.visibility    = View.VISIBLE
                adapter.submit(tasks)
            }

            // 摘要行（有内容才显示）
            val summaryText = TodoStatus.values()
                .filter { (stats[it] ?: 0) > 0 }
                .joinToString("  ") { "${it.label}: ${stats[it]}" }
            if (summaryText.isNotEmpty()) {
                tvSum.text = summaryText
                tvSum.visibility = View.VISIBLE
            } else {
                tvSum.visibility = View.GONE
            }
        }
    }

    /**
         * 会话 id 的短名（"oa-3f0c78e2-..." → "3f0c78e2"）。
         *
         * 待办条目的行宽有限，完整 id 会挤掉标题；取 uuid 首段足够用户区分
         * 「哪几次对话里加的」。子代理会话带 sub- 前缀，保留前缀本身也是信息。
         */
        private fun shortSession(sid: String): String = TodoStore.shortSession(sid)
    
        private fun showAddDialog() {
        val ctx = requireContext()
        MaterialDialogs.prompt(
            context = ctx,
            title = "添加待办任务",
            hint = "任务标题",
            confirmText = "添加",
        ) { title ->
            // 对话框确认时用户可能已切走 Tab（视图销毁）→ viewLifecycleOwner 会抛。
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { TodoStore.add(ctx, title) }
                // 聊天页的任务面板与这一页看同一份主清单，写完立刻让它刷新。
                ChatBridge.notifyTodosChanged()
                // 视图可能已销毁（用户切走 Tab）→ requireView() 会抛；用 view 判空。
                val v = view ?: return@launch
                reload(v)
            }
        }
    }

    // ─────────────────────── Adapter ───────────────────────

    private inner class TodoAdapter : RecyclerView.Adapter<TodoAdapter.VH>() {

        private var items: List<TodoTask> = emptyList()

        fun submit(list: List<TodoTask>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = layoutInflater.inflate(R.layout.item_todo, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            val task = items[pos]
            h.tvStatus.text  = task.status.mdBox
            h.tvTitle.text   = task.title
            // 标出模型写的条目：同一个清单里用户手写的和模型规划的混在一起，
            // 不标来源时用户会以为「我没加过这条，是不是串数据了」。
            h.tvId.text      = "#${task.id}" +
                    (if (task.source == TODO_SOURCE_MODEL) "（模型）" else "") +
                    // 会话归属：同一份清单里混着不同对话创建的条目，标出「哪来的」才不至于
                    // 让用户以为串数据。只做展示标记，点/删仍按 id 全局命中，不受会话影响。
                    //
                    // 无归属要写成「全局」而不是留空：这一页「+」建的条目本来就没有会话，
                    // 空着会让人以为「归属丢了」，而它其实是「每条对话都看得见」的意思。
                    (task.sessionId?.let { "（" + shortSession(it) + "）" } ?: "（全局）")

            if (!task.notes.isNullOrEmpty()) {
                h.tvNotes.visibility = View.VISIBLE
                h.tvNotes.text       = task.notes
            } else {
                h.tvNotes.visibility = View.GONE
            }

            // 标题颜色：已完成/跳过显示为次要色
            val alpha = if (task.status == TodoStatus.DONE || task.status == TodoStatus.SKIPPED) 0.45f else 1f
            h.tvTitle.alpha = alpha

            // 点击状态图标循环切换
            h.tvStatus.setOnClickListener {
                val next = task.status.next()
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        TodoStore.updateStatus(requireContext(), task.id, next)
                    }
                    ChatBridge.notifyTodosChanged()
                    val v = view ?: return@launch
                    reload(v)
                }
            }

            // 删除
            h.btnDelete.setOnClickListener {
                MaterialDialogs.confirmDestructive(
                    context = requireContext(),
                    title = "删除待办",
                    message = "删除「${task.title}」？此操作不可恢复。",
                    confirmText = "删除",
                ) {
                    // 对话框确认时用户可能已切走 Tab（视图销毁）→ viewLifecycleOwner / requireContext 会抛。
                    val ctx = context ?: return@confirmDestructive
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { TodoStore.delete(ctx, task.id) }
                        ChatBridge.notifyTodosChanged()
                        val v = view ?: return@launch
                        reload(v)
                    }
                }
            }
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvStatus: TextView = v.findViewById(R.id.tvTodoStatus)
            val tvTitle : TextView = v.findViewById(R.id.tvTodoTitle)
            val tvNotes : TextView = v.findViewById(R.id.tvTodoNotes)
            val tvId    : TextView = v.findViewById(R.id.tvTodoId)
            val btnDelete: TextView = v.findViewById(R.id.btnTodoDelete)
        }
    }
}
