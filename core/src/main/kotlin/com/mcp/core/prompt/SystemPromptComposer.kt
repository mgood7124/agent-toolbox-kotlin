package com.mcp.core.prompt

import android.content.Context
import com.mcp.core.service.Services
import com.mcp.core.skill.SkillPreferences
import com.mcp.core.skill.SkillRepository
import com.mcp.core.tool.stableToolDescriptions
import com.mcp.toolbox.ToolCompiler
import com.mcp.toolbox.Toolbox

/**
 * 系统提示词与工具协议的组合器。
 *
 * 提示词属于会话编排层，不属于 WebView、LLM HTTP 客户端或设置页面。
 * 该类统一 DeepSeek 中文四行协议、OpenAI 原生工具调用和渠道接入的注入规则。
 */
/**
 * 把「用户追加上下文」（人设档案的 `userContext`）追加进正在构建的 system 文本。
 *
 * 三条约束，每条都对应一个会咬人的场景：
 *
 *  1. **空白不注入**。空白时直接 return，连 `---` 分隔符都不产生 ——
 *     否则每份没填这段的人设都会在 system 里多出一个悬空分隔符，
 *     既占字节又让「段边界」变得不可信。
 *  2. **前置分隔符**。它接在既有段之后，必须先写 `\n\n---\n\n`；
 *     若自己就是第一段（前面的段全为空），则不加前缀，避免 system 以 `---` 开头。
 *  3. **不转义、不裁剪**。用户写什么就是什么：他可能贴代码块、贴 YAML、贴表格。
 *     裁剪会让模型按半截背景做事且不自知；转义会把 Markdown 弄成反斜杠地狱。
 *
 * 放在稳定 system 里是刻意的：它只在用户手改时变一次，属于低频变化。
 */
private fun StringBuilder.appendUserContext(base: StringBuilder, raw: String?) {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return
    // 已有内容才需要分隔符；空 system 不该以 --- 开头。
    if (base.isNotEmpty()) base.append("\n\n---\n\n")
    base.append(text)
}

