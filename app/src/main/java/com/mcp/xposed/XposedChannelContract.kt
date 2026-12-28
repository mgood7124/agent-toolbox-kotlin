package com.mcp.xposed

/**
 * Xposed 通道的**跨进程契约**：模块（运行在官方 DeepSeek App 进程）与主 App
 * （`com.mcp` 进程）之间只通过 `ContentProvider.call` 交换 Bundle，本文件是两侧唯一的常量表。
 *
 * 为什么把常量单独放一个文件：模块侧的代码会被 LSPosed 注入到目标进程的 classloader，
 * 它不能依赖主 App 的 Application / SharedPreferences / 单例，但**可以**依赖这份纯常量表
 * （同一个 APK 的 dex 里）。两侧共用一张表，避免 method / key 拼错导致静默失败。
 *
 * 适配基线：`com.deepseek.chat` 2.7.5（versionCode 295）。业务类未混淆，
 * 但 Compose 内部 API 随版本变化，见 [ComposeTextReader] 的反射兜底。
 */
object XposedChannelContract {

    const val AUTHORITY = "com.mcp.xposed.bridge"
    // const val 不接受字符串模板，故直接写全量 URI，不拼 AUTHORITY。
    const val CONTENT_URI = "content://com.mcp.xposed.bridge"

    const val TARGET_PACKAGE = "com.deepseek.chat"
    const val MIN_TARGET_VERSION_CODE = 295
    const val ENGINE_VERSION = 1

    // ── method ────────────────────────────────────────────────────────────
    const val METHOD_HELLO = "hello"
    const val METHOD_SUBMIT = "submit"
    /** 模块执行完 send 后回报「发送后的屏幕文本」，引擎据此把基线前移过指南示例。 */
    const val METHOD_ACK = "ack"
    const val METHOD_RESET = "reset"
    const val METHOD_STATUS = "status"
    const val METHOD_ENQUEUE_TASK = "enqueue_task"

    // ── extras / result keys ──────────────────────────────────────────────
    const val KEY_SESSION_ID = "session_id"
    const val KEY_TEXT = "text"
    const val KEY_TASK = "task"
    const val KEY_ACTION = "action"
    const val KEY_PAYLOAD = "payload"
    const val KEY_DELAY_MS = "delay_ms"
    const val KEY_REASON = "reason"
    const val KEY_POLL_MS = "poll_ms"
    const val KEY_ENABLED = "enabled"
    const val KEY_VERSION = "version"
    const val KEY_PREAMBLE = "preamble"
    const val KEY_ROUNDS = "rounds"
    const val KEY_LAST_STYLE = "last_style"
    const val KEY_RETRY_MAX = "retry_max"
    const val KEY_RETRY_INTERVAL_MS = "retry_interval_ms"
    /** HELLO 结果：主 App 允许模块用 root 启用「语义树增强」占位无障碍服务。 */
    const val KEY_SEMANTICS_BOOST = "semantics_boost"

    // ── 指令 ──────────────────────────────────────────────────────────────
    /** 什么都不做，下一轮继续抓屏。 */
    const val ACTION_IDLE = "idle"
    /** 把 [KEY_PAYLOAD] 写进 DeepSeek 输入框并发送；发送前先等 [KEY_DELAY_MS]。 */
    const val ACTION_SEND = "send"
    /** 仅等待 [KEY_DELAY_MS] 后继续抓屏（模型还在流式输出）。 */
    const val ACTION_WAIT = "wait"
    /** 本轮链路结束，[KEY_REASON] 给出 done / max_rounds / timeout / error。 */
    const val ACTION_STOP = "stop"

    // ── 轮询与稳定检测 ────────────────────────────────────────────────────
    const val DEFAULT_POLL_MS = 800L
    /** 抓屏文本连续相同多少次才判定「这一轮生成结束」。 */
    const val STABLE_TICKS = 2

    /** 写回输入框的单个工具结果上限，超出截断并附提示（输入框有长度限制）。 */
    const val MAX_RESULT_CHARS = 12000
}
