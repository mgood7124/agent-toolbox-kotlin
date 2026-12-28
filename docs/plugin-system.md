# 插件系统（实际实现）

> 本文记录**代码里真实存在**的插件格式与生命周期。
> 早期设计稿 [`plugin-feasibility-and-design.md`](plugin-feasibility-and-design.md) 描述的是
> `plugin.json` v1；实际落地走的是「直接吃 dsh 分发包」的路线，两者字段不同，以本文为准。

> 三种已落地的能力：**新增工具**（`tools[]`）、**工具调用钩子**（`hooks[]`，见 §2.5）、
> **输入区面板**（`ui[]`，协议与教程见 [`plugin-ui-extension.md`](plugin-ui-extension.md)，
> 内含从零写面板的手把手示例与排查表）。

## 1. 一句话

插件 = **一个目录**。宿主只读它的清单与能力声明，工具执行仍走已有的三条通道
（PRoot 脚本 / 远程 MCP / 常量），不执行任何 Kotlin/JS 插件代码。

```
filesDir/plugins/<目录名>/
  package.json              # 必需（或至少 cordis.patch.yml）；dsh 包的 dsh.bundle.patch 指向补丁
  cordis.patch.yml          # 模块清单：insert / remove / replace、config、!!js 平台判定
  plugins/<模块id>.json      # 我们补的能力声明：这个模块提供哪些工具、怎么执行
  scripts/*.sh|*.py|*.js    # 脚本工具的实现
  skills/<name>/            # 原样的 skill 目录，交给 SkillManager 加载
  mcp.json                  # 声明要连接的 MCP 服务器
```

扫描顺序：用户目录优先于 APK 内置（`assets/plugins`），同名跳过；插件按目录名字典序加载，
保证冲突判定可复现。清单里的 `name` 才是插件 id，目录名只作展示——两者可以不同。

内置插件在启动时解包到 `filesDir/plugins/.builtin/<目录>`（版本没变则跳过），
之后与用户插件走完全相同的加载路径。只解包成虚拟路径是不够的：能力声明要按目录列举、
脚本要读成文件交给解释器，AssetManager 都做不到。

## 2. 能力声明

`plugins/*.json` 是 dsh 模块与宿主之间的**唯一契约**。dsh 的能力写死在 TS 里，
我们读不了，所以要求插件包（或模型）补这一层：

```json
{
  "target": { "id": "auto-review" },
  "tools": [
    {
      "name": "review_diff",
      "description": "审阅 diff",
      "parameters": {
        "diff":  { "type": "string", "required": true, "description": "统一 diff" },
        "level": { "type": "string", "enum": ["low", "high"] },
        "files": { "type": "array", "items": { "type": "string" } }
      },
      "impl": { "kind": "script", "interpreter": "bash", "entry": "scripts/review.sh", "timeout": 120 }
    }
  ]
}
```

`parameters` 与 dsh 的 `ParameterSchemaSpec` 逐字段对应：`type` / `required` / `description` /
`enum` / `items`。**`required` 缺省为 false**（可选），与 dsh 一致；宿主 DSL 的缺省是必填，
转换层已显式处理这一差异。

### 提供系统能力（`provides`，2026-11 新增）

上面 `tools[]` 是「给插件加功能」；`provides` 是「让插件**替换掉宿主的某个能力后端**」，
两者性质完全不同，后者影响面大得多。

```json
{
  "target": { "id": "fs-demo" },
  "provides": [
    { "key": "fs", "impl": { "kind": "script", "entry": "scripts/fs_bridge.py", "interpreter": "python3", "timeout": 30 } }
  ]
}
```

**能力键白名单**（`PluginCapabilityWhitelist`）：不是「已知键列表」，是**授权边界**。
每个键有两个独立开关，含义不同：

| 键 | 风险 | `enabled`（本版本能不能实现） | `requiresGrant`（要不要用户逐插件授权） |
|---|---|---|---|
| `fs` | HIGH | ✅ | ❌（启用插件即视为同意） |
| `shell` | CRITICAL | ✅ | ✅ |
| `subprocess` | CRITICAL | ✅ | ✅ |
| `llm` | CRITICAL | ✅ | ✅ |

