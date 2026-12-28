# DeepSeek Harness「一切插件化」对照调研

> 调研对象：[deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness)（`dsh`，MIT，0.2.1-alpha.1，developer preview）
> 目的：理解其「Everything is a Plugin」架构，对照本仓库（mcp）现状，给出可选的演进路径。
> 本文**只做分析与方案，不改任何代码**。

---

## 1. 调研结论摘要

一句话：**dsh 把「产品」本身降级成了一个可被替换的组装结果**——不存在特权内核，扩展方式是把插件挂在其他插件旁边。

本仓库与它的差距不在功能多少（我们的工具数 133 个，远超一般 agent 项目），而在**连接方式**：

| 维度 | dsh | mcp 现状 |
|---|---|---|
| 工具注册 | `ctx.tools` 运行时注册表，插件卸载即撤销 | `ToolCatalog` 编译期 `add(...)` 硬编码 70+ 个 import |
| 能力接缝 | 约 40 个 `ctx.*` seam，每个都有「定义/提供方/消费方」三角色 | 5 个 `var xxxProvider: (() -> T)?` 注入点 |
| 组合方式 | profile + bundle + `cordis.patch.yml` 分层叠加 | 预设 JSON（`presets/*.json`）控制提示词与工具白名单 |
| 可逆性 | 注册即副作用，卸载自动撤销 | 进程内单例，无生命周期概念 |
| 会话标题 | `ctx.sessionTitle` 是 seam，有 2 个提供方实现 | 刚加的实现（本次提交），写死在 ChatBridge |

**核心判断**：本仓库已有的「依赖注入反转」（AGENTS.md §1.3）方向是对的，但它只是插件化的**必要不充分条件**——注入解决了「谁提供」，没解决「何时加载、可否卸载、如何组合」。

---

## 2. dsh 的架构要点

### 2.1 底座是 Cordis，不是「自己写的插件框架」

Cordis 是 dsh 的底层框架，核心抽象是**服务（service）+ 事件（event）+ 可逆副作用**：

- 插件向共享 `ctx` 贡献服务；
- 服务用 `ctx.xxx` 键访问，插件之间不直接互相 import；
- **注册是副作用，插件卸载时自动撤销**（这是「可逆」的含义）。

这一条决定了 dsh 的关键性质：不需要给内核打补丁，因为**没有内核**。

### 2.2 Profile / Bundle：组装而非配置

运行中的 dsh 是一棵**插件树**，由启动时按序叠加的层组成：

```
空条目列表
  → profile 列出的每个 bundle（按序）
  → profile 自己的 cordis.patch.yml
  → home 级 cordis.patch.yml
  → 任意 --patch overlay
```

- **profile**：具名组装（`web` / `headless` / `sdk` / `sdk-minimal` / `acp`），存在 Harness home 里；
- **bundle**：Cordis 配置项 + 挂载代码的分发格式，`package.json` 的 `dsh.bundle` 字段声明；
- patch 按 **id** 定位条目、替换其整个 config，或插入新条目。

有个很说明设计取向的细节：**`sdk-minimal` 刻意不应用 `dsh-base`**，它拥有完整的显式配置树。这是为「我需要精确控制每一个插件」的场景留的口子。

`dsh --profile web --dump-config` 打印出的任何条目都能被自己的 patch 替换——这就是「一切插件化」的可见形态。

### 2.3 能力 Seam：三角色模型

dsh 文档对 seam 的定义很精确：

> 一个 seam 是一项可替换能力，包含三种角色：声明接口的 **Service Definition**、实现它的 **Service Provider**，以及使用它的 **Consumer**（通常是面向模型的工具）。一个包可以合并承担多个角色，但**单一角色本身不是 seam**。

这条区分很重要：只抽出接口不算插件化，必须三者齐备。

几个代表性 seam（完整约 40 个，见附录 A）：

| ctx 键 | 提供方数量 | 说明 |
|---|---|---|
| `ctx.llm` | 3（deepseek / pi-ai / replay） | 适配器注册，agent-loop 与压缩功能调用提供方无关的流服务 |
| `ctx.fs` | 3（local / sandbox / ssh） | `tool-fs` 通过它读写，不直接碰文件系统 |
| `ctx.subagents` | 6（spawn / fork / acp / codex / claude-code / dsh-sdk） | 从新建子 agent 到把轮次委派给另一个产品 |
| `ctx.subprocess` | 2（local / ssh） | Bash、PTY、LSP、外部 subagent 全走这里 |
| `ctx.shell` | 3（bash-local / bash-sandbox / pwsh-local） | 换提供方即可替换整个执行世界 |
| `ctx.storage` | 2（json / sqlite） | 后端并列注册，数据形态挂载到枢纽上 |
| `ctx.sessionTitle` | 2（first-prompt / all-prompts） | 正是我们刚做的功能，在 dsh 里是一个 seam |

