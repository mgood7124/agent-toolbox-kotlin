package com.mcp.core.subagent.tool

import com.mcp.core.session.InboxTarget
import com.mcp.core.subagent.SubagentActivationSpec
import com.mcp.core.subagent.SubagentAgentCreateRequest
import com.mcp.core.subagent.SubagentCapabilities
import com.mcp.core.subagent.SubagentDelivery
import com.mcp.core.subagent.SubagentError
import com.mcp.core.subagent.SubagentInterruptAuthority
import com.mcp.core.subagent.SubagentStartRequest
import com.mcp.core.subagent.SubagentStopReason
import com.mcp.core.subagent.ChildAgentOptions
import com.mcp.core.subagent.SubagentRuntime
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 模型可见的子 Agent 工具面（照抄 deepseek-harness 的
 * `tool-subagent` + `tool-subagent-control`）。
 *
 * **绑定靠注入**（AGENTS.md §1.3）：`:core` 不认识 Android、也不认识当前是哪个会话——
 * 这些都由 [SubagentToolBinding] 在 app 层注册进来。
 */
/** 一行子 Agent 目录条目（工具面只认这三个字段，避免把 :core 的 Activation 泄给工具层）。 */
data class SubagentChildRow(
    val childId: String,
    val parentSessionId: String,
    val label: String,
    /** 该子会话此刻是否仍在运行期里活着（目录给存在性，运行性问内存）。 */
    val isLive: Boolean,
    /** 终态原因（未结算为 null）—— wait_agent 要告诉主控「它为何停下」。 */
    val stopReason: String? = null,
    /** 终态首行摘要；未结算为空。 */
    val summary: String = "",
    /** 完整结果（目录里存的那份）；wait_agent 直接把它交回去。 */
    val fullResult: String = "",
    /** 失败现场（最后几次工具调用）；成功为空。主控靠它定位卡在哪一步。 */
    val failureTrace: String = "",
    /**
     * 子 Agent 最近一次 `agent_progress` 报的那句人话（没报过为空）。
     *
     * 为什么放进 list_agents：进度此前只写进团队任务板文件，主控要主动
     * `team_task_list` 才看得见 —— 而提示词又禁止轮询，于是主控「不知道它在干嘛」。
     * 现在 list_agents 一眼就能看到它做到哪了。
     */
    val progressMessage: String = "",
)

/**
     * 委派可用的思考档位（与 :llm 的 ReasoningEffort.LEVELS 同一套取值）。
     *
     * 这里只做**入参合法性**判定，不做语义映射——归一化与按端点的下发降级
     * 都在 :llm（单一事实源）。:core 不能依赖 :llm，所以档位名在这里重复一份；
     * 档位表真要变时两处都得改，但把「拒绝什么」放在工具层，模型能立刻看到明确错误，
     * 而不是拿到一个静默被改写的值。
     */
private val EFFORT_LEVELS = listOf("low", "medium", "high", "xhigh")

object SubagentToolBinding {
    /** 子 Agent 运行时。 */
    lateinit var runtime: SubagentRuntime

    /** 当前父会话 id（工具执行时取，因为一次委派的归属由它决定）。 */
    var parentSessionId: () -> String = { "" }

    /**
     * 当前**发起这次工具调用**的会话 id。
     *
     * 与 [parentSessionId] 分开是有意的：前者是「委派给谁」的归属，
     * 后者是「谁在说话」——子 Agent 用 [send_message] 给父会话回话时，
     * 靠的正是后者（照抄上游 sendMessage 的 @BT@sender@BT@ 参数）。
     */
    var currentSessionId: () -> String = { "" }

    /** 当前委派深度。 */
    var parentDepth: () -> Int = { 0 }

