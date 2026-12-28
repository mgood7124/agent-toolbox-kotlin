package com.mcp

import com.mcp.agent.AgentNode
import com.mcp.agent.subagent.ChildSessionIndex
import com.mcp.data.subagent.SubagentSessionStore
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 抽屉划出时的会话列表加载：**读盘次数不得随父会话数量放大**。
 *
 * 背景：抽屉每次划开都会刷新一次会话列表，而列表要显示每个会话派出去的子 Agent 行。
 * 此前每算一个父会话都要把 files/subagent 下的子会话日志**整份重读一遍**
 * （而且一个父会话里读两遍），父会话一多（实测 24 个）就是几十 MB 的读盘，
 * 而且全在主线程上 —— 表现就是「抽屉划开即卡死」。
 *
 * 这里钉住三件事：
 * 1. 一次列表刷新 = **一次**扫描（每个子会话日志只读一次），与父会话数量无关；
 * 2. 文件没变就不重读（缓存命中）；
 * 3. 文件变了（追加）必须看得到变化（缓存不能把新内容吞掉）。
 */
class DrawerSessionLoadJankTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 一份子会话日志：header 行给血缘，descriptor 行给身份。 */
    private fun childLog(parent: String, id: String, label: String): String =
        """{"id":"$id","parentSession":"$parent","delegationDepth":1,"createdAt":1000}
{"type":"subagent/descriptor","data":{"label":"$label","provider":"fork","mode":"one-shot"}}
"""

    /** 落盘若干子会话日志并绑定索引；返回日志目录。 */
    private fun bindStore(vararg files: Pair<String, String>): File {
        val dir = tmp.newFolder("subagent")
        for ((name, text) in files) File(dir, name).writeText(text)
        ChildSessionIndex.bind(SubagentSessionStore(root = dir))
        ChildSessionIndex.resetForTest()
        return dir
    }

    @Test
    fun `批量算子 Agent 行只扫一次盘`() {
        bindStore(
            "c1.jsonl" to childLog("p1", "c1", "任务一"),
            "c2.jsonl" to childLog("p2", "c2", "任务二"),
            "c3.jsonl" to childLog("p1", "c3", "任务三"),
        )
        // 父会话数量远多于子会话数量：读盘次数只跟子会话日志数有关。
        val parents = (1..20).map { "p$it" }
        val rows = AgentNode.rowsForAll(parents)
        assertEquals("每个子会话日志只该读一次", 3, ChildSessionIndex.fileReadCount())
        assertEquals(2, rows["p1"]?.size)
        assertEquals(1, rows["p2"]?.size)
        assertEquals("没有子 Agent 的父会话对应空列表", 0, rows["p9"]?.size)
    }

    @Test
    fun `文件没变就不重读`() {
        bindStore("c1.jsonl" to childLog("p1", "c1", "任务一"))
        AgentNode.rowsForAll(listOf("p1"))
        assertEquals(1, ChildSessionIndex.fileReadCount())
        AgentNode.rowsForAll(listOf("p1"))
        AgentNode.rowsForAll(listOf("p1"))
        assertEquals("缓存命中后不该再读盘", 1, ChildSessionIndex.fileReadCount())
    }

    @Test
    fun `子会话日志变了要能看出变化`() {
        val dir = bindStore("c1.jsonl" to childLog("p1", "c1", "任务一"))
        assertEquals(1, AgentNode.rowsForAll(listOf("p1"))["p1"]?.size)
        // 子会话日志是只追加的：多一个文件就该被看到。
        File(dir, "c2.jsonl").writeText(childLog("p1", "c2", "任务二"))
        val after = AgentNode.rowsForAll(listOf("p1"))
        assertEquals("新文件必须被看到", 2, after["p1"]?.size)
        assertEquals("多出来的那个文件该被读一次", 2, ChildSessionIndex.fileReadCount())
    }
}
