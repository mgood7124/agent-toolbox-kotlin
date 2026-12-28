# AGENTS.md

> 给在这个仓库里干活的 AI Agent（以及三个月后的你自己）的说明书。
> 这是**契约**，不是介绍。动手改行为前先读完，冲突时以本文件为准。

---

## 0. 一句话定位

**mcp** — 把完整的 AI Agent 执行环境塞进一台 Android 手机。
单 App 内同时具备：LLM 多后端客户端、PRoot Debian 执行环境、100+ 工具、多 Agent 编排、内嵌浏览器、技能系统。

约束条件决定了几乎所有设计取舍：**无 root（可选）、API 24+、arm64、内存受限、包体受限**。
任何「在服务器上很优雅」的方案，在这里先问一句：34MB 的 rootfs 放得下吗？低端机跑得动吗？

---

## 1. 核心原则

### 1.1 注释即设计文档
这个仓库的注释密度高于常规。很多注释在写「为什么这么改、不这么改会怎样、**别改回去**」。
看到这类注释，先理解再动手；确实要推翻，请在 commit message 里写明推翻的理由。

### 1.2 单一事实源（Single Source of Truth）
同一个判断**绝不允许写两处**。已有先例：
- `backendCredentialsSatisfied()` — 曾经 ChatBridge 与 WebApiServer 各写一份，修一处漏一处
- `usesTextToolProtocol()` — 曾经内联在 buildToolResult，UI 再写一份就分叉

新增类似判断时，抽成函数放 `core`，两个消费点都调它。

### 1.3 依赖方向靠注入反转，不靠打破分层
上层实现要注入下层时，用 `var xxxProvider: (() -> T)?` 这类 provider 字段，
由 `:app` 在启动时注册。已有先例：
- `LLMClientFactory.webAutomationDriverProvider` — :llm 不能依赖 :app 的 WebBrowser
- `LLMClientFactory.litertClientProvider` — :llm 不依赖 :litert（后者带 native 库、体积大）

**不要**为了图方便让下层 `import` 上层。

### 1.4 错误必须可读，不许静默失败
兜底实现返回**明确的可读错误**，不抛 NPE。见 `NoopWebAutomationDriver` / `NoopLiteRtClient`。
工具执行失败一律返回 `{"error":"..."}` 文本，不让一次失败打挂整个会话。

### 1.5 诚实高于好看
做不到就说做不到，失败就说失败。禁止把失败包装成成功、禁止用兜底分支掩盖同步问题。

### 1.6 不许用破坏性命令清掉用户未提交的工作

这一节是**事故复盘**写成的，不是理论。先后发生过两次同类破坏：
`git checkout -- <file>` 与 `rm -rf <dir>` 回滚「看起来坏掉的文件」，把用户尚未提交的 WIP 一并抹掉，
而当时真正的问题只是别处一个未完成的引用。

**硬规则：**

1. **禁止对 `M`（已修改未提交）文件执行** `git checkout --`、`git restore`、`git stash drop`。
   这些文件可能装着用户正在进行的工作；「编译不过」不等于「这个文件该被丢弃」。
   即使用户口头说「退回去」，也要先问清楚：是要丢弃这份改动，还是只要恢复可编译。
2. **执行 `rm -rf` / 批量覆盖前必须两次确认**：先用 `git status --short` 看清该路径下有没有
   `M`（未提交修改）与 `??`（未跟踪）条目，再确认这些改动是不是本次会话产生的。
   任何一项不确定 → 不做破坏性动作，改为增量修复。
3. **真要隔离 WIP 时**：先 `cp` 到 `_wip_backup/<原文件名>.<时刻>.wip`，并在回复里写出备份路径；
   备份是**快照不是权威版本**，恢复时必须逐段合并，不许整体覆盖回写。
4. **破坏性命令执行后立即验证**：重新读目标文件/目录，确认存在且内容符合预期；
   不能只凭命令退出码或无输出就宣布成功。

### 1.7 构建报错先分清是谁弄坏的

`./gradlew` 报错时，第一件事是判断这些错误**是否出自本轮改动**：用 `git status` / `git diff`
核对报错文件在不在本轮修改范围内。

- **不在范围内**的报错（用户并行编辑、另一条未完成的 WIP、他人提交）→ **报告，不修**：
  给出文件、行号与缺失符号，由用户决定补齐还是回退。
- 不得为了让构建变绿而删除文件、回滚文件、注释掉引用——那是在掩盖问题（违反 §1.4 §1.5）。
- 只有确认是本轮引入的错误，才修，并且只改出事的那一处。

---

## 2. 仓库结构与依赖方向（硬约束）

### 2.1 九个模块（以本节为准）

```
:app            Android 应用层：UI / 工具实现 / Agent 编排 / 浏览器 / 微信 / 浮窗
:data           本地持久化：LocalStore + JSONL 后端 + 会话事件日志
:core           会话模型、提示词组合、技能仓库（不依赖 Android UI）
:llm            LLM 后端与协议适配（DeepSeek 逆向 / OpenAI 兼容 / Web 自动化）
:tool-compiler  工具编译器（纯 Kotlin/JVM，无 Android 依赖，可桌面直接跑测试）
:mcp-bridge     MCP 双向：本地工具发射（Server）+ 远程工具接收（Client）
:litert         本地模型后端（LiteRT-LM，native 库，minSdk 单独抬到 26）
:mnn            本地模型后端（MNN，native 库；与 :litert 同层，由 :app 注入配置）
:embed          端侧文本嵌入（ONNX Runtime + bge-small-zh，native 库；记忆库的语义向量通道）
```

### 2.2 依赖方向

```
:app ──→ :data ──→ :core ──→ :tool-compiler
  │                   ↑
  ├──→ :llm ──────────┘
  ├──→ :mcp-bridge ──→ :tool-compiler
  ├──→ :litert ──→ :llm ──→ :core
  ├──→ :mnn ──→ :llm ──→ :core
  └──→ :embed（独立：不依赖任何业务模块，只用 ONNX Runtime）
```

**禁止反向依赖**。特别地：
- `:core` 不得 import `:app` 或 `:llm` 的任何东西
- `:llm` 不得 import `:app` / `:litert` / `:mnn` / `:embed`（本地推理后端只由 app 层注入配置）
- `:embed` 保持零业务依赖：它是「给我模型文件就能算向量」的纯推理模块，换/删都不牵动别处
- `:tool-compiler` 不得 import Android SDK（这是它能桌面跑测试的前提）

### 2.3 已知的平台约束

