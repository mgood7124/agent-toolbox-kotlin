package com.mcp.preset

import android.content.Context
import com.mcp.LogStore
import com.mcp.ToolPrefs
import com.mcp.composition.SessionToolboxes
import com.mcp.composition.ToolRuntime
import com.mcp.core.prompt.PresetPromptOverride
import com.mcp.deepseek.AuthPrefs
import com.mcp.ptc.PersistentShellRegistry
import com.mcp.ptc.RUN_CODE_TOOL
import com.mcp.toolbox.Toolbox

/**
 * 预设运行时：把「选中的预设」真正作用到会话上（工具集 / 系统提示词 / 能力接缝）。
 *
 * 这是 deepseek-harness 的 Preset/Profile 在基板上的落点：预设不再只是文案，
 * 而是一次**会话组合的切换动作**，分三步生效：
 *  1. **工具集**：白名单非空时，只把白名单内（且用户未禁用）的工具注册进 [Toolbox]，
 *     其余全部 unregister——LLM 看不到完整工具清单，也不会被无关工具干扰。
 *  2. **系统提示词**：`systemPromptOverride` 写入 [PresetPromptOverride]，
 *     由 [com.mcp.core.prompt.SystemPromptComposer] 在下次组包时**替换**默认长提示词。
 *  3. **能力接缝**：若白名单包含 `run_bash_persistent`，把 [com.mcp.Seams.Shell]
 *     换成持久实现（[PersistentShellRegistry.activate]）；否则切回一次性 PRoot。
 *
 * 所有切换都是**热切换**，不需要重启 App。
 */
object PresetRuntime {

    /** 当前会话生效的预设；null 表示全量模式。 */
    @Volatile
    var current: Preset? = null
        private set

    /** 应用启动调用一次：加载内置 + assets 预设，恢复上次选择。 */
    fun bootstrap(context: Context) {
        // 自定义人设持久化在 AuthPrefs，运行时快照在 core 的 PresetPromptOverride。
        // 冷启动必须把前者灌进后者，否则「上次设过的人设」在重启后失效，
        // 直到用户再进一次设置页（触发保存）才恢复——表现为设置时灵时不灵。
        val auth = AuthPrefs(context)
        // 当前生效人设档案（与运行模式预设解耦）：激活档案的五段提示词灌入运行时快照。
        // 迁移前的旧用户无档案，回落到旧单份键（仍由 AuthPrefs 兼容保留）。
        val activePersona = auth.getPersonaProfiles().firstOrNull { it.id == auth.getActivePersonaId() }
        PresetPromptOverride.setCustomPrompts(
            activePersona?.systemPrompt ?: auth.getCustomSystemPrompt(),
            activePersona?.agentMd ?: auth.getCustomAgentMd(),
            activePersona?.callStyle ?: auth.getCustomCallStyle(),
            activePersona?.toolList ?: auth.getCustomToolList(),
            activePersona?.toolParser ?: auth.getCustomToolParser(),
            // 用户追加上下文：跟着人设档案走，切档即换；没有档案时为 null → 不注入。
            userContext = activePersona?.userContext,
        )
        if (PresetManager.list().isEmpty()) {
            PresetManager.register(FULL)
            PresetManager.loadFromAssets(context)
        }
        PresetPrefs.selected(context)?.let { id ->
            current = PresetManager.get(id)
        }
    }

    /**
     * 切换预设并立即生效。
     *
     * @param runtime 已组装好的运行时（提供 toolbox 与完整工具目录）
     * @param persistPreference 是否把本次切换写入**全局用户偏好**（[PresetPrefs]）。
     *   只有「用户主动选择」才该为 true；「打开会话时把该会话的预设同步到运行时」必须为 false——
     *   否则打开任意会话都会顺带覆盖全局偏好，造成「选极简 → 打开完整模式旧会话 → 新建回落完整」。
     */
    fun select(context: Context, runtime: ToolRuntime, presetId: String?, persistPreference: Boolean = true): Preset? {
        val preset = presetId?.let { PresetManager.get(it) }
        current = preset
        if (persistPreference) PresetPrefs.select(context, preset?.id)
        // 关键：全局切预设**只更新默认值（current / 偏好 / 全局提示词兜底）**，
        // 不得回溯重建已存在会话的工具桶。否则切到「极简」会把一个 PTC 旧会话的桶从
        // 「被改过的 base」重新派生、run_code 被卸掉——表现为旧会话还在吐 code 却执行不了、
        // 模型工具清单变空、气泡无文本。每个会话的预设在创建/打开时已快照进 sessionPresetIds，
        // 已有会话保持冻结；新会话打开时由 bindSession 按其自身预设派生桶。
        apply(context, runtime, preset, rebuildSessions = false)
        return preset
    }

