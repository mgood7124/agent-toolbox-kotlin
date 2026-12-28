package com.mcp.llm
    
    import org.junit.Assert.assertEquals
    import org.junit.Test
    
    /**
     * 请求级思考档位覆盖（[LLMConfig.reasoningEffortOverride]）。
     *
     * 为什么必须有这一层：客户端是按**全局** active 档案构造的，档位天生是全局的。
     * 而子 Agent 可以点名档位、换模型时也可能必须换档位——这两种意图只能经请求级字段表达。
     * 早先没有这个字段，于是「模型写了 reasoning_effort」在出站前被静默丢掉：
     * 用户以为设了，实际一直按全局值跑。
     */
    class ReasoningEffortOverrideTest {
    
        @Test
        fun `默认不覆盖 用客户端配置`() {
            val cfg = LLMConfig(model = "m")
            assertEquals("xhigh", cfg.effectiveReasoningEffort("xhigh"))
        }
    
        @Test
        fun `请求级覆盖优先于客户端配置`() {
            val cfg = LLMConfig(model = "m", reasoningEffortOverride = "low")
            assertEquals("low", cfg.effectiveReasoningEffort("xhigh"))
        }
    
        @Test
        fun `空白覆盖等同不覆盖`() {
            // 调用方常直接传工具入参，可能带前后空白或空串，不能让它把档位清成非法值。
            assertEquals("high", LLMConfig(reasoningEffortOverride = "").effectiveReasoningEffort("high"))
            assertEquals("high", LLMConfig(reasoningEffortOverride = "   ").effectiveReasoningEffort("high"))
        }
    
        @Test
        fun `档位与思考开关正交`() {
            // 关着思考时档位不下发（由 ReasoningEffort.plan 决定），但配置本身不该被改写：
            // 同一个请求对象在开关变化后还要复用，提前把它抹平会让下一轮丢失强度。
            val cfg = LLMConfig(model = "m", thinkingEnabled = false, reasoningEffortOverride = "xhigh")
            assertEquals("xhigh", cfg.effectiveReasoningEffort("low"))
        }
    
        @Test
        fun `覆盖的档位真的进到出站计划里`() {
            // 端到端钉子：覆盖值必须经 plan 走到 wire 字段，而不是只停在配置对象上。
            val plan = ReasoningEffort.plan(
                endpoint = ReasoningEffort.Endpoint.COMPAT_GATEWAY,
                thinkingEnabled = true,
                storedLevel = LLMConfig(reasoningEffortOverride = "low").effectiveReasoningEffort("high"),
            )
            assertEquals("low", plan.topLevelEffort)
        }
    }
    