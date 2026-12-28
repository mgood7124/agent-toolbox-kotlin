# 插件开发 Skill 索引（v3）

## 文件

| 文件 | 说明 |
|---|---|
| README.md | **主正文**：决策表、目录结构、能力声明全字段、三种 impl、provides 四类能力与 RPC 协议、钩子、面板组件、提示词与预设、卸载纪律、dsh 移植、插件前端、排障、红线 |
| quick_ref.md | 速查卡：最小可用插件、四张速查表、排障四步 |
| dsh-runtime.md | 把真实 dsh 插件原样跑起来的实现与五个坑 |
| dsh-comparison.md | dsh 与本 App 的概念对照与三条移植路线 |
| skill.json | 元数据 + 两个脚本的声明 |
| scripts/dsh_probe.py | 静态分析 dsh 插件目录（只读不执行），输出可移植性 JSON |
| scripts/scaffold.py | 生成插件骨架（tool / panel / hook / client / full），client 带默认收起的前端 |

## 维护这套技能时注意（给未来的自己）

技能在磁盘上有**两份**：

| 位置 | 作用 |
|---|---|
| 仓库 `app/src/main/assets/skills/plugin-dev/` | 打包进 APK，装机后才有 |
| 运行期 `filesDir/skills/plugin-dev/` | 当前这台设备**实际加载**的是这份 |

`SkillManager.discoverAndLoad()` 的顺序是：先把 assets 里**缺失**的技能目录种子解压到 filesDir（**已存在就整目录跳过**），
然后**优先**从 filesDir 扫，同名的 assets 直接不要了。所以：

- 只改仓库 assets → **重装 APK 后才会生效**，当前设备上仍是旧版；
- 改了要马上生效，得同时改 `filesDir/skills/plugin-dev/` 下的同一份文件，然后触发一次重扫（打开技能页 / 装个技能 / 换预设都会 `rescanSkills()`）。
- 两边内容写成一致，别让它们漂移 —— `skill_info` 读的是 filesDir 那份。

顺带一个坑：`write_file` 对 `filesDir/skills/` 与 `filesDir/plugins/` 会 EACCES（权限不同），
要改这两处得先写到仓库目录（`/storage/emulated/0/Work/agent-toolbox-kotlin/.sync/`），再用 `run_bash` 的 `cp` 覆盖过去。

## 怎么用

- 用户说「写个插件 / 加个工具」→ 先读 §0 决策表判断该不该写成插件，再 `scaffold` 出骨架；
- 用户拿来 dsh 插件目录 → 先跑 `skill_plugin_dev_dsh_probe`，按 verdict 决定是否原样加载；
- 用户说「装了不生效 / 工具调不到」→ 直接跳 README §11 排障表。

## v3 相对 v2 的变化

- 新增 `provides[]`（四类系统能力 + RPC 协议 + 授权模型）与加载状态 PENDING；
- 新增 `ui[]` 面板的完整组件清单（9 种 type，之前写成 7 种）；
- 新增钩子的**真实约束**：只支持 `before_call`，没有 post；
- **重写 §10 插件前端界面**：三个可用槽位、宿主不接管显隐、`fixed` 包含块是槽位、
  `--dsw-alias-*` 主题变量桥接、加载顺序四步；
- **v3.1 显隐约定**：默认值用 `open: false`（收起），用户的选择靠新加的 `ctx.store`
  （按插件隔离的持久化 KV，`hook(key, initial)` 可直接当 useState）记住；
  恢复必须在槽位注册之前，否则会闪一下默认态；
- 排障表补 6 条前端专有症状（不出现 / 点不动 / 位置偏 / 颜色不对 / 壳还在）；
- 删除「插件不能改 UI」这句 —— 早已不成立；
- 删除对 `_plugin_panels` 聚合页的引用 —— 该页已删，现在只有 `dsh-purge-community-ui`。
## v3.2（本轮）补的是什么

对着**实现**逐条核过一遍（不是看文档互相抄），改了 5 处会直接写坏插件的错误，补了 5 处缺失：

**错的**：

1. §10.3 「`fixed` 的包含块是槽位框」—— 反了。槽位不建包含块（`contain:paint` 会把面板裁成一条，真机事故），`fixed` 相对视口，`window.innerWidth` 才对；
2. §0/§6 「7 种组件」→ 实际 9 种；
3. §5 钩子改写参数写 `allow+arguments` → 实际只认 `rewrite`（写 `allow` 会静默丢掉 arguments）；
4. §2 「`target.id` 必须在 `cordis.patch.yml` 里」→ 实际不做这个关联，唯一过滤是 patch 里的 `disabled: true`；
5. §1 「纯 `plugin.json` 简化包」→ 没有这个文件；「没有 package.json」时用目录名当包名。

**补的**：§3 工作目录 / `__file__` 的真实行为（工具脚本原先 `python3 -c` 下 `__file__` 为 None、cwd 为 `/`，本轮已改成「cd 插件根 + 按路径执行」并由 `PluginScriptInvocationTest` 锁住）；§6.1 面板脚本的 `{action,panel,id}` 输入与硬上限；§4 provides 的 `call` 分派字段与 `path/deny/none` 三选一；§9.5 `plugin_*` 四个管理工具；§10.8/10.9 `ctx` 只有 `effect/slots/store`、迷你 React 只有 7 个 API 且 `require` 只有 `react`。
