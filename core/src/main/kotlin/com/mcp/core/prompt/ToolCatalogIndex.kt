package com.mcp.core.prompt

import com.mcp.core.tool.ToolGroups
import com.mcp.core.tool.stableToolText
import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ToolDef

/**
 * SDK 段的**工具分层**与按需目录。
 *
 * 背景（2026-10 实测）：PTC 会话里可见工具有 295 个（内置 118 + 技能脚本 177，
 * rea-skill 一家 130 个），把它们的签名逐条平铺要 **58 KB 提示词**，其中技能脚本占 53%。
 * 而这些工具绝大多数**单次会话根本用不到**——用逆向工程的会话不该看到 130 条 rea 子命令的签名。
 *
 * 做法：只平铺「核心工具」（判定见 [ToolGroups.isEagerForPrompt]），其余收进一段目录索引，
 * 模型按需用 `tools.tool_catalog({ group | tool | query })` 取完整签名。
 * 分组依据与工具页 UI 共用 [ToolGroups]，因此「用户看到的分组」与「模型看到的分层」不会漂移。
 *
 * 不改成「每个技能一个入口」的理由：那要动 SkillManager 的注册粒度，且 `skill_info` 已经有完整的
 * 脚本清单，重复造一层只会多一处事实源；这里只改**呈现**，不改注册与调用路径。
 */
object ToolCatalogIndex {

    /** 目录工具名（注册在 :app，由 ToolRuntime 接线）。 */
    const val CATALOG_TOOL = "tool_catalog"

    /**
     * SDK 段里「只平铺签名」的工具（排除入口工具与直调豁免工具）。
     *
     * 排除条件与 [renderToolsSdkJs] 原实现保持一致：run_code 是入口本身，
     * agent_complete/agent_progress 是终止协议、必须直调，教模型包进 run_code 会走内层 dispatch。
     */
    fun eagerTools(tools: List<ToolDef>): List<ToolDef> = tools.filter { t ->
        t.name != PTC_ENTRY_TOOL &&
            t.name !in PTC_DIRECT_ALLOWED &&
            ToolGroups.isEagerForPrompt(t.name)
        // 按名字排序：这一段会整体进 system（SDK 段），而传入的 `tools` 是工具桶的
        // LinkedHashMap 插入序 —— 技能重扫 / MCP 上下线都会改它。顺序一变，
        // SDK 段随之后移一个字节，后面几万 token 全部失去缓存，且没有任何功能症状。
    }.sortedBy { it.name }

    /** 只出现在目录索引里的工具（= 可见工具 − 核心工具）。 */
    fun deferredTools(tools: List<ToolDef>): List<ToolDef> = tools.filter { t ->
        t.name != PTC_ENTRY_TOOL &&
            t.name !in PTC_DIRECT_ALLOWED &&
            !ToolGroups.isEagerForPrompt(t.name)
    }.sortedBy { it.name }