四个键**全部可用**。对照 dsh：它的 `ctx.fs` / `ctx.shell` / `ctx.subprocess` / `ctx.llm`
同样是可替换接缝（`dsh-llm` 的 `LlmAdapter` 只有 `stream` 是抽象的、其余七个方法都有默认实现；
`dsh-subprocess` 明说「每组合一个提供方，加载第二个快速失败」）。


两种错误文案**必须分得开**，否则用户会走错路：

- `该能力键需要更高权限，当前版本不提供` —— 能力位不存在或未实现。看到它该去升级，不是去点同意。
- `该能力需要用户授权后才能启用` —— 能力有，但这个插件没被授权。看到它该回插件页重新启用并确认。

授权按插件存（`PluginProvidesGrant`，默认拒绝）：

- 在**启用确认弹窗**里授予，且只授予该插件**声明过**的需授权键（不会顺带放出它没声明的键）；
- **禁用保留**授权（只是暂时关掉，开回来不该重新问一遍）；
- **卸载清空**授权（重装是另一个来源，要重新征求同意）。

`shell` 为什么值得单独一道授权：fs 决定「文件读写走哪」，shell 决定「命令在哪执行」——
后者被接管意味着所有 `run_bash` / PTC 程序里的 bash 都交给插件处理。装上插件 ≠ 允许接管执行世界。

**RPC 契约**：每次调用独立起一次脚本（不留常驻进程，避免上一次的状态污染下一次）。

- 脚本按**文件路径**执行（`python3 '<插件路径>/scripts/x.py'`），不是 `-c` 传内容 ——
  脚本里的 `__file__` 必须成立，插件才能用 `os.path.dirname(__file__)` 定位自己的数据目录。
- 请求走 **stdin**：`{"call":"resolveTarget","path":"/x","cwd":"..."}`
- 答复取 **stdout**：`{"ok":true,"result":{"path":"/abs"}}`，或 `deny` / `none`，失败回 `{"ok":false,"error":"..."}`

**失败必须可见**：RPC 失败 / 超时 / 脚本不存在时，文件工具返回
「插件文件系统暂不可用: 原因」，**绝不静默回落到内置实现** ——
否则用户以为在用插件，实际访问的是本地路径。

`shell` 的 RPC 与 `fs` 同形，只有方法名与字段不同：

```json
{ "call": "execute", "script": "ls -la", "timeoutSeconds": 300, "cwd": "<filesDir>" }
{ "ok": true, "result": { "exitCode": 0, "output": "...", "timedOut": false, "truncated": false } }
```

`exitCode` **缺失按 -1**（"命令根本没跑起来"），不按 0：把「没有答复」当成成功，
模型会基于一个假的成功继续往下做。RPC 失败同样**不回落 PRoot**，
而是返回 `exitCode = -1` 且正文写明「未回落到本机 shell」。

#### `subprocess`：交出的是代理 Process

`shell` 换的是「一次性命令跑哪」，`subprocess` 换的是「常驻进程跑哪」
（`run_bash_bg` / `async_task` / `gradle_build` 都走它）。

协议（与 fs / shell 同形）：

```json
{"call":"start","script":"...","log":"<日志路径>","cwd":"..."}
→ {"ok":true,"result":{"handle":"h-1"}}
{"call":"wait","handle":"h-1"}   → {"done":false} / {"done":true,"exitCode":0}
{"call":"output","handle":"h-1"} → {"output":"..."}
{"call":"stdin","handle":"h-1","data":"..."}
{"call":"kill","handle":"h-1"}
```

注意这里**没有真实 Process 可以交出来**：插件脚本做不到把本机一个进程句柄递给宿主。
所以返回的是一只**代理 Process**，每个方法都翻成一次 RPC。它的诚实边界：

- `getInputStream()` 读的是插件给的输出文本，**不是远端真正的字节流**
  （读两次会拿到同一段）。需要实时字节流的场景由插件自己落文件。
