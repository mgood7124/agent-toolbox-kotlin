package com.mcp.mcpbridge

import com.mcp.toolbox.ParamType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 远程 MCP `inputSchema` → 本地 [ParamSpec] 的健壮性回归。
 *
 * 背景：`type` 字段按规范可以是**联合类型**（`["string","null"]`），pydantic / zod
 * 生成的 MCP schema 几乎都这么写。旧实现 `obj["type"]?.jsonPrimitive` 对 JsonArray
 * 抛 IllegalStateException，而异常冒到 `McpRemoteRegistry` 的 runCatching 之后，
 * 代价不是「这个参数退化」，而是**这台服务器上的全部工具都注册失败**。
 */
class JsonSchemaToParamsTest {

    private fun schema(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `联合类型取首个非 null 分支`() {
        val params = JsonSchemaToParams.convert(
            schema(
                """
                {"type":"object","properties":{
                  "query":{"type":["string","null"],"description":"检索词"}
                },"required":["query"]}
                """.trimIndent()
            )
        )
        val p = assertNotNull(params["query"], "参数应被保留")
        assertEquals(ParamType.STRING, p.type, "联合类型应取 string 而不是退化成 JSON")
        assertTrue(p.required, "required 应保留")
        assertEquals("检索词", p.description)
    }

    @Test
    fun `联合类型里 null 在首位也取具体类型`() {
        val params = JsonSchemaToParams.convert(
            schema("""{"type":"object","properties":{"n":{"type":["null","integer"]}}}""")
        )
        assertEquals(ParamType.INTEGER, assertNotNull(params["n"]).type)
    }

    @Test
    fun `类型形状不认识时退化而不抛`() {
        // 嵌套对象 / 纯 null / 空数组都不是合法 type 写法，但一个畸形参数
        // 不该让整台服务器的工具全部消失：退化成 JSON（空 schema）。
        val params = JsonSchemaToParams.convert(
            schema(
                """
                {"type":"object","properties":{
                  "a":{"type":{"nested":"object"}},
                  "b":{"type":null},
                  "c":{"type":[]}
                }}
                """.trimIndent()
            )
        )
        assertEquals(ParamType.JSON, assertNotNull(params["a"]).type)
        assertEquals(ParamType.JSON, assertNotNull(params["b"]).type)
        assertEquals(ParamType.JSON, assertNotNull(params["c"]).type)
    }

    @Test
    fun `数组元素的联合类型同样不乱`() {
        val params = JsonSchemaToParams.convert(
            schema(
                """
                {"type":"object","properties":{
                  "tags":{"type":"array","items":{"type":["string","null"]}}
                }}
                """.trimIndent()
            )
        )
        val p = assertNotNull(params["tags"])
        assertEquals(ParamType.ARRAY, p.type)
        assertEquals(ParamType.STRING, p.items, "items 的联合类型也应取 string")
    }

    @Test
    fun `properties 顺序不同也产生稳定参数顺序`() {
        val a = JsonSchemaToParams.convert(
            schema(
                """
                {"type":"object","properties":{
                  "z":{"type":"string"},
                  "a":{"type":"object","properties":{
                    "y":{"type":"string"},
                    "b":{"type":"integer"}
                  }}
                }}
                """.trimIndent()
            )
        )
        val b = JsonSchemaToParams.convert(
            schema(
                """
                {"type":"object","properties":{
                  "a":{"type":"object","properties":{
                    "b":{"type":"integer"},
                    "y":{"type":"string"}
                  }},
                  "z":{"type":"string"}
                }}
                """.trimIndent()
            )
        )
        assertEquals(listOf("a", "z"), a.keys.toList())
        assertEquals(listOf("a", "z"), b.keys.toList())
        assertEquals(listOf("b", "y"), a["a"]!!.properties.keys.toList())
        assertEquals(listOf("b", "y"), b["a"]!!.properties.keys.toList())
    }
}
