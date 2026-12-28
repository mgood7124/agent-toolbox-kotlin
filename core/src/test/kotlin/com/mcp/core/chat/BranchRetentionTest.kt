package com.mcp.core.chat
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 「重新生成 / 编辑重发 = 开新分支、旧内容保留」的端到端语义。
     *
     * 真实链路里这两条路径以前会 truncateHistoryAt 把锚点及其后全删，用户再也切不回旧回答。
     * 这里用纯数据结构把目标状态钉死：
     *   - 旧分支仍在历史里（可切回）
     *   - 选中哪一支，喂给模型的上下文就只有哪一支
     */
    class BranchRetentionTest {
    
        private fun u(id: String, parent: String, t: String) = ChatMessage(isUser = true, content = t, id = id, parentId = parent)
        private fun a(id: String, parent: String, t: String) = ChatMessage(isUser = false, content = t, id = id, parentId = parent)
    
        @Test
        fun `重新生成后旧回答仍在历史里且能切回`() {
            // 提问 1 → 回答 2；重新生成在 1 下再开一支 5
            val history = mutableListOf(u("1", "", "Q"), a("2", "1", "A-old"))
            val parent = LocalMessageTree.branchParentOf(history, "2")
            assertEquals("1", parent)
            history.add(a("5", parent!!, "A-new"))
    
            // 两支都在磁盘上
            assertEquals(3, history.size)
            // 选中新支：模型只看到 Q + A-new
            assertEquals(listOf("1", "5"), LocalMessageTree.pathToLeaf(history, "5").map { it.id })
            // 切回旧支：模型只看到 Q + A-old
            assertEquals(listOf("1", "2"), LocalMessageTree.pathToLeaf(history, "2").map { it.id })
        }
    
        @Test
        fun `编辑重发后原提问与后续对话都保留`() {
            // Q1 → A2 → Q3 → A4；用户编辑 Q1 重发，新提问 9 挂在 Q1 的父（根）下
            val history = mutableListOf(
                u("1", "", "Q1"), a("2", "1", "A2"), u("3", "2", "Q3"), a("4", "3", "A4"),
            )
            val parent = LocalMessageTree.branchParentOf(history, "1")
            assertEquals("", parent)
            history.add(u("9", "", "Q1-edited"))
            history.add(a("10", "9", "A-new"))
    
            // 旧支完整保留（4 条都在）
            assertEquals(listOf("1", "2", "3", "4"), LocalMessageTree.pathToLeaf(history, "4").map { it.id })
            // 新支只含改后提问与其回答
            assertEquals(listOf("9", "10"), LocalMessageTree.pathToLeaf(history, "10").map { it.id })
            // 根下现在是两个分支
            assertEquals(2, LocalMessageTree.siblingsOf(history, "9").size)
        }
    
        @Test
        fun `分支切换不会丢失任何历史条数`() {
            val history = listOf(
                u("1", "", "Q1"), a("2", "1", "A-old"), a("5", "1", "A-new"),
            )
            val before = history.size
            LocalMessageTree.pathToLeaf(history, "2")
            LocalMessageTree.pathToLeaf(history, "5")
            assertEquals(before, history.size)
            assertTrue(history.any { it.content == "A-old" })
            assertTrue(history.any { it.content == "A-new" })
        }
    
        @Test
        fun `追加时可指定父锚点开出兄弟分支`() {
            // 核心契约：编辑重发/重新生成要把新节点挂到「锚点的父」下，
            // 而不是无条件接在历史末条之后（后者会让新提问挂到被编辑提问的后续回复下）。
            val history = mutableListOf(
                u("1", "", "Q1"),
                a("2", "1", "A-old"),
                u("3", "2", "Q3"),
            )
            val res = LocalMessageTree.appendTagged(
                history, u("", "", "Q1-edited"),
                serverOwnsIds = false,
                parentOverride = "1",
                nextId = { "9" },
            )
            val stored = res.stored
            assertEquals("9", stored.id)
            assertEquals("1", stored.parentId)   // 挂在锚点的父下，不是末条 u3
        }
    
        @Test
        fun `不指定父锚点时仍接在末条之后`() {
            val history = mutableListOf(u("1", "", "Q1"), a("2", "1", "A1"))
            val res = LocalMessageTree.appendTagged(
                history, u("", "", "Q2"),
                serverOwnsIds = false,
                parentOverride = null,
                nextId = { "9" },
            )
            assertEquals("2", res.stored.parentId)
        }
    
        @Test
        fun `助手定稿同样支持指定父锚点`() {
            val history = mutableListOf(u("1", "", "Q1"), a("2", "1", "A-old"))
            val res = LocalMessageTree.finalizeAssistant(
                history, a("", "", "A-new"),
                serverOwnsIds = false,
                allowOverwrite = false,
                parentOverride = "1",
                nextId = { "5" },
            )
            assertEquals("1", res.stored.parentId)
            // 旧回复仍在（不覆盖、不删除）
            assertTrue(res.history.any { it.content == "A-old" })
        }
    }
    
