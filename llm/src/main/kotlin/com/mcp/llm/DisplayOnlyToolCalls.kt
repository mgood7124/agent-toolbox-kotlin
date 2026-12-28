package com.mcp.llm
    
    /**
     * 「只给界面看的伪工具调用」的识别规则。
     *
     * 后台任务 / 子 Agent 的结算卡片，在本地历史里被存成一条
     * `assistant(tool_calls) + tool(result)` 的记录 —— 因为前端就是按工具卡片渲染的。
     * 但那个名字（agent_notice）**从来不是一个真工具**，工具清单里没有它。
     *
     * 于是模型在历史里看到一个"叫做 agent_notice 的工具"，自然会想再调一次：
     * 真去调了，PTC 以「工具不存在」拒掉，它再换方式试，白绕好几轮。
     * 实测对话里已经出现过这种自激（模型反复尝试调用 agent_notice）。
     *
     * 出站前把这一对转成**普通文本消息**：内容照样给模型看（任务结果不能丢），
     * 但不再冒充工具调用 —— 模型就不会以为自己有个叫 agent_notice 的工具可用。
     *
     * 判据只认 id 前缀：伪造卡片的 id 由 ChatBridge 生成，恒以 [ID_PREFIX] 开头，
     * 真实工具的 id 由上游分配（chatcmpl-tool-xxx 等），不会撞。
     */
    object DisplayOnlyToolCalls {
    
        /** 伪造卡片的 call_id 前缀（与 ChatBridge 生成处一致）。 */
        const val ID_PREFIX = "agent-notice-"
    
        /** 这条工具调用 / 工具结果是否只是界面卡片，而不是真的跑过工具。 */
        fun isDisplayOnly(callId: String?): Boolean =
            callId != null && callId.startsWith(ID_PREFIX)
    
        /**
         * 把一条「卡片结果」渲染成给模型看的正文。
         *
         * 明确标注来源，避免模型把它当成用户说的话 —— 它确实是系统注入的环境事实。
         */
        fun asNoticeText(output: String?): String {
            val body = (output ?: "").trim()
            return if (body.isEmpty()) "" else "[后台回执] " + body
        }
    }
    