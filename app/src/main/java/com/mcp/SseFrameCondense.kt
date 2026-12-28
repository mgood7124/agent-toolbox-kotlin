package com.mcp

import org.json.JSONObject

/**
 * SSE 响应帧瘦身：把 **交给 Token 看板落盘** 的那份帧里「整份请求回声」剥掉。
 *
 * ## 为什么要它
 *
 * Responses API 的 `response.created` / `response.in_progress` 帧把**整份请求**又带回来一遍：
 * instructions（系统提示，实测 2.7 万字符）+ tools（工具 schema，几千到一万字符）+ 元数据。
 * 而 Token 看板给整段 `respText` 的累积额度只有 20000 字符（见 ChatBridge 的 onResponseChunk）——
 * 这一个帧就把额度吃光，后面所有正文 delta 一帧都记不上。
 *
 * 真机事故（2026-12-16）：会话 oa-94aa2c12 / a1ed13d6 的每条 Token 流水 `respText` 都只剩
 * `response.created` 首帧 + 「已截断」标记，**助手回复的正文一个字都没有**。会话日志一旦丢失，
 * 请求流水这个「第二恢复源」也救不回回复正文。瘦身后 created 帧只剩几百字符，
 * 正文 delta 才有空间进 respText。
 *
 * 只动 created / in_progress 两类帧，其余帧原样返回（正文 delta 才是要看的东西）。
 * 解析失败（非 JSON / 结构不认识）时原样返回 —— 绝不能让瘦身把有效帧弄丢。
 */
internal fun condenseStreamFrame(json: String): String {
    // 小帧不值得解析：created/in_progress 带 full echo 时一定远超这个量级。
    if (json.length <= 1500) return json
    val obj = runCatching { JSONObject(json) }.getOrNull() ?: return json
    val type = obj.optString("type")
    if (type != "response.created" && type != "response.in_progress") return json
    val resp = obj.optJSONObject("response") ?: return json
    val instructions = resp.optString("instructions")
    if (instructions.isNotEmpty()) {
        resp.put("instructions", "«已省略 instructions " + instructions.length + " 字符»")
    }
    val tools = resp.optJSONArray("tools")
    if (tools != null) {
        resp.put("tools", "«已省略 tools " + tools.length() + " 个»")
    }
    return obj.toString()
}
