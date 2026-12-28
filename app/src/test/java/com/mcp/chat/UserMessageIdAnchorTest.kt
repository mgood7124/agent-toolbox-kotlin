package com.mcp.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「编辑重发拿不到消息 id」的契约回归测试（读源码做断言）。
 *
 * 病根：OpenAI 兼容后端的本地 id 由 nextLocalMessageId 单调分配，而**工具卡片也占号**
 * （PTC 一轮：user=k、run_code 卡片=k+1、assistant=k+2）。前端 assignMessageIds 原来靠
 * 「assistantId - 1」反推用户气泡 id —— 那只在 DeepSeek 服务端 id 空间成立。OpenAI 后端下
 * 反推出来的是**工具卡片的 id**，于是：
 *  - 编辑重发按卡片 id 定位锚点 → truncateHistoryAt 截断在卡片处 → 原提问留在上下文里；
 *  - 空回复 / 中途停止 / 出错这三条没有助手 message_id 的路径 → 用户气泡永远无锚点，
 *    编辑重发静默退回「当普通消息追加到末尾」的老路。
 *
 * 修法：新增 user_id 事件通道，用户消息入库即下发其真实本地 id；assignMessageIds 优先沿用
 * 该真值；工具卡片不再冒充助手锚点。这里把三处契约钉死，防止回退。
 */
class UserMessageIdAnchorTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val chatBridge by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }
    private val webview by lazy { src("src/main/assets/chat.html") }

    @Test
    fun `用户消息入库后立即下发真实本地 id`() {
        assertTrue(
            "ChatBridge 必须提供独立的 user_id 事件通道（message_id 的语义是助手锚点，塞 user id 会污染成对回填）",
            chatBridge.contains("""emitStream(sid, "user_id""""),
        )
        // 发送与编辑两条入口都要发：编辑重发尤其依赖它（改后提问的 id 不能等助手 message_id）
        // 现行变量名是 um（原 userMsg 改名）；断言只锁「入库后立刻下发」这一处调用。
        val sends = Regex("""emitLocalUserId[(]sid, um[.]id[)]""").findAll(chatBridge).count()
        val edits = Regex("""emitLocalUserId[(]sid, editedUserMsg[.]id[)]""").findAll(chatBridge).count()
        assertTrue("innerSendMessage 必须在用户消息入库后调用 emitLocalUserId", sends == 1)
        assertTrue("innerEditMessage 必须在改后提问入库后调用 emitLocalUserId", edits == 1)
    }

    @Test
    fun `工具卡片不再冒充助手锚点`() {
        // ask_user 的结果入库形态是工具卡片；把它的 id 当助手 message_id 下发会污染
        // ai 气泡与 st.parentMessageId，并让随后的真助手 id 只能命中「已有 id → 只推进」。
        assertFalse(
            "ask_user 工具卡片不得 emitLocalMessageId（它不是助手消息）",
            Regex("""emitLocalMessageId[(]sid, askMsg[.]id[)]""").containsMatchIn(chatBridge),
        )
        assertFalse(
            "工具结果路径不得 emitLocalMessageId（卡片不是独立树节点）",
            Regex("""emitLocalMessageId[(]sid, toolMsg[.]id[)]""").containsMatchIn(chatBridge),
        )
    }

    @Test
    fun `前端优先沿用 user_id 真值而非减一反推`() {
        assertTrue("chat.html 必须处理 user_id 事件", webview.contains("""event === "user_id""""))
        assertTrue(
            "chat.html 必须实现 assignUserMessageId（只锚定用户气泡，不动助手气泡）",
            webview.contains("function assignUserMessageId(userId)"),
        )
        assertTrue(
            "assignUserMessageId 必须已带 id 时不覆盖",
            webview.contains("""if (userEntry.id != null && userEntry.id !== "null" && userEntry.id !== "") return;"""),
        )
        assertTrue(
            "assignMessageIds 必须优先沿用 userEntry.id（真值），仅在缺失时才按 aId-1 反推",
            webview.contains("const hasUserId = userEntry.id != null"),
        )
        assertTrue("assignMessageIds 不得无条件覆写用户气泡 id", webview.contains("if (!hasUserId) {"))
    }
}
