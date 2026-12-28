package com.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [escapeBareControlChars] 的回归测试。
 *
 * 动机：模型在 arguments 的字符串值里写多行内容（代码 / SQL / prompt）时，
 * 常把换行原样写进去 —— 严格来说非法 JSON。旧实现直接判「无法校验」并触发
 * 整轮重试，而模型的下一版往往还是同样写法（实测连续 4 次）。
 */
class EscapeBareControlCharsTest {

    /** 合法 JSON 必须一字不动（恒等变换），否则会把正常请求改坏。 */
    @Test
    fun `合法 JSON 原样返回`() {
        val ok = "{\n  \"a\": 1,\n  \"b\": \"x\\ny\"\n}"
        assertEquals(ok, escapeBareControlChars(ok))
    }

    /** 字符串里的裸换行 / 制表符被转义，结构层换行保持原样。 */
    @Test
    fun `字符串内裸控制字符被转义`() {
        val broken = "{\"code\":\"line1\nline2\ttab\"}"
        val fixed = escapeBareControlChars(broken)
        assertTrue("结构层换行不该被吃掉", fixed.startsWith("{\"code\":\""))
        val obj = Json.parseToJsonElement(fixed).jsonObject
        assertEquals("line1\nline2\ttab", obj["code"]!!.jsonPrimitive.content)
    }

    /** 已经转义过的内容不能被二次转义（\\\\n 要保持为字面量 n）。 */
    @Test
    fun `已转义的序列不被二次转义`() {
        val ok = "{\"a\":\"x\\ny\"}"
        val fixed = escapeBareControlChars(ok)
        assertEquals("x\ny", Json.parseToJsonElement(fixed).jsonObject["a"]!!.jsonPrimitive.content)
    }

    /** 结构层（字符串外）的换行与缩进必须保留，否则 JSON 仍可解析但语义变了。 */
    @Test
    fun `结构层空白保持不变`() {
        val broken = "{\n\t\"a\": \"x\ny\"\n}"
        val fixed = escapeBareControlChars(broken)
        assertNotNull(Json.parseToJsonElement(fixed).jsonObject)
        assertTrue(fixed.contains("{\n\t\"a\": "))
    }

    /** 引号内的转义引号不能把状态机带偏。 */
    @Test
    fun `转义引号不影响字符串边界判定`() {
        val broken = "{\"a\":\"say \\\"hi\\\"\nbye\"}"
        val obj = Json.parseToJsonElement(escapeBareControlChars(broken)).jsonObject
        assertEquals("say \"hi\"\nbye", obj["a"]!!.jsonPrimitive.content)
    }
}
