package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.ptc.currentRunCodeSessionId
import com.mcp.readImageTool
import com.mcp.textToSpeechTool
import com.mcp.transcribeAudioTool

internal object MultimodalToolsModule : ToolModule {
    override val name: String = "multimodal"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 8. 多模态（图像 / 音频）
        // read_image：唯一的读图入口（看图 + OCR + 界面理解）。本地像素分析那个独立工具已下线，
        // 它的字段与读图重叠却给不出语义，模型反而容易拿 metadata 编内容。
        // sessionIdProvider：视觉问答要落进**当前会话**（DeepSeek 逆向下复用主会话的服务端
        // 会话与续聊锚点），而不是每次另起一次性会话。不传则回退到 PtcAudit 的进程级当前绑定，
        // 那只在「同一时刻只有一个会话在调工具」时成立，多会话并行会串。
        add(readImageTool(context, auth, sessionIdProvider = { currentRunCodeSessionId() }))
        add(transcribeAudioTool(context, auth))
        add(textToSpeechTool(context, auth))
        }
}
