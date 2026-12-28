# 工具系统评审：概念与工具形式（agent-toolbox-kotlin）

> 范围：`ToolDef/ParamSpec` DSL、`ToolCatalog`、`SessionToolboxes`、`ToolGroups`、`ToolCatalogIndex`、
> 协议层（cn/xml/json/custom）、`ToolPrefs/Preset` 三层门控，以及 153 个已声明工具的形状。
> 结论按「改不改得动 / 值不值得改」排序，不是 bug 清单。

## 0. 现状数字（本次实测）

| 项 | 值 |
|---|---|
| 已声明工具（去重、非测试） | 153 |
| 直接平铺进提示词的（EAGER） | 43 |
| 只进「按需目录」的 | 110 |
| 浏览器原子工具 | 36 |
| 微信工具 | 12 |
| 平均参数个数 | 5.38（最多 browser_devtools 16 个） |
| 手写 `{"error":...}` 信封 | 296 处 / 30 个文件 |
| 纯文本失败串（不走信封） | 62 处 |
| 把 JSON 塞进 `string` 参数 | 2 个（batch_execute.tools、agent_workflow.steps） |

## 1. 最值得改的一条：工具的能力标签没进 `ToolDef`

现在 `ToolDef` 只有 `name / description / parameters / handler` 四个字段。而全仓有 **9+ 份按工具名硬编码的集合**，
分别回答不同问题：

| 问题 | 集合 | 位置 |
|---|---|---|
| 能不能在计划态跑 | `MUTATING_TOOLS` / `PLAN_MODE_BLOCKED` | ToolGroups |
| 能不能并发 | `PARALLEL_SAFE` / `ALWAYS_EXCLUSIVE` | PtcConcurrencyPolicy |
| 要不要平铺签名 | `EAGER_GROUPS` / `isEagerForPrompt` | ToolGroups |
| 默认开不开 | `DEFAULT_OFF_GROUPS` | ToolGroups |
| 是不是委派族 | `SUBAGENT_TOOL_NAMES` | AgentCapability |
| 团队模式补哪些 | `TEAM_TOOLS` | SessionToolboxes |
| 要不要追加待办快照 | `excludedTools`（**两份，各 21 条，逐字相同**） | ChatBridge + AgentOrchestrator |
| 自定义页面能调什么 | `ALLOWED_TOOLS` | CustomPageFragment |
| 大结果要不要外置 | `SKIP_TOOLS` | ToolResultSpill |

**已经出现的漂移（实测）**：

| 位置 | 失效或重复的名字 | 后果 |
|---|---|---|
| `CustomPageFragment.ALLOWED_TOOLS` | `current_time`（真名 `get_current_time`）、`memory_search`（真名 `mind_search`） | 自定义页面这两个能力永远返回「该工具不允许调用」 |
| `ToolGroups.BROWSER_ADVANCED` | `browser_events`、`browser_http_get` | 组里混着两个不存在的名字，没人发现 |
| `ChatBridge.excludedTools` / `AgentOrchestrator.excludedTools` | `delegate_to_agent`、`agent_cancel` 已下线；两份名单 21 条逐字相同 | 名单没人维护就一直烂 |
| `ToolResultSpill.SKIP_TOOLS` | `read` / `cat` / `type` / `readfile` / `read_text` 都不是本仓工具名 | 除 `read_file` 外对其它读工具不生效 |

补充：`PtcConcurrencyPolicy.PARALLEL_SAFE` 里含 `tool_catalog` 本身不算错（它确实只读），但它说明这份清单
也在手工维护，和 `ToolGroups` 的只读判定是两套口径。

这类错误**没有任何症状**：名字拼错 = 规则静默失效，工具照常出现、照常不被拦。

**建议的形式改动**（改动量小、收益最大）：

```kotlin
enum class ToolCapability { READ_ONLY, MUTATING, EXCLUSIVE, DEFER_PROMPT, DEFAULT_OFF, SUBAGENT_FAMILY }

data class ToolDef(
    val name: String,
    val description: String,
    val parameters: Map<String, ParamSpec>,
    val capabilities: Set<ToolCapability> = setOf(),   // ← 新增，默认空
    val handler: suspend (JsonObject) -> String,
)
```

DSL 加一行 `capability(ToolCapability.READ_ONLY)`，然后：

- 各判定函数改成 `t.capabilities.contains(...)`；
- 保留现有 `Set<String>` 作为**过渡**，但要加一条单测：集合里的每个名字都必须在 `catalog.all()` 里（这一条断言就能抓出上面 4 处漂移）；
- 平铺/并发/计划态三处直接读标签，名字清单随之删掉。

顺带把 `ContractEntry.readOnly` 落地：那个字段现在**恒为 false**（core.kt:357 写死），
本意就是「工具是否只读」，跟 `ToolCapability.READ_ONLY` 是同一件事。

## 2. 工具结果没有统一信封，「失败」有两种写法

