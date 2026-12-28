package com.mcp.llm

import com.mcp.LogStore
import com.mcp.deepseek.MessageEvent
import com.mcp.toolbox.ToolCompiler
import org.json.JSONArray
import org.json.JSONObject

/**
 * `prompt_cache_key` 的长度上限：OpenAI 口径是不超过 64 字符，超长部分对网关没有意义，
 * 反而可能被严格校验的端点直接 400。截断后同一会话仍稳定映射到同一个键。
 */
internal const val PROMPT_CACHE_KEY_MAX_LEN = 64

/**
 * OpenAI **Responses API**（`/v1/responses`）的请求体构造与流式事件解析。
 *
 * 为什么要单独一层：Responses 与 Chat Completions 是两套**形状完全不同**的协议——
 *  - 请求：`messages` → `input`（部分消息要变成 function_call / function_call_output 条目）；
 *    `tools` 从 `{type:function, function:{...}}` 拍平成 `{type:function, name, ...}`；
 *    思考强度从 `reasoning_effort` 变成 `reasoning:{effort}`；长度上限是 `max_output_tokens`。
 *  - 响应：没有 `choices[].delta`，而是一长串语义化事件（response.output_text.delta /
 *    response.reasoning_summary_text.delta / response.function_call_arguments.delta /
 *    response.completed …）。
 *
 * 但**对上层必须完全等价**：这里只负责翻译，出口仍然是 [MessageEvent] 序列。
 * 上层（ChatBridge 的思考/正文/工具/用量四条链路）因此一行都不用改——
 * 否则每加一种协议就要在会话层再分叉一遍，分叉会随协议数指数增长。
 *
 * 无状态：请求固定带 `store:false`，与会话层「每轮自带上文」的假设一致。
 * 若让服务端存，跨设备/换 Key 之后 context 就对不上了。
 */
object ResponsesApi {

    /**
     * input 被摘空时的占位正文。
     *
     * 措辞要同时满足两件事：让模型知道「此前上下文已失效、不要引用它」，
     * 又不要让它把这句当成用户真实需求去展开回答。
     */
    private const val EMPTY_INPUT_PLACEHOLDER =
        "[synthetic] （此前的对话上下文已被清理，无法继续引用。请等待用户的下一条消息，不要回应本条。）"

    /**
     * [filesEndpointOf] 需要先剥掉的"协议端点"尾巴。
     *
     * 用户填 baseUrl 的三种现实写法（见 [endpointOf] 的注释）都要归一到同一个根，
     * 否则 `/v1/chat/completions` + `/files` 会拼出 `/v1/chat/completions/files`。
     */
    private val FILES_BASE_SUFFIXES = listOf("/chat/completions", "/responses", "/files")

    /**
     * 文档/图片上传统一使用的 `purpose`。
     *
     * 依据 openapi.yaml v2.3.0 `CreateFileRequest`（47964）：枚举里 `vision` 的定义是
     * "Images used for vision **fine-tuning**"（微调专用），而 `user_data` 是
     * "Flexible file type for any purpose"。聊天里一次性看图/看文档属于后者，
     * 所以不选 vision。
     */
    const val DOCUMENT_PURPOSE = "user_data"

    /**
     * 工具结果里「本轮随附了原图」的标记字段名：read_image 的 OpenAI 分支写入
     * （见 MultimodalTools.withVisionAttachment），配对修复据此认出「本轮自己的附图追加段」。
     *
     * 附图只能由 user 消息承载，而它必须排在本批**全部** tool 消息之后（分批回传时插在
     * 中间就是 DeepSeek 按位置配对判定的楔子）。于是「本批之后还有下一批调用」时，附图与
     * 它的工具结果之间被隔开——这段间隔是本轮明文协议的一部分，不是历史污染，修复算法
     * 不能把它当楔子上提（那会把图挪到调用之前、模型看不到图）。
     */
    private const val VISION_TOOL_FIELD = "attached_tool"

    /** [VISION_TOOL_FIELD] 在结果正文里的出现位置（JSON 字段名的形状，不依赖空格）。 */
    private val VISION_TOOL_FIELD_SET = Regex("\"" + VISION_TOOL_FIELD + "\"")

    /**
     * 由档案里的 baseUrl 推导 Responses 端点。
     *
     * 三种写法都要认（都是用户实际会填的形状）：
     *  - `https://api.x.com/v1`                        → `https://api.x.com/v1/responses`
     *  - `https://api.x.com/v1/chat/completions`        → `https://api.x.com/v1/responses`
     *  - `https://api.x.com/v1/responses`               → 原样
     */
    fun endpointOf(baseUrl: String): String {
        val url = baseUrl.trim().trimEnd('/')
        if (url.isEmpty()) return url
        if (url.endsWith("/responses")) return url
        if (url.endsWith("/chat/completions")) return url.removeSuffix("/chat/completions") + "/responses"
        return "$url/responses"
    }

