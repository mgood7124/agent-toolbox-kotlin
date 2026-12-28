# dsh 能力接缝（Service Seam）全景 —— 可落地事实报告

> 供 mcp（Android / Kotlin）「一切皆插件」重构使用。
> 证据范围：`/root/dshcap/node_modules/@deepseek-ai/` 下 36 个重点包的 `README.zh.md`、`cordis.patch.yml`、`lib/types/**/*.d.ts`，外加 `cordis` 与 `cordis-plugin-loader` 的类型和 README；**未读任何 `.js` 实现体**。
> 版本：dsh 0.2.1-rc.5。行号引用均指该包 `README.zh.md` 或 `lib/types/*.d.ts` 的实际行号。

---

## 目录

- [0. 一页结论](#0-一页结论)
- [1. 全量 seam 表（附录式）](#1-全量-seam-表附录式按家族分组)
  - 1.1 模型调用 / 1.2 执行世界 / 1.3 工具与提示词 / 1.4 会话与持久化 / 1.5 协作与外部能力 / 1.6 事件型接缝
- [2. seam 的代码形态：定义 / 注册 / 声明依赖](#2-seam-的代码形态定义--注册--声明依赖)
- [3. 「缺失策略」的纪律：四个时机，一条铁律](#3-缺失策略的纪律四个时机一条铁律)
- [4. 依赖声明与激活顺序](#4-依赖声明与激活顺序)
- [5. 三个最值得抄的 seam，逐个解剖](#5-三个最值得抄的-seam逐个解剖)
  - 5.1 ctx.llm / 5.2 执行世界四层 / 5.3 ctx.tools
- [6. 映射到 Kotlin：interface + provider 注册表 + 依赖声明](#6-映射到-kotlininterface--provider-注册表--依赖声明)
- [7. 存疑与「没找到证据」的地方](#7-存疑与没找到证据的地方不猜)
- [8. 引用文件清单](#8-引用文件清单可复核)
- [9. 三条最硬的结论](#9-三条最硬的结论如果要只记三句)

---

## 0. 一页结论

1. **「插件」与「能力接缝」是同一套机制的两个用法。** 插件 = Cordis fiber；接缝 = Cordis service。定义侧只做两件事：`declare module '@deepseek-ai/cordis' { interface Context { fs: FileSystem } }`（往上下文加一个键）+ 一个 `abstract class ... extends Service`（约定行为）。
2. **seam 与 core 的分水岭只有一条：能不能换掉。** 抽象类 + 「一个 context 只能挂一个实现」= seam（fs / subprocess / shell / sandbox / sessionPersistence / sessionQuery / compaction / credentials / spillStore / attachments / jobs / ptcRuntime）。具体类 + 内部多层注册表 = registry 或 core（tools / systemPrompt / sessions / skills / subagents / web / terminals / storage / sessionTitle / approval）。
3. **缺提供方的默认结局是「插件停在 PENDING」，既不报错也不静默兜底。** `cordis/lib/types/fiber.d.ts:68-73` 原文：`PENDING — waiting for required services; LOADING — the plugin callback is running; ACTIVE — loaded and providing`。`dsh-app-boot/README.zh.md:107` 把这一格写成「注入的服务不可用 | 警告；继续，条目等待依赖 | 终止启动 | 条目继续等待；补上缺失的提供方后可以激活」。
4. **拓扑排序不存在。** `dsh-base/cordis.patch.yml:12` 原注释：「Row order carries no load semantics (activation is service-availability driven); the grouping is for readers.」——行序无意义，激活时机完全由「某个 provider 何时 `ctx.provide(name)`」驱动；`ctx.provide` 的 d.ts 原文说它注册后会「**waking dependents**」（唤醒等待者）。
5. **最值得抄的三块**：`ctx.llm`（一个服务 + N 个适配器路由）、`ctx.fs`+`ctx.subprocess`+`ctx.shell`+`ctx.sandbox`（四层叠成的「执行世界」）、`ctx.tools`（注册表 + 五段流水线 + 按 agent 作用域裁剪）。
6. **对 Kotlin 的映射能到 80% 神似**：没有 `declare module`（改用手写 `ServiceKey<T>` 表）、没有 pnpm 依赖解析（插件不许声明传递依赖）、没有 Proxy（`ctx.fs` 变成 `ctx.get(FsApi)`）。详见 §6。

---

## 1. 全量 seam 表（附录式，按家族分组）

**角色**只有三种取值——`seam`（抽象约定，可换提供方）、`registry`（一个服务里挂多份可插拔贡献）、`core`（自身即实现，无提供方概念）。**消费方**只列 README 里出现该 `ctx.<key>` 的包。

### 1.1 模型调用家族

| ctx 键 | 角色 | 定义包（Service Definition） | 提供方实现 | 消费方 |
|---|---|---|---|---|
| `ctx.llm` | registry（服务 + 适配器槽） | `dsh-llm`：`abstract class LlmAdapter` / `class LlmRuntime extends TypertRemoteService` | `dsh-llm-deepseek`（+`-api-key`/`-account` 注册路由）、`dsh-llm-pi-ai` | `dsh-agent-loop`、`dsh-compaction`、`dsh-compaction-basic`、`dsh-session-title-llm`、`dsh-session-title-first-prompt-llm`、`dsh-session-title-all-prompts-llm`、`dsh-token-meter`（可选读）、`dsh-tool-subagent`、`dsh-llm-retry` |
| `ctx.tokenMeter` | core | `dsh-token-meter`：`class TokenMeter extends Service`，`static inject: string[]` | 自身 | `dsh-compaction`、`dsh-compaction-basic`、`dsh-compaction-tool-result-pruner` |
| `ctx.compaction` | seam | `dsh-compaction`：`abstract class CompactionEngine extends Service` | `dsh-compaction-basic` | `/compact` 命令、agent loop 维护任务 |
| `ctx.sessionTitle` | seam + 单槽提供方 | `dsh-session-title`：`class SessionTitleService extends Service`，`register(provider)` 二次注册立即抛 | `dsh-session-title-first-prompt-llm`、`dsh-session-title-all-prompts-llm` | 客户端列表行（经 `title` 投影单元） |
| `ctx.credentials` | seam | `dsh-credentials`：`abstract class CredentialProvider extends Service` | `dsh-credentials-local` | `dsh-llm-deepseek-api-key`、`dsh-web-search-deepseek`、`dsh-web-deepseek-api`、`dsh-authorization`、`dsh-client-connection` |
| `ctx.authorization` | registry（flow 注册表） | `dsh-authorization`：`class AuthorizationService extends Service` | 各账号集成（`registerFlow`） | 配置 UI；`dsh-deepseek-account-platform` |

### 1.2 执行世界家族（本报告重点）

| ctx 键 | 角色 | 定义包 | 提供方实现 | 消费方 |
|---|---|---|---|---|
| `ctx.fs` | seam | `dsh-fs`：`abstract class FileSystem extends Service`（14 个 abstract） | `dsh-fs-local`（`LocalFileSystem`）、`dsh-fs-sandbox`（`SandboxedFileSystem extends LocalFileSystem`） | `dsh-tool-fs`、`dsh-fs-observation-policy`（只监听 `fs/*`）、`dsh-agent-instructions`、`dsh-api-workspace-files`、`dsh-headless`（`fs.resolve('.')`）、`dsh-host-directory-picker`、`dsh-llm`（`fileReadPath`） |
| `ctx.subprocess` | seam | `dsh-subprocess`：`abstract class SubprocessRuntime extends Service`（`resolveExecutable` / `terminalEnvironment` / `spawn` / `spawnTerminal`） | `dsh-subprocess-local` | `dsh-bash-local`、`dsh-bash-sandbox`、`dsh-pwsh-local`、`dsh-terminal-bash`、`dsh-ptc-runtime-node`、`dsh-api-terminal-controller`、`dsh-tool-fs-search`、`dsh-host-open-in-app` |
| `ctx.shell` | seam | `dsh-shell`：`abstract class ShellExecutor extends Service`（`resolve` / `execute` / `get sandboxMode`） | `dsh-bash-local`、`dsh-bash-sandbox`、`dsh-pwsh-local`、`dsh-pwsh-sandbox` | `dsh-tool-bash`、`dsh-tool-pwsh`、`dsh-shell-env`、`dsh-tmux-context`、`dsh-permission-presets` |
| `ctx.sandbox` | seam | `dsh-sandbox`：`abstract class SandboxProvider extends Service`（唯一抽象方法 `confine(argv, policy, signal)`） | `dsh-sandbox-local`（内部再选 linux / windows-acl runner） | `dsh-bash-sandbox`、`dsh-pwsh-sandbox`、`dsh-terminal-bash`、`dsh-ptc-runtime-node` |
| `ctx.sandboxPolicy` | core（共享策略解析器） | `dsh-sandbox-policy`：`class SandboxPolicyService extends Service`，`static inject: string[]` | 自身 | `dsh-bash-sandbox`、`dsh-fs-sandbox`、`dsh-pwsh-sandbox`、`dsh-tool-bash` |
| `ctx.terminals` | registry | `dsh-terminal`：`class TerminalSessionService`，`registerBackend(backend)` | `dsh-terminal-bash` | `dsh-tool-bash-persistent`、`dsh-tool-pwsh-persistent`、`dsh-tool-terminal` |
| `ctx.jobs` | seam | `dsh-jobs`：`abstract class JobRegistry extends Service` | `dsh-jobs-local` | `dsh-tool-bash`、`dsh-tool-jobs`、`dsh-tool-terminal`、`dsh-api-job-controller` |
| `ctx.ptcRuntime` | seam | `dsh-ptc-runtime`：`class PtcRuntime` | `dsh-ptc-runtime-node`（`static inject: string[]`） | `dsh-tools`（PTC mode 必需）、`dsh-agent-tool-presentation` |

### 1.3 工具与提示词家族

| ctx 键 | 角色 | 定义包 | 提供方/实现 | 消费方 |
|---|---|---|---|---|
| `ctx.tools` | core 注册表 | `dsh-tools`：`class ToolRuntime extends Service`，`static inject: string[]` | 自身；贡献方是每个 `defineTool` 工具包 | `dsh-system-prompt`（自动注册 schema 提供方）、`dsh-mcp-client`、`dsh-repeat-tool-reminder`、`dsh-tool-call-timeout-policy`、`dsh-tool-fs`、`dsh-tool-fs-search`、`dsh-tool-jobs`、`dsh-tool-schedule`、`dsh-tool-skill`、`dsh-tool-bash-persistent`、`dsh-agent-tool-presentation` |
| `ctx.systemPrompt` | core 注册表 | `dsh-system-prompt`：`class SystemPrompt extends Service` | 自身 | `dsh-persona`、`dsh-tool-jobs`、`dsh-agent-loop` |
| `ctx.approval` | seam（应答者走事件） | `dsh-user-approval`：`class ApprovalService extends Service`；应答者是 `approval/request` waterfall 监听器 | `dsh-client-ui-approval`、Auto review integration | `dsh-tool-bash`、`tools/pre-execute` 的 `ask` 决策 |
| `ctx.mcpResources` | core | `dsh-mcp-resources`：`class McpResourceRuntime extends Service`（`static inject: string[]` 依赖 tools） | 自身 + 已配置 MCP 服务器 | 模型侧三个 MCP 工具 |

### 1.4 会话与持久化家族

| ctx 键 | 角色 | 定义包 | 提供方实现 | 消费方 |
|---|---|---|---|---|
| `ctx.sessions` | core | `dsh-session`：`class SessionStore extends Service` | 自身（内存） | `dsh-session-persistence`、`dsh-session-query`、`dsh-session-log-deepseek`、`dsh-goal-round-driver`、`dsh-command-feedback` |
| `ctx.sessionPersistence` | seam | `dsh-session-persistence`：`abstract class SessionPersistence extends Service`（`create`/`open`/`flush`/`stat`/`list`） | `dsh-session-persistence-jsonl` | `dsh-agent-loop`（写句柄唯一获取点）、`dsh-session-query`、`dsh-session-checkpoint-policy` |
| `ctx.sessionQuery` | seam（抽象类带具体方法） | `dsh-session-query`：`abstract class SessionQueryEngine extends Service` | `dsh-session-query-sqlite`（FTS5） | `dsh-tool-session-query`、`dsh-session-reference`、客户端搜索 |
| `ctx.sessionProjections` | core 注册表 | `dsh-session-projection`：`class SessionProjectionRegistry` | 自身；单元贡献方多 | `dsh-token-meter`、`dsh-session-title`、`dsh-permission-presets`、`dsh-goal`、`dsh-plan-mode`、`dsh-tool-todo`、`dsh-session-projection-cache` |
| `ctx.storage` | core 枢纽（双面注册表） | `dsh-storage`：`class Storage extends Service` + `class BackendRegistry` | 后端 `dsh-storage-json`（`register(name, backend)`）、形式 `dsh-storage-domain`（`mount`） | `dsh-workspace`、`dsh-session-projection-cache` |
| `ctx.storageDomain` | 数据形式 facility | `dsh-storage-domain`：`class DomainFacility`，`export declare const inject: string[]` | 自身 | `dsh-workspace`、`dsh-session-projection-cache` |
| `ctx.spillStore` | seam | `dsh-spill`：`abstract class SpillStore extends Service` | `dsh-spill-local` | `dsh-spill-policy`、`dsh-tool-fs-search`（`ctx.get()` 可选）、`dsh-session-reference`（`ctx.get()` 可选） |
| `ctx.attachments` | seam | `dsh-attachment`：`abstract class AttachmentStore extends Service` | `dsh-attachment-local` | `dsh-tool-fs`（`read_image`）、`dsh-client-file-upload`、`dsh-api-session-controller` |
| `ctx.agents` | core | `dsh-agent`：`class AgentRegistry` | `dsh-agent-loop`（自身注册为 `AgentFactory`） | `dsh-tool-skill`、`dsh-tool-jobs`、`dsh-subagent`（`startActivation` 需要 agents） |

### 1.5 协作与外部能力家族

| ctx 键 | 角色 | 定义包 | 提供方实现 | 消费方 |
|---|---|---|---|---|
| `ctx.skills` | registry | `dsh-skill`：`class SkillRegistry extends Service`，`registerProvider` / `register` | `dsh-skill-filesystem`（`providerName: filesystem`）+ 内嵌 `ctx.skills.register` | `dsh-tool-skill` |
| `ctx.subagents` | registry | `dsh-subagent`：`class SubagentRuntime extends TypertRemoteService`，`registerProvider(provider)` | `dsh-subagent-spawn-in-process`、`dsh-subagent-fork-in-process`、ACP / SDK / Codex / Claude Code 外部后端 | `dsh-tool-subagent`、`dsh-tool-subagent-control`、`dsh-workflow-ptc`、`dsh-tool-ralph` |
| `ctx.web` | registry | `dsh-web`：`class WebRuntime extends Service`，`registerSearchProvider` / `registerFetchProvider` | `dsh-web-search-deepseek`、`dsh-web-fetch-http`、`dsh-web-deepseek-api` | `dsh-tool-web` |
| `ctx.permissionPresets` | core | `dsh-permission-presets`：`class PermissionPresetService`，`static inject: string[]`（要 `ctx.sessionProjections`） | 自身 | 客户端 Permissions 选择器、`/permission` 命令（需 `ctx.commands`） |
| `ctx.commands` | core | `dsh-commands`：`class CommandRuntime` | 自身 | `dsh-permission-presets` |

### 1.6 事件型接缝（不占 ctx 键，但同样是可插拔点）

dsh 里有一整类扩展点是**事件**而非服务，扇出能力常比服务更强，做 Kotlin 映射时不能漏：

| 事件名 | 模式 | 定义处 | 谁发 | 谁听 |
|---|---|---|---|---|
| `fs/write-intent` / `fs/edit-intent` | waterfall（单槽决策，第一个返回值者赢） | `dsh-fs/lib/types/index.d.ts:22-52` | `dsh-tool-fs` | `dsh-fs-observation-policy` |
| `fs/observed` | emit（同步记录，抛错即失败） | 同上 | `dsh-tool-fs` | `dsh-fs-observation-policy` |
| `tools/pre-execute` | waterfall（allow/deny/ask/cancel） | `dsh-tools/lib/types/index.d.ts:47` | `ToolRuntime` | 权限插件、超时策略、沙箱升权 |
| `tools/post-execute` | waterfall（可替换结果内容） | 同文件 `:70` | `ToolRuntime` | spill 策略、结果裁剪 |
| `tools/result` | emit（只观察冻结结果） | 同文件 `:92` | `ToolRuntime` | 遥测 |
| `tools/change` | emit（注册表变更，不过滤作用域） | 同文件 `:102` | `ToolRuntime` | `dsh-system-prompt`、客户端 |
| `llm/stream` | waterfall（包住每次流式请求） | `dsh-llm/lib/types/index.d.ts:45` | `LlmRuntime` | 重放 / 路由插件 |
| `approval/request` | waterfall（应答者链；无应答者 → `unavailable`） | `dsh-user-approval/README.zh.md:32` | `ApprovalService` | 客户端 UI、自动审核 |
| `system-prompt/assemble` | waterfall（专家级组装改写） | `dsh-system-prompt/lib/types/index.d.ts:26` | `SystemPrompt` | persona、插件 |
| `compaction/summary-error` | waterfall（摘要失败可恢复） | `dsh-compaction/lib/types/index.d.ts:86` | `CompactionEngine` | 剪枝配套插件 |

> 关键观察：**dsh 从不把「策略」放进 provider 基类。** `dsh-fs/README.zh.md:55` 原文：「**策略不放在基类上。** 已观察状态、编辑前读取与版本防护的变更是插件（`dsh-fs-observation-policy`）的职责，通过提供可选防护来添加——因此沙箱化或远程后端不会继承任何面向模型的观察策略。」`dsh-fs-observation-policy/README.zh.md:62` 补了反面：「**事件门禁，而非方法服务。** 插件只通过 `fs/*` 事件影响外部世界，因此不注册 `ctx.fsPolicy` 服务，也没有公开方法。移除它不会在服务注入边界破坏 `dsh-tool-fs`——工具会直接落到裸提供方。」

---

## 2. seam 的代码形态：定义 / 注册 / 声明依赖

### 2.1 Service Definition 三件套

一个 seam 包只做三件事，全部可在 `.d.ts` 里看到，没有第四件：

**(a) 往 `Context` 接口上挂一个键**（声明式，无运行时代码）。`dsh-fs/lib/types/index.d.ts:15-53`：

```ts
declare module '@deepseek-ai/cordis' {
    interface Context {
        fs: FileSystem;
    }
    interface Events {
        'fs/write-intent'(target: FsTarget, actor: object | undefined, next: () => FsWriteIntent | undefined | Promise<FsWriteIntent | undefined>): Promise<FsWriteIntent | undefined>;
        'fs/edit-intent'(target: FsTarget, actor: object | undefined, next: () => { version: FsVersion } | undefined | Promise<{ version: FsVersion } | undefined>): Promise<{ version: FsVersion } | undefined>;
        'fs/observed'(target: FsTarget, observation: FsObservation, actor: object | undefined): void;
    }
}
```

注意三件事：**键名在类型里是强类型的**（`ctx.fs` 拼错编译不过）；**事件也在同一个 `declare module` 里声明**，且用 `@mode waterfall` / `@mode emit` 的 JSDoc 标注分发模式（waterfall 的 `next()` 就是「把决定权交给下一个监听器」）；**没有任何地方写 `fs` 这个名字两次**——`ctx.fs` 与 `FileSystem` 的绑定只由这一处决定。

**(b) 一个 `abstract class ... extends Service`**。`dsh-fs/lib/types/index.d.ts:56-60` 的类注释直接写了约定：

> Abstract filesystem provider. Targets must preserve identity across aliases; reads expose regular UTF-8 text or typed errors, listings are stable and content-free, and mutations are atomic. **Optional guards add stale protection without changing the unguarded provider contract.**

抽象方法**全是业务语义，没有一个是生命周期**（生命周期由 `Service` 基类吃掉）。`dsh-fs` 的 14 个抽象如下：

```ts
abstract resolve(path: string, opts?: { cwd?: string; signal?: AbortSignal }): Promise<FsTarget>;
abstract processPath(target: FsTarget): string;
abstract fileUrl(target: FsTarget): string;
abstract contains(parent: FsTarget, child: FsTarget): boolean;
abstract stat(target: FsTarget, signal?: AbortSignal): Promise<FsInfo | undefined>;
abstract lstat(path: string, opts?: { cwd?: string }, signal?: AbortSignal): Promise<FsPathInfo | undefined>;
abstract readText(target: FsTarget, signal?: AbortSignal): Promise<string>;
abstract streamText(target: FsTarget, signal?: AbortSignal): Promise<AsyncIterable<string>>;
abstract readBytes(target: FsTarget, signal: AbortSignal | undefined, maxBytes: number): Promise<Uint8Array>;
abstract readByteRange(target: FsTarget, range: { offset: number; length: number }, signal?: AbortSignal): Promise<Uint8Array>;
abstract listDir(target: FsTarget, signal?: AbortSignal): Promise<FsDirEntry[]>;
abstract writeText(target: FsTarget, content: string, expected?: FsWriteIntent, signal?: AbortSignal, sandboxPolicy?: SandboxExecutionPolicy): Promise<FsWriteOutcome>;
abstract editText(target: FsTarget, edit: FsEditRequest, expected?: { version: FsVersion }, signal?: AbortSignal, sandboxPolicy?: SandboxExecutionPolicy): Promise<FsEditOutcome>;
```

而**有具体实现的只有两个**：`watch(...)`（默认实现，可覆盖）与 `processPathFromHostPath(hostPath): string | undefined`（「宿主路径→本执行世界」的显式映射，返回 `undefined` 表示映射不了）。这就是 seam 的「可选能力」写法：给默认实现，不给抽象。

**(c) 词汇表（纯类型，放在 `types.ts`）**。`dsh-fs` 的词汇是 `FsTarget` / `FsTargetKey` / `FsVersion` / `FsObservation` / `FsWriteIntent` / `FsError` 及错误码。`dsh-fs/README.zh.md:60` 的不变式写得很硬：

> `targetKey` 与 `version` 是带品牌的不透明 id：消费方不得解析或解释它们；只有 `displayPath` 用于模型/UI 输出。读取、列出与变更操作的失败是携带稳定错误码的类型化 `FsError`，绝不是临时拼写的消息字符串。

> 对 Kotlin 的可操作含义：**seam 包 = 一个接口 + 一套词汇 + 一组错误码，三样东西必须同批交付**，否则消费方只能靠字符串猜错误。

### 2.2 Provider 怎么注册：是 `ctx.provide`，不是 `ctx.set`

Provider 不手写 `ctx.provide('fs', this)`，而是**继承 `Service` 并在构造函数里 `super(ctx, 'fs')`**。`cordis/lib/types/service.d.ts:12-32`：

```ts
export declare abstract class Service<out T = never> {
    protected ctx: Context;
    static readonly init: unique symbol;      // 构造后跑一次的实例方法
    static readonly check: unique symbol;     // 可用性谓词，传给 ctx.provide()
    static readonly config: unique symbol;    // intercept 配置的幻影类型
    static readonly invoke: unique symbol;    // 让服务可调用（如 ctx.logger()）
    constructor(ctx: Context, name: string);
}
```

d.ts 对构造函数的说明是：「Calls `ctx.reflect.provide(name, this, this[Service.check])`, so the service is **unregistered automatically when the owning fiber unloads**.」

三个注册 API 的分工（`cordis/lib/types/reflect.d.ts`）：

| API | 语义（d.ts 原文要点） | 用在哪 |
|---|---|---|
| `ctx.provide(name, value)` | 「Register a service implementation **owned by the current fiber**」；返回 disposer；**同名重复提供会抛** | 单实现 seam 的提供方（`Service` 构造函数内部就是它） |
| `ctx.set(name, value)` | 「**Overwrite** a provided service's value. **Only the fiber that provided the service may set it; setting an unprovided name throws.**」 | 热替换同一个持有者实现，不做新增注册 |
| `ctx.get(name, strict = true)` | 「Read a service … **without the inject requirement**」；`strict` 时只返回「providing fiber 当前 active」的实现；「or `undefined` when not (yet) provided」 | 可选消费方（`spillStore`、`sessionProjections` 载体） |

**「一个 context 只能挂一个实现」是三处 README 明写的硬约束**：

- `dsh-subprocess/README.zh.md:32`：「每个组合由唯一一个提供方注册 `ctx.subprocess`；…**加载第二个提供方会快速失败（每个上下文只有一个服务，这是 Cordis 的标准行为）**。」
- `dsh-base/README.zh.md:136`：「**在沙箱化文件系统提供方之上添加普通提供方会导致 profile 失败**——两者注册同一个服务，profile 因此拒绝加载；二选一。」
- `dsh-base/README.zh.md:90`：「…`fs-sandbox` 继续围栏 `ctx.fs` 写入——**在其旁再挂载 `dsh-fs-local` 会重复注册 `ctx.fs` 并在加载时失败**。」

所以「多提供方」在 dsh 里不是靠多个 `Service` 实例，而是靠**服务内部的具名注册表**。四种真实签名：

```ts
// 1) 适配器路由（dsh-llm/lib/types/index.d.ts:268）
registerAdapter(providers: string[], adapter: LlmAdapter): AdapterRegistrationHandle;
// 返回的是「可调用 disposer + 原子 replace」的混合体 (:202-212)
interface AdapterRegistrationHandle {
    (): void;
    replace(providers: string[]): void;
}

// 2) 具名后端注册表（dsh-subagent/lib/types/index.d.ts:288）
registerProvider(provider: SubagentProvider): () => void;
getProvider(name: string): SubagentProvider | undefined;

// 3) 搜索/抓取两套并存（dsh-web/lib/types/index.d.ts:70）
registerSearchProvider(provider: WebSearchProvider): () => void;
// 同文件 :33-43 的类注释给出了完整的「缺省选择」算法（见 §3）

// 4) 终端后端（dsh-terminal/lib/types/index.d.ts:47）
registerBackend(backend: TerminalBackend): () => void;
listBackends(): string[];
```

四种的共同点：**都返回 disposer**（d.ts 注释统一说「disposed with the calling fiber」/「Returns the exact Cordis effect disposer」），因此「谁注册的，谁卸载时自动撤销」，插件作者不用写 `finally`。

### 2.3 Consumer 怎么声明依赖

三种写法，全部有真实出处：

**(1) 类插件：`static inject: string[]`。** 这是最常见的形态。`dsh-tools/lib/types/index.d.ts:527-529`：

```ts
export declare class ToolRuntime extends Service {
    static inject: string[];
    static Config: z<Config>;
```

全仓共 60 处 `static inject`（`grep -n "static inject" */lib/types/*.d.ts`），其中包括 `dsh-fs-sandbox:49`、`dsh-bash-sandbox:32`、`dsh-bash-local:61`、`dsh-sandbox-policy:73`、`dsh-compaction-basic:25`、`dsh-token-meter:22`、`dsh-session-query:36`、`dsh-mcp-resources:35`、`dsh-permission-presets:123`、`dsh-subagent:114`、`dsh-agent-loop:100`。

**(2) 函数插件：`export declare const inject: string[]`。** 工具包普遍走这条（它们是 `apply(ctx, config)` 函数插件而非 Service）。`dsh-tool-fs/lib/types/index.d.ts:9-12`：

```ts
export declare const name = "tool-fs";
/** Services required by the filesystem tool suite. */
export declare const inject: string[];
```
同样的还有 `dsh-tool-bash:16`、`dsh-tool-web:17`、`dsh-storage-domain`（注释写得很直白：`/** The storage hub must be present before the form can mount. */`）。

**(3) 可选依赖：`ctx.inject([...], callback)`。** `cordis/lib/types/registry.d.ts:101-113`：

```ts
/**
 * Run a callback once the requested services are available.
 * Shorthand for `ctx.plugin({ inject, apply: callback })`: the callback
 * is unloaded and re-run whenever a required service changes.
 */
inject(deps: Inject, callback: Plugin.Function<void>): Fiber & PromiseLike<Fiber>;
```

真实用法两例：

- `dsh-session-projection/README.zh.md:65`：「必须使用投影状态的领域把 `sessionProjections` 声明为 Cordis 服务依赖；**可选贡献方可以在 `ctx.inject(['sessionProjections'], …)` 下注册**。载体使用 `ctx.get('sessionProjections')`，注册表缺席时省略自己的块或帧。」
- `dsh-settings/README.zh.md:39`：「自带页面的插件在 `apply` 中于**可选的 `ctx.inject(['settings'], ...)` 子级**内以 effect 注册 `configure({ auto: false }, ctx.fiber)`：子级指明策略所属的插件 fiber，迟加载或被替换的 Settings 服务也会采用该策略，**业务插件无需 Settings 即可运行**。」

**(4) `inject` 的两种数据类型**（`cordis/lib/types/registry.d.ts:9-16`）：

```ts
export type Inject<M = Dict> = (keyof M)[] | { [K in keyof M]?: M[K] };
```

数组 = 只要服务在；对象 = 「服务名 → 该服务的 intercept 配置」（per-plugin 配置注入）。`dsh-session-projection/README.zh.md:65` 之外，`dsh-settings` 与 `dsh-client-ui-settings` 的 `whileServed` 走的是对象形态的高级版本。

### 2.4 「缺服务时工厂不启动」的确切机制

`cordis/lib/types/fiber.d.ts:68-73` 的状态机是全部答案：

```ts
export declare const enum FiberState {
    PENDING = 0,    // waiting for required services
    LOADING = 1,    // the plugin callback is running
    ACTIVE = 2,     // loaded and providing
    FAILED = 3,     // the callback or its config threw
    UNLOADING = 4,  // disposers are running
    DISPOSED = 5,   // the fiber was removed and cannot restart
}
```

配合 `ctx.provide` 的「waking dependents」语义，得到完整机制：**provider 先到位 → 等待者被唤醒 → 才开始跑插件回调**。所以「插件按依赖拓扑排序」这件事在 dsh 里**根本没有发生在加载阶段**，它是运行时的唤醒链。`ctx.plugin()` 返回的 `Fiber` 是 `PromiseLike<Fiber>`，`await` 它会「settle once loading finished」——这正是 `dsh-app-boot` 里 `loader.await()` 的语义来源。

---

## 3. 「缺失策略」的纪律：四个时机，一条铁律

dsh 没有统一的「没有提供方怎么办」，而是**按时机分四档**。每一档都有原文，且选择是刻意为之。

### 3.1 四档全景

| # | 时机 | 行为 | 真实原文 |
|---|---|---|---|
| A | **加载期：不激活，停在 PENDING** | 不报错、不兜底、不跑插件回调 | `cordis/lib/types/fiber.d.ts:68` 写 `PENDING — waiting for required services`；`dsh-app-boot/README.zh.md:107` 表格：注入的服务不可用 → 可选条目「警告；继续，**条目等待依赖**」，required 条目「终止启动」，后续 HMR「条目继续等待；**补上缺失的提供方后可以激活**」 |
| B | **注册期：直接失败** | 缺服务时连注册动作都不做 | `dsh-fs/README.zh.md:32`：「**未挂载任何后端的组合就没有 `ctx.fs`，工具会在注册时失败。**」 |
| C | **调用期：类型化错误，失败关闭** | 服务在、但提供方没有或不可用 | `dsh-web/README.zh.md:12`：「服务本身不增加任何网络访问能力：**没有至少一个可用提供方时，每次调用都会以结构化 `WebError` 失败**」；完整选择表见 3.3 |
| D | **静默降级（极少，且都明写）** | 少一块功能，不报错 | `dsh-file-reference/README.zh.md:28`：「**单独挂载该 seam 而没有提供方时，UI 只能得到空的补全列表。**」；`dsh-fs-sandbox/README.zh.md:125`：「要求 `ctx.sandboxPolicy`……**未组合该服务时，后端不会实施约束**」 |

### 3.2 A 档（最常见）的三个真实观测

1. **PENDING 是可观测的，不是黑盒。** `dsh-agent-preset-registry/README.zh.md:60`：「激活审计检查导入失败、**缺失服务**和向全局泄漏的服务。导入失败、激活失败和泄漏会拒绝挂载。**等待 Host 服务的行保持挂载**，每次读取和绑定都在 Host Loader 树结算后重新审计，**因此启动顺序不决定结果**。」
2. **PENDING 可以被上层点名拒绝。** `dsh-agent-tool-presentation/README.zh.md:74`：「`native` 立即生效。PTC 模式则等待 `ctx.ptcRuntime`——这是一个宿主平面服务：**针对未组装运行时的部署选择 PTC mode 的预设会让这一行停在 pending，`dsh-agent-preset-registry` 会指名此 id 拒绝挂载**。」——「指名 id」四个字是可运维性的关键。
3. **「加载时不失败」是显式设计，有原文。** `dsh-cmdline/README.zh.md:133`：「**应用自有服务没有静态声明的提供方**——消费方行通过普通注入点名它；缺少提供方的组合包会在**结算时**失败，由**待处理条目点名该服务**，而不是在加载时失败。」

### 3.3 C 档：错误码必须能机器路由

`dsh-web/README.zh.md:69-76` 的选择表是**唯一一处把「缺省决策」写成穷尽表**的地方，值得整段抄：

| 情况 | 结果 |
|---|---|
| 已配置 id 已注册且可用 | 运行该提供方 |
| 已配置 id 未注册 | `WEB_PROVIDER_CONFIGURED_MISSING` |
| 已配置 id 已注册但不可用 | `WEB_PROVIDER_CONFIGURED_UNAVAILABLE` |
| 无 id，恰好一个已注册的可用提供方 | 运行它 |
| 无 id，没有可用提供方 | `WEB_PROVIDER_UNAVAILABLE` |
| 无 id，多个可用提供方 | `WEB_PROVIDER_AMBIGUOUS` |

配套两条纪律：

- **可用性是廉价局部检查，绝不发网络请求**：「例如其 API 密钥是否存在……**并且从不发起网络调用**，因此选择保持快速且确定」。
- **越是危险能力，缺省越靠近失败关闭**：`dsh-sandbox/README.zh.md:12`「**无法强制执行所请求的模式时，调用以 `SANDBOX_UNAVAILABLE` 失败，绝不会不受限制地运行**」；`dsh-user-approval/README.zh.md:12`「**应答者缺失或失败时返回 `unavailable`，使操作以拒绝方式关闭**」；同文件 `:156`「没有内置应答者：无头或组合不完整的部署会返回 `unavailable` 并以拒绝方式关闭；**服务自身绝不会提示人类**」。

而「缺了只是少个功能」的能力（文件补全、fs 观察策略）则明确写成 D 档。**判断标准是缺了会不会有安全后果，不是实现方便不方便。**

### 3.4 反面：唯一被明令禁止的做法

`dsh-compaction/README.zh.md:32`：「**不要单独挂载它：没有后端就什么都不会压缩。**」同包 `:47`：「如果未挂载后端，什么都不会压缩，`/compact` 也会失败」。`dsh-session-query/README.zh.md:28`：「该服务由具体后端插件提供……**因此本包从不单独挂载**」。

→ 纪律：**seam 包永远不能是「孤零零挂上去也假装能工作」的**。要么明确「必须有后端」并让启动审计点名，要么明确「没有就是空列表」并写进 README。

---

## 4. 依赖声明与激活顺序

### 4.1 声明「我要 ctx.fs 和 ctx.subprocess」

代码层就一行（类插件 `static inject`、函数插件 `export const inject`）。**配置层**还有第二种写法——loader entry 的 `inject` 字段。`cordis-plugin-loader/README.md` 的 Entry Options 表原文：

> `inject` | Adds required services or intercept config for this entry.

真实用例（`dsh-headless/cordis.patch.yml:26`、`dsh-sdk-minimal:13`、`dsh-sdk-app:19`、`dsh-acp-app:17`、`dsh-web-app:181/199/236`）：

```yaml
- id: headless
  name: '@deepseek-ai/dsh-headless'
  inject: [headlessStartup]

- id: sdk-app
  name: '@deepseek-ai/dsh-sdk-app'
  inject: [sdkAppStartup, loader]
```

意义：**启动器与 runner 的依赖顺序写在 patch 里，而不是靠文件排序**。`dsh-web-app/README.zh.md:105`：「`webserver`、`web-runtime` 与 `connection` 行都注入 `webStartup` 提供方并直接读取本次调用的取值」；`dsh-web-app/cordis.patch.yml:476-477` 的注释把判据都写出来了：「a host row that **injects** a service is the criterion for host-plane ownership — injection resolves before any session」。

### 4.2 没有拓扑排序，只有「服务可用性驱动的唤醒」

三条证据互相咬合：

1. `dsh-base/cordis.patch.yml:12`（随包注释）：「**Row order carries no load semantics (activation is service-availability driven); the grouping is for readers.**」
2. `cordis/lib/types/reflect.d.ts` 的 `provide`：「it is unregistered (**waking dependents**) when the returned disposer runs or the fiber unloads」——provider 上线的瞬间，等待者被唤醒。
3. `dsh-agent-preset-registry/README.zh.md:60`：「……**因此启动顺序不决定结果**」。

所以 dsh 的「拓扑排序」是**事件驱动 + 状态机**：

```text
ctx.plugin(X)   →  建 fiber；inject 未满足 → PENDING（不跑 apply）
                        │
   某个 fiber 里 ctx.provide('fs', impl)  →  唤醒 PENDING 的 X
                        │
                  X: LOADING → apply(ctx) 跑起来 → ACTIVE
                        │
   provider 的 fiber dispose（服务消失）→ X 被 unload → 回到 PENDING 等下一次
```

这与主流 DI「启动时一次性拓扑排序」有本质差别，也是热插拔成立的根因：**依赖是持续成立的关系，不是启动时算一次的结论**。对应功能描述：`dsh-app-boot/README.zh.md:94`「等待服务的条目报告为警告……**出现提供方后它即启动**」。

### 4.3 三种「有条件挂载」的真实写法

| 写法 | patch 证据 | 语义 |
|---|---|---|
| `disabled: true` | `dsh-base/cordis.patch.yml:18`（`tool-plugin-manager`） | 硬关 |
| `disabled: !!js` + 表达式 | `dsh-base:22`（`!ctx.get('profileContext')`）、`:30`、`:107`、`:111` | **在 loader 上下文里求值**：服务在就开、不在就关——「按环境裁剪组合」的正式机制 |
| `disabled: !!js process.platform === 'win32'` | `dsh-base:251`、`:256` 及成对的取反 | 平台分支（POSIX bash 栈 / Windows pwsh 栈） |

时序细节有原文兜底，`dsh-cmdline/README.zh.md:93`：「Loader 会把每行的 `!!js` 插值**推迟到该行声明的注入全部激活之后**」。→ **条件求值发生在依赖满足之后**，所以 `!!js` 可以安全地 `ctx.get('某服务')`。

### 4.4 分组 + 作用域隔离：`group: true` + `isolate`

`dsh-experimental-ralph-bundle/cordis.patch.yml:3-10`：

```yaml
- insert:
    - id: bundle-optional-ralph
      group: true
      isolate:
        workflowEngine: true
      config:
        - id: optional-ralph-workflow
          name: '@deepseek-ai/dsh-workflow-ptc'
```

对应 `cordis/lib/types/context.d.ts:83` 的 `isolate(name, label?)`：「Create a child context with an independent service scope for `name`…… **Passing the same `label` to two `isolate()` calls joins their scopes.**」——**同一能力在一个进程里挂两套不同实现**靠它，而不是靠「多提供方」。三个真实用例：`workflowEngine`、`sessionQuery`（`dsh-experimental-session-search`）、`terminals`、`planMode`、`compaction`（`dsh-web-app/presets/cordis.patch.yml:67-71`）。

### 4.5 一条反直觉的结论

全仓 `cordis.patch.yml` 里 `- id:` 条目 96 条，**写 `inject` 的只有 5 个 bundle 里的共 7 行（headless:26、sdk-minimal:13、sdk-app:19、acp-app:17、web-app:181/199/236）**。因为**绝大多数依赖声明在代码里（`static inject` / `export const inject`）**，patch 的 `inject` 只用于「宿主启动器要等一个运行时才出现的服务」这种特例。

→ **Kotlin 侧：依赖声明应当编译进插件元数据（代码级），而不是配置文件级。** 配置文件只承载「装什么、配什么、开不开」，不承载「依赖谁」。

---

## 5. 三个最值得抄的 seam，逐个解剖

### 5.1 `ctx.llm`：一个服务 + N 个适配器路由 =「换后端不改调用方」

#### 形状

- **服务**：`class LlmRuntime extends TypertRemoteService`，ctx 键 `llm`（`dsh-llm/lib/types/index.d.ts:30`）。服务本身**零配置**：「服务本身没有任何配置，也不包含提供方协议代码」（`dsh-llm/README.zh.md:30`）。
- **适配器契约**：`abstract class LlmAdapter`（`:130`），方法 8 个，**只有 `stream` 是抽象**：

```ts
abstract stream(options: GenerateOptions): AsyncIterable<StreamChunk>;   // :196 唯一抽象
providerInfo(provider: string): LlmProviderInfo;                        // :136 有默认实现
providerRetryPolicy(_provider: string): ResolvedRetryPolicy | undefined; // :142
imageRequestPricing(_provider: string, _model: string): LlmImageRequestPricing | undefined; // :152
imageRequestTarget(_provider: string, _model: string, image: ImageAttachmentRef): ImageRequestTarget; // :161
listModels(_provider: string): Promise<readonly LlmModelInfo[]>;        // :170 基类返回空列表
resolveModel(provider: string, model: string, _signal?: AbortSignal): Promise<LlmResolvedModelInfo>; // :180
prepareCall(provider: string, model: string, signal?: AbortSignal): Promise<PreparedAdapterCall>;    // :190
```

**这 1 个抽象 + 7 个默认实现的切法极其值得抄**：适配器作者只写最难的那一段（怎么把请求变成 provider 的线上字节流），其余全部「不写就有合理默认」——`listModels` 默认空列表（`dsh-llm/README.zh.md:26`：「基类实现返回空列表，因此不向 GUI 提供模型」）、`imageRequestPricing` 默认不声明（d.ts:`146-147`：「The default declares none, so consumers fall back to their own neutral estimate」）。

#### 注册：路由名是键，不是类名

```ts
registerAdapter(providers: string[], adapter: LlmAdapter): AdapterRegistrationHandle;  // :262
```

注释原文（`:252-258`）：「Register an adapter for the given provider routes. **Throws `LlmError` with code `DUPLICATE_ADAPTER` if any provider already has an adapter (all-or-nothing).** Disposed with the fiber.」

三个细节构成「换后端不改调用方」：

1. **调用方只认路由字符串**：`ctx.llm.stream({ provider: 'deepseek-official', model: 'deepseek-v4-flash', messages: [...] })`（`dsh-llm/README.zh.md:46-50`）。换适配器 = 换谁的 `registerAdapter` 覆盖 `deepseek-official` 这个字符串，调用代码一行不动。
2. **重复路由是硬失败**：`dsh-llm-deepseek/README.zh.md` 里明写「为 `deepseek-official` 注册任何其他适配器会以 `DUPLICATE_ADAPTER` 失败」。→ **路由的归属是排他的**，杜绝「两个适配器抢同一路由、谁后注册谁生效」这种不确定性。
3. **可原子 replace**：`AdapterRegistrationHandle` 既有 `()` 又有 `replace(providers)`（`:202-212`），`commitRoutes` 的注释（`:265-271`）说「Swap this registration's routes for the prepared ones **in one synchronous section, so no observer can see the registry between the release and the re-registration**」。→ **热切换不会出现「路由短暂为空」的窗口**。

#### 「换提供方就换掉整个执行世界」在 llm 上怎么成立

关键在于：**`LlmRuntime` 里还有一条跨 seam 的引用**——`private fileReadPath`（`:415`），注释写「Resolve the current execution-world read path of one durable file reference **through the mounted attachment and filesystem providers**」。也就是说 `ctx.llm` 不是纯抽象的：它把「文件引用 → 执行世界路径」这一步委托给 `ctx.fs` + `ctx.attachments`。

→ **换 `ctx.fs` 后端，模型的文件引用解析路径跟着变**；换 `ctx.llm` 的适配器，模型协议跟着变。两者互不牵连，但都在同一次组合里生效。这是 dsh 分层最漂亮的地方：**每个 seam 只在自己那一格换，跨格引用都走 ctx 键而不是直接 import 具体实现。**

#### 还有一层：`registerConfigurableProviders`（值得单独看）

```ts
registerConfigurableProviders(entries: readonly LlmConfigurableProvider[]): DirectoryRegistrationHandle; // :290
```

注释（`:283-288`）：「Declare provider routes an adapter plugin **can activate through configuration**. Registration is all-or-nothing… Disposed with the fiber.」——即：适配器插件先「声明我自己支持哪些路由」，再由配置界面**激活**其中一个。`dsh-llm/README.zh.md:57` 描述了效果：「配置界面因此可以**激活休眠提供方并编辑连接信息，无需重启**」。→ 这是「提供方可以休眠」的机制，也是 Kotlin 侧最该抄的一点（见 §6.4）。

---

### 5.2 `ctx.fs` + `ctx.subprocess` + `ctx.shell` + `ctx.sandbox`：四层叠出来的「执行世界」

这是 dsh 最有分量的一块，也是 mcp 现有 `CapabilitySeam.kt` 已经摸到、但只做了 1/4 的地方。

#### 四层的职责边界（全部有原文）

| 层 | ctx 键 | 职责 | 明确**不**做什么（原文） |
|---|---|---|---|
| 文件 | `ctx.fs` | 「解析、stat、读取、列出、监听、写入、编辑」；**后端拥有目标身份、执行世界坐标、解码、二进制拒绝与原子性** | 「**绝不规定如何存储字节**」（`dsh-fs/README.zh.md:38`）；「**没有删除、重命名或复制**」「`listDir` 只列出一层，递归、glob、分页与搜索不在范围内」（`:114-115`） |
| 进程 | `ctx.subprocess` | 「解析可执行文件、启动显式指定的子进程或真实终端会话、流式读取或有界收集输出，并终止完整的受管进程范围」 | 「**每次请求都指定 argv、工作目录、stdio、环境覆盖、终止宽限期与取消信号，不会添加 shell 解释或隐藏的执行默认值**」（`dsh-subprocess/README.zh.md:12`）；「**时限、拆卸策略与面向模型的渲染由调用方负责**」 |
| 命令语义 | `ctx.shell` | 「运行输出有界的 shell 命令，或让命令作为后台工作继续运行」；**拥有退出标记格式** | 「**seam 本身不是执行器**」（`dsh-shell/README.zh.md:56`）；「**没有交互式输入词汇**——`stdin` 只在 spawn 时写入一次并关闭」（`:135`） |
| 隔离 | `ctx.sandbox` | 「让子进程及其派生的所有进程在逐调用文件访问策略下运行」，唯一抽象方法 `confine(argv, policy, signal)` | 「**这种限制只适用于与宿主共享内核和文件系统的进程**；需要隔离整个环境时，请使用容器、microVM 或远程执行器」（`dsh-sandbox/README.zh.md:12`）；「**`danger-full-access` 有意绕过 `ctx.sandbox`**」（`dsh-bash-sandbox/README.zh.md:173`） |

#### 一份策略，四个消费方：`ctx.sandboxPolicy` 是那个「共享坐标系」

`dsh-sandbox-policy/README.zh.md:12`：「使用本包可以让**每次受限的 bash、文件系统和终端调用遵循同一份文件操作策略**。部署方选择默认模式和回退工作区根目录，每个会话则可以独立切换模式。会话选择可跨重启保留，**所有强制执行能力在一次调用中使用相同的模式和工作区**。」

它怎么做到「一次调用同一个模式」？`SandboxExecutionPolicy` 是**逐调用传参**，不是 provider 上的字段。`dsh-sandbox/lib/types/index.d.ts` 的接口注释写得很硬：

> What one confined execution is allowed to touch — **carried PER CALL, not fixed on the provider**: two consumers may confine under different policies at the same instant (bash under `read-only` while a confined child agent needs its state directory writable), and an approved escalated retry is a new call with a wider policy. **Defaulting/resolution is an explicit step at the consumer boundary; the provider treats the policy as fully specified.**

于是 `ctx.fs` 的 `writeText` / `editText` 签名里就带着 `sandboxPolicy?: SandboxExecutionPolicy`（`dsh-fs/lib/types/index.d.ts:221/235`）——**文件系统和 shell 共享同一个 policy 对象**，这是「两个能力族不会约束到不同根目录」的实现手段（`dsh-fs-sandbox/README.zh.md`：「围栏按调用生效：工具层把调用会话的模式与工作区根目录解析为**与 bash runner 收到的相同策略**，因此文件系统与 shell 两个能力族绝不会约束到不同根目录」）。

#### 「换提供方就换掉整个执行世界」的完整证明链

以「本地 → 远程沙箱（e2b 之类）」为例，dsh 的做法是**换掉两个 seam 的提供方，消费方一行不改**：

```text
改前：  fs-local (ctx.fs)  +  subprocess-local (ctx.subprocess)  +  bash-local (ctx.shell)  +  sandbox-local (ctx.sandbox)
改后：  fs-remote (ctx.fs) +  subprocess-remote (ctx.subprocess) +  bash-remote (ctx.shell)
       —— sandbox 这一层直接消失，因为远端不共享宿主内核

不动：  dsh-tool-fs、dsh-tool-bash、dsh-fs-observation-policy、dsh-sandbox-policy 的消费代码
      —— 它们只认 ctx.fs / ctx.shell / ctx.subprocess / ctx.sandboxPolicy 四个键
```

证据：

- `dsh-fs/README.zh.md:32`：「挂载任一后端都会填充 `ctx.fs`；**更换后端不会改变策略插件、工具或工具 schema**。」
- `dsh-shell/README.zh.md:56`：「seam 本身不是执行器：**每个组合只挂载一个提供方，工具即可不加改动地工作**。」
- `dsh-sandbox/README.zh.md`（Use 节）：「当进程必须在隔离环境中运行时请另选方案——**容器、microVM 或远程执行器会替换整个 `ctx.shell`/`ctx.fs` 能力，而不是在这里添加后端**。」
- `dsh-subprocess/lib/types/index.d.ts`（类注释）：「Implementations must honor these semantics: **Executable paths belong to one execution world shared with the mounted filesystem provider.**」——这句话是「执行世界」四个字的权威定义：**fs 的路径空间与 subprocess 的可执行路径必须是同一个世界**。

#### 一个必须抄的细节：`sandboxMode` 是可查询的能力事实

`ShellExecutor` 上有一个**非抽象** getter：`get sandboxMode(): SandboxMode | undefined`，注释是「The sandbox mode this executor applies by default, or `undefined` when it does not sandbox commands」。而 `dsh-shell/README.zh.md:56` 补了它的用途：「**`bash` 与 `pwsh` 工具只在挂载沙箱执行器时公布升权字段**」。

→ 这就是「**消费方要按提供方的能力调整自己的对外 schema**」的机制。Kotlin 侧对应：接口里放一个 `val capabilities: Set<Capability>` 或 `val sandboxMode: SandboxMode?`，工具注册时读它决定要不要暴露额外参数。**不要**靠 `when (provider is BashSandboxExecutor)` 这种类型判断——那就把 seam 又焊死了。

### 5.3 `ctx.tools`：注册表 + 五段流水线 + 作用域裁剪

#### 为什么它不是 seam，却比 seam 更值得抄

`ctx.tools` 是 `class ToolRuntime extends Service`（具体类，不是抽象类），因为它是**汇聚点**：所有工具包往里塞定义，agent loop 从里面取可见集合。它同时承担了三件在 dsh 别处被拆成三个包的事：注册表、执行流水线、提示词供给。

#### 三张面孔

**(a) 注册表**：`register(definition: ToolDefinition): () => void`（`dsh-tools/lib/types/index.d.ts:637`）。`ToolDefinition` 的契约（`:106-127`）：必填 `output: ToolOutputDefinition`（`schema` + `render(args, value): ContentBlock[]` + 可选 `presentationMeta`），`execute(args, exec): Promise<unknown>` **只返回规范的、可无损序列化的 JSON 值**——渲染成模型可见文本是 `render` 的事。

这个「**规范值 / 渲染值分离**」是硬设计，原文（`dsh-tools/README.zh.md`）：「规范值属于执行过程；Session 记录渲染后的内容及可选展示元数据。**替换或脱敏这些内容不会移除程序化调用方可读取的规范值**；需要禁止该访问的策略必须阻止执行或替换该值。」

**(b) 五段流水线**（全在 `Events` 里声明）：

| 阶段 | 事件 | 能做什么 |
|---|---|---|
| 前 | `tools/pre-execute` | allow / deny / ask / cancel；「missing approval support turns `ask` into denial」 |
| 环 | `tools/execute` | 「timeout, retry, or metrics」，只能改 `exec.signal` |
| 后 | `tools/post-execute` | 「Accept, replace, enrich, or block a normalized dispatch result」 |
| 终 | `tools/result` | 只观察冻结结果（emit） |
| 变更 | `tools/change` | 注册表变更通知（emit，**刻意不过滤作用域**，因为全局变更影响每个 agent 的下一次组装） |

**(c) 作用域裁剪**：`restrict(filter)` / `get(name, scope)` / `schemas(scope)`（`:637-712`）。注释的关键句：「**Restrictions intersect; scoped registrations remain visible.**」「a plain-context guard applies globally; one registered through `agent.ctx` applies only to that agent.」——守卫是**单调**的：「**no guard can force-allow a call another guard denied**」（`:650-651`）。

#### 与提示词的耦合是「自动」的

`dsh-system-prompt/README.zh.md:82`：「工具 schema 提供方在每次组装时求值，并贡献模型可见的 `ToolSchema` 集合；**`ToolRuntime` 会自动注册自身**，因此大多数工具在此无需手动接线。」

→ 抄这条：**注册一个工具 = 它同时出现在「可执行」与「模型可见」两个面上**，不存在「注册了但模型看不到」这种中间状态。dsh 用「同一份定义投影两次」保证这一点。

#### 一个反面教训（直接对应 mcp 现状）

`dsh-tools/README.zh.md` 的已知限制里有一条：「**定义中的 `timeoutMs` 仅作声明之用**：注册表绝不会强制执行截止时间；要强制执行，必须使用 `@deepseek-ai/dsh-tool-call-timeout-policy` 包装层。」——**能力声明与能力执行分开两个包**，声明只用于展示/校验，执行必须另有插件。

---

## 6. 映射到 Kotlin：`interface + provider 注册表 + 依赖声明`

### 6.1 一对一映射表

| dsh / Cordis 概念 | 真实证据 | Kotlin 等价物 | 说明 |
|---|---|---|---|
| `interface Context { fs: FileSystem }`（declare module） | `dsh-fs/.../index.d.ts:16-17` | `object Keys { val Fs = ServiceKey<FsApi>("fs") }` + `class Ctx { fun <T> get(k: ServiceKey<T>): T? }` | Kotlin 没有声明合并，只能手写一张键表；**键表必须是唯一真源**，别在别处再写一遍字符串 |
| `abstract class FileSystem extends Service` | `dsh-fs/.../index.d.ts:61` | `interface FsApi`（纯接口）+ 各 Provider `class LocalFsApi(...) : FsApi` | dsh 用抽象类是因为 `extends Service` 白拿注册与 dispose；Kotlin 用纯接口 + 显式注册，避免类继承链 |
| `ctx.provide(name, value)` / `Service(ctx, name)` | `cordis/lib/types/reflect.d.ts` | `registry.provide(key, impl): Closeable` | 返回 `Closeable`，与 dsh 的 disposer 同义 |
| 「一个 context 只能挂一个实现」 | `dsh-subprocess/README.zh.md:32` | `provide` 里 `check(现有 != null) { throw DuplicateService("fs") }` | **必须硬失败**，否则「换后端」会变成静默后写覆盖 |
| `ctx.get(name, strict)` 返回 `undefined` | `reflect.d.ts` | `registry.getOrNull(key): T?` | 可选依赖专用 |
| `static inject: string[]` / `export const inject` | 60 处 `static inject` | `interface PluginDescriptor { val depends: List<ServiceKey<*>> }` | 声明在**代码里**，不进配置文件（理由见 §4.5） |
| `PENDING` 状态 | `fiber.d.ts:68` | `enum PluginState { PENDING, LOADING, ACTIVE, FAILED, DISPOSED }` + 每次 provide/close 后跑一遍 `reconcile()` | 这是整套机制的心脏，约 60 行 Kotlin |
| `ctx.inject([...], cb)` 可选依赖 | `registry.d.ts:101-113` | `registry.whenAvailable(listOf(FsKey, SubprocessKey)) { ... }` 返回 `Closeable` | 用于「有就装上、没有就跳过」的贡献方 |
| `Events` + waterfall / emit | `dsh-fs/.../index.d.ts:19-53` | `EventBus`，`emit(name, payload)` 与 `waterfall(name, payload, next, decider)` | waterfall 的 `next()` 语义必须照抄：**第一个返回值者赢，其余不再被调用** |
| `isolate(name, label)` | `cordis/lib/types/context.d.ts:83` | `registry.scope(owner: String): ScopedRegistry` | 按 agent / 会话隔离，用 `Map<String, ServiceKey>` 或带 `owner` 的键 |
| `cordis.patch.yml` | `dsh-base/cordis.patch.yml` | 复用现有 `CordisPatch.kt`（已实现） | 只承载「装什么/配什么/开不开」，不承载依赖 |

### 6.2 一个可直接照抄的 Kotlin 骨架

```kotlin
// ── 1. 键：唯一真源，替代 declare module
class ServiceKey<T>(val name: String) {
    override fun toString() = name
}

object Seams {
    val Fs = ServiceKey<FsApi>("fs")
    val Subprocess = ServiceKey<SubprocessApi>("subprocess")
    val Shell = ServiceKey<ShellApi>("shell")
    val Sandbox = ServiceKey<SandboxApi>("sandbox")
    val SandboxPolicy = ServiceKey<SandboxPolicyApi>("sandboxPolicy")
}

// ── 2. 约定：纯接口，只写业务语义，不写生命周期
interface FsApi {
    suspend fun resolve(path: String, cwd: String? = null): FsTarget
    suspend fun readText(target: FsTarget): String
    suspend fun writeText(target: FsTarget, content: String, expected: FsVersion? = null): FsWriteOutcome
    suspend fun editText(target: FsTarget, edit: FsEditRequest, expected: FsVersion? = null): FsEditOutcome
    // 可选能力用默认实现，不给抽象（对齐 FileSystem.watch / processPathFromHostPath）
    suspend fun watch(target: FsTarget, changed: () -> Unit): Closeable = throw UnsupportedOperationException("watch")
}

// ── 3. 注册表：provide 返回 Closeable，重复即抛，provide/close 后 reconcile
class ServiceRegistry {
    private val impls = ConcurrentHashMap<String, Any>()
    private val waiters = CopyOnWriteArrayList<Waiter>()

    fun <T : Any> provide(key: ServiceKey<T>, impl: T): Closeable {
        val prev = impls.putIfAbsent(key.name, impl)
        require(prev == null) { "duplicate service: ${key.name}" }   // 对齐 ctx.provide 的 throws
        reconcile()
        return Closeable {
            impls.remove(key.name, impl)   // 只摘自己那一份
            reconcile()                    // 唤醒/休眠依赖方
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(key: ServiceKey<T>): T? = impls[key.name] as T?

    fun <T : Any> get(key: ServiceKey<T>): T =
        getOrNull(key) ?: throw MissingService("${key.name} is not provided")

    /** provider 上线/下线时，把每个插件重新判定一次：这就是 dsh 的「拓扑排序」。 */
    private fun reconcile() { /* 逐个 waiter 检查 depends.all { impls.containsKey(it) } */ }
}

// ── 4. 插件描述符：依赖声明在代码里
interface PluginDescriptor {
    val id: String
    val depends: List<ServiceKey<*>>      // 对齐 static inject: string[]
    val provides: List<ServiceKey<*>>     // 对齐 Plugin.Base.provide
    fun apply(ctx: Ctx): Closeable         // 对齐 apply(ctx) 返回 disposer
}
```

对照 `cordis/lib/types/registry.d.ts` 的 `Plugin.Base`，我们把 `inject` / `provide` 两个字段原样搬了过来（同一个 d.ts 里就写着：`inject?: Inject;  // Services the plugin requires; it only loads while all are available.` 与 `provide?: string | string[];`）。

### 6.3 三个绕不过去的难点

#### 难点 1：Kotlin 没有动态 import → 「代码插件」与「脚本插件」必须是两种 kind

dsh 的 loader 用**模块标识字符串**动态 import：`cordis-plugin-loader/README.md` 的 `name` 字段写着「Module specifier imported by the loader」，`dsh-app-boot/README.zh.md` 还说「插入条目的插件名可以是**绝对文件系统路径、文件 URL 或包标识符**」。Android 上没有这种东西（`DexClassLoader` 能加载 dex，但要求插件的 Kotlin 代码预先按宿主接口编译，且宿主接口一变全废）。

**建议的取舍**（对齐 mcp 现状：`PluginExecutor` 已有 `script` / `static` 两种 `impl.kind`）：

| 插件 kind | 能否声明 depends | 换执行世界的能力 |
|---|---|---|
| `code`（内置，编译进 APK，走 `PluginDescriptor` 表） | 能 | **只有它们能 `provides` 一个 seam** |
| `script`（外部包，bash/python 脚本） | 不能（只取 `ctx.getOrNull`） | 只能做工具，不能做 provider |
| `decl`（外部包，纯声明 json 的 static 工具） | 不能 | 只能做工具 |

这条约束不是妥协，而是**更安全**：dsh 里能提供 `ctx.fs` 的也只有随包发布的 `fs-local` / `fs-sandbox`，第三方插件提供核心 seam 从来不是主路径。

#### 难点 2：Android 没有 pnpm → 放弃「传递依赖解析」，改成「自包含插件包」

dsh 有一整套运行时解析：`dsh-app-boot/README.zh.md`：「挂载 profile 条目前，`dsh` launcher 会从**安装依赖图与有序 bundle 依赖图计算一份不可变的 runtime resolution**。…将 runtime resolution 安装到 Node 的 ESM 与 CommonJS 解析器中，**不创建 fallback 链接**。」

Kotlin/Android 做不到也不该做。可落地的替代：

1. **插件包 = 一个 zip 目录**，自带 `tools.json` / `scripts/` / `skills/`（mcp 现已如此）。不解析传递依赖，不装依赖。
2. **依赖声明只用于「诊断」**：插件写了 `requires: ["fs"]`，宿主在加载时校验并给出「缺少 fs 提供方（请启用内置 fs 插件）」——**这是为了报错可读，不是为了排序**。
3. **不要重造 npm**：dsh 的 `dsh-plugin-manager` 之所以要 pnpm，是因为 Node 生态的包是代码。我们的插件包是数据，问题不存在。

#### 难点 3：类型擦除 → `ServiceKey<T>` 只能提供编译期便利，运行时靠字符串 + 显式校验

dsh 的 `ctx.get('sessionProjections')` 能返回正确类型，靠的是 TS 的 `interface Context { sessionProjections: X }` 声明合并。Kotlin 的类型参数在运行时擦除，`ServiceKey<FsApi>` 与 `ServiceKey<ShellApi>` 运行时无法区分。三种补法，建议**组合使用 1+3**：

1. `inline fun <reified T : Any> Ctx.get(key: ServiceKey<T>): T?` —— reified 让调用点做 unchecked cast，编译期仍有类型检查。
2. `provide` 里存 `impl::class.qualifiedName`，`get` 时**只做日志级断言**（不抛，因为接口实现类名不可预测）——用于排查「挂错实现」。
3. **给每个 seam 配一个 `ContractTest`**。这是 dsh 的真做法：`dsh-storage/README.zh.md` 明写「[`src/backend.ts`] 是后端实现者的规范性约定，由 **`tests/contract.ts` 中的共享一致性套件逐条款检查**」；`dsh-session-persistence-jsonl/README.zh.md` 也说「其可观察行为由共享 seam 测试套件（`runPersistenceContract`/`runLiveWritePathContract`）钉住」。→ **类型擦除的损失，用契约测试补回来。**

#### 额外一条：线程模型（dsh 是单线程事件循环，Android 不是）

Cordis 全部在 Node 单线程上跑，所以 `provide` / 唤醒 / `apply` 的顺序天然串行。Android 里 `CapabilityRegistry` 会被 UI 线程、IO 线程、PRoot 回调线程同时读写。必须补两件事：

1. **注册表状态机串行化**：`reconcile()` 用 `Mutex` 或单线程 dispatcher（`Dispatchers.Default.limitedParallelism(1)`）跑，`provide` / `close` 都往它投递。
2. **`apply` 明确在哪个线程跑**：dsh 隐含「同步 apply」。Kotlin 里应把 `apply` 声明成 `suspend`，由注册表在受控 dispatcher 上调用，**禁止**在 apply 里切到主线程等锁。

### 6.4 针对 mcp 现状的具体落差（逐条）

仓库 `/storage/emulated/0/Work/agent-toolbox-kotlin` 里 `app/src/main/java/com/mcp/CapabilitySeam.kt`（285 行）已经做对了三件事：

| 已有 | 对应 dsh 的哪一条 | 评价 |
|---|---|---|
| `interface FsProvider` / `ShellProvider` / `SubprocessProvider` | Service Definition（`FsApi` / `ShellApi` / `SubprocessApi`） | ✅ 方向正确 |
| `object CapabilityRegistry { var fs / var shell / var subprocess }` | `ctx.provide` 的注册表 | ⚠️ 只是可写字段，缺「重复即抛」「disposer」「唤醒」 |
| `selectBackend(ctx)` 按 root 状态选 proot/native-chroot | `resolve` + `sandboxMode` 的能力事实 | ✅ 思路对（按环境选后端）；但选择逻辑写在消费方而非注册表 |
| `Toolbox.addBeforeCallHook` 返回 `() -> Unit` 撤销句柄 | disposer 纪律 | ✅ 这一条已经和 dsh 同构 |

还缺的（按投入产出排序）：

1. **`ServiceKey<T>` + `provide` 硬失败**（半天工作量）：把三个 `var` 换成 `ConcurrentHashMap<String, Any>` + `provide/getOrNull`。收益：杜绝「两个插件都设 fs，后设的静默赢」。
2. **`PluginState.PENDING` + `reconcile()`**（一天）：让「工具插件先加载、fs 提供方后加载」能自动成立，而不是靠初始化顺序。收益：彻底摆脱 `App.onCreate` 里的手工排序。
3. **`SandboxExecutionPolicy` 逐调用传递**（两天）：现在 `FsProvider.resolveTarget` 没有 policy 参数，沙箱只能靠 provider 内部状态。改成 `writeText(target, content, policy)` 签名后，`fs` 与 `shell` 能共用同一份 session 策略——正是 `dsh-fs-sandbox` 的 `checkedTarget` 逻辑。
4. **把 `fs/*` 从方法搬到事件**（一天）：`Toolbox` 已有 `ToolCallHook`，同样可以在 fs 写前发 `fs/write-intent`，「先读后写」策略成为可插拔监听器，而不是 `resolveTarget` 里的一段 if。
5. **`ctx.inject` 的可选依赖**（一天）：让 `dsh-spill-policy` 式的「有 spillStore 就 spill、没有就原样返回」在 Kotlin 里也成立，而不是每个调用点写 `CapabilityRegistry.fs != null`。

**不要抄的部分**：`isolate` 的多作用域（除非要支持「同一进程多套执行世界」，mcp 暂无此需求）、`TypertRemoteService`（远端序列化，我们不做 wire 协议）、`!!js` 表达式求值（Kotlin 脚本引擎已经够用，且 `!!js` 会带来任意代码执行风险）。

---

## 7. 存疑与「没找到证据」的地方（不猜）

| 事项 | 结论 |
|---|---|
| `dsh-approval` 包 | **不存在**。目录里只有 `dsh-user-approval`（`ls` 实查；README 里所有 `ctx.approval` 都指向它）。`ctx.approval: ApprovalService` 来自 `dsh-user-approval/lib/types/index.d.ts:21`。 |
| `dsh-session-title*` 三包分工 | `dsh-session-title`（服务 + 折叠 + 注册表）、`dsh-session-title-llm`（**共享的模型执行模块，不是提供方**，:`description` 写「面向会话标题提供方的共享模型执行策略」）、`dsh-session-title-first-prompt-llm`（真正的提供方）。第三包名与 base patch 里的 id `session-title-llm` 不一致（patch 写 `dsh-session-title-first-prompt-llm`）——**以 patch 为准**。 |
| `ctx.mcpResources` 在 README 里的出现 | `grep ctx.mcpResources */README.zh.md` = **无输出**。该键只存在于 `.d.ts`（`dsh-mcp-resources/lib/types/index.d.ts:11`）。→ 它更像是「工具包的内部运行时」而非被广泛消费的 seam。 |
| `static inject` 的**内容** | d.ts 里一律写成 `static inject: string[]`（**字面量类型被擦成 string[]**），所以从类型文件读不出「依赖了哪些具体服务」。真实内容在 `.js` 实现体里，按约束未读。→ 本报告中「某包依赖某服务」的判断，依据是 README 正文表述（如 `dsh-skill-filesystem/README.zh.md:60`「它需要 `ctx.skills`」），不是 d.ts。 |
| `ctx.provide` vs `ctx.set` 的实际使用比例 | 类型层可确认二者语义不同，但**哪个包用哪个**只能看 `.js`，未读。本报告的表述是「`Service` 构造函数内部走 `provide`」（有 d.ts 原文），不推断各包手写调用。 |
| 「拓扑排序」 | 「拓扑」二字在 dsh README 里只出现 3 处，且全部指「注册表当前的集合结构」而非加载顺序：`dsh-llm/README.zh.md:195`「`llm/adapters-updated` 事件按设计不携带载荷；消费方重新读取注册表，而不是在事件中接收**新拓扑**」、`dsh-acp/README.zh.md:97`「`initialize` 只公布已挂载支持，**拓扑变化**会发布完整配置选项」。**没有任何一处描述「加载期依赖排序」**，`dsh-base/cordis.patch.yml:12` 反而明确否认「行序有装载语义」。→ §4 的结论是「服务可用性驱动的唤醒」，不是「排序」。 |
| `dsh-fs` 的 `watch` 是否为所有后端必须 | 不是。`FileSystem.watch` 有默认实现（d.ts `:71`），且 `dsh-fs/README.zh.md` 说「**不支持监听的提供方直接拒绝，不使用轮询**」——所以它是「可选能力 + 默认抛」。 |
| `dsh-fs-observation-policy` 为何不注册服务 | 有明确原文（`:62`），已引。**这是一个可直接照抄的架构决策**：策略走事件不走服务，因为「移除它不会在服务注入边界破坏 `dsh-tool-fs`」。 |
| `dsh-llm` 的重试为何不在 seam 上 | `dsh-llm/README.zh.md:93`：「**本服务从不自行重跑请求**：重试是 `dsh-llm-retry` 在 agent 失败步骤扩展点上的职责。」→ 又一个「策略不进 seam」的例证。 |

---

## 8. 引用文件清单（可复核）

**README.zh.md（36 个重点包全部读过，其中以下有直接引用）**：

`dsh-llm`、`dsh-llm-deepseek`、`dsh-fs`、`dsh-fs-local`、`dsh-fs-sandbox`、`dsh-subprocess`、`dsh-subprocess-local`、`dsh-shell`、`dsh-bash-local`、`dsh-bash-sandbox`、`dsh-sandbox`、`dsh-sandbox-local`、`dsh-sandbox-policy`、`dsh-user-approval`、`dsh-tools`、`dsh-system-prompt`、`dsh-session`、`dsh-session-persistence`、`dsh-session-persistence-jsonl`、`dsh-session-query`、`dsh-session-query-sqlite`、`dsh-storage`、`dsh-storage-json`、`dsh-storage-domain`、`dsh-skill`、`dsh-skill-filesystem`、`dsh-subagent`、`dsh-mcp-resources`、`dsh-web`、`dsh-web-search-deepseek`、`dsh-web-fetch-http`、`dsh-credentials`、`dsh-credentials-local`、`dsh-authorization`、`dsh-session-title`、`dsh-session-title-llm`、`dsh-session-title-first-prompt-llm`、`dsh-compaction`、`dsh-compaction-basic`、`dsh-token-meter`、`dsh-permission-presets`、`dsh-jobs`、`dsh-jobs-local`、`dsh-attachment`、`dsh-attachment-local`、`dsh-spill`、`dsh-spill-local`、`dsh-ptc-runtime`、`dsh-ptc-runtime-node`、`dsh-scope`、`dsh-terminal`、`dsh-terminal-bash`、`dsh-agent-loop`、`dsh-agent`、`dsh-agent-preset-registry`、`dsh-agent-tool-presentation`、`dsh-fs-observation-policy`、`dsh-file-reference`、`dsh-app-boot`、`dsh-cmdline`、`dsh-headless`、`dsh-base`、`dsh-web-app`、`dsh-commands`、`dsh-llm-retry`、`dsh-tool-fs`、`dsh-tool-bash`、`dsh-tool-web`、`dsh-tool-fs-search`、`dsh-session-projection`。

**cordis 相关**：`cordis/README.md`、`cordis/lib/types/{context,fiber,reflect,registry,service,events}.d.ts`、`cordis-plugin-loader/README.md`。

**cordis.patch.yml**：`dsh-base`（529 行，逐条读过 id/name/disabled）、`dsh-headless`、`dsh-sdk-minimal`、`dsh-sdk-app`、`dsh-acp-app`、`dsh-web-app`、`dsh-web-app/presets`、`dsh-experimental-{ralph-bundle,session-search,terminal-bundle}`。

**关键 .d.ts（逐行引用）**：`dsh-fs/lib/types/index.d.ts`、`dsh-subprocess/lib/types/index.d.ts`、`dsh-shell/lib/types/index.d.ts`、`dsh-sandbox/lib/types/index.d.ts`、`dsh-llm/lib/types/index.d.ts`、`dsh-tools/lib/types/index.d.ts`、`dsh-session-persistence/lib/types/index.d.ts`、`dsh-compaction/lib/types/index.d.ts`、`dsh-user-approval/lib/types/index.d.ts`、`dsh-credentials/lib/types/index.d.ts`、`dsh-system-prompt/lib/types/index.d.ts`、`dsh-storage/lib/types/{index,registry}.d.ts`、`dsh-storage-domain/lib/types/index.d.ts`、`dsh-token-meter/lib/types/index.d.ts`、`dsh-web/lib/types/index.d.ts`、`dsh-skill/lib/types/index.d.ts`、`dsh-subagent/lib/types/index.d.ts`、`dsh-terminal/lib/types/index.d.ts`、`dsh-jobs/lib/types/index.d.ts`、`dsh-spill/lib/types/index.d.ts`、`dsh-attachment/lib/types/index.d.ts`、`dsh-ptc-runtime/lib/types/index.d.ts`、`dsh-mcp-resources/lib/types/index.d.ts`、`dsh-permission-presets/lib/types/index.d.ts`、`dsh-tool-fs/lib/types/index.d.ts`、`dsh-tool-bash/lib/types/index.d.ts`、`dsh-tool-fs-search/lib/types/search-core.d.ts`、`dsh-typert-protocol/lib/types/index.d.ts`。

**mcp 侧**（只读，未修改）：`app/src/main/java/com/mcp/CapabilitySeam.kt`（285 行）、`app/src/main/java/com/mcp/composition/{ToolCatalog,ToolRuntime}.kt`、`app/src/main/java/com/mcp/composition/plugin/{PluginManifest,PluginRegistry}.kt`、`tool-compiler/src/main/kotlin/com/mcp/toolbox/core.kt`（`class Toolbox` / `ToolCallHook` / `addBeforeCallHook`）、`examples/plugins/hello-tool/*`。

---

## 9. 三条最硬的结论（如果要只记三句）

1. **「换掉整个执行世界」不是靠一层抽象，是靠四层各自可换 + 一份共享策略对象。** `ctx.fs`（路径空间）+ `ctx.subprocess`（进程空间，注释明写「Executable paths belong to **one execution world shared with the mounted filesystem provider**」）+ `ctx.shell`（命令语义与预算）+ `ctx.sandbox`（隔离）；四个缝的提供方一起换，消费方（`dsh-tool-fs` / `dsh-tool-bash`）只认 ctx 键，一行不改。`dsh-fs/README.zh.md:32` 与 `dsh-shell/README.zh.md:56` 是这条的原文背书。
2. **「缺提供方」的默认答案是「等」，不是「报错」也不是「兜底」**，而且这是可观测、可点名、可自愈的（`PENDING` 状态 + `ctx.provide` 唤醒 + 启动审计点名 id）。危险能力的缺省另有纪律：一律失败关闭（`SANDBOX_UNAVAILABLE` / `unavailable`）。
3. **策略永远不进 seam。** dsh 把「先读后写」「重试」「超时」「沙箱裁决」「spill」全部做成**事件监听器**或**独立服务**，seam 只保留最小业务语义。`dsh-fs/README.zh.md:55`、`dsh-fs-observation-policy/README.zh.md:62`、`dsh-llm/README.zh.md:93`、`dsh-tools/README.zh.md`（`timeoutMs` 仅声明）四处独立佐证。这是 Kotlin 重构里最容易被做错、也最该照抄的一条。

