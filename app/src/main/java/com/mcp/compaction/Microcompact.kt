package com.mcp.compaction

import com.mcp.llm.ChatMessage

/**
 * N5 microcompact：**压力型** tool result 外置。
 *
 * 现状与缺口（见 AGENTS.md §6）：`pruneToolResults` 对超长 tool 结果做**硬截断**
 *（头 4096 + 尾 1024），这是不可逆的信息丢弃；而 `ToolResultSpill` 只会把
 * **超过 512 KiB**（[ToolResultSpill.PREVIEW_AFTER_BYTES]）的结果落盘，
 * 并在正文里留 `spill/<session>/<call>.txt` 定位符。
 * 中间档缺的就是：把「已经 spill 过、正文里还留着 8 KiB 预览」的那些结果换成**一行占位**——
 * 模型仍然知道「我读过这个工具的输出、它有多大、完整内容在哪」，但不必每轮重写这几万 token。
 *
 * 三条硬约束（对齐 ZCode `compact/microcompact.ts` 与本仓既有分工）：
 * 1. **只改 provider 可见投影**：`apply` 只换 [ChatMessage.content]；
 *    transcript / session 存储不动，重新投影即可恢复 → 对齐「resume 后按同一 policy 重投影」。
 * 2. **不产生 CompactBoundary**：不参与 active-chain 截断，也不写摘要检查点。
 * 3. **不改 pruneToolResults 的硬截断语义**：microcompact 是它之前的**轻量一级**，
 *    真正压不住时仍然由截断/摘要收场。
 *
 * 触发条件（压力型）：当前 token ≥ [THRESHOLD_RATIO] × 阈值 + [THRESHOLD_BUFFER_TOKENS]。
 * 不做空闲型触发——用户没在说话时偷偷改提示词不好排查。
 */
object Microcompact {

    /** 最近这么多条 tool 结果**保持原样**（模型正在基于它们工作）。 */
    const val KEEP_RECENT_TOOL_RESULTS = 5

    /** 压力阈值比例：到 90% 上下文窗口就开始外置（早于真正溢出，留缓冲）。 */
    const val THRESHOLD_RATIO = 0.9

    /** 额外缓冲 token：贴着窗口才动手太晚，给 summary 留余量。 */
    const val THRESHOLD_BUFFER_TOKENS = 2_000

    /** 太小不值得折腾：省下的token 少于这个数就放弃（避免抖动）。 */
    const val MIN_TOKEN_SAVINGS = 256

    /**
     * 正文比这个长度还短的 tool 结果不外置——占位符比原文还长就是负优化。
     */
    const val MIN_PLACEHOLDER_SOURCE_CHARS = 400

    /** spill 定位符：`spill/<session>/<callId>.txt`。与 [ToolResultSpill] 的生成格式成对。 */
    private val LOCATOR = Regex("""spill/[A-Za-z0-9._\-/]+\.txt""")

    /**
     * 一条 tool 结果的外置计划。
     *
     * @param triggerTokens 触发时的当前 token 估算
     * @param projectedTokens 预计外置后的 token 估算
     * @param externalized 被外置的消息下标（按 messages 的原始下标，可直接回写）
     * @param savedTokens 预计省下的 token
     */
    data class Plan(
        val triggerTokens: Int,
        val projectedTokens: Int,
        val externalized: List<Int>,
        val savedTokens: Int,
    ) {
        val count: Int get() = externalized.size
    }

    /**
     * 算出外置计划；不该动手时返回 null。
     *
     * @param messages 当前 provider 可见消息缓冲（**不修改**）
     * @param currentTokens 当前 token 估算（由调用方用 [ContextCompactor] 口径给出，不在这里重算）
     * @param thresholdTokens 上下文窗口阈值
     * @param tokenOf 字符串 token 估算口径（调用方注入，保持本对象纯函数、可单测）
     */
    fun plan(
        messages: List<ChatMessage>,
        currentTokens: Int,
        thresholdTokens: Int,
        tokenOf: (String) -> Int,
        keepRecent: Int = KEEP_RECENT_TOOL_RESULTS,
    ): Plan? {
        if (thresholdTokens <= 0) return null
        val triggerAt = (thresholdTokens * THRESHOLD_RATIO).toInt() + THRESHOLD_BUFFER_TOKENS
        if (currentTokens < triggerAt) return null

        // 只看 tool 结果；最近 keepRecent 条保持原样。
        val toolIdx = messages.indices.filter { messages[it].role == "tool" }
        if (toolIdx.isEmpty()) return null
        val externalizable = toolIdx.dropLast(keepRecent.coerceAtLeast(0))
        if (externalizable.isEmpty()) return null

        var saved = 0
        val chosen = mutableListOf<Int>()
        for (i in externalizable) {
            val content = messages[i].content ?: continue
            if (content.length < MIN_PLACEHOLDER_SOURCE_CHARS) continue
            // 没有 spill 定位符就不外置：占位符必须能指回完整内容，否则等于丢数据。
            val locator = LOCATOR.find(content)?.value ?: continue
            val ph = placeholder(messages[i].name ?: "tool", content.length, locator)
            val delta = tokenOf(content) - tokenOf(ph)
            if (delta <= 0) continue
            saved += delta
            chosen.add(i)
        }
        if (chosen.isEmpty() || saved < MIN_TOKEN_SAVINGS) return null
        return Plan(
            triggerTokens = currentTokens,
            projectedTokens = currentTokens - saved,
            externalized = chosen,
            savedTokens = saved,
        )
    }

    /**
     * 执行计划：把计划内的 tool 结果换成占位。**只改内存里的 provider 可见消息**。
     *
     * 幂等：占位符里没有 spill 定位符以外的原文，重复 apply 不会二次缩短。
     */
    /**
     * 按 plan 里的下标把工具结果替换成占位文本。
     *
     * @return 是否全部落位。[replaced] 少于 [Plan.externalized] 的条数，说明执行期间列表被
     *   别的线程重建过（下标已经对不上）——调用方据此记日志，而不是当成失败。
     *
     * `messages[i] = ...` 在 CopyOnWriteArrayList 上是合法的（写时复制），但仍可能因为
     * 列表在此期间被 clear 而越界，所以每一次写入都先做边界判断：压缩是「尽力而为」的
     * 优化，不能因为它把整轮发送打断。
     */
    fun apply(messages: MutableList<ChatMessage>, plan: Plan): Int {
        var replaced = 0
        for (i in plan.externalized) {
            if (i < 0 || i >= messages.size) continue
            val msg = messages[i]
            val content = msg.content ?: continue
            if (content.length < MIN_PLACEHOLDER_SOURCE_CHARS) continue
            val locator = LOCATOR.find(content)?.value ?: continue
            val ok = runCatching {
                messages[i] = msg.copy(
                    content = placeholder(msg.name ?: "tool", content.length, locator),
                )
                true
            }.getOrDefault(false)
            if (ok) replaced++
        }
        return replaced
    }

    /**
     * 占位符格式（固定，别改写——观测与验收都按它匹配）：
     * `<tool>read_file</tool> [结果已外置: 原 12345 字符 → spill/s1/call_1.txt]`
     *
     * 保留三件事：哪个工具、原来多大、完整内容在哪。模型据此决定要不要 read_file 取回。
     */
    fun placeholder(toolName: String, originalChars: Int, locator: String): String =
        "<tool>$toolName</tool> [结果已外置: 原 $originalChars 字符 → $locator]"
}
