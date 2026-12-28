package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.agent.AgentOrchestrator
import com.mcp.agent.agentCompleteToolNew
import com.mcp.agent.agentProgressToolNew
import com.mcp.agent.agentWorkflowTool

internal object AgentToolsModule : ToolModule {
    override val name: String = "agent"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 10. Agent 编排
        //
        // ⚠️ 工具面已切到新接缝（照抄 deepseek-harness，见 docs/dsh-subagent-port.md）：
        //   delegate_to_agent → subagent
        //   agent_cancel       → interrupt_agent
        //   agent_status       → agent_status（参数 task_id:Int 改为 subagent_id:String）
        //   send_message/list_agents 改用 subagent_id:String
        //   list_agent_types / list_subagent_types 一并下线：AgentType 那一层删了之后，
        //     「有哪些类型可选」这个问题不存在了，工具只会回一份空清单。
        // **同名的新旧两套绝不并存**：模型会同时看到两份语义重叠的工具，
        // 参数还不同（Int vs String），于是它有一半概率选错——那比只有一套糟糕得多。
        // 旧入口的实现（AgentOrchestrator 的 delegateAsync 等）在 Phase 6 随旧文件一起下线；
        // agent_workflow 仍在用它们，因此这三个工具保留。
        // 委派类工具**一律进目录**，能否**注册**由 [AgentCapability] 在注册处决定。
        //
        // 为什么目录里有、注册处才筛：工具页要靠all() 渲染完整目录才能把委派行
        // **置灰**展示（用户要看得见「有这个能力、当前后端用不了」）。
        // 若在这里就过滤掉，工具页压根列不出这几行 —— 置灰无从谈起。
        //
        // 判定单点在 [AgentCapability]：注册、提示词、UI 灰态三处共用同一份口径，
        // 各写一份 `when(backend)` 必然漂移（§1.2）。
        add(com.mcp.core.subagent.tool.subagentTool())
        add(com.mcp.core.subagent.tool.subagentStatusTool())
        add(com.mcp.core.subagent.tool.subagentInterruptTool())
        add(com.mcp.core.subagent.tool.subagentListAgentsTool())
        add(com.mcp.core.subagent.tool.subagentSendMessageTool())
        // 等待：「我必须先拿到它的结果才能往下走」的唯一表达手段。
        add(com.mcp.core.subagent.tool.waitAgentTool())
        // 团队共享任务板（照抄 harness 的 packages/team）：四条任务板工具。
        // 与委派工具同属「多 Agent 协作」组，同样进目录、由会话桶按团队开关决定是否注册。
        add(com.mcp.team.TeamTaskTools.createTool())
        add(com.mcp.team.TeamTaskTools.listTool())
        add(com.mcp.team.TeamTaskTools.getTool())
        add(com.mcp.team.TeamTaskTools.updateTool())
        // 独立评审专用：plan 模式（只读）下可用的裁决入口。
        add(com.mcp.team.TeamTaskTools.reviewVerdictTool())
        // 主动沟通：群发给当前在线的同队成员（主控 + 活跃队友）。
        add(com.mcp.team.TeamTalkTools.sayTool())
        add(com.mcp.team.TeamTalkTools.feedTool())
        // 协同指标：从事件日志汇总（只读，不做成本上限）。
        add(com.mcp.team.TeamMetricsTools.metricsTool())
        // 本仓自己的增量，deepseek-harness 没有对应物：
        add(com.mcp.agent.subagent.structuredOutputTool())
        add(agentWorkflowTool())
        // agent_complete / agent_progress：子 Agent 的**终止/进度协议**。
        // 同样进目录、同样按后端门控 —— 「没有开始就没有结束」。
        //
        // 它们不是委派入口，而是**子 Agent 自己**用来交卷的工具：
        //   - 子 Agent 主循环把「收到 agent_complete」当作唯一正常结束条件
        //     （AgentOrchestrator 只认 task.completion，而它只由本工具的 handler 写入）；
        //   - PTC 预设下子 Agent 要在 run_code 里 `tools.agent_complete(...)` 回报结果，
        //     少注册就是 JS 侧 undefined → TypeError → 那个子 Agent 永远无法结束。
        //
        // ⚠️ 别把它们挪出目录。门控在 PresetRuntime：
        //     `for (c in AGENT_CONTROL_TOOLS) catalog.get(c)?.let { toolbox.register(it) }`
        // 目录里没有 → get 返回 null → `?.let` 静默跳过 → 即使在后端支持委派时也永不注册。
        // 曾以「弱协议后端起不了子 Agent，留着只是给模型一个调不通的工具」为由删掉这两行，
        // 那是把「目录」当成了「注册」：目录负责可发现性，门控负责可用性，两件事不能合并。
        add(agentCompleteToolNew())
        add(agentProgressToolNew())
        // 子 Agent 遇到必须让人拍板的问题时，把问题转给主控（不是自己猜）。
        // ask_user 的应答链路只在主链路生效，子 Agent 调它拿到的是 JSON 不是人的回答。
        add(com.mcp.agent.agentAskParentTool())
        }
}
