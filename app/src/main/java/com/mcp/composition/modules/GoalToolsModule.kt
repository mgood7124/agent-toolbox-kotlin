package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.createGoal
import com.mcp.getGoal
import com.mcp.updateGoal

internal object GoalToolsModule : ToolModule {
    override val name: String = "goal"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 5.3 目标模式：AI 自己管理会话级长期目标
        add(getGoal(context))
        add(createGoal(context))
        add(updateGoal(context))
        }
}
