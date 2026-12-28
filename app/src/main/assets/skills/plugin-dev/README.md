# 插件开发（本 App 宿主，v3）

> 读者：要在这个 App 里**写插件**、或**把 dsh 插件搬过来**的人。
> 读完应当能不看源码写出一个能加载、能被模型调到、能干净卸载、能提供系统能力的插件。
>
> 本文件按**当前实现**重写。旧版的「插件不能改 UI」已过时 —— 现在插件可以带前端界面。

## 0. 一分钟决策表

| 你要的 | 做法 |
|---|---|
| 一个模型能调用的动作 | 插件 + `plugins/<模块>.json` 的 `tools[]` |
| 一份知识 / 流程 / 话术 | 技能（`skills/<名>/README.md`），不执行代码 |
| 拦截其它工具的调用 | 插件 + `hooks[]`（只支持 `before_call`） |
| 一个可视面板 | 插件 + `ui[]`（9 种组件，不能自定义样式） |
| 接管系统能力（文件/执行/进程/模型） | 插件 + `provides[]`（高危，需逐插件授权） |
| 一段固定注入的提示词 | 插件 + `prompt` 或 `promptSections[]` |
| 一套预设 | 插件 + `presets[]` + `presets/<id>.json` |
| App 里多一个整页 | **不是插件** —— 用自定义页面（见 custom-page 技能） |

## 1. 目录结构

```
filesDir/plugins/<插件目录>/
  package.json                 # 必需：name / version / description / license
  cordis.patch.yml             # 模块清单；宿主只读 id 与 name，disabled: true 可禁用
  plugins/<模块id>.json        # 能力声明 —— 宿主唯一认的契约
  scripts/                     # 工具 / 钩子 / 面板 / provides 的实现脚本
  skills/<技能名>/             # 插件附带的技能（启用插件时一并启用）
  presets/<id>.json            # 可选：预设本体
  mcp.json                     # 可选：要接的 MCP 服务器
  dsh-entries.json             # 可选：直接加载真实 dsh 包的入口清单
```

**最小可用** = `package.json` + `plugins/x.json` + `scripts/x.sh`。
没有现成样板可抄 —— 用 `skill_plugin_dev_scaffold` 直接生成一份（`scaffold <id> tool`），它产出的
结构就是下面这份清单的实例，且默认参数、`PLUGIN_SESSION_ID` 兜底都已写对。

没有 `package.json` 也允许：宿主会用**目录名**当包名，其余照旧只靠 `plugins/*.json` + `cordis.patch.yml`。
（注意：并不存在一个叫 `plugin.json` 的清单文件，写了也没人读。）

## 2. 能力声明 `plugins/<模块id>.json`

整份声明的字段（全部可选，至少给其中一样才有意义）：

| 字段 | 作用 | 门控 |
|---|---|---|
| `target` | `{id, name}`，id 必须在 `cordis.patch.yml` 里出现 | —— |
| `tools[]` | 注册给模型的工具 | 启用插件 |
| `hooks[]` | 工具调用前拦截 | 启用插件 |
| `ui[]` | 面板 | 启用插件 |
| `provides[]` | 提供系统能力 | 启用插件 **+ 逐插件授权**（高危键） |
| `prompt` | 一段注入系统提示词的说明 | 启用插件 + PLUGIN 分块开关 |
| `promptSections[]` | 多段独立提示词（各自可排序） | 同上 |
| `presets[]` | 预设 id 列表（本体放 `presets/`） | 启用插件 |

```json
{
  "target": { "id": "hello-tool", "name": "@me/hello-tool" },
  "tools": [
    {
      "name": "hello_greet",
      "description": "向指定对象问好。用户说「打个招呼」时用。",
      "parameters": {
        "name":  { "type": "string",  "required": true, "description": "要问候的名字" },
        "times": { "type": "integer", "description": "重复次数，默认 1" }
      },
      "impl": { "kind": "script", "interpreter": "bash", "entry": "scripts/greet.sh", "timeout": 30 }
    }
  ],
  "prompt": "这个插件提供打招呼能力；所有 hello_* 工具都在本地执行。"
}
```