同一个 dispatch 出口，工具失败可以返回三种东西：

1. `{"error":"..."}`（296 处手写，或 `errorResult()`）；
2. 纯文本「浏览器不可用：…」「导航失败：…」（62 处，集中在 BrowserTools / WebBrowser）；
3. 抛异常（由 `handlerFailureMessage` 渲染成第 1 种）。

后果不是「不好看」，而是**判据不准**：`toolResultIsError()` 只认第 1 种（JSON 里有 `error` 键，或文本以 `{"error"` 开头）。
第 2 种在以下位置被判成**成功**：

- `ChatBridge` 的重复失败熔断（`RepeatFailureGuard` 不计失败，无限重试同一个坏调用）；
- `BatchTools` 的 `depends_on` 条件与 `when=failure` 判断；
- 前端工具卡片上的「✓ / ✗」标记。

**建议**：

- 给 handler 一个 `ToolResult` 返回类型（`Ok(text)` / `Err(text, retryable)`），DSL 的 `handler { }` 保持现在签名但内部包一层；
- 或者在过渡期只做一件事：把 `toolResultIsError` 的判据改成「JSON 有 error 键 **或** 首行匹配 `失败/不可用/错误`」——一行改动就能让 62 处生效；
- 更彻底的做法是让 dispatch 侧接管：handler 返回 `Result`，出口统一序列化，工具作者不再手写 JSON。

## 3. 参数 schema 的能力比工具作者用得上的少

现状：`ParamType.JSON` 只有 6 个工具用（其中 3 个是示例工具），而 `multi_edit` / `ask_user` 的注释里明确写着
「因为 array 声明会被校验层以『期望 array 实际 string』拒绝，所以改用 json」——**这是绕过 schema 的技巧，不是设计**。

真正的缺口是：**协议层把数组/对象参数序列化成字符串**，导致声明 `array` 反而更不安全。
修法有两层：

- 短期：`ParamSpec` 加 `val arrayAcceptsJsonString: Boolean = false`，由校验器在 type 检查前先把「JSON 数组文本」解析成数组（lenient）；
- 长期：`batch_execute.tools`、`agent_workflow.steps` 这类结构化参数改成 `array(element=OBJECT, ...)`，
  与 `ask_user.questions` 用同一套嵌套 DSL，删掉各工具里的 `safeJsonArray` / `parseSteps` 手写解析。

顺带两处形式问题：

- `read_file.expand_blocks` 声明成 `string + enumValues=["true","false"]`，应为 `boolean`（布尔写成字符串枚举，模型只能照抄字面量）；
- `read_file` 有 10 个参数、其中 6 个是「模式互斥」的（`mode` / `start_line` / `end_line` / `head_lines` / `tail_lines` / `expand_blocks` / `content_pattern` / `context_lines` / `return_format`）。
  这是「一个工具塞了 5 个工具」，应拆成 `read_file`（路径 + 范围）与 `read_file_block`（按内容锚定 + 上下文窗口）。
  同样的形状出现在 `browser_devtools`（16 参数）、`browser_extract`（15）、`browser_wait`（12）。

## 4. 五套执行器、两套后台任务，模型要自己选

**「跑命令」有 5 个入口**：`run_bash` / `run_bash_persistent` / `run_bash_bg` / `async_task_submit` / `run_root`。
**「查后台任务」有 2 套**：`bash_task_*`（bash 注册表）与 `async_task_*`（通用注册表），两边还互相写了跨表兜底代码：

- `bash_task_status` 发现 `task_` 前缀就去 `AsyncTaskManager` 查；
- `bash_task_logs` 同样跨表读日志；
- `bash_task_kill` 也有一份。

这等于承认「两个注册表本该是一个」。而且 `async_task_submit` 的 `type` 参数目前只支持 `bash`（其它值直接报错），
即「通用任务协议」的通用性还没兑现。

**建议形式**：

- 合并为一个 `task_*` 家族（submit / status / logs / cancel / list），`kind` 参数区分 `exec`（一次性）/ `service`（常驻）/ `shell`（持久会话）；
- `run_bash`（同步、短命令）保留为独立工具，因为它的语义是「我等结果」，不该混进任务表；
- 三个 `run_bash_*` 变体 + `async_task_*` 五件套 → 从 8 个工具压到 6 个，且模型不再需要在「时长 / 是否需要 cwd / 是否需要常驻」三张表之间心算。

## 5. 聚合工具与 PTC 折叠重复发明了同一种东西

现在有三层「批量」：

- `batch_execute`：声明式拓扑排序 + `$ref` 传值 + `when` 条件；
- `agent_workflow`：同一套声明语法，但每步起一个子 Agent；
- `run_code`：真程序（任意控制流、循环、并发 `tools.parallel`）。

