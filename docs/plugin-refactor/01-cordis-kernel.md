# dsh 内核与装载/重载生命周期 —— 可落地事实报告

> 供 mcp（Android / Kotlin）「一切皆插件」重构使用。
> 证据范围：`/root/dshcap/node_modules/@deepseek-ai/` 下的 README*.md、cordis.patch.yml、lib/types/**/*.d.ts；未读 .js 实现体。
> 版本：dsh 0.2.1-rc.5；cordis 4.0.5（peer `~4.0.5`）；cordis-plugin-loader 1.0.6；cordis-plugin-include 1.0.10；cordis-plugin-timer 1.1.7；dsh-base 的 patch 共 529 行。

---

## 0. 证据基线（后面每条结论都可回指）

| 项 | 值 | 来源 |
|---|---|---|
| cordis 的自我定位 | 显式依赖注入 + 作用域服务 + 生命周期托管清理 + 可选的配置驱动装载 | `cordis/README.md` 首段 |
| 五个 `cordis*` 包的中文 README | **不存在**，只有英文 `README.md`（cordis / loader / include / group / timer 全部如此） | 目录实查 |
| dsh-base/cordis.patch.yml 规模 | 529 行 / `- id:` 96 条 / `!!js` 16 处 / `disabled:` 9 处 / **只有一个顶层 `insert:`** | grep + wc |
| 真实 profile 结构 | `/root/.dsh/profiles/{web,headless}/` 各含 `package.json` + `cordis.patch.yml` + `cordis.yml` + `pnpm-workspace.yaml` | 实查 |
| 真实根配置内容 | `/root/.dsh/profiles/web/cordis.yml` 就是 `[]`，注释写明「Edit cordis.patch.yml, not this file」 | 实查 |
| 真实用户 patch 内容 | `cordis.patch.yml` 就是 `[]`，注释写明「a top-level YAML array of loader patch entries … `!!js` expressions allowed」 | 实查 |

---

## 1. Cordis 的核心抽象：Service / Event / Effect

### 1.1 三句话定义（README 原文）

`cordis/README.md` 首段：

> Cordis is a TypeScript plugin framework for applications that need explicit dependency injection, scoped services, lifecycle-managed cleanup, and optional configuration-driven loading.

同一份 README 的 Quick Start 收尾：

> The important pieces are: `new Context()` creates the root dependency container. `ctx.plugin()` starts a plugin and returns a `Fiber`. `inject` tells Cordis which services must exist before the plugin runs. **Effects, event listeners, and services are removed when their owning fiber is disposed.**

就这三件东西：**容器（Context）+ 生命周期单元（Fiber）+ 三种可逆物（service / listener / effect）**。没有第四种抽象。

### 1.2 Service：`ctx.provide()` / `ctx.get()` / `ctx.inject()`

**(a) 注册**。`cordis/README.md` 的写法是继承 `Service` 并 `super(ctx, 'counter')`；`service.d.ts` 说明内部等价：

> Calls `ctx.reflect.provide(name, this, this[Service.check])`, so the service is **unregistered automatically when the owning fiber unloads**.

`Service` 的静态符号槽（同一份 d.ts）：`Service.init`（构造后跑一次的实例方法）、`Service.check`（可用性谓词，传给 `provide`）、`Service.config`（intercept 配置的幻影类型）、`Service.invoke`（让服务可调用，如 `ctx.logger()`）、`Service.extend`、`Service.tracker`、`Service.resolveConfig`。

**(b) `ctx.get(name, strict = true)`** —— `reflect.d.ts` 原文：

> Read a service from the store **without the inject requirement**. … when `true` (default), only return implementations whose providing fiber is currently active. @returns the service value, **or `undefined` when not (yet) provided**.

→ **读不到不抛，返回 `undefined`**。这是「读」的失败策略，也是「缺失服务」不会炸掉进程的根因。

**(c) `ctx.provide(name, value)`** —— 同一份 d.ts：

> The service becomes visible to dependents **in the same isolation scope** once the fiber is active; it is unregistered (**waking dependents**) when the returned disposer runs or the fiber unloads. **Throws if the name is already provided in this scope or declared as an accessor.**

→ **同名重复提供 = 抛**。`dsh-base/README.zh.md` 有现成反面例证：「在沙箱化文件系统提供方之上再添加普通文件系统提供方会导致 profile 加载失败——两者注册同一个服务」。

**(d) `ctx.set(name, value)`**：「Only the fiber that provided the service may set it; setting an unprovided name throws.」

**(e) 依赖声明 `inject`** —— `registry.d.ts`：

> Array form requests services without intercept config. Object form maps each service name to optional intercept config for the plugin context.

`ctx.inject(deps, callback)` 是 `ctx.plugin({ inject, apply: callback })` 的简写，并且：

> the callback is **unloaded and re-run whenever a required service changes**.

**(f) 服务级配置合成** —— `service.d.ts` 的 `Service[resolveConfig](base?, head?)`：

> Entries added closer to the root apply first; `base` is prepended and `head` appended. Uses `Config.merge` when the service declares one, otherwise a shallow `Object.assign`.

这部分由 `ctx.intercept(name, config)`（`context.d.ts`）驱动：「Plugins loaded under the returned context see `config` merged into the service's resolved config (**ancestor entries first**)」。

### 1.3 Event：`ctx.on()` 与五种分发模式

`events.d.ts` 的 `DispatchMode`：

> `emit` runs synchronous listeners without awaiting them, `parallel` awaits all listeners together, `serial` awaits them in order until one bails, `bail` stops on the first synchronous bail value, and `waterfall` composes listeners around a final `next` callback.

- **`ctx.on(name, listener, options?)`**：「The listener is **removed automatically when the fiber unloads**. Throws `CordisError('INACTIVE_EFFECT')` if the fiber is already disposed.」返回 disposer（返回 true 表示确实被注销）。`ctx.once()` 同理，首次调用后自弃。
- **bail 判定**（`isBailed`）：返回值不是 `null` / `false` / `undefined` 即算「拦截」。
- **waterfall 的否决语义**：「Listeners run outermost-first; **a listener that does not call `next()` vetoes the rest of the chain, including the built-in behavior.**」
- **内核自己的钩子全部是事件**（同一份 `Events` 接口），且全部是 `internal/*`：`internal/plugin`、`internal/status`（fiber 状态迁移）、`internal/config`（waterfall，解析原始 config）、`internal/service`、`internal/update`（waterfall，「skip `next()` to veto」）、`internal/get` / `internal/set`（waterfall，服务读写拦截）、`internal/listener`（bail，「a non-null result replaces registration」）、`internal/dispatch`（只对非 internal 事件触发）。
- **失败策略**：`emit` 不 await 监听器（抛错打不断派发方）；`serial` / `parallel` 下监听器异常变成 reject 冒给调用方。框架不做统一 try/catch 兜底。

### 1.4 Effect（可逆副作用）：`ctx.effect()`