    /**
     * 由档案里的 baseUrl 推导 **Files 端点**（`POST /files`）。
     *
     * 与 [endpointOf] 同一套归一化，只是把协议端点换成资源端点：
     *  - `https://api.x.com/v1`                 → `https://api.x.com/v1/files`
     *  - `https://api.x.com/v1/chat/completions` → `https://api.x.com/v1/files`
     *  - `https://api.x.com/v1/responses`        → `https://api.x.com/v1/files`
     *  - `https://api.x.com/v1/files`            → 原样（用户直接填了资源端点）
     *
     * 为什么必须从 baseUrl 推导而不是写死 api.openai.com：同一份档案可能指向任何
     * OpenAI 兼容网关，写死会把用户的文件传到**别人家的账号**上。
     *
     * 网关没有实现 /files 时这里不做任何降级——让它的 404 原样冒到用户面前。
     * 静默改走 base64 会让"本次到底走没走 Files"变得不可知（费用、大小上限全都变了）。
     */
    fun filesEndpointOf(baseUrl: String): String {
        var url = baseUrl.trim().trimEnd('/')
        if (url.isEmpty()) return url
        for (suffix in FILES_BASE_SUFFIXES) {
            if (url.endsWith(suffix)) {
                url = url.removeSuffix(suffix)
                break
            }
        }
        return "$url/files"
    }

    /**
     * 构造"文档清单"条目（Chat 与 Responses 共用同一份语义）。
     *
     * 为什么需要它：文档本身通过 `file` / `input_file` 块交给模型，但**模型看不到文件名**
     * （块里只有 file_id）。一份 PDF 摆在面前却没有名字，模型无法在回答里指向"哪个文件"，
     * 多份文档时更是分不清。所以文本侧要给一条纯文本清单，与块一一对应。
     *
     * 图片**不进**这份清单：图片在两条协议里都有被规范保证的多模态通道
     * （Chat 的 `image_url` / Responses 的 `input_image`），模型自己看得见，
     * 写占位符反而会被它当成唯一可见内容复述出来（本仓实测过这个坑）。
     *
     * @param names 与 [fileIds] 同序的文件显示名
     * @return 空串表示本轮没有文档，调用方不要插入任何文本
     */
    fun documentsInventoryText(names: List<String>, fileIds: List<String>): String {
        if (fileIds.isEmpty()) return ""
        val sb = StringBuilder("\n\n【本轮随附文档】")
        for (i in fileIds.indices) {
            sb.append("\n- ").append(names.getOrElse(i) { "附件${i + 1}" })
                .append("（file_id: ").append(fileIds[i]).append("）")
        }
        return sb.toString()
    }

