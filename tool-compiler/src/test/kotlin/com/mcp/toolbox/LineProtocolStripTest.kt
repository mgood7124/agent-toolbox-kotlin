package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 中文四行协议（LINE 档现协议）的**解析 / 展示剥离**回归。
 *
 * 旧 `tool_call:` + `<<< >>>` 行式协议已彻底弃用。新协议四个标签各自独占一行，
 * 解析与剥离共用 [splitCnSections] 同一套段边界，杜绝前后端漂移。
 */
class LineProtocolStripTest {

    private val call = """
        这是调用
        read_file
        轮次
        call_1
        数据
        {"path": "/sdcard/a.txt"}
        作用
        读取文件
    """.trimIndent()

    @Test
    fun `剥离调用段但保留正文`() {
        val text = "先说明一下。\n\n$call\n\n调用后继续解释。"
        val out = stripLineProtocolCalls(text)
        assertFalse(out.contains("这是调用"))
        assertFalse(out.contains("read_file"))
        assertFalse(out.contains("call_1"))
        assertTrue(out.contains("先说明一下。"))
        assertTrue(out.contains("调用后继续解释。"))
    }

    @Test
    fun `解析与剥离共用段边界 多段一次全剥`() {
        val second = call.replace("call_1", "call_2").replace("read_file", "write_file")
        val text = "$call\n\n中间正文\n\n$second"
        assertEquals(2, parseToolCallLineProtocol(text).size)
        val out = stripLineProtocolCalls(text)
        assertFalse(out.contains("这是调用"))
        assertTrue(out.contains("中间正文"))
    }

    @Test
    fun `工具结果回执不被当作调用剥离`() {
        val text = "tool_result: call_1\n{\"ok\":true}"
        assertEquals(0, parseToolCallLineProtocol(text).size)
        assertEquals(text, stripLineProtocolCalls(text))
    }

    @Test
    fun `围栏内的示例无条件不执行也不剥离`() {
        val text = "先看示例：\n```\n$call\n```\n然后继续。"
        assertEquals(0, parseToolCallLineProtocol(text).size, "围栏内一律视为示例，不执行")
        val out = stripLineProtocolCalls(text)
        assertTrue(out.contains("这是调用"), "示例应原样保留给用户看")
        assertTrue(out.contains("然后继续。"))
    }

    @Test
    fun `整条消息被一层围栏包裹不执行也不剥离`() {
        val text = "```\n$call\n```"
        assertEquals(0, parseToolCallLineProtocol(text).size)
        assertTrue(stripLineProtocolCalls(text).contains("这是调用"))
    }

    @Test
    fun `围栏与正文混排时只有围栏外部分可执行`() {
        val text = "```\n$call\n```\n" + call.replace("call_1", "call_2").replace("/sdcard/a.txt", "/real.txt")
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size, "只有围栏外那条是真调用")
        assertTrue(calls[0].argumentsJson.contains("/real.txt"), calls[0].argumentsJson)
    }

    @Test
    fun `波浪线围栏同样屏蔽`() {
        val text = "示例：\n~~~\n$call\n~~~"
        assertEquals(0, parseToolCallLineProtocol(text).size)
    }

    @Test
    fun `双斜杠前缀的演示行不解析也不剥离`() {
        val text = "// 这是调用\n" + call
        assertEquals(1, parseToolCallLineProtocol(text).size, "只认无前缀的真段")
        val out = stripLineProtocolCalls(text)
        assertTrue(out.contains("// 这是调用"))
        assertFalse(out.contains("read_file"))
    }

    @Test
    fun `轮次与作用可省略 数据段按 JSON 配平收束不吞后续正文`() {
        val text = """
            这是调用
            read_file
            数据
            {"path": "/x.txt"}
            这是正文，不应被吞掉
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertTrue(calls[0].callId.isEmpty())
        assertEquals("{\"path\":\"/x.txt\"}", calls[0].argumentsJson)
        assertTrue(stripLineProtocolCalls(text).contains("这是正文，不应被吞掉"))
    }

    @Test
    fun `数据段支持多行 JSON 对象`() {
        val text = """
            这是调用
            write_file
            轮次
            call_1
            数据
            {
              "path": "/a.txt",
              "content": "第一行\n第二行"
            }
            作用
            写入两行
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size)
        assertTrue(calls[0].argumentsJson.contains("第一行"))
        assertTrue(stripLineProtocolCalls(text).isBlank(), "整段只有调用，剥离后应为空")
    }

    @Test
    fun `新协议行首不含 Markdown 行级特殊字符`() {
        for (line in call.lines()) {
            assertFalse(line.trimStart().startsWith(">"), "行首不应出现 >: $line")
            assertFalse(line.trimStart().startsWith("#"), "行首不应出现 #: $line")
        }
        assertFalse(call.contains("<<<"))
        assertFalse(call.contains(">>>"))
    }

    @Test
    fun `fenceRanges 与 isFencedLine`() {
        val lines = listOf("例如：", "```", "这是调用", "```")
        val ranges = fenceRanges(lines)
        assertEquals(1, ranges.size)
        assertTrue(isFencedLine(2, ranges), "围栏内行应被标记")
        assertFalse(isFencedLine(0, ranges), "围栏外的正文不受影响")
    }

    /**
     * 流被截断，最后一行恰好是「这是调用」标签本身（段内没有任何值行）。
     *
     * 段硬终点 = 文末 = start + 1，而结构性终点按「标签 + 一行工具名」算出 start + 2。
     * 旧实现 `e.coerceIn(start + 2, hardEnd)` 在 min > max 时由 Kotlin 抛
     * IllegalArgumentException —— 它不是 ToolArgsParseException，会穿透
     * DeepSeekApi / 自愈链路的解析 catch，把整轮对话变成一个无类型错误事件。
     *
     * 正确行为：段边界收敛到 hardEnd（这条悬空标签没有任何值可解析），
     * 由解析侧报出**有类型**的「缺少工具名」错误。
     */
    @Test
    fun `末行悬空的这是调用标签抛解析异常而不是参数异常`() {
        val ex = assertFailsWith<ToolArgsParseException> {
            parseToolCallLineProtocol("这是调用")
        }
        assertTrue(ex.message.orEmpty().contains("工具名"), "应指向缺失的工具名，实际: ${ex.message}")
        // 展示侧同一边界：悬空标签整体剥掉，留空正文
        assertTrue(stripLineProtocolCalls("这是调用").isBlank())
    }

    @Test
    fun `两个这是调用相邻时前一段作废后一段照常执行`() {
        val text = """
            这是调用
            这是调用
            read_file
            数据
            {"path": "/ok.txt"}
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size, "前一段缺工具名只作废自己，不牵连后一段")
        assertEquals("read_file", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("/ok.txt"))
    }

    @Test
    fun `未闭合围栏延伸到文本末尾`() {
        val lines = listOf("前言", "```", "这是调用", "read_file", "数据", "{}")
        assertEquals(1..5, fenceRanges(lines)[0])
        assertEquals(0, parseToolCallLineProtocol(lines.joinToString("\n")).size)
    }
}
