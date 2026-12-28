package com.mcp.core.session

/**
 * 本仓认识的事件类型封闭表（照抄 deepseek-harness
 * `packages/core/session/src/known-event-types.ts`）。
 *
 * 读路径对不在表里的类型一律**拒绝解释整篇日志**，唯一例外是事件自己带
 * `SessionEvent.ignorable = true`。理由写在 [SessionEvent.ignorable]。
 *
 * 上游用「生成 + CI 校验新鲜度」维护这张表；我们只有一处写方（子 Agent 会话），
 * 所以手写即可——但**新增类型必须同时改这里**，否则写出来的东西读不回来。
 */
val KNOWN_SESSION_EVENT_TYPES: Set<String> = setOf(
    SessionEventTypes.TURN_START,
    SessionEventTypes.TURN_END,
    SessionEventTypes.ASSISTANT_MESSAGE,
    SessionEventTypes.TOOL_CALL,
    SessionEventTypes.TOOL_RESULT,
    SessionEventTypes.USER_MESSAGE,
    SessionEventTypes.AGENT_INBOX_SPLICED,
    SessionEventTypes.SUBAGENT_DESCRIPTOR,
    SessionEventTypes.SUBAGENT_PROVIDER,
    SessionEventTypes.SUBAGENT_CATALOG,
    SessionEventTypes.MODEL_SELECTION_POLICY,
    SessionEventTypes.SESSION_END,
)

/**
 * 读路径校验：这条事件能不能被解释。
 *
 * @return null 表示可解释；否则返回一条**面向人的**可读原因（AGENTS.md §1.4：不许静默失败）。
 */
fun unknownEventReason(event: SessionEvent): String? =
    if (event.type in KNOWN_SESSION_EVENT_TYPES || event.ignorable) null
    else "事件类型 '" + event.type + "' 不在本仓认识的封闭表内，且未声明 ignorable=true。" +
        "该日志多半来自更新的版本，静默跳过会重建出错误的会话，故整篇拒绝解释。" +
        "若确知这条可缺，请让写方在事件上置 ignorable=true。"
