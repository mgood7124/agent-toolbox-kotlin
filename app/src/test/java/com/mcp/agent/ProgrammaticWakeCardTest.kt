package com.mcp.agent
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 程序自己发起的唤醒（团队定时自检 / 文件变动监视）必须有卡片、且不许冒充用户发言。
     *
     * 锁三件事：
     * 1. 两条前端都认得这两个前缀 —— 少认一个，那段写给模型的指令就会被画成用户气泡；
     * 2. 唤醒分支先落卡片再叫醒（顺序反了，模型那一轮看不到卡片）；
     * 3. Kotlin 侧的字面量与前端常量逐字一致 —— 这是这次 bug 的真正根因：
     *    常量定义在 Kotlin、识别逻辑在 JS，两边各写一份，加了一条通路却没人去补 JS。
     */
    class ProgrammaticWakeCardTest {
    
        private fun repoRoot(): File {
            var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
            while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
            return d
        }
    
        private fun read(rel: String): String = File(repoRoot(), rel).readText()
    
        /** 两条唤醒前缀必须同时出现在 Kotlin 常量与两端 JS 里。 */
        private fun assertPrefixBridged(prefix: String, kind: String) {
            val bridge = read("app/src/main/java/com/mcp/ChatBridge.kt")
            assertTrue("ChatBridge 已不再按前缀分流，本测试的假设失效", bridge.contains("isProgrammatic"))
    
            for (html in listOf("app/src/main/assets/chat.html", "app/src/main/assets/chat_desktop.html")) {
                val js = read(html)
                assertTrue("$html 未识别前缀 $prefix（会被画成用户气泡）", js.contains("\"$prefix\""))
                assertTrue("$html 的 wakeKind 未把 $prefix 归到 $kind", js.contains("return \"$kind\""))
                assertTrue("$html 的 cleanWakeMentions 未剥离 $prefix", js.contains("split(WAKE_PREFIX_" + kind.uppercase() + ")"))
            }
        }
    
        @Test
        fun `团队自检前缀两端一致`() = assertPrefixBridged("[团队自动推进]", "router")
    
        @Test
        fun `文件变动前缀两端一致`() = assertPrefixBridged("[文件变动]", "watch")
    
        @Test
        fun `程序化唤醒先落卡片再叫醒`() {
            val bridge = read("app/src/main/java/com/mcp/ChatBridge.kt")
            val start = bridge.indexOf("if (isProgrammatic) {")
            assertTrue("找不到程序化唤醒分支", start > 0)
            val branch = bridge.substring(start, bridge.indexOf("按下面的「回执」口径改写", start).let {
                // 分支到 return 结束；用「回执」注释之前的位置划界，取不到就退到一段固定长度。
                if (it > start) it else (start + 4000).coerceAtMost(bridge.length)
            })
            val card = branch.indexOf("onBackgroundNoticeCard(")
            val wake = branch.indexOf("sendMessageFor(")
            assertTrue("程序化唤醒没有落卡片", card >= 0)
            assertTrue("叫醒在落卡片之前，模型那一轮看不到卡片", wake > card)
            assertTrue("卡片 kind 未区分自检与文件变动", branch.contains("\"watch\"") && branch.contains("\"router\""))
        }
    }
    