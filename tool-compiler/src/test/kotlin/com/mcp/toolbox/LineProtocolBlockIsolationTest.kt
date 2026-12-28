package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 中文四行协议的**段级隔离**契约。
 *
 * 旧行式曾因 `code <<< … >>>` 块跨段吃文本，出现「一个坏块作废后面 6 个合法调用、
 * 端点丢弃全部结果并回 502」。新协议每段以「这是调用」标签起点、靠下一起点硬收束：
 * 一次解析失败只作废该段；全部段都失败时才抛（维持上层合成 __parse_error__ 的路径）。
 * **别改回「一处失败全盘抛」。**
 */
class LineProtocolBlockIsolationTest {

    private fun section(name: String, id: String, json: String) = """
        这是调用
        $name
        轮次
        $id
        数据
        $json
    """.trimIndent()

    @Test
    fun `七个连续调用段全部解析并全部剥离`() {
        val text = (1..7).joinToString("\n\n") {
            section("run_code", "call_$it", "{\"code\":\"return $it;\"}")
        }
        val calls = parseToolCallLineProtocol(text)
        assertEquals(7, calls.size)
        assertEquals((1..7).map { "call_$it" }, calls.map { it.callId })
        val out = stripLineProtocolCalls(text)
        assertTrue(out.trim().isEmpty(), "整段都是调用，剥离后应为空: $out")
    }

    @Test
    fun `中间一段数据 JSON 坏了 只作废该段 不牵连前后`() {
        val good1 = section("read_file", "call_1", "{\"path\":\"/a.txt\"}")
        val bad = "这是调用\nread_file\n轮次\ncall_2\n数据\n{不是 JSON"
        val good2 = section("read_file", "call_3", "{\"path\":\"/c.txt\"}")
        val text = listOf(good1, bad, good2).joinToString("\n\n")
        val calls = parseToolCallLineProtocol(text)
        assertEquals(2, calls.size)
        assertEquals(listOf("call_1", "call_3"), calls.map { it.callId })
    }

    @Test
    fun `段之间夹正文 正文不被吞`() {
        val text = section("run_code", "call_1", "{\"code\":\"1\"}") +
            "\n\n这里是给用户的解释\n\n" +
            section("run_code", "call_2", "{\"code\":\"2\"}")
        assertEquals(2, parseToolCallLineProtocol(text).size)
        assertTrue(stripLineProtocolCalls(text).contains("这里是给用户的解释"))
    }

    @Test
    fun `只有一个段且它坏了仍抛异常维持既有契约`() {
        val only = "这是调用\nread_file\n数据\n{不是 JSON"
        assertFailsWith<ToolArgsParseException> { parseToolCallLineProtocol(only) }
    }
}
