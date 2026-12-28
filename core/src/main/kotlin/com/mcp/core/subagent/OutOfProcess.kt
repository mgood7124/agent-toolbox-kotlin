package com.mcp.core.subagent

/**
 * 外部后端的共享词汇（照抄 deepseek-harness
 * packages/subagent/subagent/src/out-of-process.ts）。
 *
 * **本仓当前没有外部后端在跑**（Android 上没有那些 CLI），但这一层要照抄到位：
 * 契约先立住，将来「PRoot 里跑 agent CLI 作为子 Agent」直接填实现，
 * 不用回头改架构。
 */

/** 诊断文本的字节上限（照抄上游）。 */
const val MAX_SUBAGENT_DIAGNOSTIC_BYTES = 4096

/** 诊断被截断时的后缀。 */
const val DIAGNOSTIC_TRUNCATION_SUFFIX = "\n[诊断已截断]"

/** 外部后端的能力位：四项皆否，且**冻结**（照抄上游 `NO_START_CAPABILITIES`）。 */
val NO_START_CAPABILITIES = SubagentCapabilities(
    agentOptions = false,
    agentPreset = false,
    outputSchema = false,
    depthLimit = false,
)

/**
 * 把诊断文本截到 [MAX_SUBAGENT_DIAGNOSTIC_BYTES]，**不切断 UTF-8 序列**。
 *
 * 为什么逐字节退：切断多字节字符会产出非法 UTF-8，下游任何 JSON 序列化都会炸，
 * 而一条诊断把整条结算消息毁掉是最不值的一种失败。
 */
fun limitSubagentDiagnostic(text: String): String {
    val encoded = text.toByteArray(Charsets.UTF_8)
    if (encoded.size <= MAX_SUBAGENT_DIAGNOSTIC_BYTES) return text
    var end = MAX_SUBAGENT_DIAGNOSTIC_BYTES
    // 往回退到一个不是延续字节（10xxxxxx）的位置。
    while (end > 0 && (encoded[end].toInt() and 0xC0) == 0x80) {
        end--
    }
    val head = String(encoded, 0, end, Charsets.UTF_8)
    return head + DIAGNOSTIC_TRUNCATION_SUFFIX
}

/**
 * 外部运行的结算：**发布之后永不因子 Agent 级失败而抛异常**。
 *
 * 子级失败一律压成 `stopReason = error`（诊断文本受限），
 * 让消费方把它映射成工具错误结果。只有接缝表达不了的故障才往上抛。
 *
 * 单这一条就消掉了整整一类「某个后端忘了处理失败」的 bug。
 */
suspend fun settleRunResult(
    awaitResult: suspend () -> SubagentResult,
    onError: (Throwable) -> Unit = {},
): SubagentResult = try {
    awaitResult()
} catch (e: Throwable) {
    onError(e)
    SubagentResult(
        output = "",
        diagnostic = limitSubagentDiagnostic(e.message ?: e::class.java.simpleName),
        stopReason = SubagentStopReason.ERROR,
    )
}

/**
 * 外部进程句柄的契约（照抄上游 `subprocessRunHandle`）。
 *
 * 本仓不实现进程管理（外部后端尚未落地），但**幂等释放**的语义先写死在这里：
 * 一个被调了两次也不会出问题，也不会让第二个调用者永远等下去。
 */
interface ExternalRunHandle {
    /** 停掉并释放资源；幂等。 */
    suspend fun dispose()
}

/**
 * 目录检查：外部后端的工作目录必须**绝对**且**可进入**。
 *
 * 照抄上游用 X_OK 而不是「是不是目录」的判断——一个 mode 600 的目录
 * `isDirectory()` 为真，但子进程把它当 cwd 会 EACCES，
 * 而失败点在进程启动阶段，报错完全指不到真正的原因。
 *
 * 本仓没有 `accessSync`，由调用方提供判定（本仓的外开后端将走 PRoot，
 * 判定方式是「目录在授权根下且可列出」）。
 */
fun assertUsableCwd(cwd: String, isEnterable: (String) -> Boolean) {
    if (!cwd.startsWith("/")) {
        throw SubagentError(
            "外部后端的工作目录必须是绝对路径，收到 '" + cwd + "'",
            SubagentError.UNSUPPORTED_CAPABILITY,
        )
    }
    if (!isEnterable(cwd)) {
        throw SubagentError(
            "外部后端的工作目录不可进入：" + cwd + "（不存在、无权限或未授权）",
            SubagentError.UNSUPPORTED_CAPABILITY,
        )
    }
}
