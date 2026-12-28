package com.mcp.team
    
    import com.mcp.TeamTaskStore
    import com.mcp.core.team.TeamTaskStatus
    
    /**
     * 把子 Agent 的进度同步到团队任务板上它自己那条。
     *
     * 为什么接在 [com.mcp.agent.AgentRunSignal.progress] 上，而不是让模型额外调一次
     * team_task_update：进度它本来就要报一次，再要求它写第二遍同样的内容，等于让它付两次钱，
     * 而且两处一旦不一致（报了 A、板子上写 B）没人能判断哪个是真的。
     *
     * 一次推送只做**一件事**：找到「我名下、进行中」的那条，覆盖它的 progress 字段。
     * 找不到就静默返回 —— 它可能压根没认领任务，那就没有板子上的位置，这不是错误。
     */
    object TeamProgressSync {
    
        /**
         * @param message 进度正文（一句话）。
         */
        fun push(message: String) {
            val text = message.trim()
            if (text.isEmpty()) return
            // 走任务板自己的上下文入口：它与 team_task_* 工具用的是**同一份**「我是谁 / 团队是谁」，
            // 单独再算一遍必然在某条路径上漂移（比如根会话判定）。
            val c = runCatching { TeamTaskTools.callerProvider() }.getOrNull() ?: return
            runCatching {
                val mine = TeamTaskStore.load(c.ctx, c.teamId).firstOrNull {
                    it.ownerId == c.callerId && it.status == TeamTaskStatus.IN_PROGRESS
                } ?: return
                TeamTaskStore.update(
                    ctx = c.ctx,
                    teamId = c.teamId,
                    callerId = c.callerId,
                    isLead = c.isLead,
                    taskId = mine.id,
                    expectedRevision = mine.revision,
                    action = "progress",
                    newProgress = text,
                )
            }
        }
    }
    