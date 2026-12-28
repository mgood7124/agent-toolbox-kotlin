package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * glob → 正则的语义（glob 工具与 grep 的文件名过滤共用这一份实现）。
 *
 * 为什么值得钉：这本来依赖 `java.nio.file.FileSystems.getPathMatcher`，而它是 **API 26**
 * 的类、minSdk 是 24 —— Android 7.x 上调用直接抛 `NoClassDefFoundError`，整个 glob 工具
 * 不可用。改成自带实现后，「`*` 不跨目录、`**` 跨目录、`[!x]` 取反、`{}` 择一」这些
 * 语义只能靠这些用例保证，否则会静默变成「匹配少了/多了」。
 */
class GlobRegexTest {

    private fun matches(glob: String, path: String): Boolean = globToRegex(glob).matches(path)

    @Test
    fun `单星号不跨目录分隔符`() {
        assertTrue(matches("*.txt", "a.txt"))
        assertFalse("`*` 不得跨 `/`，否则 *.txt 会匹配整条绝对路径", matches("*.txt", "/sdcard/a.txt"))
    }

    @Test
    fun `双星号跨目录`() {
        assertTrue(matches("**/*.kt", "/sdcard/a/b.kt"))
        assertTrue(matches("**/*.kt", "b.kt"))
        assertTrue(matches("/sdcard/**", "/sdcard/a/b.kt"))
        assertFalse(matches("**/*.kt", "/sdcard/a/b.java"))
    }

    @Test
    fun `问号只吃一个非分隔字符`() {
        assertTrue(matches("a?c", "abc"))
        assertFalse("`?` 不得跨目录", matches("a?c", "a/c"))
        assertFalse("`?` 只吃一个字符", matches("a?c", "abbc"))
    }

    @Test
    fun `字符类与取反`() {
        assertTrue(matches("[ab].kt", "a.kt"))
        assertFalse(matches("[ab].kt", "c.kt"))
        assertTrue("glob 的取反写法是 [!abc]", matches("[!ab].kt", "c.kt"))
        assertFalse(matches("[!ab].kt", "a.kt"))
    }

    @Test
    fun `花括号择一`() {
        assertTrue(matches("*.{kt,java}", "a.java"))
        assertTrue(matches("*.{kt,java}", "a.kt"))
        assertFalse(matches("*.{kt,java}", "a.py"))
        assertTrue("花括号里的分支也可以带通配", matches("{*.kt,*.java}", "x.kt"))
    }

    @Test
    fun `点号按字面处理而不是正则通配`() {
        assertTrue(matches("a.kt", "a.kt"))
        assertFalse("`.` 必须转义，否则 a.kt 会匹配 axkt", matches("a.kt", "axkt"))
    }
}
