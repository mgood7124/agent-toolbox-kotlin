package com.mcp.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestBranchReplayTest {
    private fun message(id: String, parent: String, user: Boolean = false) =
        ChatMessage(isUser = user, content = id, id = id, parentId = parent)

    private val history = listOf(
        message("q", "", true), message("old", "q"), message("follow", "old", true),
        message("answer", "follow"), message("other", "q"), message("otherQuestion", "other", true),
    )

    @Test fun `stale leaf follows its own branch only`() {
        val selected = LocalMessageTree.pathToLeaf(history, "old")
        val extended = LocalMessageTree.extendUniqueTail(history, selected)
        assertEquals(listOf("q", "old", "follow", "answer"), extended.map { it.id })
        val write = LocalMessageTree.appendTagged(history, ChatMessage(true, "next"), false, extended.last().id) { "new" }
        assertEquals(extended + write.stored, LocalMessageTree.pathToLeaf(write.history, "new"))
        assertEquals(listOf("q", "other", "otherQuestion"), LocalMessageTree.pathToLeaf(write.history, "otherQuestion").map { it.id })
    }

    @Test fun `stop at a fork and avoid cyclic duplicates`() {
        assertEquals(history.take(1), LocalMessageTree.extendUniqueTail(history, history.take(1)))
        val cyclic = listOf(message("a", "b"), message("b", "a"))
        assertEquals(cyclic, LocalMessageTree.extendUniqueTail(cyclic, cyclic.take(1)))
    }

    @Test fun `regeneration ends before the old answer even if it is the only child`() {
        assertEquals(history.take(3), LocalMessageTree.pathThroughAnchor(history, "follow"))
        assertTrue(LocalMessageTree.pathThroughAnchor(history, "").isEmpty())
    }

    @Test fun `edit excludes original message and later replies`() {
        val edited = LocalMessageTree.appendTagged(history, ChatMessage(true, "replacement"), false, "old") { "edit" }
        assertEquals(history.take(2) + edited.stored, LocalMessageTree.pathThroughAnchor(edited.history, "edit"))
        assertEquals(history.take(4), LocalMessageTree.pathThroughAnchor(edited.history, "answer"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `missing anchor cannot silently choose a sibling`() {
        LocalMessageTree.pathThroughAnchor(history, "missing")
    }
}
