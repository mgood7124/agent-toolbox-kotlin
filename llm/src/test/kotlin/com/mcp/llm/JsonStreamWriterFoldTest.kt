package com.mcp.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

/**
 * 流式序列化时**就地折叠** data URL 图片的 base64 载荷（2026-12 治本）。
 *
 * 为什么要有它：请求体里 21 张截图的内联 base64 ≈ 29 MB。若先整份序列化再折叠，
 * 「29MB StringBuilder + 29MB toString + 折叠输出」三份同时在堆（真机 20:04 OOM）。
 * foldBase64 让折叠发生在写值时 —— 峰值不随图片大小增长。
 */
class JsonStreamWriterFoldTest {

    private fun writeFold(v: Any?): String {
        val sw = StringWriter()
        JsonStreamWriter.write(v, sw, foldBase64 = true)
        return sw.toString()
    }

    private fun dataUrl(payload: String): String = "data:image/jpeg;base64," + payload

    @Test
    fun `data URL 的 base64 载荷被折叠成标记`() {
        val payload = "A".repeat(1000)
        val o = JSONObject().put("type", "input_image").put("image_url", dataUrl(payload))
        val out = writeFold(o)
        assertTrue(out.contains("«base64:1000 字符已折叠»"))
        assertFalse("载荷不应原样出现", out.contains(payload))
        // 折叠后的文本仍是合法 JSON
        val back = JSONObject(out)
        assertEquals("input_image", back.getString("type"))
        assertTrue(back.getString("image_url").endsWith("«base64:1000 字符已折叠»"))
    }

    @Test
    fun `不开启 foldBase64 时原样输出`() {
        val payload = "B".repeat(500)
        val o = JSONObject().put("u", dataUrl(payload))
        val sw = StringWriter()
        JsonStreamWriter.write(o, sw)
        assertEquals(o.toString(), sw.toString())
    }

    @Test
    fun `嵌套结构里的 data URL 也折叠`() {
        val payload = "C".repeat(300)
        val o = JSONObject().put("messages", JSONArray().put(
            JSONObject().put("role", "user").put("content", JSONArray().put(
                JSONObject().put("type", "input_image")
                    .put("image_url", dataUrl(payload))
            ))
        ))
        val out = writeFold(o)
        assertTrue(out.contains("«base64:300 字符已折叠»"))
        assertFalse(out.contains(payload))
        // 仍是合法 JSON
        JSONObject(out)
    }

    @Test
    fun `短载荷与普通字符串不动`() {
        val short = "data:image/jpeg;base64,AAAA"
        val plain = "hello world"
        val o = JSONObject().put("s", short).put("p", plain)
        val out = writeFold(o)
        assertEquals(o.toString(), out)
    }

    @Test
    fun `非 base64 字符的 data URL 不折叠`() {
        // 正文里恰好写着 `data:x;base64,` 后面跟着中文 / 空格 —— 不能当载荷折掉。
        val weird = "data:x;base64,这不是 base64"
        val o = JSONObject().put("s", weird)
        assertEquals(o.toString(), writeFold(o))
    }

    @Test
    fun `登记过名字的 data URL 折叠后带文件名`() {
        val payload = "D".repeat(400)
        val url = dataUrl(payload)
        JsonStreamWriter.registerDataUrlName(url, "Screenshot_2026-12-25.jpg")
        val o = JSONObject().put("image_url", url)
        val out = writeFold(o)
        assertTrue(out.contains("«base64:Screenshot_2026-12-25.jpg 400 字符已折叠»"))
        assertFalse(out.contains(payload))
    }

    @Test
    fun `未登记名字时退回只报字符数`() {
        val payload = "E".repeat(400)
        val url = dataUrl(payload)
        // 故意不登记
        val o = JSONObject().put("image_url", url)
        val out = writeFold(o)
        assertTrue(out.contains("«base64:400 字符已折叠»"))
    }
}
