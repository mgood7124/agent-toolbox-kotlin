# 缓存命中率评审（OpenAI 兼容 / DeepSeek 共用一套）

> 评审对象：本仓库当前实现（`ChatBridge` + `SystemPromptComposer` + `StableToolset` + `ToolCompiler`）。
> 结论先行：**结构是对的，但「易变段的位置」让每轮实际只命中 system，后面整段历史每轮重算。**
> 这条修完，命中率大约从「system 占比」跳到「system + 历史占比」。其余四条是小口子。

---

## 一、评审结论

### 已经做对的（别再改，改就是倒退）

| 项 | 位置 | 为什么对 |
|---|---|---|
| 工具按名字排序 | `StableToolset.kt:51`、`ToolCompiler.toOpenAi` (`core.kt:561`) | 注册序会因技能重扫 / MCP 上下线抖动，名字才是集合成员的身份 |
| system 只放逐字节稳定的段 | `composeOpenAiSystemContent` | 稳定前缀根基；放下标 0 |
| 易变内容独立成条，不拼 system | `buildOpenAIVolatileContent` | 拼进 system 会让其后全部失效，这是对的 |
| 缓冲增量追加、不每轮重建 | `rewriteVolatileInPlace` 就地改下标 1 | 历史对象不重建，历史字节跨轮一致 |
| 文档 `file_id` 复用 | `FileIdCache` + `refreshStaleFileIds` | 否则历史里带文档那条每轮都变 |
| 图片走 data URL 从磁盘还原 | `seedOpenAIMessages` | 逐轮一致 |
| 压缩后沿用已压缩缓冲 | `useExistingBuffer`（`ChatBridge.kt` ~8490） | 避免「压完又铺回原样」导致反复重算 |
| 命中数三处口径都读 | `OpenAIClient.parseUsage` | 能把「网关不报」与「真没命中」分开 |
| `pruneToolResults` 幂等 | `ContextCompactor.kt:294` | 已截断的第二次不再改写，只断一次 |

### 还在击穿前缀的地方（按损失排序）

| # | 问题 | 损失量级 | 改动面 |
|---|---|---|---|
| P0 | 易变段固定在下标 1、**在历史之前** | 每轮作废全部历史（几十 k token 级） | 中（组装 + seed + 渲染各一处） |
| P1 | `stable` 插件段被注入两份（system + 易变段） | 每轮多付一份 token，且模型读两遍 | 1 行 |
| P2 | 技能 / MCP 清单没排序、正文含易变数字 | 低频但整段 system 失效 | 2~3 处 |
| P3 | 工具描述的时间戳遮罩**只用于指纹，没用于渲染** | 目前不炸，属定时雷 | 2 处 + 1 单测 |
| P4 | 子 Agent 的 system 因起始目录而分叉 | 并行 N 个子 Agent = N 份 system 全不命中 | 中 |
| P5 | `cache_control` 序列化路径还在（UI 已删） | 现在不发；哪天开关被打开就炸严格网关 | 低 |

---

## 二、P0：易变段在历史之前，每轮把历史全部作废

### 现象

`rewriteVolatileInPlace`（`ChatBridge.kt:11081`）与 `appendVolatileSection`（`:11107`）都把它插在 **下标 1**：

```
[0] system（稳定）
[1] 易变段（每轮重写）
[2..] 历史
[n] 本轮提问
```

第二轮的请求就是：

```
第一轮  [S][V1][U1]                 ← 历史为空时
第二轮  [S][V2][U1][A1][U2]
```

缓存按**内容前缀**匹配。`V1 ≠ V2` → 公共前缀只到 `S` 结束，`U1 / A1` 全部重算。
会话历史越长，白付的越多：一个 30k token 的会话，system 8k、历史 22k，命中率上限只有 8/30 ≈ 27%。

### 当初为什么放这里

代码注释里的理由是「缓存单元落在用户输入结束位置，把 V 排到提问**之后**会让第二轮开头多出一段、完整匹配失败」——
这个担心对「本轮」成立：`[S][H][U1][V1]` 之后再加 `[A1][U2][V2]`，第二轮前缀确实是第一轮的完整内容，
但 `V1` 是被**改写**还是被**保留**决定了成败。真正的问题不是位置，是「改写」：
V 只要是在原地被替换，无论放哪都会切断它之后的一切。

