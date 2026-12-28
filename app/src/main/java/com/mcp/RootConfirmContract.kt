package com.mcp

import android.content.Context
import com.mcp.LogStore
import kotlinx.serialization.json.JsonPrimitive

/**
 * 「请用户确认这条 root 命令」的载荷构造。
 *
 * 与 ask_user 共用同一套前端合约（结果以 `{"action":...}` 开头，ChatBridge 在工具结果出口拦截），
 * 但**不复用 askModal 那个提问框**：授予完整 root 权限是「不可逆、影响全设备」的决策，
 * 而提问框的「确定/取消」是为回答问题设计的——用户没有机会在批准前看清命令原文，
 * 误触成本也远高于答错问题。故前端另做一套确认弹窗（rootConfirmModal），
 * 显示命令全文 + **模型给出的执行理由** + 两个语义相反的按钮。
 *
 * **理由由模型给、不由用户填**：用户点「允许」时只表达「批准与否」，不必再替模型写注解——
 * 他并不知道该写什么，填出来的多半是「允许」这类零信息量的话；而模型清楚自己为什么要这条命令。
 * 要求 [reason] 必填也是刻意的：逼模型在动手前先说清目的，用户才有判断依据。
 *
 * 单独成文件而不是塞进 AndroidTools.kt：这是**前端合约**的一部分，
 * 与 ChatBridge 侧的拦截逻辑、chat.html 里的渲染三处必须同步改，放一起更容易被漏掉。
 *
 * @param reason 模型写的执行理由，原样透传到弹窗（不做转义以外的加工）。
 */
internal fun rootConfirmRequest(command: String, reason: String, timeoutSec: Long): String =
    """{"action":"root_confirm","command":${JsonPrimitive(command)},"reason":${JsonPrimitive(reason)},"timeout_sec":$timeoutSec}"""

/**
 * 执行**已获用户授权**的 root 命令。
 *
 * `internal` 而非 public 是刻意的：唯一合法调用方是 ChatBridge 在收到用户批准后调用。
 * 不暴露成工具、也不让其它工具链能直接调——「已授权」这个前提由调用点保证；
 * 一旦谁都能调，它就退化成一个无闸门的 root 执行器，安全机制等于没加。
 *
 * @param note 授权凭据（用户填的执行注解，或免确认开关的说明），写入审计日志。
 */
internal fun executeRootApproved(context: Context, command: String, timeoutSec: Long, note: String): String {
    LogStore.i("ROOT_AUTH", "root 命令已获授权: note=" + note.take(200) + " cmd=" + command.take(200))
    return executeRootInternal(context, command, timeoutSec)
}

/**
 * 拒绝授权时回给模型的工具结果。
 *
 * 走 `handlerFailureMessage` 之外的独立出口：这不是执行失败，而是**用户主动拒绝**，
 * 两者的模型应对完全不同（失败可重试/换参数，拒绝只能如实告知并停止）。
 * 措辞里明确禁止「换个工具绕过」，因为模型很容易在 run_root 被拒后去试
 * `run_bash cat /data/...`——那条路同样能读数据，只是换了个名字，用户却失去了知情权。
 */
internal fun rootDeniedResult(): String =
    """{"error":${JsonPrimitive(RootCommandAuth.DENIED_TEXT)},"denied":true}"""