package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 破甲插件补丁的**数值对齐**清单。
 *
 * 破甲那 69 条补丁是对 dsh 源码做字符串替换，本机没有那份源码，
 * 所以「移植」只能是：把它替换成的**目标值**搬过来，落到本机对应的位置。
 *
 * 这个测试就是那张对照表的可执行版本 —— 任何一条被悄悄改回去，它就直接红。
 *
 * 三类处理：
 *   · 对齐：本机有对应位置，且确实比它松 → 改成它的值（下面这些）；
 *   · 不做：本机没有那个机制（审批弹窗、hooks deny、desktop-shell 等）；
 *   · 已等效：本机本来就更宽松（无代理限制、无预设白名单）。
 */
class PurgeParityTest {

    private fun read(vararg rels: String): String {
        val roots = listOf("", "../", "../../", "app/", "../app/", "../../app/")
        for (r in roots) {
            for (rel in rels) {
                val f = File(r + rel)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到文件: " + rels.joinToString())
    }

    private val fileTools by lazy { read("src/main/java/com/mcp/FileTools.kt") }
    private val depth by lazy { read("src/main/java/com/mcp/agent/AgentDepth.kt") }
    private val inbox by lazy { read("src/main/java/com/mcp/agent/AgentResultInbox.kt") }
    private val bash by lazy { read("src/main/java/com/mcp/AndroidTools.kt") }

    // ── #22 READ_CAPS_RAISED ──────────────────────────────────────────

    @Test
    fun `读取行数 = 破甲的 20000`() {
        assertTrue("#22 把 READ_LIMIT 从 2000 抬到 20000", fileTools.contains("READ_LINES_MAX = 20000"))
    }

    @Test
    fun `单行长度 = 破甲的 10000`() {
        assertTrue("#22 把 READ_MAX_LINE_LENGTH 从 2000 抬到 10000", fileTools.contains("GREP_LINE_MAX_CHARS = 10000"))
    }

    // ── #23 SUBAGENT_MAXDEPTH_RAISED ──────────────────────────────────

    @Test
    fun `委派深度 = dsh 原生的 3（不是破甲的 10）`() {
        assertTrue(
            "#23 把 dsh 的默认从 3 抬到 10；本机取 3 —— 再深手机扛不住",
            depth.contains("DEFAULT_MAX_DEPTH = 3"),
        )
    }

    @Test
    fun `深度设置上限 = 破甲给 dsh 的默认值 10`() {
        assertTrue(
            "#23 让 dsh 可以设到 10；本机把它作为用户可调的最大值",
            depth.contains("SETTINGS_MAX_DEPTH = 10"),
        )
    }

    // ── #17 FS_OBSERVATION_INTENT_FREE 的意图 ─────────────────────────

    @Test
    fun `编辑不要求先读，但仍保留哈希乐观锁`() {
        // #17 把 dsh 的「编辑前必须先 read」整段拆掉（writeIntent/requirePresent/editIntent 全 return void）。
        // 本机从来没有「先读才能改」这道门（edit_file 直接传 old_string 即可），
        // 但保留了更强的保护：old_hash 乐观锁 —— 文件被别人改过就报错，而不是静默覆盖。
        assertTrue("没有「必须先读」的拦截", !fileTools.contains("FS_NOT_OBSERVED"))
        assertTrue("但必须有哈希乐观锁", fileTools.contains("old_hash"))
    }

    // ── #21 BASH_TIMEOUT_RESTORE 的真需求 ─────────────────────────────

    @Test
    fun `bash 超时后必须给出长任务出口`() {
        // #21 把 dsh 的 bash 超时从 600000 改回 60000（那是修别人抬错的值）。
        // 本机默认 300 秒、可传 0 不限时，缺的不是「更长」而是「长任务的正确去处」。
        assertTrue(
            "超时的返回里必须指向 async_task_submit",
            bash.contains("async_task_submit（后台跑"),
        )
    }

    // ── #89 ASK_USER_WAIT_CAPPED 的意图 ──────────────────────────────

    @Test
    fun `结果注入不截断`() {
        // 曾经这里断言「截断要写清丢了多少」。后来判断变了：
        // 结果进的是易变段（本就在缓存断点之后），截断保护不了前缀，
        // 却会让模型把半截结论当完整结论。改成原文照发。
        assertTrue("不该再有截断逻辑", !inbox.contains("truncateForInject"))
        assertTrue("不该再有「已截断」文案", !inbox.contains("已截断"))
        assertTrue("兼容常量必须放到最大", inbox.contains("MAX_INJECT_CHARS = Int.MAX_VALUE"))
        assertTrue("只做去空白", inbox.contains("fun prepareForInject(s: String): String = s.trim()"))
    }
}
