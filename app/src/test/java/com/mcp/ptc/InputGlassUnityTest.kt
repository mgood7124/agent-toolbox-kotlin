package com.mcp.ptc

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 输入区「玻璃语言」的静态契约。
 *
 * 这段样式踩过三次坑，单靠肉眼看不出来：
 *  1. 任务条 / 目标条 / 斜杠命令面板 / 两个菜单各写各的材质（实色 --panel + 14px 或 10px
 *     圆角 + 黑投影），和附件胶囊、排队消息胶囊并排出现时是三套视觉语言。
 *  2. --glass-sheet 本身已经是「渐变 + 颜色」两层，再拼一层 --glass-veil 会让
 *     background 简写语法非法，整条声明被浏览器丢弃 —— 表现为背景全透。
 *  3. #composer 的背景一度写成字面量 rgba(255,255,255,.92)，[data-theme="dark"]
 *     覆盖不到媒体查询里的字面量：强制深色 + 系统浅色时底板是白的，流内的
 *     任务条 / 目标条透出白块，文字几乎看不清。
 */
class InputGlassUnityTest {

    // Gradle 跑 app 模块单测时 cwd 是 app/，所以路径要先找相对本模块的候选
    private fun asset(rel: String): File {
        val candidates = listOf(File(rel), File("../app/" + rel), File("../" + rel))
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到资源 $rel（尝试过: ${candidates.joinToString { it.path }}）")
    }

    private val pages = listOf(
        "src/main/assets/chat.html" to "chat.html",
        "src/main/assets/chat_desktop.html" to "chat_desktop.html"
    )

    @Test
    fun `all input chrome shares one glass recipe`() {
        pages.forEach { (path, name) ->
            val src = asset(path).readText()
            // 现行：三个下拉面板共用一条玻璃配方（任务/目标胶囊各自画在 .todo-head / .goal-main 上，
            // 不再与下拉面板同组 —— 见 DockCapsuleFloatTest）。
            val shared = ".suggest-dropdown, .opt-menu, .model-switch-menu {"
            assertTrue("$name 缺少统一的玻璃选择器组", src.contains(shared))
            // 背景必须就是 .attach-bar .chip 那一行；多拼一层颜色会让声明失效
            val block = src.substring(src.indexOf(shared))
                .substringBefore("\n  }")
            assertTrue("$name 玻璃容器没有复用 --glass-sheet", block.contains("background: var(--glass-sheet);"))
            assertTrue("$name 玻璃容器不该有投影", !block.contains("box-shadow: 0"))
            assertTrue("$name 不该再给玻璃容器拼第二层颜色", !block.contains("var(--glass-veil)"))
        }
    }

    @Test
    fun `in-flow glass containers do not create backdrop layers`() {
        pages.forEach { (path, name) ->
            val src = asset(path).readText()
            // 现行：三个下拉面板是浮层（覆盖在聊天内容之上），**必须**开模糊；
            // 「流内容器不开 backdrop-filter」指的是展开态的 .todo-head / .goal-main 等
            // 流内行（相邻合成层会白块）—— 它们展开态要 backdrop-filter: none。
            val shared = ".suggest-dropdown, .opt-menu, .model-switch-menu {"
            assertTrue("$name 缺少统一的玻璃选择器组", src.contains(shared))
            val block = src.substring(src.indexOf(shared)).substringBefore("\n  }")
            // 模糊不在同一条规则里，而是紧随其后的多行选择器块（换行 + 两空格缩进）。
            val blurBlock = ".suggest-dropdown,\n  .opt-menu,\n  .model-switch-menu {"
            assertTrue(
                "$name 下拉面板（浮层）应开背景模糊",
                src.contains("backdrop-filter: blur(22px) saturate(180%);") &&
                    src.contains(blurBlock)
            )
            for (rule in listOf(".todo-bar.open .todo-head {", ".goal-bar.open .goal-main {")) {
                val i = src.indexOf(rule)
                assertTrue("$name 缺少 $rule", i >= 0)
                val b = src.substring(i, src.indexOf("\n  }", i))
                assertTrue("$name 展开态 $rule 必须关掉 backdrop-filter（相邻合成层会白块）", b.contains("backdrop-filter: none;"))
            }
        }
    }

    @Test
    fun `composer background is a theme variable in all four theme blocks`() {
        pages.forEach { (path, name) ->
            val src = asset(path).readText()
            // :root / 系统浅色 / 显式浅色 / 显式深色，各一份
            assertTrue(
                "$name --composer-bg 必须定义四份（深浅各两套作用域），实际 ${src.split("--composer-bg:").size - 1}",
                src.split("--composer-bg:").size - 1 == 4
            )
            assertTrue("$name #composer 必须走变量而不是字面量", src.contains("background: var(--composer-bg);"))
            assertTrue(
                "$name 浅色 #composer 规则也必须走变量",
                !src.contains("#composer { background: rgba(255, 255, 255, 0.92);")
            )
        }
    }

    @Test
    fun `send button keeps glass edge and three states`() {
        pages.forEach { (path, name) ->
            val src = asset(path).readText()
            assertTrue("$name 发送按钮缺少玻璃描边", src.contains("border: 1px solid var(--glass-line);\n    border-radius: 50%;"))
            assertTrue("$name 发送按钮光斑应收窄成短柔光", src.contains("inset: -2px") || src.contains("inset: -3px"))
            for (mode in listOf("stop", "stopping", "readonly")) {
                assertTrue("$name 缺少 $mode 态", src.contains("button.send[data-mode=\"$mode\"]"))
            }
            // 图标态仍靠 data-mode 驱动；一旦有人写回 textContent，图标会被整段替换掉
            assertTrue("$name 发送按钮不该再用 textContent 切文案", !src.contains("sendBtn.textContent"))
        }
    }
}
