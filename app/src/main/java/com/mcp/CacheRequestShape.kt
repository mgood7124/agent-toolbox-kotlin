package com.mcp

import org.json.JSONArray
import org.json.JSONObject

/** 仅保留上一轮的分项摘要，不持有请求对象或正文。只用于诊断，不参与请求重放。 */
internal class CacheRequestShape private constructor(
    private val protocol: String,
    private val fields: LongArray,
    private val items: LongArray,
    private val prompt: Int,
) {
    companion object {
        private val names = listOf("model", "instructions", "tools", "reasoning", "reasoning_effort", "thinking", "tool_choice")

        fun capture(body: JSONObject): CacheRequestShape? {
            if (body.has("inputOmitted")) return null
            val key = if (body.has("input")) "input" else "messages"
            val input = body.optJSONArray(key) ?: return null
            return CacheRequestShape(key, LongArray(names.size) { digest(body.opt(names[it])) },
                LongArray(input.length()) { digest(input.opt(it)) }, 0)
        }

        /** 读取持久化摘要；旧/损坏文件返回 null，不能影响当前请求。 */
        fun fromJson(obj: JSONObject?): CacheRequestShape? {
            if (obj == null) return null
            val protocol = obj.optString("protocol").takeIf { it.isNotEmpty() } ?: return null
            val fieldArray = obj.optJSONArray("fields") ?: return null
            val itemArray = obj.optJSONArray("items") ?: return null
            if (fieldArray.length() != names.size) return null
            val prompt = obj.optInt("prompt", -1)
            if (prompt < 0) return null
            val fields = LongArray(fieldArray.length()) { fieldArray.optLong(it) }
            val items = LongArray(itemArray.length()) { itemArray.optLong(it) }
            return CacheRequestShape(protocol, fields, items, prompt)
        }

        // 直接遍历已解析的字段，避免为大工具结果或图片再序列化整段 JSON。
        private fun digest(value: Any?, depth: Int = 0): Long {
            require(depth < 96)
            var hash = -3750763034362895579L
            fun mix(n: Long) { hash = (hash xor n) * 1099511628211L }
            when (value) {
                null -> return 0L
                is JSONArray -> {
                    mix(1L)
                    for (i in 0 until value.length()) mix(digest(value.opt(i), depth + 1))
                }
                is JSONObject -> {
                    mix(2L)
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        mix(digest(key, depth + 1))
                        mix(digest(value.opt(key), depth + 1))
                    }
                }
                else -> {
                    mix(if (value is String) 3L else 4L)
                    for (c in value.toString()) mix(c.code.toLong())
                }
            }
            return hash
        }
    }

    // 发送时还不知道输入用量，收到 Usage 后才绑定实际值。数组只读，复用即可。
    fun measured(prompt: Int) = CacheRequestShape(protocol, fields, items, prompt)

    /** 跨进程持久化用的摘要快照：只含分项哈希/数组，不存正文。 */
    fun toJson(): JSONObject = JSONObject().apply {
        put("protocol", protocol)
        put("prompt", prompt)
        put("fields", JSONArray().apply { fields.forEach { put(it) } })
        put("items", JSONArray().apply { items.forEach { put(it) } })
    }

    fun compare(previous: CacheRequestShape?, hit: Int): JSONObject = JSONObject().apply {
        if (previous == null || protocol != previous.protocol) {
            put("kind", if (previous == null) "no_baseline" else "protocol_changed")
            return@apply
        }
        val changed = names.indices.filter { fields[it] != previous.fields[it] }.map { names[it] }
        val common = minOf(items.size, previous.items.size)
        val first = (0 until common).firstOrNull { items[it] != previous.items[it] } ?: common
        val kind = when {
            changed.isNotEmpty() -> "config_changed"
            first < previous.items.size -> "history_changed"
            items.size > previous.items.size -> "append"
            else -> "same"
        }
        put("kind", kind)
        if (changed.isNotEmpty()) put("fields", JSONArray(changed))
        if (first < previous.items.size) put("firstChangedIndex", first)
        // 64 是该网关的实测块粒度，仅作参照，不能据此断言是 TTL 或丢片。
        if ((kind == "append" || kind == "same") && hit in 0..prompt) {
            val reference = minOf(prompt, previous.prompt) / 64 * 64
            put("reference64", reference)
            put("shortfall64", (reference - hit).coerceAtLeast(0))
        }
    }
}
