package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「切换会话停在空白页（欢迎页）」的契约回归测试（读源码做断言）。
 *
 * 病根：WebView 被系统回收渲染进程后会自行重载成空白 DOM，但**池命中路径不做任何
 * DOM 检查** —— openWindow 池命中分支只 attachWebView 就直接换入前台。
 * rescueBlankPage 原本只挂在 onPageFinished 的「非 openWindow 加载」分支上，
 * 切换会话根本走不到，于是两条导航（抽屉汉堡 / 底栏标签）都稳定复现。
 *
 * 同时它**不崩、不报错**：线程里异常被静默吞掉，日志也留不下痕迹，故这里钉死。
 */
class SessionSwitchBlankPageTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val tabs by lazy { src("src/main/java/com/mcp/Tabs.kt") }

    @Test
    fun `池命中路径必须校验 DOM 并在空时重灌`() {
        assertTrue(
            """openWindow 的池命中分支必须调 rescueBlankPage""",
            Regex("fun openWindow[\\s\\S]{0,4000}attachWebView[(]session[.]id[)]" +
                "\\s*//[^\\n]*\\n" +
                "(?:[^\\n]*\\n){0,12}?" +
                "\\s*if [(][!]isNew[)] rescueBlankPage[(]").containsMatchIn(tabs),
        );
        assertTrue(
            """rescueBlankPage 必须接住调用方已有的 session""",
            tabs.contains("private fun rescueBlankPage(view: WebView, sid: String, known: ChatSession? = null)"),
        );
        assertTrue(
            """必须把 session 传进去：restore 分支的临时 ChatSession 不在 sessions 列表里""",
            tabs.contains("rescueBlankPage(pooled, session.id, session)"),
        );
    }

    @Test
    fun `空页判定不能误伤加载中的页面`() {
        assertTrue(
            """必须区分「空」与「元素还不存在」：后者由 onPageFinished 兜底""",
            // 现行实现变量名是 rows（PAGE_STATE_PROBE_JS 返回「消息行数,-1=元素未就绪」），
            // 断言锚「未就绪早退」这一语义。
            tabs.contains("if (rows < 0) {"),
        );
        assertTrue(
            """重灌入口必须记录日志，便于确认是否触发过""",
            // 现行日志文案带了「（消息行=0）」与 probe 尾巴（LogStore.i("SESS", "页面为空（消息行=0），重灌历史 ..."））
            tabs.contains("页面为空（消息行=0），重灌历史"),
        );
    }

    @Test
    fun `历史注入失败必须留日志`() {
        assertTrue(
            """裸线程里的读盘/JSON 异常不能静默吞掉""",
            tabs.contains("OpenAI 历史注入失败"),
        );
        assertTrue(
            """读到 0 条也要留痕（此前直接跳过，排障只能靠猜）""",
            tabs.contains("OpenAI 历史为空（读到 0 条）"),
        );
    }
}