`batch_execute` 能表达的，`run_code` 都能表达且更自然；`batch_execute` 独有的只有「原子 + 回滚」，
而它的回滚实现和 `run_code` 的失败恢复并不共享。PTC 会话里 `batch_execute` 基本是净负担
（占提示词预算、模型要判断用哪个）。

**建议**：`batch_execute` 默认关闭（进 `DEFAULT_OFF_GROUPS`），或只在**非 PTC** 会话注册；
`agent_workflow` 保留（它管的是「多个子 Agent」，不是「多个工具」）。
同一个判断标准可以推广成一条规则：**工具形状的取舍标准是「能不能被 run_code 表达」**——
能被表达的批量/循环类工具应当折叠，不能表达的（外部副作用、需要人拍板）才留成独立工具。

## 6. 门控有三层，但没有一处能回答「它为什么不在」

一个工具最终能不能被模型看到，要过：`ToolPrefs`（用户开关 + 组默认）∩ `Preset.allowedTools`（预设白名单）
∩ `AgentCapability`（后端能力）∩ `SessionToolboxes.TEAM_TOOLS`（团队开关）∩ `DEFAULT_OFF_GROUPS`。

这五道闸各写一份 `when/if`，**都不留原因**。用户看到的现象是「工具页里开关是开的，模型却说没有这个工具」；
模型看到的现象是 `unknown tool`（`ToolRepair.unknownTool` 会列相似名，但不会说为什么）。

**建议**：让 `ToolRuntime` 提供一个 `explain(name): GateDecision`，返回第一个拦下它的闸 + 一句人话原因，三处消费：

- 工具页置灰时的提示气泡（现在只有「灰」没有「为什么」）；
- `unknownTool` 的修复文本（补一句「该工具当前因 X 未注册」）；
- `RouterPulse` 自检（已有「说清为什么」的先例）。

## 7. 协议层的抽象值不值得，值得说清楚

三套文本协议（中文四行 / XML / JSON）+ 一套自定义解析器，解析层「几套都认」，提示词层只教一套。
这个设计的成本是**四份解析器 + 四份剥离器 + 四份提示词指南**（PtcPresentation 里 `PTC_ONLY_RULE` 就写了 4 份同义文案）。

值得吗？从「用户可换协议」这个产品目标看是值得的，但**实现上可以少写三份**：

- 四份 `PTC_ONLY_RULE*` 只有语法示例不同，正文完全同义 → 抽成 `ptcOnlyRule(style)`，示例按 style 取；
- `parseToolCall*` 四个入口的返回类型与错误语义应统一到 `ParsedCalls(calls, foreign, syntaxErrors)`，现在各自返回各自的形状。

这一条不紧急，但它是「下次再想加第五套协议」时会不会失控的决定因素。

## 8. 小处但会持续咬人的

- **`ToolScanner`（注解式工具定义）从未被生产使用**：只出现在 demo 与 examples 里。要么用它（`@Tool` 写起来比 DSL 短），要么删掉——留着会让新人以为有两条路。
- **`tools` 里 6 个示例工具默认注册**（calculator / get_current_time / string_length / http_request / web_search / web_fetch）。前三个是玩具，`get_current_time` 对模型无价值；已按组默认关，但仍在「教学示例」组里占一行。
- **`browser_*` 36 个工具仍全量进目录**（虽然已声明「下线，统一走 browser-use 技能」），`ToolCatalog` 里 `addAll(browserTools(context))` 还在。目录与提示词预算被这 36 个名字吃掉一部分；建议直接不进目录，或整组默认关。
- **错误文案语言不一致**：`handlerFailureMessage` 输出中文，`unknownTool` 混用中英（`工具 'x' 不存在` vs `Tool not found`），建议统一为中文 + 英文工具名。
- **`ToolRenames` 的 `EXACT` 是空表**，只剩前缀映射；注释里描述的场景（预设白名单归一）实际只覆盖了微信前缀这一种。

## 9. 建议的动手顺序

| 顺序 | 改动 | 影响面 | 风险 |
|---|---|---|---|
| 1 | 给 9 份按名清单加「名字必须存在」的单测 | 纯测试 | 无 |
| 2 | `toolResultIsError` 扩展为「首行失败关键词」 | 一行 + 一个测试 | 低（会多判一些为失败，正是意图） |
| 3 | 合并 bash_task_* / async_task_* 为一个家族 | 5 个工具定义 + 2 处跨表兜底 | 中（要改 UI 里的任务列表） |
| 4 | `ToolDef.capabilities` 落地，清单逐步改读标签 | 贯穿全仓，但可分批 | 中 |
| 5 | `batch_execute` 默认关（非 PTC 才注册） | 一处 | 低 |
| 6 | `explain(name)` 门控解释 | 新增一个小接口 | 无 |

第 1、2、5 条加起来约半天，能消掉「规则静默失效」这一类最贵的 bug。第 4 条是这个系统真正的形式债，
但它可以按「改一处判定、留一条兼容」的方式慢慢推进，不必一次做完。