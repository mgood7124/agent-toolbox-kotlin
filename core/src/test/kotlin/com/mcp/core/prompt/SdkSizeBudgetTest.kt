package com.mcp.core.prompt

import com.mcp.core.tool.ToolGroups
import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ToolDef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SDK 段的**体积门**与按需目录的行为契约。
 *
 * 背景：`SystemPromptStabilityTest` 的 8000 字符门只管住了 `system_prompt.txt`（1.2 KB），
 * 而真正的大头是运行时拼出来的 SDK 段——改提示词时它没有任何断言，于是「把三百多个签名
 * 逐条平铺」这种事能悄悄进来，把每轮请求的 token 预算吃掉一半。
 *
 * 这里用**合成工具集**建模真实规模：真实 295 个工具（内置 118 + 技能脚本 177）在单测里
 * 构造不现实（需要 Android Context 与整套注册管线），而门禁要的是**趋势回归**——
 * 「分层机制生效时体积应该塌到某个量级」。合成集按真实比例给：核心工具 + 130 个技能脚本 + 45 个浏览器/微信工具。
 */
class SdkSizeBudgetTest {

    private fun tool(name: String, desc: String, vararg params: ParamSpec): ToolDef =
        ToolDef(name, desc, params.associateBy { it.name }) { "ok" }

    /** 一个典型的工具描述长度（贴近 FileTools 里的实际文案量级）。 */
    private fun descOf(n: Int) = "工具说明".repeat(n) + "，参数较多时描述会相应变长"

    private val coreTools = listOf(
        tool("read_file", descOf(20), ParamSpec("path", ParamType.STRING, "路径", required = true)),
        tool("write_file", descOf(20), ParamSpec("path", ParamType.STRING, "路径", required = true)),
        tool("edit_file", descOf(15), ParamSpec("old_string", ParamType.STRING, "原文", required = true)),
        tool("multi_edit", descOf(15)),
        tool("get_block", descOf(10)),
        tool("delete_range", descOf(10)),
        tool("delete_file", descOf(10)),
        tool("copy_file", descOf(8)),
        tool("move_file", descOf(8)),
        tool("undo_edit", descOf(8)),
        tool("list_files", descOf(8)),
        tool("search_files", descOf(12)),
        tool("search_replace", descOf(12)),
        tool("glob", descOf(8)),
        tool("grep", descOf(10)),
        tool("search_and_read", descOf(10)),
        tool("run_bash", descOf(25), ParamSpec("script", ParamType.STRING, "脚本", required = true)),
        tool("run_bash_persistent", descOf(15)),
        tool("ask_user", descOf(15)),
        tool("web_search", descOf(12)),
        tool("delegate_to_agent", descOf(18), ParamSpec("task", ParamType.STRING, "任务", required = true)),
    )

    /** 非核心工具 130 个：模拟 rea-skill 那一整块（都落在 skillScripts 组）。 */
    private val skillScripts = (1..130).map { i ->
        tool("skill_rea_skill_cmd_$i", descOf(8), ParamSpec("args", ParamType.STRING, "透传参数"))
    }

    /** 非核心工具 45 个：模拟浏览器 / 微信两个大组交替出现。 */
    private val otherDeferred = (1..45).map { i ->
        val name = if (i % 2 == 0) "browser_cmd_$i" else "weixin_cmd_$i"
        tool(name, descOf(8))
    }

    private val allTools = coreTools + skillScripts + otherDeferred +
        listOf(tool("run_code", descOf(20), ParamSpec("code", ParamType.STRING, "代码", required = true)))

    // ── 分层机制本身 ────────────────────────────────────────────────

    @Test
    fun `核心工具被平铺而技能脚本不被平铺`() {
        val eager = ToolCatalogIndex.eagerTools(allTools).map { it.name }.toSet()
        assertTrue("read_file 应平铺", "read_file" in eager)
        assertTrue("run_bash 应平铺", "run_bash" in eager)
        assertTrue("delegate_to_agent 应平铺", "delegate_to_agent" in eager)
        assertFalse("技能脚本不应平铺", eager.any { it.startsWith("skill_rea_skill") })
        assertFalse("browser 组不应平铺", eager.any { it.startsWith("browser_") })
        assertFalse("run_code 是入口，不该出现在程序内 SDK", "run_code" in eager)
    }

    @Test
    fun `核心之外的工具全部进目录且组 id 合法`() {
        val deferred = ToolCatalogIndex.deferredTools(allTools)
        assertEquals("核心之外的全部进目录", 175, deferred.size)
        val known = ToolGroups.allGroupIds().toSet()
        for (t in deferred) {
            val gid = ToolCatalogIndex.promptGroupIdOf(t.name)
            assertTrue(
                "组 id 必须是 UI 侧已登记的（否则工具页也找不到它）: " + t.name,
                gid == ToolGroups.SKILL_SCRIPTS || gid in known,
            )
        }
    }

