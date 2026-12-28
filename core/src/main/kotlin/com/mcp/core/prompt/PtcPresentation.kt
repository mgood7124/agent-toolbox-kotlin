package com.mcp.core.prompt

import com.mcp.core.llm.BackendType
import com.mcp.core.llm.usesTextToolProtocol
import com.mcp.core.tool.stableToolDescriptions
import com.mcp.toolbox.ToolDef

/** PTC 入口工具名（模型唯一可直接调用的工具；与 app 侧 RUN_CODE_TOOL 同值）。 */
const val PTC_ENTRY_TOOL = "run_code"

/**
 * PTC 呈现折叠的硬规则（与 dispatch 层的 [modelDirectToolAllowed] 判定一致）：
 * 模型**只能直接**调用 `run_code`，其余工具一律经程序内 `tools.xxx()` 调用。
 */
/** PTC 中文四行协议（LINE 档现协议）的硬约束段。 */
val PTC_ONLY_RULE = """
    ## 调用约束（硬规则）

    严格两层分离：你**直接**输出的中文四行协议调用只能有一个工具名——`run_code`；
    其余工具（read_file / write_file / run_bash 等）一律在 run_code 程序内用 `tools.工具名({...})` 调用。
    直接写其它工具名的调用会被拒绝执行。展开说明见下文「工具调用协议」。

    一次 run_code 程序里可以串行/并发调用**多个**工具（读 5 个文件、先搜后改再验证），
    不要把每步都拆成一次 run_code —— 那等于退回多轮往返，白付上下文。

""".trimIndent()

/**
 * PTC 硬约束段——**OpenAI 原生 function calling 版**。
 *
 * 与中文四行版 [PTC_ONLY_RULE] 同义（都约束「只能直调 run_code」），但措辞对齐 OpenAI 的
 * 原生 function calling：工具通过 `tool_calls` 调用，**不是**在正文里写调用文本。
 *
 * 为什么必须单独一份：OpenAI 后端工具定义走 `tools` 参数，若 system 里仍注入中文四行协议
 * 指南，模型会收到两套冲突指令——原生 tool_calls 与手写正文调用，行为不可预测
 * （实测会偶发手写正文调用导致调用不被识别）。
 */
val PTC_ONLY_RULE_FUNCTION_CALLING = """
    ## 调用约束（硬规则）

    严格两层分离：你**通过原生 function calling（`tool_calls`）直接调用的工具**只能有一个——`run_code`；
    其余工具（read_file / write_file / run_bash 等）一律在 run_code 程序内用 `tools.工具名({...})` 调用。
    直接对其它工具发起 function call 会被拒绝执行。程序内工具签名见下文「程序内工具 SDK」段。

    例外：`agent_complete` 与 `agent_progress` 是流程控制信号，允许**直接**调用（不要包进 run_code）。

    一次 run_code 程序里可以串行/并发调用**多个**工具（读 5 个文件、先搜后改再验证），
    不要把每步都拆成一次 run_code —— 那等于退回多轮往返，白付上下文。

""".trimIndent()

/** PTC XML 规则的硬约束段（与中文四行版同义，只是措辞对齐 XML 语法）。 */
val PTC_ONLY_RULE_XML = """
    ## 调用约束（硬规则）

    严格两层分离：你**直接**输出的 XML invoke 段只能有一个工具名——`run_code`；
    其余工具（read_file / write_file / run_bash 等）一律在 run_code 程序内用 `tools.工具名({...})` 调用。
    直接写其它工具名的 invoke 会被拒绝执行。展开说明见下文「工具调用协议」。

    例外：`agent_complete` 与 `agent_progress` 是流程控制信号，允许**直接**调用（不要包进 run_code）。

    一次 run_code 程序里可以串行/并发调用**多个**工具（读 5 个文件、先搜后改再验证），
    不要把每步都拆成一次 run_code —— 那等于退回多轮往返，白付上下文。

""".trimIndent()

/**
 * PTC JSON 规则的硬约束段（与中文四行/XML 同义，只是措辞对齐 JSON 对象语法）。
 *
 * 第三套：模型输出 `{"name":…,"arguments":{…}}` 对象或对象数组。与另两套的差别只在**值怎么写**
 * （JSON 自带类型，必须转义），「只能直调 run_code」这条约束完全同义。
 */
val PTC_ONLY_RULE_JSON = """
    ## 调用约束（硬规则）

    严格两层分离：你**直接**输出的 JSON 调用对象只能有一个工具名——`run_code`；
    其余工具（read_file / write_file / run_bash 等）一律在 run_code 程序内用 `tools.工具名({...})` 调用。
    直接输出其它工具名的 JSON 调用会被拒绝执行。展开说明见下文「工具调用协议」。

    例外：`agent_complete` 与 `agent_progress` 是流程控制信号，允许**直接**调用（不要包进 run_code）。

    一次 run_code 程序里可以串行/并发调用**多个**工具（读 5 个文件、先搜后改再验证），
    不要把每步都拆成一次 run_code —— 那等于退回多轮往返，白付上下文。

""".trimIndent()

