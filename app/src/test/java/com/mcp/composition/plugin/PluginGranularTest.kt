package com.mcp.composition.plugin
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **插件细粒度开关**的契约。
     *
     * 起因（用户原话）：「插件入口 UI 的细粒度没法开关」。
     *
     * 原来只有「整插件启用 / 禁用」一道门控，而一个插件包带来的东西是异质的：
     * 工具、技能、MCP、面板、钩子、提示词段。插件详情页把这些逐条列出来了，
     * 却一行也点不动 —— 想「面板留着、工具别进模型工具面」只能整包关掉，面板也没了。
     */
    class PluginGranularTest {
    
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
    
        private fun manager() = src("src/main/java/com/mcp/composition/plugin/PluginManager.kt")
        private fun fragment() = src("src/main/java/com/mcp/composition/plugin/PluginManagementFragment.kt")
        private fun layout() = src("src/main/res/layout/item_plugin.xml")
            private fun granular() = src("src/main/java/com/mcp/composition/plugin/PluginGranular.kt")
    
        @Test
        fun `六类能力都能单独开关`() {
            val granular = src("src/main/java/com/mcp/composition/plugin/PluginGranular.kt")
            for (k in listOf("TOOL", "SKILL", "MCP", "PANEL", "HOOK", "PROMPT")) {
                assertTrue("缺少类别 $k", granular.contains("        $k("))
            }
            // 存的是**禁用集合**（opt-out）：默认空 = 全放行，老用户升级后行为不变。
            assertTrue("必须按禁用集合存", granular.contains("KEY_PREFIX = \"plugin_items_off_\""))
        }
    
        @Test
        fun `管理器在装载时按开关过滤`() {
            val m = manager()
            // 工具：构造之前就拦（脚本类工具 build 会做文件检查，白跑没意义）
            assertTrue("工具要门控", m.contains("PluginGranular.isAllowed(context, bundle.id, PluginGranular.Kind.TOOL, name)"))
            assertTrue("面板要门控", m.contains("PluginGranular.Kind.PANEL, spec.id"))
            assertTrue("钩子要门控", m.contains("PluginGranular.Kind.HOOK, hookKey"))
            // 提示词段：过滤必须在去重之前，否则被关掉的那份占着「首次出现」，
            // 会把另一来源的同正文段当重复丢掉 —— 表现是「越关越多」。
            val filterAt = m.indexOf("Kind.PROMPT, it.id) !in denied")
            val distinctAt = m.indexOf(".distinctBy { it.text }")
            assertTrue("提示词段过滤要存在", filterAt > 0)
            assertTrue("提示词段过滤必须在去重之前", distinctAt > 0 && filterAt < distinctAt)
        }
    
        @Test
        fun `技能来源按开关放行`() {
            val src = src("src/main/java/com/mcp/composition/plugin/PluginSkillSource.kt")
            assertTrue("技能来源要接受放行判定", src.contains("private val allowed: (String) -> Boolean = { true }"))
            assertTrue("目录列表要过滤", src.contains("?.filter { allowed(it.name) }"))
            // 按插件 id 而不是目录名：dsh 包 id 是 @scope/name，与目录名不等
            assertTrue("按 id 查开关", manager().contains("PluginGranular.isAllowed("))
            assertTrue("必须有 id 反查", manager().contains("private fun idOfDir(pluginDir: File): String"))
        }
    
        @Test
        fun `管理页不再堆第二套控制面板`() {
            // 用户原话：「怎么还有细粒度开关（关掉的项目不生效，随时可开回来）」。
            // 工具 / 技能 / 钩子 / 提示词段那一层不该长在管理页上：
            // 管理页只做装 / 启停 / 删，能力开关在能看见效果的地方点。
            val f = fragment()
            assertTrue("管理页不得再画细粒度行", !f.contains("bindGranular(holder, plugin)"))
            assertTrue("适配器不得再接清单", !f.contains("private val granularItems:"))
            assertTrue("适配器不得再接回调", !f.contains("onGranularToggle"))
            // 偏好读写保留：list_plugins 仍会如实报「哪些被单独关掉」
            assertTrue("工具层重载入口保留", src("src/main/java/com/mcp/composition/ToolRuntime.kt")
                .contains("fun setPluginItemEnabled("))
        }
    
        @Test
        fun `偏好键要翻译成垫片的三段键`() {
            // 两端格式不一样，这是「点不动」的直接原因：
            //  偏好里：slot:shell.overlay#redteam-console        （两段，人能读）
            //  垫片比：dsh-purge|shell.overlay|redteam-console    （三段）
            // 早先只拼 "pluginId|两段"，得到 dsh-purge|shell.overlay#redteam-console ——
            // 永远对不上，于是勾掉了组件还在、勾选框弹回。
            val g = granular()
            assertTrue("要有转换函数", g.contains("private fun toShimKey(pluginId: String, rawItem: String): String?"))
            assertTrue("要拆出槽位名", g.contains("val sep = slotAndId.indexOf('#')"))
            assertTrue("要拼三段", g.contains(
                "pluginId + \"|\" + slotAndId.substring(0, sep) + \"|\" + slotAndId.substring(sep + 1)",
            ))
            // 两条导出路径都必须走它，不许各自拼
            assertTrue("单插件导出走转换", g.contains("denied.mapNotNull { toShimKey(pluginId, it) }"))
            assertTrue("全量导出走转换", g.contains("toShimKey(pluginId, item)?.let { out.add(it) }"))
            // 反例：任何地方都不该再出现旧的两段拼法
            assertTrue("禁止旧的 pluginId+|+|removePrefix 拼法",
                !g.contains("pluginId + \"|\" + item.removePrefix"))
        }
    
        @Test
        fun `卸载要清掉细粒度选择`() {
            assertTrue("卸载清开关", manager().contains("PluginGranular.clear(context, bundle.id)"))
            assertTrue("孤儿记录要清", manager().contains("PluginGranular.pruneOrphans(context, loaded.keys)"))
        }
    }
    