package com.mcp.data.persistence

import com.mcp.core.chat.ToolCallData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 落盘层大字段外置（[SessionLogShrink]）的行为约定。
 *
 * 背景：某个会话的日志长到 123 MB（工具原文被反复整篇读回/写回），打开会话时
 * `readText + split + 全量解码` 直接把 512 MB 堆打满、主线程 OOM 崩溃（dropbox 有据）。
 * 这组测试锁住三条底线：大字段必须外置、正文不许动、外置失败不许丢数据。
 */
class SessionLogShrinkTest {

    private class SpillBackend : PersistenceBackend {
        val files = HashMap<String, String>()
        val spill = LinkedHashMap<String, String>()
        var spillWrites = 0
        override val spillRoot: File = File("/tmp/mcp-spill-test")
        override fun readRaw(sid: String): String? = files[sid]
        override fun write(sid: String, text: String) { files[sid] = text }
        override fun appendLine(sid: String, line: String) { files[sid] = (files[sid] ?: "") + line + "\n" }
        override fun delete(sid: String) { files.remove(sid) }
        override fun lastModified(sid: String): Double = if (files.containsKey(sid)) 1.0 else 0.0
        override fun length(sid: String): Long = (files[sid]?.length ?: 0).toLong()
        override fun writeSpill(relPath: String, text: String): Boolean {
            spillWrites++
            spill[relPath] = text
            return true
        }
        override fun readSpill(relPath: String): String? = spill[relPath]
    }

    /** 不支持外置的后端（内存/测试用）：shrink 必须是 no-op，行为与改动前一致。 */
    private class PlainBackend : PersistenceBackend {
        val files = HashMap<String, String>()
        override fun readRaw(sid: String): String? = files[sid]
        override fun write(sid: String, text: String) { files[sid] = text }
        override fun appendLine(sid: String, line: String) { files[sid] = (files[sid] ?: "") + line + "\n" }
        override fun delete(sid: String) { files.remove(sid) }
        override fun lastModified(sid: String): Double = 1.0
        override fun length(sid: String): Long = (files[sid]?.length ?: 0).toLong()
    }

    @Test
    fun `工具结果超限后外置并可按引用取回`() {
        val backend = SpillBackend()
        val original = "日志行\n".repeat(4000)
        val ev = SessionLogEvent(type = "ptc/result", seq = 1, content = original)
        val shrunk = SessionLogShrink.shrink(ev, "oa-1", "oa", backend)

        assertTrue("超限内容必须换成引用串", SessionLogShrink.isReference(shrunk.content))
        assertTrue("引用串必须远小于原文", shrunk.content.length < SessionLogShrink.MAX_INLINE_CHARS)
        assertTrue("预览里仍要看到开头", shrunk.content.contains("日志行"))
        assertEquals("原文必须能按引用取回", original, SessionLogShrink.resolve(shrunk.content, backend))
        assertEquals("只外置一次", 1, backend.spillWrites)
    }

    @Test
    fun `用户与助手正文永远不外置`() {
        val backend = SpillBackend()
        val body = "长正文".repeat(5000)
        val ev = SessionLogEvent(type = "message", seq = 0, isUser = true, content = body)
        val shrunk = SessionLogShrink.shrink(ev, "oa-1", "oa", backend)

        assertEquals("正文是模型上下文语义，必须原样保留", body, shrunk.content)
        assertEquals("正文不该产生任何外置文件", 0, backend.spillWrites)
    }

    @Test
    fun `工具入参与结果外置但正文保留`() {
        val backend = SpillBackend()
        val args = "a".repeat(9000)
        val result = "b".repeat(9000)
        val ev = SessionLogEvent(
            type = "message",
            seq = 2,
            isUser = false,
            content = "正文",
            toolCall = ToolCallData(name = "write_file", arguments = args, result = result),
        )
        val shrunk = SessionLogShrink.shrink(ev, "oa-1", "oa", backend)
        val call = shrunk.toolCall!!

        assertEquals("正文", shrunk.content)
        assertTrue(SessionLogShrink.isReference(call.arguments))
        assertTrue(SessionLogShrink.isReference(call.result))
        assertEquals(args, SessionLogShrink.resolve(call.arguments, backend))
        assertEquals(result, SessionLogShrink.resolve(call.result, backend))
    }

