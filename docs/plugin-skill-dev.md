# 插件与技能开发指南

> 面向**写扩展的人**（也包括让模型自己补扩展的场景）。读完能做出：一个只回常量的插件、
> 一个带脚本工具的插件、一个带技能（Markdown 知识 + 可执行脚本）的插件。
>
> 系统实现的准确描述见 [`plugin-system.md`](plugin-system.md)；本文只讲「怎么写出一个能跑的东西」。

---

## 0. 先选对扩展方式

| 你想做的事 | 用什么 | 落地位置 |
|---|---|---|
| 给模型加一个**新工具**（可执行） | 插件能力声明 + `script` / `mcp` / `static` | `plugins/<模块>.json` |
| 给模型一套**知识/流程**（不执行） | 技能（Markdown） | `skills/<名字>/README.md` |
| 知识 + 配套脚本 | 技能 + `skill.json` 的 scripts | `skills/<名字>/` |
| 接一个现成的 MCP 服务器 | 插件的 `mcp.json` | `plugins/<插件>/mcp.json` |
| 改宿主的工具注册、界面、审批流程 | **不支持** | 只能改宿主源码 |

一句话：**插件 = 能力包（工具 / MCP / 技能）**，**技能 = 知识 + 可选脚本**。
插件可以带技能，技能不能带插件。

---

## 1. 五分钟：最小可跑插件

只要一个目录 + 一个 JSON 文件。`<插件目录>` 放在 `filesDir/plugins/` 下，名字随意：

```
plugins/hello/
  plugins/hello.json        ← 能力声明（文件名随意，*.json 都会被读）
```

`plugins/hello.json`：

```json
{
  "target": { "id": "hello" },
  "tools": [
    {
      "name": "hello_who",
      "description": "向指定的人打招呼（示例插件）",
      "parameters": {
        "name": { "type": "string", "required": true, "description": "名字" }
      },
      "impl": { "kind": "static", "output": "你好，{name}！" }
    }
  ]
}
```

然后在 App 的**插件页**点「重扫」→ 卡片出现 → 打开开关 → 确认启用。
模型就能调用 `hello_who` 了。

> 没有 `package.json` 也能加载：插件 id 退回目录名。补 `package.json` 只是为了让列表显示
> 版本、描述、许可证，并且能用 dsh 的 `cordis.patch.yml`。

---

## 2. 插件目录结构

```
filesDir/plugins/<目录名>/
  package.json              # 可选：name / version / description / license / dsh.bundle.patch
  cordis.patch.yml          # 可选：dsh 的模块清单（insert / remove / replace）
  plugins/<任意名>.json      # 能力声明，一份可声明多个工具
  scripts/*.sh|*.py|*.js    # script 工具的实现
  skills/<技能名>/           # 插件附带的技能（正文 + 可选脚本）
  mcp.json                  # 声明要连接的 MCP 服务器
```

**插件 id** 来自 `package.json` 的 `name`（缺省用目录名）。两者可以不同，
例如 id 是 `@acme/dsh-auto-review`、目录是 `dsh-auto-review`。
所有按 id 找目录的操作都走 `PluginManager.rootOf(id)`，不要自己拼路径。

`cordis.patch.yml` 的最小写法：

```yaml
insert:
  - id: auto-review
    name: '@acme/dsh-auto-review'
    config:
      level: strict
```

支持 `insert` / `remove` / `replace` 三个顶层节点，条目字段 `id` / `name` / `config` / `disabled`。
`disabled: !!js process.platform !== 'android'` 只识别**白名单形态**（平台判定、
`!ctx.get(...)`、`dshHomePath(...)`），其余表达式一律按「禁用」处理 —— 不执行第三方 JS。

---

## 3. 能力声明

```json
{
  "target": { "id": "auto-review", "name": "@acme/dsh-auto-review" },
  "tools": [
    {
      "name": "review_diff",
      "description": "审阅一段统一 diff，返回问题清单",
      "parameters": {
        "diff":  { "type": "string", "required": true, "description": "统一 diff 文本" },
        "level": { "type": "string", "enum": ["low", "high"], "description": "严格程度" },
        "files": { "type": "array", "items": { "type": "string" }, "description": "限定文件" }
      },
      "impl": {
        "kind": "script",
        "interpreter": "bash",
        "entry": "scripts/review.sh",
        "timeout": 120
      }
    }
  ]
}
```

