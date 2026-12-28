package com.mcp.llm

/**
 * 思考参数（开/关 + 强度）的**单一事实源**。
 *
 * ## 为什么需要按供应商分流
 *
 * 「开关思考」在各家协议里的**字段形态完全不同**，而且同一家换个协议（Chat Completions /
 * Responses）也会换一套。硬凑成一种写法必然有一半平台失效——此前就踩过：
 * 统一发 `reasoning:{"effort":"none"}` 后，只认顶层标量的端点把思考灌进了正文。
 *
 * ## 关闭思考
 *
 * | 平台 / 模型系列                          | 写法                                  |
 * |------------------------------------------|---------------------------------------|
 * | DeepSeek（OpenAI 格式 / Chat Completions）| `thinking:{"type":"disabled"}`        |
 * | DeepSeek（Responses API）                 | `reasoning:{"effort":"none"}`         |
 * | 阿里云百炼 / Qwen                          | `enable_thinking: false`（顶层）      |
 * | Claude（Sonnet 5 等支持关闭的型号）        | `thinking:{"type":"disabled"}`        |
 * | 硅基流动 SiliconFlow                       | `enable_thinking: false`（顶层）      |
 * | 火山方舟                                   | `thinking:{"type":"disabled"}`        |
 * | 其余（OpenAI 官方 / 兼容网关 / mimo）      | `reasoning_effort:"none"`（顶层标量） |
 *
 * ## 启用思考
 *
 * | 平台 / 模型系列                | 写法                                        | 备注 |
 * |--------------------------------|---------------------------------------------|------|
 * | DeepSeek（OpenAI 格式）         | `thinking:{"type":"enabled"}`               | 默认就开启，effort 默认 high |
 * | DeepSeek（Responses API）       | `reasoning:{"effort":"low"}`                | 用 low/high/max 表示开启，none 才是关闭 |
 * | 阿里云百炼 (Qwen)               | `enable_thinking: true`                     | 非标准参数，Python SDK 需放 extra_body |
 * | 硅基流动                        | `enable_thinking: true`                     | 适用于大多数推理模型 |
 * | 火山方舟                        | `thinking:{"type":"enabled"}`               | enabled 强制开启 |
 * | OpenAI 原生推理模型（Responses）| `reasoning:{"effort":"low"}`（或 medium/high）| Responses API 写法，effort 调强度 |
 *
 * ## 未知供应商 / 通用兜底
 *
 * 放眼全部供应商，**没有一个字段能通吃所有模型**。但若必须挑一个「相对最通用」的
 * 关闭思考写法，是顶层标量 `reasoning_effort: "none"`：OpenAI 官方、绝大多数
 * OpenAI 兼容网关、小米 mimo 都认它。
 *
 * 所以 [plan] 走**三级降级**（配合 [com.mcp.llm.OpenAIClient] 的运行时状态）：
 *
 *  1. 端点专属写法（上面两张表）；
 *  2. 被服务端判为非法字段/取值 → 退到通用写法 `reasoning_effort: "none"`；
 *  3. 连通用写法也被拒 → 一个思考字段都不发。
 *
 * 未识别的 baseUrl 一律落到 [Endpoint.COMPAT_GATEWAY]，直接用第 1 级里的通用写法。
 *
 * 注意 OpenAI 原生推理模型走 **Chat Completions** 时用的是顶层标量 `reasoning_effort`；
 * `reasoning:{effort}` 是 **Responses API** 的写法。本项目 [OpenAIClient] 默认走
 * `/chat/completions`，所以 [Endpoint.OPENAI_OFFICIAL] 发标量；baseUrl 带 `/responses`
 * 时 classify 会判成 [Endpoint.RESPONSES_API]，改发对象。
 *
 * ## 档位归一化
 *
 * 本地存的是 low/medium/high/xhigh 四档；部分平台只认 low/high/max 三档，
 * 由 [responsesEffort] 把 xhigh 映射成 max，避免把非法枚举打到服务端。
 *
 * 纯 Kotlin、无 Android 依赖，可直接跑 JVM 单测。
 */
object ReasoningEffort {

    /** 枚举里表示「关闭思考」的值。 */
    const val NONE = "none"

