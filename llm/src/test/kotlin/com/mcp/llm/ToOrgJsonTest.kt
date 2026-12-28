package com.mcp.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/** kotlinx JsonElement → org.json 的直接转换：等价于「toString 再 JSONArray 解析」，且不造中间整串。 */
class ToOrgJsonTest {

    private fun sample(): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("type", JsonPrimitive("function"))
            put("function", buildJsonObject {
                put("name", JsonPrimitive("grep"))
                put("description", JsonPrimitive("带 \"引号\" 与换行\n描述"))
                put("parameters", buildJsonObject {
                    put("type", JsonPrimitive("object"))
                    put("required", JsonArray(listOf(JsonPrimitive("pattern"))))
                    put("additionalProperties", JsonPrimitive(false))
                    put("x", JsonPrimitive(42))
                    put("y", JsonPrimitive(1.5))
                })
            })
        })
    }

    @Test
    fun `逐节点转换与字符串往返结果一致`() {
        val src = sample()
        val converted = src.toOrgJson() as JSONArray
        val roundtrip = JSONArray(src.toString())
        assertEquals(roundtrip.toString(), converted.toString())
    }

    @Test
    fun `嵌套对象数组与布尔数字类型保持`() {
        val arr = (sample().toOrgJson() as JSONArray)
        val fn = arr.getJSONObject(0).getJSONObject("function")
        val params = fn.getJSONObject("parameters")
        assertEquals("grep", fn.getString("name"))
        assertEquals(false, params.get("additionalProperties"))
        assertEquals(42, params.getInt("x"))
        assertEquals(1.5, params.getDouble("y"), 0.0)
    }
}
