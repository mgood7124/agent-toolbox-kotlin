package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [normalizeWebFsPath] 的契约。
 *
 * 背景（2026-12 真机）：模型写 `D:/扫码枪诊断.ps1` → File System Access 的
 * `getDirectoryHandle` 抛 `Name is not allowed`（名字里不允许 `:` / `\`）。
 * 挂载目录只能按**相对路径**访问，所以工具在发请求前把绝对路径归一化掉。
 */
class WebFsPathNormalizeTest {

    @Test
    fun `盘符路径剥掉盘符`() {
        assertEquals("扫码枪诊断.ps1", normalizeWebFsPath("D:/扫码枪诊断.ps1"))
        assertEquals("扫码枪诊断.ps1", normalizeWebFsPath("D:\\扫码枪诊断.ps1"))
        assertEquals("a/b/c.txt", normalizeWebFsPath("C:/a/b/c.txt"))
    }

    @Test
    fun `前导斜杠剥掉`() {
        assertEquals("a/b", normalizeWebFsPath("/a/b"))
        assertEquals("a/b", normalizeWebFsPath("\\a\\b"))
    }

    @Test
    fun `相对路径原样返回`() {
        assertEquals("src/main.rs", normalizeWebFsPath("src/main.rs"))
        assertEquals("README.md", normalizeWebFsPath("README.md"))
    }

    @Test
    fun `反斜杠统一成正斜杠`() {
        assertEquals("a/b/c.txt", normalizeWebFsPath("a\\b\\c.txt"))
    }

    @Test
    fun `点段被去掉 空段被去掉`() {
        assertEquals("a/b", normalizeWebFsPath("./a//b"))
    }

    @Test
    fun `空输入返回空串`() {
        assertEquals("", normalizeWebFsPath(""))
        assertEquals("", normalizeWebFsPath("   "))
        assertEquals("", normalizeWebFsPath("D:/") )
    }

    @Test
    fun `幂等`() {
        val once = normalizeWebFsPath("D:/a/b.txt")
        assertEquals(once, normalizeWebFsPath(once))
    }
}