规则：

- `target.id` **不必**与 `cordis.patch.yml` 的条目对应：能力声明会被全部加载，唯一的过滤是
  「该 target 在 patch 里被判定为 `disabled: true`」。想关掉某模块的工具，去 patch 里加 `disabled`，
  而不是把它从 patch 里删掉（删了不生效）；
- 工具名会被规范化成 `[A-Za-z0-9_]`，**保持带前缀**，避免和内置工具撞名；
- `description` 是模型唯一的判断依据 —— 写「什么时候用」比写「它做什么」更有效，空着等于不可用。

## 3. 三种执行方式 `impl.kind`

| kind | 必填 | 走什么 |
|---|---|---|
| `script` | `entry` / `interpreter` / `timeout` | PRoot 里跑：`cd <插件根> && <解释器> <脚本绝对路径> 参数…` |
| `mcp` | `server` / `tool` | 转发给 `mcp.json` 里同 id 的服务器 |
| `static` | `output` | 常量返回，`{参数名}` 会被替换成实参 |

### 参数怎么传

| 解释器 | 取参方式 |
|---|---|
| bash / sh | `$1 $2 …` |
| python3 | `sys.argv[1:]` |
| node | `process.argv.slice(2)`（`[exe, 脚本路径, 参数…]`） |

按 `parameters` 里的**声明顺序**传，不是调用顺序。可选参数没给就传空串。

脚本的 stdout 就是工具结果（原样回给模型）。想返回结构化内容就自己 `print(json.dumps(...))`。

两个容易踩的细节：

- **stderr 与 stdout 是同一个流**：`echo x 1>&2` 会混进工具的返回文本里（不是单独一份）。
- **退出码非 0 时整个结果会换成另一个信封**：`{"exit_code":N,"output":"…","truncated":false}` ——
  你原本 print 的 JSON 变成了 `output` 字段里的字符串。想让模型直接看到结构化结果，就别用非 0 退出码
  表达业务失败，自己 `print(json.dumps({"error": "…"}))` 然后正常退出。

### 脚本能拿到什么环境

- **工作目录 = 插件根**（`cd` 过去再执行）。相对路径 `data/x.json` 落在插件自己的目录里；
- **`__file__` / `__dirname` 成立**（按路径执行，不是 `-c`）。python 里
  `os.path.dirname(os.path.abspath(__file__))` 得到 `scripts/`；node 里相对 `require('./lib/x')`
  按脚本所在目录解析；
- **环境变量 `PLUGIN_SESSION_ID`** = 发起方会话 id；**取不到时变量根本不存在**（不是空串），
  所以一律写 `os.environ.get("PLUGIN_SESSION_ID") or ""`；
- 编码固定 UTF-8。

> 这三条以前不是这样（曾是 `/` 工作目录、`__file__` 为 None），现在由
> `PluginExecutor.buildScriptInvocation` 统一保证，并有单测锁住。

## 4. `provides[]`：提供系统能力

插件可以接管宿主的**四类能力**。这是最强也最危险的一档。

| key | 风险 | 是否需逐插件授权 | 接管什么 |
|---|---|---|---|
| `fs` | HIGH | 否（随启用） | 文件系统后端 |
| `shell` | CRITICAL | **是** | 命令执行 |
| `subprocess` | CRITICAL | **是** | 后台常驻进程 |
| `llm` | CRITICAL | **是** | 模型调用通道 |

```json
{
  "target": { "id": "fs-demo" },
  "provides": [{
    "key": "fs",
    "impl": { "kind": "script", "entry": "scripts/fs_bridge.py", "interpreter": "python3", "timeout": 30 }
  }]
}
```

### RPC 协议（必须严格照这个形状）