    /** 默认档位。 */
    const val DEFAULT_LEVEL = "high"

    /**
     * 用户可选档位（设置页 UI 与之严格一致）。
     *
     * 刻意**不含** none/minimal/max：none 是「开不开思考」（由聊天页开关控制，不是档位），
     * minimal 与 max 是历史/外部配置里的值，读配置时由 [normalizeStored] 归一化进来。
     * 4 档也正好是 SenseNova 等兼容网关的枚举上限（low/medium/high/xhigh）。
     */
    val LEVELS: List<String> = listOf("low", "medium", "high", "xhigh")

    /**
     * 配置值归一化：把外部/历史值收敛进 [LEVELS]，保证存进档案的一定是合法档。
     *
     * 纯兼容处理，**不是**能力降级：max→xhigh、minimal→low 是因为老网关不认这两个值
     * （发出去直接 400：`field ReasoningEffort invalid, should be one of:
     * low, medium, high, xhigh, none`）。真要按端点发不同值由 [plan] 负责。
     */
    fun normalizeStored(raw: String?): String {
        val v = raw?.trim()?.lowercase() ?: return DEFAULT_LEVEL
        return when (v) {
            "low", "medium", "high", "xhigh" -> v
            "max" -> "xhigh"               // 旧版最高档，多数网关不认
            "minimal" -> "low"          // 低一档的等价物
            // none 是「关思考」，不是档位：存进档案没有意义，落到默认档
            else -> DEFAULT_LEVEL
        }
    }

    /**
     * 下发端点分类。判定只看 baseUrl/model，不看配置。
     *
     * 各家「关闭思考」的字段写法并不统一（见下表），且**同一 host 下不同模型也可能不同口径**
     * （如商汤网关同时代理 sensenova 与 glm-5.x），所以顺序判定很关键，见 [classify]。
     *
     * | 平台 / 模型系列                   | 关闭思考的写法                      |
     * |-----------------------------------|-------------------------------------|
     * | DeepSeek（Chat Completions）       | thinking:{"type":"disabled"}        |
     * | DeepSeek（Responses API）          | reasoning:{"effort":"none"}         |
     * | 阿里云 Qwen / 百炼                 | enable_thinking:false（顶层）       |
     * | Claude（Sonnet 5 等）              | thinking:{"type":"disabled"}        |
     * | 硅基流动 SiliconFlow               | enable_thinking:false（顶层）       |
     * | 火山方舟 Managed Agents            | model.thinking:"disabled"           |
     * | 其余（OpenAI 官方 / 兼容网关 / mimo）| reasoning_effort:"none"（顶层标量） |
     */
    enum class Endpoint {
        /** api.openai.com 官方推理模型（o 系列 / gpt-5 等）：枚举最全，含 none。 */
        OPENAI_OFFICIAL,

        /** OpenRouter：标准 reasoning 对象形态（reasoning:{effort}）。 */
        OPENROUTER,

        /**
         * DeepSeek 官方（Chat Completions 格式）：私有 thinking:{"type":"disabled"}。
         *
         * 档位只有 low/high（没有 none）——关闭时靠 thinking.type，**不发** reasoning_effort=none，
         * 发了必 400。
         */
        DEEPSEEK_OFFICIAL,

        /**
         * Responses API（OpenAI / DeepSeek 等）：对象形态 reasoning:{"effort": ...}。
         *
         * 关闭：effort="none"；开启：low / medium / high / **max**（最高档在本地配置里叫 xhigh）。
         *
         * 与 Chat Completions 是**两套协议**：那边用顶层标量 reasoning_effort（或各家的私有
         * thinking 对象），这边才用 reasoning 对象。别混用，发错会被拒或静默忽略。
         */
        RESPONSES_API,

        /** 其它 OpenAI 兼容网关（vLLM / Ollama / 公司网关…）：顶层标量 reasoning_effort。 */
        COMPAT_GATEWAY,

        /**
         * 阿里云百炼 / Qwen（DashScope 兼容模式与官方 API）。
         *
         * 关思考用**非标准**顶层布尔 enable_thinking=false（官方 SDK 里叫 extra_body，
         * HTTP 直调就放请求体顶层）。它同时**不认** reasoning_effort=none，
         * 所以必须单独分类，否则关思考会退化成「发了个服务端看不懂的 none」。
         */
        QWEN_DASHSCOPE,

