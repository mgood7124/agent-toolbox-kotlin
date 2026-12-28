package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 「选中分支要跨重启保留」的契约。
     *
     * 背景：重新生成 / 编辑重发是开新分支，旧分支留在磁盘上供切回；但「当前选的是哪一支」
     * 若只在内存里，重启后就退回末尾那条所在的支 —— 用户上次特意切回旧分支的选择白费了。
     *
     * 三处必须同时成立，缺一条这条链就断：
     *  1) ChatSession 有 active_leaf_id 字段（可序列化落盘）；
     *  2) 分叉时写回磁盘；
     *  3) 打开会话时从磁盘回填到 SessionState。
     */
    class BranchSelectionPersistenceTest {
    
        private fun src(rel: String): String {
            val candidates = listOf(File(rel), File("../app/" + rel), File("../" + rel))
            val f = candidates.firstOrNull { it.exists() } ?: error("找不到源码 " + rel)
            return f.readText()
        }
    
        @Test
        fun `会话模型带有选中分支字段`() {
            val session = src("../core/src/main/kotlin/com/mcp/core/chat/ChatSession.kt")
            assertTrue("ChatSession 缺少 activeLeafId 字段", session.contains("val activeLeafId: String? = null"))
            assertTrue("字段需可序列化落盘", session.contains("@SerialName(\"active_leaf_id\")"))
        }
    
        @Test
        fun `分叉后把选中分支写回磁盘`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("缺少落盘函数", bridge.contains("private fun persistActiveLeaf("))
            assertTrue("落盘应写入 ChatSession.activeLeafId", bridge.contains("copy(activeLeafId = leafId)"))
            // 重新生成与编辑重发两条路径都要写回
            val n = Regex("persistActiveLeaf\\(sid, st\\.activeLeafId\\)").findAll(bridge).count()
            assertTrue("重新生成与编辑重发都应写回选中分支（实际 $n 处）", n >= 2)
        }
    
        @Test
        fun `打开会话时从磁盘回填选中分支`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            val tabs = src("src/main/java/com/mcp/Tabs.kt")
            assertTrue("缺少回填函数", bridge.contains("fun applySessionActiveLeaf(sid: String, leafId: String?)"))
            assertTrue("打开会话时应调用回填", tabs.contains("applySessionActiveLeaf(session.id, session.activeLeafId)"))
        }
    
        @Test
        fun `上下文按选中分支取链`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("缺少 branchChainOf", bridge.contains("private fun branchChainOf(st: SessionState)"))
            assertTrue("应用 pathToLeaf 取链", bridge.contains("LocalMessageTree.pathToLeaf(st.history, st.activeLeafId)"))
            // 两处 seed（OpenAI / DeepSeek）都必须走分支链，不能直接遍历全量历史。
            // OpenAI 那处已显式分出一个 effectiveChain（分支链 + 兜住最新提问），所以要两种写法都认。
            val uses = Regex("for \\(h in (branchChain|effectiveChain)\\)").findAll(bridge).count()
            assertTrue("两处上下文铺设都应遍历分支链（实际 $uses 处）", uses >= 2)
        }
    
        @Test
        fun `前端切分支时把叶子同步给原生`() {
            for (name in listOf("src/main/assets/chat.html", "src/main/assets/chat_desktop.html")) {
                val html = src(name)
                assertTrue("$name 缺少 syncActiveBranchToNative", html.contains("function syncActiveBranchToNative()"))
                assertTrue("$name 未调用原生 selectBranch", html.contains("window.ChatBridge.selectBranch("))
                // 必须挂在可见性重算之后：那条路径覆盖了「手动切箭头」与「新分支默认选中」两种变化
                val at = html.indexOf("function recomputeVisibility() {")
                assertTrue("$name 找不到 recomputeVisibility", at > 0)
                val body = html.substring(at, minOf(html.length, at + 6000))
                assertTrue("$name 的 recomputeVisibility 未同步选中分支到原生", body.contains("syncActiveBranchToNative()"))
            }
        }
    
        @Test
        fun `原生提供切换分支与读取选中分支的接口`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("缺少 selectBranch 接口", bridge.contains("fun selectBranch(leafId: String?)"))
            assertTrue("缺少 getActiveBranchLeaf 接口", bridge.contains("fun getActiveBranchLeaf()"))
            // 切换后必须重建上下文，否则下一次请求仍带旧分支的内容
            assertTrue(
                "selectBranch 后应重建上下文（seedOpenAIMessages）",
                Regex("fun selectBranch\\(leafId: String\\?\\) \\{[\\s\\S]{0,1200}?seedOpenAIMessages\\(sid\\)").containsMatchIn(bridge)
            )
        }
    @Test
    fun `编辑重发找不到锚点时必须报错而不是静默追加到末尾`() {
        // 实测事故：editParent 为 null 时会静默退化成「追加到末尾」，
        // 新提问被挂到被编辑提问的后续回复下（U43 < A36），分支器出不来。
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        val at = bridge.indexOf("LocalMessageTree.branchParentOf(st.history, messageId)")
        assertTrue("找不到 editMessage 的父锚点计算", at > 0)
        val body = bridge.substring(at, minOf(bridge.length, at + 900))
        assertTrue(
            "编辑重发缺少锚点缺失的硬校验（会静默把新提问追加到末尾）",
            body.contains("if (editParent == null)") &&
                body.contains("无法编辑重发：找不到被编辑的消息")
        )
        assertTrue(
            "编辑重发仍在用 null 静默降级",
            !body.contains("st.activeLeafId = editParent?.takeIf")
        )
    }
    
        @Test
        fun `分支切换器要挂在选中分支的可见气泡上`() {
            for (name in listOf("src/main/assets/chat.html", "src/main/assets/chat_desktop.html")) {
                val html = src(name)
                val at = html.indexOf(".branch-switch")
                assertTrue("$name 找不到切换器渲染", at > 0)
                // 旧写法：直接挂在分叉点的父气泡（parentEntry.el）—— 它常属于被隐藏的分支，
                // 切换器跟着 display:none 一起消失，用户完全看不到。
                assertTrue(
                    "$name 的切换器仍直接挂在分叉点父气泡上（可能挂进隐藏行里）",
                    !html.contains("const bubble = parentEntry ? parentEntry.el : null;")
                )
                assertTrue(
                    "$name 的切换器应取当前选中轮次的气泡",
                    html.contains("const t = turns[idx];") && html.contains("bubble = anchor.el;")
                )
            }
        }
    
        @Test
        fun `编辑重发的新提问要挂在被编辑提问的父下`() {
            // 关键链路：send() 里 pendingEdit 在调用 addUserBubble **之前**就被清空，
            // 所以父锚点必须显式传参（第三个参数）。读全局 pendingEdit 永远是 null，
            // 新提问会被预填成「挂在上一轮回复下」，新旧两轮串成一条链、分叉点不存在。
            for (name in listOf("src/main/assets/chat.html", "src/main/assets/chat_desktop.html")) {
                val html = src(name)
                assertTrue("$name 的 addUserBubble 未支持显式父锚点", html.contains("function addUserBubble(text, atts, parentIdOverride)"))
                assertTrue("$name 的 addUserBubble 未使用 parentIdOverride", html.contains("if (parentIdOverride !== undefined)"))
                assertTrue(
                    "$name 的 send 未把编辑父锚点传给 addUserBubble",
                    html.contains("addUserBubble(prompt, atts, editing ? editing.parentId : undefined)")
                )
                assertTrue("$name 不应再读全局 pendingEdit 决定父节点", !html.contains("if (pendingEdit) {\n    const ep = pendingEdit.parentId;"))
            }
        }
    
        @Test
        fun `分叉上下文只在收尾时清空`() {
            // done 抢先清掉 pendingEditIds 会让 message_id 回填时拿不到分叉父
            val html = src("src/main/assets/chat.html")
            assertTrue(
                "done 分支应仅在 roundEndedHere 时清分叉上下文",
                html.contains("if (roundEndedHere) { pendingRegen = null; pendingEditIds = null; }")
            )
        }
    }
    
