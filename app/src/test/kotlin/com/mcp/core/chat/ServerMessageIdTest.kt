package com.mcp.core.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [isValidServerMessageId] 的边界测试。
 *
 * 重点锁两件事：
 * 1. 合法区间是 1..UInt.MAX_VALUE（u32 正整数），0 与越界都非法；
 * 2. **只接受纯十进制数字串** —— `String.toLongOrNull()` 走 Long.parseLong，
 *    会接受 "+123"，服务端 id 永远不会带符号，必须自行排除。
 *    这正是收敛前两份实现分叉的点（app 侧判真、data 侧判假）。
 */
class ServerMessageIdTest {

    @Test
    fun `正常数字 id 有效`() {
        assertTrue(isValidServerMessageId("1"))
        assertTrue(isValidServerMessageId("12345"))
        assertTrue(isValidServerMessageId("4294967295"))
    }

    @Test
    fun `0 与越界无效`() {
        assertFalse("0 不是合法服务端 id", isValidServerMessageId("0"))
        assertFalse(isValidServerMessageId("4294967296"))
        assertFalse(isValidServerMessageId("99999999999"))
    }

    @Test
    fun `前导加号必须判非法`() {
        // Long.parseLong("+123") == 123，若直接用 toLongOrNull 就会误判为合法
        assertFalse(isValidServerMessageId("+123"))
        assertFalse(isValidServerMessageId("+4294967295"))
    }

    @Test
    fun `负号 小数 科学计数 空白 非法`() {
        assertFalse(isValidServerMessageId("-1"))
        assertFalse(isValidServerMessageId("1.0"))
        assertFalse(isValidServerMessageId("1e5"))
        assertFalse(isValidServerMessageId(" 12"))
        assertFalse(isValidServerMessageId("12 "))
    }

    @Test
    fun `非数字与 file- 前缀非法`() {
        assertFalse(isValidServerMessageId("file-6d0f1e2a-0000-0000-0000-000000000000"))
        assertFalse(isValidServerMessageId("abc"))
    }

    @Test
    fun `null 与空串无效`() {
        assertFalse(isValidServerMessageId(null))
        assertFalse(isValidServerMessageId(""))
    }

    @Test
    fun `前导零合法`() {
        // "00123" 数值上就是 123，服务端不会产出但也不应判非法（与原两份实现一致）
        assertTrue(isValidServerMessageId("00123"))
    }
}
