# mcp → 「一切皆插件」重构总方案

> 目标：把插件从「往固定内核上塞工具」升级成「内核本身也是拼出来的」，对齐 deepseek-harness（dsh 0.2.1-rc.5）的组装模型。
> 依据：`00-current-state.md`（本仓实读）+ `01-cordis-kernel.md`（dsh 内核/装载）+ `02-seams.md`（能力接缝）+ `03-tools-ptc.md` + `04-agent-session.md`。所有引用都能回到 dsh 包名与 README 原文。
> 本文件是**实施方案**，不是分析报告；每阶段都写清「改哪个文件、验收怎么判」。

---

## 0. 一句话

dsh 的「一切皆插件」= **一个服务容器 + 一个生命周期单元 + 一棵可叠加的配置树**。三者缺一不可：

| 要素 | dsh 的实现 | 我们的对应物 | 差距 |
|---|---|---|---|
| 服务容器 | Cordis `Context`，`ctx.provide/get`，同名重复提供**抛错** | `CapabilityRegistry` 三个 `var` | 无登记、无消费方声明、缺失→静默默认值 |
| 生命周期 | `Fiber` 状态机 + `ctx.effect()` 逆序 disposer，卸载即撤销 | `PluginRegistry` 三个手工 map + 手写三件事 | 手工账本，漏一处泄漏 |
| 配置树 | profile → bundle → profile patch → home patch → `--patch`，按 id 覆盖 | `assets/plugins` + `filesDir/plugins`（两层） | 只有两层、无 config 整段替换、无预览 |

**所以重构不应该是「把插件系统写大一点」，而是把这三样东西分别补齐，然后让工具、能力、提示词段、会话标题全部变成它们的消费者。**

---

## 1. 边界（先说不能做什么，避免方案落空）

Android 单 App，没有 node，插件代码不执行（现状刻意如此，继续保留）。因此 dsh 的一半机制必须换形态：

| dsh 有 | 我们没有 | 替代 |
|---|---|---|
| pnpm 装 node_modules | 无包管理 | 插件目录直接放 / zip 导入 |
| ESM 动态 import | 无模块加载器 | 能力声明 JSON（已有）+ **新增 `provides` 段** |
| `declare module` 往 Context 加键 | Kotlin 无声明合并 | 手写 `ServiceKey<T>` 常量表 |
| `!!js` 表达式 | 无 JS 引擎 | 已有安全子集求值，**扩展但写清白名单** |
| Fiber 的 effect 追踪 | 无 Proxy / 无装饰器 | 显式 `DisposableBag` + 逆序释放 |
| 进程退出（installFailLoud） | Android 不能崩 | 降级为「安全模式 + 结构化诊断」 |

---

## 2. 四个阶段（按 收益/风险 排序，每阶段可独立交付）

### 阶段零：把地基换成机制（不改任何行为）

**为什么先做这个**：后面每一阶段都要「注册一个东西并保证能撤销」。现在靠手工账本，做了也白做。

| 动作 | 文件 | 验收 |
|---|---|---|
| 新增 `ServiceKey<T>` + `ServiceRegistry`（`provide` 同名抛错、`get` 返回 nullable、逆序 `DisposableBag`） | `core/src/main/kotlin/com/mcp/core/service/ServiceRegistry.kt`（新） | 单元测试：重复 provide 抛；bag 逆序释放；get 未提供返回 null |
| `CapabilityRegistry` 的三个 `var` 改成注册表上的三个键 | `app/.../CapabilitySeam.kt` | 28 个消费点改为 `Services.get(FsKey)`；编译通过 + 现有测试全绿 |
| 5 个手写 `var xxxProvider` 搬进同一个注册表 | `core/prompt/SystemPromptComposer.kt`、`llm/LLMClientFactory.kt` | 启动时一次性注册；缺必需能力 → 明确报错（不是 Noop） |
| `PluginRegistry` 的三个 map 改成三个 `DisposableBag` | `app/.../plugin/PluginRegistry.kt` | 禁用插件后 `tools.names()` 完全回落；新增测试锁住「漏注销」 |