        /** 硅基流动 SiliconFlow：与 Qwen 同口径，关思考用顶层 enable_thinking=false。 */
        SILICONFLOW,

        /** 火山方舟 Managed Agents：model.thinking 取 enabled / disabled / auto。 */
        VOLC_ARK,

        /**
         * Claude（Sonnet 5 等支持关闭的型号）：thinking:{"type":"disabled"}。
         *
         * **并非所有型号都支持关闭**（如 Opus 5.5 会报错）。那种情况由运行时降级兜住：
         * 400 后置位 allowNone，退化为不发该字段，而不是整轮对话直接失败。
         */
        CLAUDE,

        /**
         * 商汤 SenseNova 网关（token.sensenova.cn）。
         *
         * 2026-11 实测（sensenova-6.8-flash / deepseek-v4-flash）：
         *  - thinking:{"type":"disabled"} → reasoning 字段消失、reasoning_tokens 归 0，**看着像关掉了**，
         *    但思考被塞进 content 正文（「用户发送了你好…</think>您好！我是 SenseNova。」），token 照花；
         *  - thinking:"disabled"（字符串）→ 400 invalid arguments；
         *  - 顶层 reasoning_effort:"none" → 同样把思考塞进正文；
         *  - enable_thinking:false / chat_template_kwargs → 完全无效；
         *  - **reasoning:{"effort":"none"} → 正文干净**（思考走独立 reasoning 字段），这才是唯一可用的写法。
         *
         * 注意同网关上的 glm-5.x 是另一套口径，见 [GLM]。
         */
        SENSENOVA,

        /**
         * 智谱 GLM（含商汤网关代理的 glm-5.x）。
         *
         * 实测 glm-5.3：thinking:{type:...} → 400「inference request is invalid」；
         * reasoning_effort:"none" → 400「should be one of: low, high, max」；
         * 只有 enable_thinking:false 被静默接受（不报错，但 reasoning_tokens 仍非 0，
         * 即「能发、不保证真关」）。故走 enable_thinking，且**绝不下发 none**。
         */
        GLM,

        /**
         * 小米 mimo（本地/内网 OpenAI 兼容端点，如 http://192.168.152.76:8080）。
         *
         * 2026-11 实测（mimo-x-pro-preview，中国剩余定理难题）：
         *  - 不传任何参数 → 不思考（completion_tokens=3）；
         *  - reasoning_effort:"high"（顶层标量）→ **真思考**（completion_tokens=288），
         *    但思考同时出现在 reasoning 字段和 content 正文（`<think>…</think>` 包裹）；
         *  - reasoning:{"effort":"high"}（对象形态）→ **被忽略**，完全不思考；
         *  - thinking:{type:disabled} / enable_thinking:false → 均被忽略（本来就不思考）。
         *
         * 所以它只认顶层标量，必须与 OpenRouter「对象形态」分开。
         */
        MIMO,
    }

