package com.mcp.core.chat

import kotlinx.serialization.Serializable

/** 一条可持久化的聊天消息，供 WebView 会话、工具结果和本地缓存共享。 */
@Serializable
data class ChatMessage(
    val isUser: Boolean,
    var content: String = "",
    var thinking: String = "",
    var toolCall: ToolCallData? = null,
    val id: String = "",
    val parentId: String = "",
    /** 来源（PendingMessageSource 小写名）；空串 = 用户亲手打的，老日志据此照常反序列化。
     *  模型侧注入内容本就是 user 消息，只有它能让会话记录区分「用户说的」与「机器写的」。 */
    val source: String = "",
)

/** 一次工具调用及其结果，作为聊天消息的一部分持久化。 */
@Serializable
data class ToolCallData(
    val id: String = "",
    val name: String = "",
    val arguments: String = "",
    val result: String = "",
    // 本地重放元数据，不进模型请求。旧日志无批次时仍按单条回放。
    val batchId: String = "",
    val callIndex: Int = -1,
)
