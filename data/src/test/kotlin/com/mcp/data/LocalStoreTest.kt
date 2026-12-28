package com.mcp.data

import com.mcp.core.llm.BackendType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalStoreTest {
    @Test
    fun backendNamespacesStaySeparated() {
        assertEquals("ds", LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE))
        assertEquals("oa", LocalStore.backendTag(BackendType.OPENAI))
    }

    /**
     * 会话轮转状态的磁盘格式锁定：字段名/默认值一旦漂移，旧版本写下的 rotation 文件
     * 就会被静默读成「未轮转过」（服务端会话 id 丢失 + id 偏移归零 → 锚点算错）。
     */
    @Test
    fun sessionRotationRoundTripsThroughJson() {
        val rotation = LocalStore.SessionRotation(serverSessionId = "srv-abc", idOffset = 42L)
        val json = com.mcp.serialization.McpJson.encodeToString(rotation)
        assertTrue(json, json.contains("server_session_id"))
        assertTrue(json, json.contains("id_offset"))
        assertEquals(rotation, com.mcp.serialization.McpJson.decodeFromString<LocalStore.SessionRotation>(json))
    }

    /**
         * 会话列表「坏了」与「空的」必须能区分。
         *
         * 为什么钉它：saveSessions 是整份覆盖写。若把「解析失败」也当成空列表返回，调用方
         * 读到空后随手一存就把仅存的历史列表覆盖成 0 条 —— 消息文件还在，界面却再也找不回来。
         */
        @Test
        fun brokenSessionListIsNullOrNot() {
            assertEquals(null, LocalStore.decodeSessions("{\"id\":\"oa-1\""))     // 写了一半
            assertEquals(null, LocalStore.decodeSessions(""))                       // 空文件
            assertEquals(0, LocalStore.decodeSessions("[]")?.size)                  // 合法的空列表
            assertEquals("oa-1", LocalStore.decodeSessions("[{\"id\":\"oa-1\"}]")?.first()?.id)
        }
    
        @Test
        fun sessionRotationDefaultsToNotRotated() {
        // 缺字段（旧文件/损坏文件）→ 默认「未轮转过」，不能瞎推进偏移
        val decoded = com.mcp.serialization.McpJson.decodeFromString<LocalStore.SessionRotation>("{}")
        assertEquals("", decoded.serverSessionId)
        assertEquals(0L, decoded.idOffset)
    }

    /**
     * saveSessions 的临时文件名必须带唯一成分。
     *
     * 为什么钉它：saveSessions 是整份覆盖写，而它的调用点分属三套**互不排斥**的锁
     * （SessionTitleCoordinator 的 saveMutex、ChatBridge 的 historyLock、Tabs/Settings 的主线程）。
     * 固定名 `xxx.json.tmp` 时，两个写者会互相截断对方正在写的临时文件，先完成 rename
     * 的那个把「另一份半截 JSON」盖上主文件；下次 loadSessions 解析失败、当坏文件处理，
     * 界面上的会话列表就永久变空（正文还在，但再也列不出来）。
     *
     * 行为层面无法在本模块单测（saveSessions 要 Context），所以钉源码契约；
     * 替换语义本身由 AtomicReplaceTest 覆盖。
     */
    @Test
    fun saveSessionsTmpNameIsUnique() {
        val src = kotlinSource(
            "src/main/kotlin/com/mcp/data/LocalStore.kt",
            "data/src/main/kotlin/com/mcp/data/LocalStore.kt",
        )
        assertTrue(
            "saveSessions 的临时文件名必须含唯一成分（System.nanoTime()）",
            src.contains("f.name + \".\" + System.nanoTime() + \".tmp\""),
        )
        assertTrue(
            "不得退回固定的 `f.name + \".tmp\"`：并发落同一 tag 会互相截断",
            !src.contains("File(f.parentFile, f.name + \".tmp\")"),
        )
    }

    private fun kotlinSource(vararg candidates: String): String {
        val f = candidates.map { java.io.File(it) }.firstOrNull { it.exists() }
            ?: error("找不到源码：" + candidates.joinToString())
        return f.readText().replace("\r\n", "\n")
    }
}
