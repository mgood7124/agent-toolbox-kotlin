package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **停止的回复必须进无状态缓冲**（源码契约）。
     *
     * 真机现场（2026-12-01，会话 383a0af9「数字接续输出」）：
     *
     * ```
     * id=8  23..64    ← 用户点停止，走了 finalizeStoppedPrefix
     * id=10 65..96    ← 又点停止
     * id=12 65..81    ← 思考原文：「上一轮结束在 64（我上一轮从 23 重列到 64）」
     * ```
     *
     * id=12 看不见 65..96。三条回复在磁盘历史里都在，唯独中间的没进缓冲 ——
     * 因为缓冲是**增量**模型：
     *
     *  - `handleDone` 走完会 `openAIMessages.add(assistant)`；
     *  - 停止走的是 `finalizeStoppedPrefix`，它只写历史与磁盘，**缓冲一个字没加**；
     *  - 而 seed 的触发条件是「缓冲为空 / 首条非 system」—— 缓冲非空就不重建，
     *    这个缺口会一直延续到下一次整段重铺。
     *
     * 表现就是「停止后再继续，模型假装没答过上一段」。
     */
    class StopReplyReachesBufferTest {
    
        private fun bridge(): String {
            val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
            for (base in bases) {
                for (rel in listOf("src/main/java/com/mcp/ChatBridge.kt", "app/src/main/java/com/mcp/ChatBridge.kt")) {
                    val f = File(base, rel)
                    if (f.isFile) return f.readText()
                }
            }
            error("找不到 ChatBridge.kt")
        }
    
        @Test
        fun `停止定稿要写回缓冲`() {
            val src = bridge()
            val at = src.indexOf("private suspend fun finalizeStoppedPrefix")
            assertTrue("必须有 finalizeStoppedPrefix", at > 0)
            val body = src.substring(at, minOf(src.length, at + 6000))
            assertTrue("定稿必须写回无状态缓冲", body.contains("定稿已写回无状态缓冲"))
            // 必须追加在缓冲末尾（包括尾部易变段之后）：上一轮请求发出的正是
            // [...历史, 本轮提问, 尾部易变段]，把停止定稿插到易变段之前会让下一轮
            // 请求在该条处与已缓存前缀错位；旧易变段作为历史留在前缀里才是正确形态。
            assertTrue(
                "写回位置要在尾部易变段之后（缓冲末尾）",
                body.contains("list.add(entry)") && !body.contains("list.add(at, entry)"),
            )
            assertTrue("要防重复写同一条", body.contains("val already = at > 0 && list[at - 1].role == \"assistant\" && list[at - 1].content == content"))
        }
    
        @Test
        fun `停止定稿后叶子也要推进`() {
            val src = bridge()
            val at = src.indexOf("private suspend fun finalizeStoppedPrefix")
            val body = src.substring(at, minOf(src.length, at + 6500))
            // 停止不是 handleDone，叶子不会自己前进：不调就永远停在上一轮，
            // 下次打开会话按旧叶子取链，被停止的那条回复整条不进上下文。
            assertTrue("定稿后必须推进叶子", body.contains("advanceActiveLeaf(sid, st)"))
        }
    
        @Test
        fun `停止轮也要落一条终态流水`() {
            val src = bridge()
            assertTrue("emitStoppedOnce 里要补 flush", src.contains("runCatching { flushTokenFlow(\"stop\", sid) }"))
            assertTrue("flush 要接受 stop 状态", src.contains("if (status != \"stop\" || tc.startedAt <= 0L) return"))
        }
    }
