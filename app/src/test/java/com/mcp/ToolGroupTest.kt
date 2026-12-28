package com.mcp

import com.mcp.core.tool.ToolGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具分组的回归测试。
 *
 * 分组是纯名字→组 id 的映射，所以这里不构造任何 ToolDef，直接喂名字断言。
 * 关注两件事：
 *  1. **不丢工具**——每个名字都必须落到某个组（最差也是 other），且只落一次；
 *  2. **顺序敏感的前缀规则**真的生效（run_bash_persistent 不该掉进 other）。
 *
 * 规则表本体在 `:core`（com.mcp.core.tool.ToolGroups，被工具页 UI 与提示词分层共用），
 * 本测试仍留在 `:app`：分组要服务的是「用户在工具页找得到工具」，而那条路径的
 * 另一端（[com.mcp.ToolCatalog]）得在 app 层才构造得出来。只测规则表的话，
 * 规则对了但没接进注册表，测试照样绿。
 */
class ToolGroupTest {

    /** 取某工具名所属组。找不到该名字时抛错，避免断言静默通过。 */
    private fun groupOf(name: String): String {
        val hit = ToolGroups.groupNames(listOf(name)).firstOrNull() ?: error("未分组: " + name)
        return hit.first
    }

    // ── 前缀规则 ──────────────────────────────────────────────────────

    @Test
    fun `前缀规则按预期命中`() {
        // 浏览器：核心动作进 "browser"，其余原子动作进 "browser_adv"（默认关闭，见/DEFAULT_OFF_GROUPS）。
        assertEquals("browser", groupOf("browser_act"))
        assertEquals("browser", groupOf("browser_screenshot"))
        // browser_navigate / browser_cookies 属于 [BROWSER_ADVANCED] 组（默认关闭）——
        // 「保留核心几个、其余一键开」是 768ace64 的意图，断言随之回写。
        assertEquals("browser_adv", groupOf("browser_navigate"))
        assertEquals("browser_adv", groupOf("browser_cookies"))
        assertEquals("wechat", groupOf("weixin_send_text"))
        assertEquals("skill", groupOf("skill_install"))
        assertEquals("mcp", groupOf("mcp_add_server"))
        assertEquals("async", groupOf("async_task_submit"))
        assertEquals("saf", groupOf("saf_open_directory"))
        assertEquals("build", groupOf("gradle_build"))
        assertEquals("agent", groupOf("agent_workflow"))
        assertEquals("terminal", groupOf("bash_task_kill"))
        assertEquals("terminal", groupOf("persistent_bash_reset"))
    }

    /**
     * 顺序敏感：run_bash_persistent 同时匹配 run_bash 前缀，必须先被 run_bash 规则捕获；
     * 而 persistent_bash_status 走的是另一条前缀。两者都该进终端组，不能落进 other。
     */
    @Test
    fun `run_bash 与 persistent_bash 都归终端组`() {
        assertEquals("terminal", groupOf("run_bash"))
        assertEquals("terminal", groupOf("run_bash_persistent"))
        assertEquals("terminal", groupOf("run_bash_bg"))
        assertEquals("terminal", groupOf("persistent_bash_status"))
        assertEquals("terminal", groupOf("proot_status"))
    }

    // ── 精确名集合 ────────────────────────────────────────────────────

    @Test
    fun `精确名集合按预期命中`() {
        assertEquals("basic", groupOf("ask_user"))
        assertEquals("basic", groupOf("web_search"))
        assertEquals("file", groupOf("multi_edit"))
        assertEquals("search", groupOf("search_and_read"))
        assertEquals("multimodal", groupOf("read_image"))
        assertEquals("todo", groupOf("import_todos"))
        assertEquals("build", groupOf("lint_check"))
        assertEquals("dependency", groupOf("suggest_updates"))
        assertEquals("logdiff", groupOf("merge_files"))
        assertEquals("root", groupOf("run_root"))
        assertEquals("batch", groupOf("batch_execute"))
        assertEquals("ptc", groupOf("run_code"))
    }

    /** agent_ 前缀覆盖不到的 Agent 工具必须被精确名兜住。 */
    @Test
    fun `delegate 与 list_agents 归 Agent 组`() {
        assertEquals("agent", groupOf("delegate_to_agent"))
        assertEquals("agent", groupOf("list_agents"))
    }

    /**
     * 回归：会话目标（goal）与插件管理（plugin）两组原本不存在。
     *
     * 这 7 个名字既不带 agent_ / skill_ 之类的前缀，也没进任何精确名集合，
     * 于是工具页底部凭空多出一个「其它」分组——里面装的却是正经能力：
     * 会话目标（跨轮续跑的授权状态）与插件自检（第三方 dsh 插件能否在手机上跑）。
     * 同理 ask_parent / wait_agent：子 Agent 的求助与等待，属于 Agent 编排。
     */
    @Test
    fun `目标与插件工具不再落进其它组`() {
        assertEquals("goal", groupOf("get_goal"))
        assertEquals("goal", groupOf("create_goal"))
        assertEquals("goal", groupOf("update_goal"))
        assertEquals("plugin", groupOf("list_plugins"))
        assertEquals("plugin", groupOf("inspect_plugin"))
        assertEquals("plugin", groupOf("reload_plugins"))
        assertEquals("plugin", groupOf("write_plugin_file"))
        assertEquals("agent", groupOf("ask_parent"))
        assertEquals("agent", groupOf("wait_agent"))
    }

