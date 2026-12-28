package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 压缩检查点不得被当成「用户插话」补进历史。
 *
 * 现场：adoptSteerOrphansFromBuffer 的判据是「user 消息 + 没有 localId」，
 * 本意是补回当年只进缓冲、没落盘的插话。但压缩后缓冲里的检查点恰好也满足这两条，
 * 于是每次打开会话它都被当成插话补进历史末尾再落盘 ——
 * 实测同一个摘要在日志里堆了 15 条，用户看到一大段自己没打过的话。
 */
class CompactionOrphanAdoptionTest {

    private fun src(): String {
        val f = listOf(
            File("src/main/java/com/mcp/ChatBridge.kt"),
            File("../app/src/main/java/com/mcp/ChatBridge.kt")
        ).firstOrNull { it.exists() } ?: error("找不到 ChatBridge.kt")
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `吸附插话前必须按内容去重`() {
        val t = src()
        val fn = t.substringAfter("private fun adoptSteerOrphansFromBuffer(")
            .substringBefore("\n    }")
        // 压缩检查点同样满足「user + 没有 localId」，不去重就会每开一次会话补一条。
        assertTrue("缺少与历史比对", fn.contains("st.history.mapNotNull"))
        // 只对检查点判重：普通插话按内容判重会吞掉用户真的重复说的话。
        assertTrue("判重必须限定在检查点", fn.contains("isCheckpointContent(it.content) && it.content in alreadyInHistory"))
        // 摘除只能用真正补进去的那几条：把检查点一起摘掉，压缩成果下一轮就白做。
        assertTrue("摘除必须限定在 orphans 内", fn.contains("it.content in orphanSet"))
    }

    @Test
    fun `检查点不能从判据里整体排除`() {
        // 反向护栏：吸附是检查点进历史消息的唯一通道，堵掉它前端就一张卡片都没有。
        val t = src()
        val fn = t.substringAfter("private fun adoptSteerOrphansFromBuffer(")
            .substringBefore("\n    }")
        assertTrue("不要把检查点从吸附判据里排除——那会让压缩摘要在界面上彻底消失",
            !fn.contains("!isCheckpointContent"))
    }

    @Test
    fun `检查点判据共用同一份实现`() {
        val t = src()
        assertTrue("缺 isCheckpointContent", t.contains("private fun isCheckpointContent("))
        val fn = t.substringAfter("private fun isCheckpointMessage(").substringBefore("\n\n")
        assertTrue("isCheckpointMessage 应复用 isCheckpointContent", fn.contains("isCheckpointContent("))
    }
}
