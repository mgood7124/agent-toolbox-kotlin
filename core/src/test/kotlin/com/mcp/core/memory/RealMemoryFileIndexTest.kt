package com.mcp.core.memory
    
    import org.junit.Assert.assertTrue
    import org.junit.Assume.assumeTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 用**真实落盘文件**验证「记忆 → 索引行」这一段。
     *
     * 前面的单测都在验证规则（人造数据），但它们证明不了「用户库里那份 memory.json
     * 真能被读成索引行」。真实文件的坑往往在字段缺失、旧格式、序列化默认值上 ——
     * 例如 enabled 字段在整个文件里都不存在时，反序列化能否正确回落成 true。
     *
     * 文件路径用环境变量 `REAL_MEMORY_JSON` 传入；缺文件则 skip。
     */
    class RealMemoryFileIndexTest {
    
        private fun realFile(): File? {
            val p = System.getenv("REAL_MEMORY_JSON")
            if (p == null) return null
            val f = File(p)
            return if (f.exists()) f else null
        }
    
        @Test
        fun realMemoryFile_parses_and_produces_index_lines() {
            val f = realFile()
            if (f == null) {
                assumeTrue("没有真实 memory.json，跳过", false)
                return
            }
            val items = MemoryRepository(f).load()
            assertTrue("真实文件里必须能读出条目（读不出=序列化字段对不上）", items.isNotEmpty())
    
            val enabled = items.filter { it.enabled }
            assertTrue("启用条目不能为 0，否则一条记忆都进不了提示词", enabled.isNotEmpty())
    
            val text = enabled.joinToString("\n") { MemoryStore.indexLine(it) }
            assertTrue("拼出来的索引文本不能为空", text.isNotBlank())
            assertTrue("必须含至少一个 m_ 开头的 id", text.contains("m_"))
            for (item in enabled) {
                assertTrue(
                    "索引行必须含 id，实际：" + MemoryStore.indexLine(item),
                    MemoryStore.indexLine(item).contains(item.id),
                )
            }
        }
    }
    