    /**
     * 回归：这几个工具曾经掉进兜底组「其它」——它们既不带 `agent_` 前缀，
     * 也不在 FILE 精确名集合里。结果工具页底部凭空多出一个「其它」分组，
     * 里面混着子 Agent 委派入口与文件版本历史，看着像没人管的杂项。
     */
    @Test
    fun `子 Agent 工具面与文件版本历史不再落进其它组`() {
        assertEquals("agent", groupOf("subagent"))
        assertEquals("agent", groupOf("interrupt_agent"))
        assertEquals("agent", groupOf("structured_output"))
        assertEquals("file", groupOf("file_history"))
    }

    /**
     * 远程执行能力组：电脑挂载目录的三个 web_* 文件工具。
     * 它们操作的是电脑上的挂载目录（不是手机本地），不该落进兜底组「其它」。
     */
    @Test
    fun `电脑挂载目录工具归到远程执行能力组`() {
        assertEquals("remote_exec", groupOf("web_read_file"))
        assertEquals("remote_exec", groupOf("web_write_file"))
        assertEquals("remote_exec", groupOf("web_list_dir"))
        // web_search / web_fetch 仍留在基础工具组（它们是联网能力，不是电脑文件）
        assertEquals("basic", groupOf("web_search"))
        assertEquals("basic", groupOf("web_fetch"))
    }

    // ── 兜底与完整性 ──────────────────────────────────────────────────

    @Test
    fun `未识别的名字落到 other 而不是消失`() {
        assertEquals(ToolGroups.OTHER_ID, groupOf("some_future_tool"))
        assertEquals(ToolGroups.OTHER_ID, groupOf(""))
    }

    /**
     * 全量不丢失：把一份「覆盖所有前缀 + 若干精确名」的名字清单丢进去，
     * 断言分组结果的工具总数与输入一致（每个名字恰好出现一次）。
     *
     * 这条是防「规则表写错导致某类工具被 continue 掉」的核心保障——
     * 分组是 UI 的唯一入口，丢一个工具就等于用户在页面上找不到它。
     */
    @Test
    fun `分组不丢工具且不重复`() {
        val names = listOf(
            "calculator", "ask_user", "run_bash", "run_bash_persistent", "persistent_bash_status",
            "bash_task_status", "run_root", "async_task_submit", "list_todos", "read_file",
            "search_files", "read_image", "saf_list_roots", "agent_status", "delegate_to_agent",
            "gradle_build", "lint_check", "suggest_updates", "tail_log", "browser_navigate",
            "weixin_logs", "skill_list", "batch_execute", "run_code", "mcp_refresh",
            "some_future_tool",
        )
        val grouped = ToolGroups.groupNames(names).flatMap { it.second }
        assertEquals("分组后总数必须与输入一致（不丢）", names.size, grouped.size)
        assertEquals("不得有工具被分到多个组", names.toSet(), grouped.toSet())
    }

    /**
     * 默认关闭的组：教学示例与浏览器高级原子。
     *
     * 这条断言锁住「哪些组默认关」——分组与默认值是两件事，但一旦漂移，
     * 用户会看到「明明是玩具工具却一直出现在提示词里」这类说不清的毛病。
     */
    @Test
    fun `默认关闭的组只有教学示例与浏览器高级原子`() {
        assertEquals(setOf("example", "browser_adv"), ToolGroups.DEFAULT_OFF_GROUPS)
        assertEquals("example", groupOf("calculator"))
        assertEquals("example", groupOf("string_length"))
        assertEquals("example", groupOf("get_current_time"))
        // 真能力不进默认关名单：http_request / web_search 是 OpenAI 后端唯一的联网途径。
        assertEquals("basic", groupOf("http_request"))
        assertEquals("basic", groupOf("web_search"))
    }

    /** 每组 id 必须在 META 里登记过，否则 group() 会把它整组丢掉。 */
    @Test
    fun `所有前缀规则产出的组 id 都在 META 中`() {
        val known = ToolGroups.allGroupIds().toSet()
        val probes = listOf(
            "browser_x", "weixin_x", "skill_x", "mcp_x", "async_task_x", "saf_x",
            "gradle_x", "bash_task_x", "persistent_bash_x", "run_bash_x", "agent_x", "unknown_x",
        )
        for (n in probes) {
            assertTrue(
                "组 id 未在 META 登记: " + groupOf(n),
                groupOf(n) in known
            )
        }
    }

    @Test
    fun `includeEmpty 为 false 时不返回空组`() {
        // 只喂一个工具，其余组都应为空、不出现在结果里
        // （calculator 已挪到教学示例组）
        val groups = ToolGroups.groupNames(listOf("calculator"))
        assertEquals(1, groups.size)
        assertEquals("example", groups[0].first)
        assertFalse(groups.any { it.second.isEmpty() })
    }

    @Test
    fun `displayName 能取到中文名`() {
        assertEquals("浏览器自动化", ToolGroups.displayName("browser"))
        assertEquals("其它", ToolGroups.displayName(ToolGroups.OTHER_ID))
        // 未知 id 原样返回，不崩
        assertEquals("nope", ToolGroups.displayName("nope"))
    }
}
