package com.mcp.browser

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 浏览器层两处「大块内存」的回归测试。
 *
 * 事故形态：
 *  - 主框架 HTML 拦截先 readBytes() 再判 8MB —— 超大响应在判断之前就已经进堆；
 *  - 整页截图先收集全部屏位图再拼一份等大输出 —— 20 屏 ≈ 400MB，低内存机必 OOM。
 * 这里把「边读边封顶」与「按像素预算等比缩小」的纯逻辑钉住。
 */
class BrowserMemoryGuardTest {

    @Test
    fun `readBounded 在预算内原样读回`() {
        val src = ByteArray(1024) { (it % 251).toByte() }
        val got = BrowserInternals.readBounded(ByteArrayInputStream(src), 1024)
        assertNotNull("恰好等于上限应读成功", got)
        assertTrue(src.contentEquals(got))
    }

    @Test
    fun `readBounded 超限立刻返回 null 且不把流读完`() {
        // 上限 10 字节 + 1KB 缓冲：读到超过上限就停，剩余内容不再读。
        val count = longArrayOf(0)
        val src = object : InputStream() {
            override fun read(): Int = if (count[0]++ < 1_000_000) 7 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, 64)
                if (count[0] >= 1_000_000) return -1
                for (i in 0 until n) b[off + i] = 7
                count[0] += n
                return n
            }
        }
        assertNull(BrowserInternals.readBounded(src, 10))
        assertTrue("应在超过上限后停止读取，实际读了 ${count[0]}", count[0] < 100_000)
    }

    @Test
    fun `fitBitmapSize 预算内不缩放`() {
        val f = BrowserInternals.fitBitmapSize(1080, 2400, 8_000_000)
        assertEquals(1080, f.width)
        assertEquals(2400, f.height)
        assertFalse(f.scaled)
    }

    @Test
    fun `fitBitmapSize 超预算时等比缩小且面积不超限`() {
        val w = 1080
        val h = 2400 * 20
        val max = 8_000_000L
        val f = BrowserInternals.fitBitmapSize(w, h, max)
        assertTrue("应触发缩小", f.scaled)
        assertTrue("面积必须受控：${f.width}x${f.height}", f.width.toLong() * f.height <= max)
        val srcRatio = w.toDouble() / h.toDouble()
        val outRatio = f.width.toDouble() / f.height.toDouble()
        assertTrue("长宽比应保持一致（$srcRatio vs $outRatio）", kotlin.math.abs(srcRatio - outRatio) < 0.01)
        assertTrue("尺寸至少 1 像素", f.width >= 1 && f.height >= 1)
    }

    @Test
    fun `fitBitmapSize 极端长图仍不超预算`() {
        val f = BrowserInternals.fitBitmapSize(1440, 200_000, 1_000_000)
        assertTrue(f.scaled)
        assertTrue(f.width.toLong() * f.height <= 1_000_000)
    }

    @Test
    fun `fitBitmapSize 非法尺寸给安全值`() {
        val f = BrowserInternals.fitBitmapSize(0, 0, 100)
        assertEquals(1, f.width)
        assertEquals(1, f.height)
    }
}