class SystemPromptComposer(
    private val context: Context,
    private val skillRepository: SkillRepository
) {
    /**
     * 取一次远程 MCP 清单文本（Markdown：有哪些服务、各自暴露什么工具、端点在哪、怎么调用）。
     *
     * 来源是进程级服务 [PromptSeams.McpContext]，由 app 的组合根在启动时注册
     * （实现是 `McpRemoteRegistry.describeForPrompt`，它自己会按预设白名单决定要不要列）。
     * 无远程服务时返回空串，消费方据此跳过整段、不产生空段。
     */
    // 这里**没有** xxxProvider 实例字段了。
    //
    // 改造前（docs/plugin-refactor/00-current-state.md 记录的就是那一版）：
    //     var mcpContextProvider: (() -> String)? = null
    //     var memoryIndexProvider: (() -> String)? = MemoryIndexBinding.provider
    // 两个实例字段＝两个注入点，靠 4 个构造点（ChatBridge / AgentOrchestrator / 微信 responder /
    // Xposed 引擎）各自记得赋一次值。漏一个既不报错也不抛，只表现为「某条渠道的提示词里没有记忆」，
    // 而 grep `provider = {` 只会看到三处赋值，看不出少了一处。
    //
    // 现在取数一律走 [PromptSeams] 上的键（进程级注册在 app 的 ServiceWiring，启动时校验完整性）：
    //  - MCP 清单：[mcpContextProviderText] → PromptSeams.mcpContextText()
    //  - 记忆索引：[memoryIndexRows] 里直接 Services.get(PromptSeams.MemoryIndex)
    //  - 记忆开关：MemoryIndexBinding.isAvailable()（仍是它自己的对象，键只搬取数函数）
    //
    // 反例（别改回去）：为了「少一次 get」而在构造时把 provider 取进实例字段。
    // 注册发生在组合根，而 composer 可能比它先构造（设置页预览、单测），取到的是 null 并**永远**是 null。
    // 原先下面的 init 块就是给这个反例兜底的，现在一起删掉了。
    private fun mcpContextProviderText(): String = PromptSeams.mcpContextText()

    
        fun preload() {
        // 预热由调用方放到自己的 IO scope 中执行；这里保持同步 API，便于测试和渠道复用。
        systemPrompt()
    }

    fun composeDeepSeek(
        toolbox: Toolbox,
        userText: String,
        workspaceDir: String? = null,
        ptc: PtcRequestContext? = null,
        /** 预设覆盖快照：按会话传入，避免多会话并发时读到别的会话的预设。 */
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        /** 用户可编辑分块配置：不传即全启用、无覆盖，行为与改造前逐字节一致。 */
        blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
    ): String = composeDeepSeekSections(toolbox, userText, workspaceDir, ptc, override, blocks)
        .filter { it.applies && it.enabled && it.effectiveText.isNotEmpty() }
        .joinToString(PROMPT_SECTION_SEPARATOR) { it.effectiveText }

    /**
     * 返回本次 DeepSeek 直连提示词的**全部组成块**（含当前形态下不生效的块）。
     *
     * 这是下发拼接与设置页预览 / 编辑 / token 估算的**唯一事实源**：
     *  - [composeDeepSeek] 只做「按开关过滤 + 按分隔符拼接」；
     *  - 设置页拿同一份列表展示每块文本、开关态、覆盖态与估算 token。
     * 因此不会出现「设置里看到的」和「实际发给模型」不一致。
     *
     * 段序是契约：身份段（System → Agent.md → 技能 → MCP）→ 协议段 → 用户输入。
     * PTC 形态下协议段换成「硬约束 → PTC 指南 → 程序内 SDK」，顺序不可调换
     * （PTC 指南末尾把工具指向紧随其后的 SDK 段）。非当前形态的块仍会返回，
     * 但 `applies=false`，仅供设置页展示与编辑，不参与下发。
     */
    fun composeDeepSeekSections(
        toolbox: Toolbox,
        userText: String,
        workspaceDir: String? = null,
        ptc: PtcRequestContext? = null,
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
    ): List<PromptSection> {
        // 无工具时旧行为是「原样返回 userText，不注入任何 system 段」。
        if (toolbox.all().isEmpty()) {
            return listOf(blocks.section(PromptBlockId.USER_TEXT, userText, applies = true))
        }
        // 「多 Agent 协作」那节按**委派工具是否真的在箱里**决定要不要留（同旧逻辑）。
        val capable = toolbox.all().any { it.name == SUBAGENT_ENTRY_TOOL }
        val ptcActive = ptc != null
        val style = override.protocolStyle
        val sections = ArrayList<PromptSection>(11)

        sections.addAll(deepSeekIdentitySections(workspaceDir, ptcActive, override, capable, blocks))

        // ── 协议段（普通 / PTC 二选一）──
        // PTC 下**不能**再注入通用 DEEPSEEK_PROTOCOL_GUIDE：它的示例是
        // `tool_call: read_file/write_file` 等直调，在 PTC 下被 PTC_ONLY_RULE 禁止，
        // 会造成「示例教 A、约束禁 A」的自相矛盾。PTC 专用指南见 PTC_PROTOCOL_GUIDE。
        //
        // 协议段三块都受「人设五段」里的三段影响（调用方式 / 工具列表形式 / 工具解析器），
        // 优先级：用户自定义文本 > 解析模板接管 > 按协议风格内置。这三段只在文本协议
        // 后端（DeepSeek / Web）生效，OpenAI / LiteRT / MNN 走原生 function calling。
        val callStyle = override.customCallStyle?.takeIf { it.isNotBlank() }
        val toolList = override.customToolList?.takeIf { it.isNotBlank() }
        val toolParser = override.customToolParser?.takeIf { it.isNotBlank() }
        // 「工具解析器」是**运行时解析规则**（占位符样板 / `regex:` 正则）：只有被判为合法模板
        // 才启用自定义解析；旧档案里存的自然语言「工具结果格式」判为非模板 → 完全走旧路径。
        val parserTpl = toolParser?.takeIf { com.mcp.toolbox.CustomToolParser.isTemplate(it) }
        // 解析模板生效时由它渲染格式说明、接管「调用方式」段：解析规则与给模型看的格式
        // 必须同源，否则会「提示词教 A、解析器只认 B」。
        val guide = if (parserTpl != null) {
            com.mcp.toolbox.CustomToolParser.formatGuide(parserTpl)
        } else {
            // 协议指南按预设/人设风格选择：XML 教 DSML 标签、JSON 教 JSON 数组、其余教行式（默认）。
            // 解析层三套都认，故这只是「引导模型用哪套」，不是互斥开关。
            callStyle ?: when (style) {
                PresetPromptOverride.ProtocolStyle.XML -> xmlProtocolGuide(toolbox.names())
                PresetPromptOverride.ProtocolStyle.JSON -> jsonProtocolGuide(toolbox.names())
                PresetPromptOverride.ProtocolStyle.LINE -> lineProtocolGuide(toolbox.names())
            }
        }
        // 工具清单的值格式提示必须与上面的协议指南一致，否则模型会收到两套冲突指令。
        val toolProtocolStyle = when (style) {
            PresetPromptOverride.ProtocolStyle.XML -> com.mcp.toolbox.ToolProtocolStyle.XML
            PresetPromptOverride.ProtocolStyle.JSON -> com.mcp.toolbox.ToolProtocolStyle.JSON
            PresetPromptOverride.ProtocolStyle.LINE -> com.mcp.toolbox.ToolProtocolStyle.LINE
        }
        // 工具清单：自定义「工具列表形式」整体替换本段（用户写什么就原样拼进 system，
        // 需自行保证工具名/参数与真实工具一致——解析层按工具名匹配，写错会 unknown tool）。
        // 工具清单也走日期/时刻遮罩：DeepSeek 逆向按「系统段指纹」决定是否重新注入，
        // 描述里一个会变的日期就会让每轮都判成「系统变了」，整段重发并浪费前缀缓存。
        val toolsText = toolList ?: ToolCompiler.toProtocolTools(
            stableToolDescriptions(toolbox.all()), toolProtocolStyle,
        )
        // 结果回传格式：模板生效时一律用内置格式段（解析规则不管「怎么回传」）；
        // 非模板的旧版自然语言说明仍按旧语义整体替换本段，空白回落内置。
        val resultText = if (parserTpl != null) toolResultFormatGuide(style) else {
            toolParser ?: toolResultFormatGuide(style)
        }
        sections += blocks.section(PromptBlockId.PROTOCOL_GUIDE, guide, applies = !ptcActive)
        sections += blocks.section(PromptBlockId.TOOLS, toolsText, applies = !ptcActive)
        sections += blocks.section(PromptBlockId.RESULT_FORMAT, resultText, applies = !ptcActive)
        val ptcTriple = ptc?.let { ptcProtocolSections(it) }
        sections += blocks.section(
            PromptBlockId.PTC_RULE, ptcTriple?.getOrNull(0).orEmpty(), applies = ptcActive,
        )
        sections += blocks.section(
            PromptBlockId.PTC_GUIDE, ptcTriple?.getOrNull(1).orEmpty(), applies = ptcActive,
        )
        sections += blocks.section(
            PromptBlockId.PTC_SDK, ptcTriple?.getOrNull(2).orEmpty(), applies = ptcActive,
        )

        // 团队协作说明**不在这里**：它随「团队」开关频繁切换，放进 system 会让整段前缀
        // 每次切换都失效。改由调用方放进易变段（本来每轮都会重写的那一条），
        // 见 ChatBridge.buildOpenAIVolatileContent。
        sections += blocks.section(PromptBlockId.USER_TEXT, userText, applies = true)
        return sections
    }

    /** 身份段四块：System 模板 → Agent.md → 技能清单 → 远程 MCP 清单。 */
    private fun deepSeekIdentitySections(
        workspaceDir: String?,
        ptcActive: Boolean,
        override: PresetPromptOverride.Snapshot,
        subagentCapable: Boolean,
        blocks: PromptBlockConfig,
        workspaceInSystem: Boolean = true,
    ): List<PromptSection> {
        // 段位判据与 OpenAI 链共用同一份纯函数（§1.2）：bare 是硬开关，complete/restricted
        // 各自关掉人格、技能。分块架构不改变判据，只是把「每段文本」也交给用户改。
        val flags = promptSectionFlags(override.bare, override.complete, override.restricted, ptcActive, blocks)
        // 身份段优先级：**分块自定义文本 > 用户选中的人设 > 预设整体替换 > assets 模板**。
        // 自定义块文本同样享有占位符语义（设置页 hint 里承诺过），故与模板走同一套替换。
        val workspaceValue = workspaceDir?.takeIf { it.isNotBlank() }
            ?: "（当前未指定具体工作目录，写入文件时请使用应用内部可写路径）"
        val customSystem = blocks.customText(PromptBlockId.SYSTEM_PROMPT)
        val systemText = if (customSystem != null) {
            if (customSystem.isEmpty()) "" else {
                if (workspaceInSystem) {
                    stripSubagentBlock(
                        ensureWorkspaceSection(
                            customSystem.replace("{{WORKSPACE_DIR}}", workspaceValue), workspaceDir,
                        ),
                        subagentCapable,
                    )
                } else {
                    stableSystemText(customSystem, subagentCapable)
                }
            }
        } else {
            // renderSystemPrompt 已含「人设 > 预设 > 模板」与占位符替换、工作目录段、子 Agent 段裁剪。
            if (workspaceInSystem) {
                renderSystemPrompt(workspaceDir, override, subagentCapable).orEmpty()
            } else {
                renderStableSystemPrompt(override, subagentCapable).orEmpty()
            }
        }

        // 用户显式选中的人设 Agent.md 不被 bare/complete 吞掉——身份在两条组包链（=所有后端）一致生效。
        val agentText = if (shouldInjectAgentSoul(flags, override.customAgentMd, blocks)) {
            agentSoul(override).orEmpty()
        } else ""

        // 技能清单只在技能真的可调时注入（受限且非 PTC 时跳过，理由同旧实现）。
        val skillDesc = if (flags.skills) enabledSkillDescription() else ""
        val skillsText = if (skillDesc.isEmpty()) "" else
            "## 已启用的知识技能\n你可以通过 /skill <名称> 命令加载完整技能文档。当前已启用的技能:\n$skillDesc"

        // 空白清单不产生空段（否则会多发一个 --- 分隔符）。
        // 极简且非 PTC：白名单不含 remote_*，远程工具根本没注册，不能列进 MCP 清单
        // （否则模型会去调不存在的工具）。判据用**本会话**的快照，不读进程级预设。
        val mcpText = if (flags.mcp && (!override.restricted || ptcActive)) {
            mcpContextProviderText().takeIf { it.isNotBlank() }.orEmpty()
        } else ""

        // 记忆索引**就在 system 里** —— 对 DeepSeek 逆向来说，没有别的选择。
        //
        // 它的整个上下文就是**一条 prompt**：没有 messages 数组，也就没有「历史之后、
        // 当前提问之前」这种位置。易变段那套「独立消息」在这里根本不存在，
        // 硬要区分只会绕一圈又回到 prompt 里 —— 所以直接拼在这里，最直白。
        //
        // 代价：记忆一改，整条 prompt 变字节，缓存前缀全废。
        // 但这是 DeepSeek 反向通道的结构决定的，不是设计选择。
        val memoryText = memorySectionText()
        val pluginText = pluginSectionText()

        val identityBlocks = listOf(
            blocks.section(PromptBlockId.SYSTEM_PROMPT, systemText, applies = true),
            blocks.section(PromptBlockId.AGENT_SOUL, agentText, applies = true),
            blocks.section(PromptBlockId.SKILLS, skillsText, applies = true),
            // 记忆索引独立于 flags.mcp（见上）：MCP 清单是「这台设备挂了哪些外部服务」，
            // 极简下不列；记忆是「用户自己的事实与偏好」，任何预设都该带上。
            blocks.section(PromptBlockId.MEMORY, memoryText, applies = true),
            blocks.section(PromptBlockId.MCP, mcpText, applies = true),
            // 用户追加上下文：与 OpenAI 链同一段文本、同一个分块开关。
            // 原样追加、不替换任何段；空白时 defaultText 为空，section 会自己跳过。
            blocks.section(
                PromptBlockId.USER_CONTEXT,
                override.customUserContext?.trim().orEmpty(),
                applies = true,
            ),
            // 插件说明：与 MCP 同属「本机能力清单」，但不随 bare/complete 硬屏蔽 ——
            // 插件工具若在箱里（预设允许），模型就必须知道它们从哪来；插件工具被预设挡掉时
            // provider 本身也列不出它（只列已注册的）。关掉只有一种意图：不想让提示词多这段。
            blocks.section(PromptBlockId.PLUGIN, pluginText, applies = true),
        )
        //
        // 插件声明的提示词段：**稳定段与易变段必须分开排位**。
        //
        // DeepSeek 逆向只有一条 prompt，没有「独立易变消息」可用，所有段都在这条串里。
        // 而前缀缓存按**内容前缀**匹配：某段一变，它**之后**的全部失效。
        // 旧写法直接 `registeredSections().map{}` 接在末尾 —— 而 registeredSections()
        // 是按 (order, id) 排序的，于是「插件 A 的易变段 order=40」会排在
        // 「插件 B 的稳定段 order=50」**前面**：A 一段内容抖动，B 及之后全部重算。
        //
        // 现在按 stable 切两段：稳定段按声明顺序占位（它们本就该在稳定区），
        // 易变段**一律垫到最末**。这样易变段的每一次变化只影响它自己 ——
        // 它后面已经没有稳定内容了。
        val pluginSections = PluginPromptBinding.registeredSections()
        val stablePlugin = pluginSections
            .filter { (id, _) -> id.stable }
            .map { (id, section) -> blocks.section(id, section.text, applies = true) }
        val volatilePlugin = pluginSections
            .filter { (id, _) -> !id.stable }
            .map { (id, section) -> blocks.section(id, section.text, applies = true) }
        return identityBlocks + stablePlugin + volatilePlugin
    }

    /**
     * OpenAI 后端的 system message —— **只含逐字节稳定的内容**。
     *
     * 为什么不把待办 / 操作记录拼进来（那两段变化频繁）：
     *  缓存按**内容前缀**匹配：system 里任何一处字节不同，它**后面**的 token 就全部不能复用——
     *  哪怕变化只发生在末尾，前面几万 token 的 system_prompt / Agent.md / 协议段也会跟着作废。
     *
     * ⚠️ 缓存在**服务端自动开关**，客户端没有任何「打开 / 关闭缓存」的按钮（见 docs/prefix-cache.md）。
     *  这里做的是**摆放位置**：把会变的内容挪到请求末尾，让前面那截保持逐字节相同。
     *  能省的只是「命中不了的那部分」重新计费，不是把缓存关掉。
     *  故把它们改由 [composeOpenAiVolatileSections] 渲染成独立消息，
     *  放在历史之后、当前提问之前（见 ChatBridge.seedOpenAIMessages）。
     *
     * 本函数保留 todoContext / operationHistory 两个参数只为**兼容既有调用方**；
     * 传入值不再被拼进 system，由调用方改用 composeOpenAiVolatileSections。
     *
     * 工具定义由 tools 参数传递（原生 function calling），这里不注入工具清单。
     *
     * **后端边界（人设五段在这里只认身份段）**：OpenAI / LiteRT / MNN 有原生
     * function calling / tool schema，比在正文里手写调用的文本协议更可靠，故人设里的
     * 「调用方式（调用说明）/ 工具解析器（解析说明）/ 工具列表形式（教程）」三段
     * **一律不参与本组包链**——它们只在 [composeDeepSeek]（DeepSeek / Web 文本协议后端）
     * 拼装。本函数从头到尾不读 override.customCallStyle / customToolList /
     * customToolParser，也不注入任何调用格式指南、工具清单、结果回传格式。
     *
     * 人设在这里只贡献**身份段**：系统提示词（[renderSystemPrompt]）与
     * Agent.md（[agentSoul]）。这两段才要求「选了设定、发起会话、所有后端都适用」，
     * 因此与 DeepSeek 链共用同一套判据（见 [resolvePersonaSystemPrompt]、
     * [shouldInjectAgentSoul]），不会被预设的 systemPromptOverride / bare 顶掉。
     */
    @Suppress("UNUSED_PARAMETER")
    fun composeOpenAiSystemContent(
        todoContext: String? = null,
        operationHistory: String = "",
        workspaceDir: String? = null,
        ptc: PtcRequestContext? = null,
        /** 预设覆盖快照：按会话传入，避免多会话并发时读到别的会话的预设。 */
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        /** 段位配置：与 DeepSeek 链同一份，缺了它 flags 无法判定哪些段该出。 */
        blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
        /**
         * 是否把本会话的工作目录写进稳定 system。
         *
         * OpenAI 兼容路径传 false：工作目录改由易变段提供（ChatBridge 的 `workspace_dir`）。
         * 为什么：缓存按内容前缀匹配，而每个会话的工作目录都不同 —— 那一行若在 system 里，
         * 所有会话的 system 从那一行起就分叉，前面几万 token 永远无法跨会话复用。
         * 挪出去以后，同一预设 / 人设 / 技能 / MCP 下的 system 在所有会话（含子 Agent）逐字节相同，
         * 首次请求就能命中上一次会话暖好的 system 前缀；工作目录仍以 role=system 的易变段
         * 原样送达模型。DeepSeek 单 prompt 链仍走默认 true。
         */
        workspaceInSystem: Boolean = true,
    ): String {
        // 段位判据与 DeepSeek 路径共用同一份纯函数，避免两条组包链各写一份后分叉（§1.2）。
        val flags = promptSectionFlags(override.bare, override.complete, override.restricted, ptc != null, blocks)
        val skillDesc = if (flags.skills) enabledSkillDescription() else ""
        // 记忆：**用法规范**（稳定文本）进 system；索引行仍是易变段
        // （composeOpenAiVolatileSections，放在历史之后、当前提问之前）。
        val base = buildString {
            val renderedSystem = if (workspaceInSystem) {
                renderSystemPrompt(workspaceDir, override)
            } else {
                renderStableSystemPrompt(override)
            }
            renderedSystem?.let {
                append(it)
                append("\n\n---\n\n")
            }
            // 身份段（系统提示词 / Agent.md）跨所有后端统一：选中的人设即便在
            // bare/complete 预设下也不被顶掉（shouldInjectAgentSoul）。协议三段
            // 不由本函数负责，也不在这里注入——见本函数 KDoc 的「后端边界」。
            if (shouldInjectAgentSoul(flags, override.customAgentMd, blocks)) {
                agentSoul(override)?.let {
                    append(it)
                    append("\n\n---\n\n")
                }
            }
            if (skillDesc.isNotEmpty()) {
                append("## 已启用的知识技能\n")
                append("你可以通过 /skill <名称> 命令加载完整技能文档。当前已启用的技能:\n")
                append(skillDesc)
            }

            // 记忆使用规范：**稳定文本**（逐字节不变），所以放 system 不伤前缀缓存。
            // 库为空也必须注入 —— 第一次写入恰恰发生在库还空着的时候。早先这里只有
            // 「有索引行才拼」的索引段，空库时模型完全不知道有记忆库，于是永远不写。
            // 索引行仍走易变段（见 composeOpenAiVolatileSections），两者分工见 MemoryPromptGuide。
            if (blocks.isEnabled(PromptBlockId.MEMORY) && MemoryIndexBinding.isAvailable()) {
                append("\n\n---\n\n")
                append(MemoryPromptGuide.TEXT)
            }

            // 远程 MCP 服务清单：bare 预设硬屏蔽；极简且非 PTC 也不注入（remote_* 未注册）。
            // 判据用本会话快照，避免全局 PresetRuntime.current 在并行会话间串台，
            // 保持同一会话 system 的 MCP 段逐字节稳定。
            if (flags.mcp && (!override.restricted || ptc != null)) {
                val mcpDesc = mcpContextProviderText()
                if (mcpDesc.isNotBlank()) {
                    append("\n\n---\n\n")
                    append(mcpDesc)
                }
            }
            // 用户追加上下文：**原样追加**，不替换任何既有段。
            //
            // 放稳定 system 的理由：它只在用户手改人设档案时变一次，属于低频变化；
            // 放进易变段会让它每轮重发一份，还要跟着记忆索引一起被重算。
            //
            // 不受 bare/complete 影响：它是用户显式写下的背景（项目约定、术语表、
            // 当前任务上下文），被预设静默吞掉等于「写了没生效」——那是最难查的一类。
            // 但走分块开关：用户想关就关（PromptBlockId.USER_CONTEXT）。
            if (blocks.isEnabled(PromptBlockId.USER_CONTEXT)) {
                appendUserContext(base = this, override.customUserContext)
            }

            // 插件说明与插件声明的提示词段：**不在 system 里**。
            //
            // 它们随「插件启用 / 停用 / 安装 / 重扫」变化。system 是缓存前缀的根基 ——
            // 这里改一个字节，后面整段历史（几十万 token）全部失去前缀缓存。
            // 实测：启停一次插件，下一轮命中率从 99.9% 掉到接近 0，整轮全价。
            //
            // 改由易变段承载（ChatBridge 的 plugin_sections）：那条消息本来每轮都在
            // 缓冲末尾追加，且「只发变化段」—— 插件段没变时一个字都不发，变了只追加
            // 自己那一条（它后面没有别的内容，代价最小）。
            //
            // 注意：DeepSeek 逆向链只有一条 prompt（没有独立易变消息），插件段仍留在
            // 它的 system 里（见 composeDeepSeekSections 的 PLUGIN 分块）。
            // PTC 呈现折叠：模型直接可见工具只剩 run_code，其余工具签名走 tools:sdk 段。
            if (ptc != null) {
                // OpenAI 走**原生 function calling 版**的 PTC 段：硬约束（原生措辞）+ 程序内 SDK，
                // **不含中文四行协议指南**。中文四行指南教「在正文里手写调用」，而本后端工具定义走
                // `tools` 参数、模型应按原生 `tool_calls` 调用——同时注入会自相矛盾，实测会让模型
                // 偶发手写正文调用（调用不被识别）。DeepSeek 路径才用带 guide 的 ptcProtocolSections。
                append("\n\n---\n\n")
                append(ptcProtocolSectionsForOpenAI(ptc).joinToString("\n\n---\n\n"))
            }
        }
        // 变化段（待办 / 操作记录）**不再拼进 system**，见 composeOpenAiVolatileSections。
        // 团队协作说明**不在这里**：团队开关会频繁切换，而 system 是缓存前缀的根基，
        // 一次切换就要重算整段（历史越长越贵）。它改由易变段承载 —— 那条本来每轮都变，
        // 切换开关不会波及前缀。见 ChatBridge.buildOpenAIVolatileContent。
        return base
    }

    /**
     * OpenAI 路径的**变化段**：当前只剩记忆索引（待办 / 操作记录 / 子 Agent 通知已下线）。
     *
     * 记忆的**用法规范不在这里**：它是逐字节稳定的文本，已进 system
     * （见 [composeOpenAiSystemContent]）。这里只放会变的索引行，位置放在历史之后、
     * 当前提问之前，让前面整段前缀命中缓存。
     *
     * 渲染为独立消息（role=system），由调用方放在**历史之后、当前提问之前**——
     * 这样 system（稳定）与历史（逐轮增长）之间的整个前缀都能命中缓存，
     * 只有最后这几条短消息是新的。
     *
     * 判空：索引为空就不产生消息（调用方据此不追加 system，避免空消息多一处前缀分叉点）。
     * 是否注入由 [PromptBlockConfig.volatileEnabled] 逐块判定：complete / bare 只决定「用户没表态时的默认值」，
     * 用户手动表过态的以用户为准 —— 这一点容易误读成「complete 就不注入」，所以在此写明。
     *
     * @return 可直接作为消息 content 的文本；无内容时返回空串。
     */
    fun composeOpenAiVolatileSections(
        todoContext: String? = null,
        operationHistory: String = "",
        /** 子 Agent 完成通知（一次性消费，见 AgentResultInbox）。空则不注入。 */
        agentResults: String? = null,
        /** 预设覆盖快照：按会话传入，避免多会话并发时读到别的会话的预设。 */
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        /**
         * 设置页的逐块开关快照。
         *
         * 必须显式传下来：易变四段现在各有独立开关（[PromptBlockId.MEMORY_INDEX] 等），
         * 组包时若不带上这份配置，用户在设置页关掉的段照样会被注入 ——
         * 那就是「开关点了没反应」的另一类 bug。默认值保持全启用，兼容旧调用点。
         */
        blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
        /**
         * 插件声明的提示词段（`!stable` 的那批）。
         *
         * ## 为什么改成传参，而不是在这里自己取
         *
         * 旧实现在函数体里直接读 [PluginPromptBinding.registeredSections]。后果是
         * **同一批正文被取了两次**：调用方 [com.mcp.ChatBridge.buildOpenAIVolatileContent]
         * 也有一份 `VolatilePart("plugin_sections", …)`。两份都拼进易变消息，
         * 真机实测同一条 system 里 `[MODE: UNRESTRICTED SANDBOX` 出现两次，
         * 中间隔着记忆索引 —— 25KB 的插件正文每轮多付一遍。
         *
         * 更深一层：:core 不该读 app 侧注册的全局状态。谁注入、注入到哪一段，
         * 是调用方的编排决策，core 只负责把给它的东西渲染出来。
         *
         * 默认空列表 = 由调用方自己注入（当前就是 ChatBridge 的独立 `plugin_sections` 段，
         * 那样每段有自己的「只发变化」快照，插件段稳定时发过一次就不再进请求）。
         */
        pluginSections: List<String> = emptyList(),
    ): String = renderOpenAiVolatileSections(
        todoContext,
        operationHistory,
        // bare（极简模式）与 complete 的含义：**默认**不注入「每轮都变」的易变段。
        // 注意它只是默认值，不再是总闸 —— 记忆索引这一段在
        // [PromptBlockConfig.volatileEnabled] 里被刻意排除在连坐之外。
        complete = override.complete || override.bare,
        agentResults = agentResults,
        // 记忆索引：与 DeepSeek 链共用同一个提供者（MemoryIndexBinding）。
        // 不传的话 OpenAI 后端下模型**完全看不到记忆** —— 记忆页里明明存了东西，
        // 对话里却像什么都没记过。
        //
        // 用法规范已进稳定 system（见 composeOpenAiSystemContent），这里只放会变的索引行；
        // 用户关掉 MEMORY 块 = 完全禁用注入，索引也一并不发（否则「关了还在」）。
        //
        // ⚠️ 实测踩过一次：这个参数加上了、函数体里却没 add 它，等于白传。
        // 所以单测（core/MemoryPromptInjectionTest）里额外断言「渲染结果包含索引行」，
        // 而不是只测 provider 能返回文本。
        memoryIndex = if (blocks.isEnabled(PromptBlockId.MEMORY)) {
            MemoryPromptGuide.indexSection(memoryIndexRows())
        } else "",
        blocks = blocks,
        // 插件段由参数传入（见 pluginSections 的 KDoc）。
        // 这里不再读 PluginPromptBinding —— 那会让「谁注入」变成隐式的。
        pluginSections = pluginSections,
    )

    /**
     * 与主 Agent **同一份身份段**（system_prompt 模板 + Agent.md + 技能清单 + MCP 清单）。
     *
     * 为什么单开这个入口：子 Agent 不再有独立人格 —— AgentType 那一层（角色 / 白名单 /
     * 权限天花板）已下线，子 Agent 直接跑主 Agent 的全套。提示词分歧正是这次要消掉的
     * 三处冗余之一，所以这里**转调** [buildDeepSeekSystemContent] 而不是另写一份：
     * 主链路那份身份文本就是它，两处各写一份必然漂移（AGENTS.md §1.2）。
     *
     * 子 Agent 自己的那些段（工具清单 / 协议 / 任务跟踪 / 起始目录 / 委派深度）
     * 由 AgentOrchestrator 接在它后面 —— 那是编排层的事，不属于身份。
     */
    fun identityBlock(
        workspaceDir: String? = null,
        ptcActive: Boolean = false,
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        subagentCapable: Boolean = true,
        /**
         * false：不把工作目录写进身份段。子 Agent 的起始目录已在它自己的 system 尾部
         * （「开始目录」段）给出，身份段因此可在所有子 Agent 之间逐字节共享。
         */
        workspaceInSystem: Boolean = true,
    ): String = buildDeepSeekSystemContent(
        workspaceDir, ptcActive, override, subagentCapable, workspaceInSystem,
    )

    /**
     * OpenAI 路径的「工作目录」上下文段（由调用方放进易变段，不占稳定 system 前缀）。
     *
     * 与 [renderSystemPrompt] 里的工作目录段同一份文本真源（[workspaceSection]），
     * 只是送达位置不同：稳定前缀留给所有会话共享，会话专属的绝对路径只在这里。
     */
    fun workspaceContext(workspaceDir: String?): String =
        workspaceDir?.takeIf { it.isNotBlank() }?.let { workspaceSection(it) }.orEmpty()

    /**
     * 子 Agent / 微信等「只要身份段」的入口仍走这里。
     * 直接复用 [deepSeekIdentitySections]（同一份事实源），用默认配置拼接，
     * 因此不受用户在设置页关掉的块影响，行为与改造前一致。
     */
    private fun buildDeepSeekSystemContent(
        workspaceDir: String?,
        ptcActive: Boolean,
        override: PresetPromptOverride.Snapshot,
        subagentCapable: Boolean = true,
        workspaceInSystem: Boolean = true,
    ): String = deepSeekIdentitySections(
        workspaceDir, ptcActive, override, subagentCapable, PromptBlockConfig.DEFAULT, workspaceInSystem,
    ).filter { it.effectiveText.isNotEmpty() }
        .joinToString(PROMPT_SECTION_SEPARATOR) { it.effectiveText }
    /**
     * 已启用技能的清单文本（拼进首条 system，属于缓存前缀的根基）。
     *
     * 两个不变量：
     * 1. **按名字排序** —— `allSkills()` 返回 LinkedHashMap 的插入序，而插入序来自
     *    目录扫描顺序（`assets.list` 不保证稳定）与插件加载先后。顺序一变，
     *    后面几万 token 全部失去前缀缓存，而且没有任何功能症状。
     * 2. **逐字节稳定** —— 见下面对缓存的说明。
     */
    private fun enabledSkillDescription(): String {
        // 技能清单在**首条 system** 里，它变一个字节，其后全部历史都要重算。
        // 真机实测（会话 c821c77c, seq 4315→4316）：某技能 description 从「v3」改成「v3.1」，
        // system 由 23052 涨到 23120，该轮命中率 99.9% → 93.0%，一次损失 1.5 万 token。
        //
        // 那次变化本身是「合理的」（技能真的升级了），但**探测方式不合理**：
        // 早先每次 compose 都现场重扫，于是「技能文件 mtime 恰好在这两轮之间变过一次」
        // 也会被当成内容变了 —— 而用户什么都没改。
        //
        // 现在按仓库版本戳缓存：戳不变就复用同一个字符串实例，
        // 既省掉每轮的 join，也保证 system 逐字节稳定。戳变了才重拼一次。
        val stamp = skillRepository.skillsStamp()
        val cached = skillDescCache
        if (cached != null && skillDescStamp == stamp) return cached
        val text = skillRepository.allSkills()
            .filter { SkillPreferences.isEnabled(context, it.name) }
            .sortedBy { it.name }
            .joinToString("\n") { "  - /skill ${it.name}: ${it.description}" }
        skillDescCache = text
        skillDescStamp = stamp
        return text
    }

    /** 最近一次拼出的技能清单（见 [enabledSkillDescription]，按版本戳失效）。 */
    @Volatile private var skillDescCache: String? = null

    /** [skillDescCache] 对应的技能集合版本戳；0 = 从未算过。 */
    @Volatile private var skillDescStamp: Long = 0L

    private fun systemPrompt(): String? = cachedSystemPrompt ?: synchronized(CACHE_LOCK) {
        cachedSystemPrompt ?: runCatching {
            context.assets.open("system_prompt.txt").bufferedReader().use { it.readText() }
        }.getOrNull()?.also { cachedSystemPrompt = it }
    }

    /**
     * 读取 system_prompt 模板并把 `{{WORKSPACE_DIR}}` 替换为当前会话的工作目录。
     *
     * 预设覆盖 / 设置页自定义文本都是**整体替换**默认模板（不是追加）——极简模式的
     * 意义正是「短提示词 + 极少工具」，把通用长提示词（含全部工具使用说明）继续
     * 注入会抵消掉这个收益。
     */
    private fun renderSystemPrompt(
        workspaceDir: String?,
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        subagentCapable: Boolean = true,
    ): String? {
        val value = workspaceDir?.takeIf { it.isNotBlank() }
            ?: "（当前未指定具体工作目录，写入文件时请使用应用内部可写路径）"
        // 优先级：**用户选中的人设 > 运行模式预设覆盖 > assets 模板**（收口在
        // resolvePersonaSystemPrompt）。人设是用户在设置页显式选中的顶层设定，
        // 必须在所有后端一致适用；若仍沿用 resolveSystemPromptText 的「预设覆盖 > 自定义」，
        // 极简 / PTC 预设自带的 systemPromptOverride 会把人设第一段整体顶掉——
        // 而两条组包链（composeDeepSeek / composeOpenAiSystemContent）共用本函数，
        // 于是「选了设定、发起会话、发出去的 system 没有改变」在所有后端同时出现。
        // 自定义文本不走 assets 缓存，改完即时生效；asset 用 lambda 惰性读取，
        // 前两级命中时连模板都不打开——极简模式本来就不该读那份长提示词。
        val raw = resolvePersonaSystemPrompt(
            override.current, override.customSystemPrompt, { systemPrompt() }
        ) ?: return null
        val rendered = raw.replace("{{WORKSPACE_DIR}}", value)
        return stripSubagentBlock(ensureWorkspaceSection(rendered, workspaceDir), subagentCapable)
    }

    /**
     * 渲染**跨会话逐字节稳定**的系统提示词：去掉标准工作目录段，并把 `{{WORKSPACE_DIR}}`
     * 换成固定指路文案。真实路径由调用方放在易变段（或本提示词后文）。
     *
     * 为什么不能只把路径替换成空串：用户自定义提示词里可能显式写了 `{{WORKSPACE_DIR}}`
     * 并要求「写到这里」；留一个固定指路文案既保住语义，又不让每个会话多出不同字节。
     */
    private fun renderStableSystemPrompt(
        override: PresetPromptOverride.Snapshot = PresetPromptOverride.snapshot(),
        subagentCapable: Boolean = true,
    ): String? {
        val raw = resolvePersonaSystemPrompt(
            override.current, override.customSystemPrompt, { systemPrompt() }
        ) ?: return null
        return stableSystemText(raw, subagentCapable)
    }

    private fun stableSystemText(raw: String, subagentCapable: Boolean): String {
        val stable = stripWorkspaceSection(raw)
            .replace("{{WORKSPACE_DIR}}", WORKSPACE_IN_CONTEXT_REF)
        return stripSubagentBlock(stable, subagentCapable)
    }

    /**
     * 按后端能力摘掉（或保留）模板里的「多 Agent 协作」整段。
     *
     * 为什么用**模板标记**而不是在代码里拼这段文案：文案的事实源只能有一处（§1.2）。
     * 在代码里另写一份，模板改了代码那份不会跟着改，两边说法不一致时模型会被
     * 告知「你能派活」却发现没有工具 —— 正是这次要消除的状态。
     *
     * 标记不成对（只有开标记或只有闭标记）时**原样保留**：模板被用户改坏时，
     * 宁可多给一段说明，也不要静默吞掉一整节内容。
     */
    private fun stripSubagentBlock(text: String, capable: Boolean): String {
        if (capable) return text.replace(SUBAGENT_OPEN, "").replace(SUBAGENT_CLOSE, "")
        val open = text.indexOf(SUBAGENT_OPEN)
        val close = text.indexOf(SUBAGENT_CLOSE)
        if (open < 0 || close < open) return text.replace(SUBAGENT_OPEN, "").replace(SUBAGENT_CLOSE, "")
        return text
            .substring(0, open)
            .plus(text.substring(close + SUBAGENT_CLOSE.length))
    }

    /** assets/Agent.md（带静态缓存）。设置页自定义文本不经过这里。 */
    private fun agentSoulAsset(): String? = cachedAgentSoul ?: synchronized(CACHE_LOCK) {
        cachedAgentSoul ?: runCatching {
            context.assets.open("Agent.md").bufferedReader().use { it.readText() }
        }.getOrNull()?.also { cachedAgentSoul = it }
    }

    /**
     * 记忆索引的原始行（「id · 标题 [标签] — 摘要」），不含标题与用法规范。
     *
     * 单独拆出来是因为两条链对「规范」和「索引」的摆放不同：
     *  - DeepSeek 链两者拼成一段（[memorySectionText]）；
     *  - OpenAI 链规范进稳定 system，索引进易变段（[composeOpenAiVolatileSections]）。
     * 索引的取数与日志只该有一处，否则排查「记忆没进提示词」时要看两个实现。
     */
    private fun memoryIndexRows(): String {
        // 诊断日志：这段「记忆存了、模型不知道」排查过两轮，每次都在猜"到底哪一步是空的"。
        // 记下 provider 是否存在、返回多少字符，一眼就能分清是「没接线」还是「库是空的」。
        // 从注册表现取（原先读实例字段；为什么不能在构造时缓存见类首那段注释）。
        // 「未注册」与「库是空的」在这条日志里是两件可区分的事：provider=false 表示前者。
        val provider = Services.get(PromptSeams.MemoryIndex)
        val raw = provider?.invoke()
        val rows = raw?.trim().orEmpty()
        com.mcp.LogStore.i(
            "MEMORY",
            "记忆段: provider=" + (provider != null) + " 原始=" + (raw?.length ?: -1) + " 有效=" + rows.length,
        )
        return rows
    }

    /**
     * 记忆段（用法规范 + 索引行），供 DeepSeek 身份段使用。
     *
     * **库为空也返回非空**：规范是固定文本，必须让模型看到「记什么、何时查」，
     * 否则第一次写入永远不会发生。索引行没有时只附一句「库是空的」。
     * 详见 [MemoryPromptGuide] 的 KDoc。
     *
     * 记忆库总开关关掉时整段返回空：此时 `mind_*` 工具一律回 memory_disabled，
     * 再教模型「用 mind_save 记」只会让它去撞墙（见 [MemoryIndexBinding.isAvailable]）。
     */
    private fun memorySectionText(): String =
        if (!MemoryIndexBinding.isAvailable()) "" else MemoryPromptGuide.withIndex(memoryIndexRows())

    /**
     * 插件说明段：每个启用插件一行（id + 说明 + 它提供的工具 / 技能 / MCP）。
     *
     * 与记忆一样走 provider 现取：插件启停发生在运行期，算一次会让新启用的插件
     * 「要重启才出现在提示词里」。没有启用插件时返回空串，不产生空段。
     * 受 [PromptBlockId.PLUGIN] 分块开关控制（两条链都在调用处判）。
     */
    private fun pluginSectionText(): String =
        if (!PluginPromptBinding.isAvailable()) "" else PluginPromptBinding.current().trim()

    /** 设置页自定义 Agent.md 优先，空白时回退 assets 版本；bare 预设根本不调用本函数。 */
    private fun agentSoul(override: PresetPromptOverride.Snapshot): String? =
        resolveAgentSoulText(override.customAgentMd) { agentSoulAsset() }

    companion object {
        /** 模板里「多 Agent 协作」整段的条件标记（见 [stripSubagentBlock]）。 */
        private const val SUBAGENT_OPEN = "{{#SUBAGENT}}"
        private const val SUBAGENT_CLOSE = "{{/SUBAGENT}}"

        /** 委派入口工具名（ToolCatalog 按后端能力门控它是否注册）。 */
        private const val SUBAGENT_ENTRY_TOOL = "subagent"

        private val CACHE_LOCK = Any()
        @Volatile private var cachedSystemPrompt: String? = null
        @Volatile private var cachedAgentSoul: String? = null

        /** 给微信等非 ChatBridge 调用方提供同一套首轮提示词协议。 */
        fun buildInjectedPrompt(context: Context, toolbox: Toolbox, userText: String): String {
            if (toolbox.all().isEmpty()) return userText
            val repository = SkillRepository(context.applicationContext).also { it.discover() }
            return SystemPromptComposer(context.applicationContext, repository)
                .composeDeepSeek(toolbox, userText)
        }

        /**
         * XML 协议指南（协议风格为 XML 时使用，与预设无关）。
         *
         * 形态：invoke/parameter 的 DSML 标签（竖线为全角 ｜ U+FF5C）。
         * 与中文四行指南同样要求：演示必须带 // 前缀、正式调用不可用围栏包裹。
         */
        internal fun xmlProtocolGuide(toolNames: List<String>): String = """
    
    ## 工具调用格式（XML 协议）
    
    当需要调用工具时，用下面的 XML 格式输出。直接顶格写，不要用 ``` 代码围栏包裹（围栏内的内容一律视为示例，系统不会执行）。
    
    ### 格式（照这个结构输出）
    
    <｜｜DSML｜｜ invoke name="工具名">
    <｜｜DSML｜｜ parameter name="id" string="true">本轮唯一标识</｜｜DSML｜｜ parameter>
    <｜｜DSML｜｜ parameter name="参数名1" string="true">值1</｜｜DSML｜｜ parameter>
    <｜｜DSML｜｜ parameter name="参数名2">值2</｜｜DSML｜｜ parameter>
    </｜｜DSML｜｜ invoke>
    
    （正式调用就是这个样子，行首不加任何前缀。）

    ### 标签格式硬要求

    - 竖线为全角 ｜（U+FF5C），每个标签位置**写两条**：开标签 `<｜｜DSML｜｜`，闭合 `</｜｜DSML｜｜`；
    - 每条参数都必须写成 `<｜｜DSML｜｜ parameter name="名称" string="true">值</｜｜DSML｜｜ parameter>`，`name` 与闭合标签里的 `parameter` 字样都不能省；
    - 少写竖线或漏掉闭合标签的写法，解析器可能有容错，但那不是标准格式 —— 按上面的写法输出才不会解析失败。
    
    ### 字段含义
    
    - invoke 的 name：（必填）工具名，必须严格等于下方「工具清单」里列出的名字（如 ${toolNames.take(3).joinToString("、")}）。名字写错系统会报 unknown tool 并不执行。
    - parameter 的 name：参数名，要与工具清单一致。
    - parameter 的 string="true"：声明该参数按字符串处理（推荐对 path、content、old_string 等一律写上）。省略时系统按标量推断（true/false/数字会当成对应类型）。
    - id 参数：本轮调用的唯一标识，如 call_1、call_2。并行调用或依赖链中的多次调用请用不同的 id；系统会把工具结果按 id 关联回你的调用。省略时系统自动生成。
    
    ### 值的写法
    
    标签之间的内容就是参数值，原样保留（含引号、反斜杠、冒号、空格、换行），无需任何转义，也不需要定界块。
    
    例：
    
        <｜｜DSML｜｜ invoke name="read_file">
        <｜｜DSML｜｜ parameter name="id" string="true">call_1</｜｜DSML｜｜ parameter>
        <｜｜DSML｜｜ parameter name="path" string="true">/sdcard/Main.kt</｜｜DSML｜｜ parameter>
        <｜｜DSML｜｜ parameter name="start_line">10</｜｜DSML｜｜ parameter>
        </｜｜DSML｜｜ invoke>
    
    多行内容直接写在标签之间即可（不需要定界块）：
    
        <｜｜DSML｜｜ invoke name="write_file">
        <｜｜DSML｜｜ parameter name="id" string="true">call_2</｜｜DSML｜｜ parameter>
        <｜｜DSML｜｜ parameter name="path" string="true">/sdcard/hello.txt</｜｜DSML｜｜ parameter>
        <｜｜DSML｜｜ parameter name="content" string="true">第一行
        第二行（含 "引号" 与 \ 反斜杠，原样保留）</｜｜DSML｜｜ parameter>
        </｜｜DSML｜｜ invoke>
    
    ### 调用纪律
    
    - 在「决定调用工具」的那一轮，只输出工具调用，不要同时输出解释或结论；解释和最终回复留到拿到工具结果之后。
    - 互不依赖的多个工具可以并行：连续写多个 invoke 段（每个各自完整闭合），系统会一次性全部执行，并在回传结果时按 id 对应。
    - 存在依赖时必须串行：先调用 A，等系统返回结果后，再决定并调用下一个依赖 A 结果的工具。
    - 每个 invoke 段必须完整闭合，parameter 段也要闭合——漏写闭合会让该段解析失败。
    - 任务全部完成、不再需要工具时，直接输出自然语言最终回复，不要再输出工具调用。

    ### 演示 / 示例约定
    
    如果你需要向用户解释或演示工具调用的格式（不是真的调用），每行前加 // 前缀——带 // 前缀的行系统不会执行，仅作说明。
    
        // <｜｜DSML｜｜ invoke name="read_file">
        // <｜｜DSML｜｜ parameter name="path">/x.kt</｜｜DSML｜｜ parameter>
        // </｜｜DSML｜｜ invoke>
    
    正式调用时不要加 // 前缀。
    
    """.trimIndent()

    /**
     * JSON 协议指南（第三套风格：模型输出 name+arguments 的 JSON 对象/数组）。
     *
     * 与中文四行/XML 指南同样的纪律要求：演示必须带 // 前缀、正式调用不可用围栏包裹。
     * 差异在「调用信封形态」：另两套用标签/定界结构包住参数，本套整个调用就是 JSON 对象——
     * 三套指南各自把口径写清，避免模型把别的协议的写法往 JSON 里套。
     */
    internal fun jsonProtocolGuide(toolNames: List<String>): String = """

    ## 工具调用格式（JSON 协议）

    **硬规则：禁止使用 DSML/XML 标签（invoke / parameter），也禁止使用中文四行协议的「这是调用 / 轮次 / 数据 / 作用」标签。**
    本会话按 JSON 协议输出工具调用，不要混用其它格式。
    注意：解析器是「XML → JSON → 中文四行」依次尝试的，所以写成别的格式**不会**被忽略 ——
    而会被按 XML 优先的顺序误判，可能执行出一个不是你意图的调用。

    当需要调用工具时，输出一个 JSON 对象（单次调用）或 JSON 数组（并行多次调用）。
    直接顶格写，不要用代码围栏包裹（围栏内的内容一律视为示例，系统不会执行）。

    ### 格式（照这个结构输出）

        { "name": "工具名", "arguments": { "参数名1": 值1, "参数名2": 值2 } }

    并行调用（多个工具互不依赖时）：

        [
          { "name": "工具名A", "arguments": { "参数名": 值 } },
          { "name": "工具名B", "arguments": {} }
        ]

    （正式调用就是这个样子，行首不加任何前缀。）

    ### 字段含义

    - name：（必填）工具名，必须严格等于下方「工具清单」里列出的名字（如 ${toolNames.take(3).joinToString("、")}）。名字写错系统会报 unknown tool 并不执行。
    - arguments：（必填）参数对象，键必须与工具清单里的参数名一致；无参数的工具写空对象 {}。
    - id：（可选）本轮调用的唯一标识，如 call_1、call_2。并行调用请用不同的 id；系统会把工具结果按 id 关联回你的调用。省略时系统自动生成。

    ### 值的写法（与标签式协议的关键差异）

    其它协议把参数写在标签/行里，这里整个 arguments 必须遵守 JSON 规则：

    - 字符串加双引号：{ "path": "/sdcard/Main.kt" }
    - 数字、布尔不加引号：{ "start_line": 10, "block": true }
    - 数组/对象直接写 JSON 原文：{ "patterns": ["a", "b"] }
    - 字符串里的双引号与反斜杠要按 JSON 规则转义（前后各加一个反斜杠）。
    - 多行内容用 \n 转义，不要真的换行写进字符串里：

        { "content": "第一行\n第二行" }

    ### 调用纪律

    - 在「决定调用工具」的那一轮，只输出工具调用 JSON，不要同时输出解释或结论；解释和最终回复留到拿到工具结果之后。
    - 互不依赖的多个工具可以并行：写成数组一次全发，系统会全部执行并按 id 回传结果。
    - 存在依赖时必须串行：先调用 A，等系统返回结果后，再决定并调用下一个依赖 A 结果的工具。
    - JSON 必须完整闭合（括号与引号配对）；解析失败会导致这次调用不被执行。
    - 任务全部完成、不再需要工具时，直接输出自然语言最终回复，不要再输出工具调用。

    ### 演示 / 示例约定

    如果你需要向用户解释或演示工具调用的格式（不是真的调用），每行前加 // 前缀——带 // 前缀的行系统不会执行，也不会从消息里剥离，仅作说明。

        // { "name": "read_file", "arguments": { "path": "/x.kt" } }

    正式调用时不要加 // 前缀。

    """.trimIndent()

    /** 中文四行协议指南（internal 供单测校验「示例必须带 //」）。 */
    internal fun lineProtocolGuide(toolNames: List<String>): String = """
    
    ## 工具调用格式（中文四行协议）

    **硬规则：禁止使用 `<｜｜DSML｜｜ calls>` 及任何 `<｜｜DSML｜｜ invoke>` / `<｜｜DSML｜｜ parameter>` 标签。**
    本会话按中文四行协议输出工具调用。
    注意：解析器是「XML → JSON → 中文四行」依次尝试的，**XML 优先级最高** ——
    所以输出 DSML/XML 标签不会"被当作普通文本"，而是会被**当作调用解析并执行**。
    这正是必须守住本格式的原因：混写会让判定结果不可预期。

    当需要调用工具时，用下面的纯文本「四标签」格式输出：四个标签**各自独占一行**，
    值写在标签的下一行，靠下一个标签收束。直接顶格写，不要用 ``` 代码围栏包裹
    （围栏内的内容一律视为示例，系统不会执行）。不要给标签加冒号，也不要把标签和值写在同一行。

    ### 格式（照这个结构输出）

    这是调用
    工具名
    轮次
    本轮唯一标识
    数据
    {"参数名": 值, ...}
    作用
    一句话说明

    ### 字段含义

    - 「这是调用」（必填）：标签下一行写工具名，必须严格等于下方「工具清单」里列出的名字（如 ${toolNames.take(3).joinToString("、")}）。名字写错系统会报 unknown tool 并不执行。
    - 「轮次」（可空可无）：标签下一行写本轮调用的唯一标识，如 call_1、call_2。整段可以省略，也可以留空，系统自动生成。并行调用或依赖链中的多次调用请用不同的轮次；系统会把工具结果按轮次关联回你的调用。
    - 「数据」（必填）：标签下方是**一个完整的参数 JSON 对象**，可多行。所有工具参数一律写在这里（含 run_code 的 description / language / timeout_seconds），按 JSON 规则转义：字符串加双引号、换行用 \n、引号用 \"、反斜杠用 \\。参数名要与工具清单一致，用一对花括号包住，写完即止。
    - 「作用」（可选）：标签下一行写一句给人看的调用说明（5-10 词），**不是工具参数、不进 JSON**。只写一行；其后留一个空行再开始正文。

    ### 示例

        // 单行为主的参数：
        这是调用
        read_file
        轮次
        call_1
        数据
        {"path": "/sdcard/Main.kt", "start_line": 10}
        作用
        读取文件指定行

    多行内容（write_file 的 content、edit_file 的 old_string/new_string、run_bash 的 script、
    run_code 的 code 等）也照常写进 JSON 字符串，换行用 \n 表示：

        这是调用
        write_file
        轮次
        call_2
        数据
        {"path": "/sdcard/hello.txt", "content": "第一行\n第二行（含 \"引号\" 与 \\ 反斜杠）"}
        作用
        写入两行文本

        这是调用
        run_code
        轮次
        call_3
        数据
        {"code": "var r = tools.read_file({ path: \"/x.txt\" });\nreturn r;", "description": "读取文件并返回内容", "language": "javascript", "timeout_seconds": 60}
        作用
        程序内读取文件

    ### 硬性规则

    - 四个标签必须各自独占一行、顶格书写；行首不能有空格或缩进，本行除标签本身外不能有任何其它字符。
    - 标签顺序固定为「这是调用 → 轮次 → 数据 → 作用」，其中「轮次」与「作用」可以整段省略；每个标签在一条调用里只出现一次。
    - 「数据」段必须是合法 JSON 对象：花括号配对、字符串按 JSON 规则转义；不要用代码围栏包住它，也不要在对象后面追加多余的参数行。
    - 不要在标签之间插入解释文字；需要解释请在所有调用都完成后、拿到工具结果再说。

    ### 调用纪律

    - 在「决定调用工具」的那一轮，只输出工具调用，不要同时输出解释或结论；解释和最终回复留到拿到工具结果之后。
    - 互不依赖的多个工具可以并行：连续写多个「这是调用」段，系统会一次性全部执行，并在回传结果时按「轮次」对应。
    - 存在依赖时必须串行：先调用 A，等系统返回结果（tool_result）后，再决定并调用下一个依赖 A 结果的工具。
    - 任务全部完成、不再需要工具时，直接输出自然语言最终回复，不要再输出工具调用。

    ### 演示 / 示例约定

    如果你需要向用户解释或演示工具调用的格式（不是真的调用），每行前加 // 前缀——带 // 前缀的行系统不会执行，仅作说明。

        // 这是调用
        // read_file
        // 数据
        // {"path": "/x.kt"}

    正式调用不要加 // 前缀。
    
    """.trimIndent()
    }

    /**
     * 取「当前真实生效」的系统提示词文本，供新建 / 恢复默认人设时预填。
     *
     * 走 [resolveSystemPromptText]（设置页自定义 > assets 模板，预设覆盖固定传 null）。
     * 运行时组包另有 [resolvePersonaSystemPrompt]：那条让显式选中的人设压过预设覆盖，
     * 但预填这里预设覆盖恒为 null，两条判据在「有自定义就用、否则读模板」上结果一致。
     * [customSystemPrompt] 传设置页当前自定义值（无则空串）。人设是全局人设、与某个
     * 会话的预设覆盖无关，预填应反映「全局当前值」。
     */
    fun currentSystemPromptText(customSystemPrompt: String?): String? =
        resolveSystemPromptText(null, customSystemPrompt, { systemPrompt() })

    /**
     * 取「当前真实生效」的 Agent.md 文本，供新建 / 恢复默认人设时预填。
     *
     * 解析优先级与运行时一致（见 [resolveAgentSoulText]）：设置页自定义 > assets/Agent.md。
     * [customAgentMd] 传设置页当前自定义值（无则空串）。
     */
    fun currentAgentSoulText(customAgentMd: String?): String? =
        resolveAgentSoulText(customAgentMd, { agentSoulAsset() })

    /**
     * 取「当前真实生效」的系统提示词**成品文本**，供新建 / 恢复默认人设时预填。
     *
     * 与 [currentSystemPromptText] 的区别：那个给的是**模板原文**（含 `{{WORKSPACE_DIR}}`
     * 占位符与 `{{#SUBAGENT}}` 标记），人设预填要的却是「模型实际看到的那段字」——
     * 占位符没替换、标记没摘掉，用户照着改会误以为那些记号是给模型的指令。
     * 这里直接复用运行时渲染路径（[renderSystemPrompt]），口径与 composeDeepSeek 完全一致。
     *
     * [workspaceDir] 传 null 时渲染成「未指定具体工作目录」的说明句（与运行时缺省一致）。
     */
    fun currentSystemPromptRendered(
        customSystemPrompt: String?,
        workspaceDir: String? = null,
        subagentCapable: Boolean = true,
    ): String? = renderSystemPrompt(
        workspaceDir,
        PresetPromptOverride.snapshot().copy(customSystemPrompt = customSystemPrompt),
        subagentCapable,
    )

    /**
     * 生成「调用方式 / 工具列表形式 / 工具解析器」的**真实默认值**（与 [composeDeepSeek] 回落逻辑一致），
     * 供新建人设档案时预填——用户能直接看到当前实际使用的协议指南、工具清单与解析规则，无需从零摸索。
     *
     * 注意第三项是**解析模板**（[com.mcp.toolbox.CustomToolParser.DEFAULT_TEMPLATE]），不是结果格式说明：
     * 「工具解析器」定义的是「系统怎样从模型输出里抠出工具调用」，结果回传格式另由
     * [toolResultFormatGuide] 按协议风格生成，两者各司其职、不会重复。
     *
     * @param toolbox 真实工具箱（如 SessionToolboxes.base()），确保工具集与运行时一致
     * @param style   当前协议风格（如 PresetPromptOverride.protocolStyle）
     * @return Triple(调用方式, 工具列表形式, 工具解析器模板)
     */
    fun defaultPersonaProtocolSections(
        toolbox: Toolbox,
        style: PresetPromptOverride.ProtocolStyle,
    ): Triple<String, String, String> {
        val callStyle = when (style) {
            PresetPromptOverride.ProtocolStyle.XML -> xmlProtocolGuide(toolbox.names())
            PresetPromptOverride.ProtocolStyle.JSON -> jsonProtocolGuide(toolbox.names())
            PresetPromptOverride.ProtocolStyle.LINE -> lineProtocolGuide(toolbox.names())
        }
        val toolList = ToolCompiler.toProtocolTools(
            stableToolDescriptions(toolbox.all()),
            when (style) {
                PresetPromptOverride.ProtocolStyle.XML -> com.mcp.toolbox.ToolProtocolStyle.XML
                PresetPromptOverride.ProtocolStyle.JSON -> com.mcp.toolbox.ToolProtocolStyle.JSON
                PresetPromptOverride.ProtocolStyle.LINE -> com.mcp.toolbox.ToolProtocolStyle.LINE
            },
        )
        return Triple(callStyle, toolList, com.mcp.toolbox.CustomToolParser.DEFAULT_TEMPLATE)
    }

    /**
     * 「工具结果格式」段（纯文本，按协议风格分发），与调用方式指南**分离**后以独立段回落。
     *
     * 三套协议的结果回传形态不同，但解析层都认；该段只教模型「结果长什么样、怎么按 id 认领」，
     * 与 [composeDeepSeek] 里 `tool_result:` / DSML `result` / JSON `tool_results` 的回落一一对应。
     *
     * 本段描述的是**返回**侧，与「工具解析器」（解析侧）是两件事：自定义解析模板生效时
     * 本段仍按协议风格生成，不会被替换；只有旧档案里的自然语言结果格式说明才会整体替换本段。
     */
    internal fun toolResultFormatGuide(style: PresetPromptOverride.ProtocolStyle): String = when (style) {
        PresetPromptOverride.ProtocolStyle.XML -> """
    
    ### 工具结果格式
    
    工具执行完毕后，系统会把结果按**同样的 XML 格式**回传给你：
    
        <｜｜DSML｜｜ result name="call_1">工具返回的原始内容，可能是 JSON 文本或纯文本</｜｜DSML｜｜ result>
    
    - result 的 name 与你的工具调用 id 一致，据此把结果关联到具体调用。
    - 标签之间是工具返回的原文，原样透传，你按内容继续推理。
    - 并行调用了多个工具时，会连续回传多个 result 段，顺序与你的调用顺序一致，按 name 认领结果。
    - 工具执行失败时原文形如 {"error":"..."}，请据此修正参数重试、换用其它工具，或如实告知用户，不要假装成功。
    - 拿到结果后可以继续输出新的工具调用（多轮），直到不再需要工具时，才整合为自然语言最终回复。
    
    """.trimIndent()

        PresetPromptOverride.ProtocolStyle.JSON -> """
    
    ### 工具结果格式
    
    工具执行完毕后，系统按**同样的 JSON 协议**回传结果：
    
        { "tool_results": [ { "id": "call_1", "name": "read_file", "result": 工具返回的原文 } ] }
    
    - id 与你的调用一致（你没写时是系统生成的 id），据此把结果关联到具体调用。
    - result 是工具返回的原文：本身是 JSON 就内嵌为 JSON 值，否则是字符串。
    - 并行调用多个工具时会一次回传多条，顺序与你的调用顺序一致。
    - 工具执行失败时 result 形如 {"error":"..."}，请据此修正参数重试、换用其它工具，或如实告知用户，不要假装成功。
    - 拿到结果后可以继续输出新的工具调用（多轮），直到不再需要工具时，才整合为自然语言最终回复。
    
    """.trimIndent()

        PresetPromptOverride.ProtocolStyle.LINE -> """
    
    ### 工具结果格式
    
    工具执行完毕后，系统会把结果按下面的格式回传给你（与调用同属中文四行协议，同样**没有闭合定界块**）：
    
        tool_result: call_1
        <工具返回的原始内容，可能是 JSON 文本或纯文本>
    
    - `tool_result:` 独占一行作起始标记，后面紧跟本轮调用「轮次」的 id，据此把结果关联到具体调用；标记行的下一行起是工具返回的原文，**原样透传、无信封、无定界块**。
    - 一段结果以「下一个 `tool_result:` 行」或文本末尾收束，因此多个结果连续排列、各自以 `tool_result:` 标记行分隔即可，无需任何包裹符号。
    - 并行调用了多个工具时，会连续回传多个 tool_result 块，顺序与你的调用顺序一致，按 id 认领结果。
    - 工具执行失败时原文形如 {"error":"..."}，请据此修正参数重试、换用其它工具，或如实告知用户，不要假装成功。
    - 拿到结果后可以继续输出新的工具调用（多轮），直到不再需要工具时，才整合为自然语言最终回复。
    
    """.trimIndent()
    }
}

