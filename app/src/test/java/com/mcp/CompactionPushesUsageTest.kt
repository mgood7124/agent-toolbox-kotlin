package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **压缩结束要把压缩后的用量推给看板**（源码契约）。
     *
     * 用户报的原话：「压缩后为什么 token 圆环没自己动到对应位置，对话后才回缩」。
     *
     * 圆环的当前值 = `lastPromptTokens + liveStreamTokens`，而 `lastPromptTokens`
     * 只有 [pushTokenFlow] 的**终态流水**会写（`lastPromptTokens = entry.prompt`）。
     * 压缩发生在请求**之前**：那一刻还没有任何 usage，圆环只能停在压缩前的大数上，
     * 一直等到本轮对话跑完、流水到达才回缩。
     *
     * 修法：压缩本来就算出了 `after`（estimateTokens + extraTokens），
     * 结束事件 `compacting {active:false}` 带上 `used`，前端收到立刻刷新。
     */
    class CompactionPushesUsageTest {
    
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
    
        private fun chatHtml(): String {
            val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
            for (base in bases) {
                for (rel in listOf("src/main/assets/chat.html", "app/src/main/assets/chat.html")) {
                    val f = File(base, rel)
                    if (f.isFile) return f.readText()
                }
            }
            error("找不到 chat.html")
        }
    
        @Test
        fun `压缩结束事件带回压缩后用量`() {
            val src = bridge()
            val at = src.indexOf("private suspend fun compactOpenAIIfNeeded")
            assertTrue("必须有 compactOpenAIIfNeeded", at > 0)
            val body = src.substring(at, minOf(src.length, at + 14000))
            assertTrue("要记录压缩后的估算", body.contains("var compactedUsed = -1"))
            assertTrue("成功路径要写它", body.contains("compactedUsed = after"))
            assertTrue("降级截断也要写它", body.contains("compactedUsed = fallbackTruncateNow("))
            assertTrue("结束事件要带 used", body.contains("if (compactedUsed > 0) payload.put(\"used\", compactedUsed)"))
        }
    
        @Test
        fun `前端收到 used 立刻刷新圆环`() {
            val html = chatHtml()
            assertTrue("compacting 分支要读 used", html.contains("typeof data.used === \"number\""))
            assertTrue("要用它覆盖基线", html.contains("lastPromptTokens = data.used;"))
            assertTrue("要清掉流式估算", html.contains("liveStreamTokens = 0;"))
        }
    }
    