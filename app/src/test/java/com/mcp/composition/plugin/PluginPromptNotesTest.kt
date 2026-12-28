package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件「自带说明」（能力声明的 prompt 字段）契约测试。
 *
 * 锁的是三件会**静默失效**的事：
 *  1. 字段解析：只认 `prompt` 一处，写法变了不能默默变空；
 *  2. 长度上限：超长必须截断，否则一份误放大文档就能把系统提示词撑爆；
 *  3. 注入位置：必须走 PluginPromptBinding（受 PLUGIN 分块开关与启用状态双重门控），
 *     而不是在别处硬拼 —— 那样禁用插件后它还在提示词里。
 */
class PluginPromptNotesTest {

    @Test
    fun `prompt 字段支持字符串与对象两种写法`() {
        val asString = PluginCapability.fromJsonText("""{"target":{"id":"p"},"prompt":"先跑 preflight"}""")
        assertEquals("先跑 preflight", asString?.prompt)

        val asObject = PluginCapability.fromJsonText("""{"target":{"id":"p"},"prompt":{"text":"口径别改"}}""")
        assertEquals("口径别改", asObject?.prompt)

        val absent = PluginCapability.fromJsonText("""{"target":{"id":"p"}}""")
        assertEquals("", absent?.prompt)
    }

    @Test
    fun `prompt 超长按上限截断`() {
        val longText = "字".repeat(PluginCapability.MAX_PROMPT_CHARS + 500)
        val cap = PluginCapability.fromJsonText("""{"target":{"id":"p"},"prompt":"$longText"}""")
        assertEquals(PluginCapability.MAX_PROMPT_CHARS, cap?.prompt?.length)
    }

    @Test
    fun `prompt 解析失败不影响工具与钩子`() {
        val cap = PluginCapability.fromJsonText(
            """{"target":{"id":"p"},"prompt":[1,2],"tools":[{"name":"t1"}]}""",
        )
        assertEquals(1, cap?.tools?.size)
        assertEquals("", cap?.prompt)
    }

    @Test
    fun `说明注入走 PluginPromptBinding 且与插件启停同寿命`() {
        val manager = readSource("src/main/java/com/mcp/composition/plugin/PluginManager.kt")
        // 必须在 promptSection 里按 isEnabled 逐插件过滤：禁用即从提示词消失。
        val start = manager.indexOf("fun promptSection(): String")
        assertTrue("应有 promptSection", start >= 0)
        val block = manager.substring(start, start + 2000)
        assertTrue("必须跳过未启用的插件", block.contains("if (!isEnabled(bundle.id)) continue"))
        assertTrue("必须把说明拼进去", block.contains("promptNotesOf(bundle)"))
        // 组包器一侧仍是 provider 现取（运行期启停不需要重启）。
        val composer = readSource("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
        assertTrue("插件段必须走 provider 现取", composer.contains("PluginPromptBinding.current()"))
        assertTrue(
            "插件段必须受 PLUGIN 分块开关控制（用户要能整体关掉）",
            composer.contains("PromptBlockId.PLUGIN"),
        )
    }

    private fun readSource(rel: String): String {
        val bases = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.take(4).toList()
        for (base in bases) {
            for (r in listOf(rel, "app/$rel")) {
                val f = java.io.File(base, r)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到文件：$rel")
    }
}