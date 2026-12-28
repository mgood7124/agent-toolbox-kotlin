package com.mcp.composition

import com.mcp.composition.modules.AgentToolsModule
import com.mcp.composition.modules.AggregateToolsModule
import com.mcp.composition.modules.AsyncTaskToolsModule
import com.mcp.composition.modules.DeferredToolsModule
import com.mcp.composition.modules.ExampleToolsModule
import com.mcp.composition.modules.FileToolsModule
import com.mcp.composition.modules.GoalToolsModule
import com.mcp.composition.modules.MemoryToolsModule
import com.mcp.composition.modules.MultimodalToolsModule
import com.mcp.composition.modules.RootToolsModule
import com.mcp.composition.modules.SafToolsModule
import com.mcp.composition.modules.SandboxMountToolsModule
import com.mcp.composition.modules.SearchToolsModule
import com.mcp.composition.modules.SkillToolsModule
import com.mcp.composition.modules.TerminalToolsModule
import com.mcp.composition.modules.TodoToolsModule
import com.mcp.composition.modules.ToolModule
import com.mcp.composition.modules.ToolModuleContext
import com.mcp.toolbox.ToolDef

/**
* 工具目录：把各 [ToolModule] 按固定顺序装配成完整清单，供两处共用：
*
*  1. [ToolRuntimeFactory.create] — 按 [com.mcp.ToolPrefs] 开关状态决定
*     哪些工具注册进 [com.mcp.toolbox.Toolbox]（进而决定 LLM 能否看到 / 调用）。
*  2. [com.mcp.ToolsFragment] — 展示全部工具给用户看，每行一个开关，
*     让用户自行控制「LLM 能不能用这个工具」。
*
* 关键设计：[all] 返回的是**全部工具定义**（含被禁用的），
* 过滤逻辑在注册阶段做。这样 UI 层始终能看到完整目录，
* 不会因为关闭某个工具导致它从 UI 上消失（用户就找不回来打开了）。
*
* 新增工具只加模块，不改这里的装配逻辑；模块顺序就是最终注册顺序。
*/
class ToolCatalog(private val ctx: ToolModuleContext) {
private val modules: List<ToolModule> = listOf(
ExampleToolsModule,
TerminalToolsModule,
AsyncTaskToolsModule,
RootToolsModule,
TodoToolsModule,
GoalToolsModule,
MemoryToolsModule,
FileToolsModule,
SearchToolsModule,
MultimodalToolsModule,
SafToolsModule,
SandboxMountToolsModule,
AgentToolsModule,
AggregateToolsModule,
SkillToolsModule,
DeferredToolsModule,
)

/** 按名字取单个工具定义（找不到返回 null）。 */
fun get(name: String): ToolDef? = all().firstOrNull { it.name == name }

/** 返回全部工具定义。调用方按需过滤（例如 [com.mcp.ToolPrefs.isEnabled]）。 */
fun all(): List<ToolDef> = buildList {
modules.forEach { addAll(it.contribute(ctx)) }
}
}
