package com.mcp

import org.json.JSONObject

/**
 * 请求体落盘前的处理（[clipRequestForDisk]）：**原样保留**。
 *
 * ## 现状（2026-12 起：原文存盘）
 *
 * 本函数**不再裁剪**，只做两件事：确认报文是合法 JSON 且带 `input` 数组，然后原样返回。
 * `instructions` 全文与 `input` 全量都进落盘文件。
 *
 * ## 历史（为什么这里曾经有裁剪逻辑）
 *
 * 以前 reqText 有 256K 字符上限，一超就按「保留开头、截掉尾巴」裁 —— 而 input 数组的
 * **尾部才是最新的历史**，于是想拿流水恢复对话时恰恰缺了最新部分（真机 a1ed13d6 / 94aa2c12，
 * seq 2352：原文 1.8M 字符裁到只剩前 141 条）。后来改成「保尾 + 把 instructions 换成占位，
 * 被舍弃的条数记在 `inputOmitted` 里」，靠各轮并集覆盖完整历史。
 *
 * 用户明确要求完整原文后，上限取消，那套逻辑整体删除：
 * 保留策略改为**条数**（只留最后 10 条，见 [com.mcp.data.TokenFlowStore.KEEP_LINES]），
 * 单条多大都照存。别再把它当裁剪器用。
 *
 * 返回 null 表示「处理不了」（非 JSON / 没有 input 数组）—— 调用方退回 clipForDisk。
 */
internal fun clipRequestForDisk(raw: String, limit: Int): String? {
    if (raw.length <= limit) return raw
    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    return clipRequestForDisk(obj, limit)
}

/**
 * 同 [clipRequestForDisk]，但直接吃已经解析好的请求体。
 *
 * 为什么需要这个重载：OpenAIClient 的 rawCapture 文本上限 256K（抄满就停），
 * 传出来的 rawBuffer 是**被截断的非法 JSON** → 字符串版永远解析失败 → 退回硬截断，
 * 详情弹窗只剩开头、看不到最新上下文。而 onRequest(json, body) 那一刻 body 还是完整的，
 * 就在这里按「保尾」裁一份。
 */
internal fun clipRequestForDisk(obj: JSONObject, limit: Int): String? {
    val input = obj.optJSONArray("input") ?: return null
    if (input.length() == 0) return null
    // 不裁剪：整份请求体原样序列化（instructions 全文 + input 全量）。
    // 唯一例外是调用方传进来的报文本身已损坏（解析失败 → 上面返回 null，退回 clipForDisk）。
    return obj.toString()
}
