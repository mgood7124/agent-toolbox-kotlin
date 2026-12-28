package com.mcp.compaction
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Rule
    import org.junit.Test
    import org.junit.rules.TemporaryFolder
    import java.io.File
    
    
    /**
     * ToolResultSpill 的清理语义测试：容量配额、TTL 过期、孤儿目录回收。
     *
     * 全部用真实临时目录 + 注入时间，不起 Android Context（纯 JVM 可跑）。
     */
    class ToolResultSpillCleanupTest {
    
        @get:Rule
        val tmp = TemporaryFolder()
    
        private val now = 1_700_000_000_000L
    
        /** 写一个指定内容与 mtime 的文件。 */
        private fun write(dir: File, name: String, size: Int, mtime: Long): File {
            dir.mkdirs()
            val f = File(dir, name)
            f.writeBytes(ByteArray(size) { 'a'.code.toByte() })
            f.setLastModified(mtime)
            return f
        }
    
        @Test
        fun `超配额时先删最旧的文件`() {
            val dir = tmp.newFolder("sess")
            val old = write(dir, "a.txt", 100, now - 3000)
            val mid = write(dir, "b.txt", 100, now - 2000)
            val fresh = write(dir, "c.txt", 100, now - 1000)
    
            val stats = ToolResultSpill.enforceQuota(dir, 250)
    
            assertEquals("应淘汰 1 个最旧文件", 1, stats.filesRemoved)
            assertFalse("最旧的应被删除", old.exists())
            assertTrue("次旧应保留", mid.exists())
            assertTrue("最新应保留", fresh.exists())
            assertEquals(200L, dir.listFiles()!!.sumOf { it.length() })
        }
    
        @Test
        fun `配额淘汰保留刚写入的文件`() {
            val dir = tmp.newFolder("sess")
            val old = write(dir, "a.txt", 100, now - 3000)
            val keep = write(dir, "b.txt", 100, now - 1000)
    
            // keep 单独就超限：宁可超限也不能删掉它（正文里的定位符会失效）
            ToolResultSpill.enforceQuota(dir, 50, keep = keep)
    
            assertTrue("刚写入的文件必须保留", keep.exists())
            assertFalse("更旧的文件应被淘汰", old.exists())
        }
    
        @Test
        fun `TTL 过期的文件被删除`() {
            val dir = tmp.newFolder("sess")
            val expired = write(dir, "old.txt", 100, now - 8 * 24 * 3600_000L)
            val alive = write(dir, "new.txt", 100, now - 3600_000L)
    
            val stats = ToolResultSpill.sweepSessionDir(dir, now)
    
            assertEquals("应删掉 1 个过期文件", 1, stats.filesRemoved)
            assertFalse("过期文件应删除", expired.exists())
            assertTrue("未过期文件应保留", alive.exists())
        }
    
        @Test
        fun `未过期且未超配额的目录不被误删`() {
            val dir = tmp.newFolder("sess")
            val a = write(dir, "a.txt", 100, now - 3600_000L)
            val b = write(dir, "b.txt", 100, now - 7200_000L)
    
            val stats = ToolResultSpill.sweepSessionDir(dir, now)
    
            assertEquals(0, stats.filesRemoved)
            assertTrue(a.exists())
            assertTrue(b.exists())
        }
    
        @Test
        fun `会话仍存在的目录不被当成孤儿回收`() {
            val root = tmp.newFolder("spill")
            val dir = File(root, "oa-alive")
            // 目录 mtime 必须显式设成「已存在很久」：TemporaryFolder 建出来的目录 mtime 是
            // **真实当前时间**，而本测试注入的 now 是固定时间戳（2023-11）。不设的话
            // lastModified() 远大于 now，宽限期判定恒不通过 —— 测到的就不是「会话存活」，
            // 而是「目录太新」，用例名与实际覆盖面不符。
            dir.mkdirs()
            dir.setLastModified(now - 10 * 24 * 3600_000L)
            // 文件 mtime 留在 TTL 内：本用例隔离验证的是孤儿判定，不该被 TTL 清空干扰
            // （否则文件被删 → 目录变空 → 走「剪除空目录」分支，dirsRemoved 会是 1）。
            val f = write(dir, "a.txt", 100, now - 3600_000L)

            val stats = ToolResultSpill.sweepSpill(root, now, sessionExists = { true })

            assertEquals("活着的会话目录不该被回收", 0, stats.dirsRemoved)
            assertTrue("活着的会话正文不该被删", f.exists())
        }
    
        @Test
        fun `会话已不存在的孤儿目录被回收`() {
            val root = tmp.newFolder("spill")
            val orphan = File(root, "oa-gone")
            write(orphan, "a.txt", 100, now - 10 * 24 * 3600_000L)
            // 目录本身也要够旧（超出宽限期），否则视为「刚被删、清单未刷新」
            orphan.setLastModified(now - 10 * 24 * 3600_000L)
    
            val stats = ToolResultSpill.sweepSpill(root, now, sessionExists = { false })
    
            assertEquals("孤儿目录应被回收", 1, stats.dirsRemoved)
            assertFalse(orphan.exists())
            assertEquals("孤儿目录里的文件应计入删除数", 1, stats.filesRemoved)
        }
    
        @Test
        fun `刚被删的目录在宽限期内不回收`() {
            val root = tmp.newFolder("spill")
            val dir = File(root, "oa-just-deleted")
            write(dir, "a.txt", 100, now - 1000)
            dir.setLastModified(now - 1000)
    
            val stats = ToolResultSpill.sweepSpill(root, now, sessionExists = { false })
    
            assertEquals("宽限期内不该回收", 0, stats.dirsRemoved)
            assertTrue(dir.exists())
        }
    
        @Test
        fun `判定不可信时不回收任何目录`() {
            val root = tmp.newFolder("spill")
            val dir = File(root, "oa-gone")
            dir.mkdirs()
            dir.setLastModified(now - 10 * 24 * 3600_000L)
            // 文件 mtime 同样留在 TTL 内。此前这里是 now-10 天（> 7 天 TTL），
            // 于是文件被 TTL 删掉、目录变空后被「剪除空目录」计入 dirsRemoved=1，
            // 用例失败却与孤儿判定无关 —— 变量没隔离，测的其实是 TTL。
            // 本用例要钉的是：sessionExists=null 时**孤儿回收整体不启动**。
            val f = write(dir, "a.txt", 100, now - 3600_000L)

            // sessionExists = null：宁可留垃圾也不误删正在用着的正文
            val stats = ToolResultSpill.sweepSpill(root, now, sessionExists = null)

            assertEquals("判定不可信时不该回收任何目录", 0, stats.dirsRemoved)
            assertTrue("判定不可信时不该删任何正文", f.exists())
            assertTrue(dir.exists())
        }
    
        @Test
        fun `写入路径上就会守配额`() {
            // 直接验证写入后调用的清理函数在真实目录上的行为（maybeSpill 需要 Context，这里只测纯逻辑）
            val dir = tmp.newFolder("sess")
            write(dir, "a.txt", 100, now - 3000)
            val fresh = write(dir, "b.txt", 100, now - 1000)
    
            val stats = ToolResultSpill.enforceQuota(dir, 150, keep = fresh)
    
            assertEquals(1, stats.filesRemoved)
            assertTrue(fresh.exists())
            assertEquals(100L, dir.listFiles()!!.sumOf { it.length() })
        }
    
        @Test
        fun `TTL 口径与 janitor 一致为七天`() {
            assertEquals(7L * 24 * 60 * 60 * 1000, ToolResultSpill.SPILL_TTL_MS)
            // 配额必须显著大于触发落盘的单条阈值，否则几份大输出就能把最近写入的文件挤掉，
            // 让正文里的定位符指向已删除文件（比不落盘更糟）。
            assertEquals(2L * 1024 * 1024 * 1024, ToolResultSpill.MAX_SESSION_SPILL_BYTES)
            assertTrue(
                "单条落盘阈值超过配额的百分之一就说明配额太小",
                ToolResultSpill.PREVIEW_AFTER_BYTES * 100L <= ToolResultSpill.MAX_SESSION_SPILL_BYTES,
            )
        }
    }
    