# deepseek-harness 子 Agent 编排 —— 移植溯源表

> **这份表是「照抄」是否完成的唯一判据。** 每一行一个上游文件，状态为
> `full`（逐行照抄）/ `adapted`（照抄语义，改了宿主机制）/ `skipped`（不移植，附理由）。
> 上游只读参考：**`687f282e86`**（2026-10-17，`Merge pull request #6408 …release-dsh-0.2.1-rc.2`）。
> 本仓不引入上游任何代码为依赖，不改上游。

- 上游路径全部相对 `C:\Users\admin\Desktop\deepseek-harness`
- 校正：`packages/subagent/` 是**包组**（11 个包），不是单个包。
  真实路径是 `packages/subagent/subagent/src/`、`packages/subagent/tool-subagent/src/` 等。

---

## 1. 包拓扑（上游）

| 包 | 角色 | 本仓对应 |
|---|---|---|
| `subagent/subagent` | 接缝：provider 注册表、activation 管理器、投影、控制面 | `:core …/core/subagent/` |
| `subagent/tool-subagent` | 模型可见的委派工具（绑 provider） | `:core …/core/subagent/tool/` |
| `subagent/tool-subagent-control` | 全局名 `send_message` / `interrupt_agent` / `list_agents` | 同上 |
| `subagent-spawn-in-process` | 全新子 Agent（不继承父上下文） | `:app …/agent/subagent/KotlinSubagentProvider.kt` |
| `subagent-fork-in-process` | 继承父上下文已完成轮次前缀 | `:app …/agent/subagent/ForkSubagentProvider.kt` |
| `subagent-acp` / `-codex` / `-claude-code` / `-dsh-sdk` | 四个外部后端 | **契约照抄，实现不移植**（§5） |
| `core/session` / `core/agent-loop` / `session-query` | 事件溯源会话底座 | `:core …/core/session/` |

上游待移植规模：**6,013 行**（subagent src + 工具面）+ 约 1,100 行会话底座核心。

---

## 2. 会话底座（`:core …/core/session/`）

| 上游 | 行 | 本仓文件 | 状态 | 说明 |
|---|---:|---|---|---|
| `packages/core/session/src/index.ts` | 1366 | `SessionLog.kt` | adapted | 只取 append-only 日志 + 四个钩子（created/disposed/event/flush）；**不取** Agent 创建/驱动部分（上游 1366 行里大头是 agent 运行时，那部分对应我们已有的 ChatBridge） |
| `packages/core/session/src/known-event-types.ts` | 88 | `KnownEventTypes.kt` | full | 封闭事件类型表；未知类型除非信封带 `ignorable` 一律拒收 |
| `packages/core/agent-loop/src/inbox.ts` | 227 | `AgentInbox.kt` | full | `nextTurn`/`nextStep` 两条持久 FIFO，折自 `agent/inbox/spliced`，`claim(target, turn)` |
| `packages/core/agent/src/runtime-types.ts` | 371 | （并入 `AgentInbox.kt`） | adapted | 只取 inbox 相关声明与 `cancel({keepInbox})` 语义；其余是 agent 运行时类型 |
| `packages/session-query/session-query/src/observation.ts` | 345 | `SessionObservation.kt` | full | live/prepared、`inheritedEventCount`、projections、`retain()`、LRU + 租约钉住 |
| `packages/session-query/session-query/src/cold-read.ts` | 54 | `ColdRead.kt` | full | **`interruptedTurnClosers`** —— 把崩溃在半轮的日志补成平衡事件流。这是冷恢复能成立的**前提**，上游 54 行是全表最值钱的代码 |
| `packages/session-query/session-query/src/{cursor,config,sources,types}.ts` | — | 并入 `SessionObservation.kt` | adapted | 按需取子集 |

## 3. subagent 接缝（`:core …/core/subagent/`）

