package com.mcp.agent

import com.mcp.core.chat.PendingMessageSource

/**
 * 通知入 Inbox 的进程级接缝（对齐 deepseek-harness 的 agent.inject/followup）。
 *
 * 为什么放在 :app 的 com.mcp.agent 包而不是 :core：
 * 这里描述的是「本 App 的 Agent 运行时要把完成通知交给会话收件箱」，
 * 真实实现由 ChatBridge（会话层）注册；下层 AgentResultInbox 只认识这个接口，
 * 不反向依赖 ChatBridge，符合 AGENTS.md §1.3。
 *
 * 参数与 harness 的 source.kind/form/summary 对齐：
 * - target = next-step 表示 inject（忙时，当前轮下一步消费）；
 * - target = next-turn 表示 followup（闲时，入队并唤醒）。
 */
fun interface NotificationInboxSink {
    fun enqueue(
        sessionId: String,
        text: String,
        source: PendingMessageSource,
        summary: String,
        originId: String,
        notify: Boolean,
    )
}
