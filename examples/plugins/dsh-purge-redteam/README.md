# dsh-purge-redteam —— 红队资产库插件（移植自 dsh-purge）

> 上游：<https://github.com/kingcharleslzy-ai/dsh-purge>（MIT）。本目录是它 lib/redteam + skills/redteam
> 在本 App 插件格式下的等价重写，**不是原插件本身**。

## 一句话

把一次攻防演练里散落在各处的成果收进一个本机 SQLite：资产、端口、漏洞、凭据、访问会话、
WebShell、隧道、HTTP 证据、攻击链步骤、按官方规则的计分板，外加 23 份侦察/渗透作业技能。

## 为什么要重写，而不是原样装

| 上游形态 | 本 App 能不能吃 | 处理 |
|---|---|---|
| 86 条宿主补丁（改 DSH 自己的 JS：审批门、沙箱、提示词） | 不能，没有那些文件 | 不移植，见 docs/dsh-purge-port-review.md |
| UI 半（左栏整页面板、React 组件） | 不能，没有 DOM 渲染入口 | 改写成宿主面板协议（7 种组件，scripts/panel.py） |
| ctx.effect / ctx.on 钩子 | 不能，没有对应接缝 | 去掉；本插件只做「工具 + 技能 + 面板」 |
| lib/redteam（27k 行 JS，64 个工具 + SQLite） | 能，但要走脚本通道 | 重写成 Python + SQLite，工具契约对齐 |
| skills/redteam（23 份 md） | 能，原样喂 | 换个 frontmatter，工具名映射成上面的 68 个 |

## 目录

```
dsh-purge-redteam/
  package.json                    # 包名 / 版本 / license / dsh.bundle.patch
  cordis.patch.yml                # 模块清单（宿主只读 id / name）
  plugins/dsh-purge-redteam.json  # 能力声明：68 个工具 + 1 块面板（生成物）
  scripts/
    rt_main.py                    # ★ 工具定义表：名字 / 参数 / 顺序 / 说明（唯一事实源）
    rt_core.py                    # 路径定位、SQLite 表结构、得分点播种
    rt_rt.py                      # 通用函数 + 计分去重引擎（对齐上游 score-rules.js）
    rt_ops.py                     # 资产/漏洞/凭据/访问/入口 落库
    rt_score.py                   # 计分、POC、战报（面板转调到 panel_render.py）
    panel_render.py               # 面板：6 个页签 + 表格（概览/资产/漏洞/入口/证据/计分）
    rt_dispatch.py                # 工具名 → 实现函数（含启动时的覆盖自检）
    rt_sess.py                    # 会话绑定 / 并发槽位（对齐上游 session_* / agent_slot）
    rt_extra.py                   # 资产画像 / 关系图 / 时间线 / 漏洞与凭据补充
    rt_ev.py                      # 证据链（可验证断言账本，参数与结果各算哈希）
    rt_chain.py                   # 攻击链 / 攻击文件 / 路径推演
    rt_kb.py                      # POC 知识库的列表 / 更新 / 复用
    rt_unk.py                     # 未解之谜（未知项记账与结案）
    rt_misc.py                    # 网段 / web / 域名 / 截图 / 计分点补充
    rt_boot.py                    # 统一入口（宿主把正文交给 python3 -c）
    panel.py                      # 面板入口（stdin 收请求 → stdout 出组件树）
    rt_t_*.py                     # 68 个工具的入口薄壳（生成物）
    gen_capability.py             # 改完 rt_main.py 后跑一次，重生成声明与薄壳
    port_skills.py                # 从上游 skills/redteam 重新移植技能
  skills/redteam-*/               # 23 个技能，每个目录 = skill.json + 同名 .md
  data/（运行时生成）              # redteam.db + state.json + rules.json
```

## 安装

```sh
cp -r examples/plugins/dsh-purge-redteam /data/user/0/com.mcp/files/plugins/
# 然后让模型调用 reload_plugins，再到插件页打开开关（导入 ≠ 启用）
```

## 数据落在哪

<插件根>/data/redteam.db（WAL），一个库装多个靶标，用 engagement 列隔离；
state.json 记当前靶标。库和 state 都不进仓库 —— 里面是明文凭据。

## 计分口径（照抄上游，别自己改）

- service：同一（资产, 端口）只算分值最高的一条；http://h/x 与 http://h:80/y 视为同一服务，
  但没有端口时不补 80/443 —— 补了会把不同服务并成一个，白吃成果；
- system：同一（资产名, 端口）只算最高一条；
- target：整个靶标只算一次（突破网络边界那几条）；
- none：按台/卡/节点累加；
- self_created=1 的命中不计分（自己注册的账号不算拿到权限）；
- 上限 cap 针对单个靶标，0 = 不限。

得分点表不在代码里：data/rules.json（从上游 score-rules.js 导出，25 条 + G1–G8）。
规则改版只需换 JSON，不用改代码。

## 改工具时注意

1. **只改 rt_main.py 的定义表**，然后 python3 scripts/gen_capability.py。
   能力声明与 68 个入口薄壳都是生成物 —— 手改必然与参数顺序漂移，
   而漂移的表现是「模型传了参数、脚本按错位读」，静默出错。
2. 参数类型速记：s 字符串 / i 整数 / n 数字 / b 布尔 / a 数组(JSON) / o 对象。
   数组与对象参数以 JSON 文本传给脚本，脚本里用 R.jload() 还原。
3. 脚本里不要用相对路径：宿主用 python3 -c 执行正文，**没有 __file__**，
   工作目录也不固定。入口薄壳已经做了「环境变量 → 固定路径 → glob」三级定位。
4. 新工具要同时做三件事：定义表加一条、rt_ops.py 或 rt_score.py 写实现、
   rt_dispatch.py 的 HANDLERS 注册。漏第三件会在调用时报「已声明但还没实现」。

## 与上游的差异（明确的减法）

- 工具数 **68 个**（上游 64 个 + 本移植为「列表/更新」补齐的 4 个），
  逐个对齐上游的工具契约，不再做减法：截图证据库、待确认清单、并发槽位都已实现。
  唯一形变是运行时（TS/Cordis → Python 脚本 + SQLite），语义逐条保留。
- 数据表 **27 张**（上游 23 张 + 本移植的 engagement / evidence / unknown / tag 补充），
  字段与上游 schema.js 逐项对齐；每张业务表多一个 engagement 列做单库多靶标隔离。
- 技能里出现的旧工具名已被 port_skills.py 映射；对不上的一律换成一句「本机没有，用什么替代」，
  不静默删除 —— 否则模型会去调不存在的工具。
- 面板从「左栏整页 + React」变成「输入区一枚胶囊」。
  协议 v2 新增了 `table` 与 `image`，于是上游那种「多页签 + 列表」的结构能对等还原：
  概览 / 资产 / 漏洞 / 入口 / 证据 / 计分，每页一张表。页签切换就是 `press` 回传（`tab:xxx`），
  宿主不引入页签状态机。仍不支持：自由布局、自定义样式、图片以外的媒体、面板内直接跑工具。

## 许可

上游 MIT，本目录同样 MIT。移植保留了上游的语义与文档正文，
改动集中在运行时形态（TS/Cordis → Python/脚本）与展示层。
