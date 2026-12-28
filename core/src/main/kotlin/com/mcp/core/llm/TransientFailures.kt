package com.mcp.core.llm

/**
 * 一次上游失败的类别 —— **只用来回答一个问题：值不值得再试一次**。
 *
 * 为什么要有这个枚举，而不是各调用点自己拼一串 `contains`：
 * 同一个错误在仓库里有三处在判（客户端主链路、子 Agent 循环、兼容接口），
 * 三处的关键词表各写各的，于是同一个 `unexpected end of stream`
 * 在一处被认成「可以重试」、在另两处被当成「致命错误直接放弃」。
 * 用户看到的就是「同样的网络抖动，有时自动恢复了，有时直接报错」。
 * 这不是「三份实现略有差异」，是**同一个事实被三种口径解释**。
 */
enum class FailureKind {
    /** 余额 / 配额耗尽：再试只会继续失败，而且用户要的是「该充值了」而不是重试。 */
    QUOTA,

    /** 鉴权失败：密钥错 / 无权限，重试一百次也一样。 */
    AUTH,

    /** 被上游明确拒绝的请求（4xx 参数、内容违规等）：重发同一份内容没有意义。 */
    REJECTED,

    /** 限流：退避重试通常能过。 */
    RATE_LIMIT,

    /** 网络层断了：连接被重置 / 提前关闭 / DNS 失败。 */
    NETWORK,

    /** 等待超时（含读写超时与空闲超时）。 */
    TIMEOUT,

    /** 上游 5xx 或明确的「上游暂不可用」文案（网关把内部错误包成 400 也算这一类）。 */
    UPSTREAM,

    /** 认不出来。**不重试**：宁可少试一次，也不要在真错误上空转。 */
    UNKNOWN,
}

/**
 * 给前端 / 日志用的短标识（`rate_limit` / `network` …）。
 *
 * 为什么要有它：前端按这个值决定倒计时横幅的措辞（「服务限流，N 秒后重试」
 * 与「连接中断，N 秒后重试」是两种事，用同一句会让人以为是限流）。
 * 取值稳定、可持久化，不要改成枚举名（`RATE_LIMIT` 那种是内部标识）。
 */
fun FailureKind.wireReason(): String = when (this) {
    FailureKind.QUOTA -> "quota"
    FailureKind.AUTH -> "auth"
    FailureKind.REJECTED -> "rejected"
    FailureKind.RATE_LIMIT -> "rate_limit"
    FailureKind.NETWORK -> "network"
    FailureKind.TIMEOUT -> "timeout"
    FailureKind.UPSTREAM -> "upstream"
    FailureKind.UNKNOWN -> "unknown"
}

/**
 * 「这次失败值不值得再试一次」的**唯一**判定处。
 *
 * ## 为什么必须收敛成一处
 *
 * 三处调用点原本各有一份关键词表：
 *
 * | 位置 | 认「限流」 | 认「网络抖动」 |
 * |---|---|---|
 * | 客户端主链路 `OpenAIClient` | ✅ | ✅ 但**不含** `unexpected end of stream` |
 * | 子 Agent `AgentOrchestrator` | ✅ | ❌ 只认限流 |
 * | 兼容接口 `OpenAICompatEndpoint` | ✅ | ✅ 含 `unexpected end of stream` |
 *
 * 于是同一次网络抖动，走主链路会直接报错、走兼容接口却能自愈；
 * 派给子 Agent 的活更是一次都不重试（它的判据只有 `rate_limit` / `过于频繁`）。
 * 三份表迟早会继续漂移，收敛到一处之后「能不能重试」只有一个答案。
 *
 * ## 判定顺序（顺序本身就是契约）
 *
 * 1. **配额 → 鉴权**：这两个必须最先判。一条「insufficient balance」里同时含
 *    `insufficient`，而一条限流文案里也可能顺带提到余额；先判可重试就会在
 *    「钱没了」的情况下无限退避重试。
 * 2. **限流 → 网络 → 超时 → 上游文案**：这些是「看到就该重试」的强信号。
 *    必须排在状态码判定之前 —— 网关常把上游 400 包装着转发，
 *    正文里带着 `upstream request failed`，按状态码先判会误杀成「拒绝」。
 * 3. **状态码**：5xx / 429 可重试，其余 4xx 视为拒绝。
 * 4. 都不命中 → [FailureKind.UNKNOWN]，不重试。
 *
 * ## 状态码为什么用「边界匹配」而不是 `contains("502")`
 *
 * 裸 `contains` 会把 `exit_code=1502`、路径里的 `/5020/`、任务号 `task_503...`
 * 都当成 502/503，于是「一个不该重试的业务错误」被反复重发。
 * 这里要求状态码前后都不是数字（`(?<!\\d)…(?!\\d)`），误判面小得多。
 *
 * ## `eof` 为什么要收紧
 *
 * 老实现用 `contains("eof")`，`geoff`、`anteof` 这类字串都会命中。
 * 真正的 EOF 异常文案只有两种形态：`EOFException`（类名）与独立的 `EOF` 词，
 * 所以这里只认 `eofexception` 与独立的 `EOF`。
 */
object TransientFailures {

    /** 可重试的状态码：429 与 5xx（含 OpenAI 常用的 529 overloaded）。 */
    private val RETRYABLE_STATUS = Regex("""(?<!\d)(429|500|502|503|504|529)(?!\d)""")

