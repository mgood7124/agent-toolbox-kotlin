package com.mcp.deepseek

/**
 * 文本工具调用解析的**公开入口**（供宿主通道复用）。
 *
 * `DeepSeekApi.parseToolCallFromText` 是 `:llm` 的 internal 函数，`:app` 与 Xposed
 * 通道拿不到。这里只做一层转发，不复制解析逻辑 —— 四套协议全认
 * （XML/DSML → JSON → 简化标签 → 中文四行）、破损 DSML 归一化、
 * 参数 JSON 校验全都仍由那一个函数决定，符合 AGENTS.md §4.1 的单一事实源。
 *
 * 调用方：Web 自动化后端（同模块内部直调 internal 版本）、Xposed 通道
 * （`XposedChannelEngine` 经本转发入口）。新增协议只需改一处。
 *
 * @return `(callId, name, argumentsJson)` 三元组列表；无调用返回空列表。
 */
fun parseToolCallsForHost(
    text: String,
    jsonOnly: Boolean = false,
): List<Triple<String, String, String>> = parseToolCallFromText(text, jsonOnly)
