package com.mcp.ptc

import com.mcp.core.llm.BackendType
import com.mcp.core.prompt.toolRepairDialect
import com.mcp.toolbox.ToolProtocolStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「工具回执方言按后端走」的防漂移测试。
 *
 * 背景（真机事故）：OpenAI 兼容后端（原生 function calling）的会话里，工具参数写错时
 * 回执教的是**旧行式**口径 ——「多行值必须用 content <<< … >>> 定界块包裹」。
 * 而原生后端的 arguments 是 JSON 对象，那个定界块根本不存在 —— 模型照着改只会再错一次。
 *
 * 两层断言：
 *  1. 行为层：方言判据本身（core 层单测也在跑，这里再钉一遍 app 侧用到的组合根）。
 *  2. 接线层：app 侧各处**必须**走后端判据，不能又写回「只看会话协议风格」。
 */
class BackendDialectContractTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val sessionToolboxes by lazy { src("app/src/main/java/com/mcp/composition/SessionToolboxes.kt") }
    private val chatBridge by lazy { src("app/src/main/java/com/mcp/ChatBridge.kt") }
    private val agentOrchestrator by lazy { src("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt") }
    private val weixin by lazy { src("app/src/main/java/com/mcp/wechat/WeixinLlmResponder.kt") }
    private val batchTools by lazy { src("app/src/main/java/com/mcp/BatchTools.kt") }
    private val fileTools by lazy { src("app/src/main/java/com/mcp/FileTools.kt") }
    private val toolRuntime by lazy { src("app/src/main/java/com/mcp/composition/ToolRuntime.kt") }

    @Test
    fun `OpenAI 后端的方言恒为 function calling`() {
        assertEquals(
            ToolProtocolStyle.FUNCTION_CALLING,
            toolRepairDialect(BackendType.OPENAI, com.mcp.core.prompt.PresetPromptOverride.ProtocolStyle.LINE),
        )
    }

    @Test
    fun `会话工具箱的方言由后端决定而不是只看会话协议风格`() {
        assertTrue(
            "会话桶应装方言解析器（后端会变，快照会过期）",
            sessionToolboxes.contains("box.dispatchStyleProvider = {"),
        )
        assertTrue(
            "会话桶的方言应走后端判据",
            sessionToolboxes.contains("toolRepairDialect("),
        )
        assertTrue(
            "组合根应注入后端读取器",
            toolRuntime.contains("SessionToolboxes.bind(runtime) { auth.getBackend() }"),
        )
    }

    @Test
    fun `直调拒绝文案按后端分派`() {
        assertTrue(
            "主链路应按后端分派",
            chatBridge.contains("ptcDirectCallRejectionFor(name, auth.getBackend(), currentPtcStyle(sid))"),
        )
        assertTrue(
            "子 Agent 应按后端分派",
            agentOrchestrator.contains("ptcDirectCallRejectionFor(name, auth.getBackend())"),
        )
        assertTrue(
            "微信链路应按后端分派",
            weixin.contains("ptcDirectCallRejectionFor(name, auth.getBackend())"),
        )
        // 批量执行**不再**参与这道门控 —— 它的每个 step 是程序内子调用，
        // 与 run_code 里的 tools.xxx() 同类；对它们套「PTC 只能直调 run_code」
        // 会让 batch_execute 在 PTC 会话下 100% 失效（批内连 read_file 都被拒）。
        // 这里钉住「别再把它加回去」。
        assertFalse(
            "批量执行的 step 不该再过一次直调门控（PTC 会话下会让整批必失败）",
            batchTools.contains("modelDirectToolAllowed(spec.name"),
        )
    }

    @Test
    fun `未注册工具的提示与直调被拒分开`() {
        // 两件事必须两套话术：前者是「没有这个工具」，后者是「要包进 run_code」。
        // 合成一条会把模型推向「改个写法再试」，而它真正该做的是换路子。
        val presentation = src("core/src/main/kotlin/com/mcp/core/prompt/PtcPresentation.kt")
        assertTrue(
            "core 应有未注册工具的回执",
            presentation.contains("fun ptcUnknownToolRejection(name: String)"),
        )
        assertTrue(
            "主链路应先判工具是否存在",
            chatBridge.contains("if (SessionToolboxes.forSession(sid).get(name) == null) {"),
        )
        assertTrue(
            "子 Agent 链路应先判工具是否存在",
            agentOrchestrator.contains("if (SessionToolboxes.forSession(childSid).get(name) == null) {"),
        )
    }

    @Test
    fun `工具描述里不出现旧协议措辞`() {
        // 只看**模型能读到的部分**：multi_edit 的 edits 参数描述（schema description）。
        // 源码里的旧协议注释不在这段里，也不进模型视野 —— 断言范围不能过宽。
        val at = fileTools.indexOf("json(\"edits\")")
        assertTrue("找不到 edits 声明", at > 0)
        val block = fileTools.substring(at, minOf(fileTools.length, at + 700))
        assertFalse(
            "edits 参数描述不该出现「行式」措辞（原生 FC 后端也会读到同一份描述）",
            block.contains("行式"),
        )
    }
}
