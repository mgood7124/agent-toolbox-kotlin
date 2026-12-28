package com.mcp.llm
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    import java.nio.file.Files
    
    /**
     * 文档 `file_id` 复用表 + 失效识别的契约（见 docs/prefix-cache.md ⑧）。
     *
     * 这两件事共同决定「历史里带文档的那条消息能不能逐字节稳定」：
     *  - 复用命中 → 不重新上传 → 同一个 file_id → 前缀可命中；
     *  - 服务端报失效 → 必须能被识别出来 → 重新上传一次 → 恢复；识别不出来就是用户卡在一个 400 上。
     */
    class FileIdCacheTest {
    
        private fun tempFile(bytes: String = "hello"): File {
            val f = Files.createTempFile("doc", ".txt").toFile()
            f.writeText(bytes)
            return f
        }
    
        @Test
        fun `同一份文件第二次取到同一个 id`() {
            FileIdCache.clear()
            val f = tempFile()
            FileIdCache.put(f.absolutePath, f, "file-1")
            val hit = FileIdCache.get(f.absolutePath, f)
            assertEquals("文件没变就必须复用同一个 id", "file-1", hit?.fileId)
        }
    
        @Test
        fun `文件内容变了不能复用旧 id`() {
            FileIdCache.clear()
            val f = tempFile("v1")
            FileIdCache.put(f.absolutePath, f, "file-1")
            // 模拟「同一路径被新内容覆盖」：大小或修改时间任一变化都必须重传，
            // 否则模型读到的是上一个版本——比缓存没命中严重得多。
            f.writeText("version 2 with more bytes")
            assertNull("文件内容已变，旧 id 必须失效", FileIdCache.get(f.absolutePath, f))
        }
    
        @Test
        fun `显式失效后不再命中`() {
            FileIdCache.clear()
            val f = tempFile()
            FileIdCache.put(f.absolutePath, f, "file-1")
            assertTrue(FileIdCache.invalidate(f.absolutePath))
            assertNull(FileIdCache.get(f.absolutePath, f))
            // 幂等：再失效一次返回 false，不抛
            assertFalse(FileIdCache.invalidate(f.absolutePath))
        }
    
        @Test
        fun `按 id 反查也能失效`() {
            FileIdCache.clear()
            val f = tempFile()
            FileIdCache.put(f.absolutePath, f, "file-x")
            // 服务端错误通常只带 id、不带我们的路径，必须能反查
            assertTrue(FileIdCache.invalidateByFileId("file-x"))
            assertNull(FileIdCache.get(f.absolutePath, f))
            assertFalse(FileIdCache.invalidateByFileId("file-not-there"))
        }
    
        @Test
        fun `识别常见的 file_id 失效文案`() {
            val shouldMatch = listOf(
                "Invalid 'file_id': 'file-abc'",
                "No such file object: file-abc",
                "invalid file_id",
                "File not found",
                "file has expired",
                "附件不存在",
                "文件已失效",
            )
            for (m in shouldMatch) {
                assertTrue("应识别为失效：$m", FileIdCache.isStaleFileIdError(m))
            }
        }
    
        @Test
        fun `不把无关错误当成失效`() {
            val shouldNotMatch = listOf(
                // 上下文超窗、配额、限流都不是「文件没了」，误判会让它白重传一遍
                "context_length_exceeded",
                "insufficient quota",
                "rate limit reached",
                "invalid_request_error: unsupported_parameter",
                "",
                null,
            )
            for (m in shouldNotMatch) {
                assertFalse("不该识别为失效：$m", FileIdCache.isStaleFileIdError(m))
            }
        }
    }
    