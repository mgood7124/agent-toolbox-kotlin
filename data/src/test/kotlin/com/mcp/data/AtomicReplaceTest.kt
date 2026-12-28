package com.mcp.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * 原子替换的跨平台语义。
 *
 * 为什么必须钉住：`replaceFileAtomically` 的两条路径各管一类平台，删掉任何一条都会
 * 在某类设备上静默失效，而失效的表现是「文件没坏、但内容还是旧的」——最难查的那种。
 *
 *  - Android/Linux：`File.renameTo` 直接覆盖且原子（API 1 就有）。
 *  - Windows：`renameTo` 覆盖不了已存在的目标，只有 `Files.move(REPLACE_EXISTING)` 能。
 *  - API 24/25（minSdk=24，未开 desugaring）：`java.nio.file` **不存在**，
 *    所以公开入口必须在调用它之前就按 SDK 返回。
 *
 * 单测跑在 JVM 上，`android.os.Build.VERSION.SDK_INT` 是 stub（返回 0），因此
 * 公开入口在这里等价于「API 24 设备」——正好可以直接验证旧平台分支；
 * 而 API 26+ 的 NIO 路径由 [nioReplaceExisting] 直接覆盖。
 */
class AtomicReplaceTest {

    private fun tempDir(): File =
        File.createTempFile("atomic-replace", "").let { f ->
            f.delete()
            f.mkdirs()
            f
        }

    @Test
    fun `目标不存在时 renameTo 直接建立`() {
        // 这条与平台无关：目标不存在时 rename(2) 本来就能成功，旧机型也走这条。
        val dir = tempDir()
        val target = File(dir, "new.json")
        val tmp = File(dir, "new.json.1.tmp")
        tmp.writeText("hello")

        assertTrue(replaceFileAtomically(tmp, target))
        assertEquals("hello", target.readText())
        dir.deleteRecursively()
    }

    /**
     * API 24/25 必须在不触碰 NIO 的情况下使用 renameTo。
     * Android/Linux 的 rename(2) 能原子覆盖已存在目标；Windows JVM 则不能。
     * SDK_INT 在本地 JVM 测试中为 0，因此这里验证旧 API 分支，并按宿主文件系统
     * 对 renameTo 的实际能力断言结果。
     */
    @Test
    fun `API 24 上已存在目标时遵循宿主 renameTo 覆盖语义且不调用 NIO`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("旧内容")
        val tmp = File(dir, "sessions.json.1.tmp")
        tmp.writeText("新内容")

        val expected = !System.getProperty("os.name").lowercase().contains("windows")
        assertEquals("API 24 分支必须直接使用宿主 renameTo 语义", expected, replaceFileAtomically(tmp, target))
        if (expected) {
            assertEquals("成功后目标必须是新内容", "新内容", target.readText())
            assertFalse("成功后临时文件应已移走", tmp.exists())
        } else {
            assertEquals("失败时目标必须保持原样", "旧内容", target.readText())
            assertTrue("失败时 tmp 由调用方清理", tmp.exists())
        }
        dir.deleteRecursively()
    }

    @Test
    fun `API 26 及以上目标已存在时替换成功且内容为新内容`() {
        // Windows 上这条就是 renameTo 的死穴：它对已存在目标必返 false，
        // 只有 Files.move(REPLACE_EXISTING) 能替换。
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("旧内容")
        val tmp = File(dir, "sessions.json.1.tmp")
        tmp.writeText("新内容")

        assertTrue("目标已存在时也必须替换成功", nioReplaceExisting(tmp, target))
        assertEquals("新内容", target.readText())
        assertTrue("临时文件应已被移走", !tmp.exists())
        dir.deleteRecursively()
    }

    /**
     * 并发替换同一目标：最终内容必须是**某一个写者的完整内容**。
     *
     * 这条正是 LocalStore.saveSessions 曾经踩的坑——两个写者共用固定名 `xxx.json.tmp` 时，
     * 它们会互相截断对方正在写的临时文件，先完成 rename 的那个把「另一份半截 JSON」
     * 盖上主文件。用固定 tmp 名跑本用例，`finalText in payloads` 会失败。
     *
     * ⚠️ 断言的是**原子性**而不是「永不失败」：Windows 上两个线程同时 rename 到同一目标
     * 会偶发共享冲突（sharing violation），helper 如实返回 false。
     * 这是平台事实，不该用重试掩盖 —— 真实调用点（LocalStore / FileTools / 压缩器）
     * 都对 false 有各自的兜底。本用例只要求：失败不得留下半份内容、成功必须完整。
     */
    @Test
    fun `并发替换同一目标时内容是某个写者的完整内容`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("init")
        // 长度各不相同：半截写入会立刻暴露成「既不是 A 也不是 B」。
        val payloads = (0 until 8).map { i -> "w$i:" + (i + 1).toString().repeat(20_000) }
        val failures = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())

        val threads = payloads.mapIndexed { i, payload ->
            Thread {
                try {
                    repeat(40) { round ->
                        val tmp = File(dir, "w$i.$round.tmp")
                        tmp.writeText(payload)
                        attempts.incrementAndGet()
                        if (!nioReplaceExisting(tmp, target)) {
                            failures.incrementAndGet()
                            // 真实调用点同样要自己清 tmp（helper 失败时不动目标、不删 tmp）。
                            tmp.delete()
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(60_000) }

        assertTrue("并发替换不得抛异常: " + errors.joinToString { it.message ?: it.toString() }, errors.isEmpty())
        assertTrue("线程未在 60s 内结束（疑似卡在文件锁上）", threads.none { it.isAlive })
        val finalText = target.readText()
        assertTrue(
            "最终内容必须是某一写者的完整内容（失败 ${failures.get()}/${attempts.get()} 次），实得 " +
                finalText.length + " 字节（写者长度: " + payloads.joinToString { it.length.toString() } + "）",
            payloads.contains(finalText),
        )
        assertTrue("320 次替换不该全部失败", failures.get() < attempts.get())
        val leftovers = dir.listFiles()!!.filter { it.name.endsWith(".tmp") }.map { it.name }
        assertEquals("不得残留临时文件", emptyList<String>(), leftovers)
        dir.deleteRecursively()
    }

    /**
     * 源码契约：公开入口必须在碰 `java.nio.file` 之前按 SDK 返回。
     *
     * 这条防的是「把两条路径合并成 try/catch」的退化写法——那在 Android 7.x 上会抛
     * `NoClassDefFoundError`，而单测跑在 JVM 上永远发现不了（类在 JVM 里总是存在）。
     */
    @Test
    fun `公开入口在调用 NIO 之前按 SDK 版本分流`() {
        val src = sequenceOf(
            File("src/main/kotlin/com/mcp/data/AtomicReplace.kt"),
            File("data/src/main/kotlin/com/mcp/data/AtomicReplace.kt"),
        ).firstOrNull { it.exists() }?.readText()?.replace("\r\n", "\n")
            ?: throw AssertionError("找不到 AtomicReplace.kt")
        assertTrue(
            "API 24/25 上 java.nio.file 不存在，必须在调用前按 SDK 返回",
            src.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.O"),
        )
        assertTrue(
            "NIO 路径必须整段隔离在 @TargetApi 函数里，否则 lint 的 NewApi 会（正确地）报错",
            src.contains("@TargetApi(Build.VERSION_CODES.O)"),
        )
    }
}
