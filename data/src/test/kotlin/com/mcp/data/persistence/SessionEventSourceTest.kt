package com.mcp.data.persistence

import com.mcp.core.chat.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话日志的 source 列。
 *
 * 现场：`ChatMessage.source` 是领域字段（区分「人打的」与「机器写的」），
 * 但事件日志里没有这一列 —— `of()` 不写、`toMessage()` 不读，
 * 于是这个信息一落盘就丢。压缩摘要因此被当成用户发言画成气泡。
 */
class SessionEventSourceTest {

    @Test
    fun `source 落盘后能读回`() {
        val m = ChatMessage(isUser = true, content = "hi", source = "compaction")
        val ev = SessionLogEvent.of(seq = 3, m = m)
        assertEquals("事件必须带 source", "compaction", ev.source)
        assertEquals("读回不能丢", "compaction", ev.toMessage().source)
    }

    @Test
    fun `老日志没有 source 时读成空串`() {
        // 老数据（磁盘上没有 source 键）解码后就是默认值空串，
        // 语义是「没记过」——不能猜成已知来源，否则老日志会被误判。
        val ev = SessionLogEvent(type = "message", seq = 0, isUser = true, content = "旧消息")
        assertEquals("", ev.source)
        assertEquals("", ev.toMessage().source)
    }

    @Test
    fun `序列化往返不丢 source`() {
        val ev = SessionLogEvent(type = "message", seq = 1, isUser = true, content = "x", source = "agent_notice")
        val line = SessionEventLog.eventLine(ev)
        assertTrue("落盘行要写出 source", line.contains("\"source\":\"agent_notice\""))
        val back = SessionEventLog.decodeEventLine(line)
        assertEquals("agent_notice", back?.source)
    }
}
