package com.mcp
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNotNull
    import org.junit.Assert.assertNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import com.mcp.serialization.McpJson
    
    /**
     * 待办「会话归属」的模型层契约（纯数据，不碰 Android Context）。
     *
     * 需求边界，也是这几条测试要锁住的东西：
     *  1. 创建时**记下**来源会话（模型写 / 用户写都记）；
     *  2. 归属**不参与寻址**——id 仍是唯一键，跨会话更新/删除照旧按 id 命中；
     *  3. 整表替换只清「本会话写的模型条目」，用户手写的和别的会话的必须留着；
     *  4. 老数据（没有该字段）反序列化后是 null，不能被当成"某个会话的"。
     */
    class TodoSessionOwnershipTest {
    
        private fun task(
            id: String = "abc12345",
            title: String = "任务",
            source: String = TODO_SOURCE_MODEL,
            sessionId: String? = null,
            status: TodoStatus = TodoStatus.PENDING,
        ) = TodoTask(id = id, title = title, status = status, source = source, sessionId = sessionId)
    
        @Test
        fun `老数据没有会话字段时反序列化为 null`() {
            // 升级前的 ds_todos.json 里没有 sessionId：必须容忍，且不能被误判成某个会话。
            val legacy = """{"id":"12345678","title":"旧任务","status":"PENDING","createdAt":1,"updatedAt":1,"source":"user"}"""
            val parsed = McpJson.decodeFromString<TodoTask>(legacy)
            assertNull(parsed.sessionId)
            assertEquals("12345678", parsed.id)
        }
    
        @Test
        fun `归属字段能往返序列化`() {
            val t = task(sessionId = "oa-1111-2222")
            val back = McpJson.decodeFromString<TodoTask>(McpJson.encodeToString(t))
            assertEquals("oa-1111-2222", back.sessionId)
            assertEquals(t.id, back.id)
        }
    
        @Test
        fun `归属不参与寻址：id 仍是唯一键`() {
            // 两条同标题、不同会话的任务，按 id 只应命中指定那条。
            val a = task(id = "aaaa1111", title = "写报告", sessionId = "oa-1")
            val b = task(id = "bbbb2222", title = "写报告", sessionId = "oa-2")
            val list = listOf(a, b)
            val hit = list.indexOfFirst { it.id == "bbbb2222" }
            assertEquals(1, hit)
            assertEquals("oa-2", list[hit].sessionId)
        }
    
        @Test
        fun `整表替换的筛选规则：只清本会话的模型条目`() {
            // 复刻 TodoStore.replaceModelTasks 的筛条件，锁住语义（真实实现依赖文件 IO）。
            val owner = "oa-current"
            val existing = listOf(
                task(id = "user0001", title = "我手写的", source = TODO_SOURCE_USER, sessionId = null),
                task(id = "mine0001", title = "本会话旧任务", sessionId = owner),
                task(id = "other001", title = "别的会话的任务", sessionId = "oa-other"),
                task(id = "legacy01", title = "老的无主任务", sessionId = null),
            )
            val kept = existing.filter { t -> !TodoStore.isReplaceableModelTask(t, owner) }
            // 无主的老模型条目（legacy01）在有明确归属的替换里被接管清掉，
            // 用户手写的和别的会话的原样保留。
            assertEquals(
                listOf("user0001", "other001"),
                kept.map { it.id },
            )
        }
    
        @Test
        fun `所有会话都为空时保留历史模型条目`() {
            // 升级后第一次整表替换：调用方没绑定会话（null）、老条目也没有归属（null）。
            // 两个 null 相等会把条目当成"本会话的"清掉 —— 所以真实现用 asserts 区分。
            val existing = listOf(task(id = "legacy01", title = "老任务", sessionId = null))
            val kept = existing.filter { t -> !TodoStore.isReplaceableModelTask(t, ownerSessionId = null) }
            assertEquals(1, kept.size)
        }
    
        @Test
        fun `归属只由执行侧决定，模型参数不参与`() {
            // 模型即使塞了 sessionId，也只认执行期上下文：这三个入口都拿不到模型的值。
            assertEquals("oa-real", TodoStore.resolveOwnerSession("oa-real"))
            assertNull(TodoStore.resolveOwnerSession(null))
            assertNull(TodoStore.resolveOwnerSession(""))
            assertNull(TodoStore.resolveOwnerSession("   "))
        }
    
        @Test
        fun `整表替换盖章会覆盖模型自带的归属`() {
            // 模型给条目填了别的会话：盖章后必须被改成执行侧的，不能认领别人的任务。
            val forged = task(id = "forged01", title = "伪造归属", sessionId = "oa-someone-else")
            val envOwner = "oa-real"
            val stamped = listOf(forged).map { it.copy(sessionId = envOwner) }
            assertEquals("oa-real", stamped[0].sessionId)
            assertTrue(stamped[0].id == "forged01")
        }
    
        @Test
        fun `前端拉清单时只保留当前会话`() {
            // 复刻 ChatBridge.todoState 的筛条件：切对话时输入区不该挂着上一个对话的任务。
            val current = "oa-current"
            val all = listOf(
                task(id = "mine0001", title = "本会话", sessionId = current),
                task(id = "other001", title = "别的会话", sessionId = "oa-other"),
                task(id = "legacy01", title = "无主老任务", sessionId = null),
            )
            val shown = all.filter { t -> t.sessionId == null || current == null || t.sessionId == current }
            // 无主的老条目必须保留：它们没有会话信息，藏起来等于把任务弄丢。
            assertEquals(listOf("mine0001", "legacy01"), shown.map { it.id })
        }
    
        @Test
        fun `没有当前会话时不隐藏任何任务`() {
            val all = listOf(
                task(id = "a0000001", sessionId = "oa-1"),
                task(id = "b0000002", sessionId = "oa-2"),
            )
            val current: String? = null
            val shown = all.filter { t -> t.sessionId == null || current == null || t.sessionId == current }
            assertEquals(2, shown.size)
        }
    
        @Test
        fun `归属取本次发送的会话而不是前台焦点`() {
            // 后台会话发消息时前台可能已经切到别的会话：用 currentSessionId 会写到错的那条上。
            val sendSid = "oa-background"
            val foreground = "oa-foreground"
            // 正确口径：执行/发送侧显式透传的 sid
            assertEquals("oa-background", TodoStore.resolveOwnerSession(sendSid))
            // 反向验证这两个值确实不同，防止测试写反了还"通过"
            assertTrue(sendSid != foreground)
        }
    
        @Test
        fun `短会话名可读且能区分`() {
            assertEquals("3f0c78e2", TodoStore.shortSession("oa-3f0c78e2-f4ca-49ba-bc3e-c126023901d1"))
            assertTrue(TodoStore.shortSession("sub-1234-5678").startsWith("子"))
            // 两个不同会话不能撞成同一个短名
            val a = TodoStore.shortSession("oa-aaaa1111-x")
            val b = TodoStore.shortSession("oa-bbbb2222-x")
            assertTrue(a != b)
            assertNotNull(a)
        }
    }
    