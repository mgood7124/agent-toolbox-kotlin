package com.mcp.ptc

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 待办 / 目标 dock 必须是「浮在输入区上沿的玻璃胶囊」，与文件队列 .attach-bar .chip、
 * 消息队列 .pending-item 同处 #composerOverlays 浮层。
 *
 * 背景：这两条曾经是 .composer-column 的流内长条，把输入框往下顶；而两个队列胶囊
 * 早已是 absolute 浮层。同一片输入区里「两个流内长条 + 两个浮层胶囊」就是两套体系。
 * 本测试锁三件事，防止改回流内或漏掉一端：
 *   1. DOM：todoBar / goalBar 必须是 #composerOverlays 的后代，且排在 pendingQueue 之前；
 *   2. 胶囊本体：玻璃画在 .todo-head / .goal-main 上（同款 12px 圆角 + 玻璃描边），
 *      容器透明、允许展开行溢出；
 *   3. 展开面板是浮层内的流内行（不是 absolute 覆盖），保证展开时整叠上推而不遮挡。
 */
class DockCapsuleFloatTest {

    private fun asset(name: String): String {
        val candidates = listOf(File("src/main/assets/$name"), File("../app/src/main/assets/$name"))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到资源 " + name)
        return f.readText().replace("\r\n", "\n")
    }

