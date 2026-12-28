package com.mcp.wechat

import android.content.Context
import com.mcp.LogStore
import com.mcp.core.chat.ChatSession
import com.mcp.core.llm.BackendType
import com.mcp.core.prompt.PresetPromptOverride
import com.mcp.core.prompt.SystemPromptComposer
import com.mcp.core.prompt.modelFacingTools
import com.mcp.core.prompt.ptcRequestContext
import com.mcp.core.prompt.ptcStyleOf
import com.mcp.core.tool.stableToolDescriptions
import com.mcp.preset.PresetRuntime
import com.mcp.core.skill.SkillRepository
import com.mcp.deepseek.AuthPrefs
import com.mcp.chat.MessageIdSpace
import com.mcp.data.LocalStore
import com.mcp.deepseek.DeepSeekApi
import com.mcp.deepseek.MessageEvent
import com.mcp.llm.ChatMessage
import com.mcp.llm.LLMClientFactory
import com.mcp.llm.LLMConfig
import com.mcp.llm.LLMRequest
import com.mcp.llm.ToolCall
import com.mcp.llm.ToolCallFunction
import com.mcp.toolbox.ToolMessages
import com.mcp.toolbox.Toolbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.collect
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 原生 iLink 微信消息的 LLM 适配层。
 *
 * 这里不把两个后端的网络协议揉成一种：
 * - DeepSeek 继续走服务端 session + parent_message_id + 行式工具协议；
 * - OpenAI 继续走 Chat Completions + 本地 messages + 原生 function calling。
 * 微信循环只负责收发消息，具体会话和工具续聊由本类按后端分支处理。
 */
