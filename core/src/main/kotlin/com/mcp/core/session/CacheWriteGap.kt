package com.mcp.core.session

/**
 * 前缀缓存「写入等待」的自适应调节（纯函数）。
 *
 * ## 为什么需要自适应
 *
 * 固定档位（按上一轮 prompt 规模 2.5s / 4s / 6s）来自实测，但写盘耗时还受上游负载、
 * 缓存节点、单轮新增量影响。同样的前缀，偶尔会出现「已经等了 6s 仍未写完」的轮次；
 * 如果下一轮仍按原档位发，就会连续多轮把整段前缀按全价重算。
 *
 * 判据只认**可复用前缀的实际缺口**：上轮请求形状是 `append` / `same`（内容确实只是追加），
 * 却有 `shortfall64 > 0`（上一轮前缀里本该命中的 token 没命中）。这是服务端写入滞后 /
 * 缓存未落盘的可观测信号，不是新 token 带来的必然未命中。
 *
 * 策略：
 *  - 有缺口 → 下一轮额外多等 [STEP_MS]，上限 [MAX_EXTRA_MS]；
 *  - 满命中 → 先保持等待档位，连续 [CLEAN_ROUNDS_BEFORE_DECAY] 轮满命中后才回落
 *    [DECAY_MS]。单轮满命中可能只是刚好踩在写盘边界上，立刻降档会让下一轮再次 miss，
 *    形成「加 1s / 减 0.5s」的隔轮抖动；
 *  - `append` / `same` 之外（冷启动、配置变化、历史改写/压缩）不据此加减；
 *  - 进程重启后清零（会话级运行态，首轮本来也不受写入等待约束）。
 */
object CacheWriteGap {
    /** 每次观测到前缀缺口后抬升的等待（毫秒）。 */
    const val STEP_MS = 1_000L

    /** 每次满前缀命中后回落的等待（毫秒）。 */
    const val DECAY_MS = 500L

    /** 额外等待上限（毫秒）。加上最大基础档 6s，总等待最多 12s。 */
    const val MAX_EXTRA_MS = 6_000L

    /**
     * 满命中后降档前需要连续确认的轮数。
     *
     * 4 轮足以过滤一次偶发的写盘边界命中，又不会让一次 TTL 过期留下的等待永久挂着。
     */
    const val CLEAN_ROUNDS_BEFORE_DECAY = 4

    /**
     * 按本轮的 `cacheComparison` 结果计算下一轮的额外等待。
     *
     * @param currentExtraMs 本轮额外等待（毫秒，>=0）
     * @param kind `cacheComparison.kind`：`append` / `same` / `history_changed` / ...
     * @param shortfall64 上一轮可复用前缀的缺口（64-token 块对齐后的 token 数）；无该字段时传 0
     * @param hasShortfall 结果里是否带 `shortfall64`（`append`/`same` 且 usage 口径有效才带）
     * @param cleanRounds 截至本轮连续满命中的可复用前缀轮数（调用方按轮累计，缺口时重置）
     */
    fun nextExtraMs(
        currentExtraMs: Long,
        kind: String,
        shortfall64: Int,
        hasShortfall: Boolean = true,
        cleanRounds: Int = CLEAN_ROUNDS_BEFORE_DECAY,
    ): Long {
        val current = currentExtraMs.coerceIn(0L, MAX_EXTRA_MS)
        if (kind != "append" && kind != "same") return current
        if (!hasShortfall) return current
        return if (shortfall64 > 0) {
            (current + STEP_MS).coerceAtMost(MAX_EXTRA_MS)
        } else {
            if (cleanRounds >= CLEAN_ROUNDS_BEFORE_DECAY) {
                (current - DECAY_MS).coerceAtLeast(0L)
            } else {
                current
            }
        }
    }
}
