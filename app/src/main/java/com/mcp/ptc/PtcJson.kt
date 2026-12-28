package com.mcp.ptc

import com.mcp.toolbox.LenientJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON 解析与**安全序列化**的单点出口（批次派发两项都需要，见 [JDispatchBatch]）。
 *
 * ## 为什么需要它
 *
 * 解析放这里的原因（Java 调 kotlinx.serialization 有两个坑）：
 * 1. `Json.parseToJsonElement(s)` 在 Kotlin 里是 companion 方法，Java 直接调会报
 *    “non-static method cannot be referenced from a static context”；
 * 2. `new Json.Default()` 在 Java 侧是 private（Kotlin 的 internal 构造）。
 *
 * 序列化放这里的原因更重要：**Java 侧不该手写 JSON 序列化器**。
 * 上一版 JDispatchBatch 自己用 StringBuilder + 字符码拼 JSON，转义分支手写，
 * 结果把 `\uXXXX` 写成 `\xxxx`（漏了 u），产出非法 JSON ——
 * 模型侧表现是 `Unexpected token in object literal`，而**工具其实已经执行完了**
 *（真机事故：200 次 write_file 全部落盘，却因解析返回值失败而报「0/200 成功」）。
 * 转义这种细节交给 kotlinx.serialization，不自己复刻。
 */
object PtcJson {

    /** 宽松解析（忽略未知键、宽松数值），与宿主其它 JSON 读取同口径。 */
    fun parse(text: String): JsonElement = LenientJson.parseToJsonElement(text)

    /**
     * 取 JSON 字符串原子的文本；不是字符串原子（数字/布尔/null）返回 null。
     *
     * 为什么也收在这里：`JsonPrimitive.content` 在 Java 侧同样落不到实例方法上
     *（它是扩展属性，Java 要写 `JsonPrimitiveKt.content(p)`）。
     */
    fun text(el: JsonElement?): String? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.content
    }

    /**
     * 把任意字符串安全地编码成一个 **JSON 字符串字面量**（含首尾双引号）。
     *
     * 供Java 侧拼小对象时使用：`{"error": " + str("error", msg) + "}"`。
     * 转义由 kotlinx.serialization 负责——**不要在 Java 里手写转义分支**。
     */
    fun str(value: String?): String = LenientJson.encodeToString(JsonPrimitive(value ?: ""))
}