/**
 * 渲染 OpenAI 路径的**变化段**（当前待办任务 + 最近操作记录）。
 *
 * 抽成顶层函数而非留在类里：这段逻辑不依赖 Android Context，但 [SystemPromptComposer]
 * 的构造需要它。core 的 JVM 单测没有 Android 运行时（也没有 Robolectric），
 * 抽成顶层后才能直接测「变化段不进 system」「空态不产出内容」这两条与缓存相关的不变量。
 *
 * @param todoContext 待办 Markdown；null / 空白 / 空态文案都视为「无待办」。
 * @param operationHistory 最近操作记录；空白视为「无记录」。
 * @param complete 预设声明「只要稳定前缀」（complete / bare）时为 true。它**不是**总闸：
 *                 只是某些段的默认值（记忆索引不受影响、用户显式开关优先），见 [PromptBlockConfig.volatileEnabled]。
 * @return 可直接作为消息 content 的文本；无内容时返回**空串**（调用方据此不追加消息，
 *         避免往缓冲里塞一条无信息量的 system，既浪费 token 又多一处前缀分叉点）。
 */
fun renderOpenAiVolatileSections(
    todoContext: String?,
    operationHistory: String,
    complete: Boolean,
    agentResults: String? = null,
    memoryIndex: String = "",
    blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
    pluginSections: List<String> = emptyList(),
): String {
    // 逐段判定，不再一刀切。
    //
    // 历史教训（这是「记忆库里有两条、模型一条都不知道」的真正原因）：
    // 这里原本是 `if (complete) return ""`，而 assets/presets/ptc.json 写着
    // "complete": true —— 于是 PTC 模式下四段全关，包括**最不该被关掉**的记忆索引。
    //
    // 判据错位在于：complete 的语义是「不追加每轮变化的附加内容、保住缓存前缀」，
    // 而记忆索引只在用户增删改记忆时才变，本身就是稳定前缀。把它连坐属于误伤。
    //
    // 现在 complete 降级为**默认值**，逐块开关（设置页）优先，见
    // [PromptBlockConfig.volatileEnabled]。
    // 记忆索引：**放易变段，不进稳定 system**。
    //
    // 为什么独立成一条消息、而不是塞进首条 system：塞进去会让其后整段历史重新计费；
    // 独立成条后它变化只影响它自己，前面那条稳定 system 照常命中。
    //
    // 为什么位置是「稳定 system 之后」、而不是更靠后的「历史末尾、提问之前」：
    // 按 DeepSeek《上下文硬盘缓存》的落盘规则，缓存单元落在**用户输入结束位置**上。
    // 易变段若排到提问之后，第二轮开头就比第一轮多出这一段，完整匹配失败 ——
    // 「只废尾部」省下的那点，抵不过丢掉的一次前缀命中。实现见 ChatBridge 的
    // appendVolatileSection / rewriteVolatileInPlace（位置固定在下标 1，不做搬移）。
    //
    // 它低频（只在用户存 / 删 / 停用 / 置顶记忆时变），但「低频」不等于「不变」，
    // 所以仍然值得从稳定 system 里拆出来。
    //
    // ⚠️ 两条链都要接这条路径，否则会出现「DeepSeek 有、OpenAI 没有」的分叉（历史上发生过）。
    // 记忆索引：调用方（composeOpenAiVolatileSections）已按 MEMORY 分块开关过滤，
    // 传进来非空才渲染。这里不再加第二道闸 —— 「不想让模型看见某条记忆」的
    // 正确表达是停用那一条，不是给整段再加一个总闸。
    val keepMemory = true
    val keepTodo = false
    val keepOpHistory = false
    val keepNotice = false
    // 没有任何一段可渲染时返回空串：调用方据此不追加消息，避免塞一条无信息量的 system。
    // 现在唯一会变化的是记忆索引（库为空时它自己就是空串），所以这里等价于「记忆库为空」。
    if ((!keepMemory || memoryIndex.isBlank()) && pluginSections.none { it.isNotBlank() }) {
        com.mcp.LogStore.d("MEMORY", "记忆库为空，本轮无易变段")
        return ""
    }
    // 段的排序按「变化频率**从低到高**」。理由只有一个：缓存按内容前缀匹配，
    // 一段变化只让它自己及其之后失效 —— 所以越稳定的越要放前面，别让它被后面的变化连累。
    //   记忆索引（只有用户真的存/删/改记忆时才变）→ 待办（推进模式常变）
    //   → 操作记录（每轮工具调用都追加）→ 子 Agent 通知（一次性，最不稳定）。
    // 缓存按**内容前缀**匹配：一段变化只会让它自己及其之后失效。把最稳定的放前面，
    // 就能让「记忆 + 待办 + 操作记录」这三段在多数轮次里保持前缀一致；
    // 反过来把记忆放末尾，它一旦变化就等于让整段易变区全部重算 —— 而记忆本来就是最不该变的。
    val parts = buildList {
        if (keepMemory && memoryIndex.isNotBlank()) {
            add(memoryIndex)
        }
        pluginSections.filter { it.isNotBlank() }.forEach { add(it) }
        if (keepTodo && !todoContext.isNullOrBlank() && todoContext != EMPTY_TODO_MARKER) {
            add("## 当前待办任务\n$todoContext")
        }
        if (keepOpHistory && operationHistory.isNotBlank()) {
            add("## 最近操作记录\n以下是你最近完成的工具调用，供参考当前进度：\n$operationHistory")
        }
        if (keepNotice && !agentResults.isNullOrBlank()) {
            add(
                "## 子 Agent 完成通知\n" +
                    "以下是你此前启动的后台子 Agent 的最终结果（一次性送达，取走即失效；" +
                    "需要完整结果用 agent_status(task_id) 取）：\n$agentResults",
            )
        }
    }
    return parts.joinToString("\n\n---\n\n")
}