    /**
     * 构造 Responses 请求体。
     *
     * @param messages 与 Chat Completions 同一份线性历史；system 段被抽到 `instructions`
     *   （Responses 里 instructions 是顶层字段，不是一条消息）。
     * @param tools 与原协议同一份工具定义，这里拍平成 Responses 的扁平格式。
     */
    fun buildBody(
        model: String,
        messages: List<ChatMessage>,
        tools: List<com.mcp.toolbox.ToolDef>?,
        temperature: Double,
        maxOutputTokens: Int,
        stream: Boolean,
        thinkingEnabled: Boolean,
        reasoningEffort: String,
        /**
         * 跨轮已作废的上游条目 id（网关重试时登记，见 [com.mcp.apifwd.ConversationRecord]）。
         *
         * 这些条目的调用输出永远不会回来：留着它们，DeepSeek 会报
         * `No tool output found for tool call call_xxx`；而补齐"伪造输出"又等于往服务端叙事里
         * 塞假结果。所以出站时直接摘掉——客户端从没见过这些 id，丢掉零副作用。
         */
        discardedUpstreamItems: Set<String> = emptySet(),
        /**
         * OpenAI 标准的路由/前缀缓存键。
         *
         * 上游是多节点分片缓存时，缺少稳定键会让新连接落到没有该对话前缀的分片：
         * App 启动后的第一轮只命中共享 system 前缀（实测约 2048 token），其余全部重算。
         * 用会话 id 而不是随机值，进程重启后仍能路由到同一份缓存。
         */
        promptCacheKey: String? = null,
    ): JSONObject {
        val body = JSONObject()
        body.put("model", model)
        // 无状态：不在服务端留对象。与会话层「每轮重放全部历史」的模型一致，
        // 也让「换设备继续同一个会话」不会因为服务端对象缺失而报错。
        body.put("store", false)
        body.put("stream", stream)
        body.put("temperature", temperature)
        if (maxOutputTokens > 0) body.put("max_output_tokens", maxOutputTokens)

        // 只把**首条** system 提升为 instructions。
        //
        // 不能收全部 system：ChatBridge.appendVolatileSection 每轮追加的那条 system 是易失段
        // （待办 / 最近操作记录 / 子 Agent 通知），内容逐轮变化。并进 instructions 等于把
        // 缓存前缀改成每轮必变 —— 前缀缓存（含用户开的「前缀缓存断点」）会整段失效；
        // 而且它本应紧贴当前提问，位置在 input 末尾，不是顶层。
        // 其余 system 由 buildInput 落成 input 里的独立条目，顺序不变。
        val instructions = messages
            .firstOrNull { it.role == "system" }
            ?.content
            ?.takeIf { c -> c.isNotBlank() }
            .orEmpty()
        if (instructions.isNotBlank()) body.put("instructions", instructions)
        if (!promptCacheKey.isNullOrBlank()) body.put("prompt_cache_key", promptCacheKey.take(PROMPT_CACHE_KEY_MAX_LEN))

        body.put("input", buildInput(messages, discardedUpstreamItems))

        if (!tools.isNullOrEmpty()) {
            // 转写失败就降级为不带 tools：宁可这轮没有工具，也不能让对话直接发不出去。
            runCatching { body.put("tools", flattenTools(tools)) }
                .onFailure { com.mcp.LogStore.w("RESP", "工具定义转写失败，跳过 tools: ${it.message}") }
        }

        // 思考强度：Responses 下是结构化对象（Chat Completions 下是 reasoning_effort 字符串）。
        // 只在该模型/该开关允许思考时才发，避免给不支持的模型塞未知字段。
        //
        // 关键：**关闭思考时必须显式发 effort=none**。deepthink 端点的默认值是「开启」，
        // 什么都不发等于让模型自己决定 → 用户关了开关还在思考（既费 token，思考文本也会被
        // 当作正文流进来）。这正是 [ReasoningEffort.plan] 在 Chat Completions 侧一直在做的事，
        // 这里必须对齐。
        //
        // 档位取值也按同一张表收敛：Responses 的枚举是 none/low/high/max，
        // 与本地四档（low/medium/high/xhigh）不同名，映射规则见 [toResponseEffort]。
        // summary 说的是「思考摘要以什么粒度回传」，不是「要不要思考」：
        // 上游枚举只有 auto / concise / detailed —— 没有 none。
        // 旧代码在关思考时发 summary="none"，上游直接 400：
        // `reasoning.summary: unknown variant 'none', expected one of auto, concise, detailed`。
        // 关思考由 effort="none" 单独表达；summary 恒为 auto，此时服务端本就不产出摘要，
        // 这个取值只是让请求合法（开思考时 auto 也是正常粒度）。
        body.put(
            "reasoning",
            JSONObject()
                .put("effort", if (thinkingEnabled) toResponseEffort(reasoningEffort) else "none")
                .put("summary", "auto"),
        )
        return body
    }

    /**
     * 本地思考档位 → Responses 的 `reasoning.effort` 枚举（`none` / `low` / `high` / `max`）。
     *
     * 两套枚举不同名，必须显式映射而不是直接透传：
     *  - 本地 `medium` → `high`：Responses 没有 medium，往下传到 high 才不改变「中等偏强」的原意；
     *  - 本地 `xhigh` → `max`：这是最强档在 Responses 侧的名字。
     * 反过来若把 `xhigh` 原样发出去，上游会当成未知枚举直接 400。
     *
     * 注意与 [ReasoningEffort.normalizeStored] 的分工：那个负责把外部脏值收敛进本地四档，
     * 这个负责跨协议改名。两者串起来用（先归一再映射），任何一步缺失都会露馅。
     */
    fun toResponseEffort(local: String): String = when (ReasoningEffort.normalizeStored(local)) {
        "low" -> "low"
        "medium" -> "high"
        "xhigh" -> "max"
        else -> "high"
    }

