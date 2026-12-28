package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.safListRoots
import com.mcp.safOpenDirectory
import com.mcp.safRemoveRoot

internal object SafToolsModule : ToolModule {
    override val name: String = "saf"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 9. SAF 存储访问
        add(safOpenDirectory(context))
        add(safListRoots(context))
        add(safRemoveRoot(context))
        }
}