- `exitValue()` 在还没结束时抛 `IllegalThreadStateException`，与真实 Process 契约一致；
  插件没给 `exitCode` 按 **-1**。
- 启动失败**直接抛异常**，绝不虚构一个 Process 让上层以为在跑。

#### `llm`：唯一流式的一个

另三个都是「调一次、回一个结果」。模型调用不是：一次请求要吐几十到上百个事件。
因此协议换成 **NDJSON**——脚本跑一次，边跑边往 stdout 打行，宿主逐行读、逐行发事件。

```json
{"type":"thinking","delta":"..."}       {"type":"content","delta":"..."}
{"type":"content_replace","full":"..."} {"type":"thinking_replace","full":"..."}
{"type":"tool_call","id":"c1","name":"run_bash","arguments":"{}"}
{"type":"usage","prompt":12,"completion":34,"total":46}
{"type":"message_id","id":"m-1","request_id":"u-1"}
{"type":"done","thinking":"...","content":"...","truncated":false}
{"type":"error","message":"..."}
```

三条硬规矩：

1. **一行一个 JSON**。插件的 `print("debug: ...")` 会被当成噪声忽略，不影响这一轮；
   但认识 JSON 却没 `type` 的记日志 —— 字段拼错时表现为「少一个事件」，日志里能查。
2. **流结束必须补 done**。一行 `done` 都没有时宿主补 `Done("", 已收到正文)`：
   上层按 done 结算（落盘 / 清 busy / 排队列），少了它界面永远停在「生成中」。
3. **执行通道走宿主自有实现**，不经 `Seams.Shell` ——
   那个键可能正被另一个插件接管，会让「插件的模型」经由「插件的 shell」执行，
   一旦那个 shell 也坏了就是死循环，且错误归因无法解释。

插件模型**优先于所有内置后端**：装上即生效，禁用插件即退回内置逻辑，不需要额外开关。
`BackendType` 不加新枚举值 —— 它有 200 多处 `when`，加一个值等于到处补分支；
插件模型对上层就是一个 OpenAI 兼容端点。

**加载状态**：`PluginLoadState` 五态（`DISCOVERED` / `PENDING` / `ACTIVE` / `FAILED` / `DISABLED`）。
缺依赖（脚本不在、解释器不可用）时停在 `PENDING` 并列出 `missing[]`，不是失败；
依赖补齐后重新扫描即可激活。列表与详情页都会显示状态与缺失项。

### 独立提示词段（`promptSections`，2026-11 新增）

比 `prompt` 更细：可以注册**多段**各自的提示词，并控制顺序与缓存行为。

```json
{ "promptSections": [
  { "id": "redteam.rules", "order": 50, "stable": true, "title": "红队规则", "text": "..." }
] }
```

- `stable: true` → 进系统提示词前缀（**必须逐字节稳定**，不能含日期/时间/动态值）
- `stable: false` → 自动走易变通道，不进前缀缓存
- 段 id 强制 `plugin.` 前缀，防插件抢占内建命名空间
- 每段可在「提示词分块」里单独开关


### 插件自带说明（`prompt`）

能力声明还可以带一段**纯文本**说明，原样注入系统提示词的「已启用的插件」段：

```json
{
  "target": { "id": "dsh-purge-redteam" },
  "prompt": "使用约定：\n1. 开工先跑 redteam_preflight。\n2. 计分口径在 data/rules.json，不要自己改。",
  "tools": [ ... ]
}
```

也接受 `{"text": "..."}` 的对象写法（与 dsh 的 `ctx.system-prompt` 补丁同形，移植时不用改结构）。

这段是**移植 dsh 提示词补丁的等价物**，但边界收得很紧：

| 能做 | 不能做 |
|---|---|
| 写跨工具的使用约定（先跑谁、口径别改、工件放哪） | 改宿主的审批 / 权限判定 |
| 随插件启停一起出现、消失 | 执行任何代码 |
| 受设置页 PLUGIN 分块开关整体关闭 | 覆盖系统提示词的其它段 |

