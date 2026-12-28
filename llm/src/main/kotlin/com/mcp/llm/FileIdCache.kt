package com.mcp.llm

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 文档上传得到的 `file_id` 的**进程内复用表**（只有一份，见 docs/prefix-cache.md ⑧）。
 *
 * 为什么需要：Chat Completions / Responses 的文档必须以 `file_id` 引用，而 `POST /files`
 * 每传一次就给一个**新 id**。历史里那条带文档的 user 消息于是逐轮变化 —— 它后面整段对话
 * 都失去前缀缓存。复用同一个 id，能让「文件没变」的历史消息保持逐字节稳定。
 *
 * 为什么**不落盘**：id 只在服务端存活有限时间，进程重启后很可能已经失效。落盘复用的收益是
 * 「省一次上传」，代价却是把「id 过期」变成常态错误路径。这里保守地只在进程内复用：
 * 一次会话的连续多轮（缓存真正值钱的那一段）全都在同一个进程里，收益已经吃到了。
 *
 * 失效怎么处理（这是「乐观复用 + 显式失败回退」，不是静默吞掉）：
 *  1. 命中缓存 → 直接复用，日志记 `复用` + 已复用次数；
 *  2. 服务端报「附件/文件不存在 / 已失效 / invalid file」→ [invalidate] 清掉该映射，
 *     **重新上传一次**并把 id 持久化回会话消息（下一轮仍是同一个新 id，缓存继续有效）；
 *  3. 重新上传后仍失败 → 把服务端原文交给用户，不再重试（失败路径可见、有日志）。
 *
 * 命中的判定键是 **路径 + 大小 + 修改时间**，不是路径：同一路径的文件被替换成新内容时
 * 必须重新上传，否则模型读到的是上一个版本 —— 那比缓存没命中严重得多。
 */
object FileIdCache {

    /** 复用条目。 */
    class Entry(
        val fileId: String,
        val size: Long,
        val lastModified: Long,
        /** 上传完成时刻（[System.currentTimeMillis]）。 */
        val createdAt: Long,
        /** 已被复用的次数（观测用：>0 说明这条缓存真的在起作用）。 */
        @Volatile var reuseCount: Int = 0,
    ) {
        fun matches(file: File): Boolean = file.length() == size && file.lastModified() == lastModified
    }

    /**
     * 进程内可选 TTL。默认**不限时**，按进程生命周期存活。
     *
     * 为什么不设一个固定保守值：id 的真实寿命由服务端决定，客户端猜一个数字只会带来
     * 「猜短了白传一遍、猜长了撞过期」两种坏结果。真正的失效信号是服务端的报错，
     * 那时走一次重新上传即可（代价等同改造前，收益在稳定的那些轮次里已经拿到了）。
     */
    val ttlMs: Long = Long.MAX_VALUE

    private val byPath = ConcurrentHashMap<String, Entry>()

    /** 取可用的缓存条目；TTL 过期或文件已变（大小/修改时间）都视为未命中。 */
    fun get(path: String, file: File, now: Long = System.currentTimeMillis()): Entry? {
        val e = byPath[path] ?: return null
        if (e.matches(file) && now - e.createdAt <= ttlMs) return e
        // 文件变了 / 太旧：旧 id 指向的不是这份内容，直接丢掉
        byPath.remove(path, e)
        return null
    }

    fun put(path: String, file: File, fileId: String, now: Long = System.currentTimeMillis()): Entry {
        val e = Entry(fileId, file.length(), file.lastModified(), now)
        byPath[path] = e
        return e
    }

    /** 记一次成功复用（日志用）。 */
    fun noteReuse(entry: Entry) {
        entry.reuseCount++
    }

    /** 显式失效：服务端说这个 id 不可用了。返回是否真的删掉了一条映射。 */
    fun invalidate(path: String): Boolean = byPath.remove(path) != null

    /** 按 file_id 反查并失效（服务端错误里通常只带 id，不带我们的路径）。 */
    fun invalidateByFileId(fileId: String): Boolean {
        val hit = byPath.entries.firstOrNull { it.value.fileId == fileId } ?: return false
        byPath.remove(hit.key, hit.value)
        return true
    }

    /** 当前缓存条目数（测试 / 诊断）。 */
    fun size(): Int = byPath.size

    /** 清空（测试 / 切换后端时）。 */
    fun clear() = byPath.clear()

    /**
     * 服务端错误是否在说「这个 file_id 不在服务端了」。
     *
     * 名单来自各家真实文案：OpenAI `Invalid 'file_id'` / `No such file object`、
     * DeepSeek `invalid file_id`、通用网关 `file not found` / `file has expired` /
     * `file was deleted` / `unknown file`。判断刻意宽松：**误判的代价只是一次重新上传**，
     * 而漏判的代价是用户拿着一个无法解释的 400 卡死。
     */
    fun isStaleFileIdError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val m = message.lowercase()
        // 中英两套文案："file" 只覆盖英文，中文文案里没有这个词（"附件不存在"）。
        val mentionsFile = m.contains("file") || m.contains("附件") || m.contains("文件")
        if (!mentionsFile) return false
        return listOf(
            "invalid file_id", "invalid 'file_id'", "invalid \"file_id\"",
            "no such file", "file not found", "file_not_found", "file does not exist",
            "file has expired", "file expired", "file was deleted", "file deleted",
            "unknown file", "file_id is invalid", "invalid file id",
            "file is not accessible", "file unavailable",
            // 模糊形态：没写「不存在」，但明确指向某个文件对象不合法 / 不可用。
            // 误判代价只是「重传一次 + 重试一次」，漏判代价是用户卡在一个无法解释的 400 上。
            "unsupported file", "invalid file", "file is invalid",
        ).any { m.contains(it) } ||
            // 「附件不存在」类中文文案
            listOf("文件不存在", "附件不存在", "文件已失效", "文件已过期", "文件已被删除").any { m.contains(it) }
    }
}