/**
 * PTC 模式的**专用**中文四行协议指南：只描述「如何直接调用 run_code」。
 *
 * 与通用 [SystemPromptComposer.lineProtocolGuide] 的关键区别：后者示例里出现
 * `read_file` / `write_file` 等直调——在 PTC 下这些都被 [PTC_ONLY_RULE] 禁止，
 * 若继续注入会造成「示例教 A、约束禁 A」的自相矛盾（模型照抄后失败）。
 * 因此 PTC 分支必须改用本指南：中文四行协议只讲 run_code，其余工具一律指向程序内 SDK。
 *
 * 旧 `tool_call:` + `code <<< >>>` 行式协议已彻底弃用；本指南用四个中文标签独占行的
 * 现协议，run_code 的全部参数统一写进「数据」标签下的一个 JSON 对象。
 */
val PTC_PROTOCOL_GUIDE = """
    ## 工具调用协议（一层入口 + 程序内 SDK）

    **硬规则：禁止使用 `<｜｜DSML｜｜ calls>` 及任何 `<｜｜DSML｜｜ invoke>` / `<｜｜DSML｜｜ parameter>` 标签。**
    本会话按中文四行协议输出工具调用；四个标签**各自独占一行**、顶格写、不加冒号、不加 `//`，
    也不要用代码围栏包裹（围栏内的内容一律视为示例，系统不会执行）。

    ### 直接调用 run_code

    格式（照这个结构输出）：

    这是调用
    run_code
    轮次
    call_1
    数据
    {"code": "<程序体，换行用 \n 转义>", "description": "<5-10 词概述本程序做什么>", "language": "javascript"}
    作用
    一句话说明本程序做什么

    字段含义：
    - 「这是调用」：下一行固定写 `run_code`；写其它工具名会被拒绝执行。
    - 「轮次」：下一行写本轮唯一标识（如 call_1）；可整段省略或留空，系统自动生成。
      并行发起多个 run_code 时不得重复，结果按轮次回传。
    - 「数据」：下方是**一个完整的参数 JSON 对象**，run_code 的全部参数一律写在这里：
      - `code`：必填，多行程序体写成 JSON 字符串；换行用 \n、双引号用 \"、反斜杠用 \\ 转义。
      - `description`：必填，5-10 词概述本程序做什么。
      - `language`：可选，取值 `javascript`（默认，in-JVM 同步执行，**不支持 await / Promise**）/
        `python` / `node`（后两者走 PRoot 解释器，较慢，此时才需要 await）。
        三者语法与错误类型不同，省略即为 javascript；不要写其它值，未知值会直接报错。
      - `timeout_seconds`：可选，整段程序的执行超时秒数，默认 300、上限 3600；不写即用默认值。
    - 「作用」：下一行写一句给人看的调用说明，**不是工具参数、不进 JSON**；只写一行，可整段省略。

    ### 硬性规则

    - 四个标签必须各自独占一行、顶格书写，本行除标签本身外不能有任何其它字符；
      顺序固定为「这是调用 → 轮次 → 数据 → 作用」，其中「轮次」「作用」可省略。
    - 「数据」段必须是合法 JSON 对象：花括号配对、字符串按 JSON 规则转义；
      不要在对象后面追加多余的参数行，也不要把参数写成「参数名: 值」或 `<<< >>>` 定界块。
    - 程序体里的换行只能写成 \n，不能真的跨物理行。多行示例：

        这是调用
        run_code
        轮次
        call_2
        数据
        {"code": "var r = tools.read_file({ path: \"/x.txt\" });\nreturn r;", "description": "读取文件并返回内容"}
        作用
        程序内读取文件

    其余工具**不能**这样直调：全部在 run_code 程序内用 `tools.工具名({ 参数: 值 })` 调用，
    签名见紧接着的「程序内工具 SDK」段。程序内**禁止**再调用 `run_code`（防嵌套失控）。

    ### 结果与错误

    - 结果以 `tool_result: <id>` 标记行 + 其下原文回传（无闭合定界块，与调用同属中文四行协议），按 id 关联；并行调用按发出顺序回传。
    - 工具失败返回 `{"error":"..."}`；程序内子调用失败抛 `ToolCallError`（含 `toolName`），可 try/catch。
    - 失败不要假装成功：修正参数重试、换工具，或如实告知用户。
    - 需要向用户提问时用程序内 `tools.ask_user(...)`；等待回答的时长会从本段程序的超时预算里扣除，
      其余子调用的耗时同样计入，请为大任务留足 `timeout_seconds`。

    ### 演示约定

    向用户解释格式（非真实调用）时，每行前加 `//` 前缀；正式调用不要加 `//`。

""".trimIndent()


