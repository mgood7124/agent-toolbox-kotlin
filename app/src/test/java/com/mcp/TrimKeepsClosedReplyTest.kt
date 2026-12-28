package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **续聊残留清理不得吃掉闭合回复**（源码契约）。
     *
     * 真机现场（2026-12-01，会话 383a0af9「数字接续输出」）：
     *
     * ```
     * 1 U 输出1-999，我可能会截断，但我说继续的时候需要衔接
     * 2 A 1, 2, 3 ... 21, 22
     * 3 U 继续
     * 4 A (tool_calls run_code)
     * 5 A (tool_calls run_code)
     * 6 A 接着上次的最后一项（上一轮说到 22）继续往下：23, 24, ... 81
     * 7 U 继续，不要调用任何工具
     * 8 A 23, 24, 25, ... 63, 64        ← 又从头数了一遍
     * ```
     *
     * 请求流水里 `input` 只到 `user3` 就接 `function_call` 了 —— id=6 那条 260 字回复
     * **根本没进过任何一次请求**。模型不是不肯接续，是它看不见自己刚答过什么
     * （id=8 的思考原文：「上一轮说到 22」）。
     *
     * 根因在 `trimEphemeralToolMessages`：它为了清掉「上一轮为续聊临时塞进缓冲的工具消息」，
     * 从尾部一路往回扫 assistant 与 tool，把 **闭合回复连同整段工具往返**一起 clear 了。
     *
     * 一段工具往返有两种收场，必须分开：
     *  - 正常收尾 → 后面还 append 了一条正文回复，那条是真实历史，谁都不许删；
     *  - 被打断   → 段尾停在 tool / assistant(tool_calls) 上，这才是可以清的残留。
     */
    class TrimKeepsClosedReplyTest {
    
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
        fun `闭合回复是清理边界，不是可清内容`() {
            val src = bridge()
            val at = src.indexOf("private fun trimEphemeralToolMessages")
            assertTrue("必须有 trimEphemeralToolMessages", at > 0)
            val body = src.substring(at, minOf(src.length, at + 4200))
    
            // 必须区分「带 toolCalls 的空正文」与「有正文的闭合回复」
            assertTrue("必须判定是否带工具调用", body.contains("val hasCalls = !m.toolCalls.isNullOrEmpty()"))
            assertTrue(
                "闭合回复必须终止回溯",
                body.contains("if (!hasCalls && !(m.content ?: \"\").isBlank()) break"),
            )
            // 旧实现无条件继续回溯 —— 这行是那个 bug 的字面形态，必须彻底消失
            assertTrue(
                "禁止无条件把 assistant 一起清掉",
                !body.contains("if (m.role == \"tool\" || m.role == \"assistant\") start--"),
            )
        }
    
        @Test
        fun `清理日志要写明「无闭合回复」`() {
            val src = bridge()
            assertTrue("日志须标注无闭合回复", src.contains("清理被中断的工具往返"))
        }
    }
    