package com.mcp.core.memory
    
    import com.mcp.core.prompt.renderOpenAiVolatileSections
    import org.junit.Assert.assertTrue
    import org.junit.Assume.assumeTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 全链路端到端：**真实 memory.json → 索引行 → 易变段渲染结果**。
     *
     * 这是「模型到底知不知道这些记忆」的最终判据。前面每一段都有单测，
     * 但没有一条把它们串起来；串起来才发现过真实的断点（参数加了、函数体没 add）。
     *
     * 用真实文件而不是人造数据：字段缺失、旧格式这类问题只有真文件才暴露。
     */
    class RealMemoryToPromptE2ETest {
    
        @Test
        fun realMemory_flows_into_volatile_section() {
            val p = System.getenv("REAL_MEMORY_JSON")
            val f = if (p != null) File(p) else null
            if (f == null || !f.exists()) {
                assumeTrue("没有真实 memory.json，跳过", false)
                return
            }
            // ① 读真实库 → ② 生成索引行（与 MemoryHub.indexForPrompt 同规则）
            val enabled = MemoryRepository(f).load().filter { it.enabled }
            val index = enabled.joinToString("\n") { MemoryStore.indexLine(it) }
            assertTrue("真实库应能产出索引行", index.isNotBlank())
    
            // ③ 塞进易变段渲染
            val rendered = renderOpenAiVolatileSections(
                todoContext = null,
                operationHistory = "",
                complete = false,
                agentResults = null,
                memoryIndex = "## 长期记忆（索引）\n" + index,
            )
            assertTrue("易变段里必须出现记忆标题", rendered.contains("长期记忆"))
            for (item in enabled) {
                assertTrue(
                    "易变段落掉了条目 " + item.id + "：\n" + rendered,
                    rendered.contains(item.id),
                )
            }
        }
    }
    