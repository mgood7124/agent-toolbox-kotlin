package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * SAF 兜底的边界契约。
 *
 * 背景：插件能决定「文件在哪」，但决定不了「用什么身份进去」——
 * SAF 授权是 Android 系统能力，只有一套。插件接管 fs 后若不补这一层，
 * 用户授权过的目录会全部失效（插件只会回普通路径）。
 *
 * 这里锁 [SafFallback.decide] 的边界：该兜的兜、不该兜的绝不兜。
 * 兜多了会绕过插件的安全判定；兜少了授权目录照样打不开。
 *
 * 真正访问 SAF 的那几步要 Context，本仓无 Robolectric，留给真机验证。
 */
class SafBackedFsProviderTest {

    private val file = File("/storage/emulated/0/Documents/a.txt")

    @Test
    fun `只有普通文件目标且无错误才值得兜`() {
        assertTrue(SafFallback.shouldRewrite(FileTarget.FileRef(file), null))
        assertFalse("None 表示查无此路径，不是没权限", SafFallback.shouldRewrite(FileTarget.None(file), null))
        assertFalse("有错误就是有意拒绝", SafFallback.shouldRewrite(FileTarget.FileRef(file), "无存储权限"))
    }

    @Test
    fun `内层拒绝时原样透传且完全不碰加载器`() {
        var touched = false
        val (target, error) = SafFallback.decide(
            FileTarget.None(File("/etc/passwd")), "路径不允许包含 ..",
        ) { touched = true; null }
        assertTrue(target is FileTarget.None)
        assertEquals("路径不允许包含 ..", error)
        assertFalse("明确拒绝的路径不许触发 SAF 解析，否则就是绕过安全判定", touched)
    }

    @Test
    fun `查无此路径时也不碰加载器`() {
        var touched = false
        val (_, error) = SafFallback.decide(FileTarget.None(file), null) { touched = true; null }
        assertNull(error)
        assertFalse(touched)
    }

    @Test
    fun `普通文件且无错误时问一次加载器`() {
        var asked = 0
        SafFallback.decide(FileTarget.FileRef(file), null) { asked++; null }
        assertEquals("应当恰好问一次", 1, asked)
    }

    @Test
    fun `加载器命中时采用它给出的目标`() {
        // 单测造不出真 DocumentFile（需要 Context），这里只验证 decide 的委托语义：
        // 加载器给什么就用什么，且 error 保持为空。
        val hit = FileTarget.None(File("/saf-hit"))
        val (target, error) = SafFallback.decide(FileTarget.FileRef(file), null) { hit }
        assertSame("必须采用加载器给出的目标", hit, target)
        assertNull(error)
    }

    @Test
    fun `加载器没命中时保留内层结论`() {
        val original = FileTarget.FileRef(file)
        val (target, error) = SafFallback.decide(original, null) { null }
        assertSame(original, target)
        assertNull(error)
    }
}
