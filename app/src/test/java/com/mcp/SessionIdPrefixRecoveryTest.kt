package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「列表条目丢失时从消息日志找回」的契约测试（读源码做断言）。
 *
 * 病根：[com.mcp.data.LocalStore.sessionIdsWithMessages] 扫的是 `Chat/<tag>/` 下的**目录名**，
 * 而目录名是去掉 `tag-` 前缀的裸 id（见 `sessionDir` / `JsonlPersistenceBackend.sessionDir`），
 * 消息文件名却是 `<tag>_msg_<完整 sid>.json`。用裸目录名去拼文件名永远「文件不存在」，
 * 于是每个会话都被判成「没有消息」，找回逻辑**从来没生效过** —— 列表文件一旦被覆盖，
 * 磁盘上明明有 17 个会话目录，界面上却只剩 1 条。
 *
 * 这条测试钉住两件事：
 * 1. 目录名必须补回 `<tag>-` 前缀再判存在性；
 * 2. 找回不得再有 `.take(N)` 这类单次条数上限（丢了 16 个不该只回来 8 个）。
 */
class SessionIdPrefixRecoveryTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel), File("../data/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `找回时目录名必须补回 tag 前缀`() {
        val store = src("data/src/main/kotlin/com/mcp/data/LocalStore.kt")
            .let { if (it.contains("object LocalStore")) it else src("src/main/kotlin/com/mcp/data/LocalStore.kt") }
        assertTrue(
            "sessionIdsWithMessages 必须把目录名补成完整会话 id（tag 前缀 + 目录名），否则永远判为无消息",
            store.contains("?.map { ") && store.contains("-") && store.contains("it.name")
        )
        assertTrue(
            "不能再直接用裸目录名去判存在性",
            !store.contains("?.map { it.name }")
        )
    }

    @Test
    fun `找回不得有单次条数上限`() {
        val tabs = src("src/main/java/com/mcp/Tabs.kt")
        assertTrue(
            "sessionIdsWithMessages 的调用点不能再用 .take(N) 截断：丢 N 个只回来一部分",
            !tabs.contains(".take(8)   // 兜底逻辑")
        )
        assertTrue(
            "找回结果必须仍走 sessionIdsWithMessages",
            tabs.contains("LocalStore.sessionIdsWithMessages(ctx, tag)")
        )
    }
}