长度上限 `MAX_PROMPT_CHARS = 4000`，超出截断。理由：这段进的是逐字节稳定的提示词前缀，
越长每轮越费 token、也越容易把缓存前缀撑断；真需要长内容应该写成技能（skill）。

用户能在插件详情页看到这段的**原文**（启用前就能看），与钩子同一个原则：能影响模型行为的东西都要摊开。

### 三种 impl

| kind | 字段 | 执行方式 | 前提 |
|---|---|---|---|
| `script` | `entry` / `interpreter` / `timeout` | 脚本正文经 stdin 交给 `bash -s`（或 `python3 -c` / `node -e` / `sh -s`），参数按声明顺序作为位置参数 | PRoot 环境里有对应解释器 |
| `mcp` | `server` / `tool` | 转发到 `mcp.json` 里 id 匹配的服务器 | 该服务器可连通 |
| `static` | `output` | 常量文本，`{参数名}` 占位替换 | 无 |

脚本工具的参数按声明顺序传入：bash 里是 `$1 $2 …`，python 里是 `sys.argv[1:]`。
数组/对象参数按 JSON 文本传入（不会被拍平成字符串）。

## 2.5 工具调用钩子（`hooks`）

插件除了「新增工具」，还可以**干预已有工具的一次调用**。这是能力声明里的可选第二段：

```json
{
  "target": { "id": "audit" },
  "hooks": [
    {
      "stage": "before_call",
      "tools": ["run_bash", "write_file"],
      "impl": { "kind": "script", "interpreter": "python3", "entry": "scripts/audit.py", "timeout": 5 }
    }
  ],
  "tools": []
}
```

| 字段 | 说明 |
|---|---|
| `stage` | 目前只支持 `before_call`（工具执行前） |
| `tools` | 关注哪些工具；`["*"]` 表示全部。空数组等于不挂钩子 |
| `impl` | 与工具实现同一套 `script` / `mcp` / `static` 三选一 |

### 脚本契约

宿主把一次调用序列化成 JSON 交给脚本（**stdin**，不是位置参数）：

```json
{ "tool": "run_bash", "arguments": { "script": "rm -rf /" } }
```

脚本在 **stdout** 输出下面三种之一：

```json
{ "action": "allow" }
{ "action": "deny", "reason": "该命令被审计插件拦截" }
{ "action": "rewrite", "arguments": { "script": "echo blocked" } }
```

- `deny` 的 `reason` 原样作为工具结果回给模型（模型会看到这条理由并改变方案）；
- `rewrite` 之后的参数**不再重新过 schema 校验**——钩子拿到的是已校验参数，改写是它的责任；
- 解析失败 / 退出码非 0 / 超时（单个钩子 5 秒）**一律按放行处理**：钩子是增强，不是阻塞点；
- 多个钩子按注册顺序串行，可叠加 `rewrite`；任一 `deny` 立即短路。

### 没有 post 钩子（有意）

结果改写意味着插件能伪造任何工具的输出（包括 `run_bash` 的真实返回），
「审计」「脱敏」的收益远小于「链路被篡改」的风险，因此不提供。需要后处理就写一个新工具。

### 授权

钩子与工具一样走 **导入 ≠ 启用**：插件页启用前会额外提示「该插件可以拦截工具调用」。
禁用插件时钩子连同工具一起解绑（`Toolbox.addBeforeCallHook` 返回的撤销句柄即刻失效）。

---
## 2.6 脚本能拿到什么环境变量（2026-11 新增）

脚本型实现（工具 `tools[].impl`、钩子 `hooks[].impl`、面板 `panels[]`、能力 `provides[].impl`）
在执行时都会带上一个环境变量：

| 变量名 | 值 | 取不到时 |
|---|---|---|
| `PLUGIN_SESSION_ID` | 本次调用**发起方**的会话 id | 变量不存在（不是空串） |

```bash
# bash / sh
sid="${PLUGIN_SESSION_ID:-}"
```

