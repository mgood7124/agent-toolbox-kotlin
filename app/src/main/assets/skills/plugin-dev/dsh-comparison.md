# dsh 插件 vs 本 App 插件：概念对照与移植决策

> 这份文档回答一个问题：**手上这个 dsh 插件，该怎么弄到这台手机上？**
> 执行细节见 dsh-runtime.md；写本 App 自己的插件见 README.md。

## 1. 一句话区别

| | dsh 插件 | 本 App 插件 |
|---|---|---|
| 形态 | ESM 模块，导出 name / inject / apply | 一个目录 + 能力声明 JSON |
| 能力从哪来 | **代码里**注册（ctx.tools.register） | **JSON 里**声明（plugins/*.json） |
| 宿主怎么读 | 加载代码，执行 apply | 读 JSON，构造工具，不执行插件代码 |

关键差异：dsh 把「贡献什么」写进代码，我们把「贡献什么」写成数据。
这就是为什么**不能直接照抄**，也是为什么可以「原样加载」——
给它一个假 ctx，让代码自己跑。

## 2. 概念对照

| dsh 概念 | 本 App 对应 | 说明 |
|---|---|---|
| name | package.json.name | 插件 id |
| inject | provides 依赖 / 无 | dsh 是「我要哪些服务」，本 App 用能力声明表达 |
| apply(ctx) | 能力声明 + 脚本 | 代码做的事，这里拆成「声明 + 脚本」 |
| ctx.tools.register | plugins/*.json 的 tools | 一一对应 |
| ctx.provide | provides/ | 反向给宿主提供能力（高危） |
| ctx.effect | 插件账本（DisposableBag） | 自动撤销 |
| ctx.on(...) | hooks/ | 事件订阅 |
| cordis.patch.yml | 同格式读取 | 宿主只读 id / name / disabled |
| 客户端 UI 模块 | 无对应 | 插件不能加页面 |

## 3. 三条路线怎么选

### 路线 A：原样加载（dsh-entries.json）—— 首选

**适用**：插件只依赖 ctx.tools（可选 ctx.provide），没有 UI、没有宿主补丁。

**做法**：插件目录带齐 lib/ 与 node_modules/，写一份 dsh-entries.json 就走。
**优点**：零改动、上游升级直接跟着走。
**验证过**：dsh-purge-community 的红队模块 64 个工具。

### 路线 B：写成能力声明 —— 稳妥

**适用**：插件做的事能用「一个脚本」表达，或者你只想暴露其中一小部分。

**做法**：plugins/<模块id>.json + scripts/。
**优点**：签名是我们自己的 DSL，模型看得更清楚；不强依赖 Node。
**代价**：上游一升级就要改 JSON。

### 路线 C：改写成技能 —— 只带知识

**适用**：插件里其实没有可执行逻辑，只是提示词 / 流程 / 检查清单。

## 4. 移植前必须确认的三件事

1. **License**。没有 LICENSE 或 GPL 系，先问用户能不能用。这条不能自己拍板。
2. **它依赖哪些 ctx 服务**。看 inject 数组与代码里的 ctx.xxx。
   依赖 terminals / llm / subagents 的，装上来能加载但功能会缺（见 §5）。
3. **它有没有在改宿主**。出现 dsh.client / ctx.ui / 改 asar / 打补丁的，
   本 App 一律不支持 —— 那不是插件，那是在改宿主。

## 5. 「加载成功」不等于「功能成立」

这是最容易误判的一处，必须分开看：

| 状态 | 含义 |
|---|---|
| 工具注册成功 | 插件的 apply 跑完了，ctx.tools.register 被调用 |
| 工具能调用 | 进程活着、参数能过 schema、插件自己的 execute 能跑 |
| **功能真的成立** | 它依赖的服务本机真的有 |

服务缺失时垫片给的是**桩**：apply 不崩，但真用到那个服务的调用会返回空。
所以验收标准必须是「**真调一次并看返回内容**」，不是「注册了几个」。

## 6. 常见误用（把 dsh 那套照抄过来）

| 误用 | 后果 |
|---|---|
| 用 dsh 的相对路径假设（cwd 在插件根） | 本 App 起进程 cwd 不一定是插件根 → 依赖解析失败 |
| 把 ctx 当成完整 dsh ctx | 缺的服务是桩，调用拿不到真实数据 |
| 只跑一次 list 就说「支持了」 | 服务型插件 list 能过、invoke 全崩 |
| 插件目录里不打包 node_modules | 换个环境就 cannot resolve @deepseek-ai/dsh-tools |
| 把用户数据放在插件目录里 | 插件一升级，数据全丢 |

## 7. 推荐工作流

1. skill_plugin_dev_dsh_probe 扫一遍目录 → 看 verdict 与 dropped；not-portable 就停手问用户。
2. 看 inject：全是你有的服务（或空的）→ 走路线 A；否则走 B。
3. 装进去（用户在插件页确认启用，模型不能自己启用）。
4. list_plugins 看有没有错误行。
5. **真调 2~3 个有代表性的工具**，看返回内容对不对 —— 这一步不能省。
6. 报告时把「缺哪个服务 / 哪个工具在这台机器上不成立」说清楚，不要笼统说「支持了」。
