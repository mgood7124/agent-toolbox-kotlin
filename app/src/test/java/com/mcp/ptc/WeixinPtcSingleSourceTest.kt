package com.mcp.ptc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 微信渠道 PTC 判据「单一真源」的防漂移测试。
 *
 * 背景（P0）：「是否走 PTC」在微信链路里曾被写成三份 `PresetRuntime.current?.ptc == true`
 * （提示词组包、工具折叠、直调门控）。三份漂过一次之后，出现的是最坏的组合：
 * 提示词按**普通模式**教模型直调全量工具，而 dispatch 按 **PTC** 拒绝执行 ——
 * 「教 A 禁 A」，模型每轮都调、每轮都被拒，用户看到的是「一直在调工具但不干活」。
 *
 * 这类缺陷不会报错，也不会被编译拦住，只能靠契约钉住：判据只准写在 `ptcActive()` 一处。
 */
class WeixinPtcSingleSourceTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val responder: String by lazy { src("src/main/java/com/mcp/wechat/WeixinLlmResponder.kt") }

    /** 去掉整行注释后再匹配：注释里提到 `ptcActive()` 不该被算成一处真实判据。 */
    private val code: String by lazy {
        responder.lines()
            .filterNot { it.trimStart().let { l -> l.startsWith("//") || l.startsWith("*") || l.startsWith("/*") } }
            .joinToString("\n")
    }

    @Test
    fun `PTC 判据只允许出现一处`() {
        val hits = Regex("""PresetRuntime\.current\?\.ptc\s*==\s*true""").findAll(code).count()
        assertEquals("判据必须在 ptcActive() 内单点定义；出现多处就是「教 A 禁 A」的复发条件", 1, hits)
    }

    @Test
    fun `提示词 工具折叠 门控 三处都走同一个判据`() {
        // 定义处不算调用，扣掉 1 次
        val uses = Regex("""ptcActive\(\)""").findAll(code).count() - 1
        assertTrue(
            "至少应有：ptcContext() 内部 1 处 + 工具折叠 1 处 + 直调门控 1 处，实际 $uses",
            uses >= 3,
        )
    }

    @Test
    fun `DeepSeek 与 OpenAI 组包都传 PTC 上下文`() {
        // 只给 run_code、不给 SDK 用法，模型只能瞎猜（§4.2 要求硬约束 + SDK 两段同时存在）
        assertTrue("DeepSeek 组包缺少 ptc 上下文", responder.contains("ptc = ptcContext()"))
        assertTrue(
            "OpenAI system 组包缺少 ptc 上下文",
            responder.contains("composeOpenAiSystemContent(ptc = ptcContext())"),
        )
    }

    @Test
    fun `工具回执方言跟协议风格走 不再恒用行式`() {
        // 恒用 lineResult 时，xml/json 风格下模型被教成 DSML/JSON、却收到行式回执
        assertTrue("缺少 xml 回执分支", responder.contains("ToolMessages.xmlResults"))
        assertTrue("缺少 json 回执分支", responder.contains("ToolMessages.jsonResults"))
        assertTrue("缺少 line 回执分支", responder.contains("ToolMessages.lineResults"))
    }
}
