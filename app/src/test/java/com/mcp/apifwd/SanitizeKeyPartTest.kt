package com.mcp.apifwd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SanitizeKeyPartTest {

    /** 常规 id（hex + 连字符）键名必须**一个字节都不变**，否则等于强制全量历史迁移。 */
    @Test
    fun plainIdIsUntouched() {
        assertEquals("3f2a8c1e-77b4-4d6a-9f11-2c0d8e5a4b31", sanitizeKeyPart("3f2a8c1e-77b4-4d6a-9f11-2c0d8e5a4b31"))
        assertEquals("conv_1", sanitizeKeyPart("conv_1"))
    }

    /** 大小写归一是有意的（同一 id 的大小写变体 = 同一个对话），不算有损。 */
    @Test
    fun caseIsFoldedWithoutHash() {
        assertEquals("abc-1", sanitizeKeyPart("ABC-1"))
        assertEquals(sanitizeKeyPart("ABC-1"), sanitizeKeyPart("abc-1"))
    }

    /** 有损清洗后必须保持单射：a/b、a.b、a_b 是三个不同的外部对话。 */
    @Test
    fun lossyIdsStayDistinct() {
        val a = sanitizeKeyPart("a/b")
        val b = sanitizeKeyPart("a.b")
        val c = sanitizeKeyPart("a_b")
        assertNotEquals(a, b)
        assertNotEquals(b, c)
        assertNotEquals(a, c)
    }

    /** 截断也是损失：只有前 48 位不同的两个长 id 不能合并。 */
    @Test
    fun truncatedIdsStayDistinct() {
        val prefix = "x".repeat(60)
        assertNotEquals(sanitizeKeyPart(prefix + "-one"), sanitizeKeyPart(prefix + "-two"))
    }

    /** 结果必须始终是安全的文件名片段（不能出现路径分隔符或点）。 */
    @Test
    fun resultIsAlwaysFileNameSafe() {
        val samples = listOf("../../etc/passwd", "a b", "中文 id", "", "  ", "a\u0000b", "CON", "x".repeat(200))
        for (raw in samples) {
            val key = sanitizeKeyPart(raw)
            assertTrue("不安全: $key", key.matches(Regex("[a-z0-9_-]+")))
            assertTrue("长度失控: ${key.length}", key.length <= 48 + 9)
        }
    }

    /** 同一输入必须稳定（重启后仍能定位到同一份记录）。 */
    @Test
    fun isDeterministic() {
        assertEquals(sanitizeKeyPart("dir/session 42"), sanitizeKeyPart("dir/session 42"))
    }
}
