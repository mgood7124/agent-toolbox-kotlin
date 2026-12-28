package com.mcp

import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import android.widget.EditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 终端页：在工具页顶部「终端」按钮进入，直接对当前 shell 后端执行命令。
 *
 * 走能力接缝 [Seams.Shell] 而不是硬编码 PRoot —— root 模式下会自动
 * 切到 [NativeChrootShellProvider]（零损耗），与 run_bash 工具用的是同一个后端，
 * 所以这里跑出来的环境和 AI 跑出来的完全一致。
 *
 * 输出流式：Provider 的 `onLine` 回调在**后台读取线程**上触发（见
 * ProotEnvironment.execute 的 reader 线程），因此这里必须显式切回主线程再碰 View，
 * 否则会抛 CalledFromWrongThreadException。
 */
class TerminalFragment : Fragment(R.layout.fragment_terminal) {

    companion object {
        /** 单条命令超时：与 run_bash 默认值一致。 */
        private const val TIMEOUT_SECONDS = 300L

        /** 输出区最多保留的字符数，超出从头截断，避免长跑命令把内存吃满。 */
        private const val MAX_OUTPUT_CHARS = 200_000
    }

    // ⚠️ 不用 Fragment 级自建 scope（onDestroyView cancel 后永久死，视图重建后终端命令/状态刷新全部静默失效）。
    //    一律用 viewLifecycleOwner.lifecycleScope。

    private lateinit var tvOutput: TextView
    private lateinit var svOutput: ScrollView
    private lateinit var etInput: EditText
    private lateinit var btnRun: MaterialButton
    private lateinit var tvStatus: TextView

    /** 累积输出文本（避免每次追加都做 String 拼接 O(n²)）。 */
    private val outputBuffer = StringBuilder()

    /** 是否正在执行：执行中禁用「执行」按钮，防止并发跑多条命令。 */
    private var running = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 补安全区：本页是叠加在 nav_host 上的原生子页，不在 MainActivity 的工具栏白名单里，
        // 全局 padding 管不到它，不自己处理会顶到状态栏下面（见 NativePageInsets 注释）。
        NativePageInsets.apply(view)

        tvOutput = view.findViewById(R.id.tvTerminalOutput)
        svOutput = view.findViewById(R.id.svTerminalOutput)
        etInput = view.findViewById(R.id.etTerminalInput)
        btnRun = view.findViewById(R.id.btnTerminalRun)
        tvStatus = view.findViewById(R.id.tvTerminalStatus)

        view.findViewById<MaterialButton>(R.id.btnTerminalBack).setOnClickListener {
            parentFragmentManager.popBackStack()
        }
        view.findViewById<MaterialButton>(R.id.btnTerminalClear).setOnClickListener {
            outputBuffer.setLength(0)
            tvOutput.text = ""
        }
        btnRun.setOnClickListener { runCurrentInput() }
        // 键盘「执行」键等同点按钮
        etInput.setOnEditorActionListener { _, _, _ ->
            runCurrentInput()
            true
        }

        refreshStatus()
    }

    /** 刷新顶部后端状态行：显示 Provider id 与就绪情况。 */
    private fun refreshStatus() {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val shell = Seams.Shell.current
            val ready = withContext(Dispatchers.IO) {
                runCatching { shell.isReady(ctx) }.getOrDefault(false)
            }
            val err = shell.lastError
            val sb = StringBuilder()
            sb.append("后端：").append(shell.id)
            sb.append(if (ready) "（就绪）" else "（未就绪，首次执行会自动初始化）")
            if (!err.isNullOrBlank()) sb.append("\n").append(err)
            tvStatus.text = sb.toString()
        }
    }

    private fun runCurrentInput() {
        if (running) return
        val cmd = etInput.text?.toString()?.trim().orEmpty()
        if (cmd.isEmpty()) return
        val ctx = context ?: return

        running = true
        btnRun.isEnabled = false
        appendLine("$ " + cmd)
        etInput.setText("")

        // 先捕获 scope：onProgress / onLine 在后台线程回调，那里不能直接读 viewLifecycleOwner
        // （getViewLifecycleOwner 在非主线程 / 视图已销毁时会抛 IllegalStateException）。
        val uiScope = viewLifecycleOwner.lifecycleScope
        uiScope.launch {
            val shell = Seams.Shell.current
            try {
                // 首次执行前显式初始化：PRoot 未就绪时要解压整个 Debian rootfs，
                // 耗时可能几十秒。放在 IO 线程并给进度提示，避免用户以为卡死。
                val ready = withContext(Dispatchers.IO) {
                    runCatching { shell.isReady(ctx) }.getOrDefault(false)
                }
                if (!ready) {
                    appendLine("[初始化] 正在准备 " + shell.id + " 环境…")
                    val ok = shell.ensureInitialized(ctx) { msg ->
                        // onProgress 可能在后台线程触发，统一切回主线程更新 UI
                        uiScope.launch { appendLine("[初始化] " + msg) }
                    }
                    if (!ok) {
                        appendLine("[错误] 环境初始化失败：" + (shell.lastError ?: "未知原因"))
                        return@launch
                    }
                    appendLine("[初始化] 完成")
                }

                val result = withContext(Dispatchers.IO) {
                    shell.execute(ctx, cmd, TIMEOUT_SECONDS) { line ->
                        // 后台读取线程回调：切回主线程再碰 View
                        uiScope.launch { appendLine(line) }
                    }
                }

                when {
                    result.timedOut -> appendLine("[超时] 命令超过 " + TIMEOUT_SECONDS + " 秒，已终止")
                    result.truncated -> appendLine("[截断] 输出超过上限，仅保留前部分")
                }
                appendLine("[退出码] " + result.exitCode)
            } catch (e: Exception) {
                appendLine("[异常] " + (e.message ?: e.javaClass.simpleName))
            } finally {
                running = false
                btnRun.isEnabled = true
                refreshStatus()
            }
        }
    }

    /** 追加一行输出并滚到底。必须在主线程调用。 */
    private fun appendLine(line: String) {
        if (!isAdded || view == null) return
        outputBuffer.append(line).append('\n')
        // 超长时从头砍掉一半，保留最近内容
        if (outputBuffer.length > MAX_OUTPUT_CHARS) {
            outputBuffer.delete(0, outputBuffer.length - MAX_OUTPUT_CHARS / 2)
        }
        tvOutput.text = outputBuffer
        svOutput.post { svOutput.fullScroll(View.FOCUS_DOWN) }
    }

}