每次调用**独立执行一次脚本**，不保留解释器进程（避免上一次的全局状态污染下一次）。
    
    请求体里有一个 **`call` 字段**说明这次要干什么 —— 这是四类能力共用的分派键，
    不是可选的装饰。各键的取值（照抄，别自创）：
    
    | key | `call` 取值 |
    |---|---|
    | `fs` | `resolveTarget` |
    | `shell` | `execute` |
    | `subprocess` | `start` / `stdin` / `output` / `wait` / `kill`（都带 `handle`） |
    | `llm` | 整套 OpenAI 风格请求（`messages` / `tools` / `model` …），见 `PluginLlmProtocol` |
    
    `fs` 的例子（真实请求形状）：
    
    ```json
    {"call":"resolveTarget","path":"/sdcard/a.txt","cwd":"/data/user/0/com.mcp/files"}
    ```
    
    答复里 `result` 必须回三选一：`{"path":"..."}`（放行到这个路径）/ `{"deny":"原因"}`（拒绝）/
    `{"none":true}`（交给下一个后端）。三者都没有 → 宿主报「result 必须包含 path、deny 或 none」。
    
    ```
    脚本 → 宿主：stdout 打一个 JSON，形状必须是
        {"ok": true,  "result": { ... }}      成功
        {"ok": false, "error": "原因"}        失败
    ```
    
失败示例（**必须自己判断是否拒绝**，不要指望宿主替你把关）：

```python
import json, os, sys
req = json.load(sys.stdin)
root = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'sandbox')
os.makedirs(root, exist_ok=True)
try:
    rel = req.get('path', '').replace('\\', '/').lstrip('/')
    parts = [p for p in rel.split('/') if p not in ('', '.')]
    if '..' in parts:
        raise ValueError('路径不允许包含 ..')
    target = os.path.join(root, *parts) if parts else root
    print(json.dumps({'ok': True, 'result': {'path': target}}))
except Exception as e:
    print(json.dumps({'ok': True, 'result': {'deny': str(e)}}))
```

**纪律**：

- `provides` 失败**不回落**到本地实现。RPC 报错会把原因原样抛给工具调用者 ——
  这是有意的：静默回落会让用户以为「插件在管事」，实际是本地在干活。
- 脚本自己要做路径/权限校验。宿主只保证「调用前后不崩」，不替你做安全判断。
- 每次调用都起一次进程，所以别做「加载 100MB 模型」这种重活；要常驻用 `subprocess`。

### 加载状态

`DISCOVERED → PENDING → ACTIVE`（失败是 `FAILED`，被禁用是 `DISABLED`）。

- **PENDING** 不是错误：它表示「声明了一个宿主还没有的能力」。`missing[]` 会列出缺哪个键。
- 缺依赖时**不会静默降级**。插件详情页会显示缺什么。

## 5. `hooks[]`：拦截工具调用

```json
{
  "hooks": [{
    "stage": "before_call",
    "tools": ["run_bash", "run_code"],
    "impl": { "kind": "script", "entry": "scripts/guard.py", "interpreter": "python3", "timeout": 10 }
  }]
}
```

脚本读 stdin 的一个 JSON（含工具名与参数），stdout 打一个 JSON 决策：

```
{"action":"allow"}                       放行
{"action":"rewrite","arguments":{...}}   改写参数后继续
{"action":"deny","reason":"..."}        阻断，reason 原样作为工具结果回给模型
```

规则：

- **只支持 `before_call` / `beforeCall`**。其它 stage 静默忽略（是未来扩展位，不是错误）。
- `tools` 里写 `"*"` 表示全部工具；至少要写一个，空数组 = 这个钩子不生效。
- 解析失败 / 超时 / 脚本报错**一律按 allow** —— 钩子坏了不能把工具链拖死。
- **没有 post 钩子**（有意为之）：结果改写等于允许插件伪造任何工具输出。
- `run_code` 不能被 deny，否则 PTC 会自锁。宿主有保护，但别去撞它。

## 6. `ui[]`：面板

