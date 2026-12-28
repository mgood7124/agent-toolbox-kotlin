package com.mcp.composition.plugin
    
    import com.mcp.toolbox.ParamType
    import kotlinx.serialization.json.Json
    import kotlinx.serialization.json.jsonObject
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * dsh 的 JSON Schema → 本地 [com.mcp.toolbox.ParamSpec] 翻译。
     *
     * 为什么值得单独测：dsh 的 schema 是 `{type, properties, required: [...]}`，
     * 而本仓能力声明里手写的那套是「每个属性里带 required 布尔」。**两套语义不同**，
     * 写混了不会报错，只会表现为「可选参数被当成必填」或反过来 ——
     * 模型那边看到的是一份错的签名，调起来一直失败，却看不出是哪一层的问题。
     */
    class DshToolFactoryTest {
    
        private fun parse(text: String) =
            DshToolFactory.parseParams(Json.parseToJsonElement(text).jsonObject)
    
        @Test
        fun required是顶层数组而不是属性里的布尔() {
            val params = parse(
                """
                {"type":"object","properties":{
                  "cd":{"type":"string","description":"进入哪个目录"},
                  "force":{"type":"boolean","description":"强制"}
                },"required":["cd"]}
                """.trimIndent(),
            )
            assertEquals(listOf("cd", "force"), params.map { it.name })
            assertEquals("string 类型", ParamType.STRING, params[0].type)
            // 这一条是本次翻译最容易错的地方：必须看顶层 required 数组。
            assertTrue("cd 在 required 数组里，应为必填", params[0].required)
            assertTrue("force 不在 required 数组里，应为可选", !params[1].required)
            assertEquals("进入哪个目录", params[0].description)
        }
    
        @Test
        fun required缺省即全部可选() {
            // dsh 的 defineTool 允许不写 required。缺失 ≠ 全必填。
            val params = parse(
                """{"type":"object","properties":{"text":{"type":"string"}}}""",
            )
            assertEquals(1, params.size)
            assertTrue("没写 required 时应当是可选的", !params.single().required)
        }
    
        @Test
        fun 基础类型逐项映射() {
            val params = parse(
                """
                {"type":"object","properties":{
                  "s":{"type":"string"},"i":{"type":"integer"},"n":{"type":"number"},
                  "b":{"type":"boolean"},"a":{"type":"array"},"o":{"type":"object"}
                },"required":[]}
                """.trimIndent(),
            )
            val byName = params.associateBy { it.name }
            assertEquals(ParamType.STRING, byName.getValue("s").type)
            assertEquals(ParamType.INTEGER, byName.getValue("i").type)
            assertEquals(ParamType.NUMBER, byName.getValue("n").type)
            assertEquals(ParamType.BOOLEAN, byName.getValue("b").type)
            assertEquals(ParamType.ARRAY, byName.getValue("a").type)
            assertEquals(ParamType.OBJECT, byName.getValue("o").type)
        }
    
        @Test
        fun 联合类型与未知类型退成JSON而不是丢弃() {
            // oneOf 表达的是联合类型，我们的 ParamType 没有对应概念。
            // 退成 JSON（可传任意值）而不是丢掉这个参数 —— 丢掉会让模型永远少传一个字段。
            val params = parse(
                """
                {"type":"object","properties":{
                  "status":{"oneOf":[{"type":"string"},{"type":"null"}]},
                  "weird":{"type":"quantum"}
                },"required":["status"]}
                """.trimIndent(),
            )
            assertEquals(2, params.size)
            assertEquals(ParamType.JSON, params[0].type)
            assertEquals(ParamType.JSON, params[1].type)
            assertTrue("退化成 JSON 也要保留 required", params[0].required)
        }
    
        @Test
        fun 枚举值写进描述让模型不必回查() {
            val params = parse(
                """
                {"type":"object","properties":{
                  "mode":{"type":"string","description":"模式","enum":["fast","slow"]}
                },"required":[]}
                """.trimIndent(),
            )
            val desc = params.single().description
            assertTrue("描述里要带上可选值: " + desc, desc.contains("fast") && desc.contains("slow"))
            assertTrue("原有描述不能丢", desc.contains("模式"))
        }
    
        @Test
        fun 数组元素类型写进描述() {
            val params = parse(
                """
                {"type":"object","properties":{
                  "argv":{"type":"array","description":"参数","items":{"type":"string"}}
                },"required":[]}
                """.trimIndent(),
            )
            assertTrue(params.single().description.contains("string"))
        }
    
        @Test
        fun 畸形schema一律给空清单而不是抛() {
            // 插件报回来的东西不可信：畸形 schema 只该让这个工具「没有参数」，
            // 不该让整包工具加载失败。
            assertEquals(0, DshToolFactory.parseParams(null).size)
            assertEquals(0, parse("""{"type":"object"}""").size)
            assertEquals(0, parse("""{"type":"object","properties":{}}""").size)
            assertEquals(0, DshToolFactory.parseParams(Json.parseToJsonElement("[]")).size)
        }
    
        @Test
        fun 工具名前缀固定加dsh下划线() {
            // 前缀是为了不与本仓工具撞名（working_directory 这类名字很普通）。
            // 不用插件 id 当初前缀：dsh_tool_terminal_terminal_open 读不出重点。
            assertEquals("dsh_", DshToolFactory.PREFIX)
        }
    }
    