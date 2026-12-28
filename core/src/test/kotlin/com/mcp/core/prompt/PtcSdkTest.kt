package com.mcp.core.prompt

import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ToolDef
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PTC SDK 段生成、呈现折叠与 dispatch 门控的单元测试。
 * PTC 状态已按请求派生（[PtcRequestContext]），不再依赖进程级全局对象。
 */
class PtcSdkTest {

    private fun tool(name: String, desc: String, vararg params: ParamSpec): ToolDef =
        ToolDef(name, desc, params.associateBy { it.name }) { "ok" }

    private val readFile = tool(
        "read_file", "读取文件",
        ParamSpec("path", ParamType.STRING, "文件路径", required = true),
        ParamSpec("start_line", ParamType.INTEGER, "起始行", required = false, default = JsonPrimitive(0))
    )
    private val runCode = tool("run_code", "执行程序", ParamSpec("code", ParamType.STRING, "代码", required = true))
    private val web = tool("web_search", "搜索")
    private val all = listOf(readFile, runCode, web)

    @Test
    fun `SDK 段包含可见工具签名且排除 run_code`() {
        val sdk = renderToolsSdkPy(all)
        assertTrue("应含 read_file 签名", sdk.contains("read_file(path: str, start_line: int = 0) -> str"))
        assertTrue("应含 web_search 无参签名", sdk.contains("web_search() -> str"))
        assertFalse("run_code 不应出现在 SDK 段", sdk.contains("run_code("))
    }

    @Test
    fun `JS SDK 为同步风格、排除 run_code 且提示不要 await`() {
        val sdk = renderToolsSdkJs(all)
        assertTrue("应含 JS 对象参数签名", sdk.contains("tools.read_file({ path: string, start_line?: int }) -> string"))
        assertTrue("应含无参工具签名", sdk.contains("tools.web_search({  }) -> string"))
        assertFalse("run_code 不应出现在程序内 SDK", sdk.contains("run_code({"))
        assertTrue("必须明确禁止 await（Rhino 无 async）", sdk.contains("不要写 await"))
        assertTrue("必须声明失败抛 ToolCallError", sdk.contains("ToolCallError"))
    }

    @Test
    fun `renderToolsSdk 按语言分派`() {
        val js = renderToolsSdk(all, PtcSdkLanguage.JAVASCRIPT)
        val py = renderToolsSdk(all, PtcSdkLanguage.PYTHON)
        assertTrue("JS 渲染器应标注同步", js.contains("JavaScript，同步"))
        assertTrue("PY 渲染器应标注 Python", py.contains("Python"))
        assertNotEquals("两种语言渲染结果不应相同", js, py)
    }

    @Test
    fun `PTC SDK 段抹掉工具描述里的日期与时刻`() {
        // 这段在稳定 system 里：日期不遮掉，system 每天/每次构建都可能变化，
        // 整段历史的前缀缓存随之失效（与 tools 参数那条修复同一个坑）。
        // 必须用会平铺进 SDK 段的 eager 工具名（web_search）；非 eager 工具只进目录索引、不渲染描述。
        val dated = tool("web_search", "快照 2026-11-20 10:32:11")
        val ctx = ptcRequestContext(listOf(dated), ptc = true)!!
        assertFalse("日期必须被遮掉: ${ctx.sdkSection}", ctx.sdkSection.contains("2026-11-20"))
        assertFalse("时刻必须被遮掉: ${ctx.sdkSection}", ctx.sdkSection.contains("10:32:11"))
        assertTrue("应使用统一占位符", ctx.sdkSection.contains("<date>"))
        assertTrue("应使用统一占位符", ctx.sdkSection.contains("<time>"))
    }

    @Test
    fun `ptcRequestContext 仅在 ptc 为真时生成`() {
        assertNull("非 PTC 不应有上下文", ptcRequestContext(all, ptc = false))
        val ctx = ptcRequestContext(all, ptc = true)
        assertNotNull("PTC 应生成上下文", ctx)
        assertTrue("上下文应含 JS SDK 段", ctx!!.sdkSection.contains("JavaScript，同步"))
        assertEquals("上下文规则应复用 PTC_ONLY_RULE", PTC_ONLY_RULE, ctx.rule)
    }

    @Test
    fun `PTC 三态风格各自拿到对应 rule 与 guide`() {
        // 回归点：旧实现用 if-else 二值分发（XML / 非 XML），JSON 会话静默落到 LINE 分支——
        // 现象是「设置里选了 JSON，提示词却教中文四行」。这里逐态钉死对应关系。
        val line = ptcRequestContext(all, ptc = true, style = PtcProtocolStyle.LINE)!!
        val xml = ptcRequestContext(all, ptc = true, style = PtcProtocolStyle.XML)!!
        val json = ptcRequestContext(all, ptc = true, style = PtcProtocolStyle.JSON)!!
        assertEquals("LINE 走中文四行规则", PTC_ONLY_RULE, line.rule)
        assertEquals("LINE 走中文四行指南", PTC_PROTOCOL_GUIDE, line.guide)
        assertEquals("XML 走 DSML 规则", PTC_ONLY_RULE_XML, xml.rule)
        assertEquals("XML 走 DSML 指南", PTC_PROTOCOL_GUIDE_XML, xml.guide)
        assertEquals("JSON 走 JSON 规则", PTC_ONLY_RULE_JSON, json.rule)
        assertEquals("JSON 走 JSON 指南", PTC_PROTOCOL_GUIDE_JSON, json.guide)
    }

