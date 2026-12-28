package com.mcp.core.session

/**
 * 「Agent 运行参数」对**自动续聊 / 请求链**的运行时约束（主会话 + 子会话共用，归一化判据与后端无关）。
 *
 * ## 为什么放在 core
 *
 * 设置页「Agent 运行参数」这组值此前只在子 Agent 编排（`AgentOrchestrator.refreshSettings`）
 * 里被读取，主会话的工具续聊是无限轮、没有整体超时、任务间隔也只有 DeepSeek 续聊一路读。
 * 结果是「同一份设置，对不同后端 / 主子会话生效范围不一致」。
 *
 * 现在把**归一化**与**是否允许继续续聊**收口成这里的纯函数：所有后端（DEEPSEEK_REVERSE /
 * OPENAI / WEB_AUTOMATION / LITERT / MNN）的主会话续聊闸门、请求重试、以及子 Agent 编排
 * 都读同一份 [Limits] / 同一个 [verdict]，不再各写一份 coerceIn。
 *
 * 纯 Kotlin、无 Android 依赖 —— core 的 JVM 单测可直接覆盖（见 AGENTS.md §7）。
 * 这是**代码管控**：约束由运行时 if / while / delay 硬性施加，不写进提示词让模型自觉遵守。
 */
object AgentRunLimits {

    const val DEFAULT_MAX_ROUNDS = 8
    const val DEFAULT_TIMEOUT_SEC = 180
    const val DEFAULT_TASK_INTERVAL_SEC = 3f
    const val DEFAULT_RETRY_MAX = 3
    const val DEFAULT_RETRY_INTERVAL_SEC = 3f

    /**
     * 归一化后的运行参数。字段口径与 `AgentOrchestrator.refreshSettings` 保持一致：
     * - `maxRounds` <= 0 视为非法，回退默认（防 `while (rounds < maxRounds)` 一轮不跑）；
     * - `timeoutMs` 夹到 10~3600 秒；`taskIntervalMs` 夹到 0~30 秒；
     * - `retryMax` 夹到 1~20；`retryIntervalMs` 夹到 0.5~30 秒。
     */
    data class Limits(
        val maxRounds: Int,
        val timeoutMs: Long,
        val taskIntervalMs: Long,
        val retryMax: Int,
        val retryIntervalMs: Long,
    )

    /** 把 SharedPreferences 的原始值归一化成 [Limits]；非法/越界值不外泄给调用方。 */
    fun resolve(
        maxRoundsRaw: Int,
        timeoutSecRaw: Int,
        taskIntervalSecRaw: Float,
        retryMaxRaw: Int,
        retryIntervalSecRaw: Float,
    ): Limits = Limits(
        maxRounds = if (maxRoundsRaw > 0) maxRoundsRaw else DEFAULT_MAX_ROUNDS,
        timeoutMs = timeoutSecRaw.coerceIn(10, 3600) * 1000L,
        taskIntervalMs = (taskIntervalSecRaw.coerceIn(0f, 30f) * 1000).toLong(),
        retryMax = retryMaxRaw.coerceIn(1, 20),
        retryIntervalMs = (retryIntervalSecRaw.coerceIn(0.5f, 30f) * 1000).toLong(),
    )

    /** 是否允许发起下一轮自动续聊的判定结果。 */
    enum class Verdict { ALLOW, MAX_ROUNDS, TIMEOUT }

    /**
     * 续聊闸门判据。
     *
     * @param roundsUsed 本轮用户消息以来**已发起**的续聊请求数（首轮请求不计）。
     * @param elapsedMs  本轮用户消息以来的累计耗时（毫秒，单调时钟）。
     */
    fun verdict(roundsUsed: Int, elapsedMs: Long, limits: Limits): Verdict = when {
        limits.maxRounds > 0 && roundsUsed >= limits.maxRounds -> Verdict.MAX_ROUNDS
        limits.timeoutMs > 0 && elapsedMs >= limits.timeoutMs -> Verdict.TIMEOUT
        else -> Verdict.ALLOW
    }

    /**
     * 文本协议后端额外随机抖动的上限（毫秒）。设置 5 秒 → 实际间隔落在 `[5s, 8s]`。
     *
     * 含端点：随机值由调用方在 `[0, JITTER_MAX_MS]` 闭区间生成，这样设置值 +3 秒
     * 的上界（例 5s → 8s）真的能取到，而不是永远差一点。
     */
    const val JITTER_MAX_MS = 3000L

    /**
     * 计算自动续聊发请求前的**实际**等待时间。
     *
     * 基础间隔来自设置 `task_interval_sec`（上一轮已统一到所有后端）；**文本协议后端**
     * （DeepSeek 逆向 / Web 自动化）再**额外**叠加 `[0, JITTER_MAX_MS]` 的随机抖动，
     * 避免固定节奏被上游识别为机器行为。其余后端（OpenAI 兼容 / LiteRT / MNN）不抖动，
     * 仍是固定间隔。
     *
     * 判据复用 `usesTextToolProtocol(backend)`（与「协议风格」显隐、工具结果封装同一口径），
     * 由调用方转成 [jitterEnabled] 传入：core 不依赖后端枚举，随机源也由调用方注入
     * [randomMs]，这样纯函数可在 JVM 单测里锁死边界，不需要 mock Random。
     *
     * @param randomMs 调用方生成的随机毫秒；函数内夹到 `[0, JITTER_MAX_MS]`，
     *                 即便传入越界值也不会把间隔拉出 `[taskIntervalMs, taskIntervalMs + 3s]`。
     */
    fun continuationDelayMs(taskIntervalMs: Long, jitterEnabled: Boolean, randomMs: Long): Long {
        val jitter = if (jitterEnabled) randomMs.coerceIn(0L, JITTER_MAX_MS) else 0L
        return taskIntervalMs + jitter
    }
}