### 正确形状：让 V 属于它那一轮的 user 输入

```
第一轮  [S][U1 + V1]
第二轮  [S][U1 + V1][A1][U2 + V2]
```

第二轮的公共前缀 = 第一轮**完整**内容 → 整段命中；本轮只需要算 `A1 + U2 + V2` 这几个新 token。

具体落地（三步，缺一不可）：

1. **组装**：`openAIRequest` 里把易变段拼到本轮 user content 尾部，用固定标记分隔，例如
   `\n\n## 运行时上下文（每轮刷新）\n`；不再往 `openAIMessages` 里 add 一条 system。
2. **可重放**：这条 user 在写进 `history` 之前就把 V 一起固化（或另存一份按消息 id 索引的快照），
   否则下一轮 `seedOpenAIMessages` 从历史重播出来的是**没有 V 的版本** → 前缀照样断。
   这是这条改动最容易漏的一环：改位置不改重放，收益为零。
3. **剥离**：前端渲染历史时按标记把这一段剥掉（存归存、显示归显示），避免气泡里出现一大坨运行时上下文。
   现有渲染层已有「本轮快照不进 transcript」的先例（插话、附图都是这么做的）。

### 语义有没有变

没有。V 里的东西（记忆索引 / 待办 / 团队说明 / 待验收 / 操作记录）本来就是给模型看的，
放进上一轮 user 里它照样在历史中被重放出来读到。变的是**位置**，不是内容。

### 边界

- 历史里会累积每轮的 V 快照（每轮一段，几百到几千字）。这是必要代价：它就是「当时那一轮模型看到的东西」，
  与 harness 的运行时上下文一个口径。真嫌大，就在 V 里只放**变化项**，别每轮把整份待办复制一遍。
- 压缩（`compactOpenAIIfNeeded`）会把老历史摘要掉，V 快照跟着被摘要 —— 正常，摘要之后前缀本来就要重算一次。

---

## 三、P1：`stable` 插件段被注入两份

**证据**

- system 侧：`SystemPromptComposer.kt:320` → `registeredSections().filter { it.stable && ... }`
- 易变段侧：`ChatBridge.kt:11362` → `pluginPromptSections()` = `registeredSections().map { it.second.text }`，**不过滤 `stable`**

`stable = true` 的段于是同时出现在 system 和易变段里：模型读两遍、每轮多付一份 token，
而它本该只出现一次（在 system）。

**改法**：`pluginPromptSections()` 加 `.filterNot { it.first.stable }`，并顺手按 `id` 排序（见 P2）。

---

## 四、P2：清单类注入没有排序、正文含易变数字

| 注入 | 位置 | 问题 | 改法 |
|---|---|---|---|
| 技能清单 | `enabledSkillDescription()`（`SystemPromptComposer.kt:445`） | `allSkills()` 是 `LinkedHashMap` 插入序，来自 `assets.list()` 返回序（各系统不保证一致）；只有插件目录做了 `sortedBy` | `.sortedBy { it.name }` |
| MCP 工具名 | `McpRemoteRegistry.describeForPrompt()`（`:164`） | `registeredByServer[s.id]` 是 `tools/list` 返回序，服务端重排就抖 | `.sorted()` 后 `take(30)` |
| MCP「可用 N 个工具」 | 同上 `:190` | 一个工具上下线就让这个数字变 → system 从这一行断开 | 去掉计数，或只在 debug 日志里记 |

这三处都是「低频但整段 system 失效」，改动各一两行，收益是消掉不定时抖动。

---

## 五、P3：时间戳遮罩只用于指纹，没用于渲染

`stableToolText()`（`StableToolset.kt:75`）唯一的调用点是 `toolFingerprint()`（`:63`），
而真正下发给模型的渲染路径是原文：

- `ToolCompiler.toOpenAi` → `put("description", t.description)`（`core.kt:566`）
- `toProtocolTools` → `t.description.replace('\n',' ')`（`core.kt:672`）

