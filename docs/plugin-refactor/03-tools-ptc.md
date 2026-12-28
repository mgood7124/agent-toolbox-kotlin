# 03 · 工具系统 / PTC 执行管线 / 提示词组装 —— 可落地事实报告

> 供 mcp（Android / Kotlin）「一切皆插件」重构使用。
> 证据范围：`/root/dshcap/node_modules/@deepseek-ai/` 下 307 个包中的 README.zh.md、cordis.patch.yml、lib/types/**/*.d.ts；**未读 .js 实现体**。
> 版本：dsh 0.2.1-rc.5（`dsh/package.json` 中依赖表整齐为 0.2.1-rc.5）。
> 行号均指本机安装路径下的实际文件，便于复核。

---

## 0. 证据基线与阅读约定

| 项 | 值 | 来源 |
|---|---|---|
| 工具注册表包 | `@deepseek-ai/dsh-tools`，README.zh.md 250 行，`lib/types/` 下 14 个 .d.ts | 实查 |
| 注册表实现文件 | `lib/types/index.d.ts` 852 行，单文件承载 `ToolRuntime` + 6 条事件 | wc -l |
| schema 语法 | `lib/types/schema.d.ts` 249 行（作者面 DSL）+ `lib/types/json-schema.d.ts` 105 行（执行面 JSON Schema 子集） | 实查 |
| PTC 执行 seam | `@deepseek-ai/dsh-ptc-runtime`（抽象 Service Def）+ `@deepseek-ai/dsh-ptc-runtime-node`（唯一已发布提供方） | 两份 README |
| 提示词注册表 | `@deepseek-ai/dsh-system-prompt`，`lib/types/index.d.ts` 316 行 | 实查 |
| 呈现模式选择器 | `@deepseek-ai/dsh-agent-tool-presentation`（49 行 d.ts，只有 `mode` 一个字段） | 实查 |
| PTC 运行时进程配置项 | 9 个（`executionMode` / `timeoutMs` / `maxTimeoutMs` / `maxOutputBytes` / `maxOldGenerationSizeMb` / `maxMessageBytes` / `maxPendingCalls` / `graceMs` / `launch`） | node README 配置表 |
| 段序常量 | `SECTION_ORDERS` 33 个、`CONTEXT_ORDERS` 7 个 | system-prompt/index.d.ts |

一个贯穿全文的判断：**dsh 的「一切皆插件」在工具系统这一层体现为「注册表是唯一的扩展面，其余全是事件」**。
工具作者只需要产出两类东西 —— `ctx.tools.register(definition)` 和 `ctx.systemPrompt.section(...)`；
执行策略（审批、超时、结果裁剪、重复提醒、检查点）一律是别人在旁边挂的事件监听器，不改工具本体。

---

## 1. 工具怎么注册到 `ctx.tools`

### 1.1 服务名与 Context 合并声明

`dsh-tools/lib/types/index.d.ts:32-40` 用 TypeScript 模块合并把服务挂到 Cordis Context 上：

```ts
declare module '@deepseek-ai/cordis' {
    interface Context {
        tools: ToolRuntime;
    }
    interface Events {
        /* 六条事件，见第 2 节 */
    }
}
```

所以 `ctx.tools` 不是一个全局单例，而是**挂在当前 Context 上的服务**（Cordis 的 `Service` 子类，`index.d.ts:527` `export declare class ToolRuntime extends Service`）。服务本身由 `dsh-base/cordis.patch.yml:499` 这一行提供：

```yaml
    # The tool registry. Presentation mode is a deployment choice; omitting it here
    # keeps the schema default (native).
    - id: tools
      name: '@deepseek-ai/dsh-tools'
```

注意 `id: tools` —— patch 里的行 id 与 ctx 键名同名，**下游要覆盖配置时按 `id` 定位**（`system-prompt` 行同理，在 `:504`）。

### 1.2 schema 形态：三层，别混为一谈

这是最容易照抄错的地方。dsh 里同时存在三种「schema」，用途完全不同：

| 层 | 类型名 | 谁来写 | 格式 | 文件 |
|---|---|---|---|---|
| 工具入参（作者面） | `ParameterSchemaSpec` | 工具作者 | dsh 自造的「统一 schema DSL」，**不是** schemastery，也不是裸 JSON Schema | `schema.d.ts:82-88` |
| 工具出参（作者面） | `ValueSchemaSpec` | 工具作者 | 同一套 DSL，但编译后落在 `output.schema` 上的是**裸 JSON Schema 子集** | `schema.d.ts:76` |
| 插件配置 | `z<Config>` | 插件作者 | **schemastery**（`import z from @deepseek-ai/schemastery`） | 每个包 `index.d.ts` 的 `export declare const Config` |

入参 DSL 的原文（`schema.d.ts`）：

```ts
export type ParameterSchemaSpec = {
    [key: string]: ParameterPropertySpec;
    [key: symbol]: never;
};
export type ParameterPropertySpec = ValueSchemaSpec & {
    required?: true;
};
export type ValueSchemaSpec = StringValueSchemaSpec | NumberValueSchemaSpec | IntegerValueSchemaSpec | BooleanValueSchemaSpec | NullValueSchemaSpec | ArrayValueSchemaSpec | ObjectValueSchemaSpec | JsonValueSchemaSpec | OneOfValueSchemaSpec;
```