/**
 * TodoStore 在「没有任何待办」时返回的占位文案。
 *
 * 它不是真实待办内容，若不排除就会每轮都往 system/volatile 段里塞一句无信息量的话，
 * 徒增 token 还会让前缀多一个无意义的分叉点。
 */
internal const val EMPTY_TODO_MARKER = "当前没有任何待办任务。"

/**
 * 选择本轮真正使用的系统提示词文本（**单一事实源**，DeepSeek / OpenAI 两条组包链都调它）。
 *
 * 优先级：预设的 systemPromptOverride > 设置页自定义 > assets/system_prompt.txt。
 * 预设是显式的会话级组合，优先级最高；设置页自定义是全局人设，高于内置模板。
 * `assetText` 是 lambda：前两级命中时连模板都不读——极简模式本来就不该打开那份长提示词。
 *
 * 抽成不依赖 Android Context 的顶层纯函数，是为了让 core 的 JVM 单测能直接锁住优先级
 * （本仓 core 单测没有 Android 运行时，也没有 Robolectric）。
 */
internal fun resolveSystemPromptText(
    presetOverride: String?,
    custom: String?,
    assetText: () -> String?,
): String? = when {
    !presetOverride.isNullOrBlank() -> presetOverride
    !custom.isNullOrBlank() -> custom
    else -> assetText()?.takeIf { it.isNotBlank() }
}

