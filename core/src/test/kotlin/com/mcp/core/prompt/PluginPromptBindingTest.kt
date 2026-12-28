package com.mcp.core.prompt

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件说明段的注入接缝。
 *
 * 这里不测插件的加载（那在 :app），只测「provider 怎么被读取」这条契约：
 * 没接插件能力时不能凭空产生一段文本；provider 抛异常不能把整轮对话带崩。
 */
class PluginPromptBindingTest {

    @After
    fun tearDown() {
        PluginPromptBinding.provider = null
    }

    @Test
    fun `未接插件能力时为空且不可用`() {
        PluginPromptBinding.provider = null
        assertFalse(PluginPromptBinding.isAvailable())
        assertEquals("", PluginPromptBinding.current())
    }

    @Test
    fun `接入后原样返回`() {
        PluginPromptBinding.provider = { "## 已启用的插件\n- demo：说明 —— 工具：a" }
        assertTrue(PluginPromptBinding.isAvailable())
        assertEquals("## 已启用的插件\n- demo：说明 —— 工具：a", PluginPromptBinding.current())
    }

    @Test
    fun `provider 异常吞成空串`() {
        PluginPromptBinding.provider = { error("boom") }
        assertEquals("", PluginPromptBinding.current())
    }
}
