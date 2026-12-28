package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **停止必须真的停住**（源码契约）。
     *
     * 真机现场（2026-12-01）：点停止后 SSE 一行没断，工具照执行、Done 照续聊，
     * 兜底复位之后 9 秒又发了两轮请求。三个原因叠在一起：
     *
     *  1. 起流协程跑在 `withContext(NonCancellable)` 里，`streamJob.cancel()` 打不断，
     *     而 `OpenAIClient` 的断连钩子挂在那个永不完成的 Job 上 —— socket 不断；
     *  2. 兜底复位把 `isStopping` 清成 false，幽灵流后面每一处检查都以为自己没被停过；
     *  3. 两条收尾路径（兜底 / 流协程自查）会各发一次 stopped，把下一轮的状态刷掉。
     *
     * 三条都在这里钉住。破坏了没有任何功能症状 —— 界面正常、答案正常，只是「停止」变成
     * 一个装饰按钮。
     */
    class StreamStopContractTest {
    
        private fun src(rel: String): String {
            val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
            for (base in bases) {
                for (r in listOf(rel, "app/$rel")) {
                    val f = File(base, r)
                    if (f.isFile) return f.readText()
                }
            }
            error("找不到文件：$rel")
        }
    
        @Test
        fun `停止用不可逆的作废序号判定（不靠会被清零的 isStopping）`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            // 不可逆判定存在
            assertTrue(
                "必须有 roundAborted（abortSeq > roundAbortBase）",
                bridge.contains("private fun roundAborted(st: SessionState): Boolean = st.abortSeq > st.roundAbortBase"),
            )
            // 停止入口 +1
            assertTrue("stopStream 必须递增 abortSeq", bridge.contains("st.abortSeq++"))
            // 续聊 / 工具调用这几道关键闸门必须用不可逆判定
            val gates = listOf(
                "handleDone 检测到本轮已作废",
                "handleDone 续聊前检测到本轮已作废",
                "continueOpenAI 检测到本轮已作废",
                "sendToolResultBatch 检测到本轮已作废",
                "continueWebAutomation 检测到本轮已作废",
            )
            for (g in gates) {
                assertTrue("闸门必须存在：$g", bridge.contains(g))
            }
            // 兜底复位不许再清 isStopping（清掉之后幽灵流就以为自己没被停）
            val idx = bridge.indexOf("⑤-3 兜底复位完成")
            assertTrue(idx > 0)
            val tail = bridge.substring(maxOf(0, idx - 900), idx)
            assertTrue(
                "兜底复位前的这段不许再出现 st.isStopping = false",
                !tail.contains("st.isStopping = false"),
            )
        }
    
        @Test
        fun `停止必须直接断开在途连接（协程取消在 NonCancellable 下无效）`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue(
                "stopStream 必须调 ActiveStreamConnections.disconnectAll",
                bridge.contains("ActiveStreamConnections.disconnectAll(sid)"),
            )
            // 客户端在 :llm 模块，路径要按仓库根算（测试工作目录是 app/）。
            val llmClient = src("llm/src/main/kotlin/com/mcp/llm/OpenAIClient.kt")
            assertTrue(
                "建连时必须登记到会话通道",
                llmClient.contains("ActiveStreamConnections.register(request.config.sessionId, created)"),
            )
            assertTrue(
                "连接结束时必须注销（否则表会越积越大）",
                llmClient.contains("ActiveStreamConnections.unregister(request.config.sessionId, conn)"),
            )
        }
    
        @Test
        fun `stopped 按轮次去重（两条收尾路径各发一次会把下一轮刷掉）`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("必须有 emitStoppedOnce", bridge.contains("private suspend fun emitStoppedOnce("))
            assertTrue("去重判据用轮次代号", bridge.contains("if (st.stoppedEpoch == epoch) return false"))
            assertTrue("新一轮要重置去重记录", bridge.contains("st.stoppedEpoch = -1L"))
        }
    }
    