也就是说：只要某个工具描述里写了「更新于 2026-11-20」，指纹会认为是同一份（遮掉了），
但发给模型的字节每轮都在变 —— **指纹稳定 ≠ 请求稳定**，这比不做遮罩更危险（看日志会以为没事）。

**改法**（二选一，建议都做）：
1. 把 `stableToolText` 接进 `toOpenAi` / `toProtocolTools` 的 description；
2. 在 `AGENTS.md` 立规矩「工具描述禁止写时间戳」，加一条单测断言「渲染产物里不含 `\d{4}-\d{2}-\d{2}`」。
   现有 `StableToolsetTest` 只测了指纹，没测渲染。

---

## 六、P4：子 Agent 的 system 因起始目录而分叉

`AgentOrchestrator.kt:1390`：`identityBlock(task.startingDirectory, ...)` →
`renderSystemPrompt` 把工作目录替换进 `{{WORKSPACE_DIR}}`（`assets/system_prompt.txt:39`）。

后果：主控与每个子 Agent 的 system 都不一样 → 服务端一次也复用不上。并行派 5 个子 Agent，
就是 5 份 20k 的 system 各自冷启一遍。

**改法**：把 `{{WORKSPACE_DIR}}` 从稳定段里挪出来，与 P0 走同一条「运行时上下文」通道。
这样 `identityBlock` 对所有读者逐字节相同，system 只在换预设 / 装卸技能插件时才变。
保守做法（不动模板）：`AgentOrchestrator` 不再把 `startingDirectory` 传给 `identityBlock`，
用已经存在的那段「你本次工作的开始目录」（`:1511`）承接 —— 它在 system 尾部，只影响子 Agent 自己的尾部，
不污染主控那 20k。

---

## 七、P5：`cache_control` 是死代码但还在序列化路径上

`ChatBridge.kt:10817` 给首条 system 带 `EPHEMERAL_CACHE_CONTROL`；
`OpenAIClient.kt:1739` 只有在 `promptCacheEnabled` 为真时才写进请求体，而该开关默认 false、设置页入口已删。

现状不会发出去，留着是「以后有人把开关打开就炸严格网关」。
要么删字段，要么在 `LLMConfig` 上写死 `false` 并补一句「本项目两个后端的缓存都是自动的，与参数无关」。

---

## 八、收益排序：先做哪几条

| 顺序 | 条目 | 预期 | 风险 | 工作量 |
|---|---|---|---|---|
| 1 | P1 插件段去重 | 立即省一份 token，模型不再读两遍 | 极低 | 1 行 |
| 2 | P2 清单排序 + 去计数 | 消掉「莫名其妙一整段重算」 | 极低 | 2~3 处 |
| 3 | P0 易变段挪到 user 内 + 可重放 | **命中率主要来源**（长会话 27% → 85%+） | 中（要同时改装配/重放/渲染） | 3 处 |
| 4 | P4 workspace 移出稳定段 | 并行子 Agent 省 (N-1)×system | 中 | 1~2 处 |
| 5 | P3 渲染接遮罩 + 单测 | 防未来炸 | 低 | 2 处 + 1 测试 |
| 6 | P5 清理死字段 | 卫生 | 低 | 低 |

P1/P2 是「今天就能合」的，先吃掉；P0 是主菜，但要连重放一起改，缺一环就等于没改。

---

## 九、怎么量（别凭感觉）

现成信号两处：

- `前缀缓存命中：... cacheReadTokens=N/promptTokens=M`（`ChatBridge.kt:10426`）
- `modelTools: ... fingerprint=xxxx`（`:10997`）—— 这个变了说明工具层抖了

建议补一条：每轮把 `cached / prompt` 百分比记进 TOKEN 日志，并在会话级累计（现在只有单轮数值，看不出趋势）。

**基线测法**：同一会话连发 6 轮短问答（不带工具调用，避免工具结果把历史搅乱），
看第 2 轮起的命中率曲线；改完 P0 用同一脚本重测。第一轮本来就不命中，别拿它当基线。

---

## 十、不采纳的两条（说清原因，免得以后有人重提）

1. **易变段的段增量更新**（只发变化的那几段）：
   这对 Anthropic 的 `cache_control` 断点有意义，对 OpenAI 兼容 / DeepSeek 是无效的 ——
   服务端无会话侧状态，只认「本次请求的字节前缀」。增量发一个残缺的 V，反而让前缀更碎。
