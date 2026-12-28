package com.mcp.toolbox
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNotEquals
    import org.junit.Test
    
    /**
     * **工具清单的字节稳定性**契约（前缀缓存的前提）。
     *
     * 背景：DeepSeek / OpenAI 的前缀缓存按「内容前缀」逐字节匹配。`tools` 数组与纯文本工具清单
     * 都排在消息之前，它们的顺序或渲染字节一变，后面几万 token 的 system 与历史就全部落空，
     * 而**没有任何功能症状** —— 只能靠契约测试兜住。见 docs/prefix-cache.md②。
     *
     * 这里守的是 ToolCompiler 这一层：调用方传什么顺序都不该影响产物。
     * 「会话工具桶按名字取稳定集 + 描述去时间戳」那一层由 core 的 StableToolsetTest 守。
     */
    class ToolOrderStabilityTest {
    
        private fun editDef(name: String): ToolDef = ToolDef(
            name,
            "编辑 $name",
            mapOf("path" to ParamSpec("path", ParamType.STRING, "路径")),
        ) { _ -> "{}" }
    
        @Test
        fun `toOpenAi 的输出与入参顺序无关`() {
            val a = editDef("read_file")
            val b = editDef("run_code")
            val c = editDef("write_file")
            assertEquals(
                "同一集合、不同入参顺序必须产出同一份 tools JSON",
                ToolCompiler.toOpenAiTools(listOf(a, b, c)),
                ToolCompiler.toOpenAiTools(listOf(c, b, a)),
            )
        }
    
        @Test
        fun `纯文本工具清单与入参顺序无关`() {
            val a = editDef("read_file")
            val b = editDef("run_code")
            assertEquals(
                "清单顺序一变，system 前缀就断在清单处",
                ToolCompiler.toProtocolTools(listOf(a, b)),
                ToolCompiler.toProtocolTools(listOf(b, a)),
            )
        }

        @Test
        fun `参数顺序不同也产出相同的 tools JSON 与协议清单`() {
            fun def(reverse: Boolean): ToolDef {
                val params = if (reverse) {
                    linkedMapOf(
                        "z" to ParamSpec("z", ParamType.STRING, "z"),
                        "a" to ParamSpec("a", ParamType.STRING, "a"),
                    )
                } else {
                    linkedMapOf(
                        "a" to ParamSpec("a", ParamType.STRING, "a"),
                        "z" to ParamSpec("z", ParamType.STRING, "z"),
                    )
                }
                return ToolDef("demo", "描述", params) { _ -> "{}" }
            }
            val a = def(false)
            val b = def(true)
            assertEquals(
                "参数 map 插入序变化不能改变 OpenAI tools JSON",
                ToolCompiler.toOpenAiTools(listOf(a)),
                ToolCompiler.toOpenAiTools(listOf(b)),
            )
            assertEquals(
                "参数 map 插入序变化不能改变文本协议工具清单",
                ToolCompiler.toProtocolTools(listOf(a)),
                ToolCompiler.toProtocolTools(listOf(b)),
            )
            assertEquals("inputSchema 本身也必须稳定", a.inputSchema.toString(), b.inputSchema.toString())
        }
    
        @Test
        fun `工具集合变化仍然改变产物`() {
            // 反向保险：排序不能把「真的变了」也吃掉——少一个工具必须产出不同字节，
            // 否则说明排序实现里混进了去重 / 忽略差异之类的副作用。
            val a = editDef("read_file")
            val b = editDef("run_code")
            assertNotEquals(
                "工具集变化必须反映到产物上",
                ToolCompiler.toOpenAiTools(listOf(a, b)),
                ToolCompiler.toOpenAiTools(listOf(a)),
            )
            assertNotEquals(
                "工具集变化必须反映到产物上",
                ToolCompiler.toProtocolTools(listOf(a, b)),
                ToolCompiler.toProtocolTools(listOf(a)),
            )
        }
    }