    @Test
    fun `技能脚本判定只认脚本入口不认管理工具`() {
        assertTrue(ToolGroups.isSkillScriptTool("skill_rea_skill_analyze"))
        assertTrue(ToolGroups.isSkillScriptTool("skill_video_shotcraft_render"))
        // 这四个是「技能管理工具」：UI 归技能市场组，不是脚本入口，绝不能进脚本目录。
        for (n in listOf("skill_list", "skill_info", "skill_install", "skill_uninstall")) {
            assertFalse(n + " 不应被当成技能脚本", ToolGroups.isSkillScriptTool(n))
        }
        assertFalse(ToolGroups.isSkillScriptTool("read_file"))
        assertFalse(ToolGroups.isSkillScriptTool("skill_"))
    }

    // ── 体积门 ──────────────────────────────────────────────────────

    @Test
    fun `JS SDK 段在体积预算内`() {
        val sdk = renderToolsSdkJs(allTools)
        assertTrue(
            "JS SDK 段 " + sdk.length + " 字符，超出 20000 预算（分层机制可能失效或核心组被扩了）",
            sdk.length <= 20_000,
        )
    }

    @Test
    fun `PY SDK 段在体积预算内`() {
        val sdk = renderToolsSdkPy(allTools)
        assertTrue(
            "PY SDK 段 " + sdk.length + " 字符，超出 20000 预算",
            sdk.length <= 20_000,
        )
    }

    /**
     * 关键回归：分层必须真的省下体积。
     *
     * 光断言「在预算内」不够——若有人把预算调到 60000 再平铺全部签名，测试照样绿。
     * 这里钉死「分层后的体积不到全量平铺的一半」，把机制本身锁住。
     */
    @Test
    fun `分层比全量平铺省下一半以上体积`() {
        val layered = renderToolsSdkJs(allTools).length
        // 模拟旧行为：把全部工具（除入口）逐条平铺，不带目录索引。
        val flat = buildString {
            for (t in allTools) {
                if (t.name == PTC_ENTRY_TOOL) continue
                append("- ").append(ToolCatalogIndex.renderToolSignature(t, PtcSdkLanguage.JAVASCRIPT)).append('\n')
            }
        }.length
        assertTrue("分层后 " + layered + " 字符 vs 全量平铺 " + flat + " 字符，收益不足一半", layered * 2 < flat)
    }

    // ── 按需目录可用性 ──────────────────────────────────────────────

    @Test
    fun `按组取签名覆盖该组全部工具`() {
        val out = ToolCatalogIndex.lookup(allTools, PtcSdkLanguage.JAVASCRIPT, group = ToolGroups.SKILL_SCRIPTS)
        assertTrue(out.contains("共 130 个"))
        assertTrue("应含首个技能脚本签名: " + out, out.contains("tools.skill_rea_skill_cmd_1({ args: string })"))
    }

    @Test
    fun `按名取签名精确命中`() {
        val out = ToolCatalogIndex.lookup(allTools, PtcSdkLanguage.JAVASCRIPT, tool = "browser_cmd_2")
        assertTrue("应含该工具签名: " + out, out.contains("tools.browser_cmd_2({"))
    }

    @Test
    fun `按名取不到时给近似名而不是空手而归`() {
        // 模型最常见的失败：凭印象拼出近似名（少个后缀、前缀单复数变化）。此时必须给线索。
        val out = ToolCatalogIndex.lookup(allTools, PtcSdkLanguage.JAVASCRIPT, tool = "skill_rea_skill_cmd")
        assertTrue("应说明没找到: " + out, out.contains("没有名为"))
    }

    @Test
    fun `按关键词能搜到名称与描述`() {
        val out = ToolCatalogIndex.lookup(allTools, PtcSdkLanguage.JAVASCRIPT, query = "browser")
        assertTrue(out.contains("browser_cmd_2"))
    }

    @Test
    fun `空参数返回用法并列出真实组 id`() {
        val out = ToolCatalogIndex.lookup(allTools, PtcSdkLanguage.JAVASCRIPT)
        assertTrue("应给出三种取法", out.contains("group") && out.contains("tool") && out.contains("query"))
        assertTrue("应列出技能脚本组", out.contains(ToolGroups.SKILL_SCRIPTS))
        assertTrue("应列出浏览器组", out.contains("browser"))
    }

    @Test
    fun `python 语言下签名风格随之改变`() {
        val out = ToolCatalogIndex.lookup(allTools, PtcSdkLanguage.PYTHON, tool = "read_file")
        assertTrue("PY 风格应为位置参数 + str: " + out, out.contains("read_file(path: str)"))
    }

    /** 没有待展开工具时不注入目录段，避免留一个空壳标题。 */
    @Test
    fun `全部工具都核心时目录段为空`() {
        val onlyCore = coreTools + listOf(tool("run_code", "入口"))
        assertEquals("", ToolCatalogIndex.renderDeferredIndex(onlyCore, PtcSdkLanguage.JAVASCRIPT))
    }
}
