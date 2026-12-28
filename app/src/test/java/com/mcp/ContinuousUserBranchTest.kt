package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「连续两条 user 被渲染成『分支 2/2』」与「编辑重发没有编辑器」的防回归测试。
 *
 * 两个问题的共同根因是**前端与落盘的父子链口径不一致**：
 *
 * 1. `recomputeVisibility` 末尾把续聊锚点（lastId）只在 **assistant** 上推进。用户
 *    「发送 → 立刻停止（一个字都没出）→ 再发送」时这一轮没有 assistant，锚点于是
 *    退回到上一条 ai —— 下一条 user 与该条 user 变成**同父兄弟**，turnsOf 判出 2 轮，
 *    界面凭空冒出分支器。而后端 addToHistory 是「接在历史末条之后」，落盘是 user→user
 *    的父子链。前端按兄弟渲染、后端按父子存盘，越用越错位。
 *
 * 2. 反向的坑：`turnsOf` 只看**直接子节点**，编辑重发产生的 assistant 是「孙子」
 *    （挂在各自 user 下面）。曾试图用 `turns.every { 无 assistant }` 来豁免连续 user，
 *    结果把编辑重发也一并豁免掉了 —— 分支器彻底消失。判据必须保持「同父多轮即分支」。
 *
 * 3. `doEditResend` 在 busy 时静默 `return`，`showEditBar` 的 DOM 插入也没有保护：
 *    任一失败都表现为「点了编辑重发没有编辑器」，且日志里什么都没有。
 */
class ContinuousUserBranchTest {

    private fun text(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() } ?: error("找不到 " + rel)
        return f.readText().replace("\r\n", "\n")
    }

    private val assets: List<Pair<String, String>> by lazy {
        listOf("chat.html" to text("src/main/assets/chat.html"), "chat_desktop.html" to text("src/main/assets/chat_desktop.html"))
    }

    private fun slice(src: String, from: String, to: String, what: String): String {
        val a = src.indexOf(from)
        assertTrue("找不到起点：" + what, a >= 0)
        val b = src.indexOf(to, a + from.length)
        assertTrue("找不到终点：" + what, b > a)
        return src.substring(a, b)
    }

    @Test
    fun `续聊锚点必须跟随最后一条可见消息而不限角色`() {
        for ((name, src) in assets) {
            val seg = slice(src, "续聊锚点跟随可见分支", "renderSwitchers(childrenOf)", name + " 锚点推进段")
            assertTrue(
                name + " 锚点循环不得只认 assistant —— 停止时该轮没有 assistant，",
                !seg.contains("m.role !== \"ai\"")
            )
            assertTrue(
                name + " 锚点循环必须仍然跳过 dead / 无 id 的消息",
                seg.contains("if (m.dead || m.id == null) continue;")
            )
        }
    }

    @Test
    fun `分支判据保持同父多轮即分支`() {
        for ((name, src) in assets) {
            assertFalse(
                name + " 不得再用 turns.every(!assistant) 豁免 —— 编辑重发的 assistant 是孙子节点，会被一并豁免掉",
                src.contains("turns.every((t) => !t.assistant)")
            )
            // visitChildren 是 recomputeVisibility 内部的嵌套函数，整段一起取。
            val vis = slice(src, "function recomputeVisibility", "function renderSwitchers", name + " 可见性判定")
            assertTrue(name + " 可见性判定应以 turns.length <= 1 为准", vis.contains("turns.length <= 1"))
            val sw = slice(src, "function renderSwitchers", "function ", name + " 切换器判定")
            assertTrue(name + " 切换器判定应以 turns.length <= 1 为准", sw.contains("turns.length <= 1"))
        }
    }

    @Test
    fun `编辑重发在忙时必须有提示而不是静默返回`() {
        for ((name, src) in assets) {
            val fn = slice(src, "function doEditResend(entry)", "// T5：从当前消息分叉出新会话", name + " doEditResend")
            assertFalse(name + " 不得再写静默的 if (busy) return;", fn.contains("if (busy) return;"))
            assertTrue(name + " busy 分支必须提示用户", fn.contains("请等待当前回复结束后再编辑重发"))
            assertTrue(name + " 正文为空时必须从气泡兜底取文本", fn.contains("entry.el.textContent"))
        }
    }

    @Test
    fun `编辑条渲染失败要留下日志与提示`() {
        for ((name, src) in assets) {
            val fn = slice(src, "function showEditBar(text)", "function cancelEdit()", name + " showEditBar")
            assertTrue(name + " 编辑条渲染必须包 try/catch", fn.contains("catch (e)"))
            assertTrue(name + " 失败要写 jsLog 便于真机排查", fn.contains("编辑条渲染失败"))
            assertTrue(name + " 失败要 toast 告知用户", fn.contains("toast("))
        }
    }
}
