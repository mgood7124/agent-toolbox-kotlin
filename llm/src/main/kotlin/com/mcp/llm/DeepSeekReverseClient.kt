package com.mcp.llm

import com.mcp.core.llm.BackendType
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.DeepSeekApi
import com.mcp.deepseek.MessageEvent
import kotlinx.coroutines.flow.Flow

/**
 * DeepSeek Android 逆向协议适配器：把底层 [DeepSeekApi]（零依赖 object）包装为 [LLMClient]。
 *
 * DeepSeek 走"服务端会话态"——用 sessionId + parentMessageId 在服务器侧维护上下文，
 * 因此请求体只发"最新一条 prompt"：[LLMRequest.messages] 取最后一条作为 prompt。
 */
class DeepSeekReverseClient(
    private val auth: AuthPrefs
) : LLMClient {

    override val backendType: BackendType = BackendType.DEEPSEEK_REVERSE

    override suspend fun isAuthenticated(): Boolean {
        return !auth.getToken().isNullOrEmpty()
    }

    override suspend fun sendMessage(request: LLMRequest): Flow<MessageEvent> {
        val token = auth.getToken()
            ?: throw IllegalStateException("未登录（DeepSeek 逆向协议需要 token）")
        val sessionId = request.config.sessionId
            ?: throw IllegalStateException("DeepSeek 逆向协议需要会话 ID（sessionId）")
        val prompt = request.messages.lastOrNull()?.content ?: ""
        return DeepSeekApi.sendMessage(
            token = token,
            chatSessionId = sessionId,
            prompt = prompt,
            thinkingEnabled = request.config.thinkingEnabled,
            searchEnabled = request.config.searchEnabled,
            parentMessageId = request.config.parentMessageId,
            refFileIds = request.config.refFileIds,
            jsonOnlyToolProtocol = request.config.jsonOnlyToolProtocol
        )
    }

    /**
     * 走 DeepSeek 真实的 `POST /chat/regenerate`：不重发 prompt，只用 child_message_id 定位
     * 要重生成的助手消息，服务端自行在其父节点下追加兄弟分支。
     */
    override suspend fun regenerate(request: LLMRequest, childMessageId: String): Flow<MessageEvent> {
        val token = auth.getToken()
            ?: throw IllegalStateException("未登录（DeepSeek 逆向协议需要 token）")
        val sessionId = request.config.sessionId
            ?: throw IllegalStateException("DeepSeek 逆向协议需要会话 ID（sessionId）")
        return DeepSeekApi.regenerate(
            token = token,
            chatSessionId = sessionId,
            childMessageId = childMessageId,
            thinkingEnabled = request.config.thinkingEnabled,
            searchEnabled = request.config.searchEnabled
        )
    }

    /**
     * 走 DeepSeek 真实的 `POST /chat/edit_message`：以被编辑的用户消息 id 为锚点原位分叉，
     * 而不是把新文案当成一条追加在对话末尾的普通消息。新文案取 [LLMRequest] 的最后一条。
     */
    override suspend fun editMessage(request: LLMRequest, messageId: String): Flow<MessageEvent> {
        val token = auth.getToken()
            ?: throw IllegalStateException("未登录（DeepSeek 逆向协议需要 token）")
        val sessionId = request.config.sessionId
            ?: throw IllegalStateException("DeepSeek 逆向协议需要会话 ID（sessionId）")
        return DeepSeekApi.editMessage(
            token = token,
            chatSessionId = sessionId,
            messageId = messageId,
            prompt = request.messages.lastOrNull()?.content ?: "",
            thinkingEnabled = request.config.thinkingEnabled,
            searchEnabled = request.config.searchEnabled,
            jsonOnlyToolProtocol = request.config.jsonOnlyToolProtocol
        )
    }

    override suspend fun stopStream(token: String, sessionId: String, messageId: String) {
        DeepSeekApi.stopStream(token, sessionId, messageId)
    }
}
