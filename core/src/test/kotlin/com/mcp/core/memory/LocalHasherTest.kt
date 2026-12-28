package com.mcp.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地哈希向量的契约。
 *
 * 它存在的唯一理由：补上 BM25 的「换个说法就搜不到」。所以断言也都围绕这一点：
 * 同族写法必须比无关文本更接近，且必须完全离线可复现（同一输入两次结果逐位相同）。
 */
class LocalHasherTest {

    private fun cos(a: List<Float>, b: List<Float>): Double = MemoryStore.cosine(a, b)

    @Test
    fun `维度固定且已归一化`() {
        val v = LocalHasher.embed("gradlew assembleDebug 打包")
        assertEquals(LocalHasher.DIM, v.size)
        val norm = Math.sqrt(v.sumOf { it.toDouble() * it })
        assertEquals(1.0, norm, 1e-5)
    }

    @Test
    fun `同族写法比无关文本更接近`() {
        val base = LocalHasher.embed("构建命令用 gradlew assembleDebug")
        val same = LocalHasher.embed("打包命令用 gradlew assembleDebug")
        val unrelated = LocalHasher.embed("明天天气怎么样")
        assertTrue("共享词干的两句必须更近", cos(base, same) > cos(base, unrelated));
        assertTrue(cos(base, same) > 0.3)
    }

    @Test
    fun `中文换个说法能拉近`() {
        val a = LocalHasher.embed("记忆库检索实现")
        val b = LocalHasher.embed("检索记忆库的实现细节")
        val c = LocalHasher.embed("红烧肉做法")
        assertTrue(cos(a, b) > cos(a, c))
    }

    @Test
    fun `同一输入完全可复现`() {
        assertEquals(
            LocalHasher.embed("可复现性测试"),
            LocalHasher.embed("可复现性测试"),
        )
    }

    @Test
    fun `空文本给零向量而不是崩`() {
        val v = LocalHasher.embed("");
        assertEquals(LocalHasher.DIM, v.size)
        assertTrue(v.all { it == 0f })
    }
}
