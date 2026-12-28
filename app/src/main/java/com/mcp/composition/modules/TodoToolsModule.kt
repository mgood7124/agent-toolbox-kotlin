package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.addTodo
import com.mcp.deleteTodo
import com.mcp.importTodos
import com.mcp.listTodos
import com.mcp.todoWrite
import com.mcp.updateTodo

internal object TodoToolsModule : ToolModule {
    override val name: String = "todo"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 5. 待办
        // todo_write 是主入口（dsh 同款整表替换）；四个细粒度工具保留给增量调整与兼容。
        add(todoWrite(context))
        add(listTodos(context))
        add(addTodo(context))
        add(updateTodo(context))
        add(importTodos(context))
        add(deleteTodo(context))
        }
}
