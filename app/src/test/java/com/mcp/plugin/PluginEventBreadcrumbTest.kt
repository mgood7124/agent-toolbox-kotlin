package com.mcp.plugin
    
    import com.mcp.agent.AgentEvent
    import com.mcp.agent.AgentLifecycle
    import com.mcp.agent.AgentStopReason
    import com.mcp.composition.plugin.PluginEventBreadcrumb
    import com.mcp.ptc.PtcAudit
    import com.mcp.toolbox.ToolDef
    import com.mcp.toolbox.Toolbox
    import kotlinx.coroutines.runBlocking
    import kotlinx.serialization.json.Json
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.boolean
    import kotlinx.serialization.json.jsonObject
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.long
    import org.junit.After
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertNotEquals
    import org.junit.Assert.assertTrue
    import org.junit.Rule
    import org.junit.Test
    import org.junit.rules.TemporaryFolder
    import java.io.File
    
    /**
     * 插件事件面包屑（`<插件根>/.cache/events.jsonl`）的契约。
     *
     * 这块东西的用途是「插件脚本问宿主：刚才谁起停了、哪个工具跑了、成不成」——
     * 所以真正要钉住的不是「写了文件」，而是文件里的**语义**：
     *
     *  - 位置：固定 `<插件根>/.cache/events.jsonl`，与技能快照同目录（`directoryHash` 已跳过）；
     *  - 每个 kind 的字段齐全：脚本只按 `kind` 分派，少一个字段就得自己兜；
     *  - `ok` 的口径：工具结果是不是错误**信封**，而不是正文里出现过 error 字样
     *    （read_file 读到一个含 error 的源码文件时不能记成失败）；
     *  - 摘要不落正文：入参只记**键名**，值里可能有口令 —— 这条比示例格式更重要；
     *  - 体积闸：超 512 KB 轮换成 `.1`，新文件从空开始，且**旧档只有一份**；
     *  - 幂等：重复 `start` 不会挂两份订阅（否则每条事件写两遍）；
     *  - 失败只记日志：插件根建不出 .cache 时 start/写事件都不抛。
     *
     * 这里优先做**真测**（TemporaryFolder + 真的 Toolbox + 真的 AgentLifecycle 总线），
     * 只有「不可写目录」一条做了平台妥协（见该用例注释）。
     */
    class PluginEventBreadcrumbTest {
    
        @get:Rule
        val tmp = TemporaryFolder()
    
        /** 每个用例前后都把单例摘干净：它是进程级 object，脏状态会串到别的用例。 */
        @After
        fun tearDown() {
            PluginEventBreadcrumb.stop()
            PtcAudit.bind(null)
        }
    
        private fun root(): File = tmp.newFolder("plugins", "p" + System.nanoTime())
    
        private fun eventsFile(root: File): File = File(File(root, ".cache"), "events.jsonl")
    
        private fun lines(root: File): List<JsonObject> {
            val f = eventsFile(root)
            if (!f.isFile) return emptyList()
            return f.readLines().filter { it.isNotBlank() }.map { l ->
                Json.parseToJsonElement(l).jsonObject
            }
        }
    
        private fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content
    
        private fun startEvent(taskId: Int, parent: String, label: String, sub: String): AgentEvent.Start =
            AgentEvent.Start(
                taskId = taskId,
                parentSessionId = parent,
                label = label,
                agentName = "spawn",
                agentDisplayName = "执行队友",
                depth = 0,
                subSessionId = sub,
            )
    
        // ── 落盘位置与字段 ────────────────────────────────────────────────────────
    
        @Test
        fun `事件落在插件根的 cache 目录下，一行一条合法 JSON`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            PluginEventBreadcrumb.emit(
                kind = "tool_start",
                session = "sess-1",
                tool = "read_file",
                ok = true,
                summary = "参数键: path",
                at = 1_700_000_000_000L,
            )
            val all = lines(root)
            assertEquals("应当只追加一行", 1, all.size)
            val row = all[0]
            assertEquals("格式版本", 1L, row["v"]!!.jsonPrimitive.long)
            assertEquals("时间戳", 1_700_000_000_000L, row["ts"]!!.jsonPrimitive.long)
            assertEquals("tool_start", row.str("kind"))
            assertEquals("sess-1", row.str("session"))
            assertEquals("read_file", row.str("tool"))
            assertTrue(row["ok"]!!.jsonPrimitive.boolean)
            assertEquals("参数键: path", row.str("summary"))
            // 与技能快照共用同一个隐藏目录：PluginManager.directoryHash 已显式跳过它。
            assertEquals(".cache", PluginEventBreadcrumb.CACHE_DIR)
            assertTrue(eventsFile(root).isFile)
        }
    
        @Test
        fun `摘要超长被截断，且换行压成一行`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            PluginEventBreadcrumb.emit(
                kind = "tool_end",
                session = "s",
                tool = "run_bash",
                ok = false,
                summary = "第一行" + 10.toChar() + "第二行" + "x".repeat(1000),
            )
            val row = lines(root).single()
            val summary = row.str("summary")
            assertEquals(PluginEventBreadcrumb.SUMMARY_MAX_CHARS, summary.length)
            assertFalse("摘要里不能留换行（否则一条事件被拆成两行）", summary.contains(10.toChar()))
        }
    
        @Test
        fun `目录不存在的插件不写文件（不许凭空造插件目录）`() {
            val missing = File(tmp.root, "plugins/ghost")
            PluginEventBreadcrumb.start({ listOf(missing) }, Toolbox())
            PluginEventBreadcrumb.emit("tool_start", "s", "t", true, "x")
            assertFalse("不能凭空创建插件目录", missing.exists())
        }
    
        // ── 工具前后：真的走 Toolbox 的钩子 ───────────────────────────────────────
    
        @Test
        fun `工具开始与结束各记一行，ok 由结果信封判定`() = runBlocking {
            val root = root()
            val box = Toolbox()
            box.register(
                ToolDef("echo_tool", "回声", handler = { args ->
                    if (args["fail"]?.jsonPrimitive?.content == "1") {
                        com.mcp.toolbox.errorResult("炸了")
                    } else {
                        "ok 正文"
                    }
                })
            )
            PluginEventBreadcrumb.start({ listOf(root) }, box)
    
            box.dispatch("echo_tool", Json.parseToJsonElement("{\"path\":\"/tmp/a\"}").jsonObject)
            box.dispatch("echo_tool", Json.parseToJsonElement("{\"fail\":\"1\"}").jsonObject)
    
            val all = lines(root)
            assertEquals("两次调用应各记开始 + 结束", 4, all.size)
            assertEquals(
                listOf("tool_start", "tool_end", "tool_start", "tool_end"),
                all.map { it.str("kind") },
            )
            assertEquals("两次都指向同一个工具", listOf("echo_tool"), all.map { it.str("tool") }.distinct())
            assertTrue("成功的那次 ok=true", all[1]["ok"]!!.jsonPrimitive.boolean)
            assertFalse("结果是 error 信封时 ok=false", all[3]["ok"]!!.jsonPrimitive.boolean)
            // 入参只记键名，不落值：值里可能是口令 / 一整段正文。
            val startSummary = all[0].str("summary")
            assertTrue("开始事件该记参数键名，实际=" + startSummary, startSummary.contains("path"))
            assertFalse("开始事件不能把参数值写进去，实际=" + startSummary, startSummary.contains("/tmp/a"))
            assertTrue("结束事件该记结果长度", all[1].str("summary").contains("结果"))
        }
    
        @Test
        fun `工具成功但正文里含 error 字样时仍记 ok=true`() = runBlocking {
            // read_file 读到一个含 error 的源码、grep 命中一行 error 日志都会走到这条分支：
            // 按「正文含 error」判定会把成功记成失败，插件的预检于是得出反向结论。
            val root = root()
            val box = Toolbox()
            box.register(ToolDef("grep_like", "grep", handler = { "some error line" + 10.toChar() + "more" }))
            PluginEventBreadcrumb.start({ listOf(root) }, box)
            box.dispatch("grep_like", JsonObject(emptyMap()))
            val end = lines(root).last()
            assertEquals("tool_end", end.str("kind"))
            assertTrue("成功结果不能被判成失败，实际 summary=" + end.str("summary"), end["ok"]!!.jsonPrimitive.boolean)
        }
    
        @Test
        fun `工具抛错时仍会留下一条结束事件（ok=false）`() = runBlocking {
            val root = root()
            val box = Toolbox()
            box.register(ToolDef("boom", "炸", handler = { throw IllegalStateException("故意炸") }))
            PluginEventBreadcrumb.start({ listOf(root) }, box)
            // dispatch 内部把异常包成 {"error": ...}，于是结束事件必然产生——插件据此知道「它炸过」。
            box.dispatch("boom", JsonObject(emptyMap()))
            assertEquals(listOf("tool_start", "tool_end"), lines(root).map { it.str("kind") })
            assertFalse("抛错的那次 ok=false", lines(root).last()["ok"]!!.jsonPrimitive.boolean)
        }
    
        // ── 子 Agent 起停：真的走 AgentLifecycle 总线 ────────────────────────────
    
        @Test
        fun `子 Agent 起停各记一行，终态原因进摘要`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            val start = startEvent(7, "parent-1", "侦察", "child-abcdef1234")
            AgentLifecycle.emit(start)
            AgentLifecycle.emit(
                AgentEvent.End(
                    taskId = 7,
                    parentSessionId = "parent-1",
                    label = "侦察",
                    agentName = "spawn",
                    stopReason = AgentStopReason.BUDGET,
                    summary = "做了一半",
                    subSessionId = "child-abcdef1234",
                    at = 1_700_000_000_002L,
                )
            )
            val all = lines(root)
            assertEquals(2, all.size)
            assertEquals("agent_start", all[0].str("kind"))
            assertEquals("parent-1", all[0].str("session"))
            assertTrue("起事件 ok=true", all[0]["ok"]!!.jsonPrimitive.boolean)
            assertTrue("起事件摘要要有 label", all[0].str("summary").contains("侦察"))
            assertEquals("时间戳用事件自带的 at，不是写盘时刻", start.at, all[0]["ts"]!!.jsonPrimitive.long)
    
            assertEquals("agent_end", all[1].str("kind"))
            assertFalse("预算用尽不算「做完」，ok 必须为 false", all[1]["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                "摘要要带终态 wire 值，实际=" + all[1].str("summary"),
                all[1].str("summary").contains("budget"),
            )
            assertEquals(1_700_000_000_002L, all[1]["ts"]!!.jsonPrimitive.long)
        }
    
        @Test
        fun `后端下线不落盘（它不是起停事件）`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            AgentLifecycle.emit(AgentEvent.ProviderRemoved("spawn"))
            assertTrue("ProviderRemoved 不该产生事件", lines(root).isEmpty())
        }
    
        // ── 幂等与代次 ────────────────────────────────────────────────────────────
    
        @Test
        fun `重复 start 不会挂两份订阅`() {
            val root = root()
            val box = Toolbox()
            box.register(ToolDef("noop", "空", handler = { "ok" }))
            PluginEventBreadcrumb.start({ listOf(root) }, box)
            PluginEventBreadcrumb.start({ listOf(root) }, box)
            PluginEventBreadcrumb.start({ listOf(root) }, box)
            assertTrue("start 之后应处于运行态", PluginEventBreadcrumb.isRunning())
    
            runBlocking { box.dispatch("noop", JsonObject(emptyMap())) }
            assertEquals(
                "三次 start 只能留一份订阅：开始 + 结束各一行",
                listOf("tool_start", "tool_end"),
                lines(root).map { it.str("kind") },
            )
    
            // 生命周期侧同理：总线是进程级的，多挂一份就重复写。
            AgentLifecycle.emit(startEvent(1, "p", "a", "c1"))
            assertEquals("不能重复写 agent_start", 3, lines(root).size)
        }
    
        @Test
        fun `stop 之后不再写事件，订阅与钩子都被摘掉`() {
            val root = root()
            val box = Toolbox()
            box.register(ToolDef("noop", "空", handler = { "ok" }))
            PluginEventBreadcrumb.start({ listOf(root) }, box)
            PluginEventBreadcrumb.stop()
            assertFalse("stop 之后应处于未运行态", PluginEventBreadcrumb.isRunning())
    
            runBlocking { box.dispatch("noop", JsonObject(emptyMap())) }
            AgentLifecycle.emit(startEvent(2, "p", "a", "c2"))
            assertTrue("stop 之后文件里不该再新增", lines(root).isEmpty())
        }
    
        @Test
        fun `换一份 toolbox 重挂时，旧实例的 stop 不能把新订阅摘掉`() {
            // 运行时是「实例级」的（ToolRuntimeHolder 会销毁并重建），单例是进程级的：
            // 老实例 destroy() 若无条件 stop，会把新实例刚接好的订阅一起摘掉 ——
            // 表现为「重建一次之后面包屑再也不写了、日志里什么异常都没有」。
            val root = root()
            val oldBox = Toolbox()
            val newBox = Toolbox()
            newBox.register(ToolDef("noop", "空", handler = { "ok" }))
    
            PluginEventBreadcrumb.start({ listOf(root) }, oldBox)
            PluginEventBreadcrumb.start({ listOf(root) }, newBox)
    
            PluginEventBreadcrumb.stop(oldBox)
            assertTrue("旧的 toolbox 不该能摘掉新的订阅", PluginEventBreadcrumb.isRunning())
    
            runBlocking { newBox.dispatch("noop", JsonObject(emptyMap())) }
            assertEquals(listOf("tool_start", "tool_end"), lines(root).map { it.str("kind") })
    
            PluginEventBreadcrumb.stop(newBox)
            assertFalse("当前那份 stop 之后应停", PluginEventBreadcrumb.isRunning())
        }
    
        // ── 体积闸 ────────────────────────────────────────────────────────────────
    
        @Test
        fun `超过阈值轮换成 events-jsonl-1，新文件从空开始`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            val file = eventsFile(root)
            file.parentFile!!.mkdirs()
    
            // 直接铺满到阈值之上（真写 512 KB 事件太慢，这里只验轮换判据本身）。
            file.writeText("x".repeat((PluginEventBreadcrumb.MAX_BYTES + 10).toInt()), Charsets.UTF_8)
            PluginEventBreadcrumb.emit("tool_start", "s", "t", true, "after-rotate")
    
            val rotated = File(file.parentFile, PluginEventBreadcrumb.ROTATED_NAME)
            assertTrue("旧档必须留下", rotated.isFile)
            assertTrue("旧档内容应是被轮换掉的那份", rotated.length() > PluginEventBreadcrumb.MAX_BYTES)
            assertEquals("新文件必须从空开始，只留刚写的一条", 1, lines(root).size)
            assertEquals("after-rotate", lines(root).single().str("summary"))
        }
    
        @Test
        fun `轮换只留一份旧档（再轮换覆盖它）`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            val file = eventsFile(root)
            file.parentFile!!.mkdirs()
            val rotated = File(file.parentFile, PluginEventBreadcrumb.ROTATED_NAME)
    
            file.writeText("A".repeat((PluginEventBreadcrumb.MAX_BYTES + 10).toInt()), Charsets.UTF_8)
            PluginEventBreadcrumb.emit("tool_start", "s", "t", true, "first")
            val firstRotated = rotated.readText()
    
            file.writeText("B".repeat((PluginEventBreadcrumb.MAX_BYTES + 10).toInt()), Charsets.UTF_8)
            PluginEventBreadcrumb.emit("tool_start", "s", "t", true, "second")
    
            assertNotEquals("第二次轮换必须覆盖旧档，而不是留着第一份", firstRotated, rotated.readText())
            assertEquals(
                "缓存目录里只应有当前事件文件 + 一份旧档",
                listOf("events.jsonl", PluginEventBreadcrumb.ROTATED_NAME).sorted(),
                file.parentFile!!.listFiles()!!.map { it.name }.sorted(),
            )
        }
    
        // ── 不可写：只记日志，绝不抛 ──────────────────────────────────────────────
    
        @Test
        fun `插件根不可写时 start 与写事件都不抛异常`() {
            // ⚠️ 平台妥协：JVM 单测跑在普通用户下，「chmod 只读」对 root 用户无效，
            // 也拿不到保证可用的只读挂载点。这里用一个**确定写不进去**的路径形态代替：
            // 先把同名路径建成普通文件，于是 .cache 目录无法创建（mkdirs 必失败）。
            // 这覆盖的正是真实故障（目录建不出来 / 权限被拒）会走到的那条分支。
            val root = File(tmp.root, "plugins/blocked").apply { mkdirs() }
            File(root, PluginEventBreadcrumb.CACHE_DIR).writeText("我是文件不是目录", Charsets.UTF_8)
    
            var thrown: Throwable? = null
            try {
                PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
                PluginEventBreadcrumb.emit("tool_start", "s", "tool", true, "x")
                PluginEventBreadcrumb.emit("tool_end", "s", "tool", false, "y")
            } catch (t: Throwable) {
                thrown = t
            }
            assertEquals("写不进去也只能记日志，不能向上抛", null, thrown)
            assertFalse("不该凭空造出事件文件", eventsFile(root).isFile)
        }
    
        @Test
        fun `插件根取不到（provider 抛错）时也不抛`() {
            var thrown: Throwable? = null
            try {
                PluginEventBreadcrumb.start({ throw IllegalStateException("插件管理器还没就绪") }, Toolbox())
                PluginEventBreadcrumb.emit("tool_start", "s", "t", true, "x")
            } catch (t: Throwable) {
                thrown = t
            }
            assertEquals("provider 抛错不能连累工具主链", null, thrown)
        }
    
        // ── 兜底取值 ──────────────────────────────────────────────────────────────
    
        @Test
        fun `拿不到执行期会话时，工具事件回落到最近一次子 Agent 的父会话`() = runBlocking {
            val root = root()
            val box = Toolbox()
            box.register(ToolDef("noop", "空", handler = { "ok" }))
            PluginEventBreadcrumb.start({ listOf(root) }, box)
    
            // 工具页手动执行 / 主控链路没有执行期会话上下文：session 只能靠最近一条子 Agent 事件兜底。
            PtcAudit.bind(null)
            AgentLifecycle.emit(startEvent(3, "parent-9", "a", "c3"))
            box.dispatch("noop", JsonObject(emptyMap()))
    
            val toolRows = lines(root).filter { it.str("kind").startsWith("tool_") }
            assertEquals(2, toolRows.size)
            assertTrue(
                "工具事件的 session 该回落到 parent-9，实际=" + toolRows.map { it.str("session") },
                toolRows.all { it.str("session") == "parent-9" },
            )
        }
    
        @Test
        fun `执行期会话上下文优先于回落值`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            // 进程级绑定就是执行期上下文的兜底（SessionCtx 未绑定时的 currentSessionId()）。
            PtcAudit.bind("ctx-session")
            try {
                PluginEventBreadcrumb.emit("tool_start", com.mcp.ptc.currentSessionId().orEmpty(), "t", true, "x")
            } finally {
                PtcAudit.bind(null)
            }
            assertEquals("ctx-session", lines(root).single().str("session"))
        }
    
        @Test
        fun `session 为空时照写不误（脚本能看见「不知道归属」）`() {
            val root = root()
            PluginEventBreadcrumb.start({ listOf(root) }, Toolbox())
            PluginEventBreadcrumb.emit("tool_start", "", "t", true, "x")
            assertEquals("空会话也要落一行，不能整条丢掉", 1, lines(root).size)
            assertEquals("", lines(root).single().str("session"))
        }
    
        // ── 与接线（组合根）的契约 ────────────────────────────────────────────────
    
        @Test
        fun `组合根在 create 末尾接线、在 destroy 里摘掉`() {
            val runtime = File("src/main/java/com/mcp/composition/ToolRuntime.kt").readText()
            assertTrue("create() 末尾必须接上事件面包屑", runtime.contains("PluginEventBreadcrumb.start("))
            assertTrue(
                "插件根必须现取（enabledRoots()），不能一次性快照",
                runtime.contains("pluginRoots = { pluginManager.enabledRoots() }"),
            )
            val destroyBody = runtime.substringAfter("fun destroy() {").substringBefore("agentOrchestrator.destroy()")
            assertTrue(
                "destroy 里必须摘掉订阅，且要带 toolbox 判定（否则会摘掉重建后的新订阅）",
                destroyBody.contains("PluginEventBreadcrumb.stop(toolbox)"),
            )
        }
    
        @Test
        fun `事件文件只落在 cache 目录里，不碰 assets`() {
            val src = File("src/main/java/com/mcp/composition/plugin/PluginEventBreadcrumb.kt").readText()
            assertFalse("不能把事件写进 assets/", src.contains("\"assets"))
            assertTrue("必须与技能快照共用 .cache 目录", src.contains("PluginSkillSnapshot.CACHE_DIR"))
        }
    }
    