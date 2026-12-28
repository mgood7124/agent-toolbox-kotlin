# mcp 插件化现状审计（重构基线）
    
    > 目的：把「我们的插件功能还是很弱」这句话拆成可核对的数字与缺口，作为重构方案的起点。
    > 全部数字来自仓库实读（/storage/emulated/0/Work/agent-toolbox-kotlin，commit c9fe589b，工作树干净）。
    > 生成时间：2026-11-27。
    
    ---
    
    ## 1. 代码体量（实读）
    
    | 模块 | .kt 文件 | 行数 | 一句话 |
    |---|---|---|---|
    | app | 211 | 82859 | Activity/Fragment/工具定义/组合根，占 73% |
    | core | 59 | 11702 | 提示词、技能、会话、子 Agent、记忆、团队 |
    | llm | 28 | 10054 | 多后端客户端 |
    | tool-compiler | 25 | 6737 | ToolDef DSL、协议解析、PTC |
    | data | 11 | 2948 | 持久化后端 |
    | mcp-bridge | 7 | 665 | 远程 MCP |
    | litert / mnn | 13 | 957 | 端侧推理 |
    | 合计 | 354 | 365922 | |
    
    测试：233 个文件 / 29309 行（约占源码 8%）。
    
    ---
    
    ## 2. 工具系统现状：注册是编译期硬编码
    
    app/src/main/java/com/mcp/composition/ToolCatalog.kt：
    
    - 404 行，其中 76 条 add(...) 语句；
    - 覆盖 153 个不同的 tool("..."){...} 定义（全仓去重后）；
    - 70+ 个 import，全部指向具体工具工厂（com.mcp.runBash、com.mcp.todoWrite ……）；
    - class ToolCatalog(context, auth, orchestrator, skillManager, toolboxProvider, mcpRegistryProvider) —— 六个构造依赖，每加一类工具就要多一个。
    
    后果（可验证）：
    
    1. 新增工具必须改这个公共文件，多人协作必冲突；
    2. 没有「按场景只加载一部分」的概念——所有工具定义永远在内存里（过滤发生在注册后）；
    3. 注册表本身能卸载（Toolbox 有 unregister，core.kt:326），但**没有「这次注册归谁所有」的概念**——谁注册谁负责手工注销，漏一处就留幽灵工具；
    4. 第三方（插件）只能走 PluginRegistry 的另一条通道，两条通道行为不一致。
    
    已有的半成品：core/tool/ToolGroups.kt 把「哪些工具属于哪一组」做成了声明式规则表，并且被 UI 与提示词共用（注释写明这是单一事实源）。但它只做分组展示，不参与加载。
    
    ---
    
    ## 3. 能力接缝现状：3 个接缝、28 个消费点、5 个手写 var
    
    app/src/main/java/com/mcp/CapabilitySeam.kt（285 行）已经照抄了 dsh 的「接口 / Provider / Consumer」三角色：
    
    | 接缝 | 接口 | 现有实现 | 消费点 |
    |---|---|---|---|
    | 文件系统 | FsProvider | LocalFsProvider（File + SAF 双后端） | FileTools，1 处 |
    | Shell | ShellProvider | ProotShellProvider / NativeChrootShellProvider / SessionScopedPersistentShell | 8 处 |
    | 子进程 | SubprocessProvider | ProotSubprocessProvider / NativeChrootSubprocessProvider | 4 处 |
    
    注册表 object CapabilityRegistry 是三个 var 字段：
    
        object CapabilityRegistry {
            @Volatile var fs: FsProvider = LocalFsProvider
            @Volatile var shell: ShellProvider = ProotShellProvider
            @Volatile var subprocess: SubprocessProvider = ProotSubprocessProvider
            fun selectBackend(ctx: Context) { ... }
            fun resetShellToSelected() { ... }
        }
    
    三个短板：
    
    1. 无登记、无生命周期：谁提供、谁消费、何时可用全靠人记；selectBackend 是手写的「挑后端」逻辑，不是机制；
    2. 28 处直接引用 CapabilityRegistry.（grep -rn 实测），改名要全文搜索；
    3. 缺失策略是「默认值兜底」：字段初始化就给了实现，消费方永远不会遇到「没接上」。dsh 那边是明确失败，我们这里静默可用——配置错误查不出来。
    
    另有 5 个更原始的注入点，形状各不相同：
    
        // core/prompt/SystemPromptComposer.kt
        var mcpContextProvider: (() -> String)? = null
        var memoryIndexProvider: (() -> String)? = MemoryIndexBinding.provider
        // llm/LLMClientFactory.kt
        var litertClientProvider: (() -> LLMClient?)? = null
        var webAutomationDriverProvider: (() -> WebAutomationDriver?)? = null
        var mnnClientProvider: (() -> LLMClient?)? = null
    
    加第 6 个时，没有任何机制提醒「记得在 App 里注册它」。
    
    ---
    
    ## 4. 插件系统现状：3324 行，能做四件事，缺六件事
    
    app/src/main/java/com/mcp/composition/plugin/（10 个文件 / 3324 行）：
    
    | 文件 | 行数 | 职责 |
    |---|---|---|
    | PluginManager.kt | 792 | 扫描、内置解包、迁移、启停、卸载、构造工具、提示词段 |
    | PluginExecutor.kt | 449 | 三种 impl（script / mcp / static）的构造与执行 |
    | CordisPatch.kt | 396 | YAML 子集解析、!!js 求值、可移植性分类 |
    | PluginManagementFragment.kt | 377 | 插件页 |
    | PluginManifest.kt | 366 | dsh 分发包模型 |
    | PluginPanelRenderer.kt | 246 | 输入区面板渲染 |
    | PluginTools.kt | 208 | 模型侧 4 个工具 |
    | PluginUiModel.kt | 206 | 面板组件模型 |
    | PluginRegistry.kt | 187 | 唯一注册/注销出口 |
    | PluginSkillSource.kt | 97 | 插件 skills → SkillSource |
    
    ### 已经做到的
    
    - 吃 dsh 分发包（package.json + cordis.patch.yml + 自补的 plugins/<id>.json 能力声明）；
    - 三种工具实现：script（PRoot 跑 bash/python/node）、mcp（转发远程）、static（常量）；
    - 工具调用前置钩子（hooks[].stage = before_call，可 allow / deny / rewrite）；
    - 输入区自定义面板（ui[]，7 种组件）；
    - 插件自带 skills、自带提示词段（prompt 字段，上限 4000 字）；
    - 启停、重扫、精确注销、会话桶广播；
    - 三道注册门控：Android 可移植性判定、条目 disabled、ToolPrefs ∩ PresetRuntime；
    - 导入即不启用（用户点击才生效，对齐 dsh）。
    
    ### 缺的（按痛感排序）
    
    | # | 缺口 | 后果 |
    |---|---|---|
    | 1 | 无法提供「能力」 | 插件只能加工具，不能提供文件系统 / Shell / LLM / 存储等后端。dsh 里这才是插件化的主体 |
    | 2 | 无生命周期、无撤销 | 注册靠手工账本（registeredByPlugin / declaredByPlugin / loadErrors 三个 map），任一路径漏 unregister 就泄漏 |
    | 3 | 无 PENDING 态 | 「等解释器装好」「等 MCP 连上」没有状态，只能算失败或假装成功 |
    | 4 | 重载是全量重扫 | 改一个文件要重扫整个目录，没有按插件 diff |
    | 5 | config 是逐字段摊平，不是整段替换 | 与 dsh 语义相反：无法「整体换掉一段配置」 |
    | 6 | 没有安装通道 | dsh 用 pnpm 装进 profile；我们只能手动拷目录，缺 zip / URL 导入 |
    
    两条刻意保留的边界：插件代码不执行（无 DexClassLoader / 无 JS 引擎）；插件不能自己启用自己。
    
    ---
    
    ## 5. 提示词系统现状：18 个固定分块，插件占 1 段
    
    core/prompt/PromptBlockConfig.kt 定义 PromptBlockId 共 18 项：
    
    SYSTEM_PROMPT / AGENT_SOUL / SKILLS / MEMORY / MCP / PLUGIN / COMPLETE_AGENT_SOUL / MEMORY_INDEX / VOLATILE_TODO / VOLATILE_OP_HISTORY / VOLATILE_AGENT_NOTICE / TEAM_POLICY / PROTOCOL_GUIDE / TOOLS / RESULT_FORMAT / PTC_RULE / PTC_GUIDE / PTC_SDK / USER_TEXT
    
    这是一个固定枚举。dsh 的对应物是「任意插件向 ctx.systemPrompt 贡献段落」，可增可减、顺序由贡献者声明。
    
    SystemPromptComposer.kt 1311 行，PtcPresentation.kt 639 行负责把工具签名渲染成 JS/Python SDK 文本，并按 ToolGroups 分层。
    
    结论：分块机制本身是对的（dsh 也分段），缺的是「分块集合可扩展」——插件只能往已存在的 PLUGIN 段塞文字，不能新增自己的段。
    
    ---
    
    ## 6. Agent / 会话现状：形状接近，扩展性不足
    
    - core/session/：SessionEvent / KnownEventTypes / SessionProjection / SessionRepair / SessionObservation / SessionPorts 等 10 个文件；
    - core/subagent/：17 个文件 + tool/ 子目录 / 3451 行，含 SubagentRuntime（provider 注册、深度限制、能力断言）、SubagentProjection、OutOfProcess；
    - core/team/ + app/team/：任务板、写范围守卫、进度同步 / 1123 行；
    - core/memory/：834 行，含本地方言嵌入。
    
    dsh 对应物是 SessionEventMap 可扩展 + 每个领域注册自己的折叠单元 + ctx.subagents 六个 provider。我们形状接近，缺的是「第三方能否扩展事件类型与投影」——现在是枚举加 when 分支。
    
    ---
    
    ## 7. 一句话差距总结
    
    > 我们的插件系统是「往固定内核上加东西」：内核（ToolCatalog 的 404 行、CapabilityRegistry 的三个 var、PromptBlockId 的固定枚举、PluginRegistry 的三个 map）全部写死，插件只能在预留插槽里塞工具。
    >
    > dsh 是「内核本身也是拼出来的」：没有预留插槽，只有一棵由 96 个 patch 条目组成的插件树，工具、文件系统、Shell、LLM、存储、提示词段、会话标题全都是同一棵树上的节点。
    
    差距不在功能数量（我们 153 个工具，比 dsh 多数插件包都多），而在连接方式。
    