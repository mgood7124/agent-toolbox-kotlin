package com.mcp.core.session

/**
 * 会话日志的物理存储接缝。
 *
 * **刻意与 `com.mcp.data.persistence.PersistenceBackend` 方法名逐一对齐**，
 * 于是 `:data` 那个已有的接口无需任何改动就能直接实现它——
 * 这也是当初把它的方法名起成 readRaw/write/appendLine/delete 的原因。
 *
 * `:core` 只声明这一层，不认识文件、不认识 Android：持久化是插件的事（AGENTS.md §1.3）。
 */
interface SessionPersistencePort {
    /** 读某会话日志的原始文本；不存在返回 null。 */
    fun readRaw(sessionId: String): String?

    /** 原子覆写整个日志文件（重建 / 半行修复用）。 */
    fun write(sessionId: String, text: String)

    /** 追加一行；调用方负责行内容与换行结尾。 */
    fun appendLine(sessionId: String, line: String)

    /** 删除某会话的日志文件。 */
    fun delete(sessionId: String)

    /** 最后修改时间（Unix 秒）；不存在返回 0。 */
    fun lastModified(sessionId: String): Double

    /** 字节长度；不存在返回 0。用于读缓存的新鲜度判定。 */
    fun length(sessionId: String): Long
}

/**
 * 会话查询接缝。
 *
 * [observeSession] 的语义是「**活会话优先**」：有活的就读活的，
 * 没有才从持久化冷读。这一条是子 Agent 冷恢复能成立的前提——
 * 恢复出来的子 Agent 必须能看到自己启动后新写入的事件，否则消息会凭空消失。
 */
interface SessionQueryPort {
    /**
     * 读一个会话；不存在返回 null。
     *
     * 实现方必须保证：返回的 [SessionObservation] 是**一致切面**，
     * 且已经过 [readColdSessionLog] 的配平。
     */
    fun observeSession(sessionId: String): SessionObservation?

    /** 列出所有已知会话 id。 */
    fun listSessionIds(): List<String>
}
