package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 插件系统「对齐 dsh 之后」的契约测试。
 *
 * 这里锁的都是**会静默退化**的点：改回默认启用、内置插件被当成可写、卸载忘了先判内置、
 * 提示词段只接了一条链、英文字符串漏了几个 key —— 这些都不会让编译失败，
 * 只会让行为悄悄退回旧版本。与 `MemoryPromptGuideTest` 的源码契约测试同一思路：
 * 没有 Robolectric 时，用源码断言守住「有没有接上」。
 */
class PluginAlignmentTest {

    /**
     * 读仓库里的文件。
     *
     * 单测的工作目录可能是 `app/`（Gradle 模块目录）也可能是仓库根，两种都要能命中；
     * 因此从当前目录向上找三层，逐层拼相对路径尝试。
     */
    private fun read(rel: String, vararg candidates: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(4).toList()
        val relatives = candidates.toList() + listOf(rel, "app/$rel")
        for (base in bases) {
            for (r in relatives) {
                val f = File(base, r)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到文件：$rel（基准 $bases）")
    }

    private fun managerFile() = read("src/main/java/com/mcp/composition/plugin/PluginManager.kt")

    private fun toolsFile() = read("src/main/java/com/mcp/composition/plugin/PluginTools.kt")

    @Test
    fun `用户插件默认禁用，内置插件显式放行`() {
        val src = managerFile()
        assertTrue(
            "PluginPrefs.isEnabled 的默认值必须是 false（导入 ≠ 授权）",
            src.contains("defaultEnabled: Boolean = false")
        )
        assertTrue(
            "discoverAndLoad 必须按 builtin 决定默认值，而不是一律 true",
            src.contains("PluginPrefs.isEnabled(context, bundle.id, builtin)")
        )
        assertTrue(
            "必须保留 v1 → v2 迁移：老用户升级不能静默失效",
            src.contains("fun ensureV2Migration(") &&
                src.contains("plugin_prefs_v2_migrated")
        )
        assertTrue(
            "迁移必须在构造时完成：SkillRepository 的扫描早于 discoverAndLoad，晚一步会漏掉老插件的技能",
            src.contains("PluginPrefs.ensureV2Migration(context, scanPluginIds())")
        )
    }

    @Test
    fun `内置插件不可写、不可卸载`() {
        val manager = managerFile()
        val uninstall = manager.substring(
            manager.indexOf("fun uninstall(id: String): Boolean"),
            manager.indexOf("// ───────────────────────────── 加载", manager.indexOf("fun uninstall(id: String): Boolean")),
        )
        assertTrue("uninstall 必须先判内置（内置只能禁用）", uninstall.contains("if (isBuiltin(id))"))

        val tools = toolsFile()
        val write = tools.substring(
            tools.indexOf("private fun writePluginFile("),
            tools.indexOf("LogStore.i(\"PLUGIN\", \"模型写入插件文件"),
        )
        assertTrue(
            "write_plugin_file 必须用 isBuiltin 判来源：内置已解包成真目录，isDirectory 分不出来",
            write.contains("rt.pluginManager.isBuiltin(id)")
        )
        assertTrue(
            "write_plugin_file 不应再以 !root.isDirectory 作为「内置只读」的判据",
            !write.contains("if (!root.isDirectory)")
        )
    }

    @Test
    fun `模型不能给自己授权`() {
        val names = Regex("""tool\("(plugin_[a-z_]+|list_plugins|inspect_plugin|write_plugin_file|reload_plugins)"\)""")
            .findAll(toolsFile()).map { it.groupValues[1] }.toSet()
        assertEquals(
            "模型侧插件工具只能是 list / inspect / write / reload（启用与卸载必须留给真人）",
            setOf("list_plugins", "inspect_plugin", "write_plugin_file", "reload_plugins"),
            names,
        )
        assertTrue(
            "PluginTools 不应调用 setEnabled / PluginPrefs 写入",
            !toolsFile().contains("PluginPrefs.setEnabled") && !toolsFile().contains("setPluginEnabled")
        )
    }

    @Test
    fun `两条提示词链都接上插件段`() {
        val composer = read(
            "src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt",
        )
        val config = read(
            "src/main/kotlin/com/mcp/core/prompt/PromptBlockConfig.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/PromptBlockConfig.kt",
        )
        assertTrue("PromptBlockId 必须有 PLUGIN 常量", config.contains("val PLUGIN = PromptBlockId"))
        assertTrue(
            "DeepSeek 身份段必须产出 PLUGIN 分块",
            composer.contains("blocks.section(PromptBlockId.PLUGIN, pluginText")
        )
        // OpenAI 链的插件段已改由易变段承载（ChatBridge 的 plugin_sections）：
        // 插件启停会改 system → 整段前缀失去缓存（实测 99.9% → 接近 0）。
        // 所以这里断言「两条链都接上插件段」改为：DeepSeek 链在 composer，OpenAI 链在 ChatBridge。
        val bridge = read(
            "src/main/java/com/mcp/ChatBridge.kt",
            "app/src/main/java/com/mcp/ChatBridge.kt",
        )
        assertTrue(
            "OpenAI 链的插件段必须走易变段（plugin_sections）",
            bridge.contains("\"plugin_sections\"") &&
                bridge.contains("pluginSectionTextForVolatile()")
        )
        // 断言要限定在 OpenAI 的 system 函数体内（DeepSeek 链仍用 pluginSectionText）。
        val openAiStart = composer.indexOf("fun composeOpenAiSystemContent")
        assertTrue("应有 composeOpenAiSystemContent", openAiStart >= 0)
        val openAiBody = composer.substring(openAiStart, minOf(composer.length, openAiStart + 12000))
        assertTrue(
            "OpenAI system 不得再含插件说明（否则启停插件会使整段前缀失效）",
            !openAiBody.contains("pluginSectionText") && !openAiBody.contains("PluginPromptBinding.registeredSections()")
        )
    }

    @Test
    fun `插件说明只列已启用且有内容的插件`() {
        val src = managerFile()
        val start = src.indexOf("fun promptSection(): String")
        assertTrue("应有 promptSection", start >= 0)
        val block = src.substring(start, start + 1600)
        assertTrue("必须跳过未启用插件", block.contains("if (!isEnabled(bundle.id)) continue"))
        // 条件里多了 notes：插件**只写了使用约定**、没声明任何工具时，那一行仍然要出现 ——
        // 约定本身就是产物（红队插件就是靠它约束「先 preflight、口径别改」）。
        assertTrue(
            "没有工具 / 技能 / MCP / 约定的插件不该占一行",
            block.contains(
                "if (toolNames.isEmpty() && skills.isEmpty() && mcp.isEmpty() && notes.isEmpty()) continue",
            )
        )
        assertTrue("插件自带的说明必须拼进去", block.contains("promptNotesOf(bundle)"))
    }

    @Test
    fun `禁用插件不留下技能`() {
        val manager = managerFile()
        assertTrue(
            "skillSources 必须按插件启用状态过滤（否则禁用插件后脚本工具仍在）",
            manager.contains(".filter { isSkillDirEnabled(it) }")
        )
        val runtime = read("src/main/java/com/mcp/composition/ToolRuntime.kt")
        assertTrue(
            "组合根必须把目录判定接到 core 的 PluginSkillScope",
            runtime.contains("PluginSkillScope.isDirEnabled = { dir -> pluginManager.isSkillDirEnabled(dir) }")
        )
        assertTrue(
            "导入 / 启停 / 卸载后必须重扫技能：新插件的技能不能等重启",
            runtime.contains("extraSourcesProvider = { pluginManager.skillSources() }") &&
                runtime.contains("runCatching { skillManager.reloadAll() }")
        )
    }

    @Test
    fun `插件页中英文资源 key 一一对应`() {
        fun keys(path: String): Set<String> = Regex("""<string name="(plugin_[^"]+)"""")
            .findAll(read(path))
            .map { it.groupValues[1] }
            .toSet()

        val zh = keys("src/main/res/values/strings.xml")
        val en = keys("src/main/res/values-en/strings.xml")
        assertTrue("中文插件文案不应为空", zh.size > 20)
        assertEquals("英文资源缺或多出 key（缺的会静默回退中文）", zh, en)
    }

    @Test
    fun `插件页引用的字符串都已定义`() {
        val zh = Regex("""<string name="(plugin_[^"]+)"""")
            .findAll(read("src/main/res/values/strings.xml"))
            .map { it.groupValues[1] }
            .toSet()
        val used = Regex("""R\.string\.(plugin_[a-z0-9_]+)""")
            .findAll(read("src/main/java/com/mcp/composition/plugin/PluginManagementFragment.kt"))
            .map { it.groupValues[1] }
            .toSet()
        val missing = used - zh
        assertTrue("插件页引用了未定义的字符串：$missing", missing.isEmpty())
    }

    @Test
    fun `钩子能力必须走真人授权，且启用弹窗显式提示`() {
        val manager = managerFile()
        // 1) 钩子只能在「已启用」分支里挂载：与工具注册同一道门控，不能绕开授权。
        assertTrue(
            "discoverAndLoad 的启用分支必须调用 registerHooks",
            manager.contains("registerHooks(bundle, dir)")
        )
        // 2) 禁用必须摘掉钩子，否则「插件已禁用、却还在拦截工具」。
        //    钩子的撤销动作现在挂在插件账本上（registry.addEffect），禁用 = registry.unregister(id)
        //    = 账本 release —— 所以这一条要同时锁住「走 unregister」和「钩子确实进了账本」。
        assertTrue(
            "setEnabled(false) 必须经 registry.unregister 释放账本（钩子随之撤销）",
            manager.contains("registry.unregister(id)")
        )
        assertTrue(
            "钩子的撤销动作必须登记进插件账本，否则禁用后仍在拦截工具",
            manager.contains("registry.addEffect(bundle.id) { undos.forEach")
        )
        // 3) 启用前的确认弹窗要提到钩子（这是用户唯一的拦截点）。
        val fragment = read("src/main/java/com/mcp/composition/plugin/PluginManagementFragment.kt")
        assertTrue(
            "启用确认弹窗必须提示钩子风险",
            fragment.contains("R.string.plugin_enable_hook_warning")
        )
        // 4) 详情页要能看到拦截范围。
        assertTrue(
            "详情页必须展示钩子数量与拦截目标",
            fragment.contains("R.string.plugin_detail_hooks")
        )
    }
}