关键差异点：

- **必填不是 `required: []` 数组，而是每个属性上加 `required: true`**（`ParameterPropertySpec`）。参数根对象是**隐式开放对象**，编译成 JSON Schema 时才有 `properties` + `required`，见 `schema.d.ts` 的 `parameterSchemaSpecToJsonSchema`。
- 有一个**只给作者用**的节点 `{ type: "json" }`（`JsonValueSchemaSpec`），编译到 JSON Schema 时变成「只有注解、无约束」的节点，因此模型可以传任意 JSON 值。
- `object` 节点**必须显式写 `additionalProperties: boolean`**（`ObjectValueSchemaSpec` 注释：「Openness is mandatory so a nested or output object never acquires an accidental JSON Schema default」）。
- `oneOf` 至少两支（`readonly [ValueSchemaSpec, ValueSchemaSpec, ...ValueSchemaSpec[]]`）。
- 类型推导 `InferValue` 只在 **16 层容器以内**保持精确，之后退化为 `JsonValue`（`schema.d.ts` 的 `NextInferenceDepth` / `Depth["length"] extends 16`）。

执行面能强制的 JSON Schema 子集是封闭的（`json-schema.d.ts:1-30` 文件头注释原文）：

> The subset accepts any JSON root, an annotation-only schema for unconstrained JSON, one scalar `type`, object `properties`/`required`/boolean `additionalProperties`, array `items`, type-correct scalar `enum`/`const`, and exact-one `oneOf`.
> Unsupported or misplaced keywords **reject rather than being accepted without enforcement**.

也就是说：**写错的 schema 不会静默降级，而是在注册/校验阶段抛 `JsonSchemaError`（带 `violations` 清单）**。这一点在 Kotlin 侧目前是缺的（见 §6.4 陷阱 4）。

### 1.3 `defineTool` 的完整入参

`schema.d.ts` 的 `DefineToolOptions` 就是模型工具的完整作者面：

```ts
export interface DefineToolOptions<S extends ParameterSchemaSpec, O extends ValueSchemaSpec> {
    readonly name: string;
    readonly description: string;
    readonly parameters: S;
    readonly output: {
        readonly schema: O;
        render(args: InferArgs<S>, value: InferValue<NoInfer<O>>): ContentBlock[];
        presentationMeta?(args: InferArgs<S>, value: InferValue<NoInfer<O>>): JsonValue;
    };
    readonly deferLoading?: true;
    readonly timeoutMs?: number;
    /* isConcurrencySafe? / projectContent? / finalizeContent? / presentCall? / presentResult? */
}
```

`defineTool` 的返回类型是 `ToolDefinition`（= `ToolSchema` 的超集），`ToolSchema` 本身来自 LLM 层（`dsh-llm/lib/types/types.d.ts:472-483`）：

```ts
export interface ToolSchema {
    deferLoading?: true;
    name: string;
    description: string;
    /** JSON Schema object for the arguments. */
    parameters: Record<string, unknown>;
}
```

**结论（回答「name/description/parameters 从哪来」）**：三者全部由工具作者在 `defineTool({...})` 里声明；`name` 是模型可见的字符串且必须唯一（见 1.4）；`parameters` 由 DSL 编译成 `Record<string, unknown>`（JSON Schema）；`description` 是纯文本，直接进模型请求。**没有从函数签名反射、没有 JSDoc 抓取**——这是刻意的，因为 `schemas()` 只白名单这三个字段（`index.d.ts` 中 `schemaOf` 注释：「Project visible definitions onto the allowlisted model-facing schema fields, excluding execution and presentation callbacks」）。
### 1.4 `register` / `restrict` / `guard`：签名、冲突、卸载

`ToolRuntime` 的几个核心方法（`index.d.ts:637/645/656/691/712/724/766`），签名都是「**返回精确 disposer**」：

```ts
register(definition: ToolDefinition): () => void;
restrict(filter: ToolRestriction): () => void;
guard(guard: ToolGuard): () => void;
get(name: string, scope?: ScopeKey): ToolDefinition | undefined;
schemas(scope?: ScopeKey): ToolSchema[];
executionMode(exec: ToolExecutionInput): ToolExecutionMode;
execute(exec: ToolExecutionInput): Promise<ToolExecutionResult>;
```

原文 JSDoc（`register` 上方）：

```text
Register globally or in the calling agent scope. Scoped tools shadow
globals; duplicates within one layer and the reserved `run_code` name fail.
@returns the exact disposer that unregisters the tool.
```

**（1）同名冲突：同层抛错，跨层遮蔽。** 三处证据：

- 上面这段 `duplicates within one layer ... fail`；
- 类注释（`index.d.ts:525`）：`Scoped registrations shadow globals`；
- `view()` 注释：restriction 只过滤「继承来的」全局层与祖先层，**永不过滤自己这一层注册的**（原文 `That exemption is what a per-child capability filter has to keep intact`）。