    /**
     * 按 baseUrl + model 判定端点。
     *
     * 顺序有讲究，每一条都是实测踩出来的：
     *  1. 商汤网关上的 glm-5.x 要**先于** sensenova 判——同一个 host，但 glm 拒收 thinking.type。
     *  2. 百炼上也挂着 deepseek-v3.x 等第三方模型名，必须**先于** deepseek 判。
     *  3. openrouter 在 deepseek 之前：它也代理 deepseek 系列，但走 reasoning 对象而非 thinking。
     *  4. mimo / claude 认模型名就够了（内网 IP 的 baseUrl 不可枚举）。
     */
    fun classify(baseUrl: String, model: String): Endpoint {
        val u = baseUrl.lowercase()
        val m = model.lowercase()
        // 小米 mimo：只认顶层 reasoning_effort 标量，对象形态被忽略。
        if (m.startsWith("mimo") || "mimo" in u) return Endpoint.MIMO
        // Claude：thinking:{"type":"disabled"}（部分型号不支持关闭，靠运行时降级兜底）。
        if ("claude" in m || "anthropic" in u) return Endpoint.CLAUDE
        // 智谱 GLM：商汤网关上也挂着 glm-5.x，但它是另一套口径（见 Endpoint.GLM），
        // 必须在 sensenova 之前单独判——否则会被当成 SenseNova 发 thinking:{type} 而 400。
        if ("glm-" in m || "bigmodel" in u || "zhipu" in u) return Endpoint.GLM
        if ("sensenova" in u) return Endpoint.SENSENOVA
        // 百炼 / Qwen：关思考走非标准顶层 enable_thinking=false，且不认 reasoning_effort=none。
        // 必须在 deepseek 判定之前——百炼上也挂着 deepseek-v3.x 等第三方模型名。
        if ("dashscope" in u || "aliyuncs" in u || "bailian" in u) return Endpoint.QWEN_DASHSCOPE
        // 硅基流动：同样认 enable_thinking=false，且其推理模型普遍不认 reasoning_effort。
        if ("siliconflow" in u) return Endpoint.SILICONFLOW
        // 火山方舟：thinking 是 model 对象里的三态字符串（enabled/disabled/auto）。
        if ("volces" in u || "volcengine" in u || "ark.cn-" in u) return Endpoint.VOLC_ARK
        if ("openrouter" in u) return Endpoint.OPENROUTER
        // Responses API（OpenAI / DeepSeek 等）：路径里带 /responses 时走对象形态 reasoning:{effort}。
        // 与 Chat Completions 的顶层标量 reasoning_effort 是两套协议，必须分流。
        if ("/responses" in u) return Endpoint.RESPONSES_API
        if ("deepseek" in u || "deepseek" in m) return Endpoint.DEEPSEEK_OFFICIAL
        if ("openai.com" in u) return Endpoint.OPENAI_OFFICIAL
        return Endpoint.COMPAT_GATEWAY
    }

    /** 一次请求里思考相关的全部下发内容（字段为 null = 不发该字段）。 */
    data class Plan(
        /** 顶层 reasoning_effort（Chat Completions 标准标量）。 */
        val topLevelEffort: String? = null,
        /** reasoning 对象里的 effort（OpenRouter 标准形态）。 */
        val reasoningObjectEffort: String? = null,
        /** DeepSeek 私有 thinking:{type} 的取值。 */
        val thinkingType: String? = null,
        /** 顶层布尔 enable_thinking（Qwen/百炼、硅基流动等非标准开关），null = 不发。 */
        val enableThinking: Boolean? = null,
    ) {
        /** 本轮是否需要发任何思考相关字段（false = 完全不碰思考参数）。 */
        val isEmpty: Boolean
            get() = topLevelEffort == null && reasoningObjectEffort == null &&
                thinkingType == null && enableThinking == null
    }