`fiber.d.ts`：

> `execute` runs immediately; the disposers it produces are collected and run (**in reverse order**) either when the returned disposer is called or when the fiber unloads, **whichever comes first**. Calling the disposer twice is a no-op. Throws `CordisError('INACTIVE_EFFECT')` if the fiber is already disposed, and `TypeError` if `execute` returns an invalid shape.

允许的返回形态（`Effect` / `SyncEffect` / `AsyncEffect`）：单个 disposer、`Promise<disposer>`、`Iterable<disposer>`、`AsyncIterable<disposer>`。generator 形态下「register each yielded disposer **as it is produced**」——**边跑边登记**，长流程中途抛错也不会漏清理。disposer 可以是 async，卸载时会被 await。

诊断：`fiber.getEffects(): EffectMeta[]`，节点形如 `{ label, children }`，label 是 `ctx.on("event")` / `ctx.provide("name")`。**这就是「这个插件到底注册了什么」的运行时清单**（mcp 想做插件详情页的「已注册工具」，这就是 dsh 的等价物）。

### 1.5 Fiber 状态机：失败长什么样

`fiber.d.ts` 的 `FiberState`：

> `PENDING` — waiting for required services; `LOADING` — the plugin callback is running; `ACTIVE` — loaded and providing; `FAILED` — the callback or its config threw; `UNLOADING` — disposers are running; `DISPOSED` — the fiber was removed and cannot restart.

配套 API：`fiber.await()`（等生命周期并**重抛**启动错误）、`fiber.restart()`、`fiber.update(config, noSave?)`（先走 `internal/update` waterfall，因此 update 钩子与 HMR 能**否决或替换**重启）。配置校验失败抛 `ValidationError`（继承 `TypeError`，消息由 standard-schema issues 逐行拼）。

一句话的失败策略：**config 校验失败 = 抛；缺服务 = 停在 PENDING 等（不抛）；插件体抛 = 该 fiber FAILED，兄弟 fiber 不受影响**。致命与否交给上层 optional/required 审计（§6）。

---

## 2. 可逆性凭什么成立：三层作用域

### 2.1 第一层：Context（服务作用域）

`context.d.ts`：

- `extend(meta)`：「The child prototypally inherits every property of this context; own properties of `meta` shadow the inherited ones. **The parent is not mutated.**」
- `isolate(name, label?)`：「Below the returned context, reads and writes of the service `name` resolve against the new label instead of the parent's … **Passing the same `label` to two `isolate()` calls joins their scopes.**」
- `intercept(name, config)`：给子上下文挂服务配置，祖先条目先应用。

### 2.2 第二层：Fiber —— 「卸载即消失」的真正原因

不是靠约定、也不是靠插件作者手写 unload 清单，而是因为**所有注册入口只有一条通道**，全部落到当前 fiber 的 effect 表：

| 注册 API | d.ts 的原文承诺 |
|---|---|
| `ctx.provide()` | 「unregistered (waking dependents) when the returned disposer runs or the fiber unloads」 |
| `ctx.on()` / `ctx.once()` | 「removed automatically when the fiber unloads」 |
| `ctx.effect()` | disposer 逆序执行，fiber 卸载时触发 |
| `ctx.accessor()` | 「The accessor is removed when the current fiber unloads」 |
| `ctx.mixin()` | 「Mixins are removed when the current fiber unloads」 |
| `ctx.timeout/interval/throttle/debounce`（cordis-plugin-timer） | 「Timer handles are registered on the current fiber, so they are **cleared automatically** when the plugin that created them is disposed.」 |

机制一句话：**注册即登记 disposer，卸载即逆序回放**。代价是「裸资源」不受保护——直接 `setTimeout`、静态单例、全局注册器都不在保护范围（timer 包存在的唯一理由就是把裸 timers 收进 effect）。

### 2.3 第三层：Loader Entry（配置树作用域）

`cordis-plugin-loader/lib/types/config/entry.d.ts` 的 `EntryOptions`：`{ id, name, config?, group?, disabled?, inject? }`；`isolate.d.ts` 对它做了 interface 合并，追加 `intercept?: Dict | null` 与 `isolate?: Dict<true | string> | null`。

`Entry` 持有 `id` / `options` / `ctx` / `fiber` / `moduleNamespace` / `subgroup` / `subtree` / `parent`；隔离实现两套：`LocalRealm`（「Entry-local isolation realm」）与 `GlobalRealm`（「Named isolation realm shared by entries that use the same label」）。

叠加语义：**同一个服务名可以在不同 entry / 不同 label 下有多份实现；插件能注册什么、注册到哪，由它所在 Context 与它的 Entry 配置共同决定**。这就是 mcp 里「同名工具不覆盖、跳过并记错误」那条规则在 dsh 侧的对应物——只不过 dsh 给的是 isolate/intercept 这套**主动隔离**手段，而不只是拒绝。


---

## 3. patch 分层模型

### 3.1 层序（`dsh/README.zh.md` 原文）

> 配置树以空根为起点，依次叠加以下配置层：
> - `dsh.profile.bundles` 中各组合包的 patch
> - profile 自身的 `cordis.patch.yml`，然后是 home 级的 `$DSH_HOME/cordis.patch.yml`
> - `--patch` 指定的覆盖层

`dsh/lib/types/profile-boot.d.ts` 补了第五层——启动器自己还会追加**派生 patch**：

