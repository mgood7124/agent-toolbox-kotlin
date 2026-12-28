package com.mcp.data.persistence
    
    import com.mcp.core.chat.ToolCallData
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNull
    import org.junit.Test
    
    /** SessionEventLog.messagesOf / foldLegacyPtcEvents：PTC 子调用既不进模型历史，也不该在落盘后丢失。 */
    class SessionEventLogTest {
    
        @Test
        fun `messagesOf 过滤掉 ptc 审计事件`() {
            val events = listOf(
                SessionLogEvent(type = "message", seq = 0, content = "hi"),
                SessionLogEvent(type = "ptc/call", seq = 1, content = "{}", id = "c1"),
                SessionLogEvent(type = "ptc/result", seq = 2, content = "ok", id = "c1"),
                SessionLogEvent(type = "message", seq = 3, content = "bye")
            )
            val history = SessionEventLog.messagesOf(events)
            assertEquals(2, history.size)
            assertEquals("hi", history[0].content)
            assertEquals("bye", history[1].content)
        }
    
        @Test
        fun `v1 的 ptc 事件按 runCode id 折叠进所属消息`() {
            // 真实落盘形态：助手消息 id 是本地序号，审计事件的 parentId 是 runCode:<runId>:<描述>
            val events = listOf(
                SessionLogEvent(type = "message", seq = 0, isUser = true, content = "hi", id = "1"),
                SessionLogEvent(type = "message", seq = 1, content = "", id = "2"),
                SessionLogEvent(
                    type = "message", seq = 2, content = "", id = "3",
                    toolCall = ToolCallData(id = "runCode:abc", name = "run_code", arguments = "{}", result = "ok")
                ),
                SessionLogEvent(
                    type = "ptc/call", seq = 3, content = "{\"command\":\"ls\"}", id = "runCode:.js.1",
                    parentId = "runCode:abc:列出目录",
                    toolCall = ToolCallData(id = "runCode:.js.1", name = "run_bash", arguments = "{\"command\":\"ls\"}", result = "")
                ),
                SessionLogEvent(
                    type = "ptc/result", seq = 4, content = "total 0", id = "runCode:.js.1",
                    parentId = "runCode:abc:列出目录",
                    toolCall = ToolCallData(id = "runCode:.js.1", name = "run_bash", arguments = "", result = "total 0")
                )
            )
            val folded = SessionEventLog.foldLegacyPtcEvents(events)
            // 折叠后只剩 message 事件，模型历史不受影响
            assertEquals(3, folded.size)
            assertEquals(3, SessionEventLog.messagesOf(folded).size)
            val card = folded.first { it.id == "3" }
            assertEquals(1, card.ptcCalls.size)
            assertEquals("run_bash", card.ptcCalls[0].name)
            assertEquals("total 0", card.ptcCalls[0].result)
            assertNull(card.ptcCalls[0].error)
        }
    
        @Test
        fun `挂不上任何消息的 v1 审计事件退回最近一条消息`() {
            val events = listOf(
                SessionLogEvent(type = "message", seq = 0, content = "a", id = "1"),
                SessionLogEvent(type = "ptc/call", seq = 1, content = "{}", id = "x", parentId = "???"),
                SessionLogEvent(type = "ptc/result", seq = 2, content = "done", id = "x")
            )
            val folded = SessionEventLog.foldLegacyPtcEvents(events)
            assertEquals(1, folded.size)
            assertEquals(1, folded[0].ptcCalls.size)
            assertEquals("done", folded[0].ptcCalls[0].result)
        }
    
        @Test
        fun `没有 ptc 事件时 fold 原样过滤`() {
            val events = listOf(SessionLogEvent(type = "message", seq = 0, content = "a", id = "1"))
            val folded = SessionEventLog.foldLegacyPtcEvents(events)
            assertEquals(1, folded.size)
            assertEquals(0, folded[0].ptcCalls.size)
        }
    }
    