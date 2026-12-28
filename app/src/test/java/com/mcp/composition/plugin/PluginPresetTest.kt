package com.mcp.composition.plugin

import com.mcp.preset.Preset
import com.mcp.preset.PresetManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「预设可以由插件注册」这条链路的不变量。
 *
 * 现状背景：[PresetManager] 原本只有注册没有卸载，插件自带预设一旦注册就再也拿不掉，
 * 用户禁用插件后列表里还留着一个选中就炸的预设。这里锁四件事：
 *
 *  - 注册后可见、撤销后消失；
 *  - 撤销**幂等**（重复禁用插件不能抛，也不能把别人的预设一起删掉）；
 *  - 插件注册的 id 必须带 `plugin.` 前缀，否则拒绝（不许抢占内建命名空间）；
 *  - 插件管理器把注册动作接进 [PluginRegistry] 账本（禁用 = 账本回放 = 预设消失）。
 */
class PluginPresetTest {

    /** 测试里注册过的 id 一律在这里清掉：PresetManager 是全局 object，用例之间会互相污染。 */
    private val touched = mutableListOf<String>()

    private fun register(id: String, name: String = "插件预设"): Boolean {
        touched.add(id)
        return PresetManager.registerPlugin(Preset(id = id, name = name))
    }

    @After
    fun cleanup() {
        for (id in touched) PresetManager.unregister(id)
        touched.clear()
    }

    @Test
    fun `插件预设注册后可见，撤销后消失`() {
        assertTrue(register("plugin.redteam", "红队模式"))
        assertNotNull("注册后应能按 id 取到", PresetManager.get("plugin.redteam"))
        assertEquals("红队模式", PresetManager.get("plugin.redteam")?.name)
        assertTrue(PresetManager.names().contains("plugin.redteam"))
        assertTrue("应标记为插件来源", PresetManager.isPluginOwned("plugin.redteam"))

        assertTrue("撤销应返回 true", PresetManager.unregister("plugin.redteam"))
        assertNull("撤销后不应再取到", PresetManager.get("plugin.redteam"))
        assertFalse(PresetManager.names().contains("plugin.redteam"))
        assertFalse(PresetManager.isPluginOwned("plugin.redteam"))
    }

    @Test
    fun `重复撤销不抛且不影响内建预设`() {
        assertTrue(register("plugin.once"))
        assertTrue(PresetManager.unregister("plugin.once"))
        // 幂等：插件被禁用两次、或卸载时再撤一次，都不能抛。
        assertFalse("第二次撤销应返回 false", PresetManager.unregister("plugin.once"))
        assertFalse(PresetManager.unregister("plugin.once"))

        // 内建预设不在 pluginOwned 里，插件撤不到它们。
        PresetManager.register(Preset(id = "full", name = "完整模式"))
        assertFalse("内建预设不属于插件，撤销应被拒绝", PresetManager.unregister("full"))
        assertNotNull("内建预设不能被插件的撤销路径删掉", PresetManager.get("full"))
    }

    @Test
    fun `没有 plugin 前缀的预设被拒绝`() {
        // 抢占内建 id：必须拒绝，否则插件能把内建 `minimal` 顶掉，用户以为自己还在极简模式。
        assertFalse(register("minimal", "假极简"))
        assertFalse("缺前缀一律拒绝", PresetManager.isPluginOwned("minimal"))
        assertFalse(register("plugin", "只有前缀本身"))
    }

    @Test
    fun `能力声明只声明预设 id，本体仍走插件目录的 json`() {
        val cap = PluginCapability.fromJsonText(
            """
            {"presets":["plugin.redteam","plugin.audit", 42]}
            """.trimIndent()
        )
        assertNotNull(cap)
        // 非字符串项被跳过，不影响其余项（一个写错的项不该让整段作废）。
        assertEquals(listOf("plugin.redteam", "plugin.audit"), cap!!.presets)
        assertTrue("缺省为空列表", PluginCapability.fromJsonText("{}")!!.presets.isEmpty())
    }

    @Test
    fun `插件管理器把预设注册挂到账本，并强制前缀`() {
        val manager = read("src/main/java/com/mcp/composition/plugin/PluginManager.kt")
        // 只在「已启用」的两条激活路径里注册（与工具/钩子同一道门控）。
        assertTrue(
            "全量扫描路径必须注册预设",
            manager.contains("registerPresets(bundle.id, dir, bundle.capabilities.values.flatMap { it.presets })")
        )
        assertTrue(
            "启停路径必须注册预设",
            manager.contains("registerPresets(id, root, bundle.capabilities.values.flatMap { it.presets })")
        )
        // 撤销不另写一套：注册时把撤销动作登记进插件账本，禁用 = registry.unregister = 账本回放。
        assertTrue(
            "预设的撤销必须登记进插件账本",
            manager.contains("registry.addEffect(id) {")
        )
        assertTrue(
            "撤销里必须调 PresetManager.unregister",
            manager.contains("com.mcp.preset.PresetManager.unregister(pid)")
        )
        // 前缀纪律落在注册函数里，且缺前缀只记录不抛（不阻断插件加载）。
        assertTrue(
            "注册前必须校验 plugin. 前缀",
            manager.contains("if (!pid.startsWith(prefix)) {")
        )
        assertTrue(
            "缺前缀应记一条错误而不是抛异常",
            manager.contains("前缀，已跳过")
        )
        // 声明是契约：文件里的 id 只是副本，一律以声明 id 为准。
        assertTrue(
            "应以能力声明里的 id 覆盖文件里的 id",
            manager.contains("registerPlugin(parsed.canonicalized().copy(id = pid))")
        )
    }

    /**
     * 读仓库里的源文件。
     *
     * 单测工作目录可能是 app/（Gradle 模块目录）也可能是仓库根，两边都要能命中：
     * 从当前目录向上找四层，逐层拼相对路径试（与 PluginAlignmentTest 同一套写法）。
     */
    private fun read(rel: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(4).toList()
        for (base in bases) {
            for (r in listOf("app/" + rel, rel)) {
                val f = File(base, r)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到文件：" + rel + "（基准 " + bases + "）")
    }
}
