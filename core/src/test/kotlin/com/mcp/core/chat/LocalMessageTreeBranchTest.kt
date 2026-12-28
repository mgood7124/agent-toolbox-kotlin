package com.mcp.core.chat
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 分支语义的纯逻辑契约：
     *
     * 重新生成 / 编辑重发都是**开新分支**，旧分支必须留在本地（用户随时能切回去继续），
     * 但发给模型的上下文只能是「当前选中那一支」的链 —— 否则模型会同时看到两条回答。
     *
     * [LocalMessageTree.pathToLeaf] / [siblingsOf] 就是这两件事的全部依据，这里把它们钉死。
     */
    class LocalMessageTreeBranchTest {
    
        private fun user(id: String, parent: String, text: String = "u$id") =
            ChatMessage(isUser = true, content = text, id = id, parentId = parent)
    
        private fun ai(id: String, parent: String, text: String = "a$id") =
            ChatMessage(isUser = false, content = text, id = id, parentId = parent)
    
        /** 一条提问下面两条回答（重新生成后的形态），各自还带了后续对话。 */
        private val branched = listOf(
            user("1", ""),
            ai("2", "1"),
            user("3", "2"),
            ai("4", "3"),
            // 重新生成：同一提问 1 下的第二支
            ai("5", "1"),
            user("6", "5"),
            ai("7", "6"),
        )
    
        @Test
        fun `按叶子取链只返回该分支`() {
            val p = LocalMessageTree.pathToLeaf(branched, "7")
            assertEquals(listOf("1", "5", "6", "7"), p.map { it.id })
            // 旧分支的内容不得混进来
            assertTrue(p.none { it.id == "2" || it.id == "3" || it.id == "4" })
        }
    
        @Test
        fun `切回旧分支时取到旧链`() {
            val p = LocalMessageTree.pathToLeaf(branched, "4")
            assertEquals(listOf("1", "2", "3", "4"), p.map { it.id })
            assertTrue(p.none { it.id == "5" || it.id == "6" || it.id == "7" })
        }
    
        @Test
        fun `叶子为空时取末尾那条所在的链`() {
            val p = LocalMessageTree.pathToLeaf(branched, null)
            assertEquals(listOf("1", "5", "6", "7"), p.map { it.id })
        }
    
        @Test
        fun `叶子不存在时返回空`() {
            assertTrue(LocalMessageTree.pathToLeaf(branched, "不存在").isEmpty())
        }
    
        @Test
        fun `兄弟查询给出同一父下的同角色分支`() {
            val s = LocalMessageTree.siblingsOf(branched, "5")
            assertEquals(listOf("2", "5"), s.map { it.id })
            // 用户提问自己也是兄弟关系的一份（另一条编辑重发后的提问）
            val u = LocalMessageTree.siblingsOf(branched, "1")
            assertEquals(listOf("1"), u.map { it.id })
        }
    
        @Test
        fun `成环的脏数据不会死循环`() {
            val loop = listOf(user("1", "2"), ai("2", "1"))
            val p = LocalMessageTree.pathToLeaf(loop, "1")
            // 不抛异常、不挂起即可；结果至少包含起点
            assertTrue(p.isNotEmpty())
        }
    
        @Test
        fun `分支链保持时间顺序`() {
            val p = LocalMessageTree.pathToLeaf(branched, "7")
            // 输出顺序应与原列表顺序一致（根在前）
            assertEquals(p.map { it.id }, p.sortedBy { branched.indexOf(it) }.map { it.id })
        }
    
        @Test
        fun `分叉父锚点指向锚点的父节点`() {
            // 重新生成 ai(2)：新回复应挂在 1 下，与 2 并列
            assertEquals("1", LocalMessageTree.branchParentOf(branched, "2"))
            // 编辑重发 user(3)：新提问应挂在 2 下（与 3 并列）
            assertEquals("2", LocalMessageTree.branchParentOf(branched, "3"))
            // 根节点分叉：父为空串
            assertEquals("", LocalMessageTree.branchParentOf(branched, "1"))
            // 锚点不存在
            assertEquals(null, LocalMessageTree.branchParentOf(branched, "nope"))
        }
    
        @Test
        fun `分叉不会改动原有历史`() {
            val before = branched.map { it.id to it.parentId }
            LocalMessageTree.branchParentOf(branched, "2")
            LocalMessageTree.pathToLeaf(branched, "7")
            LocalMessageTree.siblingsOf(branched, "5")
            // 三个查询函数都必须是纯读的：历史条数与父子关系一个都不能变
            assertEquals(before, branched.map { it.id to it.parentId })
        }
    }
    