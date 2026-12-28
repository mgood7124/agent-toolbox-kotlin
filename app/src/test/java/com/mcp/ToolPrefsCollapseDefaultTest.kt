package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 工具页分组「默认收起」的契约（防回归）。
 *
 * 背景：工具页有二十多个分组，全展开是一屏几百行、翻起来找不到东西，
 * 所以未手动点过的分组一律默认收起（[ToolPrefs.DEFAULT_GROUP_COLLAPSED]）。
 *
 * 为什么一半用源码断言：`:app` 的单测跑在 JVM 上，没有 Android Context，
 * 拿不到 SharedPreferences；「默认值只有一个来源」「工具页以它为准」这两条
 * 只能靠源码断言锁住（本仓既有风格，见 TruncateRollbackContractTest）。
 */
class ToolPrefsCollapseDefaultTest {

    private fun src(path: String, module: String = "app"): String {
        val candidates = listOf(
            File("src/$path"),
            File("../$module/src/$path"),
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源文件 $path（尝试过: ${candidates.joinToString { it.path }}）")
        return f.readText(Charsets.UTF_8)
    }

    private val toolPrefs = src("main/java/com/mcp/ToolPrefs.kt")
    private val toolsFragment = src("main/java/com/mcp/ToolsFragment.kt")

    /** 默认值本身：true = 默认收起。 */
    @Test
    fun `分组默认收起`() {
        assertTrue("工具页分组默认应折叠", ToolPrefs.DEFAULT_GROUP_COLLAPSED)
    }

    /**
     * 折叠默认值只允许有一个来源：读 prefs 时用常量，
     * 不许再写死 false（否则改常量不生效，两处真相）。
     */
    @Test
    fun `折叠默认值只有一个来源`() {
        assertTrue(
            "读取折叠状态必须用默认常量，而不是硬编码",
            toolPrefs.contains(
                "getBoolean(KEY_GROUP_COLLAPSED + groupId, DEFAULT_GROUP_COLLAPSED)",
            ),
        )
    }

    /** 工具页渲染必须以持久化的折叠状态为准，不能自己再判一次默认。 */
    @Test
    fun `工具页按持久化的折叠状态渲染`() {
        assertTrue(
            "工具页应从 ToolPrefs 读折叠状态",
            toolsFragment.contains("ToolPrefs.isGroupCollapsed(ctx, it.id)"),
        )
        assertTrue(
            "展开/收起时必须把状态写回 ToolPrefs",
            toolsFragment.contains("ToolPrefs.setGroupCollapsed(ctx, group.id, collapseNow)"),
        )
    }
}