    /**
     * 用户**主动选择**的预设 id（持久化偏好，跨重启保持）。
     *
     * 与 [current] 的区别：[current] 是「当前会话生效的预设」，会被
     * [com.mcp.ChatBridge.applySessionPreset] 在打开任意会话时改写（用于会话级隔离）；
     * 本方法读的是用户偏好本身，**不受会话切换影响**。
     *
     * 新建会话必须用本方法取 presetId——否则「选了极简 → 中途打开过完整模式旧会话 →
     * 新建回落完整模式」：全局 current 被上一个会话覆盖，用户偏好丢失。
     *
     * @return 用户偏好 id；从未选择过返回 null（语义等价完整模式）。
     */
    fun userPreferredId(context: Context): String? = PresetPrefs.selected(context)

    /**
     * 把预设作用到运行时（不写持久化）。
     *
     * @param rebuildSessions 是否重建所有已存在会话的工具桶。全局切预设（[select]）必须传 false，
     *   否则会把旧会话从「被改过的 base」重新派生、破坏「切预设只影响新会话」的契约；
     *   冷启动 / 刷新工具等无会话场景保持默认 true。
     */
    fun apply(context: Context, runtime: ToolRuntime, preset: Preset?, rebuildSessions: Boolean = true) {
        applyToolFilter(context, runtime, preset, rebuildSessions)
        applyPromptOverride(context, preset)
        applyCapabilitySeam(preset)
    }

    // ── 1. 工具集过滤 ────────────────────────────────────────

