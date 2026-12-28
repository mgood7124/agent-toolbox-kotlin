package com.mcp.core.prompt
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 「人设把内置模板顶掉后，工作区路径必须仍然可见」的回归测试。
     *
     * ## 修掉的问题
     *
     * 人设 / 自定义提示词是**整体替换** assets/system_prompt.txt（不是追加），
     * 而内置模板自带「## 工作目录（会话沙箱）」一段。用户一换人设，那段就整段消失，
     * 模型从此不知道本会话的工作区在哪 —— 但它手里有 write_file / read_file，
     * 于是要么瞎猜路径，要么把文件写到 filesDir 根目录。
     *
     * 表现很隐蔽：人设内容看着完全正常，只是「模型老往错的地方写文件」。
     *
     * ## 判据
     *
     * 看渲染结果里**有没有那个工作区绝对路径**（而不是有没有占位符）：
     *  - 用户写了 {{WORKSPACE_DIR}} → 替换后含路径 → 不追加；
     *  - 用户手写了路径 → 含路径 → 不追加；
     *  - 两者都没有 → 追加标准段。
     */
    class PersonaWorkspaceInjectionTest {
    
        private val workspace = "/data/user/0/com.mcp/files/workspace/session-abc"
    
        @Test
        fun `人设没写占位符时自动补工作目录段`() {
            val rendered = ensureWorkspaceSection("你是一位严谨的代码审查员，只关注正确性。", workspace)
            // 人设原文保留
            assertTrue(rendered.contains("严谨的代码审查员"))
            // 工作区路径被补进来了
            assertTrue("必须补上工作区路径", rendered.contains(workspace))
            assertTrue("必须带段落标题", rendered.contains("## 工作目录（会话沙箱）"))
        }
    
        @Test
        fun `人设写了占位符时替换且不重复追加`() {
            // 占位符替换发生在调用本函数之前（renderSystemPrompt 里 replace）
            val rendered = ensureWorkspaceSection("你是助手。写文件请用 $workspace。", workspace)
            assertEquals("工作区路径不应重复出现", 1, countOccurrences(rendered, workspace))
            assertFalse("不该额外追加段落标题", rendered.contains("## 工作目录（会话沙箱）"))
        }
    
        @Test
        fun `人设手写路径时也算已告知 不追加`() {
            val rendered = ensureWorkspaceSection("你是助手。文件一律写到 $workspace 下。", workspace)
            assertTrue(rendered.contains(workspace))
            assertFalse("手写路径已足够，不该再追加一段", rendered.contains("## 工作目录（会话沙箱）"))
        }
    
        @Test
        fun `内置模板自带工作目录段 不该重复追加`() {
            // assets/system_prompt.txt 里本来就有该段（含占位符，渲染后是真实路径）
            val template = "## 工作目录（会话沙箱）\n- 本会话拥有一个独立的内部工作目录：$workspace\n"
            val rendered = ensureWorkspaceSection(template, workspace)
            assertEquals("内置模板已含工作区段，不应重复", 1, countOccurrences(rendered, workspace))
        }
    
        @Test
        fun `拿不到工作区时原样返回不追加噪音`() {
            val src = "你是助手。"
            assertEquals(src, ensureWorkspaceSection(src, null))
            assertEquals(src, ensureWorkspaceSection(src, "   "))
        }
    
        @Test
        fun `追加时与正文之间留空行`() {
            val rendered = ensureWorkspaceSection("你是助手。", workspace)
            assertTrue("段落之间应有空行分隔", rendered.contains("你是助手。\n\n## 工作目录（会话沙箱）"))
        }
    
        private fun countOccurrences(haystack: String, needle: String): Int {
            var count = 0
            var idx = haystack.indexOf(needle)
            while (idx >= 0) {
                count++
                idx = haystack.indexOf(needle, idx + needle.length)
            }
            return count
        }
    }
    