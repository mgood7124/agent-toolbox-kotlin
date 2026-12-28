package com.mcp

import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ToolCallData
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction

/** 工具并行完成的顺序与模型发出调用的顺序无关。只在选中分支、检查点之后的连续批次内排序。 */
internal object ToolBatchReplay {
    fun calls(batch: List<ToolCallData>, resolve: (String) -> String): List<ToolCall> = batch.map {
        ToolCall(it.id, "function", ToolCallFunction(it.name, resolve(it.arguments)))
    }

    fun batches(history: List<ChatMessage>): Sequence<List<ChatMessage>> = sequence {
        var start = 0
        while (start < history.size) {
            val id = history[start].toolCall?.batchId.orEmpty()
            var end = start + 1
            if (id.isNotBlank()) {
                while (end < history.size && history[end].toolCall?.batchId == id) end++
            }
            val group = history.subList(start, end)
            if (group.size == 1) {
                yield(group)
            } else {
                val ordered = group.sortedBy { it.toolCall!!.callIndex }
                // 缺项、重复 id 或旧日志不能猜批次，沿用单条回放，不合成或丢弃结果。
                if (ordered.indices.all { ordered[it].toolCall!!.callIndex == it } &&
                    ordered.map { it.toolCall!!.id }.toSet().size == ordered.size
                ) yield(ordered) else for (entry in group) yield(listOf(entry))
            }
            start = end
        }
    }
}
