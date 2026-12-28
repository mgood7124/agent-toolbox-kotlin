package com.mcp.composition.plugin

import com.mcp.ptc.PtcAudit
import com.mcp.ptc.SessionCtx
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件脚本的**会话身份**契约：每次脚本执行都要能知道自己替哪个会话干活。
 *
 * 为什么要这个：插件脚本原先只能靠 argv 拿参数，完全没有会话概念。红队插件要「按会话绑靶标、
 * 按会话数并发」，离开会话身份就只能全局共用一份状态 —— 两个会话同时跑就互相污染。
 *
 * 三条通道（工具 / 钩子 / 面板）与 provides 的 RPC 共用同一个注入点
 * [PluginExecutor.withSessionEnv]，所以这里既测纯函数行为，也用源码契约锁住「每个执行点都挂上了」，
 * 防止以后有人新加一条执行通道却忘了带会话。
 *
 * 为什么不写成「跑一次 build() 再断言传给 runBash 的命令」：build() 的入参是
 * android.content.Context，本地 JVM 单测里没有可用实例（android.jar 全是桩），
 * 所以脚本通道的行为在拼串层（[PluginExecutor.buildScriptInvocation] /
 * [PluginExecutor.buildPayloadInvocation]）验证，通道覆盖用源码契约补齐。
 */
class PluginSessionEnvTest {

    private val payload = "{\"call\":\"resolveTarget\",\"path\":\"/sdcard/a.txt\"}"
    private val scriptPath = "/data/user/0/com.mcp/files/plugins/rt/scripts/boot.py"
    private val pluginDir = "/data/user/0/com.mcp/files/plugins/rt"
    private val varName = PluginExecutor.SESSION_ENV_NAME

    @Test
    fun `变量名是通用名 PLUGIN_SESSION_ID`() {
        assertEquals("PLUGIN_SESSION_ID", varName)
    }

    @Test
    fun `有会话时工具命令前带环境变量前缀`() {
        val raw = PluginExecutor.buildScriptInvocation("bash", scriptPath, listOf("x"), cwd = pluginDir)
        val command = PluginExecutor.withSessionEnv(raw, "sess-tool")
        assertTrue("必须以 VAR='值' 前缀开头，实际=" + command.take(60), command.startsWith(varName + "='sess-tool' "))
        assertTrue("原有命令必须原样保留在环境变量之后", command.endsWith(raw))
    }

    @Test
    fun `有会话时钩子与面板命令同样带前缀`() {
        val hook = PluginExecutor.buildPayloadInvocation("python3", scriptPath, payload)
        val wrappedHook = PluginExecutor.withSessionEnv(hook, "sess-hook")
        assertTrue(wrappedHook.startsWith(varName + "='sess-hook' "))
        assertEquals("前缀只加在最前面，脚本路径与 heredoc 不变", hook, wrappedHook.removePrefix(varName + "='sess-hook' "))

        val panel = PluginExecutor.buildPayloadInvocation("bash", scriptPath, payload)
        val wrappedPanel = PluginExecutor.withSessionEnv(panel, "sess-panel")
        assertTrue(wrappedPanel.startsWith(varName + "='sess-panel' "))
        assertEquals(panel, wrappedPanel.removePrefix(varName + "='sess-panel' "))
    }

    @Test
    fun `取不到会话时命令原样返回绝不加空变量`() {
        val raw = PluginExecutor.buildScriptInvocation("python3", scriptPath, emptyList())
        assertEquals(raw, PluginExecutor.withSessionEnv(raw, null))
        assertEquals("空串等于没有会话", raw, PluginExecutor.withSessionEnv(raw, ""))
        assertEquals("全空白也按没有会话处理", raw, PluginExecutor.withSessionEnv(raw, "   "))
    }

    @Test
    fun `会话 id 里的引号与空格不会把命令拆断`() {
        val command = PluginExecutor.withSessionEnv("bash -s <<'SCRIPT_EOF'", "a'b c")
        // 单引号按 shellQuote 的规则转义，否则整条命令会被截断成两段。
        assertTrue("实际=" + command, command.contains("='a'\\''b c' "))
        assertFalse("不允许把裸引号直接拼进命令", command.startsWith(varName + "='a'b"))
    }

    @Test
    fun `不传会话时默认从执行期上下文取`() {
        // PtcAudit 是进程级兜底值：先清零免得历史绑定干扰，用完还原，不污染别的用例。
        val prev = PtcAudit.current()
        PtcAudit.bind(null)
        try {
            val raw = "python3 -c 'print(1)' "
            assertEquals("没有会话上下文就不注入", raw, PluginExecutor.withSessionEnv(raw))
            val routed = SessionCtx.with("ctx-sess-1") { PluginExecutor.withSessionEnv(raw) }
            assertTrue("实际=" + routed, routed.startsWith(varName + "='ctx-sess-1' "))
            assertTrue(routed.endsWith(raw))
            // with 结束后必须恢复，不能把会话粘在当前线程上。
            assertEquals(raw, PluginExecutor.withSessionEnv(raw))
        } finally {
            PtcAudit.bind(prev)
        }
    }

    @Test
    fun `每条脚本执行通道都挂了会话前缀`() {
        val executor = source("app/src/main/java/com/mcp/composition/plugin/PluginExecutor.kt")
        val markers = listOf(
            "buildScriptInvocation(impl.interpreter, script.absolutePath, argList, pluginRoot.absolutePath)",
            "buildPayloadInvocation(impl.interpreter, script.absolutePath, payload, cwd = pluginRoot.absolutePath)",
            "buildPayloadInvocation(impl.interpreter, script.absolutePath, request, cwd = pluginRoot.absolutePath)",
        )
        for (marker in markers) {
            val idx = executor.indexOf(marker)
            assertTrue("找不到执行点: " + marker, idx >= 0)
            val before = executor.substring(maxOf(0, idx - 200), idx)
            assertTrue("执行点没有挂会话前缀: " + marker, before.contains("withSessionEnv("))
        }
        val bridge = source("app/src/main/java/com/mcp/composition/plugin/PluginRpcBridge.kt")
        assertTrue("provides 的 RPC 通道也要带会话身份", bridge.contains("PluginExecutor.withSessionEnv("))
    }

    /** 测试工作目录是 app 模块，同时兼容从仓库根目录跑的形态。 */
    private fun source(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel))
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到源码: " + rel)
        return f.readText().replace("\r\n", "\n")
    }
}