**这一阶段不改架构，只换实现。行为必须逐项一致**（用现有 233 个测试文件当护栏）。

---

### 阶段一：工具注册去中心化（`ToolCatalog` 404 行 → 注册表）

现状：76 条 `add(...)`、70+ import、6 个构造依赖。

| 动作 | 说明 |
|---|---|
| 定义 `ToolModule` 接口 | `val name: String` / `fun requires(): Set<ServiceKey<*>>` / `fun contribute(ctx: ToolContext): List<ToolDef>` |
| 按现有 `ToolGroups` 的 12 个分组切模块 | 文件类 / Shell / 异步任务 / 浏览器 / 待办 / Agent / MCP / 技能 / 网络 / 多模态 / 诊断 / 示例 |
| `ToolCatalog` 退化为「按依赖就绪顺序加载模块 + 应用预设白名单」 | 保留 `allowedTools` 语义不变 |
| 加**工具级卸载归属** | 每个模块的注册进自己的 bag，模块禁用即整体撤销 |

**验收（关键）**：写一个临时测试打印 `toolbox.all().map{it.name}`，改造前后**逐项完全一致**（顺序也一致）。不一致就是回归。

> 依据 `docs/plugin-refactor-plan.md` 已经写过这版方案，但没落地。这次和阶段零一起做——没有 DisposableBag，模块注册同样会泄漏。

---

### 阶段二：插件从「能加工具」升级到「能提供能力」

这是**用户说的「功能还是很弱」的真正答案**。

现状：插件只能 `tools[]` / `hooks[]` / `ui[]` / `prompt` / `skills[]` / `mcp.json`。**够不到 `ctx.fs` 那一层。**

| 动作 | 说明 |
|---|---|
| 能力声明新增 `provides` 段 | `{"provides": [{"key": "fs", "impl": {"kind": "script", "entry": "scripts/fs_bridge.py"}}]}` |
| `provides` 走 **RPC 桥** | 宿主把 Kotlin 侧的方法调用序列化成 JSON → 脚本 stdin → stdout 回结果。不执行插件代码，只是把「能力实现」放到脚本里 |
| 引入 `PluginState` | `DISCOVERED / PENDING / ACTIVE / FAILED / DISABLED`，PENDING 带 `missing[]` |
| 缺失策略收敛成三档 | **必需**（缺则 PENDING 并报 missing）/ **可选**（缺则功能消失）/ **危险类**（缺则失败关闭，对齐 dsh `SANDBOX_UNAVAILABLE`） |

**这一阶段真正的价值**：能写一个「把文件系统指向远程」或「把 Shell 换成容器」的插件包，而不改 APK。这是 dsh 能力接缝的核心用法。

**从 dsh 抄来的三条硬纪律**（证据见 02-seams.md §2.2 / §5.1 / §5.2）：

1. **一个 context 只有一个实现，同名重复提供 = 加载失败。** dsh 三处 README 明写：`dsh-subprocess`「加载第二个提供方会快速失败」、`dsh-base`「在沙箱化文件系统提供方之上再添加普通提供方会导致 profile 加载失败」。我们现在是「后赋值覆盖前一个」，热切换窗口内可能半生效 —— 要改成「先校验后切换」。
2. **适配器契约 = 1 个抽象 + N 个默认实现。** dsh 的 `LlmAdapter` 只有 `stream` 抽象，其余 7 个全有默认（`listModels` 默认空列表、`imageRequestPricing` 默认不声明）。照此改造 `FsProvider` / `ShellProvider`：核心方法抽象，观测策略、路径映射、能力探测全给默认实现，插件作者只写最难那段。
3. **路由注册要能原子替换。** dsh 的 `AdapterRegistrationHandle` 同时是 disposer 和 `replace(providers)`，注释写明「one synchronous section, so no observer can see the registry between the release and the re-registration」。我们的能力切换要照抄这条，否则切换瞬间工具会拿到 null。

