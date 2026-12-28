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
 * Both paths in [replaceFileAtomically] are required. Android/Linux renameTo can atomically
 * replace an existing target, while Windows renameTo cannot. API 24/25 also lack
 * java.nio.file, so the public entry point must check the SDK before referencing NIO.
 *
 * Local JVM tests see Build.VERSION.SDK_INT as 0, which exercises the legacy branch.
 * The API 26+ NIO path is tested directly through [nioReplaceExisting].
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
        val dir = tempDir()
        val target = File(dir, "new.json")
        val tmp = File(dir, "new.json.1.tmp")
        tmp.writeText("hello")

        assertTrue(replaceFileAtomically(tmp, target))
        assertEquals("hello", target.readText())
        dir.deleteRecursively()
    }

    /**
     * API 24/25 must use renameTo without touching NIO. The expected result depends on
     * the host filesystem: Android/Linux replaces an existing target; Windows does not.
     */
    @Test
    fun `API 24 follows host renameTo replacement semantics without calling NIO`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("old content")
        val tmp = File(dir, "sessions.json.1.tmp")
        tmp.writeText("new content")

        val expected = !System.getProperty("os.name").lowercase().contains("windows")
        assertEquals("API 24 must use the host renameTo behavior", expected, replaceFileAtomically(tmp, target))
        if (expected) {
            assertEquals("new content", target.readText())
            assertFalse("The temporary file must be moved after success", tmp.exists())
        } else {
            assertEquals("old content", target.readText())
            assertTrue("The caller must clean up the temporary file after failure", tmp.exists())
        }
        dir.deleteRecursively()
    }

    @Test
    fun `API 26+ replaces an existing target with the new content`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("old content")
        val tmp = File(dir, "sessions.json.1.tmp")
        tmp.writeText("new content")

        assertTrue("Replacement must succeed when the target already exists", nioReplaceExisting(tmp, target))
        assertEquals("new content", target.readText())
        assertFalse("The temporary file must have been moved", tmp.exists())
        dir.deleteRecursively()
    }

    /**
     * Concurrent replacement must leave the complete contents from one writer.
     *
     * This protects against a previous LocalStore.saveSessions failure mode: writers sharing
     * a fixed temporary filename can truncate each other's data, allowing partial JSON to
     * replace the main file. Each writer below uses a unique temporary filename.
     *
     * This test checks atomicity, not guaranteed success. Windows can report a sharing
     * violation when threads rename to the same target concurrently. The helper returns
     * false in that case; production call sites provide their own fallback behavior.
     */
    @Test
    fun `concurrent replacements leave one writer's complete content`() {
        val dir = tempDir()
        val target = File(dir, "sessions.json")
        target.writeText("init")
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
        assertTrue("Threads did not finish within 60 seconds", threads.none { it.isAlive })
        val finalText = target.readText()
        assertTrue(
            "Final contents must be one writer's complete payload (failures ${failures.get()}/${attempts.get()}), got " +
                finalText.length + " bytes",
            payloads.contains(finalText),
        )
        assertTrue("Not all 320 replacement attempts should fail", failures.get() < attempts.get())
        val leftovers = dir.listFiles()!!.filter { it.name.endsWith(".tmp") }.map { it.name }
        assertEquals("No temporary files should remain", emptyList<String>(), leftovers)
        dir.deleteRecursively()
    }

    /**
     * Source contract: branch on the SDK before referencing java.nio.file.
     * A try/catch around the NIO call would still throw NoClassDefFoundError on Android 7.x,
     * and local JVM tests cannot detect that because the class exists on the JVM.
     */
    @Test
    fun `public entry point dispatches by SDK before calling NIO`() {
        val src = sequenceOf(
            File("src/main/kotlin/com/mcp/data/AtomicReplace.kt"),
            File("data/src/main/kotlin/com/mcp/data/AtomicReplace.kt"),
        ).firstOrNull { it.exists() }?.readText()?.replace("\r\n", "\n")
            ?: throw AssertionError("AtomicReplace.kt not found")
        assertTrue(
            "java.nio.file is unavailable on API 24/25; branch on the SDK before calling it",
            src.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.O"),
        )
        assertTrue(
            "The NIO path must be isolated in an @TargetApi function",
            src.contains("@TargetApi(Build.VERSION_CODES.O)"),
        )
    }
}
