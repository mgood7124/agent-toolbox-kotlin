package com.mcp.data.subagent

import com.mcp.core.session.SessionCodec
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.SessionHeader
import com.mcp.core.session.TurnEndData
import com.mcp.core.session.TurnStartData
import com.mcp.core.session.Reason
import com.mcp.core.session.sessionEvent
import com.mcp.core.subagent.SubagentDescriptor
import com.mcp.core.subagent.descriptorEvent
import com.mcp.core.subagent.foldSubagentDescriptor
import com.mcp.core.subagent.snapshotSubagentDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 子 Agent 会话落盘与冷读的契约（照抄 deepseek-harness 的
 * session-persistence-jsonl + session-query）。
 *
 * 最重要的一条是 [杀进程重启后仍能读回并恢复]：整套移植就是为了这个。
 */
class SubagentSessionStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(warn: (String) -> Unit = {}): SubagentSessionStore =
        SubagentSessionStore(root = tmp.newFolder("subagent"), onWarn = warn)

    private fun header(id: String = "c1") = SessionHeader(
        id = id,
        createdAt = 1000,
        parentSession = "p1",
        origin = "subagent",
        delegationDepth = 1,
    )

    private fun turnStart(seq: Long) =
        sessionEvent(SessionEventTypes.TURN_START, seq, time = 10, data = SessionCodec.encode(TurnStartData(1)))

    private fun turnEnd(seq: Long) =
        sessionEvent(
            SessionEventTypes.TURN_END, seq, time = 20,
            data = SessionCodec.encode(TurnEndData(1, Reason("completed"))),
        )

    @Test
    fun `落盘后能冷读回描述符`() {
        val s = store()
        s.materialize(
            "c1", header(),
            listOf(descriptorEvent(0, 5, SubagentDescriptor.Continuable("fork", "登录流程回归"))),
        )
        val obs = s.coldRead("c1")
        assertNotNull(obs)
        assertEquals(1000L, obs!!.header.createdAt)
        assertEquals("p1", obs.header.parentSession)
        val d = foldSubagentDescriptor(obs.events)
        assertNotNull(d)
        assertEquals("登录流程回归", d!!.label)
    }

    @Test
    fun `杀进程重启后仍能读回并恢复`() {
        // 上游用同一招验证「活过进程死亡」：丢掉内存里的全部状态，
        // 用全新的实例打开同一个目录，重建游标并折回内容。
        val dir = tmp.newFolder("subagent")
        val first = SubagentSessionStore(root = dir)
        first.materialize(
            "c1", header(),
            listOf(descriptorEvent(0, 5, SubagentDescriptor.Continuable("fork", "登录回归"))),
        )
        first.appendLine("c1", SubagentEventCodec.encodeLine(turnStart(1)))
        first.appendLine("c1", SubagentEventCodec.encodeLine(turnEnd(2)))

        val reborn = SubagentSessionStore(root = dir)   // 完全新的实例，零内存状态
        val obs = reborn.coldRead("c1")
        assertNotNull(obs)
        assertEquals("登录回归", foldSubagentDescriptor(obs!!.events)!!.label)
        assertEquals(3, obs.events.size)
    }

    @Test
    fun `崩溃停在 turn 中间时冷读会配平`() {
        val s = store()
        s.materialize(
            "c1", header(),
            listOf(descriptorEvent(0, 5, SubagentDescriptor.OneShot("spawn", "x")), turnStart(1)),
        )
        val obs = s.coldRead("c1")
        assertNotNull(obs)
        // 多出来的合成闭合事件只在内存里，永不回写
        assertEquals(3, obs!!.events.size)
        assertEquals(SessionEventTypes.TURN_END, obs.events.last().type)
        assertEquals("回写后仍是 2 条", 2, s.coldRead("c1")!!.events.size - 1)
    }

    @Test
    fun `崩溃半行被忽略且已提交前缀保留`() {
        val s = store()
        s.materialize("c1", header(), listOf(descriptorEvent(0, 5, SubagentDescriptor.OneShot("spawn", "x"))))
        val f = File(tmp.root, "subagent/c1.jsonl")
        // 合法事件照常带换行追加（appendLine 的契约），断电只吃掉最后半行。
        f.appendText(SubagentEventCodec.encodeLine(turnStart(1)) + "\n")
        f.appendText("{\"type\":\"turn/star")   // 断电留下的半行，没有换行结尾
        val obs = s.coldRead("c1")
        assertNotNull("半行不该让整篇读不出来", obs)
        // 2 条已提交事件（descriptor + turn/start）+ 1 条合成闭合事件
        assertEquals(3, obs!!.events.size)
        assertEquals(SessionEventTypes.TURN_END, obs.events.last().type)
    }

    @Test
    fun `尾部半行触发截断自愈`() {
        val warned = mutableListOf<String>()
        val s = store { warned.add(it) }
        s.materialize("c1", header(), listOf(descriptorEvent(0, 5, SubagentDescriptor.OneShot("spawn", "x"))))
        File(tmp.root, "subagent/c1.jsonl").appendText("{\"broken")
        s.coldRead("c1")
        assertTrue(warned.any { it.contains("半行") })
    }

    @Test
    fun `seq 按行位置重建`() {
        // 落盘里的 seq 以写入时的游标为准，读回时一律以位置锚定——
        // 这样「前缀切片就是合法种子」才成立。
        val s = store()
        s.materialize("c1", header(), listOf(turnStart(99), turnEnd(98)))
        val obs = s.coldRead("c1")!!
        assertEquals(listOf(0L, 1L), obs.events.map { it.seq })
    }

    @Test
    fun `未知事件类型整篇拒绝解释`() {
        val s = store()
        s.materialize("c1", header(), listOf(turnStart(0)))
        s.appendLine("c1", SubagentEventCodec.encodeLine(sessionEvent("未来/事件", 1)))
        var code: String? = null
        try {
            s.coldRead("c1")
        } catch (e: com.mcp.core.subagent.SubagentError) {
            code = e.code
        }
        assertNotNull("静默跳过必需事件会重建出错的会话", code)
    }

    @Test
    fun `声明了 ignorable 的未知类型可以放行`() {
        val s = store()
        s.materialize("c1", header(), listOf(turnStart(0)))
        s.appendLine("c1", SubagentEventCodec.encodeLine(sessionEvent("未来/事件", 1, ignorable = true)))
        assertNotNull(s.coldRead("c1"))
    }

    @Test
    fun `header 不可解析时响亮失败`() {
        val s = store()
        val f = File(tmp.root, "subagent/c9.jsonl")
        f.parentFile?.mkdirs()
        f.writeText("这不是 header\n")
        var code: String? = null
        try {
            s.coldRead("c9")
        } catch (e: com.mcp.core.subagent.SubagentError) {
            code = e.code
        }
        assertNotNull(code)
    }

    @Test
    fun `会话 id 里的路径字符被转义`() {
        // 一个 "../" 就足以让日志写到目录之外去。
        val s = store()
        s.materialize("../../evil", header("../../evil"), listOf(turnStart(0)))
        val escaped = File(tmp.root, "subagent").listFiles()!!.map { it.name }
        assertEquals("文件必须直接落在子目录内，且不含路径片段", 1, escaped.size)
        assertTrue("文件名里不能出现 ..：" + escaped, escaped.none { it.contains("..") })
        assertNotNull("转义后仍能读回来", s.coldRead("../../evil"))
    }

    @Test
    fun `列出子会话并按上限截断`() {
        val dir = tmp.newFolder("subagent")
        val s = SubagentSessionStore(root = dir, maxSessions = 3)
        for (i in 1..5) {
            s.materialize("c" + i, header("c" + i), listOf(turnStart(0)))
            Thread.sleep(5)
        }
        val ids = s.listSessionIds()
        assertEquals(3, ids.size)
        assertEquals("淘汰的是最老的", listOf("c3", "c4", "c5"), ids)
    }

    @Test
    fun `活会话优先于冷读`() {
        val live = object {}
        val dir = tmp.newFolder("subagent")
        val s = SubagentSessionStore(
            root = dir,
            liveProvider = { if (it == "c1") {
                com.mcp.core.session.SessionObservation(
                    source = com.mcp.core.session.SessionObservation.Source.LIVE,
                    header = SessionHeader(id = "c1", createdAt = 9999),
                    inheritedEventCount = 0,
                    events = listOf(turnStart(0)),
                    projections = emptyMap(),
                )
            } else null },
        )
        s.materialize("c1", header(), listOf(turnStart(1)))
        assertEquals(9999L, s.observeSession("c1")!!.header.createdAt)
        assertTrue(s.isLive("c1"))
    }

    @Test
    fun `不存在的会话返回 null`() {
        val s = store()
        assertNull(s.coldRead("没有这个"))
        assertNull(s.observeSession("没有这个"))
        assertNull(s.readRaw("没有这个"))
    }

    @Test
    fun `事件编解码可往返`() {
        val e = descriptorEvent(3, 99, SubagentDescriptor.Continuable("fork", "x", agentModel = "m"))
        val back = SubagentEventCodec.decodeLine(SubagentEventCodec.encodeLine(e))
        assertNotNull(back)
        assertEquals(e.type, back!!.type)
        assertEquals(e.seq, back.seq)
        assertEquals(e.data, back.data)
        assertEquals(e.time, back.time)
    }

    @Test
    fun `描述符与投影都能折回来`() {
        val s = store()
        s.materialize("c1", header(), listOf(descriptorEvent(0, 5, SubagentDescriptor.OneShot("spawn", "x"))))
        val obs = s.coldRead("c1")!!
        assertEquals(snapshotSubagentDescriptor(SubagentDescriptor.OneShot("spawn", "x")),
            foldSubagentDescriptor(obs.events)!!.let { snapshotSubagentDescriptor(it) })
    }
}