    /** 明确的「这次请求本身不对」：重发同一份内容不可能变好。 */
    private val REJECTED_STATUS = Regex("""(?<!\d)(400|401|403|404|405|409|413|422)(?!\d)""")

    /** 独立的 EOF 词（不含 EOFException 这种连写，那种由下面的关键词覆盖）。 */
    private val EOF_WORD = Regex("""\beof\b""")

    private val QUOTA = listOf(
        "insufficient quota", "insufficient balance", "insufficient credits",
        "quota exceeded", "quota exhausted", "quota reached",
        "out of credits", "balance depleted", "credit balance",
        "余额不足", "额度不足", "配额",
    )

    private val AUTH = listOf(
        "unauthorized", "invalid api key", "incorrect api key",
        "invalid_api_key", "forbidden", "no permission", "permission denied",
        "鉴权失败", "无权访问", "密钥无效",
    )

    private val RATE_LIMIT = listOf(
        "rate_limit", "rate limit", "ratelimit", "too many requests",
        "过于频繁", "请求频繁", "频率限制", "限流",
    )

    private val NETWORK = listOf(
        "connection reset", "connection refused", "connection aborted",
        "broken pipe", "unexpected end of stream", "premature close",
        "network is unreachable", "no route to host", "unknownhost",
        "unknown host", "stream was reset", "socketexception",
        "eofexception", "sslhandshake", "handshake",
        "连接中断", "连接失败", "连接被拒绝", "连接被重置",
        "网络不可达", "流中断", "协议中断",
    )

    private val TIMEOUT = listOf(
        "timeout", "timed out", "read timed out", "connect timed out",
        "超时",
    )

    private val UPSTREAM = listOf(
        "service unavailable", "bad gateway", "gateway timeout",
        "temporarily unavailable", "endpoint is unavailable",
        "upstream request failed", "upstream request", "upstream error",
        "overloaded", "server overloaded", "internal server error",
        "上游不可用", "服务暂不可用", "网关错误",
    )

    /**
     * 判断类别。
     *
     * @param message  上游给的文案（可以是 `HTTP 500: xxx` 这种已包装形态，也可以是裸文案）
     * @param httpCode HTTP 状态码；未知传 0（负数也按未知处理）
     */
    fun classify(message: String?, httpCode: Int = 0): FailureKind {
        val m = message?.lowercase().orEmpty()
        // 1. 配额 / 鉴权最先判：它们是「再试也没用」里的最强证据，见类注释。
        if (m.isNotBlank()) {
            if (QUOTA.any { m.contains(it) }) return FailureKind.QUOTA
            if (AUTH.any { m.contains(it) }) return FailureKind.AUTH
        }
        // 2. 强信号关键词（限流 / 网络 / 超时 / 上游）：必须早于状态码判定。
        if (m.isNotBlank()) {
            if (RATE_LIMIT.any { m.contains(it) }) return FailureKind.RATE_LIMIT
            if (NETWORK.any { m.contains(it) } || EOF_WORD.containsMatchIn(m)) return FailureKind.NETWORK
            if (TIMEOUT.any { m.contains(it) }) return FailureKind.TIMEOUT
            if (UPSTREAM.any { m.contains(it) }) return FailureKind.UPSTREAM
        }
        // 3. 状态码。
        if (httpCode > 0) {
            if (httpCode == 429) return FailureKind.RATE_LIMIT
            if (httpCode in 500..599) return FailureKind.UPSTREAM
            if (httpCode in 400..499) return FailureKind.REJECTED
        }
        if (m.isNotBlank()) {
            if (RETRYABLE_STATUS.containsMatchIn(m)) return FailureKind.UPSTREAM
            if (REJECTED_STATUS.containsMatchIn(m)) return FailureKind.REJECTED
        }
        return FailureKind.UNKNOWN
    }

    /**
     * 这次失败值不值得退避后再试一次。
     *
     * 供三处调用点共用：主链路、子 Agent 循环、兼容接口。
     * 语义上等价于「[classify] 的结果属于可重试的几类」。
     */
    fun isRetryable(message: String?, httpCode: Int = 0): Boolean =
        when (classify(message, httpCode)) {
            FailureKind.RATE_LIMIT, FailureKind.NETWORK, FailureKind.TIMEOUT, FailureKind.UPSTREAM -> true
            else -> false
        }

    /**
     * 给用户/日志的一句话解释（中文）。
     *
     * 为什么需要它：原始文案是 `unexpected end of stream on com.android.okhttp.Address@99ff9f63`
     * 这种，直接甩给用户等于什么都没说。这里回一句人话，原文仍由调用方另行保留。
     */
    fun explain(kind: FailureKind): String = when (kind) {
        FailureKind.QUOTA -> "余额或配额已用尽，请充值后重试"
        FailureKind.AUTH -> "鉴权未通过，请检查密钥与权限"
        FailureKind.REJECTED -> "上游拒绝了这次请求（内容或参数不合规）"
        FailureKind.RATE_LIMIT -> "请求过于频繁，稍后会自动重试"
        FailureKind.NETWORK -> "网络连接被中断，稍后会自动重试"
        FailureKind.TIMEOUT -> "等待上游超时，稍后会自动重试"
        FailureKind.UPSTREAM -> "上游服务暂时不可用，稍后会自动重试"
        FailureKind.UNKNOWN -> "请求失败（未识别的错误）"
    }
}