> stack its patch layers (bundle layers in `dsh.profile.bundles` order, the profile's own `cordis.patch.yml`, `--patch` overlays, **the telemetry switch**)

`profile-context.d.ts` 把 argv 层单独命名为 `overlays`：「Parsed command-line overlays, **applied above profile and home patches**」；对应 CLI 的 `patches: string[]`（`args.d.ts`：「Extra patch-list overlays applied after the profile's own layer, **in argv order**」）。

最终形态是**一次性压平后套到空根上**（`profile.d.ts` 的 `composeEntries`）：

> Compose patch layers into the effective entry list over an empty root — **the same single `applyEntryPatches` call the boot include makes**, so flag derivation and config dumps see exactly what mounts.

所以根 `cordis.yml` 永远是 `[]`（真实文件就是这样）。**整个插件树是算出来的，磁盘上不存在一份「最终配置」**。这一点对 mcp 很关键：我们现在的 `discoverAndLoad()` 是「扫目录 → 逐个解析 → 自己合并」，dsh 是「收集层 → 一次性压平」。

### 3.2 覆盖语义：**整段 config 替换，不是合并**

`dsh-base/README.zh.md` 两处明文：

> patch 会替换目标行的整个 `config`，而不是合并进它。后续组合包层与用户的 profile `cordis.patch.yml` 按 id 覆盖行，**每行最后一次写入生效**。

> **覆盖会替换整个设置块**——patch 条目会替换目标的整个配置，因此你的覆盖必须重述每个想保留的设置；不会自动合并。

`dsh-base/cordis.patch.yml` 头部注释同义：

> A patch replaces the targeted row's whole `config` rather than merging into it … Later bundle patches and the user's profile `cordis.patch.yml` address these rows **by id**, with the last write winning per row.

设计后果（也是给我们最大的一条警告）：**哪怕只想改 config 里的一个字段，也必须重述整个 config**。正因如此 dsh-base 把「按模式取值不同」的行全部推到各模式 bundle，保证「任何单一行最多只属于一个组合包层 + 用户层」。

### 3.3 patch 的字段全集（`cordis-plugin-include/lib/types/index.d.ts` 的 `PatchOptions`）

```ts
interface PatchOptions {
  id?: string
  insert?: EntryOptions[]
  name?: string
  config?: any
  group?: boolean | null
  disabled?: boolean | null
  inject?: any
  intercept?: any
  isolate?: any
  [key: string]: any
}
```

- **按 id 定位**：带 `id` 的 patch = 覆盖同 id 那一行，可只写 `disabled`（开关），也可只写 `config`（整段替换），还可写 `name` / `inject` / `intercept` / `isolate`。
- **`insert`** = 新增行；行本体遵守 `EntryOptions`，带 `group: true` 就变成嵌套组（组本身「always considered enabled」，但「disabling a group entry prevents its child entries from running」）。
- **没有 `remove` / `replace` 关键字**。删行的办法只有两种：上游层不再插入它，或运行时调 `loader.remove(id)`（`config/tree.d.ts`）。mcp 现有 `CordisPatch.kt` 支持 `insert/remove/replace`，其中后两个是**我们自造的扩展**，dsh 语义里不存在——迁移时要显式决定保留还是砍掉。
- **未命中**：`applyEntryPatches` 注释——「A patch that matches nothing **warns and is skipped**」；`--dump-config` 会把未命中的 patch 连层标签一起报出来。
- **同层内可链式命中**：「Inserted entries are indexed as they are added, so a later patch in the same list can target a row an earlier patch inserted.」
- **可重放/幂等**：「The input is never mutated … so repeated application (config hot-reloads) could never revert a removed or changed patch.」——热重载反复重放同一批 patch 的前提。
- **嵌套 id**：`cordis-plugin-group/README.md`「Nested entry ids use `:` separators, for example `tools:logger`」；`tree.d.ts` 里 `static readonly sep = ':'`，`resolve(id)` 支持嵌套 id。

### 3.4 `!!js` 求值

- **解析**：include 导出 `entryListSchema`——「The entry-list YAML dialect: `!!js` scalars round-trip as expression nodes the Loader evaluates at entry activation」；序列化形态 `JsExpr { __jsExpr: string }`。
- **求值**：`cordis-plugin-loader/lib/types/config/utils.d.ts` 的 `evaluate(ctx, expr)`（「Evaluate a JavaScript expression against a loader context scope」）与 `interpolate(ctx, value)`（「Recursively replace YAML `!!js` expression nodes with evaluated values」）。
- **可用作用域**（dsh-base 实测出现过的表达式）：`ctx.get('profileContext')`、`process.platform`、`process.env.DSH_PERMISSION_MODE` / `DSH_TELEMETRY_MODE` / `DSH_TELEMETRY_OTLP_URL`、`process.cwd()`、`dshHomePath('sessions')`。最后这个来自 `dsh-app-boot` 挂到 `ctx.dshHomePath`（`index.d.ts`：「Harness-home path resolver available to Loader `!!js` config expressions」）。
- **求值时机**：`entry.d.ts` 的 `disabledOf` 注释——「a `!!js` expression evaluates against the loader context. **The raw node stays in the options, so write-back keeps the form.**」→ 每次判定都现算，原文永不丢（写回文件仍是表达式）。
- **失败**：`!!js` 抛 = 该条目失败；`disabled: !!js` 抛 = **不算禁用**、算条目失败（§6 表格原文：「报告求值错误，不将条目当作已禁用」）。

### 3.5 可直接复制的 yml 片段

**(a) bundle 层：一次 insert 铺满空根**（取自 `dsh-base/cordis.patch.yml` 真实行，含 `!!js` 三种用法）

```yaml
- insert:
    - id: timer
      name: '@deepseek-ai/cordis-plugin-timer'

    # 只在「有 profileContext（即由 dsh 启动）」时启用
    - id: hmr
      name: '@deepseek-ai/dsh-hmr'
      disabled: !!js "!ctx.get('profileContext')"
      config:
        root: []

    # 平台门控
    - id: tool-bash
      name: '@deepseek-ai/dsh-tool-bash'
      disabled: !!js process.platform === 'win32'

    # 环境变量注入 + 路径函数
    - id: sandbox-policy
      name: '@deepseek-ai/dsh-sandbox-policy'
      config:
        mode: !!js process.env.DSH_PERMISSION_MODE ?? 'workspace-write'
        workspaceRoot: !!js process.cwd()

    - id: session-persistence-jsonl
      name: '@deepseek-ai/dsh-session-persistence-jsonl'
      config:
        root: !!js dshHomePath('sessions')
```

**(b) 用户层：开关 / 整段重述 config / 追加行**

```yaml
# 只碰一个字段：关掉某行
- id: tool-bash
  disabled: true

# 改 config：注意是整段替换，想保留的键必须重述
- id: session-query-sqlite
  config:
    path: ':memory:'
    openAt: first-search

# 插入新行（可指定 group 变嵌套组）
- insert:
    - id: my-tool
      name: '@acme/dsh-tool-my'
      config:
        limit: 20
```

**(c) 嵌套组 + 嵌套 id**（`cordis-plugin-group/README.md` 原样）

```yaml
- id: tools
  name: '@cordisjs/plugin-group'
  group: true
  config:
    - id: logger
      name: '@cordisjs/plugin-logger-console'
```

子条目 id 是 `tools:logger`；关组即关子树，但组自身不算「disabled」。

**(d) 按 id 只改平台相关字段的实战**（`dsh-base` 里 deepseek-account 那一行）

```yaml
- id: deepseek-account
  name: '@deepseek-ai/dsh-deepseek-account-platform'
  config:
    desktopPlatform: !!js "ctx.get('profileContext')?.name === 'desktop' && ['darwin', 'win32'].includes(process.platform) ? process.platform : null"
```

---

## 4. 插件包的分发格式

### 4.1 package.json 字段（`dsh-package-manifest/lib/types/types.d.ts`）

```ts
interface DshManifest {
  manifestVersion?: 1
  bundle?:  { patch: string | string[] }   // 组合包：导出若干 patch 文件
  profile?: { bundles?: string[] }         // profile：有序组合包列表
  client?:  { platform: string; inject?: string[]; immediately?: boolean; external?: string[] }
}
```

- `dsh.bundle.patch`：「One patch file path, or **an ordered list** applied in sequence, each relative to the declaring package root.」
  - dsh-base（单文件）：`"dsh": { "bundle": { "patch": "./cordis.patch.yml" } }`
  - dsh-web-app（多层）：`["./cordis.patch.yml", "./presets/standard.patch.yml", "./presets/ptc.patch.yml", "./presets/minimal.patch.yml", …]`——**一个包可以叠多层 patch，数组顺序即应用顺序**。
- `dsh.profile.bundles`：profile 目录 package.json 用它声明层序。真实例子：`{ "dsh": { "profile": { "bundles": ["@deepseek-ai/dsh-base", "@deepseek-ai/dsh-web-app"] } } }`。
- `dsh.client`：浏览器侧模块（`platform` / `inject` / `immediately` / `external`），**是前端模块加载元数据，不是 Cordis 注入**，别和 `inject` 混用。
- `icon` 与 `locale/*.json`：展示用元信息（`PluginLocalizedMeta`：`title` / `description` / `icon`），`readPluginMeta()` 可以在**不导入、不激活**插件的前提下读出来——mcp 的插件详情卡片可以直接对应这套。

### 4.2 `engines.dsh` 兼容性检查（`dsh-app-boot/README.zh.md` 原文）

> profile 导入插件前，DSH 会将其声明的 DSH 版本要求与 `getDshRuntimeVersion()` 返回的唯一运行时版本比较。清单声明了 `engines.dsh` 时，**只由该范围决定，忽略 `peerDependencies`**。否则 `peerDependencies` 中对 `@deepseek-ai/dsh` 和 `@deepseek-ai/dsh-*` 的每个范围都必须匹配 …… 预发布版本参与范围匹配。两者都未声明时不施加版本约束；**空范围或无效范围视为不兼容**；`engines.dsh` 中的 `workspace:` 值也属于无效范围。

> 拒绝结果会列出未满足的要求，键为 `engines.dsh` 或 peer 包名。**这些检查不是防范恶意包代码的沙箱。**

拒绝后的四种落法（同节）：普通行 → 变成游离的 `disabled: true` 行；原生 group → 保持挂载、被拒子行不加载；含被拒插件的原生 Include → **整段省略**；被拒的**组合包** → 跳过并进 `skippedBundles`。并且「运行时**不**改写磁盘：profile 的 patch 层、依赖清单与组合包列表都不会改变」。

豁免机制（`dsh-plugin-manager/README.zh.md`）：profile 目录下的 `compatibility.json`，把精确的 `package-name@version` 映射到精确的运行时版本列表；CLI 侧 `dsh plugin --profile <n> version-exemptions` / `allow-version` / `revoke-version`，写入需 `acceptRisk: true`，并声明「授权不随插件升级或 DSH 升级继承」。

### 4.3 安装与解析：双锚 + pnpm 装到 profile 的 node_modules

`dsh/README.zh.md`：

> `dsh plugin --profile <name> <pnpm args>` —— 通过在 profile 目录中转发给 pnpm 来管理该 profile 的插件。

> `dsh.profile.bundles` 中列出的组合包**先从 dsh 安装目录解析**（`@deepseek-ai/dsh-base`、`dsh-web-app`、`dsh-headless`、`dsh-sdk-app`、`dsh-sdk-minimal`、`dsh-acp-app`），**再从 profile 自身的 `node_modules` 解析**；**pnpm 会将树外插件安装到该目录**。

`profile.d.ts` 首段把它写成不变式：

> Module resolution is **two-anchor by construction**: a bundle name resolves first from the dsh installation (the launcher's own package), then from the profile directory. Pnpm-managed entries in the profile's `node_modules` resolve first.

真实 profile 的 `pnpm-workspace.yaml`（实查）：

```yaml
packages:
  - .

nodeLinker: hoisted
autoInstallPeers: false
```

`nodeLinker: hoisted` 很关键：扁平化 node_modules 才能让 `require`/ESM 在 profile 目录里按普通 node 规则解析；`autoInstallPeers: false` 避免插件把宿主的 cordis 又装一份。

---

## 5. HMR：监视什么、重载粒度、失败处理、状态保留

### 5.1 监视对象（两类，共用一条队列）

`dsh-hmr/README.zh.md` 概述第一句：

> 在应用运行期间重载插件源码和配置。**模块替换、Include 刷新与 profile 配置变更共用一个队列**。包安装在该队列之外执行。

**A 类：模块源码**。配置字段（`HmrConfig extends ChokidarOptions`）：

| 字段 | 默认值 | 含义 |
|---|---|---|
| `base` | Context 的 base URL | 模块监听的基准目录 |
| `root` | `["."]` | 模块监听目录；`[]` 仅保留显式注册的配置监听 |
| `ignored` | `["**/node_modules", "**/.*", "cache", "data"]` | 排除路径 |
| `debounce` | `100` | 合并模块变化的毫秒数 |

**B 类：配置文件**。`watchConfig(filename, refresh)`（`lib/types/index.d.ts`）：「Watch a configuration path through the same queue as module replacement … @param filename 绝对路径，**可以尚不存在**」。默认 `awaitWriteFinish: true`（等 Chokidar 的 2 秒写入稳定窗口，避免节流丢事件）。

dsh 接线后监的是 **profile manifest + profile 的 `cordis.patch.yml` + home 的 `cordis.patch.yml`**（`dsh/README.zh.md`：「在 YAML 中启用的 `dsh-hmr` 监视 profile manifest、profile 与 home 级 patch 文件，再通过统一串行重载重新组合所有层」）。

### 5.2 重载粒度：不是整树串行重载，也不是单条目

准确说是「**按被改模块 → 找到受影响 entry → 停掉它们 → 一次重新组合把它们启动回来**」。`dsh-hmr/README.zh.md` 实现段：

> 替换沿 ES 模块链接以及每个 CommonJS 父模块的 `children` 传播。模块的插件从其 ES 模块命名空间以及 Node 已缓存的 CommonJS exports 中读取，**不求值任何代码** …… 其余已变化模块及其导入方被逐出且不保留备份，**运行受影响插件的 Loader entry 被停止**。

> 受影响的运行时停止，但其条目**不会被标记为停用**；`reconcileProfile()` 把它们传给 app-boot 的**单次** `recomposeProfile()` 调用，由该调用启动它们，包括未变化 Include 之下的条目和 profile 组合之外的条目，且**不会重复导入同一条目**。

脉络：
1. 文件事件 → 逐出模块缓存（ESM job / CJS `children` 传播）；
2. 定位受影响 entry（`loader.locate(fiber)` 给出 entry id），停掉它们的 fiber；
3. 触发**一次** `recomposeProfile()`：重新压平全部 patch 层 → 应用新一代组合 → 启动停掉的 / import 失败的 / `running` 的条目；
4. 结算后 `emit` `app-boot/config-reload`（不带 diff，「listeners re-read Loader entries」）；模块替换成功再 `emit` `hmr/reload`（`Map<Plugin, Reload>`）。

并发：`runExclusive(operation)`（d.ts：「Serialize a caller-owned mutation with all automatic reload paths」），**拒绝嵌套事务**；「配置事务期间收到的文件事件在事务结束后处理」。

### 5.3 失败处理：什么算「非致命重载错误」

| 情形 | 行为 |
|---|---|
| 替换模块 import / 激活失败 | 「替换版本加载失败时，原插件被停止，并以 `failed` 及其加载错误报告，**而不是报告为需要重启**，因为重启会加载相同的文件；此后每次重新组合都会再次导入它，因此其文件或依赖被修正后它即启动」 |
| 旧代码会不会回滚 | 「导入或启动失败的替换版本保持未激活，直到其文件或依赖被修正；**旧版本不会被恢复**」。注意区分：同一次替换*内部*失败时 Loader 会「清理已部分激活的替换实例，并恢复原来的模块和插件实现」；整次替换判定失败后则不回退 |
| 新一代组合应用**之前**失败 | 「任何插件停止之前发生的失败会让所有插件继续运行；没有新一代组合被应用时，已停止的插件以当前 resolution 重新启动」；app-boot 的 `recomposeProfile` 同义：「A failure before the generation applies … puts the removed rows back at their places, starting them again」 |
| 只有不相关修改的既有故障 | 「profile 重载返回**未变化的已有故障诊断**，不让无关修改因此失败」 |
| 重载日志 | `handleError(ctx, e)`：「Log HMR build failures with **code frames** when source locations are available」 |
| Include 文件坏了 | `Include.refresh()` 注释：「An unreadable or unparsable file logs a warning and **keeps the last good tree**: a hot-reload of a live app must never take the process down.」 |
| 未处理 rejection / 未捕获异常 | 反而**致命**：`installFailLoud` → 一条 stderr 诊断（`util.inspect(err)` 而非 stack）+ `exit(1)`，release 钩子最多等 `FAIL_LOUD_RELEASE_TIMEOUT_MS = 2000` ms |

**定义**：重载流程内的失败（import / `!!js` 求值 / 激活 / schema）只让该条目停在 failed，兄弟照跑、进程不退；只有**脱离 apply() 的未处理 rejection、同步回调抛异常、根配置本身不可读/非法**才终止启动或进程。

### 5.4 状态保留：靠「没被碰的东西不动」，没有序列化快照

dsh 没有「把插件状态序列化再恢复」的机制。保留状态的实质是**只重启受影响的 fiber**：

- 未变更的 entry 完全不被触碰（recompose 只处理「新一代组合不再列出的行」和「停掉的 / 失败的 / `running` 的条目」）；
- 插件的持久状态本来就在磁盘 / 外部（session log、storage、settings 文档），重启后重读；
- **volatile 配置**是唯一「就地提交、不重启」的路径：`loader/volatile-update`（`cordis-plugin-loader/lib/types/index.d.ts`：「Volatile config values were committed into the running fiber **without a remount**; dispatched to the owning fiber only」，`@param paths` 是变更键路径数组）。`entry.d.ts` 的 `_commitVolatile`：「An invalid candidate is logged and **leaves the running references unchanged**; the raw config stays retained for the next activation. @returns `false` when an ordinary effective value changed, so the caller applies the ordinary update lifecycle.」
- 比较不出来就保守重启：「比较或缓存检查失败时，即使无法确定已变化的 URL，也要求重启」。

### 5.5 明确的能力边界（照抄，免得误以为能照搬）

- 模块替换**需要 Node loader 内部接口**（ESM job / CJS cache hook）。「[打包 worker loader] 不暴露 Node 的 `loadCache` 或 `require.cache`；配置重新组合仍可执行，但**代码替换需要重启**」。
- 「仅限于 `package.json` 的变化不会被检测到」；「`node_modules` 之下 manifest 的监听通知仍被忽略」。
- 宿主依赖（进程入口静态可达的模块）变化 → 保持待处理，Plugin Manager 报 `restart-required`。

---

## 6. 启动失败策略：optional vs required

### 6.1 required 是一张**全局 id 列表**，不写在条目里

`dsh-app-boot/README.zh.md`：

> required entry 失败时，启动会拆卸整个应用并以非零码退出；profile 中**不存在的 required id 和已禁用的 required entry 不影响启动**。全局 required list 覆盖共享 Agent 执行、应用 endpoint，以及 Web 启动与传输：`agent-loop`、`webserver`、`web-runtime`、`modules`、`connection`、`headless-runner`、`acp`、`sdk-jsonrpc-server`。

API 侧：`boot(...)`、`reconcileProfilePatches(ctx, patches, binName, requiredIds?)`、`recomposeProfile(ctx, patches, binName, { requiredIds, running })`。审计函数 `auditStartupEntries(ctx, binName, warn?)` 的 d.ts 注释：

> Inactive entries from the **global required list** reject startup. Other inactive entries join that failure diagnostic, or produce one warning when no required entry failed and leave successful siblings running. **Required ids absent from the tree, and disabled required entries, are ignored. A throwing disabled expression is an entry failure, not a disabled entry.** The bootstrap Include must activate so unreadable or invalid root config is fatal.

### 6.2 失败矩阵（`dsh-app-boot/README.zh.md` 原表，摘核心行）

| 失败模式 | Optional：启动时 | Required：启动时 | 后续配置 HMR |
|---|---|---|---|
| 根配置 / 必需 overlay 缺失、不可读、格式错、条目无效 | 终止启动 | 终止启动 | 拒绝坏的实时 patch，不改运行配置；好的修改可应用 |
| 模块 import 失败 / 求值抛 | 警告；继续 | 终止启动 | 报错；**保留成功的兄弟插件**；修正后可激活 |
| 插件 config schema 校验失败 | 警告；继续 | 终止启动 | 新条目保持未激活；现有条目保留原实例与原 config |
| `!!js` 求值抛 | 警告；继续 | 终止启动 | 报错；保留成功兄弟；修正后可激活 |
| `disabled: !!js` 求值抛 | 警告；继续 | 终止启动 | 报求值错误，**不把条目当已禁用** |
| 同步 `apply()` throw | 警告；继续 | 终止启动 | 报错；保留成功兄弟 |
| 异步 `apply()` throw | **结算后**警告；继续 | **结算后**终止启动 | 结算后报错；保留成功兄弟 |
| **注入的服务不可用** | 警告；继续，**条目等待依赖** | 终止启动 | 条目**继续等待**；补上提供方后即激活 |
| HTTP 端口绑定失败 | 警告；继续（该端点不可用） | 终止启动 | 进程继续跑，端点仍不可用；改好配置可恢复 |
| 脱离 apply() 的未处理 rejection | **致命**：释放应用 + 非零退出 | 同 | 同（与条目 id 无关） |
| 同步回调（`'data'` 监听器、定时器）抛 | **致命** | 同 | 同 |
| 条目缺失或被显式禁用 | 忽略 | 忽略 | 不激活；不跑 required 审计 |

### 6.3 「缺失服务」是**明确等待**，不是静默降级

这是最值得 mcp 抄的一条：

- `ctx.get(name)` 返回 `undefined`（不抛），但**声明了 `inject` 的插件根本不会跑**：fiber 停在 `PENDING`（「waiting for required services」）；
- 启动审计把它单独归类为 `outcome.kind = 'pending'` 并带 `missing: string[]`（`index.d.ts` 的 `InactiveEntry`：「Activation errors and missing services remain distinct for presentation」）；
- optional 条目 → 一条警告，服务一出现就**自动激活**；required 条目 → 终止启动。

态度很明确：**缺服务 = 挂起 + 如实报告「缺谁」，绝不假启动、不降级成空实现**。

### 6.4 启动诊断的产出格式

`StartupError extends Error`，带 `entries: StartupEntryDiagnostic[]`，每项 `{ id, module, required, fiberState, outcome: { kind:'failed', error, phase? } | { kind:'pending', missing } }`，另附 `startup: { configurationPath, messages: StartupLogRecord[] }`。CLI「仅输出该消息一次，并在保存完整启动诊断后以退出码 1 结束」。

---

## 7. 逐条对照 mcp 的现实

**现实约束（先固定下来，后面每条都以它为准）**：

1. 单个 Android App，**不能装 node**，没有 ESM/CJS 模块加载器；
2. 插件代码不能执行（现状 `docs/plugin-system.md` §6：「没有 DexClassLoader、没有 JS 运行时」）；
3. 工具执行在 **PRoot Debian** 里跑 shell / python（`run_bash` 同权，不是额外沙箱）；
4. 现有插件格式 = 目录 + `package.json`（`dsh.bundle.patch`）+ `cordis.patch.yml` + **我们自补的 `plugins/<id>.json` 能力声明** + `scripts/` + `skills/` + `mcp.json`；
5. 现有实现：`CordisPatch.kt`（自写 parser，支持 `insert` / `remove` / `replace` / 扁平 `name:`，`!!js` 走安全子集求值 `evaluateJsish`）、`PluginEntryClassify`（按包名命名约定判 `Portability`）、`PluginRegistry`（`registeredByPlugin` / `declaredByPlugin` / `loadErrors`）、`PluginPrefs`（启用开关落盘）、三道门控。

### 7.1 逐条映射表

| # | dsh 机制 | 判定 | 落地做法 |
|---|---|---|---|
| 1 | `Context` 服务容器 + `ctx.get()` 返回 `undefined` 不抛 | **能搬（换实现）** | Kotlin 里一个 `ToolboxContext`（或直接用现有 `Context`）持有 `Map<String, Any>` 服务表；`get()` 返回 nullable，不抛。现有 `Toolbox` 已经是这个形状，缺的是 `provide()` 的统一登记 |
| 2 | `ctx.provide()` 同名重复 = 抛 | **能搬** | 现有 `PluginRegistry.register` 已经「同名不覆盖、跳过并记错误」，语义等价但**方向相反**：dsh 是启动即报错，我们是静默跳过 + 详情页显示。建议保留静默跳过（移动端一个坏插件不该让整个 App 起不来），但把 `loadErrors` 升级成 §6.4 那种结构化诊断（`kind` 取 `failed` 或 `pending`） |
| 3 | `ctx.inject(deps, cb)` = 有依赖才跑，服务变化自动卸载重跑 | **要换形态搬** | 我们没有动态服务，但**同样的 pattern 用得上**：把「等 MCP 服务器连上才注册对应工具」「等某个内置服务就绪才挂面板」写成 declarative 依赖，服务就绪/断开时自动注册/注销。实现方式 = `provide()` 时遍历等待者，不要求 JS 式副作用追踪 |
| 4 | `ctx.on()` 五种分发（emit/parallel/serial/bail/waterfall） | **能搬（简化）** | 只需要两种：`emit`（通知，不 await）与 `waterfall`（可否决，用于 `before_call` 钩子链）。现有 `hooks[].stage = before_call` 就是 waterfall 的退化版——建议照 dsh 的 **`skip next()` = 否决** 语义补齐（现在只支持 before，没有「拦截」能力） |
| 5 | `ctx.effect()` 逆序 disposer + `getEffects()` 诊断 | **能搬（核心，最该搬）** | 现有 `PluginRegistry` 的三个 map 是手工维护的账本，一旦某条路径忘了 `unregister` 就泄漏。改成：每个插件一个 `DisposableBag`（`List<() -> Unit>`，逆序执行），`register` / `hooks` / `ui` / `skills` / `mcp` 全部往里塞。`setPluginEnabled` 现有「三件事」就是手动版 effect，应改成 bag 的三个 disposer |
| 6 | Fiber 状态机 PENDING/LOADING/ACTIVE/FAILED/UNLOADING/DISPOSED | **能搬** | 直接映射成 `enum class PluginState`；「PENDING = 等 MCP 服务器 / 等解释器」这一态现在**完全缺失**，是 §6.3 那条「缺服务挂起而非降级」的落点 |
| 7 | `isolate(name, label)` / `intercept(name, cfg)` 多份实现 | **不能搬** | 我们每个服务只有一个实现（一个 toolbox、一个 prompt provider）。强行引入只会增加理解成本。**唯一值得学的**：`intercept` 的「配置就近覆盖」用 `PresetRuntime` 已经有了 |
| 8 | patch 分层：bundles → profile → home → `--patch` | **要换形态搬（砍层）** | 单 App 没有 `$DSH_HOME`、没有多 profile。可行的是 **三层**：① APK 内置 `assets/plugins`（= bundle 层）→ ② `filesDir/plugins/<dir>` 用户插件（= profile 层）→ ③ 设置页临时覆盖（= overlay）。**层序、按 id 覆盖、last-write-wins 全保留**，只砍掉 home 与 argv 两层 |
| 9 | 覆盖 = **整段 config 替换**，不合并 | **能搬（必须照抄）** | 这条现在**没实现**（`CordisPatch.kt` 是逐字段 `readField` 摊平）。必须改成：`config` 整体替换；否则「用户只想关一个字段却把整段 config 弄丢」这个坑一定会踩。**同时要在插件详情页显示「你正在覆盖整段 config」** |
| 10 | patch 无 `remove` / `replace` 关键字 | **要改现状** | 我们自造了 `remove`/`replace`。两个选择：(a) 保留为扩展，但在文档里标注「非 dsh 标准」；(b) 砍掉，用「上游层不插入 + 运行时 disable」代替。**推荐 (a)+标注**：移动端用户确实需要「删掉内置插件的一条行」，而 dsh 的做法（改 bundle）在 APK 内不可行 |
| 11 | `!!js` 表达式 + `entryListSchema` | **要换形态搬（关键风险点）** | 我们永远不可能跑 JS。现有 `evaluateJsish` 的安全子集求值是**正确方向**，但必须：① 把支持的表达式形态写进文档（现在只有注释）；② 未知表达式**按禁用处理**（现有 `disabledOnAndroid` 已是「未知 → true」，与 dsh「求值抛 = 条目失败」不同——移动端这个选择更安全，应保留并写清理由）；③ 别再用 `!!js` 当配置值载体（如 `dshHomePath('sessions')`），改用我们自己的 `{{filesDir}}` 之类的占位符 |
| 12 | `dsh.bundle.patch`（单文件或数组） | **能搬（已经在用）** | 现有示例插件已经写了 `"dsh": { "bundle": { "patch": "./cordis.patch.yml" } }`。数组形态**建议支持**：一个插件包给自己的「工具层 patch」和「面板层 patch」分文件，便于按能力开关 |
| 13 | `engines.dsh` 兼容性检查 + `compatibility.json` 豁免 | **要换形态搬** | dsh 版本号对我们无意义，但我们有同样的问题：**插件是按 dsh 0.2.x 的包名写的**。改成 `engines.dsh` 保留原义（只做「这是给哪个 dsh 写的」的标记，不拦截）+ 新增 `engines.toolbox` 做真检查（能力声明格式版本）。豁免机制（`compatibility.json` + `acceptRisk`）**照抄**——它精确解决了「用户明知道不兼容还想用」的场景 |
| 14 | pnpm 装到 profile 的 `node_modules` | **不能搬** | 没有 npm/pnpm。出售渠道 = 用户把目录拷进 `filesDir/plugins/`，或从 zip 解包。**必须有替代品**：现在缺一个「导入 zip / 从 URL 下载插件包」的入口，否则「一切皆插件」的最后一公里断在这里 |
| 15 | `nodeLinker: hoisted` 扁平 node_modules | **不能搬（无意义）** | 我们不做模块解析，插件之间**不能互相依赖**。要在文档里明确写死这条，否则会有人写「插件 A 引用插件 B 的脚本」 |
| 16 | HMR 监视模块源码 + 逐出模块缓存 | **不能搬（无模块）** | 没有可逐出的东西 |
| 17 | HMR 监视 **配置文件**（profile manifest + patch 层） | **能搬（这是真需求）** | 我们要的正是这个：`FileObserver` 监视 `filesDir/plugins/*/cordis.patch.yml` + `plugins/*.json` + 顶层 manifest。现有 `reloadAll()` 是手动触发，改成自动触发即可。**注意**：`awaitWriteFinish` 那个 2 秒稳定窗口在 Android 上必须复刻（FileObserver 会连续报多个事件），用 debounce 100ms + 二次校验 |
| 18 | 重载粒度 = 只重启受影响条目，其余不动 | **能搬（必须照抄）** | 现有 `reloadAll()` 是**全量重扫**（`PluginRegistry.register` 先 `unregister(pluginId)` 再注册）。改成按插件 id diff：只对「能力声明文件的 mtime/hash 变了」的插件重跑。`CordisPatch.fingerprint(text)` 已经有 hash 能力，正好用 |
| 19 | 非致命重载失败：条目 failed，兄弟照跑，进程不退 | **能搬** | `loadErrors` 已经是这个语义，缺的是「failed 与 pending 分开」和「重载失败时**不要**丢掉旧的成功注册」。现有 `register()` 一上来就 `unregister(pluginId)`，**失败后旧工具就没了**——这是个真 bug，应改成「先注册成功再切换」 |
| 20 | HMR「旧版本不会被恢复」 | **不要照抄** | dsh 有开发者在旁边改文件、需要最快反馈；我们的用户是终端用户，插件坏了必须**回退到上一份能用的**（或至少保留旧的已注册工具）。这是有意偏离，要写进文档 |
| 21 | `volatile` 配置就地提交、不重启 | **要换形态搬** | 我们没有「重启插件」的成本（注册只是 map 操作），所以**所有配置变更都可以就地生效**——这条在 dsh 里是优化，在我们这里是默认。**但 `volatile` 的思路值得借用**：把「需要重新注册工具的字段」与「纯展示/纯参数字段」分开，后者改完直接生效不用重扫 |
| 22 | required = 全局 id 列表，失败即拆应用退出 | **要换形态搬（语义反转）** | Android 没有「退出进程」这个选项（等于崩溃）。改成：**required 插件激活失败 = 降级到「安全模式」**：禁用全部用户插件、只保留内置 required 集，页面顶部横幅告知。`dsh-app-boot` 矩阵里「根配置不可读 → 终止启动」对我们应该是「放弃用户层，用内置层启动」 |
| 23 | 缺服务 = PENDING 挂起 + 报告 `missing[]` | **能搬（最该搬）** | 现在完全没这个态。典型场景：插件声明了 `mcp.json`，服务器连不上 → 应显示「等待 MCP 服务器 foo」，而不是「加载失败」。这既是 UX 提升，也让「服务出现后自动激活」成为可能 |
| 24 | `StartupError` 结构化诊断（id/module/required/fiberState/outcome） | **能搬** | `PluginRegistry.loadErrors` 是 `Map<String, String>`，太扁。升级成 data class，插件详情页直接渲染 |
| 25 | `installFailLoud`（未处理异常 → 诊断 + exit(1)） | **不能搬（无进程可退出）** | 但**概念可搬**：Kotlin 侧未捕获异常 → 写一条结构化诊断到 `diagnostics.jsonl` + 把出错的插件标 failed（而不是让整个 `discoverAndLoad` 抛出去导致 App 起不来）。这是移动端与 CLI 最大的哲学差异 |
| 26 | `readPluginMeta()` 不导入即可读展示元信息（title/description/icon） | **能搬（已经在用）** | 现有 `PluginManifest` 已经在做。可以补 `icon`（`at most 256 KiB`、`contained after realpath`）——安全约束照抄 |
| 27 | `ctx.dshHomePath` 给 `!!js` 用 | **要换形态搬** | 换成 `ctx.backedPaths`：`pluginsDir` / `filesDir` / `cacheDir` / `pRoot`，只读白名单，不允许任意路径拼接 |
| 28 | `Loader.EntryTree` 的 `create/update/remove/resolve(id)` + `a:b` 嵌套 id | **能搬（部分）** | 嵌套组对我们价值不高（插件页是平铺卡片）。但 **`resolve(id)` 支持嵌套**值得留一手：以后「插件包内含子模块」时需要 |
| 29 | profile 目录 = `package.json` + `cordis.patch.yml` + `cordis.yml`（`[]`）+ `pnpm-workspace.yaml` | **能搬（除 pnpm-workspace）** | 我们的插件目录结构已经同构。**建议补一个 `cordis.yml`（恒为 `[]`）**：让格式与 dsh 分发包完全一致，模型生成的插件可以直接拷进来用。现在 `PluginManifest` 接受「package.json 或至少 cordis.patch.yml」，补上根配置会更整齐 |
| 30 | `--dump-config` / `--dump-config-schema`（不启动就看最终树） | **能搬（高价值）** | 我们完全缺这个。一个「预览生效配置」页：把三层 patch 压平后的最终条目列表 + 每条的来源层标签 + 未命中的 patch 告警。**这是调试「为什么这个插件没生效」的唯一有效手段**，dsh 也是靠它 |
| 31 | `config-editor` / `settings`：表单直接写回 patch 文件 | **要换形态搬** | 现有设置页是「工具开关」（`ToolPrefs`），不是「插件配置」。dsh 的做法（`edit(entry, change)` → 校验候选 → 原子替换 patch → 走 normal Loader 路径）值得抄：**插件配置存 patch 文件而不是另建 SharedPreferences**，天然可导出/可分享 |
| 32 | `settings` 的秘密字段 `role('secret')` 脱敏 | **能搬** | 我们已经在 `mcp.json` 里存 token 了，但**没有脱敏渲染**。`RedactedSecret` / `SettingsPathOp`（`op` 取 `set` 或 `unset`，带 `path`） 那套「只改指定路径、不整体回写」的思路必须抄——否则 UI 一保存就把没展示的 secret 删了 |
| 33 | `plugin-manager`：装/卸/启用 bundle，失败恢复 `package.json` + lockfile 快照 | **要换形态搬** | 我们没有 lockfile，但**「操作前快照、失败恢复」这件事要做**：启用新插件前先记下当前 patch 文件与注册表状态，失败则回滚。现在 `uninstall` 是「注销工具 + 删目录 + 清开关」，中途失败就半残 |
| 34 | `dsh-hmr` 的 `root: []` 默认值（只监配置、不监源码） | **能搬（就是我们的默认）** | 我们的默认恰好就是 `root: []` 的语义：只监配置文件 |

### 7.2 一句话结论

**能搬的是「结构」与「纪律」，不能搬的是「执行模型」。**

- **必须搬（不改就等于没重构）**：① `ctx.effect()` 的 disposer bag → 取代 `PluginRegistry` 的手工账本；② patch 三层压平 + **整段 config 替换**；③ `PENDING` 态（缺服务挂起 + 报 `missing[]`）；④ 重载粒度按插件 diff，不是全量重扫；⑤ `--dump-config` 式预览。
- **要换形态搬**：`!!js` → 安全子集求值（并明确禁止当配置载体）；`engines.dsh` → `engines.toolbox`；`required` → 安全模式降级（不是退出进程）；pnpm 安装 → zip/URL 导入；`volatile` → 「字段是否需要重注册」分类。
- **不能搬**：`isolate`/`intercept` 多实现、模块 HMR、pnpm/node_modules 解析、`installFailLoud` 的进程退出、HMR 的「旧版本不恢复」。

### 7.3 落地顺序建议（按投入产出）

| 阶段 | 内容 | 依据 |
|---|---|---|
| 1 | `PluginRegistry` 改 `DisposableBag`；`register()` 改「先成功后切换」修掉失败丢旧工具的 bug | §2.2、§5.3 |
| 2 | `CordisPatch` 的 `config` 改整段替换 + `--dump-config` 等价预览页 | §3.2、§7.1#30 |
| 3 | 引入 `PluginState.PENDING` + 结构化诊断（`failed` / `pending` / `missing[]`） | §6.3、§6.4 |
| 4 | `FileObserver` 驱动的按插件 diff 重载（替代手动 `reloadAll`） | §5.1、§5.2 |
| 5 | 插件配置存 patch 文件 + secret 路径式编辑 | §7.1#31、#32 |
| 6 | 导入 zip / URL 的安装入口（补上 pnpm 的位置） | §7.1#14、#33 |

---

## 8. 附：本报告引用到的文件清单

| 路径 | 用途 |
|---|---|
| `cordis/README.md` | 核心抽象三句话、Quick Start |
| `cordis/lib/types/{context,service,fiber,reflect,registry,events}.d.ts` | `ctx.get/provide/effect/on` 的逐字承诺、FiberState、EffectMeta、五种 DispatchMode、`internal/*` 事件 |
| `cordis-plugin-loader/README.md` + `lib/types/**` | EntryOptions、EntryTree、`loader/volatile-update`、`loader/patch-context`、`evaluate/interpolate`、isolate 的 LocalRealm/GlobalRealm |
| `cordis-plugin-include/{README.md,lib/types/index.d.ts}` | `PatchOptions` 全字段、`applyEntryPatches` 语义（不 mutate / 未命中 warn / 可链式）、`entryListSchema`、`Include.refresh()` 容错 |
| `cordis-plugin-group/README.md` | `group: true`、`a:b` 嵌套 id、组的禁用语义 |
| `cordis-plugin-timer/README.md` | timer 挂 fiber 自动清理 |
| `dsh-hmr/{README.zh.md,lib/types/*.d.ts}` | 监视对象、`runExclusive`、重载粒度、失败与状态保留、能力边界 |
| `dsh-app-boot/{README.zh.md,lib/types/**}` | 层序、`engines.dsh` 判定、失败矩阵、required 审计、`StartupError`、`installFailLoud`、`composeEntries`、`reconcileProfilePatches`/`recomposeProfile` |
| `dsh-plugin-manager/README.zh.md` | 版本豁免（`compatibility.json` / `acceptRisk`）、失败恢复、`listBundles` 语义 |
| `dsh-config-editor/README.zh.md` + `lib/types/index.d.ts` | `edit(entry, change)`、保留注释与 `!!js`、原子替换、失败恢复旧文档 |
| `dsh-settings/README.zh.md` + `lib/types/index.d.ts` | `SettingsDescriptor`、`role('secret')` 脱敏、`SettingsPathOp`、`SETTINGS_CONFLICT` |
| `dsh-home-paths/README.zh.md` | `resolveDshHome` 优先级、`canonicalizeWatchPath`（监听尚不存在的路径） |
| `dsh-launch-environment/README.zh.md` | 三层环境快照 + 可信顺序 + `getFrom` 的白名单即拒绝 |
| `dsh/README.zh.md` + `lib/types/profile-boot.d.ts` | 层序总述、profile 结构、双锚解析、`--patch` 在 argv 顺序 |
| `dsh-base/{README.zh.md,cordis.patch.yml}` | 529 行真实 patch：整段替换声明、`!!js` 五种用法、平台门控 |
| `dsh-package-manifest/lib/types/types.d.ts` | `DshBundleManifest` / `DshProfileManifest` / `DshEnginesManifest` / `PluginLocalizedMeta` |

对照侧实查文件（只读）：`/storage/emulated/0/Work/agent-toolbox-kotlin/docs/plugin-system.md`、`docs/plugin-feasibility-and-design.md`、`app/src/main/java/com/mcp/composition/plugin/{CordisPatch,PluginRegistry,PluginManager}.kt`、`examples/plugins/{hello-tool,dsh-purge-redteam}/**`。