```json
{
  "ui": [{
    "id": "status",
    "title": "插件状态",
    "slot": "composer_dock",
    "refreshMs": 10000,
    "impl": { "kind": "script", "entry": "scripts/panel.py", "interpreter": "python3", "timeout": 20 }
  }]
}
```

| slot | 出现在哪 |
|---|---|
| `composer_dock`（默认） | 聊天页输入区浮层 |
| `page` / `custom_page` | 整页面板（平铺） |

脚本输出一个面板 JSON：

```json
{"title": "可选，覆盖声明里的 title", "nodes": [ ... ]}
```

**9 种组件，只有这些**（插件不能自定义样式或绝对定位）：

| type | 字段 |
|---|---|
| `text` | `text`, `style`（body / hint / …） |
| `value` | `text`, `tone`（default / …） |
| `progress` | `value`（0~1）, `text` |
| `chips` | `items`（字符串数组） |
| `row` | `items`（button 数组） |
| `table` | `columns`（字符串数组）, `rows`（二维数组） |
| `image` | `path`（**只收插件内相对路径**）, `caption` |
| `button` | `id`, `text`, `role`, `url`（只放行 http/https） |
| `divider` | —— |

未知 type 会降级：能拿到 `text` 就按纯文本显示，拿不到就整条忽略。

未知 type 会降级：能拿到 `text` 就按纯文本显示，拿不到就整条忽略。
    
    ### 6.1 面板脚本的输入输出（协议原文）
    
    脚本读 stdin 的 JSON，stdout 打一个 JSON：
    
    ```json
    // 宿主 → 脚本（取数 / 点按钮各跑一次，不保留进程）
    {"action":"render","panel":"status"}
    {"action":"press","panel":"status","id":"refresh"}   // id 是被点的 button.id
    
    // 脚本 → 宿主
    {"title":"可选，覆盖声明里的 title","nodes":[ ... ]}
    ```
    
    - `action` 只有 `render` / `press` 两个值；判据是**有没有点按钮**，不是面板 id。
    - 拿不到数据（脚本不存在 / 报错 / 输出为空）宿主显示错误占位，**不会**让聊天页崩。
    - **硬上限**（超出静默截断，别指望宿主提醒）：单个文本 2000 字、`chips` 8 个、
      `row` 按钮 3 个、`table` 6 列 × 20 行、单元格 80 字、节点总数 50。
    - `refreshMs` 只在 `composer_dock` 胶囊**展开时**轮询、下限 5000ms；`0` = 只拉一次。
      `page` 槽位不轮询。
    

## 7. 提示词与预设

`prompt` 是一段整体说明；`promptSections[]` 是多段（各自可排序、可独立关闭）：

```json
{
  "promptSections": [
    { "id": "rules", "order": 10, "text": "所有 xxx_ 工具都必须先跑 xxx_preflight。" }
  ]
}
```

预设：`presets: ["plugin.mine"]` + `presets/plugin.mine.json`（与 `assets/presets` 同一格式）。

**id 必须带 `plugin.` 前缀**，否则跳过并记 issue —— 预设能改系统提示词与工具面，不能让插件抢占内建命名空间。

## 8. 生命周期与卸载纪律

启用插件时按顺序做：读声明 → 注册工具 → 挂钩子 → 注册面板 → 注册技能 → 接 provides。

**每一件事都必须登记撤销动作**（宿主用 `DisposableBag` 统一管理）。

最容易犯的错：

- 钩子重复挂（热重载后同一脚本在一次调用里跑两遍）；
- provides 撤销句柄没有按插件隔离（停用后后端残留）；
- 面板撤销时机早于广播（禁用后界面还显示着）。

这些宿主都已有防护，但你写的脚本要**无状态且可重入**：同一个请求来两次要得到同样结果。

## 9. 把真实 dsh 插件跑起来

本 App 能**原样加载** dsh 插件（不是重写）。细节见 `dsh-runtime.md`。

先用 `skill_plugin_dev_dsh_probe` 静态分析（只读、不执行）：