    /**
     * 把线性历史翻译成 Responses 的 `input` 条目数组。
     *
     * 三种条目：普通消息（user/assistant 文本）、`function_call`（上轮工具调用）、
     * `function_call_output`（工具结果）。后两者是**顶层条目**，不再挂在 assistant 消息里——
     * 这是 Responses 与 Chat Completions 最大的结构差异，写错会被上游 400。
     *
     * 构造完统一过 [repairToolPairing]：DeepSeek 按**位置**校验调用/输出的配对，
     * 出站前兜底修复，避免一条历史坏结构把整个会话锁死。
     */
    private fun buildInput(
        messages: List<ChatMessage>,
        discardedUpstreamItems: Set<String> = emptySet(),
    ): JSONArray {
        val items = ArrayList<JSONObject>(messages.size + 8)
        // 首条 system 被提升到 instructions；其后**每条** system 都是易失段（待办 / 操作记录 /
        // 子 Agent 通知，见 ChatBridge.appendVolatileSection），必须留在 input 里。
        //
        // 此前一律 `"system" -> Unit`：易失段被整个丢掉，客户端以为写进去了、上游根本没收到。
        // 更糟的是 buildBody 把**所有** system 拼成 instructions —— 每轮都在变的易失段
        // 一旦并进 instructions，就等于把逐字节稳定的缓存前缀改成每轮必变，缓存全废。
        var systemSeen = 0
        for (m in messages) {
            when (m.role) {
                "system" -> {
                    systemSeen++
                    // 第 1 条 = buildOpenAISystemContent，已由 buildBody 提到 instructions。
                    if (systemSeen > 1) {
                        m.content?.takeIf { c -> c.isNotBlank() }?.let { t ->
                            items.add(
                                JSONObject()
                                    .put("type", "message")
                                    .put("role", "system")
                                    .put(
                                        "content",
                                        JSONArray().put(
                                            JSONObject().put("type", "input_text").put("text", t)
                                        )
                                    )
                            )
                        }
                    }
                }
                "tool" -> {
                    // 工具结果：call_id 必须与上文的 function_call 对上。
                    val callId = m.toolCallId ?: continue
                    // 界面卡片的伪结果：转成普通文本，不冒充工具结果。
                    // 保留它会要求上文存在同名 function_call，而那条调用在下面被跳过了；
                    // 两者任一单独保留都会让上游判「孤立的 tool 输出」整单 400。
                    if (DisplayOnlyToolCalls.isDisplayOnly(callId)) {
                        val notice = DisplayOnlyToolCalls.asNoticeText(m.content)
                        if (notice.isNotEmpty()) {
                            items.add(
                                JSONObject()
                                    .put("type", "message")
                                    .put("role", "user")
                                    .put(
                                        "content",
                                        JSONArray().put(
                                            JSONObject().put("type", "input_text").put("text", notice)
                                        )
                                    )
                            )
                        }
                        continue
                    }
                    items.add(
                        JSONObject()
                            .put("type", "function_call_output")
                            .put("call_id", callId)
                            // 空输出用占位串而非空串：与 Chat Completions 侧
                            // （OpenAIClient.buildMessagesJson 的 "tool" 分支）保持同一口径。
                            // 两边对「无输出」的表示不一致时，同一个工具结果在两种协议下
                            // 会让模型看到两种含义（空串像是「还没跑完」）。
                            .put("output", (m.content ?: "").ifEmpty { "(no output)" })
                    )
                }
                "assistant" -> {
                    // 正文（可能为空）：空正文不生成条目，否则会出现空消息被上游拒绝。
                    val text = m.content?.takeIf { it.isNotBlank() }
                    if (text != null) {
                        items.add(
                            JSONObject()
                                .put("type", "message")
                                .put("role", "assistant")
                                .put("content", JSONArray().put(
                                    JSONObject().put("type", "output_text").put("text", text)
                                ))
                        )
                    }
                    // 上轮工具调用：每个调用一条顶层 function_call。
                    // 界面卡片的伪调用跳过：它不是一个真工具，写进去等于告诉模型
                    // 「你有个叫 agent_notice 的工具」，它会照着调，然后被拒、再换个方式试。
                    m.toolCalls?.forEach { tc ->
                        if (DisplayOnlyToolCalls.isDisplayOnly(tc.id)) return@forEach
                        items.add(
                            JSONObject()
                                .put("type", "function_call")
                                .put("call_id", tc.id)
                                .put("name", tc.function.name)
                                .put("arguments", tc.function.arguments)
                        )
                    }
                }
                else -> {
                    // user：多模态图片走 input_image，文档走 input_file（Responses 的形状与
                    // Chat Completions 完全不同，见 openapi.yaml v2.3.0）：
                    //   · InputImageContentParamAutoParam（86405）：required 只有 [type]，
                    //     image_url 与 file_id 都是 anyOf[string, null]，**省略即合法**——
                    //     所以用 file_id 时不要再塞一个 image_url: null，显式 null 只是给
                    //     第三方兼容网关多挖一个坑。
                    //   · InputFileContentParam（86450）：required 只有 [type]，file_id /
                    //     filename / file_data / file_url 都可选。
                    // 顺序固定：先文本、再图片、再文档。
                    val parts = JSONArray()
                    m.content?.takeIf { it.isNotBlank() }?.let { t ->
                        parts.put(JSONObject().put("type", "input_text").put("text", t))
                    }
                    m.imageUrls?.forEach { u ->
                        runCatching {
                            parts.put(JSONObject().put("type", "input_image").put("image_url", u))
                        }
                    }
                    m.documentFileIds.orEmpty().forEachIndexed { idx, id ->
                        if (id.isBlank()) {
                            throw IllegalArgumentException(
                                "文档附件缺少 file_id（第 " + (idx + 1) + " 个）。" +
                                    "请确认该档案已开启「Files 上传」，且上传成功。",
                            )
                        }
                        parts.put(JSONObject().put("type", "input_file").put("file_id", id))
                    }
                    if (parts.length() == 0) continue
                    items.add(
                        JSONObject()
                            .put("type", "message")
                            .put("role", "user")
                            .put("content", parts)
                    )
                }
            }
        }
        val input = JSONArray()
        for (it in repairToolPairing(items, discardedUpstreamItems)) input.put(it)
        return input
    }

