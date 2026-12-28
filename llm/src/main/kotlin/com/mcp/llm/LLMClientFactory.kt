package com.mcp.llm

import com.mcp.core.llm.BackendType
import com.mcp.core.service.Services
import com.mcp.deepseek.MessageEvent
import kotlinx.coroutines.flow.Flow
import com.mcp.deepseek.AuthPrefs

/**
 * LLM 客户端工厂：按当前后端选择（[com.mcp.deepseek.AuthPrefs.getBackend]）构造对应的 [LLMClient]。
 *
 * - [BackendType.DEEPSEEK_REVERSE] → [DeepSeekReverseClient]（包装现有零依赖 DeepSeekApi）。
 * - [BackendType.OPENAI]          → [OpenAIClient]（OpenAI 兼容协议）。
 * - [BackendType.WEB_AUTOMATION]  → [WebAutomationClient]（驱动网页版 AI 对话框）。
 *
 * 三个「宿主才能提供」的后端（LiteRT / MNN / Web 自动化）由 app 层注册到 [LlmSeams] 上：
 * :llm 不能反向依赖 :litert / :mnn（native 库体积大），也不能依赖 :app 的 WebBrowser。
 *
 * ## 这里为什么没有 `var xxxProvider` 了
 *
 * 改造前有三个 `@Volatile var`（`litertClientProvider` / `webAutomationDriverProvider` /
 * `mnnClientProvider`），注册点散在 ToolRuntime 工厂与 ChatBridge 的 init 里 ——
 * 换个地方初始化运行时就会漏，而漏了只表现为「切到那个后端看到一句尚未就绪」。
 * 现在取数走 [LlmSeams]，注册只在 app 的 `ServiceWiring` 一处，启动时用 `Services.verify` 校验。
 *
 * 反例（别改回去）：把 provider 取进 object 的字段缓存起来。
 * 组合根注册发生在运行时创建之后、用户切后端之前，缓存只会把「晚注册」变成永久 null。
 */
object LLMClientFactory {

    /**
     * 把设置页原始值收敛到与 AgentRunLimits 一致的 1..20。
     *
     * 不直接依赖 core 的 AgentRunLimits.resolve（那需要额外参数），这里只取它
     * 的重试维度：设置页已做 coerceIn，工厂再兜底一次防旧值 / 外部写入。
     */
    private fun resolveRetryMax(raw: Int): Int =
        if (raw < 1) 3 else raw.coerceAtMost(20)

    /**
     * 外层重试次数 → 内层（同一连接内的即时重试）次数。
     *
     * 外层与内层是串联的，两层都按设置值取就变成平方。这里让内层取一半（向上取整、
     * 至少 1），两层相乘仍在设置值的量级；用户把次数设成 1 时内层也是 1，语义不变。
     */
    private fun innerAttemptsFor(outerMax: Int): Int = ((outerMax + 1) / 2).coerceAtLeast(1)

    /**
     * 设置页「请求超时」（秒）→ 毫秒；0 或非法值回退客户端默认，上限 10 分钟。
     *
     * 下限 5 秒：再小连正常的首字节都等不到（实测中转网关要 6~10 秒才开始吐字），
     * 会把「网络慢」误判成「连接被掐」，反而制造出 unexpected end of stream 那种假象。
     */
    private fun resolveReadTimeoutMs(rawSec: Int): Int =
        if (rawSec <= 0) OpenAIClientConfig().readTimeoutMs
        else rawSec.coerceIn(5, 600) * 1000

    /** 秒 → 毫秒；与 AgentRunLimits 的 0.5..30 秒范围保持一致。 */
    private fun resolveRetryIntervalMs(rawSec: Float): Long {
        val sec = if (rawSec.isFinite() && rawSec > 0f) rawSec.coerceIn(0.5f, 30f) else 3f
        return (sec * 1000f).toLong()
    }

