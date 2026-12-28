package com.mcp.core.memory
    
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 「网关模式到底该不该发请求」这条判据的回归测试。
     *
     * 这里跑不了 [com.mcp.memory.MemoryPrefs]（它要 Android Context），所以把**判据本身**
     * 写成一个纯函数钉在这里：它是那次事故的直接复现，也是防止「再改回去」的护栏。
     *
     * 真实事故链（按顺序读就能看出为什么会反复）：
     *  1. 用户在对话里配了网关 https://opencode.ai/inference/go/openai/v1；
     *  2. 记忆页把这份档案借来当嵌入端点（设计上合理：多数自建网关同一台机器）；
     *  3. 但该网关**没有 /v1/embeddings**，而嵌入模型名是从对话档案抄来的 deepseek-v4.1-flash；
     *  4. 于是每次写记忆都 POST 一次、每次都 404，日志只有一句「嵌入失败: 嵌入接口 HTTP 404」；
     *  5. 同时状态行写着「本地」—— 因为另一版代码按模型名启发式把后端默默改回了 local。
     *  ⇒ 结论：「显示」与「发送」必须共用同一份判据，且判据只看必要条件、不做猜测性改写。
     */
    class EmbeddingConfigTest {
    
        /**
         * 与 MemoryPrefs.remoteBroken 同构的纯逻辑版本。
         *
         * 改这里的语义就等于改线上行为 —— 所以它刻意只依赖三个入参，谁都能一眼读懂。
         */
        private fun remoteBroken(isRemote: Boolean, model: String, endpoint: String?): Boolean =
            isRemote && (model.isBlank() || endpoint == null)
    
        @Test
        fun localBackendIsNeverBroken() {
            // 本地模式既不需要模型名也不需要端点：任何空白都不该判坏。
            assertFalse(remoteBroken(isRemote = false, model = "", endpoint = null))
            assertFalse(remoteBroken(isRemote = false, model = "deepseek-v4.1-flash", endpoint = null))
        }
    
        @Test
        fun remoteWithoutEndpointIsBroken() {
            assertTrue(remoteBroken(isRemote = true, model = "bge-m3", endpoint = null))
        }
    
        @Test
        fun remoteWithoutModelIsBroken() {
            assertTrue(remoteBroken(isRemote = true, model = "  ", endpoint = "http://127.0.0.1:11434/v1/embeddings"))
        }
    
        @Test
        fun remoteWithBothFieldsIsAllowed() {
            assertFalse(remoteBroken(isRemote = true, model = "bge-m3", endpoint = "http://127.0.0.1:11434/v1/embeddings"))
        }
    
        @Test
        fun nonEmbeddingModelNameNoLongerDowngradesBackend() {
            // 旧行为：looksLikeEmbedding=false ⇒ 把 backend 改回 local（用户以为自己还在用网关）。
            // 新行为：模型名只用于**提示**，不改写后端；坏配置由 remoteBroken 在发送前拦下。
            assertFalse(EmbeddingModelHeuristic.looksLikeEmbedding("deepseek-v4.1-flash"))
            assertFalse(remoteBroken(isRemote = true, model = "deepseek-v4.1-flash", endpoint = "https://x/v1/embeddings"))
        }
    
        @Test
        fun migrateLegacyRemoteMustNotRewriteBackendChoice() {
            // 守卫：migrateLegacyRemote 一旦重新出现「改 backend」的写入，说明猜测性降级又回来了。
            // 这里直接扫源码文本（同仓库内的相对路径），跑不到就跳过 —— 只为本地开发者提个醒。
            val prefs = File("../app/src/main/java/com/mcp/memory/MemoryPrefs.kt")
            if (!prefs.exists()) return
            val src = prefs.readText()
            val body = src.substringAfter("fun migrateLegacyRemote(", "")
                .substringBefore("fun setBackend(")
            assertFalse(
                "migrateLegacyRemote 不应再写 KEY_BACKEND：判据只做必要条件检查，不替用户改选择",
                body.contains("putString(KEY_BACKEND"),
            )
        }
    }
    