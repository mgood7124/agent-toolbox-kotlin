package com.mcp.composition.plugin

import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.Toolbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 防漂移：预设重扫**必须**把插件工具补回 Toolbox。
 *
 * 背景（真机事故）：PresetRuntime.applyToolFilter 会先清空整个 Toolbox，然后只补回
 * catalog 内置工具 / 技能脚本 / 远程 MCP —— 插件被漏掉。启动时「先注册插件、再应用预设」
 * 的顺序正好把它洗掉：list_plugins 照样报「已注册 27 个」，模型那边 tools.xxx 全是 undefined。
 *
 * 这里的断言分两类：
 *  - **行为**：真跑 PluginRegistry（门控用假实现），锁住「补回」与「门控」「注销」的语义；
 *  - **源码**：PresetRuntime 那一侧没法在 JVM 里跑（它要 Context），只能钉住调用点。
 */
class PluginRegistryReregisterTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val presetRuntime by lazy { src("app/src/main/java/com/mcp/preset/PresetRuntime.kt") }

    private fun def(name: String): ToolDef = ToolDef(name, name, handler = { "ok" })

    private class Gate(
        var off: Set<String> = emptySet(),
        var blocked: Set<String> = emptySet(),
    ) : PluginToolGate {
        override fun toolEnabled(toolName: String): Boolean = toolName !in off
        override fun presetAllows(toolName: String): Boolean = toolName !in blocked
    }

    @Test
    fun `补回时仍过工具开关与预设白名单`() {
        val toolbox = Toolbox()
        val gate = Gate(off = setOf("demo_off"), blocked = setOf("demo_blocked"))
        val registry = PluginRegistry(toolbox, gate)
        registry.register("p", listOf(def("demo_ok"), def("demo_off"), def("demo_blocked")))
        assertEquals(listOf("demo_ok"), toolbox.names())

        // 两个开关都放开之后，补回必须把它们一起带回来（声明表要记得住被门控挡掉的工具）。
        gate.off = emptySet()
        gate.blocked = emptySet()
        // 返回值是补完之后的插件工具总数（见 reregisterAll 的注释）。
        assertEquals(3, registry.reregisterAll())
        assertEquals(listOf("demo_ok", "demo_off", "demo_blocked"), toolbox.names())
    }

    @Test
    fun `预设重扫会补回插件工具`() {
        assertEquals(
            "applyToolFilter 清空 Toolbox 后必须把插件也补回来，否则每次应用预设插件工具都会消失",
            true,
            presetRuntime.contains("runtime.pluginRegistry.reregisterAll()"),
        )
    }

    @Test
    fun `注销会连声明一起清掉`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, Gate())
        registry.register("p", listOf(def("demo_a")))
        registry.unregister("p")

        // 声明若留着，下一次预设重扫会把已禁用/已卸载的插件工具复活 ——
        // 这是最难查的一类幽灵：插件页显示「已禁用」，模型那边却能调。
        assertEquals(0, registry.reregisterAll())
        assertTrue(toolbox.names().isEmpty())
    }
}