/** PTC XML 协议指南：run_code 入口的 DSML invoke 语法 + 程序内 SDK 指路。 */
val PTC_PROTOCOL_GUIDE_XML = """
    ## 工具调用协议（一层入口 + 程序内 SDK）

    ### 直接调用 run_code

    直接调用 run_code：用 DSML invoke 段，顶格写、不加 //、不要用代码围栏包裹。

    格式（照这个结构输出）：

    <｜｜DSML｜｜ invoke name="run_code">
    <｜｜DSML｜｜ parameter name="id" string="true">call_1</｜｜DSML｜｜ parameter>
    <｜｜DSML｜｜ parameter name="code" string="true"><程序体></｜｜DSML｜｜ parameter>
    <｜｜DSML｜｜ parameter name="description" string="true"><5-10 词概述本程序做什么></｜｜DSML｜｜ parameter>
    <｜｜DSML｜｜ parameter name="language" string="true">javascript</｜｜DSML｜｜ parameter>
    </｜｜DSML｜｜ invoke>

    （正式调用就是这个样子，行首不加任何前缀、不要包代码围栏。）

    标签格式硬要求：
    - 竖线为全角 ｜（U+FF5C），每个标签位置**写两条**：开标签 `<｜｜DSML｜｜`，闭合 `</｜｜DSML｜｜`；
    - 每条参数都必须写成 `<｜｜DSML｜｜ parameter name="名称" string="true">值</｜｜DSML｜｜ parameter>`，
      `name` 与 `string` 属性、闭合标签里的 `parameter` 字样都不能省；
    - 整段用 `<｜｜DSML｜｜ calls>` 包住、`</｜｜DSML｜｜ calls>` 收尾。
    - 少写竖线或漏掉闭合标签的写法，解析器可能有容错，但那不是标准格式 ——
      按上面的写法输出才不会解析失败。

    invoke 段（name 固定为 run_code）包含以下 parameter 子标签：
    - parameter name="id" string="true" —— 本轮唯一标识，如 call_1
    - parameter name="code" string="true" —— 程序体（多行直接写在标签之间）
    - parameter name="description" string="true" —— 5-10 词概述本程序做什么
    - parameter name="language" string="true" —— javascript / python / node（可选）

    字段含义：
    - invoke 的 name：固定为 run_code。
    - id：必填，本次调用唯一标识（如 call_1）；并行发起多个 run_code 时不得重复，结果按 id 回传。
    - code：必填，多行程序体，直接写在标签之间（无需定界块）；标签之间的内容原样保留（含引号、反斜杠、换行），不做任何转义。
    - description：必填，5-10 词概述本程序做什么。
    - language：可选，取值 javascript（默认，in-JVM 同步执行，不支持 await / Promise）/ python / node（后两者走 PRoot 解释器，较慢，此时才需要 await）。三者语法与错误类型不同，省略即为 javascript；不要写其它值，未知值会直接报错。
    - timeout_seconds：可选，整段程序的执行超时秒数，默认 300、上限 3600；不写即用默认值。

    标签书写硬性规则（违反会解析失败）：
    - 每个 invoke 段必须完整闭合：结束标签单独一行，不要漏写。
    - parameter 段同样必须闭合。
    - 每个参数只写一次，不要重复输出同一参数。
    - 程序体内不要出现结束标签的字面量（会被当成标签结束）；需要输出时用字符串拼接构造，注释里也不要落单写这类行。

    其余工具不能这样直调：全部在 run_code 程序内用 tools.工具名({ 参数: 值 }) 调用，签名见紧接着的「程序内工具 SDK」段。程序内禁止再调用 run_code（防嵌套失控）。

    ### 流程控制工具（例外，必须直调）

    `agent_complete` / `agent_progress` 是工作流控制信号，**必须直接调用**、不要包进 run_code：
    - `agent_complete`：任务完成时直接调用，传入 result（最终结果的结构化文本，必须自包含），
      用 DSML invoke 段调用（name="agent_complete"，parameter name="result"），结束后工作流立即终止。
    - `agent_progress`：长任务中直接调用上报进度（message 必填，progress 可选）。

    注意：完成任务后必须直接调 agent_complete；仅输出文字不会被当作完成。

    ### 结果与错误

    - 结果以 result 段回传（带 name 属性，与调用 id 一致），按 name 关联；并行调用按发出顺序回传。
    - 工具失败返回 error JSON；程序内子调用失败抛 ToolCallError（含 toolName），可 try/catch。
    - 失败不要假装成功：修正参数重试、换工具，或如实告知用户。
    - 需要向用户提问时用程序内 tools.ask_user(...)；等待回答的时长会从本段程序的超时预算里扣除，其余子调用的耗时同样计入，请为大任务留足 timeout_seconds。

    ### 演示约定

    向用户解释格式（非真实调用）时，每行前加 // 前缀；正式调用不要加 //。

""".trimIndent()

/**
 * PTC JSON 协议指南：run_code 入口的 JSON 对象语法 + 程序内 SDK 指路。
 *
 * 与 XML / 中文四行指南的**关键差异**在「调用信封形态」：中文四行用四个标签独占行包住
 * 一个参数 JSON 对象、XML 用 DSML 标签，JSON 则是**整个调用**就是一个 JSON 对象（或对象数组）。
 * 三者里的多行程序体都按 JSON 规则转义（换行用 \n，不能真的换行写进字符串）；
 * 这条若不写清，模型容易把裸换行写进字符串，得到一个语法坏掉的值、解析直接失败。
 *
 * 结果回传形状（tool_results 信封）也必须在这里讲清：与另两套一样，结果按 id 关联。
 */
