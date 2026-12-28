package com.mcp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CacheRequestShapeTest {
    private fun request(n: Int = 320, edit: Int = -1, effort: String = "none"): String {
        val input = JSONArray()
        repeat(n) { i ->
            input.put(JSONObject().put("type", "function_call").put("call_id", "call$i")
                .put("arguments", if (edit == i) "private-fixture" else "original"))
        }
        return JSONObject().put("instructions", "fixed").put("model", "fixture")
            .put("input", input).put("reasoning", JSONObject().put("effort", effort)).toString()
    }

    private fun capture(raw: String, limit: Int = 1024, prompt: Int = 100031): CacheRequestShape {
        val snapshot = CacheRequestShape.capture(JSONObject(raw))?.measured(prompt)
        val clipped = clipRequestForDisk(raw, limit)
        // 2026-12 起原文存盘：无论是否超过旧上限，请求体都逐字节原样保留
        // （不再有 inputOmitted / 保尾裁剪，见 FlowRequestTrimTest）。
        assertEquals(raw, checkNotNull(clipped))
        return checkNotNull(snapshot)
    }

    @Test fun deepEditBeforeTrim() {
        val diff = capture(request(edit = 260)).compare(capture(request()), 50000)
        assertEquals("history_changed", diff.getString("kind"))
        assertEquals(260, diff.getInt("firstChangedIndex"))
        assertFalse(diff.toString().contains("private-fixture"))
        assertFalse(diff.has("shortfall64"))
    }

    @Test fun effortAndToolChanges() {
        val base = capture(request())
        val changed = capture(request(effort = "max"), Int.MAX_VALUE).compare(base, 0)
        assertEquals("config_changed", changed.getString("kind"))
        assertEquals("reasoning", changed.getJSONArray("fields").getString(0))
        val tools = JSONObject(request()).put("tools", JSONArray().put("private-fixture"))
        val result = capture(tools.toString()).compare(base, 0)
        assertEquals("tools", result.getJSONArray("fields").getString(0))
        assertFalse(result.toString().contains("private-fixture"))
    }

    @Test fun appendAndUnknown() {
        val base = capture(request())
        val after = capture(request(321), prompt = 101000)
        val diff = after.compare(base, 99008)
        assertEquals("append", diff.getString("kind"))
        assertEquals(99968, diff.getInt("reference64"))
        assertEquals(960, diff.getInt("shortfall64"))
        assertFalse(after.compare(base, -1).has("shortfall64"))
        assertEquals("no_baseline", after.compare(null, 0).getString("kind"))
        assertNull(CacheRequestShape.capture(JSONObject(request()).put("inputOmitted", 12)))
    }

    @Test fun persistedShapeRoundTripsAcrossProcessRestart() {
        val previous = capture(request())
        val restored = checkNotNull(CacheRequestShape.fromJson(previous.toJson()))
        val current = capture(request(321), prompt = 101000)
        val diff = current.compare(restored, 99008)
        assertEquals("append", diff.getString("kind"))
        assertEquals(99968, diff.getInt("reference64"))
        assertEquals(960, diff.getInt("shortfall64"))
        assertNull(CacheRequestShape.fromJson(null))
        assertNull(CacheRequestShape.fromJson(JSONObject().put("protocol", "input")))
    }
}
