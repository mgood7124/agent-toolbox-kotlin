package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「重新生成 / 编辑重发」的截断—回滚—停止契约（防回归）。
 *
 * 背景（2026-10 审查发现）：
 *  - 准备期点停止时，「回滚截断」与「停止定稿」两条协程并发争抢同一个回滚点：
 *    定稿先跑就把回滚点清空 → 截断不回滚 → 原回复被永久丢弃（截断已落盘）。
 *  - 回滚点只存在内存，进程被杀后原回复不可恢复。
 *  - DeepSeek 分支「编辑重发」的本地截断点取「最后一条 user 消息」，
 *    编辑中间那条提问时旧提问残留 → 历史里同一问题出现两次。
 *  - 回滚只恢复历史，不恢复工具调用台账 → 旧 id 重新变成「未消费」可能被重复执行。
 *
 * 为什么用源码断言：:app 的单测跑在 JVM 上，没有 Android Context，
 * 拿不到 SharedPreferences / 会话日志；而这几条契约的要点都是「某个分支有没有被接上」，
 * 用源码断言锁住关键调用点（本仓既有风格，见 RootCommandAuthTest / StopDuringPrepareTest）。
 */
class TruncateRollbackContractTest {

    private fun src(path: String, module: String = "app"): String {
        val candidates = listOf(
            File("src/$path"),
            File("../$module/src/$path"),
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源文件 $path（尝试过: ${candidates.joinToString { it.path }}）")
        return f.readText(Charsets.UTF_8)
    }

    private val chatBridge = src("main/java/com/mcp/ChatBridge.kt")
    private val toolPrefs = src("main/java/com/mcp/ToolPrefs.kt")
    private val localStore = src("main/kotlin/com/mcp/data/LocalStore.kt", module = "data")

    @Test
    fun `准备期停止的回滚与定稿互斥`() {
        assertTrue(
            "准备期有回滚点时不应定稿（定稿会清掉回滚点 → 截断不回滚 → 原回复永久丢失）",
            chatBridge.contains("if (!pendingRollback) finalizeStoppedPrefix(streamSid)"),
        )
        assertTrue(
            "应先判断是否挂着回滚点",
            chatBridge.contains("val pendingRollback = st.truncateRollback != null"),
        )
    }

    @Test
    fun `回滚点落盘且消费后删除`() {
        assertTrue("截断时应把回滚点落盘", chatBridge.contains("LocalStore.saveTruncateRollback(context, tag, sid, before)"))
        assertTrue("定稿时应删掉落盘的回滚点", chatBridge.contains("LocalStore.saveTruncateRollback(context, LocalStore.backendTag(auth.getBackend()), sid, null)"))
        assertTrue("回滚消费后应删掉落盘的回滚点", chatBridge.contains("LocalStore.saveTruncateRollback(context, tag, sid, null)"))
        assertTrue("加载会话时应读回滚点（崩溃恢复）", chatBridge.contains("LocalStore.loadTruncateRollback(context, tag, sid)"))
        assertTrue("存储层应提供回滚点读写", localStore.contains("fun saveTruncateRollback(") && localStore.contains("fun loadTruncateRollback("))
    }

    @Test
    fun `编辑重发与重新生成按被编辑消息的父节点开新分支`() {
        // 契约变更：这两条路径不再「截断」，而是「在锚点的父下开新支」——
        // 旧分支整支保留在磁盘上供用户切回（truncateBefore 会把旧回答永久删除）。
        assertTrue(
            "编辑重发/重新生成应通过 branchParentOf 计算新分支的父锚点",
            chatBridge.contains("LocalMessageTree.branchParentOf(st.history, messageId)") ||
                chatBridge.contains("LocalMessageTree.branchParentOf(st.history, childMessageId)"),
        )
        assertTrue(
            "这两条路径不得再调用 truncateHistoryAt（会删掉旧分支）",
            !chatBridge.contains("truncateHistoryAt(st, messageId)") &&
                !chatBridge.contains("truncateHistoryAt(st, childMessageId)"),
        )
    }

    @Test
    fun `回滚时恢复工具调用台账`() {
        assertTrue("截断时应快照工具调用台账", chatBridge.contains("st.truncateRollbackToolIds = toolCallIds.toSet()"))
        assertTrue("回滚时应恢复工具调用台账", chatBridge.contains("st.consumedToolCallIds.addAll(ids)"))
    }

    @Test
    fun `工具改名后逐工具开关按旧名回退`() {
        assertTrue("应按旧名回退读取开关", toolPrefs.contains("ToolRenames.legacyNames(toolName)"))
        assertTrue("命中旧 key 后应补写新 key", toolPrefs.contains("putBoolean(key, v)"))
    }
}
