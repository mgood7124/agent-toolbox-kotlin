package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 流式 TTS 收尾契约：AudioTrack 写完后必须等播放头排空，不能立刻 stop/release。 */
class TtsStreamDrainContractTest {

    private fun source(): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (rel in listOf(
                "app/src/main/java/com/mcp/TtsStreamPlayer.kt",
                "src/main/java/com/mcp/TtsStreamPlayer.kt",
            )) {
                val f = File(base, rel)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到 TtsStreamPlayer.kt")
    }

    @Test
    fun `流式播放写完后要等待播放头排空`() {
        val src = source()
        assertTrue("要按实际写入帧数计数", src.contains("totalFramesWritten += w / 2"))
        assertTrue("收尾前必须等待缓冲区播完", src.contains("waitUntilDrained(track, totalFramesWritten, playback)"))
        assertTrue("排空要用 playbackHeadPosition 判断", src.contains("track.playbackHeadPosition"))
        assertTrue(
            "排空超时上限应受缓冲剩余量约束，不能按整段音频时长兜底",
            src.contains("minOf(audioDurationMs, DRAIN_BUDGET_MAX_MS)"),
        )
        val waitAt = src.indexOf("waitUntilDrained(track, totalFramesWritten, playback)")
        val stopAt = src.indexOf("track.stop()", waitAt)
        assertTrue("等待排空必须发生在 stop/release 之前", waitAt >= 0 && stopAt > waitAt)
    }
}