**风险点**：RPC 桥是新增的攻击面（脚本能拦 fs 写入）。缓解：`provides` 单独一道授权提示，与 `hooks` 同级别，且默认不给 `fs` / `shell` 这类高危键。

---

### 阶段三：配置树完善（三层 + 整段替换 + 预览）

| 动作 | 依据 |
|---|---|
| patch 层固定为三层：APK 内置 → 用户目录 → 设置页覆盖 | dsh 五层砍到三层（没有 `$DSH_HOME`、没有 argv） |
| `config` 改**整段替换**（现在是逐字段摊平） | `01-cordis-kernel.md` §3.2：dsh 明确「替换整段而不是合并」 |
| 新增「当前组合」只读预览页 | 对齐 `dsh --dump-config`：一眼看到当前跑的是哪棵树、哪些条目被谁覆盖 |
| 重载改为按插件 diff（`FileObserver` 驱动） | 替代现在的手动全量 `reloadAll()` |

---

### 阶段四（可选，最后）：提示词段可扩展

现状：`PromptBlockId` 是 18 项固定枚举，插件只能往 `PLUGIN` 段塞文字。

| 动作 | 说明 |
|---|---|
| `PromptBlockId` 从 enum 改成 `data class PromptBlockId(val id: String, val order: Int, val stable: Boolean)` | 保留现有 18 个常量，允许插件注册新段 |
| 插件 `prompt` 段升级为 `promptSections[]` | 每段声明 `id` / `order` / `stable`（是否进前缀缓存） |

**这条要放最后**：提示词前缀缓存是逐字节稳定的，随便加段会打穿缓存。dsh 那边靠「段落贡献者声明顺序 + 预算」控制，我们得先有预算机制（`ChatBridge.VolatilePart` 已有雏形）。

---

## 3. 不建议做的（明确写出来，避免以后又捡起来）

| 不做 | 理由 |
|---|---|
| `ctx.isolate()` / `ctx.intercept()` 多实现 | 我们每个能力只有一个实现，强行引入只增加理解成本。dsh 自己的纪律也是「单一角色不是 seam」 |
| 模块级 HMR（改 JS 热替换） | 没有模块加载器 |
| pnpm / node_modules 解析 | 没有 node |
| 照搬 Cordis 的 Proxy / 装饰器 | Kotlin 表达力足够，用显式注册表更可读 |
| 让插件执行 Kotlin/JS 代码 | 现状刻意不做，安全边界，保持 |

---

## 4. 阶段与工作量

| 阶段 | 内容 | 预估 | 风险 | 可独立交付 |
|---|---|---|---|---|
| 零 | 服务注册表 + DisposableBag + 三个 map 改造 | 2-3 天 | 低（纯实现替换） | ✅ |
| 一 | ToolModule 化，ToolCatalog 去中心化 | 1-2 天 | 低（机械重构） | ✅ |
| 二 | 插件提供能力（`provides` + RPC 桥 + PENDING） | 5-8 天 | **中高**（新攻击面 + 新协议） | ✅ |
| 三 | 三层配置树 + 整段替换 + 预览页 + diff 重载 | 4-6 天 | 中 | ✅ |
| 四 | 提示词段可扩展 | 3-4 天 | 中（缓存） | ✅ |

> 阶段二的工期可能偏乐观。dsh 的「执行世界」是四个接缝叠出来的（`ctx.fs` / `ctx.subprocess` / `ctx.shell` / `ctx.sandbox`，见 02-seams.md §5.2），我们只有三个，且 `sandbox` 那层根本不是接缝（沙盒挂载散在 `SandboxMounts.kt`）。若要真正做到「换插件 = 换执行世界」，得把 `sandbox` 补成第四个接缝，约 +2 天。

