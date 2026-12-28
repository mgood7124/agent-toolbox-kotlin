package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 文件工具上限的**对齐**测试。
 *
 * 三层值：
 *   dsh 原生       READ_LIMIT=2000 行 / READ_MAX_LINE_LENGTH=2000 字符
 *   破甲 #22 抬高   READ_LIMIT=20000 行 / READ_MAX_LINE_LENGTH=10000 字符
 *   本机原来       500 行 / 500 字符（最紧的一档）
 *
 * 本机跟到破甲那一档：一次读 2 万行足以覆盖绝大多数源码文件全文，
 * 单行 1 万字符足以容纳压缩产物。模型不再需要为「读不完」反复分段往返。
 */
class FileToolLimitsTest {

    private val src: String by lazy {
        val candidates = listOf(
            File("src/main/java/com/mcp/FileTools.kt"),
            File("../app/src/main/java/com/mcp/FileTools.kt"),
            File("../../app/src/main/java/com/mcp/FileTools.kt"),
        )
        candidates.firstOrNull { it.isFile }?.readText() ?: error("找不到 FileTools.kt")
    }

    @Test
    fun `grep 单行上限对齐破甲的 10000`() {
        assertTrue("GREP_LINE_MAX_CHARS 必须是 10000", src.contains("GREP_LINE_MAX_CHARS = 10000"))
        assertTrue("grep 必须用它截断", src.contains("take(GREP_LINE_MAX_CHARS)"))
    }

    @Test
    fun `读取行数上限对齐破甲的 20000`() {
        assertTrue("READ_LINES_MAX 必须是 20000", src.contains("READ_LINES_MAX = 20000"))
        assertTrue("head_lines 必须用它", src.contains("coerceIn(1, READ_LINES_MAX)"))
    }

    @Test
    fun `不许再退回写死的 500`() {
        // 500 是旧值：grep 单行与 context_lines 都曾写死它。
        assertTrue(
            "take(500) 会砍掉长行，模型看到残句却以为完整",
            !src.contains("take(500)"),
        )
        assertTrue(
            "coerceIn(0, 500) 会限制上下文行数，已统一到 READ_LINES_MAX",
            !src.contains("coerceIn(0, 500)"),
        )
    }
}
