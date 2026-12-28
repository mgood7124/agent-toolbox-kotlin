package com.mcp.llm

/**
 * `cache_control` 前缀缓存断点的收敛（纯函数，无 Android 依赖，可单测）。
 *
 * **为什么需要收敛**：cache_control 是**位置敏感**的——上游按「断点之前的前缀」做缓存。
 * 而本项目的消息缓冲是**长驻内存对象**（SessionStateStore.openAIMessages），每轮请求都在同一个
 * 列表上追加，历史消息被反复重发。如果「打上就留着」，缓冲里会逐步积攒一串过期断点，
 * 上游按错误边界缓存/计费——缓存命中反而变差，且这种偏移极难从日志里看出来。
 * ZCode 的处理是「每次请求先 clear 再定点」（provider-request-messages.ts:291-313）。
 *
 * **收敛规则**：只保留 system 段上的标记，清掉其余一切位置的标记。
 * 理由：本项目的断点语义是「稳定 system / 易变 system」二分（ChatBridge 与 AgentOrchestrator
 * 都只在这两段上打点）；非 system 消息上的标记只可能是上一轮遗留的过期断点。
 *
 * 幂等：连续多次收敛结果相同（验收项「连续两次请求后有且只有目标消息带 marker」）。
 * 无副作用：返回新列表，**不改**入参对象——调用方持有的缓冲不能被我们悄悄改掉。
 */
fun convergeCacheBreakpoints(messages: List<ChatMessage>): List<ChatMessage> =
    messages.map { m ->
        if (m.role != "system" && !m.cacheControl.isNullOrBlank()) m.copy(cacheControl = null) else m
    }

/** 统计仍带断点的消息数（供日志/观测；调用前先收敛，否则数到的是过期标记）。 */
fun countCacheBreakpoints(messages: List<ChatMessage>): Int =
    messages.count { !it.cacheControl.isNullOrBlank() }
