package com.mcp.core.memory
    
    import com.mcp.core.prompt.MemoryIndexBinding
    import com.mcp.core.prompt.PromptSeams
    import com.mcp.core.service.Services
    import com.mcp.core.prompt.PromptBlockConfig
import com.mcp.core.prompt.PromptBlockId
import com.mcp.core.prompt.renderOpenAiVolatileSections
    import org.junit.After
    import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 「记忆是怎么进到模型脑子里的」这条链路的契约。
     *
     * 链路：MemoryHub.indexForPrompt（app 侧）→ Services / PromptSeams.MemoryIndex（进程级登记）
     *      → SystemPromptComposer 组包时从注册表现取
     *      → 系统提示词：
     *          DeepSeek 链：身份段里的「## 长期记忆：记什么、什么时候查」+「## 长期记忆（索引）」
     *          OpenAI 链：**规范在 system（稳定）**，索引在**易变段**（历史之后、当前提问之前）
     *
     * 真实事故：OpenAI 链有段时间只接了两路信号（待办 / 操作记录），记忆段没接 ——
     * 记忆页里明明存着两条，对话里模型却完全不知道。所以这里既测「登记能不能取到」，
     * 也测「渲染结果里真的有没有」。
     */
    class MemoryPromptInjectionTest {
    
        private val disposers = mutableListOf<() -> Unit>()

        private fun provideAvailability(provider: () -> Boolean) {
            disposers += Services.provide(PromptSeams.MemoryAvailable, provider)
        }

        private fun provideMemory(provider: () -> String) {
            disposers += Services.provide(PromptSeams.MemoryIndex, provider)
        }

        @After
        fun tearDown() {
            disposers.asReversed().forEach { it() }
            disposers.clear()
        }
    
        @Test
        fun binding_returns_registered_provider_text() {
            provideMemory { "m_1 · 沟通偏好 [表达] — 称呼用「你」" }
            assertTrue(MemoryIndexBinding.current().contains("沟通偏好"))
        }
    
        @Test
        fun binding_swallows_provider_exceptions() {
            // 记忆读不出来不该让整轮对话失败：provider 抛异常时返回空串。
            provideMemory { throw IllegalStateException("disk gone") }
            assertTrue(MemoryIndexBinding.current().isEmpty())
        }
    
        @Test
        fun binding_empty_when_nothing_registered() {
            assertTrue(MemoryIndexBinding.current().isEmpty())
        }

        @Test
        fun availability_defaults_to_true() {
            // 未接线（微信 responder / 单测早于 ToolRuntime）按可用处理：
            // 宁可多给一段说明，也不要回到「有工具却不说怎么用」。
            assertTrue(MemoryIndexBinding.isAvailable())
        }

        @Test
        fun availability_reflects_memory_switch() {
            // 记忆库总开关关掉时，规范必须一起消失：此时 mind_* 全回 memory_disabled，
            // 还教模型「用 mind_save 记」等于让它去撞墙。
            provideAvailability { false }
            assertFalse(MemoryIndexBinding.isAvailable())
        }

        @Test
        fun availability_failure_falls_back_to_available() {
            provideAvailability { throw IllegalStateException("sp gone") }
            assertTrue("读开关失败不该让整段规范静默消失", MemoryIndexBinding.isAvailable())
        }
    

    @Test
    fun volatileSection_carries_memory_only() {
        // 记忆索引是易变段唯一的内容（缓存最优位置：改动只废尾段）。
        // 待办 / 操作记录 / 子 Agent 通知已下线：与历史里的工具结果重复，只是白占位置。
        val rendered = renderOpenAiVolatileSections(
            todoContext = "- 修好记忆注入",
            operationHistory = "  - run_code ✓",
            complete = false,
            agentResults = "子 Agent 结果",
            memoryIndex = "## 长期记忆（索引）\nm_1 · 沟通偏好",
        )
        assertTrue("记忆索引必须在：\n" + rendered, rendered.contains("m_1"))
        assertTrue("待办已下线：\n" + rendered, !rendered.contains("当前待办任务"))
        assertTrue("操作记录已下线：\n" + rendered, !rendered.contains("最近操作记录"))
        assertTrue("子 Agent 通知已下线：\n" + rendered, !rendered.contains("子 Agent 完成通知"))
    }}