给 Kotlin 侧的判据：**同层重名 = 硬失败（显式报错），跨层重名 = 遮蔽（可预期）**。mcp 的 `PluginRegistry.kt:88-95` 现在是「不覆盖 + 记一条 loadErrors」，等于把同层冲突降级成软失败——模型看到的是「这个工具没生效」，而不是「插件装坏了」。

**（2）卸载：没有 `unregister(name)`，只有 disposer。** 卸载 = 调用 `register()` 返回的闭包。`restrict` / `guard` / `presentAs` 同样返回 disposer。README「按 agent 限制工具」段：`限制在 dispose（资源释放）时解除`。

映射价值：**用「谁注册谁持有闭包」取代「全局按名字注销」**，能天然消除「插件卸载后工具还在」。

**（3）`restrict` 的失败条件**（`index.d.ts:645` JSDoc）：

```text
Empty filters, unknown names, scope-local names, and reserved transport names fail.
Restrictions intersect; scoped registrations remain visible.
```

即：空过滤、未知名、想用 restrict 屏蔽「本作用域自己注册的」、想屏蔽保留名 `run_code`——四种都报错。`run_code` 在**注册表层之外**（见 §3.2）。

**（4）`guard` 的单调性**（`index.d.ts:522`）：

```ts
export type ToolGuard = (execution: Readonly<ToolExecution>) => string | undefined;
```

返回字符串即拒绝，`undefined` 即不管。**没有 `allow` 返回值**——刻意如此：`Because guards have no allow result, listener ordering cannot turn a denial back into permission.` 安全判定必须放这一层，不能放可重排的 waterfall。

### 1.5 一个真实工具包的注册形态（可照抄的最小单位）

以 `dsh-tool-bash` 为例（`dsh-tool-bash/lib/types/index.d.ts`）：

```ts
export declare const name = "tool-bash";
export declare const inject: string[];
export interface Config { enableRunInBackground?: boolean; promoteOnTimeout?: boolean; }
export declare const Config: z<Config>;
export declare function apply(ctx: Context, config?: Config): void;
```

只有 5 个导出：`name`（Loader 诊断用）、`inject`（**声明依赖的服务名**）、`Config`（schemastery 运行时校验）、`apply`（真正注册动作）、以及类型。

25 个工具插件 `apply` 签名抽样（对 `dsh-tool-*/lib/types/index.d.ts` 做 grep）：

| 形态 | 例子 |
|---|---|
| `apply(ctx, config?)` 可无配置 | `dsh-tool-bash`、`dsh-tool-skill`、`dsh-tool-ask-user`、`dsh-tool-terminal` |
| `apply(ctx, config)` 必填 | `dsh-tool-todo`（`allowParallelInProgress` **必填无默认**，省略即加载失败）、`dsh-tool-web`、`dsh-tool-workflow`、`dsh-tool-jobs`、`dsh-tool-present`、`dsh-tool-goal` |
| `apply(ctx)` 无配置 | `dsh-tool-subagent-control`、`dsh-tool-schedule`、`dsh-tool-cordis`、`dsh-tool-call-timeout-policy`、`dsh-tool-working-directory` |
| `apply` 返回 Promise | `dsh-tool-fs-search`（要 `resolveRgPath`）、`dsh-tool-subagent`（要等 preset 挂载） |

**一个插件注册多个工具是常态**：`dsh-tool-fs` 一个插件注册 `read`/`read_image`/`write`/`edit`（每项还有独立开关 `read?: boolean`、`readImage?: boolean`、`write?: boolean`、`edit?: boolean`）；`dsh-tool-fs-search` 注册 `glob`/`grep`；`dsh-tool-jobs` 注册 `job_output`/`job_list`/`job_kill`；`dsh-tool-schedule` 注册四个 `schedule_*`；`dsh-tool-goal` 注册 `get_goal`/`create_goal`/`update_goal`。

**一个包挂多行 → 注册出不同工具名**（`dsh-base/cordis.patch.yml:380-395`）：

```yaml
    - id: tool-subagent
      name: '@deepseek-ai/dsh-tool-subagent'
      config:
        provider: spawn
        toolName: subagent
    - id: tool-subagent-fork
      name: '@deepseek-ai/dsh-tool-subagent'
      config:
        provider: fork
        toolName: subagent_fork
```

这是「**一份实现、两个模型可见工具**」的标准写法：插件从 config 读 `toolName`，不同行给不同名字（README 要求每个实例的 `toolName` 必须不同，撞名即挂载失败）。Kotlin 的 `subagent` / `subagent_fork` 类需求可直接套用。

---

## 2. 工具执行管线：六段，seam 性质各不相同

### 2.1 全貌（README「理解实现 / 设计理念」原文）

```text
每次调用都运行一条固定流水线：tools/pre-execute（可扩展的允许／拒绝／询问）
→ 已注册单调守卫 → tools/execute（环绕分发包装层）→ tools/post-execute（检查／替换、附加上下文）
→ 由定义持有的 finalizeContent → 仅观测的 tools/result 事件。
只有 tools/execute 视图可以替换必填信号，注册表会在调用主体前重新融合调用方信号。
```