| 上游 | 行 | 本仓文件 | 状态 |
|---|---:|---|---|
| `subagent/src/types.ts` | 336 | `SubagentTypes.kt` | full |
| `subagent/src/error.ts` | 13 | `SubagentError.kt` | full |
| `subagent/src/descriptor.ts` | 251 | `SubagentDescriptor.kt` | full |
| `subagent/src/catalog.ts` | 157 | `SubagentCatalog.kt` | full |
| `subagent/src/projection.ts` | 177 | `SubagentProjection.kt` | full |
| `subagent/src/projection-types.ts` | 81 | `SubagentProjection.kt` | full（合并同文件） |
| `subagent/src/control-types.ts` | 138 | `SubagentControlTypes.kt` | full |
| `subagent/src/lifecycle.ts` | 162 | `SubagentLifecycle.kt` | full |
| `subagent/src/activation.ts` | 173 | `Activation.kt` | adapted（`ActivationPool` 改排队，见 §6-3） |
| `subagent/src/manager.ts` | **1418** | `SubagentManager.kt` | adapted（ctx → 构造注入） |
| `subagent/src/index.ts` | 625 | `SubagentRuntime.kt` | adapted（ctx → 构造注入） |
| `subagent/src/child-agent.ts` | 276 | `ChildAgent.kt` | adapted（`ctx.agents.create/resume` → `SubagentAgentFactory`） |
| `subagent/src/depth.ts` | 46 | `SubagentDepth.kt` | full |
| `subagent/src/structured.ts` | 144 | `StructuredCapture.kt` | full |
| `subagent/src/continuation-messages.ts` | 159 | `ContinuationMessages.kt` | full |
| `subagent/src/assistant-output.ts` | 69 | `AssistantOutput.kt` | full |
| `subagent/src/list-children.ts` | 127 | `ListChildren.kt` | full |
| `subagent/src/archive-admission.ts` | 86 | `ArchiveAdmission.kt` | full |
| `subagent/src/out-of-process.ts` | 202 | `OutOfProcess.kt` | full（契约，当前无外部后端在用） |
| `subagent/src/internal.ts` | 102 | `SubagentInternal.kt` | full |
| `subagent/src/client.ts` | 7 | — | skipped（浏览器安全类型再导出，Kotlin 无对应物；类型内容并入 `SubagentControlTypes.kt`） |
| （新增，本仓接缝） | — | `SubagentAgentFactory.kt` | new（见 §4） |

## 4. 工具面（`:core …/core/subagent/tool/`）

| 上游 | 行 | 本仓文件 | 状态 |
|---|---:|---|---|
| `tool-subagent/src/index.ts` | 484 | `SubagentTool.kt` | adapted（ctx → 构造注入） |
| `tool-subagent/src/model-selection.ts` | 182 | `ChildModelSelection.kt` | full |
| `tool-subagent/src/model-selection-state.ts` | 74 | `ModelSelectionPolicy.kt` | full |
| `tool-subagent/src/model-selection-settings.ts` | 54 | `ModelSelectionSettings.kt` | full |
| `tool-subagent/src/preset-selection.ts` | 88 | `PresetSelection.kt` | full |
| `tool-subagent/src/list-models.ts` | 107 | `ListSubagentModelsTool.kt` | full |
| `tool-subagent-control/src/index.ts` | 107 | `SubagentControlTools.kt` | adapted |
| `tool-subagent-control/src/list-agents.ts` | 168 | `ListAgentsTool.kt` | adapted |

### 工具面切换对照

