package com.mcp

import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import com.mcp.llm.ChatMessage as WireMessage
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolBatchReplayTest {
    private fun card(id: String, index: Int, batch: String = "turn") = ChatMessage(
        isUser = false,
        toolCall = ToolCallData(id, "read", "{}", "result-$id", batch, index),
    )

    @Test fun `reverse completion order survives disk round trip`() {
        val persisted = listOf(card("B", 1), card("A", 0)).map {
            val json = Json.encodeToString(ChatMessage.serializer(), it)
            Json.decodeFromString(ChatMessage.serializer(), json)
        }
        val records = ToolBatchReplay.batches(persisted).single().map { it.toolCall!! }
        assertEquals(listOf("A", "B"), ToolBatchReplay.calls(records) { it }.map { it.id })
        assertEquals(listOf("result-A", "result-B"), records.map { it.result })
    }

    @Test fun `old logs and separate turns never merge`() {
        val old = Json.decodeFromString(ChatMessage.serializer(), """{"isUser":false,"toolCall":{"id":"old"}}""")
        val history = listOf(old, old, card("A", 0), card("B", 0, "next"), ChatMessage(true), card("C", 1, "next"))
        assertEquals(history, ToolBatchReplay.batches(history).map { it.single() }.toList())
    }

    @Test fun `incomplete or ambiguous batch keeps every original card`() {
        for (history in listOf(listOf(card("A", 1), card("B", 2)), listOf(card("A", 0), card("A", 1)),
            listOf(card("A", 0), card("B", 0)))) {
            assertEquals(history, ToolBatchReplay.batches(history).map { it.single() }.toList())
        }
    }

    @Test fun `only compare reasoning when the transport sends it`() {
        val head = WireMessage(role = "system", content = "fixed")
        val memory = head.copy(content = "index")
        val answer = WireMessage(role = "assistant", content = "answer")
        val old = listOf(head, memory, answer.copy(reasoning = "fixture"))
        val rebuilt = listOf(head, answer)
        assertTrue(VolatileSlotReinsert.plan(old, rebuilt, compareReasoning = true).isEmpty())
        assertEquals(listOf(1 to memory), VolatileSlotReinsert.plan(old, rebuilt, compareReasoning = false))
        assertTrue(VolatileSlotReinsert.plan(old, listOf(head, answer.copy(content = "edited")), false).isEmpty())
    }

    @Test fun `append preserves original slots without restoring changed branches`() {
        val head = WireMessage(role = "system", content = "root")
        val memory = head.copy(content = "memory")
        val user = WireMessage(role = "user", content = "first", localId = "u1")
        val extra = WireMessage(role = "assistant", content = "new")
        val old = listOf(head, user, memory)
        val rebuilt = mutableListOf(head, user, extra)
        VolatileSlotReinsert.apply(rebuilt, VolatileSlotReinsert.plan(old, rebuilt))
        assertEquals(old + extra, rebuilt)
        for (other in listOf(user.copy(localId = "u2"), user.copy(content = "changed"),
            user.copy(imageUrls = listOf("changed")), user.copy(documentFileIds = listOf("new")))) {
            assertTrue(VolatileSlotReinsert.plan(old, listOf(head, other, extra)).isEmpty())
        }
        assertTrue(VolatileSlotReinsert.plan(old, listOf(head, user, memory, extra)).isEmpty())
    }
}