| 字段 | 说明 |
|---|---|
| `target.id` / `target.name` | 对应 patch 条目的 `id` 或包名；两者有一个匹配即可 |
| `tools[].name` | 最终工具名；只保留 `[A-Za-z0-9_]`，其余替换成 `_`，数字开头加 `p_` |
| `tools[].description` | 模型看到的说明。会加 `[插件 id]` 前缀 |
| `tools[].parameters` | 见 §5；**未写 `required` 即视为可选**（与 dsh 一致） |
| `tools[].impl` | 见 §4 |

同名工具**不会覆盖**：已有同名工具（内置或别的插件）时该条跳过，原因记在插件详情页。
工具名要足够具体，别用 `run`、`search` 这种泛词。

---

## 4. 三种执行方式

### 4.1 `script`

```json
"impl": { "kind": "script", "interpreter": "bash", "entry": "scripts/review.sh", "timeout": 120 }
```

- `entry` 相对**插件根目录**，不能越出插件目录；
- 脚本正文由宿主读出，经 stdin 交给解释器（`bash -s` / `sh -s` / `python3 -c` / `node -e`）；
- 参数按**声明顺序**作为位置参数传入：

| 解释器 | 取参数 |
|---|---|
| `bash` / `sh` | `$1`、`$2`… |
| `python3` | `sys.argv[1:]` |
| `node` | `process.argv.slice(1)` |

- 标量参数直接传字面量；`array` / `object` 参数传 **JSON 文本**（`["a","b"]`）；
- 未传的可选参数是空字符串，不是「不传」——脚本里用 `[ -z "$1" ]` 判断；
- 超时默认 300 秒，超时后整条命令被终止；
- stdout 即工具结果；stderr 只进日志。失败时返回 `{"error":"..."}`。

脚本运行在 PRoot 的 Debian 环境里，与 `run_bash` 同一条通道。需要什么依赖，
在技能里用 `requirements.txt` / `apt-requirements.txt` 声明（插件脚本没有自动装依赖，
请在脚本里检测并给出可读报错，或把依赖写进技能目录）。

### 4.2 `mcp`

```json
// mcp.json
{ "servers": [ { "id": "review", "url": "http://127.0.0.1:3000/mcp", "token": "" } ] }

// 能力声明
"impl": { "kind": "mcp", "server": "review", "tool": "review_diff" }
```

`server` 必须与 `mcp.json` 的 `id` 对上；`tool` 是远端服务器上的工具名。
参数原样透传（JSON 对象），结果原样返回。

### 4.3 `static`

```json
"impl": { "kind": "static", "output": "你好，{name}！今天是 {date}。" }
```

`{参数名}` 会被替换成实参。适合清单、模板、固定提示词这类无副作用的工具。
没有占位符时就是一段常量。

---

## 5. 参数 schema

| 字段 | 取值 | 说明 |
|---|---|---|
| `type` | `string` / `integer` / `number` / `boolean` / `array` / `object` | 缺省 `string` |
| `required` | `true` / `false` | **缺省 false** |
| `description` | 字符串 | 模型据此决定怎么填，写具体 |
| `enum` | 字符串数组 | 限定取值 |
| `items` | `{ "type": "..." }` | `array` 的元素类型 |

`array` / `object` 会以 JSON 文本交给脚本，同时在工具签名里保持数组/对象类型
（不会被降级成字符串，否则模型会传 `"[\"a\"]"` 这种转义文本）。

---

## 6. 技能

技能是**给模型看的文档**，可选带脚本。

```
skills/<目录名>/
  skill.json           # 元数据 + 脚本声明（可选）
  README.md            # 技能正文（优先）
  *.md                 # 其余 Markdown 按字母序拼接，index.md 最后
  scripts/*            # skill.json 里声明的脚本
  requirements.txt     # pip 依赖（可选）
  apt-requirements.txt # 系统依赖，每行一个包（可选）
```

### 6.1 skill.json

