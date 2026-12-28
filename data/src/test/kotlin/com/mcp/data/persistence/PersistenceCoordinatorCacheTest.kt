package com.mcp.data.persistence

import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B8 测试桩：同一会话重复 load 命中缓存；写后失效并重新读取。 */
class PersistenceCoordinatorCacheTest {

    private class FakeBackend : PersistenceBackend {
        val files = HashMap<String, String>()
        var readCount = 0
        override fun readRaw(sid: String): String? { readCount++; return files[sid] }
        override fun write(sid: String, text: String) { files[sid] = text }
        override fun appendLine(sid: String, line: String) { files[sid] = (files[sid] ?: "") + line + "\n" }
        override fun delete(sid: String) { files.remove(sid) }
        override fun lastModified(sid: String): Double = if (files.containsKey(sid)) 1.0 else 0.0
        override fun length(sid: String): Long = (files[sid]?.length ?: 0).toLong()
    }

    private fun history() = (1..6).map { i ->
        ChatMessage(i % 2 == 1, "m$i", id = "$i", parentId = if (i == 1) "" else "${i - 1}")
    }

    @Test fun `checkpoint stays at the original retained message after append and rewrite`() {
        val backend = FakeBackend()
        val writer = PersistenceCoordinator(backend, "oa")
        val history = history()
        writer.rebuild("s", history.take(4))
        writer.appendCompactionCheckpoint("s", "summary", 2, 2, history[2])
        history.drop(4).forEach { writer.append("s", it) }
        repeat(2) {
            val fresh = PersistenceCoordinator(backend, "oa")
            val loaded = fresh.load("s")
            assertEquals(history, loaded)
            val restored = checkNotNull(fresh.checkpointForBranch("s", loaded))
            assertEquals("summary" to 2, restored)
            assertEquals(listOf("3", "4", "5", "6"), loaded.drop(restored.second).map { it.id })
            if (it == 0) fresh.rebuild("s", loaded)
        }
    }

    @Test fun `legacy missing and mismatched anchors keep full history`() {
        val coord = PersistenceCoordinator(FakeBackend(), "oa")
        val h = history()
        coord.rebuild("s", h)
        coord.appendCompactionCheckpoint("s", "legacy", 2, 2)
        assertNull(coord.checkpointForBranch("s", h))
        coord.appendCompactionCheckpoint("s", "new", 2, 2, h[2])
        assertNull(coord.checkpointForBranch("s", h.take(2) + h[2].copy(id = "sibling")))
        assertNull(coord.checkpointForBranch("s", h.take(2) + h[2].copy(parentId = "1")))
        assertNull(coord.checkpointForBranch("s", h + h[2]))
        assertEquals(h, coord.load("s"))
    }

    @Test fun `checkpoint cannot split a parallel tool batch`() {
        val coord = PersistenceCoordinator(FakeBackend(), "oa")
        val h = history().toMutableList()
        for (i in 2..3) h[i] = h[i].copy(isUser = false, toolCall = ToolCallData(
            id = "call$i", batchId = "batch", callIndex = 3 - i,
        ))
        coord.rebuild("s", h)
        coord.appendCompactionCheckpoint("s", "ok", 2, 5, h[2])
        assertEquals("ok" to 2, coord.checkpointForBranch("s", coord.load("s")))
        coord.appendCompactionCheckpoint("s", "bad", 3, 4, h[3])
        assertNull(coord.checkpointForBranch("s", h))
    }

    @Test
    fun `重复 load 命中缓存且写后失效`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa")
        coord.append("s1", ChatMessage(isUser = true, content = "hi"))
        val first = coord.load("s1")
        assertEquals(1, first.size)
        val readsAfterFirst = backend.readCount
        val second = coord.load("s1")
        assertEquals("缓存命中应返回同一内容", first, second)
        assertEquals("缓存命中不应再读盘", readsAfterFirst, backend.readCount)
        coord.append("s1", ChatMessage(isUser = false, content = "yo"))
        val third = coord.load("s1")
        assertEquals("写后应重新读取", 2, third.size)
        assertTrue("写后读缓存必须失效", backend.readCount > readsAfterFirst)
    }

    @Test
    fun `缓存总字符超预算时释放最久未用的会话缓存`() {
        val backend = FakeBackend()
        // 预算 300 字符：两个各 200 字符的会话同时缓存就超了
        val coord = PersistenceCoordinator(backend, "oa", maxStates = 16, maxCacheChars = 300L)
        coord.append("s1", ChatMessage(isUser = true, content = "a".repeat(200)))
        coord.append("s2", ChatMessage(isUser = true, content = "b".repeat(200)))

        assertEquals(1, coord.load("s1").size)
        val readsWarm = backend.readCount
        assertEquals("预算内应命中缓存", 1, coord.load("s1").size)
        assertEquals(readsWarm, backend.readCount)

        assertEquals(1, coord.load("s2").size)   // 总缓存 400 > 300，最久未用的 s1 被释放
        val readsAfterS2 = backend.readCount
        assertEquals(1, coord.load("s1").size)
        assertTrue("超预算后最久未用的会话缓存应被释放（要重新读盘）", backend.readCount > readsAfterS2)
    }

    @Test
    fun `会话状态数上限仍然生效`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa", maxStates = 1, maxCacheChars = 1024L * 1024)
        coord.append("s1", ChatMessage(isUser = true, content = "x"))
        coord.append("s2", ChatMessage(isUser = true, content = "y"))

        coord.load("s1")
        coord.load("s2")   // 状态数超限，s1 的条目整体被剔除
        val reads = backend.readCount
        coord.load("s1")
        assertTrue("被剔除的会话状态需要重新读盘", backend.readCount > reads)
    }
}
