package com.mcp.core.prompt

import kotlin.math.ceil

/**
 * DeepSeek 直连提示词的「可编辑分块」模型。
 *
 * 背景：过去发给 DeepSeek 的 system 正文由 [SystemPromptComposer.composeDeepSeek]
 * 一次性拼成，用户既看不见由哪几块组成、也改不了任何一块。这里把每一块显式建模，
 * 让「下发拼接」与「设置页预览 / 编辑 / token 估算」共用同一份事实源。
 *
 * 设计约束：
 *  - 纯 Kotlin，**不依赖 Android**（core 模块被渠道接入复用）；持久化由 app 层负责。
 *  - 默认配置（[PromptBlockConfig.DEFAULT]）全启用、无覆盖，逐字节等价旧行为，
 *    因此所有既有调用点不传 `blocks` 时行为不变。
 *  - 只作用于 **DeepSeek 直连**（composeDeepSeek 链路）。/v1 网关的
 *    `TOOL_CALL_OUTPUT_GUIDE` / OpenAICompatEndpoint / CompatPlan 一律不经过这里。
 */

/** 块在哪种组包形态下生效。设置页据此标注「仅 PTC 生效」等提示。 */
enum class PromptBlockMode {
    /** 普通 / PTC 都会拼。 */
    COMMON,
    /** 仅非 PTC（标准行式/XML/JSON 协议）模式。 */
    STANDARD,
    /** 仅 PTC 呈现折叠模式。 */
    PTC,
    /** 用户输入：始终保留，不允许关闭。 */
    USER,
    /**
     * 易变段（待办 / 操作记录 / 子 Agent 通知 / 记忆索引）。
     *
     * 为什么单独一个形态而不是塞进 COMMON：这四段**不在 system 里**。
     * OpenAI 兼容链路把它们作为独立 system 消息放在历史之后、当前提问之前
     * （见 [SystemPromptComposer.composeOpenAiVolatileSections]），
     * 走的是完全不同的组装时机与位置。设置页据此把它们单独列区，
     * 否则用户会以为「关掉待办」也顺手关掉了 system 里的对应内容。
     */
    VOLATILE,
        /**
         * 受预设 complete / bare 控制的 system 段（当前只有 Agent.md 人格）。
         *
         * 为什么单独一个形态：它**在** system 里（与 [VOLATILE] 相反），但注入与否由预设的
         * 「只保留稳定前缀」决定。此前这个判据硬编码在 promptSectionFlags 里，用户在设置页
         * 既看不到、也管不了 —— 需要的恰恰是「预设默认关，但我自己能单独打开」。
         */
        COMPLETE,
    }

