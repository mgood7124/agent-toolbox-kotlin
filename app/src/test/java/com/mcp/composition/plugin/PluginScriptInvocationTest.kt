package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具脚本执行方式的契约：**cd 到插件根 + 按路径执行**。
 *
 * ## 为什么有这条测试
 *
 * 旧写法把脚本体塞进 `python3 -c` / `bash -s <<EOF`，两条真机事故都出在这儿：
 *  - `__file__` 是 None，`os.path.dirname(__file__)` 直接 NameError（插件靠它定位自己的数据目录）；
 *  - 工作目录是 PRoot 的 `/`，脚本里写 `data/state.json` 会落到 `/data/state.json`，
 *    多个插件互相覆盖、卸载也不清理。
 *
 * 现在统一成「`cd <插件根> && <解释器> <脚本绝对路径> 参数…`」，
 * 并锁住参数契约不变（`sys.argv[1:]` / `$1` 的偏移与旧写法逐字相同）。
 */
class PluginScriptInvocationTest {

    private val dir = "/data/user/0/com.mcp/files/plugins/demo"
    private val script = "$dir/scripts/tool.py"

    @Test
    fun `先 cd 到插件根再按路径执行`() {
        val command = PluginExecutor.buildScriptInvocation("python3", script, emptyList(), cwd = dir)
        assertEquals("cd '/data/user/0/com.mcp/files/plugins/demo' && python3 '$script'", command)
    }

    @Test
    fun `不再把脚本体塞进解释器参数`() {
        val command = PluginExecutor.buildScriptInvocation("python3", script, listOf("x"), cwd = dir)
        assertFalse("不能再用 -c", command.contains(" -c "))
        assertFalse("不能再用 -e", command.contains(" -e "))
        assertFalse("不能再用 heredoc 喂脚本体", command.contains("SCRIPT_EOF"))
        assertTrue("脚本路径必须在命令行里", command.contains(script))
    }

    @Test
    fun `解释器映射与旧写法一致`() {
        assertEquals("python3", PluginExecutor.buildScriptInvocation("python", script, emptyList()).substringBefore(" '"))
        assertTrue(PluginExecutor.buildScriptInvocation("node", script, emptyList()).startsWith("node '"))
        assertTrue(PluginExecutor.buildScriptInvocation("sh", script, emptyList()).startsWith("sh '"))
        assertTrue("未知解释器退回 bash", PluginExecutor.buildScriptInvocation("fish", script, emptyList()).startsWith("bash '"))
    }

    @Test
    fun `参数按声明顺序且做单引号转义`() {
        val command = PluginExecutor.buildScriptInvocation("bash", script, listOf("a'b", "c d", ""), cwd = dir)
        val args = command.substringAfter(script + "'").trim()
        // shellQuote 的转义结果是 'a'\''b'：一个反斜杠在 Kotlin 字面量里要写成两个。
        assertEquals("'a'\\''b' 'c d' ''", args)
    }

    @Test
    fun `没有 cwd 时保持旧形态不加 cd`() {
        val command = PluginExecutor.buildScriptInvocation("python3", script, listOf("x"))
        assertFalse(command.contains("cd "))
        assertTrue(command.startsWith("python3 '"))
    }

    @Test
    fun `载荷通道 cd 之后一直是同一条命令`() {
        val payload = "{\"call\":\"resolveTarget\"}"
        val command = PluginExecutor.buildPayloadInvocation("python3", script, payload, cwd = dir)
        assertTrue("heredoc 之前先 cd", command.startsWith("cd '$dir' && python3 '$script' <<'"))
        val delimiter = command.substringAfter("<<'").substringBefore("'")
        val lines = command.lines()
        assertEquals("请求仍是定界符之间的唯一内容", payload, lines[1])
        assertEquals("结束定界符在最后", delimiter, lines.last())
    }

    @Test
    fun `工具通道确实用上了这两个构造`() {
        val executor = java.io.File("src/main/java/com/mcp/composition/plugin/PluginExecutor.kt")
            .let { if (it.isFile) it else java.io.File("../app/src/main/java/com/mcp/composition/plugin/PluginExecutor.kt") }
        val src = executor.readText()
        assertTrue("工具通道要按路径执行", src.contains("buildScriptInvocation("))
        assertTrue("工具通道要 cd 到插件根", src.contains("cwd = pluginRoot.absolutePath"))
        assertTrue("钩子/面板/RPC/LLM 通道也要 cd", Regex("cwd = pluginRoot").findAll(src).count() >= 2)
    }
}
