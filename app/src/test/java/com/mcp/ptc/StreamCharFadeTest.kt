package com.mcp.ptc

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 流式「出字动画」契约（2026-12 用户要求：逐字错峰淡入，光标沿用现有实现）。
 *
 * 要求来自用户给的 demo：每个新到的字符 opacity 0→1、blur 3px→0、上移 4px→0，
 * 相邻字符错峰 28ms。要点是**只给这一帧新增的字套动画**，已显示的 DOM 一个字都不动
 * （每帧整段重绘再重播动画 = 屏闪 / 来回抽搐）。
 *
 * 两条历史教训（都锁在这里）：
 *  1. 追加目标不能要求 `<p>` 无子元素：marked 的 `<br>`（breaks:true）/`<strong>`/列表
 *     一出现就永远走整段重渲染 → 动画「一阵一阵」；
 *  2. 不能按「旧/新显示文本」做重叠来给重渲染补动画：markdown 改写显示文本（加粗标记消失、
 *     `<br>`、列表序号、块间空白）会让重叠失配 → 把整段旧字重播成「来回抽搐」。已撤掉。
 */
class StreamCharFadeTest {

    private fun asset(name: String): String {
        val candidates = listOf(File("src/main/assets/$name"), File("../app/src/main/assets/$name"))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到资源 " + name)
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `两个前端都有逐字淡入的样式`() {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val src = asset(name)
            assertTrue("$name 缺少 .ch-in 样式", src.contains(".bubble .content .ch-in"))
            assertTrue("$name 缺少 charIn 关键帧", src.contains("@keyframes charIn"))
            assertTrue("$name 淡入动画要有 opacity/blur/translateY 起手",
                src.contains("opacity: 0") && src.contains("filter: blur(3px)") &&
                    src.contains("transform: translateY(4px)"))
            assertTrue("$name 要尊重 prefers-reduced-motion", src.contains("prefers-reduced-motion"))
        }
    }

    @Test
    fun `只对增量追加的字套动画 已显示的 DOM 不动`() {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val src = asset(name)
            assertTrue("$name 要有 appendStreamChars", src.contains("function appendStreamChars(el, text)"))
            assertTrue("$name 增量路径要调用 appendStreamChars", src.contains("appendStreamChars(lastEl, added)"))
            assertTrue("$name 增量判据要用 streamAppendTarget", src.contains("streamAppendTarget(st.tailEl)"))
            // 不能再要求 <p> 无子元素（marked 的 <br>/<strong>/列表会让它永远为 false）。
            assertTrue("$name 不能再用 children.length === 0 作增量判据",
                !src.contains("lastEl.children.length === 0 && lastEl.textContent.length > 0"))
            // 不能再按旧/新显示文本重叠补动画（markdown 改写文本会失配 → 来回抽搐）。
            assertTrue("$name 不能再有 animateRerenderedTail（会失配重播旧字）",
                !src.contains("animateRerenderedTail"))
            assertTrue("$name 不能再有 isStreamCharP 旧判据", !src.contains("isStreamCharP"))
        }
    }

    @Test
    fun `换行后的文字仍能追加 但不能吞掉 br`() {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val src = asset(name)
            assertTrue("$name 追加目标要允许 br 等行内子元素",
                src.contains("_INLINE_CHILD") && src.contains("BR|STRONG|EM|CODE|A|SPAN"))
            assertTrue("$name 追加目标要能钻进列表/引用到最后一个叶子块",
                src.contains("t === 'UL' || t === 'OL' || t === 'BLOCKQUOTE'"))
            // marked（breaks:true）只在 \n 后还有文字时才产 <br>：尾随换行必须先重渲染。
            assertTrue("$name 尾随换行时不能增量追加（否则 <br> 丢失）",
                src.contains("const pendingBreak = /[\\n\\r]$/.test(prevTail);"))
            assertTrue("$name pendingBreak 要参与 canAppend",
                src.contains("!structural && !pendingBreak && lastEl != null"))
        }
    }

    @Test
    fun `动画播完合并回文本节点 不动 br 和 strong`() {
        for (name in listOf("chat.html", "chat_desktop.html")) {
            val src = asset(name)
            assertTrue("$name 要有 coalesceStreamChars", src.contains("function coalesceStreamChars(p)"))
            assertTrue("$name 追加后要排合并定时器", src.contains("el._charTimer = setTimeout"))
            // 只合并「连续的 .ch-in span」，不能整个 textContent 覆盖（会把 br/strong 抹平）。
            assertTrue("$name 合并要按连续 span 段进行", src.contains("flushCharRun"))
            assertTrue("$name 合并不能吞掉别的节点",
                src.contains("n.nodeType === 1 && n.classList && n.classList.contains('ch-in')"))
        }
    }
}
