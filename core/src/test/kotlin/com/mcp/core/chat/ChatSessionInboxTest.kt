package com.mcp.core.chat

import com.mcp.serialization.McpJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 排队 / 插话队列（对齐 dsh inbox）的落盘与语义。
 *
 * 两级队列的区别：
 *  - inboxNextTurn（排队）：等**整轮结束**后作为新一轮发出，每条独占一轮。
 *  - inboxNextStep（插话）：工具结果回传模型**之前**拼进同一批请求，模型立刻看到。
 *
 * 两者都落盘到 ChatSession，进程重启后仍在（dsh 的 durable inbox 语义）。
 */
class ChatSessionInboxTest {

    @Test
    fun `待发消息按蛇形字段落盘`() {
        val msg = PendingMessage(
            id = "m1",
            text = "你好",
            imageUrls = listOf("data:image/png;base64,xx"),
            refFileIds = listOf("f1"),
            createdAt = 1_700_000_000_000L,
        )
        val json = McpJson.encodeToString(msg)
        assertTrue(json.contains("image_urls"))
        assertTrue(json.contains("ref_file_ids"))
        assertTrue(json.contains("created_at"))
        assertEquals(msg, McpJson.decodeFromString<PendingMessage>(json))
    }

    @Test
    fun `旧会话没有 inbox 字段时默认空队列`() {
        val legacy = "{\"id\":\"oa-old\",\"title\":\"旧会话\"}"
        val s = McpJson.decodeFromString<ChatSession>(legacy)
        assertTrue(s.inboxNextTurn.isEmpty())
        assertTrue(s.inboxNextStep.isEmpty())
    }

    @Test
    fun `旧队列 JSON 缺 source 时默认 USER`() {
        // 阶段 B 之前的队列项没有 source 字段。反序列化必须回落到 USER，
        // 否则老用户升级后队列里的消息会变成「无来源」而在界面上消失（或不被 claim 消费）。
        val legacy = "{\"id\":\"m1\",\"text\":\"旧消息\"}"
        val msg = McpJson.decodeFromString<PendingMessage>(legacy)
        assertEquals(PendingMessageSource.USER, msg.source)
        assertEquals("", msg.sourceSummary)
        assertEquals("", msg.sourceOriginId)
    }

    @Test
    fun `通知来源随队列落盘`() {
        val notice = PendingMessage(
            id = "n1",
            text = "任务回报 xxx 已完成",
            source = PendingMessageSource.TASK_NOTICE,
            sourceSummary = "assembleDebug",
            sourceOriginId = "task_abc",
        )
        val restored = McpJson.decodeFromString<PendingMessage>(McpJson.encodeToString(notice))
        assertEquals(PendingMessageSource.TASK_NOTICE, restored.source)
        assertEquals("assembleDebug", restored.sourceSummary)
        assertEquals("task_abc", restored.sourceOriginId)
    }

    @Test
    fun `两级队列各自独立落盘`() {
        val s = ChatSession(
            id = "oa-1",
            inboxNextTurn = listOf(PendingMessage("q1", "排队1"), PendingMessage("q2", "排队2")),
            inboxNextStep = listOf(PendingMessage("s1", "插话1")),
        )
        val restored = McpJson.decodeFromString<ChatSession>(McpJson.encodeToString(s))
        assertEquals(2, restored.inboxNextTurn.size)
        assertEquals(1, restored.inboxNextStep.size)
        assertEquals("排队1", restored.inboxNextTurn[0].text)
        assertEquals("插话1", restored.inboxNextStep[0].text)
    }
}