    /**
     * 算出本轮该发什么。
     *
     * @param thinkingEnabled 聊天页「深度思考」开关（开不开由网页/设置控制，见 [thinkingEnabled]）。
     * @param storedLevel 配置里的档位（未归一化也可以，内部会走 [normalizeStored]）。
     * @param allowNone 关闭思考时是否允许下发 none。置 false 用于**运行时降级**：
     *        某些官方模型不认 none，遇到 400 后由调用方回灌 false 重试，避免整轮对话直接失败。
     */
    fun plan(
        endpoint: Endpoint,
        thinkingEnabled: Boolean,
        storedLevel: String?,
        allowNone: Boolean = true,
        /**
         * 一级兜底：端点专属写法被服务端判为非法字段/取值后置位，
         * 退回到**最通用**的写法——顶层标量 reasoning_effort（「关」= none）。
         * 见文件头「未知供应商 / 通用兜底」一节。
         */
        forceUniversal: Boolean = false,
        /** 二级兜底：连通用写法也被拒，任何思考字段都不发，避免每轮重复 400。 */
        suppressAll: Boolean = false,
    ): Plan {
        if (suppressAll) return Plan()
        //
        // 关于「相对最通用」的结论（跨供应商实测）：
        // 没有一个字段能通吃所有模型，但 reasoning_effort:"none" 是覆盖面最广的关闭写法——
        // OpenAI 官方、绝大多数 OpenAI 兼容网关、小米 mimo 都认它。
        // 所以端点专属写法被拒时，先退到它，而不是直接放弃。
        if (forceUniversal) return if (thinkingEnabled) Plan() else Plan(topLevelEffort = NONE)
        val level = normalizeStored(storedLevel)
        // allowNone=false 表示服务端明确拒绝过 none 这一取值，此时该端点不再发 none。
        if (!thinkingEnabled && !allowNone) return Plan()
        return when (endpoint) {
            // ── DeepSeek 官方（Chat Completions 格式）──────────────────────
            // 私有扩展 thinking:{type:"disabled"}（Python SDK 里放 extra_body）。
            // 官方枚举只有 low/high，medium 就近降 low、xhigh 就近降 high，
            // 保证任何档位都不会打到非法枚举；关闭时不发 none（该端点枚举不含 none，发了必 400）。
            Endpoint.DEEPSEEK_OFFICIAL -> Plan(
                thinkingType = if (thinkingEnabled) "enabled" else "disabled",
                topLevelEffort = if (thinkingEnabled) {
                    if (level == "high" || level == "xhigh") "high" else "low"
                } else null,
            )

            // ── DeepSeek Responses API 格式 ──────────────────────────────
            // 对象形态：reasoning:{effort:"none"} 关闭；low/high/max 表示开启（max = 最高档）。
            // 与上面 Chat Completions 的 thinking:{type} 是两套协议，别混用。
            Endpoint.RESPONSES_API -> Plan(
                reasoningObjectEffort = if (thinkingEnabled) responsesEffort(level) else NONE,
            )

            // ── 阿里云百炼 / Qwen、硅基流动 ───────────────────────────────
            // 非标准顶层布尔 enable_thinking（Python SDK 用 extra_body 包裹，HTTP 直调放顶层）。
            // 这两家不认 reasoning_effort=none，所以绝不下发 none。
            Endpoint.QWEN_DASHSCOPE, Endpoint.SILICONFLOW -> Plan(
                enableThinking = thinkingEnabled,
            )

            // ── 智谱 GLM（含商汤网关代理的 glm-5.x）──────────────────────
            // 实测 glm-5.3（同一道 CRT 难题，看 reasoning_tokens）：
            //   不发任何字段          → rt≈267
            //   enable_thinking:false → rt≈753，**反而更多**（该字段对它是干扰项）
            //   reasoning_effort:low  → rt≈40  ← 真能压下去
            //   reasoning_effort:high → rt≈167
            //   reasoning_effort:max  → rt≈552
            //   reasoning_effort:none → 400「should be one of: low, high, max」
            //   thinking:{type:...}   → 400「inference request is invalid」
            //
            // 结论：只有顶层标量 reasoning_effort 有效，且枚举是 low/high/max（没有 none）。
            // 所以关思考发 **low**（该端点能做到的最低档），绝不下发 none、也不发 enable_thinking。
            Endpoint.GLM -> Plan(
                topLevelEffort = if (thinkingEnabled) responsesEffort(level) else "low",
            )

            // ── Claude（Sonnet 5 等支持关闭的型号）────────────────────────
            // thinking:{type:"disabled"}。并非所有型号都支持关闭（如 Opus 5.5 会报错），
            // 那种情况由运行时降级兜住：400 后置位 allowNone，退化为不发该字段。
            Endpoint.CLAUDE -> Plan(
                thinkingType = if (thinkingEnabled) "enabled" else "disabled",
            )

            // ── 火山方舟（含 Managed Agents）─────────────────────────────
            // 顶层 thinking:{"type": "enabled"|"disabled"|"auto"}，enabled 强制开启、
            // disabled 强制关闭、auto 由服务端按上下文决定。
            Endpoint.VOLC_ARK -> Plan(
                thinkingType = if (thinkingEnabled) "enabled" else "disabled",
            )

            // ── 商汤 SenseNova ──────────────────────────────────────────
            // 实测（2026-11）：thinking:{type:"disabled"} 会把思考塞进 content 正文
            //（「用户发送了你好…[THINK_CLOSE]您好！我是 SenseNova。」），reasoning_tokens 归 0 只是假象，
            // token 照花、正文被污染。只有 reasoning:{effort:"none"} 能让正文保持干净。
            // 该网关只认 low/high/max，开思考统一发 high（medium/xhigh 会被拒）。
            Endpoint.SENSENOVA -> Plan(
                reasoningObjectEffort = if (thinkingEnabled) "high" else NONE,
            )

            // ── OpenRouter ─────────────────────────────────────────────
            // 标准 reasoning 对象形态。
            Endpoint.OPENROUTER -> Plan(
                reasoningObjectEffort = if (thinkingEnabled) level else null,
            )

            // ── OpenAI 官方、通用兼容网关、小米 mimo ──────────────────────
            // 顶层标量 reasoning_effort。
            //
            // mimo 实测（192.168.152.76:8080）：只有顶层标量生效——
            //   reasoning_effort:"high"     → 真思考（completion_tokens 3 → 288）
            //   reasoning:{effort:"high"}   → 被忽略，完全不思考
            // 所以它必须走这一支，不能归到 OpenRouter 的对象形态。
            Endpoint.OPENAI_OFFICIAL, Endpoint.COMPAT_GATEWAY, Endpoint.MIMO -> Plan(
                topLevelEffort = if (thinkingEnabled) level else NONE,
            )
        }
    }

