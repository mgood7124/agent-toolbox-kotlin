package com.mcp.core.prompt

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PTC 直调被拒时的文案：必须说清**具体拒绝原因**并给出可照抄的改法。
 *
 * 背景（真机事故）：子 Agent 直调 read 被拒后，错误只说「PTC 模式下只能直接调用
 * run_code」——模型看不到「read 本身可用、只是必须包在 run_code 里」这层区别，
 * 于是换个工具继续乱试。文案要三件事齐全：① 哪个工具被拒；② 它不是不可用；
 * ③ 按当前协议风格给出能跑的片段。
 */
class PtcDirectCallRejectionTest {

    @Test
    fun `文案点名被拒的工具并说明它不是不可用`() {
        val msg = ptcDirectCallRejection("read_file", PtcProtocolStyle.LINE)
        assertTrue("要点名被拒的工具：$msg", msg.contains("read_file"))
        assertTrue("要说明「不是不可用」：$msg", msg.contains("不是不可用"))
        assertTrue("要指向唯一入口 run_code：$msg", msg.contains("run_code"))
    }

    @Test
    fun `中文四行风格给出可照抄片段`() {
        val msg = ptcDirectCallRejection("read_file", PtcProtocolStyle.LINE)
        assertTrue("中文四行片段：$msg", msg.contains("这是调用") && msg.contains("run_code"))
        assertTrue("应给「数据」段的 JSON 对象：$msg", msg.contains("数据") && msg.contains("{\"code\""))
        assertTrue("要教程序内怎么调：$msg", msg.contains("tools.read_file"))
        assertTrue("不应再教旧行式：$msg", !msg.contains("tool_call:") && !msg.contains("<<<"))
    }

    @Test
    fun `XML 风格给 DSML invoke 片段`() {
        val msg = ptcDirectCallRejection("read_file", PtcProtocolStyle.XML)
        assertTrue("XML 片段：$msg", msg.contains("DSML"))
        assertTrue("XML 片段：$msg", msg.contains("invoke"))
        assertTrue("要教程序内怎么调：$msg", msg.contains("tools.read_file"))
    }

    @Test
    fun `JSON 风格给 JSON 调用对象片段`() {
        val msg = ptcDirectCallRejection("read_file", PtcProtocolStyle.JSON)
        assertTrue("JSON 片段：$msg", msg.contains("\"name\":\"run_code\""))
        assertTrue("要教程序内怎么调：$msg", msg.contains("tools.read_file"))
    }
}
