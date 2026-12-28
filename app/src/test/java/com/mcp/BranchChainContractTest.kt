package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **上下文取链**（源码契约）。
     *
     * 真机 2026-12-01 现场：用户问「看一下你上一条的回复是啥」，请求里
     * `17(user) → 19(user)`，中间 id=18 那条 516 字的助手回复**整条不见**。
     * 两个独立成因：
     *
     *  1. `activeLeafId` 停在一条 user（23）上 —— 普通追问从不推进这个字段，
     *     只有切分支 / 重生成 / 编辑重发写它。于是每次打开会话都按旧叶子取链。
     *  2. 补链逻辑只把「末条 user」**一条**接到链尾。链停在上一轮提问时，
     *     中间那条助手回复就被跳过 —— 不是没落盘，是没进请求。
     *
     * 两条都在这里钉住：破坏了同样没有功能症状，只是模型突然「记不住上一句」。
     */
    class BranchChainContractTest {
    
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
        fun `补链补的是完整路径，不是单条 tailUser`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            // 必须沿 parentId 回溯（旧实现是 branchChain + tailUser）
            assertTrue(
                "补链必须回溯 parentId",
                bridge.contains("while (cur != null && cur.id.isNotBlank() && !have.contains(cur.id) && seen.add(cur.id))"),
            )
            assertTrue("补链结果必须反转后追加", bridge.contains("missing.reverse()"))
            assertTrue("必须是 branchChain + missing", bridge.contains("branchChain + missing"))
            assertTrue(
                "禁止退回「只接一条 tailUser」的老写法",
                !bridge.contains("branchChain + tailUser"),
            )
        }
    
        @Test
        fun `定稿后推进当前分支叶子`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("必须有 advanceActiveLeaf", bridge.contains("private fun advanceActiveLeaf(sid: String, st: SessionState)"))
            // 两条定稿路径都必须推进叶子：handleDone（正常收尾）与 finalizeStoppedPrefix（停止收尾）。
            // 只看「第一处调用点附近有没有 emitLocalMessageId」是错的——停止路径在前，会把断言带偏。
            val calls = Regex("advanceActiveLeaf\\(sid, st\\)").findAll(bridge).count()
            assertTrue("两处定稿都要调 advanceActiveLeaf，实际 $calls", calls >= 2)
            // handleDone 那处必须在 emitLocalMessageId 之后
            // 用实际调用点（带 stored.id），不要用函数声明：声明在更前面，会把它当起点
            val doneIdx = bridge.indexOf("emitLocalMessageId(sid, stored.id)")
            assertTrue("handleDone 里有 emitLocalMessageId(sid, stored.id)", doneIdx > 0)
            val afterDone = bridge.substring(doneIdx, minOf(bridge.length, doneIdx + 800))
            assertTrue("handleDone 路径要推进叶子", afterDone.contains("advanceActiveLeaf(sid, st)"))
        }
    
        @Test
        fun `陈旧的叶子沿唯一子链自愈`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            // 自愈必须收口在一个函数里，由所有写叶子的人口调用（打开会话 / selectBranch）
            assertTrue("必须有 healStaleLeaf", bridge.contains("private fun healStaleLeaf("))
            assertTrue(
                "applySessionActiveLeaf 必须自愈",
                bridge.contains("healStaleLeaf(sid, st, \"打开会话\")"),
            )
            assertTrue(
                "selectBranch 也必须自愈（前端的叶子会落后，会把推进过的叶子覆盖回去）",
                bridge.contains("healStaleLeaf(sid, st, \"selectBranch\")"),
            )
            assertTrue(
                "自愈判据是「唯一孩子」",
                bridge.contains("while (steps < st.history.size && childCount[cur] == 1)"),
            )
        }
    
        @Test
        fun `取上下文时也要补齐链尾`() {
            val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("必须有 branchChainWithTail", bridge.contains("private fun branchChainWithTail("))
            // 两处取链（seed 与每轮 openAIRequest）都必须用它
            val uses = Regex("branchChainWithTail\\(st\\)").findAll(bridge).count()
            assertTrue("两处取链都要走带补齐的版本，实际 $uses", uses >= 2)
            assertTrue("补齐要有日志", bridge.contains("分支链尾巴缺失，已补齐"))
        }
    }
    