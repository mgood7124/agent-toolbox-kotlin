package com.mcp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 日志页：订阅全局日志总线 [LogStore]，用 RecyclerView 增量更新，避免全量重绘卡顿。
 */
class LogFragment : Fragment(R.layout.fragment_log) {

    private val items = ArrayList<LogEntry>()
    private val adapter = LogAdapter()
    private lateinit var rvLog: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var switchAuto: androidx.appcompat.widget.SwitchCompat

    private var autoScrollEnabled = true
    private var isAtBottom = true

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    /** 保护 items 的并发访问 */
    private val logMutex = Mutex()

    /**
     * 已经从 items 头部移除的累计条数（对应 [LogStore.trimmedTotal] 的上一次观测值）。
     *
     * 用它算差值而不是直接消费「本轮裁了几条」的事件：事件会丢，累计值不会。
     *
     * 初值 0 **不是**可用基准：trimmedTotal 从进程启动就开始累计，而 items 只是回灌的当前
     * 快照，两者零点不同。因此首个观测值只用于对齐（[trimBaseReady]），不参与裁剪。
     */
    private var lastTrimSeen = 0L

    /** 裁剪基准是否已由 [LogStore.trimmedTotal] 订阅者首帧对齐。 */
    private var trimBaseReady = false

    /** 重绘合并信号通道 */
    private val flushChannel = Channel<Unit>(Channel.CONFLATED)

    companion object {
        /** 重绘合并窗口（毫秒）：高频日志最多每这么久重绘一次 */
        private const val FLUSH_INTERVAL_MS = 120L
        /**
         * 日志显示行数上限：**与 [LogStore.MAX] 同源**。
         *
         * 旧实现这里写死 1000，而 LogStore 的环形缓冲只有 200 —— 页面因此能涨到 1000 条，
         * 表现为「限制了 200 条却一直增长」。上限只有一个事实源，页面只是缓冲的镜像。
         */
        private const val VISIBLE_MAX_LINES = LogStore.MAX
    }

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

        rvLog = view.findViewById(R.id.rvLog)
        tvEmpty = view.findViewById(R.id.tvLogEmpty)
        switchAuto = view.findViewById(R.id.switchAutoScroll)
        // 顶栏汉堡：打开侧滑抽屉
        toolbar = view.findViewById(R.id.logToolbar)
        toolbar?.setNavigationOnClickListener { (activity as? MainActivity)?.openNavDrawer() }
        (activity as? MainActivity)?.let { drawerMode = it.isDrawerNavMode() }
        applyDrawerIcon()

        // 初始化 RecyclerView
        val layoutManager = LinearLayoutManager(requireContext())
        layoutManager.stackFromEnd = true  // 新条目从底部插入
        rvLog.layoutManager = layoutManager
        rvLog.adapter = adapter