- `:litert` 的 `minSdk = 26`，其余模块 `24`。改 `:app` 的 minSdk 或给 litert 加依赖前，先确认 manifest 合并不会出问题。
- 编译/目标 SDK：`compileSdk = 36`，`targetSdk = 36`。若需降到 targetSdk 28 以支持无 root 跑 PRoot，
  该重打包流程**目前没有成文文档**（原 `docs/REPACK_TARGETSDK28.md` 不在仓库里），需自行摸索。
- 只打 `arm64-v8a`（`abiFilters`），不要引入需要其他 ABI 的 native 依赖
- 单次构建超时 30 分钟（CI `timeout-minutes: 30`）

---

## 3. 常用命令

```bash
# 构建 Debug APK
./gradlew assembleDebug

# 单元测试
./gradlew test

# 静态门（CI 第一步，秒级，先于编译跑）
python3 scripts/kotlin_sanity_check.py --all
python3 scripts/architecture_check.py        # 依赖方向硬门
```

CI（`.github/workflows/build.yml`）在 push 到 main 时：
1. Kotlin sanity check
2. Architecture check
3. `:core` / `:data` 单元测试（子 Agent 接缝的契约测试都在这里，见 §4.12）
4. `assembleDebug`
5. 发布到本仓库 `latest-build` 预发布
6. 发布到 `Aasdqwe1/agent-toolbox` 的 `kotlin-latest-build`

**本地改动提交前，至少跑一遍 sanity check。**

---

## 4. 不许动的东西（契约）

### 4.1 工具调用协议
**三套协议解析层都认**，提示词层只决定「教模型用哪套」：
- **中文四行（LINE 档现协议）**：四个标签 `这是调用` / `轮次` / `数据` / `作用` **各自独占一行**，
  值写在标签下一行、靠下一个标签收束；`数据` 段是**一个完整参数 JSON 对象**（按 JSON 规则转义），
  `轮次` 可空可无、`作用` 可选且不进 JSON。解析与剥离共用 `cnLineProtocol.kt` 的
  `splitCnSections()` 同一套段边界，杜绝「执行了却没剥掉 / 剥掉了却没执行」的前后端漂移。
- **XML**：`DSML invoke` / `parameter` 标签（竖线为全角 U+FF5C，标签之间原样保留）
- **JSON**：`{"name":...,"arguments":{...}}` 一个对象或对象数组，值按 JSON 规则转义

> **旧行式协议（`tool_call: 名字` + `id:` + `参数名: 值` + `<<< >>>` 定界块）已彻底弃用**：
> 不再教、不再生成、不再解析、不留兼容 fallback。根因：DeepSeek 对**助手回复**做 Markdown 渲染，
> 独占一行的 `>>>` 恰是三层块引用前缀（`> > >`），行首 `>` 被吃掉后整行消失；Xposed 读屏读的是
> 渲染后语义树文本，闭合行拿不到，块循环一路吃到段尾。新协议行首全是普通中文 / JSON 字符，
> 不含任何 Markdown 行级特殊字符，也不需要闭合定界符。
>
> 保留的只是**槽位**：`ToolProtocolStyle.LINE` 枚举值与设置字符串 `"line"`（持久化兼容）；
> 以及 `tool_result: <id> <<< ... >>>` **工具结果回执**（`messages.kt` 的 `lineResult` /
> `parseLineResults`）——它由主 App 写进用户消息、供历史回放，不经过助手 Markdown 渲染，
> 不是调用协议语法。公开入口名 `parseToolCallLineProtocol` / `stripLineProtocolCalls` 也保留为
> 薄委托，避免牵动多处接线。

分发：`llm/deepseek/DeepSeekApi.parseToolCallFromText` 按 **XML → JSON → 简化标签 → 中文四行**
依次尝试，四处都不命中才算「无工具调用」。会话级风格由 `ChatBridge.protocolStyleFor(sid)` 给三态，
**不能用布尔**（`protocolStyleXml` 放不下第三套口径）。

改动点：`core/prompt/SystemPromptComposer.kt` 的 `lineProtocolGuide()` / `xmlProtocolGuide()` /
`jsonProtocolGuide()`；PTC 专用指南在 `core/prompt/PtcPresentation.kt`；解析与剥离在 `tool-compiler`
的 `cnLineProtocol.kt` / `xmlProtocol.kt` / `jsonProtocol.kt`（`args.kt` 的
`parseToolCallLineProtocol`、`lineProtocol.kt` 的 `stripLineProtocolCalls` 是薄委托）；
结果回传在 `tool-compiler/.../messages.kt`（`lineResult` / `xmlResult` / `jsonResult`，必须与当轮教的那套对称）。
测试：`tool-compiler/src/test/.../LineProtocolStripTest.kt`、`ToolArgsTest.kt`、
`LineProtocolBlockIsolationTest.kt`（中文四行）、`XmlProtocolTest.kt`（XML）、`JsonProtocolTest.kt`（JSON）。

**JSON 特有的一条**：它没有「调用专用前缀」，判据必须同时要求 `name`（非空字符串）与
`arguments`（对象）两个键 —— 放宽会把模型给用户看的普通 JSON 当调用执行。

**PTC 下的协议风格**：与主链路一致，`ChatBridge.currentPtcStyle(sid)` 由 `protocolStyleFor(sid)` 得出，
`PtcProtocolStyle` 有 `LINE` / `XML` / `JSON` **三态**（`PtcPresentation.kt`）。
子 Agent（`AgentOrchestrator`）按**后端**分支：OpenAI 走原生 function calling，其余走中文四行文本协议。
（本节此前写「JSON 在 PTC 下按行式呈现」，那是残留描述 —— JSON 分支早已完整实现。）

**注意**：PTC 模式下**不能**注入通用协议指南 —— 它的示例是直调工具，而 PTC_ONLY_RULE 禁止直调，
会造成「示例教 A、约束禁 A」的自相矛盾。这是踩过的坑。

**工具回执的方言按后端定（不是只看会话协议风格）**：`Toolbox.dispatchStyle` 决定「工具调用修复」
回执（`ToolRepair`）用哪套方言渲染。原生 function calling 后端（OpenAI 兼容 / LiteRT / MNN）的
arguments 是 **JSON 对象**，正文协议口径（旧行式曾教「必须用 content <<< … >>> 定界块包裹」，
现中文四行教「把参数写进「数据」标签的 JSON 对象」）对它都是**反向指导** ——
模型照着改只会再错一次（真机事故：OpenAI 会话里回执教旧行式定界块）。

判据收口在 `core/prompt/ToolDialect.kt` 的 `toolRepairDialect(backend, sessionStyle)`：
- 文本协议后端（DeepSeek 逆向 / Web 自动化）→ 按会话协议风格（line / xml / json）走；
- 原生 function calling 后端 → 恒为 `ToolProtocolStyle.FUNCTION_CALLING`（该方言没有 name/arguments 信封，
  签名形态是 `edit_file(path: string!, ...)`）。

