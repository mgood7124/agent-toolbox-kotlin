package com.mcp.ptc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PtcJson.str] 的单测 —— 它替代了 JDispatchBatch 里那份手写序列化器。
 *
 * 必测 \uXXXX：上一版手写转义把 `\uXXXX` 写成了 `\xxxx`（漏了 u），
 * 产出非法 JSON，模型侧报 `Unexpected token in object literal`，
 * 而**工具其实已经执行完了**（真机事故：200 次 write_file 全部落盘，
 * 却因解析返回值失败被报成「0/200 成功」）。漏一个字符就出这种错，
 * 所以这类边界必须钉死。
 */
class PtcJsonTest {

    @Test
    fun `普通字符串编码成合法 JSON 字符串`() {
        assertEquals("\"hi\"", PtcJson.str("hi"))
    }

    @Test
    fun `null 编成空串而非字面 null`() {
        // 字段位置必须是字符串：把 null 编成裸 null 会让 JSON 结构变形
        assertEquals("\"\"", PtcJson.str(null))
    }

    @Test
    fun `控制字符用完整的 uXXXX 转义`() {
        // 这条正是旧实现漏掉 u 的地方
        val out = PtcJson.str("a\u0001b")
        assertTrue("应含完整转义 \\u0001，实际: " + out, out.contains("\\u0001"))
    }

    @Test
    fun `引号与反斜杠被正确转义`() {
        assertEquals("\"a\\\"b\"", PtcJson.str("a\"b"))
        assertEquals("\"a\\\\b\"", PtcJson.str("a\\b"))
    }

    @Test
    fun `换行制表回车按标准转义`() {
        assertEquals("\"a\\nb\"", PtcJson.str("a\nb"))
        assertEquals("\"a\\tb\"", PtcJson.str("a\tb"))
        assertEquals("\"a\\rb\"", PtcJson.str("a\rb"))
    }

    @Test
    fun `编码结果能被自己的解析器读回`() {
        // 往返一致性：最能证明「产出的是合法 JSON」的性质
        val raw = "{oops\"quote\\back\n\u0007}"
        val encoded = PtcJson.str(raw)
        val back = PtcJson.text(PtcJson.parse(encoded))
        assertEquals(raw, back)
    }

    @Test
    fun `中文原样保留`() {
        assertEquals("\"你好\"", PtcJson.str("你好"))
    }
}