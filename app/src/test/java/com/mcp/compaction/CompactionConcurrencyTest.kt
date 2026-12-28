package com.mcp.compaction

import com.mcp.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 压缩过程**在缓冲被并发重建时不许崩、不许写错位置**的回归测试。
 *
 * 真实事故（22:42:17 线上日志）：
 * ```
 * 发送失败(需排查): java.lang.ArrayIndexOutOfBoundsException msg=length=0; index=341
 *   openAIMessages=21 history=326
 *   CopyOnWriteArrayList.elementAt <- ContextCompactor.microcompactToolResults:635
 * ```
 * 成因：索引按 `messages.indices` 算出来之后，另一个线程把列表 `clear()+addAll()` 重建了
 * （会话切换 / 历史重新播撒 / 压缩提交），COWAL 的底层数组一度变成空数组 →
 * `elementAt(341)` 抛 ArrayIndexOutOfBoundsException（length=0），整轮发送直接失败。
 *
 * 修法：索引基于**快照**算，写回走 safeReplace（原位对象变了就跳过并计入 skippedCount）。
 * 本文件钉住三件事：越界写回不抛、写不到无关消息上、跳过量可观测。
 */
class CompactionConcurrencyTest {

    private val compactor = ContextCompactor(headroomTokens = 0)

    private fun toolMsg(id: String, content: String) = ChatMessage(
        role = "tool",
        content = content,
        toolCallId = id,
    )

    /** 读正常、写必抛：精确复现 COWAL 被 clear 之后的失败形状。 */
    private class ExplodingWriteList(
        private val backing: MutableList<ChatMessage>,
    ) : AbstractMutableList<ChatMessage>() {
        override val size: Int get() = backing.size
        override fun get(index: Int): ChatMessage = backing[index]
        override fun add(index: Int, element: ChatMessage) { backing.add(index, element) }
        override fun removeAt(index: Int): ChatMessage = backing.removeAt(index)
        override fun set(index: Int, element: ChatMessage): ChatMessage {
            throw ArrayIndexOutOfBoundsException("length=0; index=$index")
        }
    }

    /** 每次 get 都返回新对象：模拟「下标还在但内容已被重建」。 */
    private class RebuildingGetList(
        private val backing: MutableList<ChatMessage>,
    ) : AbstractMutableList<ChatMessage>() {
        override val size: Int get() = backing.size
        override fun get(index: Int): ChatMessage = backing[index].copy()
        override fun add(index: Int, element: ChatMessage) { backing.add(index, element) }
        override fun removeAt(index: Int): ChatMessage = backing.removeAt(index)
        override fun set(index: Int, element: ChatMessage): ChatMessage = backing.set(index, element)
    }

    private fun toolMsgs(n: Int, pad: String) = MutableList(n) { toolMsg("t$it", pad.repeat(3000)) }

    @Test
    fun `microcompact 遇到越界写回不抛异常且计入跳过`() {
        val list = ExplodingWriteList(toolMsgs(6, "x"))
        // 旧实现在这里抛 ArrayIndexOutOfBoundsException，整轮发送失败。
        val r = compactor.microcompactToolResults(list)
        assertEquals("写了不进去就该算跳过", 0, r.clearedCount)
        assertTrue("必须如实记录跳过数，否则无从观测", r.skippedCount > 0)
    }

    @Test
    fun `prune 遇到越界写回不抛异常且不改写内容`() {
        // 写不进去（set 抛 ArrayIndexOutOfBounds）时剪枝必须整条跳过：只要它「先记账后写回」，
        // 就会把已经剪掉的内容留在内存里、与磁盘快照不一致。
        val backing = toolMsgs(4, "y")
        val before = backing.map { it.content }
        compactor.pruneToolResults(ExplodingWriteList(backing))   // 不抛异常是第一个要求
        assertEquals("写不进去就必须原样保留", before, backing.map { it.content })
    }

    @Test
    fun `原位对象已换时拒绝写入 不污染无关消息`() {
        val backing = toolMsgs(6, "z")
        val before = backing.map { it.content }
        val r = compactor.microcompactToolResults(RebuildingGetList(backing))
        assertEquals("对象不是原位那一条 → 必须全部跳过", 0, r.clearedCount)
        assertTrue(r.skippedCount > 0)
        assertEquals("内容一个字都不许被改写", before, backing.map { it.content })
    }

    @Test
    fun `正常列表照旧完成外置且不产生跳过`() {
        val list = toolMsgs(8, "a")
        val r = compactor.microcompactToolResults(list)
        assertTrue("正常路径应当清理到东西", r.clearedCount > 0)
        assertEquals("正常路径不该有跳过", 0, r.skippedCount)
        assertTrue("清理后 token 应下降", r.afterTokens < r.beforeTokens)
        for (m in list) assertEquals("role 不许被改坏", "tool", m.role)
    }
}