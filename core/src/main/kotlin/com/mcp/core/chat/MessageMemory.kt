package com.mcp.core.chat

/**
 * 消息对象的常驻内存估算（单位：字节）。
 *
 * 用途只有一个：给「会话态缓存」一个按**字节**而不是按**条数**的上限。
 * 旧口径只有 MAX_SESSION_STATES=16 —— 16 个长会话各自持有几十 MB 的 history +
 * openAIMessages，条数没超、堆已经爆了。估算不追求精确，只求稳定、单调、可比：
 * 字符串按 UTF-16 每字符 2 字节计（忽略 JDK 压缩字符串带来的 1 字节优化，宁高勿低），
 * 每个对象加固定开销。
 *
 * 不把 `String` 做去重统计：消息之间共享同一个 String 引用时会被重复计入 ——
 * 这是刻意选择。缓存预算宁可早淘汰一个闲置会话（下次读盘重建），也不能低估后 OOM。
 */
object MessageMemory {

    /** 单个 ChatMessage / ToolCallData 的对象与字段开销（保守取值）。 */
    private const val MESSAGE_OVERHEAD = 160L
    private const val TOOL_CALL_OVERHEAD = 128L

    fun stringBytes(s: String?): Long = if (s.isNullOrEmpty()) 0L else s.length.toLong() * 2L

    fun estimate(msg: ChatMessage): Long {
        var n = MESSAGE_OVERHEAD
        n += stringBytes(msg.content)
        n += stringBytes(msg.thinking)
        n += stringBytes(msg.id)
        n += stringBytes(msg.parentId)
        n += stringBytes(msg.source)
        msg.toolCall?.let { tc ->
            n += TOOL_CALL_OVERHEAD
            n += stringBytes(tc.id)
            n += stringBytes(tc.name)
            n += stringBytes(tc.arguments)
            n += stringBytes(tc.result)
            n += stringBytes(tc.batchId)
        }
        return n
    }

    fun estimateAll(messages: List<ChatMessage>): Long {
        var n = 0L
        for (m in messages) n += estimate(m)
        return n
    }
}
