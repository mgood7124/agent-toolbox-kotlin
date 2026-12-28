package com.mcp

import android.content.Context
import com.mcp.llm.SessionTitleGenerator
import com.mcp.core.chat.TitleSource
import com.mcp.data.LocalStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 会话标题协调器：把「首次消息 → 生成标题 → 落盘」整套流程封装成一次调用。

 * 设计要点（与旧实现相比的修正）：

 * 1. **不自己判「首次」**。旧实现在这里读 `st.history` / 会话文件来判首次，
 *    与调用方的异步落盘存在时序竞争（落盘没跑完时读到的 titleSource 还是 UNKNOWN）。
 *    现在由调用方（ChatBridge）在内存里算好 [isFirstMessage] 传入，无时序依赖。

 * 2. **不读文件判「可覆盖」**。旧实现 loadSessions 读 titleSource，同样受落盘时序影响。
 *    现在改成「写盘时在锁内判定」：拿到的快照里若 `titleSource == USER` 就放弃，
 *    否则一律写。首次消息时用户不可能已命名，这个判据足够且无时序依赖。

 * 3. **落盘串行**。写会话列表走调用方传入的 [saveMutex]（进程级共享），
 *    与其它会话列表写操作互斥，避免基于旧快照的并发覆盖。

 * 4. **上下文隔离**。实际请求由 [SessionTitleGenerator] 发出，它自建 messages、
 *    不读也不写会话缓冲，标题提示词与回应都不会进入对话上下文。

 * 失败静默：命名是锦上添花，失败只记日志，不抛、不弹框、不阻塞主流程。
 */
object SessionTitleCoordinator {

    /**
     * 标题请求的等待上限：超时即放弃，不拖慢调用方（首次消息与主请求并行发出）。
     *
     * 取 120s 而非 60s：标题请求是**非流式**的，网关要先排队、再把整个 completion 生成完才回包；
     * 它又恰好与正文的流式请求同时发出，正文占着连接时标题很容易排队超过一分钟
     * —— 60s 下出现过「模型其实已经回了，但响应体还没读完就被读超时掐断」的假失败。
     */
    const val DEFAULT_TIMEOUT_MS = 120_000L

    /** 一次标题协调的结果，供调用方决定后续动作。 */
    sealed interface Outcome {
        /** 不是首次消息 / 后端不支持 / 开关关闭 —— 未尝试。 */
        data class Skipped(val reason: String) : Outcome
        /** 请求发出但超时或失败（生成器返回 null）。 */
        data object GenerationFailed : Outcome
        /** 生成了标题，但写盘时发现用户已手动命名，放弃覆盖。 */
        data object SkippedUserNamed : Outcome
        /** 成功写入。 */
        data class Applied(val title: String) : Outcome
    }

    /**
     * 尝试为会话生成并写入 AI 标题。**不阻塞调用方**（应放入协程调用）。
     *
     * @param ctx               Android Context（读配置/写盘用）
     * @param saveMutex         进程级会话列表写锁（与其它写操作串行）
     * @param sid               会话 id
     * @param backendTag        该后端对应的会话列表命名空间（如 "oa"）
     * @param isFirstMessage    是否该会话的首条用户消息（由调用方在内存判定）
     * @param firstUserMessage  首条用户消息内容（作为标题种子）
     * @param baseUrl/apiKey/model/insecureSkipVerify  OpenAI 连接参数
     * @param timeoutMs         等待上限
     */
    suspend fun maybeAutoTitle(
        ctx: Context,
        saveMutex: Mutex,
        sid: String,
        backendTag: String,
        isFirstMessage: Boolean,
        firstUserMessage: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        insecureSkipVerify: Boolean,
        /**
         * 是否沿用主会话的「深度思考」开关（ChatBridge 传会话的 lastThinkingEnabled）。
         *
         * 标题与正文同源：用户开了思考标题也开、关了才关。此前这里硬编码「关思考」，
         * 结果在一个开着思考的会话里，标题请求把 max_tokens 全花在思考上（finish_reason=length、
         * content 为空），标题直接生成失败——用户看到的现象就是「标题一直是默认名」。
         */
        thinkingEnabled: Boolean = true,
        /** 思考档位（low/medium/high/xhigh），跟主会话的 reasoningEffort 同源。 */
        reasoningLevel: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Outcome {
        if (!isFirstMessage) return Outcome.Skipped("非首次消息")

        var started = false
        val title = withTimeoutOrNull(timeoutMs) {
            started = true
            SessionTitleGenerator.generate(
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                firstUserMessage = firstUserMessage,
                insecureSkipVerify = insecureSkipVerify,
                thinkingEnabled = thinkingEnabled,
                reasoningLevel = reasoningLevel,
                timeoutMs = timeoutMs.toInt(),  // 内外超时对齐：外层 withTimeoutOrNull 先掐，内层不必更长
                // 带上 App 侧会话 id：OpenCode Go 网关要求 x-opencode-session 且必须稳定，
                // 用会话 id 才能让标题请求与正文命中同一路由/提示缓存。
                sessionId = sid,
            )
        }
        if (title == null) {
            // 区分两种「失败」：协程被外层超时取消（连响应体都没读全）vs 生成器自己返回 null
            // （拿到了响应但解析为空 / 上游报错）。前者日志里没有「标题完整响应」那一行，容易误判成
            // 「模型没回」，所以这里把超时单独点名。
            if (!started) {
                LogStore.w("TITLE", "会话 $sid 标题请求在 ${timeoutMs}ms 内未完成（协程被取消），已放弃")
            } else {
                LogStore.i("TITLE", "会话 $sid 标题请求超时/失败，已放弃")
            }
            return Outcome.GenerationFailed
        }

        // 写盘：判定与落盘必须在**同一段**互斥里完成，否则「读到时用户还没改名、
        // 落盘时用户已经改名」会覆盖掉用户手写的标题。这里交给 LocalStore.updateSessions
        // —— 它按列表文件加锁，读改写整段串行；外层 saveMutex 只用来与消息落盘保持先后，
        // 不再是列表正确性的依据（此前依赖它，而 Tabs / Settings 根本拿不到这把锁）。
        var skipReason: String? = null
        var userNamed = false
        val failure = saveMutex.withLock {
            LocalStore.updateSessions(ctx, backendTag) { list ->
                val idx = list.indexOfFirst { it.id == sid }
                when {
                    idx < 0 -> {
                        skipReason = "会话不在列表"
                        false
                    }
                    // 用户在等待期间手动改了名 —— 不覆盖。
                    list[idx].titleSource == TitleSource.USER -> {
                        userNamed = true
                        false
                    }
                    else -> {
                        list[idx] = list[idx].copy(title = title, titleSource = TitleSource.AI)
                        true
                    }
                }
            }
        }
        return when {
            failure != null -> {
                LogStore.w("TITLE", "会话 $sid 标题落盘失败: ${failure.message}")
                Outcome.Skipped("落盘失败")
            }
            userNamed -> {
                LogStore.i("TITLE", "会话 $sid 已被用户命名，放弃自动标题「$title」")
                Outcome.SkippedUserNamed
            }
            else -> {
                // 取局部快照再判：skipReason 是被闭包捕获的 var，在 when 分支里没法智能转换。
                val reason = skipReason
                if (reason != null) {
                    LogStore.w("TITLE", "会话 $sid $reason，放弃写入标题")
                    Outcome.Skipped(reason)
                } else {
                    LogStore.i("TITLE", "会话 $sid 自动命名「$title」")
                    Outcome.Applied(title)
                }
            }
        }
    }
}