val PTC_PROTOCOL_GUIDE_JSON = """
    ## 工具调用协议（一层入口 + 程序内 SDK）

    **硬规则：禁止使用 DSML/XML 标签（invoke / parameter），也禁止使用中文四行协议的「这是调用 / 轮次 / 数据 / 作用」标签。**
    本会话按 JSON 协议输出工具调用；写成别的格式会被解析器当作普通文本，调用不会执行。

    ### 直接调用 run_code

    输出一个 JSON 对象（单次调用）或 JSON 数组（并行多次调用）。顶格写，不加 `//`，
    **不要用代码围栏包裹**（围栏内的内容一律视为示例，系统不会执行）。

    单次调用：

        { "name": "run_code", "id": "call_1", "arguments": { "code": "<程序体，\n 转义换行>", "description": "<5-10 词概述本程序做什么>" } }

    并行多个（互不依赖时一次全发）：

        [
          { "name": "run_code", "id": "call_1", "arguments": { "code": "...", "description": "..." } },
          { "name": "run_code", "id": "call_2", "arguments": { "code": "...", "description": "..." } }
        ]

    （正式调用就是这个样子，行首不加任何前缀。）

    arguments 字段含义：
    - `name`：**固定为 run_code**。写其它工具名会被拒绝执行。
    - `code`：必填，多行程序体，**必须写成 JSON 字符串**：换行用 `\n` 转义，双引号与反斜杠按 JSON 规则转义。
    - `description`：必填，5-10 词概述本程序做什么。
    - `language`：可选，取值 `javascript`（默认，in-JVM 同步执行，不支持 await / Promise）/ `python` / `node`（后两者走 PRoot 解释器，较慢，此时才需要 await）。三者语法与错误类型不同，省略即为 javascript；不要写其它值，未知值会直接报错。
    - `timeout_seconds`：可选，整段程序的执行超时秒数，默认 300、上限 3600；不写即用默认值。
    - `id`：可选，本轮唯一标识（如 call_1）；并行发起多个 run_code 时不得重复，结果按 id 回传。省略时系统自动生成。

    ⚠️ **最常见的失败形态**：把 `code` 写成跨多个物理行的裸文本（JSON 字符串不能含裸换行），
    或用 ``` 围栏把整个调用包起来（围栏内一律视为示例，不会执行）。多行内容只能靠 `\n`：

        { "name": "run_code", "arguments": { "code": "var r = tools.read_file({ path: \"/x.txt\" });\nreturn r;", "description": "读取文件并返回内容" } }

    其余工具**不能**这样直调：全部在 run_code 程序内用 `tools.工具名({ 参数: 值 })` 调用，
    签名见紧接着的「程序内工具 SDK」段。程序内**禁止**再调用 `run_code`（防嵌套失控）。

    ### 流程控制工具（例外，必须直调）

    `agent_complete` / `agent_progress` 是工作流控制信号，**必须直接调用**、不要包进 run_code：
    - `agent_complete`：任务完成时直接调用，传入 result（最终结果的结构化文本，必须自包含），结束后工作流立即终止。
    - `agent_progress`：长任务中直接调用上报进度（message 必填，progress 可选）。

    注意：完成任务后必须直接调 agent_complete；仅输出文字不会被当作完成。

    ### 结果与错误

    - 结果以 JSON 信封回传：`{ "tool_results": [ { "id": "call_1", "name": "run_code", "result": ... } ] }`，按 id 关联；并行调用按发出顺序回传。
    - `result` 是工具返回的原文：本身是 JSON 就内嵌为 JSON 值，否则是字符串。
    - 工具失败返回 `{"error":"..."}`；程序内子调用失败抛 `ToolCallError`（含 `toolName`），可 try/catch。
    - 失败不要假装成功：修正参数重试、换工具，或如实告知用户。
    - 需要向用户提问时用程序内 tools.ask_user(...)；等待回答的时长会从本段程序的超时预算里扣除，其余子调用的耗时同样计入，请为大任务留足 timeout_seconds。

    ### 演示约定

    向用户解释格式（非真实调用）时，每行前加 `//` 前缀、或放进代码围栏；正式调用两者都不要用。

""".trimIndent()

/** 程序内 SDK 的语言：决定签名渲染风格，必须与 run_code 的 language 默认值一致。 */
enum class PtcSdkLanguage { JAVASCRIPT, PYTHON }

/**
 * 一次请求的 PTC 呈现上下文（按**会话预设**派生，不再是进程级可变状态）。
 *
 * 之前用全局 `PtcPresentation.active/sdkSection`，手机桥与 WebApiServer 桥同进程共存、
 * 会话各自 presetId 不同（PTC / 普通混用）时，切会话会翻转全局状态，导致正在构造的请求
 * 按错误模式组包或误拒工具。现在由调用方在组包时按 sid 的 preset 计算后传入。
 */
/**
 * PTC 协议的呈现风格。
 *
 * PTC 把「模型直接可见」收敛为单一入口 run_code，但入口本身的**调用语法**
 * 有三套：中文四行（LINE 档现协议，DeepSeek 默认）、XML（DSML 标签）、
 * JSON（name+arguments 对象）。三条路都要能教模型。
 *
 * 三套与 [PresetPromptOverride.ProtocolStyle] 一一对应——会话风格解析出来是什么，
 * PTC 呈现就教哪套；解析层三套都认，故这只是「引导模型用哪套」，不是互斥开关。
 */
enum class PtcProtocolStyle { LINE, XML, JSON }

data class PtcRequestContext(
    val sdkSection: String,
    val rule: String,
    val guide: String,
)

/**
 * 按 preset 的 ptc 标记派生请求上下文；非 PTC 返回 null。
 *
 * [style] 三态一一对应各自的 rule/guide（LINE / XML / JSON），不能用 if-else 二值退化——
 * 那会让 JSON 会话静默拿到中文四行指南，出现「设置选了 JSON、提示词却教中文四行」的错配。
 */
