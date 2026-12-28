package com.mcp

import com.mcp.core.prompt.PtcSdkLanguage
import com.mcp.core.prompt.ToolCatalogIndex
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.Toolbox
import com.mcp.toolbox.tool
import kotlinx.serialization.json.jsonPrimitive

/**
 * `tool_catalog` 工具：按需取工具的完整签名。
 *
 * 为什么需要它：PTC 模式下模型只能直调 `run_code`，其余工具的签名走系统提示词的「程序内工具 SDK」段。
 * 可用工具有 295 个（内置 118 + 技能脚本 177），逐条平铺要 58 KB 提示词，
 * 其中技能脚本占一半——而一次会话通常只用到其中几个。现在只平铺核心工具，
 * 其余收进 SDK 段的目录索引，由本工具按组 / 按名 / 按关键词取回完整签名。
 *
 * 三种取法（互斥，见 [ToolCatalogIndex.lookup]）：
 *  - `{ group: "browser" }`   —— 某个能力域的全部工具（模型最常用的一招：先看域再挑工具）
 *  - `{ tool: "browser_act" }` —— 已知名字查单个
 *  - `{ query: "samba" }`       —— 名字记不准时按名称与描述模糊搜
 *
 * 检索逻辑本体在 `:core`（[ToolCatalogIndex]），与提示词渲染共用同一份签名渲染函数，
 * 保证「提示词里看到的格式」与「本工具返回的格式」逐字一致（AGENTS.md §1.2）。
 * 这里只做三件事：取当前会话的可见工具集、解析参数、把结果转成纯文本。
 *
 * @param toolboxProvider 取当前会话的 Toolbox（会话级可见集，不是进程 base）。
 */
fun toolCatalogTool(toolboxProvider: () -> Toolbox): ToolDef = tool(ToolCatalogIndex.CATALOG_TOOL) {
    description = "按需取工具的完整调用签名（PTC 模式下必用）。" +
        "系统提示词只平铺了核心工具的签名；其余工具仅在「按需工具目录」里列出名字，取签名请调本工具。" +
        "三选一：{ group: \"组id\" } 取某个能力域的全部工具签名；{ tool: \"工具名\" } 取单个；" +
        "{ query: \"关键词\" } 按名称与描述模糊搜（名字记不准时用这个）。" +
        "不带参数调用可列出当前可用的组 id。" +
        "为什么必须先取签名：参数名错会直接抛 ToolCallError，白白浪费一轮调用。"

    string("group") {
        description = "能力域组 id（如 browser / wechat / terminal / file / build / skillScripts / mcp）"
        required = false
    }
    string("tool") {
        description = "工具全名（如 browser_act）"
        required = false
    }
    string("query") {
        description = "关键词，在工具名与描述里做不区分大小写的包含匹配（如 samba、截图、gradle）"
        required = false
    }
    string("language") {
        description = "签名渲染语言：javascript（默认，in-JVM Rhino 同步）或 python（run_code 用 python 时选它）"
        required = false
        enumValues = listOf("javascript", "python")
    }

    handler { args ->
        val toolbox = runCatching { toolboxProvider() }
            .getOrElse { e ->
                return@handler "取工具箱失败：${e.message ?: e::class.simpleName}。" +
                    "请如实告知用户工具系统不可用，不要凭印象编造工具签名。"
            }
        // 用当前会话的可见工具集而非 catalog.all()：极简模式预设下白名单外的工具
        // 根本没注册，若按全量目录回答会给模型一份「看着能调、其实调不到」的清单。
        val visible = toolbox.all()
        val language = when (args["language"]?.jsonPrimitive?.content) {
            "python", "py" -> PtcSdkLanguage.PYTHON
            else -> PtcSdkLanguage.JAVASCRIPT
        }
        runCatching {
            ToolCatalogIndex.lookup(
                tools = visible,
                language = language,
                group = args["group"]?.jsonPrimitive?.content,
                tool = args["tool"]?.jsonPrimitive?.content,
                query = args["query"]?.jsonPrimitive?.content,
            )
        }.getOrElse { e ->
            "工具目录检索失败：${e.message ?: e::class.simpleName}。请如实告知用户，不要凭印象编造工具签名。"
        }
    }
}
