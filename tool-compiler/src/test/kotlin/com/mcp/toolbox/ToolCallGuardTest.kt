package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ToolCallGuard] 的 id 分级门禁回归。
 *
 * 旧行式「`tool_call:` / `code <<< >>>` 畸形信封自愈」随协议一起彻底删除，
 * 本文件只测保留下来的 id 门禁（中文四行协议的「轮次」可省略/留空，由门禁补位去重）。
 */
class ToolCallGuardTest {

    @Test
    fun `合法轮次直接放行并登记`() {
        val seen = mutableSetOf<String>()
        val v = ToolCallGuard.guardId("call_1", seen)
        assertTrue(v.allow)
        assertNull(v.fixedId)
        assertNull(v.warning)
        assertNull(v.error)
        assertTrue("call_1" in seen)
    }

    @Test
    fun `轮次为空或缺失时自动补位并给出中文四行提示`() {
        val seen = mutableSetOf<String>()
        val v = ToolCallGuard.guardId("  ", seen)
        assertTrue(v.allow)
        assertEquals("call_1", v.fixedId)
        assertNotNull(v.warning)
        assertTrue(v.warning!!.contains("轮次"))
        assertTrue(v.warning.contains("call_1"))
        assertFalse(v.warning.contains("id:"), "提示不应再教旧行式的 id: 写法")
        assertTrue("call_1" in seen)
    }

    @Test
    fun `null 轮次等同于省略`() {
        val v = ToolCallGuard.guardId(null, mutableSetOf())
        assertTrue(v.allow)
        assertEquals("call_1", v.fixedId)
    }

    @Test
    fun `重复轮次被拒绝并给出错误文本`() {
        val seen = mutableSetOf("call_1")
        val v = ToolCallGuard.guardId("call_1", seen)
        assertFalse(v.allow)
        assertNotNull(v.error)
        assertTrue(v.error!!.contains("轮次"))
        assertNull(v.fixedId)
    }

    @Test
    fun `批量门禁按输入顺序判定且自动补位不撞车`() {
        val verdicts = ToolCallGuard.guardIds(listOf("call_1", null, "call_1", "", "call_9"))
        assertEquals(5, verdicts.size)
        assertTrue(verdicts[0].allow)
        assertTrue(verdicts[1].allow)
        assertEquals("call_2", verdicts[1].fixedId)
        assertFalse(verdicts[2].allow)
        assertTrue(verdicts[3].allow)
        assertEquals("call_3", verdicts[3].fixedId)
        assertTrue(verdicts[4].allow)
    }

    @Test
    fun `旧行式调用文本不再被识别也不再被剥离`() {
        val legacy = """
            tool_call: run_code
            id: call_1
            code <<<
            return 1;
            >>>
            description: 示例
        """.trimIndent()
        assertTrue(parseToolCallLineProtocol(legacy).isEmpty())
        assertEquals(legacy, stripLineProtocolCalls(legacy))
    }
}