    /**
     * Responses API 的档位映射：该协议的最高档叫 **max**，而本地存量配置用的是 xhigh。
     *
     * 不映射的话，用户选「最高」会发出 effort="xhigh"，服务端不认识直接 400。
     * 其余档位原样下发（low/medium/high 都在官方枚举内）。
     */
    private fun responsesEffort(level: String): String =
        if (level == "xhigh") "max" else level

    /**
     * 判断一条 4xx 错误是不是「服务端不认这个 reasoning_effort 取值」。
     *
     * 用于运行时降级：命中后调用方把 allowNone 置 false 重试一次，省得用户只为「关思考」
     * 就得换模型或改设置。判据必须**同时**含字段名与拒绝语义，避免把别的 400 误伤成降级。
     */
    /** 官方枚举的完整取值（比 [LEVELS] 多 none/minimal/max），用于判别报错里被点名的取值。 */
    private val OFFICIAL_EFFORT_VALUES =
        setOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    /**
     * 提取报错里被引号包住的词（服务端常用单引号或双引号圈出非法取值）。
     * 刻意不用正则：这里只需要「引号之间的纯标识符」，手写扫描更好读也更好改。
     */
    private fun quotedTokens(text: String): List<String> {
        val found = ArrayList<String>()
        for (quote in charArrayOf('\'', '"')) {
            var start = text.indexOf(quote)
            while (start >= 0) {
                val end = text.indexOf(quote, start + 1)
                if (end <= start + 1) break
                val token = text.substring(start + 1, end)
                if (token.isNotEmpty() && token.all { it.isLetterOrDigit() || it == '_' }) found.add(token)
                start = text.indexOf(quote, end + 1)
            }
        }
        return found
    }

    fun isUnsupportedEffortError(message: String?): Boolean {
        val m = message?.lowercase() ?: return false
        // 先判「拒绝语义」：没有拒绝语义的报错（限流、鉴权失败等）一律不算。
        val rejects = m.contains("invalid") || m.contains("not supported") ||
            m.contains("unsupported") || m.contains("must be one of") ||
            m.contains("not a valid")
        if (!rejects) return false
        // 再判「说的是这个字段/这个取值」，两条路径都要覆盖，因为服务端写法不统一：
        //  1. 点了字段名：SenseNova 报 `field ReasoningEffort invalid`（无下划线），
        //     OpenAI 报 `reasoning_effort` / `reasoning.effort`。
        val compact = m.replace("_", "").replace(".", "").replace("-", "")
        if (compact.contains("reasoningeffort")) return true
        //  2. 只点了取值：OpenAI 官方对不支持的档位回 `Unsupported value: 'none' is not supported`
        //     ——整条消息里根本没有字段名。靠「引号里的词是不是思考取值」来认，不会把
        //     `Unsupported value: 'temperature' ...` 这类同句式报错误伤成降级。
        return quotedTokens(m).any { it in OFFICIAL_EFFORT_VALUES }
    }
}
