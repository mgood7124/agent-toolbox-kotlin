package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全量转录里 tool_calls 的渲染契约。
 *
 * 背景（真机实测）：`WebAutomationPrompt.build` 只渲染 `content`，而助手调用工具那一轮
 * 的 content 往往是空的 —— 于是整行被 `if (text.isBlank()) return@forEach` 跳过，
 * 模型只看到悬空的 `[工具] 结果`，也拿不到中文四行协议的在场示例，自己发明出
 * 裸 JSON 参数块，解析器认不出 → 调用被静默丢弃 → 下一轮继续重试。**别改回只渲染 content。**
 */
class WebAutomationPromptToolCallTest {

    /** arguments 里刻意带一个 JSON 转义的换行，验证「数据」段原样承载完整参数 JSON。 */
    private fun assistantWithCall() = ChatMessage(
        role = "assistant",
        content = "",
        toolCalls = listOf(
            ToolCall(
                id = "test-tools-1",
                type = "function",
                function = ToolCallFunction(
                    name = "run_code",
                    arguments = "{\"code\":\"line1\\nline2\",\"description\":\"probe\"}"
                )
            )
        )
    )

    private val user = ChatMessage(role = "user", content = "请测试工具")

    @Test
    fun `开启后助手轮的tool_calls以中文四行协议进转录而不是被整行跳过`() {
        val out = WebAutomationPrompt.build(listOf(user, assistantWithCall()), renderToolCalls = true)
        assertTrue("必须出现助手段: $out", out.contains("[助手]"))
        assertTrue("必须出现「这是调用」标签: $out", out.contains("这是调用"))
        assertTrue("必须出现工具名: $out", out.contains("run_code"))
        assertTrue("必须带「轮次」与调用 id: $out", out.contains("轮次") && out.contains("test-tools-1"))
        assertTrue("必须带「数据」段: $out", out.contains("数据"))
        assertTrue("参数 JSON 原样写入: $out", out.contains("\"description\":\"probe\""))
        assertTrue("不应再出现旧行式: $out", !out.contains("tool_call:") && !out.contains("<<<") && !out.contains(">>>"))
    }

    @Test
    fun `默认不开时保持原字节行为`() {
        assertEquals("[用户] 请测试工具", WebAutomationPrompt.build(listOf(user, assistantWithCall())))
    }

    @Test
    fun `工具结果的call_id在开启时可见`() {
        val tool = ChatMessage(role = "tool", content = "ok", toolCallId = "test-tools-1")
        val on = WebAutomationPrompt.build(listOf(user, assistantWithCall(), tool), renderToolCalls = true)
        val off = WebAutomationPrompt.build(listOf(user, assistantWithCall(), tool))
        assertTrue(on.contains("[工具](调用 id=test-tools-1)"))
        assertTrue(off.contains("[工具] ok"))
        assertTrue(!off.contains("调用 id="))
    }
}
