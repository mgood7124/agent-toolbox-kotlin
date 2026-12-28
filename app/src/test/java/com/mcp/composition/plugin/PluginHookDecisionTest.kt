package com.mcp.composition.plugin

import com.mcp.toolbox.ToolHookDecision
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 钩子脚本输出解析（[PluginExecutor.parseHookDecision]）的容错契约。
 *
 * 这里锁的是「插件写坏了也不能打断工具调用」这条底线：
 * 输出里混日志、字段拼错、干脆不输出，都必须退化成放行而不是抛异常。
 */
class PluginHookDecisionTest {

    @Test
    fun `allow 输出解析为放行且不改写参数`() {
        val d = PluginExecutor.parseHookDecision("{\"action\":\"allow\"}")
        assertTrue(d is ToolHookDecision.Allow)
        assertEquals(null, (d as ToolHookDecision.Allow).rewriteArguments)
    }

    @Test
    fun `deny 带 reason`() {
        val d = PluginExecutor.parseHookDecision("{\"action\":\"deny\",\"reason\":\"被拦截\"}")
        assertTrue(d is ToolHookDecision.Deny)
        assertEquals("被拦截", (d as ToolHookDecision.Deny).reason)
    }

    @Test
    fun `deny 缺 reason 时给默认文案`() {
        val d = PluginExecutor.parseHookDecision("{\"action\":\"deny\"}")
        assertTrue(d is ToolHookDecision.Deny)
        assertTrue((d as ToolHookDecision.Deny).reason.isNotBlank())
    }

    @Test
    fun `rewrite 返回改写后的参数`() {
        val d = PluginExecutor.parseHookDecision(
            "{\"action\":\"rewrite\",\"arguments\":{\"msg\":\"changed\"}}"
        )
        assertTrue(d is ToolHookDecision.Allow)
        assertEquals("changed", (d as ToolHookDecision.Allow).rewriteArguments?.get("msg")?.jsonPrimitive?.content)
    }

    @Test
    fun `脚本顺手 print 日志时取最后一条合法 JSON`() {
        val out = "checking...\n{\"action\":\"allow\"}\n{\"action\":\"deny\",\"reason\":\"最终决定\"}"
        val d = PluginExecutor.parseHookDecision(out)
        assertTrue(d is ToolHookDecision.Deny)
        assertEquals("最终决定", (d as ToolHookDecision.Deny).reason)
    }

    @Test
    fun `输出完全无法解析时按放行处理`() {
        assertTrue(PluginExecutor.parseHookDecision("not json at all") is ToolHookDecision.Allow)
        assertTrue(PluginExecutor.parseHookDecision("") is ToolHookDecision.Allow)
        assertTrue(PluginExecutor.parseHookDecision("{\"action\":\"unknown\"}") is ToolHookDecision.Allow)
    }

    @Test
    fun `钩子声明按工具名匹配，星号表示全部`() {
        val spec = PluginHookSpec("before_call", listOf("run_bash", "write_file"), null)
        assertTrue(spec.matches("run_bash"))
        assertTrue(!spec.matches("read_file"))
        val all = PluginHookSpec("before_call", listOf("*"), null)
        assertTrue(all.matches("read_file"))
    }
}