    private fun applyToolFilter(
        context: Context,
        runtime: ToolRuntime,
        preset: Preset?,
        rebuildSessions: Boolean = true,
    ) {
        val toolbox = runtime.toolbox
        val beforeCount = toolbox.all().size
        // 先清空，再按「ToolPrefs ∩ 预设白名单」重扫。
        // 注意：技能脚本工具（skill_<技能>_<脚本>）由 SkillManager 直接注册进 toolbox、
        // 不在 catalog 里，清空后必须显式补回——否则每次切预设都会把技能工具弄丢。
        toolbox.all().toList().forEach { toolbox.unregister(it.name) }
        // 切预设时的重扫同样要过**后端能力**门控：切到弱协议后端后，
        // 若只按ToolPrefs ∩ 预设 白名单注册，委派工具会被重新注册进去 ——
        // 启动时那道门控就被绕过了。判据与ToolRuntime 构造时同一份（AgentCapability）。
        val agentCapable = com.mcp.core.llm.AgentCapability.supportsSubagent(
            com.mcp.deepseek.AuthPrefs(context).getBackend(),
        )
        runtime.catalog.all().forEach { def ->
            if (!agentCapable && com.mcp.core.llm.AgentCapability.isSubagentTool(def.name)) return@forEach
            val enabled = ToolPrefs.isEnabled(context, def.name) && (preset?.allows(def.name) ?: true)
            if (enabled) toolbox.register(def)
        }
        // PTC 预设下：程序仍需能调起白名单工具，但模型「直接」可见的只有 run_code（呈现折叠）。
        // 因此需要把 run_code 注册进 toolbox（程序入口），其余工具仅作为「程序内可见」存在。
        if (preset?.ptc == true) {
            runtime.catalog.get(RUN_CODE_TOOL)?.let { toolbox.register(it) }
        }
        // 框架级 Agent 控制工具：`agent_complete` / `agent_progress` 不受**预设白名单**与
        // 用户偏好过滤（白名单约束的是「这个 Agent 能用哪些业务工具」，不该把终止协议挡掉）。
        //
        // 但**仍受后端能力门控**：不支持委派的后端下起不了子 Agent，也就没人调这两个——
        // 无条件注册它们等于给模型一个必然调不通的工具。判据与上面的重扫同一份。
        //
        // ⚠️ 别再把这里的门控去掉：子 Agent 在 run_code 里 `tools.agent_complete(...)`
        // 依赖它已注册，少注册就是 undefined → TypeError → 那个子 Agent 永远无法结束
        // （真机实测：run_code 里调不通）。支持委派的后端上它必须注册。
        if (agentCapable) {
            for (agentControl in AGENT_CONTROL_TOOLS) {
                runtime.catalog.get(agentControl)?.let { toolbox.register(it) }
            }
        }
        // 全量模式下补回技能脚本工具；极简/PTC 模式刻意不补（技能工具不在其白名单内）。
        if (preset == null || !preset.isRestricted) runtime.rescanSkills()
        // 补回远程 MCP 工具（纯内存，不联网）：上面的 unregister 清空了 toolbox，
        // 这里从注册表缓存按「ToolPrefs ∩ 新预设白名单」重新注册。
        runtime.remoteRegistry.reregisterFromCache()
        // 补回**插件工具**（同样纯内存，不重扫目录、不碰钩子）。
        // 少这一行 = 每次应用预设都把插件工具从 Toolbox 里抹掉：账上还在（list_plugins
        // 照样报「已注册 N 个」），模型却调不到（PTC 下 tools.xxx undefined）。
        // 顺序要在 catalog 之后：同名时内置工具先占位，插件不静默覆盖它。
        runCatching { runtime.pluginRegistry.reregisterAll() }
            .onFailure { e -> LogStore.w("PLUGIN", "补回插件工具失败: " + e.message) }
        val afterCount = toolbox.all().size
        val toolNames = toolbox.all().map { it.name }.joinToString(", ")
        // base 变了，所有会话桶按各自白名单跟随重建（否则新装技能 / 新增 MCP 工具在已有会话里看不到）。
        // 但全局切预设（rebuildSessions=false）时必须跳过——那一步要冻结旧会话、只让新会话继承新预设，
        // 见 [select]。其它入口（冷启动 / 刷新工具 / 技能重扫）保持默认 true。
        if (rebuildSessions) SessionToolboxes.rebuildAll()
        LogStore.i("PRESET", "applyToolFilter: preset=${preset?.id} before=$beforeCount after=$afterCount rebuildSessions=$rebuildSessions tools=[$toolNames]")
    }

    // ── 2. 系统提示词 ────────────────────────────────────────

    /**
         * 解析实际使用的协议风格。
         *
         * 优先级（高 → 低）：
         *  1. **用户偏好**：用户在设置页显式选的 LINE 或 XML（空串=跟随预设）。
         *     只对文本协议后端（DeepSeek 逆向 / Web 自动化）有意义。
         *  2. **预设声明**：Preset.protocolStyle。
         *
         * 历史：曾有「受限预设（极简）强制 XML」这条最高优先级。现已移除——
         * 极简的 systemPromptOverride 并不含协议说明，调用格式由 SystemPromptComposer
         * 按 protocolStyle 临时追加（xmlProtocolGuide / lineProtocolGuide），
         * 切换协议时追加段跟着换，不存在「提示词写死 XML」的自相矛盾。
         * 保留该特判的实际效果是「极简无法被用户切成行式」，与「协议风格正交于预设」
         * 的设计相悖（PTC 能切、极简不能切，判据不一致）。
         */
        private fun resolveProtocolStyle(context: Context, preset: Preset?): PresetPromptOverride.ProtocolStyle {
            // 用户偏好覆盖（空串=未选，落到预设声明）
            when (AuthPrefs(context).getProtocolStylePref()) {
                "xml" -> return PresetPromptOverride.ProtocolStyle.XML
                "json" -> return PresetPromptOverride.ProtocolStyle.JSON
                "line" -> return PresetPromptOverride.ProtocolStyle.LINE
            }
            // 跟随预设：xml / json 各自对应一套调用格式，其余（含未知取值）回落行式
            return when {
                preset?.xmlProtocol == true -> PresetPromptOverride.ProtocolStyle.XML
                preset?.jsonProtocol == true -> PresetPromptOverride.ProtocolStyle.JSON
                else -> PresetPromptOverride.ProtocolStyle.LINE
            }
        }
    