    /**
     * 渲染「按需目录」段：按组列出未平铺的工具名 + 一句话用途，并给出三种取签名的写法。
     *
     * 只列**工具名与短描述**、不列参数表——参数表的唯一事实源是 [renderToolSignature]，
     * 在这里抄一遍就等于给「签名与实现漂移」留了一个新的发生点（AGENTS.md §1.2）。
     *
     * @param tools 本会话可见工具全集。
     * @param language 签名渲染语言（与 SDK 段保持一致）。
     * @return 目录段文本；没有待展开工具时返回空串（此时不注入标题，避免留一个空壳）。
     */
    fun renderDeferredIndex(tools: List<ToolDef>, language: PtcSdkLanguage): String {
        val deferred = deferredTools(tools)
        if (deferred.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("\n")
        sb.append("#### 按需工具目录（未在上方平铺签名）\n\n")
        sb.append("下列工具当前可用，但**签名未在上方列出**。调用前先取签名，再照签名传参：\n\n")
        if (language == PtcSdkLanguage.JAVASCRIPT) {
            sb.append("    const sig = tools.tool_catalog({ group: \"browser\" });        // 按组取全量签名\n")
            sb.append("    const sig = tools.tool_catalog({ tool: \"browser_act\" });     // 按工具名取单个\n")
            sb.append("    const sig = tools.tool_catalog({ query: \"samba\" });           // 按关键词搜（搜名称与描述）\n\n")
        } else {
            sb.append("    sig = tools.tool_catalog(group=\"browser\")        # 按组取全量签名\n")
            sb.append("    sig = tools.tool_catalog(tool=\"browser_act\")     # 按工具名取单个\n")
            sb.append("    sig = tools.tool_catalog(query=\"samba\")           # 按关键词搜（搜名称与描述）\n\n")
        }
        sb.append("不取签名就凭印象传参是本模式最主要的失败原因：参数名错会直接抛 ToolCallError。\n\n")

        // 按组聚类输出。groupOf 已经保证不丢工具（兜底 other），故这里不会出现「目录里没有它」。
        // 组内成员按名字、组之间按组 id 排序：`deferred` 的顺序来自工具桶插入序，
        // 不排的话同一份工具集在两次请求里能渲染出两种字节（技能重扫 / MCP 探测抖动都会触发），
        // 而这一段在 system 里 —— 缓存从它开始整个断掉。
        val byGroup = LinkedHashMap<String, MutableList<ToolDef>>()
        for (t in deferred) {
            byGroup.getOrPut(promptGroupIdOf(t.name)) { mutableListOf() }.add(t)
        }
        val groupIds = byGroup.keys.sorted()
        for (gid in groupIds) {
            val items = byGroup.getValue(gid).sortedBy { it.name }
            sb.append("- **").append(groupLabel(gid)).append("**（")
                .append(items.size).append(" 个）：")
            sb.append(items.joinToString("、") { it.name })
            sb.append('\n')
        }
        sb.append('\n')
        sb.append("以上是名称索引；用 `tools.tool_catalog({ group: \"")
            .append(groupIds.first())
            .append("\" })` 之类的调用取回该组完整签名（含参数名与描述）。")
        return sb.toString()
    }

    /**
     * 渲染**单个**工具的完整签名行（`tools.xxx({ a: string, b?: int }) -> string`）。
     *
     * SDK 段与 `tool_catalog` 共用这一个函数：模型无论从哪条路拿到签名，看到的格式与措辞完全一致。
     */
    fun renderToolSignature(t: ToolDef, language: PtcSdkLanguage): String {
        val sb = StringBuilder()
        if (language == PtcSdkLanguage.JAVASCRIPT) {
            val sig = t.parameters.values.joinToString(", ") { p ->
                val ph = jsPlaceholderOf(p.type)
                if (p.required) p.name + ": " + ph else p.name + "?: " + ph
            }
            sb.append("`tools.").append(t.name).append("({ ").append(sig).append(" }) -> string`")
        } else {
            val sig = t.parameters.values.joinToString(", ") { p ->
                val ty = pyTypeOf(p.type)
                if (p.required) p.name + ": " + ty else p.name + ": " + ty + " = " + defaultReprOf(p)
            }
            sb.append("`tools.").append(t.name).append("(").append(sig).append(") -> str`")
        }
        if (t.description.isNotBlank()) {
            // 这段会进稳定 system：描述里的日期/时刻必须与 tools 参数走同一套遮罩，
            // 否则 renderToolsSdk 的直接调用方（或未来调用点）会漏掉。
            sb.append(" — ").append(stableToolText(t.description).replace('\n', ' ').trim())
        }
        return sb.toString()
    }

    /**
     * `tool_catalog` 的检索实现：三种入口互斥（group / tool / query），都不给则返回用法说明。
     *
     * 互斥而非叠加：叠加会让「取一组」的结果里再被 name 过滤一次，模型拿到的签名条数与预期不符，
     且失败时无从判断是自己写错了哪个条件。
     *
     * @return 面向模型的纯文本结果（找不到时明确说明，并列出可用的组 id 与近似名）。
     */
    fun lookup(
        tools: List<ToolDef>,
        language: PtcSdkLanguage,
        group: String? = null,
        tool: String? = null,
        query: String? = null,
    ): String {
        val visible = tools.filter { it.name != PTC_ENTRY_TOOL }
        val picked: List<ToolDef>
        val what: String
        when {
            !group.isNullOrBlank() -> {
                val gid = group.trim()
                picked = visible.filter { promptGroupIdOf(it.name) == gid }
                what = "组 " + gid
            }
            !tool.isNullOrBlank() -> {
                val name = tool.trim()
                picked = visible.filter { it.name == name }
                what = "工具 " + name
                if (picked.isEmpty()) {
                    // 精确名没命中时给最近似名：模型最容易犯的错是凭印象拼出近似名（如省掉前缀复数）。
                    val near = visible.filter { it.name.contains(name) || name.contains(it.name) }
                        .map { it.name }.take(8)
                    return buildString {
                        appendLine("没有名为 " + name + " 的工具。可用工具名里包含它的有：")
                        if (near.isEmpty()) appendLine("（无）——用 tools.tool_catalog({ query: \"" + name + "\" }) 按关键词搜，或 tools.tool_catalog() 看全量目录。")
                        else appendLine(near.joinToString("、"))
                    }.trim()
                }
            }
            !query.isNullOrBlank() -> {
                val q = query.trim().lowercase()
                picked = visible.filter {
                    it.name.lowercase().contains(q) || it.description.lowercase().contains(q)
                }
                what = "关键词 " + query.trim()
            }
            else -> return usage(tools)
        }

        if (picked.isEmpty()) {
            return "组/关键词「$what」下没有匹配的工具。可用组 id：" +
                availableGroupIds(tools).joinToString("、") +
                "。用 tools.tool_catalog({ query: \"...\" }) 按关键词搜。"
        }
        return buildString {
            appendLine("匹配 $what，共 ${picked.size} 个工具的完整签名：")
            for (t in picked) appendLine("- " + renderToolSignature(t, language))
            append("\n以上签名可直接照抄传参（同步返回字符串；失败抛 ToolCallError，可 try/catch）。")
        }.trim()
    }

    /**
     * 无参数时的用法说明。
     *
     * 单列一个 [usage] 而不是并入 [lookup]：工具描述（注册在 :app）里拿不到「本会话有哪些组」，
     * 而组 id 是会随工具开关变化的会话级事实，写死在描述里就会与实际漂移。
     */
    fun usage(tools: List<ToolDef>): String =
        buildString {
            appendLine("tools.tool_catalog 用于按需取工具签名，三选一（都不给则返回本说明）：")
            appendLine("  - { group: \"browser\" }      取某个组的全部工具签名")
            appendLine("  - { tool: \"browser_act\" }    取单个工具的签名")
            appendLine("  - { query: \"samba\" }         按关键词搜工具名与描述")
            val ids = availableGroupIds(tools)
            append("当前会话的组 id：" + (if (ids.isEmpty()) "（无待展开的工具）" else ids.joinToString("、")))
        }.trim()

    /** 当前会话出现过的组 id（去重，按工具出现顺序）。 */
    fun availableGroupIds(tools: List<ToolDef>): List<String> =
        deferredTools(tools).map { promptGroupIdOf(it.name) }.distinct()

    /**
     * 提示词侧的组 id：技能脚本单独成组，其余沿用工具页的分组。
     *
     * 与 [ToolGroups.groupIdOf] 的区别只在技能脚本——UI 要把它们散进各自的技能市场分组里
     * （那才是用户在页面上找入口的方式），提示词则需要「一次取回这个技能的全部子命令」这个粒度。
     */
    fun promptGroupIdOf(name: String): String =
        if (ToolGroups.isSkillScriptTool(name)) ToolGroups.SKILL_SCRIPTS
        else ToolGroups.groupIdOf(name)

    /** 目录索引里的组显示名。 */
    fun groupLabel(gid: String): String = when (gid) {
        ToolGroups.SKILL_SCRIPTS -> "技能脚本（skill_<技能>_<脚本>）"
        else -> ToolGroups.displayName(gid)
    }

    /** ParamType → JS 占位符（仅用于签名提示，不参与校验）。 */
    internal fun jsPlaceholderOf(t: ParamType): String = when (t) {
        ParamType.STRING -> "string"
        ParamType.INTEGER -> "int"
        ParamType.NUMBER -> "number"
        ParamType.BOOLEAN -> "boolean"
        ParamType.ARRAY -> "array"
        ParamType.OBJECT -> "object"
        ParamType.JSON -> "any"
    }

    /** ParamType → Python 类型注解。 */
    internal fun pyTypeOf(t: ParamType): String = when (t) {
        ParamType.STRING -> "str"
        ParamType.INTEGER -> "int"
        ParamType.NUMBER -> "float"
        ParamType.BOOLEAN -> "bool"
        ParamType.ARRAY -> "list"
        ParamType.OBJECT -> "dict"
        ParamType.JSON -> "Any"
    }

    /** 可选参数的默认值文本（JSON 语素 → Python 字面量）。 */
    internal fun defaultReprOf(p: ParamSpec): String {
        val prim = p.default as? kotlinx.serialization.json.JsonPrimitive
        return when {
            p.default == null -> "None"
            p.type == ParamType.STRING -> "\"" + (prim?.content ?: "") + "\""
            p.type == ParamType.BOOLEAN -> prim?.content?.toBooleanStrictOrNull()?.toString() ?: "None"
            p.type == ParamType.INTEGER || p.type == ParamType.NUMBER -> prim?.content ?: "None"
            else -> "None"
        }
    }
}
