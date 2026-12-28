package com.mcp.core.tool
    
    import com.mcp.core.prompt.renderToolsSdkJs
    import com.mcp.toolbox.ParamSpec
    import com.mcp.toolbox.ParamType
    import com.mcp.toolbox.ToolDef
    import com.mcp.toolbox.Toolbox
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 主 / 子 Agent 共用的**工具集稳定化**契约（前缀缓存的前提，见 docs/prefix-cache.md②）。
     *
     * 这些断言守的都是「没有功能症状的失效」：工具顺序或描述字节一变，缓存静默落空，
     * 会话照常能聊，账单照常全价。所以只能靠契约测试钉住。
     */
    class StableToolsetTest {
    
        private fun def(name: String, desc: String = "描述 $name") = ToolDef(
            name,
            desc,
            mapOf("path" to ParamSpec("path", ParamType.STRING, "路径")),
        ) { _ -> "{}" }
    
        @Test
        fun `按名字排序，不受注册顺序影响`() {
            // 注册顺序来自 base 注册表的历史积累；技能重扫 / MCP 上下线都会改它。
            val box1 = Toolbox().apply { register(def("write_file")); register(def("read_file")); register(def("run_code")) }
            val box2 = Toolbox().apply { register(def("run_code")); register(def("write_file")); register(def("read_file")) }
            val a = stableModelTools(box1, ptc = false)
            val b = stableModelTools(box2, ptc = false)
            assertEquals(listOf("read_file", "run_code", "write_file"), a.map { it.name })
            assertEquals("两个注册序不同的桶必须给出同一份工具序", a.map { it.name }, b.map { it.name })
            assertEquals("缓存相关的指纹也必须一致", toolFingerprint(a), toolFingerprint(b))
        }
    
        @Test
        fun `PTC 折叠后仍保持排序`() {
            val box = Toolbox().apply {
                register(def("write_file"))
                register(def("run_code"))
                register(def("agent_complete"))
                register(def("read_file"))
            }
            // 主会话：只暴露 run_code
            assertEquals(listOf("run_code"), stableModelTools(box, ptc = true).map { it.name })
            // 子 Agent：run_code + 流程控制工具，且仍按名字序
            assertEquals(
                listOf("agent_complete", "run_code"),
                stableModelTools(box, ptc = true, includeAgentControls = true).map { it.name },
            )
        }
    
        @Test
        fun `描述里的日期与时刻被遮掉`() {
            // 前缀连同时间一起遮成全角括号占位：正文里不残留「生成于」，只剩一个占位符。
            assertEquals("＜mtime＞", stableToolText("生成于 2026-11-20"))
            assertEquals("数据＜mtime＞", stableToolText("数据截至 2026/11/20"))
            assertEquals("＜mtime＞", stableToolText("updated at 2026-11-20"))
            assertEquals("快照 <time>", stableToolText("快照 10:32:11"))
            // 普通数字不该被误伤（时间格式之外的正文原样保留）
            assertEquals("每 30 秒一次", stableToolText("每 30 秒一次"))
        }
    
        @Test
        fun `描述里的动态时间不影响指纹`() {
            val a = def("sync", "最后同步 2026-11-20 10:32")
            val b = def("sync", "最后同步 2026-12-01 08:05")
            assertEquals("只有时间不同时指纹必须一致", toolFingerprint(listOf(a)), toolFingerprint(listOf(b)))
            // 反向保险：正文真的变了，指纹必须变
            val c = def("sync", "最后同步已完成")
            assertFalse(toolFingerprint(listOf(a)) == toolFingerprint(listOf(c)))
        }
    
        @Test
        fun `空工具集指纹稳定`() {
            assertTrue(toolFingerprint(emptyList()).isNotEmpty())
            assertEquals(toolFingerprint(emptyList()), toolFingerprint(emptyList()))
        }

        /**
         * 渲染出来的描述也必须是遮过的。
         *
         * 只稳指纹不稳请求是这套机制最坑的失败形态：日志里 `fingerprint=` 一直一样，
         * 看起来「工具集没变」，可发出去的字节每轮都带着新日期，缓存从工具清单处断开。
         * 所以断言要落在**真正下发的对象**上，而不是指纹函数上。
         */
        @Test
        fun `渲染出的描述已遮掉时间`() {
            val a = def("sync", "最后同步 2026-11-20 10:32")
            val b = def("sync", "最后同步 2026-12-01 08:05")
            val ra = stableToolDescriptions(listOf(a)).single()
            val rb = stableToolDescriptions(listOf(b)).single()
            assertEquals("两次渲染必须逐字节相同", ra.description, rb.description)
            assertFalse("正文里不该残留日期", ra.description.contains("2026"))
            assertEquals("名字是契约，不能被动", "sync", ra.name)
        }

    @Test
    fun `参数描述与嵌套属性也遮掉日期时刻且结构不变`() {
            val a = ToolDef(
                "sync",
                "同步",
                mapOf(
                    "target" to ParamSpec(
                        "target",
                        ParamType.STRING,
                        "目标 2026-11-20",
                        properties = mapOf(
                            "inner" to ParamSpec("inner", ParamType.STRING, "快照 10:32:11"),
                        ),
                    ),
                ),
            ) { _ -> "{}" }
            val b = ToolDef(
                "sync",
                "同步",
                mapOf(
                    "target" to ParamSpec(
                        "target",
                        ParamType.STRING,
                        "目标 2026-12-01",
                        properties = mapOf(
                            "inner" to ParamSpec("inner", ParamType.STRING, "快照 08:05:00"),
                        ),
                    ),
                ),
            ) { _ -> "{}" }
            val ra = stableToolDescriptions(listOf(a)).single()
            val rb = stableToolDescriptions(listOf(b)).single()
            assertEquals("两次渲染必须逐字节相同", ra.parameters, rb.parameters)
            assertFalse("参数描述里不该残留日期", ra.parameters["target"]!!.description.contains("2026"))
            assertTrue("参数描述应使用占位符", ra.parameters["target"]!!.description.contains("<date>"))
            assertFalse(
                "嵌套参数描述里不该残留时刻",
                ra.parameters["target"]!!.properties["inner"]!!.description.contains("10:32"),
            )
            assertTrue(
                "嵌套参数描述应使用占位符",
                ra.parameters["target"]!!.properties["inner"]!!.description.contains("<time>"),
            )
            assertEquals("结构字段不能被动", "target", ra.parameters["target"]!!.name)
        assertEquals("结构字段不能被动", ParamType.STRING, ra.parameters["target"]!!.type)
    }

    @Test
    fun `参数与嵌套属性顺序不同也稳定成同一份 schema`() {
        fun tool(reverse: Boolean): ToolDef {
            val top = if (reverse) {
                linkedMapOf(
                    "target" to ParamSpec(
                        "target", ParamType.OBJECT, "目标",
                        properties = linkedMapOf(
                            "z" to ParamSpec("z", ParamType.STRING, "z"),
                            "a" to ParamSpec("a", ParamType.STRING, "a"),
                        ),
                    ),
                    "alpha" to ParamSpec("alpha", ParamType.STRING, "alpha"),
                )
            } else {
                linkedMapOf(
                    "alpha" to ParamSpec("alpha", ParamType.STRING, "alpha"),
                    "target" to ParamSpec(
                        "target", ParamType.OBJECT, "目标",
                        properties = linkedMapOf(
                            "a" to ParamSpec("a", ParamType.STRING, "a"),
                            "z" to ParamSpec("z", ParamType.STRING, "z"),
                        ),
                    ),
                )
            }
            return ToolDef("sync", "同步", top) { _ -> "{}" }
        }
        val a = stableToolDescriptions(listOf(tool(false))).single()
        val b = stableToolDescriptions(listOf(tool(true))).single()
        assertEquals(listOf("alpha", "target"), a.parameters.keys.toList())
        assertEquals(listOf("alpha", "target"), b.parameters.keys.toList())
        assertEquals(listOf("a", "z"), b.parameters["target"]!!.properties.keys.toList())
        assertEquals("参数按名稳定后 schema 必须逐字节相同", a.inputSchema.toString(), b.inputSchema.toString())
    }

    @Test
    fun `PTC SDK 的参数顺序也稳定`() {
        fun tool(reverse: Boolean): ToolDef {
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
            return ToolDef("read_file", "读取", params) { _ -> "{}" }
        }
        val a = renderToolsSdkJs(listOf(tool(false)))
        val b = renderToolsSdkJs(listOf(tool(true)))
        assertEquals("SDK 段参数顺序必须稳定", a, b)
        assertTrue("参数应按名排序", a.contains("read_file({ a: string, z: string })"))
    }
}
    
