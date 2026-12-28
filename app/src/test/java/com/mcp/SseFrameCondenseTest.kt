package com.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SSE 帧瘦身（[condenseStreamFrame]）的契约。
 *
 * 背景：Responses API 的 response.created 帧把整份请求回声（instructions 2.7 万字符 + tools）
 * 又带回来，一次吃光 onResponseChunk 的 20000 字符额度，导致 respText 只剩首帧、
 * 助手正文 delta 一帧都没记上（真机事故 oa-94aa2c12 / a1ed13d6）。
 */
class SseFrameCondenseTest {

    private fun createdFrame(instructions: String, tools: Int): String {
        val toolsArr = (0 until tools).joinToString(",") {
            "{\"type\":\"function\",\"name\":\"t$it\",\"parameters\":{\"type\":\"object\"}}"
        }
        return "{\"type\":\"response.created\",\"sequence_number\":0,\"response\":{" +
            "\"id\":\"resp_1\",\"model\":\"m\",\"instructions\":\"" + instructions + "\"," +
            "\"tools\":[" + toolsArr + "]}}"
    }

    @Test
    fun `created 帧剥掉 instructions 与 tools`() {
        val frame = createdFrame("x".repeat(20000), 20)
        assertTrue("原始帧应远超阈值", frame.length > 20000)

        val out = condenseStreamFrame(frame)

        val obj = JSONObject(out)
        val resp = obj.getJSONObject("response")
        assertTrue("instructions 应被替换成占位", resp.getString("instructions").contains("已省略"))
        assertTrue("tools 应被替换成占位", resp.getString("tools").contains("已省略"))
        assertEquals("瘦身后应只剩几百字符", true, out.length < 1500)
        assertEquals("其他字段要保真", "resp_1", resp.getString("id"))
        assertEquals("type 不变", "response.created", obj.getString("type"))
    }

    @Test
    fun `正文 delta 帧原样返回`() {
        val frame = "{\"type\":\"response.output_text.delta\",\"delta\":\"你好\"}"
        assertEquals(frame, condenseStreamFrame(frame))
    }

    @Test
    fun `小帧不做解析`() {
        val frame = "{\"type\":\"response.created\"}"
        assertEquals(frame, condenseStreamFrame(frame))
    }

    @Test
    fun `坏 JSON 原样返回`() {
        val frame = "not a json {{{{".padEnd(2000, 'x')
        assertEquals(frame, condenseStreamFrame(frame))
    }

    @Test
    fun `completed 帧原样返回不受影响`() {
        val completed = "{\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":10}}}"
        assertEquals(completed, condenseStreamFrame(completed))
    }
}
