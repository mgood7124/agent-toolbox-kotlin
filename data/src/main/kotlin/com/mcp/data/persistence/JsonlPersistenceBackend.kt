package com.mcp.data.persistence

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * 会话日志的 JSONL 文件后端：每个会话一个 append-only 文件。
 *
 * 借鉴 deepseek-harness 的 `session-persistence-jsonl`：后端只实现
 * [PersistenceBackend] 的最小物理原语（读/覆写/追加/删除/时间戳），把缓冲、串行化、
 * 游标、物化、崩溃修复交由 [PersistenceCoordinator] 编排，二者之间只有文件字节往来。
 *
 * 文件路径演进为按会话分目录布局：`<filesDir>/Chat/<tag>/<sid>/<tag>_msg_<sid>.json`。
 * `tag` 是后端命名空间（ds/oa），`sid` 是会话 id；会话 id 带 `tag-` 前缀时目录名去掉该前缀。
 *
 * 注意：Android 单进程应用无 dsh 那种多进程并发写，因此无需 zstd 分帧、link/unlink 原子
 * 发布、目录 fsync 那套 POSIX 语义；「原子覆写」用「临时文件 + 同目录 rename」近似即可，
 * 足以覆盖应用崩溃时留半行（torn tail）的自愈场景。
 */