data class PromptBlockId(
    val id: String,
    val order: Int,
    val stable: Boolean,
    val title: String = "",
    val hint: String = "",
    val mode: PromptBlockMode = PromptBlockMode.COMMON,
) {
    /** 旧代码与持久化使用的枚举名；内置段保留大写值，保证 enabled_PLUGIN 等键不变。 */
    val name: String get() = id

    init { require(id.isNotBlank()) { "提示词段 id 不能为空" } }

    companion object {

    val SYSTEM_PROMPT = PromptBlockId("SYSTEM_PROMPT", 0, true,
        "客户端 System 提示词",
        "system_prompt.txt 模板；含 {{WORKSPACE_DIR}} 替换与「多 Agent 协作」段裁剪。预设 systemPromptOverride 会先整体替换模板。",
        PromptBlockMode.COMMON,
    )
    val AGENT_SOUL = PromptBlockId("AGENT_SOUL", 10, true,
        "Agent.md 人格",
        "协作者人格设定。开关在下方「注入明细」里，默认跟随预设：complete / 极简下不注入。",
        PromptBlockMode.COMMON,
    )
    val SKILLS = PromptBlockId("SKILLS", 20, true,
        "已启用技能清单",
        "当前可用 /skill 列表，按启用状态实时生成；受限且非 PTC 时跳过。",
        PromptBlockMode.COMMON,
    )
    val MEMORY = PromptBlockId("MEMORY", 30, true,
        "长期记忆（规范 + 索引）",
        "记忆使用规范（记什么、何时记、何时检索；固定文本，库为空也注入）+ 已保存条目的索引行。" +
            "关掉此项 = 完全禁用记忆注入（OpenAI 链的索引段也一并停发）。" +
            "自定义文本会整体替换「规范 + 索引」，索引行不再自动追加。",
        PromptBlockMode.COMMON,
    )
    val MCP = PromptBlockId("MCP", 40, true,
        "远程 MCP 服务清单",
        "远程工具与端点说明，按连接状态实时生成；无服务时为空。",
        PromptBlockMode.COMMON,
    )
    /**
     * 用户追加上下文（人设档案的 `userContext`）。
     *
     * 为什么单独成块而不是塞进 [SYSTEM_PROMPT]：塞进去会让「关掉系统提示词」把用户
     * 手写的背景一起关掉 —— 那是两件事。单独成块后，用户在设置里能精确控制它，
     * 关掉系统提示词时这段仍按自己的开关走。
     *
     * order 取 45：紧接 [MCP] 之后、[PLUGIN] 之前。读起来是「能力清单 → 用户给的背景 →
     * 插件补充」，且它是 stable=true（低频变化），不会破坏前缀缓存。
     */
    val USER_CONTEXT = PromptBlockId("USER_CONTEXT", 45, true,
        "用户追加上下文",
        "人设档案里写的额外背景（项目约定、术语表、当前任务上下文），原样追加、不替换任何段。" +
            "只在手改人设时变一次，属于稳定内容，不影响前缀缓存。空白时不产生任何字节。",
        PromptBlockMode.COMMON,
    )
    val PLUGIN = PromptBlockId("PLUGIN", 50, true,
        "已启用的插件",
        "每个启用插件一行：说明 + 它注册的工具 / 技能 / MCP。没有启用插件时为空。" +
            "插件工具本身已是普通工具（工具声明里能看到），这一段只补充「它们从哪来、整体是干什么的」，" +
            "便于模型在多个插件并存时判断该用哪一个。",
        PromptBlockMode.COMMON,
    )

    // ── 易变段（不进 system，见 PromptBlockMode.VOLATILE）────────────────────
    //
    // 这四段此前**不受任何逐块开关控制**，只有一个总闸：预设的 complete / bare，
    // 一开就四段全关。真实后果是 PTC 预设（assets/presets/ptc.json 里 "complete": true）
    // 把记忆索引一起关掉了 —— 用户看到「记忆库里有 2 条、模型一条都不知道」。
    //
    // 把记忆与「每轮都变」的那三段混在一个闸里的根本错误是判据错位：
    //   complete 的语义是「只保留稳定前缀、不追加每轮变化的附加内容」，
    //   而记忆索引恰恰是最稳定的那一段（只有用户存/删/改记忆时才变）。
    // 所以现在拆成四块，各自的默认值按「complete 该不该连坐它」定。
    val COMPLETE_AGENT_SOUL = PromptBlockId("COMPLETE_AGENT_SOUL", 60, true,
            "Agent.md 人格（complete 下默认关）",
            "预设开 complete / 极简时，这一段默认不注入（只保留稳定前缀）。" +
                "想在极简 / PTC 模式里也保留人格，在这里单独打开即可 —— 开关是你的表态，会覆盖预设默认值。" +
                "开销：Agent.md 常有上千 token，但它只在改人格时才变，属于稳定内容，打开并不破坏前缀缓存。",
            PromptBlockMode.COMPLETE,
        )
        val MEMORY_INDEX = PromptBlockId("MEMORY_INDEX", 65, false,
        "长期记忆（索引行）",
        "记忆条目的索引行，作为独立消息放在历史之后、当前提问之前（不进 system：" +
            "记忆一改只影响尾部这一小段，前面整段缓存照常命中）。" +
            "**默认开启，且不受 complete / 极简预设影响** —— 记忆是「模型对你的了解」，与预设无关。" +
            "用法规范在 system 的「长期记忆（规范 + 索引）」段里，本开关只管索引行。",
        PromptBlockMode.VOLATILE,
    )
    val VOLATILE_TODO = PromptBlockId("VOLATILE_TODO", 70, false,
        "当前待办（易变段）",
        "本轮待办清单。每推进一次任务就变，complete / 极简预设下默认关闭（那是该预设的本意）。",
        PromptBlockMode.VOLATILE,
    )
    val VOLATILE_OP_HISTORY = PromptBlockId("VOLATILE_OP_HISTORY", 80, false,
        "最近操作记录（易变段）",
        "最近若干次工具调用的摘要。**每轮工具调用都会追加**，是四段里变化最频繁的；" +
            "complete / 极简预设下默认关闭。",
        PromptBlockMode.VOLATILE,
    )
    val VOLATILE_AGENT_NOTICE = PromptBlockId("VOLATILE_AGENT_NOTICE", 90, false,
        "子 Agent 结果通知（易变段）",
        "后台子 Agent 的最终结果，一次性送达。常带大段正文，注入会显著撑大请求；" +
            "complete / 极简预设下默认关闭。",
        PromptBlockMode.VOLATILE,
    )
    val TEAM_POLICY = PromptBlockId("TEAM_POLICY", 100, true,
        "团队协作说明",
        "会话开了「团队」时注入：讲清队友共享同一工作目录、怎么写分工与交付。" +
            "关掉后派活工具仍在，但模型不知道协作规则（容易各自改同一个文件）。",
        PromptBlockMode.COMMON,
    )
    val PROTOCOL_GUIDE = PromptBlockId("PROTOCOL_GUIDE", 110, true,
        "输出协议指南",
        "XML / JSON / 行式三选一，教模型用哪套工具调用格式；仅非 PTC 模式生效。",
        PromptBlockMode.STANDARD,
    )
    val TOOLS = PromptBlockId("TOOLS", 120, true,
        "工具声明",
        "ToolCompiler 生成的工具清单，格式与上方协议指南一致；仅非 PTC 模式生效。",
        PromptBlockMode.STANDARD,
    )
    val RESULT_FORMAT = PromptBlockId("RESULT_FORMAT", 130, true,
        "工具结果回传格式",
        "教模型「工具结果按什么格式回传」。人设里「工具解析器」若启用了解析模板，本段固定用内置格式；" +
            "否则人设里的自然语言「工具结果格式」会整体替换本段。仅非 PTC 模式生效。",
        PromptBlockMode.STANDARD,
    )
    val PTC_RULE = PromptBlockId("PTC_RULE", 140, true,
        "PTC 硬约束",
        "「模型只能直调 run_code」的硬约束；仅 PTC 模式生效。关闭后模型可能直调被折叠的工具。",
        PromptBlockMode.PTC,
    )
    val PTC_GUIDE = PromptBlockId("PTC_GUIDE", 150, true,
        "PTC 协议指南",
        "PTC 专用调用格式（run_code + code 定界块）；仅 PTC 模式生效。",
        PromptBlockMode.PTC,
    )
    val PTC_SDK = PromptBlockId("PTC_SDK", 160, true,
        "程序内工具 SDK",
        "run_code 内可见的工具签名清单；仅 PTC 模式生效。顺序必须紧随 PTC 指南之后。",
        PromptBlockMode.PTC,
    )
    val USER_TEXT = PromptBlockId("USER_TEXT", 170, true,
        "用户输入",
        "本轮请求正文，始终保留、不可关闭。不计入可编辑块。",
        PromptBlockMode.USER,
    )
        /** 内置段快照；顺序即历史拼接顺序。 */
        val BUILT_IN: List<PromptBlockId> = listOf(
            SYSTEM_PROMPT, AGENT_SOUL, SKILLS, MEMORY, MCP, USER_CONTEXT, PLUGIN,
            COMPLETE_AGENT_SOUL, MEMORY_INDEX, VOLATILE_TODO, VOLATILE_OP_HISTORY,
            VOLATILE_AGENT_NOTICE, TEAM_POLICY, PROTOCOL_GUIDE, TOOLS, RESULT_FORMAT,
            PTC_RULE, PTC_GUIDE, PTC_SDK, USER_TEXT,
        )

        /** enum.values() 的源码兼容入口。 */
        @JvmStatic fun values(): Array<PromptBlockId> = BUILT_IN.toTypedArray()

        private val registered = LinkedHashMap<String, PromptBlockId>().also { map ->
            BUILT_IN.forEach { map[it.id] = it }
        }

        /** 注册插件段；重复 id 必须声明完全一致，防止两个插件静默覆盖对方。 */
        @Synchronized
        fun register(block: PromptBlockId): PromptBlockId {
            require(block.id.startsWith("plugin.")) { "插件提示词段必须使用 plugin. 前缀：${block.id}" }
            val previous = registered[block.id]
            require(previous == null || previous == block) { "提示词段 id 已注册：${block.id}" }
            registered[block.id] = block
            return block
        }

        @Synchronized fun registered(): List<PromptBlockId> = registered.values.toList()

        @Synchronized
        fun unregister(id: String) {
            if (id.startsWith("plugin.")) registered.remove(id)
        }
    }
}