| 旧工具 | 新工具 | 变化 |
|---|---|---|
| `delegate_to_agent(agent_type, task, starting_directory, label, model, max_tokens, output_json)` | `subagent(agent_type, description, prompt, starting_directory, label, model, reasoning_effort, output_json)` | `max_tokens` 换成了 `reasoning_effort`（照抄上游的路由三字段）；2026-11 补上真正的下发通路（`ChildLlmRoute.reasoningEffort` → `LLMConfig.reasoningEffortOverride` → `ReasoningEffort.plan`），此前该参数只收不用 |
| `agent_cancel(task_id: Int)` | `interrupt_agent(subagent_id: String)` | 类型与语义都变了（取消当前轮 vs 取消任务） |
| `agent_status(task_id: Int)` | `agent_status(subagent_id: String)` | 同名不同参 |
| `list_agent_types` | `list_subagent_types` | — |
| `send_message(task_id: Int)` | `send_message(subagent_id: String)` | 同名不同参 |
| `list_agents` | `list_agents(subagent_id? / scope)` | 同名不同参 |
| `agent_complete` / `agent_progress` / `agent_workflow` | **保留** | 本仓增量，deepseek-harness 无对应物 |

**新旧同名工具绝不并存**：模型会同时看到两份语义重叠、参数还不同的工具，
有一半概率选错——那比只有一套糟糕得多。旧实现的代码（`AgentOrchestrator.delegateAsync` 等）
留到 Phase 6 随旧文件一起下线；`agent_workflow` 仍在用它们。

## 5. 明确不移植

| 上游 | 理由 |
|---|---|
| `subagent-acp` / `subagent-codex` / `subagent-claude-code` / `subagent-dsh-sdk` 实现体 | Android 上没有这些 CLI。**`SubagentProvider` 契约与能力位矩阵照抄到位**，将来「PRoot 里跑 agent CLI 作为子 Agent」直接填实现 |
| `packages/client/ui-subagent`（React） | 本项目 UI 是 Android View。改由既有 `AgentLifecycle` 事件总线 + 目录投影驱动 |
| `packages/web` / `apps/*` / `packages/experimental/tool-agent-team` | 不在「子 Agent 编排」范围 |
| 上游 `packages/workflow` | 我们的 `agent_workflow` DAG 保留为扩展（见 §6-6） |

## 6. 七处不得不改

| # | 上游写法 | 本仓改成 | 原因 |
|---:|---|---|---|
| 1 | Cordis `ctx.get()` / `ctx.on()` | 构造器注入 + 进程级 object 单例 | 无插件容器。已有先例 `LLMClientFactory.webAutomationDriverProvider`（AGENTS.md §1.3） |
| 2 | `ctx.agents.create()/resume()` | 注入 `SubagentAgentFactory` | **照抄的正确边界**：上游 seam 自己不跑 LLM 循环，委托给 agent 包。我们的「创建 agent」= 发起 LLM 循环，现有 `AgentOrchestrator.runAgentInner` 原封不动作为第一个实现，**执行体一行不改** |
| 3 | zod `.strict()` / `assertKnownKeys` | `@Serializable` + 手写 `assertKnownKeys` | 无 zod 依赖 |
| 4 | `AbortSignal` | kotlinx `Job` / `CancellationSignal` | — |
| 5 | `WeakSet` 血缘 | `WeakReference` 集合 | — |
| 6 | `crypto.randomUUID()` | `java.util.UUID` | — |
| 7 | React UI 投影 | `AgentLifecycle` 事件 + 目录投影 | 本项目 UI 是 View |

## 7. 保住本仓已有的增量（照抄 ≠ 把更强的换掉）