    /**
     * 出站配对修复：DeepSeek 的 `/responses` 要求 `function_call` 与它的
     * `function_call_output` 按**位置紧邻**（不只看 call_id）——两者之间夹任何非 tool
     * 条目（消息 / reasoning）就报 `400 No tool output found for tool call call_xxx`，
     * 哪怕两个条目都在数组里。
     *
     * 更糟的是：坏结构一旦进入会话的无状态缓冲，之后**每一轮**都会重发同一个孤儿调用，
     * 会话在百毫秒级持续失败，直到清历史（实测事故：一条消息被插在调用与输出之间，
     * 之后该 thread 每轮都 400）。会话层（ChatBridge）已把插话/附图放在 tool 消息
     * **之后**，新写入不会产生楔子；但历史可能来自旧版本、异常中断或压缩边界，因此把
     * 修复放在**出站边界**：每次请求都过一遍，已污染的会话下一轮就自愈，不必用户手动清历史。
     *
     * 两件事，且都**只改本次请求、不改会话缓冲**：
     *  1) 上提楔入条目：夹在某条 call 与其输出之间的非 tool 条目，挪到该 call 之前
     *     （与 pydantic-ai 对 DeepSeek 的处理同构：只重排请求，历史保持原样）；
     *  2) 孤儿调用补占位输出：完全没有输出的 call 补一条**明说结果缺失**的输出，
     *     不伪装成功（AGENTS §1.5）——模型据此知道该调用没拿到结果，而不是拿到编造内容。
     *
     * 健康输入是 no-op（原样返回同一引用），不会给每一轮请求增加无谓开销。
     */
    private fun repairToolPairing(
        items: List<JSONObject>,
        discardedUpstreamItems: Set<String>,
    ): List<JSONObject> {
        val type: (JSONObject) -> String = { it.optString("type") }
        val callId: (JSONObject) -> String = { it.optString("call_id") }
        // 先摘掉跨轮已作废的调用：它调用时服务端确实产生过条目，但它的输出永远不会回来
        // （网关判定该版回复作废后重试了）。留着它只能靠下方「补一条伪造 output」兜底，
        // 而那些 output 会进服务端叙事。没有对应 output 的历史条目一律剔除 ——
        // 摘掉后它的输出条目（若有）自然变成孤儿，同样被剔除。
        val filtered = items.filter { o ->
            o.optString("call_id").let { it.isEmpty() || it !in discardedUpstreamItems }
        }
        if (filtered.size != items.size) {
            LogStore.w("RESP", "出站摘掉作废条目: ${items.size - filtered.size} 条")
        }
        val callIndices = filtered.indices.filter { type(filtered[it]) == "function_call" }
        if (callIndices.isEmpty()) return filtered
        // call_id → 其输出的（首次出现）下标
        val outputIndex = HashMap<String, Int>()
        filtered.forEachIndexed { i, o ->
            if (type(o) == "function_call_output") outputIndex.putIfAbsent(callId(o), i)
        }
        // 本轮自己的「附图追加段」：read_image 的附图只能由 user 消息承载，而它必须排在
        // 本批**全部** tool 消息之后（分批回传时插在中间就是楔子）。它的工具结果因此带上
        // [VISION_TOOL_FIELD] 标记（MultimodalTools.withVisionAttachment）。
        // 标记所归属的那条调用，其「调用与输出之间」的间隔是**本轮协议的一部分**：附图随后就到。
        val visionCalls = HashSet<String>()
        for (o in filtered) {
            if (type(o) != "function_call_output") continue
            if (!VISION_TOOL_FIELD_SET.containsMatchIn(o.optString("output"))) continue
            callId(o).takeIf { it.isNotEmpty() }?.let { visionCalls.add(it) }
        }
        // 被楔条目：非 tool 条目，且它前面存在一条 call，其输出排在它后面 →
        // 说明它被夹在那条 call 与其输出之间，需要上提。
        // 例外：那条 call 的输出带着本轮附图标记 —— 间隔是本轮造成的，附图在追加段里，不算坏结构。
        val hoistTarget = LinkedHashMap<Int, Int>()   // 被楔条目下标 → 应上提到的最小 call 下标
        for (k in filtered.indices) {
            val t = type(filtered[k])
            if (t == "function_call" || t == "function_call_output") continue
            val target = callIndices.firstOrNull { i ->
                i < k && (outputIndex[callId(filtered[i])] ?: Int.MAX_VALUE) > k &&
                    callId(filtered[i]) !in visionCalls
            } ?: continue
            hoistTarget[k] = target
        }
        // 作废条目摘完之后可能一条都不剩 —— 常见于「整个历史都被判作废」或首轮就重试。
        // 而 `/responses` 对空 input 直接回 `400 input: at least one message is required`，
        // 上游没得商量。空数组按语义就是「没有历史」，交给调用方补本轮提问更合适，
        // 但这里不能让它静默变成一次必然失败的请求：补一条明确说明来处的占位 user 条目。
        if (filtered.isEmpty()) {
            LogStore.w("RESP", "作废条目摘完后 input 为空，补占位 user 条目（否则上游 400）")
            return listOf(
                JSONObject()
                    .put("type", "message")
                    .put("role", "user")
                    .put("content", EMPTY_INPUT_PLACEHOLDER),
            )
        }
        val orphanCalls = callIndices.filter { outputIndex[callId(filtered[it])] == null }
        if (orphanCalls.isEmpty() && hoistTarget.isEmpty()) return filtered

        val hoistByTarget = hoistTarget.entries.groupBy({ it.value }, { it.key })
        val out = ArrayList<JSONObject>(filtered.size + orphanCalls.size + hoistTarget.size)
        for (i in filtered.indices) {
            hoistByTarget[i]?.sorted()?.forEach { out.add(filtered[it]) }
            if (hoistTarget.containsKey(i)) continue   // 已上提，原位跳过
            val item = filtered[i]
            out.add(item)
            if (type(item) == "function_call" && outputIndex[callId(item)] == null) {
                out.add(
                    JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", callId(item))
                        .put(
                            "output",
                            "(该工具调用没有产生结果：执行被中断或结果丢失。请向用户说明，并按需重试。)"
                        )
                )
            }
        }
        LogStore.w(
            "RESP",
            "出站配对修复: 上提楔入条目=${hoistTarget.size} 孤儿调用=" +
                orphanCalls.joinToString(",") { callId(filtered[it]) }
        )
        return out
    }