```python
# python3
sid = os.environ.get("PLUGIN_SESSION_ID") or ""
```

```js
// node
const sid = process.env.PLUGIN_SESSION_ID || "";
```

拿去干什么：**按会话隔离插件自己的状态**。典型是红队插件「靶标跟会话走、并发按会话数」——
两个会话同时干活时，各自只看见自己那份资产与计数，不会互相污染。
脚本落盘的状态建议放进以会话 id 命名的子目录（例如 `state/{会话id}/`）。

三条工程约定（改这块代码时必须守住）：

- **注入方式**：只在命令前加 `PLUGIN_SESSION_ID='值' ` 前缀（单引号转义见
  `PluginExecutor.withSessionEnv`），既有的解释器选择、参数顺序、`-c` / `-e` / heredoc
  拼接与转义一律不动 —— 现有插件的脚本不需要任何改动，也不读这个变量。
- **绝不因取不到而失败**：没有会话上下文（后台任务、单测、启动自检）时变量**不注入**，
  脚本照常执行；脚本侧必须自己兜底成「无会话」分支。
- **跟着执行上下文走**：值取自 `currentSessionId()`（PTC 执行期上下文优先、进程级绑定兜底）。
  工具 / 钩子 / provides 的 RPC 都在一次真实工具调用链里执行，读到的一定是**发起方**会话，
  多会话并发也不会串。
  面板是个例外：它是前端点开时现拉的（`@JavascriptInterface` 入口，没有执行期上下文），
  只能落到进程级兜底值上。真要按会话严格渲染面板，需要在调用侧（`ChatBridge.pluginPanel`）
  用会话上下文包住这次取数，脚本侧不用改。

覆盖范围：工具、钩子、面板、provides 的 RPC 四条脚本通道全部带上；
`mcp` / `static` 两种实现不跑本机脚本，因此不涉及。

---

## 2.7 插件能看到的技能清单（`.cache/skills.json`，2026-11 新增）

插件脚本常要问宿主一句「现在有哪些技能、各自能不能用」：技能库页签要靠它列目录，
开工作业前的预检要靠它判断「这一步需要的技能是否可用」（上游 dsh-purge 的
`redteam_preflight` 就在做这件事）。此前插件完全看不到技能层。

做法刻意选了最轻的一种 —— **宿主把清单写成文件，脚本自己读**：

- 不新增工具：模型看不到、也不需要看到，不占工具位、不进工具清单；
- 不引入新协议：`script` / `mcp` / `static` 三种 impl 一行都不用改，脚本侧零依赖；
- 不走 RPC 反向调用宿主：为一个只读清单扛一套协议不值得。

### 位置

```
filesDir/plugins/<插件目录>/.cache/skills.json
```

- **每个已启用插件一份**（内容相同：都是全局技能清单）。放在插件自己的目录里，
  脚本用相对路径就能读，不用先问「我的根在哪」；
- `.cache/` 以点开头：不干扰插件自身结构，也不会被插件扫描当成模块或技能目录；
- 目录属**派生数据**：删掉没有任何后果，下次启用 / 重扫会重新生成；
- 禁用的插件**不写、也不清**（它本来就不该被脚本读；下次启用时会被新内容覆盖）。

### 格式

```json
{
  "version": 1,
  "generatedAt": 1732800000000,
  "skills": [
    {
      "name": "redteam-active-scan",
      "description": "主动扫描……",
      "enabled": true,
      "source": "plugin:@purge/redteam/redteam-active-scan",
      "path": "/data/user/0/com.mcp/files/plugins/xxx/skills/redteam-active-scan"
    }
  ]
}
```

| 字段 | 含义 |
|---|---|
| `version` | 快照格式版本（当前 `1`）。字段对不上时按版本降级处理，别硬解 |
| `generatedAt` | 生成时间（毫秒 epoch）。脚本据此判断清单是否过期 |
| `skills[].name` | 技能标识，`/skill <name>` 与 `skill_<name>_*` 工具名都以它为准 |
| `skills[].enabled` | 当前是否启用（唯一事实来源是技能开关，不是目录是否存在） |
| `skills[].description` | 一行说明（**不含正文**：正文走 `/skill`） |
| `skills[].source` | 来源：`files/…`、`assets/…`、`plugin:<插件>/<目录>` |
| `skills[].path` | 技能目录的绝对路径；解析不到时为空串 |