合计约 **15-23 天**。若只做「让插件真的变强」这一个诉求，**阶段零 + 二**是最小闭环（约 1-1.5 周），阶段一是顺手的前置。

---

## 5. 每阶段的验证方式

- 阶段零 / 一：`./gradlew :app:testDebugUnitTest` 全绿 + 工具名清单逐项对比一致；
- 阶段二：新增两类测试——① 一个只声明 `provides` 的示例插件能提供假 fs 并被工具消费；② 缺必需提供方时状态是 PENDING 且 `missing[]` 正确；
- 阶段三：`config` 整段替换的契约测试（覆盖一层不丢字段、覆盖一层整体替换）；预览页快照测试；
- 阶段四：前缀缓存测试——新增段落只在 `stable=false` 时不影响前缀哈希。

---

## 6. 与 dsh 的逐项对照（结论表）

| 维度 | dsh | 我们（现状） | 重构后 |
|---|---|---|---|
| 工具注册 | `ctx.tools` 运行时注册表，卸载即撤销 | 404 行硬编码 `add()` | ToolModule + 注册表 |
| 能力接缝 | 约 40 个 `ctx.*`，三角色齐备 | 3 个接缝 + 5 个手写 var | 统一 ServiceKey 注册表 |
| 插件能提供什么 | 任何服务、任何工具、任何提示词段 | 工具 / 钩子 / 面板 / 技能 / 一段提示词 | + 能力（`provides`） |
| 组合方式 | 5 层 patch + 按 id 覆盖 + `--dump-config` | 2 层，无预览 | 3 层 + 整段替换 + 预览页 |
| 生命周期 | Fiber 状态机 + effect 逆序释放 | 三个手工 map | DisposableBag + PluginState |
| 缺失策略 | PENDING 等待 / 明确失败 / 危险类失败关闭 | 静态默认值兜底 | 三档显式策略 |
| 可逆性 | 卸载自动撤销 | 手工注销 | bag 逆序释放 |

**一句话**：重构后我们不会「变成 dsh」（载体不同），但会获得 dsh 最重要的性质——**没有特权内核，扩展方式是挂一个新东西上去**。

---

## 7. 工具执行管线：dsh 六段 vs 我们的单一 dispatch

这是 `03-tools-ptc.md` 带回来的**最有直接价值的一块**。dsh 每次工具调用跑一条固定流水线，每一段性质不同、能做的事不同：

| # | 段 | 类型 | 能做什么 | 不能做什么 |
|---|---|---|---|---|
| 0 | 参数校验 | 内建 | — | ❌ 不可插拔 |
| 1 | `tools/pre-execute` | waterfall | allow / deny / cancel / **ask** | ❌ **禁止改写参数** |
| 2 | `guard` | 单调，只能拒 | 安全禁令 | ❌ 没有 allow 返回值 |
| 3 | `tools/execute` | around | 超时、重试、指标 | ❌ 只能换 signal，不能换调用身份 |
| 4 | 工具本体 | 定义持有 | — | — |
| 5 | `tools/post-execute` | waterfall | 替换 content / value / block | — |
| 6 | `finalizeContent` | 定义持有，必须 total | 最后兜底 | ❌ 不许抛 |
| 7 | `tools/result` | emit 只观测 | 审计、统计 | ❌ 失败被吞，不能影响主链 |

**对照我们的现状**：

- 我们只有一个 `applyBeforeCallHooks`（`tool-compiler/core.kt:294`），对应 dsh 的第 1 段，但**允许 `rewriteArguments`**——dsh 明确禁止这一点，理由是「日志记录与呈现的参数会与实际运行内容失去同步」，违反「模型可见即已记录」；
- 没有 guard 段（不可撤销的安全禁令）；
- 没有 execute 环绕段（超时散在各工具自己里）；
- 没有 post-execute（想把大结果截断只能改工具实现）；
- 有 `RepeatToolReminder` / `RepeatFailureGuard`，但它们挂在 dispatch 内部，不是独立可拔的段。