**seam 的威力在组合**：dsh 文档举的例子是——文件系统与进程提供方共享同一个执行世界，所以把它们指向远程沙箱，**Bash、PTY 和 LSP 会一并搬过去**，无需提供方专用 fork。

### 2.4 「新行为该放哪」映射表

dsh 有一张明确的归属表（原文摘录）：

| 目标 | 机制 |
|---|---|
| 添加模型提供方 | 在 `ctx.llm` 上注册适配器 |
| 添加面向模型的能力 | 在 `ctx.tools` 上注册，schema 自动进提示词组装 |
| 添加 shell 执行 | 注册 `ctx.shell` 后端 |
| 生成会话标题 | 注册唯一的 `ctx.sessionTitle` 提供方 |
| 拦截请求 / 工具 / 轮次 | 用 `agent/*` 或 `tools/*` 事件 |
| 添加持久会话状态 | 扩展 `SessionEventMap`，从日志渲染和回放 |

### 2.5 两条硬约束（值得抄的设计纪律）

**约束一：模型可见即已记录。**

> 每个模型请求都必须能从日志重建。新增模型可见输入需要会话事件。

**约束二：单一角色不是 seam。**

抽出接口却只有一份实现、且没有消费方——那是过度设计，不是插件化。

---

## 3. 本仓库现状盘点

### 3.1 规模

| 模块 | kt 文件 | 行数 |
|---|---|---|
| app | 140 | 47328 |
| core | 17 | 1970 |
| data | 8 | 994 |
| llm | 22 | 6222 |
| mcp-bridge | 12 | 1189 |
| tool-compiler | 48 | 7900 |
| litert | 6 | 514 |
| mnn | 7 | 443 |
| **合计** | **260** | **约 66560** |

工具定义：**133 个**。

### 3.2 已有的接缝（比想象中多，但不成体系）

```kotlin
// llm/src/main/kotlin/com/mcp/llm/LLMClientFactory.kt
var litertClientProvider: (() -> LLMClient?)? = null
var webAutomationDriverProvider: (() -> WebAutomationDriver?)? = null
var mnnClientProvider: (() -> LLMClient?)? = null

// core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt
var mcpContextProvider: (() -> String)? = null

// app/.../composition/ToolCatalog.kt（构造参数）
private val toolboxProvider: () -> Toolbox,
private val mcpRegistryProvider: () -> com.mcp.McpRemoteRegistry
```

另有 `data` 模块的 `PersistenceBackend` / `PersistenceCoordinator`（这是全仓库最接近 dsh seam 的地方——有接口、有实现、有消费方），以及 `CapabilitySeam.kt`（能力注册与选择）。

### 3.3 关键差距

**差距一：工具注册是编译期硬编码。**

`ToolCatalog` 有 70+ 个 import，注册形态是：

```kotlin
add(calculator())
add(currentTime())
add(runBash(context))
add(bashTaskStatus(context))
// ... 连续 130+ 行
```

后果：
1. 新增工具必须改 `ToolCatalog`（碰公共文件，易冲突）；
2. 无法按场景裁剪加载（所有工具永远在内存里）；
3. 没有卸载/重载概念；
4. 第三方无法在不 fork 的前提下加工具。

**差距二：没有生命周期，只有单例。**

dsh 的「注册即副作用、卸载即撤销」在本仓库没有对应物。我们的工具、Skill、MCP 注册都是进程内单例，`SkillManager` 加载技能后没有释放路径。

**差距三：组合靠预设 JSON，表达力有限。**

`presets/*.json` 能做的是「ptc / complete / restricted + allowedTools / protocolStyle / systemPromptOverride」。这覆盖了 dsh 的**提示词层**组合，但覆盖不了**服务层**组合（比如「这个会话用 sqlite 存会话、用远程沙箱跑 bash」）。

**差距四：注入点是手写 var，没有统一注册表。**

每个 provider 都是一个独立的 `var`，`LLMClientFactory` 里 3 个、`SystemPromptComposer` 1 个、`ToolCatalog` 2 个。加第 7 个注入点时，没有任何机制提醒你「该在启动时注册它」——`NoopWebAutomationDriver` 这类兜底就是为此存在的。

---

## 4. 可选演进路径（三档，按成本递增）

### 档位 A：工具注册去中心化（低成本，收益最直接）

**目标**：把 `ToolCatalog` 的 133 行 `add(...)` 变成注册表 + 分组贡献。