    @Test
    fun `JSON 指南教 JSON 对象语法且禁止中文四行与 DSML`() {
        val g = PTC_PROTOCOL_GUIDE_JSON
        assertTrue("应教 name+arguments 信封", g.contains("\"arguments\""))
        assertTrue("入口工具名应固定为 run_code", g.contains("固定为 run_code"))
        assertTrue("应显式禁止中文四行标签", g.contains("中文四行协议"))
        assertTrue("应显式禁止 DSML 标签", g.contains("禁止使用 DSML/XML 标签"))
        assertTrue("应讲多行用 \\n 转义（JSON 与另两套的关键差异）", g.contains("换行用 `\\n` 转义"))
        assertTrue("应讲结果信封 tool_results", g.contains("\"tool_results\""))
        assertTrue("应把其余工具指向程序内 SDK 段", g.contains("紧接着的「程序内工具 SDK」段"))
        // 三套指南互相污染是最难查的错：JSON 段里混进别套协议的示例会让模型两边混写。
        assertFalse("JSON 指南不应出现旧行式定界块示例", g.contains("code <<<"))
        assertFalse("JSON 指南不应出现 DSML 标签", g.contains("DSML｜｜ invoke"))
    }

    @Test
    fun `JSON 硬约束段与另两态同义`() {
        // 「只能直调 run_code」这条约束必须三态都在，否则 JSON 会话下模型会直调其它工具。
        listOf(PTC_ONLY_RULE, PTC_ONLY_RULE_XML, PTC_ONLY_RULE_JSON).forEach { rule ->
            assertTrue("规则应写明只能直接调用 run_code: $rule", rule.contains("只能"))
            assertTrue("规则应指向程序内 tools 调用: $rule", rule.contains("tools."))
        }
        // agent_complete / agent_progress 的直调例外：XML 与 JSON 两段都有；
        // LINE 版历史上就没写这条（其终止协议由别处兜底），这里只断言新段不倒退。
        listOf(PTC_ONLY_RULE_XML, PTC_ONLY_RULE_JSON).forEach { rule ->
            assertTrue("规则应保留 agent_complete 直调例外: $rule", rule.contains("agent_complete"))
            assertTrue("规则应保留 agent_progress 直调例外: $rule", rule.contains("agent_progress"))
        }
    }

    @Test
    fun `直调拒绝文案随三态风格给出对应指引`() {
        val xml = ptcDirectCallRejection("read_file", PtcProtocolStyle.XML)
        val line = ptcDirectCallRejection("read_file", PtcProtocolStyle.LINE)
        val json = ptcDirectCallRejection("read_file", PtcProtocolStyle.JSON)
        assertTrue("XML 应给 DSML 指引", xml.contains("DSML invoke"))
        assertFalse("XML 文案不该教旧行式", xml.contains("行式"))
        assertTrue("JSON 应给 JSON 对象指引", json.contains("JSON 调用对象"))
        assertTrue("JSON 文案应回显被拒工具名", json.contains("tools.read_file"))
        assertFalse("JSON 文案不该教 DSML", json.contains("DSML"))
        assertTrue("LINE 档给中文四行片段", line.contains("这是调用") && line.contains("tools.read_file"))
    }

    @Test
    fun `ptcStyleOf 三态映射一一对应`() {
        assertEquals(PtcProtocolStyle.LINE, ptcStyleOf(PresetPromptOverride.ProtocolStyle.LINE))
        assertEquals(PtcProtocolStyle.XML, ptcStyleOf(PresetPromptOverride.ProtocolStyle.XML))
        assertEquals(
            PtcProtocolStyle.JSON,
            ptcStyleOf(PresetPromptOverride.ProtocolStyle.JSON),
        )
    }

    @Test
    fun `PTC 协议段顺序固定：硬约束 → 指南 → SDK`() {
        // 段序是契约：指南里有「程序内工具 SDK 段见下方」的指路，SDK 必须紧随其后。
        // 曾经在两者之间插 run_code 的工具清单，既隔开指路与目标，
        // 又把 run_code 的参数表重复了第三次。
        val ctx = ptcRequestContext(all, ptc = true)!!
        val secs = ptcProtocolSections(ctx)
        assertEquals("三段，顺序固定", 3, secs.size)
        assertTrue("第一段是硬约束", secs[0].contains("调用约束"))
        assertTrue("第二段是协议指南", secs[1].startsWith("## 工具调用协议"))
        assertEquals("第三段就是 SDK 段本身", ctx.sdkSection, secs[2])
        assertTrue("指南应把 SDK 段指向紧邻的下一块", PTC_PROTOCOL_GUIDE.contains("紧接着的「程序内工具 SDK」段"))
        assertTrue("指南里不应再有与 SDK 段同名的空壳标题",
            PTC_PROTOCOL_GUIDE.lines().none { it.trim() == "### 程序内工具 SDK" })
        secs.forEach { s ->
            assertFalse("协议段不应再夹工具清单块", s.contains("[工具清单]"))
        }
    }

    @Test
    fun `两个会话的 PTC 状态互不影响`() {
        // 会话 A：PTC；会话 B：普通模式。两者各自派生上下文，不再共享全局开关。
        val a = ptcRequestContext(all, ptc = true)
        val b = ptcRequestContext(all, ptc = false)
        assertNotNull(a)
        assertNull(b)
        assertEquals("A 折叠后只剩 run_code", listOf("run_code"), modelFacingTools(all, true).map { it.name })
        assertEquals("B 不折叠", 3, modelFacingTools(all, false).size)
        assertTrue("A 只放行 run_code", modelDirectToolAllowed(PTC_ENTRY_TOOL, true))
        assertFalse("A 拒绝其它工具", modelDirectToolAllowed("read_file", true))
        assertTrue("B 全部放行", modelDirectToolAllowed("read_file", false))
    }
}