```
输入：插件根目录绝对路径
输出：license / 模块 / 工具契约 / 是否有 UI 或宿主改写痕迹 / verdict + dropped 清单
```

判读：

| verdict | 含义 | 怎么做 |
|---|---|---|
| 可直接加载 | 工具与能力都在支持面内 | 放进 `filesDir/plugins/` → 启用 |
| 部分可加载 | 有些模块依赖 dsh 桌面端 | 只启用能跑的那几个模块 |
| 不可加载 | 依赖 Electron / 桌面宿主 | 只能移植它声明的能力，不能原样跑 |

### 五个已验证的坑（复现过，别再踩）

1. **cwd** —— 启动时工作目录不在插件根，导致相对路径全错。宿主已修，但脚本里仍建议用 `__file__` 推算。
2. **result 类型** —— 工具答复必须是对象，不能是裸数组/字符串。
3. **串行** —— 同一插件的脚本调用是串行的；脚本里别假设能并发。
4. **就绪行** —— 服务型插件启动时会先打一行就绪协议，那一行不是 JSON，别当结果解析。
5. **provide** —— `ctx.provide` 没接上时插件「加载成功但全都跑不动」，错误在最深处才爆。

## 9.5 装插件、补声明、热重载：`plugin_*` 管理工具

写插件的人最常问的「装进去怎么让它生效」全靠这四个工具，别再靠重启 App：

| 工具 | 什么时候用 | 关键约束 |
|---|---|---|
| `list_plugins` | 先看现状：装了什么、启用了没、注册了几个工具、**加载错误原文** | 状态 `DISCOVERED / PENDING / ACTIVE / FAILED / DISABLED` |
| `inspect_plugin` | 看某个插件的细节（模块、能力声明、提示词段、钩子目标） | 只读 |
| `write_plugin_file` | **补/改**声明与脚本：`plugins/*.json`、`scripts/*`、`skills/**` | 只能写这三个子目录，必须是插件目录内的普通文件；写 package.json / cordis.patch.yml 会被拒 |
| `reload_plugins` | 改完立刻生效 | 先注销全部插件工具再重扫；失败原因落在 `list_plugins` 输出里 |

两个必须知道的事实：

- **导入 ≠ 启用**。文件放进 `filesDir/plugins/` 只是被扫描到；模型**不能自己启用插件**
  （启用要用户确认，高危 `provides` 还要单独授权），这一步必须用户点。
- `reload_plugins` 是**全量重扫**，不是只重载改过的那个：改一个插件会牵动所有插件重新注册。
  别在长任务跑到一半时调它。

## 10. 插件带前端界面

dsh 插件可以带浏览器端代码（`client.js`），宿主用迷你 React + 模块加载器 + 槽位跑它。

```js
window.__ModuleLoader__.load({
  id: 'my-plugin',            // ← 注册 id，**不一定等于包名**
  factory: (require) => {
    const exports = {}
    const React = require('react')
    const h = React.createElement

    exports.apply = (ctx) => {
      // 样式自己注入，记得登记撤销
      const tag = document.createElement('style')
      tag.textContent = '.my-panel{position:fixed;top:12px;right:12px;z-index:20}'
      document.head.appendChild(tag)
      ctx.effect(() => () => tag.remove())

      ctx.slots.inject('shell.overlay', () => ctx.slots.register(
        { name: 'shell.overlay', id: 'my-panel', order: 10 },
        () => h('div', { className: 'my-panel' }, 'hello'),
      ))
    }
    return exports
  },
})
```

### 10.1 三个可用槽位

| 槽位 | 位置 | 手机上的实际落点 |
|---|---|---|
| `shell.overlay` | 整屏浮层 | 透明绝对层（`pointer-events:none`，子元素 auto） |
| `sidebar.footer.action` | 侧栏底部按钮 | 右侧竖轨（手机没有侧栏） |
| `conversation.session.header.utilities` | 会话头部按钮 | 消息区右上角 |

注册时给 `{ name, id, order, label? }`；`order` 小的排前面。

