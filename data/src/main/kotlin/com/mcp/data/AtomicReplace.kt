package com.mcp.data

import android.annotation.TargetApi
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Atomically replaces the target file with a temporary file; returns true on success.
 *
 * Both paths are required because they serve different platform families:
 *
 *  - **`File.renameTo` (API 1）**：On Android/Linux this is `rename(2)`，**which atomically replaces**
 *    an existing target. This path is always available on this project's minSdk 24.
 *  - **`Files.move(REPLACE_EXISTING)` (API 26）**：On Windows, `rename` does not replace an existing target,
 *    `renameTo` returns false, and this is the reliable replacement path. It is also required for JVM unit tests running on Windows.
 *    
 *
 * Why explicitly branch on [Build.VERSION] instead of trying `renameTo`  after a failed `Files.move`
 *  and catching the error」：`java.nio.file` does not exist on API 24/25. Reaching that code throws
 * `NoClassDefFoundError` (`Error` not `Exception` ). Catching `catch (Throwable)` would disguise an unsupported platform as
 * an intermittent replacement failure and throw an Error on every attempt.
 * Lint's `NewApi` 会 (正确地）把它报成 error —— 那not误报，是这行代码在旧机型上
 * 确实会炸。显式判断让「不支持的平台」变成一条 return，而not一次异常。
 *
 * @param tmp 已写好完整内容的临时文件 (The division of responsibility with [target] ; otherwise `renameTo` can fail across filesystems).
 * @param target File to replace.
 * @return true if the target now contains the temporary file's contents;false if both paths fail. The target remains unchanged, and the caller must clean up [tmp]。
 */
fun replaceFileAtomically(tmp: File, target: File): Boolean {
    // Android/Linux, and all platforms when the target does not exist: rename(2) is atomic and does not depend on API 26.
    if (tmp.renameTo(target)) return true
    // Stop here on API 24/25:java.nio.file is unavailable and would throw NoClassDefFoundError.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    return nioReplaceExisting(tmp, target)
}

/**
 * `Files.move` replacement path; call only on [Build.VERSION_CODES.O] and later.
 *
 * Keeping this in a separate function lets `NewApi` 检查能落在**调用点**的 SDK 守卫上 (`@TargetApi` documents
 * 函数体内的 API 26 调用是受保护的），而not散落在主流程里。
 */
@TargetApi(Build.VERSION_CODES.O)
internal fun nioReplaceExisting(tmp: File, target: File): Boolean = try {
    Files.move(
        tmp.toPath(), target.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE,
    )
    true
} catch (t: Throwable) {
    // 文件系统不支持原子替换 (部分 FUSE / 网络盘）时退回非原子 move：
    // Losing one level of atomicity is better than permanently disabling writes on this device.
    try {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (again: Throwable) {
        false
    }
}

    
    /**
     * Atomically writes text to [target]: first write a temporary file in the same directory, then replace the target.
     *
     * 为什么要有它 (而not各处自己 `writeText`at each call site:`File.writeText` truncates the file before writing.
     * 写到一半进程被杀 (系统回收、断电、用户强杀）就只剩半截文件 —— 对**配置文件类**的数据
     *  (团队任务板、会话列表）来说，这等于整份数据消失，而且读的一方通常还会 `runCatching`
     * and turn the failure into an empty value, hiding the corruption.
     *
     * The division of responsibility with [replaceFileAtomically] is: that function only moves tmp to target;
     * this function handles the complete write / replace / cleanup sequence, so callers provide only the final contents.
     *
     * @return true = 目标已是新内容；false = 替换失败 (目标保持原样，临时文件已清理）。
     */
    fun writeTextAtomically(target: File, text: String): Boolean {
        val parent = target.parentFile ?: return false
        parent.mkdirs()
        // 临时文件必须The division of responsibility with目标**同目录**：跨文件系统的 rename 会失败，那样就退回非原子路径了。
        val tmp = File(parent, target.name + ".tmp." + System.nanoTime())
        return try {
            tmp.writeText(text, Charsets.UTF_8)
            val ok = replaceFileAtomically(tmp, target)
            if (!ok) {
                // 两条替换路径都失败 (跨分区 / 目标只读）时才退回流式覆盖：
                // Losing atomicity is better than losing this write.
                runCatching {
                    target.outputStream().use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    true
                }.getOrDefault(false)
            } else {
                true
            }
        } catch (t: Throwable) {
            false
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }
    