    private fun assertBoth(label: String, check: (String) -> Boolean) {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            assertTrue("$label —— $name", check(asset(name)))
        }
    }

    @Test
    fun `待办与目标 dock 必须位于浮层且排在消息队列之前`() = assertBoth("dock 在浮层内") { s ->
        val ov = s.indexOf("id=\"composerOverlays\"")
        val tb = s.indexOf("id=\"todoBar\"")
        val gb = s.indexOf("id=\"goalBar\"")
        val pq = s.indexOf("id=\"pendingQueue\"")
        ov in 0 until tb && tb < gb && gb < pq
    }

    @Test
    fun `胶囊本体用玻璃配方且容器透明`() = assertBoth("胶囊玻璃配方") { s ->
        // 玻璃画在 head/main 上：两者都带同一份 --glass-sheet 底 + 12px 圆角 + 玻璃描边
        val head = s.substring(s.indexOf(".todo-head {"), s.indexOf(".todo-head {") + 700)
        val main = s.substring(s.indexOf(".goal-main {"), s.indexOf(".goal-main {") + 700)
        val glass = "background: var(--glass-sheet);" in head && "background: var(--glass-sheet);" in main
        val radius = "border-radius: 12px;" in head && "border-radius: 12px;" in main
        val line = "border: 1px solid var(--glass-line);" in head && "border: 1px solid var(--glass-line);" in main
        // 容器不再自己画玻璃：统一规则里只剩三个下拉面板
        val unified = s.contains(".suggest-dropdown, .opt-menu, .model-switch-menu {")
        val oldRule = !s.contains(".todo-bar, .goal-bar, .suggest-dropdown, .opt-menu, .model-switch-menu {")
        glass && radius && line && unified && oldRule
    }

    @Test
    fun `展开面板是浮层流内行而非覆盖层`() = assertBoth("展开面板流内") { s ->
        val todoPanel = s.substring(s.indexOf(".todo-bar.open .todo-list {"), s.indexOf(".todo-bar.open .todo-list {") + 500)
        val goalPanel = s.substring(s.indexOf(".goal-detail {"), s.indexOf(".goal-detail {") + 500)
        // 不能再出现 absolute 覆盖（会盖住相邻胶囊、且相邻 backdrop-filter 会发虚）
        "position: absolute" !in todoPanel && "position: absolute" !in goalPanel
    }

    @Test
    fun `四类卡片前置槽位统一28px使正文起点对齐`() = assertBoth("前置槽位统一") { s ->
        // 收起态正文起点 = 内容区起点(19) + 前置槽(28) + gap(6) = 53。
        // 任务清单图标早先只占 14px → 标题从 39px 起，比附件文件名(53)靠左 14px，
        // 就是用户截图里「任务和其他卡片起始位置不一致」的根因；展开态的明细内距是
        // 另一回事（见下一条测试）。这里锁住四类前置块都用 --chip-line(28px) 槽：
        //   .attach-bar .chip img  附件缩略图（本就 28px，基准）
        //   .todo-lead             任务清单图标槽
        //   .goal-dot              目标圆点槽（圆点本身靠 ::after 画，槽 28px）
        // 并把任务/目标槽的 28px 声明钉住，防止改回 14px / 7px 裸圆点。
        val todoLead = s.substring(s.indexOf(".todo-lead {"), s.indexOf(".todo-lead {") + 400)
        val goalDot = s.substring(s.indexOf(".goal-dot {"), s.indexOf(".goal-dot {") + 400)
        val todoSlot = "flex: 0 0 var(--chip-line, 28px);" in todoLead &&
                       "width: var(--chip-line, 28px);" in todoLead
        val goalSlot = "flex: 0 0 var(--chip-line, 28px);" in goalDot &&
                       "width: var(--chip-line, 28px);" in goalDot
        // 目标圆点状态色必须迁到 ::after，否则套槽后状态色失效
        val dotAfter = s.contains(".goal-dot::after {") &&
                       s.contains(".goal-bar[data-phase=\"paused\"] .goal-dot::after {")
        todoSlot && goalSlot && dotAfter
    }

    @Test
    fun `任务与目标状态变化必须重定位浮层保证到输入框距离一致`() {
        // 手机端浮层 bottom 由 positionComposerOverlays() 实测写成像素（贴住输入框上沿）。
        // 早先只有附件变化(layoutAttachmentBar)才调它：只有任务/目标卡、从没碰过附件时，
        // bottom 停在 CSS 兜底 100%，卡片离输入框 28px，而附件触发定位后是 18px ——
        // 用户截图里「任务距离输入框的高度和附件不一致」的根因。
        // 锁住四个改变浮层高度的函数都要触发重定位。
        val s = asset("chat.html")
        fun bodyOf(sig: String): String {
            val i = s.indexOf(sig)
            assertTrue("找不到函数 $sig", i >= 0)
            // 粗略取到下一个顶层函数定义前
            val next = s.indexOf("\nfunction ", i + sig.length)
            return s.substring(i, if (next < 0) i + 3000 else next)
        }
        for (sig in listOf(
            "function setGoalOpen(open) {",
            "function applyGoalState(st) {",
            "function setTodoOpen(open) {",
            "function applyTodoState(st) {",
        )) {
            val b = bodyOf(sig)
            assertTrue("$sig 未触发浮层重定位",
                b.contains("positionComposerOverlays()"))
        }
    }

    @Test
    fun `展开明细左内距与收起标题同口径避免起始位置错位`() = assertBoth("明细与标题左对齐") { s ->
        // 展开态 .todo-bar.open / .goal-bar.open 给容器加了 1px border，内容层因此从 12→13。
        // 标题用 padding 左 6px（12+1+6=19），明细必须同样落在 19；
        // 若明细写左 10px（13+10=23），展开后圆点/正文会比标题图标和其它卡片首元素右移 4px —— 起始位置不一致。
        // 现行：任务明细用 `padding: 8px 9px 4px 6px;`（上内距略大让首行不贴标题，见该规则注释），
        // 目标明细用 `padding: 2px 10px 10px 6px;`；两处左槽都是 6px。
        val todoDetail = s.contains("padding: 8px 9px 4px 6px;")
        val goalDetail = s.contains("padding: 2px 10px 10px 6px;")
        val old = Regex("padding: 2px 10px 10px;").findAll(s).count()
        // 基线块里标题的 padding 左槽也必须是 6px
        val baseline = s.contains("padding: 5px 10px 5px 6px;")
        todoDetail && goalDetail && old == 0 && baseline
    }
}