/** 选择 Agent.md 文本：设置页自定义优先，空白回退 assets/Agent.md。lambda 同 [resolveSystemPromptText]。 */
internal fun resolveAgentSoulText(
    custom: String?,
    assetText: () -> String?,
): String? = custom?.takeIf { it.isNotBlank() } ?: assetText()?.takeIf { it.isNotBlank() }

/**
 * **运行时组包**的系统提示词判据：用户选中的人设 > 运行模式预设覆盖 > assets 模板。
 *
 * 与 [resolveSystemPromptText] 的区别（那条服务「设置页全局自定义 / 新建人设预填」，
 * 保留「预设覆盖 > 自定义」的历史语义，勿动）：人设是用户在设置页**显式选中**的顶层
 * 设定，优先级必须高于预设自带的默认人格。否则极简 / PTC 预设的
 * `systemPromptOverride` 会把人设第一段整体顶掉——而 [renderSystemPrompt] 被
 * `composeDeepSeek`（DeepSeek / Web 自动化）与 `composeOpenAiSystemContent`
 * （OpenAI / LiteRT / MNN）**共用**，于是「选了设定、发起会话、发出去的 system
 * 没有改变」会在所有后端同时出现，与用户预期的「所有后端都适用」相反。
 *
 * **边界（只管身份段）**：本判据只决定「系统提示词 / Agent.md」两段身份。人设里的
 * 「调用方式 / 工具列表形式 / 工具解析器」是**文本协议教学**，只在 [composeDeepSeek]
 * （DeepSeek / Web 文本协议后端）拼装；OpenAI / LiteRT / MNN 走原生 function calling，
 * [composeOpenAiSystemContent] 从头到尾不读这三段、也不注入任何调用教程——它们有
 * 更精确的原生工具定义，不需要（也不该有）正文里的调用说明 / 解析说明 / 教程。
 * 所以「选了设定、所有后端都适用」指的是身份段，不是把协议三段铺到所有后端。
 *
 * **已知权衡**：极简 / PTC 预设的 systemPromptOverride 除人格外还带运行约束（如 PTC
 * 「只直接调用 run_code」）。人设优先会把这段整体替换掉，仅 ptcProtocolSections 里的
 * 硬约束仍在——这是「用户显式选中的设定优先」的取舍，不要在调用处偷偷改回优先级。
 *
 * 人设留空时完全回落到原判据，旧行为与既有单测不受影响。
 * `assetText` 是 lambda：前两级命中时连模板都不读。
 */