方言装在工具箱上的是**解析器**（`Toolbox.dispatchStyleProvider`）而不是快照 —— 后端可被用户随时切换，
快照会过期。接线点：`SessionToolboxes.applyStyle`（会话桶）+ `SessionToolboxes.bind(runtime) { auth.getBackend() }`
（组合根注入后端读取器）。

**直调拒绝文案同理**：`ptcDirectCallRejectionFor(name, backend, style)` 按后端分派 —— 原生后端给
「发起 run_code 的原生 function call」的指引，给正文协议样例等于教模型写正文（原生后端不解析正文文本）。

### 4.2 PTC 的段序契约
DeepSeek 路径 `ptcProtocolSections(ptc)` 的顺序是契约：**硬约束 → 协议指南 → 程序内工具 SDK**（3 段）。

OpenAI 路径**刻意不同**：`ptcProtocolSectionsForOpenAI(ptc)` 只有 **2 段**（硬约束 + SDK），
**不含协议指南**。理由（`PtcPresentation.kt` 的 KDoc 写明）：原生 function calling 下同时注入
正文协议指南会让模型偶发手写正文调用，与 native tools 声明自相矛盾。

**不要把它们合并成一个函数** —— 两条路径的「指南」语义本就不同（一个是文本协议、一个是原生 schema）。
本节此前写「两个后端必须走同一个函数」，与实现相反。

### 4.3 预设语义
`app/src/main/assets/presets/` 目录下的 .json 字段含义：
- `ptc: true` — 只暴露 `run_code`，其余工具经 SDK 调用
- `complete: true` — **不**追加 Agent.md（identity）/ 待办 / 操作记录；`false` 反而全量注入。
  判据收口在 `SystemPromptComposer.promptSectionFlags`（不再在两条组包路径里各写一份
  `if (!override.complete)`）。（本行此前写反过，代码与 `Preset.complete` 的 KDoc 一直是对的。）
- `allowedTools` **非空即视为白名单**（技能清单的注入条件依赖它）。
  注意 `restricted` **不是 JSON 字段** —— `Preset` 里没有它，白名单由派生属性
  `Preset.isRestricted = allowedTools.isNotEmpty()` 决定。往预设 JSON 里写 `"restricted": true` 会被静默忽略。
- `protocolStyle` — `line` / `xml` / `json`。**与预设正交**：设置页的用户偏好优先，
  预设声明只作为「跟随预设」时的取值来源；`minimal.json` 默认 `line`，不再锁 XML。
  解析层按 XML → JSON → 简化标签 → 中文四行四套全认，本字段只决定提示词教模型用哪套。
- `bare: true` — 极简模式硬开关：system 只允许「系统提示词 + 协议指南 + 工具清单」，
  **硬屏蔽** Agent.md / 技能清单 / MCP 清单。与 `complete` / `allowedTools` 正交：
  MCP 清单此前只靠 provider 自觉返回空串（软屏蔽），`bare` 给它一条可验证的硬边界。
  该开关只影响提示词组包，**不**削减 tools 清单本身；判据同样在 `promptSectionFlags`。

`systemPromptOverride` 非空时**整体替换**默认模板（不是追加）。极简模式靠这个把长提示词砍掉。

**自定义人设（全局，与预设正交）**：设置页「自定义人设」的两张多行文本框写进 `AuthPrefs`
（`custom_system_prompt` / `custom_agent_md`，随配置导入导出），启动时由
`PresetRuntime.bootstrap` 灌进 `PresetPromptOverride.setCustomPrompts`，组包时随 `Snapshot` 下发。
优先级：预设 `systemPromptOverride` > 设置页自定义 > `assets/system_prompt.txt`；
Agent.md 同理（自定义 > `assets/Agent.md`），但 **bare 预设根本不读 Agent.md**。
文本原样保存（不 trim），留空即回退内置模板；core 不依赖 Android，故由 app 层同步，
不要让 composer 自己读 SharedPreferences。已 seed 的 system 消息要新建会话 / 重新生成才更新。

### 4.4 会话 ID 空间
`ChatBridge` 里有本地 ID ↔ 服务端 ID 的映射（`MessageIdSpace`、`idOffsetFor`、`toLocalId` / `toRawId`）。
DeepSeek 逆向有服务端消息树，OpenAI 无状态 —— **两套 ID 体系必须共存**。
动这块前先想清楚：哪个后端会走这条路径？另一个后端会不会因此错位？

### 4.5 工具定义方式
用 `tool("name") { ... }` DSL（`tool-compiler` 模块），不要手写 JSON Schema。
编译产物有两份：`toOpenAi()` 与 `toMcp()`，都要保持可用。

### 4.6 PTC 的 `const` 归一化（Rhino 缺陷绕行）

`run_code` 的用户代码在送进 Rhino 前会过一遍 `PtcSourceNormalizer`：函数作用域内的 `const`
声明被**等长**改写为 `let`（`const` → `let␣␣`，行号列号不变）。

来由：Rhino 只实现了部分 ES6 块级作用域——同一函数作用域被再次进入时 `const` 绑定**不刷新值**，
于是循环体里的 `const` 三次迭代都取到第一次的值（静默数据错误）；`for (const x of arr)`
更是直接语法错误。实测 Rhino 的 `const` 赋值本来就不抛 TypeError，改成 `let` 不损失任何实际语义。

**别改回去**（三条约束都在 `PtcSourceNormalizer` 里）：字符串/模板串/注释/正则里的 `const` 不能动；
`obj.const`、`.const`、`{ const: 1 }` 不能动；替换必须等长，否则语法错误提示的行号会错位。

### 4.7 子 Agent 遥测口径

子 Agent 结算通知的末尾会附一行统计：`—— 子Agent 统计：N 轮 · M 次工具调用 · X.Xs · T tokens`。

- 口径由 `createSettlementMessage()` 单点产出（照抄 deepseek-harness 的通知组装，
  遥测是我们加的扩展字段 `SubagentResult.telemetry`——上游那四个字段一个没动）。
  新增统计项只改这一个函数。
- **usage 未知（上游没返回）时整项省略，不报 0**。把「未知」写成 0 会让主控推出
  「这次委派几乎没花钱」，结论正好相反。
- 耗时在 `finishDisposal` 的 `finally` 里统一回填：成功/失败/超时/取消四条路径都经过它，
  在分支里各写一份必然漏掉超时那条。

### 4.8 待办注入的快照约定

