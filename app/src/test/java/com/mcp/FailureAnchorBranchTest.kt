package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「发送失败后点继续，凭空冒出『分支 2/2』」的防回归测试。
 *
 * 根因：本轮助手气泡没拿到 message_id（出错 / 空回复 / 发送同步异常），前端 lastId
 * 仍停留在上一轮助手节点。用户接着发「继续」时，assignUserMessageId 解析出的 parentId
 * 退回上一轮助手 id —— 两条 user 成了兄弟节点，buildTree 就把它算成一条新分支，
 * 界面上出现「分支 2/2」，点右侧箭头更是直接跳到旧的那条提问。
 *
 * 正解不是随手把 lastId 置空（全新会话里 null 才合法），而是推进到「最后一条有 id 的
 * 可见消息」，本轮 user 已由 user_id 赋过 id，正好是下一轮该接的位置。
 * stopped 分支早就是这么做的（见 resolveAnchorId(true)），失败分支漏了。
 */
class FailureAnchorBranchTest {

    private fun text(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() } ?: error("找不到 " + rel)
        return f.readText().replace("\r\n", "\n")
    }

    private val mobile: String by lazy { text("src/main/assets/chat.html") }
    private val desktop: String by lazy { text("src/main/assets/chat_desktop.html") }

    /** 取一段区间：从 from 到 to 第一次出现处。 */
    private fun slice(src: String, from: String, to: String, what: String): String {
        val a = src.indexOf(from)
        assertTrue("找不到起点：" + what, a >= 0)
        val b = src.indexOf(to, a + from.length)
        assertTrue("找不到终点：" + what, b > a)
        return src.substring(a, b)
    }

    @Test
    fun `流内出错分支要把锚点推进到本轮用户消息`() {
        for ((name, src) in listOf("chat.html" to mobile, "chat_desktop.html" to desktop)) {
            val err = slice(src, "} else if (event === \"error\") {", "} else if (event === \"stopped\") {", name + " 出错分支")
            assertTrue(
                name + " 的 error 分支必须把 lastId 推进到本轮 user（否则继续一句就变成新分支）",
                err.contains("resolveAnchorId(true)") && err.contains("lastId =")
            )
            assertTrue(
                name + " 的 error 分支不得把 lastId 置空（全新会话里 null 才合法，置空会让链断开）",
                !err.contains("lastId = null")
            )
        }
    }

    @Test
    fun `发送同步异常也要复位锚点`() {
        for ((name, src) in listOf("chat.html" to mobile, "chat_desktop.html" to desktop)) {
            val fail = slice(src, "发送失败：", "// ── 停止的乐观复位", name + " 发送异常分支")
            assertTrue(
                name + " 的发送异常分支必须解析锚点",
                fail.contains("resolveAnchorId(true)")
            )
        }
    }

    @Test
    fun `错误收尾必须先摘掉 currentAi 再解析锚点`() {
        // resolveAnchorId 会跳过末尾两条（避免本轮 user 解析成它自己 → 助手自环），
        // 所以调用点必须在 currentAi 归零、死气泡清理之后。
        for ((name, src) in listOf("chat.html" to mobile, "chat_desktop.html" to desktop)) {
            val err = slice(src, "} else if (event === \"error\") {", "} else if (event === \"stopped\") {", name + " 出错分支")
            val purgeAt = err.indexOf("purgeDeadMessages()")
            val anchorAt = err.indexOf("resolveAnchorId(true)")
            assertTrue(name + " 应在清理死气泡之后再解析锚点", purgeAt in 0 until anchorAt)
            assertTrue(name + " 解析锚点前 currentAi 必须已归零", err.indexOf("currentAi = null") in 0 until anchorAt)
        }
    }
}
