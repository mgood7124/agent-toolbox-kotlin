package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.copyFileTool
import com.mcp.deleteFileTool
import com.mcp.deleteRangeTool
import com.mcp.editFile
import com.mcp.fileHistoryTool
import com.mcp.getBlockTool
import com.mcp.listFilesTool
import com.mcp.moveFileTool
import com.mcp.multiEditFile
import com.mcp.readFileTool
import com.mcp.undoEditTool
import com.mcp.webListDirTool
import com.mcp.webReadFileTool
import com.mcp.webWriteFileTool
import com.mcp.writeFileTool

internal object FileToolsModule : ToolModule {
    override val name: String = "file"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 6. 文件
        add(readFileTool(context))
        add(writeFileTool(context))
        add(editFile(context))
        add(multiEditFile(context))
        add(getBlockTool(context))
        add(deleteFileTool(context))
        add(deleteRangeTool(context))
        add(listFilesTool(context))
        add(copyFileTool(context))
        add(moveFileTool(context))
        add(undoEditTool(context))
        // 文件版本历史：看有哪些版本 / 恢复到指定版本（undo_edit 只能按层数盲退）。
        // 快照在 EditHistory 里落盘，跨重启可用。
        add(fileHistoryTool(context))
        // 浏览器本地目录（File System Access API）：操作的是用户在网页端挂载的
        // **电脑目录**，不是手机本地文件。与上面那条 file 工具族分开注册，
        // 因为它们的路径语义与失败模式完全不同（见 WebFsTools.kt 的 KDoc）。
        add(webReadFileTool())
        add(webWriteFileTool())
        add(webListDirTool())
        }
}