推进模式的待办 markdown **每轮只在发送路径读一次盘**（挂起上下文里 `withContext(Dispatchers.IO)`），
结果写进 `ChatBridge.todoMarkdownSnapshot`；OpenAI 易失段 [buildOpenAIVolatileContent] 只读这份快照。

为什么不在易失段里现读：它在 `seedOpenAIMessages` 的调用链上，而 `setHistory` 是 **JS 桥同步 API**，
不能改成 suspend——于是「打开会话 / 重新生成 / 编辑重发」每次都会同步读一遍磁盘。
把两函数挂起化会外溢到 JS 桥，所以选快照而不是挂起化。快照缺失（进程内还没发过任何消息就点重新生成）
会记一条 `OPENAI` 日志，不静默注入空段。

### 4.9 前缀缓存断点（cache_control）

断点**只是打点**，是否真的发出去由 `LLMConfig.promptCacheEnabled` 把守（null = 跟随全局开关
`AuthPrefs.isPromptCacheEnabled()`，默认关——盲发给不支持的网关会拿到 400 `invalid_request_error`）。

发出去之前**必须收敛**：`OpenAIClient.buildMessagesJson` 先调
`llm/CacheBreakpoints.kt` 的 `convergeCacheBreakpoints()`——只保留 system 段上的标记，
清掉非 system 消息上的标记。原因：消息缓冲是长驻内存对象、每轮都在追加，「打上就留着」
会让过期断点逐轮积攒，上游按错误边界缓存/计费且从日志里几乎看不出来。
规则与取舍写在 `CacheBreakpoints.kt` 的 KDoc 里，改动前先读。

打点位置：ChatBridge 三处（稳定 system / 易变 system）+ AgentOrchestrator 两处（子 Agent 的
system 段）。子 Agent 的 system 逐轮基本不变，同样是可缓存前缀。

### 4.9.1 易变段**只追加变化段**（不移动、不就地改写）

易变段（记忆索引 / 团队说明 / 工作区指令 / 插件段 / 队友进度…）由
`ChatBridge.syncVolatileSection`（`rewriteVolatileInPlace` 只是别名入口）维护：
**内容没变就一个字都不动；哪个段变了，就把那一段追加到缓冲当前末尾**
（`VolatileSlotReinsert.safeInsertIndex` 避开 assistant(toolCalls) 与 tool 之间），
**旧消息留在原地**（字节不变，前缀缓存继续命中）。**绝不允许**把旧易变段摘掉再挪到末尾，
也不允许像早期实现那样固定在下标 1 原地替换 —— 真机 oa-df43cc5a seq 3486→3487
（插件段 23207 字把 msg[1] 整条换掉）命中 39936 → 9472，一轮白付 48000 token。

**代价与缓解**：旧副本会留在上下文里（被前缀缓存命中，但占窗口/仍计费）。因此：
- 高频长段（长期记忆索引、队友实时进度）变化时，`renderVolatileParts` 优先走
  `VolatileDelta.render` 的**行级增量**（只发新增/删除的变化行）；首次出现、变化过大、
  顺序重排时回退整段；
- 整段压缩会统一清掉历史里的旧 system 消息，下一轮从空快照重建（`sentVolatileParts.clear()`），
  此时才发整段；
- 禁止每轮重发未变化的整份易变段（sent 快照按段名比对）。

契约：`app/src/test/.../ChatBridgeVolatileTailTest`（源码断言，因为破坏了没有任何功能症状）；
行级增量的纯逻辑测试在 `core/src/test/.../prompt/VolatileDeltaTest`。

验收口径：连续两次请求后，全量 messages 里**有且只有**目标消息带 marker（`CacheBreakpointsTest`）。
真机侧看看板 `cached_tokens` 是否稳定非零——非零才说明上游真认这个字段。

### 4.10 microcompact（tool result 外置）

`compaction/Microcompact.kt` 是硬截断之前的**轻量一级**：压力型触发（≥ 90% 窗口 + 2000 token 缓冲）时，
把「正文里还能找到 spill 定位符」的旧 tool 结果换成一行占位。

> 阈值口径（2026-11 起）：`ToolResultSpill` 只有**两档**，边界 `PREVIEW_AFTER_BYTES = 512 KiB`。
> `≤ 512 KiB` 原样内联且**不落盘**（因此没有定位符，microcompact 不会碰它）；
> `> 512 KiB` 才落盘并改成「头/尾预览（8 KiB）+ 定位符」，这一档才是 microcompact 的输入。
> 历史上的「> 8 KiB 就外置」已废弃——那会让普通 read_file 结果被迫多跑一轮取回。

```
<tool>read_file</tool> [结果已外置: 原 12345 字符 → spill/s1/call_1.txt]
```

与 `pruneToolResults` 的分工必须记住：**截断丢信息**（头 4096 + 尾 1024），**外置不丢**
（占位符里有工具名 / 原始大小 / 定位符，模型可 `read_file` 取回）。所以调用顺序是
microcompact → prune → 摘要压缩，**不要调换**。

三条硬约束：
1. 只改 provider 可见投影（`st.openAIMessages`），transcript / session 存储不动；
2. 不产生 CompactBoundary，不写摘要检查点；
3. **没有 spill 定位符的 tool 结果绝不外置**——占位符必须能指回完整内容，否则等于丢数据。

最近 5 条 tool 结果保持原样（模型正在基于它们工作）；省下的 token 少于 256 就放弃（防抖动）。
观测：日志 tag `MICROCOMPACT`，含外置条数与前后 token。

### 4.11 签名配置
`app/build.gradle.kts` 里 `signingConfigs.debug` 指向**提交进仓库的** `ci-debug.keystore`。
这是为了让 CI 每次用同一个 key，用户能覆盖安装。**不要**改成 runner 自动生成的 debug key。

---

## 4.12 子 Agent 编排（照抄 deepseek-harness）

子 Agent 的编排层是**整体移植**的上游实现，基线 commit `687f282e86`。
逐文件溯源表见 [docs/dsh-subagent-port.md](docs/dsh-subagent-port.md) —— **那份表是「照抄」是否完成的唯一判据**。

**模块落位（依赖方向不得破）**：

~~~
:core …/core/session/       事件信封、封闭类型表、崩溃尾巴修复、持久 inbox、投影、冷读、端口
:core …/core/subagent/      接缝：types/descriptor/catalog/projection/depth/activation/lifecycle/
                            continuation-messages/structured/out-of-process/list-children/archive-admission
:core …/core/subagent/tool/ 模型可见工具面
:data …/data/subagent/      子会话日志的落盘与冷读（独立格式，主会话日志零改动）
:app  …/agent/subagent/     provider（spawn/fork）、工厂适配、生命周期桥
~~~