fun ptcRequestContext(
    tools: List<ToolDef>,
    ptc: Boolean,
    language: PtcSdkLanguage = PtcSdkLanguage.JAVASCRIPT,
    style: PtcProtocolStyle = PtcProtocolStyle.LINE,
): PtcRequestContext? = if (!ptc) null else PtcRequestContext(
    sdkSection = renderToolsSdk(tools, language),
    rule = when (style) {
        PtcProtocolStyle.XML -> PTC_ONLY_RULE_XML
        PtcProtocolStyle.JSON -> PTC_ONLY_RULE_JSON
        PtcProtocolStyle.LINE -> PTC_ONLY_RULE
    },
    guide = when (style) {
        PtcProtocolStyle.XML -> PTC_PROTOCOL_GUIDE_XML
        PtcProtocolStyle.JSON -> PTC_PROTOCOL_GUIDE_JSON
        PtcProtocolStyle.LINE -> PTC_PROTOCOL_GUIDE
    },
)

/**
 * PTC 协议段的**固定顺序**：硬约束 → 协议指南 → 程序内工具 SDK。
 *
 * 顺序本身是契约：[PTC_PROTOCOL_GUIDE] 末尾把其余工具指向「紧接着的『程序内工具 SDK』段」，
 * 要求 SDK 段紧随其后。曾在两者之间插入 run_code 的工具清单
 * （`ToolCompiler.toLineProtocolTools`），一是把指路与目标隔开，二是把 run_code 的参数表
 * 第三次重复（指南字段表 + 程序内 SDK 段已各有一份），故移除。
 *
 * 组包方（[SystemPromptComposer]）与单测共用本函数，保证两个后端的段序一致。
 */
fun ptcProtocolSections(ctx: PtcRequestContext): List<String> =
    listOf(ctx.rule, ctx.guide, ctx.sdkSection)

/**
 * PTC 协议段——**OpenAI 原生 function calling 版**：只给「硬约束（原生措辞）+ 程序内 SDK」，
 * **不含中文四行协议指南**。
 *
 * 为什么去掉 guide：[PTC_PROTOCOL_GUIDE] 教的是「在正文里手写中文四行协议调用」，
 * 而 OpenAI 后端工具定义走 `tools` 参数、模型应按原生 `tool_calls` 调用。二者同时注入会自相矛盾，
 * 导致模型偶发手写正文调用。原生 function calling 下，run_code 的调用方式由 `tools` 参数里的
 * JSON Schema 描述，无需文本指南。
 */
fun ptcProtocolSectionsForOpenAI(ctx: PtcRequestContext): List<String> =
    listOf(PTC_ONLY_RULE_FUNCTION_CALLING, ctx.sdkSection)

/**
 * 模型直接可见的工具集：PTC 下只暴露 [PTC_ENTRY_TOOL]，其余经程序内 `tools.xxx()`。
 *
 * @param includeAgentControls 是否把 [PTC_DIRECT_ALLOWED]（`agent_complete`/`agent_progress`）
 *   也暴露给模型。**只有子 Agent 上下文该传 true** —— 它们是子 Agent 的终止/进度协议。
 *   主会话/微信渠道传 false（默认）：那两个工具在主会话里语义无效（`currentTask` 为 null，
 *   调用只会拿到 error），暴露出来反而误导模型去调。
 */
fun modelFacingTools(
    tools: List<ToolDef>,
    ptc: Boolean,
    includeAgentControls: Boolean = false,
): List<ToolDef> = if (ptc) {
    tools.filter {
        it.name == PTC_ENTRY_TOOL ||
            (includeAgentControls && it.name in PTC_DIRECT_ALLOWED)
    }
} else tools

/**
 * PTC 折叠的**豁免工具**：这些工具即使 PTC 激活也允许模型直调。
 *
 * 它们是**流程控制信号**（结束子 Agent 工作流 / 上报进度），不是普通数据工具：
 *  - `agent_complete` 若被折叠进 run_code，子 Agent 的结束信号会走内层 dispatch，
 *    与「必须调用 agent_complete 才结束」的契约错位；
 *  - `agent_progress` 同理，进度上报被折叠会丢实时性。
 * 折叠它们会直接破坏子 Agent 的终止协议，故豁免。
 */
val PTC_DIRECT_ALLOWED: Set<String> = setOf("agent_complete", "agent_progress")

/** 模型直调门控（在 dispatch 层执行，兑现 [PTC_ONLY_RULE]）。 */
fun modelDirectToolAllowed(name: String, ptc: Boolean): Boolean =
    !ptc || name == PTC_ENTRY_TOOL || name in PTC_DIRECT_ALLOWED

/**
 * PTC 直调被拒时的错误文案（全链路共用：App 主链路 / 子 Agent / 微信 / 批量执行）。
 *
 * 措辞随当前协议走：XML 会话若回中文四行术语、JSON 会话若回 DSML 指引，
 * 模型都会按错误语法自愈、多绕一轮；必须给当前风格对应的正确指引。
 *
 * @param name 被拒的工具名（回显给模型，指明是哪一个）。
 * @param style 当前会话的 PTC 协议风格（决定措辞）。
 */
