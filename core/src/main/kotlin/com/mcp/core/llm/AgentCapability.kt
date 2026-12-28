package com.mcp.core.llm

/**
 * **后端能力判定**：哪些 LLM 后端支持子 Agent 编排。
 *
 * ## 为什么按后端舍弃
 *
 * 子 Agent 编排要求后端有**原生 function calling**——模型要能在多个回合里稳定地
 * 发出结构化 tool_call 并据结果继续推理。做不到的后端给它委派工具，模型只会：
 * 1. 把工具名当普通文本吐出来（DeepSeek 逆向上表现为 JSON 黏在正文里）；
 * 2. 或者反复重试同一个必然失败的调用。
 * 两者都不是「能力弱一点」，而是**协议层就不成立**——所以这里直接不注册，
 * 而不是注册完让模型去撞。
 *
 * 逐后端理由：
 *
 * - [BackendType.OPENAI]：原生 function calling，完整支持。
 * - [BackendType.DEEPSEEK_REVERSE]：中文四行文本协议（「这是调用」标签顶格输出）。这套协议
 *   与子 Agent 的多轮编排**能跑通但极易漂**——工具名/参数一旦格式轻微偏离，
 *   模型就会把调用当正文写出来。真实表现是委派能成功一部分、另一部分变成
 *   正文里的幻觉 JSON。Agent 能力本就弱，不值得为它承担这种不确定性。
 * - [BackendType.WEB_AUTOMATION]：**完全没有 function calling**（见 BackendType 的
 *   KDoc），工具能力整体不可用，Agent 能力更无从谈起。
 * - [BackendType.LITERT] / [BackendType.MNN]：端侧小模型，指令跟随与多轮一致性
 *   不足以支撑编排；且离线推理本身已经很吃算力，再套一层子 Agent 只会更慢。
 *
 * ## 为什么不按「模型名」判断
 *
 * 同一后端下换个模型能力差很多，但**后端已经决定了工具协议能不能用**——
 * 那是能力的前提，不是能力本身。按模型名单维护一份黑名单只会漏。
 */
object AgentCapability {

    /**
     * 该后端是否支持子 Agent 编排（= 原生 function calling + 足够的指令跟随）。
     *
     * **只有 OpenAI 兼容后端。** 这不是保守，是 DeepSeek 逆向在后端层面就是
     * 单线运行的：它有服务端会话态、一次只推一路流，不存在「多个上下文并行推进」
     * 这件事。子 Agent 的全部意义就是并行与上下文隔离 —— 在这个后端上，
     * 即便勉强把工具注册进去，也只能排队串行跑，得到的不是「虚拟团队」，
     * 而是「一个更慢、更容易漂的单独 Agent」。
     *
     * Web 自动化 / 端侧模型同理（前者没有 function calling，后者撑不起多轮编排）。
     *
     * ⚠️ 别为「让调度台在默认后端也能用」而放开这里：默认后端恰恰就是它。
     * 放开的结果不是「能用」，而是「看起来能用、实际派不出活」——
     * 这比明确不支持更糟，用户会以为功能坏了。
     */
    fun supportsSubagent(backend: BackendType): Boolean = when (backend) {
        BackendType.OPENAI -> true
        else -> false
    }

    /**
     * 委派类工具名（不注册它们 = 本后端不支持委派）。
     *
     * UI 与提示词共用这一份：工具页据此把委派行**置灰**而不是隐藏 —— 用户要能看见
     * 「有这个能力但当前后端用不了」，隐藏掉只会让人反复找、以为坏了。
     *
     * 含 `agent_complete` / `agent_progress`：它们是子 Agent 的**终止/进度协议**，
     * 归入本族是因为**没有开始就没有结束** —— 子 Agent 只有 subagent / agent_workflow
     * 两条启动路径，两者都在此列，故不支持委派的后端下根本起不了子 Agent，
     * 也就没人会调这两个。留着只是让模型看到一个调不通的工具。
     *（早期版本把这两个排除在本族之外、无条件注册，理由是「少注册会让子 Agent 卡死」——
     *  但那是假设子 Agent 已存在；门控让那个前提不成立，属于过度谨慎。）
     */
    val SUBAGENT_TOOL_NAMES: Set<String> = setOf(
        "subagent",
        "agent_status",
        "interrupt_agent",
        "list_agents",
        "send_message",
        "agent_workflow",
        "structured_output",
        // 终止/进度协议：门控下与委派工具同进同退。
        "agent_complete",
        "agent_progress",
    )

    /** 该工具是否属于「委派能力」这一族（UI 置灰 / 提示词门控都用它）。 */
    fun isSubagentTool(toolName: String): Boolean = toolName in SUBAGENT_TOOL_NAMES
}