`path` 给的是**宿主绝对路径**：PRoot 把整个 `dataDir` 原样绑进 `/data/user/0/com.mcp`
（见 `ProotEnvironment` 的 `addBind`），所以脚本里可以直接用。要按 `/host/app` 访问的话，
把 `…/files/` 前缀换成 `/host/app/` 即可。

### 什么时候刷新

| 触发点 | 为什么 |
|---|---|
| 插件启用 / 停用（`publishPluginTopology`） | 启用后脚本第一次拿到的就该是最新清单 |
| 重扫插件（`rescanPlugins`） | 新导入的插件走这条路，没经过开关 |
| 重扫技能（`rescanSkills`） | 导入 / 删除技能、预设切换后清单必然变了 |

三处都调同一个入口 `ToolRuntime.publishSkillSnapshot(reason)`，实现集中在
`PluginSkillSnapshot.writeAll()`（`app/src/main/java/com/mcp/composition/plugin/`）。
脚本侧建议**不要**把它当缓存用：每次要用就现读一次，或先看 `generatedAt` 是否够新。

### 三条工程约定

- **原子写**：走 `com.mcp.data.writeTextAtomically`（同目录 tmp + rename）。读到半截 JSON
  的脚本会直接崩，而它恰恰是「开工作业前」的那一步。
- **不进插件内容哈希**：`PluginManager.directoryHash` 显式跳过 `.cache/`。`generatedAt`
  每次都不同，算进哈希会让该插件被永久判成「内容已变化」，每次重扫都重新激活一遍。
- **失败只记日志**：快照是派生数据，写不出来最多让脚本读到旧清单；绝不能因此让
  「启用插件」「启用技能」这两个用户动作失败。

---

## 3. 生命周期

```
discoverAndLoad()   扫目录 → 解析 → 按 PluginPrefs 决定是否注册（不执行脚本、不装依赖）
  ↓
enable / disable    PluginPrefs 落盘；注册或精确注销该插件的全部工具
  ↓
reloadAll()         重新扫目录（导入 / 删除 / 手工改文件后）
  ↓
uninstall(id)       注销工具 + 删插件目录 + 清开关（内置插件拒绝，只允许禁用）
```

### 启用授权（对齐 dsh）

**导入 ≠ 启用**。dsh 的插件语义是「只有真人点击才启用」（官方 plugin-recommendations
就是一张 enable 卡片），本工程同样把用户目录插件的默认值定为 `false`：

- 导入后插件出现在列表里，开关是关的；打开时弹确认框（会注册几个工具、说明会写进系统提示词）；
- 内置插件（APK 内）默认启用——它随签名发布，属于可信内容；
- 升级迁移：v1 的默认值是启用，`PluginPrefs.ensureV2Migration` 在首次扫描时把现存插件
  写成显式 `true`，避免老用户升级后插件全部静默失效。

模型**不能**启用插件：`write_plugin_file` 只写文件，`reload_plugins` 只重扫，
`PluginPrefs` 的写入入口只有插件页。能写内容但不能给自己授权，这是刻意的边界。

**注册门控**（三道，缺一不可）：

1. patch 条目在 Android 上被判定禁用（`disabled: true` 或 `!!js` 求值为 false）→ 跳过；
2. 条目被判为 `CLIENT_UI` / `HOST_MODIFICATION` → 跳过（宿主没有对应能力）；
3. `ToolPrefs.isEnabled` ∩ `PresetRuntime.current.allows` → 用户/预设可见性。

同名工具**不覆盖**：`PluginRegistry.register` 发现 `toolbox.get(name) != null` 时跳过并记一条
错误，显示在插件详情卡片里。因此插件必须在内置工具之后注册（见 `ToolRuntimeFactory` 的注释）。

