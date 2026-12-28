package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 编辑历史（EditHistory）的清理契约。
 *
 * 病根：`MAX_DEPTH = 20` 的裁剪只作用在**内存里的 stacks**（ConcurrentHashMap）。
 * 进程重启后 stacks 为空 → `record()` 里 `getOrPut` 建出来的新栈只有本次进程的版本
 * → 磁盘上上次进程留下的旧版本永远不会被删。
 * 实测：2392 个目录 / 357MB，只涨不删。
 *
 * 修复：
 *  1. `record()` 先 `rebuildStack()` 把磁盘上的现有版本装回栈，再 addLast → 裁剪覆盖全量；
 *  2. `pruneAll()` 全局兜底（App.onCreate 后台跑一次）—— 那些再也没被改过的目录也能清掉。
 */
class EditHistoryPruneContractTest {

    private fun src(): String {
        val candidates = listOf(
            File("src/main/java/com/mcp/EditHistory.kt"),
            File("app/src/main/java/com/mcp/EditHistory.kt"),
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun `record 必须先重建栈再裁剪`() {
        val s = src()
        assertTrue("缺 rebuildStack", s.contains("private fun rebuildStack("))
        assertTrue(
            "record 里必须先 rebuildStack（否则重启后旧版本永不删）",
            s.contains("stacks.getOrPut(key) { rebuildStack(context, key) }")
        )
    }

    @Test
    fun `有全局兜底 pruneAll`() {
        val s = src()
        assertTrue("缺 pruneAll", s.contains("fun pruneAll(context: Context)"))
        assertTrue("pruneAll 必须按 MAX_DEPTH 裁剪", s.contains("val drop = sorted.size - MAX_DEPTH"))
    }

    @Test
    fun `App 启动时后台跑一次 pruneAll`() {
        val app = listOf(
            File("src/main/java/com/mcp/App.kt"),
            File("app/src/main/java/com/mcp/App.kt"),
        ).first { it.exists() }.readText()
        assertTrue("App.onCreate 必须调 EditHistory.pruneAll", app.contains("EditHistory.pruneAll(this)"))
        assertTrue("pruneAll 必须在后台线程跑（不拖慢冷启动）", app.contains("edit-history-prune"))
    }
}