/**
 * 用户配置：每块的开关与自定义文本。
 *
 * - [enabled] 缺省视为 `true`（向后兼容：老用户没有这份配置时全部启用）。
 * - [texts] 中存在的键表示「用户已接管该块文本」，值为最终文本；不存在的键用默认生成文本。
 * - 用不可变 Map + `copy` 便于整体快照下发，避免多会话组包时读到半改状态。
 */
data class PromptBlockConfig(
    val enabled: Map<PromptBlockId, Boolean> = emptyMap(),
    val texts: Map<PromptBlockId, String> = emptyMap(),
) {
    fun isEnabled(id: PromptBlockId): Boolean = enabled[id] ?: true

    fun customText(id: PromptBlockId): String? = texts[id]

    fun withEnabled(id: PromptBlockId, value: Boolean): PromptBlockConfig =
        copy(enabled = enabled + (id to value))

    /** 传 null 表示放弃覆盖、恢复默认生成文本。 */
    fun withText(id: PromptBlockId, value: String?): PromptBlockConfig =
        if (value == null) copy(texts = texts - id)
        else copy(texts = texts + (id to value))

    fun isOverridden(id: PromptBlockId): Boolean = texts.containsKey(id)

    fun section(id: PromptBlockId, defaultText: String, applies: Boolean): PromptSection =
        PromptSection(
            id = id,
            defaultText = defaultText,
            enabled = if (id.mode == PromptBlockMode.USER) true else isEnabled(id),
            customText = if (id.mode == PromptBlockMode.USER) null else customText(id),
            applies = applies,
        )

    /**
     * 某一易变段在**本次组包**里是否注入。
     *
     * 两个输入缺一不可：
     *  - [completeOrBare]：预设级的「只要稳定前缀」开关。它此前是一刀切把四段全关，
     *    现在降级成**默认值**，只决定「用户没表态时默认开不开」；
     *  - 逐块开关（设置页）：用户一旦显式设置过，就以用户为准。
     *
     * 默认值按**变化频率**定，这是本次修正的核心：
     *  - 记忆索引几乎不变（只在增删改记忆时变）→ 默认开，不受 complete 影响；
     *  - 待办 / 操作记录 / 子 Agent 通知每轮都可能变 → complete 下默认关。
     *
     * 为什么记忆要特殊对待：complete 的本意是「不追加每轮变化的附加内容、保住缓存前缀」。
     * 记忆违反不了这条（它就是稳定内容），把它连坐关掉只会让模型彻底不知道记忆库存在。
     */
    fun volatileEnabled(id: PromptBlockId, completeOrBare: Boolean): Boolean {
        require(id.mode == PromptBlockMode.VOLATILE) { "volatileEnabled 只接受易变段：" + id }
        return enabledOr(id, resolvedDefault(id, completeOrBare))
    }

    /**
     * 某一块在**本次组包**里是否注入（不限制形态）。
     *
     * 判据与 [volatileEnabled] 同源：先看用户是否显式表态过（设置页写过 enabled_<ID>），
     * 没表态才用 [resolvedDefault] 算出的预设默认值。两条组包链与设置页共用这一处，
     * 避免「设置页显示开、实际没注入」这类分叉。
     */
    fun enabledOr(id: PromptBlockId, presetDefault: Boolean): Boolean =
        // 用户显式表态优先；USER_TEXT 恒为 true（它是请求正文，不是可选项）。
        if (id.mode == PromptBlockMode.USER) true else enabled[id] ?: presetDefault

    /**
     * 预设（complete / bare）给这一块的**默认值**，**不含**用户表态。
     *
     * 为什么单独拆出来：设置页要显示「本次实际注入 / 不注入」，而开关本身只代表用户的表态。
     * 不把预设默认值写进开关（否则用户点一下反而变成「显式打开」，语义就乱了），
     * 两件事分开，界面才说得清「你没设过 → 跟预设走」。
     *
     * @param completeOrBare 预设级「只要稳定前缀」开关（complete 或 bare 任一为真）。
     */
    fun resolvedDefault(id: PromptBlockId, completeOrBare: Boolean): Boolean = when (id.mode) {
        // 每轮都可能变的四段：complete / 极简下默认不注入（这正是 complete 该干的事）。
        PromptBlockMode.VOLATILE -> when (id) {
            // 稳定内容：complete 也照常注入。
            PromptBlockId.MEMORY_INDEX -> true
            else -> !completeOrBare
        }
        // Agent.md 人格：complete 的原始语义就是「不追加身份段」；bare 同样屏蔽身份段
        // （见 promptSectionFlags）。这里把它降级成**可覆盖的默认值**，不再是硬判据。
        PromptBlockMode.COMPLETE -> !completeOrBare
        else -> true
    }

    /** 用户是否**显式**表态过这一块（区别于「沿用预设默认」）。设置页据此显示来源并给恢复默认。 */
    fun hasExplicit(id: PromptBlockId): Boolean = enabled.containsKey(id)

    /** 撤销用户表态：该块重新跟随预设默认值。 */
    fun withEnabledCleared(id: PromptBlockId): PromptBlockConfig =
        copy(enabled = enabled - id)

    companion object {
        /** 全启用、无覆盖：与本次改造之前的行为一致。 */
        val DEFAULT = PromptBlockConfig()
    }
}

