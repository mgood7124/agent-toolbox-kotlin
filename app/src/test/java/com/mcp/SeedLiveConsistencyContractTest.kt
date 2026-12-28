package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 重启 seed 与 live 请求的边界一致性契约（防止前缀从这些消息处断开）。 */
class SeedLiveConsistencyContractTest {

    private fun bridge(): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (rel in listOf(
                "app/src/main/java/com/mcp/ChatBridge.kt",
                "src/main/java/com/mcp/ChatBridge.kt",
            )) {
                val f = File(base, rel)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到 ChatBridge.kt")
    }

    @Test
    fun `ask_user 历史卡要沿用原始 tool_call 参数`() {
        val src = bridge()
        assertTrue(src.contains("val originalCall = st.pendingToolMeta[callId]"))
        assertTrue(src.contains("originalCall?.copy(result = toolResult)"))
        assertTrue(src.contains("thinking = if (askCall.callIndex == 0) st.pendingToolReasoning else \"\""))
    }

    @Test
    fun `read_image 附图标记与 seed 一致`() {
        val src = bridge()
        assertTrue(src.contains("_vision_stamps_"))
        assertTrue(src.contains("withVisionAttachment(rawContent, toolName)"))
        assertTrue(src.contains("recordVisionAttachmentStamps(sid, visionStamp.attachments)"))
    }

    @Test
    fun `被拒工具调用历史卡与 live 结果一致`() {
        val src = bridge()
        assertTrue(src.contains("recordRejectedToolHistory(st, streamSid, rejectedCall, warning)"))
        assertTrue(
            "live 批次必须用落历史后的工具卡 id（uniqueToolCallId 可能改名 X-rN）",
            src.contains("val storedCall = recordRejectedToolHistory(st, streamSid, rejectedCall, warning)"),
        )
        assertTrue(src.contains("st.rejectedToolCalls.add(storedCall)"))
        assertTrue(src.contains("st.rejectedToolResults.add(storedCall.id to warning)"))
        assertTrue(src.contains("toolCall = call.copy(result = warning)"))
        assertTrue(
            "被拒首卡要快照本轮流思考，与 continueOpenAI / seed 的 assistant reasoning 同源",
            src.contains("st.pendingToolReasoning = StreamTaskManager.get(sid)?.lastThinking ?: \"\""),
        )
        assertTrue(
            "被拒卡必须同步落盘（顺序与父子链一致、tag 在调用当刻取）",
            src.contains("LocalStore.appendMessage(context, tag, sid, stored)"),
        )
        assertTrue(
            "同批同 id 重复被拒只能落一次卡",
            // 2026-12 起：去重键是**原始 id**（originalId）—— 落历史时 id 可能被
            // uniqueToolCallId 改名（X-rN），用改名后的 id 去重会漏掉「同批同 id 再拒一次」。
            src.contains("rejectedThisTurn.add(originalId)"),
        )
    }
}
