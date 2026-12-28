package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 设置页字号层级的契约测试（读源码做断言）。
     *
     * 病根：注释被误用成「卡片副标题」。`SettingsCardSubtitle` 是**并列设置块的小标题**
     * （15sp + bold + 最亮正文色），而「同时运行的子 Agent 数上限，0 = 不限制…」这种
     * 三行长句是**注释**，本该用 `SettingsHint`（13sp + 次级色 + 不粗）。误用之后
     * 注释比它解释的标签还大还粗，整页看上去像一堵粗体墙 —— 用户的原话是
     * 「明明只是注释而已」。
     *
     * 这里用「字符串长度」把语义钉死：标题类样式只允许短标签，长句只能是 Hint。
     * 阈值按当前最长合法文本留了余量，改动时若真需要更长的标题，请同步调整阈值
     * 并说明理由，而不是绕过测试。
     */
    class SettingsTypographyTest {
    
        private fun src(rel: String): String {
            val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
            val f = candidates.firstOrNull { it.exists() }
                ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
            return f.readText().replace("\r\n", "\n")
        }
    
        /** strings.xml 的 name → 文本。 */
        private val strings: Map<String, String> by lazy {
            val out = HashMap<String, String>()
            val re = Regex("<string name=\"([^\"]+)\">([\\s\\S]*?)</string>")
            re.findAll(src("src/main/res/values/strings.xml")).forEach { out[it.groupValues[1]] = it.groupValues[2] }
            out
        }
    
        private fun cardFiles(): List<File> {
            val dirs = listOf(File("src/main/res/layout"), File("../app/src/main/res/layout"))
            val dir = dirs.firstOrNull { it.isDirectory } ?: error("找不到 layout 目录")
            return dir.listFiles { f -> f.name.startsWith("settings_card_") && f.name.endsWith(".xml") }
                ?.sortedBy { it.name } ?: emptyList()
        }
    
        /**
         * 每个 TextView 的 style → 它绑定的字符串。
         *
         * 用「style 行之后最近的 android:text」做配对：仓库里这是唯一稳定的写法
         * （所有 TextView 都是先 style、再若干属性、再 text）。
         */
        private fun styledTexts(file: File): List<Triple<String, String, String>> {
            val lines = file.readText().replace("\r\n", "\n").split("\n")
            val out = ArrayList<Triple<String, String, String>>()
            for ((i, line) in lines.withIndex()) {
                val m = Regex("style=\"@style/(Settings[A-Za-z]+)\"").find(line) ?: continue
                val style = m.groupValues[1]
                if (style == "SettingsCard") continue
                var key: String? = null
                for (k in i until minOf(i + 5, lines.size)) {
                    val tm = Regex("android:text=\"@string/([^\"]+)\"").find(lines[k]) ?: continue
                    key = tm.groupValues[1]
                    break
                }
                val id = key ?: continue
                out.add(Triple(style, id, strings[id] ?: ""))
            }
            return out
        }
    
        /** 标题类样式允许的最大字符数（中文按 1 个字符算，含全角标点）。 */
        private val titleLimit = 24
        private val labelLimit = 48
    
        @Test
        fun `标题类样式不得承载长句注释`() {
            val violations = ArrayList<String>()
            for (f in cardFiles()) {
                for ((style, key, text) in styledTexts(f)) {
                    val limit = when (style) {
                        "SettingsCardTitle", "SettingsCardSubtitle" -> titleLimit
                        "SettingsRowLabel" -> labelLimit
                        else -> continue
                    }
                    if (text.length > limit) {
                        violations.add(f.name + " · " + style + " · " + key + "（" + text.length + " 字）")
                    }
                }
            }
            assertTrue(
                "下列文本是说明/注释，应改用 @style/SettingsHint（13sp、次级色、不粗），" +
                    "而不是塞进标题类样式——注释比标签更大更粗时整页会糊成一片：\n" +
                    violations.joinToString("\n"),
                violations.isEmpty()
            )
        }
    
        @Test
        fun `长注释必须使用 SettingsHint`() {
            // 反向：长文本出现在某些卡片里却没有一条 Hint，说明它被写死成别的样式
            val missing = ArrayList<String>()
            for (f in cardFiles()) {
                val texts = styledTexts(f)
                val longTexts = texts.filter { it.third.length > 40 }
                if (longTexts.isEmpty()) continue
                val hasHint = texts.any { it.first == "SettingsHint" || it.first == "SettingsMicroHint" }
                if (!hasHint) missing.add(f.name + "（长文本 " + longTexts.size + " 条但无 Hint）")
            }
            assertTrue("含长说明的卡片必须至少有一条 SettingsHint：" + missing.joinToString("、"), missing.isEmpty())
        }
    
        @Test
        fun `字号层级单调递减`() {
            val styles = src("src/main/res/values/settings_styles.xml")
            fun size(name: String): Float {
                val body = Regex("<style name=\"" + name + "\"[^>]*>([\\s\\S]*?)</style>").find(styles)?.groupValues?.get(1)
                    ?: error("找不到样式 " + name)
                val sp = Regex("<item name=\"android:textSize\">([0-9.]+)sp</item>").find(body)?.groupValues?.get(1)
                    ?: error(name + " 没有 textSize（层级无法比较）")
                return sp.toFloat()
            }
            val title = size("SettingsCardTitle")
            val subtitle = size("SettingsCardSubtitle")
            val label = size("SettingsRowLabel")
            val hint = size("SettingsHint")
            val micro = size("SettingsMicroHint")
            // 层级必须严格递减：标题 > 副标题 = 标签 > 注释 > 脚注
            assertTrue("卡片标题($title) 必须大于副标题($subtitle)", title > subtitle)
            assertTrue("副标题/标签($subtitle/$label) 必须大于注释($hint)——否则注释看着比正文还重", subtitle > hint)
            assertTrue("行标签($label) 必须大于注释($hint)", label > hint)
            assertTrue("注释($hint) 必须大于脚注($micro)", hint > micro)
        }
    }
    