package com.mcp.agent.subagent

import com.mcp.core.chat.ChatMessage
import com.mcp.core.session.AssistantMessageData
import com.mcp.core.session.SessionCodec
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test

/**
 * 冷恢复转录的**成对判据**。
 *
 * 这段折叠直接决定「恢复出来的子 Agent 记不记得自己做过什么」。
 * 三条约定各自对应一条会让 OpenAI 400 或让模型重复劳动的现场：
 *
 *  1. call 与 result 都到了才折成消息 —— 半截调用会让
 *     assistant(tool_calls) 后面缺 tool 消息，上游直接 invalid_request_error；
 *  2. 折出来的消息必须按**事件顺序**排 —— 顺序错了模型会以为自己先看到结果再发调用；
 *  3. 纯文本照旧 —— 别为了工具调用把正文吞了。
 */
class TranscriptFoldTest {

    private var seq = 0L

    private fun ev(type: String, data: kotlinx.serialization.json.JsonObject): SessionEvent =
        SessionEvent(type = type, seq = seq++, time = 1000L + seq, data = data)

    private fun user(text: String) = ev(
        SessionEventTypes.USER_MESSAGE,
        SessionCodec.encode(UserMessageData(1L, ChatMessage(isUser = true, content = text))),
    )

    private fun assistant(text: String) = ev(
        SessionEventTypes.ASSISTANT_MESSAGE,
        SessionCodec.encode(AssistantMessageData(1, 1, ChatMessage(isUser = false, content = text))),
    )

    private fun call(id: String, name: String, args: String) = ev(
        SessionEventTypes.TOOL_CALL,
        SessionCodec.encode(ToolCallDataOf(callId = id, name = name, arguments = args)),
    )

    private fun result(id: String, value: String) = ev(
        SessionEventTypes.TOOL_RESULT,
        SessionCodec.encode(ToolResultDataOf(callId = id, result = value)),
    )

    @Test
    fun `成对的工具调用被折成一条带 result 的消息`() {
        val out = foldTranscript(
            listOf(
                user("读一下文件"),
                call("c1", "read_file", "{\"path\":\"/a\"}"),
                result("c1", "内容 ABC"),
                assistant("读完了"),
            ),
        )
        assertEquals(3, out.size)
        assertTrue(out[0].isUser)
        // 中间那条：assistant 侧 + 挂着工具调用，且**必须带 result**
        val tool = out[1]
        assertTrue(!tool.isUser)
        assertNotNull("工具调用必须折进转录，否则恢复后模型会重复劳动", tool.toolCall)
        assertEquals("c1", tool.toolCall!!.id)
        assertEquals("read_file", tool.toolCall!!.name)
        assertEquals("内容 ABC", tool.toolCall!!.result)
        assertEquals("读完了", out[2].content)
    }

    @Test
    fun `只有 call 没有 result 的半截调用被丢弃`() {
        // 进程被杀在工具执行中间 —— 崩溃恢复路径上最常见的形态。
        val out = foldTranscript(
            listOf(
                user("跑个命令"),
                call("c1", "run_bash", "{}"),
            ),
        )
        assertEquals("半截调用必须丢弃，否则回放出来就是非法序列", 1, out.size)
        assertTrue(out[0].isUser)
    }

    @Test
    fun `result 先于 call 到达时不产生消息`() {
        // 理论上不该发生，但日志是 append-only 的，任何顺序都可能出现在磁盘上。
        val out = foldTranscript(
            listOf(
                result("c9", "孤立结果"),
                user("你好"),
            ),
        )
        assertEquals(1, out.size)
        assertTrue(out[0].isUser)
    }

    @Test
    fun `多次工具调用各自成对且保持事件顺序`() {
        val out = foldTranscript(
            listOf(
                user("三步"),
                call("c1", "read_file", "{}"),
                result("c1", "r1"),
                call("c2", "grep", "{}"),
                result("c2", "r2"),
                assistant("都做完了"),
            ),
        )
        assertEquals(4, out.size)
        assertEquals("c1", out[1].toolCall!!.id)
        assertEquals("c2", out[2].toolCall!!.id)
        assertEquals("都做完了", out[3].content)
    }

    @Test
    fun `纯文本会话不受影响`() {
        val out = foldTranscript(listOf(user("问"), assistant("答")))
        assertEquals(2, out.size)
        assertNull(out[1].toolCall)
        assertEquals("答", out[1].content)
    }

    @Test
    fun `空事件流得到空转录`() {
        assertTrue(foldTranscript(emptyList()).isEmpty())
    }

    @Test
    fun `seedMessages 的判据是空则给 null 而不是空列表`() {
        // 消费端（AgentOrchestrator）判的是 `seedMessages != null`。
        // 首次运行时历史里只有 descriptor / splice / turn-start，折出来是空列表 ——
        // 但绝不能把它当「有历史」交上去，否则请求被推进冷恢复分支、跳过父会话继承。
        val empty = foldTranscript(
            listOf(
                ev(
                    SessionEventTypes.SUBAGENT_DESCRIPTOR,
                    kotlinx.serialization.json.buildJsonObject { put("label", "x") },
                ),
            ),
        )
        assertTrue("首次运行折出来必须是空", empty.isEmpty())
        // 生产代码里写的是 `foldTranscript(history).ifEmpty { null }`，这里钉死这个转换：
        // 空列表 → null；非空 → 原样。判据一变，上面那条断言就是它的看门狗。
        assertNull(empty.ifEmpty { null })
        assertTrue(foldTranscript(listOf(user("你好"))).ifEmpty { null } != null)
    }
}