完整拆解（行号 = `dsh-tools/lib/types/index.d.ts`）：

| # | 段 | 类型 | 可替换？ | 位置 |
|---|---|---|---|---|
| 0 | 参数校验 `validateArgs` / `validateJsonSchemaValue` | 注册表内建 | ❌ 不可插拔 | `schema.d.ts`、`json-schema.d.ts` 导出 |
| 1 | `tools/pre-execute` | waterfall | ✅ allow/deny/cancel/**ask** | `:47` |
| 2 | 单调 guards（`ctx.tools.guard`） | 只能拒，不能允 | ✅ 只能加拒绝 | `:522`、`:656` |
| 3 | `tools/execute` | around waterfall | ✅ 只能换 `signal` | `:58` |
| 4 | `definition.execute(args, exec)` | 定义持有 | — | `:128` |
| 5 | `tools/post-execute` | waterfall | ✅ accept/替换/**block** | `:70` |
| 6 | `projectContent` → `finalizeContent` | 定义持有的同步钩子 | ✅ 仅本工具 | `:138` / `:150` |
| 7 | `tools/result` | emit，只观测 | ❌ 冻结只读 | `:92` |
| 8 | `tools/ptc-dispatch-log` | waterfall（PTC 专属） | ✅ 只改**日志副本** | `:84` |

### 2.2 各段的准确语义（照抄注释）

**（a）`tools/pre-execute` —— 审批在这里，但它本身不是审批器。**

```ts
export type PreToolDecision =
  | { kind: "allow" }
  | { kind: "deny"; reason: string; info?: ToolErrorInfo }
  | { kind: "cancel" }
  | { kind: "ask"; reason?: string; displayReason?: { readonly en: string; readonly [locale: string]: string } };
```

`ask` 的语义：`missing approval support turns ask into denial` —— **审批能力是可选服务，没有就拒绝（fail-closed）**。`displayReason` 是「本地化展示文案」，而 `reason` 是进入审计的原始理由；两者分开（模型/用户看前者，日志存后者）。

审批实体是 `ApprovalService`（`dsh-user-approval/lib/types/index.d.ts:105`），配置只有一个 `policy?: ApprovalPolicy`：`ask` 委派给人（无 answerer 即 fail-closed），`never` 自动拒绝。每次问答**成对写进会话日志**（原文：`the audit pair must be enclosed by the durable log commit/replay boundary`）。

**硬约束（README 已知限制第 2 条）**：

```text
tools/pre-execute 有意不允许改写 exec.arguments：否则日志记录与呈现的参数
会与实际运行内容失去同步。
```

这就是 §5「模型可见即已记录」的直接推论。Kotlin 的 `ToolCallHook` 目前**允许** `rewriteArguments`（`core.kt:217` `Allow(val rewriteArguments: JsonObject?)`），等价于留了一个「日志说的和跑的可以不一致」的口子。

**（b）`tools/execute` —— 超时的唯一合法落点。**

```ts
'tools/execute'(this: Scoped<ToolRuntime>, exec: ToolDispatchExecution, next: () => Promise<ToolExecutionResult>): Promise<ToolExecutionResult>;
```

两条硬规则：`wrappers may change only exec.signal, while call identity remains immutable`；`The registry re-fuses the original caller signal before the body, so replacement cannot detach caller cancellation`。

`dsh-tool-call-timeout-policy` 是这一段唯一实现（README）：读取 `ctx.tools.get(exec.name, exec.agent)?.timeoutMs`，无声明就原样委派；有声明则 `deadline(exec.signal, timeoutMs, TOOL_TIMEOUT)` 造融合信号，dispatch 时换到 `exec` 上、`finally` 恢复。超时结果：`isError: true`，content = `Error: tool call timed out after <ms>ms`，error = `{ name: "ToolTimeoutError", code: "TOOL_TIMEOUT" }`。

并且 `timeoutMs` **完全不进模型**（`index.d.ts:158` 注释）：

```text
it is NEVER sent to the model — schemas() whitelists only name/description/parameters.
Declaring it asserts this tool forwards exec.signal to a cooperative implementation.
```

两条已知限制（必须写进 Kotlin 的方案里）：

```text
1) 协作式，绝不是硬终止——截止时间只通过 exec.signal 通知；忽略该信号的工具不会在超时时停止。
2) 没有统一预算——只有声明 timeoutMs 的工具才会获得截止；随附的 bash/read/write/edit 有意不声明。
```

**（c）`tools/post-execute` —— 结果投影的唯一合法落点。**

```ts
export type PostToolDecision =
  | { kind: "accept"; content?: ContentBlock[]; value?: never; additionalContexts?: UserMessage[] }
  | { kind: "accept"; value: JsonValue; content?: never; additionalContexts?: UserMessage[] }
  | { kind: "block"; feedback: ContentBlock[]; additionalContexts?: UserMessage[] };
```

三段式刻意设计：`accept` 只能替换 `content` 或 `value` **之一**（`never` 保证互斥）；`block` 把纠正性反馈变成一条 error 结果让模型自愈；`additionalContexts` 是「顺手带上下文给下一请求」的官方通道。

`dsh-spill-policy` 是这一段的标准消费者（`maxInlineTokens: 12500`，`dsh-base/cordis.patch.yml:421-423`）：把超大结果换成首尾 + 完整结果文件路径。注意它是**文字与图片共享同一个预算**。

**（d）`finalizeContent` —— 定义自己的最后一道，且必须 total。**

```text
同步 last-mile transform。注册表在执行开始时快照这个回调，对每个 normalized outcome 恰好调用一次，
包括绕过 tools/post-execute 的 pipeline 失败，紧接在 lossless materialization 之前。
回调必须 total 且不得抛异常。
```

顺序上它**在** `post-execute` **之后**，所以 policy 的替换权威更高。分工：`projectContent` 装「执行期间准备好的内容」（policy 之前），`finalizeContent` 做「policy 之后的最终兜底」。

**（e）`tools/result` —— 只观测，失败被吞。**

`Observe the frozen, lossless-JSON final outcome. Listener failures are contained.` 消费方：`dsh-tool-present`（成功结果追加 `deliverables/presented`）、`dsh-session-checkpoint-policy`（工具边界打检查点）。

**（f）并发：不是事件门禁，是定义上的纯同步分类器。**

```ts
isConcurrencySafe?(args: unknown): boolean;
```

- `Only true opts in; omission, exceptions, non-true returns, and invalid defineTool arguments are exclusive.` —— **fail-closed，只有严格 `true` 才并行**。
- **`并发策略不是事件门禁`**：`executionMode()` 直接读已解析定义，插件只能在**自己拥有的定义**上声明分类器。统一改并发策略这件事被刻意封死。
- 两处上限：主循环 `maxParallelToolCalls`（默认 `DEFAULT_MAX_PARALLEL_TOOL_CALLS = 10`，`dsh-agent-loop/lib/types/constants.d.ts:5`）与 PTC 子调用 `maxParallelSubCalls`（默认 10，`dsh-tools` config，设 `1` 退回严格串行）。
- 调度语义（`dsh-agent-loop/lib/types/tool-calls.d.ts` 头部）：`Exclusive calls form barriers; parallel calls use a bounded rolling pool and are reclassified before start. Dispatch may overlap, while policy, results, and result context remain model-ordered.`

**（g）取消：协作式 + 两个结果码。**

`TOOL_ABORTED = "ABORTED"`（`:374`）、`TOOL_ABORTED_BEFORE_DISPATCH = "ABORTED_BEFORE_DISPATCH"`（`:376`）。README：`调用主体前的取消为 ABORTED_BEFORE_DISPATCH，调用主体后的取消只能把成功结果替换为 ABORTED`；已开始的工作仍会被排空（`already-started work is still drained`）。

### 2.3 「seam 可替换性」判据表

| 想做的事 | 该挂在哪 | 能不能 | 证据 |
|---|---|---|---|
| 加审批规则（某类命令要问人） | `tools/pre-execute` 返 `ask` | ✅ | `PreToolDecision` |
| 加不可撤销的安全禁令 | `ctx.tools.guard()` | ✅（只能拒） | `ToolGuard` 无 allow |
| 给所有工具套超时/重试/指标 | `tools/execute` | ✅（只可换 signal） | `:58` |
| 改写模型传来的参数 | — | ❌ 明确禁止 | 已知限制第 2 条 |
| 改写返回给模型的文本 | `tools/post-execute` accept `content` | ✅ | `PostToolDecision` |
| 改写返回给**程序**的值 | `tools/post-execute` accept `value` | ✅ | 同上 |
| 统一改变并发策略 | — | ❌ 只能定义自述 | 已知限制第 1 条 |
| 加全局默认超时 | — | ❌ 只能逐工具声明 | timeout-policy 已知限制 |
| 把失败的调用整轮拦成错误 | `post-execute` 返 `block` | ✅ | `PostToolDecision.block` |
| 观测每次调用做统计/审计 | `tools/result` | ✅（失败不影响主链） | emit，contained |

这张表就是 Kotlin 重构时能照搬的 seam 清单：凡是现在写死在 `Toolbox.dispatch` 里的「按工具名分支」，都应搬成上面某一行。
---

## 3. PTC 模式

### 3.1 「PTC」到底替换了什么（一句话）

**native 模式**：模型直接发 function call，请求里带 N 个工具 schema。
**ptc 模式**：请求里只带 **1 个** 工具（`run_code`）+ 一段自动生成的 SDK 声明文本；模型写一段程序，程序内 `tools.xxx(...)` 逐次回落到**同一套注册表**的分发管线。

README（`dsh-tools`）原文：

```text
在 ptc 下，注册表公开保留的 run_code 传输以及按所加载运行时语言生成的确定性 SDK。
每个 SDK 绑定捕获冻结的 ToolSchema，经由调度器传入该次执行上下文。
在纯 ptc 下，模型直呼其他任何可见工具都会在策略之前解析为 UNKNOWN_TOOL——通告面与可调用面保持一致。
```

最后半句是全篇最重要的一条：「**通告面与可调用面必须一致**」。历史 bug 记录在 `dsh-agent-preset-registry` 引用的一条 Agent Note（`2026-08-07-ptc-executor-collapse.md`）；`dsh-tools` 里 `collapseSection` 的注释把这个 bug 讲得很清楚：

```text
Without this the model reads a catalog of tools it is told to use and no statement that only run_code may be called,
so it emits a native call, receives UNKNOWN_TOOL for a tool the prompt just declared, and concludes the deployment is inconsistent.
Its order places the rule before that guidance rather than after it.
```

### 3.2 `ctx.ptcRuntime` 的契约（抽象基类，不是接口）

`dsh-ptc-runtime/lib/types/index.d.ts` 里是 `export declare abstract class PtcRuntime extends Service`，核心成员：

```ts
export declare abstract class PtcRuntime extends Service {
    /** 源码语言，小写标识符。信息性，不作门禁。well-known: typescript / python */
    abstract readonly language: string;
    /** 执行基底，小写标识符。well-known: worker-thread / process / container */
    abstract readonly isolation: string;
    /** 源码求值形式：function-body（支持顶层 await/return）或 repl */
    get programFormat(): "function-body" | "repl";
    /** 只读描述符；缺省表示不支持数值覆盖 */
    get timeout(): { defaultMs: number; maxMs: number } | undefined;
    /** 由运行时拥有的使用说明；不需要时返回空串 */
    get executionInstructions(): string;
    /** 验证并补全部署默认值；不支持的选择在此失败 */
    abstract resolve(request: PtcRunRequest): PtcRunSpec;
    /** 执行已解析输入；程序结果作为 result 字段返回，只有服务契约误用才 reject */
    abstract run(spec: PtcRunSpec): Promise<PtcRunResult>;
    /** 释放某 owner 的保留环境 */
    release(owner: object): Promise<void>;
}
```

词汇（`dsh-ptc-runtime/lib/types/types.d.ts`）：

```ts
export type PtcBindingFunction = (args: unknown) => Promise<PtcJsonValue>;

