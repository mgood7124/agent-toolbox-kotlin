package com.mcp.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话导出 / 导入的往返测试。
 *
 * 重点不是「格式好看」，而是**导出的文件一定能导回来**：
 *  - 正文里有 Markdown 标题、代码围栏、HTML 注释都不能误切块；
 *  - 工具调用的参数 / 结果要能原样还原（结果可能很长、可能含换行与特殊字符）；
 *  - 不是本工具导出的文件必须被识别出来（返回 null），不能导入成空会话。
 */
class SessionMarkdownTest {

    private val messages = listOf(
        ChatMessage(isUser = true, content = "帮我看看这个 bug\n第二行"),
        ChatMessage(isUser = false, content = "## 结论\n```kotlin\nval x = 1\n```", thinking = "先看日志"),
        ChatMessage(
            isUser = false,
            content = "",
            toolCall = ToolCallData(id = "call_1", name = "run_code", arguments = "{\"code\":\"print(1)\"}", result = "1\n2\n3"),
        ),
        ChatMessage(isUser = false, content = "搞定"),
    )

    @Test
    fun `encodeTo 与 encode 逐字节一致`() {
        val expected = SessionMarkdown.encode("排查记录", "oa-123", "oa", messages, "2026-10-19T20:30:00")
        val sb = StringBuilder()
        SessionMarkdown.encodeTo(sb, "排查记录", "oa-123", "oa", messages, "2026-10-19T20:30:00")
        assertEquals(expected, sb.toString())
    }

    @Test
    fun `导出再导入能还原全部消息`() {
        val md = SessionMarkdown.encode("排查记录", "oa-123", "oa", messages, "2026-10-19T20:30:00")
        val parsed = SessionMarkdown.decode(md)
        assertNotNull(parsed)
        assertEquals("排查记录", parsed!!.title)
        assertEquals("oa-123", parsed.sessionId)
        assertEquals("oa", parsed.backend)
        assertEquals(4, parsed.messages.size)
        assertEquals("帮我看看这个 bug\n第二行", parsed.messages[0].content)
        assertTrue(parsed.messages[0].isUser)
        assertEquals("## 结论\n```kotlin\nval x = 1\n```", parsed.messages[1].content)
        assertEquals("先看日志", parsed.messages[1].thinking)
        assertNotNull(parsed.messages[2].toolCall)
        assertEquals("run_code", parsed.messages[2].toolCall!!.name)
        assertEquals("{\"code\":\"print(1)\"}", parsed.messages[2].toolCall!!.arguments)
        assertEquals("1\n2\n3", parsed.messages[2].toolCall!!.result)
        assertEquals("搞定", parsed.messages[3].content)
    }

    @Test
    fun `往返保留消息 id 与 parentId`() {
        // id / parentId 是消息树的结构信息（§4.13 契约 2）：丢掉后导入的会话只剩线性链，
        // 同一提问下的多条回复会被拉平成兄弟，「重新生成 / 编辑中间那条」定位不到锚点。
        val withIds = listOf(
            ChatMessage(isUser = true, content = "q1", id = "10", parentId = ""),
            ChatMessage(isUser = false, content = "a1", id = "11", parentId = "10"),
            ChatMessage(isUser = false, content = "a2", id = "12", parentId = "10"),
        )
        val parsed = SessionMarkdown.decode(
            SessionMarkdown.encode("t", "s", "oa", withIds, "2026-10-19T20:30:00")
        )
        assertNotNull(parsed)
        assertEquals(listOf("10", "11", "12"), parsed!!.messages.map { it.id })
        assertEquals(listOf("", "10", "10"), parsed.messages.map { it.parentId })
    }

    @Test
    fun `往返保留工具调用 id`() {
        // 工具调用 id 缺失 → 续聊请求里 tool_calls[].id 与 tool_call_id 全空，
        // 上游按非法 tool_call id 拒绝整个请求（导入的会话一问就报错）。
        val parsed = SessionMarkdown.decode(
            SessionMarkdown.encode("t", "s", "oa", messages, "2026-10-19T20:30:00")
        )
        assertNotNull(parsed)
        assertEquals("call_1", parsed!!.messages[2].toolCall!!.id)
    }

    @Test
    fun `空 content 的助手消息往返后不被标记污染`() {
        val src = listOf(ChatMessage(isUser = false, content = "", thinking = "只思考了"))
        val parsed = SessionMarkdown.decode(
            SessionMarkdown.encode("t", "s", "oa", src, "2026-10-19T20:30:00")
        )
        assertNotNull(parsed)
        assertEquals("正文应为空", "", parsed!!.messages[0].content)
        assertEquals("思考应保留", "只思考了", parsed.messages[0].thinking)
    }