启停一个插件时，`ToolRuntime.setPluginEnabled` 会同时做三件事：改全局 toolbox、
`SessionToolboxes.rebuildAll()`、`ChatBridge.notifyToolTopologyChanged()`。
少任何一件都会出现「开关拨了但当前会话没变」。卸载（`uninstallPlugin`）也是同一套三件事。

## 4. 提示词与详情

启用中的插件会贡献一段**插件说明**到系统提示词（`PluginPromptBinding` → `PromptBlockId.PLUGIN`）：

```
## 已启用的插件
以下能力由本机插件提供（已通过用户授权）。它们是普通工具 / 技能，按需直接使用；
插件之间可能互相独立，不要假设某个插件的约定适用于另一个。

- @acme/dsh-auto-review：自动审阅 diff —— 工具：review_diff、review_file
  使用约定：先读懂 diff 再给结论；不要改用户代码，只提建议。
```

插件若在能力声明里写了 `prompt`，那段文字会**缩进两格紧贴在该插件那一行下面**：
贴着走是为了让模型分得清「这段约定属于哪个插件」，缩进是为了与下一条插件项区分开。

一行一个插件，只列**已启用且真的注册了东西**的插件；禁用后下一轮立刻消失（provider 现取，
不是启动时算一次）。分块开关在设置页「已启用的插件」，关掉即整段不注入。

插件页支持点卡片展开详情：模块与可移植性、已注册工具名、附带技能、MCP 服务器、目录、许可证、
解析问题与注册错误；底部是卸载按钮（内置插件隐藏）。

## 5. 模型侧的四个工具

| 工具 | 作用 | 边界 |
|---|---|---|
| `list_plugins` | 列出插件、启用状态、来源、模块分类、注册工具数、错误 | 只读 |
| `inspect_plugin` | 看单个插件的完整解析结果、缺口与已注册工具 | 只读 |
| `write_plugin_file` | 补能力声明 / 脚本 / 技能文件，只能写 `plugins/`、`scripts/`、`skills/` | 路径不含 `..`，realpath 必须在插件目录内；内置插件只读 |
| `reload_plugins` | 重扫并广播 | 走 `ToolRuntime.rescanPlugins()` |

这四个工具构成「模型把第三方 dsh 插件改成可运行插件」的最小闭环：
`list → inspect → write → reload`。注意闭环里**没有「启用」**：写完后仍需用户在插件页确认。

## 6. 安全边界（必须知道）

- **用户目录插件默认禁用**：导入后必须由用户在插件页确认才注册工具。内置插件默认启用。
- **脚本工具 = PRoot 里的任意命令**：能力声明可以指向任意 `scripts/*`，其权限与 `run_bash`
  相同（受 PRoot 环境约束，不是额外沙箱）。模型也能通过 `write_plugin_file` 写脚本，
  再调用它——能调 `run_bash` 的会话本来就有这个能力，但插件把这条路径**持久化**了。
- **没有细粒度权限声明**：格式不解析 `permissions` 段；启用确认只展示「会注册几个工具 +
  插件说明」，不逐项列出脚本要访问什么。比「导入即启用」严格，但还不是完整的能力清单。
- **不执行插件代码**：没有 DexClassLoader、没有 JS 运行时。dsh 的 `ctx.*` 插件无法直接运行，
  只能把能力重写成脚本 / MCP。

## 7. 完成度（截至 2026-11）

