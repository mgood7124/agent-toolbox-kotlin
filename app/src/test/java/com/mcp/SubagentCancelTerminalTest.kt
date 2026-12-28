package com.mcp

import com.mcp.agent.isCancelledToolResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子 Agent 的「取消」是**终态**，不是可重试的瞬时错误。
 *
 * 背景（真机事故）：用户在父会话按了「停止」，子 Agent 的 run_code 被取消，
 * 但取消被当成普通工具错误回灌给模型 → 模型立刻重试同一个工具 → 每次重试
 * 又撞上同一个取消标志 —— 子 Agent 会话日志里连续 25 次
 * 「run_code 已取消（用户停止生成）」，每 2 秒一次、持续 9 分钟、零产出。
 */
class SubagentCancelTerminalTest {

    @Test
    fun `run_code 的取消结果被识别为终态`() {
        assertTrue(isCancelledToolResult("""{"ok":false,"error":"run_code 已取消（用户停止生成）"}"""))
    }

    @Test
    fun `cancelled 标记被识别为终态`() {
        assertTrue(isCancelledToolResult("""{"error":"已取消（用户停止生成）","cancelled":true}"""))
    }

    @Test
    fun `普通错误不是取消`() {
        assertFalse(isCancelledToolResult("""{"error":"工具 'run_code' 执行超时（300 秒）"}"""))
        assertFalse(isCancelledToolResult("""{"ok":true,"logs":["ok"]}"""))
    }

    @Test
    fun `正文里偶然出现的已取消不被误判`() {
        // 判据要窄：正常输出里提到「已取消」不该把整轮判死。
        assertFalse(isCancelledToolResult("""{"ok":true,"logs":["任务已取消的是旧的那次"]}"""))
    }
}
