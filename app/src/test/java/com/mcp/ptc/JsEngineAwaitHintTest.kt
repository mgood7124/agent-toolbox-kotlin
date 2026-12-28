package com.mcp.ptc

import com.mcp.toolbox.Toolbox
import com.mcp.toolbox.tool
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * run_code 程序里写 await 时，错误必须给出**可照抄的改法**。
 *
 * 背景（真机事故）：子 Agent 写了 `const r = await tools.run_bash({...})`，
 * Rhino 报的是「identifier is a reserved word: await」——模型看不出「本环境没有
 * await」这层原因，换个变量名再写一遍 await，白撞。提示必须点名：工具调用是同步的，
 * 直接用返回值；要并发用 tools.parallel。
 */
class JsEngineAwaitHintTest {

    private fun box(): Toolbox = Toolbox().apply {
        register(tool("echo") {
            description = "回显"
            string("msg") { description = "文本" }
            handler { args -> "{\"ok\":true,\"msg\":\"" + args["msg"]!!.toString() + "\"}" }
        })
    }

    @Test
    fun `await 报语法错并给出同步调用的改法`() {
        val r = JsEngine.run(
            "const r = await tools.echo({ msg: \"hi\" }); print(r);",
            box(), { null }, 200, 30, "runCode:test", "单测", 0
        )
        assertNotNull("await 应当是语法错误而不是静默通过", r.err)
        val err = r.err ?: ""
        assertTrue("要点名 await：$err", err.contains("await"))
        assertTrue("要说明本环境不支持 await：$err", err.contains("Rhino 不支持 await"))
        assertTrue("要给出同步调用的改法：$err", err.contains("tools.echo"))
        assertTrue("要指出并发改用 tools.parallel：$err", err.contains("tools.parallel"))
    }
}
