@file:JvmName("ToolExecutionPipelineTest")
    package com.mcp.toolbox

    import kotlinx.coroutines.runBlocking
    import kotlinx.serialization.json.buildJsonObject
        import kotlin.test.Test
    import kotlin.test.assertEquals
    import kotlin.test.assertFalse
    import kotlin.test.assertTrue

    class ToolExecutionPipelineTest {
        private fun toolbox(name: String = "echo", result: String = "raw", onRun: () -> Unit = {}) = Toolbox().apply {
            register(tool(name) {
                description = "pipeline test"
                handler { onRun(); result }
            })
        }

        @Test
        fun `guard 拒绝后工具本体不执行`() = runBlocking {
            var ran = false
            val box = toolbox(onRun = { ran = true })
            box.addExecutionGuard { _, _ -> "guard denied" }

            val out = box.dispatch("echo", buildJsonObject {})

            assertTrue(out.contains("guard denied"), out)
            assertFalse(ran)
        }

        @Test
        fun `execute 环绕按注册顺序包住工具本体`() = runBlocking {
            val calls = mutableListOf<String>()
            val box = toolbox(onRun = { calls += "handler" })
            box.addExecuteHook { _, _, next ->
                calls += "outer before"
                val value = next()
                calls += "outer after"
                value
            }
            box.addExecuteHook { _, _, next ->
                calls += "inner before"
                val value = next()
                calls += "inner after"
                value
            }

            assertEquals("raw", box.dispatch("echo", buildJsonObject {}))
            assertEquals(listOf("outer before", "inner before", "handler", "inner after", "outer after"), calls)
        }

        @Test
        fun `post-execute 依次改写结果且异常不影响主链`() = runBlocking {
            val box = toolbox()
            box.addPostExecuteHook { _, _, result -> "$result + first" }
            box.addPostExecuteHook { _, _, _ -> throw IllegalStateException("post boom") }
            box.addPostExecuteHook { _, _, result -> "$result + last" }

            assertEquals("raw + first + last", box.dispatch("echo", buildJsonObject {}))
        }

        @Test
        fun `result 观测收到最终结果且不能改它`() = runBlocking {
            var observed: String? = null
            val box = toolbox()
            box.addPostExecuteHook { _, _, _ -> "final" }
            box.addResultHook { _, _, result ->
                observed = result
                throw IllegalStateException("observer boom")
            }

            assertEquals("final", box.dispatch("echo", buildJsonObject {}))
            assertEquals("final", observed)
        }

        @Test
        fun `run_code 不能被 pre-execute deny`() = runBlocking {
            var ran = false
            val box = toolbox(name = ReservedToolNames.RUN_CODE, result = "transport ok", onRun = { ran = true })
            box.addBeforeCallHook { _, _ -> ToolHookDecision.Deny("must not self lock") }

            assertEquals("transport ok", box.dispatch(ReservedToolNames.RUN_CODE, buildJsonObject {}))
            assertTrue(ran)
        }

        @Test
        fun `严格入口共用管线并保留异常契约`() = runBlocking {
            var observed: String? = null
            val box = toolbox()
            box.addExecuteHook { _, _, next -> next() }
            box.addPostExecuteHook { _, _, result -> "$result strict" }
            box.addResultHook { _, _, result -> observed = result }

            assertEquals("raw strict", box.dispatchOrThrow("echo", buildJsonObject {}))
            assertEquals("raw strict", observed)

            box.addExecutionGuard { _, _ -> "strict guard denied" }
            val error = runCatching { box.dispatchOrThrow("echo", buildJsonObject {}) }.exceptionOrNull()
            assertTrue(error is ToolCallException)
            assertTrue(error.message!!.contains("strict guard denied"))
        }
    }