**七处不得不改**（详见溯源表 §6）：Cordis 服务容器 → 构造器注入；
`ctx.agents.create/resume` → `SubagentAgentFactory`；zod → `@Serializable` + 手写严格校验；
`AbortSignal` → `Job`；`WeakSet` → `WeakReference`；`randomUUID` → `java.util.UUID`；React UI → 既有事件总线。

**本仓增量，必须保留**（详见溯源表 §7）：`statsFooter` 遥测、`QUEUE_TIMEOUT`/`SKIPPED` 终态、
并发**排队**而非拒绝、`maxRounds` + `timeoutMs` 墙钟、`agent_progress`、`agent_workflow`、
`agent_complete`/`agent_progress` 子侧工具、`ChildMode.UNKNOWN` 降级。

**⚠️ `AgentType` 分类 + `permissionCeiling` 已于本次下线**（此前列在「必须保留」里，现推翻）：
子 Agent 不再有预先定义的角色——委派时不选 `agent_type`，它直接跑主 Agent 的全套：
同一份身份提示词（`SystemPromptComposer.identityBlock`）、同一份工具面（`toolbox.all()`）、
无白名单削减、无权限天花板。三处冗余（权限分歧 / 提示词分歧 / 工具白名单）一并消失。
活证据：此前「委派 Agent 打印你好」跑出来的是 Explore Agent，它想调 `run_bash` 被白名单拒，
只能改用 `run_code` 忙等待——子 Agent 就是主 Agent 的残缺副本。
剩下的影响面闸门只有一道：**会话预设的 `allowedTools`**（用户自己授权的那道）。

**契约**：

- **执行体不改**：子 Agent 的 LLM 循环仍在 `AgentOrchestrator.runAgentInner`；
  `runSubagentLoop` 只是新增的适配入口（登录检查 + 当前任务登记）。别把新接缝的逻辑塞进执行体。
- **子会话日志是恢复的唯一依据**：`subagent/descriptor` 必须落在子会话第一条事件、第一次请求之前。
- **崩溃日志冷读必配平**：`openTurnClosers` 补出来的合成事件只在内存里，**永不回写**。
- **清理失败不抹掉已捕获的结果**：结算通知带的是真实结果，只有生命周期边与 result promise 变成 error。
- **封闭事件类型表**（`KnownEventTypes`）按本仓实际写集定义；新增事件类型必须同时改它，否则写出来读不回来。
- **工具面已切换**：`subagent` / `interrupt_agent` / `agent_status` / `list_agents` / `send_message`，
  子 Agent 身份是 `subagent_id`（String），不再是 `task_id`（Int）。
  **新旧同名工具绝不并存**。
- **工具面不再有「选类型」的入口**：`subagent` 没有 `agent_type` 参数，`list_subagent_types` /
  `list_agent_types` 已删除（`agent_workflow` 的步骤也没有 `agent_type`）。
  契约测试钉在 `core/src/test/.../tool/SubagentToolSurfaceTest.kt`。
- **思考「开不开」与「多猛」是两件事，必须分开看**：
  - 开不开 = `AgentOrchestrator.followMainThinking`：先读内存态 `lastThinkingEnabled`，
    取不到再回落**磁盘** `ChatSession.thinkingEnabled`（后台/渠道发起的子 Agent 没有会话态，
    只读内存会让「主会话开着思考、子 Agent 无脑干活」且查不出原因）；
  - 多猛 = `followMainReasoningEffort` → `resolveChildReasoningEffort`（纯函数，
    `app/src/test/.../ChildLlmRouteTest.kt` 钉住优先级：显式点名 > 换模型后新模型档案的档位 >
    父窗口档案 > 全局默认）；
  - 档位经 `ChildLlmRoute.reasoningEffort` 一路带到 `LLMConfig.reasoningEffortOverride`，
    由 `OpenAIClient.effectiveReasoningEffort` 落到 `ReasoningEffort.plan`；
  - **别在任一段落手写档位表**：归一化归 `ReasoningEffort.normalizeStored`（:llm 单一事实源），
    工具层 `EFFORT_LEVELS` 只负责拒绝非法入参；
  - 历史事故：档位曾在 `OrchestratorAgentFactory.buildTask` 折路由时被整个丢掉（只折了 model / maxTokens），
    表现是「模型写了 reasoning_effort，出站仍按全局 high 跑」。
- **采样与额度参数一律跟父窗口档案**：`temperature` / `maxOutput` / `contextWindow` / `maxInput`
  都取自 `profileOfParent(parentSessionId)`，取不到才回落全局 active 档案。
  只读全局值时，父窗口换了供应商就会出现「按 A 家窗口算压缩阈值、请求打到 B 家」，
  压缩触发点整体偏移，而日志里看不出任何异常。
- **子 Agent 的自报名只有 `label`**（委派时模型自取），没有类型名、没有角色。
  `AgentTask.displayName()` 是它在日志、结算通知与 UI 里的**唯一**读法 —— 别再给它造第二套名字。

### 4.13 消息树：纯逻辑与截断回滚（OpenAI 兼容后端）

- **判定逻辑在 `:core` 的 `LocalMessageTree`，不要在 ChatBridge 里就地写**：追加 / 定稿 /
  截断 / 删除 / 补 id / 计数器同步全是纯函数，ChatBridge 只负责加锁、推进计数器与落盘。
  改之前先读它的 KDoc，两条契约都出过真实 bug：
  1. **「覆盖旧回复」只属于 DeepSeek 逆向**（服务端保留旧分支，本地线性日志只留最新一版）。
     OpenAI 后端的「重新生成」已把锚点连同其后**全删**；再允许覆盖会在 PTC 工具轮里把
     「工具卡片」（同样是非 user 消息）当成旧回复顶掉、复用它的 id，还整盘写回磁盘。
  2. **补 id 只补缺失、不改已有 `parentId`**。旧实现无条件改写成「前一条的 id」，磁盘上
     真实存在的分叉会在每次打开会话时被拉平成一条链，并且被写回磁盘。
  另：`setHistory` 里必须**先 `syncLocalIdSeq` 再 `backfillLocalIds`**，否则混合历史
  （部分带 id、部分不带）新分配的 id 会与已有 id 撞车，按 id 定位的重新生成 / 删除会打错人。
