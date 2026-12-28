package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 旧行式协议「尾部多余的 `>>>` 作废整条调用」曾导致端点 502（真机事故）。
 *
 * 中文四行协议**没有闭合定界符**：字段边界由下一个标签行 + JSON 花括号自配平给出，
 * 「孤儿闭合符」这一整类问题从协议层面消失。本文件保留为回归锁：
 * 旧行式文本（含多余 `>>>`）不再被识别为调用、也不再从展示文本里剥离。
 */
class LineProtocolStrayTerminatorTest {

    private val legacy = """
        tool_call: run_code
        id: call_25
        description: Verify hash
        code <<<
        return 1;
        >>>
        >>>
    """.trimIndent()

    @Test
    fun `旧行式调用文本一律不再被解析`() {
        assertTrue(parseToolCallLineProtocol(legacy).isEmpty())
    }

    @Test
    fun `旧行式调用文本原样保留 不做任何剥离`() {
        assertEquals(legacy, stripLineProtocolCalls(legacy))
    }

    @Test
    fun `中文四行协议尾部尖括号引用行属于正文 不吞掉后续内容`() {
        val text = """
            这是调用
            run_code
            轮次
            call_1
            数据
            {"code":"return 1;"}
            作用
            返回 1
            > 这一行是 Markdown 引用，属于正文
            正文继续
        """.trimIndent()
        val calls = parseToolCallLineProtocol(text)
        assertEquals(1, calls.size)
        assertEquals("run_code", calls[0].name)
        val out = stripLineProtocolCalls(text)
        assertTrue(out.contains("> 这一行是 Markdown 引用，属于正文"))
        assertTrue(out.contains("正文继续"))
    }
}
