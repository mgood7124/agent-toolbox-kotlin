package com.mcp.data.persistence

import com.mcp.core.chat.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话日志「空写守卫 + .bak 恢复」的行为约定。
 *
 * 背景（真实事故 2026-12-16，会话 oa-94aa2c12）：oa_msg 被写成「只有 session header 行、
 * 0 条事件」——合法 JSON、非 torn tail，读路径一路放行，80 多条历史（含 70 个 run_code 卡片）
 * 瞬间归零；盘上没有任何副本，只能从请求流水重建。
 * 这组测试锁住三条底线：
 *  1. 已有消息的日志，不允许被空列表整体覆写（真删会话走 delete 删文件）；
 *  2. 主日志只剩 header 时，读路径自动回退 .bak 并自愈；
 *  3. 文件后端覆写前会把「上一份好日志」留成 .bak（坏文件/空文件不留备份）。
 */
class PersistenceCoordinatorBackupTest {

    private class FakeBackend : PersistenceBackend {
        val files = HashMap<String, String>()
        val backups = HashMap<String, String>()
        override fun readRaw(sid: String): String? = files[sid]
        override fun write(sid: String, text: String) {
            // 与 JsonlPersistenceBackend 同款：只把「有事件的好日志」备份下来
            files[sid]?.let { old ->
                if (SessionEventLog.scan(old).events.isNotEmpty()) backups[sid] = old
            }
            files[sid] = text
        }
        override fun appendLine(sid: String, line: String) { files[sid] = (files[sid] ?: "") + line + "\n" }
        override fun delete(sid: String) { files.remove(sid) }
        override fun lastModified(sid: String): Double = if (files.containsKey(sid)) 1.0 else 0.0
        override fun length(sid: String): Long = (files[sid]?.length ?: 0).toLong()
        override fun readBackup(sid: String): String? = backups[sid]
    }

    private fun msgs(vararg texts: String): List<ChatMessage> =
        texts.mapIndexed { i, t -> ChatMessage(isUser = true, content = t, id = "$i", parentId = "") }

    @Test
    fun `已有消息的日志拒绝被空列表覆盖`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa")
        coord.rebuild("s1", msgs("a", "b"))
        val before = backend.files["s1"]

        coord.rebuild("s1", emptyList())

        assertEquals("空写必须被拒绝，日志保持原样", before, backend.files["s1"])
        assertEquals("历史仍可读出 2 条", 2, coord.load("s1").size)
    }

    @Test
    fun `全新会话的空重建不受守卫影响`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa")
        coord.rebuild("s-new", emptyList())
        // 允许写 header（无事件）——新会话本就没有历史
        assertNotNull(backend.files["s-new"])
        assertTrue(SessionEventLog.scan(backend.files["s-new"]!!).events.isEmpty())
    }

    @Test
    fun `主日志只剩 header 时自动从备份恢复`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa")
        coord.rebuild("s1", msgs("a", "b", "c"))
        // 第二次写：让后端把上一份好日志留成 .bak（真实会话里每次 append/rebuild 都在发生）
        coord.rebuild("s1", msgs("a", "b", "c"))
        // 模拟事故现场：主文件被写成只剩 header（备份还在）
        backend.files["s1"] = SessionEventLog.headerLine(
            SessionLogHeader(id = "s1", createdAt = 1L, tag = "oa")
        ) + "\n"
        // 新建一个 coordinator 模拟冷启动（清掉内存缓存）
        val fresh = PersistenceCoordinator(backend, "oa")
        val loaded = fresh.load("s1")
        assertEquals("应从 .bak 恢复 3 条", 3, loaded.size)
        assertEquals("a", loaded[0].content)
        assertEquals("自愈后主文件不再只有 header", 3, SessionEventLog.scan(backend.files["s1"]!!).events.size)
    }

    @Test
    fun `不在缓存里的主日志空文件也走恢复`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa")
        coord.rebuild("s1", msgs("x"))
        coord.rebuild("s1", msgs("x"))   // 第二次写 → 留 .bak
        // 主文件被清成空
        backend.files["s1"] = ""
        val fresh = PersistenceCoordinator(backend, "oa")
        assertEquals("空文件应从 .bak 恢复", 1, fresh.load("s1").size)
    }

    @Test
    fun `有事件的主日志不会被旧备份覆盖`() {
        val backend = FakeBackend()
        val coord = PersistenceCoordinator(backend, "oa")
        coord.rebuild("s1", msgs("a", "b"))
        coord.rebuild("s1", msgs("a"))   // 用户主动删了一条 → 主文件 1 条，备份 2 条
        val fresh = PersistenceCoordinator(backend, "oa")
        val loaded = fresh.load("s1")
        assertEquals("主日志有事件就用它，不退备份", 1, loaded.size)
    }

    @Test
    fun `文件后端覆写前会把上一份好日志留成 bak`() {
        val filesDir = java.io.File(System.getProperty("java.io.tmpdir"),
            "mcp-msg-bak-" + System.nanoTime()).also { it.mkdirs() }
        try {
            val backend = JsonlPersistenceBackend(filesDir, "oa")
            val coord = PersistenceCoordinator(backend, "oa")
            coord.rebuild("s1", msgs("a", "b"))
            coord.rebuild("s1", msgs("a", "b"))   // 第二次整份覆写 → 先把好日志留 .bak

            val bak = backend.readBackup("s1")
            assertNotNull("覆写前应留 .bak", bak)
            assertEquals("备份应是上一份好日志（2 条）", 2, SessionEventLog.scan(bak!!).events.size)

            // 模拟事故：主文件只剩 header，重建后的 coordinator 读盘应自动回退 .bak
            val msgFile = java.io.File(filesDir, "Chat/oa/s1/oa_msg_s1.json")
            msgFile.writeText(SessionEventLog.headerLine(
                SessionLogHeader(id = "s1", createdAt = 1L, tag = "oa")) + "\n")
            val fresh = PersistenceCoordinator(JsonlPersistenceBackend(filesDir, "oa"), "oa")
            assertEquals("应从 .bak 恢复 2 条", 2, fresh.load("s1").size)
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