- **截断必须「落盘 + 可回滚」**（三步成套，缺一即出 bug）：
  1. `rememberTruncateRollback` —— 截断当场 `rebuildMessages` 落盘**并**记下截断前的快照。
     只改内存 → append-only 日志冷启动会把旧分支读回来，模型一次看到同一提问的两份回答。
  2. 成功定稿 / 用户主动停止 → `clearTruncateRollback`（**不回滚**：半截前缀已落盘）。
  3. 失败（error / 准备期失败 / 准备期被停止）→ `rollbackTruncateIfAny`：恢复快照 +
     重建无状态缓冲 + 发 `history_reset`，前端据此整体重放。
     不回滚 → 前端已把旧气泡标 dead 并从 DOM 删除，「重新生成」失败一次就永久丢掉原回复。
     同步收尾路径（`onSendFailed` / `abortBeforeStream`）走 `rollbackTruncateAsync`，
     不要就地 suspend：调用方协程通常已被取消。
  4. **回滚点必须落盘**（`LocalStore.saveTruncateRollback` / `loadTruncateRollback`）：
     截断已落盘，回滚点只在内存的话，进程被杀 / 崩溃后原回复就**永久消失**（磁盘上
     已是截断后的历史）。落盘后 `setHistory` 加载会话时读回滚点，把这一轮恢复到截断前的
     状态（那一轮什么都没产出）。定稿与回滚消费后都要删掉这个文件。
- **回滚与「停止定稿」互斥**：准备期被停止（`abortBeforeStream`）时要么回滚、要么定稿，不能并发。
  `finalizeStoppedPrefix` 会 `clearTruncateRollback`；两条协程并发时定稿先跑就把回滚点清空 →
  回滚取不到快照直接放弃，而截断已落盘 → 原回复永久丢失（上面第 3 条被绕过）。
- **回滚要连工具调用台账一起恢复**（`consumedToolCallIds`）：截断时台账被清空，不恢复的话
  旧工具调用 id 重新变成「未消费」→ 同一 id 的工具调用可能被重复执行（有副作用的工具会
  重复写盘 / 删文件）。
- **覆盖目标必须排除工具卡片**：`finalizeAssistant` 的覆盖对象只能是「助手正文」消息。
  PTC 工具轮里最后一条非 user 消息正是工具卡片，覆盖它会顶掉工具卡片、复用它的 id，
  工具记录随之从历史与落盘日志里一并消失。
- **编辑重发的本地截断点按 `messageId` 定位**（OpenAI / DeepSeek 同一套规则）：
  取「最后一条 user 消息」会让编辑**中间**某条提问时旧提问残留（落在截断点之前），
  而改后提问又追加到末尾 → 历史里同一问题出现两次、父链错位。
- **两个前端要么都改，要么都别改**：`chat.html` 与 `chat_desktop.html` 的共享函数体逐字节
  一致由 `HtmlAssetParityTest` 把关（改一侧忘另一侧会立刻红）。分支态持久化
  （`persistBranchState` / `restoreBranchState`）与分页断链守卫此前**只在手机端有**——
  桌面端甚至调用了从未定义的 `restoreBranchState()`，把 onHistory 后半段整个吃掉。新增这类
  「跨端共享」逻辑前，先问一句「另一端有没有」。

### 4.14 会话导入导出 / 手动压缩 / 文件版本历史（2026-10 新增）

- **导出 / 导入**：会话列表**长按菜单**里有「导出」；**长按「+」新建按钮**是「导入」。
  格式由 `:core` 的 `SessionMarkdown` 定义（**可逆**：导出能再导入回来），编解码是纯逻辑、
  有单测（`SessionMarkdownTest`）。落盘在应用专属外部目录 `files/exports/`，并复制一份到剪贴板。
  - 正文里的 `<!--@` / `<!--#` 会被**转义**（`<!--&@` / `<!--&#`），否则用户让模型输出整行
    `<!--@assistant-->` 就会把一条消息劈成两半。已知边界：原文含 `<!--&@` 时解码后会变成 `<!--@`
    （转义不是完全双射），这是刻意取舍。
  - 导入**只支持 OpenAI 兼容后端**：DeepSeek 的会话上下文在服务端，本地 Markdown 没有服务端 id，
    导进来的是没有父节点的孤儿消息，续聊会直接开新分支。
  - **「可逆」= 消息 id / parentId / 工具调用 id 都要进文件**：每个块带 `<!--#id-->` /
    `<!--#parent-->`（工具块另带 `<!--#callid-->`）。丢掉它们，导入的会话只剩一条线性链
    （同一提问下的多条回复被拉平成兄弟，「重新生成 / 编辑中间那条」定位不到锚点），且续聊请求里
    `tool_calls[].id` 与 `tool_call_id` 全空 → 上游按非法 tool_call id 拒绝整个请求。
    标题 / 会话 id 里的换行要单行化（`sanitizeHeader`），否则含换行的标题会被切出一条假消息。
- **手动压缩**：前端 `/compress` 指令 → `ChatBridge.manualCompact` → `compactOpenAIIfNeeded(force = true)`，
  与自动压缩**同一条路径**，只改 provider 可见投影。DeepSeek 明确拒绝（它的压缩是 session rotation，
  语义不是「压一压」）。结果走独立的 `compact_result` 事件——**不要**复用 error / 流终态，
  那两条会复位按钮并清 pending 状态。
- **文件版本历史**：`EditHistory` 现在**落盘**（`filesDir/EditHistory/<key 哈希>/`），跨重启可用；
  每条快照带「当时文件是否存在」（新建的文件撤销时应当**删除**，不是写回空串）。
  新增 `file_history` 工具：列版本 / 恢复到指定版本（`restore=N`，1 = 最近一次修改前）。
  `delete_file` 与 `move_file` 也补了快照（此前它们**根本不可撤销**）。
  单份快照上限 2MB，超限不记（record 返回 false），主操作照常继续。

### 4.15 工具开关的分层默认（2026-10 新增）

- `ToolPrefs.isEnabled` 的取值优先级：**用户显式设置 > 分组默认 > 全部开启**。
  以前是「没保存过 = 全开」，导致「给某些组定个更合理的默认」无处落脚——直接改默认值会
  **覆盖用户已有偏好**。分层后，新增默认只影响**从未设置过**的工具，老配置原样保留。
- `ToolGroups.DEFAULT_OFF_GROUPS` 目前含：
  - `example`（教学示例：计算器 / 时间 / 字符串长度）——纯玩具，对模型无实用价值；
    **http_request 与 web_search 不在其列**：它们是真能力（OpenAI 兼容后端没有服务端搜索，
    `web_search` 是唯一联网途径），默认关掉是净损失。
  - `browser_adv`（浏览器原子动作，默认只留核心几个：act / screenshot / wait / console /
    extract / status / list_tabs）。保留 screenshot 与 wait 的理由：`browser_act` 只覆盖
    navigate/click/type/scroll/extract 五个动作——没截图就「看不懂界面」，没等待就会点空。
