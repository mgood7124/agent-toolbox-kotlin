package com.mcp.core.tool

import com.mcp.core.prompt.modelFacingTools
import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.Toolbox
import java.security.MessageDigest

/**
 * 工具清单的**字节稳定化** —— 前缀缓存的必要条件。
 *
 * 背景（OpenAI 兼容后端与 DeepSeek 后端的缓存是同一套规则：按内容前缀自动缓存、无参数可开，
 * 只看响应 usage。见 docs/prefix-cache.md 第一、二节）：
 * 缓存按**内容前缀**匹配，「命中」= 本次请求的前若干 token 与已落盘的前缀单元逐字节相同。
 * 因此同一份工具清单只要**顺序**或**渲染字节**变一点，它后面几万 token 的 system 与历史
 * 就全部落空。这里把两件事钉死：
 *
 *  1. **顺序**：[Toolbox] 是 LinkedHashMap（插入序），而插入序来自 base 注册表的历史积累顺序 ——
 *     技能重扫、远程 MCP 工具上下线都会改变它。只看插入顺序的话，一次重扫就可能把 run_code
 *     排到别处，缓存当场失效且**没有任何功能症状**，事后极难发现。故按工具名排序：
 *     名字是集合成员的身份，注册顺序不是。
 *  2. **渲染字节**：工具描述里常混进动态信息（日期、时刻）。任何一个字节变化都会毁掉整个前缀，
 *     而模型并不需要这些精确值。渲染前用 [stableToolText] 把它们遮成占位符。
 *
 * 为什么单独成文件：主会话（ChatBridge.modelTools）与子 Agent（AgentOrchestrator）两条组包链
 * 都要用，判据只能有一份（AGENTS.md §1.2）。纯函数、无 Android 依赖，可直接单测。
 */

/** 2026-11-20 这类日期。 */
private val DATE_DASH = Regex("\\d{4}-\\d{2}-\\d{2}")

/** 2026/11/20 这类日期。 */
private val DATE_SLASH = Regex("\\d{4}/\\d{2}/\\d{2}")

/** 10:32 / 10:32:11 这类时刻。 */
private val CLOCK = Regex("\\b\\d{1,2}:\\d{2}(:\\d{2})?\\b")

/** updated at 2026-11-20 / generated 10:32 → 整段（含前后缀）替换成占位符。 */
private val MTIME_EN = Regex("(?i)\\b(updated|generated|as of)\\s*(at\\s*)?(<date>|<time>)", RegexOption.IGNORE_CASE)

/** 更新于 2026-11-20 / 生成于 10:32 → mtime 占位。 */
private val MTIME_ZH = Regex("(更新于|生成于|截至)\\s*(<date>|<time>)")

/**
 * 把工具集里每条描述都过一遍 [stableToolText]（抹掉日期 / 时刻）。
 *
 * 为什么必须是**渲染**时用、而不是只用在指纹里：
 * 指纹稳定只说明「我们算出来的签名没变」，真正发出去的字节仍带着会变的日期 ——
 * 前缀缓存看的是发出去的那份。只稳指纹不稳请求，比不遮更坑：日志上一切正常，
 * 缓存却每轮从工具清单处断开，事后极难归因。
 *
 * 只改 description（工具描述与参数描述）：name、类型、必填、枚举等结构是契约，
 * 遮掉它们等于发出错误的工具定义；参数描述里同样可能带日期 / 时刻，一并遮掉。
 */
fun stableToolDescriptions(tools: List<ToolDef>): List<ToolDef> =
    tools.map { t ->
        val s = stableToolText(t.description)
        val params = stableParamMap(t.parameters)
        if (s == t.description && sameOrderedMap(params, t.parameters)) t
        else t.copy(description = s, parameters = params)
    }

/**
 * 参数 map 按名字排序并递归稳定化。
 *
 * 顺序也是缓存前缀的一部分：工具 schema 和 PTC SDK 签名都按参数 map 的插入序遍历；
 * MCP 服务器返回 `properties` 的顺序并不承诺稳定，重连/重启后精确属性名顺序就可能变，
 * 于是 tools 或 system 里的 SDK 段字节变化、整个前缀失配。名字是参数身份，插入序不是。
 */
private fun stableParamMap(map: Map<String, ParamSpec>): Map<String, ParamSpec> =
    map.entries.sortedBy { it.key }.associateTo(LinkedHashMap<String, ParamSpec>()) { (k, v) ->
        k to stableParamSpec(v)
    }

private fun sameOrderedMap(a: Map<String, ParamSpec>, b: Map<String, ParamSpec>): Boolean =
    a == b && a.keys.toList() == b.keys.toList()

/** 递归稳定化参数描述与参数顺序（含对象嵌套属性与数组元素属性），结构字段原样保留。 */
private fun stableParamSpec(p: ParamSpec): ParamSpec {
    val d = stableToolText(p.description)
    val props = stableParamMap(p.properties)
    val elems = stableParamMap(p.elementProperties)
    if (d == p.description && sameOrderedMap(props, p.properties) &&
        sameOrderedMap(elems, p.elementProperties)) return p
    return p.copy(description = d, properties = props, elementProperties = elems)
}

/** 工具名排序后的模型可见工具集；PTC 折叠口径与 [modelFacingTools] 完全一致。 */
fun stableModelTools(
    tools: List<ToolDef>,
    ptc: Boolean,
    includeAgentControls: Boolean = false,
): List<ToolDef> = modelFacingTools(tools, ptc, includeAgentControls).sortedBy { it.name }

/** 取本会话工具桶里的稳定工具集（注册序不同的桶得到同一份结果）。 */
fun stableModelTools(
    box: Toolbox,
    ptc: Boolean,
    includeAgentControls: Boolean = false,
): List<ToolDef> = stableModelTools(box.all(), ptc, includeAgentControls)

/** 工具集的内容指纹（名字 + 稳定化后的描述 + 稳定化后的参数 schema）：只用于日志与观测，不参与任何判定。 */
fun toolFingerprint(tools: List<ToolDef>): String {
    val h = MessageDigest.getInstance("SHA-256")
    for (t in stableToolDescriptions(tools)) {
        h.update(t.name.toByteArray(Charsets.UTF_8))
        h.update(0)
        h.update(t.description.toByteArray(Charsets.UTF_8))
        h.update(0)
        h.update(t.inputSchema.toString().toByteArray(Charsets.UTF_8))
        h.update(0)
    }
    return h.digest().joinToString("") { String.format("%02x", it) }.take(16)
}

/**
 * 抹掉描述里的动态片段（日期 / 时刻），其余文本原样保留。
 *
 * 只处理「会变、但模型不需要精确值」的部分，宁可少匹配也不误伤正文 ——
 * 遮错了描述，模型看到的说明就少一块。
 */
fun stableToolText(text: String): String = text
    .replace(DATE_DASH, "<date>")
    .replace(DATE_SLASH, "<date>")
    .replace(CLOCK, "<time>")
    .replace(MTIME_EN, MTIME_PLACEHOLDER)
    .replace(MTIME_ZH, MTIME_PLACEHOLDER)

/**
 * 时间戳占位符。用**全角**尖括号：描述正文里常出现半角 `<tag>`，
 * 占位符与它长得像就会让「这里本来写的什么」变得难以分辨。
 */
private const val MTIME_PLACEHOLDER = "＜mtime＞"