        // 检测用户是否滚动到底部（用于自动滚动判断）
        rvLog.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    isAtBottom = !recyclerView.canScrollVertically(1)
                }
            }
        })

        // 回灌历史快照
        items.addAll(LogStore.snapshot())
        // 回灌的是缓冲**当前**内容（已被裁过）。这里刻意不碰 lastTrimSeen：
        // 基准由下方 trimmedTotal 订阅者首帧自行对齐（见该处注释）。
        rebuildAll()
        updateEmpty()

        // 自动滚动开关
        switchAuto.setOnCheckedChangeListener { _, checked ->
            autoScrollEnabled = checked
            if (checked && items.isNotEmpty()) {
                rvLog.post { rvLog.scrollToPosition(adapter.itemCount - 1) }
            }
        }

        // 清空日志
        view.findViewById<View>(R.id.btnClearLog).setOnClickListener {
            lifecycleScope.launch(Dispatchers.Default) {
                LogStore.clear()
                logMutex.withLock {
                    items.clear()
                    rebuildAll()
                }
                flushChannel.trySend(Unit)
            }
        }

        // 复制全部
        view.findViewById<View>(R.id.btnCopyLog).setOnClickListener {
            if (items.isEmpty()) {
                Toast.makeText(requireContext(), R.string.log_copy_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch(Dispatchers.Default) {
                val sb = StringBuilder()
                val n = logMutex.withLock {
                    for (e in items) {
                        sb.append(timeFmt.format(java.util.Date(e.time)))
                            .append(" [").append(e.tag).append("] ").append(e.message)
                            .append("\n")
                    }
                    items.size
                }
                withContext(Dispatchers.Main.immediate) {
                    val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("agent-toolbox-kotlin logs", sb.toString()))
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.log_copied, n),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        // 实时订阅新增日志
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            LogStore.newFlow.collect { e ->
                logMutex.withLock {
                    items.add(e)
                    // 限制总数，防止内存膨胀
                    if (items.size > VISIBLE_MAX_LINES) {
                        val removeCount = items.size - VISIBLE_MAX_LINES
                        items.subList(0, removeCount).clear()
                    }
                    // 增量提交：只提交新条目，但 diff 会处理
                    // 由于 ListAdapter 的 submitList 需要完整列表，我们用全量提交
                    // 但 DiffUtil 会优化，只更新变化的部分
                    rebuildAll()
                }
                flushChannel.trySend(Unit)
            }
        }

        // 缓冲裁剪同步：消费**累计值**而不是事件。
        //
        // 旧实现订阅 SharedFlow<Int>（每轮裁几条），容量只有 16 且用 tryEmit ——
        // 高频日志下丢事件，items 就永久比缓冲多出那几条，越积越多。
        // StateFlow 只保留最新累计值：无论中间丢多少次通知，差值算出来永远正确。
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            LogStore.trimmedTotal.collect { total ->
                // 首帧只对齐基准，绝不裁行。
                //
                // trimmedTotal 是「自进程启动以来累计被裁掉的条数」，而上面回灌的 snapshot()
                // 已是**裁过之后**的缓冲内容，两者零点并不相同。若仍按 total - 0 算差值，
                // 首次收集会把这段历史差额当成「该裁的旧行」，把刚回灌的 items 头部甚至全部
                // 删掉 —— 日志页显示不全的直接原因；清除日志后「恢复正常」，只是基准被清空
                // 重置到同一起点，症状被盖住，不是修复。
                //
                // 对齐放在订阅者首帧、而不是回灌处读一次 trimmedTotal：这里与后续裁剪在同一个
                // 协程里顺序执行，不存在「基准已更新、快照还是旧的」窗口。
                if (!trimBaseReady) {
                    trimBaseReady = true
                    lastTrimSeen = total
                    return@collect
                }
                val drop = (total - lastTrimSeen).toInt()
                if (drop <= 0) return@collect
                lastTrimSeen = total
                logMutex.withLock {
                    val remove = drop.coerceAtMost(items.size)
                    if (remove > 0) items.subList(0, remove).clear()
                    rebuildAll()
                }
                flushChannel.trySend(Unit)
            }
        }

        // 合并消费者：固定间隔重绘
        viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                flushChannel.receive()
                delay(FLUSH_INTERVAL_MS)
                // 排空窗口内堆积的信号
                while (flushChannel.tryReceive().isSuccess) { /* no-op */ }
                logMutex.withLock {
                    // submitList 会触发 DiffUtil 计算，只更新变化的部分
                    adapter.submitList(items.toList())
                    updateEmpty()
                    if (autoScrollEnabled && isAtBottom) {
                        rvLog.post { rvLog.scrollToPosition(adapter.itemCount - 1) }
                    }
                }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && autoScrollEnabled && items.isNotEmpty()) {
            rvLog.post { rvLog.scrollToPosition(adapter.itemCount - 1) }
        }
    }

    private fun updateEmpty() {
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    /** 重建适配器数据 */
    private fun rebuildAll() {
        // 只保留最近 VISIBLE_MAX_LINES 条
        val start = (items.size - VISIBLE_MAX_LINES).coerceAtLeast(0)
        if (start > 0) {
            items.subList(0, start).clear()
        }
        // submitList 在消费者中执行，这里只准备数据
    }
}
