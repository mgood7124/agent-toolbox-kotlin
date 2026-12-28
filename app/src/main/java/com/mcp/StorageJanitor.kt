package com.mcp

import android.content.Context
import com.mcp.compaction.ToolResultSpill
import java.io.File

/**
 * 应用私有目录的定期清扫。
 *
 * 背景：App 内有一批「按时间戳/随机 id 新建、从不回收」的落盘目录，
 * 长期使用后只增不减，是设备存储被无故占用（可达数十 GB）的主因：
 *  - browser/        ：截图、整页长图（每张可达数 MB）
 *  - browser/downloads：页面触发的下载
 *  - recordings/     ：语音输入录音（转写完即无用）
 *  - attachments/    ：聊天附件副本
 *  - ptc/            ：run_code 失败时保留的脚本目录
 *  - spill/          ：工具结果落盘的全文（长工具输出），单会话有容量上限、文件有保留期
 *
 * 这些都不是用户的正式数据，属于会话/操作的过程产物，适合按「保留期」回收。
 * 保留期刻意给得宽松（默认 7 天），避免误删用户近期还在用的文件；
 * 删不掉（占用中/权限）一律忽略，不影响主流程。
 *
 * spill/ 也在这里清扫：单会话总量上限与文件保留期由 ToolResultSpill 自己实现（
 * 写入路径上就要守配额），这里只做启动时的兜底回收（TTL 过期、会话已不存在的孤儿目录）。
 *
 * 注意：这里**不**碰 proot/（由 ProotEnvironment 管理），避免两处逻辑互相打架。
 */
object StorageJanitor {

    private const val TAG = "JANITOR"

    /** 默认保留期：7 天。 */
    private const val DEFAULT_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

    /** 语音录音更短命：转写完成后即无价值，保留 3 天足够回看。 */
    private const val RECORDING_RETENTION_MS = 3L * 24 * 60 * 60 * 1000

    /**
     * 执行一次清扫。设计为幂等、可重复调用，建议 App 启动时在后台线程调用一次。
     *
     * @return 删除的文件数与释放的字节数（仅用于日志）。
     */
    fun sweep(context: Context): Pair<Int, Long> {
        var count = 0
        var bytes = 0L

        fun purge(dirName: String, retentionMs: Long) {
            val dir = File(context.filesDir, dirName)
            if (!dir.isDirectory) return
            val cutoff = System.currentTimeMillis() - retentionMs
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.lastModified() >= cutoff) return@forEach
                val len = f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    count++
                    bytes += len
                }
            }
        }

        purge("browser", DEFAULT_RETENTION_MS)
        purge("browser/downloads", DEFAULT_RETENTION_MS)
        purge("recordings", RECORDING_RETENTION_MS)
        purge("attachments", DEFAULT_RETENTION_MS)

        // ptc/ 下每个 run 是子目录：整个目录够旧才删（失败保留的脚本便于排查）
        val ptcDir = File(context.filesDir, "ptc")
        if (ptcDir.isDirectory) {
            val cutoff = System.currentTimeMillis() - DEFAULT_RETENTION_MS
            ptcDir.listFiles()?.forEach { f ->
                if (!f.isDirectory || f.lastModified() >= cutoff) return@forEach
                val size = sizeOf(f)
                if (runCatching { f.deleteRecursively() }.getOrDefault(false)) {
                    count++
                    bytes += size
                }
            }
        }

        // 孤儿任务日志：App 刚启动时内存任务表必为空，此前进程留下的日志
        // 再也不会被任何逻辑认领（task/bg id 随机），只能靠这里按保留期回收。
        // 与「正在跑的任务」无冲突：进程刚起，尚无运行中任务。
        fun purgeLogs(dirName: String, retentionMs: Long) {
            val dir = File(context.filesDir, dirName)
            if (!dir.isDirectory) return
            val cutoff = System.currentTimeMillis() - retentionMs
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || !f.name.endsWith(".log") || f.lastModified() >= cutoff) return@forEach
                val len = f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    count++
                    bytes += len
                }
            }
        }

        purgeLogs("bash_tasks", DEFAULT_RETENTION_MS)
        purgeLogs("async_tasks", DEFAULT_RETENTION_MS)

        // spill/：工具结果全文。单会话超配额由写入路径淘汰，这里做启动兜底——
        // TTL 过期文件、会话已不存在的孤儿目录、空目录。
        // 删不掉一律忽略（沿用本类既有约定），失败不影响主流程。
        runCatching {
            val s = ToolResultSpill.sweepSpill(
                File(context.filesDir, "spill"),
                System.currentTimeMillis(),
                sessionExists = { dirName -> ToolResultSpill.sessionExists(context, dirName) }
            )
            count += s.filesRemoved
            bytes += s.bytesRemoved
        }

        // 历史遗留：早期版本把 Gradle 构建日志直接散落在 filesDir 根目录
        // （gradle_build_<ts>.log）。新版本已改写到 gradle_logs/，这里回收旧的。
        val rootCutoff = System.currentTimeMillis() - 3_600_000L
        context.filesDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("gradle_build_") &&
                f.name.endsWith(".log") && f.lastModified() < rootCutoff
            ) {
                val len = f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    count++
                    bytes += len
                }
            }
        }
        // 新版构建日志目录同样按 1 小时回收
        purgeLogs("gradle_logs", 3_600_000L)

        // 孤儿团队板：团队任务板挂在「根会话」上，文件名为 team_tasks_<会话id>.json。
            // 正常路径下删会话时会一并清掉（ChatBridge.forgetSession），但历史版本留下的、
            // 或删除中途被杀的那批会一直躺着 —— 谁也不会再去认领它，白占空间还会被界面
            // 的「最近改过的板子」兜底翻出来当成幽灵数据。
            //
            // 双保险：**文件够旧** 且 **该会话在任何后端命名空间里都不存在** 才删。
            // 只看「会话不存在」不够：跨后端切换时另一种 tag 的会话列表可能还没加载。
            runCatching {
                val cutoff = System.currentTimeMillis() - DEFAULT_RETENTION_MS
                val liveSids = HashSet<String>()
                for (backend in com.mcp.core.llm.BackendType.entries) {
                    val tag = com.mcp.data.LocalStore.backendTag(backend)
                    runCatching {
                        com.mcp.data.LocalStore.loadSessions(context, tag).forEach { liveSids.add(it.id) }
                    }
                }
                context.filesDir.listFiles { f ->
                    f.isFile && f.name.startsWith("team_tasks_") && f.name.endsWith(".json") &&
                        f.lastModified() < cutoff
                }?.forEach { f ->
                    val rootId = f.name.removePrefix("team_tasks_").removeSuffix(".json")
                    // 文件名里的 id 被 sanitize 过（非 [A-Za-z0-9_.-] 换成 _），
                    // 会话 id 形如 oa-<uuid>，恰好全在合法字符集内，这里能原样比对。
                    if (rootId.isNotBlank() && rootId !in liveSids) {
                        val len = f.length()
                        if (runCatching { f.delete() }.getOrDefault(false)) {
                            count++
                            bytes += len
                        }
                    }
                }
            }
    
        if (count > 0) {
            LogStore.i(TAG, "启动清扫完成：删除 $count 个过期产物，释放 ${bytes / 1024} KB")
        }
        return count to bytes
    }

    private fun sizeOf(file: File): Long {
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf(::sizeOf) ?: 0L
    }
}