package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.memoryTools

internal object MemoryToolsModule : ToolModule {
    override val name: String = "memory"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 5.5 长期记忆（mind_*）：写文本 + 关键词/向量混合召回。
        //     与「待办」同层——两者都是模型自己维护的跨轮状态，区别是待办管进度、记忆管知识。
        //     显隐由 ToolPrefs 的逐工具开关控制（用户在工具页可整组关掉）。
        addAll(memoryTools(context))
        }
}
