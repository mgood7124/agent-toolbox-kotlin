package com.mcp.prompt
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    import java.nio.file.Files
    
    class WorkspaceInstructionsTest {
    
        private fun tmp(): File = Files.createTempDirectory("ws-instr").toFile()
    
        @Test
        fun collectsOuterThenInner() {
            val root = tmp()
            File(root, "AGENTS.md").writeText("外层规矩")
            File(root, "sub").mkdirs()
            File(root, "sub/AGENTS.md").writeText("内层规矩")
    
            val text = WorkspaceInstructions.collect(root)
    
            // 外层必须排在内层之前（缓存与"内层更具体"都依赖这个顺序）。
            assertTrue(text.indexOf("外层规矩") < text.indexOf("内层规矩"))
            assertTrue(text.contains("AGENTS.md"))
        }
    
        @Test
        fun agentsMdWinsOverClaudeMd() {
            val root = tmp()
            File(root, "AGENTS.md").writeText("规范名")
            File(root, "CLAUDE.md").writeText("别名")
    
            val text = WorkspaceInstructions.collect(root)
    
            assertTrue(text.contains("规范名"))
            // 两份同时存在时只取规范名，否则同一段规矩会重复注入两遍。
            assertTrue(!text.contains("别名"))
        }
    
        @Test
        fun skipsBuildAndNodeModules() {
            val root = tmp()
            File(root, "AGENTS.md").writeText("根规矩")
            File(root, "node_modules/x").mkdirs()
            File(root, "node_modules/x/AGENTS.md").writeText("不该出现")
    
            val text = WorkspaceInstructions.collect(root)
    
            assertTrue(!text.contains("不该出现"))
        }
    
        @Test
        fun emptyWhenNoInstructionFiles() {
            assertEquals("", WorkspaceInstructions.collect(tmp()))
        }
    
        @Test
        fun stableOrderAcrossCalls() {
            val root = tmp()
            File(root, "b").mkdirs()
            File(root, "a").mkdirs()
            File(root, "a/AGENTS.md").writeText("A")
            File(root, "b/AGENTS.md").writeText("B")
    
            // 两次结果必须逐字节一致：顺序一抖，易变段就"变了"，白费一次前缀缓存。
            assertEquals(
                WorkspaceInstructions.collect(root),
                WorkspaceInstructions.collect(root),
            )
        }
    }
    