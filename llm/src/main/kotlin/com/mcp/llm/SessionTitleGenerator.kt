package com.mcp.llm

import com.mcp.LogStore
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.SecureRandom
import java.security.cert.X509Certificate

/**
 * 用一次**非流式** LLM 调用给会话起标题。

 * 独立于 [OpenAIClient] 的原因：那边是流式对话客户端，要求一整份 config（工具、温度、
 * 上下文策略…），而生成标题只需要 baseUrl / apiKey / model 三个值，且请求体极简
 * （单条 user 消息、不带 tools、不带 stream）。复用那边等于把一个纯工具调用绑进对话生命周期。

 * 网络层取舍与 [OpenAIClient.openConnection] / [OpenAIModels] 保持一致：
 * insecureSkipVerify、不自动跟随重定向、15s 超时。
 *
 * ## 与对话上下文彻底隔离（关键约束，别改）
 *
 * 本对象发出的是一次**完全独立的一次性请求**：
 *  - 自己 new 出 `messages`（只有标题 system 提示词 + 首条用户消息的截断）；
 *  - **不读** `SessionState.openAIMessages` / `st.history`，因此标题提示词不会混进对话；
 *  - **不写**回任何会话缓冲，因此模型的标题回应也不进入后续上下文。
 *
 * 这一点是有意为之：标题生成是纯粹的旁路动作，若把它的提示词或回应写进会话，
 * 模型下一轮会看到「请给这段对话起个标题」这种与用户无关的内容，污染对话。
 *
 * 调用时机也遵循同一原则：由 ChatBridge 在本轮**彻底结束之后**触发（见 maybeAutoTitle），
 * 避免与正在进行的对话请求争抢同一 API 的连接/配额。
 */
object SessionTitleGenerator {

    /** 标题最大字符数（中文按字符数算，「不超过 16 字」）。 */
    const val MAX_TITLE_CHARS = 16

    /** 送进模型的用户消息截断长度：只取开头即可判断主题，省 token。 */
    private const val FIRST_MESSAGE_LIMIT = 500

    private const val SYSTEM_PROMPT =
        "给下面这条用户消息起一个 4 到 16 字的中文标题。\n" +
        "只输出「标题：xxx」这一行，不要思考、不要解释、不要引号和标点。\n" +
        "例：标题：问候闲聊";


