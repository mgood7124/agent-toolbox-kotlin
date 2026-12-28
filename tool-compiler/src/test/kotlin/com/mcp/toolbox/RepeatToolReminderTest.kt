package com.mcp.toolbox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RepeatToolReminderTest {

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `同一调用第二次就提醒`() {
        val reminder = RepeatToolReminder()
        assertNull("第一次不提醒", reminder.observe("read_file", args("""{"path":"a.txt"}""")))
        assertNotNull(
            "同工具同参数的连续第二次必须提醒",
            reminder.observe("read_file", args("""{"path":"a.txt"}""")),
        )
        assertNull(
            "换成不同参数就断链",
            reminder.observe("read_file", args("""{"path":"b.txt"}""")),
        )
    }

    @Test
    fun `参数键顺序不同也算同一调用`() {
        val reminder = RepeatToolReminder()
        assertNull(reminder.observe("read_file", args("""{"path":"a.txt","limit":10}""")))
        assertNotNull(
            "键顺序变化不能绕过重复提醒",
            reminder.observe("read_file", args("""{"limit":10,"path":"a.txt"}""")),
        )
    }

    @Test
    fun `结果变了就重置计数（轮询不误伤）`() {
        val reminder = RepeatToolReminder()
        val a = args("""{"path":"a.txt"}""")
        assertNull(reminder.observe("read_file", a, "v1"))
        assertNotNull("同参数同结果第二次提醒", reminder.observe("read_file", a, "v1"))
        assertNull("结果变了 → 计数重置（轮询）", reminder.observe("read_file", a, "v2"))
        assertNotNull("结果又相同 → 重新计数", reminder.observe("read_file", a, "v2"))
    }

    @Test
    fun `连续同参数同结果到 8 次后 shouldBlock 命中`() {
        val reminder = RepeatToolReminder()
        val a = args("""{"path":"a.txt"}""")
        // 第 1 次 observe 后 count=1；…第 8 次后 count=8
        for (i in 1..8) reminder.observe("read_file", a, "same")
        val block = reminder.shouldBlock("read_file", a)
        assertNotNull("连续 8 次同参数同结果 → 执行前必须阻止", block)
        assertNull("换参数不阻止", reminder.shouldBlock("read_file", args("""{"path":"b.txt"}""")))
    }

    @Test
    fun `结果每轮不同永远不会 shouldBlock`() {
        val reminder = RepeatToolReminder()
        val a = args("""{"path":"a.txt"}""")
        for (i in 1..20) reminder.observe("read_file", a, "v$i")
        assertNull("轮询（结果每轮变）不阻止", reminder.shouldBlock("read_file", a))
    }
}
