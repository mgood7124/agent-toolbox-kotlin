package com.mcp.core.subagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 在途任务去重的**判据**测试（[SubagentManager.promptKey]）。
 *
 * 要守住的是一条真事故（2026-10-17 21:15）：子 Agent 够不着 bash、只交出半截结果，
 * 父控模型原地又委派了一次，用户在列表里看到两条几乎一样的子会话，label 只是多个「2」。
 *
 * 判据选「任务正文」而不是原来的 AgentType：类型层已下线，但正文还在，
 * 而且它才是「同一件事」的真实身份。
 */
class SubagentInflightDedupTest {

    @Test
    fun `同一段正文算出同一个指纹`() {
        val a = "请在命令行打印你好"
        assertEquals(promptKey(a), promptKey(a + "\n"))
        assertEquals(promptKey(a), promptKey("  $a  "))
    }

    @Test
    fun `换行与缩进不同也算同一件事`() {
        // 模型每次生成的换行/缩进都不一样，不压空白的话去重形同虚设。
        assertEquals(
            promptKey("第一行\n第二行\n\t第三行"),
            promptKey("第一行 第二行 第三行"),
        )
    }

    @Test
    fun `正文不同必须算出不同指纹`() {
        // 反向约束：去重不能宽到把两件真不同的活也拦下来。
        assertNotEquals(
            promptKey("打印你好"),
            promptKey("打印世界"),
        )
    }

    @Test
    fun `尾部差异不参与判同`() {
        // 长提示词尾部那点措辞差异不该让同一件事变成两件（故截前 240 字）。
        val head = "前置说明。".repeat(80)
        assertEquals(
            promptKey(head + "尾部甲"),
            promptKey(head + "尾部乙"),
        )
    }
}
