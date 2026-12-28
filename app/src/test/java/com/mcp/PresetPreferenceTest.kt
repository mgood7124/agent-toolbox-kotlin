package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 新建会话的预设来源 + 偏好不被会话切换污染的防漂移测试。
 *
 * 背景（两层缺陷）：
 *  1) 新建会话曾用 `PresetRuntime.current?.id` 取 presetId。但 current 是进程级「当前会话
 *     生效的预设」，打开任意会话都会经 ChatBridge.applySessionPreset 把它改写。于是
 *     「选极简 → 中途打开过完整模式旧会话 → 新建」会回落完整模式。
 *  2) 更隐蔽的是：applySessionPreset 当初走的是 ToolRuntime.setPreset → PresetRuntime.select，
 *     而 select 会把 preset 写入**全局用户偏好** PresetPrefs。于是即便新建会话改读
 *     userPreferredId（持久化偏好），偏好本身也已被「打开旧会话」这一步覆盖——bug 仍在。
 *
 * 彻底修法：把「偏好写入」从「打开会话时的运行时同步」剥离——
 *  - PresetRuntime.select 增加 persistPreference（默认 true，仅用户主动选择写偏好）；
 *  - ToolRuntime 新增 activatePreset（persistPreference=false），供会话同步使用。
 *
 * 多会话并发后的进一步修法（当前实现）：打开会话不再改任何进程级状态，而是
 *  - ChatBridge.applySessionPreset → PresetRuntime.bindSession（只写 sid 的预设与提示词快照）；
 *  - 工具集走 SessionToolboxes 的会话级工具箱（base + 每会话一个桶）；
 *  - 组包传入该会话的 PresetPromptOverride 快照，不再读全局单值。
 *
 * 本测试锁死上述契约，防止回退。
 */
class PresetPreferenceTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val tabs: String by lazy { src("src/main/java/com/mcp/Tabs.kt") }
    private val runtime: String by lazy { src("src/main/java/com/mcp/preset/PresetRuntime.kt") }
    private val toolRuntime: String by lazy { src("src/main/java/com/mcp/composition/ToolRuntime.kt") }
    private val bridge: String by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }

    private fun body(src: String, signature: String, window: Int): String {
        val at = src.indexOf(signature)
        assertTrue("源码缺少 " + signature, at > 0)
        return src.substring(at, minOf(src.length, at + window))
    }

    // ── 缺陷 1：新建会话取偏好，不取被会话切换污染的 current ──

    @Test
    fun `新建会话用 userPreferredId 而非 current`() {
        assertFalse("Tabs.kt 不应再用 PresetRuntime.current?.id 取新建会话的 presetId",
            tabs.contains("presetId = PresetRuntime.current?.id"))
        assertTrue("新建会话应读 userPreferredId", tabs.contains("PresetRuntime.userPreferredId("))
    }

    @Test
    fun `userPreferredId 读持久化偏好`() {
          val b = body(runtime, "fun userPreferredId(", 200)
        assertTrue("userPreferredId 必须委托 PresetPrefs.selected", b.contains("PresetPrefs.selected("))
        assertFalse("userPreferredId 不得读 current", b.contains("current"))
    }

    // ── 缺陷 2：打开会话不得改写全局用户偏好 ──

    @Test
    fun `applySessionPreset 走会话级绑定而非 setPreset`() {
        // 打开会话只能改**本会话**的工具集与提示词：既不能写全局用户偏好（setPreset），
        // 也不能去动进程级生效预设（activatePreset 会把全局 current 换掉，
        // 多会话并发时等于让 B 的切换波及 A）。必须走 PresetRuntime.bindSession。
        assertFalse("applySessionPreset 不得调用 toolRuntime.setPreset（会写全局偏好）",
            bridge.contains("runCatching { toolRuntime.setPreset("))
        assertFalse("applySessionPreset 不得调用 activatePreset（会改全局生效预设）",
            bridge.contains("toolRuntime.activatePreset("))
        assertTrue("applySessionPreset 应调用 PresetRuntime.bindSession（会话级绑定）",
            bridge.contains("PresetRuntime.bindSession("))
    }

    @Test
    fun `bindSession 不写全局偏好且按会话隔离`() {
        val b = body(runtime, "fun bindSession(", 900)
        assertFalse("bindSession 不得调用 select（会写用户偏好）", b.contains("PresetRuntime.select("))
        assertFalse("bindSession 不得调用 persistPreference 路径", b.contains("PresetPrefs."))
        assertTrue("bindSession 必须按 sid 记录会话预设", b.contains("sessionPresetIds[sid] ="))
        assertTrue("bindSession 必须写会话级提示词快照", b.contains("PresetPromptOverride.setForSession("))
        assertTrue("bindSession 必须只重建本会话工具箱", b.contains("SessionToolboxes.rebuild(sid)"))
    }

    @Test
    fun `组包按会话取工具箱与提示词快照`() {
        // 多会话并发下，组包与工具分发都必须按 sid 取，不能读进程级唯一 toolbox / 全局覆盖值。
        assertFalse("组包不应再直接用共享 toolbox", bridge.contains("composeDeepSeek(\n            toolbox,"))
        assertTrue("组包应使用会话级工具箱", bridge.contains("SessionToolboxes.forSession(sid)"))
        assertTrue("组包应传入会话级提示词快照", bridge.contains("PresetRuntime.overrideFor(sid)"))
        assertTrue("工具分发应走会话级工具箱",
            bridge.contains("SessionToolboxes.forSession(sid).dispatch(name, args)"))
    }

    @Test
    fun `activatePreset 不写偏好`() {
        val b = body(toolRuntime, "fun activatePreset(", 200)
        assertTrue("activatePreset 必须传 persistPreference = false",
            b.contains("persistPreference = false"))
    }

    @Test
    fun `setPreset 保留写偏好（用户主动选择）`() {
        // setPreset 走默认参数，即 persistPreference=true，用户主动切换仍要落盘偏好。
        val b = body(toolRuntime, "fun setPreset(", 160)
        assertTrue("setPreset 应委托 PresetRuntime.select", b.contains("PresetRuntime.select("))
        assertFalse("setPreset 不得显式关闭偏好持久化", b.contains("persistPreference = false"))
    }

    // ── select 的开关契约 ──

    @Test
    fun `select 默认持久化偏好`() {
          val b = body(runtime, "fun select(context: Context, runtime: ToolRuntime", 400)
        assertTrue("select 的 persistPreference 默认值应为 true",
            b.contains("persistPreference: Boolean = true"))
        assertTrue("select 必须按开关写入 PresetPrefs",
            b.contains("if (persistPreference) PresetPrefs.select("))
    }
}