package com.mcp.compaction

import com.mcp.llm.ChatMessage
import com.mcp.toolbox.ToolDef
import kotlin.math.roundToInt

/**
 * 上下文压缩策略——对齐 deepseek-harness dsh-compaction-basic 的设计（纯策略，无 Android / LLM 客户端依赖）。
 *
 * 移植自 deepseek-harness 的核心机制：
 * 1. **压力阈值（模型感知）**——threshold = contextWindow × thresholdRatio，而非硬编码 token 数；
 *    模型窗口由 [contextWindowFor] 按已知模型表解析，未知模型回退 [DEFAULT_CONTEXT_WINDOW]。
 * 2. **Token 预算保留**——retain = contextWindow × retainRatio，从尾部累计 token 直到预算，
 *    另设最小消息条数地板，防止把整段对话都摘要掉。
 * 3. **Tool-pairing 平衡切点**——切点必须位于"工具调用已全部闭合"的位置：
 *    绝不切断 assistant(tool_calls) 与其 tool 结果对（否则 OpenAI 协议 400）。
 * 4. **收敛验证**——摘要检查点必须明显小于被替换范围（shrink 验证），
 *    不缩小时由调用方降级为模型无关截断；替换后仍超阈值可递归再压一轮（合并旧检查点）。
 * 5. **溢出分类**——[isContextWindowExceededError] 识别 provider 的上下文窗口溢出错误，
 *    供上层走溢出恢复路径（绕过正常压力阈值）。
 */