**做法**：
1. 定义 `ToolModule` 接口（名称、依赖的 ctx 能力、`contribute(): List<ToolDef>`）；
2. 各工具文件自己声明模块（或按现有分组包一层：文件类 / 任务类 / 浏览器类 / 待办类 / Agent 类 / MCP 类 / Skill 类）；
3. `ToolCatalog` 只保留「按顺序加载模块 + 应用预设白名单」的逻辑；
4. 预设的 `allowedTools` 白名单机制**保持不变**，继续作为裁剪入口。

**收益**：新增工具不动公共文件；为后续档位铺路。
**成本**：约 1-2 天，纯机械重构，行为等价。
**风险**：低。可先只做一层 `ToolModule` 包装，不改工具实现。

### 档位 B：统一能力注册表（中成本，架构收益最大）

**目标**：把散落的 `var xxxProvider` 收进一个 `CapabilityRegistry`（`CapabilitySeam.kt` 已经是雏形）。

**做法**：
1. 定义 `Capability<T>`（键、类型、默认值/缺失策略）；
2. 现有 5 个 provider 改走注册表；
3. **缺失策略显式化**：dsh 的纪律是「host 读取方要么在激活时要求该服务，要么在注册表缺席时明确失败」，我们目前是静默兜底（`NoopLiteRtClient`）——建议改为「启动时校验必需能力，缺了就报可读错误」；
4. 给注册表加生命周期：`register` / `unregister`，为 HMR 和技能卸载做准备。

**收益**：注入点从「约定」变成「机制」；为档位 C 的 profile 化打底。
**成本**：约 3-5 天。
**风险**：中。`LLMClientFactory` 的注入时机在启动路径上，改错会导致「后端选了但客户端为 null」。需保留现有兜底并补测试。

### 档位 C：Profile / Patch 组装（高成本，是真正的「一切插件化」）

**目标**：引入 dsh 那套「分层叠加 + patch 覆盖」的组装模型。

**做法**：
1. 定义 `Profile`（有序的 bundle 列表 + patch 文件）；
2. bundle 声明自己贡献的工具模块 / 能力提供方 / 设置卡片；
3. patch 按 id 覆盖配置；
4. 现有预设 JSON 作为 profile 的一个字段保留（提示词层），新增服务层组合能力。

**收益**：能表达「这个会话用远程沙箱 + sqlite 持久化 + 只加载 8 个工具」。
**成本**：2-4 周，且要重做启动路径。
**风险**：高。本仓库是 Android 单 App，没有 dsh 那种「Web / Headless / SDK / ACP」多载体需求——**这套重机制在手机端可能收益不抵复杂度**。

---

## 5. 我的建议

**做 A，观望 B，暂不做 C。**

理由：

1. **档位 A 的收益/成本比最高**。`ToolCatalog` 现在 133 行连续 `add()` 是全仓库最明显的「编译期耦合」，且它是纯机械重构，不触碰运行行为。做完之后「新增工具」从「改公共文件」变成「加一个模块」。

2. **档位 B 值得做，但要先想清楚缺失策略**。dsh 的「明确失败」纪律比我们的「Noop 兜底」更健康——但 `NoopLiteRtClient` 这类兜底是有意为之的（AGENTS.md §1.4「兜底实现返回明确的可读错误，不抛 NPE」）。两者不矛盾：**兜底对象应该是「用户没配置」，而不是「框架没接上」**。这个区分要在做 B 时定清楚。

3. **档位 C 不建议照搬**。dsh 的 profile/patch 机制是为「同一份代码服务 Web / Headless / SDK / 桌面 / ACP 五种载体」设计的——它的复杂度由多载体需求撑起来。本仓库是单一 Android App，预设 JSON 已经能表达大部分组合诉求。照搬会得到一个「配置层比功能层还复杂」的架构。

**唯一值得从 C 里单独摘出来的**：`dsh --profile web --dump-config` 那种**可观测性**——能一眼看到「当前跑的是哪棵树」。本仓库对应物是设置页的后端/预设展示，可以考虑做成一个「当前组合」只读视图。

---

## 6. 一个具体的反例：我们刚做的会话标题

本次提交的 AI 自动命名标题，在 dsh 里是一个 **seam**：

```
ctx.sessionTitle  ← service definition
  ├─ session-title-first-prompt-llm   ← provider
  └─ session-title-all-prompts-llm    ← provider
```

两个提供方分别对应「只用第一条消息」和「用全部消息」，用户按需替换。

我们的实现是**写死在 ChatBridge.maybeAutoTitle()** 里的：取第一条用户消息、中文 16 字、用当前激活档案。它完全能用，但如果哪天要「用全部消息生成」「用单独的便宜模型生成」，就得改 `ChatBridge`。

这正是 dsh 说的「单一角色不是 seam」——我们有了**实现**，没有 **definition** 和**替换点**。

