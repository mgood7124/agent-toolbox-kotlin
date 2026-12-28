package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.skill.skillManagementTools

internal object SkillToolsModule : ToolModule {
    override val name: String = "skills"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 12. 技能市场
        addAll(skillManagementTools(context) { skillManager })
        }
}