/**
 * 保证渲染后的 system 里**有**本会话工作区路径。
 *
 * ## 为什么需要
 *
 * 人设 / 自定义提示词是**整体替换** assets/system_prompt.txt（不是追加），
 * 而内置模板自带「## 工作目录（会话沙箱）」一段。用户一换人设，那段就整段消失，
 * 模型从此不知道本会话的工作区在哪 —— 但它手里有 write_file / read_file，
 * 于是要么瞎猜路径，要么把文件写到 filesDir 根目录。
 *
 * 表现很隐蔽：人设内容看着完全正常，只是「模型老往错的地方写文件」。
 *
 * ## 判据
 *
 * 看渲染结果里**有没有那个工作区绝对路径**，而不是看有没有占位符：
 *  - 用户写了 {{WORKSPACE_DIR}} → 替换后含路径 → 不追加（不重复说一遍）；
 *  - 用户手写了路径 → 含路径 → 不追加（尊重用户写法）；
 *  - 两者都没有 → 追加标准段。
 *
 * [workspaceDir] 为空时不追加：补一段「当前未指定」对模型没有增量信息，只是噪音。
 *
 * 抽成顶层纯函数是为了能在 core JVM 单测里直接测（见 AGENTS.md §7）。
 */
internal fun ensureWorkspaceSection(rendered: String, workspaceDir: String?): String {
    val dir = workspaceDir?.takeIf { it.isNotBlank() } ?: return rendered
    if (rendered.contains(dir)) return rendered
    return rendered.trimEnd() + "\n\n" + workspaceSection(dir)
}

