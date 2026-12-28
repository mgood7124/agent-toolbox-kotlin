package com.mcp.data.persistence

import com.mcp.data.replaceFileAtomically
import java.io.File

/**
 * 存量会话日志的一次性「瘦身」（配合 [SessionLogShrink]）。
 *
 * 为什么需要它：[SessionLogShrink] 只在**新写入**时生效，磁盘上已经存在的百 MB 级日志不会自己变小；
 * 而打开那种会话时 `readRaw + split + 全量解码` 依然会把堆打满（真实事故：123 MB 日志 → 512 MB 堆 OOM）。
 *
 * 实现要点：**流式**逐行读、逐行替换、写临时文件、原子 rename。峰值内存只有单行大小，
 * 与日志总大小无关 —— 如果走 `backend.readRaw` 就又把 123 MB 拉回内存了，等于没救。
 */
object SessionLogCompactor {

    /** 超过这个字节数才值得压缩（小日志来回重写没收益）。 */
    const val TRIGGER_BYTES = 8L * 1024 * 1024

    /** 压缩结果：便于上层打日志/做提示。 */
    data class Result(
        val beforeBytes: Long,
        val afterBytes: Long,
        val lines: Int,
        val shrankFields: Int,
    ) {
        val savedBytes: Long get() = beforeBytes - afterBytes
    }

    /**
     * 压缩单个日志文件。
     *
     * 未达阈值、文件不存在、或压缩后没有变小（例如后端不支持外置）时不改动文件并返回 null。
     * 全程先写 `*.compact.tmp`，只有确实变小才原子替换 —— 中途异常不会损坏原日志。
     */
    fun compact(
        file: File,
        sid: String,
        tag: String,
        backend: PersistenceBackend,
        triggerBytes: Long = TRIGGER_BYTES,
        // 注入点而非测试后门：替换语义在**平台之间**本来就不同（见 replaceFileAtomically），
        // 单测跑在 JVM 上、SDK 恒为 0，拿不到 Android 那条 rename(2) 路径，
        // 于是显式传入「本平台可用」的那个实现，测的仍是压缩逻辑本身。
        replace: (File, File) -> Boolean = ::replaceFileAtomically,
    ): Result? {
        if (!file.isFile) return null
        val before = file.length()
        if (before < triggerBytes) return null
        if (backend.spillRoot == null) return null
        val beforeModified = file.lastModified()

        // tmp 名带唯一成分：压缩可能被「启动时扫一遍」和「打开会话时补一次」同时触发，
        // 固定名会让两个压缩器互相截断对方正在写的临时文件，然后其中一个把半截日志盖上去。
        val tmp = File(file.parentFile, file.name + "." + System.nanoTime() + ".compact.tmp")
        var lines = 0
        var shrank = 0
        try {
            file.bufferedReader(Charsets.UTF_8, 64 * 1024).use { reader ->
                tmp.bufferedWriter(Charsets.UTF_8, 64 * 1024).use { writer ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        lines++
                        val out = shrinkLine(line, sid, tag, backend)
                        if (out !== line) shrank++
                        writer.write(out)
                        writer.write("\n")
                    }
                }
            }
            val after = tmp.length()
            if (after >= before) {
                tmp.delete()
                return null
            }
            // 乐观并发：压缩是后台跑的，前台随时可能在 append / 删除这个会话。
            // 源文件在这段时间里变过（长度或 mtime）就放弃本次替换 —— 宁可下次启动再来，
            // 也绝不能拿旧快照覆盖掉用户刚写入的消息。
            if (!file.exists() || file.length() != before || file.lastModified() != beforeModified) {
                tmp.delete()
                return null
            }
            // 换上去必须跨平台：Windows 上 File.renameTo 覆盖不了已存在目标（临时文件写好了
            // 却换不上，日志**永远压不动**且无报错）；而 API 24/25 上又没有 java.nio.file.Files
            // （minSdk=24，未开 desugaring，调用会抛 NoClassDefFoundError）。
            // 两个分支各管一类平台，顺序也固定 —— 详见 [com.mcp.data.replaceFileAtomically]。
            if (!replace(tmp, file)) {
                tmp.delete()
                return null
            }
            return Result(before, after, lines, shrank)
        } catch (t: Throwable) {
            // 任何异常都保持原文件不动，只清理临时文件。
            runCatching { tmp.delete() }
            return null
        }
    }

    /**
     * 扫描 `<Chat>/<tag>/` 下所有会话日志并压缩；返回被压缩的会话数。
     *
     * 命名约定与 [LocalStore] 一致：`Chat/<tag>/<sid去掉tag前缀>/<tag>_msg_<sid>.json`。
     */
    fun compactAll(
        chatTagRoot: File,
        tag: String,
        backend: PersistenceBackend,
        triggerBytes: Long = TRIGGER_BYTES,
        replace: (File, File) -> Boolean = ::replaceFileAtomically,
    ): Int {
        if (!chatTagRoot.isDirectory) return 0
        var count = 0
        val dirs = chatTagRoot.listFiles() ?: return 0
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            val logs = dir.listFiles { f -> f.isFile && f.name.contains("_msg_") && f.name.endsWith(".json") } ?: continue
            for (log in logs) {
                val sid = "$tag-${dir.name}"
                if (compact(log, sid, tag, backend, triggerBytes, replace) != null) count++
            }
        }
        return count
    }

    /**
     * 清理孤儿外置目录：会话已被删除，`spill/<tag>/<sid>/` 却还留着。
     *
     * 为什么需要：删会话的主路径已级联清理（见 LocalStore.deleteMessages / clearAll），
     * 但历史版本删过的会话、或被中断的清理，都会留下没有归属的外置文件 —— 它们再也不会被
     * 任何引用串指到，纯占空间，而内容寻址又保证了不会误删仍在用的文件。
     *
     * @return 被删除的目录数。
     */
    fun purgeSpillOrphans(spillTagRoot: File, chatTagRoot: File): Int {
        if (!spillTagRoot.isDirectory) return 0
        val dirs = spillTagRoot.listFiles() ?: return 0
        var removed = 0
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            if (File(chatTagRoot, dir.name).exists()) continue
            if (runCatching { dir.deleteRecursively() }.getOrDefault(false)) removed++
        }
        return removed
    }

    /**
     * 单行处理：header 行（type=session）原样保留；事件行解码后交给 [SessionLogShrink]。
     *
     * header 必须原样保留的原因：它承载 version/id/createdAt/tag，拿 [SessionLogEvent] 解码再编码会
     * 把这些字段吃掉（SessionLogEvent 没有它们），日志就不再自描述了。
     */
    private fun shrinkLine(line: String, sid: String, tag: String, backend: PersistenceBackend): String {
        val ev = SessionEventLog.decodeEventLine(line) ?: return line
        if (ev.type == "session") return line
        val shrunk = SessionLogShrink.shrink(ev, sid, tag, backend)
        return if (shrunk === ev) line else SessionEventLog.eventLine(shrunk)
    }
}