- **微信工具改名**：`openclaw_weixin_*` → `weixin_*`（12 个）。上游实现名「openclaw」不该出现在
  给模型看的工具名里。改名是破坏性的：**用户自建预设的 allowedTools 若写了旧名会失效**。
- **改名迁移要覆盖所有「按名字存偏好」的地方**：预设白名单（`Preset.allows` 走
  `ToolRenames.canonical`）**与**工具页的逐工具显式开关（`ToolPrefs`，key = 工具名）都要处理。
  只迁预设的话，用户在改名前显式关掉的工具会被静默重新打开（key 成了孤儿 → 落回组默认）。
  `ToolRenames.legacyNames` 提供「当前名 → 旧名候选」的反向列表（`ToolPrefs` 读旧 key 并补写新 key）。

### 4.16 「Agent 运行参数」的作用域（主会话 + 子会话 / 全后端 / 代码管控）

- **单一事实源**：`core/…/session/AgentRunLimits.kt` 的 `resolve()` / `verdict()` 是纯函数，
  把 `retry_max` / `retry_interval_sec` / `task_interval_sec` / `agent_max_rounds` /
  `agent_timeout_sec` 归一化成一份 `Limits`。`ChatBridge.agentRunLimits()`（主会话）与
  `AgentOrchestrator.refreshSettings()`（子会话）都读它，不再各写一份 `coerceIn` / 默认值。
- **约束的是运行时，不是提示词**：这组值由 `if` / `while` / `delay` 与会话级/子 Agent 级
  计数器硬性施加，**不注入 system prompt** 让模型自觉遵守。
- **主会话续聊闸门**：`ChatBridge.handleDone` 在每次工具续聊前判断「最大续聊轮数」，
  达上限就不再发下一次请求，并把上限提示并入本轮正文。**「超时时间」不再约束主会话**
  （墙钟总超时会误杀正在干活的 Agent）。
- **子 Agent 空闲超时（「超时时间」的唯一作用点）**：`AgentOrchestrator.runAgent` 内部
  维护 `idleSinceMs`，只在「连续输出正文且未调用任何工具」的空转期累计；每轮循环开头
  检查，工具执行完毕（`toolJobs.await` 之后）重置。正在执行工具的子 Agent 永不被误杀；
  外层不再用 `withTimeout` 包整段执行——墙钟总超时会算入工具耗时，违背「正在调用不算」。
- **任务间隔三路统一**：`task_interval_sec` 此前只有 `sendToolResultBatch`（DeepSeek）读，
  OpenAI / Web 两路不读。现在 `handleDone` 把 `Limits.taskIntervalMs` 传给三路续聊，
  统一由 `streamLLM(continuationDelayMs = …)` 在发请求前施加；首轮 / 外部端点传 0，不停顿。
- **文本协议后端的额外随机抖动**：`task_interval_sec` 在 DeepSeek 逆向 / Web 自动化后端
  会再叠加 `[0, 3s]` 的随机值（设 5s → 实际落在 5~8s，含 8s 上界），避免固定节奏被
  上游识别；判据复用 `usesTextToolProtocol(backend)`（与「协议风格」显隐、工具结果封装
  同一口径）。OpenAI 兼容 / LiteRT / MNN 仍是**固定**间隔。合并逻辑收口在
  `AgentRunLimits.continuationDelayMs`（纯函数，随机值由调用方注入以便单测），
  由 `ChatBridge.handleDone` 在分发三路续聊前算好，仍经 `streamLLM` 一次施加。
- **设置页常显**：`settings_card_agent.xml` 这组旋钮对**所有后端**（DEEPSEEK_REVERSE /
  OPENAI / WEB_AUTOMATION / LITERT / MNN）生效，与「当前后端是否注册了委派工具」无关，
  故 `SettingsFragment` 不再按 `AgentCapability.supportsSubagent` 隐藏标题与卡片。
  `agent_parallel` / `agent_max_concurrent` / `agent_max_depth` 仍只在子 Agent 编排里生效。
- 行为改动补测试：`core/src/test/kotlin/com/mcp/core/session/AgentRunLimitsTest.kt`。

### 4.17 Xposed 通道（官方 DeepSeek App 内直接使用，2026-11 新增）

适配基线：`com.deepseek.chat` **2.7.5 / versionCode 295**，业务类未混淆、界面为 Jetpack Compose。
模块**并入 `:app`**（同一 APK 带 `assets/xposed_init`），不是独立 module / 独立工程。

**跨进程边界是硬约束**：`DeepSeekHook` 跑在目标进程，拿不到主 App 的 Application、
SharedPreferences 与任何单例。模块侧只允许做三件事 —— 读屏（`ComposeTextReader`）、
写输入框（`DeepSeekInputDriver`）、经 `ContentProvider.call` 往返；协议解析、工具执行、
结果格式化、运行参数**全部**在主 App 的 `XposedChannelEngine`。两侧共用
`XposedChannelContract` 常量表，模块侧不得 import `:core` / `:llm` / 业务单例。

- **界面文本三级来源**：Compose 语义树（`AndroidComposeView.getSemanticsOwner()` →
  `SemanticsProperties.Text`）为主，View 树 TextView 兜底，`ModelTextCache`（hook
  `AssistantChatMessageContent` 反射 `AppBaseMessage.getContent()`）最后兜底。
  Compose 的 `Text` 不生成 `TextView`，抓不到就别硬改 `TextView.setText`。
- **协议与格式化同源**：解析走 `parseToolCallsForHost`（转发 `:llm` 的
  `parseToolCallFromText`，四套协议全认，见 §4.1）；结果按**会话协议风格三态**
  走 `ToolMessages.lineResults` / `xmlResults` / `jsonResults`（JSON 带工具名），
  与调用侧对称；首轮提示词由 `SystemPromptComposer.composeDeepSeek` 组包，
  自动带上协议指南、工具清单、自定义人设、`bare` 极简模式与白名单。
  **不锁死单一解析器 / 单一格式**，与 §4.3 的极简模式约定一致。
- **ACK 基线前移**：模块执行 `send` 后必须调 `METHOD_ACK` 回报「发送后的屏幕文本」。
  首轮文本里含协议指南示例（`这是调用` 标签之类），若基线停在发送前，
  下一段增量会把示例当真实调用执行 —— 这是必须保留的一步，不是可省的优化。
