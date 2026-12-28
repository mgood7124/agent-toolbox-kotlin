package com.mcp.core.prompt

import com.mcp.core.llm.BackendType
import com.mcp.toolbox.ToolProtocolStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具回执方言的判据：**后端优先**，会话协议风格次之。
 *
 * 背景（真机事故）：OpenAI 兼容后端（原生 function calling）的会话里，
 * 工具参数写错时回执教的是正文协议口径（旧行式曾是「多行值必须用 content <<< … >>> 定界块包裹」）。
 * 而原生后端的 arguments 是 JSON 对象，那个定界块根本不存在 —— 模型照着改只会再错一次。
 */
class ToolDialectTest {

    @Test
    fun `原生 function calling 后端恒用 function calling 方言`() {
        for (style in PresetPromptOverride.ProtocolStyle.entries) {
            assertEquals(
                "OpenAI 后端不该被会话协议风格带偏（style=" + style + "）",
                ToolProtocolStyle.FUNCTION_CALLING,
                toolRepairDialect(BackendType.OPENAI, style),
            )
        }
    }

    @Test
    fun `文本协议后端按会话协议风格走`() {
        assertEquals(
            ToolProtocolStyle.LINE,
            toolRepairDialect(BackendType.DEEPSEEK_REVERSE, PresetPromptOverride.ProtocolStyle.LINE),
        )
        assertEquals(
            ToolProtocolStyle.XML,
            toolRepairDialect(BackendType.DEEPSEEK_REVERSE, PresetPromptOverride.ProtocolStyle.XML),
        )
        assertEquals(
            ToolProtocolStyle.JSON,
            toolRepairDialect(BackendType.DEEPSEEK_REVERSE, PresetPromptOverride.ProtocolStyle.JSON),
        )
        assertEquals(
            ToolProtocolStyle.JSON,
            toolRepairDialect(BackendType.WEB_AUTOMATION, PresetPromptOverride.ProtocolStyle.JSON),
        )
    }

    @Test
    fun `原生 function calling 的直调拒绝文案教发 function call 而非写正文`() {
        val msg = ptcDirectCallRejectionFor(
            "read_file",
            BackendType.OPENAI,
            PtcProtocolStyle.LINE,
        )
        assertTrue("要点名被拒的工具: " + msg, msg.contains("read_file"))
        assertTrue("要说明不是不可用: " + msg, msg.contains("不是不可用"))
        assertTrue("要指向 run_code: " + msg, msg.contains("run_code"))
        assertTrue("要教发原生 function call: " + msg, msg.contains("function call"))
        assertFalse("不该教行式正文协议: " + msg, msg.contains("tool_call: run_code"))
        assertFalse("不该教行式定界块: " + msg, msg.contains("<<<"))
    }

    @Test
    fun `文本协议后端的直调拒绝文案仍按会话风格给片段`() {
        val line = ptcDirectCallRejectionFor(
            "read_file",
            BackendType.DEEPSEEK_REVERSE,
            PtcProtocolStyle.LINE,
        )
        assertTrue("中文四行片段: " + line, line.contains("这是调用"))
        val xml = ptcDirectCallRejectionFor(
            "read_file",
            BackendType.DEEPSEEK_REVERSE,
            PtcProtocolStyle.XML,
        )
        assertTrue("DSML 片段: " + xml, xml.contains("DSML"))
    }
}
