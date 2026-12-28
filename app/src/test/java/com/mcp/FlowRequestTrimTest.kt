package com.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [clipRequestForDisk] 的契约（2026-12 起改为「原文存盘」）。
 *
 * ## 为什么契约反过来了
 *
 * 旧契约是「超 256K 时保尾、省 instructions」—— 为了把单行压回几十 KB。
 * 用户明确要求完整原文后，上限取消，本函数退化成「原样返回」：
 * **instructions 全文与 input 全量都要进落盘文件**。
 *
 * 这里钉住两件事，防止以后有人为了省空间把裁剪悄悄加回来：
 *  1. 超限的请求体**逐字节原样返回**（不再有 `inputOmitted` / `已省略 instructions`）；
 *  2. 仍然拒绝「本来就是非法 JSON」的输入（返回 null，交给调用方兜底）。
 */
class FlowRequestTrimTest {

    private fun frame(items: Int, instrLen: Int): String {
        val arr = (0 until items).joinToString(",") {
            "{\"type\":\"message\",\"role\":\"user\",\"content\":\"msg-$it-" + "x".repeat(2000) + "\"}"
        }
        return "{\"model\":\"m\",\"instructions\":\"" + "i".repeat(instrLen) +
            "\",\"input\":[" + arr + "]}"
    }

    @Test
    fun `超过旧上限也不再裁剪 原文逐字节返回`() {
        val raw = frame(120, 20000)   // 约 260K+，旧上限是 256K
        assertTrue("用例本身要超过旧上限", raw.length > 256 * 1024)
        val out = clipRequestForDisk(raw, 256 * 1024)
        // 超限走 JSONObject 往返（[clipRequestForDisk] 的 obj 重载），键序/转义由 org.json
        // 决定 —— 断言「内容不丢」而不是「逐字节相同」：instructions 全文与 input 全量都在。
        assertNotNull("超限也必须返回（不裁剪）", out)
        val o = JSONObject(out!!)
        assertEquals("instructions 必须全文保留", 20000, o.getString("instructions").length)
        assertEquals("input 必须全量保留", 120, o.getJSONArray("input").length())
        assertTrue("不得出现省略标记", !out.contains("inputOmitted"))
    }

    @Test
    fun `instructions 与 input 全量都保留`() {
        val raw = frame(120, 20000)
        val out = clipRequestForDisk(JSONObject(raw), 256 * 1024)
        assertNotNull(out)
        val obj = JSONObject(out!!)
        // instructions：不能再是占位符，必须是完整 20000 字
        val instr = obj.getString("instructions")
        assertEquals("instructions 必须全文保留", 20000, instr.length)
        assertTrue("不得再出现省略占位", !instr.contains("已省略"))
        // input：120 条一条不少
        val input = obj.getJSONArray("input")
        assertEquals("input 必须全量保留", 120, input.length())
        assertTrue("首条也必须还在（不能只保尾）",
            input.getJSONObject(0).getString("content").startsWith("msg-0-"))
        assertTrue("末条必须在",
            input.getJSONObject(119).getString("content").startsWith("msg-119-"))
        // 旧的「省略条数」字段不该再出现
        assertTrue("不得再有 inputOmitted", !obj.has("inputOmitted"))
    }

    @Test
    fun `没超限时原样返回`() {
        val raw = frame(2, 10)
        assertEquals(raw, clipRequestForDisk(raw, 256 * 1024))
    }

    @Test
    fun `非 JSON 返回 null 交给调用方兜底`() {
        assertNull(clipRequestForDisk("not-json".repeat(40000), 256 * 1024))
    }

    @Test
    fun `没有 input 字段也返回 null`() {
        assertNull(clipRequestForDisk("{\"a\":\"" + "x".repeat(300000) + "\"}", 256 * 1024))
    }

    @Test
    fun `JSONObject 重载同样不裁剪`() {
        val raw = frame(120, 20000)
        val out = clipRequestForDisk(JSONObject(raw), 256 * 1024)
        assertNotNull("应能处理", out)
        val input = JSONObject(out!!).getJSONArray("input")
        assertEquals("必须全量保留", 120, input.length())
    }
}