    /**
     * 委派深度**上限**（由 :app 接到设置页那个 `agent_max_depth`）。
     *
     * 为什么要单独一个口：:core 不认识设置页，而「一级能派一级」这个约束必须有人给。
     * 早先工具这里写死 `maxDepth = null`（无上限），深度完全依赖工具面「不发委派工具」
     * —— 那一层只要被绕过（桶重建、PTC 内层调用），就能无限往下派，而每一跳都以为自己是第一层。
     *
     * 默认给 1（最紧的一档）：没有接入方时宁可挡住，也不要放开。
     */
    var maxDepth: () -> Int = { 1 }

    /** 当前后端是否支持要求子 Agent 结构化输出（OpenAI 后端才支持）。 */
    var outputJsonSupported: () -> Boolean = { true }

    /** 选模能力（OpenAI 后端才有）。 */
    var agentOptionsSupported: () -> Boolean = { true }

    /**
     * 某会话是否开着「团队」开关（由 :app 注入，:core 不认识会话级开关）。
     *
     * 用途：`subagent` 的 `task_id` 参数提示与「没上板」的软提醒 —— 团队模式下
     * 派活应当先上任务板，否则队友不知道认领哪一条（真机实测：三轮里两轮没碰板子）。
     */
    var teamModeOf: (String) -> Boolean = { false }

    /**
     * 列出某父会话下的子 Agent（目录口径，含已结算的）。
     *
     * 由 app 层注入实现：:core 不认识子会话日志的存储（:data 的 SubagentSessionStore）。
     * 未绑定时退回空列表——工具面照常返回「没有子 Agent」，不会崩。
     */
    var listChildren: (String) -> List<SubagentChildRow> = { _: String -> emptyList<SubagentChildRow>() }

    /**
     * 同团队的全部成员（含兄弟 / 堂兄弟 / 根），供 `list_agents(scope="team")` 用。
     *
     * 为什么需要：`listChildren` 只列**自己的**子 Agent —— 子 Agent 看不到队友，
     * 于是「同团队可以互相 send_message」这条能力形同虚设（它不知道能发给谁）。
     * 由 :app 注入（TeamRoot + 子会话索引都在那边）。
     */
    var teamPeers: (String) -> List<SubagentChildRow> = { _: String -> emptyList<SubagentChildRow>() }

    /** 工具是否已绑定；未绑定时给出可读错误而不是崩在 NoSuchMethodError 上。 */
    fun require(): SubagentRuntime = if (this::runtime.isInitialized) {
        runtime
    } else {
        throw SubagentError(
            "子 Agent 工具尚未绑定运行时（应用启动顺序有问题）",
            SubagentError.NO_PROVIDER,
        )
    }
}

/**
 * 委派工具：`subagent`。
 *
 * **永不阻塞**：调用后立刻返回 id，结果由结算通知异步送达。
 * 同步委派会让一个工具调用把整轮卡住，而模型为了「本轮就拿到结果」总会选它。
 */