export interface PtcBindingNamespace {
    global: string;                       // 程序里看到的名字，如 "tools"
    functions: Record<string, PtcBindingFunction>;
    errorClass?: PtcBindingErrorClass;    // 程序内可见的类型化 reject 构造器
}

export interface PtcRunRequest {
    program: string;
    stateOwner?: object;      // 状态保留的 object-identity owner
    bindings: PtcBindingNamespace[];
    cwd?: string;
    timeoutMs?: number | null; // 省略用默认；null 显式不设截止
    sandboxPolicy?: SandboxExecutionPolicy;
    signal?: AbortSignal;
}

export interface PtcRunResult {
    sandbox?: PtcRunSandbox;   // 独立于程序结果的文件策略事实
    value?: PtcJsonValue;      // 整洁完成才有；跨不过无损 JSON 边界则整次失败
    logs: string[];
    error?: PtcRunFailure;     // 失败是「字段」不是 reject
}
```

`PtcRunFailure.kind` 是**正交**的 8 个值（注释明说 `a budget expiry is not an exception, an abort is not a timeout, and a substrate death is neither`）：

`"exception" | "timeout" | "abort" | "worker-exit" | "invalid-output" | "output-limit" | "protocol" | "sandbox-unavailable"`

**可移植性契约（这条很少被注意到但很实用）**：`binding` 的 global 名与 error-class 名必须是语言可移植标识符，且被 `RESERVED_BINDING_GLOBALS` 与 `PORTABLE_RESERVED_WORDS`（ECMAScript ∪ Python 保留字）挡住。原文：

```text
Names like `tools`、`lambda` 或 `console` 会在运行开始前失败；
`__dsh_main__`/`__builtins__`/`__name__` 由后端拥有；
`__debug__` 被列出的原因不同——CPython 会把裸 __debug__ 编译成常量 True 并在编译期拒绝赋值。
```

### 3.3 工具在程序内怎么被调用：**RPC 过控制通道，不是代码绑定**

这是最容易误解的一点。生成的 SDK 文本里写的是 `declare const tools: {...}`，看起来像代码生成，但**实际执行是 JSON 消息 RPC**。证据在 `dsh-ptc-runtime-node/lib/types/protocol.d.ts`：

```ts
/** Program → host: one bridged binding call. */
interface CallMessage {
    type: "call";
    /** Program-issued correlation id; the host answers each id at most once and ignores duplicates. */
    id: number;
    global: string;   // 命名空间，如 "tools"
    name: string;     // 函数名，即工具名
    args: PtcJsonWire; // 单个参数，扁平无损 JSON wire 值
}

