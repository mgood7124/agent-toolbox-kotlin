package com.mcp.core.io

import org.junit.Assert.assertEquals
import org.junit.Test

class Utf8Test {
    @Test
    fun `byteLength 与 UTF-8 编码结果一致`() {
        val samples = listOf("", "abc", "中文", "😀", "a\u0000b", "é", "𝄞")
        for (s in samples) {
            assertEquals(s.toByteArray(Charsets.UTF_8).size, Utf8.byteLength(s))
        }
    }
}
