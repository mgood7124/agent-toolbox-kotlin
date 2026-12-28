package com.mcp

import com.mcp.core.service.ServiceKey
import com.mcp.core.service.Services
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 能力接缝的接线契约：三个键、缺省兜底、门面热切换。
 *
 * 改造前 [CapabilityRegistry] 是三个 `@Volatile var`，消费方直接读字段；现在键在 [Seams]，
 * 实现在进程级注册表 [Services] 里，门面只负责「切」。这里钉住这次改造里最容易被后续「顺手简化」毁掉的三件事：
 *
 *  1. **键名就是服务名**（`fs` / `shell` / `subprocess`）。注册表按名字判重，改名等于换服务；
 *     而重名的第二个键不会报错，只会互相顶掉。
 *  2. **缺省兜底**：谁都没注册时 `.current` 仍返回内置实现，消费方永远拿不到 null —— 与变量时代逐项一致。
 *     这是**暂时的**静默兜底（阶段二按必需/可选/危险三档收紧），但在收紧之前行为不能变。
 *  3. **热切换是「替换」不是「重复注册」**：走注册表的 replace，不会撞同名硬失败；
 *     且 `resetShellToSelected` 只动 shell、不碰 subprocess。
 *
 * 不测真起 PRoot / 真起进程：JVM 单测里那两个环境不可用（同 PersistentShellIsolationTest 的说明），
 * 这里只验证接线与切换语义。
 */
class CapabilitySeamRegistryTest {

    /** 只用来断言身份：真实 shell 实现需要 Context，单测里碰不到。 */
    private class FakeShell(private val label: String) : ShellProvider {
        override val id = label
        override val lastError: String? = null
        override fun isReady(ctx: android.content.Context): Boolean = true
        override suspend fun ensureInitialized(ctx: android.content.Context, onProgress: (String) -> Unit): Boolean = true
        override fun execute(
            ctx: android.content.Context,
            script: String,
            timeoutSeconds: Long,
            onLine: ((String) -> Unit)?,
        ): ShellResult = ShellResult(0, "")
        override fun status(ctx: android.content.Context): String = label
    }

    private class FakeFs(private val label: String) : FsProvider {
        override val id = label
        override fun resolveTarget(ctx: android.content.Context, path: String): Pair<FileTarget, String?> =
            FileTarget.None(File(path)) to null
    }

    private class FakeSubprocess(private val label: String) : SubprocessProvider {
        override val id = label
        override fun start(ctx: android.content.Context, script: String, logFile: File): Process =
            throw UnsupportedOperationException("测试不真起进程")
    }

    @After
    fun tearDown() {
        // 注册表是进程级的（整个 JVM 一份），用例之间必须还原，
        // 否则下一个用例看到的「缺省」是上一个用例留下的假实现。
        CapabilityRegistry.resetShellToSelected()
        unregister(Seams.Fs)
        unregister(Seams.Subprocess)
    }

    // ── 键表 ───────────────────────────────────────────────────────────

    @Test
    fun `键表名字就是三个服务名`() {
        // 名字是判重依据，也是日志里唯一能看懂的标识。
        assertEquals("fs", Seams.Fs.name)
        assertEquals("shell", Seams.Shell.name)
        assertEquals("subprocess", Seams.Subprocess.name)
    }

    // ── 缺省兜底 ───────────────────────────────────────────────────────

    @Test
    fun `没人注册时 current 返回内置实现而不是 null`() {
        // fs 外面恒包一层 [SafBackedFsProvider]（宿主负责 SAF 兜底，见 CapabilitySeam 注释），
        // 所以这里断言「落到内置实现」，而不是对象同一性 —— 对象同一性已不成立。
        assertTrue(Seams.Fs.current is SafBackedFsProvider)
        assertEquals("local", Seams.Fs.current.id)
        assertSame(ProotShellProvider, Seams.Shell.current)
        assertSame(ProotSubprocessProvider, Seams.Subprocess.current)
    }

    @Test
    fun `current 不会因为被读而把内置实现写进注册表`() {
        // 这点很关键：若「首次读取时 provide 默认值」，内置实现就占住了名字，
        // 之后真正想提供 fs 的插件会撞「同名重复」硬失败，默认值变成焊死的第一个提供方。
        assertTrue(Seams.Fs.current is SafBackedFsProvider)
        assertNull("读一次不该产生注册", Services.get(Seams.Fs))
    }

    @Test
    fun `有人注册时 current 用注册的那一份`() {
        CapabilityRegistry.usePersistentShell(FakeShell("persistent"))
        assertTrue("注册之后必须优先于内置默认值", Seams.Shell.current is FakeShell)
    }

    @Test
    fun `撤销注册后回落到内置实现`() {
        val undo = Services.replace(Seams.Fs, FakeFs("fake-fs"))
        // 外面恒包 SAF 装饰器，所以用 id 断言「当前是谁在提供」，而不是对象同一性。
        assertEquals("fake-fs", Seams.Fs.current.id)
        undo()
        assertNull("撤销之后注册表里不该再留着这个键", Services.get(Seams.Fs))
        assertEquals("撤销之后回到内置实现", "local", Seams.Fs.current.id)
    }

    // ── 门面热切换 ─────────────────────────────────────────────────────

    @Test
    fun `usePersistentShell 之后 resetShellToSelected 能切回去`() {
        // 持久模式只是**临时借用** shell 键：进入时不该改写 selected，
        // 否则退出持久模式会「切回持久实现自己」，等于没退出。
        CapabilityRegistry.usePersistentShell(FakeShell("persistent"))
        assertTrue(Seams.Shell.current is FakeShell)

        CapabilityRegistry.resetShellToSelected()
        assertSame(ProotShellProvider, Seams.Shell.current)
    }

    @Test
    fun `resetShellToSelected 不动 subprocess`() {
        // 持久模式只接管 shell。若这里顺手把 subprocess 也重置，正在跑的后台任务后端会从脚下被换掉。
        val fakeSub = FakeSubprocess("fake-sub")
        val undo = Services.replace(Seams.Subprocess, fakeSub)
        try {
            CapabilityRegistry.resetShellToSelected()
            assertSame(fakeSub, Seams.Subprocess.current)
        } finally {
            undo()
        }
    }

    @Test
    fun `连续切换不会撞同名重复`() {
        // 改造前是直接赋值，永远不会抛；改成注册表之后如果误用 provide，
        // 第二次切换就会硬失败（注册表对同名重复是刻意抛错的）。这条锁住「热切换必须走 replace」。
        CapabilityRegistry.usePersistentShell(FakeShell("a"))
        CapabilityRegistry.usePersistentShell(FakeShell("b"))
        assertEquals("b", Seams.Shell.current.id)
    }

    // ── 辅助 ───────────────────────────────────────────────────────────

    /**
     * 把某个键的当前实现摘掉。
     *
     * [Services] 刻意没暴露 clear（使用者不该能凭空清空别人的服务），所以这里借 replace 的返回值：
     * 「先替换成同一个值，再执行它返回的 disposer」= 按名 + 值删掉自己。
     * 只有 fs / subprocess 需要这么做 —— shell 有门面入口（resetShellToSelected）。
     */
    private fun <T : Any> unregister(key: ServiceKey<T>) {
        val current = Services.get(key) ?: return
        Services.replace(key, current)()
    }
}