class JsonlPersistenceBackend(
    private val filesDir: File,
    private val tag: String,
) : PersistenceBackend {

    /** 会话目录：`<filesDir>/Chat/<tag>/<sid>`（会话 id 带 `tag-` 前缀时目录名去掉该前缀）。 */
    private fun sessionDir(sid: String): File =
        File(File(File(filesDir, "Chat"), tag), sid.removePrefix("$tag-"))

    private fun file(sid: String): File = File(sessionDir(sid), "${tag}_msg_$sid.json")

    override fun readRaw(sid: String): String? {
        val f = file(sid)
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()
    }

    override fun openRaw(sid: String): java.io.Reader? {
        val f = file(sid)
        if (!f.exists()) return null
        return runCatching { f.bufferedReader(Charsets.UTF_8) }.getOrNull()
    }

    override fun write(sid: String, text: String) {
        val f = file(sid)
        val dir = f.parentFile ?: return
        runCatching { dir.mkdirs() }
        backupBeforeOverwrite(sid, f)
        val tmp = File(dir, "${f.name}.${System.nanoTime()}.tmp")
        runCatching {
            writeTextStream(tmp, text)
            // 同目录 rename 覆盖既有文件（Android 内部存储保证同文件系统，rename 可靠）。
            if (!tmp.renameTo(f)) {
                writeTextStream(f, text)
            }
        }.getOrElse { /* 写失败时尽力清理临时文件，不冒泡破坏上层游标判定 */ }
        if (tmp.exists()) runCatching { tmp.delete() }
    }

    override fun appendLine(sid: String, line: String) {
        runCatching {
            val f = file(sid)
            f.parentFile?.mkdirs()
            // 流式追加：避免 line + "\n" 再 toByteArray 的两次整串复制。
            java.io.FileOutputStream(f, true).use { out ->
                java.io.OutputStreamWriter(out, Charsets.UTF_8).use { w ->
                    w.write(line)
                    w.write("\n")
                }
            }
        }
    }

    /** 流式写整份文本（writeText 会先 toByteArray 一份等长字节数组）。 */
    private fun writeTextStream(f: File, text: String) {
        f.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
    }

    /** 备份路径：与主日志同目录，`<tag>_msg_<sid>.json.bak`。 */
    private fun backupFile(sid: String): File = File(sessionDir(sid), "${tag}_msg_$sid.json.bak")

    /**
     * 覆写前把「上一份好日志」留成 `.bak`。
     *
     * 为什么必须备份：`write` 是整份覆盖（rebuild / overlayPtcCalls / 自愈重写），上游一次
     * 误传空列表就能把整段历史写成 0 条 —— 真实事故：会话 oa-94aa2c12 的 80 多条事件只剩
     * 一行 session 头，盘上没有任何副本可回滚。只在旧文件**仍可解析且确有事件**时才备份
     *（同 sessions.json 的纪律：否则等于把半份坏文件备份成「好备份」）。
     */
    private fun backupBeforeOverwrite(sid: String, f: File) {
        runCatching {
            if (f.exists() && f.length() > 0L) {
                // 流式判断「旧日志是否确有事件」：旧实现 readText + scan 会为备份再复制整份
                // （大日志下这个判断本身就可能 OOM）。
                val hasEvents = f.bufferedReader(Charsets.UTF_8).use {
                    SessionEventLog.scanStream(it).events.isNotEmpty()
                }
                if (hasEvents) {
                    f.copyTo(backupFile(sid), overwrite = true)
                }
            }
        }
    }

    /** 读 `<tag>_msg_<sid>.json.bak`；没有则 null。 */
    override fun readBackup(sid: String): String? {
        val f = backupFile(sid)
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()
    }

    override fun openBackup(sid: String): java.io.Reader? {
        val f = backupFile(sid)
        if (!f.exists()) return null
        return runCatching { f.bufferedReader(Charsets.UTF_8) }.getOrNull()
    }

    override fun delete(sid: String) {
        runCatching { file(sid).delete() }
        // 备份随主文件一起删：否则「删消息/删会话」之后再建同 id 会话，
        // 空日志会被读路径判成「空得可疑」而从旧 .bak 复活已删的历史。
        runCatching { backupFile(sid).delete() }
    }

    override fun lastModified(sid: String): Double {
        val f = file(sid)
        return if (f.exists()) f.lastModified() / 1000.0 else 0.0
    }

    override fun length(sid: String): Long {
        val f = file(sid)
        return if (f.exists()) f.length() else 0L
    }

    /**
     * 外置目录：`<filesDir>/log-shrink`（与 `Chat/` 同级，便于整体备份与清理）。
     *
     * 刻意**不复用** `<filesDir>/spill`：那是 [com.mcp.compaction.ToolResultSpill]（上下文层）的
     * 命名空间，布局是 `spill/<sessionId>/` 且带配额淘汰与孤儿回收。若把会话日志的外置目录也塞进去，
     * 它会把 `spill/<tag>/` 当成一个「会话已删除」的目录整棵删掉——两个 GC 互相打架。
     */
    override val spillRoot: File = File(filesDir, SessionLogShrink.SPILL_ROOT_DIR)

    /** 解析外置相对路径，并挡掉目录穿越（引用串存在日志里，理论上可被改写）。 */
    private fun spillFile(relPath: String): File? {
        val root = spillRoot
        val target = File(root, relPath)
        val prefix = root.canonicalPath + File.separator
        return if (target.canonicalPath.startsWith(prefix)) target else null
    }

    override fun writeSpill(relPath: String, text: String): Boolean {
        val f = spillFile(relPath) ?: return false
        // 内容寻址：指纹相同即同一份内容，重复写入直接命中（整篇 HTML 反复写只落一份）。
        if (f.exists() && f.length() > 0L) return true
        return runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.${System.nanoTime()}.tmp")
            // 流式编码：避免大字符串再 `toByteArray()` 出一份等长字节数组（几十 MB 的瞬时峰值）。
            FileOutputStream(tmp).use { out ->
                OutputStreamWriter(out, Charsets.UTF_8).use { writer -> writer.write(text) }
            }
            if (tmp.renameTo(f)) return@runCatching true
            // rename 失败但目标已存在（并发写同一内容）：也算成功。
            val existed = f.exists() && f.length() > 0L
            tmp.delete()
            existed
        }.getOrDefault(false)
    }

    override fun readSpill(relPath: String): String? {
        val f = spillFile(relPath) ?: return null
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()
    }

    /** 流式限读：只把前 [maxChars] 个字符读进内存（外置文件可能几十 MB，全读回来会重演 OOM）。 */
    override fun readSpillHead(relPath: String, maxChars: Int): String? {
        val f = spillFile(relPath) ?: return null
        if (!f.exists() || maxChars <= 0) return null
        return runCatching {
            f.bufferedReader(Charsets.UTF_8, 64 * 1024).use { reader ->
                val buf = CharArray(minOf(maxChars, 64 * 1024).coerceAtLeast(1))
                val sb = StringBuilder(minOf(maxChars, 256 * 1024))
                var remain = maxChars
                while (remain > 0) {
                    val n = reader.read(buf, 0, minOf(buf.size, remain))
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                    remain -= n
                }
                sb.toString()
            }
        }.getOrNull()
    }
}
