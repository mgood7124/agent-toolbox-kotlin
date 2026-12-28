@file:JvmName("ToolCallHookTest")
package com.mcp.toolbox

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 工具调用钩子链的契约。
 *
 * 锁住四件事，都是「改一行就静默退化」的地方：
 *   1) allow 放行、deny 阻断并回传 reason；
 *   2) rewrite 改写后的参数真的传给了 handler；
 *   3) 钩子抛错/超时**不阻塞**工具（按放行处理）；
 *   4) 撤销句柄生效（插件禁用后不再拦截）。
 */
class ToolCallHookTest {

    private fun echoToolbox(onRun: (JsonObject) -> Unit = {}): Toolbox = Toolbox().apply {
        register(tool("echo") {
            description = "回显"
            string("msg") { description = "内容" }
            handler { args ->
                onRun(args)
                args["msg"]?.jsonPrimitive?.content ?: ""
            }
        })
    }

    @Test
    fun `deny 阻断调用并回传 reason`() = runBlocking {
        var ran = false
        val box = echoToolbox { ran = true }
        box.addBeforeCallHook { _, _ -> ToolHookDecision.Deny("被审计插件拦截") }
        val out = box.dispatch("echo", """{"msg":"hi"}""")
        assertTrue(out.contains("被审计插件拦截"), out)
        assertEquals(false, ran, "被 deny 的工具不应执行")
    }

    @Test
    fun `rewrite 改写后的参数进入 handler`() = runBlocking {
        var seen: String? = null
        val box = echoToolbox { args -> seen = args["msg"]?.jsonPrimitive?.content }
        box.addBeforeCallHook { _, _ ->
            ToolHookDecision.Allow(buildJsonObject { put("msg", "rewritten") })
        }
        val out = box.dispatch("echo", """{"msg":"original"}""")
        assertEquals("rewritten", seen)
        assertTrue(out.contains("rewritten"), out)
    }

    @Test
    fun `钩子抛错时按放行处理，工具照常执行`() = runBlocking {
        var ran = false
        val box = echoToolbox { ran = true }
        box.addBeforeCallHook { _, _ -> throw IllegalStateException("hook boom") }
        val out = box.dispatch("echo", """{"msg":"ok"}""")
        assertEquals(true, ran)
        assertTrue(out.contains("ok"), out)
    }

    @Test
    fun `撤销句柄生效后不再拦截`() = runBlocking {
        val box = echoToolbox()
        val undo = box.addBeforeCallHook { _, _ -> ToolHookDecision.Deny("blocked") }
        assertTrue(box.dispatch("echo", """{"msg":"a"}""").contains("blocked"))
        undo()
        assertEquals(0, box.hookCount())
        val out = box.dispatch("echo", """{"msg":"a"}""")
        assertTrue(!out.contains("blocked"), out)
    }

    @Test
    fun `严格分发路径同样受钩子约束`() = runBlocking {
        val box = echoToolbox()
        box.addBeforeCallHook { _, _ -> ToolHookDecision.Deny("严格路径也拦") }
        val error = runCatching { box.dispatchOrThrow("echo", """{"msg":"x"}""") }.exceptionOrNull()
        assertTrue(error is ToolCallException, "应抛 ToolCallException，实际 $error")
        assertTrue(error.message!!.contains("严格路径也拦"), error.message!!)
    }
}