class WeixinLlmResponder(
    context: Context,
    private val auth: AuthPrefs,
    private val toolbox: Toolbox,
    /**
     * 工具调用进度回调：每次模型发起工具调用、真正执行之前调一次。
     *
     * 微信是纯文本渠道，用户看不到 App 里的「调用工具: xxx」卡片 —— 不回调的话，
     * 一段跑几十秒的工具链在聊天窗口里只有「对方正在输入…」，用户不知道它在干什么。
     * 参数是给用户看的一行标题（如「调用工具: 把最新 APK 拷到 /data/local/tmp」）。
     *
     * 默认空实现：不传就是旧行为（只回最终回复）。
     */
    private val onToolCall: suspend (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val states = ConcurrentHashMap<String, ConversationState>()
    // 提示词注入点由 `com.mcp.composition.ServiceWiring` 统一注册（`App.onCreate` 已跑过），
    // composer 每次组包现取（`PromptSeams.McpContext`）。这里曾经赋值 `mcpContextProvider`，
    // 与 ChatBridge / XposedChannelEngine 各写一份 —— 加第 6 个注入点时最容易漏的正是这种地方。
    private val promptComposer = SystemPromptComposer(
        appContext,
        SkillRepository(appContext).also { it.discover() }
    )

    /** 会话引导：用户正常聊天前必须先选择会话（聊天内数字菜单，复用会话页列表）。 */
    private val guide = WeixinConversationGuide(appContext)

    /**
     * 本渠道是否启用 PTC（**唯一判据**）。
     *
     * 微信渠道没有会话级预设，只能读全局 `PresetRuntime.current`。但必须只读这一处：
     * 提示词组包、工具折叠、直调门控三处此前各写一份 `current?.ptc == true`，
     * 已经漂过一次——提示词按普通模式教全量直调、门控按 PTC 拒绝执行（教 A 禁 A）。
     */
    private fun ptcActive(): Boolean = PresetRuntime.current?.ptc == true

    /** PTC 上下文：提示词与 SDK 段同源，避免「给了 run_code 却不给它的用法」。 */
    private fun ptcContext(): com.mcp.core.prompt.PtcRequestContext? =
        ptcRequestContext(
            tools = toolbox.all(),
            ptc = ptcActive(),
            style = ptcStyleOf(PresetPromptOverride.protocolStyle),
        )

    /** 本地落盘串行锁：多会话并发回写会话列表/消息文件时避免写坏 JSON。 */
    private val saveMutex = Mutex()

    init {
        // 工具回执方言要跟当前后端走（原生 function calling 后端不能用行式口径）。
        // 微信这条链路的工具箱是设置页另建的一份拷贝，不经会话桶，故在这里单独装解析器。
        toolbox.dispatchStyleProvider = {
            com.mcp.core.prompt.toolRepairDialect(
                auth.getBackend(),
                com.mcp.core.prompt.PresetPromptOverride.protocolStyle,
            )
        }
    }

    private class ConversationState(val backend: BackendType) {
        val mutex = Mutex()

        var deepSeekSessionId: String? = null
        var deepSeekParentMessageId: String? = null
        var deepSeekPromptInjected: Boolean = false

        val openAiMessages = ArrayList<ChatMessage>()
    }

    /**
     * 微信通道诊断日志：同时进 LogStore（App 日志页）与 files/logs/weixin.log（落盘可导出）。
     *
     * 为什么必须有文件日志：LogStore 是 200 条内存环形缓冲，而微信 getupdates 每 ~18 秒写 2 条，
     * 30 分钟就把日志页冲光了 —— 出问题时（消息没回）什么线索都留不下。
     */
    private fun wxLog(msg: String) {
        LogStore.i("Weixin", msg)
        runCatching {
            val f = java.io.File(appContext.filesDir, "logs/weixin.log")
            f.parentFile?.mkdirs()
            f.appendText(System.currentTimeMillis().toString() + " " + msg + "\n")
        }
    }

    suspend fun reply(accountId: String, fromUserId: String, rawText: String): String {
        val backend = auth.getBackend()
        val t0 = System.currentTimeMillis()
        wxLog("reply 进入: 后端=$backend 文本=${rawText.take(60)}")
        // 会话引导拦截：未选定会话时返回菜单/确认；选定后放行到对应会话线程。
        val outcome = when (val o = guide.intercept(accountId, fromUserId, rawText, backend)) {
            is WeixinConversationGuide.Outcome.Reply -> {
                wxLog("reply 被引导拦截（回菜单/确认）: ${o.text.take(60)}")
                return o.text
            }
            is WeixinConversationGuide.Outcome.Chat -> o
        }
        wxLog("reply 放行到会话 ${outcome.sessionId}（isNew=${outcome.isNew}）")
        // 选定会话后，状态按 (account, fromUser, sessionId) 隔离，切换会话即切换线程。
        // outcome.sessionId：新会话时为本地生成的 wx_ uuid；已有会话时为该会话真实的 DeepSeek 会话 id。
        // outcome.isNew：区分「开新会话」与「续已有会话」，后者需要直接续上其远端上下文。
        val stateKey = "$accountId\u0000$fromUserId\u0000${outcome.sessionId}"
        val state = states.compute(stateKey) { _, old ->
            if (old?.backend == backend) old else ConversationState(backend)
        } ?: ConversationState(backend)

        // 兜底：任何未预期异常都不能让整条回复「静默消失」——
        // 之前 handleMessage 的 try/finally 只保证 typing 收尾，异常会冒到 runOne 的
        // 「handleMessage 失败」日志里，用户在微信端什么也收不到、也不知道为什么。
        // 现在把异常转成一条可读的回复发回去，并记 ERROR 日志。
        return try {
        state.mutex.withLock {
            when (backend) {
                BackendType.DEEPSEEK_REVERSE ->
                    replyWithDeepSeek(state, rawText, outcome.isNew, outcome.sessionId)
                BackendType.OPENAI -> replyWithOpenAI(state, rawText, outcome.sessionId)
                // 微信渠道依赖后台常驻回复，而 Web 自动化必须由 WebView 前台驱动，
                // 二者不兼容：明确拒绝而不是静默失败。
                BackendType.WEB_AUTOMATION ->
                    "微信渠道暂不支持 Web 自动化后端（需前台 WebView 驱动）。请改用 OpenAI 或 DeepSeek 后端。"
                    // LiteRT 本地模型：推理期间占用大量内存与算力，与微信渠道常驻后台的需求冲突；
                    // 且模型加载需用户先交互选文件，暂不适配渠道。明确拒绝而非静默失败。
                    // MNN 本地模型：与 LiteRT 同样的理由（推理占用大、与微信常驻后台冲突），明确拒绝。
                    BackendType.MNN ->
                        "微信渠道暂不支持 MNN 本地模型后端（推理占用大，与常驻后台冲突）。请改用 OpenAI 或 DeepSeek 后端。"
                    BackendType.LITERT ->
                        "微信渠道暂不支持本地模型后端（推理资源占用高）。请改用 OpenAI 或 DeepSeek 后端。"
            }
        }
        } catch (t: Throwable) {
            wxLog("reply 抛异常: " + (t.message ?: t::class.simpleName))
            LogStore.e("Weixin", "回复失败（已转成可读错误发回）: " + (t.message ?: t::class.simpleName))
            "微信通道处理失败：" + (t.message?.take(200) ?: t::class.simpleName)
        }.also {
            wxLog("reply 返回: 长度=${it.length} 耗时=${System.currentTimeMillis() - t0}ms")
        }
    }

    private suspend fun replyWithDeepSeek(
        state: ConversationState,
        rawText: String,
        isNewSession: Boolean,
        chosenSessionId: String
    ): String {
        val token = auth.getToken()
        if (token.isNullOrEmpty()) {
            return "已收到：$rawText\n（请先在 App 设置中登录 DeepSeek，或切换到 OpenAI 后端）"
        }

        // 确定本轮使用的 DeepSeek 会话：
        // - 新会话：首次发送时 createSession 新建，并注入微信系统提示词。
        // - 已有会话：直接用其真实会话 id 续聊，并通过 getHistoryMessages 取 parent 锚点；
        //   不重复注入系统提示词（远端会话已自带上下文），让模型接着原会话继续。
        val sessionId = state.deepSeekSessionId ?: if (isNewSession) {
            // 本地新会话（wx_ 前缀）尚未在 DeepSeek 服务端创建，必须先 createSession
            // 拿到真实会话 id。失败时返回明确错误，不发送本地随机 UUID——
            // 服务端只接受真实会话 id，伪造的 UUID 会导致 "UUID parsing failed"。
            val created = runCatching { DeepSeekApi.createSession(token) }
                .getOrElse { return "创建 DeepSeek 会话失败：${it.message?.take(200) ?: it.javaClass.simpleName}。请稍后重试或切换到 OpenAI 后端。" }
            state.deepSeekSessionId = created
            created
        } else {
            // 续已有会话：必须先拿到续聊锚点（current_message_id）。
            // 拿不到却继续发，parentMessageId=null 会被服务端当成「开新分支」，
            // 模型看不到任何历史上下文 → 表现为「没有加载上下文」。
            val anchor = runCatching { DeepSeekApi.getHistoryMessages(token, chosenSessionId).first }
                .getOrNull()
            if (!anchor.isNullOrBlank()) {
                state.deepSeekSessionId = chosenSessionId
                state.deepSeekParentMessageId = anchor
                state.deepSeekPromptInjected = true
            } else {
                // 远端锚点缺失：回退本地持久化锚点（App 会话页同样用 currentMessageId 兜底）
                val local = LocalStore.loadSessions(appContext, LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE))
                    .firstOrNull { it.id == chosenSessionId }?.currentMessageId
                // 本地锚点历史上被写入过文件 id（"file-<uuid>"）。非法值不能采用——
                // 发出去会被归一化成 null，服务端开新分支，整段上下文丢失。
                if (MessageIdSpace.isValidServerId(local)) {
                    LogStore.w("Weixin", "续聊会话 $chosenSessionId：远端锚点缺失，回退本地锚点=$local")
                    state.deepSeekSessionId = chosenSessionId
                    state.deepSeekParentMessageId = local
                    state.deepSeekPromptInjected = true
                } else if (!local.isNullOrBlank()) {
                    LogStore.w("Weixin", "续聊会话 $chosenSessionId：本地锚点非法（$local），已忽略")
                } else {
                    LogStore.e("Weixin", "续聊会话 $chosenSessionId：拿不到续聊锚点，拒绝发送以免丢上下文")
                    return "无法加载会话上下文（未取到续聊锚点 current_message_id）。请稍后重试，或发送「切换会话」改用「0. 新会话」。"
                }
            }
            chosenSessionId
        }

        var prompt = if (!state.deepSeekPromptInjected) {
            state.deepSeekPromptInjected = true
            // PTC：提示词与执行门控必须是**同一个判据**（本类的 ptcActive()）。
            // 这里若仍按普通模式组包，就会出现「提示词教模型直调全量工具、
            // 调用一到达就被 PTC 门控拒掉」（§4.1 明令禁止的「教 A 禁 A」，
            // 与本仓 PTC_ONLY_RULE 自相矛盾）。
            promptComposer.composeDeepSeek(
                toolbox = toolbox,
                userText = rawText,
                ptc = ptcContext(),
            )
        } else {
            rawText
        }

        var finalReply = ""
        var lastError: Throwable? = null
        var round = 0
        // MAX_TOOL_ROUNDS = 0 表示不限制轮数（用户要求）；>0 时按上限截断
        while (MAX_TOOL_ROUNDS <= 0 || round < MAX_TOOL_ROUNDS) {
            round++
            val toolCalls = mutableListOf<MessageEvent.ToolCall>()
            val replyBuilder = StringBuilder()
            try {
                DeepSeekApi.sendMessage(
                    token = token,
                    chatSessionId = sessionId,
                    prompt = prompt,
                    thinkingEnabled = false,
                    searchEnabled = false,
                    parentMessageId = state.deepSeekParentMessageId
                ).collect { event ->
                    when (event) {
                        is MessageEvent.Content -> replyBuilder.append(event.delta)
                        is MessageEvent.Done -> if (replyBuilder.isEmpty()) replyBuilder.append(event.content)
                        // 只接受合法的 u32 消息 id；file-<uuid> 之类脏值会让下一轮丢上下文
                        is MessageEvent.MessageId ->
                            if (MessageIdSpace.isValidServerId(event.id)) state.deepSeekParentMessageId = event.id
                        is MessageEvent.ToolCall -> toolCalls += event
                        is MessageEvent.Error -> throw event.throwable
                        else -> Unit
                    }
                }
            } catch (t: Throwable) {
                lastError = t
                break
            }

            if (toolCalls.isEmpty()) {
                finalReply = replyBuilder.toString().trim()
                break
            }

            val toolResults = toolCalls.map { call ->
                notifyToolCall(call.name, call.arguments)
                val rawResult = dispatchTool(call.name, call.arguments)
                wxLog("原生微信 DeepSeek 工具调用: ${call.name} -> ${rawResult.take(120)}")
                call.id to rawResult
            }
            // 回执必须与提示词教的那套对称（§4.1）。此前恒用 lineResult：
            // 用户把协议风格选成 xml/json 时，模型被教成 DSML/JSON、却收到行式回执，
            // 下一轮它按新风格继续调用、上下文里却是另一套结果格式。
            prompt = when (PresetPromptOverride.protocolStyle) {
                PresetPromptOverride.ProtocolStyle.XML -> ToolMessages.xmlResults(toolResults)
                // JSON 是**单个信封**（{"tool_results":[...]}），不能逐条拼多个 JSON 文档。
                PresetPromptOverride.ProtocolStyle.JSON ->
                    ToolMessages.jsonResults(toolResults, toolCalls.associate { it.id to it.name })
                PresetPromptOverride.ProtocolStyle.LINE -> ToolMessages.lineResults(toolResults)
            }.trim()
        }

        if (finalReply.isNotEmpty()) {
            // 只落盘合法的续聊锚点：脏值（历史上出现过文件 id）会污染 current_message_id，
            // 下次冷启动就被当成真锚点用。非法时传 null，persistExchange 保留会话原有锚点。
            persistExchange(
                BackendType.DEEPSEEK_REVERSE, sessionId, rawText, finalReply,
                state.deepSeekParentMessageId?.takeIf { MessageIdSpace.isValidServerId(it) }
            )
            return finalReply
        }
        return when {
            lastError != null -> "DeepSeek 调用失败：${lastError.message?.take(160) ?: lastError::class.simpleName}"
            MAX_TOOL_ROUNDS > 0 && round >= MAX_TOOL_ROUNDS -> "（工具调用超过 ${MAX_TOOL_ROUNDS} 轮限制，已终止）"
            else -> "（DeepSeek 未返回回复）"
        }
    }

    private suspend fun replyWithOpenAI(
        state: ConversationState,
        rawText: String,
        sessionId: String
    ): String {
        // 首次进入该会话：从本地缓存恢复历史上下文（OpenAI 无状态，必须显式带历史，
        // 否则切换会话后模型看不到任何前文，表现为「没有加载上下文」）。
        if (state.openAiMessages.isEmpty()) {
            seedOpenAiContext(state, sessionId)
        }
        state.openAiMessages += ChatMessage(role = "user", content = rawText)

        var round = 0
        while (MAX_TOOL_ROUNDS <= 0 || round < MAX_TOOL_ROUNDS) {
            round++
            val replyBuilder = StringBuilder()
            val toolCalls = mutableListOf<ToolCall>()
            var streamError: Throwable? = null
            val request = LLMRequest(
                messages = state.openAiMessages.toList(),
                // 与主会话/子 Agent 同一份工具稳定化：MCP 参数顺序或描述里的动态日期
                // 变化会让 tools 字节抖动，微信渠道的 OpenAI 会话前缀同样会整段失配。
                tools = stableToolDescriptions(
                    modelFacingTools(toolbox.all(), ptcActive()),
                ).takeIf { it.isNotEmpty() },
                config = LLMConfig(
                    model = auth.getOpenAIModel(),
                    temperature = auth.getOpenAITemperature(),
                    maxTokens = auth.getOpenAIMaxTokens(),
                    stream = true,
                    thinkingEnabled = false
                )
            )

            try {
                LLMClientFactory.create(auth).sendMessage(request).collect { event ->
                    when (event) {
                        is MessageEvent.Content -> replyBuilder.append(event.delta)
                        is MessageEvent.Done -> if (replyBuilder.isEmpty()) replyBuilder.append(event.content)
                        is MessageEvent.ToolCall -> toolCalls += ToolCall(
                            id = event.id.ifBlank { "wx_${UUID.randomUUID()}" },
                            type = "function",
                            function = ToolCallFunction(event.name, event.arguments)
                        )
                        is MessageEvent.Error -> streamError = event.throwable
                        else -> Unit
                    }
                }
            } catch (t: Throwable) {
                streamError = t
            }

            if (streamError != null) {
                return "OpenAI 调用失败：${streamError.message?.take(160) ?: streamError::class.simpleName}"
            }

            if (toolCalls.isEmpty()) {
                val answer = replyBuilder.toString().trim()
                if (answer.isNotEmpty()) {
                    state.openAiMessages += ChatMessage(role = "assistant", content = answer)
                    persistExchange(BackendType.OPENAI, sessionId, rawText, answer)
                    return answer
                }
                return "（OpenAI 未返回回复）"
            }

            state.openAiMessages += ChatMessage(
                role = "assistant",
                toolCalls = toolCalls
            )
            for (call in toolCalls) {
                notifyToolCall(call.function.name, call.function.arguments)
                val rawResult = dispatchTool(call.function.name, call.function.arguments)
                wxLog("原生微信 OpenAI 工具调用: ${call.function.name} -> ${rawResult.take(120)}")
                state.openAiMessages += ChatMessage(
                    role = "tool",
                    content = rawResult,
                    toolCallId = call.id
                )
            }
        }
        return if (MAX_TOOL_ROUNDS > 0) "（工具调用超过 ${MAX_TOOL_ROUNDS} 轮限制，已终止）" else "（未返回回复）"
    }

    /**
     * 从本地缓存恢复该会话的历史上下文，还原成 OpenAI 无状态消息缓冲。
     * 与 App 会话页 ChatBridge.seedOpenAIMessages 保持同构：system 置顶，
     * 工具调用消息还原为 assistant(tool_calls) + tool 两段（保证 tool 消息有合法前驱）。
     */
    private fun seedOpenAiContext(state: ConversationState, sessionId: String) {
        // 与下方 tools 参数的工具折叠、dispatchTool 的直调门控同一个判据 ptcActive()：PTC 下提示词里必须带
        // 「只调 run_code + 程序内 SDK」的硬约束，否则模型只看见一个 run_code、
        // 却不知道其余工具怎么调（§4.2：原生 function calling 版不含通用协议指南，
        // 但**必须**含硬约束 + SDK 两段）。
        val system = promptComposer.composeOpenAiSystemContent(ptc = ptcContext())
        if (system.isNotBlank()) {
            state.openAiMessages += ChatMessage(role = "system", content = system)
        }
        val history = LocalStore.loadMessages(appContext, LocalStore.backendTag(BackendType.OPENAI), sessionId)
        for (h in history) {
            val tc = h.toolCall
            if (tc != null) {
                state.openAiMessages += ChatMessage(
                    role = "assistant",
                    toolCalls = listOf(
                        ToolCall(
                            id = tc.id,
                            function = ToolCallFunction(tc.name, tc.arguments)
                        )
                    )
                )
                state.openAiMessages += ChatMessage(
                    role = "tool",
                    content = ToolMessages.extractContent(tc.result),
                    toolCallId = tc.id
                )
            } else if (h.content.isNotBlank()) {
                state.openAiMessages += ChatMessage(
                    role = if (h.isUser) "user" else "assistant",
                    content = h.content
                )
            }
        }
        wxLog("OpenAI 会话 $sessionId 恢复本地历史 ${history.size} 条，上下文共 ${state.openAiMessages.size} 条")
    }

    /**
     * 把一轮微信问答「桥接」回 App 会话列表的本地缓存：登记/刷新会话，并追加用户+回复两条气泡。
     * 这是让微信聊天窗口与会话页共享同一份历史的关键——否则微信消息只回推到微信，
     * 会话页（LocalStore 文件）里看不到任何变化，表现为「没写入已有的会话文件」。
     */
    private suspend fun persistExchange(
        backend: BackendType,
        sessionId: String,
        userText: String,
        replyText: String,
        anchorMessageId: String? = null
    ) = withContext(Dispatchers.IO) {
        saveMutex.withLock {
            val tag = LocalStore.backendTag(backend)
            val now = System.currentTimeMillis() / 1000.0
            // 会话列表：已有会话刷新标题/时间/锚点，新会话登记一条
            val sessions = LocalStore.loadSessions(appContext, tag).toMutableList()
            val idx = sessions.indexOfFirst { it.id == sessionId }
            if (idx >= 0) {
                val cur = sessions[idx]
                val title = if (cur.title.isBlank()) suggestTitle(userText) else cur.title
                sessions[idx] = cur.copy(
                    title = title,
                    updatedAt = now,
                    currentMessageId = anchorMessageId ?: cur.currentMessageId
                )
            } else {
                sessions.add(
                    ChatSession(
                        id = sessionId,
                        title = suggestTitle(userText),
                        updatedAt = now,
                        currentMessageId = anchorMessageId
                    )
                )
            }
            LocalStore.saveSessions(appContext, tag, sessions)
            // 消息气泡：把用户提问与回复作为事件追加到会话日志（append-only）
            LocalStore.appendMessage(appContext, tag, sessionId, com.mcp.core.chat.ChatMessage(isUser = true, content = userText))
            LocalStore.appendMessage(appContext, tag, sessionId, com.mcp.core.chat.ChatMessage(isUser = false, content = replyText))
        }
    }

    private fun suggestTitle(text: String): String {
        val t = text.trim().replace(Regex("\\s+"), " ")
        return if (t.length <= 20) t else t.take(20) + "…"
    }

    /**
     * 工具调用进度：给用户看的一行标题，形如「调用工具: 把最新 APK 拷到 /data/local/tmp」。
     *
     * 标题口径与 App 会话页 chat.html 的 renderToolCallCard 保持一致：
     *  - run_code：取参数里的 description（模型自己写的「这段程序在做什么」），没有就退回工具名；
     *  - 其余工具：直接用工具名。
     * 回调抛错只记日志 —— 进度是锦上添花，绝不能因为它把工具调用打挂。
     */
    private suspend fun notifyToolCall(name: String, arguments: String) {
        val title = toolCallTitle(name, arguments)
        try {
            onToolCall(title)
        } catch (t: Throwable) {
            LogStore.w("Weixin", "工具进度回调失败（已忽略）: ${t.message?.take(120)}")
        }
    }


    private suspend fun dispatchTool(name: String, arguments: String): String {
        // PTC 折叠：微信链路与 App 主链路同一门控
        if (!com.mcp.core.prompt.modelDirectToolAllowed(name, ptcActive())) {
            return com.mcp.toolbox.errorResult(com.mcp.core.prompt.ptcDirectCallRejectionFor(name, auth.getBackend()))
        }
        return runCatching {
            val args = com.mcp.toolbox.parseToolArguments(arguments)
            toolbox.dispatch(name, args)
        }.getOrElse { t ->
            com.mcp.toolbox.errorResult("工具执行异常：${t.message?.take(160) ?: t::class.simpleName}")
        }
    }

    companion object {
        /**
         * 工具续聊轮数上限。**0 = 不限制**（用户要求：不限制工具调用次数）。
         *
         * 仍保留这个常量是为了给「卡死自转」留一个可选闸门：默认 0（无限），
         * 需要时改这一个数字即可，不必再动两处循环。
         */
        private const val MAX_TOOL_ROUNDS = 0

        /**
         * 生成「调用工具: xxx」标题（与 App 会话页同一口径）。
         *
         * 提到 companion 是为了让 [WeixinPushBridge]（App 会话生成进度的微信推送）复用同一口径，
         * 否则两处各写一份，App 里看到的标题和微信里看到的会不一致。
         */
        internal fun toolCallTitle(name: String, arguments: String): String {
            if (name == "run_code") {
                val desc = runCatching {
                    com.mcp.toolbox.parseToolArguments(arguments)["description"]
                        ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                }.getOrNull()?.trim()
                if (!desc.isNullOrEmpty()) return "调用工具: " + desc.take(80)
            }
            return if (name.isBlank()) "工具结果" else "调用工具: " + name
        }
    }
}