    fun create(auth: AuthPrefs): LLMClient {
        // 插件接管优先于一切内置后端。
        //
        // 为什么放在最前面而不是「当某个后端选到插件时」：用户装上插件模型后不该还需要
        // 去设置页把后端切成某个特定值 —— 那样「换插件 = 换模型通道」就不成立了。
        // 用户显式关掉插件（禁用插件）时 provides 撤销、这个 provider 回到 null，
        // 一切自动退回内置逻辑，不需要额外开关。
        Services.get(LlmSeams.PluginClient)?.invoke()?.let { return it }
        return when (auth.getBackend()) {
            BackendType.DEEPSEEK_REVERSE -> DeepSeekReverseClient(auth)
            BackendType.OPENAI -> OpenAIClient(
                OpenAIClientConfig(
                    apiKey = auth.getOpenAIApiKey(),
                    baseUrl = auth.getOpenAIBaseUrl(),
                    model = auth.getOpenAIModel(),
                    temperature = auth.getOpenAITemperature(),
                    maxTokens = auth.getOpenAIMaxTokens(),
                    insecureSkipVerify = auth.getOpenAIInsecureSkipVerify(),
                    reasoningEffort = auth.getOpenAIReasoningEffort(),
                    // 档案级开关：决定走 /v1/responses 还是 /v1/chat/completions。
                    useResponsesApi = auth.getOpenAIUseResponsesApi(),
                    // 档案级开关：决定本轮文档能否走 POST {baseUrl}/files。
                    enableFilesUpload = auth.getOpenAIFilesUploadEnabled(),
                    // 以设置页「Agent 运行参数」为准：次数与间隔都传进 OpenAIClient，
                    // 否则外层设 1 次、内层仍硬编码 3 次，报错会显示「已重试 3 次」。
                    //
                    // ⚠️ 内层次数 = ceil(设置值 / 2)，不是设置值本身。
                    // 这两层是**串联相乘**的：ChatBridge 外层 while 与 OpenAIClient 内层 for
                    // 读的是同一个「重试次数」设置项，两边都取 N 时最坏发出 N×N 次请求、
                    // 等待 N×N×间隔 —— 而横幅只显示「第 N/N 次」。
                    // 上游 timeout 类故障每次都要等满 readTimeout（默认 300s），
                    // 设 3 次就是 45 分钟空转。内层分一半，总算术上界仍是 N 次左右。
                    maxAttempts = innerAttemptsFor(resolveRetryMax(auth.getAgentRetryMax())),
                    retryIntervalMs = resolveRetryIntervalMs(auth.getAgentRetryIntervalSec()),
                    // 全局「请求超时」：0 = 沿用 OpenAIClientConfig 的默认值（300 秒）。
                    // 慢网关（首字节要 8~10 秒）在设置页调小到 10 秒，让卡死的连接早点失败重来。
                    readTimeoutMs = resolveReadTimeoutMs(auth.getLlmReadTimeoutSec())
                )
            )
            // 本地/网页后端：provider 已注册但返回 null = 用户没配置 → Noop 兜底（AGENTS.md §1.4 要可读错误）；
            // provider 压根没注册 = 框架没接上 → 组合根启动时 Services.verify 就该拦住，走不到这里。
            BackendType.LITERT -> Services.get(LlmSeams.LitertClient)?.invoke()
                ?: NoopLiteRtClient
            BackendType.MNN -> Services.get(LlmSeams.MnnClient)?.invoke()
                ?: NoopMnnClient
            BackendType.WEB_AUTOMATION -> WebAutomationClient(
                auth = auth,
                driver = Services.get(LlmSeams.WebAutomationDriver)?.invoke()
                    ?: NoopWebAutomationDriver,
            )
        }
    }
}

/**
 * 兜底驱动：app 未注册真实驱动时使用。
 *
 * 不抛异常、不崩溃，只返回明确的可读错误，让用户在会话里看到原因，
 * 而不是遇到一个无法定位的 NPE。
 */
object NoopWebAutomationDriver : WebAutomationDriver {
    override suspend fun ask(
        siteUrl: String,
        prompt: String,
        config: WebAutomationConfig,
        onEvent: (suspend (WebAutomationDriver.Event) -> Unit)?,
    ): WebAutomationDriver.Reply = throw IllegalStateException(
        "Web 自动化驱动尚未就绪（WebView 未初始化）。请确认已打开浏览器页面后重试。"
    )

    override suspend fun isReady(): Boolean = false
}

    
    /**
     * 兜底 LiteRT 客户端：app 未注册 provider 时使用。
     * 返回明确的可读错误，而不是让用户遇到一个无法定位的 NPE。
     */
    object NoopLiteRtClient : LLMClient {
        override val backendType = BackendType.LITERT
        override suspend fun sendMessage(request: LLMRequest): Flow<MessageEvent> =
            kotlinx.coroutines.flow.flowOf(
                MessageEvent.Error(IllegalStateException(
                    "本地模型后端尚未就绪：请在设置中导入 .litertlm 模型后重试。"
                ))
            )
        override suspend fun isAuthenticated(): Boolean = false
    }
    