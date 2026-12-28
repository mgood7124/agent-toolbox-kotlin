package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.sandboxMountAllow
import com.mcp.sandboxMountList
import com.mcp.sandboxMountRevoke

internal object SandboxMountToolsModule : ToolModule {
    override val name: String = "sandbox"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 9.5 沙盒宿主挂载授权（默认零暴露，用户显式授权才放行）
        add(sandboxMountAllow(context))
        add(sandboxMountList(context))
        add(sandboxMountRevoke(context))
        }
}
