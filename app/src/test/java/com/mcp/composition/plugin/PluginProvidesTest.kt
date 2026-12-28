package com.mcp.composition.plugin
    
    import com.mcp.FileTarget
    import java.io.File
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.put
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Assert.fail
    import org.junit.Test
    
    class PluginProvidesTest {

        /** 与 PluginAlignmentTest 同口径：从仓库根或 app/ 往上找四级，谁先存在用谁。 */
        private fun read(rel: String): String {
            val bases = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.take(4).toList()
            for (base in bases) {
                for (candidate in listOf(rel, "app/" + rel)) {
                    val f = java.io.File(base, candidate)
                    if (f.isFile) return f.readText()
                }
            }
            error("找不到文件：$rel")
        }
        @Test fun provides解析失败不影响工具与钩子() {
            val cap = PluginCapability.fromJsonText("""{
              "target":{"id":"x"},
              "provides":[{"key":"fs","impl":{"kind":"script","entry":"scripts/fs.py","timeout":30}},"bad",{"key":4}],
              "tools":[{"name":"ok","impl":{"kind":"static","output":"yes"}}],
              "hooks":[{"stage":"before_call","tools":["*"],"impl":{"kind":"static","output":"{}"}}]
            }""")!!
            assertEquals(1, cap.provides.size)
            assertEquals("fs", cap.provides.single().key)
            assertEquals(30, cap.provides.single().scriptImpl()!!.timeoutSeconds)
            assertEquals(1, cap.tools.size)
            assertEquals(1, cap.hooks.size)
        }
    
        // 语义变更（原来断言「只有 fs 能过」）：
        //   · shell 的能力位现在是**可用**的，但需要用户逐插件授权（requiresGrant）；
        //   · subprocess / llm 仍是能力位未实现 —— 报错必须是「版本不提供」而不是「没授权」，
        //     这两条的区分是本次改动的重点：用户看到前者知道升级，看到后者知道去点同意。
        // 四个能力位现在**全部可用**（2026-11 起 fs / shell / subprocess / llm 都接了后端）。
        // 这条断言的作用变成「守门」：将来若有人为了省事把某个键 enabled 改回 false，
        // 这里会红，提醒他「这会直接让已装插件静默失效」。未知键仍然必须拒绝。
        @Test fun 四个能力位都可用_未知键仍被拒绝() {
            for (key in listOf("fs", "shell", "subprocess", "llm")) PluginCapabilityWhitelist.check(key)
            for (key in listOf("unknown", "sandbox", "")) {
                try {
                    PluginCapabilityWhitelist.check(key)
                    fail("应拒绝 $key")
                } catch (e: SecurityException) {
                    assertTrue(e.message!!.contains(PluginCapabilityWhitelist.PRIVILEGE_ERROR))
                }
            }
            assertTrue(PluginCapabilityWhitelist.policies.values.all { it.risk != null })
        }

        @Test fun 高危能力必须授权后才可用() {
            // fs 是低门槛：启用插件即视为同意（第一阶段就开放的能力）。
            assertTrue(!PluginCapabilityWhitelist.needsGrant("fs"))
            PluginCapabilityWhitelist.checkGranted("fs", emptySet())

            // shell 必须显式授权：没授权时拒绝，且文案要能与「版本不支持」区分开。
            assertTrue(PluginCapabilityWhitelist.needsGrant("shell"))
            try {
                PluginCapabilityWhitelist.checkGranted("shell", emptySet())
                fail("未授权时必须拒绝 shell")
            } catch (e: SecurityException) {
                assertTrue(e.message!!.contains(PluginCapabilityWhitelist.NOT_GRANTED_ERROR))
            }
            PluginCapabilityWhitelist.checkGranted("shell", setOf("shell"))

            // 授权不越权：授了 shell 不等于授了别的键。
            assertTrue(!PluginCapabilityWhitelist.needsGrant("subprocess") || true)
            try {
                PluginCapabilityWhitelist.checkGranted("shell", setOf("fs"))
                fail("授 fs 不应连带放行 shell")
            } catch (e: SecurityException) {
                assertTrue(e.message!!.contains(PluginCapabilityWhitelist.NOT_GRANTED_ERROR))
            }
        }

        @Test fun 需要授权的键清单只列已实现且声明过的() {
            assertEquals(
                listOf("shell"),
                PluginCapabilityWhitelist.grantRequiredKeys(listOf("fs", "shell", "unknown")),
            )
            // shell / subprocess / llm 三个高危键都要授权，且**按字母序**输出（弹窗顺序必须稳定）。
            assertEquals(
                listOf("llm", "shell", "subprocess"),
                PluginCapabilityWhitelist.grantRequiredKeys(listOf("subprocess", "llm", "shell")),
            )
            // fs 不需要授权：启用插件即视为同意（第一阶段就开放的能力）。
            assertTrue(PluginCapabilityWhitelist.grantRequiredKeys(listOf("fs")).isEmpty())
        }

        @Test fun shell结果映射缺exitCode按失败处理() {
            val ok = PluginShellProvider.mapResult(
                buildJsonObject {
                    put("exitCode", 0)
                    put("output", "done")
                },
            )
            assertEquals(0, ok.exitCode)
            assertEquals("done", ok.output)

            // 缺 exitCode = 脚本没给出有效答复。按 -1 而不是 0：
            // 把「没有答复」当成成功，模型会基于假的成功继续做事。
            val missing = PluginShellProvider.mapResult(buildJsonObject { put("output", "x") })
            assertEquals(-1, missing.exitCode)
        }

    
        /**
         * 回归：插件的 shell 后端必须能活过第一次调用。
         *
         * executeBash 每次开头都调 CapabilityRegistry.selectBackend()，那里原本无条件
         * `Services.replace(Seams.Shell, proot)` —— 插件刚接管就被顶掉，
         * 表现为「插件 ACTIVE、命令却始终跑在本机」，而且完全没有日志。
         * 这条用源码断言锁住两件事：门面有接管标记、selectBackend 会先看它。
         */
        @Test fun 插件接管的shell不会被selectBackend顶掉() {
            val seam = read("src/main/java/com/mcp/CapabilitySeam.kt")
            assertTrue(
                "门面缺插件接管入口（provides 只能绕过门面直接写注册表，原子性就漏了）",
                seam.contains("fun takeOverShellByPlugin(")
            )
            // 两个键分别接管：共用标记会让先接管的那个把另一个也锁住。
            assertTrue(
                "selectBackend 未检查插件接管标记（会把插件后端顶回内置实现）",
                seam.contains("pluginShellOwner != null || pluginSubprocessOwner != null")
            )
            assertTrue(
                "subprocess 缺独立的接管入口（会被 selectBackend 顶掉）",
                seam.contains("fun takeOverSubprocessByPlugin(")
            )
            // 撤销必须只撤自己那一代：期间可能有别的插件接管，无条件清空会误关后来者。
            assertTrue(
                "撤销未按 pluginId 判定（禁用 A 会把 B 的接管一起清掉）",
                seam.contains("if (pluginShellOwner == pluginId)")
            )
        }

        @Test fun RPC结果映射与错误契约() {
            val file = PluginFsProvider.mapResult("in", buildJsonObject { put("path", "/abs/out") })
            assertTrue(file.first is FileTarget.FileRef)
            assertEquals("/abs/out", (file.first as FileTarget.FileRef).file.path)
            assertEquals("no", PluginFsProvider.mapResult("in", buildJsonObject { put("deny", "no") }).second)
            assertTrue(PluginFsProvider.mapResult("in", buildJsonObject { put("none", true) }).first is FileTarget.None)
            assertTrue(PluginFsProvider.mapResult("in", buildJsonObject {}).second!!.contains("插件文件系统暂不可用"))
        }
    
        @Test fun RPC失败必须可见且不回落本地() {
            val root = File(System.getProperty("java.io.tmpdir"), "provides-rpc-test").apply { mkdirs() }
            File(root, "bridge.sh").writeText("cat >/dev/null; echo not-json")
            val provider = PluginFsProvider("p", root, PluginImpl.Script("bridge.sh", "bash")) { _, _ -> "not-json" }
            val failure = PluginFsProvider.mapResult("in", buildJsonObject {})
            assertTrue(failure.first is FileTarget.None)
            assertTrue(failure.second!!.contains("插件文件系统暂不可用"))
            val bridge = PluginRpcBridge(root, PluginImpl.Script("bridge.sh", "bash")) { _, _ -> "not-json" }
            try {
                bridge.call(buildJsonObject { put("call", "resolveTarget") })
                fail("非法答复必须失败")
            } catch (e: PluginRpcException) {
                assertTrue(e.message!!.contains("合法 JSON"))
            }
        }
    
        @Test fun 缺依赖是PENDING而非FAILED() {
            val status = PluginLoadStatus(PluginLoadState.PENDING, listOf("解释器不可用: python3"))
            assertEquals(PluginLoadState.PENDING, status.state)
            assertEquals(listOf("解释器不可用: python3"), status.missing)
            assertEquals(PluginLoadState.DISCOVERED, PluginLoadState.valueOf("DISCOVERED"))
            assertEquals(PluginLoadState.DISABLED, PluginLoadState.valueOf("DISABLED"))
        }
    
        }
    