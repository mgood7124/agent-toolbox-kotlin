package com.mcp.data.persistence

import com.mcp.data.nioReplaceExisting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 存量日志瘦身（[SessionLogCompactor]）的行为约定。
 *
 * 重点锁两件事：一是**流式**（不把整份日志读进内存），二是**不丢数据**
 * （header 原样保留、事件条数不变、正文可按引用还原、中途异常不动原文件）。
 */
class SessionLogCompactorTest {

    private class SpillBackend : PersistenceBackend {
        val spill = LinkedHashMap<String, String>()
        override val spillRoot: File = File("/tmp/mcp-spill-test")
        override fun readRaw(sid: String): String? = null
        override fun write(sid: String, text: String) {}
        override fun appendLine(sid: String, line: String) {}
        override fun delete(sid: String) {}
        override fun lastModified(sid: String): Double = 0.0
        override fun length(sid: String): Long = 0L
        override fun writeSpill(relPath: String, text: String): Boolean {
            spill[relPath] = text
            return true
        }
        override fun readSpill(relPath: String): String? = spill[relPath]
    }

    private class PlainBackend : PersistenceBackend {
        override fun readRaw(sid: String): String? = null
        override fun write(sid: String, text: String) {}
        override fun appendLine(sid: String, line: String) {}
        override fun delete(sid: String) {}
        override fun lastModified(sid: String): Double = 0.0
        override fun length(sid: String): Long = 0L
    }

    private fun tempDir(): File =
        File(System.getProperty("java.io.tmpdir"), "mcp-compact-" + System.nanoTime())
            .also { it.mkdirs() }

    private fun sampleLog(big: String = "工具输出".repeat(20000), small: String = "小结果"): String =
        buildString {
            append(SessionEventLog.headerLine(SessionLogHeader(id = "oa-1", createdAt = 1L, tag = "oa"))).append('\n')
            append(SessionEventLog.eventLine(SessionLogEvent(type = "ptc/result", seq = 0, content = big))).append('\n')
            append(SessionEventLog.eventLine(SessionLogEvent(type = "ptc/result", seq = 1, content = small))).append('\n')
        }

