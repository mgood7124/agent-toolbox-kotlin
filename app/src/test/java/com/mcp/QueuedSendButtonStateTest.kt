package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 排队消息发出后「有用户气泡、按钮却不切停止、也没有正文」的回归测试。
     *
     * 现场：会话里排队的消息在本轮结束时由原生端 drainNextTurn 自动发出 ——
     * 它先补一条 user_bubble，再**同步**推进新一轮。WebView 的 evaluateJavascript 按序执行，
     * 于是上一轮的 done 会在这条 user_bubble 已经置起 busy 之后才被处理。
     *
     * 原先 done 分支用 `roundEndedHere = lastRoundSelfSent || !busy` 判定「本轮结束」，
     * 迟到的 done 在上一轮由别端/原生推进（本端没置 lastRoundSelfSent）时就会把新轮的 busy
     * 复位、按钮从「停止」改回「发送」，并把 streamFinished 置回 true 把下一轮正文当迟到丢弃：
     * 界面就只剩一个孤零零的用户气泡。
     *
     * 规则（两端 chat.html / chat_desktop.html 都要守）：
     *  1) 本轮是否结束只看本端的轮次标记，不再拿全局 busy 当依据；
     *  2) user_bubble / 别端流接管时把布尔复位改成置位，保证「接管的那一轮」最后能收尾；
     *  3) 收工标记按「本端是否还在收一条流」决定，别把在跑的那轮后续事件丢进闸门。
     */
    class QueuedSendButtonStateTest {
    
        private fun src(rel: String): String {
            val candidates = listOf(File(rel), File("../app/" + rel))
            val f = candidates.firstOrNull { it.exists() }
                ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
            return f.readText().replace("\r\n", "\n")
        }
    
        private val pages = listOf("src/main/assets/chat.html", "src/main/assets/chat_desktop.html")
    
        @Test
        fun `两端 user_bubble 都要区分本端在收的轮次`() {
        // 同一条 user_bubble 会在两端各到一次（同设备重进页面后在收流）。
        // 若在「本端正在收的这一轮」上改写轮次标记/重放上一条消息，收尾就会错位：
        // 要么永远停在生成中，要么第一条回复被第二条顶掉。
        for (name in pages) {
            val html = src(name)
            assertTrue(
                "$name 的 user_bubble 未在置位前记录「本端是否已在收流」",
                html.contains("const hadLiveStream = streamActive || busy || !streamFinished;")
            )
            assertTrue(
                "$name 的 user_bubble 未把「本端正在收的轮次」排除在建气泡之外",
                html.contains("if (!canBuildBubble) return;") || html.contains("if (!canBuildBubble) {")
            )
        }
    }

    @org.junit.Test
    fun `迟到 done 不得按全局 busy 判定本轮结束`() {
            for (name in pages) {
                val html = src(name)
                assertTrue(
                    "$name 的 done/user_bubble 仍在用 busy 推断本轮是否结束（排队消息出队的新轮会被误收尾）",
                    !html.contains("const roundEndedHere = lastRoundSelfSent || !busy;")
                )
                // 判据后半段可以是 streamActive（旧）也可以是 wasStreamingAtTerminal（新）。
                //
                // 新版取快照是因为终态事件开头就把 streamActive 置 false了，
                // 现值永远不成立 —— 那时候相当于只看 lastRoundSelfSent，一旦它为 false就永不收尾。
                // 所以这条不变量本身（不能用 !busy）保持，只是允许快照名。
                val usesTerminalSnapshot =
                    html.contains("roundEndedHere = lastRoundSelfSent || wasStreamingAtTerminal;") ||
                        html.contains("const roundEndedHere = lastRoundSelfSent || streamActive;") ||
                        (html.contains("let roundEndedHere = false;") &&
                            html.contains("roundEndedHere = lastRoundSelfSent || streamActive;"))
                assertTrue(
                    "$name 缺少按本端轮次标记判定本轮结束（手机端分支内 const；桌面端两条分支共用、声明提到函数级）",
                    usesTerminalSnapshot,
                )
            }
        }
    
        @Test
        fun `排队消息出队后按钮要切到停止`() {
            val mobile = src("src/main/assets/chat.html")
            // 上一轮 done 迟到时本端既无 busy 也无 currentAi，user_bubble 也必须把本轮接管过来
            assertTrue(
                "chat.html 的 user_bubble 未在「done 迟到、本端未接管」时把本轮按生成中置位",
                // 判据允许两种写法：
                //  · 只认 prevSettled（旧）—— 排队轮出队时 prevSettled=false，会永久挡住气泡
                //    （真机 11:11:30 / 11:11:42 两次都卡在这里）；
                //  · prevSettled 或「界面上还没有同一条正文的气泡」（新）—— 排队轮能建，
                //    重复投递仍然拦住。
                (mobile.contains("const canBuildBubble = historyLoaded && prevSettled;") ||
                    mobile.contains("const canBuildBubble = historyLoaded && (prevSettled || !duplicateBubble);")) &&
                    mobile.contains("if (canBuildBubble) {")
            )
            val at = mobile.indexOf("if (canBuildBubble) {")
            assertTrue("chat.html 缺少 user_bubble 接管分支", at > 0)
            assertTrue(
                "chat.html 的 user_bubble 分支未把按钮切成停止",
                // 图标化之后按钮不再是文字节点，状态统一走 setSendMode（data-mode）；
                // 这里经 syncSendBtnLabel 分派：输入框已清空 → stop，还留着下一句 → send（插话）。
                mobile.substring(at, minOf(mobile.length, at + 400)).contains("syncSendBtnLabel();")
            )
        }
    
        @Test
        fun `接管别端流的一轮必须能收尾`() {
            // 反过来：接管时若把轮次标记置成 false，这条流结束时不会收尾 → 界面僵在「生成中」
            for (name in pages) {
                val html = src(name)
                val at = html.indexOf("if (!busy && !streamActive) {")
                assertTrue("$name 找不到别端流接管分支", at > 0)
                val body = html.substring(at, minOf(html.length, at + 400))
                assertTrue(
                    "$name 的别端流接管未置位轮次标记（该轮永远收不了尾）",
                    body.contains("lastRoundSelfSent = true;")
                )
                assertTrue(
                    "$name 的别端流接管仍在复位轮次标记",
                    !body.contains("lastRoundSelfSent = false;")
                )
            }
        }
    
        @Test
        fun `收工标记要跟着正在跑的流走`() {
            val mobile = src("src/main/assets/chat.html")
            assertTrue(
                "chat.html 的 done 分支未按流状态置收工标记（会把在跑的下一轮事件丢进闸门）",
                mobile.contains("streamFinished = roundEndedHere ? true : !streamActive;")
            )
            val desktop = src("src/main/assets/chat_desktop.html")
            assertTrue(
                "chat_desktop.html 本轮结束时未保住另一条在跑的流",
                desktop.contains("streamFinished = !streamActive;")
            )
        }
    
        @org.junit.Test
        fun `别端建气泡不能被 busy 挡住`() {
            // 调度方先把该流按「生成中」接管（必然置 busy），再调建气泡；若函数里用 busy 判空，
            // 气泡永远建不出来 —— 正文没处落，界面只剩用户气泡。
            for (name in pages) {
                val html = src(name)
                val at = html.indexOf("function attachForeignStreamBubble()")
                assertTrue("$name 缺少 attachForeignStreamBubble", at >= 0)
                val body = html.substring(at, minOf(html.length, at + 700))
                assertTrue(
                    "$name 的 attachForeignStreamBubble 仍在用 busy 拦截（会挡掉自己刚接管的那条流）",
                    !body.contains("if (busy) return;")
                )
                assertTrue(
                    "$name 的 attachForeignStreamBubble 应以 currentAi 判空",
                    body.contains("if (currentAi) return;")
                )
            }
        }
    
        @org.junit.Test
        fun `桌面端不得引用未定义变量`() {
            // 桌面端没有 readOnlyMode（那是手机端子 Agent 只读态）；直接用会 ReferenceError，
            // 而该异常发生在事件处理链里，被 try/catch 吞掉 —— 按钮切换与消息渲染整段中断。
            val desktop = src("src/main/assets/chat_desktop.html")
            assertTrue(
                "chat_desktop.html 直接引用了 readOnlyMode（必抛 ReferenceError）",
                !desktop.contains("inputEl.disabled = readOnlyMode;")
            )
        }
    
        @org.junit.Test
        fun `轮次变量要在函数级声明`() {
            // 两条分支（终态 / 正文）共用 roundEndedHere：只声明在终态分支里，正文分支一用就抛错。
            val desktop = src("src/main/assets/chat_desktop.html")
            val decl = desktop.indexOf("let roundEndedHere = false;")
            val useInContent = desktop.indexOf("if (roundEndedHere) {", desktop.indexOf("} else if (event === \"done\") {"))
            assertTrue("chat_desktop.html 缺少函数级 roundEndedHere 声明", decl > 0)
            assertTrue(
                "chat_desktop.html 的 roundEndedHere 声明位置在正文分支之后（作用域不到）",
                useInContent < 0 || decl < useInContent
            )
        }
    
        @org.junit.Test
        fun `插话并入本轮时要渲染气泡`() {
            // 插话（steer）是真实进了模型上下文的用户发言，界面上必须看得见；
            // 但它不进历史树，所以只能建「不参与建树」的独立气泡。
            for (name in pages) {
                val html = src(name)
                assertTrue(
                    "$name 缺少插话气泡分支（anchor_attached）",
                    html.contains("if (event === \"user_bubble\" && data && data.anchor_attached) {")
                )
                assertTrue("$name 缺少 addSteerBubble 实现", html.contains("function addSteerBubble(text) {"))
                val at = html.indexOf("function addSteerBubble(text) {")
                val body = html.substring(at, minOf(html.length, at + 700))
                assertTrue(
                    "$name 的插话气泡不能进消息注册表（会污染建树、冒出分支数）",
                    !body.contains("messages.push(") && !body.contains("dataset.regIdx")
                )
            }
            val native = src("src/main/java/com/mcp/ChatBridge.kt")
            assertTrue(
                "原生端插话并入本轮时未补推 user_bubble",
                native.contains("\"user_bubble\"") && native.contains(".put(\"anchor_attached\", true)")
            )
        }
    }
    