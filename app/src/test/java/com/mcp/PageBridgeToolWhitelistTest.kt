package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 自定义页面工具白名单的**名字防漂移**测试。
 *
 * 背景：`CustomPageFragment.PageBridge.ALLOWED_TOOLS` 是一串手写的工具名，页面用
 * `AppBridge.tool(name, args)` 调工具时要靠它放行。名字写错**不会编译失败、不会运行报错**，
 * 只会在页面真的调用那一刻回一句「该工具不允许从自定义页面调用」。
 *
 * 曾经就抄错三个：`current_time`（真名 get_current_time）、`memory_search`（真名 mind_search）、
 * `todoState`（根本不是工具，是 ChatBridge 的 JS 方法名串了进来）。技能文档 README 又原样抄了一遍，
 * 两处一起错、互相印证，看着像对的。一直没暴露，因为没有任何页面真的调过它。
 *
 * 本测试钉两件事：
 *  1. 白名单里每个名字都必须能在源码里找到对应的 `tool("...")` 声明；
 *  2. 技能文档（skills/custom-page/README.md）列的那份清单必须与白名单一致。
 *
 * 用源码扫描而不是构造 ToolCatalog：ToolCatalog 需要 Android Context，跑不了纯 JVM 单测。
 * 与 BatchExecuteToolsParamTest / ToolGroupTest 同一路数——要守的是规则表本身。
 */
class PageBridgeToolWhitelistTest {

    private fun resolve(vararg rels: String): File {
        val candidates = rels.flatMap { listOf(File(it), File("../app/" + it), File("../../" + it)) }
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到 " + rels.joinToString() + "（尝试过: " + candidates.joinToString { it.path } + "）")
    }

    private val pageBridge: String by lazy {
        resolve("src/main/java/com/mcp/pages/CustomPageFragment.kt").readText().replace("\r\n", "\n")
    }

    private val skillReadme: String by lazy {
        resolve("src/main/assets/skills/custom-page/README.md").readText().replace("\r\n", "\n")
    }

    /** 声明处形如 tool("read_file")，捕获括号里的名字。 */
    private val toolDecl = Regex("""tool\("([a-z][a-z_0-9]*)"\)""")

    /** 白名单里的工具名（按出现顺序）。 */
    private fun whitelistNames(): List<String> {
        val at = pageBridge.indexOf("ALLOWED_TOOLS = setOf(")
        assertTrue("找不到 ALLOWED_TOOLS 声明（被改名或挪走了？本测试要跟着改）", at > 0)
        val end = pageBridge.indexOf(")", at)
        assertTrue("ALLOWED_TOOLS 的 setOf( 没有闭合括号", end > at)
        return Regex("""["]([a-z][a-z_0-9]*)["]""")
            .findAll(pageBridge.substring(at, end))
            .map { it.groupValues[1] }
            .toList()
    }

    /** 全仓真实声明的工具名（扫各模块 main 源码里的 tool("name")）。 */
    private fun declaredTools(): Set<String> {
        val roots = listOf(
            "src/main/java",
            "../core/src/main/kotlin",
            "../tool-compiler/src/main/kotlin",
            "../mcp-bridge/src/main/kotlin",
        ).mapNotNull { rel ->
            listOf(File(rel), File("../app/" + rel), File("../../" + rel)).firstOrNull { it.isDirectory }
        }
        assertTrue("一个模块源码目录都没找到，扫描会静默通过，测试失去意义", roots.isNotEmpty())
        val out = HashSet<String>()
        for (root in roots) {
            root.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".kt") }
                .filterNot { it.path.contains("/src/test/") }
                .forEach { f ->
                    toolDecl.findAll(f.readText()).forEach { m -> out.add(m.groupValues[1]) }
                }
        }
        return out
    }

    @Test
    fun `白名单里的每个名字都是真实存在的工具`() {
        val declared = declaredTools()
        assertTrue("工具名扫描结果过少（正则或路径不对），测试失去意义", declared.size > 50)
        val names = whitelistNames()
        assertTrue("白名单没解析出来", names.size >= 5)
        val missing = names.filterNot { it in declared }
        assertTrue(
            "白名单里有源码中不存在的工具名：" + missing +
                "。写错不会报错，只会让页面调用时回「不允许调用」——改成真实工具名。",
            missing.isEmpty(),
        )
    }

    @Test
    fun `技能文档里的白名单与代码一致`() {
        val names = whitelistNames().toSet()
        // 文档那份清单写成「// a / b / c」的注释行；只取能切成工具名的行，避免误抓普通注释。
        val documented = skillReadme.lines()
            .map { it.trim() }
            .filter { it.startsWith("//") }
            .map { it.removePrefix("//").trim() }
            .filter { it.contains(" / ") }
            .flatMap { it.split("/") }
            .map { it.trim() }
            .filter { Regex("^[a-z][a-z_0-9]*$").matches(it) }
            .toSet()
        assertTrue("文档里没找到白名单清单（README 结构变了？）", documented.isNotEmpty())
        assertEquals(
            "技能文档的工具清单与 CustomPageFragment.ALLOWED_TOOLS 不一致：" +
                "文档多出 " + (documented - names) + "，文档缺少 " + (names - documented),
            names.sorted(),
            documented.sorted(),
        )
    }
}