    @Test
    fun `超大日志被流式压缩且事件数与原文都可还原`() {
        val dir = tempDir()
        val file = File(dir, "oa_msg_oa-1.json")
        val big = "工具输出".repeat(20000)
        file.writeText(sampleLog(big))
        val before = file.length()
        val backend = SpillBackend()

        val result = SessionLogCompactor.compact(file, "oa-1", "oa", backend, triggerBytes = 1, replace = ::nioReplaceExisting)

        assertNotNull("达到阈值必须压缩", result)
        val done = result!!
        assertTrue("压缩后必须变小：" + before + " -> " + file.length(), file.length() < before)
        assertEquals("行数（含 header）不变", 3, done.lines)

        val scan = SessionEventLog.scan(file.readText())
        assertNotNull("header 行必须保留，否则日志不再自描述", scan.meta)
        assertEquals("oa", scan.meta!!.tag)
        assertEquals("事件条数不变", 2, scan.events.size)
        assertTrue("大结果换成引用串", SessionLogShrink.isReference(scan.events[0].content))
        assertTrue("小结果保持内联", !SessionLogShrink.isReference(scan.events[1].content))
        assertEquals("原文可按引用取回", big, SessionLogShrink.resolve(scan.events[0].content, backend))
        assertTrue("临时文件必须清理干净", dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun `未达阈值的日志保持原样`() {
        val dir = tempDir()
        val file = File(dir, "oa_msg_oa-1.json")
        val text = sampleLog()
        file.writeText(text)

        val result = SessionLogCompactor.compact(file, "oa-1", "oa", SpillBackend(), replace = ::nioReplaceExisting)

        assertNull("默认阈值 8 MB，小日志不该动", result)
        assertEquals(text, file.readText())
    }

    @Test
    fun `后端不支持外置时不做无意义重写`() {
        val dir = tempDir()
        val file = File(dir, "oa_msg_oa-1.json")
        val text = sampleLog()
        file.writeText(text)

        val result = SessionLogCompactor.compact(file, "oa-1", "oa", PlainBackend(), triggerBytes = 1, replace = ::nioReplaceExisting)

        assertNull(result)
        assertEquals("原文件一个字节都不该变", text, file.readText())
    }

    @Test
    fun `compactAll 按目录推断 sid 并只压缩超限会话`() {
        val root = tempDir()
        val sessionDir = File(root, "1")
        sessionDir.mkdirs()
        val file = File(sessionDir, "oa_msg_oa-1.json")
        file.writeText(sampleLog())

        val backend = SpillBackend()
        val count = SessionLogCompactor.compactAll(root, "oa", backend, triggerBytes = 1, replace = ::nioReplaceExisting)

        assertEquals("应压缩 1 个会话", 1, count)
        val scan = SessionEventLog.scan(file.readText())
        val ref = SessionLogShrink.referencePath(scan.events[0].content)!!
        assertTrue("外置路径应落在 oa/1/ 下，实际=" + ref, ref.startsWith("oa/1/"))
    }

    @Test
    fun `孤儿外置目录被清理而在用会话的保留`() {
        val filesDir = tempDir()
        val chatTagRoot = File(filesDir, "Chat/oa").also { it.mkdirs() }
        val spillTagRoot = File(filesDir, "spill/oa").also { it.mkdirs() }

        File(chatTagRoot, "1").mkdirs()
        File(chatTagRoot, "2").mkdirs()
        File(spillTagRoot, "1").mkdirs()
        File(spillTagRoot, "2").mkdirs()
        File(spillTagRoot, "1/keep.txt").writeText("x")
        File(spillTagRoot, "2/orphan.txt").writeText("y")
        File(chatTagRoot, "2").deleteRecursively()   // 会话 2 已被删除

        val removed = SessionLogCompactor.purgeSpillOrphans(spillTagRoot, chatTagRoot)

        assertEquals("只清掉孤儿目录", 1, removed)
        assertTrue("在用会话的外置文件必须保留", File(spillTagRoot, "1/keep.txt").exists())
        assertTrue("会话已删的外置目录应被清掉", !File(spillTagRoot, "2").exists())
    }

    /** 压缩途中往源文件里写东西的后端，用来模拟「后台压缩」与「前台 append」并发。 */
    private class TamperingBackend(private val target: File) : PersistenceBackend {
        var fired = false
        override val spillRoot: File = File("/tmp/mcp-spill-test")
        override fun readRaw(sid: String): String? = null
        override fun write(sid: String, text: String) {}
        override fun appendLine(sid: String, line: String) {}
        override fun delete(sid: String) {}
        override fun lastModified(sid: String): Double = 0.0
        override fun length(sid: String): Long = 0L
        override fun writeSpill(relPath: String, text: String): Boolean {
            if (!fired) {
                fired = true
                // 模拟并发 append：压缩正在写 tmp 时，前台又追加了一条消息
                target.appendText(SessionEventLog.eventLine(SessionLogEvent(type = "message", content = "并发写入")) + "\n")
            }
            return true
        }
        override fun readSpill(relPath: String): String? = null
    }

    @Test
    fun `压缩期间源文件被改写时放弃替换`() {
        val dir = tempDir()
        val file = File(dir, "oa_msg_oa-1.json")
        file.writeText(sampleLog())
        val backend = TamperingBackend(file)

        val result = SessionLogCompactor.compact(file, "oa-1", "oa", backend, triggerBytes = 1, replace = ::nioReplaceExisting)

        assertTrue("模拟的并发写入应当发生", backend.fired)
        assertNull("源文件变过就必须放弃这次压缩", result)
        assertTrue("并发写入的消息不能被旧快照覆盖", file.readText().contains("并发写入"))
    }
}
