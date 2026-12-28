package com.mcp.composition.plugin
    
    import com.mcp.LogStore
    import com.mcp.toolbox.ParamSpec
    import com.mcp.toolbox.ParamType
    import com.mcp.toolbox.ToolDef
    import com.mcp.toolbox.tool
    import kotlinx.serialization.json.JsonArray
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.JsonPrimitive
    import kotlinx.serialization.json.booleanOrNull
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.jsonArray
    import kotlinx.serialization.json.jsonObject
    import kotlinx.serialization.json.jsonPrimitive
    
    /**
     * 把 dsh 插件报回来的 JSON Schema 翻成这个仓库的 [ParamSpec]，并包成 [ToolDef]。
     *
     * ## 为什么不是「一个万能参数」
     *
     * 把 dsh 工具的签名塞进单值 `args: json` 参数本可以偷懒，但代价很实在：
     * 模型看到的参数说明就只剩一句「JSON 参数」，它得自己猜字段名 —— 而 dsh 的
     * `parameters` 里本来就有完整 description 与 required。翻译过来等于白拿一份高质量签名，
     * 是这套桥里**唯一值得做**的适配工作。
     *
     * ## 只翻译用得上的子集，遇到不懂的**降级不报错**
     *
     * dsh 用 `oneOf` / `const` / `additionalProperties` 表达联合与封闭结构，
     * 我们的 [ParamType] 没有对应概念。策略是：认得的类型照翻，认不得的降成
     * [ParamType.JSON]（模型可以传任意 JSON）并在描述里附一句原文 schema ——
     * 宁可少约束，也不要「因为一个字段翻不出来就整包工具消失」。
     */
    object DshToolFactory {
    
        /**
         * dsh 的 tool name 直接用作本地工具名，但要加前缀避免撞车。
         *
         * 前缀用 `dsh_` 而不是插件 id：dsh 工具名本身已经是全局唯一的
         * （`working_directory` / `terminal_open` …），加上插件 id 会变成
         * `dsh_tool_terminal_terminal_open` 这种读不出重点的长串。
         * 归属靠 [ToolDef] 注册时的 owner 记录，不靠名字。
         */
        const val PREFIX = "dsh_"
    
        /** 从 list 结果里造工具。 */
        fun build(
            pluginId: String,
            bridge: DshPluginBridge,
            sessionProvider: () -> String?,
            tools: List<JsonObject>,
        ): List<ToolDef> = tools.mapNotNull { spec ->
            runCatching { one(pluginId, bridge, sessionProvider, spec) }
                .onFailure { e ->
                    LogStore.w("DSH", "跳过 dsh 工具 " + spec["name"] + ": " + (e.message ?: ""))
                }
                .getOrNull()
        }
    
        private fun one(
            pluginId: String,
            bridge: DshPluginBridge,
            sessionProvider: () -> String?,
            spec: JsonObject,
        ): ToolDef? {
            val rawName = spec["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (rawName.isEmpty()) return null
            val localName = PREFIX + PluginRegistry.sanitizeToolName(rawName)
            val desc = spec["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val params = parseParams(spec["parameters"])
    
            return tool(localName) {
                description = desc.ifBlank { "dsh 插件 " + pluginId + " 提供的 " + rawName }
                for (p in params) addParam(p)
                handler { args ->
                    // 直接把模型给的参数原样转给插件：schema 已经由宿主校验过一遍，
                    // 这里再做映射只会多一层出错的余地。
                    runCatching { bridge.invoke(rawName, args, sessionProvider()) }
                        .getOrElse { e -> "{\"error\":" + JsonPrimitive(e.message ?: "dsh 工具调用失败") + "}" }
                }
            }
        }
    
        /** [ParamSpec] → DSL 参数。DSL 没有通用 add，这里按类型逐个落到对应方法。 */
        private fun com.mcp.toolbox.ToolDsl.addParam(p: ParamSpec) {
            when (p.type) {
                ParamType.STRING -> string(p.name) { description = p.description; required = p.required }
                ParamType.INTEGER -> integer(p.name) { description = p.description; required = p.required }
                ParamType.NUMBER -> number(p.name) { description = p.description; required = p.required }
                ParamType.BOOLEAN -> boolean(p.name) { description = p.description; required = p.required }
                ParamType.JSON -> json(p.name) { description = p.description; required = p.required }
                // 数组 / 对象参数在 dsh 里常见（argv、env）。我们的 DSL 有 array / obj，
                // 但它们对元素类型有要求；拿不到时退化成 JSON 参数，模型照样能传。
                else -> json(p.name) {
                    description = p.description + "（JSON 值）"
                    required = p.required
                }
            }
        }
    
        /**
         * JSON Schema → [ParamSpec] 列表。
         *
         * 顶层固定是 `{type:"object", properties:{...}, required:[...]}`（dsh 的 defineTool 保证）。
         * `required` 是**数组**（与 OpenAPI 一致），不是每个属性里的布尔 ——
         * 这一点与能力声明里手写的 `parameters`（属性内 required 布尔）不同，别混。
         */
        fun parseParams(schema: kotlinx.serialization.json.JsonElement?): List<ParamSpec> {
            val obj = runCatching { schema?.jsonObject }.getOrNull() ?: return emptyList()
            val props = runCatching { obj["properties"]?.jsonObject }.getOrNull() ?: return emptyList()
            val requiredNames = runCatching {
                obj["required"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
            }.getOrNull() ?: emptySet()
            val out = mutableListOf<ParamSpec>()
            for (key in props.keys) {
                val p = runCatching { props.getValue(key).jsonObject }.getOrNull() ?: continue
                out.add(
                    ParamSpec(
                        name = key,
                        type = mapType(p),
                        description = describe(p),
                        // dsh 的 required 是顶层数组；未列入即可选。默认 false 与它一致。
                        required = key in requiredNames,
                    ),
                )
            }
            return out
        }
    
        private fun mapType(p: JsonObject): ParamType {
            // oneOf / 没有单一 type 的：联合类型，我们表达不了，退成 JSON。
            if (p.containsKey("oneOf") || p.containsKey("anyOf")) return ParamType.JSON
            return when (p["type"]?.jsonPrimitive?.contentOrNull) {
                "string" -> ParamType.STRING
                "integer" -> ParamType.INTEGER
                "number" -> ParamType.NUMBER
                "boolean" -> ParamType.BOOLEAN
                "array" -> ParamType.ARRAY
                "object" -> ParamType.OBJECT
                else -> ParamType.JSON
            }
        }
    
        /** 描述 + 必要的补充（枚举值、元素类型），让模型不必回查原文。 */
        private fun describe(p: JsonObject): String {
            val base = p["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val extras = mutableListOf<String>()
            runCatching { p["enum"]?.jsonArray }.getOrNull()?.let { arr ->
                val values = arr.mapNotNull { it.jsonPrimitive.contentOrNull }
                if (values.isNotEmpty()) extras.add("可选值: " + values.joinToString(" / "))
            }
            runCatching { p["items"]?.jsonObject }.getOrNull()?.let { items ->
                items["type"]?.jsonPrimitive?.contentOrNull?.let { extras.add("数组元素类型: " + it) }
            }
            return if (extras.isEmpty()) base else (base + "（" + extras.joinToString("；") + "）").trim()
        }
    }
    