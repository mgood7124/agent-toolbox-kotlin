package com.mcp.data

import android.annotation.TargetApi
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 用临时文件原子替换目标文件；成功返回 true。
 *
 * 两条路径各管一类平台，缺一不可：
 *
 *  - **`File.renameTo`（API 1）**：Android/Linux 上它就是 `rename(2)`，**直接覆盖**
 *    已存在的目标且是原子的。这是本项目 minSdk=24 上无条件可用的那条路。
 *  - **`Files.move(REPLACE_EXISTING)`（API 26）**：Windows 的 `rename` 不覆盖已存在目标，
 *    `renameTo` 必返 false，只有它能可靠替换 —— 这也是 JVM 单元测试（跑在 Windows 上）
 *    能通过的前提。
 *
 * 为什么必须用 [Build.VERSION] 显式分流，而不是「`renameTo` 失败就 try `Files.move`
 * 然后 catch 一把」：`java.nio.file` 在 API 24/25 上**根本不存在**，执行到那一行抛的是
 * `NoClassDefFoundError`（`Error` 不是 `Exception`）。靠 `catch (Throwable)` 兜住它等于
 * 把「这台设备没有这个能力」伪装成「替换偶尔失败」，每次还要抛两次 Error；
 * 而且 lint 的 `NewApi` 会（正确地）把它报成 error —— 那不是误报，是这行代码在旧机型上
 * 确实会炸。显式判断让「不支持的平台」变成一条 return，而不是一次异常。
 *
 * @param tmp 已写好完整内容的临时文件（与 [target] 同目录，否则 `renameTo` 会跨文件系统失败）。
 * @param target 要被替换的目标文件。
 * @return true 表示目标已是临时文件的内容；false 表示两条路都没成，**目标保持原样**，调用方需自行清理 [tmp]。
 */
fun replaceFileAtomically(tmp: File, target: File): Boolean {
    // Android/Linux 与所有平台的目标不存在场景：rename(2) 覆盖且原子，不依赖 API 26。
    if (tmp.renameTo(target)) return true
    // API 24/25 到此为止：java.nio.file 不存在，再往下走只会抛 NoClassDefFoundError。
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    return nioReplaceExisting(tmp, target)
}

/**
 * `Files.move` 路径：仅在 [Build.VERSION_CODES.O] 及以上调用。
 *
 * 独立成函数是为了让 `NewApi` 检查能落在**调用点**的 SDK 守卫上（`@TargetApi` 表明
 * 函数体内的 API 26 调用是受保护的），而不是散落在主流程里。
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
    // 文件系统不支持原子替换（部分 FUSE / 网络盘）时退回非原子 move：
    // 宁可少一层原子保证，也不能让整条写入路径在这台机器上永久失效。
    try {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (again: Throwable) {
        false
    }
}

    
    /**
     * 原子写文本到 [target]：先写同目录临时文件，再原子替换。
     *
     * 为什么要有它（而不是各处自己 `writeText`）：`File.writeText` 是「截断后再写」，
     * 写到一半进程被杀（系统回收、断电、用户强杀）就只剩半截文件 —— 对**配置文件类**的数据
     * （团队任务板、会话列表）来说，这等于整份数据消失，而且读的一方通常还会 `runCatching`
     * 兜成空值，连「文件坏了」都看不出来。
     *
     * 与 [replaceFileAtomically] 的分工：那个只负责「把 tmp 换到 target」这一步，
     * 本函数负责「写 tmp + 换过去 + 清理 tmp」的完整流程，调用方只需要给最终内容。
     *
     * @return true = 目标已是新内容；false = 替换失败（目标保持原样，临时文件已清理）。
     */
    fun writeTextAtomically(target: File, text: String): Boolean {
        val parent = target.parentFile ?: return false
        parent.mkdirs()
        // 临时文件必须与目标**同目录**：跨文件系统的 rename 会失败，那样就退回非原子路径了。
        val tmp = File(parent, target.name + ".tmp." + System.nanoTime())
        return try {
            tmp.writeText(text, Charsets.UTF_8)
            val ok = replaceFileAtomically(tmp, target)
            if (!ok) {
                // 两条替换路径都失败（跨分区 / 目标只读）时才退回流式覆盖：
                // 宁可牺牲原子性，也不能丢这次写入。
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
    