/** Host → program: the answer to one CallMessage. */
export type ReplyMessage =
  | { type: "reply"; id: number; ok: true; value: PtcJsonWire }
  | { type: "reply"; id: number; ok: false; message: string };
```

以及 `ProgramBootData`（宿主 spawn 时交给程序的）：

```ts
export interface ProgramBootData {
    code: string;            // 已剥离类型的纯 JS 程序体
    namespaces: { global: string; names: string[]; errorClass?: {...} }[];  // 只有名字！函数体留在 host
    maxOutputBytes: number;
}
```

注意 `namespaces[].names` 只有字符串名字，**函数本身留在宿主侧**（注释：`Binding namespaces to materialize; functions themselves stay host-side`）。所以完整链路是：

```text
模型写 code
  → run_code 工具（宿主）解析出 bindings（每个可见工具一个 PtcBindingFunction）
  → runtime.resolve() 补 cwd/截止/策略 → runtime.run()
  → 子进程被 spawn，bootdata 只带 names
  → 程序里 tools.read_file({...}) 变成写一条 {type:"call", id, global:"tools", name:"read_file", args}
  → host 收到后走 **注册表自己的 execute()**（同一套 pre-execute/guard/execute/post-execute）
  → host 回 {type:"reply", id, ok, value}
  → 程序里 Promise resolve 成该工具的**规范 JSON 值**
