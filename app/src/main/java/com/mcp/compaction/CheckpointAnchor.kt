package com.mcp.compaction

import com.mcp.core.chat.ChatMessage
import com.mcp.llm.ChatMessage as WireMessage

/** 把压缩后的第一条保留消息映射到历史。检查点自身的摘要和承接语没有历史 id。 */
internal object CheckpointAnchor {
    fun locate(history: List<ChatMessage>, messages: List<WireMessage>, retainedCount: Int): ChatMessage? {
        if (retainedCount !in 1..messages.size) return null
        val first = messages[messages.size - retainedCount]
        val calls = first.toolCalls.orEmpty()
        if (calls.isEmpty()) {
            val id = first.localId?.takeIf { it.isNotBlank() } ?: return null
            if (first.role != "user" && first.role != "assistant") return null
            return history.singleOrNull { it.id == id }?.takeIf {
                it.toolCall == null && it.isUser == (first.role == "user") && it.parentId.isNotBlank()
            }
        }
        // 模型看到一批调用，历史按完成时间落多张卡，恢复必须从最早那张开始。
        if (first.role != "assistant") return null
        val ids = calls.map { it.id }.toSet()
        if (ids.size != calls.size || ids.any { it.isBlank() }) return null
        val cards = history.filter { it.toolCall?.id in ids }
        if (cards.size != ids.size || cards.map { it.toolCall!!.id }.toSet() != ids) return null
        val batch = cards.first().toolCall!!.batchId
        if (cards.size > 1 && batch.isBlank()) return null
        if (cards.any { it.toolCall!!.batchId != batch }) return null
        if (batch.isNotBlank() && history.count { it.toolCall?.batchId == batch } != cards.size) return null
        if (cards.zipWithNext().any { (a, b) -> b.parentId != a.id }) return null
        return cards.first().takeIf { it.id.isNotBlank() && it.parentId.isNotBlank() }
    }
}