        private fun applyPromptOverride(context: Context, preset: Preset?) {
        PresetPromptOverride.setFields(promptSnapshot(context, preset))
    }

    /**
     * 算出某预设对应的提示词覆盖快照（**纯函数**，不写任何全局状态）。
     *
     * 抽出来是为了让会话级绑定复用同一套规则：全局切换写 [PresetPromptOverride.set]，
     * 会话级绑定写 [PresetPromptOverride.setForSession]，两者算出的值必须一致，
     * 否则「同一预设在不同会话里提示词不同」这种 bug 会极难查。
     */
    private fun promptSnapshot(
        context: Context,
        preset: Preset?,
    ): PresetPromptOverride.Snapshot = PresetPromptOverride.Snapshot(
        current = preset?.systemPromptOverride,
        complete = preset?.complete ?: false,
        protocolStyle = resolveProtocolStyle(context, preset),
        // 受限预设（极简模式）的技能工具未注册，提示词里也不能注入技能清单。
        restricted = preset?.isRestricted ?: false,
        // 设置页自定义文本是全局的：切预设 / 绑定会话时必须原样带过去，
        // 否则新快照会把用户写的人设悄悄清掉（表现为「切一次预设自定义就没了」）。
        customSystemPrompt = PresetPromptOverride.customSystemPrompt,
        customAgentMd = PresetPromptOverride.customAgentMd,
        customCallStyle = PresetPromptOverride.customCallStyle,
        customToolList = PresetPromptOverride.customToolList,
        customToolParser = PresetPromptOverride.customToolParser,
        // 极简模式硬屏蔽 identity / 技能 / MCP 三段，判据收口在 core 的 promptSectionFlags。
        bare = preset?.bare ?: false,
    )


    /**
     * sid -> 会话级预设 id（"" = 显式全量）。
     *
     * 为什么要按会话存：`current` 是进程级单值，多会话并发时 B 切预设会把 A 的
     * 组包与工具白名单一起换掉。按 sid 存之后，各会话的提示词 / 工具集互不影响；
     * [current] 保留为**无会话场景**（微信渠道、工具页手动执行、新建会话未指定时）的默认值。
     */
    private val sessionPresetIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun keyOf(sessionId: String?): String = sessionId?.takeIf { it.isNotBlank() } ?: ""

    /**
     * 本会话**自己登记**的预设 id（不回落全局）。
     *
     * 与 [presetFor] 的区别就是这个「不回落」：
     * - `presetFor(sid)` 是「本会话实际生效什么」——查不到就回落到全局 current，
     *   这对**运行时读取**是对的（渠道 / 无会话场景也要有个预设）；
     * - 本函数是「本会话登记过什么」——没登记就返回 null。
     *
     * 判「要不要重新绑定」必须用后者。用前者会得到一个假阳性：会话还没登记，
     * presetFor 却回落到全局恰好等于目标，于是短路掉绑定，会话永远不登记，
     * 从此跟着全局 current 漂。
     */
    fun sessionPresetIdOf(sessionId: String?): String? = sessionPresetIds[keyOf(sessionId)]

    /** 该会话生效的预设：会话级记录优先，缺省回退全局 [current]。 */
    fun presetFor(sessionId: String?): Preset? {
        val id = sessionPresetIds[keyOf(sessionId)] ?: return current
        return if (id.isEmpty()) null else PresetManager.get(id)
    }

    /** 组包用的提示词覆盖快照（会话级优先）。 */
    fun overrideFor(sessionId: String?): com.mcp.core.prompt.PresetPromptOverride.Snapshot =
        com.mcp.core.prompt.PresetPromptOverride.snapshotFor(sessionId)

