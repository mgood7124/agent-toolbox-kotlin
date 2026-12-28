package com.mcp.agent
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertNotNull
    import org.junit.Assert.assertNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 子 Agent 的**思考档位**契约。
     *
     * 为什么这些断言必须存在：这组优先级里每一条都对应一次真实事故——
     *  - 档位在路由折叠时被丢掉 → 模型写了 reasoning_effort，出站却按全局 high 跑；
     *  - 换模型后仍带着上一个模型的档位 → 要么被上游拒，要么静默按默认跑；
     *  - 父窗口有自己的档位却被全局默认盖掉 → 用户「设了没生效」。
     *
     * 档位本身只是「开思考时开到多猛」，所以这里也钉住一件事：**它不表达开关**。
     */
    class ChildLlmRouteTest {
    
        // ── 路由折叠 ────────────────────────────────────────────────────────────
    
        @Test
        fun `解析路由时三样都留下 模型 token 上限 档位`() {
            val route = ChildLlmRoute.parse("gpt-5", 2048, "low")
            assertNotNull(route)
            assertEquals("gpt-5", route!!.model)
            assertEquals(2048, route.maxTokens)
            assertEquals("low", route.reasoningEffort)
        }
    
        @Test
        fun `只给档位不换模型也是合法路由`() {
            // 强度与「换不换模型」正交：想省钱只需要调档位，不该被逼着编一个模型名。
            val route = ChildLlmRoute.parse(null, null, "low")
            assertNotNull(route)
            assertNull(route!!.model)
            assertEquals("low", route.reasoningEffort)
        }
    
        @Test
        fun `空白档位归一成 null 而不是空串`() {
            // 空串一旦透到请求配置里，「没指定」与「指定了空」就分不清了。
            assertNull(ChildLlmRoute.parse("m", null, "   ")!!.reasoningEffort)
            assertNull(ChildLlmRoute.parse("m", null, null)!!.reasoningEffort)
        }
    
        @Test
        fun `非法 token 上限仍然整体拒绝`() {
            assertNull(ChildLlmRoute.parse("m", 0, "high"))
            assertNull(ChildLlmRoute.parse("m", -1, "high"))
        }
    
        // ── 换模型判定 ──────────────────────────────────────────────────────────
    
        @Test
        fun `点名了不同模型才算换模型`() {
            assertTrue(ChildLlmRoute.parse("m2", null, null)!!.switchesModelFrom("m1"))
            assertFalse(ChildLlmRoute.parse("m1", null, null)!!.switchesModelFrom("m1"))
            assertFalse("没点名 = 不换", ChildLlmRoute.parse(null, null, null)!!.switchesModelFrom("m1"))
        }
    
        // ── 档位优先级 ──────────────────────────────────────────────────────────
    
        @Test
        fun `显式点名档位最优先`() {
            assertEquals(
                "low",
                resolveChildReasoningEffort(
                    explicit = "low",
                    targetModelEffort = "xhigh",
                    parentEffort = "high",
                    globalEffort = "medium",
                ),
            )
        }
    
        @Test
        fun `换模型时用新模型档案的档位`() {
            // 档位是挂在模型上的旋钮：换了模型却把旧强度硬塞过去，要么被上游拒，要么静默降级。
            assertEquals(
                "medium",
                resolveChildReasoningEffort(
                    explicit = null,
                    targetModelEffort = "medium",
                    parentEffort = "xhigh",
                    globalEffort = "low",
                ),
            )
        }
    
        @Test
        fun `没换模型时用父窗口档位`() {
            assertEquals(
                "xhigh",
                resolveChildReasoningEffort(
                    explicit = null,
                    targetModelEffort = null,
                    parentEffort = "xhigh",
                    globalEffort = "low",
                ),
            )
        }
    
        @Test
        fun `父窗口没有档位时回落全局`() {
            assertEquals(
                "low",
                resolveChildReasoningEffort(
                    explicit = null,
                    targetModelEffort = null,
                    parentEffort = null,
                    globalEffort = "low",
                ),
            )
        }
    
        @Test
        fun `脏档位被归一化而不是原样下发`() {
            // 旧配置里可能有 max / minimal：原样发出去部分网关直接 400。
            assertEquals(
                "xhigh",
                resolveChildReasoningEffort("max", null, null, null),
            )
            assertEquals(
                "low",
                resolveChildReasoningEffort("minimal", null, null, null),
            )
            assertEquals(
                "high",
                resolveChildReasoningEffort("胡说八道", null, null, null),
            )
        }
    
        @Test
        fun `四档全空时落到默认档而不是空串`() {
            // 空串会被 :llm 当成「没指定」去用客户端配置——但那正是我们要的默认行为，
            // 所以这里必须返回一个**合法档位**，让调用方永远不需要判空。
            val out = resolveChildReasoningEffort(null, null, null, null)
            assertTrue("必须是合法档位，收到：$out", out in listOf("low", "medium", "high", "xhigh"))
        }
    }
    