class ContextCompactor(
    /** 触发压缩的阈值比例（默认 0.8，与 deepseek-harness 一致）。 */
    val thresholdRatio: Double = DEFAULT_THRESHOLD_RATIO,
    /** 保留最近消息的 token 预算比例（默认 0.16，与 deepseek-harness 一致）。 */
    val retainRatio: Double = DEFAULT_RETAIN_RATIO,
    /** 最小保留消息条数（含最新用户消息），防止过度压缩。 */
    val minRetainMessages: Int = MIN_RETAIN_MESSAGES,
    /**
     * 单条工具结果剪枝阈值（**Unicode code point** 数，非 UTF-16 长度）。
     * 超出则保留头 [pruneHeadChars] + 尾 [pruneTailChars]，中间替换成省略标记。
     * 默认值对齐 deepseek-harness compaction-tool-result-pruner 的
     * `DEFAULTS`（thresholdChars 8192 / headChars 4096 / tailChars 1024）——
     * 那套默认值是照 coding-agent 的工具输出（文件内容、构建日志）调的。
     */
    val toolResultMaxChars: Int = PRUNE_THRESHOLD_CHARS,
    /** 剪枝保留的头部字符数（code point）。 */
    val pruneHeadChars: Int = PRUNE_HEAD_CHARS,
    /** 剪枝保留的尾部字符数（code point）。 */
    val pruneTailChars: Int = PRUNE_TAIL_CHARS,
    /**
     * 压缩自身调用预留的 token（对齐 dsh `BasicCompactionConfig.headroomTokens`）。
     *
     * 阈值会额外受 `window - headroomTokens` 约束：触发压缩时输入已接近阈值，
     * 摘要请求自身还要再带一份 prompt，不预留就会出现「压缩把自己顶超」。
     */
    val headroomTokens: Int = DEFAULT_HEADROOM_TOKENS
) {

    /**
     * 输出预留的实际扣除量（token）：min(max_tokens, window × [OUTPUT_RESERVE_RATIO])。
     *
     * 见 [thresholdTokens] 的注释：max_tokens 是上限不是预留，必须封顶，
     * 否则大窗口 + 大 max_tokens 会把半个窗口的输入空间永久冻结。
     *
     * @return 0 表示不预留（max_tokens 未设置或非正）。
     */
    private fun outputReserveTokens(window: Int, reservedOutputTokens: Int): Int {
        if (reservedOutputTokens <= 0) return 0
        val cap = (window * OUTPUT_RESERVE_RATIO).toInt()
        return minOf(reservedOutputTokens, cap).coerceAtLeast(0)
    }

    /**
     * 当前模型对应的压缩触发阈值（token）：
     * threshold = min(window × thresholdRatio, window − 输出预留 − headroom, maxInput)。
     *
     * 三项各自的职责（对齐 dsh resolveCompactSpec 的 thresholdTokens）：
     * 1. window × ratio（0.8）：压力比例，留出 20% 给生成/思考。
     * 2. window − 输出预留 − headroom：输入侧阈值必须给本轮请求的输出预算留位置。
     *    少了这一项，输入刚好卡在 window×0.8 时，再加上一份完整输出就超出窗口，
     *    provider 直接以 finish_reason=length 截断——内容丢失，且不是本地能拦的。
     *    上游 dsh 用 reservedCompletionTokens 表达同一件事。
     * 3. maxInput：用户手填的「最大输入」硬上限，与前两项取小者。
     *
     * ⚠️ 输出预留**必须封顶**（见 [OUTPUT_RESERVE_RATIO]），不能直接扣满 max_tokens。
     *
     * max_tokens 是「上限」不是「预留」：请求声明 393216 只表示「若需要最多吐这么多」，
     * 实际一轮往往只吐几十到几千 token。旧实现直接扣满 max_tokens，等于把
     * 「理论上可能」当成「实际上必然」，后果是——
     *   窗口 1,048,576、max_tokens 393,216（模型官方上限，用户无权调小）时，
     *   阈值被压到 655,360（62.5% 窗口），其中 37.5% 的输入空间为一个每轮只用几十
     *   token 的上限永久冻结。用户看到的是「我有 1M 窗口却只能用 63 万」。
     *
     * 封顶后：输出预留 = min(max_tokens, window × OUTPUT_RESERVE_RATIO)，
     * 同参数下阈值回到 838,860（80% 窗口），可用输入 +19.2 万。
     * 代价是极端长输出时可能撞 finish_reason=length —— 那由
     * CONTEXT_OVERFLOW_PATTERNS 的溢出恢复路径兜底，不该由压缩阈值来防。
     *
     * @param windowOverride 用户手填的上下文窗口（tokens）；>0 时覆盖模型表/默认推断。
     * @param maxInputOverride 用户手填的最大输入（tokens）；>0 时作为阈值上限。
     * @param reservedOutputTokens 本轮请求的输出预算（max_tokens）；>0 时从窗口里扣除，
     *   但扣除量封顶为 window × OUTPUT_RESERVE_RATIO。
     *   0 表示不预留（退化为旧口径：窗口比例与 maxInput 取小）。
     */
    fun thresholdTokens(
        model: String?,
        windowOverride: Int = 0,
        maxInputOverride: Int = 0,
        reservedOutputTokens: Int = 0,
        headroom: Int = headroomTokens,
    ): Int {
        val window = if (windowOverride > 0) windowOverride else contextWindowFor(model)
        // 对齐 dsh resolveCompactSpec：**两级连续扣减**，先扣输出预算再扣 headroom。
        //
        // 旧实现是「各自独立取 min」，等价于只扣 max(output, headroom)：
        //   window=128000, output=8192, headroom=8192
        //     正确（连续扣）= 111616，旧实现 = 119808 —— 阈值高 8192，
        //     压缩触发偏晚，更容易撞上游 finish_reason=length 截断。
        var budget = window
        // 输出预留：输入 + 输出必须放得进窗口。
        //
        // **封顶**：max_tokens 是上限不是预留，直接扣满会在大窗口 + 大 max_tokens
        // 的组合下冻结半个窗口（1M 窗口扣 39 万 → 阈值只剩 62.5%）。详见函数注释。
        val outputReserve = outputReserveTokens(window, reservedOutputTokens)
        if (outputReserve > 0 && outputReserve < budget) {
            budget -= outputReserve
        }
        // 压缩自身调用的预留：触发压缩那一轮输入已逼近阈值，摘要请求还要再带一份 prompt。
        // 不留余量会出现「刚到阈值就压缩，压缩请求自己把上下文顶超」→ 压缩失败 → 降级截断。
        if (headroom > 0 && headroom < budget) {
            budget -= headroom
        }
        var threshold = minOf((window * thresholdRatio).toInt(), budget)
        // 用户手填的「最大输入」是硬上限，优先于一切推断。
        if (maxInputOverride > 0) threshold = minOf(threshold, maxInputOverride)
        return threshold.coerceAtLeast(1)
    }

    /**
     * 当前模型对应的保留预算（token）：retain = (window − 输出预留) × retainRatio。
     *
     * 保留预算从**可装输入的窗口**里算，而不是从总窗口算：总窗口里有一块要留给输出
     * （见 [thresholdTokens] 的 reservedOutputTokens）。按总窗口算会高估能保留的量，
     * 压缩后仍可能超阈值。0 = 不预留（退化为旧口径 window × retainRatio）。
     *
     * @param windowOverride 用户手填的上下文窗口（tokens）；>0 时覆盖模型表/默认推断。
     * @param reservedOutputTokens 本轮请求的输出预算（max_tokens）；>0 时先从窗口里扣除。
     */
    fun retainTokensFor(
        model: String?,
        windowOverride: Int = 0,
        reservedOutputTokens: Int = 0,
    ): Int {
        val window = if (windowOverride > 0) windowOverride else contextWindowFor(model)
        val reserve = outputReserveTokens(window, reservedOutputTokens)
        val budget = if (reserve > 0 && reserve < window) window - reserve else window
        return (budget * retainRatio).toInt()
    }

    // ── Token 计量（对齐 dsh token-meter 的双轨：heuristicTokens ↔ tokens）────

    /**
     * 启发式估算的校准系数：真实 token / 启发式 token 的指数滑动平均。
     *
     * 纯字符数启发式（`chars/3 + 12`）对中文、代码、JSON Schema 的偏差可达 2 倍以上：
     * 中文按 code point 算约 1 字/token 而非 1/3，JSON 的括号与键名则远密于 3 字符/token。
     * dsh 因此同时维护 `heuristicTokens`（估算）与 `tokens`（provider 回传、按路由计价），
     * 并用后者持续校准前者。这里做同样的事，否则压缩阈值会系统性失真——
     * 估低了直到上下文溢出才被动恢复，估高了则在窗口还很宽裕时白白丢上下文。
     */
    @Volatile
    private var tokenScale: Double = 1.0

    /** 已用于校准的样本数（0 = 尚未拿到任何 provider 上报值，仍为纯启发式）。 */
    @Volatile
    private var calibratedSamples: Int = 0

    /** 当前校准系数（诊断/日志用）。 */
    val tokenScaleValue: Double get() = tokenScale

    /** 是否已完成至少一次校准。 */
    val isCalibrated: Boolean get() = calibratedSamples > 0

    /**
     * 用 provider 上报的真实 prompt token 数校准启发式估算。
     *
     * @param promptTokens 响应 usage.prompt_tokens（route-priced，含 tools 与 system）。
     * @param heuristicTokens 同一请求按 [rawEstimateTokens] + [rawEstimateToolsTokens]
     *   算出的**未校准**估算值。必须传未校准值：若传已乘过 [tokenScale] 的结果，
     *   比值恒为 1，校准会自我抵消成空转。
     */
    fun calibrate(promptTokens: Int, heuristicTokens: Int) {
        if (promptTokens <= 0 || heuristicTokens <= 0) return
        val ratio = (promptTokens.toDouble() / heuristicTokens).coerceIn(MIN_TOKEN_SCALE, MAX_TOKEN_SCALE)
        // 首个样本直接采信；之后走 EMA（α=0.3）——单次观测噪声很大
        // （工具定义条数、多模态附件、网关自身的计费口径都会扰动），
        // 但长期偏移必须收敛，故只用新样本拉动三成。
        val next = if (calibratedSamples == 0) ratio
        else tokenScale * (1.0 - EMA_ALPHA) + ratio * EMA_ALPHA
        tokenScale = next.coerceIn(MIN_TOKEN_SCALE, MAX_TOKEN_SCALE)
        calibratedSamples++
    }

    /**
     * **未校准**的粗估 token 数。
     *
     * 逐项照抄 deepseek-harness `packages/llm/token-meter/src/estimate.ts`：
     *  - 密度 [CHARS_PER_TOKEN] = 4，**不区分中英文**（旧实现用 /3，系统性高估约 33%，
     *    导致压缩阈值提前触发、面板占比虚高）；
     *  - 每个内容块 [BLOCK_OVERHEAD]、每条消息 [ROLE_OVERHEAD]（旧实现统一 +12，偏大且
     *    把「块数」这个维度丢了 —— 一条带 3 个工具调用的消息本该比纯文本贵）；
     *  - 工具调用按 name / arguments 分别计价，各加一份块开销。
     *
     * 校准只作用于 [estimateTokens]；[calibrate] 必须基于这个未校准口径做比值，
     * 否则会形成「自己除自己」的空转回路。
     */
    fun rawEstimateTokens(messages: List<ChatMessage>): Int =
        messages.sumOf { msg ->
            val textTokens = ceilDiv(msg.content?.length ?: 0, CHARS_PER_TOKEN) +
                ceilDiv(msg.reasoning?.length ?: 0, CHARS_PER_TOKEN)
            val toolTokens = msg.toolCalls?.sumOf { tc ->
                ceilDiv(tc.function.name.length, CHARS_PER_TOKEN) +
                    ceilDiv(tc.function.arguments.length, CHARS_PER_TOKEN) +
                    BLOCK_OVERHEAD
            } ?: 0
            // 文本块本身也算一个块；空内容（纯工具调用消息）不额外计块开销。
            val contentBlock = if (textTokens > 0) BLOCK_OVERHEAD else 0
            textTokens + contentBlock + toolTokens + ROLE_OVERHEAD
        }

    /** 向上取整的整数除法（对齐 dsh 的 Math.ceil(len / CHARS_PER_TOKEN)）。 */
    private fun ceilDiv(len: Int, per: Int): Int = if (len <= 0) 0 else (len + per - 1) / per

    /** 校准后的 token 估算。压缩阈值、保留预算、收缩验证全部走这个口径。 */
    fun estimateTokens(messages: List<ChatMessage>): Int =
        (rawEstimateTokens(messages) * tokenScale).roundToInt()

    /**
     * 带 provider 锚点的 token 估算：有真实 usage 时只对锚点之后的消息做本地估算。
     *
     * 为什么需要：纯启发式（字符数 / 3）会随内容构成漂移——同一段历史，工具定义多一轮、
     * 或粘上一张图，估算就能偏出两三成。tokenScale 只能纠正整体比例，纠正不了
     * 「某几轮特别重」这种局部偏差，于是压缩阈值忽早忽晚。
     *
     * 锚点怎么用：provider 报的 prompt token 就是「截至该轮的全部输入」
     *（含 system + tools + 此前历史），后面每轮只需补上新增部分的估算。
     *
     * 无锚点时（冷启动 / 旧会话 / provider 不回 usage）自动退回 estimateTokens，
     * 行为与改动前完全一致——不做任何静默降级之外的假设。
     *
     * @param anchorTokens 上一次 provider 上报的 prompt token（已扣除 tools 定义；<=0 表示无锚点）。
     * @param anchorMessages 锚点对应的消息条数（只有该前缀之后的新消息参与本地估算）。
     * @param toolsTokens 本轮请求的工具定义估算，与消费端 extraTokens 同源。锚点里不含它，
     *   这里必须补回，否则估算系统性偏低、压缩后的判定失真。
     */
    fun estimateTokensWithAnchor(
        messages: List<ChatMessage>,
        anchorTokens: Int,
        anchorMessages: Int,
        toolsTokens: Int = 0,
        /** 服务端实报的 prompt token（含 tools）；锚点不可比时的兜底基线，<=0 表示没有。 */
        authorityTokens: Int = 0,
    ): Int {
        // 锚点本身不可用（没锚点 / 下标越界）：有实报值就用「实报 + 尾部估算」兜底，
        // 没有才退回全量估算。此前一律 estimateTokens(messages) —— 锚点一失效
        // （trim / prune / seed 重铺都会 invalidateTokenAnchor）压力就退回全量启发式
        // × tokenScale（中文/代码 1.2~1.6），系统性虚高 → 没到阈值就压。
        if (anchorTokens <= 0 || anchorMessages !in 0..messages.size) {
            if (authorityTokens <= 0) return estimateTokens(messages)
            // ⚠️ anchorTokens<=0 时 anchorMessages 也被 invalidateTokenAnchor 清成了 0，
            //    不能把它当「有效下标 0」用 —— 那会让 tail = subList(0, size) = 全量，
            //    与 authorityTokens（本身就是全量实报）重复相加，估算翻倍。
            //    真机现场（oa-8a2adc48 23:00:51）：authority=340367 + 全量×1.515=344820
            //    = 685187 > 阈值 655360 → 没到阈值就压了一次（日志 anchor=0@0/837）。
            //    只有 anchorMessages > 0（真的记了上轮下标）才加尾部增量；
            //    否则 authorityTokens 就是当前已知的全量基线。
            val tailRaw = if (anchorMessages in 1..messages.size) {
                rawEstimateTokens(messages.subList(anchorMessages, messages.size))
            } else 0
            return authorityTokens + (tailRaw * tokenScale).roundToInt()
        }
        // 采信条件（对齐 dsh token-meter `measure()` 的 baseline 选择）：
        //
        //   baseline = usage !== null && usageTokens(usage) >= estimatedAnchorTokens
        //     ? { kind: 'usage', ... } : { kind: 'estimated', ... }
        //
        // 即：provider 报的用量与「同一份内容的启发式全量估算」不可比时，不采信它，
        // 退回全量估算。这里取 60% 作为可比下限 —— 估算本就该略大于真实值，
        // 但差到数量级就是口径失真，此时继续用「锚点 + 尾部」会把这股虚高一路带下去。
        // 真机事故：2149 条历史全量重铺后估算 94 万，服务端实报 18.5 万，
        // 阈值 65.5 万被瞬间越过 —— 表现为「没到阈值却发一条压一次」。
        //
        // 比较分母必须与锚点同口径：锚点不含 tools，所以这里比的是「纯消息估算」而不是
        // 「消息 + tools」。拿含 tools 的分母去比，工具定义占输入三成时比值就被压到 0.6 以下，
        // 明明可信的锚点会被判成不可比、退回全量估算 —— 而全量估算正是压力虚高的来源。
        val fullRaw = rawEstimateTokens(messages)
        val fullEstimate = (fullRaw * tokenScale).roundToInt()
        // ⚠️ 分母必须是**未校准**口径（fullRaw），不能是 fullEstimate。
        //
        // anchorTokens 是 provider 回传的真实值、且已扣掉 tools 定义；而 fullEstimate 是
        // `raw × tokenScale`。中文/代码场景 tokenScale 常在 1.3~2.0，分母被抬高 30%~100%，
        // 分子却是真实值 → 一个本来完全可信的锚点会被判成「不可比」，退回全量估算。
        // 后果正是「明明每轮都有 usage、锚点却始终用不上」，压力判定于是长期停在
        // 启发式口径上（日志里的 anchor=0@0 是另一半成因：trim 把锚点清零了）。
        // 官方 dsh token-meter 的 baseline 判定同样是同口径比较：
        //   usageTokens(usage) >= estimateToolsTokens(header) + anchorSurfaceTokens
        // 两边都是未校准的启发式值。
        // 锚点不可比时不再直接退回全量估算 —— 那是压力虚高的来源（真机 15:27 那轮：
        // 实报 654631 < 阈值 655360，但锚点失效后退回全量估算 × tokenScale(1.2~1.6)
        // 越过了阈值 → 没到阈值就压了）。
        //
        // 改为：锚点不可比时用「服务端实报值」兜底（authorityTokens）。它同样是
        // provider 给的权威值，只是没有对应的下标（锚点失效、下标对不上），
        // 所以只用它当基线，尾部仍走启发式。authorityTokens <= 0 时才退回全量估算。
        //
        // 为什么不是「用 lastPromptTokens 封顶」：那条路早先试过并撤掉了 ——
        // lastPromptTokens 每轮被覆盖成最新值，内容一涨它就跟着涨，封不住；
        // 更糟的是某轮请求很小时它会把真实压力也一起压下去。这里不同：只在
        // 「锚点不可比」这个分支上用它当基线，且只作为 baseline（尾部照旧累加）。
        if (anchorTokens < fullRaw * ANCHOR_TRUST_RATIO) {
            if (authorityTokens <= 0) return fullEstimate
            // 实报值已含 tools 定义，消费端口径也是「消息 + tools」，直接当基线。
            // 尾部 = 锚点之后的新增消息（anchorMessages 仍有效时只估那一段）。
            val tailRaw = if (anchorMessages in 0..messages.size) {
                rawEstimateTokens(messages.subList(anchorMessages, messages.size))
            } else fullRaw
            return authorityTokens + (tailRaw * tokenScale).roundToInt()
        }
        // 锚点记的是「**扣除 tools 定义**之后」的输入量（见 ChatBridge 的 usage 分支），
        // 而消费端口径是「消息 + tools」——所以必须把那份被扣掉的工具定义加回来，
        // 否则每轮都少算一整份工具定义，锚点越用越偏低。
        //
        // 这是「压缩完上下文已经够了、却还接着压」的第一条成因：压缩提交后缓冲骤降到
        // 「摘要 + 保留尾部」（约一万 tokens），而锚点里还带着压缩前的十几万，两者相加
        // 自然仍越过阈值，于是一次接一次地压。
        val baseline = anchorTokens + toolsTokens
        // 锚点之后的新增部分仍走启发式（未校准口径 × tokenScale）
        val tail = messages.subList(anchorMessages, messages.size)
        val tailEstimate = (rawEstimateTokens(tail) * tokenScale).roundToInt()
        return baseline + tailEstimate
    }

    /**
     * 模型无关的工具结果剪枝（就地）：超长 tool 消息保留头 [pruneHeadChars] + 尾 [pruneTailChars]，
     * 中间替换为省略标记。对齐 deepseek-harness compaction-tool-result-pruner 的裁剪语义。
     *
     * 全部按 **Unicode code point** 计数（对齐 dsh `codePointLength`）：Kotlin 的
     * `String.length` 是 UTF-16 code unit 数，直接 take/takeLast 可能把 emoji、
     * CJK 扩展区等增补平面字符的**代理对拦腰截断**，产出非法字符串发给上游。
     */
    /**
     * 在**可能被并发重建**的共享列表上按下标改写一条消息；任何不安全的情形都返回 false（跳过）。
     *
     * 为什么必须这样：压缩的索引是按快照算出来的，而 `openAIMessages` 会在会话切换 /
     * 历史重新播撒 / 压缩提交时被别的线程 `clear()+addAll()` 重建。此时两种危险：
     *  · 列表被抽空 → 下标越界（CopyOnWriteArrayList 抛的是 ArrayIndexOutOfBoundsException，
     *    msg 是 `length=0; index=341` 这种），整轮发送直接失败；
     *  · 下标还在但内容已换 → 把「工具结果已外置」的占位文本盖到一条无关消息上，
     *    静默污染上下文（比崩掉更难查）。
     * 所以要用 `!==` 确认原位还是**同一条对象**，否则一律跳过。
     */
    private fun safeReplace(
        messages: MutableList<ChatMessage>,
        index: Int,
        expected: ChatMessage,
        replacement: ChatMessage,
    ): Boolean {
        val live = runCatching { messages[index] }.getOrNull() ?: return false
        if (live !== expected) return false
        return runCatching { messages[index] = replacement; true }.getOrDefault(false)
    }

    fun pruneToolResults(messages: MutableList<ChatMessage>) {
        // 与 microcompactToolResults 同理：索引基于快照，写回走 safeReplace（并发重建时跳过）。
        val snapshot = messages.toList()
        for (i in snapshot.indices) {
            val msg = snapshot[i]
            if (msg.role != "tool") continue
            // 压缩检查点（<compacted-summary>）不是工具结果，任何情况下都不剪：
            // 它是「这份上下文已经压缩过」的唯一标记，发消息路径靠它决定沿用还是重铺。
            if (msg.content?.contains("<compacted-summary>") == true) continue
            val c = msg.content ?: continue
            if (codePointLength(c) <= toolResultMaxChars) continue
            val head = headByCodePoints(c, pruneHeadChars)
            val tail = tailByCodePoints(c, pruneTailChars)
            val removed = codePointLength(c) - codePointLength(head) - codePointLength(tail)
            safeReplace(
                messages, i, msg,
                msg.copy(content = "$head\n…[已截断 $removed 字符]…\n$tail")
            )
        }
    }

    // ── Unicode code point 安全截取（对齐 dsh codePointLength 的计数口径） ──────

    /** 按 Unicode code point 计数的字符串长度（避免增补平面字符被算成 2）。 */
    fun codePointLength(text: String): Int = text.codePointCount(0, text.length)

    /** 取前 [n] 个 code point，绝不切断代理对。 */
    fun headByCodePoints(text: String, n: Int): String {
        if (n <= 0) return ""
        if (codePointLength(text) <= n) return text
        var idx = 0
        var count = 0
        while (count < n && idx < text.length) {
            idx += Character.charCount(text.codePointAt(idx))
            count++
        }
        return text.substring(0, idx)
    }

    /** 取后 [n] 个 code point，绝不切断代理对。 */
    fun tailByCodePoints(text: String, n: Int): String {
        if (n <= 0) return ""
        if (codePointLength(text) <= n) return text
        var idx = text.length
        var count = 0
        while (count < n && idx > 0) {
            val cp = text.codePointBefore(idx)
            idx -= Character.charCount(cp)
            count++
        }
        return text.substring(idx)
    }

    /**
     * 粗估 tools 定义的 token 数（工具名 + 描述 + 参数 JSON Schema）。
     * tools 参数每次请求全量携带，大量工具可达数万 tokens，必须计入压缩压力判断
     * （对齐 deepseek-harness token-meter 将工具计入压力），否则估算偏低、压缩阈值失真。
     */
    fun estimateToolsTokens(tools: List<ToolDef>?): Int =
        (rawEstimateToolsTokens(tools) * tokenScale).roundToInt()

    /** 未校准的工具定义估算（[calibrate] 的比值分母走这个口径）。 */
    fun rawEstimateToolsTokens(tools: List<ToolDef>?): Int {
        if (tools.isNullOrEmpty()) return 0
        return tools.sumOf { t ->
            val schema = t.inputSchema.toString()
            // 与 rawEstimateTokens 同一密度：整份工具定义算一个内容块。
            ceilDiv(t.name.length + t.description.length + schema.length, CHARS_PER_TOKEN) + BLOCK_OVERHEAD
        }
    }

    // ── Token 类别细分（对齐 deepseek-harness token-meter 的 system/tools/message 分类） ──

    /** 按消息角色/类型细分的 token 估算（未校准口径，用于流水上报）。 */
    data class TokenCategoryBreakdown(
        val system: Int = 0,
        val user: Int = 0,
        val toolRequest: Int = 0,
        val toolResponse: Int = 0,
        val tools: Int = 0,
        val content: Int = 0,
        val thinking: Int = 0,
        val other: Int = 0
    ) {
        val total get() = system + user + toolRequest + toolResponse + tools + content + thinking + other
    }

    /** 按消息角色/类型估算 token 分布（未校准，与 rawEstimateTokens 口径一致）。 */
    fun rawEstimateTokensByCategory(messages: List<ChatMessage>, tools: List<ToolDef>?): TokenCategoryBreakdown {
        var system = 0; var user = 0; var toolRequest = 0; var toolResponse = 0; var content = 0; var thinking = 0; var other = 0
        for (msg in messages) {
            val textLen = msg.content?.length ?: 0
            val reasonLen = msg.reasoning?.length ?: 0
            // 与 rawEstimateTokens 同一密度（文本块 + 角色开销）。
            val msgTokens = ceilDiv(textLen + reasonLen, CHARS_PER_TOKEN) +
                (if (textLen + reasonLen > 0) BLOCK_OVERHEAD else 0) + ROLE_OVERHEAD
            when (msg.role) {
                "system" -> system += msgTokens
                "user" -> user += msgTokens
                "tool" -> toolResponse += msgTokens
                "assistant" -> {
                    if (msg.toolCalls != null && msg.toolCalls!!.isNotEmpty()) {
                        val tcTokens = msg.toolCalls!!.sumOf { tc ->
                            ceilDiv(tc.function.name.length, CHARS_PER_TOKEN) +
                                ceilDiv(tc.function.arguments.length, CHARS_PER_TOKEN) +
                                BLOCK_OVERHEAD
                        }
                        toolRequest += tcTokens
                    } else {
                        val textLen = msg.content?.length ?: 0
                        val reasonLen = msg.reasoning?.length ?: 0
                        content += ceilDiv(textLen, CHARS_PER_TOKEN) + (if (textLen > 0) BLOCK_OVERHEAD else 0)
                        thinking += ceilDiv(reasonLen, CHARS_PER_TOKEN) + (if (reasonLen > 0) BLOCK_OVERHEAD else 0)
                    }
                }
                else -> other += msgTokens
            }
        }
        return TokenCategoryBreakdown(
            system = system, user = user, toolRequest = toolRequest,
            toolResponse = toolResponse, tools = rawEstimateToolsTokens(tools),
            content = content, thinking = thinking, other = other
        )
    }

    /**
     * 选择要保留的最近尾部（保留预算 + 条数地板 + 平衡切点）。
     *
     * 对齐 deepseek-harness selectCompactableRange：
     * 1. 从尾部累计 token 直到 >= retainTokens，得到首个保留下标；
     * 2. 条数地板：至少保留 minRetainMessages 条；
     * 3. 平衡修正：切点前移（保留更多）直到 tool-pairing 平衡；
     * 4. 尾部本身必须是闭合的（无未闭合工具调用），否则拒绝压缩。
     *
     * @return null 表示没有可安全压缩的范围（对话太短 / 全部要保留 / 尾部未闭合）。
     */
    fun selectRetainedTail(
        nonSystem: List<ChatMessage>,
        retainTokens: Int,
        minRetain: Int = minRetainMessages
    ): RetainedSelection? {
        if (nonSystem.isEmpty()) return null
        // 对话太短，不值得压缩
        if (nonSystem.size <= minRetain + 2) return null
        // 尾部未闭合（最新消息仍是未配对的工具调用）→ 拒绝压缩
        if (!toolPairingBalanced(nonSystem, nonSystem.size)) return null

        // 1) token 预算：从尾部累加，记录首个满足预算的下标。
        //    budgetIdx = -1 表示「累加完也没到预算」= 预算不限，保留量交给条数地板。
        //    这个区分是必须的：旧实现用 0 表示「未满足」，而 0 同时又是合法下标，
        //    两种语义混在一个值里，改方向时就会踩到「预算极大反而一个都不保留」。
        var acc = 0
        var budgetIdx = -1
        for (i in nonSystem.indices.reversed()) {
            acc += estimateTokens(listOf(nonSystem[i]))
            if (acc >= retainTokens) { budgetIdx = i; break }
        }
        // 2) 条数地板位置：最少保留 minRetain 条。
        val floorIdx = nonSystem.size - minRetain
        // 3) 合并两条约束：
        //    - 预算满足 → 取 minOf(预算下标, 地板下标) = **保留更多**那个。
        //      地板是「至少保留」的下界，不能反过来把预算已选中的保留量再砍掉。
        //      这里此前是 maxOf（谁保留得少就按谁）：单条工具结果上万 token 时
        //      会把最近一轮对话一起压掉，模型看不到刚调过什么 → 立刻重复调用同一工具。
        //    - 预算未满足 → 预算不限，直接用地板。
        var keepFrom = if (budgetIdx < 0) floorIdx else minOf(budgetIdx, floorIdx)
        // 4) 平衡修正：起点边界前移直到平衡（保留更多）。
        //    对齐 dsh：切点必须落在 isBalancedBefore 边界上，绝不切断 tool-call/result 对。
        while (keepFrom > 0 && !isBalancedBefore(nonSystem, keepFrom)) {
            keepFrom -= 1
        }
        if (keepFrom <= 0) return null
        // 5) 终点边界显式校验（对齐 dsh validateSurfaceRegion 的双向校验）。
        //
        //    此前注释写「head-anchored 所以终点无需校验」，那是把契约降级成了隐式前提：
        //    一旦范围起点不再是 0（支持任意区间压缩 / 手动指定区间），这个前提立刻不成立。
        //    现在改成显式断言，前提变了会立刻暴露而不是静默切进未闭合的 step。
        if (!isBalancedAfter(nonSystem, keepFrom - 1)) return null

        val shadowed = nonSystem.subList(0, keepFrom).toList()
        val retained = nonSystem.subList(keepFrom, nonSystem.size).toList()
        return RetainedSelection(
            shadowed = shadowed,
            retained = retained,
            shadowedTokens = estimateTokens(shadowed),
            retainedTokens = estimateTokens(retained),
            shadowedRange = 0..(keepFrom - 1)
        )
    }

    /**
     * 切点 [cutIndex] 是否 tool-pairing 平衡：前 [0, cutIndex) 中所有工具调用均已闭合
     * （每个 assistant tool_call 都有 **id 对得上** 的 tool 消息），且无孤立 tool 消息。
     *
     * 必须按 **id** 配对而不是只数个数：历史里可能残留「id 对不上但数量刚好相等」的
     * 脏数据（恢复会话时 id 被重建、旧版本跳过了空 name 的调用等）。只数个数会把这种
     * 序列判成合法，于是切点被放行，切出一个数量平衡、id 错位的区间 —— 上游照样 400。
     */
    fun toolPairingBalanced(messages: List<ChatMessage>, cutIndex: Int): Boolean {
        val open = HashSet<String>()
        for (i in 0 until cutIndex) {
            val m = messages[i]
            val calls = m.toolCalls
            if (m.role == "tool") {
                val id = m.toolCallId
                // id 为空或无人认领 → 孤立 tool 消息（非法序列），直接判不平衡。
                if (id.isNullOrBlank() || !open.remove(id)) return false
                continue
            }
            if (!calls.isNullOrEmpty()) for (tc in calls) open += tc.id
        }
        return open.isEmpty()
    }

    // ── 对齐 dsh toolPairingBalancedBefore / toolPairingBalancedAfter ──────────

    /**
     * 下标 [index] **之前**的边界是否 tool-pairing 平衡（[0, index) 内工具调用全部闭合）。
     *
     * 对齐 dsh `toolPairingBalancedBefore`：压缩范围的**起点**必须落在此类边界上，
     * 否则会把 assistant(tool_calls) 与其 tool 结果切到范围两侧（OpenAI 协议 400）。
     */
    fun isBalancedBefore(messages: List<ChatMessage>, index: Int): Boolean =
        toolPairingBalanced(messages, index)

    /**
     * 下标 [index] **之后**的边界是否 tool-pairing 平衡（[0, index] 内工具调用全部闭合）。
     *
     * 对齐 dsh `toolPairingBalancedAfter`：压缩范围的**终点**必须落在此类边界上，
     * 否则会切进一个尚未闭合的 step。
     */
    fun isBalancedAfter(messages: List<ChatMessage>, index: Int): Boolean =
        toolPairingBalanced(messages, index + 1)

    // ── 稳定性校验（对齐 dsh assertSelectedSpanStable） ────────────────────────

    /**
     * 校验被选中的压缩范围在异步摘要期间**未发生变化**。
     *
     * 摘要需调用 LLM（异步、秒级），期间用户可能继续发消息、工具可能回结果。
     * 采用 dsh 的 `selected-span` 语义：**范围外新增的节点保持可见、不算失效**
     * （追加发生在尾部，不影响头部的被替换范围）；但范围本身若被改写
     * （历史被编辑 / 回退 / 并发压缩），必须拒绝提交，否则会把新内容一起抹掉。
     *
     * @param current 摘要返回后的**最新**消息列表。
     * @param selection 摘要开始前做出的选择。
     * @throws SurfaceChangedException 被选中范围已变化，本次压缩必须放弃。
     */
    fun assertSpanStable(current: List<ChatMessage>, selection: RetainedSelection) {
        val range = selection.shadowedRange
        if (range.isEmpty()) throw SurfaceChangedException("压缩范围为空，拒绝提交")
        if (current.size < range.last + 1) {
            throw SurfaceChangedException(
                "上下文在压缩期间缩短（当前 ${current.size} 条 < 范围末端 ${range.last}），拒绝提交"
            )
        }
        val nowShadowed = current.subList(range.first, range.last + 1)
        if (nowShadowed != selection.shadowed) {
            throw SurfaceChangedException(
                "被选中的压缩范围（${range.first}..${range.last}）在摘要期间已变化，拒绝提交"
            )
        }
    }

    // ── 收缩验证（对齐 dsh summarizeCompaction 的 shrink 检查） ─────────────────

    /**
     * 校验摘要检查点**确实小于**被替换内容，否则压缩毫无意义（dsh 直接抛错拒提交）。
     *
     * @throws IllegalArgumentException 摘要未收缩（检查点 token >= 被替换 token）。
     */
    fun validateShrink(summary: String, shadowedTokens: Int) {
        val checkpoint = checkpointTokens(summary)
        if (checkpoint >= shadowedTokens) {
            throw IllegalArgumentException(
                "摘要未收缩：检查点 $checkpoint tokens >= 被替换内容 $shadowedTokens tokens，拒绝提交"
            )
        }
    }

    /**
     * 把待摘要消息渲染为纯文本（供摘要 LLM 读取；工具结果已先经过剪枝）。
     *
     * @param includeSystem 是否包含 system 消息。DeepSeek session rotation 的场景传 false：
     *   摘要前缀会与同一条消息里的 system + 工具清单重复，既浪费上下文又可能让模型
     *   把同一份指令当成两轮不同的要求。
     */
    fun renderForSummary(messages: List<ChatMessage>, includeSystem: Boolean = true): String = buildString {
        for (m in messages) {
            when {
                m.role == "system" -> if (includeSystem) append("[系统]\n").append(m.content).append("\n\n")
                m.role == "user" -> append("[用户]\n").append(m.content).append("\n\n")
                m.role == "assistant" && m.toolCalls != null -> {
                    append("[助手-工具调用]\n")
                    for (tc in m.toolCalls) {
                        append("  ").append(tc.function.name)
                            .append("(").append(tc.function.arguments.take(MAX_ARG_CHARS)).append(")\n")
                    }
                    m.reasoning?.takeIf { it.isNotBlank() }
                        ?.let { append("  [思考] ").append(it.take(MAX_REASONING_CHARS)).append("\n") }
                    append("\n")
                }
                m.role == "assistant" -> {
                    append("[助手]\n").append(m.content).append("\n\n")
                    m.reasoning?.takeIf { it.isNotBlank() }
                        ?.let { append("  [思考] ").append(it.take(MAX_REASONING_CHARS)).append("\n\n") }
                }
                m.role == "tool" -> append("[工具结果]\n").append(m.content).append("\n\n")
            }
        }
    }

    /**
     * 构造替换消息列表：system + 检查点 user 消息（<compacted-summary>）+ 确认 assistant + 保留尾部。
     * 替换（replace）而非追加，避免在上下文中留下第二份副本。
     */
    fun buildCheckpoint(
        system: ChatMessage?,
        summary: String,
        retained: List<ChatMessage>
    ): List<ChatMessage> {
        val out = ArrayList<ChatMessage>(retained.size + 3)
        if (system != null) out.add(system)
        out.addAll(checkpointPair(summary))
        out.addAll(retained)
        return out
    }

    /**
     * 检查点消息对（摘要 user + 承接 assistant）。
     *
     * 单独抽出来的原因：[buildCheckpoint] 只在压缩提交时用一次，而**整段重铺历史**
     * （[seedOpenAIMessages]）必须用**完全相同**的构造重建检查点——否则 isCheckpointMessage
     * 匹配不上、消息条数与落盘计数错位，压缩成果在重铺后又一次丢失。
     */
    fun checkpointPair(summary: String): List<ChatMessage> = listOf(
        ChatMessage(
            role = "user",
            content = "$COMPACT_CHECKPOINT_PREAMBLE\n\n<compacted-summary>\n$summary\n</compacted-summary>"
        ),
        ChatMessage(role = "assistant", content = "已了解之前的对话背景，请继续。"),
    )

    /**
     * DeepSeek 逆向协议：是否需要用**服务端上报的 prompt tokens** 触发 session rotation。
     *
     * 判定必须基于「本会话」最近一次上报值：服务端 prompt tokens 描述的是**该服务端会话**的
     * 上下文大小。若用全局（跨会话）的最近值，从一个大上下文会话切到新会话时，
     * 新会话的第一条消息就会误触发轮转——白白新建服务端会话、把锚点清空，
     * 还会把新会话的 prompt 前面塞一段无关摘要。
     *
     * @param lastPromptTokens 本会话最近一次 provider 上报的 promptTokens（0 = 尚无数据）
     * @param threshold 压缩阈值（token），<=0 表示未配置 → 不监控
     */
    fun shouldRotateDeepSeek(lastPromptTokens: Int, threshold: Int): Boolean =
        threshold > 0 && lastPromptTokens >= threshold

    /**
     * 轮转后的首条消息是否需要**重新注入** system + 工具清单。
     *
     * 轮转发生时服务端会话是全新的，它的第一条消息就是唯一的注入机会；而触发轮转的通常是
     * 「非首条消息」（上下文聊满才轮转），此时本地构造的 prompt 里并没有 system 段。
     * 不补注入的话，模型在这个服务端会话余下生命周期里都看不到协议指南与工具清单，
     * 工具调用会静默退化成普通文本。
     */
    fun rotationNeedsSystemReinject(isFirstMessage: Boolean, hasTools: Boolean): Boolean =
        !isFirstMessage && hasTools

    /** 检查点块（不含 system）的 token 估算，用于收缩验证。 */
    fun checkpointTokens(summary: String): Int =
        estimateTokens(
            listOf(
                ChatMessage(role = "user", content = "$COMPACT_CHECKPOINT_PREAMBLE\n\n<compacted-summary>\n$summary\n</compacted-summary>"),
                ChatMessage(role = "assistant", content = "已了解之前的对话背景，请继续。")
            )
        )

    /**
     * 一次 microcompact 的结果：哪些 tool 结果被外置、哪些保留。
     *
     * 供观测与resume 后重投影使用——**不改原始历史**，只改provider 可见内容。
     */
    data class MicrocompactResult(
        /** 被清理的 tool 结果条数。 */
        val clearedCount: Int,
        /** 保留的最近 tool 结果条数。 */
        val keptCount: Int,
        /** 清理前估算 token。 */
        val beforeTokens: Int,
        /** 清理后估算 token。 */
        val afterTokens: Int,
        /**
         * 因为「原位对象已变」（列表被并发重建）而跳过的条数。
         *
         * 这个数字不该长期偏高：持续 >0 说明压缩与缓冲重建在反复打架，
         * 此时省下的 token 会比预期少，值得去查是谁在并发重建 openAIMessages。
         */
        val skippedCount: Int = 0,
    ) {
        val savedTokens: Int get() = beforeTokens - afterTokens
    }

    /**
     * 就地把过长的 tool 结果换成占位描述（provider 可见的轻量表述）。
     *
     * 与 [pruneToolResults] 的分工：
     * - pruneToolResults 是**硬截断**（取头尾），信息真的丢了；
     * - microcompact 是**外置**（换成指向 artifact 的引用），需要时还能取回全文。
     *
     * 触发时机上二者也该错开：微压缩先走（无LLM 成本、完全可逆），
     * 只有它省下的量不够时才升级到有损摘要。对齐 ZCode microcompact 的分层。
     *
     * 保留最近 [MICROCOMPACT_KEEP_RECENT] 条 tool 结果不动——模型正在看的东西
     * 不能被清掉，否则它会立刻重复调用同一个工具。
     *
     * @param artifactDir artifact 所在目录（null 表示无处可放，只做占位不做外置）。
     *
     * ⚠️ **artifactDir 为 null 时不得在发送链路上调用**：占位符里没有定位符，
     * 原文就被永久丢掉了（占位符仍会写「已外置」，属于谎报）。AGENTS.md §4.10 的
     * 硬约束 3 要求「没有 spill 定位符的结果绝不外置」，发送链路上的外置**只**走
     * `compaction/Microcompact.kt`（压力触发 + 定位符 + 最小收益三道闸）。
     * 本方法当前无生产调用者；保留它是因为 [CompactionConcurrencyTest] 仍在钉住
     * 它的并发写回契约（快照索引 + safeReplace），该机制与 [pruneToolResults] 共用。
     *
     * @return 实际清理条数；0 表示未触发。
     */
    fun microcompactToolResults(
        messages: MutableList<ChatMessage>,
        artifactDir: java.io.File? = null,
    ): MicrocompactResult {
        val before = estimateTokens(messages)
        // 索引必须基于**快照**算：messages 在多会话并发下会被别的线程 clear+addAll 重建
        //（会话切换 / 历史重新播撒 / 压缩提交），直接 `messages.indices.filter { messages[it] }`
        // 会在快照与访问之间被抽掉列表，抛 ArrayIndexOutOfBoundsException 把整轮发送打断。
        val snapshot = messages.toList()
        val toolIdx = snapshot.indices.filter { snapshot[it].role == "tool" }
        if (toolIdx.size <= MICROCOMPACT_KEEP_RECENT) {
            return MicrocompactResult(0, toolIdx.size, before, before)
        }
        val clearable = toolIdx.take(toolIdx.size - MICROCOMPACT_KEEP_RECENT)
        var cleared = 0
        var skipped = 0
        for (i in clearable) {
            val msg = snapshot[i]
            val text = msg.content ?: continue
            if (text.length <= MICROCOMPACT_MIN_CHARS) continue
            val sizeKb = text.length / 1024
            val name = msg.name ?: "工具结果"
            val ok = safeReplace(
                messages, i, msg,
                msg.copy(
                    content = buildString {
                        append("[").append(name).append(" 的输出已外置：原 ").append(sizeKb).append(" KB]")
                        append("\n该结果过长，已从上下文中移除以节省预算。")
                        if (artifactDir != null) {
                            append("\n完整内容见同会话 artifact 目录：").append(artifactDir.name)
                        }
                        append("\n如仍需其中信息，请重新调用该工具或改用更小的查询范围。")
                    }
                )
            )
            if (ok) cleared++ else skipped++
        }
        val after = estimateTokens(messages)
        return MicrocompactResult(cleared, toolIdx.size - cleared, before, after, skipped)
    }

    /** 保留选择结果。 */
    data class RetainedSelection(
        /** 被替换（阴影化）的旧消息，交给摘要 LLM。 */
        val shadowed: List<ChatMessage>,
        /** 原样保留的最近消息尾部。 */
        val retained: List<ChatMessage>,
        /** 被替换范围的估算 token。 */
        val shadowedTokens: Int,
        /** 保留尾部的估算 token。 */
        val retainedTokens: Int,
        /**
         * 被替换范围在原列表中的下标区间（**两端闭区间**，对齐 dsh `shadowedRange`）。
         * 稳定性校验与提交阶段用它重新定位范围——摘要是异步的，提交时必须回到最新
         * 列表上按区间取，而不是沿用摘要前的旧切片。
         */
        val shadowedRange: IntRange = 0 until shadowed.size
    )

    companion object {
        /**
         * 压缩触发阈值比例（窗口 × 该值）。
         *
         * ⚠️ 别再往小调。曾试过 0.6（理由：每轮全量重发，上下文越大越贵），实测是**赔本**的：
         * 阈值压低 → 压缩更频繁 → 每次压缩都要付一遍「全量重算 + 摘要请求 + 恢复期 1~2 轮」，
         * 而省下的是此后每轮的一点差额。压缩一次约 0.9 元，省下的差额要 20 轮以上才回本，
         * 频繁压缩的会话根本撑不到回本就被下一次压缩打断。
         *
         * 真正的省钱点是**减少每轮的工具输出量**（一次读整文件 vs 分页读），不是压缩频率。
         *
         * 实际触发点还受 `maxInput` 与 `window - output - headroom` 约束，三者取小
         * （见 [thresholdTokens]）。用户若在设置里填了更小的「最大输入」，以那个为准。
         */
        const val DEFAULT_THRESHOLD_RATIO = 0.8
            /**
             * 输出预留的**封顶比例**（窗口 × 该值）。
             *
             * max_tokens 是「上限」不是「预留」：声明 393216 只表示「若需要最多吐这么多」，
             * 实际一轮往往只吐几十到几千 token。直接扣满 max_tokens 会把大窗口模型
             * 的输入空间冻掉一大块——
             *   窗口 1,048,576、max_tokens 393,216（官方上限，用户无权调小）：
             *     扣满 → 阈值 655,360（62.5% 窗口）
             *     封顶 → 阈值 838,860（80% 窗口），可用输入 +19.2 万
             *
             * 5% 在 1M 窗口下是 5.2 万 token，足以覆盖任何一轮真实输出（含长代码生成）；
             * 小窗口下 5% 通常大于 max_tokens，封顶不生效，行为与旧口径一致。
             *
             * ⚠️ 别再往小调。极端长输出撞 finish_reason=length 由溢出恢复路径兜底
             * （CONTEXT_OVERFLOW_PATTERNS），不该靠压缩阈值来防——那会常态性地丢上下文。
             */
        const val OUTPUT_RESERVE_RATIO = 0.05

        /**
         * 压缩后保留的尾部预算比例（窗口 × 该值）。
         *
         * ⚠️ 别再往小调。曾试过 0.10，同样赔本 —— 压缩后留的上下文太少，模型会忘记刚做过什么，
         * 转而重新 read_file / 重新跑命令去确认，多出来的工具往返比省下的上下文更贵。
         *
         * 0.16 在 1M 窗口下是 16.5 万 token，这是「够模型记住现场」的下限。
         * 下限另由 [MIN_RETAIN_MESSAGES] 兜底：再省也不能把轮次切碎到模型看不懂。
         */
        const val DEFAULT_RETAIN_RATIO = 0.16
        /** 保留尾部的**最小消息条数**（含最新一条）。低于它就不看预算了，直接留够。 */
        const val MIN_RETAIN_MESSAGES = 8
        /**
         * 工具结果剪枝阈值（code point）。超出的保留头 [PRUNE_HEAD_CHARS] + 尾 [PRUNE_TAIL_CHARS]，
         * 中间替换成省略标记。对齐 dsh compaction-tool-result-pruner 的 `DEFAULTS.thresholdChars`。
         *
         * ⚠️ 别再往下调。曾试过 4096（理由是 catToolResponse 占上下文 47%），结果是**自残**：
         * 工具输出被切得只剩骨架，模型看不清结果全貌，只好重新 read_file / 重新跑命令 ——
         * 多出来的工具往返，比省掉的那几千 token 贵得多，而且让模型更容易误判。
         *
         * 8192 是「一次普通文件读取 / 一段构建日志」的完整长度。剪枝的意义是挡住异常巨大的输出，
         * 不是压缩正常量级的输出 —— 后者交给 microcompact 外置（可逆、带定位符）。
         */
        const val PRUNE_THRESHOLD_CHARS = 8_192
        /** 剪枝保留头部（code point），对齐 dsh `DEFAULTS.headChars`。 */
        const val PRUNE_HEAD_CHARS = 4_096
        /** 剪枝保留尾部（code point），对齐 dsh `DEFAULTS.tailChars`。 */
        const val PRUNE_TAIL_CHARS = 1_024
        /**
         * microcompact 保留的最近 tool 结果条数（code unit 口径）。
         *
         * 5 是对齐 ZCode `DEFAULT_MICROCOMPACT_KEEP_RECENT_TOOL_RESULTS` 的取值。
         *
         * ⚠️ 别再往下调。曾试过 3，赔本：更早的结果虽然能 read_file 取回，但模型得先意识到
         * 「我刚才查过这个」，多一次判断就多一次工具往返。留 5 条覆盖「最近几步在干什么」更划算。
         */
        const val MICROCOMPACT_KEEP_RECENT = 5
        /**
         * 短于此值的 tool 结果不外置（code unit）。
         *
         * 外置本身要写一段占位说明（约百来个字符），太短的结果换了反而更大。
         *
         * ⚠️ 别再往下调。曾试过 800，结果是小结果也被换成占位符，模型频繁 read_file 取回，
         * 往返成本远大于省下的几百字符。2000 是「换掉之后确实更小」的下限。
         */
        const val MICROCOMPACT_MIN_CHARS = 2_000
        /** 未知模型的默认上下文窗口（token）。取 128k 的保守下限：现代主流模型（gpt-4o/claude/deepseek/本地量化）都 ≥ 64k，
         * 32k 会让长思考 + 大量工具定义的会话过早触发压缩；本地小模型由已知模型表或溢出恢复兜底。 */
        const val DEFAULT_CONTEXT_WINDOW = 131_072
        /**
         * 摘要生成预算：**直接取设置页当前选中模型配置的最大输出 token**，不做任何保底抬升。
         *
         * 此前固定 4096：长会话的 8 段检查点必然写不完（finish_reason=length → 视为失败），
         * 压缩永久失败、只能走降级截断。改为跟随用户配置后，压缩预算与实际生成请求同源。
         *
         * @return 配置值；仅在配置值为 0（未设置 / 表示不限制，见 profile 默认值链）时，
         *   回退到 [LLMConfig] 一侧的默认生成上限。
         */
        fun summaryMaxTokens(configuredMaxTokens: Int): Int =
            if (configuredMaxTokens > 0) configuredMaxTokens else DEFAULT_SUMMARY_MAX_TOKENS

        /** 摘要生成预算的回退值：仅当配置值为 0 时使用。 */
        const val DEFAULT_SUMMARY_MAX_TOKENS = 4096

        /**
         * 收敛再压轮数（对齐 dsh `BasicCompactionConfig.compactionRetries`）：
         * 替换后仍超阈值时，允许对替换后的表面再压几轮（旧检查点会被合并进新摘要）。
         * 默认 1 轮；调大可处理极端长会话，但每轮都要多一次 LLM 摘要调用。
         */
        const val DEFAULT_COMPACTION_RETRIES = 1

        /**
         * 溢出恢复的重试次数（对齐 dsh `BasicCompactionConfig.maxOverflowRetries`）。
         *
         * 必须与 [DEFAULT_COMPACTION_RETRIES] 分开：前者是「provider 报上下文溢出后
         * 还能再抢救几次」，后者是「一次压缩后仍超阈值还能再压几轮」。共用同一个计数器
         * 时，压缩轮数会吃掉溢出重试额度，极端长会话下反而更早放弃恢复。
         */
        const val DEFAULT_MAX_OVERFLOW_RETRIES = 1

        /**
         * 压缩自身调用的预留 token（对齐 dsh 默认 65536，按手机侧窗口保守取 8192）。
         *
         * dsh 跑在桌面、窗口普遍 128k+；本项目大量会话在 32k~64k 窗口的模型上，
         * 照搬 65536 会把阈值压到接近 0。取 8192 足够容纳一次摘要调用的 prompt 开销。
         */
        const val DEFAULT_HEADROOM_TOKENS = 8_192

        /**
         * 校准系数的取值区间。
         * 下界 0.5：启发式最多高估一倍（再低通常是 provider 少报，不采信）；
         * 上界 3.0：中文/代码场景真实值确实可达启发式的 2~3 倍，再高一般说明
         * usage 里混入了缓存/计费的特殊口径，不应让它把阈值整体放大到失真的量级。
         */
        /**
         * 字符 → token 的固定密度。对齐 dsh `CHARS_PER_TOKEN = 4`。
         *
         * **不区分中英文**：dsh 对 CJK 也按 4 字符/token 计价。前后端必须用同一个值，
         * 否则「输入框里打的中文」与「发出去后的历史」会算出两个数，面板数字来回跳。
         */
        const val CHARS_PER_TOKEN = 4
        /** 每个内容块的结构开销。对齐 dsh `BLOCK_OVERHEAD`。 */
        const val BLOCK_OVERHEAD = 4
        /** 每条消息的角色开销。对齐 dsh `ROLE_OVERHEAD`。 */
        const val ROLE_OVERHEAD = 4

        /**
         * 锚点采信下限：provider 上报的用量低于「本地全量估算 × 该比例」时，判为口径失真，
         * 退回全量估算。对齐 dsh token-meter `measure()` 的 baseline 选择，只是方向取反
         * （那边是「usage 小于估算就不当 usage」，这里是「anchor 小于估算就别做增量」）。
         *
         * 取 0.6：估算本就该略大于真实值，可一旦差到量级（实测 94 万 vs 18.5 万），
         * 说明这份内容的本地单价已经失真，再拿「锚点 + 尾部增量」会把这股虚高一路带下去。
         */
        const val ANCHOR_TRUST_RATIO = 0.6

        const val MIN_TOKEN_SCALE = 0.5
        const val MAX_TOKEN_SCALE = 3.0
        /** 校准的指数滑动平均系数。 */
        const val EMA_ALPHA = 0.3

        private const val MAX_ARG_CHARS = 500
        private const val MAX_REASONING_CHARS = 500

        /**
         * 检查点的来源标记（写进 [com.mcp.core.chat.ChatMessage.source] 与事件日志）。
         *
         * 用独立常量而不是散落的字面量：前端按下标判断「这是不是压缩摘要」，
         * Java 侧决定落盘、SQL 侧决定查询，任何一处改字都会让三边对不上。
         */
        const val COMPACT_SOURCE = "compaction"

        /** 检查点前导（与 deepseek-harness 的 checkpoint preamble 语义一致）。 */
        const val COMPACT_CHECKPOINT_PREAMBLE =
            "以下是自动生成的对话摘要检查点，用于释放上下文空间。" +
                "请将其视为已建立的背景，直接从后续消息继续工作，无需复述此检查点。"

        /**
         * 摘要指令（结构化 9 段 Markdown 检查点；已有 <compacted-summary> 时合并而非复制）。
         *
         * 第 9 段「用户约束」是**安全段**，不是可选段：用户消息里明确表达的禁止/必须项
         * 若被摘要成大意就等于失效（模型会把"用户说过的话"当成已过期）。
         * 对标 Claude Code 摘要模板第 6 条 "Preserve any security-relevant instructions
         * or constraints verbatim so they remain in effect after compaction"。
         */
        val COMPACT_INSTRUCTION = """
请将上面的对话压缩为结构化检查点，输出以下 Markdown 结构，空章节写"（无）"：

## 核心请求与目标
## 关键技术概念
## 文件与代码
## 错误与修复
## 待完成工作
## 当前进度
## 下一步
## 关键上下文
## 用户约束（逐字保留）

规则：保留精确的文件路径、命令、错误字符串、标识符；如已有 <compacted-summary> 块，合并而非直接复制；仅输出检查点文本。

「用户约束」一节收录用户消息里**明确表达的硬约束与禁止项**（例如「不要动 src/main」「只用 Kotlin 不要用 Java」「绝不能提交到 main」「部署前必须先跑测试」）。
- 这些约束在压缩后仍然生效，因此必须**逐字搬运原始表述**，不得改写、概括、合并同类项或省略。
- 一条约束被概括成大意，就等于失效——用户说过的话模型会当成已经过期。
- 没有明确约束时写「（无）」，不要编造。
        """.trimIndent()

        /**
         * 模型 → 上下文窗口解析。精确规则在前（gpt-4o 必须先于 gpt-4 匹配），
         * 未知模型回退 [DEFAULT_CONTEXT_WINDOW]。对齐 deepseek-harness 从适配器
         * 解析路由模型容量的语义（本项目无适配器容量上报，用表 + 回退）。
         */
        private val CONTEXT_WINDOW_RULES: List<Pair<Regex, Int>> = listOf(
            Regex("gpt-4o|gpt-4.1|gpt-4-turbo") to 128_000,
            Regex("gpt-4-32k") to 32_768,
            Regex("gpt-4") to 8_192,
            Regex("gpt-3.5") to 16_384,
            Regex("deepseek-(chat|reasoner|v3|r1)") to 65_536,
            Regex("claude-(3|opus|sonnet|haiku)") to 200_000,
            Regex("gemini") to 1_000_000,
            // hy4 / hy3 系列（opencode 网关的 hy4-flash-free 等）是 1M 上下文。
            // 不登记的话会落到下面的 DEFAULT_CONTEXT_WINDOW=131072，把 1M 模型当 128K 用：
            // 阈值只有 10 万，上下文才用了一成就在本地压掉，而真实窗口还剩九成。
            Regex("hy[0-9]") to 1_048_576,
            Regex("qwen|qwq|kimi|moonshot") to 131_072,
            Regex("nemotron-3-ultra") to 1_048_576,
            // SenseNova 6.9 系列（sensenova-6.9-flash 等）是 1M 上下文。
            // 不登记会落到 DEFAULT_CONTEXT_WINDOW=131072：用户清空手填窗口后，
            // 面板与压缩阈值一起掉到 10 万，1M 模型被当 128K 用。
            Regex("sensenova") to 1_048_576,
            Regex("nemotron") to 131_072,
            Regex("llama|mistral|mixtral|phi|gemma|glm") to 32_768
        )

        /** 模型上下文窗口（token），未知模型回退默认值。 */
        fun contextWindowFor(model: String?): Int {
            if (model.isNullOrBlank()) return DEFAULT_CONTEXT_WINDOW
            val m = model.lowercase()
            for ((rule, window) in CONTEXT_WINDOW_RULES) {
                if (rule.containsMatchIn(m)) return window
            }
            return DEFAULT_CONTEXT_WINDOW
        }

        /** 上下文窗口溢出错误模式（对齐 dsh-llm isContextWindowExceededError）。 */
        private val CONTEXT_OVERFLOW_PATTERNS = listOf(
            "context_length_exceeded",
            "context-window-overflowed",
            "context window exceeded",
            "maximum context length",
            "context length exceeded",
            "exceeds the model context",
            "exceeds maximum context",
            "input is too long",
            "too long for this model",
            "request too large for model context",
            "input exceeds the model context window limit",
            // SenseNova 网关对超大请求（输入过长 / messages 条数超限）的通用拒收文案，
            // 不带 context / length 字样，此前会被当成普通错误直接抛给用户；
            // 命中后走同一套溢出恢复（激进保留最近几条 + 重试一次），恢复失败再原样报错。
            "inference request is invalid",
            "request is invalid",
            // 曾经在这里收过 "rejected for security reasons"，已撤回。
            //
            // 那句是网关的**内容安全**拒收，与上下文大小无关。把它当溢出处理，后果是：
            // 一个只有 1.8 万 token、远没到阈值的会话，一遇到安全拒收就被强制激进压缩
            // （`forceCompactForOverflow` 无视压力阈值，只保留最近几条），用户会看到
            // 「明明没超限却被压缩了」，并且裁剪发生在错误的时机 —— 那正是随后那些
            // 「Index N out of bounds」越界的温床（压缩在改列表，流式收尾同时在读）。
            //
            // 原则：溢出恢复只认「明确在说长度/窗口」的文案。语义不明确的拒收宁可原样
            // 报给用户，也不要猜 —— 猜错的代价是丢上下文，比报错严重得多。
        )

        /** 判断一条错误消息是否属于"上下文窗口溢出"（供溢出恢复路径使用）。 */
        fun isContextWindowExceededError(detail: String): Boolean {
            if (detail.isBlank()) return false
            val d = detail.lowercase()
            return CONTEXT_OVERFLOW_PATTERNS.any { d.contains(it) }
        }
    }
}

/**
 * 被选中的压缩范围在异步摘要期间发生了变化（对齐 dsh `SurfaceChangedError`）。
 *
 * 独立成类而非复用 [IllegalArgumentException]：调用方需要把「上下文变了，放弃本轮」
 * 与「摘要失败」「摘要没变小」区分开——前者是正常竞态，应静默跳过稍后重试；
 * 后两者是需要上报或降级的真实故障。
 */
class SurfaceChangedException(message: String) : Exception(message)
