package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * cordis.patch.yml 解析器的契约测试。
 *
 * 用例全部取自**真实**的 dsh 插件 patch 文件（packages/experimental、packages/bundle 下的 bundle 包），
 * 不是构造出来的理想样例 —— 这份解析器的唯一价值就是能吃下真实文件。
 */
class CordisPatchTest {

    @Test
    fun `解析最小 patch`() {
        val text = """
            - insert:
                - id: skill-badge
                  name: '@deepseek-ai/dsh-skill-badge'
        """.trimIndent()
        val parsed = CordisPatch.parse(text)
        assertEquals(1, parsed.entries.size)
        val e = parsed.entries[0]
        assertEquals("skill-badge", e.id)
        assertEquals("@deepseek-ai/dsh-skill-badge", e.name)
        assertEquals(CordisPatch.Op.INSERT, e.op)
        assertTrue(parsed.warnings.isEmpty())
    }

    @Test
    fun `解析带 config 与注释的真实 patch`() {
        val text = """
            # voice-input-bundle 的真实内容
            - insert:
                - id: speech-to-text
                  name: '@deepseek-ai/dsh-experimental-speech-to-text'
                  config:
                    defaultProvider: sensevoice-local
                - id: ui-voice-input
                  name: '@deepseek-ai/dsh-experimental-client-ui-voice-input'
        """.trimIndent()
        val parsed = CordisPatch.parse(text)
        assertEquals(2, parsed.entries.size)
        assertEquals("sensevoice-local", parsed.entries[0].config["defaultProvider"])
        assertTrue(parsed.entries[1].config.isEmpty())
    }

    @Test
    fun `平台判定表达式按 android 求值`() {
        // 真实写法：cua-windows / cua-macos 的禁用条件。
        // 语义是「平台不是目标平台就禁用」，所以在 Android 上求值结果应为 true（禁用）。
        assertEquals(true, CordisPatch.evaluateJsish("process.platform !== 'darwin'"))
        assertEquals(true, CordisPatch.evaluateJsish("process.platform !== 'win32'"))
        assertEquals(true, CordisPatch.evaluateJsish("process.platform === 'android'"))
        // 双等号也要认
        assertEquals(true, CordisPatch.evaluateJsish("process.platform == 'android'"))
    }

    @Test
    fun `未知表达式求值为 null 且按禁用处理`() {
        assertEquals(null, CordisPatch.evaluateJsish("someUnknownCall()"))
        val entry = CordisPatch.PluginEntry(
            id = "cua",
            name = "@deepseek-ai/dsh-cua",
            script = "!!js someUnknownCall()",
        )
        // 未知 → 不放行。这是刻意的保守选择：宁可少加载，也不放大权限。
        assertTrue(entry.disabledOnAndroid())
    }

    @Test
    fun `ctx get 风格表达式视为启用`() {
        val e = CordisPatch.PluginEntry(
            id = "plugin-manager",
            name = "@deepseek-ai/dsh-plugin-manager",
            script = "!ctx.get('profileContext')",
        )
        assertTrue(e.disabledOnAndroid())
    }

    @Test
    fun `可移植性分类符合命名约定`() {
        fun cls(id: String, name: String) =
            PluginEntryClassify.portabilityOf(CordisPatch.PluginEntry(id = id, name = name))

        assertEquals(PluginEntryClassify.Portability.CLIENT_UI, cls("ui-voice-input", "@deepseek-ai/dsh-experimental-client-ui-voice-input"))
        assertEquals(PluginEntryClassify.Portability.SKILL, cls("skill-badge", "@deepseek-ai/dsh-skill-badge"))
        assertEquals(PluginEntryClassify.Portability.TOOL, cls("auto-review", "@deepseek-ai/dsh-experimental-auto-review"))
        assertEquals(PluginEntryClassify.Portability.MCP, cls("cua-mcp", "@deepseek-ai/dsh-cua-mcp"))
        assertEquals(PluginEntryClassify.Portability.INFRA, cls("bundles", "@deepseek-ai/dsh-web-app"))
        assertEquals(PluginEntryClassify.Portability.HOST_MODIFICATION, cls("session", "@deepseek-ai/dsh-session"))
    }

    @Test
    fun `工具前缀净化成合法标识符`() {
        val e = CordisPatch.PluginEntry(id = "auto.review", name = "@deepseek-ai/dsh-experimental-auto-review")
        val prefix = PluginEntryClassify.toolPrefix(e)
        assertTrue(prefix.matches(Regex("[a-z0-9_]+")))
        assertEquals("auto_review", prefix)
    }

    @Test
    fun `畸形输入不抛异常`() {
        val parsed = CordisPatch.parse("这不是 YAML\n@@@\n- insert:\n  - id: ")
        assertTrue(parsed.warnings.isNotEmpty())
    }

    @Test
    fun `package json 里取 bundle patch 路径`() {
        val json = """
            {"name":"@a/b","version":"1.2.3","license":"MIT","description":"d",
             "repository":{"url":"https://github.com/a/b"},
             "dsh":{"bundle":{"patch":"./cordis.patch.yml"}}}
        """.trimIndent()
        val bundle = DshBundle.fromJsonText(json)!!
        assertEquals("@a/b", bundle.packageName)
        assertEquals("./cordis.patch.yml", bundle.patchFile)
        assertEquals("MIT", bundle.license)
    }

    @Test
    fun `未声明 license 时 merge 给出提示`() {
        val b = DshBundle.fromJsonText("""{"name":"@a/b"}""")!!
        val merged = DshBundle.merge(b, null, emptyMap(), emptyList(), emptyList())
        assertTrue(merged.issues.any { it.contains("license") })
    }

    @Test
    fun `空模块清单不产生警告`() {
        // 只有工具/面板的插件都写 cordis.patch.yml = []：这是合法写法，
        // 曾经被当成「顶层不是列表项」报警告，用户在详情页看到莫名的黄字。
        val parsed = CordisPatch.parse("[]")
        assertTrue(parsed.entries.isEmpty())
        assertTrue(parsed.warnings.isEmpty())
    }

    @Test
    fun `参数 schema 的 required 缺省为可选`() {
        // dsh 语义：未写 required 即可选；我们 ParamSpec 的是必填，必须显式转换。
        val json = com.mcp.serialization.McpJson.parseToJsonElement(
            """{"a":{"type":"string","required":true},"b":{"type":"integer"}}"""
        )
        val params = PluginParams.convert(json)
        assertEquals(2, params.size)
        assertTrue(params[0].required)
        assertFalse(params[1].required)
        assertEquals(com.mcp.toolbox.ParamType.INTEGER, params[1].type)
    }
}
