# 插件化改造方案（档位 A：工具注册去中心化）

> 依据：`docs/harness-plugin-architecture-review.md` 的结论——**做 A、观望 B、暂不做 C**。
> 本文给出档位 A 的具体实施方案。

---

## 1. 要解决的问题

`app/src/main/java/com/mcp/composition/ToolCatalog.kt` 目前有 70+ 个 import、133 行连续的 `add(...)`：

```kotlin
add(calculator())
add(currentTime())
add(stringLength())
add(httpRequest())
add(webSearch())
add(runBash(context))
add(runBashPersistent(context))
// ... 连续 130+ 行
```

这带来四个具体后果：

1. 新增工具必须改 `ToolCatalog`（公共文件，多人协作易冲突）；
2. 无法按场景裁剪加载；
3. 没有卸载/重载概念；
4. 第三方无法在不 fork 的前提下加工具。

---

## 2. 目标形态

引入 `ToolModule` 接口，每个模块自己声明贡献哪些工具、依赖哪些能力：

```kotlin
interface ToolModule {
    /** 模块名，用于日志与冲突诊断。 */
    val name: String

    /** 贡献的工具定义。ctx 由宿主注入（Context / Toolbox / McpRemoteRegistry 等）。 */
    fun contribute(ctx: ToolModuleContext): List<ToolDef>
}
```

`ToolCatalog` 退化为「按序加载模块 + 应用预设白名单」：

```kotlin
class ToolCatalog(
    private val modules: List<ToolModule>,
    private val toolboxProvider: () -> Toolbox,
    private val mcpRegistryProvider: () -> McpRemoteRegistry,
) {
    fun build(): List<ToolDef> {
        val ctx = ToolModuleContext(context, toolboxProvider, mcpRegistryProvider)
        return modules.flatMap { it.contribute(ctx) }
    }
}
```

---

## 3. 模块划分（按现有文件分组）

| 模块 | 覆盖的工具 |
|---|---|
| `FileToolsModule` | read_file / write_file / edit_file / multi_edit / delete_file / copy_file / move_file / glob / grep / search_files / search_and_read / get_block / delete_range / undo_edit / list_files |
| `ShellToolsModule` | run_bash / run_bash_bg / run_root / run_code / run_bash_persistent / persistent_bash_* |
| `TaskToolsModule` | async_task_* / bash_task_* |
| `BrowserToolsModule` | browser_* / browser_devtools / browser_download |
| `TodoToolsModule` | list_todos / add_todo / update_todo / import_todos / delete_todo |
| `AgentToolsModule` | delegate_to_agent / agent_* / list_agents |
| `McpToolsModule` | mcp_list_servers 等（依赖 mcpRegistryProvider） |
| `SkillToolsModule` | skill_list / skill_info / skill_* |
| `WebToolsModule` | web_search / http_request |
| `MediaToolsModule` | read_image（唯一读图入口）/ transcribe_audio / text_to_speech |
| `DiagnosticsModule` | log / proot_status / dependency / quality / diff |

---

## 4. 与预设白名单的关系（不变）

预设 JSON 的 `restricted` + `allowedTools` 机制**完全保留**，继续作为裁剪入口：

```json
{
  "restricted": true,
  "allowedTools": ["run_code", "read_file", "write_file"]
}
```

`ToolCatalog` 加载完所有模块后，仍按白名单过滤。这样档位 A 是**纯结构性改动**，不改变任何运行时行为。

---

## 5. 实施步骤

1. 定义 `ToolModule` 与 `ToolModuleContext`（新增文件，不动现有代码）；
2. 按上表把 `ToolCatalog` 的 133 行 `add()` 拆到各模块（机械搬运）；
3. `ToolCatalog` 改为遍历模块；
4. 跑 `assembleDebug` + 现有测试，确认 `build()` 产出的工具列表与改动前**逐项一致**；
5. 提交。

**第 4 步是关键验收点**：可以用一个临时测试打印工具名列表，改动前后对比，完全一致才算通过。

---

## 6. 明确不做的事

- 不改 `ToolDef` / `tool()` DSL（那是 tool-compiler 的契约）；
- 不改预设 JSON 格式；
- 不引入运行时动态加载（那是档位 C，已判定不做）；
- 不给模块加生命周期（等真有卸载需求再说，避免过早抽象）。

---

*本文档同时用于验证「code 块内含三反引号」的剥离修复——上面第 1 节与第 2 节的代码块内都含 ``` 围栏。*
