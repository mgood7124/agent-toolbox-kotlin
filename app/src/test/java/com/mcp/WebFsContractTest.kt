package com.mcp

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「浏览器本地目录」通道的契约。
 *
 * 回归背景：模型只能读手机上的会话工作区，改电脑文件要先上传、改完再下载，来回两趟。
 * 这条通道让模型直接读写用户挂载的电脑目录（File System Access API）。
 *
 * 三件事必须同时成立，缺一个整条链就断：
 *  1. 三个工具**注册进 Toolbox**（否则模型看不见）；
 *  2. 三条路由挂在 /web/api/web_fs/ 前缀下（否则浏览器回执无处可去）；
 *  3. 闸门**接线到 SSE**（否则请求发不出去）。
 */
class WebFsContractTest {

    private fun src(rel: String): String {
        val f = listOf(File(rel), File("app/$rel")).firstOrNull { it.isFile }
        assertTrue("找不到 $rel", f != null)
        return f!!.readText()
    }

    @Test
    fun `三个工具必须注册进 Toolbox`() {
        val m = src("src/main/java/com/mcp/composition/modules/FileToolsModule.kt")
        assertTrue("缺少 webReadFileTool", m.contains("add(webReadFileTool())"))
        assertTrue("缺少 webWriteFileTool", m.contains("add(webWriteFileTool())"))
        assertTrue("缺少 webListDirTool", m.contains("add(webListDirTool())"))
    }

    @Test
    fun `工具名必须与前端约定一致`() {
        val t = src("src/main/java/com/mcp/WebFsTools.kt")
        assertTrue("工具名必须是 web_read_file", t.contains("tool(\"web_read_file\")"))
        assertTrue("工具名必须是 web_write_file", t.contains("tool(\"web_write_file\")"))
        assertTrue("工具名必须是 web_list_dir", t.contains("tool(\"web_list_dir\")"))
        // 操作名必须与前端 runOp 的分支对齐
        assertTrue("read 操作名", t.contains("\"read\""))
        assertTrue("write 操作名", t.contains("\"write\""))
        assertTrue("list 操作名", t.contains("\"list\""))
    }

    @Test
    fun `三条路由必须挂在 web 前缀下`() {
        val w = src("src/main/java/com/mcp/WebApiServer.kt")
        assertTrue("缺少回执路由", w.contains("\"/api/web_fs/reply\""))
        assertTrue("缺少挂载路由", w.contains("\"/api/web_fs/mount\""))
        assertTrue("缺少状态路由", w.contains("\"/api/web_fs/status\""))
        // 回执必须是 POST（GET 带不了 body）
        val i = w.indexOf("\"/api/web_fs/reply\"")
        assertTrue("回执必须是 POST", w.substring(i, i + 80).contains("Method.POST"))
    }

    @Test
    fun `闸门必须接线到 SSE 且在 shutdown 断开`() {
        val w = src("src/main/java/com/mcp/WebApiServer.kt")
        assertTrue("缺少 attach", w.contains("FsBridgeGate.attach"))
        assertTrue("缺少 detach", w.contains("FsBridgeGate.detach()"))
        // attach 必须早于 detach（先接后断，顺序反了就是接了个寂寞）
        assertTrue("attach 应在 detach 之前", w.indexOf("FsBridgeGate.attach") < w.indexOf("FsBridgeGate.detach()"))
    }

    @Test
    fun `闸门必须拒绝未挂载与超时`() {
        val g = src("src/main/java/com/mcp/FsBridgeGate.kt")
        assertTrue("未挂载必须拒绝", g.contains("if (!isMounted())"))
        assertTrue("必须有超时", g.contains("withTimeoutOrNull"))
        // 超时不能抛异常：工具 handler 需要的是一段可读文案
        assertTrue("超时返回错误对象而非抛异常", g.contains("浏览器未在"))
    }

    @Test
    fun `前端必须拒绝路径穿越`() {
        val h = src("src/main/assets/chat_desktop.html")
        assertTrue("必须拒绝 ..", h.contains("路径不允许包含 .."))
        assertTrue("必须暴露 __webFs", h.contains("window.__webFs"))
        assertTrue("必须有 web_fs_request 分支", h.contains("event === \"web_fs_request\""))
        // 分支必须排在 root_confirm 之前（else-if 链里位置错了就永远进不去）
        assertTrue(
            "web_fs_request 必须在 root_confirm 之前",
            h.indexOf("event === \"web_fs_request\"") < h.indexOf("event === \"root_confirm\""),
        )
    }
}