### 10.2 ⚠️ 显隐必须你自己管
    
    **宿主不接管显示/隐藏。** 这是有意的，也是最容易踩错的一条。
    
    原生只提供一层：
    
    ```css
    .overlayLayer { position:absolute; inset:0; z-index:500; pointer-events:none; }
    .overlayLayer > * { pointer-events:auto; }
    ```
    
    透明、不吃点击、不做显隐。你的面板开不开、多大、能不能关，全由你自己的 state 决定：
    
    ```js
    let ui = { open: false }                      // ← 默认收起，理由见下
    const useUI = () => { /* 订阅 ui */ }
    
    // 开关按钮（注册到 sidebar.footer.action）
    h('button', { onClick: () => setOpen(!open) }, '⛨')
    
    // 面板本体（注册到 shell.overlay）
    h('div', { style: { display: open ? 'flex' : 'none' } }, ...)
    ```
    
    **不要**指望宿主给你一个「收起按钮」—— 那会把开关关在它控制的东西里面。
    （我们此前在聊天页犯过这个错：给面板外套 `display:none`，同时把它的开关
    也塞进那个壳里，结果插件默认打开的面板被藏了、开关也点不到。）
    
    #### 默认值请用收起（`open: false`）
    
    手机上 `open: true` 是坏默认：一大块浮层进场就压在聊天区上，用户第一反应是找关闭。
    推荐 `open: false`，让用户点一下顶部/侧栏的那个按钮再展开 —— 按钮本来就在那儿。
    
    这里有两件**不同**的事，别混：
    
    - **默认值** = 用户从没表过态时显示什么，写死在代码里（建议 `false`）；
    - **用户的选择** = 他点过之后要记住，否则关一次、下次进来又弹出来，等于没给开关。
    
    #### 记住用户的选择：`ctx.store`
    
    `apply(ctx)` 里的 `ctx.store` 是按插件隔离的持久化 KV（底层 localStorage，
    键 `dsh-plugin:<你的注册 id>:<key>`，插件之间互不可见），WebView 重建后仍在：
    
    ```js
    store.get(key, fallback)   // 没存过 → fallback；坏数据也 → fallback
    store.set(key, value)      // 自动 JSON 序列化；存不下静默降级，不影响界面
    store.remove(key)
    store.hook(key, initial)   // 返回一个「会自己记住」的 useState
    ```
    
    最短写法 —— 默认收起 + 记住选择：
    
    ```js
    // 组件里
    const [open, setOpen] = store.hook('open', false)()   // 默认 false，用户改过就用存下的
    h('button', { onClick: () => setOpen(!open) }, '⛨')
    ```
    
    **恢复必须发生在槽位注册之前**，否则先渲染默认态再跳回上次的值，会闪一下：
    
    ```js
    let ui = { open: false }
    let uiStore = null
    
    function apply(ctx) {
      uiStore = ctx.store || null                 // 老宿主没有 → 退化成「不记忆」，不炸
      if (uiStore) {
        const saved = uiStore.get('open', undefined)
        if (typeof saved === 'boolean') ui.open = saved
      }
      ctx.slots.inject('shell.overlay', () => ctx.slots.register(...))   // 之后才注册
    }
    
    const setUI = (patch) => {
      Object.assign(ui, patch)
      if (uiStore && 'open' in patch) uiStore.set('open', ui.open)
      // 通知订阅者重渲染……
    }
    ```
    
    排错 / 手工清状态（浏览器控制台）：`DshUiHost.storeOf('<注册 id>').remove('open')`。
    
    ### 10.3 定位：`fixed` 相对**视口**，不是槽位框
    
    这条以前写反过，改之前务必读完：
    
    - 页面给槽位容器**不建包含块**（`.plugin-slot-cell` 只有 `min-height: 0`），
      宿主给每条注册项套的 `.dsh-slot-cell` 也只有 `position: relative`（不裁剪、不 transform）。
    - 所以 `position: fixed` 的包含块就是**视口**，`window.innerWidth / innerHeight` 算出来的坐标是对的；
      聊天页的 WebView 已经由原生工具栏让开了状态栏，视口本身就是安全区。
    - **反例**：曾经给槽位写过 `contain: paint + transform: translateZ(0)`，本意是「让安全区 padding 管到浮窗」，
      结果 `contain: paint` 按**普通流高度**裁剪，而插件的 fixed 浮窗不贡献高度 → 框高 ≈ 0 →
      整块面板被裁成顶上一条（真机症状：「界面出来了，但缺了一大半」）。那条规则已经删掉，
      **别再加回来**。
    
    定位仍然建议用 `inset` / 百分比表达「贴哪一边」，但那是为了适配不同屏幕，不是为了迁就包含块。
    
    ### 10.3.1 每个槽位外面有一层包裹
    
    `slots.register` 的每一条都会被套进一个 `.dsh-slot-cell`（`position: relative`、`min-height: 20px`），
    出错时宿主也在这一层显示错误节点（不会因为一个组件崩了整个槽位空白）。
    
    所以：**这个 20px 是宿主给的，不是你的组件高度**；别指望「父元素高度 = 我的高度」，
    也别在这层上做 `overflow` 依赖。
    
