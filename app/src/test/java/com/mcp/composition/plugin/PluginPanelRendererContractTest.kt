package com.mcp.composition.plugin

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 面板渲染层的契约（docs/plugin-ui-extension.md §5 / §6）。
 *
 * 与 PluginAlignmentTest 同一思路：没有 Robolectric 时，用源码断言守住
 * 「有没有接上 / 有没有把安全底线写回去」这类不会让编译失败、只会悄悄退化的点。
 */
class PluginPanelRendererContractTest {

    private fun read(rel: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(4).toList()
        val relatives = listOf(rel, "app/$rel")
        for (base in bases) for (r in relatives) {
            val f = File(base, r)
            if (f.isFile) return f.readText()
        }
        error("找不到文件：$rel")
    }

    private fun renderer() = read("src/main/java/com/mcp/composition/plugin/PluginPanelRenderer.kt")

    private fun manager() = read("src/main/java/com/mcp/composition/plugin/PluginManager.kt")

    @Test
    fun `渲染器对单个组件失败必须跳过而不是整块崩掉`() {
        val src = renderer()
        assertTrue(
            "单个节点渲染必须包在 runCatching 里（一个坏组件不能拖垮整块面板）",
            src.contains("runCatching { renderNode(")
        )
        assertTrue("失败的节点用 ?: continue 跳过", src.contains("getOrNull() ?: continue"))
    }

    @Test
    fun `外链按钮只走 onOpenUrl，身份与普通按钮分开`() {
        val src = renderer()
        assertTrue("link 角色必须单独分支", src.contains("b.role == \"link\""))
        assertTrue("link 分支调用 onOpenUrl", src.contains("onOpenUrl(b.url)"))
        assertTrue("其余按钮回传 press", src.contains("onPress(b.id)"))
    }

    @Test
    fun `面板只在插件启用时存在，禁用即撤掉声明`() {
        val src = manager()
        assertTrue("启用的两条路径都要收集面板", src.contains("collectPanels(bundle)"))
        // 禁用 / 卸载不再各自手写 remove：撤销动作挂进插件账本，随 registry.unregister 回放。
        // 这条断言锁的是「面板的撤销确实进了账本」—— 退回手写版本会在这里红。
        assertTrue(
            "面板撤销必须登记进插件账本",
            src.contains("registry.addEffect(bundle.id) { panelsByPlugin.remove(bundle.id) }")
        )
        assertTrue("重扫开头要清空", src.contains("panelsByPlugin.clear()"))
    }

    @Test
    fun `面板取数走统一执行通道且失败返回 null`() {
        val exec = read("src/main/java/com/mcp/composition/plugin/PluginExecutor.kt")
        assertTrue("取数入口是 renderPanel", exec.contains("suspend fun renderPanel("))
        assertTrue("request 带上 action 与 panel", exec.contains("put(\"action\"") && exec.contains("put(\"panel\""))
        assertTrue("取数失败不能抛给上层", exec.contains("面板取数失败"))
    }
}
