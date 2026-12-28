package com.mcp.team

/**
 * 「某个团队会话现在是否还在跑」的单一判据。
 *
 * 为什么会话在线判定不能只看 AgentTaskRegistry：`subagent` 工具走 SubagentManager 激活，
 * **不进 AgentTaskRegistry**；而 agent_workflow / 旧 delegate 路径又确实在那张表里。
 * 两套执行器并存时，任何一处只认其中一套，都会出现「主控看不见正在跑的队友」或
 * 「长任务被当成死任务回收」。
 *
 * 先问 runtime.isRunning（真实激活），再回落到 AgentTaskRegistry 的在跑状态。
 */
object TeamPresence {

    fun isRunning(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val runtime = runCatching {
            com.mcp.composition.SubagentRegistry.runtimeOrNull()
        }.getOrNull()
        if (runtime?.isRunning(sessionId) == true) return true
        return runCatching {
            com.mcp.agent.AgentTaskRegistry.list().any {
                it.sessionId == sessionId &&
                    (it.status == com.mcp.agent.AgentTaskStatus.RUNNING ||
                        it.status == com.mcp.agent.AgentTaskStatus.PENDING)
            }
        }.getOrDefault(false)
    }

    fun isGone(sessionId: String): Boolean = !isRunning(sessionId)
}
