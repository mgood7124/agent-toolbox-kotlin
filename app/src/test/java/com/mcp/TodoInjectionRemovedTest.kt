package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「待办注入」下线、待办功能保留 —— 这两件事必须同时成立。
 *
 * 待办（会话私人的执行计划）和团队任务（跨会话共享的活）是两回事，
 * 但「每次工具调用都往上下文里塞一份待办」这层自动注入没必要：
 * 模型随时能自己调 list_todos 读，而重复注入会把同一份清单在一轮里塞十几次。
 *
 * 所以本测试锁的不是「待办还在不在」，而是「注入没了、工具还在」。
 */
class TodoInjectionRemovedTest {

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    @Test
    fun `设置页不再有待办注入开关`() {
        val layout = read("app/src/main/res/layout/settings_card_general.xml")
        assertFalse("设置页仍有 switchPushMode", layout.contains("switchPushMode"))
        val settings = read("app/src/main/java/com/mcp/SettingsFragment.kt")
        assertFalse("设置页代码仍引用 switchPush", settings.contains("switchPush"))
        // 读开关的地方必须消失，否则开关删了、行为还在跟着旧值走。
        val bridge = read("app/src/main/java/com/mcp/ChatBridge.kt")
        assertFalse("ChatBridge 仍在读 push_mode", bridge.contains("getBoolean(\"push_mode\""))
        val orch = read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        assertFalse("AgentOrchestrator 仍在读 push_mode", orch.contains("getBoolean(\"push_mode\""))
    }

    @Test
    fun `三处注入都恒关`() {
        val bridge = read("app/src/main/java/com/mcp/ChatBridge.kt")
        val orch = read("app/src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        // 注入分支保留但没有入口：pushMode 恒 false。
        val bridgeOff = Regex("val pushMode = false").findAll(bridge).count()
        assertTrue("ChatBridge 里应有 2 处 pushMode 恒 false（快照 + 易失段/工具结果），实际 " + bridgeOff, bridgeOff >= 2)
        assertTrue("AgentOrchestrator 里 pushMode 未恒关", orch.contains("val pushMode = false"))
    }

    @Test
    fun `待办工具一个都没删`() {
        // 这是本测试存在的唯一理由：允许删注入，不允许顺手删功能。
        val module = read("app/src/main/java/com/mcp/composition/modules/TodoToolsModule.kt")
        for (fn in listOf("todoWrite", "listTodos", "addTodo", "updateTodo", "importTodos", "deleteTodo")) {
            assertTrue("待办工具 $fn 从装配里消失了", module.contains("add(" + fn + "(context))"))
        }
        // 工具定义本体：六个都在。
        val defs = read("app/src/main/java/com/mcp/TodoTools.kt")
        for (name in listOf("todo_write", "list_todos", "add_todo", "update_todo", "import_todos", "delete_todo")) {
            assertTrue("TodoTools 里少了 $name 的定义", defs.contains("tool(\"" + name + "\")"))
        }
        // 存储层与界面面板同理：待办是**功能**，只是不再被自动灌进上下文。
        assertTrue("TodoStore 被删了", File(repoRoot(), "app/src/main/java/com/mcp/TodoStore.kt").isFile)
        val chat = read("app/src/main/assets/chat.html")
        assertTrue("前端待办栏被删了", chat.contains("todoBar"))
    }
}
