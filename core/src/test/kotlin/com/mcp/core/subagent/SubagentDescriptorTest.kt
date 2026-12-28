package com.mcp.core.subagent

import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.sessionEvent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 描述符的契约（照抄 deepseek-harness
 * `packages/subagent/subagent/src/descriptor.ts`）。
 *
 * 描述符是子 Agent 的**唯一重启配置**：它错了，恢复出来的就是一个配错却看起来
 * 完全正常��子 Agent。所以这一组测试几乎全在测「该拒绝的要拒绝」。
 */
class SubagentDescriptorTest {

    private fun oneShot(provider: String = "spawn", label: String? = "查崩溃日志") = buildJsonObject {
        put("version", SUBAGENT_DESCRIPTOR_VERSION)
        put("mode", "one-shot")
        put("provider", provider)
        if (label != null) put("label", label)
    }

    private fun continuable(provider: String = "fork", label: String = "登录流程回归") = buildJsonObject {
        put("version", SUBAGENT_DESCRIPTOR_VERSION)
        put("mode", "continuable")
        put("provider", provider)
        put("label", label)
    }

    private fun err(fn: () -> Unit): String? = try {
        fn()
        null
    } catch (e: SubagentError) {
        e.message
    }

    @Test
    fun `一次性描述符可往返`() {
        val parsed = parseSubagentDescriptor(oneShot())
        assertTrue(parsed is SubagentDescriptor.OneShot)
        assertEquals("spawn", parsed!!.provider)
        assertEquals("查崩溃日志", parsed.label)
        assertEquals(SubagentMode.ONE_SHOT, parsed.mode)
    }

    @Test
    fun `可续接描述符可往返`() {
        val parsed = parseSubagentDescriptor(continuable())
        assertTrue(parsed is SubagentDescriptor.Continuable)
        assertEquals("登录流程回归", parsed!!.label)
    }

    @Test
    fun `往返后字段不丢`() {
        val original = SubagentDescriptor.Continuable(
            provider = "fork",
            label = "登录流程回归",
            agentModel = "gpt-x",
            persona = "你是探索型子 Agent",
            toolFilter = SubagentToolFilter(allow = listOf("read_file"), deny = listOf("write_file")),
        )
        val back = parseSubagentDescriptor(snapshotSubagentDescriptor(original))
        assertEquals(original, back)
    }

    @Test
    fun `planOnly 随描述符落盘并恢复`() {
        val original = SubagentDescriptor.Continuable(
            provider = "spawn",
            label = "评审 task-1",
            planOnly = true,
        )
        val snap = snapshotSubagentDescriptor(original)
        assertEquals(true, (snap["planOnly"] as JsonPrimitive).content.toBoolean())
        val back = parseSubagentDescriptor(snap)
        assertEquals(original, back)
    }

    @Test
    fun `版本不认识返回 null 而不是抛错`() {
        // 「这个运行时解释不了它」只该让这个子 Agent 不可恢复，
        // 不该让整篇日志都读不出来。
        val data = buildJsonObject {
            put("version", 99)
            put("mode", "continuable")
            put("provider", "fork")
            put("label", "x")
        }
        assertNull(parseSubagentDescriptor(data))
    }

    @Test
    fun `一次性描述符里出现可续接专有字段直接拒绝`() {
        val data = buildJsonObject {
            put("version", SUBAGENT_DESCRIPTOR_VERSION)
            put("mode", "one-shot")
            put("provider", "spawn")
            put("persona", "不该在这里")
        }
        val msg = err { parseSubagentDescriptor(data) }
        assertNotNull(msg)
        assertTrue(msg!!.contains("persona"))
    }

    @Test
    fun `未知字段一律拒绝`() {
        val data = buildJsonObject {
            put("version", SUBAGENT_DESCRIPTOR_VERSION)
            put("mode", "continuable")
            put("provider", "fork")
            put("label", "x")
            put("某个新旋钮", true)
        }
        val msg = err { parseSubagentDescriptor(data) }
        assertNotNull("多出来的字段可能是写方以为生效了的旋钮，必须响亮拒绝", msg)
        assertTrue(msg!!.contains("某个新旋钮"))
    }

    @Test
    fun `缺必填字段拒绝`() {
        val data = buildJsonObject {
            put("version", SUBAGENT_DESCRIPTOR_VERSION)
            put("mode", "continuable")
            put("provider", "fork")
        }
        assertNotNull(err { parseSubagentDescriptor(data) })
    }

    @Test
    fun `字段类型不对拒绝`() {
        val data = buildJsonObject {
            put("version", SUBAGENT_DESCRIPTOR_VERSION)
            put("mode", "continuable")
            put("provider", "fork")
            put("label", 42)
        }
        assertNotNull(err { parseSubagentDescriptor(data) })
    }

    @Test
    fun `toolFilter 未知子键也拒绝`() {
        val data = buildJsonObject {
            put("version", SUBAGENT_DESCRIPTOR_VERSION)
            put("mode", "continuable")
            put("provider", "fork")
            put("label", "x")
            put("toolFilter", buildJsonObject { put("whatever", true) })
        }
        assertNotNull(err { parseSubagentDescriptor(data) })
    }

    @Test
    fun `mode 不能声明为 unknown`() {
        // unknown 是**目录层**的降级标记，不是子 Agent 的自我声明。
        val data = buildJsonObject {
            put("version", SUBAGENT_DESCRIPTOR_VERSION)
            put("mode", "unknown")
            put("provider", "fork")
            put("label", "x")
        }
        assertNotNull(err { parseSubagentDescriptor(data) })
    }

    @Test
    fun `折出描述符取第一条`() {
        val events = listOf(
            sessionEvent(SessionEventTypes.SUBAGENT_DESCRIPTOR, 0, data = continuable(label = "第一条")),
            sessionEvent(SessionEventTypes.SUBAGENT_DESCRIPTOR, 1, data = continuable(label = "第二条")),
        )
        val folded = foldSubagentDescriptor(events)
        assertEquals("第一条", folded!!.label)
    }

    @Test
    fun `没有描述符时折出 null`() {
        assertNull(foldSubagentDescriptor(listOf(sessionEvent(SessionEventTypes.TURN_START, 0))))
    }

    @Test
    fun `描述符事件不进模型历史`() {
        val e = descriptorEvent(0, 1, SubagentDescriptor.OneShot("spawn", "x"))
        assertNull("纯日志事件不得出现在模型上下文里", e.surfaceOp)
        assertEquals(SessionEventTypes.SUBAGENT_DESCRIPTOR, e.type)
    }

    @Test
    fun `不写未声明的字段`() {
        val snap: JsonObject = snapshotSubagentDescriptor(
            SubagentDescriptor.Continuable(provider = "fork", label = "x")
        )
        assertNull(snap["agentModel"])
        assertNull(snap["persona"])
        assertEquals(SUBAGENT_DESCRIPTOR_VERSION, (snap["version"] as JsonPrimitive).content.toInt())
    }
}
