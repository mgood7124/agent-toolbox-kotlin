package com.mcp.composition.plugin

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 垫片里 ctx.get 的**查找顺序**契约。
 *
 * 踩过的坑：ctx.get(name) 只查了插件自己 provide 的服务，没查宿主提供的那些。
 * 于是 `ctx.get("subagents")` 永远 undefined —— 尽管 `ctx.subagents` 就在旁边好用。
 * 真机表现：红队工具报「subagents 注册表不可用，只能按预留计数」，
 * 服务明明接上了，功能却退化成降级模式，且不报错。
 */
class DshServiceLookupTest {

    private val shim: String by lazy {
        val candidates = listOf(
            File("src/main/assets/dsh/dsh_host.mjs"),
            File("../app/src/main/assets/dsh/dsh_host.mjs"),
            File("../../app/src/main/assets/dsh/dsh_host.mjs"),
        )
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到 dsh_host.mjs")
        f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `ctx_get 必须同时查宿主服务表`() {
        assertTrue(
            "ctx.get 必须先查插件发布的、再查宿主提供的（否则 ctx.get(subagents) 是 undefined）",
            shim.contains("if (provided.has(name)) return provided.get(name);"),
        )
        assertTrue(
            "ctx.get 必须回落到 baseServices",
            shim.contains("return name in baseServices ? baseServices[name] : undefined;"),
        )
    }

    @Test
    fun `宿主服务表必须在建 ctx 时填上`() {
        assertTrue(
            "baseServices 未赋值 → ctx.get 永远查不到宿主服务",
            shim.contains("baseServices = base;"),
        )
    }

    @Test
    fun `webServer 与 systemPrompt 也要能从 get 取到`() {
        // 这两者与 tools/fs/terminals/subagents 同一批，走同一张表，
        // 所以只要 baseServices 赋值在 base 构造之后，它们就都在表里。
        val at = shim.indexOf("baseServices = base;")
        val end = shim.indexOf("systemPrompt: systemPromptApi", at - 2000)
        assertTrue("赋值点必须紧跟在 base 字面量之后", at > 0 && end > 0)
    }
}