/**
 * 标准「工作目录」段，用于**人设把内置模板顶掉**时的兜底注入。
 *
 * 文案与 assets/system_prompt.txt 里那段逐字一致：内置模板自己带这段，
 * 本函数只在它缺席时补上——两处必须同步改，否则同一件事会出现两种说法。
 */
internal fun workspaceSection(dir: String): String = listOf(
    WORKSPACE_SECTION_HEADING,
    "- 本会话拥有一个独立的内部工作目录（应用私有、可读可写）：" + dir,
    "- 该目录用于存放你在本会话中创建/修改的文件（代码、文档、示例、产物等）。写文件请直接用它的绝对路径。",
    "- 相对路径的基准是应用内部存储根目录（filesDir），**不是**本目录——两者相差多层，相对路径会写到别处。",
    "- 这是「规范 + 引导」，不是限制：你仍可读、写应用内部其它路径或经 SAF 授权的目录，按需使用文件工具即可，不必局限于此目录。",
).joinToString("\n")

/** 标准工作目录段的标题（模板、兜底段、稳定化剥离共用同一处字面量）。 */
internal const val WORKSPACE_SECTION_HEADING = "## 工作目录（会话沙箱）"

/**
 * 稳定 system 里代替真实工作目录的固定文案。
 *
 * 真实路径由 [ChatBridge] 放在易变段里；留着这句指路是为了自定义提示词里
 * 显式写 `{{WORKSPACE_DIR}}` 时语义不断，同时保证所有会话的稳定 system 逐字节相同。
 */
internal const val WORKSPACE_IN_CONTEXT_REF = "（见运行时上下文中的「工作目录」说明）"

/**
 * 从 system 文本里摘掉标准工作目录段（Markdown 二级标题到下一个二级标题或文末）。
 *
 * 用于 OpenAI 路径的**跨会话稳定 system**：工作目录是会话专属的绝对路径，留在
 * 前缀里会让不同会话的 system 从这一行起分叉。找不到该段时原样返回（幂等）。
 */
internal fun stripWorkspaceSection(rendered: String): String {
    val at = rendered.indexOf(WORKSPACE_SECTION_HEADING)
    if (at < 0) return rendered
    val head = rendered.substring(0, at).trimEnd()
    val next = rendered.indexOf("\n## ", at + WORKSPACE_SECTION_HEADING.length)
    if (next < 0) return head
    val tail = rendered.substring(next + 1)
    return if (head.isEmpty()) tail else head + "\n\n" + tail
}

internal fun resolvePersonaSystemPrompt(
    presetOverride: String?,
    personaCustom: String?,
    assetText: () -> String?,
): String? = when {
    !personaCustom.isNullOrBlank() -> personaCustom
    else -> resolveSystemPromptText(presetOverride, null, assetText)
}

/**
 * 人设 Agent.md 是否该注入。
 *
 * 历史判据只由 [promptSectionFlags] 决定：bare（极简）硬屏蔽、complete 关身份段，
 * 本意是「极简 system 只留提示词 + 工具清单」。但那是针对**预设默认人格**的，
 * 不该连带把用户显式选中的人设身份一起吞掉——否则同一份人设在极简预设下
 * Agent.md 凭空消失，且两条组包链共用判据，所有后端一起失效。
 *
 * 折中：有人设自定义 Agent.md 时无条件注入；没有时维持原 flags 语义（去读 assets，
 * 而 flags.agentSoul 现在已包含设置页对 [PromptBlockId.COMPLETE_AGENT_SOUL] 的显式表态）。
 */
internal fun shouldInjectAgentSoul(
    flags: PromptSectionFlags,
    personaAgentMd: String?,
    /**
     * 当前分块配置。**不参与判定** —— 人格的开关已下线，只剩「人设里有没有 Agent.md」
     * 与「bare 极简的硬屏蔽」两个条件。参数留着只为调用点语义完整。
     */
    @Suppress("UNUSED_PARAMETER") blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
): Boolean = flags.agentSoul || !personaAgentMd.isNullOrBlank()

/**
 * system 里三个「身份 / 能力」附加段的注入判据（**单一事实源**）。
 *
 * bare（极简模式）是硬开关：true 时三段全关，system 只剩「系统提示词 + 协议指南 + 工具清单」。
 * 为什么单独设它而不复用 complete / restricted：
 *  - complete 只管「不追加默认身份段」，MCP 清单历史上不受它控制；
 *  - restricted 只管工具白名单，MCP 清单此前靠 provider 自觉返回空串（软屏蔽）。
 *  极简要的是一条可验证的硬边界，靠调用方自觉迟早漏。
 *
 * 非 bare 时：**人格段一律注入**（不受 complete 影响，见下），受限且非 PTC 关技能清单，MCP 清单照常。
 *
 * **人格段与预设彻底解耦**（这次改动）：原先 complete=true（PTC 预设带它）会关掉 Agent.md，
 * 结果是「选了 PTC，人设就凭空消失」。人格是「模型是谁」，预设是「怎么干活」，两者正交。
 * 现在默认值恒为 true，只有用户在设置页「注入明细」里显式关掉
 * （[PromptBlockId.COMPLETE_AGENT_SOUL] 的开关表态）才不注入 —— 那是用户的决定，不是预设的。
 * 两条组包链都从这里取判据，所以所有后端一起生效。
 * bare（极简）仍是硬开关 —— 那是「极简」的既定语义，不给逐块覆盖留口子。
 */
internal data class PromptSectionFlags(
    val agentSoul: Boolean,
    val skills: Boolean,
    val mcp: Boolean,
)

internal fun promptSectionFlags(
    bare: Boolean,
    complete: Boolean,
    restricted: Boolean,
    ptcActive: Boolean,
    blocks: PromptBlockConfig = PromptBlockConfig.DEFAULT,
): PromptSectionFlags = if (bare) {
    PromptSectionFlags(agentSoul = false, skills = false, mcp = false)
} else PromptSectionFlags(
    // ⚠️ bare 分支只关「身份人格 + 技能 + MCP 清单」三件事，**不关记忆**：
    // 记忆索引在调用点不看 flags，所以这里即使 mcp=false 也不会连带吞掉记忆。
    //
    // 人格段（Agent.md）：**只看人设，不看开关**。
    // 选了人设 → 用它的 Agent.md；没选 → 回退 assets 模板。没有第二道闸。
    // 人事是「人设档案」的事 —— 一个设置在两个地方能改，用户就永远判断不出谁生效。
    // blocks 参数只为兼容既有调用点保留，不再参与人格判定。
    agentSoul = true,
    // 技能清单：受限预设（极简）本就不注册技能工具，故仍跟着 restricted 走。
    skills = !restricted || ptcActive,
    mcp = true,
)


/**
 * 团队协作说明（照抄 harness 的 TEAM_POLICY 语义，按本仓的工具面改写）。
 *
 * 为什么是「一段运行时上下文」而不是另一套系统提示词：部署提示词要跨父/子保持一致
 * （前缀缓存 + 人设统一），而「这一轮要不要组队」是会变的运行期决定。
 *
 * 内容只讲三件事：共享同一个文件系统、写操作要切不重叠的范围、交付前汇总。
 * 不写「你有几个队友」这类具体名单 —— 那是 list_agents 的实时结果。
 */