**但也不该立刻抽象**：现在只有一个实现、一种策略。按 dsh 自己的纪律（三角色齐备才算 seam），此时抽接口属于过度设计。**等第二个提供方出现时再抽**，是更划算的时机。

---

## 附录 A：dsh 的 seam 全表（约 40 个，摘自 capability-seams.zh.md）

标注 `seam` 的是可替换能力，`core` 是主干服务。

| ctx 键 | 角色 | 说明 |
|---|---|---|
| `ctx.llm` | seam | 适配器注册，agent loop 与压缩调用提供方无关的流服务 |
| `ctx.fs` | seam | tool-fs 通过它读写，不直接碰文件系统 |
| `ctx.subprocess` | seam | Bash / PTY / LSP / 外部 subagent 全部走这里 |
| `ctx.shell` | seam | 面向模型的 shell 工具消费此 seam |
| `ctx.shellEnv` | core | 插件声明限定于 effect 作用域的 `DSH_*` 事实 |
| `ctx.terminals` | seam | 终端后端注册表 |
| `ctx.sandbox` | seam | 消费方交出即将 spawn 的确切 argv，后端包装它 |
| `ctx.sandboxPolicy` | core | 统一保存部署默认模式与工作区根 |
| `ctx.approval` | seam | 一次性权限决策走 `approval/request` waterfall |
| `ctx.permissionPresets` | core | 用户预设表，组合沙箱模式与审批策略 |
| `ctx.sessions` | core | 仅追加的 Session 实例，发出持久事件流 |
| `ctx.sessionPersistence` | seam | JSONL backend 把 SessionEvent 持久化 |
| `ctx.sessionQuery` | seam | 精确读取、过滤、追踪 |
| `ctx.sessionProjections` | core | 各领域注册状态驱动的折叠单元 |
| `ctx.sessionTitle` | seam | 确定性回退 + 唯一的可选异步提供方 |
| `ctx.tools` | core | 注册能力，负责 PTC mode 传输与执行流水线 |
| `ctx.systemPrompt` | core | 为每个步骤收集提示词部分与工具 schema |
| `ctx.agents` | core | 实时 Agent 句柄、创建/恢复工厂 seam |
| `ctx.agentLoop` | bundle | 唯一的具体循环插件 |
| `ctx.subagents` | seam | 提供方实现传输，6 个实现 |
| `ctx.storage` | seam | 各后端并列注册，数据形态挂载到枢纽 |
| `ctx.storageDomain` | core | 等待所有后端就绪后发布领域形态 |
| `ctx.credentials` | seam | 配置携带引用，提供方拥有实际值 |
| `ctx.deepseekAccount` | seam | Host 负责浏览器授权与本地凭证 |
| `ctx.authorization` | seam | flow 由知道如何取得凭据的插件注册 |
| `ctx.settings` | core | 从活动 profile 条目投影出配置表单 |
| `ctx.configEditor` | core | 在文件锁与 HMR 队列下持久化 profile patch |
| `ctx.mcpResources` | seam | 连接所有者提供的操作服务于共享资源工具 |
| `ctx.browserUse` | seam | 每个服务实例注册一个提供方拥有的名称 |
| `ctx.computerUse` | seam | 同上，各提供方拥有自己的模型工具 |
| `ctx.ptcRuntime` | seam | 用 Host 提供的异步绑定运行程序 |
| `ctx.attachments` | seam | 宿主在会话事件之前提交已接受的图片 |
| `ctx.fileReferences` | seam | 返回 Agent cwd 内仅含路径的补全候选 |
| `ctx.skills` | seam | 合并提供方的 skill 目录 |
| `ctx.commands` | core | 插件注册直接面向人的命令 |
| `ctx.compaction` | seam | 基础后端消费压力事件与错误恢复事件 |
| `ctx.tokenMeter` | core | 拥有按会话隔离的回放折叠区 |
| `ctx.sessionTelemetry` | seam | 捕获会话记录、脱敏后交给后端 |
| `ctx.otel` | service | 产品埋点与 Session 反馈适配器共用的上报通道 |

---

## 附录 B：参考链接

- 仓库：https://github.com/deepseek-ai/deepseek-harness
- 文档站：https://deepseek-harness.github.io/deepseek-harness/
- 架构文档：`docs/architecture.zh.md`
- 能力接缝：`docs/capability-seams.zh.md`
- Cordis 入门：`docs/cordis-primer.zh.md`
- 新行为归属表：架构文档「新行为的归属位置」一节
- 扩展实操手册：`docs/cookbook/extension-cookbook.zh.md`

---

*调研日期：2026-10-07。dsh 处于 developer preview，文档明确声明会有破坏性变更，本文引用的接口形态可能随版本变化。*
