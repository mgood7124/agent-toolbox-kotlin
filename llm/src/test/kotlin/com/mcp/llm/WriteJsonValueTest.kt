package com.mcp.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.StringWriter

/**
 * 流式 JSON 序列化（[OpenAIClient.writeJsonValue]）与 `JSONObject.toString()` 等价。
 *
 * 为什么要有这个测试：writeBody 改成流式写（避免 4.7MB 请求体序列化时的三份大数组
 * 撑爆堆 —— 真机 OOM 现场）。流式版是手写的，必须保证输出的 JSON 与 org.json 的
 * 完全一致（否则上游解析会出问题）。
 */
class WriteJsonValueTest {

    private fun serialize(obj: Any?, limit: Int = 256 * 1024): String {
        val sw = StringWriter()
        val cap = StringBuilder()
        // writeJsonValue 是 OpenAIClient 的实例方法 —— 用反射拿一个实例太麻烦；
        // 这里直接验证「输出文本」== JSONObject.toString()。
        val c = OpenAIClient(OpenAIClientConfig())
        c.writeJsonValue(obj, sw, cap, limit)
        return sw.toString()
    }

    @Test
    fun `简单对象与 org_json 输出一致`() {
        val o = JSONObject()
            .put("model", "DeepSeek-Flash-1214")
            .put("stream", true)
            .put("temperature", 0.7)
            .put("n", 3)
            .put("nothing", JSONObject.NULL)
        assertEquals(o.toString(), serialize(o))
    }

    @Test
    fun `嵌套数组与转义一致`() {
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "user").put("content", "he said \"hi\"\nline2\t\u0001"))
        arr.put(JSONObject().put("role", "assistant").put("content", "ok"))
        val o = JSONObject().put("messages", arr).put("tools", JSONArray().put(JSONObject().put("name", "run_code")))
        assertEquals(o.toString(), serialize(o))
    }

    @Test
    fun `capture 有上限且是前缀`() {
        val big = "x".repeat(1000)
        val o = JSONObject().put("a", big).put("b", big)
        val sw = StringWriter()
        val cap = StringBuilder()
        val c = OpenAIClient(OpenAIClientConfig())
        c.writeJsonValue(o, sw, cap, 64)
        assertEquals(64, cap.length)
        assertEquals(sw.toString().substring(0, 64), cap.toString())
    }
}
