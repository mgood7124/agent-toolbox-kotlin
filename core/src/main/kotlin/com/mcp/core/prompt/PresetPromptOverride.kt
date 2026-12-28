package com.mcp.core.prompt

/**
 * 当前会话预设的系统提示词覆盖（极简 / PTC 等）。
 *
 * 放在 core 而不是 app：`SystemPromptComposer` 在 core，渠道接入（微信等）也复用它，
 * 覆盖必须对**所有**入口一致生效。字段说明：
 *
 *  - [Snapshot.current]：预设级覆盖文本；null 即恢复默认长提示词（先看设置页自定义文本，
 *    再看 [com.mcp.core.prompt.SystemPromptComposer] 的 `system_prompt.txt` 模板）。
 *  - [Snapshot.complete]：`true` 表示「完整替换」——不追加 identity、待办、操作记录。
 *  - [Snapshot.protocolStyle]：工具调用的协议风格。默认 LINE；XML 是 DSML 标签；
 *    JSON 为第三套（模型输出 name+arguments 的 JSON 对象/数组）。
 *    解析层对这几套都认（另有简化标签兜底），本字段只决定提示词层教模型用哪套，
 *    **不是互斥开关**，也不与任何预设绑定。
 *  - [Snapshot.restricted]：当前预设是否对工具集做白名单限制（allowedTools 非空）。
 *    受限预设的技能工具**未被注册**，因此提示词里也不能注入技能清单。
 *  - [Snapshot.customSystemPrompt] / [Snapshot.customAgentMd]：设置页里的**全局自定义文本**，
 *    与预设正交。空白表示回退 assets 模板；切换预设 / reset 都不该把它们清掉。
 *  - [Snapshot.bare]：极简模式硬开关。true 时 system 只允许「系统提示词 + 协议指南 +
 *    工具清单」，**硬屏蔽** Agent.md / 技能清单 / MCP 清单。
 *    为什么不用 `complete` 或 `restricted` 兜：那两个是「要不要追加默认段」「工具白名单」，
 *    MCP 清单此前只靠 provider 自觉返回空串（软屏蔽），极简要的是可验证的硬边界。
 *
 * 均由 app 侧 `com.mcp.preset.PresetRuntime.applyPromptOverride` 同步写入；
 * 自定义文本另由设置页调用 [setCustomPrompts] 写入。
 */
object PresetPromptOverride {

    /**
     * 工具调用协议风格。
     *
     * LINE：中文四行协议（四个标签独占行，参数写进「数据」标签的 JSON 对象）。
     * XML：DSML 标签（标签之间原样保留）。
     * JSON：模型输出 {"name":...,"arguments":{...}} 对象或对象数组，值按 JSON 类型写。
     */
    enum class ProtocolStyle { LINE, XML, JSON }

    /**
     * 覆盖值的**不可变快照**：组包时按参数传下去，而不是在组包内部反查全局单值。
     *
     * 为什么要快照：多会话并发时两个会话可能用不同预设（一个极简、一个 PTC），
     * 组包发生在各自的协程里，读同一个 `@Volatile` 全局值会拿到「最后一次切换」的预设——
     * 表现为 A 会话突然收到极简提示词、工具清单也变了。
     */
    data class Snapshot(
        val current: String?,
        val complete: Boolean,
        val protocolStyle: ProtocolStyle,
        val restricted: Boolean,
        /** 设置页自定义的系统提示词；空白表示回退预设覆盖或 assets 模板。 */
        val customSystemPrompt: String? = null,
        /** 设置页自定义的 Agent.md；空白表示回退 assets/Agent.md。 */
        val customAgentMd: String? = null,
        /**
         * 设置页自定义的「调用方式」说明（纯文本）。
         * 非空时**整体替换**自动生成的协议指南（line/xml/json 三选一的指南）。
         * 空白则回落到按 [protocolStyle] 生成的指南。供用户写自己的工具调用格式说明。
         */
        val customCallStyle: String? = null,
        /**
         * 设置页自定义的「工具列表形式」（纯文本）。
         * 非空时**整体替换**由 `com.mcp.toolbox.ToolCompiler.toProtocolTools` 生成的工具清单段。
         * 由用户自行维护工具名与参数（适合写「墨砚四宝」这类结构化工具说明）。
         * 空白则回落到自动生成的工具清单。
         */
        val customToolList: String? = null,
        /**
         * 设置页自定义的「工具解析器」**解析模板**（占位符样板 / `regex:` 正则，纯文本）。
         * 定义系统怎样从模型输出里抠出工具名与参数；合法模板会优先参与运行时解析，
         * 未命中 / 非法则回落内置四套解析。模板同时用于生成给模型看的调用格式说明。
         * 工具结果格式段（返回侧）不受本字段影响，仍按 [protocolStyle] 生成。
         * 旧档案里的自然语言「工具结果格式」说明判为非模板，按旧语义整体替换结果段。
         * 与 [customCallStyle] / [customToolList] 同源：仅在文本协议后端（DeepSeek/Web）生效。
         */
        val customToolParser: String? = null,
        /**
         * 用户追加上下文（人设档案的 `userContext`）：原样追加进稳定 system 末尾。
         *
         * 与 [customSystemPrompt] 的区别：那个是「替换总纲」，这个是「额外补充」。
         * 空白 = 不注入，不产生任何字节。
         */
        val customUserContext: String? = null,
        /** 极简模式：硬屏蔽 identity / 技能清单 / MCP 清单。 */
        val bare: Boolean = false,
    )

