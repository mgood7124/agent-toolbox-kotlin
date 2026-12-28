package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「重试横幅说人话」的两条不变量。
 *
 * 现场：后端现在把 network / timeout / upstream 也判成可重试了，而横幅一律写
 * 「服务限流（HTTP 429）」——一次纯网络抖动被播报成账号被风控，
 * 用户据此去查密钥和额度，白折腾。
 *
 * 锁两件事：
 *  1. 后端文案必须按 reason 分支（不能写死一句）；
 *  2. 前端两端都要能认出 network / timeout / upstream，认不出就退化成「请求失败」
 *     而不是错指成限流。
 */
class RetryBannerTextTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    @Test
    fun `后端横幅文案按原因分支`() {
        val t = read("app/src/main/java/com/mcp/ChatBridge.kt")
        val fn = t.substringAfter("private fun retryWaitText(reason: String, delayMs: Long): String {")
            .lines().take(14).joinToString("\n")
        assertTrue("network 要有自己的措辞", fn.contains("\"network\" ->"))
        assertTrue("timeout 要有自己的措辞", fn.contains("\"timeout\" ->"))
        assertTrue("upstream 要有自己的措辞", fn.contains("\"upstream\" ->"))
        assertTrue("未知原因要兜底", fn.contains("else ->"))
    }

    @Test
    fun `横幅不得再写死限流`() {
        val t = read("app/src/main/java/com/mcp/ChatBridge.kt")
        val fn = t.substringAfter("private fun retryWaitPayload(")
            .lines().take(18).joinToString("\n")
        assertTrue("文案应走 retryWaitText", fn.contains("retryWaitText(reason, delayMs)"))
        assertTrue("不应再有写死的限流文案", !fn.contains("\"服务限流（HTTP 429）"))
    }

    @Test
    fun `前端两端都认得这几种原因`() {
        for (f in listOf("app/src/main/assets/chat.html", "app/src/main/assets/chat_desktop.html")) {
            val t = read(f)
            assertTrue("$f 缺少原因表", t.contains("RETRY_LABELS"))
            for (r in listOf("rate_limit", "network", "timeout", "upstream")) {
                assertTrue("$f 认不出 $r", t.contains("$r:"))
            }
            assertTrue("$f 未知原因要兜底", t.contains("|| \"请求失败\""))
        }
    }
}
