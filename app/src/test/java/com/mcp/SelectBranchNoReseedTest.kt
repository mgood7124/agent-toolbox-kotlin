package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **「叶子只是沿同一条链前移 ⇒ 不重铺」的源码契约** + 「未上报缓存字段显示 — 而不是 0%」。
 *
 * 真机 oa-29dd552b（2026-12-17）：用户每发一句新提问，前端 syncActiveBranchToNative 就把
 * 新 user 消息的 id 推给 selectBranch → 原生当成「换了分支」整段重铺 → 三次断点：
 * 4374→4375 掉 76,059、4420→4421 掉 30,346、4499→4500 掉 60,638 token。
 */
class SelectBranchNoReseedTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        return candidates.first { it.exists() }.readText().replace("\r\n", "\n")
    }

    private val bridge by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }

    private fun selectBranchBody(): String {
        val at = bridge.indexOf("fun selectBranch(leafId: String?) {")
        assertTrue("找不到 selectBranch", at >= 0)
        val end = bridge.indexOf("\n        }", at)
        assertTrue("找不到 selectBranch 结尾", end > at)
        return bridge.substring(at, end)
    }

    @Test
    fun `叶子是旧叶子的后代时不重铺缓冲`() {
        val body = selectBranchBody()
        assertTrue(
            "selectBranch 必须先判「新叶子是旧叶子的后代」",
            body.contains("BranchLeafGuard.isDescendant(historySnapshot(st), prevLeaf, newLeaf)"),
        )
        assertTrue("判据成立要提前 return（不 seed）", body.contains("不重铺 session=\$sid") && body.contains("return"))
        // 顺序：判据必须挡在 seed 之前，否则等于没加。
        val guardAt = body.indexOf("BranchLeafGuard.isDescendant")
        val seedAt = body.indexOf("seedOpenAIMessages(sid)")
        assertTrue("判据必须在 seedOpenAIMessages 之前", guardAt in 1 until seedAt)
        assertTrue("旧叶子要先记下来再改 activeLeafId", body.contains("val prevLeaf = st.activeLeafId"))
    }

    @Test
    fun `未上报缓存字段时命中率显示破折号而不是 0%`() {
        for (name in listOf("src/main/assets/chat.html", "src/main/assets/chat_desktop.html")) {
            val html = src(name)
            val at = html.indexOf("function fmtHitPct(cacheRead, prompt) {")
            assertTrue("$name 找不到 fmtHitPct", at >= 0)
            val body = html.substring(at, minOf(html.length, at + 800))
            assertTrue(
                "$name 的 fmtHitPct 必须把 cacheRead<0（上游未上报）判成「—」",
                body.contains("if (cacheRead == null || cacheRead < 0) return \"—\";"),
            )
            assertTrue(
                "$name 的流水行必须把未上报的未缓存/缓存读列显示成「—」",
                html.contains("const cacheUnreported = item.cacheRead < 0;"),
            )
        }
    }

    @Test
    fun `未上报时后端不把未缓存量算成 prompt 加一`() {
        assertTrue(
            "cache=-1 时 uncachedInput 不能是 prompt+1（旧写法 prompt - (-1)）",
            bridge.contains("if (tc.cache >= 0) (tc.prompt - tc.cache).coerceAtLeast(0) else tc.prompt"),
        )
        assertFalse("不许退回 prompt - cache 直减", bridge.contains("put(\"uncachedInput\", (tc.prompt - tc.cache).coerceAtLeast(0))"))
    }
}