| # | 增量 | 上游对照 |
|---:|---|---|
| 1 | `statsFooter()` 遥测（轮次/工具调用/耗时/tokens，usage 未知整项省略） | `SubagentResult` 只有 4 字段，**零遥测**。塞进 `SubagentResult.telemetry`，不动那 4 个字段 |
| 2 | `QUEUE_TIMEOUT` / `SKIPPED` 终态 | 上游只有 5 种。`SubagentStopReasonMap` 照抄过来是可扩展接口，加实现天然合法 |
| 3 | 并发**排队**而非拒绝（100ms 轮询） | 上游直接抛 `ACTIVATION_LIMIT_REACHED`。我们的取舍是对的：5 步工作流第 5 步不该被判失败 |
| 4 | `maxRounds`（默认 8）+ `timeoutMs` 墙钟（默认 180s） | 上游两者都没有 |
| 5 | `agent_progress`（0–100%） | 无 |
| 6 | `agent_workflow`（DAG + `{{step}}` + `when`） | 不在 subagent 面里，另起 `packages/workflow` |
| 7 | `AgentType` 分类 + `permissionCeiling` 只读闸门 | 对应上游 `persona` + `toolFilter`，作为 `SubagentComposition` 字段 |
| 8 | `agent_complete` / `agent_progress` 子侧工具 | 上游靠 `assistant-output.ts` 折最后一条 assistant 消息，照抄后作为**兜底输出选择器**；`agent_complete` 保留为主路径 |
| 9 | `ChildMode.UNKNOWN` 降级 | 照抄上游 catalog v1 `mode:'unknown'` 后自然等价 |

## 8. 数据格式

- 每个子 Agent 一个 append-only JSONL：`<filesDir>/subagent/<childId>.jsonl`
- 首行 header（复用 `data/persistence/SessionLogHeader`，扩展 `parentSession`/`origin`/`delegationDepth`/`cwd`/`isSeeded`/`inheritedEventCount`）
- 事件行两族共存：`type:"message"`（子 Agent 自己的 transcript，`messagesOf()` 已按 type 过滤）
  与 `subagent/descriptor`(v3) / `subagent/catalog`(v0/v1/v2) / `agent/inbox/spliced`
- **`.data` 唯一改动点**：`SessionEventLog.scan()` 增加一层按 `type` 分派 codec；
  三种历史磁盘格式的兼容分支保持不动

## 9. 进度

| 阶段 | 状态 | 证据 |
|---|---|---|
| Phase 0 冒烟门 + 本表 | ✅ | `:core:testDebugUnitTest` 离线 34s 通过 |
| Phase 1 `:core` 会话底座 | ✅ | 7 个源文件 + 3 个测试文件；`:core` 99 tests 全绿 |
| Phase 2 `:core` subagent seam | ✅ | 21/21 全部落地；`:core` 194 tests 全绿 |
| Phase 3 `:data` 落盘与查询 | ✅ | `SubagentEventCodec` + `SubagentSessionStore`；`:data` 26 tests 全绿，含「杀进程重启仍能读回」 |
| Phase 4 `:app` provider 与工具面切换 | ✅ | 工厂 + spawn/fork provider + 工具面切换（`subagent`/`interrupt_agent`/`agent_status`/`list_agents`/`send_message`/`list_subagent_types`） |
| Phase 5 结构化输出与 continuation 消息 | ✅ | `structured_output` 工具 + 两阶段交卷 + `withContinuableReturnGuidance` 进子 Agent 首轮任务 |
| Phase 6 收口 | 🚧 进行中 | AGENTS.md §4.12 + CI 单测步 + `assembleDebug` 已完成；旧文件下线待做 |

### 已移植文件（截至 Phase 2 中途）