2. **把 V 做成工具、让模型按需调**：
   省 token，但每次多一轮往返，且模型可能根本不查（记忆索引的最大价值就是「它一直在，所以模型会想起来」）。

---


---

## 十、第二轮评审：以「减少 token + 稳定前缀」为目标（2026-12）

### 实测的 token 构成（2217 轮、4.22 亿 prompt token 的流水）

| 分类 | 占比 |
|---|---|
| 工具结果 `catToolResponse` | **45.5%** |
| 工具请求 `catToolRequest` | 15.1% |
| system `catSystem` | 5.4% |
| 正文 / 用户 / 思考 / tools | 各 < 1% |

结论：**真正的大头是工具结果，不是提示词**。所以「减少 token」的杠杆顺序是
1) 工具结果瘦身 → 2) 固定文本移到稳定段 → 3) 易变段增量。

### 做了什么

| 改动 | 依据 | 量级 |
|---|---|---|
| 易变段**只发变化的那几段** | 用户直接要求；上一轮发过的段已在历史里 | 多数轮次从几百~2000 token 降到 **0** |
| `stop_guide` 从易变段移入**稳定 system** | 固定文本、只随后端能力，不随任何开关 | 每轮省几百~几千（曾经每轮重发） |
| `team_policy` 留在/回到**易变段**（只追加） | 用户随手拨的开关，进 system 拨一下就重算整段前缀 | 开关切换只多一条短 system 消息，历史逐字节不动 |
| 工具结果去掉 `run_id` | 随机 UUID，模型零价值，70k 条里累计 263 万字符 | 每条 −37.5 字符 |
| 工具结果 `calls` 改成模型面精简版（`["read_file","grep!"]`） | 原版带 `ms`/`error`，是给前端卡片看的；累计 539 万字符 | 每条 −77 字符 |

### 为什么不做的

**「一个字节都不变的占位」不再需要**：易变段现在「没变化就不加消息」，
不再有「这条消息在不在」的抖动问题（那问题只在「每轮都重写同一条」的实现里存在）。

**没有把工具结果也做成增量**：工具结果**已经是**纯追加（每条 tool 消息只出现一次），
不需要额外机制；再压缩只能靠 spill / prune，而它们的阈值（512 KiB / 8192 字符）
已经在「模型真的用得着」的边界上。

### 待观察

- 工具结果占 45.5%，但其中 `result`（43.7%）是模型真正要读的内容，`logs`（29.6%）
  有相当比例是「过程噪音」。下一步可考虑：日志默认只回**末尾 N 行 + 总行数**，
  由模型显式要求全量时才带全。这需要改 `PtcOutputBudget` 的默认策略，风险中等。
## 附：本文引用的位置一览

| 文件 | 关键位置 |
|---|---|
| `app/.../ChatBridge.kt` | `rewriteVolatileInPlace` :11081、`appendVolatileSection` :11107、`buildOpenAIVolatileContent` :11283、`pluginPromptSections` :11262、`buildOpenAISystemContent` :11027、`modelTools` :10985、缓存命中日志 :10426 |
| `core/.../prompt/SystemPromptComposer.kt` | `composeOpenAiSystemContent` :264、`composeOpenAiVolatileSections` :366、`renderOpenAiVolatileSections` :967、插件 stable 段 :320、`enabledSkillDescription` :445 |
| `core/.../tool/StableToolset.kt` | `stableModelTools` :44、`toolFingerprint` :58、`stableToolText` :75 |
| `tool-compiler/.../core.kt` | `toOpenAi` :557、`toProtocolTools` 描述渲染 :672 |
| `app/.../McpRemoteRegistry.kt` | `describeForPrompt` :164 |
| `app/.../agent/AgentOrchestrator.kt` | `identityBlock(startingDirectory)` :1390、开始目录段 :1511、`stableModelTools` :1372 |
| `app/.../compaction/ContextCompactor.kt` | `pruneToolResults` :294、常量 :788 |
| `llm/.../OpenAIClient.kt` | `cache_control` 序列化 :1739、`parseUsage` :781 |
