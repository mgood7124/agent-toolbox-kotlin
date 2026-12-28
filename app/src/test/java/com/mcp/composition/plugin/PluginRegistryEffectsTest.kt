package com.mcp.composition.plugin

import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.Toolbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件注册表的**行为**契约（真跑 [PluginRegistry]，不读源码文本）。
 *
 * 为什么能真跑：注册表把门控抽成了 [PluginToolGate]，测试注入假实现之后不再需要
 * SharedPreferences / PresetRuntime —— 以前的同类测试只能断言「源码里有这行字」，
 * 换个写法就假红、逻辑写错也能假绿。
 *
 * 覆盖的两件事都是**真机上发生过**的：
 *  1. 禁用插件后工具箱里留下残渣（模型仍能看到、调用报 unknown tool）；
 *  2. 重载失败（同名冲突）之后旧工具被清空，插件工具凭空消失。
 */
class PluginRegistryEffectsTest {

    /** 假门控：两个集合各自表示「被工具开关关掉」「被预设白名单挡掉」。 */
    private class FakeGate(
        var offTools: Set<String> = emptySet(),
        var presetBlocked: Set<String> = emptySet(),
    ) : PluginToolGate {
        override fun toolEnabled(toolName: String): Boolean = toolName !in offTools
        override fun presetAllows(toolName: String): Boolean = toolName !in presetBlocked
    }

    private fun def(name: String, desc: String = name): ToolDef =
        ToolDef(name, desc, handler = { "ok" })

    @Test
    fun `禁用插件后工具箱完全回落到禁用前，无残留`() {
        val toolbox = Toolbox()
        val builtin = def("core_tool", "内置工具")
        toolbox.register(builtin)
        val before = toolbox.names()

        val registry = PluginRegistry(toolbox, FakeGate())
        assertEquals(2, registry.register("@acme/demo", listOf(def("demo_a"), def("demo_b"))))
        assertEquals(listOf("core_tool", "demo_a", "demo_b"), toolbox.names())

        assertEquals(2, registry.unregister("@acme/demo"))
        assertEquals("残留会让模型看到调不到的工具", before, toolbox.names())
        // 内置工具必须原样在（插件撤销只能动自己的东西）
        assertSame(builtin, toolbox.get("core_tool"))
        assertEquals(0, registry.registeredCount())
        assertTrue(registry.toolNamesFor("@acme/demo").isEmpty())
    }

    @Test
    fun `注册失败时旧工具仍在`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("@acme/demo", listOf(def("demo_a")))

        // 另一来源抢先占用了 demo_shared：插件这次声明的唯一工具撞名，一个都注册不上。
        val other = def("demo_shared", "别人的工具")
        toolbox.register(other)

