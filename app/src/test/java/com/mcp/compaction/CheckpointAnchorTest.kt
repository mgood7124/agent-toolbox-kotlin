package com.mcp.compaction

import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import com.mcp.llm.ChatMessage as WireMessage
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CheckpointAnchorTest {
    private val head = listOf(WireMessage("system", "fixed"), WireMessage("user", "summary"), WireMessage("assistant", "ok"))

    @Test fun `anchor is the first retained entry even with duplicate text`() {
        val h = listOf(ChatMessage(true, "x", id = "1"), ChatMessage(false, "x", id = "2", parentId = "1"))
        val kept = WireMessage("assistant", "x", localId = "2")
        assertEquals(h[1], CheckpointAnchor.locate(h, head + kept, 1))
        assertNull(CheckpointAnchor.locate(h, head + kept.copy(localId = null), 1))
        assertNull(CheckpointAnchor.locate(h, head + kept, 0))
        assertNull(CheckpointAnchor.locate(h, head + kept, 9))
    }

    @Test fun `first completed card anchors reverse completion with no partial batch`() {
        fun card(id: String, parent: String, idx: Int) = ChatMessage(false, id = id, parentId = parent,
            toolCall = ToolCallData(id = id, batchId = "one", callIndex = idx))
        val h = listOf(ChatMessage(true, id = "q"), card("B", "q", 1), card("A", "B", 0))
        val calls = listOf("A", "B").map { ToolCall(it, "function", ToolCallFunction("fixture", "{}")) }
        val start = WireMessage(role = "assistant", toolCalls = calls)
        val wire = head + start + calls.map { WireMessage("tool", "result", toolCallId = it.id) }
        assertEquals(h[1], CheckpointAnchor.locate(h, wire, 3))
        assertNull(CheckpointAnchor.locate(h.dropLast(1), wire, 3))
        assertNull(CheckpointAnchor.locate(h, head + start.copy(toolCalls = calls.take(1)), 1))
        assertNull(CheckpointAnchor.locate(h, wire, 2))
    }
}