### 10.4 命名空间：注册 id ≠ 包名

实例：包名 `dsh-purge-community`，注册 id 是 `dsh-purge`。
宿主按注册表里的真实 id 调用，不要拿目录名去猜。
页面侧通过 `hub.modules()` 拿真实 id 列表。

### 10.5 主题变量

dsh 的 CSS 变量宿主已经桥接到本 App 的变量上，可以直接用：

| dsh 变量 | 实际指向 |
|---|---|
| `--dsw-alias-bg-layer-1` | `--panel` |
| `--dsw-alias-bg-layer-2` | `--panel-2` |
| `--dsw-alias-bg-base` | `--bg` |
| `--dsw-alias-border-l1` / `l2` | 半透明白描边 |
| `--dsw-alias-label-primary` | `--fg` |
| `--dsw-alias-label-secondary` | 次要文字色 |
| `--dsw-alias-brand-primary` | `--accent` |

**别写死颜色**，否则深浅主题切换时会出现一块对不上的面板。

### 10.6 宿主暴露的全局

```js
window.DshUiHost = {
  React,                        // 迷你 React（createElement / useState 等）
  slots,                        // { register, inject, declare, renderInto, renderAll }
  bootClient(id),               // 跑某个已注册模块的 apply
  errors(),                     // 渲染期错误列表（排障用）
  refresh(),                    // 重铺所有槽位
  declareSlot(name),            // 页面声明「这个槽位有容器了」
  modules(),                    // 已注册的模块 id 列表
  storeOf(pluginId),            // 建一个按插件隔离的持久化 KV（ctx.store 的同一份）
}
```

槽位容器由页面用 `data-dsh-slot="<name>"` 声明。
**`declareSlot` 必须在 `bootClient` 之前**，否则 `slots.inject` 的回调永远挂不上。

### 10.7 加载顺序（页面侧）

```
① 取垫片 → eval（建 window.DshUiHost）
② 对每个 [data-dsh-slot] 调 declareSlot
③ 逐个插件：取代码 → eval（__ModuleLoader__.load 注册）→ bootClient 跑 apply
④ refresh() 重铺一遍
```

任何一步失败都只会 console.warn 并跳过 —— 插件界面坏了不影响聊天本身。