    /**
     * 工具定义拍平：`{type:"function", function:{name,description,parameters}}`
     * → `{type:"function", name, description, parameters}`。
     *
     * 复用 [ToolCompiler.toOpenAi] 而不是另写一套：严格的 JSON Schema 归一化、描述截断等
     * 既有规则都在那里，重写一遍必然漂移。
     */
    private fun flattenTools(tools: List<com.mcp.toolbox.ToolDef>): JSONArray {
        // 逐节点转换，避免 toOpenAi(tools).toString() + JSONArray(String) 的整串中转
        // （和 Chat Completions 工具路径同源的 OOM 峰值，见 toOrgJson 注释）。
        val src = ToolCompiler.toOpenAi(tools).toOrgJson() as JSONArray
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val t = src.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: continue
            val flat = JSONObject().put("type", "function")
            flat.put("name", fn.optString("name"))
            fn.optString("description").takeIf { it.isNotBlank() }?.let { flat.put("description", it) }
            fn.optJSONObject("parameters")?.let { flat.put("parameters", it) }
            out.put(flat)
        }
        return out
    }

    /**
     * Responses 流式事件的**纯解析器**：吃一条 SSE 的 data JSON，吐若干 [MessageEvent]。
     *
     * 为什么做成无副作用的状态机而不是在客户端里 if/else 铺开：事件种类多（十余种），
     * 且需要跨事件累积状态（工具参数分片、思考正文累积、用量），塞进网络循环会既难读又难测。
     * 独立出来可以脱离网络单测。
     */
    class StreamParser {

        private val content = StringBuilder()
        private val thinking = StringBuilder()

        /** item_id → 拼接中的工具参数（function_call_arguments.delta 是分片到达的）。 */
        private val argBuffers = LinkedHashMap<String, StringBuilder>()
        /** item_id → (call_id, name)，在 output_item.added 时登记。 */
        private val callMeta = LinkedHashMap<String, Pair<String, String>>()
        /** 已下发的工具调用 id 集合：防同一 item 被 done 重复处理。 */
        private val emittedCalls = HashSet<String>()

        /** 是否因 max_output_tokens 被截断（response.incomplete）。 */
        var truncated: Boolean = false
            private set

        /** 终态是否已到（completed / failed / incomplete），消费端据此决定要不要继续读。 */
        var terminal: Boolean = false
            private set

        /** 解析一条事件的 data JSON，返回要下发的事件序列。 */
        fun feed(data: JSONObject): List<MessageEvent> {
            return when (val type = data.optString("type")) {
                // ── 正文 ────────────────────────────────────────────────
                "response.output_text.delta" -> {
                    val d = data.optString("delta")
                    if (d.isEmpty()) emptyList() else {
                        content.append(d)
                        listOf(MessageEvent.Content(d))
                    }
                }
                // ── 思考：raw reasoning 与 summary 两种都给消费者，谁有就展示谁 ──
                "response.reasoning_text.delta",
                "response.reasoning_summary_text.delta" -> {
                    val d = data.optString("delta")
                    if (d.isEmpty()) emptyList() else {
                        thinking.append(d)
                        listOf(MessageEvent.Thinking(d))
                    }
                }
                // ── 工具调用：参数分片累积，done 时才发完整调用 ────────────
                "response.output_item.added" -> {
                    val item = data.optJSONObject("item")
                    if (item != null && item.optString("type") == "function_call") {
                        val id = item.optString("id")
                        callMeta[id] = item.optString("call_id") to item.optString("name")
                        argBuffers.getOrPut(id) { StringBuilder() }
                    }
                    emptyList()
                }
                "response.function_call_arguments.delta" -> {
                    val id = data.optString("item_id")
                    val d = data.optString("delta")
                    if (id.isNotEmpty() && d.isNotEmpty()) {
                        argBuffers.getOrPut(id) { StringBuilder() }.append(d)
                    }
                    emptyList()
                }
                "response.output_item.done" -> {
                    val item = data.optJSONObject("item")
                    if (item != null && item.optString("type") == "reasoning") {
                        // 文档：reasoning item 的思维链以 **content 里的 reasoning_text 块**（明文）返回，
                        // 不是 summary（那是 OpenAI 的形态，DeepSeek 这里 content 才有货）。
                        // 已经通过 delta 事件逐字累积过的不再重复追加——否则思考会显示两遍。
                        val full = collectText(item.optJSONArray("content"))
                            ?: collectText(item.optJSONArray("summary"))
                        if (full.isNullOrBlank() || thinking.isNotEmpty()) emptyList()
                        else {
                            thinking.append(full)
                            listOf(MessageEvent.Thinking(full))
                        }
                    } else if (item == null || item.optString("type") != "function_call") {
                        emptyList()
                    } else {
                        val id = item.optString("id")
                        if (!emittedCalls.add(id)) {
                            emptyList()   // 同一 item 重复 done：丢弃，避免重复执行同一工具
                        } else {
                            // 参数优先取 item 上的完整值（官方实现两者都给）；缺失才回退到 delta 累积。
                            val args = item.optString("arguments")
                                .takeIf { it.isNotBlank() }
                                ?: argBuffers[id]?.toString().orEmpty()
                            val meta = callMeta[id]
                            val callId = item.optString("call_id").takeIf { it.isNotBlank() }
                                ?: meta?.first.orEmpty()
                            val name = item.optString("name").takeIf { it.isNotBlank() }
                                ?: meta?.second.orEmpty()
                            argBuffers.remove(id)
                            if (name.isBlank()) {
                                emptyList()
                            } else {
                                listOf(MessageEvent.ToolCall(callId.ifBlank { id }, name, args))
                            }
                        }
                    }
                }
                // ── 终态 ────────────────────────────────────────────────
                "response.completed", "response.incomplete", "response.done" -> {
                    terminal = true
                    val resp = data.optJSONObject("response")
                    val details = resp?.optJSONObject("incomplete_details")
                    if (details != null && details.optString("reason") == "max_output_tokens") {
                        truncated = true
                    }
                    val usage = resp?.optJSONObject("usage")
                    if (usage == null) emptyList() else listOf(parseUsage(usage))
                }
                // ── 失败 ────────────────────────────────────────────────
                "response.failed" -> {
                    terminal = true
                    val resp = data.optJSONObject("response")
                    val err = resp?.optJSONObject("error")
                    val msg = err?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: "Responses API 返回失败（无错误详情）"
                    listOf(MessageEvent.Error(OpenAIException(0, msg)))
                }
                "error" -> {
                    terminal = true
                    val msg = data.optString("message").takeIf { it.isNotBlank() }
                        ?: "Responses API 流内错误"
                    listOf(MessageEvent.Error(OpenAIException(0, msg)))
                }
                // created / in_progress / content_part.* / output_text.done / reasoning_*.done 等
                // 都是「过程噪声」：没有新信息可下发，静默跳过。
                else -> {
                    if (type.isEmpty()) emptyList() else emptyList()
                }
            }
        }

        /**
         * 收尾：产出 Done。thinking/content 是本轮累积全量（与 Chat Completions 路径同语义）。
         *
         * 截断（response.incomplete / max_output_tokens）时把提示并入正文：
         * 旧实现只把 truncated 标志交给上层记 token 流水状态，UI/历史里半截回答看起来像正常结束，
         * 用户看到的就是「输出到一半不输出了」。Chat Completions 路径已有同类提示，这里补齐。
         */
        fun finish(): MessageEvent.Done {
            val think = thinking.toString()
            val text = content.toString()
            val annotated = if (truncated) {
                annotateTruncatedContent(text, think, "max_output_tokens")
            } else {
                text
            }
            return MessageEvent.Done(think, annotated, truncated)
        }

        /** Responses 的 usage 字段名与 Chat Completions 不同，在这里对齐成同一个 [MessageEvent.Usage]。 */
        private fun parseUsage(u: JSONObject): MessageEvent.Usage {
            val prompt = u.optInt("input_tokens", 0)
            val completion = u.optInt("output_tokens", 0)
            val total = u.optInt("total_tokens", prompt + completion)
            val reasoning = u.optJSONObject("output_tokens_details")?.optInt("reasoning_tokens", -1) ?: -1
            val cached = u.optJSONObject("input_tokens_details")?.optInt("cached_tokens", -1) ?: -1
            return MessageEvent.Usage(
                promptTokens = prompt,
                completionTokens = completion,
                totalTokens = total,
                reasoningTokens = reasoning,
                cacheReadTokens = cached,
            )
        }

        /**
         * 非流式整段 JSON 的解析（服务端不支持 stream 时被降级到这条路）。
         *
         * 与流式事件殊途同归：都翻译成同一串 [MessageEvent]，上层不用知道自己走的是哪条。
         */
        fun feedNonStream(root: JSONObject): List<MessageEvent> {
            val out = ArrayList<MessageEvent>()
            val output = root.optJSONArray("output")
            if (output != null) {
                for (i in 0 until output.length()) {
                    val item = output.optJSONObject(i) ?: continue
                    when (item.optString("type")) {
                        "reasoning" -> {
                            // 思考可能有 summary 与 content 两份，summary 优先（更短、给人看）。
                            val text = collectText(item.optJSONArray("summary"))
                                ?: collectText(item.optJSONArray("content"))
                            if (!text.isNullOrBlank()) {
                                thinking.append(text)
                                out.add(MessageEvent.Thinking(text))
                            }
                        }
                        "message" -> {
                            val text = collectText(item.optJSONArray("content"))
                            if (!text.isNullOrBlank()) {
                                content.append(text)
                                out.add(MessageEvent.Content(text))
                            }
                            if (item.optString("status") == "incomplete") truncated = true
                        }
                        "function_call" -> {
                            val id = item.optString("id")
                            val callId = item.optString("call_id").ifBlank { id }
                            val name = item.optString("name")
                            if (name.isNotBlank() && emittedCalls.add(id)) {
                                out.add(MessageEvent.ToolCall(callId, name, item.optString("arguments")))
                            }
                        }
                    }
                }
            }
            root.optJSONObject("usage")?.let { out.add(parseUsage(it)) }
            terminal = true
            return out
        }

        /** 从 content/summary 数组里把 text 拼起来（Responses 的文本块结构）。 */
        private fun collectText(arr: JSONArray?): String? {
            if (arr == null || arr.length() == 0) return null
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val part = arr.optJSONObject(i) ?: continue
                val t = part.optString("text")
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString().takeIf { it.isNotEmpty() }
        }
    }
}
