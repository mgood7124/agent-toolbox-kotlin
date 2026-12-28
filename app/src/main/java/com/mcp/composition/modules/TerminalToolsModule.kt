package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.bashTaskKill
import com.mcp.bashTaskList
import com.mcp.bashTaskLogs
import com.mcp.bashTaskStatus
import com.mcp.ptc.persistentBashReset
import com.mcp.ptc.persistentBashStatus
import com.mcp.ptc.runBashPersistent
import com.mcp.runBash
import com.mcp.runBashBg

internal object TerminalToolsModule : ToolModule {
    override val name: String = "terminal"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 2. 终端 / 系统
        add(runBash(context))
        // 极简模式主工具：跨调用保持 cwd / 环境变量的长活 bash（dsh persistent-bash）
        add(runBashPersistent(context))
        add(persistentBashStatus(context))
        add(persistentBashReset(context))
        add(runBashBg(context))
        add(bashTaskStatus(context))
        add(bashTaskLogs(context))
        add(bashTaskKill(context))
        add(bashTaskList(context))
        }
}