fun subagentTool(): ToolDef = tool("subagent") {
    description = "委派一个任务给子 Agent（**立即返回，不等结果**）。子 Agent 有自己独立的会话，" +
        "但**能力与你完全相同**：同一份系统提示词、同一套工具、无白名单削减、无权限天花板。" +
        "调用后你会拿到 subagent_id；它的最终结果会在**后续轮次自动送达**（一次性通知，写在易失段里）。" +
        "可以并行委派多个子 Agent；并发上限受「子 Agent 最大并发」设置约束，超出的会排队。" +
        "建议给它起一个短 label（人话标签），之后用 list_agents 看它、用 send_message 跟它说话。" +
        "结果**只**通过后续轮次的完成通知送达：**不要**用 list_agents / agent_status 反复轮询去取结果" +
        "——轮询既拿不到结论，又白烧 token；派完活就结束本轮，等通知。" +
        "模型与 token 上限默认继承主控配置，**除非用户明确要求，不要自己指定 model / reasoning_effort**。"
    string("description") {
        description = "3-5 个词的短描述，供展示与辨认（例：登录流程回归）"
        required = true
    }
    string("prompt") {
        description = "任务正文，越详细越好。它不共享你的对话上下文，需要什么就写全。" +
            "\n\n一件事、一个队友、做完就完的小活，直接在这里写清就行，**不要上任务板**。" +
            "任务板只在「多人并行 / 有依赖 / 要盯进度 / 写范围可能重叠」时才有价值。"
        required = true
    }
    string("starting_directory") {
        description = "子 Agent 的工作起点目录（**必填**，绝对路径，如 /storage/emulated/0/Work 或 SAF 已授权根目录下的路径）。" +
            "委派前先确认这个目录**真实存在且已授权**（沙箱挂载或 SAF）——填一个它进不去的目录，它会在里面空转到超时。"
        required = true
    }
    string("label") {
        description = "这次委派的短标签（人话，如「查崩溃日志」）。用于 list_agents 辨认与 send_message 续聊；不填则用「子Agent #id」。"
        required = false
    }
    string("model") {
        description = "子 Agent 用的模型名。**默认省略（继承主控）**——只有用户明确点名要换模型时才填。仅 OpenAI 兼容后端支持。"
        required = false
    }
    string("reasoning_effort") {
        description = "思考强度（low/medium/high/xhigh）。**只影响强度，不让子 Agent 凭空获得思考能力**：" +
            "主控会话关着深度思考时这个值不下发。可以单独给（不必与 model 一起），" +
            "只换模型不给强度时，新模型用自己的默认档位。仅 OpenAI 兼容后端支持。"
        required = false
    }
    string("mode") {
        description = "工作模式：\"execute\"（默认，直接干活）或\"plan\"（只读调研，只交方案不动手）。" +
            "例如「方向不确定、拆开会改一堆文件」时先用 plan 让它出方案，看完再决定要不要真的干。"
        required = false
        enumValues = listOf("execute", "plan")
    }
    boolean("output_json") {
        description = "要求子 Agent 以 JSON 对象返回（可选）。**只保证是 JSON，不保证字段与类型**——需要在任务里写明。仅 OpenAI 兼容后端支持。"
        required = false
    }
    string("task_id") {
        description = "团队任务板上这条活对应的 task id（如 task-3，可选）。" +
            "团队模式下**先 team_task_create 再派活，并把 task id 传进来** —— " +
            "子 Agent 的 prompt 会自动带上「先 team_task_get 拿 revision 再 claim、干完 complete」的引导，" +
            "它就不必自己猜该认领哪一条（实测：不传 task_id 时子 Agent 常常一条都不碰任务板）。"
        required = false
    }

    handler { args ->
        val rawPrompt = args.arg("prompt")
            ?: return@handler err("缺少 prompt")
        // task_id：团队任务板上这条活对应的条目。
        // 传了就把「先 claim 再干、干完 complete」写进子 Agent 的 prompt ——
        // 它看不到主控的对话，只能读任务板；不写这句它不知道该认领哪一条（实测常常一条都不碰）。
        val taskId = args.arg("task_id")?.trim()?.takeIf { it.isNotEmpty() }
        val prompt = if (taskId == null) rawPrompt else {
            "你的团队任务是 `$taskId`（在团队任务板上）。" +
                "\n\n**开工前先认领**：`team_task_get(task_id=\"$taskId\")` 拿 revision → " +
                "`team_task_update(task_id=\"$taskId\", expected_revision=<revision>, action=\"claim\")` → 干活 → " +
                "`team_task_update(..., action=\"complete\")`。" +
                "\n\n—— 以下是任务正文 ——\n\n" + rawPrompt
        }
        val cwd = args.arg("starting_directory")?.takeIf { it.isNotBlank() }
            ?: return@handler err(
                "缺少 starting_directory：子 Agent 需要一个明确的工作起点目录。" +
                    "请传一个真实存在且已授权的绝对路径（不确定就先调 saf_list_roots）。"
            )
        val wantsModel = args.arg("model")?.takeIf { it.isNotBlank() }
        // 统一小写：模型可能写 "Low" / "HIGH"，归一化只做大小写，不做别名映射。
        val wantsEffort = args.arg("reasoning_effort")?.trim()?.takeIf { it.isNotBlank() }?.lowercase()
        // 档位可以单独给：强度是「同一个模型开到多猛」，与「换不换模型」正交。
        // 此前要求两者必须一起给，等于逼模型为了调强度去猜一个模型名。
        if (wantsEffort != null && !EFFORT_LEVELS.contains(wantsEffort.lowercase())) {
            return@handler err("reasoning_effort 只接受 " + EFFORT_LEVELS.joinToString("/") + "，收到：$wantsEffort")
        }
        if (wantsModel != null && !SubagentToolBinding.agentOptionsSupported()) {
            return@handler err("当前后端不支持为子 Agent 指定模型（DeepSeek 逆向上游只有一个模型）。请省略 model。")
        }
        if (wantsEffort != null && !SubagentToolBinding.agentOptionsSupported()) {
            return@handler err("当前后端没有思考档位（DeepSeek 逆向的思考是开关，不是强度）。请省略 reasoning_effort。")
        }
        // plan 模式：只读调研 + 只交方案。写类工具会被从工具面剔除，派发层还会再拦一次。
        val planOnly = args.arg("mode")?.trim()?.lowercase() == "plan"
        val wantsJson = (args["output_json"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        if (wantsJson && !SubagentToolBinding.outputJsonSupported()) {
            return@handler err("当前后端不支持要求子 Agent 返回 JSON。请省略 output_json。")
        }
        val runtime0 = SubagentToolBinding.require()
        val parentSid = SubagentToolBinding.parentSessionId()
        // 同一段任务正文已经有在跑的：**只提示，不拦**。
        //
        // 早先这里是直接拒绝（返回「没有重复起第二个」）。它挡住的不只是模型原地重试，
        // 还有用户真正想要的「两个一样的活并行跑」—— 那是合法需求，
        // 平台没理由替用户决定「一样的东西只能有一份」。
        //
        // 现在照常起第二个，只在结果里点一句「已经有一个一样的在跑」，
        // 让模型自己判断：是重复委派（那就去等原来那个），还是确实要再来一份。
        val duplicateNote = runtime0.duplicateInFlight(parentSid, prompt)?.let { dup ->
            "注意：已有一个内容相同的子 Agent 在跑（子 Agent $dup）。本次仍已委派。" +
                "如果只是想催它或补话，应改用 send_message(agent_id=\"$dup\", message=...)。"
        }
        try {
            val started = runtime0.startActivation(
                SubagentActivationSpec(
                    provider = "spawn",
                    label = args.arg("description").orEmpty(),
                    request = SubagentStartRequest(
                        cwd = cwd,
                        label = args.arg("label")?.takeIf { it.isNotBlank() },
                        prompt = prompt,
                        parentSessionId = parentSid,
                        parentDepth = SubagentToolBinding.parentDepth(),
                        // 只给档位不给模型也必须生效：两种正交的覆盖，缺一个不能整体丢掉。
                        // （此前写成 wantsModel?.let { ... }，于是只调强度时 effort 被静默丢弃。）
                        agentOptions = if (wantsModel != null || wantsEffort != null) {
                            ChildAgentOptions(model = wantsModel, reasoningEffort = wantsEffort)
                        } else null,
                        // output_json 真传 schema：校验了却不传参，
                        // 模型会拿到「参数写了但没生效」的结果，而失败原因会被归到别处。
                        outputSchema = if (wantsJson) OBJECT_JSON_SCHEMA else null,
                        planOnly = planOnly,
                    ),
                    delivery = SubagentDelivery.PARENT,
                ),
                // ⚠️ 必须传上限。传 null = 「无上限」，`SubagentDepth.resolveChildDepth`
                // 那一道检查就整段跳过 —— 深度只能靠工具面「不发委派工具」来约束，
                // 而那层约束一旦被 PTC 内层调用或桶重建绕过，就一路往下派。
                // 上限取设置页那个值（AgentDepth.maxDepth，默认 3），与工具面的深度预算同源。
                maxDepth = SubagentToolBinding.maxDepth(),
            )
            "started subagent ${started.activation.childId}\n\n" +
                "已启动，本轮不等待结果。最终结果会在**后续轮次自动送达**；" +
                "需要进度或完整结果：agent_status(subagent_id=...)；中止：interrupt_agent(agent_id=...)；" +
                "续聊：send_message(agent_id=..., message=...)。" +
                (if (taskId != null) "\n\n已把团队任务 `$taskId` 的认领/完成流程写进它的 prompt。" else "") +
                (if (planOnly) "\n\n注意：已按 **计划模式** 启动——它只能读和查，不能改任何东西，交回来的是一份方案。" else "") +
                (duplicateNote?.let { "\n\n" + it } ?: "") +
                // 团队模式开着却没传 task_id：软提醒（不阻止）。
                // 这是「三轮里两轮子 Agent 完全没碰任务板」的直接成因 —— 主控派活时没建任务。
                (if (taskId == null && SubagentToolBinding.teamModeOf(parentSid)) {
                    "\n\n提示：本会话开着「团队」，但你这次派活没有传 task_id。" +
                        "若这条活需要和别人协作（多人并行 / 有依赖 / 会改文件），" +
                        "建议先 team_task_create 登记，再把 task_id 传给 subagent —— " +
                        "否则队友不知道认领哪一条，写范围冲突也提示不了。"
                } else "")
        } catch (e: SubagentError) {
            err(e.message ?: "子 Agent 启动失败（原因未给出）")
        }
    }
}

/**
 * `send_message`：给另一个 Agent 发消息（照抄 deepseek-harness
 * packages/subagent/tool-subagent-control 的同名工具）。
 *
 * 两个方向只有一条判据：**目标是不是我的直接父会话**。
 * - 目标是我的父会话 → 子→父，消息落到父会话的通知收件箱；
 * - 否则是父→子：还在跑 → 排进它的收件箱（下个轮次边界收到，不打断当前轮）；
 *   已结算 → 冷恢复后在同一个子会话接着聊。
 *
 * 返回的是投递确认，不是对方的答复。
 */
fun subagentSendMessageTool(): ToolDef = tool("send_message") {
    description = "给一个 Agent 发消息。" +
        "正在工作的子 Agent 会在**下一个轮次边界**收到它；闲置的子 Agent 会**为它开新一轮**；" +
        "已经结算的子 Agent 会在同一个子会话里被续接回来。" +
        "你也可以把 agent_id 填成你的父 Agent 会话 id——那是你（作为子 Agent）把结果交回去的方式。" +
        "**同一个团队里的队友也可以互相发**（不必是父子）：发现冲突、交接成果、问一句都直接说，" +
        "不要都堆回去让主控转述（转述会走样）。跳队一律拒绝。" +
        "本工具返回投递确认，不是对方的答复。"
    string("agent_id") {
        description = "要投递的 Agent 会话 id：你的直属子 Agent、你的父 Agent，或同一团队里的兄弟"
        required = true
    }
    string("message") {
        description = "要发给它的话"
        required = true
    }
    handler { args ->
        val id = args.arg("agent_id") ?: return@handler err("缺少 agent_id")
        val text = args.arg("message") ?: return@handler err("缺少 message")
        val sender = SubagentToolBinding.currentSessionId()
        if (sender.isBlank()) return@handler err("当前调用不属于任何已知会话，无法投递（会话上下文缺失）")
        try {
            SubagentToolBinding.require().sendMessage(sender, id, text)
        } catch (e: SubagentError) {
            err(e.message ?: "消息投递失败（原因未给出）")
        }
    }
}

/** `interrupt_agent`：让子 Agent 停下手上的活。 */
fun subagentInterruptTool(): ToolDef = tool("interrupt_agent") {
    description = "让一个子 Agent 停下手上的活。**不会**等待它停下，你可以接着做别的事。" +
        "本地子 Agent 停完还能用 send_message 继续聊；它自己派出去的子 Agent 会继续跑。"
    string("agent_id") {
        description = "要中止的 Agent 的 id（你派出去的子 Agent，或更深的子孙）"
        required = true
    }
    handler { args ->
        val id = args.arg("agent_id") ?: return@handler err("缺少 agent_id")
        try {
            SubagentToolBinding.require().interrupt(
                id,
                SubagentInterruptAuthority.User(SubagentToolBinding.parentSessionId()),
            )
            "已请求中断子 Agent $id。"
        } catch (e: SubagentError) {
            err(e.message ?: "子 Agent 启动失败（原因未给出）")
        }
    }
}

/** `list_agents`：列出你启动过的子 Agent。 */
fun subagentListAgentsTool(): ToolDef = tool("list_agents") {
    description = "列出你在本会话启动过的子 Agent，含 id、label 与状态。" +
        "running 表示它正在工作，done 表示它已交卷（结果看完成通知或 agent_status）。" +
        "**仅用于查进度**：结果以完成通知为准，不要靠它轮询取结果（拿不到结论还烧 token）。" +
        "想跟某个子 Agent 继续说话用 send_message。"
    string("scope") {
        description = "children（默认）列出直属子 Agent，它们任何状态下都接受 send_message；" +
            "team 列出**同团队的全部成员**（兄弟 / 堂兄弟 / 根）—— 想找队友协作就查这个；" +
            "descendants 列出整棵子树，每行带父会话 id 与深度；深度大于 1 的只能被 interrupt。"
        required = false
        enumValues = listOf("children", "descendants", "team")
    }
    handler { args ->
        val parent = SubagentToolBinding.parentSessionId()
        val scope = args.arg("scope") ?: "children"
        // scope=team：同团队的全部成员（含兄弟/堂兄弟/根）。
        // 子 Agent 此前看不到队友 —— 「同团队可以互相 send_message」这条能力它根本用不上。
        if (scope == "team") {
            val peers = SubagentToolBinding.teamPeers(parent)
            if (peers.isEmpty()) return@handler "同团队里没有其他成员（可能只有你自己）。"
            return@handler buildString {
                appendLine("同团队成员 (${peers.size})：")
                appendLine()
                for (a in peers) {
                    val prog = a.progressMessage.trim()
                    appendLine(
                        "- ${a.childId} ${a.label} · ${if (a.isLive) "running" else "done"}" +
                            (if (prog.isNotEmpty()) " · 做到：$prog" else "")
                    )
                }
                appendLine()
                appendLine("可以直接 send_message(agent_id=<id>, message=...) 找它们协作（同队互发不会走主控转述）。")
            }
        }
        // ⚠️ 数据源必须是**目录（catalog）**，不是在册表（resident）——真机事故：
        // resident 是纯内存的，且 finishDisposal 在结算时 `remove` 掉该子 Agent
        // （为了归还并发槽，SubagentRuntimeTest 有断言守着）。于是子 Agent 一交卷，
        // list_agents 立刻变空——恰恰是模型最需要查结果的时候。
        // 目录按父会话分区、跨进程存活，冷恢复后仍在；running 判定仍问内存（isLive）。
        val rows = SubagentToolBinding.listChildren(parent)
        if (rows.isEmpty()) return@handler "当前会话没有你启动过的子 Agent。"
        buildString {
            appendLine("你启动过的子 Agent (${rows.size}):")
            appendLine()
            for (a in rows) {
                val prog = a.progressMessage.trim()
                appendLine(
                    "- ${a.childId} ${a.label} · ${if (a.isLive) "running" else "done"}" +
                        (if (prog.isNotEmpty()) " · 做到：$prog" else "")
                )
            }
            if (scope == "descendants") {
                appendLine()
                appendLine("（当前只支持 children 范围；descendants 需要子会话目录接线后开放）")
            }
        }
    }
}


/** `agent_status`：本仓扩展，替代旧的按 task_id 查询。 */
/**
 * 等待工具：`wait_agent`。
 *
 * 为什么需要它：主控派了 A、B、C 三个队友，但「我必须先拿到 A 的结果才能决定下一步」
 * 这种依赖现在无解 —— 要么结束本轮（什么都做不了），要么反复轮询（被明令禁止，白烧 token）。
 * 有了它，主控可以在**一个工具调用里**等到自己要的那个人。
 *
 * 三条设计约束：
 *  1. **只等指定的，不吞别人的通知**：B、C 的完成通知仍按原路投递，不会因为主控在等 A 就丢。
 *  2. **有人先回来也提前返回**：死等一个慢的、却不知道快的已经好了，是最糟的体验。
 *     所以只要有**任何**队友到终态，就带着「它是谁、结果如何」返回，并在正文里说明目标还在跑。
 *  3. **超时不报错**：超时是正常结果（「它还在跑」），主控可以再等一次或去做别的。
 */
fun waitAgentTool(): ToolDef = tool("wait_agent") {
    description = "等某个子 Agent 到终态，拿到它的最终结果（与完成通知同样的正文）。" +
        "**只用于「我必须先拿到它的结果才能往下走」**；纯粹想等全部回来就别调，结束本轮自然收通知。" +
        "超时不算失败：返回「还在跑」，你可以再等或先去做别的。"
    string("agent_id") {
        description = "要等的子 Agent id（也接受 label）。不传则等「任意一个先回来的」"
        required = false
    }
    integer("timeout_seconds") {
        description = "最多等多少秒（默认 120，上限 280——工具调用本身有超时，等太久会被掐断）"
        required = false
    }
    handler { args ->
        val want = args.arg("agent_id")?.trim()?.takeIf { it.isNotEmpty() }
        val timeoutSec = ((args["timeout_seconds"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 120)
            .coerceIn(5, 280)
        val parent = SubagentToolBinding.parentSessionId()
        if (parent.isBlank()) return@handler err("没有父会话上下文，无法等待")
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (true) {
            val rows = SubagentToolBinding.listChildren(parent)
            if (rows.isEmpty()) return@handler "当前会话没有子 Agent，没有可等的东西。"
            // 目标：指定的那个（id 或 label 命中），或「任意一个」
            val target = want?.let { w -> rows.firstOrNull { it.childId == w || it.label == w } }
            if (want != null && target == null) {
                return@handler err("子 Agent $want 不存在或不属于本会话。用 list_agents 看准确的 id。")
            }
            // 已经到终态的：指定的那个优先；否则任意一个。
            val finished = if (target != null) {
                if (!target.isLive) listOf(target) else emptyList()
            } else {
                rows.filter { !it.isLive }
            }
            if (finished.isNotEmpty()) {
                val sb = StringBuilder()
                if (target != null && !target.isLive) {
                    sb.append("### ").append(target.label).append(" 已结束")
                    target.stopReason?.let { sb.append("（").append(it).append("）") }
                    sb.append("\n")
                    sb.append(target.fullResult.ifBlank { target.summary.ifBlank { "(无正文)" } })
                } else {
                    // 没指定 / 指定的还在跑，但别人回来了：一并告知，别让主控以为只有这一个
                    sb.append("### 有 ").append(finished.size).append(" 个子 Agent 已结束")
                    if (target != null) {
                        sb.append("（你要等的 ").append(target.label).append(" 还在跑）")
                    }
                    sb.append("\n")
                    finished.forEach { f ->
                        sb.append("\n- ").append(f.label)
                        f.stopReason?.let { sb.append(" [").append(it).append("]") }
                        sb.append("：").append(f.summary.ifBlank { "(无摘要，完整结果见完成通知)" })
                    }
                }
                return@handler sb.toString()
            }
            if (System.currentTimeMillis() >= deadline) {
                val who = target?.label ?: "所有子 Agent"
                return@handler "等了 ${timeoutSec}s，$who 仍在跑。这不是失败 —— 结束本轮，等它的完成通知即可；" +
                    "也可以再 wait_agent 一次，或先去做别的事。"
            }
            kotlinx.coroutines.delay(1500)
        }
        @Suppress("UNREACHABLE_CODE")
        ""
    }
}
fun subagentStatusTool(): ToolDef = tool("agent_status") {
    description = "查询子 Agent 的状态与最终结果。结果通常已由完成通知自动送达，这里用于查进度。" +
        "**仅用于查进度或补捞**：不要靠它轮询取结果（既拿不到新结论，又白烧 token）。"
    string("subagent_id") {
        description = "子 Agent 的 id；不传则列出当前会话的全部子 Agent"
        required = false
    }
    handler { args ->
        val id = args.arg("subagent_id")
        // 同 list_agents：目录为准。resident 只用来判「还在不在跑」，
        // 不用来判「存不存在」——结算即出册，拿它当存在性判据必然误报不存在。
        val parent = SubagentToolBinding.parentSessionId()
        val children = SubagentToolBinding.listChildren(parent)
        if (id == null) {
            if (children.isEmpty()) return@handler "当前会话没有子 Agent。"
            return@handler children.joinToString("\n") {
                "- ${it.childId} ${it.label} · ${if (it.isLive) "running" else "done"}"
            }
        }
        val a = children.firstOrNull { it.childId == id }
            ?: return@handler err("子 Agent $id 不存在或不属于本会话")
        if (a.isLive) "子 Agent $id 正在工作。结果见它交付时的完成通知。"
        else buildString {
            append("子 Agent $id 已结算（不在运行中）。")
            // 完整结果直接给：完成通知是一次性投递（进 durable inbox，claim 后落历史），
            // 若那一轮没读到（压缩 / 切轮 / 通知被挤掉），此前这里只说「去读 jsonl」——
            // 模型拿不到结论，用户也看不到（历史卡片只截 2000 字）。
            // 目录里本来就存着 fullResult，接上即可。
            if (a.fullResult.isNotBlank()) {
                append("\n\n最终结果\n")
                append(a.fullResult.trim())
            } else {
                append("它的最终结果在完成通知里；若那一条没送达，用 read_file 读它的会话日志 subagent/<id>.jsonl 的最后几条。")
            }
            // 失败现场：这是「它在哪一步卡住」的唯一直接读数，不给就只能去翻 jsonl。
            if (a.failureTrace.isNotBlank()) {
                append("\n\n最后几次工具调用（失败现场）\n")
                append(a.failureTrace.trim())
            }
        }
    }
}

// ── 小工具 ─────────────────────────────────────────────────────────────────

/**
 * output_json 的 schema：只约束「是一个 JSON 对象」。
 *
 * :llm 层只透传 response_format=json_object，没有 json_schema 通路，
 * 所以字段与类型仍要在任务文本里写明——这里能把「JSON」从祈祷变成协议要求。
 */
private val OBJECT_JSON_SCHEMA: JsonObject = buildJsonObject {
    put("type", "object")
}

private fun err(msg: String): String = "{\"error\": \"" + msg.replace("\"", "'") + "\"}"

/**
 * 安全取字符串参数。
 *
 * 不用 `?.jsonPrimitive`：那个扩展对 JsonArray/JsonObject 是**抛异常**而非返回 null，
 * 模型给错形状时 `?.` 链形同虚设（仓库的 sanity check 就盯着这一条）。
 */
private fun Map<String, JsonElement>.arg(key: String): String? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    val primitive = el as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.content.takeIf { it.isNotBlank() }
}