package com.mcp.composition.modules

import com.mcp.composition.SessionToolboxes
import com.mcp.toolbox.ToolDef
import com.mcp.batchTools
import com.mcp.ptc.currentRunCodeSessionId
import com.mcp.ptc.runCodeTool
import com.mcp.toolCatalogTool
import com.mcp.toolbox.Toolbox

internal object DeferredToolsModule : ToolModule {
    override val name: String = "deferred"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 13. 批量执行（需要反向引用最终注册完成的 Toolbox，最后补注册）
        addAll(batchTools(context, toolboxProvider) { auth.getBackend() })

        // 14. PTC（Programmatic Tool Call）：一段程序内直接调用注册表工具。
        //     需要反向引用 Toolbox 做子调用分发，故与 batchTools 一样最后补注册。
        // sessionIdProvider：显式给出「本次 run_code 属于哪个会话」，供程序内
        // tools.ask_user(...) 把弹窗投递到正确的会话页面。不传则回退到 PtcAudit 的
        // 进程级当前绑定——那只在「同一时刻只有一个 run_code」时成立，多会话并行会串。
        add(runCodeTool(context, toolboxProvider, sessionIdProvider = { currentRunCodeSessionId() }))

        // 15. tool_catalog：按需取工具签名。
        //     与 13/14 同理最后补注册：既要取**当前会话**的可见集（预设白名单 + 技能脚本），
        //     又不能读 catalog.all()——后者会给出「看着能调、其实调不到」的清单。
        add(toolCatalogTool { SessionToolboxes.current() })

        // 15.5 插件管理（plugin_*）：让模型看清一个 dsh 插件能不能在手机上跑、补能力声明、重扫。
        //     是「模型把第三方插件改成自己的」这条流水线的最小闭环，见 docs/plugin-system.md。
        addAll(com.mcp.composition.plugin.PluginTools.tools(context))

        // 16. MCP 远程连接管理（Client 方向）：列出/添加/移除/刷新远程 MCP 服务器。
        //     注册表由组合根创建，这里惰性取用，避免循环依赖。
        addAll(com.mcp.mcpTools(context) { mcpRegistryProvider() })
        }
}
