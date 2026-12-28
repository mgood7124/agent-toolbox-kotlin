package com.mcp.mcpbridge

import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * JSON Schema -> 本地 ParamSpec 映射。
 *
 * 远程 MCP 工具的 inputSchema 是标准 JSON Schema；本地 ToolDef 用 Map<String, ParamSpec>。
 * 这里做「够用即可」的转换：常见类型直通，复杂/未知类型退化为 JSON（空 schema），
 * 保证远程工具能被本地 LLM 看到与调用，不因 schema 差异注册失败。
 */
object JsonSchemaToParams {

    fun convert(schema: JsonObject): Map<String, ParamSpec> {
        val props = schema["properties"] as? JsonObject ?: return emptyMap()
        val required = requiredSet(schema)
        val out = LinkedHashMap<String, ParamSpec>()
        // properties 的插入序由远端服务器决定，不承诺跨重连/重启稳定。
        // 顺序会进入 tools JSON、PTC SDK 签名和工具清单，进而影响前缀缓存；
        // 名字才是参数身份，这里统一按名字排序（嵌套对象递归同样生效）。
        for ((key, value) in props.entries.sortedBy { it.key }) {
            val obj = value as? JsonObject ?: continue
            out[key] = param(key, obj, required.contains(key))
        }
        return out
    }

    private fun requiredSet(schema: JsonObject): Set<String> {
        val arr = schema["required"] as? JsonArray ?: return emptySet()
        val out = mutableSetOf<String>()
        for (e in arr) {
            val s = (e as? JsonPrimitive)?.contentOrNull
            if (s != null) out.add(s)
        }
        return out
    }

    /**
     * 读 JSON Schema 的 `type` 字段，兼容联合类型。
     *
     * 标准允许 `"type": ["string", "null"]`，而 pydantic / zod 生成的 MCP schema
     * 几乎都用这种写法。旧实现是 `obj["type"]?.jsonPrimitive`：对 JsonArray 它会抛
     * IllegalStateException（kotlinx 走的是 `error(...)`，不是 IllegalArgumentException），
     * 异常冒到 McpRemoteRegistry 的 runCatching，后果不是「这个参数退化」而是
     * 「这台服务器上所有工具都注册失败」，UI 只显示一句内部异常文本。
     *
     * 联合类型取第一个非 "null" 的具体类型：`["string","null"]` 能传的值主体就是 string。
     * 全为 null、或形状不认识时返回 null，由 [mapType] 退化为 JSON（空 schema）。
     */
    private fun typeName(el: JsonElement?): String? = when (el) {
        null -> null
        is JsonPrimitive -> el.contentOrNull
        is JsonArray -> el.asSequence()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .firstOrNull { it != "null" }
        else -> null
    }

    private fun param(name: String, obj: JsonObject, required: Boolean): ParamSpec {
        val typeStr = typeName(obj["type"])
        val description = (obj["description"] as? JsonPrimitive)?.contentOrNull ?: ""
        val enumValues = (obj["enum"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()
        val default = obj["default"]
        val type = mapType(typeStr)
        var items: ParamType? = null
        var elementProps: Map<String, ParamSpec> = emptyMap()
        var properties: Map<String, ParamSpec> = emptyMap()
        if (type == ParamType.ARRAY) {
            val itemObj = obj["items"] as? JsonObject
            items = mapType(typeName(itemObj?.get("type")))
            if (items == ParamType.OBJECT && itemObj != null) {
                elementProps = convert(itemObj)
            }
        } else if (type == ParamType.OBJECT) {
            properties = convert(obj)
        }
        return ParamSpec(
            name = name,
            type = type,
            description = description,
            required = required,
            enumValues = enumValues,
            default = default,
            items = items,
            properties = properties,
            elementProperties = elementProps,
        )
    }

    private fun mapType(typeStr: String?): ParamType = when (typeStr) {
        "string" -> ParamType.STRING
        "integer" -> ParamType.INTEGER
        "number" -> ParamType.NUMBER
        "boolean" -> ParamType.BOOLEAN
        "array" -> ParamType.ARRAY
        "object" -> ParamType.OBJECT
        else -> ParamType.JSON
    }
}
