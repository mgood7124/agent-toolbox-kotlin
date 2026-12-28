package com.mcp.composition.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 宿主服务实现（DshHostServices）与垫片的**契约对齐**测试。
 *
 * 这些点全都是「写错了不报错、只在真机上表现为插件拿到空」的类型：
 *  · 垫片发的方法名与宿主 when 分支不一致 → 插件永远收到「宿主未实现」；
 *  · fs 越界保护被删 → 插件能读别的 App 数据；
 *  · 没实现的 method 返回空而不是抛 → 插件把空当数据用，在下游炸开；
 *  · 终端没在插件卸载时释放 → 进程泄漏。
 */
class DshHostServicesTest {

    private fun read(vararg rels: String): String {
        val candidates = rels.flatMap { listOf(File(it), File("../app/" + it), File("../../" + it)) }
        val f = candidates.firstOrNull { it.isFile }
            ?: error("找不到文件: " + rels.joinToString())
        return f.readText().replace("\r\n", "\n")
    }

    private val shim: String by lazy { read("src/main/assets/dsh/dsh_host.mjs") }
    private val host: String by lazy { read("src/main/java/com/mcp/composition/plugin/DshHostServices.kt") }

    /** 垫片里 hostCall 的第一个字符串参数（方法名）。不用正则：转义太容易写错。 */
    private fun shimMethods(): Set<String> {
        val out = LinkedHashSet<String>()
        val mark = "hostCall("
        var at = shim.indexOf(mark)
        while (at >= 0) {
            val start = at + mark.length
            if (start < shim.length && shim[start] == '"') {
                val end = shim.indexOf('"', start + 1)
                if (end > start) out.add(shim.substring(start + 1, end))
            }
            at = shim.indexOf(mark, start)
        }
        return out
    }

    /** 宿主 when 分支里的方法名：形如 "x.y" -> 。 */
    private fun hostMethods(): Set<String> {
        val out = LinkedHashSet<String>()
        for (line in host.lines()) {
            val t = line.trim()
            if (!t.startsWith("\"") || !t.contains("->")) continue
            val end = t.indexOf('"', 1)
            if (end <= 1) continue
            val name = t.substring(1, end)
            if (name.contains('.')) out.add(name)
        }
        return out
    }

    @Test
    fun `垫片发起的每个服务方法宿主都有分支`() {
        val asked = shimMethods()
        assertTrue("垫片里没扫到任何 hostCall，解析逻辑或写法变了", asked.size >= 8)
        val missing = asked - hostMethods()
        assertTrue(
            "这些方法垫片会发、宿主没有分支（插件会收到「宿主未实现」）：" + missing,
            missing.isEmpty(),
        )
    }

    @Test
    fun `没实现的方法必须抛而不是返回空`() {
        assertTrue(
            "未知 method 必须抛错：返回空会让插件把 undefined 当真数据往下用",
            host.contains("else -> throw IllegalStateException"),
        )
    }

    @Test
    fun `fs 必须挡住越界路径`() {
        assertTrue("fs 必须做 canonical 化比较", host.contains("canonicalFile"))
        assertTrue("fs 必须拒绝含 .. 的路径", host.contains("路径不允许包含 .."))
        assertTrue("fs 必须拒绝 filesDir 之外的绝对路径", host.contains("路径越界"))
    }

    @Test
    fun `终端必须真的起进程而不是返回假 id`() {
        assertTrue("终端必须经 PRoot 起进程", host.contains("ProotEnvironment.startInteractive"))
        assertTrue("必须后台抽干 stdout（否则命令会卡在写满的管道上）", host.contains("dsh-term-"))
        assertTrue("插件卸载时必须关掉它名下的终端", host.contains("fun releasePlugin"))
    }

    @Test
    fun `服务代理对未声明方法要明确报错`() {
        assertTrue(
            "makeServiceProxy 对未声明方法必须抛「宿主未实现服务方法」",
            shim.contains("宿主未实现服务方法: "),
        )
        assertFalse(
            "不能再用万能桩兜住服务方法：那会把「没接」伪装成「调用成功」",
            shim.contains("terminals: anyStub()"),
        )
    }

    @Test
    fun `webServer 必须只绑回环`() {
        assertTrue(
            "进程内 HTTP 只能监听 127.0.0.1，不能对外",
            shim.contains("127.0.0.1"),
        )
        assertTrue("路由注册必须返回 disposer", shim.contains("webServer.register"))
    }

    @Test
    fun `subagent 的两个事件必须标成 wired`() {
        val wired = shim.substringAfter("const WIRED_EVENTS = [").substringBefore("];")
        assertTrue("subagent/start 已由宿主推送，应标 wired", wired.contains("subagent/start"))
        assertTrue("subagent/end 已由宿主推送，应标 wired", wired.contains("subagent/end"))
    }
}