fun ptcDirectCallRejection(name: String, style: PtcProtocolStyle): String {
        // 为什么写这么啰嗦：被拒的**具体原因**必须点名，否则模型只看到「不能用」，
        // 就会换一个工具再试（实测子 Agent 直调 read 被拒后继续乱试）。
        // 要说清三件事：① 被拒的是哪个工具；② 它**不是不可用**，只是必须包在 run_code 里；
        // ③ 照着哪段能跑的写法改（按当前协议风格给片段）。
        val why = "PTC 模式下模型**只能直调 run_code**。你直调的 $name 已被拒绝：" +
            "它不是不可用，而是必须包在 run_code 程序内调用。"
        val how = when (style) {
            PtcProtocolStyle.XML ->
                "请用 DSML invoke 段调用 run_code，并在程序内用 tools.$name({...}) 调用它：" +
                    "\n<｜｜DSML｜｜ invoke name=\"run_code\">" +
                    "\n<｜｜DSML｜｜ parameter name=\"code\">" +
                    "const r = tools.$name({...}); print(r);" +
                    "</｜｜DSML｜｜ parameter>" +
                    "\n</｜｜DSML｜｜ invoke>"
            PtcProtocolStyle.JSON ->
                "请用 JSON 调用对象调用 run_code，并在程序内用 tools.$name({...}) 调用它：" +
                    "\n{\"name\":\"run_code\",\"arguments\":{\"code\":\"const r = tools.$name({...}); print(r);\"}}"
            PtcProtocolStyle.LINE ->
                "请用中文四行协议调用 run_code，并在程序内用 tools.$name({...}) 调用：" +
                    "\n这是调用" +
                    "\nrun_code" +
                    "\n轮次" +
                    "\ncall_1" +
                    "\n数据" +
                    "\n{\"code\":\"const r = tools.$name({...}); print(r);\",\"description\":\"调用 $name\"}" +
                    "\n作用" +
                    "\n程序内调用 $name"
        }
        return why + how
    }
    
/**
 * PTC 直调被拒文案——**原生 function calling 版**（OpenAI 兼容 / LiteRT / MNN）。
 *
 * 为什么不能复用中文四行/XML/JSON 那三套：那些是「模型在正文里写调用」的**文本协议**方言，
 * 而原生后端的调用由 `tools` 参数里的 function 声明承担 —— 模型照着正文协议样例写，
 * 只会得到一段没人解析的文本，调用不会发生（这正是 AGENTS.md §4.2 记的那个坑）。
 */
fun ptcDirectCallRejectionForFunctionCalling(name: String): String {
    val why = "PTC 模式下模型**只能直调 run_code**。你直调的 $name 已被拒绝：" +
        "它不是不可用，而是必须包在 run_code 程序内调用。"
    val how = "请直接发起 **run_code 的原生 function call**（工具名 run_code，参数 code / description），" +
        "把 $name 的调用写进 code 参数里，例如：" +
        "\nconst r = tools.$name({ ... }); print(r);" +
        "\n（不要在正文里写「这是调用」标签 / DSML / JSON 调用对象 —— 本后端只认原生 function call。）"
    return why + how
}

/**
 * 工具**根本没注册**时的回执（与 [ptcDirectCallRejection] 区分开）。
 *
 * 为什么要单独一条：那条文案一律说「它不是不可用，只是必须包在 run_code 程序内调用」。
 * 可当工具确实不在 Toolbox 里（插件被预设重扫洗掉、工具开关关掉、后端不支持委派……），
 * 模型照文案改成 tools.xxx(...) 只会拿到 undefined，然后换个工具再试一轮 ——
 * 正是那条文案自己的注释里想避免的行为。
 *
 * 措辞与协议无关（不存在「怎么调」的问题，只有「没有这个工具」），故只此一份。
 */
fun ptcUnknownToolRejection(name: String): String =
    "工具 $name 当前**没有注册**（不在本次会话的工具集里），不是调用格式的问题：" +
        "在 run_code 程序内用 tools.$name(...) 同样会得到 undefined。" +
        "请换一条路完成任务：用 tool_catalog 查当前可用工具，" +
        "或用 list_plugins / 工具开关确认它是否被禁用，再决定是否继续。"

/**
 * PTC 直调被拒文案——**按后端**选方言。
 *
 * 文本协议后端（DeepSeek 逆向 / Web 自动化）按会话协议风格给片段；
 * 原生 function calling 后端给原生 function call 片段（见 [ptcDirectCallRejectionForFunctionCalling]）。
 *
 * 判据与 [com.mcp.core.llm.usesTextToolProtocol] 同源，别处不再各写一份。
 */
fun ptcDirectCallRejectionFor(name: String, backend: BackendType, style: PtcProtocolStyle): String =
    if (usesTextToolProtocol(backend)) ptcDirectCallRejection(name, style)
    else ptcDirectCallRejectionForFunctionCalling(name)

/**
 * [ptcDirectCallRejectionFor] 的无会话重载：风格取**进程级**当前预设风格。
 *
 * 供拿不到 sessionId 的链路使用（子 Agent / 批量执行 / 微信渠道）。
 */
fun ptcDirectCallRejectionFor(name: String, backend: BackendType): String =
    ptcDirectCallRejectionFor(name, backend, ptcStyleOf(PresetPromptOverride.protocolStyle))

/**
 * [ptcDirectCallRejection] 的旧布尔签名（xml = true/false）：保留给仍按 XML/非 XML 二值判断的调用方。
 * 新增风格请直接用 [PtcProtocolStyle] 重载，避免 JSON 被折进 else 分支。
 */
@Deprecated(
    "改用 PtcProtocolStyle 重载：布尔签名无法表达 JSON 风格",
    ReplaceWith("ptcDirectCallRejection(name, if (xml) PtcProtocolStyle.XML else PtcProtocolStyle.LINE)"),
)
fun ptcDirectCallRejection(name: String, xml: Boolean): String =
    ptcDirectCallRejection(name, if (xml) PtcProtocolStyle.XML else PtcProtocolStyle.LINE)

