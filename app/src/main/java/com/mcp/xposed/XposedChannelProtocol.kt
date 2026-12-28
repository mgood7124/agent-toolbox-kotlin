package com.mcp.xposed

/**
 * Xposed 通道的**纯逻辑**：不依赖 Android SDK，可在 `:app` 的 JVM 单测里直接跑
 * （见 `app/src/test/java/com/mcp/xposed/XposedChannelProtocolTest.kt`）。
 *
 * 放在主 App 侧而不是模块侧：模块只负责「把屏幕上看到的文字原样送过来」，
 * 增量判定、稳定判定、协议与运行参数全部留在主 App，保证与现有 Agent 链路同源。
 */
object XposedChannelProtocol {

    /**
     * 追加式 UI 文本的本轮增量。
     *
     * Compose 语义树拼出来的文本是「所有气泡按顺序拼接」。流式输出时最后一个气泡
     * 会不断变长，Markdown 重渲染又可能改写尾部。规则：
     *  - `current` 以 `baseline` 开头 → 纯增量（最常见：旧消息不动、新回复追加）；
     *  - 否则取最长公共前缀之后的整段（宁可多解析一次，也不能把旧文本当新回复漏掉）；
     *  - `baseline` 为空 → 整段。
     *
     * 注意：**不做去重**。同一段文本被重复解析不会重复执行工具，去重靠引擎的
     * `consumedCallIds`（工具调用 id 唯一）与稳定检测，而不是靠字符串 diff。
     */
    fun visibleTextDelta(baseline: String, current: String): String {
        if (current.isEmpty()) return ""
        if (baseline.isEmpty()) return current
        if (current.startsWith(baseline)) return current.substring(baseline.length)
        var i = 0
        val max = minOf(baseline.length, current.length)
        while (i < max && baseline[i] == current[i]) i++
        return current.substring(i)
    }

    /** 生成结束判定：抓屏文本连续 [requiredTicks] 次完全相同且非空。 */
    class TextStability(private val requiredTicks: Int) {
        private var last: String? = null
        private var ticks = 0

        fun observe(text: String): Boolean {
            if (text == last) ticks++ else {
                last = text
                ticks = 1
            }
            return text.isNotEmpty() && ticks >= requiredTicks
        }

        fun reset() {
            last = null
            ticks = 0
        }
    }

    /** 工具结果超长时截断，尾部保留可读提示，避免输入框被一段截断成「半截 JSON」。 */
    fun clampResult(text: String, max: Int = XposedChannelContract.MAX_RESULT_CHARS): String =
        if (text.length <= max) text
        else text.substring(0, max) + "\n…[结果已截断，原长 ${text.length} 字符]"
}