```

`bindings.d.ts` 里两个函数点明了方向：

```ts
/** Reject unusable namespaces before starting a process. */
export declare function validateBindings(request: PtcRunRequest): Map<string, PtcBindingNamespace>;
/** Invoke a host binding and encode its lossless result or bounded-channel rejection. */
export declare function replyToBinding(id: number, binding: PtcBindingFunction | undefined, args: PtcJsonValue): Promise<ReplyMessage>;
```

`dsh-tools` 侧的对应描述（README）：

```text
SDK 绑定捕获冻结的 ToolSchema，经由调度器传入该次执行上下文。
调用通过复用原生并发约定的每次运行独有池调度。
新子调用使用 <parent>:ptc:<n> 标识。
```

**「生成的 SDK」只服务于提示词，不参与执行**：`renderToolsSdk(schemas, programFormat)` 是纯函数（`ts-types.d.ts`：`Deterministic — tools are emitted in lexicographic name order, so an unchanged tool set produces byte-identical text across assemblies`）。输入是 `ToolSdkSchema extends ToolSchema { output: JsonSchemaNode }`，也就是**模型可见 schema + 出参 schema**。

### 3.4 超时与「结果回落」

三层超时，作用域完全不同，**不能互相替代**：

| 层 | 值 / 来源 | 覆盖范围 | 证据 |
|---|---|---|---|
| `run_code` 的 `timeoutMs` 参数 | 只能正数；schema 里报告默认值与上限 | 整次程序执行，**含嵌套工具与审批等待** | `dsh-tools` README |
| 运行时默认/上限 | Node: `defaultMs 120000` / `maxMs 600000`；工作流适配器请求 `null`（不设截止） | 经过时间预算，不是 CPU 计量 | `dsh-ptc-runtime-node` README + `NodePtcRuntime.timeout` |
| 单个工具的 `timeoutMs` | 工具自己在 `ToolDefinition` 上声明 | 只该次工具调用，由 timeout-policy 在 `tools/execute` 上武装 | `dsh-tool-call-timeout-policy` |

「结果回落」有四层，逐层收紧：

1. **程序内子调用失败 → 变成异常，不终止程序**：`A FAILED tool call rejects with ToolCallError, whose toolName identifies the failed tool and whose message is human-readable — try/catch it to handle and continue.`
2. **程序整体失败 → 变成一条 isError 工具结果**：`失败时返回 Error: code run failed (<kind>): <message>`，并附 `Captured output:` 与已捕获的行（`dsh-tools` README「工具调用历史与结果」）。`CodeRunFailedError` 的 code 是 `CODE_RUN_FAILED`（`ptc.d.ts`）。
3. **输出超量 → `output-limit`**：由 `OutputLedger`（`output-ledger.d.ts`）按 `maxOutputBytes` 统一记账（`Admit one exact log entry, or report that the hard cap was crossed`），`failure()` 时 **output-limit 优先于原错误**（`with output-limit taking precedence when combined bytes exceed the cap`）。日志采用**流式上报**（`LogMessage`：`streamed eagerly so output survives a mid-run termination (timeout, abort, OOM)`）。
4. **日志副本可被裁剪，程序与模型都不受影响**：`tools/ptc-dispatch-log`（`index.d.ts:74-84`）原文要点：

```text
Allow a listener to replace content in the DURABLE LOG COPY of one run_code sub-dispatch outcome
before the bridge appends its tool/ptc-dispatch event. ... Only the logged copy is affected —
the program already received the complete value, and the model sees neither.
A throwing listener is contained: the bridge falls back to logging the original settled content.
```

### 3.5 Node 运行时与 host 的边界

| 维度 | host 侧（同一进程） | 子进程侧（沙箱） |
|---|---|---|
| 工具实现 | ✅ 全部在这里（注册表所在） | ❌ 只有名字 |
| 参数与返回值 | ✅ 无损 JSON 校验后传输 | 程序内是普通 JS 值 |
| 沙箱/文件策略 | ✅ 解析后随 `sandboxPolicy` 下发 | 受 OS 沙箱约束 |
| 审批 | ✅ 走 `ctx.userApproval` | 程序只看到「慢」或 reject |
| 输出上限 | ✅ `maxOutputBytes` / `maxMessageBytes` / `maxPendingCalls` | 超限即 `output-limit` |
| 状态保留 | `stateOwner` object 身份 | 每个 owner 一个进程 |

9 个配置项的默认值（`dsh-ptc-runtime-node` README 配置表）：

| 字段 | 默认 | 含义 |
|---|---|---|
| `executionMode` | `per-call` | `per-call` 每次按文件策略起新进程；`persistent-in-memory` 为每个 owner 保留受限 REPL |
| `timeoutMs` | `120,000` | 默认经过时间截止，**包括嵌套工具与审批等待** |
| `maxTimeoutMs` | `600,000` | 解析器施加的上限 |
| `maxOutputBytes` | `67,108,864` | 序列化日志与完成值的合计预算 |
| `maxOldGenerationSizeMb` | `512` | V8 老生代堆上限 |
| `maxMessageBytes` | `134,217,728` | 控制帧、未完成参数、排队控制写入的上限 |
| `maxPendingCalls` | `128` | 同时进行的 Host 绑定调用数上限 |
| `graceMs` | `3,000` | 受管终止与输出排空宽限 |
| `launch` | 本地载体 | `{kind:"node-script", executable, bootstrapPath?}` 或 `{kind:"embedded", executable}` |

两条边界事实值得单独记：

- `**Node 默认执行是一次性的**`：保留状态必须显式 `executionMode: persistent-in-memory`；两种模式都**不提供 yield/wait API**。
- `**堆上限不是进程树内存限制**`：原生分配与后代进程内存不属于 V8 老生代上限；不提供进程树 CPU 计量器。

### 3.6 PTC 模式下的「模型直调禁令」落在哪一行代码语义上

`index.d.ts:228-241` 的 `ToolExecutionInput.parent` 注释是这条禁令的唯一事实源：

```text
PTC mode sets this on SDK sub-dispatches so commit-style observers can wait for the outer run_code outcome
without receiving its live mutable execution. The token also marks the call as a transport sub-dispatch rather
than a model-direct call: under mode: ptc, only calls WITH a parent may execute a native tool name —
a model-direct call (no parent) is denied as UNKNOWN_TOOL **before the policy pipeline**.
```

即：**判据是「有没有 parent token」，判定点在策略之前**。所以「模型直调被拒」这条拒绝**不会**经过 pre-execute（不给策略插件挽救机会），这是安全设计：通告面与可调用面保持一致，不给「偷偷放行」留缝。

### 3.7 `run_code` 是「保留传输」，不属于可过滤层

`index.d.ts:570-600`（`ptcTransport` 字段注释）原文：

```text
It never enters the global layer: per-agent restrictions must not remove it,
and a scoped registration must not shadow it.
The visibility resolver appends it after resolving the filterable global/scoped capability layers,
and only for scopes whose mode actually presents it.
```

配套的三条约束：

- `register({name:"run_code"})` 直接失败（`the reserved run_code name fail`）。
- `restrict({deny:["run_code"]})` 直接失败（`reserved transport names fail`）。
- `toolOrder` 协作者：`Under ptc, native names in toolOrder are invalid`（`Config.mode` 注释）。

### 3.8 呈现模式是「按 agent」而不是「按工具」

`dsh-agent-tool-presentation`（整包只有 49 行 d.ts + 119 行 README）是这个能力的**唯一入口**，它不注册任何工具/提示词，只做一件事：

```yaml
- name: '@deepseek-ai/dsh-agent-tool-presentation'
  config:
    mode: ptc
