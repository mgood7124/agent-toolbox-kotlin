package com.mcp.toolbox
    
    import kotlinx.serialization.json.JsonArray
    import kotlinx.serialization.json.JsonElement
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.JsonPrimitive
    
    /**
     * 连续重复调用提醒（照抄 deepseek-harness 的 `packages/guard/repeat-tool-reminder`）。
     *
     * 与已有的 [RepeatFailureGuard] 是**两件事**，别合并：
     *  - RepeatFailureGuard 管「同一个锚点反复**失败**」——它会在第 3 次直接**阻止**调用；
     *  - 本类管「同一个调用反复**成功**」——它往结果后面**追加一句话**，提醒模型「你已经在原地打转了」。
     *
     * ## 判定口径（2026-12 加严：结果不变才算打转）
     *
     *  - 参数规范化 = 深度按键排序后序列化，键顺序不同的等价调用算同一条；
     *  - 计数器是「连续」的：换成别的工具或别的参数就断链；
     *  - **结果没变才计数**：同参数但结果变了（轮询外部状态：等构建完成、等文件出现）→ 重置计数。
     *    这是为了不误伤「合理轮询」——模型每轮都拿到新结果，说明它在等东西，不是在打转；
     *  - 用户插话（新的一轮提问）会清空计数 —— 那不是模型在原地打转；
     *  - 到达阈值才提醒，默认 [DEFAULT_THRESHOLDS] = 2 / 4 / 8 三档，
     *    文案从「温和提示」升级到「点名工具 + 参数」。
     *
     * ## 8 档升级为「阻止」（2026-12 加）
     *
     * 实测（会话 oa-5ebf784d）：同参数 run_code 连续 5 次、一轮内连续 15 次 run_code ——
     * 提醒文案模型无视，照样继续调。所以 [BLOCK_THRESHOLD] 档起改为**执行前阻止**
     * （[shouldBlock]），返回明确错误让模型换做法或收尾。
     * 阈值取 8（远高于正常重试），且只在「结果没变」时累加 → 不误伤轮询。
     */
    class RepeatToolReminder(
        /** 触发提醒的连续次数。第一档给温和文案，之后给详细文案。 */
        private val thresholds: List<Int> = DEFAULT_THRESHOLDS,
        /** 详细文案里引用参数的字符上限（只截断给人看的文案，不截断判定用的签名）。 */
        private val argumentsPreviewChars: Int = DEFAULT_PREVIEW_CHARS,
    ) {
    
        companion object {
            // 用户原话：「调用参数和上一次一样，他们没有警告吗？」
            // 连续第 2 次同工具同参数即可判定为原地重复；第 3 次才报太晚，
            // 模型已经多跑了一次完整工具调用。后续档位 4 / 8 仍保留升级文案。
            val DEFAULT_THRESHOLDS: List<Int> = listOf(2, 4, 8)
            const val DEFAULT_PREVIEW_CHARS = 500
    
            /**
             * 达到这个连续次数后**执行前阻止**（[shouldBlock]）。
             *
             * 取 8：远高于正常重试（模型偶尔重读一个文件、重跑一条命令是合理的），
             * 且只在「结果没变」时累加 —— 轮询场景计数会一直重置，永远到不了 8。
             */
            const val BLOCK_THRESHOLD: Int = 8
    
            private const val GENTLE =
                "你在用完全相同的参数重复调用同一个工具。先仔细看上一次的结果再决定：" +
                    "任务还没完成的话，换一种做法或换一组参数，不要原样再调一次。"
    
            private fun detailed(tool: String, count: Int, args: String): String =
                "检测到重复调用：\n- 工具：$tool\n- 连续次数：$count\n- 参数：$args\n" +
                    "这些调用没有带来任何进展。不要再拿这组参数调这个工具；" +
                    "看清最新结果后换一种动作、换一组参数，或者判断已经够了就直接收尾。"
    
            private fun blockMessage(tool: String, count: Int, args: String): String =
                "已阻止：你已用完全相同的参数连续调用 $tool $count 次，结果没有任何变化。" +
                    "\n- 参数：$args\n" +
                    "这组参数不会产生新结果。请换一种做法、换一组参数，或直接收尾；" +
                    "如果你在等外部状态变化，先向用户说明在等什么，不要继续重试。"
    
            /** 参数规范化：深度按键排序后序列化。键顺序不同的等价调用必须算同一条。 */
            internal fun canonical(arguments: JsonObject?): String =
                arguments?.let { sortJson(it).toString() } ?: ""
    
            private fun sortJson(el: JsonElement): JsonElement = when (el) {
                is JsonArray -> JsonArray(el.map { sortJson(it) })
                is JsonObject -> JsonObject(el.entries.sortedBy { it.key }.associate { it.key to sortJson(it.value) })
                else -> el
            }
        }
    
        /** 一个会话的链：上一次被追踪调用的签名 + 连续次数 + 上次结果摘要。 */
        private var lastKey: String? = null
        private var count: Int = 0
    
        /**
         * 上一次结果的摘要（sha-256 前 16 位）。
         *
         * 为什么记摘要不记原文：结果可能是几十 KB 的文本，记原文会一直占内存；
         * 摘要足够判断「结果是否变化」。
         */
        private var lastResultHash: String? = null
    
        /** 结果摘要：null = 本次没提供结果（老调用方）→ 不做结果比对，按「相同」处理。 */
        private fun resultHash(text: String?): String? {
            if (text == null) return null
            return try {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                md.digest(text.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
            } catch (_: Exception) {
                text.length.toString() + ":" + text.hashCode().toString()
            }
        }
    
        /**
         * 观察一次**已经执行完**的工具调用。
         *
         * @param toolName 工具名。
         * @param arguments 解析后的参数（解析失败传 null → 不参与计数，避免把解析噪声当重复）。
         * @param resultText 本次工具结果（用于「结果是否变化」判定）。
         *   传 null = 不比对（按「相同」处理，兼容老调用方）。
         * @return 非空 = 要在工具结果后面追加这句提醒；空 = 什么都不用做。
         */
        fun observe(toolName: String, arguments: JsonObject?, resultText: String? = null): String? {
            if (arguments == null) return null
            val key = toolName + "|" + canonical(arguments)
            val rh = resultHash(resultText)
            if (key == lastKey) {
                // 同参数：结果变了（轮询）→ 重置计数；结果没变（原地打转）→ 累加。
                if (rh != null && lastResultHash != null && rh != lastResultHash) {
                    count = 1
                } else {
                    count += 1
                }
            } else {
                lastKey = key
                count = 1
            }
            if (rh != null) lastResultHash = rh
            if (count !in thresholds) return null
            val first = thresholds.minOrNull() ?: return null
            if (count == first) return GENTLE
            val raw = canonical(arguments)
            val preview = if (raw.length <= argumentsPreviewChars) raw
            else raw.take(argumentsPreviewChars) + "…（还有 " + (raw.length - argumentsPreviewChars) + " 个字符）"
            return detailed(toolName, count, preview)
        }
    
        /**
         * 执行前检查：同参数连续重复且结果没变达到 [BLOCK_THRESHOLD] 次 → 阻止本次调用。
         *
         * 返回 null = 放行；非空 = 阻止文案（调用方应把它当错误结果回给模型，不执行工具）。
         *
         * 为什么放在执行前：observe 是「执行后」记一次 —— 第 1 次执行后 count=1，…
         * 第 8 次执行后 count=8，第 9 次执行前 shouldBlock 命中 → 第 9 次不执行。
         */
        fun shouldBlock(toolName: String, arguments: JsonObject?): String? {
            if (arguments == null) return null
            val key = toolName + "|" + canonical(arguments)
            if (key != lastKey) return null
            if (count < BLOCK_THRESHOLD) return null
            val raw = canonical(arguments)
            val preview = if (raw.length <= argumentsPreviewChars) raw
            else raw.take(argumentsPreviewChars) + "…（还有 " + (raw.length - argumentsPreviewChars) + " 个字符）"
            return blockMessage(toolName, count, preview)
        }
    
        /**
         * 断链。用户插话 / 换了一轮新提问时调用：
         * 模型在两句不同的问题之间重复同一调用，不是原地打转，提醒只会是噪声。
         */
        fun reset() {
            lastKey = null
            count = 0
            lastResultHash = null
        }
    }
    