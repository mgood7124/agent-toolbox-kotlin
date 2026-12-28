package com.mcp.composition.plugin
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNotNull
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import kotlinx.serialization.json.JsonPrimitive
    import kotlinx.serialization.json.buildJsonArray
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.put
    
    /**
     * 插件系统的端到端契约测试（不依赖 Android 运行时）。
     *
     * 覆盖三件「小修就能用」必须成立的事：
     *  1. 一个真实形态的 dsh 插件包能被解析成模块清单 + 可移植性分类；
     *  2. 缺失的能力声明会被识别出来（模型据此补 plugins/<模块id>.json）；
     *  3. 参数 schema、脚本调用、工具名净化这些「翻译层」逐项正确。
     */
    class PluginSystemTest {
    
        private val packageJson = """
            {
              "name": "@acme/dsh-auto-review",
              "version": "1.2.0",
              "license": "MIT",
              "description": "审阅 diff",
              "dsh": { "bundle": { "patch": "./cordis.patch.yml" } }
            }
        """.trimIndent()
    
        private val patch = """
            - insert:
                - id: auto-review
                  name: '@acme/dsh-experimental-auto-review'
                - id: ui-panel
                  name: '@acme/dsh-client-ui-auto-review'
                - id: cua-win
                  name: '@acme/dsh-cua-windows'
                  disabled: !!js process.platform !== 'win32'
        """.trimIndent()
    
        private val capability = """
            {
              "target": { "id": "auto-review" },
              "tools": [
                {
                  "name": "review_diff",
                  "description": "审阅 diff",
                  "parameters": {
                    "diff": { "type": "string", "required": true, "description": "统一 diff" },
                    "level": { "type": "string", "enum": ["low", "high"] }
                  },
                  "impl": { "kind": "script", "interpreter": "bash", "entry": "scripts/review.sh" }
                }
              ]
            }
        """.trimIndent()
    
        @Test
        fun `完整插件包解析出模块清单与可移植性`() {
            val manifest = DshBundle.fromJsonText(packageJson)!!
            val bundle = DshBundle.merge(
                manifest,
                patch,
                mapOf("auto-review.json" to capability),
                listOf("review"),
                emptyList(),
            )
            assertEquals("@acme/dsh-auto-review", bundle.id)
            assertEquals(3, bundle.patch.entries.size)
            assertEquals(1, bundle.capabilities.size)
            assertEquals(listOf("review"), bundle.skillDirs)
    
            val views = bundle.entryViews().associateBy { it.id }
            assertEquals(PluginEntryClassify.Portability.TOOL, views["auto-review"]!!.portability)
            assertEquals(1, views["auto-review"]!!.capabilityCount)
            assertEquals(PluginEntryClassify.Portability.CLIENT_UI, views["ui-panel"]!!.portability)
            // Windows 专属模块在 Android 上必须被判定为禁用（!!js 平台判定）
            assertTrue(views["cua-win"]!!.disabled)
        }
    
        @Test
        fun `缺能力声明时给出可操作提示`() {
            val manifest = DshBundle.fromJsonText(packageJson)!!
            val bundle = DshBundle.merge(manifest, patch, emptyMap(), emptyList(), emptyList())
            assertEquals(0, bundle.capabilities.size)
            assertTrue(bundle.issues.any { it.contains("能力声明") })
        }
    
        @Test
        fun `能力声明缺 license 时提示许可证风险`() {
            val noLicense = """{"name":"@acme/x"}"""
            val manifest = DshBundle.fromJsonText(noLicense)!!
            val bundle = DshBundle.merge(manifest, null, emptyMap(), emptyList(), emptyList())
            assertTrue(bundle.issues.any { it.contains("license") })
        }
    
        @Test
        fun `脚本调用把参数安全地作为位置参数传入`() {
            val invocation = PluginExecutor.buildScriptInvocation(
                "bash", "/p/scripts/hi.sh", listOf("a'b", "c d"), cwd = "/p",
            )
            // cd 到插件根：脚本里的相对路径指向插件自己，而不是 PRoot 的 /
            assertTrue(invocation.startsWith("cd '/p' && "))
            assertTrue("必须按路径执行", invocation.contains("bash '/p/scripts/hi.sh' "))
            // 单引号参数必须被正确转义，否则会被 shell 解释成命令拼接
            assertTrue(invocation.contains("'a'\\''b'"))
            assertTrue(invocation.contains("'c d'"))
        }
    
        @Test
        fun `工具名净化保持合法标识符且不覆盖`() {
            assertEquals("review_diff", PluginRegistry.sanitizeToolName("review_diff"))
            assertEquals("auto_review", PluginRegistry.sanitizeToolName("auto.review"))
            assertTrue(PluginRegistry.sanitizeToolName("9lives").startsWith("p_"))
        }
    
        @Test
        fun `mcp 清单两种写法都能解析`() {
            val wrapped = PluginMcpConfig.parse("""{"servers":[{"id":"a","url":"https://x/mcp"}]}""")
            val plain = PluginMcpConfig.parse("""[{"id":"b","url":"https://y/mcp","token":"t"}]""")
            assertEquals(1, wrapped.size)
            assertEquals("a", wrapped[0].id)
            assertEquals("t", plain[0].token)
        }
    
        @Test
        fun `能力声明里的参数完整翻译成 ParamSpec`() {
            val cap = PluginCapability.fromJsonText(capability)!!
            assertEquals(1, cap.tools.size)
            val params = PluginParams.convert(cap.tools[0].rawParameters)
            assertEquals(2, params.size)
            assertEquals("diff", params[0].name)
            assertTrue(params[0].required)
            // dsh 的 required 缺省是「可选」，我们的是「必填」——这里必须已被转换
            assertEquals(false, params[1].required)
            assertEquals(listOf("low", "high"), params[1].enumValues)
            assertNotNull(cap.tools[0].impl)
        }

        @Test
        fun `数组与对象参数按 JSON 文本传给脚本`() {
            // 回归：早期实现对复合值调 jsonPrimitive 会抛异常，被 runCatching 吞成空串，
            // 于是 `files: string[]` 这类参数永远以 "" 交给脚本。
            val array = buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("a")); add(kotlinx.serialization.json.JsonPrimitive("b")) }
            assertEquals("[\"a\",\"b\"]", PluginExecutor.argText(array))
            val obj = buildJsonObject { put("k", kotlinx.serialization.json.JsonPrimitive("v")) }
            assertEquals("{\"k\":\"v\"}", PluginExecutor.argText(obj))
            assertEquals("plain", PluginExecutor.argText(JsonPrimitive("plain")))
            assertEquals("", PluginExecutor.argText(null))
        }
    }
    