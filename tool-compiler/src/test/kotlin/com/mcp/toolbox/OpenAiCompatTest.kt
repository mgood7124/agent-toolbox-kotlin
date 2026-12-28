package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * OpenAI 兼容性回归：OpenAI function calling 的 tools 定义（toOpenAi / toOpenAiTools）
 * 必须【不含】任何正文协议专用写法（旧行式 <<< >>> 定界块 / 中文四行标签提示）。
 *
 * 对应 ChatBridge.sendMessage 的修复：OpenAI 首消息不再注入 composeDeepSeek 的正文协议指南，
 * 工具定义走原生 function calling（toOpenAiTools），系统提示词走 composeOpenAiSystemContent。
 * 本测试在 ToolCompiler 层守住这一不变量的工具定义形态。
 */
class OpenAiCompatTest {

    private fun box(): Toolbox = Toolbox().apply {
        register(
            ToolDef(
                name = "write_file",
                description = "写入文件",
                parameters = mapOf(
                    "path" to ParamSpec("path", ParamType.STRING, "文件路径"),
                    "content" to ParamSpec("content", ParamType.STRING, "要写入的内容", multiLine = true)
                )
            ) { _ -> "{}" }
        )
    }

    @Test
    fun openAiToolsDefinition_hasNoLineDelimiterBlock() {
        val openAi = ToolCompiler.toOpenAiTools(box().all())
        assertFalse(openAi.contains("<<<"), "OpenAI tools 定义不应含行式定界块 <<<，实际: $openAi")
        assertFalse(openAi.contains(">>>"), "OpenAI tools 定义不应含行式定界块 >>>，实际: $openAi")
    }

    @Test
    fun openAiArrayDefinition_hasNoLineDelimiterBlock() {
        val text = ToolCompiler.toOpenAi(box().all()).toString()
        assertFalse(text.contains("<<<"), "OpenAI toOpenAi 数组不应含 <<<，实际: $text")
        assertFalse(text.contains(">>>"), "OpenAI toOpenAi 数组不应含 >>>，实际: $text")
    }

    @Test
    fun deepSeekCnProtocol_usesDataTagAndNoDelimiterBlock() {
        val line = ToolCompiler.toProtocolTools(box().all())
        assertTrue(line.contains("写进「数据」标签的 JSON 对象"), "中文四行清单应教「数据」标签 JSON 对象，实际: $line")
        assertFalse(line.contains("<<<"), "旧行式定界块 <<< 已彻底弃用，实际: $line")
        assertFalse(line.contains(">>>"), "旧行式定界块 >>> 已彻底弃用，实际: $line")
    }
}