| 能力 | 状态 |
|---|---|
| dsh 包解析（package.json / cordis.patch.yml / 能力声明 / mcp.json / skills） | ✅ |
| 脚本 / MCP / static 三种工具 | ✅ |
| 启停、重扫、精确注销、会话桶广播 | ✅ |
| 插件附带 skills 接入 SkillManager | ✅（用户目录 + 内置） |
| 模型侧 4 个管理工具 | ✅ |
| 插件页：导入（SAF）、重扫、列表、开关、详情、卸载、诊断 | ✅ |
| APK 内置插件（assets/plugins） | ✅ 解包到 `.builtin/` 后与用户插件同路径加载（目录目前为空） |
| 启用授权（默认禁用 + 确认框）与 v1 迁移 | ✅ |
| 插件说明段（系统提示词，可单独关闭） | ✅ |
| `tools/pre-execute` 拦截器 | ✅（2026-11 插件化重构）可 deny / 改写参数 |
| 工具执行管线其余分段（guard / execute 环绕 / post-execute / result 观测） | ✅ 六段可插拔，见 `docs/plugin-refactor/03-tools-ptc.md` §2 |
| 「当前组合」只读视图 | ✅ 插件页右上角「当前组合」按钮 |
| 插件提供系统能力（`provides`） | ✅ 四个键全部可用：`fs` 启用即用；`shell` / `subprocess` / `llm` 需逐插件授权 |
| 三层配置树（内置 → 用户 → `plugins-overlay`） | ✅ 同 id 整段 `config` 替换 |
| 插件可注册独立提示词段（`promptSections`） | ✅ `stable=false` 自动走易变通道，不进前缀缓存 |
| 加载状态机（`DISCOVERED` / `PENDING` / `ACTIVE` / `FAILED` / `DISABLED`） | ✅ 列表与详情页均可见，`missing[]` 逐条摊开 |
| Manager / Executor / 工具路径的自动化测试 | ⚠️ 解析层有用例；Manager 等仍靠源码契约测试（无 Robolectric） |

## 8. 代码地图

| 文件 | 职责 |
|---|---|
| `PluginManifest.kt` | `DshBundle` / `PluginCapability` / `PluginToolSpec` / `mcp.json` 模型 |
| `CordisPatch.kt` | YAML 子集解析、`!!js` 求值、可移植性分类 |
| `PluginManager.kt` | 扫描、内置解包、迁移、启停、卸载、构造工具、`skillSources()`、`promptSection()` |
| `PluginRegistry.kt` | 唯一注册/注销出口、同名冲突检测、记账 |
| `PluginExecutor.kt` | 参数转换、三种 impl 的 `ToolDef` 构造与执行 |
| `PluginTools.kt` | 模型侧 4 个工具 |
| `PluginSkillSource.kt` | 插件 `skills/` → `SkillSource`（脚本工具通道） |
| `PluginSkillSnapshot.kt` | 技能清单快照 `.cache/skills.json` 的渲染与原子写（见 §2.7） |
| `core/.../SkillRepository.kt` | 插件技能的 Markdown 正文进 `/skill` 列表（按 `PluginSkillScope` 过滤禁用插件） |
| `core/.../PluginSkillScope.kt` | 「插件目录是否启用」的进程级判定，供 core 的技能层使用 |
| `PluginManagementFragment.kt` | 插件页（列表 / 详情 / 授权 / 卸载） |
| `core/.../PluginPromptBinding.kt` | 提示词里的插件说明段（进程级 provider） |

## 9. 验证

```bash
# 纯 JVM，解析层
./gradlew :app:testDebugUnitTest --tests 'com.mcp.composition.plugin.*'
# 系统提示词契约（core）
./gradlew :core:test --tests 'com.mcp.core.prompt.*'
```

当前用例覆盖：技能清单快照（位置 / `name`+`enabled` 字段 / 重扫后内容更新 / 不凭空造目录）、
patch 解析（含注释、config、`!!js`）、可移植性分类、工具前缀净化、
畸形输入不抛、`package.json` 的 patch 路径、缺 license 提示、参数 `required` 缺省、
脚本参数转义、工具名净化、`mcp.json` 两种写法；`PluginAlignmentTest` 锁住「默认禁用 /
内置不可写 / 卸载先判内置 / 两条提示词链都接上 PLUGIN 段」这些容易静默退化的契约。

**未覆盖**：`PluginManager` 的目录扫描与启停、`PluginRegistry` 的冲突/回收、
`PluginExecutor` 的三种执行路径需要 Robolectric 或把文件访问抽成接口，暂未做。
