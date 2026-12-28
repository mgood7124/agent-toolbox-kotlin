package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.asyncTaskCancel
import com.mcp.asyncTaskList
import com.mcp.asyncTaskLogs
import com.mcp.asyncTaskStatus
import com.mcp.asyncTaskSubmit

internal object AsyncTaskToolsModule : ToolModule {
    override val name: String = "async"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 3. 异步长任务
        add(asyncTaskSubmit(context))
        add(asyncTaskStatus(context))
        add(asyncTaskLogs(context))
        add(asyncTaskCancel(context))
        add(asyncTaskList(context))
        }
}
