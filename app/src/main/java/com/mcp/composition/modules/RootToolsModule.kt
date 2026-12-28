package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.runRoot

internal object RootToolsModule : ToolModule {
    override val name: String = "root"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 4. Root 命令
        add(runRoot(context))
        }
}
