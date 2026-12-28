package com.mcp.ptc

    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File

    /**
     * 网页资源（chat.html / chat_desktop.html）的**文档结构完整性**契约。
     *
     * 为什么需要它：chat.html 曾出现「文件尾部被追加了一整份从第 2294 行到结尾的副本」，
     * 挂在 `</html>` 之后。浏览器把 `</html>` 之后的内容当作堕落的正文文本渲染，
     * 于是文件里那段 `/* 槽位容器不能建 fixed 包含块 … */` 的注释连同 CSS 规则
     * 原样铺在了聊天页上（用户看到「新会话」下面全是 position: fixed 的代码）。
     *
     * 这类问题的特点是**编译通过、JS 不报错、肉眼不打开页面就发现不了**，
     * 而 git diff 只会说「加了 8000 多行」，看不出是重复。
     * 所以这里锁三件事：
     *   1. 文档只有一个 `</html>` / `<body` —— 多出来必是尾部重复副本；
     *   2. `</html>` 之后不允许再有非空白内容；
     *   3. 除 script/style 外，不允许出现长裸文本节点（>120 字的游离文本 = CSS/JS 泄漏到正文）。
     */
    class HtmlDocumentIntegrityTest {

        private val pages = listOf(
            "chat.html",
            "chat_desktop.html",
            "browser_home.html",
            "md_viewer.html",
            "pages/plugin-panels.html",
            "pages/plugin-ui.html"
        )

        private fun asset(name: String): String {
            val candidates = listOf(File("src/main/assets/$name"), File("../app/src/main/assets/$name"))
            val f = candidates.firstOrNull { it.exists() }
                ?: error("找不到资源 " + name + "（尝试过: " + candidates.joinToString { it.path } + "）")
            return f.readText().replace("\r\n", "\n")
        }

        @Test
        fun `每份网页只有一个文档外壳`() {
            for (name in pages) {
                val src = asset(name)
                val ends = Regex("</html\\s*>", RegexOption.IGNORE_CASE).findAll(src).count()
                val bodies = Regex("<body\\b", RegexOption.IGNORE_CASE).findAll(src).count()
                assertTrue("$name 有 $ends 个 </html>（应为 1）—— 尾部可能被追加了重复副本", ends == 1)
                assertTrue("$name 有 $bodies 个 <body（应为 1）", bodies == 1)
            }
        }

        @Test
        fun `html 结束标签之后不允许再有内容`() {
            for (name in pages) {
                val src = asset(name)
                val m = Regex("</html\\s*>", RegexOption.IGNORE_CASE).find(src)
                assertTrue("$name 缺少 </html>", m != null)
                val rest = src.substring(m!!.range.last + 1).trim()
                assertTrue(
                    "$name 在 </html> 之后还有 " + rest.length + " 个字符：" +
                        rest.take(60).replace("\n", " ") + " —— 这些会被浏览器当正文渲染",
                    rest.isEmpty()
                )
            }
        }

        @Test
        fun `正文里不出现长裸文本节点`() {
            for (name in pages) {
                val src = asset(name)
                // 去掉 script / style 整块，再去掉所有标签，剩下的就是「裸文本」
                val noBlocks = Regex("<script\\b[\\s\\S]*?</script\\s*>", RegexOption.IGNORE_CASE)
                    .replace(Regex("<style\\b[\\s\\S]*?</style\\s*>", RegexOption.IGNORE_CASE).replace(src, " "), " ")
                val text = Regex("<[^>]*>").replace(noBlocks, "\n")
                val long = text.split("\n")
                    .map { it.trim() }
                    .filter { it.length > 120 }
                assertTrue(
                    "$name 出现 " + long.size + " 段长裸文本（CSS/JS 泄漏到正文）：" +
                        (long.firstOrNull()?.take(80) ?: ""),
                    long.isEmpty()
                )
            }
        }
    }
