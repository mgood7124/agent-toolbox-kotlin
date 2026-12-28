package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 请求数据传递的契约测试（两轮真机事故回归）。
 *
 * 事故一：请求 JSON 被追加在 heredoc 结束符**之后** —— 那不是 stdin，
 * 而是 bash 的下一条命令（`{call:...}: command not found`），脚本读到空输入。
 *
 * 事故二：改用 `-c` 传脚本体后，python 的 `__file__` 变成 None，
 * 插件里 `os.path.dirname(__file__)` 直接 NameError —— 插件写法不该迁就宿主的传参方式。
 *
 * 所以最终形态是：**按文件路径**执行脚本，stdin 整个给请求。
 */
class PluginPayloadInvocationTest {

    private val payload = "{\"call\":\"resolveTarget\",\"path\":\"/sdcard/a.txt\"}"
    private val scriptPath = "/data/user/0/com.mcp/files/plugins/demo/scripts/bridge.py"

    @Test
    fun `请求落在定界符之间而不是被追加成命令`() {
        val command = PluginExecutor.buildPayloadInvocation("bash", scriptPath, payload)
        val lines = command.lines()
        assertTrue("第一行应当是解释器启动而非 heredoc", lines[0].startsWith("bash "))
        val delimiter = command.substringAfter("<<'").substringBefore("'")
        assertTrue("定界符不应为空", delimiter.isNotBlank())
        assertEquals("请求必须是定界符之间的唯一内容", payload, lines[1])
        assertEquals("最后一行必须是结束定界符", delimiter, lines.last())
    }

    @Test
    fun `按路径执行因而脚本里的 __file__ 成立`() {
        val command = PluginExecutor.buildPayloadInvocation("python3", scriptPath, payload)
        // 事故二的锁：不能再用 -c 把内容塞进命令行。
        assertTrue(command.startsWith("python3 "))
        assertFalse("-c 模式下 __file__ 为 None", command.startsWith("python3 -c"))
        assertFalse("python 没有 -e 参数", command.startsWith("python3 -e"))
        assertTrue("脚本路径必须出现在命令行里", command.contains(scriptPath))
    }

    @Test
    fun `node 与 sh 同样按路径执行`() {
        assertTrue(PluginExecutor.buildPayloadInvocation("node", scriptPath, payload).startsWith("node "))
        assertTrue(PluginExecutor.buildPayloadInvocation("sh", scriptPath, payload).startsWith("sh "))
        assertTrue(PluginExecutor.buildPayloadInvocation("bash", scriptPath, payload).startsWith("bash "))
    }

    @Test
    fun `定界符每次都不同因而请求内容撞不上`() {
        val a = PluginExecutor.buildPayloadInvocation("bash", scriptPath, payload)
        val b = PluginExecutor.buildPayloadInvocation("bash", scriptPath, payload)
        assertFalse("两次构造必须使用不同定界符", a == b)
    }

    @Test
    fun `含引号美元与反引号的请求原样保留`() {
        val tricky = "{\"p\":\"a'b\\\"c\$d`e\"}"
        val command = PluginExecutor.buildPayloadInvocation("bash", scriptPath, tricky)
        // 定界符加了引号 → heredoc 内不做变量展开，特殊字符原样进 stdin。
        assertTrue(command.contains("<<'"))
        assertEquals(tricky, command.lines()[1])
    }

    @Test
    fun `路径解析拒绝越界与不存在的脚本`() {
        val root = File(System.getProperty("java.io.tmpdir"), "entry-file-probe").apply { mkdirs() }
        File(root, "ok.py").writeText("print(1)")
        assertTrue("正常文件应能解析", PluginExecutor.entryFile(root, "ok.py") != null)
        assertTrue("带 .. 的必须拒绝", PluginExecutor.entryFile(root, "../ok.py") == null)
        assertTrue("不存在的必须拒绝", PluginExecutor.entryFile(root, "missing.py") == null)
        assertTrue("只给路径不读内容", PluginExecutor.readEntry(root, "ok.py") == "print(1)")
    }
}