package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.askUserTool
import com.mcp.globTool
import com.mcp.grepTool
import com.mcp.prootStatusTool
import com.mcp.searchAndReadTool
import com.mcp.searchFiles
import com.mcp.searchReplaceTool

internal object SearchToolsModule : ToolModule {
    override val name: String = "search"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 7. 搜索
        add(searchFiles(context))
        add(searchReplaceTool(context))
        add(globTool(context))
        add(grepTool(context))
        add(prootStatusTool(context))
        add(searchAndReadTool(context))
        add(askUserTool())
        }
}