```json
{
  "name": "git-review",
  "version": "1.0.0",
  "description": "按团队规范审阅 git diff",
  "author": "acme",
  "requires": [],
  "minApp": "1.0.1",
  "scripts": [
    {
      "name": "changed_files",
      "description": "列出某次提交改动的文件",
      "entry": "scripts/changed.sh",
      "interpreter": "bash",
      "timeout": 60,
      "params": [
        { "name": "rev", "type": "string", "description": "提交或范围，如 HEAD~1..HEAD", "required": false }
      ]
    }
  ]
}
```

| 字段 | 说明 |
|---|---|
| `name` | 技能名，`/skill <name>` 用它；**可以与目录名不同** |
| `description` | 出现在系统提示词的技能清单里 |
| `requires` | 依赖的其它技能名；缺失只告警、不阻断加载 |
| `minApp` | 最低宿主版本；低于它只告警 |
| `scripts[].name` | 脚本名；注册出的工具是 `skill_<技能名>_<脚本名>` |
| `scripts[].interpreter` | `bash` / `sh` / `python3` / `node` / `wasm` |
| `scripts[].timeout` | 秒；`0` 表示用全局默认 |
| `scripts[].background` | `true` = 常驻任务，立即返回 `bg_` 开头的任务 ID，用 `bash_task_status` / `bash_task_logs` / `bash_task_kill` 管理 |
| `scripts[].params` | 仅 `string` / `integer` / `number` / `boolean`（技能脚本不支持数组/对象） |

### 6.2 正文怎么被用

- `/skill git-review`：把目录下所有 `.md` 拼起来注入本轮请求（README 优先、index 最后）；
- 系统提示词里只列**名字 + 描述**，不注入正文（省 token，靠 `/skill` 按需加载）；
- 同名技能：用户目录 > 插件 > 内置。

**写正文的建议**：开头一段说清「什么时候用这个技能」，中间给步骤与命令，
结尾给验收标准。模型是按需读的，不要写寒暄和背景故事。

### 6.3 依赖

`requirements.txt` 每行一个 pip 规格（支持 `pkg==1.2.3`、`pkg>=1`）；
`apt-requirements.txt` 每行一个 apt 包。首次加载时安装，装好后按「环境世代 + 声明内容」
做指纹缓存，不会每次启动重装。安装失败不阻断技能加载，只记日志并在技能页提示。

---

## 7. 完整示例：带技能与脚本的插件

```
plugins/team-review/
  package.json
  plugins/review.json
  scripts/diffstat.sh
  skills/review-guide/
    skill.json
    README.md
```

`package.json`：

```json
{
  "name": "@acme/dsh-team-review",
  "version": "0.1.0",
  "description": "团队评审：一个 diffstat 工具 + 一份评审规范",
  "license": "MIT",
  "dsh": { "bundle": { "patch": "cordis.patch.yml" } }
}
```

`plugins/review.json`：

```json
{
  "target": { "name": "@acme/dsh-team-review" },
  "tools": [
    {
      "name": "review_diffstat",
      "description": "统计 diff 的改动规模，按文件分组",
      "parameters": {
        "diff": { "type": "string", "required": true, "description": "统一 diff 文本" }
      },
      "impl": { "kind": "script", "entry": "scripts/diffstat.sh", "timeout": 60 }
    }
  ]
}
```

`scripts/diffstat.sh`：

```bash
#!/usr/bin/env bash
# $1 = diff 文本（可能为空）
set -euo pipefail
if [ -z "${1:-}" ]; then
  echo '{"error":"缺少 diff"}'
  exit 0
fi
printf '%s\n' "$1" | grep -E '^(diff --git|\+\+\+|---)' | head -50
```

`skills/review-guide/README.md`：

```markdown
# 团队评审规范

当用户要求「按团队规范评审」时使用本技能。

1. 先调 `review_diffstat` 看改动规模；
2. 超过 400 行的改动先要求拆分；
3. 逐文件检查：命名、错误处理、测试；
4. 输出「必须改 / 建议改 / 可以不改」三档，每条给出文件与行号。
```

`skills/review-guide/skill.json`：

```json
{
  "name": "team-review",
  "description": "团队评审规范与 diffstat 工作流",
  "scripts": []
}
```

启用插件后：模型能看到 `review_diffstat` 工具；`/skill team-review` 注入评审规范；
系统提示词的「已启用的知识技能」里会出现 `team-review`。

---

