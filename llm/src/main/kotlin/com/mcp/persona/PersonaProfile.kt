package com.mcp.persona

/**
 * 一份「人设档案」——用户自定义的一整套提示词。
 *
 * 与既有的运行模式预设（[com.mcp.preset.Preset]）**解耦**：预设管的是「会话组合」
 * （工具白名单、协议风格、是否 PTC），人设档案管的是「模型是谁、首轮 system 里
 * 拿到哪几段文本」。两者可独立选择、叠加生效（比如选「极简预设」+「OpenAI 人设」）。
 *
 * 一份人设档案把设置页里「完完整整的提示词自定义」五段打包在一起，可并存多份、
 * 在集合卡片里切换：
 *  - [systemPrompt]：替换 system_prompt.txt 的系统提示词；
 *  - [agentMd]：替换 Agent.md 的身份段（完整模式生效，极简模式不注入）；
 *  - [callStyle]：工具调用「协议指南」段的自定义说明，非空整体替换自动生成的指南；
 *  - [toolList]：工具清单段的自定义文本，非空整体替换自动生成的清单；
 *  - [toolParser]：自定义「工具解析器」**解析模板**（占位符样板 / `regex:` 正则），定义系统
 *    怎样从模型输出里抠出工具名与参数；空白或非法模板回落到内置四套解析。
 *
 * [callStyle] / [toolList] / [toolParser] 三者仅在**文本协议后端**（DeepSeek 逆向 / Web 自动化）
 * 生效：OpenAI 走原生 function calling、本地模型不走文本协议，组包时不读这三段。
 * 新建档案时由 [com.mcp.core.prompt.SystemPromptComposer.defaultPersonaProtocolSections]
 * 预填当前真实值，用户可直接照着改，清空则回落自动生成。
 *
 * 与 OpenAI / Web 自动化档案同构：列表形式持久化、可激活一份作为全局生效值。
 * 激活档案的字段由 [com.mcp.core.prompt.PresetPromptOverride.setCustomPrompts]
 * 灌入运行时，由 [com.mcp.preset.PresetRuntime.bootstrap] 在冷启动恢复。
 */
data class PersonaProfile(
    /** 唯一标识（UUID）。 */
    val id: String,
    /** 列表里显示的名字（如「OpenAI 档案」「墨砚小生」）。 */
    val name: String,
    /** 系统提示词；空白表示回退 assets 内置模板。 */
    val systemPrompt: String,
    /** Agent.md 身份段；空白表示回退 assets/Agent.md。 */
    val agentMd: String,
    /** 调用方式说明；空白回落自动生成的协议指南。 */
    val callStyle: String,
    /** 工具列表形式；空白回落自动生成的工具清单。 */
    val toolList: String,
    /** 工具解析器解析模板；空白 / 非法模板回落内置四套解析，结果格式段不受本字段影响。 */
    val toolParser: String,
    /**
     * **用户追加上下文**：任凭一段自由文本，原样追加进 system 末尾（身份段之后）。
     *
     * ## 与另外几段的区别（别和它们混用）
     *
     * - [systemPrompt] 是「模型是谁、怎么干活」的总纲，会**整体替换**内置模板；
     * - [agentMd] 是身份/人格段，`bare` 极简模式下按 `shouldInjectAgentSoul` 判据可能被跳过；
     * - 本字段是「这一次对话要额外知道的背景」——项目约定、术语表、当前任务背景。
     *   它**不替换任何东西**，只追加；且 `bare` 下依然注入（用户显式写的东西不该被预设吞掉）。
     *
     * ## 为什么放稳定 system 而不是易变段
     *
     * 它只在用户手改时变一次，属于低频变化；放进易变段会让它每轮重发一份，
     * 还得跟着记忆索引一起被重算。放在稳定 system 里，改完一次生效、之后一直命中前缀。
     *
     * 空白 = 不注入，不占任何字节（不会多出一个 `---` 分隔符）。
     */
    val userContext: String = "",
)
