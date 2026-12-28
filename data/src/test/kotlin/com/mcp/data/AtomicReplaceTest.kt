package com.mcp.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cross-platform semantics for atomic replacement.
 *
 * Why this behavior must be pinned down:`replaceFileAtomically` has two paths that each serve a different class of platforms. Removing either path
 * silently breaks some devices. The file remains intact but retains its old contents — one of the hardest failure modes to diagnose.
 *
 *  - Android/Linux:`File.renameTo` atomically replaces an existing target (available since API 1).
 *  - Windows:`renameTo` cannot replace an existing target; only `Files.move(REPLACE_EXISTING)` can.
 *  - API 24/25(minSdk=24, no desugaring):`java.nio.file` **不存在**，
 *    so the public entry point must branch on the SDK before referencing it.
 *
 * Local JVM tests run with`android.os.Build.VERSION.SDK_INT` stubbed to 0, so
 * the public entry point behaves like the API 24 branch, allowing us to test the legacy path directly;
 * the API 26+ NIO path is tested through [nioReplaceExisting] 直接覆盖。
 */
class AtomicReplaceTest {

    private fun tempDir(): File =
        File.createTempFile("atomic-replace", "").let { f ->
            f.delete()
            f.mkdirs()
            f
        }

    @Test
    fun `renameTo creates a target when it does not exist`() {
        // Platform-independent: rename(2) can create a target when it does not exist.
        val dir = tempDir()
        val target = File(dir, "new.json")
        val tmp = File(dir, "new.json.1.tmp")
        tmp.writeText("hello")

        assertTrue(replaceFileAtomically(tmp, target))
        assertEquals("hello", target.readText())
        dir.deleteRecursively()
    }

    /**
     * API 24/25 must use renameTo without touching NIO.
     * Android/Linux 的 rename(2) 能原子覆盖已存在目标；Windows JVM 则不can.
     * SDK_INT is 0 in local JVM tests, so this verifies the legacy API branch and asserts the result according to the host filesystem's
     * actual renameTo behavior.
     */
    @Test
    fun `API 24 follows host renameTo replacement semantics without calling NIO`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("old content")
        val tmp = File(dir, "sessions.json.1.tmp")
        tmp.writeText("new content")

        val expected = !System.getProperty("os.name").lowercase().contains("windows")
        assertEquals("The API 24 branch must use host renameTo semantics directly", expected, replaceFileAtomically(tmp, target))
        if (expected) {
            assertEquals("成功后目标必须是new content", "new content", target.readText())
            assertFalse("The temporary file must be moved after success", tmp.exists())
        } else {
            assertEquals("The target must remain unchanged after failure", "old content", target.readText())
            assertTrue("The caller must clean up the temporary file after failure", tmp.exists())
        }
        dir.deleteRecursively()
    }

    @Test
    fun `API 26 及以上目标已存在时替换成功且内容为new content`() {
        // On Windows, this is the limitation of renameTo: it returns false for an existing target;
        // only Files.move(REPLACE_EXISTING) can replace it.
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("old content")
        val tmp = File(dir, "sessions.json.1.tmp")
        tmp.writeText("new content")

        assertTrue("Replacement must succeed even when the target already exists", nioReplaceExisting(tmp, target))
        assertEquals("new content", target.readText())
        assertTrue("The temporary file must have been moved", !tmp.exists())
        dir.deleteRecursively()
    }

    /**
     * Concurrent replacement of one target: the final contents must be the complete contents written by exactly one writer.
     *
     * This reproduces a bug previously encountered by LocalStore.saveSessions: when two writers share a fixed name `xxx.json.tmp` they can truncate each other's temporary files.
     * The first rename can then overwrite the main file with another writer's partial JSON.
     * Using a fixed temporary filename in this test would make`finalText in payloads` fail.
     *
     * The assertion checks atomicity, not guaranteed success: on Windows, concurrent renames to the same target
     * can occasionally hit a sharing violation; the helper correctly returns false.
     * Do not hide this platform behavior with retries. Real call sites (LocalStore / FileTools / compressor)
     * each have their own fallback. This test requires only that failures never leave partial contents and successes are complete.
     */
    @Test
    fun `concurrent replacements leave one writer's complete content`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("init")
        // Different payload lengths make partial writes immediately distinguishable.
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
                            // Call sites must also clean up the temporary file when the helper fails.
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

        assertTrue("Concurrent replacement must not throw: " + errors.joinToString { it.message ?: it.toString() }, errors.isEmpty())
        assertTrue("Threads did not finish within 60 seconds (possible file-lock deadlock)", threads.none { it.isAlive })
        val finalText = target.readText()
        assertTrue(
            "Final contents must be one writer's complete payload (failures ${failures.get()}/${attempts.get()}), got " +
                finalText.length + " bytes (writer lengths: " + payloads.joinToString { it.length.toString() } + " )",
            payloads.contains(finalText),
        )
        assertTrue("All 320 replacement attempts must not fail", failures.get() < attempts.get())
        val leftovers = dir.listFiles()!!.filter { it.name.endsWith(".tmp") }.map { it.name }
        assertEquals("No temporary files should remain", emptyList<String>(), leftovers)
        dir.deleteRecursively()
    }

    /**
     * Source contract: the public entry point must branch on the SDK before touching `java.nio.file` java.nio.file.
     *
     * This guards against merging both paths into try/catch, which would throw
     * `NoClassDefFoundError`，而单测跑在 JVM 上永远发现不了（类在 JVM 里总是存在 )。
     */
    @Test
    fun `public entry point dispatches by SDK before calling NIO`() {
        val src = sequenceOf(
            File("src/main/kotlin/com/mcp/data/AtomicReplace.kt"),
            File("data/src/main/kotlin/com/mcp/data/AtomicReplace.kt"),
        ).firstOrNull { it.exists() }?.readText()?.replace("\r\n", "\n")
            ?: throw AssertionError("AtomicReplace.kt not found")
        assertTrue(
            "API 24/25 上 java.nio.file does not exist,必须在调用前按 SDK 返回",
            src.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.O"),
        )
        assertTrue(
            "NIO 路径必须整段隔离在 @TargetApi 函数里，否则 lint 的 NewApi 会（正确地 )报错",
            src.contains("@TargetApi(Build.VERSION_CODES.O)"),
        )
    }
}
