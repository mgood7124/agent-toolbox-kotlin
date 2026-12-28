package com.mcp.ptc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PTC 并发契约的单测。
 *
 * 重点测两件容易静默出错的事：
 * 1. **认不出的工具默认独占** —— 漏判成并发的代价是数据竞争，不是慢一点。
 * 2. **切段顺序**：独占调用必须真的断开前后两段，否则「读 A、读 B、写 C、读 D」
 *    里的 A/B 会与 C 同时跑，写与读撞在一起。
 */
class PtcConcurrencyPolicyTest {

    @Test
    fun `只读工具判为并发安全`() {
        assertTrue(PtcConcurrencyPolicy.isParallelSafe("read_file"))
        assertTrue(PtcConcurrencyPolicy.isParallelSafe("grep"))
        assertTrue(PtcConcurrencyPolicy.isParallelSafe("list_files"))
    }

    @Test
    fun `写盘与 shell 判为独占`() {
        assertFalse(PtcConcurrencyPolicy.isParallelSafe("write_file"))
        assertFalse(PtcConcurrencyPolicy.isParallelSafe("run_bash"))
        assertFalse(PtcConcurrencyPolicy.isParallelSafe("delete_file"))
        assertFalse(PtcConcurrencyPolicy.isParallelSafe("ask_user"))
    }

    @Test
    fun `认不出的工具默认独占`() {
        assertFalse(PtcConcurrencyPolicy.isParallelSafe("some_tool_we_never_audited"))
        assertFalse(PtcConcurrencyPolicy.isParallelSafe(""))
    }

    @Test
    fun `连续只读合成一段`() {
        val seg = PtcConcurrencyPolicy.segment(listOf("read_file", "grep", "glob"))
        assertArrayEquals(intArrayOf(0, 0, 0), seg)
    }

    @Test
    fun `独占调用成为屏障_前后不共段`() {
        // 读A 读B 写C 读D → [AB] [C] [D]
        val seg = PtcConcurrencyPolicy.segment(listOf("read_file", "grep", "write_file", "list_files"))
        // 段号的具体数值是实现细节（是序号，不是稠密度），**只断言同段/不同段**——
        // 断言具体数字等于把实现钉死，下次调整编号方式就得改测试，而语义并没变。
        assertEquals("两个只读同段", seg[0], seg[1])
        assertNotEquals("独占调用不与它前面的只读同段", seg[0], seg[2])
        assertNotEquals("独占调用不与它后面的只读同段", seg[2], seg[3])
    }

    @Test
    fun `全独占时每项各占一段`() {
        val seg = PtcConcurrencyPolicy.segment(listOf("write_file", "run_bash"))
        assertNotEquals("两个独占调用不同段", seg[0], seg[1])
    }

    @Test
    fun `并发上限默认 10`() {
        assertEquals(10, PtcConcurrencyPolicy.MAX_PARALLEL_SUB_CALLS)
    }

    @Test
    fun `并发度被夹到上限内`() {
        // 超出的夹到 10（不静默开 200 个线程）
        assertEquals(10, PtcConcurrencyPolicy.clampParallel(200))
        assertEquals(10, PtcConcurrencyPolicy.clampParallel(11))
        // 区间内原样
        assertEquals(4, PtcConcurrencyPolicy.clampParallel(4))
        // 官方文档说 1 可退化成严格串行
        assertEquals(1, PtcConcurrencyPolicy.clampParallel(1))
    }

    @Test
    fun `非正并发度当串行而非零并发`() {
        // 传 0 的意图不可能是「零并发」——那会让这批调用一个都不跑、
        // 静默返回空结果，比慢一点糟得多。
        assertEquals(1, PtcConcurrencyPolicy.clampParallel(0))
        assertEquals(1, PtcConcurrencyPolicy.clampParallel(-5))
    }

    @Test
    fun `单个只读独占成一段`() {
        val seg = PtcConcurrencyPolicy.segment(listOf("read_file"))
        assertArrayEquals(intArrayOf(0), seg)
    }
}