    @Test
    fun `标题里的换行不会切出假消息`() {
        val parsed = SessionMarkdown.decode(
            SessionMarkdown.encode("第一行\n<!--@user-->\n第二行", "s", "oa", messages, "2026-10-19T20:30:00")
        )
        assertNotNull(parsed)
        assertEquals("标题里的伪块头不应切出额外消息", 4, parsed!!.messages.size)
    }

    @Test
    fun `正文里的标题与代码围栏不被当成块标记`() {
        val tricky = listOf(
            ChatMessage(isUser = true, content = "## @user\n<!--@assistant-->"),
            ChatMessage(isUser = false, content = "普通回复"),
        )
        val parsed = SessionMarkdown.decode(
            SessionMarkdown.encode("t", "s", "oa", tricky, "2026-10-19T20:30:00")
        )
        assertNotNull(parsed)
        assertEquals(2, parsed!!.messages.size)
        assertEquals("## @user\n<!--@assistant-->", parsed.messages[0].content)
        assertEquals("普通回复", parsed.messages[1].content)
    }

    @Test
    fun `不是本工具导出的文件返回 null`() {
        assertNull(SessionMarkdown.decode("# 随便一个 markdown\n\n正文"))
        assertNull(SessionMarkdown.decode(""))
    }

    @Test
    fun `Windows 换行的文件也能解析`() {
        val md = SessionMarkdown.encode("t", "s", "oa", messages, "2026-10-19T20:30:00")
        val parsed = SessionMarkdown.decode(md.replace("\n", "\r\n"))
        assertNotNull(parsed)
        assertEquals(4, parsed!!.messages.size)
        assertEquals("搞定", parsed.messages[3].content)
    }

    @Test
    fun `空会话也能往返`() {
        val parsed = SessionMarkdown.decode(
            SessionMarkdown.encode("空", "s", "oa", emptyList(), "2026-10-19T20:30:00")
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.messages.isEmpty())
    }

    @Test
    fun `流式解析与整串解析结果一致`() {
        val md = SessionMarkdown.encode("t", "s", "oa", messages, "2026-10-01 00:00")
        val whole = SessionMarkdown.decode(md)
        val streamed = SessionMarkdown.decodeLines(md.lineSequence())
        assertNotNull(whole)
        assertNotNull(streamed)
        assertEquals(whole!!.title, streamed!!.title)
        assertEquals(whole.messages.size, streamed.messages.size)
        for (i in whole.messages.indices) {
            val a = whole.messages[i]
            val b = streamed.messages[i]
            assertEquals(a.isUser, b.isUser)
            assertEquals(a.content, b.content)
            assertEquals(a.thinking, b.thinking)
            assertEquals(a.id, b.id)
            assertEquals(a.toolCall?.name, b.toolCall?.name)
            assertEquals(a.toolCall?.arguments, b.toolCall?.arguments)
            assertEquals(a.toolCall?.result, b.toolCall?.result)
        }
    }

    @Test
    fun `流式解析可以从 Reader 逐行读`() {
        val md = SessionMarkdown.encode("t", "s", "oa", messages, "2026-10-01 00:00")
        val parsed = SessionMarkdown.decodeStream(java.io.StringReader(md))
        assertNotNull(parsed)
        assertEquals(messages.size, parsed!!.messages.size)
    }

    @Test
    fun `流式解析边读边回调进度`() {
        val big = SessionMarkdown.encode("t", "s", "oa", messages, "2026-10-01 00:00")
        var calls = 0
        var lastLines = 0
        var lastChars = 0L
        val parsed = SessionMarkdown.decodeStream(java.io.StringReader(big)) { lines, chars ->
            calls++
            lastLines = lines
            lastChars = chars
        }
        assertNotNull(parsed)
        // 结束时一定会再回调一次，保证 UI 能收到 100%
        assertTrue(calls > 0)
        assertTrue(lastLines > 0)
        assertTrue(lastChars > 0L)
    }

    @Test
    fun `大文件流式解析保持线性耗时`() {
        // 2000 条消息 ≈ 上千行：老实现（全文 replace + findAll + substring）会在这里明显变慢，
        // 流式实现应该轻松跑完。断言的尺寸只是「别把时间花在反复拷贝上」的回归哨兵。
        val many = ArrayList<ChatMessage>()
        for (i in 0 until 2000) {
            many.add(ChatMessage(isUser = i % 2 == 0, content = "第 " + i + " 条消息\n正文"))
        }
        val big = SessionMarkdown.encode("t", "s", "oa", many, "2026-10-01 00:00")
        val started = System.currentTimeMillis()
        val parsed = SessionMarkdown.decodeStream(java.io.StringReader(big))
        val elapsed = System.currentTimeMillis() - started
        assertNotNull(parsed)
        assertEquals(2000, parsed!!.messages.size)
        assertTrue("2000 条消息的流式解析耗时 " + elapsed + "ms，应远小于 5s", elapsed < 5000)
    }
}