| 本仓文件 | 对应上游 | 备注 |
|---|---|---|
| `core/session/SessionEvent.kt` | `core/session/src/index.ts` | 信封 + 会话头 + 事件类型常量 |
| `core/session/KnownEventTypes.kt` | `known-event-types.ts` | 按本仓实际写集裁剪，不照抄 60+ 全集 |
| `core/session/SessionRepair.kt` | `repair.ts` | `openTurnClosers` + `ToolCallRecovery`，**冷恢复的地基** |
| `core/session/AgentInbox.kt` | `core/agent-loop/src/inbox.ts` | 两条持久 FIFO + 折 + 运行期门面 |
| `core/session/SessionProjection.kt` | `session-projection` | 投影表；唯一的 unchecked 转换在 `applyErased` |
| `core/session/SessionObservation.kt` | `observation.ts` + `cold-read.ts` | 含 `readColdSessionLog` 配平 |
| `core/session/SessionPorts.kt` | `dsh-session-persistence` / `session-query` | 方法名与 `:data` 既有 `PersistenceBackend` 逐一对齐 |
| `data/subagent/SubagentEventCodec.kt` | session-persistence 落盘侧 | 子 Agent 日志**独立格式**，主会话日志零改动 |
| `data/subagent/SubagentSessionStore.kt` | `session-persistence-jsonl` + `session-query` | append-only + 原子物化 + torn tail 自愈 + 冷读配平 + 文件名转义 |
| `app/agent/subagent/OrchestratorAgentFactory.kt` | `subagent-spawn-in-process` + `subagent-fork-in-process` | 第一个 `SubagentAgentFactory` 实现；执行体一行未改 |
| `app/agent/subagent/AppSubagentBridge.kt` | （接缝注入位） | 生命周期转发到既有 `AgentLifecycle`；结算通知进收件箱（一次性消费） |
| `core/subagent/SubagentError.kt` | `error.ts` | 错误码集中一处 |
| `core/subagent/SubagentTypes.kt` | `types.ts` | 结果四字段不动，遥测走扩展字段 |
| `core/subagent/SubagentDescriptor.kt` | `descriptor.ts` | v3；toolFilter 加了本仓扩展 `ceiling` |
| `core/subagent/SubagentCatalog.kt` | `catalog.ts` | v0/v1/v2 三版本读 |
| `core/subagent/SubagentProjection.kt` | `projection.ts` | identity + timing 两个投影 |
| `core/subagent/SubagentDepth.kt` | `depth.ts` | 单调深度下限；提示语本仓每轮都发（上游只到顶才发） |
| `core/subagent/AssistantOutput.kt` | `assistant-output.ts` | 最终输出选取的唯一口径 |
| `core/subagent/Activation.kt` | `activation.ts` | 容量池（+ 本仓 `tryReserve` 排队）/ ChildLock / 失败记账 / 结算判定 |
| `core/subagent/SubagentLifecycle.kt` | `lifecycle.ts` | `epochStopReason` + 成对 start/end + 分区事件总线 |
| `core/subagent/ContinuationMessages.kt` | `continuation-messages.ts` | 三种模型可见文本；**文案中文化，结构一字未改** |
| `core/subagent/StructuredCapture.kt` | `structured.ts` | 两阶段提交，按执行身份认领；最小 JSON Schema 子集 |
| `core/subagent/SubagentControlTypes.kt` | `control-types.ts` + `projection-types.ts` | 列表行/诊断行/地址/失败码映射 |
| `core/subagent/OutOfProcess.kt` | `out-of-process.ts` | 契约先立住：永不 reject 的结算 + UTF-8 安全的诊断截断 |
| `core/subagent/ListChildren.kt` | `list-children.ts` | 列举只读投影、不加载 Agent；子树下钻环安全 |
| `core/subagent/ArchiveAdmission.kt` | `archive-admission.ts` | 排除 fork；环安全；一个拒绝不连累兄弟 |
| `core/subagent/SubagentManager.kt` | `manager.ts`（1418 行） | 物化/公告/结算/释放/冷恢复/中断授权；新增 `SubagentAgentFactory` 接缝 |
| `core/subagent/SubagentRuntime.kt` | `index.ts`（625 行） | 后端注册表 + **启动前能力位校验** + 深度解析 |
| `core/subagent/ChildAgent.kt` | `child-agent.ts` + `internal.ts` | 路由继承/换路由清 effort/权限钉住/相邻工具标记 |

### 接缝约定（本仓新增，上游对应 `ctx.agents.create/resume`）

`SubagentAgentFactory` + `SubagentAgentHandle`。管理器拥有身份、组合、投递、冷恢复与释放的全过程，
后端只负责让子会话跑起来——**执行体一行不改**，现有 `AgentOrchestrator.runAgentInner` 作为第一个实现。
Provider 注册表的唯一事实源在 `SubagentRuntime`，管理器不再自己持有一份（AGENTS.md §1.2）。