### 10.8 宿主到底给插件什么（这是全部，没有别的）
    
    `apply(ctx)` 拿到的 `ctx` **只有三个成员**：
    
    ```js
    ctx.effect(fn)   // 登记清理函数，卸载时逆序执行；fn 可以直接 return 一个清理函数
    ctx.slots        // { register, inject, declare, renderInto, renderAll }（见 §10.1）
    ctx.store        // 按插件隔离的持久化 KV（见 §10.2）
    ```
    
    **其它属性一律报错**，宿主不返回「万能桩」——这是有意的：桩会让插件以为拿到了服务，
    然后在更深处炸开。所以从 dsh 搬过来的 `ctx.logger` / `ctx.emit` / `ctx.service` / `ctx.http` /
    `ctx.settings` **全都没有**，得自己用 `console.log` / `fetch` 之类替代。
    
    ### 10.9 迷你 React 的能力面（只有这 7 个）
    
    ```
    createElement  useState  useEffect  useRef  useCallback  useMemo  Component
    ```
    
    - **没有 `Fragment`** —— `<>...</>` 会直接崩，多根节点请包一层 `div`。也没有 `ReactDOM`、
      没有 `Suspense`、没有 `forwardRef`、没有 `Context`。
    - `require` 的 seed 表**只有 `"react"`** 一个键：`require("react-dom")`、
      `require("@deepseek-ai/dsh-tools")` 一律抛错（报错里会带上「已经注册了哪些模块」帮你排查）。
      要引用自己插件里的别的文件，只能靠 bundle 自己写进同一个 factory，或让别的模块先
      `__ModuleLoader__.load({id})` 注册、再 `require("<那个 id>")`。
    - `key` 会被保留但不参与 diff 语义；列表重排可能整棵重建，别在列表项里做重量级副作用。
    
## 11. 排障

| 现象 | 先看什么 |
|---|---|
| 插件不出现 | `package.json` 是否合法；目录是否在 `filesDir/plugins/` 下 |
| 出现了但工具调不到 | 能力声明的 `target.id` 是否在 `cordis.patch.yml` 里；模块是否 `disabled: true` |
| 工具返回空 | 脚本是否真的 print 了东西；stderr 有没有报错 |
| 状态是 PENDING | `missing[]` 列了什么 —— 那是宿主没有的能力键，不是你的错 |
| provides 报「需要用户授权」 | 高危键（shell/subprocess/llm）要在插件详情页单独授权 |
| 钩子没生效 | `stage` 是否写成 `before_call`；`tools` 是否为空 |
| 面板空白 | 脚本输出是否符合 `{title, nodes}`；组件 type 是否在那 9 种里 |
| 禁用后还残留 | 你的撤销动作没登记进账本（看 §8） |
| **插件界面完全不出现** | 1) `clientBundles()` 里 `hasClient` 是 false → 这个包没有前端文件；2) 插件没启用；3) 看 `console.warn` 里 `[插件前端]` 前缀的日志 |
| **界面出现但点不动** | 你的容器有 `pointer-events:none` 却没给子元素 `auto` |
| **按钮能点但面板不出来** | 你把「关」写成了外层 `display:none`，而开关本身在那个外层里 |
| **面板位置不对** | `fixed` 的包含块是**视口**（不是槽位框），`window.innerWidth/innerHeight` 是对的。先查是不是父级被误加了 `contain: paint` / `transform` —— 那会连面板一起裁掉（见 §10.3） |
| **面板颜色和主题对不上** | 写死了颜色。用 `--dsw-alias-*`（见 §10.5） |
| **点了插件里的收起，壳还在** | 宿主层不该有壳。检查是不是有人在宿主里加了 `display:none` 外框 |
| **每次进来面板都自动弹出来** | 默认值写成了 `open: true`，或用户的选择没落盘 —— 见 §10.2：默认 `false` + `ctx.store` 记住 |
| **明明关过，下次又开** | `ctx.store` 没接（`uiStore = ctx.store || null`），或 `setUI` 里没 `uiStore.set('open', ...)` |

## 12. 红线

- 插件**不能**改宿主源码、不能改审批判定、不能改工具面白名单。
- `provides` 的脚本要自己做输入校验，宿主只做「不崩」的兜底。
- 不要往 `prompt` 里塞超过上限的内容（会截断，且截断在插件详情里可见）。
- 不要在脚本里读用户隐私目录（记忆库、会话历史）—— 那是工具该做的事，不是插件后端。
