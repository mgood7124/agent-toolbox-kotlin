package com.mcp.ptc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * run_code 程序内一次子调用的摘要，随 run_code 结果 JSON 的 `calls` 字段回给前端。
 *
 * 子调用**不进模型主历史**（省上下文是 PTC 的初衷之一），但人要看得见：前端
 * （chat.html / chat_desktop.html 的 `renderPtcCalls`）据此在 run_code 卡片里列出
 * 「程序内部调用了哪些工具、每个成没成、耗时多少」。
 *
 * 字段契约（前后端各改一侧必须同步）：
 *  - name   工具名
 *  - ok     该子调用是否成功
 *  - ms     耗时（毫秒）
 *  - error  仅失败时带上（截断 200 字符，控制结果体积）
 */
data class PtcCallSummary(
    val name: String,
    val ok: Boolean,
    val ms: Long,
    val error: String? = null
)

/**
 * 摘要列表 → JSON 数组。
 *
 * 单条体积很小（name/ok/ms，失败才带 error），但仍按 [MAX_CALLS_IN_RESULT] 截断：
 * 200 次子调用的全量清单既撑大结果又没人看，超出部分用 truncated 标记说明。
 */
/**
 * 摘要列表 → JSON 数组（`{name, ok, ms, error?}`）。
 *
 * `calls` 是**给前端渲染用的**（谁被调了、成没成、多少毫秒），模型侧不需要。
 * 既然它本来就要逐字进模型上下文，就不能塞 `arguments/result` 这类大字段——
 * 那会把一次运行的调用明细全灌进历史（实测平均 77 字符/条）。见 [List.toModelFacingJson]。
 */
fun List<PtcCallSummary>.toJsonArray(): JsonArray = buildJsonArray {
    forEach { c ->
        add(
            buildJsonObject {
                put("name", c.name)
                put("ok", c.ok)
                put("ms", c.ms)
                if (!c.ok && !c.error.isNullOrBlank()) put("error", c.error.take(200))
            }
        )
    }
}

/** run_code 结果里最多列出多少条子调用（超出只计数、不再展开）。 */
const val MAX_CALLS_IN_RESULT = 50

/**
 * **模型面**的子调用摘要：只有「哪个工具 + 成没成」，不带耗时与错误原文。
 *
 * ⚠️ 当前 [toJsonArray] / 本函数**都不再**被 run_code 结果使用：
 * `calls` 必须带 name/ok/ms/error 才能让前端卡片渲染出一行行「工具名 + 耗时」——
 * 历史回放还会把落盘明细（PtcToolPayload）叠加上去，而落盘明细的键是 name/durationMs/error，
 * 两者形状不同、由前端 `renderPtcCalls` / `renderPtcRows` 统一兜住（见 chat.html、chat_desktop.html）。
 * 若哪天要回到「模型面只给名字」，记得同步改前端兜底逻辑，否则会退化成一堆「工具」。
 *
 * 失败时**保留**名字：模型据此知道是哪一个子调用挂了。
 */
fun List<PtcCallSummary>.toModelFacingJson(): JsonArray = buildJsonArray {
    forEach { c ->
        add(JsonPrimitive(if (c.ok) c.name else c.name + "!"))
    }
}