    /**
     * 绑定会话预设：只影响该会话（工具集 + 提示词快照），**不改写全局用户偏好**。
     *
     * @return 该会话生效的预设；presetId 为空表示回到全量模式。
     */
    fun bindSession(
        context: Context,
        runtime: ToolRuntime,
        sessionId: String?,
        presetId: String?,
    ): Preset? {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return select(context, runtime, presetId)
        val preset = presetId?.let { PresetManager.get(it) }
        sessionPresetIds[sid] = presetId ?: ""
        // 提示词：只写本会话快照，**不动全局 current**（否则污染其它会话与无会话渠道）。
        PresetPromptOverride.setForSession(sid, promptSnapshot(context, preset))
        // 工具集：只重建本会话的桶，不动其它会话，也不改 base（base 仍是全量来源）。
        SessionToolboxes.rebuild(sid)
        if (preset?.allows(RUN_CODE_TOOL) == true) PersistentShellRegistry.activate()
        return preset
    }

    /** 会话关闭 / 销毁时清理会话级状态（预设、提示词快照、工具桶、持久 shell）。 */
    fun clearSession(sessionId: String?) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        sessionPresetIds.remove(sid)
        com.mcp.core.prompt.PresetPromptOverride.clearSession(sid)
        SessionToolboxes.drop(sid)
    }

    /**
     * 指定会话预设是否为 PTC 模式（按 presetId 判定，不再读进程级全局状态）。
     * 传入 null 时回退到当前生效预设（兼容旧会话未持久化 presetId 的情况）。
     */
    fun isPtc(presetId: String?): Boolean {
        val id = presetId?.takeIf { it.isNotBlank() } ?: current?.id
        return id?.let { PresetManager.get(it)?.ptc } ?: false
    }

    /**
     * 指定会话预设是否允许**常规**上下文压缩（按压力阈值触发的那类）。
     *
     * `compaction:false` 的预设（极简）不压：缩短会话、避免摘要替换丢掉状态。
     * 溢出自救（provider 已报窗口溢出后的强制缩减）不经此判定——那是最后手段。
     * 传入 null 时回退到当前生效预设（兼容旧会话未持久化 presetId 的情况）。
     */
    fun isCompactionEnabled(presetId: String?): Boolean {
        val id = presetId?.takeIf { it.isNotBlank() } ?: current?.id
        return id?.let { PresetManager.get(it)?.compaction } ?: true
    }

    // ── 2b. PTC 呈现折叠 ─────────────────────────────────────
    // 说明：PTC 的 SDK 段 / 折叠规则不再在这里生成全局快照——改为按请求从会话预设派生
    // （见 core 的 ptcRequestContext + SystemPromptComposer 的 ptc 参数），
    // 因此工具集变化无需 refresh，也不会出现「SDK 快照过期」与跨会话串味。

    // ── 3. 能力接缝 ──────────────────────────────────────────

    private fun applyCapabilitySeam(preset: Preset?) {
        val wantsPersistent = preset?.allowedTools?.contains(PERSISTENT_BASH_TOOL) == true
        if (wantsPersistent) PersistentShellRegistry.activate()
        else PersistentShellRegistry.deactivate()
    }

    /** 极简模式的标志性工具名。 */
    const val PERSISTENT_BASH_TOOL = "run_bash_persistent"

    /**
     * 框架级 Agent 控制工具：子 Agent 工作流的终止/进度协议，**无条件注册**、
     * 不受预设白名单与用户偏好过滤（见 [applyToolFilter]）。
     *
     * 与 [com.mcp.core.prompt.PTC_DIRECT_ALLOWED] 保持一致：这两个工具在 PTC 下
     * 也允许模型直调（豁免折叠），并额外保证程序内 `tools.agent_complete(...)` 可用。
     */
    val AGENT_CONTROL_TOOLS = listOf("agent_complete", "agent_progress")

    /** 全量模式：空白名单 = 全部工具。 */
    val FULL = Preset(
        id = "full",
        name = "完整模式",
        description = "全部工具可用，沿用默认系统提示词。"
    )
}

/** 选中的预设 id 持久化（跨重启保持，跟随 AuthPrefs 加密存储）。 */
object PresetPrefs {
    fun select(context: Context, id: String?) {
        val authPrefs = AuthPrefs(context)
        if (id == null) authPrefs.clearPreset()
        else authPrefs.savePreset(id)
    }

    fun selected(context: Context): String? = AuthPrefs(context).getPreset()
}

/** 便捷：当前预设是否允许某工具（PTC 桥等处复用）。 */
fun presetAllows(toolName: String): Boolean = PresetRuntime.current?.allows(toolName) ?: true