**建议**：阶段二之外，单独加一个「阶段二点五：工具管线分段」。约 2-3 天。改 `Toolbox.dispatch` 为固定顺序调用五段钩子链，每段都能被插件贡献。这一步做完，"插件能接管工具调用"才真正成立（现在只能前置拦截，不能后置改写）。

**顺带一条设计约束要抄**：dsh 的 `run_code` 是「保留传输」——不进全局层、不允许被 restrict 屏蔽、不允许被同层注册遮蔽（`index.d.ts:570-600`）。我们 `PtcPresentation` 里也有类似规则（`modelDirectToolAllowed`），但没有集中的「保留名」概念。建议补一个 `ReservedToolNames` 常量。

---

## 8. 关于「先提交 git」

用户原话是「先提交 git」。实际核查：`agent-toolbox-kotlin` 工作树**干净**，`git status --porcelain` 无输出，与 origin/main 同步（0 ahead / 0 behind），最新 commit `c9fe589b` 是「能力声明支持 prompt 段」。

所以没有待提交的东西。**这次重构开工前建议做的两件事**：

1. 打标签留基线：`git tag plugin-refactor-baseline`（当前 HEAD），万一重构走偏可以对照；
2. 开工作分支：`git checkout -b feat/everything-is-a-plugin`，每个阶段一个 commit。

这两件事对仓库无破坏性，需要我执行就说一声。

---

## 9. 会话层：本次不做，但有一条要提前

`04-agent-session.md` 的结论是：会话模型（事件溯源 + 投影 + 检查点）与本次「插件化」不是同一件事，**五个阶段都不碰它**。但其中有一条成本极低、收益直接，建议提前到阶段零一起做：

**插件记录（plugin record）。** dsh 用 `plugin:<owner>/<record>` 命名空间给第三方开了一个「存自己状态」的入口，事件带 `ignorable: true` —— 不认识某条记录的构建**读取时保留并跳过它**，且这类记录从不进入模型可见的 surface。

我们的 `core/session/KnownEventTypes.kt` 现在是白名单，未知事件类型大概率被丢弃。改成「未知类型按 ignorable 保留」，插件才能拥有跨会话的持久状态（比如红队插件的当前工作区、扫描进度）。

同源的一条：`dsh-session-projection` 允许领域插件注册 `ProjectionDefinition`（key + schema + 初始状态 + 折叠函数 + `stateVersion`），我们的 `SessionProjection.kt` 是内部枚举 + when 分支。**这两条一起改，插件就能自己声明「我有哪些状态、怎么从事件折叠出来」。** 约 2-3 天，可并入阶段零。

其余三条（提示词落日志、检查点、压缩改为追加 replace 事件）成本高，列为第六阶段，暂不启动。

---

## 10. 一份诚实的说明：这次研究的边界

- 四路并行的 dsh 源码研究，**两路完整交付**（内核装载 551 行、能力接缝 739 行），**一路的部分结果可用**（工具与PTC 625 行，虽然子 Agent 中途报告失败，文件已写全），**一路中途失败**（会话与 Agent，上游流中断），由主控直接补写 177 行；
- 所有结论都来自 dsh 的 `README.zh.md` / `cordis.patch.yml` / `.d.ts` 类型声明，**没有读 `.js` 实现体**（那些文件合计 6358 个，读不动也读不完）；
- 因此结论的可信度是「文档级 + 类型级」，不是「实现级」。如果某个机制在文档里写得含糊，报告会如实说「文档未明写」，而不是替它补一个说法。

**对方案的影响**：PLAN.md 里每一阶段的「依据」都能指回具体报告的具体小节，但**具体到某一行 Kotlin 怎么改，还需要在动工时重新读一遍目标文件**——报告给的是机制与判据，不是补丁。
