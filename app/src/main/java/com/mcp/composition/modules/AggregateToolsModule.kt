package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.browserAlignmentTools
import com.mcp.browserTools
import com.mcp.buildTools
import com.mcp.dependencyTools
import com.mcp.diffTools
import com.mcp.logTools
import com.mcp.qualityTools
import com.mcp.wechatTools

internal object AggregateToolsModule : ToolModule {
    override val name: String = "aggregate"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 11. 聚合工具（每个聚合返回一组）
        addAll(buildTools(context))
        addAll(qualityTools(context))
        addAll(logTools(context))
        addAll(diffTools(context))
        addAll(dependencyTools(context))
        addAll(wechatTools(context))
        // 浏览器工具：**已下线**，agent 侧入口统一走 browser-use 技能（skill_browser_use_*）。
        //
        // 为什么下线：内嵌 WebView 自动化与 browser-use（真 Chromium + 原生 CDP）是两套互不兼容的
        // 实现，并存只会让模型在「按 #编号点」和「按无障碍树/坐标点」之间反复试错。只留一条通道，行为可预测。
        //
        // 不要连带删 BrowserTools.kt / WebBrowser.kt：Tabs.kt、MainActivity、浮窗、起始页仍依赖
        // WebBrowser 提供**用户可见的浏览器窗口**（那是 UI，不是 agent 工具）。下线注册 ≠ 移除能力。
        //
        // 恢复：WebView 主引擎 + 对齐 browser-use 1.0 的新增工具。
        addAll(browserTools(context))
        addAll(browserAlignmentTools(context))
        }
}
