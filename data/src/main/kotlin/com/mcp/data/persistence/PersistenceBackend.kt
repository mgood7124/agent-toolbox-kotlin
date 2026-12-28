package com.mcp.data.persistence

import java.io.File

/**
 * 会话日志的物理存储接缝（capability seam）。
 *
 * 借鉴 deepseek-harness 的 `PersistenceBackend`：协调器（[PersistenceCoordinator]）只
 * 依赖这组最小原语做缓冲/串行化/游标/采纳/崩溃修复，而不关心底层是文件、SQLite 还是
 * 对象存储。当前唯一的实现是 [JsonlPersistenceBackend]（每会话一个 append-only 文件）。
 */
interface PersistenceBackend {
    /** 读取某会话日志的原始文本；不存在返回 null。 */
    fun readRaw(sid: String): String?

    /**
     * 以字符流打开某会话日志；不存在或打不开返回 null。调用方负责 close。
     *
     * 默认实现退化为 [readRaw]（内存/测试后端照旧整串读）；文件后端会覆盖为真正的流式读，
     * 让 [SessionEventLog.scanStream] 不必先把整份日志读成一个 String。
     */
    fun openRaw(sid: String): java.io.Reader? = readRaw(sid)?.reader()

    /** 原子覆写整个日志文件（materialize / rebuild / torn-tail 修复用）。 */
    fun write(sid: String, text: String)

    /** 追加一行（调用方负责行内容与换行结尾）。 */
    fun appendLine(sid: String, line: String)

    /** 删除某会话的日志文件。 */
    fun delete(sid: String)

    /** 某会话日志文件的最后修改时间（Unix 秒）；不存在返回 0.0。 */
    fun lastModified(sid: String): Double

    /** 某会话日志文件的字节长度；不存在返回 0。用于读缓存的新鲜度判定（B8）。 */
    fun length(sid: String): Long

    /**
     * 读该会话日志的**上一份好备份**（`<tag>_msg_<sid>.json.bak`）；没有或不支持时返回 null。
     *
     * 为什么要有：会话日志是整份覆写的（重建 / 压缩 / PTC 折叠），一旦上游误传空列表，
     * 旧内容就再也找不回来（真实事故：会话 oa-94aa2c12 的 80 多条事件被写成了只剩 header 行）。
     * 内存/测试后端保持默认 null —— 不备份、也不参与恢复，行为与改动前一致。
     */
    fun readBackup(sid: String): String? = null

    /** 流式打开上一份好备份；不存在或不支持时返回 null。默认退化到 [readBackup]。 */
    fun openBackup(sid: String): java.io.Reader? = readBackup(sid)?.reader()

    /**
     * 落盘层大字段外置（[SessionLogShrink]）的根目录；`null` = 该后端不支持外置。
     *
     * 内存/测试后端保持默认 `null`，此时写路径完全不外置 —— 行为与历史版本逐字节一致，
     * 便于单测与回滚。文件后端 [JsonlPersistenceBackend] 指向 `<filesDir>/spill`。
     */
    val spillRoot: File? get() = null

    /**
     * 按相对路径写一个外置文件，返回是否成功。
     *
     * 内容寻址：同一份内容被反复写入时应命中既有文件（实现方可「已存在就跳过」）。
     * 返回 false 时调用方会保留原文进日志 —— 宁可日志大一点，也不能丢数据。
     */
    fun writeSpill(relPath: String, text: String): Boolean = false

    /** 按相对路径读外置文件；不存在或后端不支持时返回 null。 */
    fun readSpill(relPath: String): String? = null

    /**
     * 按相对路径读外置文件的**前 [maxChars] 个字符**。
     *
     * UI「展开全文」只需要看个开头，而外置文件可能有几十 MB —— 全读回来等于把 OOM 又请回来。
     * 默认实现是「读全文再截断」（内存不省），文件后端会覆盖成流式限读。
     */
    fun readSpillHead(relPath: String, maxChars: Int): String? {
        val full = readSpill(relPath) ?: return null
        return if (full.length <= maxChars) full else full.substring(0, maxChars)
    }
}
