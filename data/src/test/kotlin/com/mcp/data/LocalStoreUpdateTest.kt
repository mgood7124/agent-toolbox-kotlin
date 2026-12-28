package com.mcp.data

import com.mcp.core.chat.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * 会话列表的「读改写」原子性。
 *
 * 为什么必须有这一层：`saveSessions` 是整份覆盖写，而调用方普遍是
 * `loadSessions → 改内存 → saveSessions` 三段式，且分属三套互不排斥的锁
 * （SessionTitleCoordinator 的 saveMutex、ChatBridge 的 historyLock、主线程）。
 * 两个写者各读到同一份旧列表、各改一处，后落盘的那份把前一份整段覆盖 ——
 * 表现就是「刚新建的会话在磁盘上消失，界面里还在，下次启动没了」。
 * 唯一 tmp 名只能防互相截断，防不了这种丢更新，所以需要 [LocalStore.updateSessionsIn]。
 */
class LocalStoreUpdateTest {

    private fun tempDir(): File = File.createTempFile("localstore", "").let { f ->
        f.delete()
        f.mkdirs()
        f
    }

    @Test
    fun `并发 upsert 一条都不许丢`() {
        val dir = tempDir()
        val f = File(dir, "ds_sessions.json")
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val n = 16

        val threads = (0 until n).map { i ->
            Thread {
                try {
                    val failure = LocalStore.updateSessionsIn(f) { list ->
                        list.add(ChatSession("s$i", title = "t$i"))
                        true
                    }
                    if (failure != null) errors.add(failure)
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }

        assertTrue("写盘不得失败: " + errors.joinToString { it.message ?: it.toString() }, errors.isEmpty())
        val ids = LocalStore.readSessionsFile(f).map { it.id }.toSet()
        assertEquals(
            "16 个写者各自新增一条，一条都不许丢（丢更新就是这里少了几条）",
            (0 until n).map { "s$it" }.toSet(),
            ids,
        )
        dir.deleteRecursively()
    }

    @Test
    fun `已有条目在更新其它条目时保持不变`() {
        val dir = tempDir()
        val f = File(dir, "oa_sessions.json")
        assertNull(LocalStore.updateSessionsIn(f) { list -> list.add(ChatSession("keep", title = "旧")); true })

        val failure = LocalStore.updateSessionsIn(f) { list ->
            val i = list.indexOfFirst { it.id == "keep" }
            list[i] = list[i].copy(title = "新")
            true
        }

        assertNull("正常更新不该报错", failure)
        val list = LocalStore.readSessionsFile(f)
        assertEquals(1, list.size)
        assertEquals("新", list.single().title)
        dir.deleteRecursively()
    }

    @Test
    fun `mutate 返回 false 时不落盘`() {
        val dir = tempDir()
        val f = File(dir, "ds_sessions.json")
        assertNull(LocalStore.updateSessionsIn(f) { list -> list.add(ChatSession("a")); true })

        val failure = LocalStore.updateSessionsIn(f) { list ->
            list.clear()          // 改坏了也不许写下去
            false                 // 「目标不存在，放弃本次写入」
        }

        assertNull(failure)
        assertEquals("返回 false 表示放弃写入，磁盘必须保持原样", listOf("a"), LocalStore.readSessionsFile(f).map { it.id })
        dir.deleteRecursively()
    }

    @Test
    fun `mutate 抛异常时如实返回原因且不动文件`() {
        val dir = tempDir()
        val f = File(dir, "ds_sessions.json")
        assertNull(LocalStore.updateSessionsIn(f) { list -> list.add(ChatSession("a")); true })

        val failure = LocalStore.updateSessionsIn(f) { list ->
            list.clear()
            error("mutate 自己炸了")
        }

        assertTrue("必须把异常交回调用方，不能静默吞掉", failure != null && failure.message == "mutate 自己炸了")
        assertEquals("失败时磁盘必须保持原样", listOf("a"), LocalStore.readSessionsFile(f).map { it.id })
        dir.deleteRecursively()
    }

    /**
     * 主文件坏掉时必须回退 `.bak`：这条链路是「会话列表永久丢失」的最后一道闸。
     * 主文件被写成半截 JSON 时，saveSessions 会先把好内容备份成 `.bak`。
     */
    @Test
    fun `主文件损坏时回退到备份`() {
        val dir = tempDir()
        val f = File(dir, "ds_sessions.json")
        assertNull(LocalStore.updateSessionsIn(f) { list -> list.add(ChatSession("a")); true })
        // 再写一次：这次会把上一份「可解析」的内容备份成 .bak
        assertNull(LocalStore.updateSessionsIn(f) { list -> list.add(ChatSession("b")); true })
        assertTrue("第二次保存后应存在 .bak", File(dir, "ds_sessions.json.bak").exists())

        f.writeText("[{\"id\":\"ds-1\"")   // 半截 JSON
        val ids = LocalStore.readSessionsFile(f).map { it.id }
        assertEquals("主文件坏了必须回退 .bak", listOf("a"), ids)
        dir.deleteRecursively()
    }
}