/**
 * [ptcDirectCallRejection] 的无会话重载：按**进程级**当前风格取措辞。
 *
 * ⚠️ 已被 [ptcDirectCallRejectionFor] 取代：它不看后端，在原生 function calling 后端上
 * 会给出正文协议样例（模型照着写正文 → 调用不发生）。新代码一律用带 backend 的重载。
 */
@Deprecated(
    "改用 ptcDirectCallRejectionFor(name, backend)：必须按后端选方言",
    ReplaceWith("ptcDirectCallRejectionFor(name, backend)"),
)
fun ptcDirectCallRejection(name: String): String =
    ptcDirectCallRejection(name, ptcStyleOf(PresetPromptOverride.protocolStyle))

/**
 * 三态会话风格 → PTC 呈现风格的映射（两者一一对应，只是类型不同域）。
 *
 * 收口在一处的原因：ChatBridge 也要做同样的换算（会话级 [PresetPromptOverride.ProtocolStyle]
 * → [PtcProtocolStyle]），两处各写一遍 when，迟早会漏掉 JSON 分支——那正是本函数被抽出来的起因。
 */
fun ptcStyleOf(style: PresetPromptOverride.ProtocolStyle): PtcProtocolStyle = when (style) {
    PresetPromptOverride.ProtocolStyle.XML -> PtcProtocolStyle.XML
    PresetPromptOverride.ProtocolStyle.JSON -> PtcProtocolStyle.JSON
    PresetPromptOverride.ProtocolStyle.LINE -> PtcProtocolStyle.LINE
}

/** 按语言渲染程序内 SDK 段。 */
fun renderToolsSdk(tools: List<ToolDef>, language: PtcSdkLanguage = PtcSdkLanguage.JAVASCRIPT): String =
    when (language) {
        PtcSdkLanguage.JAVASCRIPT -> renderToolsSdkJs(tools)
        PtcSdkLanguage.PYTHON -> renderToolsSdkPy(tools)
    }

/**
 * 把可见工具投影成 **JavaScript（同步）** 风格 SDK 声明。
 *
 * 必须与 run_code 的默认语言（in-JVM Rhino，javascript）一致：Rhino 不支持 async/await，
 * 因此这里是**同步契约**（`const r = tools.x({...})`），并显式提示不要写 await/Promise。
 */
fun renderToolsSdkJs(tools: List<ToolDef>): String {
    // 参数 map 的插入序也决定签名字节：MCP 重连后 properties 顺序可能变。
    // 先走稳定化（按参数名排序 + 递归抹日期/时刻），别让 SDK 段在稳定 system 里抖动。
    val stableTools = stableToolDescriptions(tools)
    // 排除 run_code（入口本身）与 PTC 豁免工具（agent_complete/agent_progress 应**直调**，
    // 不应教模型把它们包进 run_code —— 那会走内层 dispatch，与终止协议契约错位）。
    // 再按 ToolGroups 收敛到「核心工具」：签名逐条平铺是本段最大的固定开销，
    // 而按需目录（ToolCatalogIndex.renderDeferredIndex）能给出同样可用的信息。
    val visible = ToolCatalogIndex.eagerTools(stableTools)
    val sb = StringBuilder()
    sb.append("### 程序内工具 SDK（JavaScript，同步）\n\n")
    sb.append("通过 `tools.工具名({ 参数: 值 })` 调用以下**核心工具**（签名已完整列出，可直接照抄）。\n")
    sb.append("调用约定：**同步返回字符串，不要写 await/Promise**；失败抛 `ToolCallError`（带 `toolName`），可在程序内 try/catch。\n")
    sb.append("用 `print` / `console.log` 输出日志，用 `return` 返回结构化结果；子调用次数上限 200、单个子调用超时 280 秒。\n")
    // 一次程序里做多步（比并发更基础）：不写清楚，模型会把「读→改→验」拆成三次 run_code，
    // 退回多轮往返——那正是 PTC 要消灭的开销。并发原语紧跟着一起写，别让它埋到段尾。
    sb.append("**一次程序里做多步**：读文件 → 改 → 回读验证、先搜再改、循环处理多个目标，都写进**同一个** run_code 程序里用普通 JS 串起来（`var a = tools.read_file({...}); var b = tools.edit_file({...}); return ...`）。**不要把每一步拆成一次 run_code** —— 那等于退回多轮往返，白付上下文。\n")
    // 批量原语：官方靠 Promise.all，我们给同步形态的 tools.parallel。
    // 不写清楚模型只会 for 循环串行调，于是「读 5 个文件」这种任务被拆成多次 run_code ——
    // 那正是「程序内调用」本该消灭的开销。
    //
    // 上限必须**连同「不必自己分批」一起写**：只写「上限 10」会诱发模型手动拆成
    // 10 个一批 —— 那等于亲手把并发废掉，正是本次要消除的行为。
    // 数字取自 [com.mcp.ptc.PtcConcurrencyPolicy.MAX_PARALLEL_SUB_CALLS]（默认 10），
    // 改那个常量时记得同步这句 —— 文案与实现分家，模型就会按旧数字做决策。
    sb.append("**批量并发**：`tools.parallel([{name, args}, ...])` 一次发一批，结果按入参顺序返回 `[{ok, value} | {ok, error}]`。只读工具（read_file / list_files / grep / search_files / glob / web_search 等）会真并发跑，**同一时刻最多 10 个、更多的自动分波排队** —— 所以整批一次交上来即可，**不必自己分批**（自己按 10 个一批拆开就等于放弃了并发）。有副作用的（写文件 / shell / 会话状态）自动独占、成为屏障，不会与别的调用重叠。逐条成败、**不抛异常**——失败项自己带 error，成功的项照常拿 value。其余情况照常逐个 `tools.名字({...})` 同步调用。\n")
    // 沙箱边界必须显式告知：Rhino 最出名的能力就是 Java 互操作，本引擎却刻意全禁。
    // 不写清楚，模型会写出 java.util.Base64.getEncoder() 之类代码，然后拿到
    // 「Cannot call property getEncoder in object [JavaPackage ...]」这种看不懂的错，无法自愈。
    sb.append("**沙箱边界**：禁止访问 Java 类（`java.*` / `Packages` / `importClass` / `Java.type` 均不可用），也没有 `require` / `process` / `fetch` / `Buffer`；宿主能力只能经 `tools.*`。\n")
    sb.append("拼大段文本别用模板字符串：内容里的 ${'$'}{...} 会被真插值并抛 ReferenceError。\n")
    sb.append("需要 base64 / 时间戳 / 文件读写时，一律走 `tools.*` 里的对应工具，或在程序内用纯 JS 自己实现。\n")
    // 语法缺口同样是实测出来的：最坑的是 for (const x of arr) 解析失败，而 let/var 形式正常。
    sb.append("**语法子集**：Rhino 的 ES6 不完整——`for (const x of arr)` 要写成 `for (let x of arr)`；展开 `[...a]`、`class`、函数默认参数均不支持；`const`/`let`、箭头函数、模板字符串、解构、`for...in`、`forEach` 可用。\n")
    // 最小可运行示例：禁令说「不要 await」不如给一行能直接抄的样例——
    // 模型对样例的服从度远高于对禁令的服从度。
    // 用 raw string 写整个示例块：里面全是双引号、反引号与转义反斜杠，
    // 走普通字符串得逐处转义，漏一处就是编译错误（本次改写时确实踩了）。
    sb.append(MINIMAL_JS_EXAMPLE)
    for (t in visible) {
        sb.append("- ").append(ToolCatalogIndex.renderToolSignature(t, PtcSdkLanguage.JAVASCRIPT)).append('\n')
    }
    sb.append(ToolCatalogIndex.renderDeferredIndex(stableTools, PtcSdkLanguage.JAVASCRIPT))
    return sb.toString()
}

