package com.mcp.llm

/**
 * 剥离「正文里夹带的思考过程」。
 *
 * ## 谁需要它
 *
 * 小米 mimo（本地/内网 OpenAI 兼容端点）在**开启思考**时会把思考写两遍：
 * 一次到 `reasoning` / `reasoning_content` 字段（App 拿它渲染思考气泡），
 * 一次原样塞进 `content` 正文并用 `<think>…</think>` 包裹。抓到的真实报文：
 *
 * ```
 * content:   "<think>We need x ≡ 1 (mod 3)…Answer: 52.</think>\n52"
 * reasoning: "We need x ≡ 1 (mod 3)…"
 * ```
 *
 * 不剥的话，界面上思考过程会**显示两遍**，且正文被污染。
 *
 * （商汤 SenseNova 曾有过类似问题，但那家已改用 `reasoning:{effort:"none"}` 从源头解决，
 *   正文不再夹带，所以本类目前只挂在 [ReasoningEffort.Endpoint.MIMO] 上。）
 *
 * ## 为什么不能对单帧做字符串替换
 *
 * 流式下 `<think>` 与 `</think>` 都可能被切在任意两帧之间（`</thi` + `nk>`），
 * 逐帧 `replace` 会把半个标记漏给用户。所以这里维护状态机：
 *
 *  - **判定阶段**：累积内容，只要「目前攒下的」还是 `<think` 的前缀就继续等
 *    （可能是标记的开头）；一旦确定不是（如第一帧就是 "52"），立刻整段放行并转入放行阶段。
 *    这样**正常回复几乎零延迟**，打字机效果不受影响；
 *  - **剥离阶段**：确认是 `<think` 之后就丢弃，直到出现 `</think>`（连同标记一起丢），
 *    之后的内容才是真答案，逐帧放行；
 *  - **兜底**：流结束时调用 [finish]，把还扣着的内容原样吐出（不会丢字）。
 *
 * 只在 [ReasoningEffort.Endpoint.MIMO] 上构造，其它端点传 null（零开销）。
 */
internal class ThinkLeakFilter {

    private enum class Phase {
        /** 还在判断开头是不是 `<think`。 */
        PROBING,
        /** 已确认是思考块，正在丢弃直到 `</think>`。 */
        DISCARDING,
        /** 思考已剥离（或本就没有），之后的内容直接放行。 */
        PASSING,
    }

    private var phase = Phase.PROBING

    /** PROBING / DISCARDING 阶段扣住的内容。 */
    private val buf = StringBuilder()

    /** Discarding 阶段已经确认不含闭合标记的最长前缀长度：每 chunk 只扫新增部分。 */
    private var scanned = 0

    /** 喂入一段增量，返回可以立刻展示的可见文本（可能为空串）。 */
    fun feed(chunk: String): String {
        if (chunk.isEmpty()) return ""
        return when (phase) {
            Phase.PASSING -> chunk

            Phase.DISCARDING -> {
                buf.append(chunk)
                // 从上次扫描停止处继续（回退 CLOSE.length-1 保证跨 chunk 的闭合标记），
                // 避免每个 chunk 都 buf.toString() 整段拷贝 + 从头 indexOf 的 O(n²)。
                val from = (scanned - CLOSE.length + 1).coerceAtLeast(0)
                var idx = -1
                var i = from
                while (i + CLOSE.length <= buf.length) {
                    if (buf.regionMatches(i, CLOSE, 0, CLOSE.length, ignoreCase = true)) { idx = i; break }
                    i++
                }
                if (idx < 0) {
                    // 标记可能被切开，先留着；但不必无限增长——留着只是为了找标记。
                    scanned = buf.length
                    return ""
                }
                phase = Phase.PASSING
                val rest = buf.substring(idx + CLOSE.length)
                buf.setLength(0)
                scanned = 0
                rest
            }

            Phase.PROBING -> {
                buf.append(chunk)
                val text = buf.toString()
                // 已经确认是思考块？
                val openPrefix = text.commonPrefixWith(OPEN, ignoreCase = true)
                if (openPrefix.length == OPEN.length) {
                    // 吃掉 <think>，转入丢弃阶段（同帧里还可能有 </>
                    val rest = text.substring(OPEN.length)
                    buf.setLength(0)
                    phase = Phase.DISCARDING
                    return if (rest.isEmpty()) "" else feed(rest)
                }
                // 是否仍然「可能」是 <think> 的开头？
                if (openPrefix.length == text.length) return ""
                // 确定不是标记开头：整段都是正常正文，直接放行
                phase = Phase.PASSING
                buf.setLength(0)
                return text
            }
        }
    }

    /**
     * 流结束时调用：把还扣着的内容吐出来。
     *
     *  - PROBING：模型没泄漏，扣着的就是正常文字，原样还回；
     *  - DISCARDING：思考块没闭合（被截断），丢掉——那时候的内容确实是思考；
     *  - PASSING：缓冲已空，返回空串。
     */
    fun finish(): String {
        val rest = when (phase) {
            // 模型没夹带思考：扣着的就是正常文字，原样还回。
            Phase.PROBING -> buf.toString()
            // 思考块没闭合（被截断）：那段内容确实是思考，丢掉。
            Phase.DISCARDING -> ""
            Phase.PASSING -> ""
        }
        buf.setLength(0)
        phase = Phase.PASSING
        return rest
    }

    private companion object {
        const val OPEN = "<think>"
        const val CLOSE = "</think>"
    }
}
