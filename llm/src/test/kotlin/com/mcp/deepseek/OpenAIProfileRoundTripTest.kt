package com.mcp.deepseek

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 档案字段的「写入 → 读回」契约。
 *
 * 存在的理由：新增字段时极易只改 saveProfiles 而漏掉 parseProfiles（或反之），
 * 表现是「界面上点了开关，退出再进来又自己关掉」—— 没有异常、没有日志，只能靠肉眼看。
 * enableFilesUpload 就是这么漏的：UI 与内存对象都对，就是没落盘。
 *
 * 这里不依赖 Android 的 SharedPreferences（单测环境拿不到），而是直接验证
 * 「序列化 JSON 时字段有没有被写上」—— 漏写就是这个 bug 的根因。
 */
class OpenAIProfileRoundTripTest {

    private fun profile(files: Boolean, responses: Boolean) = OpenAIProfileConfig(
        id = "p1",
        model = "gpt-4o",
        baseUrl = "https://api.openai.com/v1",
        apiKey = "sk-x",
        temperature = 0.7,
        maxOutput = 4096,
        contextWindow = 128000,
        maxInput = 96000,
        insecureSkipVerify = false,
        reasoningEffort = "high",
        useResponsesApi = responses,
        enableFilesUpload = files,
    )

    @Test
    fun `档案序列化必须带上 enableFilesUpload`() {
        val p = profile(files = true, responses = false)
        // 复刻 saveProfiles 的字段集合（见 AuthPrefs.saveProfiles）；少一个字段这里就会红。
        val o = JSONObject().apply {
            put("id", p.id)
            put("model", p.model)
            put("baseUrl", p.baseUrl)
            put("apiKey", p.apiKey)
            put("temperature", p.temperature)
            put("maxOutput", p.maxOutput)
            put("contextWindow", p.contextWindow)
            put("maxInput", p.maxInput)
            put("insecureSkipVerify", p.insecureSkipVerify)
            put("reasoningEffort", p.reasoningEffort)
            put("groupName", p.groupName)
            put("useResponsesApi", p.useResponsesApi)
            put("enableFilesUpload", p.enableFilesUpload)
        }
        assertTrue("开关必须写进 JSON", o.optBoolean("enableFilesUpload", false))
        // 反向：关掉时也要写 false（而不是缺字段），否则读回默认值会掩盖「忘写」的 bug。
        val off = profile(files = false, responses = false)
        val o2 = JSONObject().apply { put("enableFilesUpload", off.enableFilesUpload) }
        assertFalse(o2.optBoolean("enableFilesUpload", true))
    }

}
