package com.mcp.core.prompt
    
    import com.mcp.core.llm.BackendType
    import com.mcp.core.llm.usesTextToolProtocol
    import com.mcp.toolbox.ToolProtocolStyle
    
    /**
     * 工具回执（focused repair）的方言选择：**后端优先**，会话协议风格次之。
     *
     * 为什么必须看后端：
     *  - **原生 function calling 后端**（OpenAI 兼容 / LiteRT / MNN）：模型发的是 `tools` 参数里的
     *    原生 tool_call，arguments 是 **JSON 对象**。旧行式口径（「冒号后写到行尾」「`<<< >>>` 定界块」）
     *    对它是**反向指导** —— 模型照着改只会再错一次（实测 OpenAI 会话里回执教「必须用 <<< >>> 定界块包裹」，
     *    而它下一个 tool_call 的 arguments 根本不是那个形状）。
     *    用 [ToolProtocolStyle.FUNCTION_CALLING] 而不是 JSON：JSON 那套教的是「在正文里写一个
     *    name/arguments 调用对象」，那个信封在原生后端里不存在。
     *  - **文本协议后端**（DeepSeek 逆向 / Web 自动化）：模型在正文里写调用，回执必须跟它学的**同一套**方言，
     *    否则它按错误语法自愈、多绕一轮。
     *
     * 判据与 [usesTextToolProtocol] 同源（设置页「工具调用协议风格」显隐用的就是它），别处不再各写一份。
     */
    fun toolRepairDialect(
        backend: BackendType,
        sessionStyle: PresetPromptOverride.ProtocolStyle,
    ): ToolProtocolStyle = when {
        usesTextToolProtocol(backend) -> when (sessionStyle) {
            PresetPromptOverride.ProtocolStyle.LINE -> ToolProtocolStyle.LINE
            PresetPromptOverride.ProtocolStyle.XML -> ToolProtocolStyle.XML
            PresetPromptOverride.ProtocolStyle.JSON -> ToolProtocolStyle.JSON
        }
        // 原生 function calling：arguments 是 JSON 对象，且没有正文信封。
        else -> ToolProtocolStyle.FUNCTION_CALLING
    }
    