## 8. 生命周期与授权

```
导入目录 → 重扫 → 出现在插件页（未启用）
                    ↓ 用户打开开关 + 确认
                 注册工具 / 加载技能
                    ↓ 关闭开关
                 注销工具 / 技能正文不再可 /skill
                    ↓ 卸载（仅用户目录）
                 删目录 + 清开关
```

- **用户目录插件默认禁用**，必须由真人在插件页确认；
- **内置插件**（`assets/plugins`，随 APK 签名）默认启用，只能禁用不能卸载；
- 模型侧的 4 个工具（`list_plugins` / `inspect_plugin` / `write_plugin_file` / `reload_plugins`）
  可以**写文件**，但没有「启用」入口 —— 授权只能由真人完成；
- `write_plugin_file` 只能写 `plugins/`、`scripts/`、`skills/`，路径不能含 `..`，
  内置插件只读。

---

## 9. 调试

| 现象 | 先看什么 |
|---|---|
| 插件不出现 | 目录是否有 `package.json` 或 `plugins/*.json`；是否在 `filesDir/plugins/` 下 |
| 出现了但工具没注册 | 插件是否已启用；详情页的「缺能力声明」；工具名是否冲突 |
| 工具调不到 | 是否被工具开关或预设白名单挡掉（设置页 / 预设）；`list_plugins` 会显示注册数 |
| 脚本报「不存在」 | `entry` 相对插件根；大小写；是否写进了 `scripts/` |
| 脚本收到空参数 | 数组/对象参数是 JSON 文本；可选参数是空串；参数顺序按声明顺序 |
| 技能 `/skill` 找不到 | 插件是否启用；目录里是否有 `.md`；技能名以 `skill.json` 的 `name` 为准 |
| 中文乱码 | 所有文件按 UTF-8 保存；CRLF 会被归一化，但不要混用编码 |

日志：

```bash
adb logcat -s PLUGIN SKILL
```

`PLUGIN` 会打印「已加载 / 未启用 / 工具名冲突 / 解包内置插件」；`SKILL` 打印技能加载与脚本注册。

模型侧自查：

```
list_plugins            # 全部插件、状态、来源、工具数、错误
inspect_plugin <id>     # 单个插件：模块、能力声明、技能、MCP、已注册工具、问题
```

---

## 10. 发布清单

- [ ] `package.json` 填 `name` / `version` / `description` / `license`（无 license 会在详情页提示「不可再分发」）
- [ ] 工具名带上插件语义前缀，避免与内置工具撞名
- [ ] 每个参数写 `description`，可选的写清默认行为
- [ ] 脚本对空参数、超时、非零退出码都有可读输出
- [ ] 技能正文写清适用场景与验收标准
- [ ] 在真机上完整走一遍：导入 → 启用 → 调用 → 禁用 → 卸载
- [ ] 确认没有把密钥、Token 写进插件目录

---

## 11. 能力边界（明确不支持）

| 想做的事 | 为什么不行 |
|---|---|
| 渲染自定义界面（`client-ui`） | 宿主没有对应渲染入口；`CLIENT_UI` 条目会被跳过 |
| 改写会话、存储、系统提示词组装 | `HOST_MODIFICATION` 会被跳过；宿主只读声明，不执行插件代码 |
| 拦截 / 改写**其它工具**的调用与结果 | 没有 `tools/pre-execute` 钩子（见 `plugin-system.md` 完成度表） |
| 用 JS/TS 写工具实现 | 不跑 JS 运行时；用 `script` 走 bash/python/node，或包成 MCP |
| 声明细粒度权限（只读某个目录等） | 格式不解析 `permissions`；脚本权限等同 `run_bash` |
| 让模型自行启用插件 | 启用只能由真人在插件页确认 |

需要以上能力时，只有两条路：把能力重写成脚本/MCP，或改宿主源码并重新发版。

---

## 12. 相关文档

- [`plugin-system.md`](plugin-system.md)：插件系统的真实实现、注册门控、完成度
- [`plugin-feasibility-and-design.md`](plugin-feasibility-and-design.md)：早期设计稿（部分未实现，以 plugin-system 为准）
- [`dsh-plugin-porting-design.md`](dsh-plugin-porting-design.md)：从 dsh 包到本宿主的移植判断
