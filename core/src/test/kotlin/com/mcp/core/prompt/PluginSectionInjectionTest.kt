package com.mcp.core.prompt

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件提示词段**只注入一次**的契约。
 *
 * 回归背景（真机实测）：同一条 system 里 `[MODE: UNRESTRICTED SANDBOX` 出现两次，
 * 中间隔着记忆索引。根因是两条组装路径各取了一遍插件段：
 *  ① ChatBridge.buildOpenAIVolatileContent 的 `VolatilePart("plugin_sections", …)`；
 *  ② composeOpenAiVolatileSections 在函数体里**自己又取了一遍** PluginPromptBinding。
 * 两份都拼进易变消息，25KB 的插件正文每轮多付一遍。
 *
 * ## 为什么这里用源码断言，而不是直接调那个函数
 *
 * [SystemPromptComposer] 是 class，构造要 Android `Context` 与 `SkillRepository`，
 * 在 core 的 JVM 单测里 new 不出来。而真正要守的契约只有一条 ——
 * 「composeOpenAiVolatileSections 的函数体里**不得**再自己读 PluginPromptBinding」。
 * 把它做成源码断言，比造一堆 Android 桩更直接，也不会因为桩与真实实现漂移而假绿。
 * 渲染层（拿到什么就渲染什么）由 [RegistrablePromptBlockTest] 的
 * `易变插件段可进入独立易变消息` 覆盖。
 */
class PluginSectionInjectionTest {

    @After
    fun tearDown() {
        PluginPromptBinding.sectionsProvider = null
    }

    private fun composerSource(): String {
        // 尝试两个相对路径：Gradle test 的 workingDir 可能是模块根，也可能是仓库根。
        val rel = "src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt"
        val f = listOf(File(rel), File("core/$rel")).firstOrNull { it.isFile }
        assertTrue("找不到 SystemPromptComposer.kt（workingDir=" + File(".").absolutePath + "）", f != null)
        return f!!.readText()
    }

    /**
     * 取出 `fun composeOpenAiVolatileSections(` 到下一个成员声明之前的那一段。
     *
     * 不能用大括号配平：它是**表达式体**（`): String = renderOpenAiVolatileSections(`），
     * 函数体没有 `{}`，按大括号找会截出空串，断言随之假绿。
     */
    private fun volatileFunctionBody(src: String): String {
        val head = src.indexOf("fun composeOpenAiVolatileSections(")
        if (head < 0) return ""
        // 成员边界：下一个 "\n    /**" 或 "\n    fun " 或 "\n    override "
        val candidates = listOf(
            src.indexOf("\n    /**", head),
            src.indexOf("\n    fun ", head),
            src.indexOf("\n    override ", head),
        ).filter { it > head }
        val end = candidates.minOrNull() ?: src.length
        return src.substring(head, end)
    }

    @Test
    fun `易变段组装不得自己取插件段`() {
        val body = volatileFunctionBody(composerSource())
        assertTrue("没找到 composeOpenAiVolatileSections 的函数体，断言会假绿", body.isNotEmpty())
        assertTrue(
            "函数体里不应再出现 PluginPromptBinding.registeredSections()：" +
                "那会和调用方的 plugin_sections 段重复注入同一份正文",
            !body.contains("registeredSections()"),
        )
        // 反向确认：它确实是通过参数拿的
        assertTrue("应改为透传参数 pluginSections", body.contains("pluginSections = pluginSections"))
    }

    @Test
    fun `渲染层收到同一段两次时原样输出两次（去重责任在调用方）`() {
        // 这条锁的是「渲染层不做隐式去重」—— 否则重复会被悄悄吞掉，
        // 排查时看不到真实情况。
        val rendered = renderOpenAiVolatileSections(
            todoContext = null,
            operationHistory = "",
            complete = true,
            pluginSections = listOf("A_MARK", "A_MARK"),
        )
        assertEquals(2, countOf(rendered, "A_MARK"))
    }

    private fun countOf(s: String, sub: String): Int {
        var c = 0
        var i = 0
        while (true) {
            val at = s.indexOf(sub, i)
            if (at < 0) return c
            c++
            i = at + sub.length
        }
    }

    @Test
    fun `DeepSeek 分块链把易变插件段垫到最后`() {
        // 前缀缓存按内容前缀匹配：某个易变段若排在稳定段中间，它一变，
        // 后面所有稳定段跟着重算。这条锁住「易变段一律垫底」的排位。
        val body = pluginTailBody(composerSource())
        assertTrue("没找到分块链尾部的插件段排位逻辑", body.isNotEmpty())
        // stable 在前、volatile 在后，且 volatile 是最后被加进返回值的
        val iStable = body.indexOf("filter { (id, _) -> id.stable }")
        val iVolatile = body.indexOf("filter { (id, _) -> !id.stable }")
        assertTrue("应有 stable 过滤", iStable >= 0)
        assertTrue("应有 volatile 过滤", iVolatile >= 0)
        assertTrue("stable 必须先于 volatile 被收集", iStable < iVolatile)
        val iReturn = body.indexOf("identityBlocks + stablePlugin + volatilePlugin")
        assertTrue("返回顺序必须是 identity → stablePlugin → volatilePlugin", iReturn >= 0)
    }

    private fun pluginTailBody(src: String): String {
        val head = src.indexOf("val pluginSections = PluginPromptBinding.registeredSections()")
        if (head < 0) return ""
        val end = src.indexOf("\n    }", head)
        return if (end > head) src.substring(head, end) else src.substring(head)
    }
}