    @Test
    fun `已是引用串时重复外置保持不变`() {
        val backend = SpillBackend()
        val ev = SessionLogEvent(type = "ptc/call", seq = 1, content = "x".repeat(9000))
        val once = SessionLogShrink.shrink(ev, "oa-1", "oa", backend)
        val twice = SessionLogShrink.shrink(once, "oa-1", "oa", backend)

        assertEquals("重写日志（overlay/rebuild）不得二次外置", once.content, twice.content)
        assertEquals("不该重复写外置文件", 1, backend.spillWrites)
    }

    @Test
    fun `相同内容复用同一外置路径`() {
        val backend = SpillBackend()
        val first = SessionLogShrink.shrink(
            SessionLogEvent(type = "ptc/result", content = "z".repeat(9000)), "oa-1", "oa", backend,
        )
        val second = SessionLogShrink.shrink(
            SessionLogEvent(type = "ptc/result", content = "z".repeat(9000)), "oa-1", "oa", backend,
        )

        assertEquals(
            "同一份内容必须落到同一个文件（整篇 HTML 反复写只存一份）",
            SessionLogShrink.referencePath(first.content),
            SessionLogShrink.referencePath(second.content),
        )
        assertEquals(1, backend.spill.size)
    }

    @Test
    fun `后端不支持外置时原样返回`() {
        val backend = PlainBackend()
        val original = "y".repeat(9000)
        val ev = SessionLogEvent(type = "ptc/result", content = original)

        assertEquals(original, SessionLogShrink.shrink(ev, "oa-1", "oa", backend).content)
    }

    @Test
    fun `外置写失败时保留原文不丢数据`() {
        val backend = object : PersistenceBackend {
            override val spillRoot: File = File("/tmp/mcp-spill-test")
            override fun readRaw(sid: String): String? = null
            override fun write(sid: String, text: String) {}
            override fun appendLine(sid: String, line: String) {}
            override fun delete(sid: String) {}
            override fun lastModified(sid: String): Double = 0.0
            override fun length(sid: String): Long = 0L
            override fun writeSpill(relPath: String, text: String): Boolean = false
        }
        val original = "w".repeat(9000)
        val ev = SessionLogEvent(type = "ptc/result", content = original)

        assertEquals("写不进去就不许动原文", original, SessionLogShrink.shrink(ev, "oa-1", "oa", backend).content)
    }

    @Test
    fun `协调器落盘后日志里不再出现工具原文`() {
        val backend = SpillBackend()
        val coordinator = PersistenceCoordinator(backend, "oa")
        val big = "result".repeat(20000)

        coordinator.appendEvent("oa-1", SessionLogEvent(type = "ptc/result", content = big))

        val raw = backend.files["oa-1"] ?: ""
        assertTrue("日志应已写入", raw.isNotEmpty())
        assertTrue("120 KB 的结果不该再原样进日志，实际长度=" + raw.length, raw.length < 6000)
        assertTrue("应留下可追回的引用", raw.contains(SessionLogShrink.MARK))
    }

    @Test
    fun `按引用取回时可以限制长度`() {
        val backend = SpillBackend()
        val original = "q".repeat(9000)
        val ev = SessionLogShrink.shrink(
            SessionLogEvent(type = "ptc/result", content = original), "oa-1", "oa", backend,
        )

        val head = SessionLogShrink.resolve(ev.content, backend, 100)

        assertEquals("UI 展开只该拿前 100 个字符", 100, head!!.length)
        assertEquals(original.substring(0, 100), head)
    }

    @Test
    fun `外置路径的目录规则可被清理方复用`() {
        assertEquals("oa/abc", SessionLogShrink.spillRelDir("oa", "oa-abc"))
        assertEquals("oa/abc", SessionLogShrink.spillRelDir("oa", "abc"))
        assertEquals("ds/x_1", SessionLogShrink.spillRelDir("ds", "ds-x/1"))
    }

    @Test
    fun `文件后端限长读取只加载需要的部分`() {
        val filesDir = File(System.getProperty("java.io.tmpdir"), "mcp-spill-head-" + System.nanoTime())
            .also { it.mkdirs() }
        val backend = JsonlPersistenceBackend(filesDir, "oa")
        val big = "0123456789".repeat(20000)
        val rel = "oa/1/head-test.txt"
        assertTrue("写入外置文件应成功", backend.writeSpill(rel, big))

        val head = backend.readSpillHead(rel, 1000)

        assertEquals("只读前 1000 个字符", 1000, head!!.length)
        assertEquals(big.substring(0, 1000), head)
        assertEquals("全文仍可按需读取", big.length, backend.readSpill(rel)!!.length)
    }
}