    private val INSECURE_SOCKET_FACTORY: SSLSocketFactory by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
            .socketFactory
    }

    private val INSECURE_HOSTNAME_VERIFIER: HostnameVerifier by lazy {
        HostnameVerifier { _, _ -> true }
    }

    /**
     * 生成标题（需在 IO 线程调用）。失败返回 null，由调用方决定静默跳过还是提示。
     *
     * 不抛异常是刻意的：自动命名是**锦上添花**的后台动作，失败不该打断对话，
     * 也不该在聊天界面弹错误框（用户根本没主动要求这件事）。
     */
    fun generate(
        baseUrl: String,
        apiKey: String,
        model: String,
        firstUserMessage: String,
        insecureSkipVerify: Boolean = false,
        /**
         * 是否沿用主会话的「深度思考」开关。
         *
         * 默认 true：标题请求与正文同源，用户开了思考就一起开、关了才一起关——
         * 否则会出现「正文在思考、标题在裸奔」，或反过来在关思考的会话里硬塞思考字段。
         * 由调用方（[com.mcp.SessionTitleCoordinator]）传入本轮实际生效的开关。
         */
        thinkingEnabled: Boolean = true,
        /** 思考档位（low/medium/high/xhigh），跟主会话的 reasoningEffort 同源。 */
        reasoningLevel: String? = null,
        timeoutMs: Int = 15_000,
        /**
         * 会话标识：OpenCode Go 网关要求每请求带稳定的 `x-opencode-session`，
         * 缺了直接 400「Request is missing x-opencode-session」。
         * 传 App 侧会话 id 可让标题请求与正文命中同一路由/缓存；
         * 传空则由 [fallbackSessionId] 兜底（仍稳定，只是不区分会话）。
         */
        sessionId: String? = null,
    ): String? {
        val seed = firstUserMessage.trim()
        if (seed.isEmpty()) return null
        if (baseUrl.isBlank() || model.isBlank()) return null

        val body = buildRequestBody(
            model = model,
            firstUserMessage = seed,
            thinkingEnabled = thinkingEnabled,
            reasoningLevel = reasoningLevel,
            baseUrl = baseUrl,
        )

        // 诊断：完整打出请求体（apiKey 在 header 里，不在 body，可直接打）
        LogStore.d("TITLE", "标题请求 body：${body}")

        val raw = try {
            postChatCompletions(baseUrl, apiKey, insecureSkipVerify, timeoutMs, body, sessionId)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            LogStore.w("TITLE", "生成会话标题失败：$msg")
            // 4xx 里的「模型不在订阅白名单」是可诊断的配置问题：多半是本窗口档案与全局
            // baseUrl/apiKey 被拆开用了。把它单独提出来，用户看日志就知道该改哪里；
            // 其余失败（网络抖动、超时）保持原样，不刷存在感。
            if ("included in" in msg) {
                LogStore.w(
                    "TITLE",
                    "模型 $model 不在网关的订阅白名单内（baseUrl=$baseUrl）——" +
                        "请确认该窗口选的模型档案与当前 Base URL / API Key 属于同一供应商。",
                )
            }
            return null
        }

        // 诊断：完整打出响应。标题响应本就短，不必截断；
        // 排查「标题变成思考过程」时，靠这行能直接看出 content / reasoning 各装了什么。
        LogStore.d("TITLE", "标题完整响应：$raw")
        val extracted = extractContentDetailed(raw)
        // 非流式标题请求同样要认 finish_reason：stop 表示模型自己说完了，content 是完整答复；
        // length 表示响应被输出预算截断，content 只是残缺片段。只有前者才该去猜标题——
        // 对残缺片段做「挑最短行 / 截到 16 字」加工，等于把半句话当标题用，属掩盖失败而非修复。
        // 与 OpenAIClient 对 finish_reason=length 的判定（truncated）保持同一口径。
        val title = if (extracted.finishReason == "length") "" else sanitize(extracted.text)
        if (title.isEmpty()) {
            // 区分两种空：上游一个字没答（真失败）vs 输出被上游截断（finish_reason=length）。
            // 后者是「思考把上下文/输出预算吃光」的典型症状，日志里必须能一眼看出来。
            LogStore.w(
                "TITLE",
                "标题为空或清洗后为空，跳过（finish_reason=${extracted.finishReason.ifBlank { "?" }}，" +
                    "思考 ${extracted.reasoningChars} 字，thinking=$thinkingEnabled）"
            )
            return null
        }
        LogStore.i("TITLE", "生成标题「$title」（模型 $model，种子 ${seed.length} 字）")
        return title
    }


    /**
     * 组装标题请求体。抽成 internal 是为了让单测能直接钉住「思考字段与输出长度」的口径
     * （见 SessionTitleGeneratorTest），不必真的发一次网络请求。
     */
    internal fun buildRequestBody(
        model: String,
        firstUserMessage: String,
        thinkingEnabled: Boolean,
        reasoningLevel: String?,
        baseUrl: String,
    ): JSONObject = JSONObject().apply {
        put("model", model)
        put("messages", JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", SYSTEM_PROMPT)
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", firstUserMessage.take(FIRST_MESSAGE_LIMIT))
            })
        })
        // 非流式：一次拿完整回复，不需要 SSE 解析
        put("stream", false)
        // 标题要稳定不要发散；高温会得到各式各样的花名，反而不像标题。
        // 取 0：这是纯抽取式任务，任何随机性都只会带来噪音。
        put("temperature", 0.0)
        // 不发 max_tokens：标题是「模型愿意输出多少就输出多少，我们只从正文里取几个字」。
        // 之前卡 128 的教训很直接——思考一开就把预算吃光（finish_reason=length、
        // content 为空、reasoning_content 塞满），标题一个字都轮不到。
        // 真正的长度控制在 sanitize：MAX_TITLE_CHARS 截断，多余内容本来就会被丢掉，
        // 所以限制生成长度既没收益、又会在推理模型上直接导致失败。
        // 思考口径与正文完全一致，一律走 ReasoningEffort.plan 算，不在这里手写字段：
        //  - 主会话开着思考 → 发同样的档位（默认 high），标题与正文同源；
        //  - 主会话关着思考 → 发 reasoning:{"effort":"none"}（不再用 thinking:{type:disabled}：
        //    实测它会把思考塞进 content 正文，reasoning_tokens 归 0 只是假象）。
        // 兜底仍是提示词里的「标题：」落款格式，由 sanitize 的 TITLE_LABEL 优先采信。
        val plan = ReasoningEffort.plan(
            endpoint = ReasoningEffort.classify(baseUrl, model),
            thinkingEnabled = thinkingEnabled,
            storedLevel = reasoningLevel,
        )
        plan.topLevelEffort?.let { put("reasoning_effort", it) }
        plan.reasoningObjectEffort?.let { put("reasoning", JSONObject().put("effort", it)) }
        plan.thinkingType?.let { put("thinking", JSONObject().put("type", it)) }
        plan.enableThinking?.let { put("enable_thinking", it) }
    }

    private fun postChatCompletions(
        baseUrl: String,
        apiKey: String,
        insecureSkipVerify: Boolean,
        timeoutMs: Int,
        body: JSONObject,
        sessionId: String? = null,
    ): String {
        // 与对话路径同款拼接规则：允许填网关根（.../v1）或完整端点
        var url = baseUrl.trim().trimEnd('/')
        if (!url.endsWith("/chat/completions")) url = "$url/chat/completions"
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"

        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        if (insecureSkipVerify && conn is HttpsURLConnection) {
            conn.sslSocketFactory = INSECURE_SOCKET_FACTORY
            conn.hostnameVerifier = INSECURE_HOSTNAME_VERIFIER
        }
        conn.requestMethod = "POST"
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "mcp/1.0")
        // OpenCode Go（opencode.ai）强制要求稳定的会话标识头，缺了直接 400
        // 「Request is missing x-opencode-session and cannot be routed efficiently」。
        // 与 OpenAIClient 同一口径：只在指向该网关时发，别给其它供应商塞无意义的自定义头。
        if (isOpenCodeGateway(baseUrl)) {
            conn.setRequestProperty("x-opencode-session", openCodeSessionId(sessionId))
        } else if (isZenGateway(baseUrl)) {
            // OpenCode Zen（如 token.sensenova.cn 的 `/v1` 网关）按订阅制鉴别模型白名单。
            // 实测：换成订阅里没有的模型名，服务端回
            //   400 {"error":{"type":"server_error","message":"Model xxx isn't included in OpenCode Go."}}
            // 标题属于「附加请求」，同样带上会话头，跟对话路径保持同一套身份口径。
            conn.setRequestProperty("x-opencode-session", openCodeSessionId(sessionId))
        }
        if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.doOutput = true
        try {
            conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(body.toString()) } }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw java.io.IOException("HTTP $code：${text.take(200)}")
            return text
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 是否为 OpenCode Go 网关（opencode.ai）。
     *
     * 该网关用 x-opencode-session 做路由亲和与提示缓存，值必须**稳定**：
     * 同一会话内不能变，更不能每次请求随机生成（会被判为会话漂移，路由优化失效）。
     */
    private fun isOpenCodeGateway(baseUrl: String): Boolean =
        "opencode.ai" in baseUrl.lowercase()

    /**
     * 是否为 OpenCode Zen 系网关（opencode.ai 之外的 `/v1` 中转，如 token.sensenova.cn）。
     *
     * 这类网关与 OpenCode Go 共用一套「订阅 + 模型白名单」校验，日志里
     * `Model xxx isn't included in OpenCode Go.` 就是这套校验的报错文案。
     * 与 [isOpenCodeGateway] 分开判断，是因为两者的**强制**语义不同：
     * 前者缺会话头直接 400，后者只是身份 / 计费口径，容错更宽。
     */
    internal fun isZenGateway(baseUrl: String): Boolean =
        "sensenova.cn" in baseUrl.lowercase()

    /**
     * 本对象发出的 OpenCode 会话 id：优先用调用方给的 App 会话 id，
     * 拿不到时用进程内固定 UUID 兜底（满足「稳定」要求即可）。
     */
    private fun openCodeSessionId(sessionId: String?): String =
        sessionId?.takeIf { it.isNotBlank() } ?: fallbackSessionId

    /** 兜底会话 id：进程内固定，重启才换。 */
    private val fallbackSessionId: String by lazy {
        "agent-toolbox-title-" + java.util.UUID.randomUUID().toString()
    }

    /**
     * 剥掉推理型模型回退字段里的思考过程噪音，只留可能的标题行。
     * 整段都是思考过程时返回空串，让上层走「生成失败」而非拿噪音当标题。
     */
    private fun stripThinking(raw: String): String {
        if (raw.isBlank()) return ""
        val noiseLine = Regex(
            "^(thinking[ ]*process[ ]*:?[ ]*|analyze the request|step[ ]*[0-9]+|[0-9]+[.]|[-*+][ ]+|#{1,6}[ ]*|[*]{2}[^*]+[*]{2}$)",
            RegexOption.IGNORE_CASE
        )
        return raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { line -> line.isNotEmpty() && !noiseLine.containsMatchIn(line) }
            .orEmpty()
    }

    private fun extractContent(body: String): String = extractContentDetailed(body).text

    /** 抽取结果：正文之外还带上「为什么空」，便于日志区分「上游没答」和「答了但被截断」。 */
    internal data class Extracted(val text: String, val finishReason: String, val reasoningChars: Int)

    internal fun extractContentDetailed(body: String): Extracted {
        return runCatching {
            val choices = JSONObject(body).optJSONArray("choices") ?: return Extracted("", "", 0)
            if (choices.length() == 0) return Extracted("", "", 0)
            val first = choices.optJSONObject(0) ?: return Extracted("", "", 0)
            val finish = first.optString("finish_reason", "")
            val msg = first.optJSONObject("message")
            val reasoningChars = (msg?.optString("reasoning_content", "").orEmpty().length)
                .coerceAtLeast(msg?.optString("reasoning", "").orEmpty().length)
            // 推理型模型（如 sensenova 系列）非流式响应常把正文放在 reasoning_content，
            // 而 content 为空串；不认这个字段会抽空，表现为「标题为空，跳过」。
            // 注意：reasoning 字段里装的往往是「Thinking Process: ...」整段推理，
            // 直接回退会让 sanitize 拿到一坨噪音。此处先剥掉思考过程，只留可能的标题行。
            val text = msg?.optString("content", "").orEmpty()
                .ifBlank { stripThinking(msg?.optString("reasoning", "").orEmpty()) }        // sensenova 网关实测用此字段
                .ifBlank { stripThinking(msg?.optString("reasoning_content", "").orEmpty()) }  // 兼容其它推理网关
                .ifBlank { first.optString("text", "") }
            Extracted(text, finish, reasoningChars)
        }.getOrDefault(Extracted("", "", 0))
    }

    /**
     * 思考段的结束标记。模型把思考写进 content 时会用 `</think` 收尾
     * （实测 sensenova 输出 `…符合字数要求。</think>标题：简单问候`），
     * 标记之前全是过程，之后才是真正的答案。
     */
    private val THINK_CLOSE = Regex("</think[^>]*>", RegexOption.IGNORE_CASE)

    /**
     * 模型显式标注的标题行前缀：「标题：」「标题:」「Title:」。
     *
     * 分隔符后的空白要连全角空格一起吃掉：模型常写「标题：　修复崩溃」，`[ ]` 只认半角，
     * 剩下的全角空格会让「：」留在行内，后面 isProse 按「句中句读」把整行判成散文。
     */
    private val TITLE_LABEL = Regex("^(标题|title)[ 　]*[:：][ 　]*", RegexOption.IGNORE_CASE)

    /**
     * 复述型行：「用户消息：xxx」「输入：xxx」——模型偷懒抄题干，不是标题。
     *
     * 必须以行首锚定（上面已写 `^`）且只用 [matches] 语义匹配行首片段。别改成 `containsMatchIn`：
     * 「输入」是跨词常用词（「标题：接入DeepSeek…」第 3 个字符就是「输入」），一旦允许行内匹配，
     * 模型正规输出的标注行会被整行当成复述行剪掉，候选集变空 → sanitize 返回空串 →
     * 线上表现就是「明明有标题却记成标题为空」。
     */
    private val REPEAT_LINE = Regex(
        "^(用户(消息|输入|说|发来)|输入|input|user)[ ]*[:：]",
        RegexOption.IGNORE_CASE
    )

    /** 标题允许出现的首尾标点，判定与清洗时统一用这一份。 */
    private val TITLE_PUNCT = charArrayOf(
        '。', '，', '、', '；', '：', '！', '？', '.', ',', ';', ':', '!', '?', '~', '-', '—'
    )

    /**
     * 自我描述口吻：「我需要 / 这是一个 / 标题应 / 候选标题」——模型在讲它打算怎么起名，
     * 不是标题本身。刻意不含「可以 / 应该 / 分析」——「应该如何处理冲突」是正常标题。
     */
    private val PROSE_HINT = Regex(
        "我需要|这是一个|标题应|候选标题|用户意图|分析用户",
        RegexOption.IGNORE_CASE
    )

    /**
     * 判断一行是不是「散文式的思考」而非标题。
     *
     * 判据（任一命中即为散文）：
     *  - 剥掉首尾标点后仍超过 [MAX_TITLE_CHARS] 字；
     *  - 句中（去掉末位标点后）还夹着句读——标题不会在中间断句；
     *  - 带自我描述口吻（见 [PROSE_HINT]）。
     *
     * 注意末尾的句号不算：模型常给标题补一个句号收尾，那是标题不是分析。
     */
    private fun isProse(line: String, allowTruncate: Boolean = false): Boolean {
        // 量长度、找句读都针对**正文**，不能带上模型落款用的「标题：」前缀：
        // 「标题：接入DeepSeek搜索抓取API」剥完前缀只有 14 字，带上前缀就是 16 字，
        // 再长一个字就会被「超长即散文」误杀——前缀只是格式噪音，不该参与内容判据。
        val core = line.replaceFirst(TITLE_LABEL, "").trim(*TITLE_PUNCT).trim()
        if (core.isEmpty()) return true
        // 超长只在「择优」时算散文特征；判「整段都是散文」时不看长度，
        // 否则一句超长的分析会被当成候选，截断后变成半句标题。
        if (!allowTruncate && core.length > MAX_TITLE_CHARS) return true
        if (PROSE_HINT.containsMatchIn(core)) return true
        // 句中句读：核心部分去掉最后一个字符后仍含句读
        val body = if (core.length > 1) core.substring(0, core.length - 1) else ""
        return body.any { c -> c in TITLE_PUNCT } || body.contains('。')
    }

    /** 是否为 ASCII 字母或数字（英文单词/版本号/接口名里的合法字符）。 */
    private fun isAsciiWordChar(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')

    /**
     * 清洗模型输出为可用的标题。
     *
     * 即便提示词说了「不加引号不加标点」，模型仍可能照抄成 `「标题」` 或 `标题：xxx`、
     * 或包一层 markdown 代码块。这里统一剥掉，避免列表里出现引号套引号。
     *
     * internal 以便单测直接覆盖（这是纯函数，也是本文件最容易出错的地方）。
     */
    internal fun sanitize(raw: String): String {
        var s = raw.trim()
        // 去掉 markdown 代码围栏
        s = s.replace(Regex("^```[a-zA-Z]*\\s*"), "").replace(Regex("\\s*```$"), "").trim()
        // 有思考结束标记就只留标记之后的部分——那才是答案。
        // 实测样本：`…符合字数要求。</think>标题：简单问候`，标记前全是过程。
        // 不先切这一刀，下面按行挑最短的会挑中「构思标题：」这种过程小标题。
        val afterThink = s.split(THINK_CLOSE).lastOrNull()?.trim().orEmpty()
        if (afterThink.isNotEmpty()) s = afterThink
        // 过滤推理噪音行：若网关忽略 enable_thinking 仍把推理过程放进正文，
        // 这些行（Thinking Process / 步骤编号 / 纯 markdown 标记）不是标题，跳过。
        // 用字符类代替反斜杠转义（[0-9] 代 \d、[ ] 代 \s），规避 Kotlin 字符串转义。
        val noiseLine = Regex(
            "^(thinking[ ]*process[ ]*:?[ ]*|analyze the request|step[ ]*[0-9]+|[0-9]+[.]|[-*+][ ]+|#{1,6}[ ]*|[*]{2}[^*]+[*]{2}$)",
            RegexOption.IGNORE_CASE
        )
        // 只做「行」的切分，**不要**在这之前把「标题：」前缀整段剥掉：
        // 「这一行是模型明确标注的标题」是唯一不需要猜的信号，剥早了就只能靠长度和句读猜。
        // 噪音行与复述行的过滤也只服务于「猜」那一路，见下面两个通道的注释。
        val lines = s.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return ""

        // 第一优先：模型显式标注的「标题：xxx」。只要出现就直接采信——哪怕它排在整段思考的最后一行。
        //
        // 取**最后**一个标注而不是第一个：模型常先写「构思标题：」这种过程小标题，
        // 真正落款在末尾（实测样本 `构思标题：… </think>标题：简单问候`）。
        // 标注行本身是「标题：简单问候」，按散文判据它带冒号会被误杀，
        // 这里只看剥掉前缀后的内容，不看整行。
        //
        // 候选源取**未过滤的 lines**，而不是下面那套「猜标题」用的候选集：标注是模型的显式落款，
        // 不该受为「猜」设计的启发式管辖。曾经的线上故障正是这么来的——REPEAT_LINE 里含「输入」
        // 这种跨词常用词，「标题：接入DeepSeek搜索抓取API」命中它被整行剪掉，候选集变空后
        // 直接 return ""，标注分支连执行机会都没有，日志只剩一句「标题为空或清洗后为空」。
        // 这里仍要挡掉噪音行（`1. xxx` / `**粗体**` 之类）：它们前面的「标题：」是过程随笔，不是落款。
        val labelled = lines
            .filter { TITLE_LABEL.containsMatchIn(it) && !noiseLine.containsMatchIn(it) }
            .map { it.replaceFirst(TITLE_LABEL, "").trim() }
            .lastOrNull { it.isNotEmpty() && !isProse(it) }
        if (labelled != null) {
            s = labelled
        } else {
            // 第二/三优先：没有可采信的标注，只能猜。此处才需要先剔掉噪音行与
            // 「用户消息：xxx」这类复述行——它们字数往往和正常标题差不多，留着会误导「挑最短」。
            // 先剥句读再判散文：标题末尾带个句号是常态（「修复登录崩溃。」），
            // 不能因为有个句号就把它当成分析句——句读只在句中才算散文特征。
            val candidates = lines.filter { line ->
                !noiseLine.containsMatchIn(line) && !REPEAT_LINE.containsMatchIn(line)
            }
            if (candidates.isEmpty()) return ""
            // 挑「像标题」的——剥句读后不超上限、句中无句读，取最短的一条（标题通常比分析短得多）。
            val clean = candidates.filter { !isProse(it) }
            if (clean.isNotEmpty()) {
                s = clean.minByOrNull { it.length }!!
            } else {
                // 一条像样的都没有。若整段都是散文式思考，判为生成失败，
                // 不要拿半句分析当标题——「用户发来"你好"，这是一个简单的」就是这么来的。
                if (candidates.all { isProse(it, allowTruncate = true) }) return ""
                // 否则退回最短候选，交给下面的截断兜底：宁可截出半句，也好过标题空着。
                s = candidates.minByOrNull { it.length }!!
            }
        }
        // 兜底再剥一次前缀（labelled 分支已剥，此处对第二/三优先的候选生效）
        s = s.removePrefix("标题：").removePrefix("标题:").trim()
        // 剥掉成对的引号 / 书名号 / 方括号
        val pairs = listOf('"' to '"', '\'' to '\'', '「' to '」', '『' to '』', '《' to '》', '[' to ']', '【' to '】')
        var changed = true
        while (changed && s.length >= 2) {
            changed = false
            for ((open, close) in pairs) {
                if (s.first() == open && s.last() == close) {
                    s = s.substring(1, s.length - 1).trim()
                    changed = true
                    break
                }
            }
        }
        // 去掉首尾标点（中英文），标点表与 isProse 共用一份
        s = s.trim(*TITLE_PUNCT).trim();
        // 超长直接截断：宁可标题短一点，也不要列表里被 ellipsize 掉后半句。
        // 按码点截、不按 Char 截：`take(n)` 数的是 UTF-16 单元，emoji 之类代理对会被从中间劈开，
        // 留下一个孤立高位代理——渲染成乱码，写进数据库还是非法字符。
        if (s.codePointCount(0, s.length) > MAX_TITLE_CHARS) {
            s = s.substring(0, s.offsetByCodePoints(0, MAX_TITLE_CHARS))
            // 硬截可能把最后一个词劈成半个（「…抓取API」被截成「…抓取AP」）。
            // 只在劈开处左边还是 ASCII 字母/数字时才退到词边界——中文标题里常常直接连写英文名，
            // 那一段没有空格可退，只能退到 ASCII 词首。
            // 不能退到「非字母」为止：中文也算 letter，整个中文标题会被退成空串。
            var cut = s.length
            while (cut > 0 && isAsciiWordChar(s[cut - 1])) cut--
            s = if (cut > 0) s.substring(0, cut).trim(*TITLE_PUNCT).trim() else s
        }
        return s
    }
}