        assertEquals(0, registry.register("@acme/demo", listOf(def("demo_shared"))))
        // 旧工具必须还在 —— 旧实现会先 unregister 再注册，冲突跳过之后插件工具就没了。
        assertTrue("重载失败不该拆掉还能用的旧注册", toolbox.get("demo_a") != null)
        assertEquals(listOf("demo_a"), registry.toolNamesFor("@acme/demo"))
        // 冲突要留下可解释的记录（详情页要展示），并且不能覆盖别人的工具。
        assertTrue(registry.lastErrorFor("@acme/demo")!!.contains("demo_shared"))
        assertSame(other, toolbox.get("demo_shared"))
    }

    @Test
    fun `重新注册同名工具是切换不是冲突`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("p", listOf(def("demo_a", "第一版")))

        val v2 = def("demo_a", "第二版")
        assertEquals(1, registry.register("p", listOf(v2)))
        assertSame("同名新定义要顶掉自己的旧定义", v2, toolbox.get("demo_a"))
        assertNull("自己占着的名字不算冲突", registry.lastErrorFor("p"))
    }

    @Test
    fun `声明为空才是真的没有工具`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("p", listOf(def("demo_a")))

        // 空声明 = 该插件现在没有工具（通常是 buildTools 成功但一个都没构造出来），
        // 与「注册失败」不是一回事：这里必须撤干净。
        assertEquals(0, registry.register("p", emptyList()))
        assertTrue(toolbox.names().isEmpty())
    }

    @Test
    fun `门控挡掉的工具记在声明里，放开后能补回`() {
        val toolbox = Toolbox()
        val gate = FakeGate(offTools = setOf("demo_b"))
        val registry = PluginRegistry(toolbox, gate)

        assertEquals(1, registry.register("p", listOf(def("demo_a"), def("demo_b"))))
        assertEquals(listOf("demo_a"), toolbox.names())

        gate.offTools = emptySet()
        // 返回值是「补完之后工具箱里的插件工具总数」，不是本次新增数（见 reregisterAll 注释）。
        assertEquals(2, registry.reregisterAll())
        assertEquals(listOf("demo_a", "demo_b"), toolbox.names())
    }

    @Test
    fun `预设收紧后补回不会复活越界工具`() {
        val toolbox = Toolbox()
        val gate = FakeGate()
        val registry = PluginRegistry(toolbox, gate)
        registry.register("p", listOf(def("demo_a"), def("demo_b")))

        gate.presetBlocked = setOf("demo_b")
        registry.reregisterAll()
        assertEquals("白名单收紧后越界的工具必须消失", listOf("demo_a"), toolbox.names())
    }

    @Test
    fun `其它副作用随账本一起撤销且后登记的先撤`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("p", listOf(def("demo_a")))

        val order = mutableListOf<String>()
        // 模拟 PluginManager 的两类副作用：面板声明、钩子。它们都登记在同一个账本里。
        registry.addEffect("p") { order.add("panel") }
        // 用 fun interface 的 SAM 写法：钩子参数名与宿主一致，免得以后改签名时这里静默错位。
        val undoHook = toolbox.addBeforeCallHook { _: String, _: kotlinx.serialization.json.JsonObject ->
            com.mcp.toolbox.ToolHookDecision.Allow()
        }
        registry.addEffect("p") { undoHook(); order.add("hook") }
        assertEquals(1, toolbox.hookCount())

        registry.unregister("p")
        // 逆序回放：钩子（后登记）先撤，面板其次；工具是最先登记的，撤得最晚。
        assertEquals(listOf("hook", "panel"), order)
        assertEquals(0, toolbox.hookCount())
        assertTrue(toolbox.names().isEmpty())
    }

    @Test
    fun `卸载收尾回调在工具撤完之后才触发`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("p", listOf(def("demo_a")))

        val seen = mutableListOf<String>()
        registry.onDeactivated = { id ->
            // 广播时刻的工具面必须是**最终态**：会话桶按它重建快照，
            // 顺序反了会先照旧快照重建一次、再建一次（用户看到闪一下）。
            seen.add(id + ":" + toolbox.names().joinToString(","))
        }
        registry.unregister("p")
        assertEquals(listOf("p:"), seen)
    }

    @Test
    fun `批量注销不逐条触发收尾回调`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("p1", listOf(def("demo_a")))
        registry.register("p2", listOf(def("demo_b")))

        var calls = 0
        registry.onDeactivated = { calls++ }
        registry.unregisterAll()
        assertEquals("重扫前批量注销应由调用方广播一次，不该逐条广播", 0, calls)
    }

    @Test
    fun `注销后声明一起丢弃，不会被补回复活`() {
        val toolbox = Toolbox()
        val registry = PluginRegistry(toolbox, FakeGate())
        registry.register("p", listOf(def("demo_a")))
        registry.unregister("p")

        assertEquals(0, registry.reregisterAll())
        assertTrue("禁用/卸载后又冒出来是最难查的一类幽灵", toolbox.names().isEmpty())
        assertFalse(registry.hasState("p"))
    }
}