    @Volatile var current: String? = null
        private set
    @Volatile var complete: Boolean = false
        private set
    @Volatile var protocolStyle: ProtocolStyle = ProtocolStyle.LINE
        private set
    @Volatile var restricted: Boolean = false
        private set
    /** 当前全局预设的 bare（用户主动切预设时由 [setFields] 写入）。 */
    @Volatile var bare: Boolean = false
        private set

    /** 设置页全局自定义文本（不属于预设，切预设 / reset 都不清空）。 */
    @Volatile var customSystemPrompt: String? = null
        private set
    @Volatile var customAgentMd: String? = null
        private set
    /** 设置页全局自定义「调用方式」说明（不属于预设）。 */
    @Volatile var customCallStyle: String? = null
        private set
    /** 设置页全局自定义「工具列表形式」（不属于预设）。 */
    @Volatile var customToolList: String? = null
        private set
    /** 设置页全局自定义「工具解析器」解析模板（不属于预设）；解析层直接读此值。 */
    @Volatile var customToolParser: String? = null
        private set
    /**
     * 用户追加上下文（人设档案的 `userContext`）。
     *
     * 与 custom* 一样是**全局人设**，不属于任何预设：切预设 / reset 都不该清掉它。
     * 由 [setCustomPrompts] 写入，[Snapshot] 带下去。
     */
    @Volatile var customUserContext: String? = null
        private set

    fun set(
        current: String?,
        complete: Boolean,
        protocolStyle: ProtocolStyle = ProtocolStyle.LINE,
        restricted: Boolean = false,
        bare: Boolean = false,
    ) {
        this.current = current
        this.complete = complete
        this.protocolStyle = protocolStyle
        this.restricted = restricted
        this.bare = bare
    }

    fun reset() = set(null, false)

    /** 用快照一次性写入全局值（全局切换与会话切换共用同一份计算结果）。 */
    fun setFields(snapshot: Snapshot) = set(
        snapshot.current, snapshot.complete, snapshot.protocolStyle, snapshot.restricted, snapshot.bare
    )
    // ⚠️ custom* **不在这里写回**：它们是全局人设，只由设置页的 [setCustomPrompts] 管理。
    // 调用方构造 Snapshot 时若没带这两个字段（默认 null），写回就会把用户设的人设悄悄清掉。

    /**
     * 当前全局值快照（无会话覆盖时用）。
     *
     * bare 必须随全局预设一起走：用户主动 `select` 切到极简时写的是全局值，
     * 若 snapshot() 恒给 false，`snapshotFor(sid)` 回退全局就会拿到 bare=false，
     * 极简的硬屏蔽静默失效。
     */
    fun snapshot(): Snapshot = Snapshot(
        current, complete, protocolStyle, restricted,
        customSystemPrompt, customAgentMd, customCallStyle, customToolList, customToolParser,
        customUserContext, bare,
    )

    /**
     * 设置页保存自定义提示词时调用：写全局值，并**同步刷新所有会话快照**。
     *
     * 否则已绑定过预设的会话仍持着旧快照，表现为「设置里改了、旧会话没变」。
     * 自定义文本是全局的（不随会话变化），因此刷新不会造成会话间串味。
     */
    /**
     * 设置页保存自定义提示词时调用：写全局值，并**同步刷新所有会话快照**。
     *
     * 否则已绑定过预设的会话仍持着旧快照，表现为「设置里改了、旧会话没变」。
     * 自定义文本是全局的（不随会话变化），因此刷新不会造成会话间串味。
     *
     * @param callStyle   自定义「调用方式」说明；null/空白回落到按协议风格生成的指南。
     * @param toolList   自定义「工具列表形式」；null/空白回落到自动生成的工具清单。
     * @param toolParser 自定义「工具解析器」解析模板；null/空白或非法模板回落内置四套解析。
     */
    fun setCustomPrompts(
        systemPrompt: String?,
        agentMd: String?,
        callStyle: String?,
        toolList: String?,
        toolParser: String? = null,
        /** 用户追加上下文；null/空白 = 不注入。放在末尾且有默认值，既有调用点不受影响。 */
        userContext: String? = null,
    ) {
        customSystemPrompt = systemPrompt
        customAgentMd = agentMd
        customCallStyle = callStyle
        customToolList = toolList
        customToolParser = toolParser
        customUserContext = userContext
        for (key in perSession.keys()) {
            perSession[key]?.let { old ->
                perSession[key] = old.copy(
                    customSystemPrompt = systemPrompt,
                    customAgentMd = agentMd,
                    customCallStyle = callStyle,
                    customToolList = toolList,
                    customToolParser = toolParser,
                    customUserContext = userContext,
                )
            }
        }
    }

    /** sid -> 该会话的覆盖快照（会话级预设的组包依据）。 */
    private val perSession = java.util.concurrent.ConcurrentHashMap<String, Snapshot>()

    private fun keyOf(sessionId: String?): String = sessionId?.takeIf { it.isNotBlank() } ?: ""

    /** 记录某会话的覆盖快照（会话切预设时调用）。 */
    fun setForSession(sessionId: String?, value: Snapshot) {
        perSession[keyOf(sessionId)] = value
    }

    /** 取某会话的覆盖快照；无会话记录时回退全局值（微信渠道 / 工具页等无会话场景）。 */
    fun snapshotFor(sessionId: String?): Snapshot = perSession[keyOf(sessionId)] ?: snapshot()

    /** 会话关闭 / 销毁时清理，避免 sid 复用后读到别的会话的旧预设。 */
    fun clearSession(sessionId: String?) {
        perSession.remove(keyOf(sessionId))
    }
}