```

```ts
export declare const name = "tool-presentation";
export declare const inject: string[];   // 刻意不含 ptcRuntime：native 行必须能在无运行时部署里挂载
export interface Config { mode: ToolPresentationMode; }   // 必填，无默认
export declare function apply(ctx: Context, config: Config): void;
```

README 的三条硬规则：

1. `mode` **必填而非有默认**：不带这一行的 preset 会继承部署默认值，所以省略就等于「这行为什么挂」说不通。
2. `一个 agent 只声明一次呈现方式`；同一份组装里的第二次声明**被拒绝而不是合并**（`对「模型看到哪种形态」给出两个答案 = 矛盾，不是覆盖`）。
3. `PTC 模式则等待 ctx.ptcRuntime`；没有运行时的部署选 PTC → 这一行停在 pending → `dsh-agent-preset-registry` **指名此 id 拒绝挂载**，失败落在操作者能行动的地方，而不是会话第一次请求。

`ptc` preset 的实际写法（`dsh-web-app/presets/ptc.patch.yml:123-126`）：

```yaml
          - id: tool-presentation
            name: '@deepseek-ai/dsh-agent-tool-presentation'
            config:
              mode: ptc
```

**注意它没有出现在 `dsh-base/cordis.patch.yml` 里** —— 呈现模式是 preset 级决定，不是部署级（部署级只能用 `dsh-tools` 的 `mode` 字段）。这对 Kotlin 的启示是：**「PTC 与否」应该挂在「会话/预设」这一层，而不是全局单例开关**。mcp 现在正是按会话分桶（`SessionToolboxes`，`preset?.ptc == true` 才塞 `run_code`），方向是对的，缺的是「声明一次的接口」而非散落的 if。