/**
 * 把可见工具投影成 Python 风格 SDK 声明（程序内 `tools.xxx()` 的签名）。
 */
fun renderToolsSdkPy(tools: List<ToolDef>): String {
    val stableTools = stableToolDescriptions(tools)
    // 与 [renderToolsSdkJs] 同一套分层：核心平铺 + 目录索引，避免 python 语言会话独享全量签名。
    val visible = ToolCatalogIndex.eagerTools(stableTools)
    if (visible.isEmpty() && ToolCatalogIndex.deferredTools(stableTools).isEmpty()) return ""
    val sb = StringBuilder()
    sb.append("### 程序内工具 SDK（Python）\n\n")
    sb.append("通过 `tools.工具名(参数)` 调用以下**核心工具**（签名已完整列出，可直接照抄）。\n")
    sb.append("必填参数在前、可选参数带默认值；返回字符串，失败时抛异常，可在程序内 try/except。\n")
    sb.append("子调用次数上限 200、单个子调用超时 280 秒。\n\n")
    for (t in visible) {
        sb.append("- ").append(ToolCatalogIndex.renderToolSignature(t, PtcSdkLanguage.PYTHON)).append('\n')
    }
    sb.append(ToolCatalogIndex.renderDeferredIndex(stableTools, PtcSdkLanguage.PYTHON))
    return sb.toString()
}

/**
 * SDK 段里的最小可运行 JS 示例（Rhino 同步契约）。
 *
 * 为什么单独抽成常量：它要在 Kotlin 源码里原样出现 JS 代码，含双引号、反引号与 `${}`。
 * 用 raw string 是唯一能整段照抄不转义的做法。
 *
 * 顺带一个坑：示例里刻意**不出现** `${...}` 模板字符串——那既是 Rhino 语法子集的禁区，
 * 又会在本文件编译期被 Kotlin 当成插值解析。要在 raw string 里写字面的 `${`，
 * 必须写成 `${'$'}{`，一个字符之差就是「示例里能跑」与「整个模块编译失败」的分界。
 */
private val MINIMAL_JS_EXAMPLE = """
    |**最小示例**（直接照抄这个写法）：
    |
    |```js
    |// 一个程序里串起多步（读 → 改 → 验证），不是每步一次 run_code
    |const before = tools.read_file({ path: "/abs/path.txt" });   // 同步：直接取返回值，不要 await
    |print(before);                                                // 打日志
    |
    |try {
    |  const hits = tools.grep({ pattern: "TODO" });              // 失败抛 ToolCallError
    |  print(hits);
    |} catch (e) {
    |  print("失败: " + e.message);
    |}
    |
    |const edited = tools.edit_file({ path: "/abs/path.txt", old_string: "TODO", new_string: "DONE" });
    |const after = tools.read_file({ path: "/abs/path.txt" });    // 改完回读验证，同一个程序里
    |
    |const files = tools.list_files({});
    |for (let x of files.split("\n")) { print(x); }               // 注意是 let，不是 const
    |
    |return after;                                                 // 用 return 返回结果
    |```
    |
""".trimMargin()
