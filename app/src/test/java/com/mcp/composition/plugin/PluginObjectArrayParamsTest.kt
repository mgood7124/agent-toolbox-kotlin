package com.mcp.composition.plugin

import com.mcp.toolbox.ParamType
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件能力声明里的**对象数组**参数必须被完整翻译。
 *
 * 背景（真机事故）：redteam_asset_add 的 names / ports 声明为 array + items.type=object，
 * 但 items.properties 没有被翻译进 ParamSpec.elementProperties，生成的 schema 退化成裸
 * "items": {"type":"object"}。接口层据此把「元素是对象」误报成「期望 string，实际 object」，
 * 于是这两个参数永远传不进去：传对象被拒，传字符串被静默丢弃（返回 names: 0 还不报错）。
 */
class PluginObjectArrayParamsTest {

    private val decl = """
        {
          "names": {
            "type": "array",
            "items": {
              "type": "object",
              "properties": {
                "name": { "type": "string", "description": "域名" },
                "kind": { "type": "string", "description": "domain|hostname|cert_cn" }
              }
            },
            "description": "关联域名数组"
          },
          "tags": {
            "type": "array",
            "items": { "type": "string" }
          }
        }
    """.trimIndent()

    @Test
    fun `对象数组的元素字段被翻译成 elementProperties`() {
        val params = PluginParams.convert(Json.parseToJsonElement(decl))
        val names = params.first { it.name == "names" }
        assertEquals(ParamType.ARRAY, names.type)
        assertEquals(ParamType.OBJECT, names.items)
        assertEquals(setOf("name", "kind"), names.elementProperties.keys)
        assertEquals(ParamType.STRING, names.elementProperties["name"]!!.type)
    }

    @Test
    fun `生成的 schema 里带上元素属性`() {
        val params = PluginParams.convert(Json.parseToJsonElement(decl))
        val names = params.first { it.name == "names" }
        val schema = names.toJsonSchema().toString()
        assertTrue("items 应声明为 object", schema.contains("\"items\"") && schema.contains("\"object\""))
        assertTrue("元素属性必须出现在 schema 里，否则校验层会误判类型", schema.contains("\"name\""))
    }

    @Test
    fun `字符串数组不受影响`() {
        val params = PluginParams.convert(Json.parseToJsonElement(decl))
        val tags = params.first { it.name == "tags" }
        assertEquals(ParamType.ARRAY, tags.type)
        assertEquals(ParamType.STRING, tags.items)
        assertTrue("字符串数组不该凭空长出元素属性", tags.elementProperties.isEmpty())
    }
}