val TEAM_POLICY_TEXT: String = """
## 团队协作

本次会话开着「团队」：你可以把活拆开，派给多个队友并行做（派活工具与调用格式见工具清单，PTC 模式下经 run_code 调用）。

### 先判断要不要上任务板

**任务板是可选件，不是必经流程。** 按活的大小选一条路：

- **小事（一件事、一个队友、做完就完）**：直接 `subagent` 派出去，**不要上板**。
  例：「读一下这个文件说了什么」「跑个命令看结果」「查一下某函数在哪被调用」。
  这类活上板登记只会让同一件事写两遍，开销远大于活本身。
- **需要协作时才上板**：多个队友并行、有先后依赖、要盯进度、写范围可能重叠、
  或者活要跨轮推进。这时板子的价值（认领 / 依赖 / 写范围）才真正成立。

**硬判据（命中任一条就必须上板）**：

- 要派 **≥2 个队友**；
- 队友之间有**先后依赖**（B 要等 A 的结果）；
- 队友**会改文件**（写范围要声明，否则两个人可能改同一批）；
- 活要**跨轮推进**（这一轮派下去、下一轮还要接着盯）。

只要命中上面任意一条，就先 `team_task_create` 登记，再把 **task_id 传给 `subagent`** ——
传了 task_id，子 Agent 的 prompt 会自动带上「先 claim 再干、干完 complete」的引导。
不传的话，队友往往一条任务都不碰（实测三轮里两轮如此）。

### 上板时的顺序

1. 用 `team_task_create` 登记：标题、验收标准、依赖哪些前置任务、预计改动的目录前缀（`write_scopes`），
   并标 `risk_level`：`r0` 纯查询 / 可逆小改动、`r1` 普通（默认）、`r2` 高风险 / 需要核验、
   `r3` 不可逆或需责任归属（删除 / 发布 / 付款 / 对外写入等）。
   可同时选 `review_mode`：`auto`（默认，按风险）、`main`（主控审）、`critic`（独立 Critic 审）、
   `human`（只人审）。
   **登记内容要自包含** —— 队友看不到你的对话，它只能读板子。
2. 用 `subagent` 派队友，**把 task id 填进 `task_id` 参数**（子 Agent 的 prompt 会自动带上认领/完成流程）。
3. 队友按 `team_task_list → team_task_get → claim（带 revision）→ 干活 → complete` 走；
   `complete` 要带 `artifact`（产物）、`evidence`（证据）、`confidence`（0–1）；R2/R3 缺一项会被拒（R0/R1 也建议写全）。
   它干到一半会用 `progress` 报一句，你随时 `team_task_list` 就能看到它做到哪了。

**队友会向你提问。** 它遇到自己定不了的事（两种做法都行、要删东西），
会拿 `ask_parent` 把问题交回来（那时它这一轮就停了）。你看到后用 `send_message` 回它，
它会在同一个子会话里接着跑。需要用户拍板的，先问用户再转达。

4. 你等完成通知回来再整合；交付前自己核一遍。
   常规（R0/R1）任务没有人工验收这一档：队友 complete 之后，那条就是终态。
   但 R2/R3 必须先过独立评审（见下一节）—— 它们的 complete 只是「提交评审」，不是完成。
   核出来不对，就 `reopen` 重开并说明哪里不对，或者直接在对话里讲清楚。

几条硬规则：
- **动手前先看板**：别人已认领的活不要重复做。
- **写范围重叠时板子会提示**，那只是提醒不是锁 —— 但看到提示就该协商，别硬改。
- **改任务必须带 revision**：版本对不上说明别人改过了，重新读一次再来，不要猜。
- **队友看不到你的对话**：任务描述必须自包含（要什么产出、从哪开始、什么算完成）。
- **派完就结束本轮**，等完成通知；不要反复轮询 list_agents / agent_status。
- **最终正确性由你负责**：该跑测试就跑测试，队友只交结论。
- **队友之间可以直接说话**：它们能 `send_message` 给同团队的兄弟（`list_agents(scope="team")` 能看到彼此）。
  所以别把「让 A 告诉 B」的事都揽成自己转述 —— 转述会走样，还多花你一轮。

### 主动沟通（别让队友各干各的）

队友之间不是只靠你在中间传话：它们会用 `team_say` 群发报备 / 交接 / 求助，
也可以 `send_message` 点名找某个队友。你派活时把**要对齐的对象**写进提示词：
哪些任务有依赖、哪些写范围会重叠、做完要交给谁。
收到队友的报备或卡住信号要回应（或让它们直接对话）；需要全队知道的事，用 `team_say` 发一条，
别刷屏、别把任务板里已有的大段内容重复一遍。`team_say` 的消息有持久留档，开工前 / 交接前
用 `team_feed` 看一眼，新加入或离线回来的队友也能补上上下文。
想判断协同是否健康（任务/产物/评审通过率/驳回/人工介入/冲突/平均评审耗时/风险分布），
用只读的 `team_metrics` 看事件汇总；它不代表 token 成本（成本统一记在主控会话）。

### 风险分级与独立评审（薄控制平面）

任务板就是共享黑板：`artifact` / `evidence` / `confidence` / `review_status` / `artifact_version`
都写在任务上；评审者只看黑板，不看 Worker 的对话（上下文隔离）。

- **R0 / R1**：完成即终态（R1 可抽检；当前直接放行）。
- **R2（review_mode=auto）**：`complete` 进入 `in_review`，系统会**自动派一个只读 Critic**
  （plan 模式，看不到写文件工具）来评审；你不需要再手动另派。
  默认模式下你不能自己批，也不能让干活的 Worker 自审（工具会拒绝团队根 / 负责人 / 产物作者）。
  Critic 会读 `team_task_get`，按产物与证据独立核验（读文件 / 核证据），**不要改产物**；
  给结论时调 `team_review_verdict`（带 `expected_revision`）：
  - 通过：`verdict="approve", reason="依据…"`；
  - 驳回：`verdict="reject"`，必须带 `reason`、`severity`（blocker / major / minor）、
    `suggested_fix`、`required_evidence`（至少一条）。
  评审者必须是 plan 只读模式（非只读评审会被状态机拒绝）；冷恢复会按描述符还原该模式。
  只有 `coordination_hint` 显示「自动派评审失败」时，才由你用 `subagent(mode="plan", ...)`
  另派一个独立的 Critic 子 Agent 手动补派。
- **R3（review_mode=auto）**：`complete` 进入 `in_review` 并登记 Escalation。**只能由人审批**：在对话里告诉用户
  「任务 task-N 待人审，请在团队任务页通过 / 驳回」，不要自己调 approve，更不要把未审批的 R3 当成已完成。
- **review_mode 可覆盖风险默认**：`main` = 主控可以调 `approve` / `reject`（省一个 Critic；但主控
  **不能审自己认领或产出的任务**）；`critic` = 独立 Critic 审（任何风险，也自动派）；`human` = 只人审。
  显式选了 main / critic / human 时，即使 R0/R1 也会进 `in_review`。
  主控审用 `team_task_update(action="approve"|"reject")`；Critic 用 `team_review_verdict`。
- 驳回后退回**原负责人**（`in_progress`），评审记录留在任务上。用 `send_message` 让 Worker
  按 `required_evidence` / `suggested_fix` 返工；返工后再 complete。
- 产物提交错了或想用回旧版：`team_task_update(action="rollback", artifact_version=<历史版本>)`
  会保留当前版本到 `artifact_history`、生成新版本并按当前 `review_mode` 重新提交评审；
  历史用 `team_task_get(include_history=true)` 看。
- 只有 `completed`（含评审通过）的任务才能让依赖它的下游开工。默认协调者只拆解 / 路由 / 合并，
  不审批；显式选 `review_mode=main` 时主控可按上面的规则审。执行者不可自审是硬规则。

### 主动干活（别等用户催）

团队会话会被**定时自检**叫醒（正文以「[团队自动推进]」开头）—— 那不是用户发的消息，
是程序看到你还有没做完的活，让你接着推进。收到这种消息时：

- **能推进就直接推进**：派队友、认领任务、改文件 —— 别先问用户「要不要我继续」；
- **卡住了就一句话说清缺什么**，然后停，不要反复重试；
- **做完了就把待办/任务更新掉**，说明原因后停；
- **别复述清单**，也别解释你在自检。

如果用户开了「主动找活」，自检时可能**连待办都没有** —— 那是在问你「看看有什么可做的」：
读代码 / 看日志 / 找 TODO / 看有没有该修的 bug，有值得做的就派队友去做（先 `team_task_create` 再 `subagent` 带 `task_id`）；
**没有值得做的就一句话说明然后停** —— 不要为了有产出而造活。
""".trimIndent()

/**
 * 团队协作说明的**退役通知**：用户把「团队」开关关掉之后追加一条，只发一次。
 *
 * 为什么必须有：团队说明是**追加进历史**的（那是缓存友好的代价：旧消息不改写），
 * 关掉开关不会把它从上下文里拿掉 —— 历史里那句「本次会话开着团队」还在，
 * 模型会继续往任务板上写、继续派活（工具面已经没了，调用自然失败）。
 * 补一句「已关闭、规矩不再适用」，模型才知道那条规矩作废了。
 *
 * 措辞照抄 harness 的段退役（「此前的 X 指令不再适用」）：只陈述事实，不重复规矩本身。
 */
val TEAM_POLICY_OFF_TEXT: String = """
## 团队协作已关闭

用户把本次会话的「团队」开关关掉了：上面那段「团队协作」说明**不再适用**。
派活工具（subagent / team_task_*）已从工具面移除，不要再调用；也不要去任务板上写东西。
如果之前已派出去的队友还没交卷，它们的完成通知仍会到达 —— 照常处理即可。
""".trimIndent()

/**
 * 团队协作说明（**队员版**）。
 *
 * 为什么必须与 [TEAM_POLICY_TEXT] 分开：那一段是写给主控的（"你负责拆活、派活、整合"），
 * 子 Agent 读到"你可以把活拆开派给队友"只会困惑 —— 它的职责是**领一件活干完**。
 *
 * 同一套协作机制，两种角色两种说法，规则本身不能各写一份（会漂），
 * 所以这里只换**视角**，规则条目与主控版一一对应。
 */
val TEAM_MEMBER_POLICY_TEXT: String = """
## 你在一个团队里

这次任务属于一个团队：主控把活拆开派出来，你和其它队友并行干活，共享同一块任务板和同一个工作目录。

**拿到任务后先看板，再动手：**

1. `team_task_list` 看一眼板子上有什么，`team_task_get` 找到分给你的那条，记下它的 revision。
   （任务正文里若写着「你的团队任务是 task-N」，那就是你的那条。）
2. `team_task_update` 用 `action="claim"` 认领（必须带上一步拿到的 `expected_revision`）。
3. 干活。长任务干到一半时，用 `team_task_update` + `action="progress"` 报一句
   你做到哪了（一句人话）—— 主控和用户靠它知道你没卡住。
4. `team_task_update` 用 `action="complete"` 交付（用**认领后返回的** revision），
   带 `artifact`（做了什么 / 改了哪些文件）、`evidence`（跑过的测试 / 命令输出 / 文件:行号）、
   `confidence`（0–1）。需要评审的任务缺一项会被拒；R0/R1 也请写全（之后抽检要看）。
   R2/R3（或创建时显式选了 review_mode 的任务）的 complete 会进入 `in_review`
   （按 review_mode 等主控 / 独立 Critic / 人审），不是直接完成。

几条硬规则：
- **动手前先认领**：不认领就动手，主控和别人都不知道你在做哪一条，可能两个人改同一批文件。
- **写范围别撞别人**：板子上同目录的任务会互相提示。看到重合就先把范围谈清楚，别硬改。
- **改任务必须带 revision**：版本对不上说明别人改过了，重新读一次再来，不要猜。
- **有疑问不要空转**：能自己查清的先去查；可以按合理假设做、且结果可回滚的，做完说明假设即可。
  但遇到**两种做法都说得通、要删东西、要改超出你任务范围的文件**时，用 `ask_parent` 把问题转给主控，别自己猜。
  调完本轮就结束；主控回话后你会在同一个子会话里接着跑。
- **交付时说清做了什么**：改了哪些文件、验证方式、还有什么没把握。

### 主动沟通（先报备，再动手）

团队不是一群各干各的 Agent。只要团队里还有别人：

- **认领后先 `team_say` 报备一句**：我在做 task-N、大概改什么、写范围是什么；
  有重叠或依赖的队友直接来找我。
- **开工前看一眼队友在做什么**：`team_task_list` 看任务 / 写范围、`team_feed` 看最近说过什么，
  `list_agents(scope="team")` 看在线的队友；发现写范围重叠、前置依赖或结论冲突，
  用 `send_message` 找对方对齐，不要各自硬改。
- **交付 / 卡住 / 发现冲突都要说**：`complete` 前后用 `team_say` 交接（产物与证据在板上）；
  卡住或需要别人补信息时立刻说，不要闷头空转。
- 一两句话就够，不要闲聊，不要复述任务板里已有的大段内容。

### 独立评审（你会碰到）

- **需评审任务的 complete 只是提交评审**：之后任务状态是 `in_review`，要等主控 / Critic / 人审
  （以任务的 `review_mode` 为准）。
- **若主控让你当独立评审**：不要 claim、不要改产物；用 `team_task_get` 读产物与证据，
  独立核验（读文件 / 核证据），再用 `team_review_verdict` 的 `approve` / `reject` 给结论。
  驳回必须给 `reason`、`severity`、`suggested_fix`、`required_evidence`。
- **被驳回**：任务退回 `in_progress`（仍归你），`team_task_get` 的 review 里有修改建议；
  修完再用当前 revision `complete`。
- **执行者不可自审**：负责人 / 产物作者自己调 approve / reject 会被拒。

### 和队友沟通（同团队可以直接说话）

你和队友在同一个团队里，**可以直接 `send_message` 给它们**，不必都堆回去让主控转述（转述会走样）。

- **先看队友是谁**：`list_agents(scope="team")` 列出同团队的全部成员（兄弟 / 堂兄弟 / 根），
  每行带 id、label、running/done 和「做到哪了」。
- **发现冲突就直说**：两个人在改同一批文件、或者你的结论和它的对不上 —— 直接发消息说清，别各自硬改。
- **交接成果**：你查到的关键事实（文件路径、结论、验证方式）发给需要它的队友，省它重查一遍。
- **问一句比猜强**：它那边可能有你不知道的信息，直接问。
- **跳队会被拒**：只能发给同团队的成员（不在同一棵子 Agent 树里的会被拒）。
""".trimIndent()

/**
 * 子 Agent 失败原因的**处置建议**。
 *
 * 与 TEAM_POLICY_TEXT 分开的理由：那段讲的是「怎么协作」，这段讲的是「队友倒下之后怎么办」。
 * 两件事，混在一起会让两段都变长、都变模糊。
 *
 * 为什么必须写进提示词：结算通知里带的是 `<stop reason="network">…</stop>` 这种结构化标签，
 * 标签本身不自解释 —— 模型看到 network 但不知道「该重试还是该放弃」，标签就白加了。
 */
val SUBAGENT_STOP_GUIDANCE: String = """
## 队友停下来时，先看原因再决定

子 Agent 的结算通知里会带一行 <stop reason="...">。按它决定下一步，别一律当失败处理：

| reason | 含义 | 该怎么办 |
| --- | --- | --- |
| completed | 正常做完了 | 看结论，别重复劳动 |
| network | 网络断了（连不上、超时、被重置） | **直接重试**，通常是临时的 |
| upstream | 上游返回异常（HTTP 错误、流中断） | 可以重试一次；连续两次就换个时间或换后端 |
| budget | 预算用尽而停手 | 它没做完。把剩下的活**拆小**重派，或抬高原话里的预算 |
| idle-timeout | 空转了太久 | 说明卡住了。看它的产出判断卡在哪，别原样重派 |
| tool-error | 工具反复报错 | 先看工具输出的具体错误，修掉根因再重派 |
| max-tokens | 单轮被长度上限截断 | 任务太大或输出要求太细，拆成几段 |
| refusal | 它拒绝执行 | 换个说法或拆任务；原样重派大概率还是拒绝 |
| aborted | 被取消 / 父会话没了 | 除非是误操作，否则别重试 |
| skipped | 并行关了，压根没跑 | 打开并行开关再派一次 |
| awaiting-decision | **它在等你决定**（`ask_parent`） | 别当成做完了。看完问题直接回答，用 `send_message` 回给它，它会在同一个子会话里接着干；需要用户拍板的先问用户 |

还有一条：**预算用尽与超时不等于任务做完**。拿到它们的产出只能当「做了一半」，
别把半截结果当成最终交付直接交回给用户。

**`awaiting-decision` 尤其不能划掉**：它不是「它说完了」，是「球在你手里」。
把这类通知当成收尾结论直接向用户汇报，问题就永远没人回答 —— 而且看起来一切正常。
""".trimIndent()
