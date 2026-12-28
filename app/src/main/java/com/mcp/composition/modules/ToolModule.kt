package com.mcp.composition.modules
    
    import android.content.Context
    import com.mcp.McpRemoteRegistry
    import com.mcp.agent.AgentOrchestrator
    import com.mcp.deepseek.AuthPrefs
    import com.mcp.skill.SkillManager
    import com.mcp.toolbox.ToolDef
    import com.mcp.toolbox.Toolbox
    
    /**
     * 一组工具的贡献点。
     *
     * 这里是「工具从哪来」的唯一声明点：新增工具只新增模块，或加入已有模块，
     * 并把它登记到 [com.mcp.composition.ToolCatalog.modules]；不要改工具目录的装配逻辑。
     * [name] 用于日志与冲突诊断；[contribute] 必须保持确定顺序。
     */
    interface ToolModule {
        val name: String
        fun contribute(ctx: ToolModuleContext): List<ToolDef>
    }
    
    /** 模块共享的组合依赖；惰性 provider 保留原语义，避免反向引用造成循环依赖。 */
    class ToolModuleContext(
        /** Android ApplicationContext。 */
        val context: Context,
        /** DeepSeek/OpenAI 认证偏好（多模态与联网工具需要）。 */
        val auth: AuthPrefs,
        /** Agent 编排器（Agent 工具需要）。 */
        val orchestrator: AgentOrchestrator,
        /** 技能管理器（Skill 管理工具需要）。 */
        val skillManager: SkillManager,
        /** 惰性返回最终 Toolbox（batch / PTC 需要反向引用）。 */
        val toolboxProvider: () -> Toolbox,
        /** 远程 MCP 注册表（Client 方向）；组合根先创建，模块惰性取用。 */
        val mcpRegistryProvider: () -> McpRemoteRegistry,
    )
    
