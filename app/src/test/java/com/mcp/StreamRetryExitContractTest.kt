package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 成功收尾后必须退出整个重试循环（真机 oa-3c40f11b）。
 *
 * 症状：一条用户消息被重复发送 retryMax 次 —— 一条「4」得到 4 份回复、
 * 流水一行 respText 里出现两个 response；模型被重复历史带偏后连原生
 * function calling 都不用了（吐纯文本 `<run_code>`）。
 *
 * 根因：`streamLLM` 末尾的 `else { break }` 只跳出内层 `attemptLoop`，
 * 外层 `while (attempt < retryMax)` 随即拿同一份 currentRequest 再发一遍。
 * 成功 `Done` / 致命错误都必须 `break@retryLoop`；只有本地自愈的
 * duplicate tool call id 才允许再试一次。
 */
class StreamRetryExitContractTest {

    private fun bridge(): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (rel in listOf(
                "src/main/java/com/mcp/ChatBridge.kt",
                "app/src/main/java/com/mcp/ChatBridge.kt",
            )) {
                val f = File(base, rel)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到 ChatBridge.kt")
    }

    @Test
    fun `成功 Done 后必须退出整个重试循环`() {
        val src = bridge()
        assertTrue("外层重试循环要有标签，退出要能跨层", src.contains("retryLoop@ while (attempt < retryMax)"))
        assertTrue("Done 分支要置成功标志", src.contains("var doneThisAttempt = false"))
        assertTrue(
            "收到 Done 时要标记（但错误流末尾补发的 Done 不能算成功）",
            src.contains("if (!erroredThisAttempt) doneThisAttempt = true"),
        )
        assertTrue("Error 分支要置 erroredThisAttempt", src.contains("erroredThisAttempt = true"))
        assertTrue(
            "成功收尾要 break@retryLoop（不能只跳出 attemptLoop）",
            src.contains("if (doneThisAttempt) {\n                    break@retryLoop"),
        )
    }

    @Test
    fun `streamLLM 里不许再用裸 break 落回外层重试`() {
        val src = bridge()
        val streamLLM = src.substringAfter("private fun streamLLM(").substringBefore("private fun formatError(")
        val bare = Regex("(?m)^\\s*break\\s*$").findAll(streamLLM).count()
        assertEquals(
            "streamLLM 内不许裸 break（只会跳出 attemptLoop，外层 while 会再发一次同一请求）",
            0, bare,
        )
        assertTrue("退出要用 break@retryLoop", streamLLM.contains("break@retryLoop"))
    }

    @Test
    fun `只有本地自愈的重复 tool call 才允许再试一次`() {
        val src = bridge()
        assertTrue("自愈分支要置 healedToolCallRetry", src.contains("healedToolCallRetry = true"))
        assertTrue(
            "自愈成功才继续 attemptLoop；其余（致命错误/重试耗尽）必须退出重试循环",
            src.contains("else if (healedToolCallRetry && attempt < retryMax)"),
        )
    }
}
