package com.mcp

import android.os.Build
import java.io.File
import java.io.FileOutputStream

/**
 * `java.lang.Process` 与 `ProcessBuilder` 的 **API 24 兼容层**。
 *
 * 为什么必须有这一层：下面这些成员**全是 API 26** 才有的，而本模块 `minSdk = 24`
 * 且没开 core library desugaring：
 *
 *  - `Process.waitFor(timeout, unit)`、`Process.isAlive()`、`Process.destroyForcibly()`
 *  - `ProcessBuilder.redirectInput/redirectOutput(...)`、`Redirect.PIPE`、`Redirect.appendTo(...)`
 *
 * 在 Android 7.x 上调用不是抛 Exception 而是 `NoClassDefFoundError`——它是 `Error`，
 * `catch (e: Exception)` 抓不住。表现是「终端 / PRoot / root 命令在旧机型上直接失败，
 * 而且没有任何像样的报错」，只能靠日志里的 Error 名去猜。
 *
 * 语义对齐：
 * - [isAlive]：用 `exitValue()` 是否抛 `IllegalThreadStateException` 判定，与 `isAlive()` 等价；
 * - [waitFor]：短睡眠轮询 `exitValue()`，精度受 [POLL_MS] 限制——现网调用方都是 200ms 级
 *   的等待切片，这个误差可以忽略，且比「每片都抛一次 Error」确定得多；
 * - [killForcibly]：**已知降级**。API 26 以下只能 `destroy()`（SIGTERM）：`Process.pid()`
 *   同样是 API 26，拿不到 pid 就没法 `kill -9`。su / proot 不忽略 SIGTERM，实测够用；
 *   真要 SIGKILL 只能走到 shell 里按名字杀，那会误伤同名的其它进程，不做。
 */
object ProcessCompat {

    /** 轮询间隔。太小空转烧 CPU，太大让「停止」按钮变迟钝。 */
    private const val POLL_MS = 20L

    /** 进程是否还活着（等价 `Process.isAlive()`）。 */
    fun isAlive(p: Process): Boolean = try {
        p.exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    /**
     * 等进程结束，最多 [timeoutMs] 毫秒。
     *
     * @return true 表示在超时前已经结束（等价 `waitFor(t, unit)` 的返回值）。
     */
    fun waitFor(p: Process, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (!isAlive(p)) return true
            val remainMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainMs <= 0) return false
            try {
                Thread.sleep(minOf(remainMs, POLL_MS))
            } catch (e: InterruptedException) {
                // 中断不该被吞掉：恢复标志位后按当前真实状态作答，由调用方决定后续。
                Thread.currentThread().interrupt()
                return !isAlive(p)
            }
        }
    }

    /** 尽力杀掉进程。API 26 以下退化为 `destroy()`（见类注释里的降级说明）。 */
    fun killForcibly(p: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { p.destroyForcibly() }
        } else {
            runCatching { p.destroy() }
        }
    }

    /**
     * 把进程的输出（调用方需已 `redirectErrorStream(true)`）持续追加到 [file]。
     *
     * 替代 API 26 的 `ProcessBuilder.Redirect.appendTo(file)`：后者在旧机型上根本不可用，
     * 而「后台任务把输出落到日志文件」是 detached 进程唯一可观测的途径。
     * 泵线程是 daemon，进程退出、流 EOF 时自然结束，不需要额外回收。
     */
    fun appendOutputTo(p: Process, file: File) {
        file.parentFile?.mkdirs()
        Thread({
            try {
                FileOutputStream(file, true).use { out ->
                    p.inputStream.copyTo(out)
                    out.flush()
                }
            } catch (t: Throwable) {
                LogStore.w("PROC", "后台任务日志泵结束（" + file.name + "）: " + t.message)
            }
        }, "proc-log-pump").apply { isDaemon = true }.start()
    }
}
