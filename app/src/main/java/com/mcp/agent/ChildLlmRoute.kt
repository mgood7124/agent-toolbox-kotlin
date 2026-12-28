package com.mcp.agent
    
    import com.mcp.core.llm.BackendType
    
    /**
     * 子 Agent 的 LLM 路由选择（对齐 harness 的 agentOptions / provider / model / reasoning_effort）。
     *
     * 为什么要有：此前子 Agent 一律走 AuthPrefs.getOpenAIModel，主控选什么它就得用什么。
     * 结果是「一个会话里所有子 Agent 同模」——挖日志的活和写文档的活抢同一个推理档位，
     * 既省钱的选择没入口，也不省钱的选择做不了。
     *
     * harness 的对应物：委派工具带 provider / model / reasoning_effort 三个可选参数
     * （tool-subagent/src/index.ts:243-259），并要求 provider 与 model 一起给；
     * 其 agentRouteDefaults 提供后端级默认路由，inheritsParentContext 决定能否复用父级前缀。
     *
     * 本项目的取舍：
     * - 只有 OpenAI 兼容后端支持选模（DeepSeek 逆向上游只有 model_type=default，无模型名概念）；
     * - 省略即继承父级路由（对齐 harness 的 inherit 语义）；
     * - reasoning_effort **已实现**（2026-11）：它只管**强度**，开不开思考仍由父会话的
     *   深度思考开关决定。档位跟着模型走：换模型时若没显式点名就清空（让新模型用默认值），
     *   理由见 com.mcp.core.subagent.ChildAgent.resolveChildAgentOptions。
     *   历史注记：早先写着「不实现 reasoning_effort，因为 LLMConfig 没有该字段」——
     *   那条理由随 LLMConfig.reasoningEffortOverride 的补上而失效，别再照着它删代码。
     *
     * ⚠️ **这里只放「可以按次覆盖」的路由**。像是 useResponsesApi / insecureSkipVerify /
     * temperature 这种挂在**档案**上的配置不放这里：它们不是「这一跑换个值」，而是
     * 「这一跑用的是哪份档案」，由 LLMClientFactory 按父窗口档案整体构造客户端来表达。
     */
    data class ChildLlmRoute(
        /** 指定模型；null = 继承父级 / 全局默认。 */
        val model: String? = null,
        /** 覆盖 maxTokens；null = 继承。用于让「写文档」这类任务少花钱。 */
        val maxTokens: Int? = null,
        /**
         * 思考强度（low/medium/high/xhigh）；null = 继承父会话的档位。
         *
         * 只影响**强度**，不让子 Agent 凭空获得思考能力：父会话关着思考时这个值不下发
         * （与主会话的出站口径完全一致）。
         */
        val reasoningEffort: String? = null,
    ) {
        /** 是否显式指定了模型。 */
        val explicit: Boolean get() = !model.isNullOrBlank()
    
        /**
         * 本次是否**换了**模型（显式点名且与父级不同）。
         *
         * 只看 model 字段：provider 在本仓没有独立含义（OpenAI 兼容后端只有一个 provider）。
         * 换模型是「档位不继承」的唯一触发条件，所以这个判定必须与
         * ChildAgent.resolveChildAgentOptions 里的 routeChanged 同一口径——
         * 那边看 provider，这边看 model，看起来像两套，实际是同一条规则在两个入口上的落地：
         * 委派工具永远不改 provider，能变的只有 model。
         */
        fun switchesModelFrom(parentModel: String?): Boolean {
            val mine = model?.takeIf { it.isNotBlank() } ?: return false
            return mine != parentModel?.takeIf { it.isNotBlank() }
        }
    
        companion object {
            /**
             * 解析工具入参。非法值返回 null，由调用方拒绝——
             * 静默回退等于用户以为换了模型其实没换，比报错更糟。
             */
            fun parse(
                model: String?,
                maxTokens: Int?,
                reasoningEffort: String? = null,
            ): ChildLlmRoute? {
                val cleanModel = model?.trim()?.takeIf { it.isNotBlank() }
                if (maxTokens != null && maxTokens <= 0) return null
                // 档位不在这里做合法性兜底：归一化是 ReasoningEffort.normalizeStored 的职责
                // （:llm 的单一事实源），这里再抄一份档位表迟早分叉。
                val effort = reasoningEffort?.trim()?.takeIf { it.isNotBlank() }
                return ChildLlmRoute(cleanModel, maxTokens, effort)
            }
        }
    }
    
    /**
     * 子 Agent 本轮该用哪个思考**强度**。
     *
     * 这是一个**纯函数**：输入是四档候选，输出是最终要下发的档位。放在这里而不是塞进
     * AgentOrchestrator，是因为它的每条优先级都关系到「用户以为设了、其实没生效」这类事故，
     * 只能靠单测钉住（见 ChildLlmRouteTest）。
     *
     * 优先级（高 → 低）：
     *  1. [explicit] —— 委派时显式点名（委派工具的 reasoning_effort）；
     *  2. [targetModelEffort] —— **换了模型**时，新模型所在档案的档位。档位是挂在模型上的旋钮，
     *     换模型就该跟着新模型走，而不是把上一个模型的强度硬塞给它；
     *  3. [parentEffort] —— 父窗口档案的档位。子 Agent 跑的是父窗口的活，强度该同源；
     *  4. [globalEffort] —— 全局 active 档案（父窗口没固化模型时的兜底）。
     *
     * 四条都过一遍 [com.mcp.llm.ReasoningEffort.normalizeStored]：脏配置（max / minimal / 空）
     * 在存储层就该收敛掉，但这条链路可能跨进程读旧值，收一次不会错。
     *
     * ⚠️ 它**不**回答「开不开思考」：那由父会话的深度思考开关决定（followMainThinking）。
     * 关着的时候这个返回值根本不会下发，所以这里不需要、也不该表达 false。
     */
    fun resolveChildReasoningEffort(
        explicit: String?,
        targetModelEffort: String?,
        parentEffort: String?,
        globalEffort: String?,
    ): String {
        val picked = explicit?.takeIf { it.isNotBlank() }
            ?: targetModelEffort?.takeIf { it.isNotBlank() }
            ?: parentEffort?.takeIf { it.isNotBlank() }
            ?: globalEffort
        return com.mcp.llm.ReasoningEffort.normalizeStored(picked)
    }
    
    /**
     * 一次委派可用的能力位（对齐 harness 的 SubagentCapabilities，types.ts:123-129）。
     *
     * harness 用它做**启动前校验**：请求了后端不支持的能力就直接拒绝，而不是跑到一半失败。
     * 本项目把校验放在工具层（delegateToAgentTool），免得白起一个子 Agent 再报「不支持」。
     */
    data class ChildCapabilities(
        /** 可指定子 Agent 的 LLM 路由。 */
        val agentOptions: Boolean,
        /** 可约束子 Agent 的返回结构（outputSchema）。 */
        val outputSchema: Boolean,
        /** 受委派深度上限约束。 */
        val depthLimit: Boolean = true,
    ) {
        companion object {
            /**
             * 当前后端的实际能力位。
             *
             * outputSchema 恒为 false：LLMConfig 只透传 response_format=json_object，
             * **不支持 json_schema**——能让模型输出 JSON，不等于能约束字段与类型。
             * 把它报成 true 就是给模型一个假的旋钮。
             */
            fun of(backend: BackendType): ChildCapabilities = ChildCapabilities(
                agentOptions = backend == BackendType.OPENAI,
                outputSchema = false,
            )
        }
    }
    