- **参数口径**：`runLimits()` 与 `ChatBridge.agentRunLimits()` 读同一组 key，
  `verdict()` 卡最大轮数 / 整体超时，`continuationDelayMs()` 施加间隔。
  本通道是文本工具协议（与 DeepSeek 逆向 / Web 自动化同口径），故
  **jitterEnabled 恒为 true**：设 5s 落在 5~8s，不因「后端枚举里没有 Xposed」漏掉抖动。
  工具执行失败按 `retry_max` / `retry_interval_sec` 重试。
- **发送链路**：Compose 按钮没有独立 View，主路是 hook
  `ChatPageInputCapability.executeInputAction` 学习用户真实点过的无状态 `InputAction`
  单例并复用；兜底 IME `IME_ACTION_SEND`、`onEditorAction`、回车键。
  用户手动发出第一个任务时模块正好学到该动作，随后工具结果走同一条链路。
- **开关**：`xposed_channel_enabled`（默认 true），设置页在「Agent 运行参数」卡片底部。
  `XposedBridgeProvider` 按调用 uid 包名白名单（`com.deepseek.chat` 或主 App 自己），
  不用 signature 权限（两 App 签名不同）。
- **版本升级**：类名随官方 App 变，`ComposeTextReader` / `DeepSeekInputDriver` 的所有
  反射与 hook 都用 `runCatching` 降级，失败必须退回下一级而不是打挂目标进程（§1.4）。
- 行为改动补测试：`app/src/test/java/com/mcp/xposed/XposedChannelProtocolTest.kt`
  （纯逻辑：屏幕文本增量、稳定判定、结果截断）。

## 5. 安全提示

### 5.1 git remote 里的凭据
如果 `.git/config` 里的 remote URL 带着 `github_pat_...` 明文，那是泄露风险。
正确做法：remote URL 不含凭据，凭据交给 credential helper。

### 5.2 不要把真实密钥写进仓库
`skill.json` 的 params 里如果有 token 类参数（如 github-actions 技能的 `token`），
**不要**在文档、示例、提交里填真实值。

---

## 6. 已知技术债 / 待决问题

| 项 | 说明 |
|---|---|
| `ChatBridge.kt` ≈ 528KB / 8946 行（2026-11-19 实测） | 单文件承载会话调度、ID 管理、压缩、流式、工具分发。拆分需谨慎，先确认没有跨函数的隐式状态耦合 |
| ~~子 Agent 编排缺持久化 / resume / 结构化遥测~~ | 已于 2026-10 解决：照抄 deepseek-harness 接缝（见 §4.12），子会话日志事件溯源落盘，冷恢复可跨进程续聊，遥测进结算通知 |
| 后台 bash 任务的等待线程一任务一条 | `BashTaskManager` 每个后台任务 new 一个线程（已改为守护线程）。任务数不受限，长期大量使用时线程数会线性增长；修法：共享调度器 + 上限，尚未做 |
| ~~README 模块数不符~~ | 已解决：README 补齐模块清单、结构树与文档入口表（2026-10 补上遗漏的 `:mnn`） |
| `app/com/mcp/` 顶层 79 个 kt 文件（2026-11-19 实测） | 部分可下沉到子包 |
| ~~无架构强制校验~~ | 已于 2026-09-21 解决：`scripts/architecture_check.py` 把 §2.2 变成 CI 硬门 |

---

## 7. 改代码时的固定动作

1. **先定位、再读原文**：不要凭印象改。读文件时记下校验值。
2. **最小修改**：只动该动的地方，不顺手重构、不加无关注释。
3. **同文件多处改动一次提交**（`multi_edit` 原子性：全部成功才写盘）。
4. **改完回读验证**。
5. **行为改动补测试**；测试放对应模块的 `src/test/`。
6. **提交信息**：`type(scope): 中文描述`，type 用 `feat` / `fix` / `chore` / `revert` / `refactor`。
   推翻既有设计时，在正文写清「为什么推翻」。
7. **子 Agent 交卷靠完成通知**（在后续轮次）：派完活就**结束本轮**，等通知到达再整合；
   **禁止 sleep 轮询** `list_agents` / `agent_status` 取结果 —— 轮询既拿不到结论，又白烧 token。
   同理，工具调用超时不等于失败：长活改用 `subagent` 逐个委派（逐个交卷、结果走通知）。

---

## 8. 文档地图

| 文档 | 内容 |
|---|---|
| `README.md` | 项目概览（模块清单以本文件 §2.1 为准） |
| `docs/plugin-refactor-plan.md` | 插件化重构方案 |
| `docs/dsh-purge-port-review.md` | dsh-purge 移植评审：四层拆开看哪些能搬、哪些不能，以及红队资产库插件的落地（`examples/plugins/dsh-purge-redteam`） |
| `docs/memory-neural-embedding.md` | 端侧神经嵌入（ONNX + bge-small-zh）：选型、体积账、三种后端、下载与降级策略 |
| `docs/memory-embedding-refactor.md` | 记忆检索重构：嵌入失败 404 的根因、单一出口判据、mem0 三路召回移植 |
| `docs/memory-design.md` | 记忆库调研与落地设计（为什么不用 sqlite-vec / ObjectBox、BM25+向量 RRF 混合召回、mind_* 工具面、注入策略） |
| `docs/dsh-subagent-port.md` | 子 Agent 编排的照抄溯源表（逐文件对照 + 七处改写 + 保留项） |
| `docs/harness-plugin-architecture-review.md` | 插件架构审查记录 |
| `docs/prefix-cache.md` | 上下文前缀缓存（OpenAI 兼容 / DeepSeek 后端同一套规则）：命中机制、本仓库为命中率做的四件事、cache_control 误解的纠正 |
| `docs/super-agent.md` | 调度台（Super Agent）落地：Router/Worker 白名单分离、并行、心跳主动性、外部入口 `/api/router/say`，以及明确没做的四件事 |
| `docs/thin-control-plane.md` | 薄控制平面 Agent 团队：风险分级、证据字段、独立评审 / 主控审核 / 人审可选、`team_say` 主动沟通事件 |
| `tool-compiler/README.md` | 工具编译器 API 详解 |
| `scripts/README.md` | 构建辅助脚本说明 |

> ⚠️ 本表已与磁盘逐条核对。历史上这里列过 7 份文档（`api-forward-design.md`、
> `BROWSER_TOOL_REVIEW.md`、`BROWSER_TOOL_ISSUES.md`、`RESEARCH_MCP_BROWSER_DEVTOOLS.md`、
> `litert-backend-design.md`、`oauth-connector-design.md`、`REPACK_TARGETSDK28.md`）与 `_research/`，
> **全部不存在于仓库**——从未进过版本库或已被删除。指向不存在的文档比不写更糟，故已移除。
> 新增条目前请先确认文件真的存在。
