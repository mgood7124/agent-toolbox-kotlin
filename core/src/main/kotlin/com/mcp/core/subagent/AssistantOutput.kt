package com.mcp.core.subagent

import com.mcp.core.session.SessionCodec
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.AssistantMessageData

/**
 * 子 Agent 最终 assistant 输出的**唯一选取口径**（照抄 deepseek-harness
 * `packages/subagent/subagent/src/assistant-output.ts`）。
 *
 * 规则：取**最后一条非空 assistant 消息**；一条都没有就退回累计的正文流；
 * 都没有则为空。选取与终态原因无关。
 *
 * 为什么必须是单点口径：后端运行结果与 `subagent/end` 携带的最后一条消息
 * 用的是同一条规则。两处各写一份，总有一处会漂移——而漂移的后果是
 * 「主控看到的结论」与「子 Agent 实际说的话」对不上。
 */
class AssistantOutputFold {
    private var message: String? = null
    private val partial = StringBuilder()

    /**
     * 折一条会话事件。
     *
     * 非空的 assistant 消息成为最终答案候选；正文流同时喂给兜底那条路。
     * 其它事件不参与。
     */
    fun push(event: SessionEvent) {
        when (event.type) {
            SessionEventTypes.ASSISTANT_MESSAGE -> {
                val text = runCatching {
                    SessionCodec.decodeOrNull<AssistantMessageData>(event.data)?.message?.content
                }.getOrNull()
                // 空内容消息（只记 usage 的那种）不覆盖此前的输出。
                if (!text.isNullOrEmpty()) message = text
                if (!text.isNullOrEmpty()) pushText(text)
            }
            SessionEventTypes.USER_MESSAGE -> Unit
            else -> Unit
        }
    }

    /**
     * 用会话事件之外的观测文本喂兜底路径。
     *
     * 没有会话事件的传输通道（外部后端的流式内容块）走这里。
     */
    fun pushText(text: String) {
        if (text.isNotEmpty()) partial.append(text)
    }

    /** 取出到目前为止选中的输出。 */
    fun collect(): String? {
        message?.let { return it }
        return partial.toString().takeIf { it.isNotEmpty() }
    }
}

/**
 * 对一整段子 Agent 自有事件套用选取规则。
 *
 * @param events 子会话自有的事件（种子或 epoch 边界之后）
 */
fun finalAssistantOutput(events: List<SessionEvent>): String? {
    val fold = AssistantOutputFold()
    for (e in events) fold.push(e)
    return fold.collect()
}