/** 一块提示词在本次组包中的完整状态（下发与设置页预览共用）。 */
data class PromptSection(
    val id: PromptBlockId,
    /** 系统按当前运行时生成的文本。 */
    val defaultText: String,
    /** 用户分块开关（USER_TEXT 恒 true）。 */
    val enabled: Boolean,
    /** 用户自定义文本；null 表示用 [defaultText]。 */
    val customText: String?,
    /** 当前组包形态（PTC / 非 PTC）下这块是否生效。 */
    val applies: Boolean,
) {
    /** 实际会下发的文本。 */
    val effectiveText: String get() = customText ?: defaultText

    val overridden: Boolean get() = customText != null

    /** 估算 token 数（启发式，见 [estimateTokens]）。 */
    val estimatedTokens: Int get() = estimateTokens(effectiveText)
}

/** 段间分隔符，与 [SystemPromptComposer] 原实现保持一致。 */
const val PROMPT_SECTION_SEPARATOR = "\n\n---\n\n"

/**
 * 启发式 token 估算：中文 / 全角约 1 token 每字，ASCII 约 4 字符每 token，其余折半。
 *
 * 只是给用户一个量级参考，**不是**真实分词结果；不同模型分词器差异可达 ±20%。
 * 纯函数，core 单测可直接覆盖。
 */
fun estimateTokens(text: String): Int {
    if (text.isEmpty()) return 0
    var units = 0.0
    for (c in text) {
        units += when {
            c.code in 0x4E00..0x9FFF -> 1.0   // CJK 统一表意文字
            c.code in 0x3400..0x4DBF -> 1.0   // CJK 扩展 A
            c.code in 0x3000..0x303F -> 1.0   // CJK 标点
            c.code in 0xFF00..0xFFEF -> 1.0   // 全角字符
            c.code < 0x80 -> 0.25             // ASCII ~4 chars/token
            else -> 0.5
        }
    }
    return ceil(units).toInt()
}
