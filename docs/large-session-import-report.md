# 大文件会话导入 → 黑屏/卡死 诊断与处置报告

> 范围：`app/src/main/java/com/mcp/Tabs.kt`（导入入口与历史注入）、`SessionTransfer.kt`、`core/.../SessionMarkdown.kt`、`data/.../PersistenceCoordinator.kt`、`app/src/main/assets/chat.html`
> 结论：导入路径**没有任何体积/字节上限**，且**全部 IO + 解析跑在主线程**，最后把整份历史塞进**一个超长 evaluateJavascript 字符串**并**在 WebView 主线程同步渲染**。三者叠加即「黑屏 + 界面卡死」。现有分页只按条数（50 条）切、不按字节，对超大消息完全失效。

## 一、现状链路（代码位置）

1. `Tabs.kt:741 importSessionFromUri(uri)`
   `lifecycleScope.launch { ... }` —— 默认 `Dispatchers.Main.immediate`，**后续每一步都在主线程**。
2. `SessionTransfer.kt:69 readImportedText`
   `ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }`
   → 一次性把整个文件读成一个 String，**无大小预检 / 无读取上限 / 无超时**。
3. `SessionTransfer.kt:78 parseImported` → `SessionMarkdown.decode(text)`
   - `md.replace("\r\n","\n")`：**复制一份全文**（20MB 文件立刻多占 20MB）
   - 正则 `findAll(text).toList()`：为每个块保留 MatchResult + 子串（又一份峰值）
   - 仍在主线程：文件越大 ANR 越久
4. `Tabs.kt:~770 LocalStore.rebuildMessages` → `PersistenceCoordinator.rebuild`（`data/.../PersistenceCoordinator.kt:127`）
   `materializeText(meta, events)` 先**拼出整份会话文本**再 `backend.write`；同步、主线程、全量重写。
5. `Tabs.kt:2012 messagesHistoryJsonPaginated` + `Tabs.kt:1758`
   `evalFor(session.id, "window.onHistory($histJson, ...)")`
   → **一整坨 JSON 走一次 IPC**：Java 侧先分配巨大字符串，WebView 侧再 JSON.parse 一遍。
6. `chat.html:3631 list.forEach(m => renderHistoryMessage(m, "append"))`
   → **同步 for 循环**逐条 markdown 解析 + 代码高亮 + DOM 插入，之后才 `recomputeVisibility()` / `scrollToBottom()`；**无分帧、无虚拟列表、无 content-visibility**。

## 二、为什么表现为「黑屏」

三层原因，现象相似但根因不同：

| 层 | 机制 | 用户看到 |
|---|---|---|
| 主线程 IO/解析 | 读 text + replace 副本 + 正则匹配 + 全量重写磁盘，几十秒级阻塞 → ANR | 界面**定格卡住**，随后 ANR 或直接黑掉 |
| 内存峰值 | 文件文本 + replace 副本 + MatchResult 列表 + 每块子串 + JSON 字符串 ≈ **3~5 倍文件大小** | 低内存机型 OOM / Activity 重建 → 闪黑 |
| WebView 渲染进程 | 超大 JS 字符串 + 同步渲染上千节点 + 高亮 → renderer 进程被系统杀死 | **纯黑/纯白 WebView**：页面没了，Activity 还在 |

「黑屏」最像第三层：WebView 的 renderer 是**独立进程**，被杀后容器只剩空白，Kotlin 侧不崩也不报错——除非注册 `onRenderProcessGone`。

## 三、现有防线为何拦不住

- 唯一分页 `HISTORY_INITIAL_PAGE_SIZE = 50`（`Tabs.kt:1972`）是**按条数**：一条工具结果/文件转储就可能几 MB，50 条 = 几十 MB。
- 上拉「加载更早」走**同一条** `renderHistoryMessage` 同步渲染路径 → 每上拉一次再卡一次。
- 导入侧完全没有 `MAX_SIZE` / `MAX_MESSAGES` / 单条上限（`SessionTransfer.kt` 内 grep `MAX_|LIMIT` 无命中）。
- 导出侧也不设限，于是「导出成功 → 导入必炸」是闭环的。

## 四、处置方案：限制 + 降级为主，禁止为兜底

### L0 入口硬闸（先挡住事故，改动最小）

```kotlin
private const val MAX_IMPORT_BYTES = 16L * 1024 * 1024   // 16MB 硬上限

// 1) 先问 provider 要 SIZE（可能拿不到）
fun querySize(ctx: Context, uri: Uri): Long = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
    } ?: -1L
}.getOrDefault(-1L)

// 2) 读取时按字节封顶，到 maxBytes+1 立刻停（防 SIZE 谎报/缺失）
fun readLimited(ctx: Context, uri: Uri, maxBytes: Long): Pair<String, Boolean> { /* buffer 循环累加 */ }
```

- `size > MAX_IMPORT_BYTES` → **不读**，直接提示「文件 32MB，超过 16MB 上限；可先导出最近 N 条或分段」。
- `readLimited` 返回 `truncated == true` → 同样拒绝（说明 SIZE 不可信）。

### L1 线程与进度（治「卡住」）

```kotlin
lifecycleScope.launch {
    val mask = showBlockingProgress("正在导入…")   // 遮罩 + 禁用重复点击
    val parsed = withContext(Dispatchers.IO) {     // ← 关键：读+解析搬离主线程
        SessionTransfer.readImportedText(ctx, uri)?.let { SessionTransfer.parseImported(it) }
    }
    // rebuildMessages / saveSessions 同样 withContext(Dispatchers.IO)
    // Main 只做 UI：弹窗、Toast、openWindow
}
```

### L2 超限不拒绝，改「降级导入」（治「文件大但确实想要」）

- **只导尾部**：保留最近 N 条且累计字节 ≤ 软上限（如 4MB），前面丢弃；会话最前面插一条系统提示「已省略导入文件前 812 条消息（超出 4MB）」。理由：会话价值集中在尾部，头部多为失效上下文。
- **单条截断（落盘层）**：单条 content > 512KB 时，头尾各留一段 + 「…（已截断 X KB）」，并把原长写进 metadata 以便提示。
- 两者都必须**明确告知**，不做静默丢弃。

### L3 渲染侧（黑屏的根治手段）

1. **分页按字节而非条数**：`messagesHistoryJsonPaginated` 累加估算字节，到预算即停（建议 512KB~1MB），`hasMore` 照旧。一处改动即可真正封顶。
2. **单条渲染截断**：`renderHistoryMessage` 前判断 `content.length > 64KB`，只渲染前段 + 「展开全文（+1.2MB）」按钮，点击再 `setMarkdown` 全文。长工具输出、base64、整文件转储全靠这层兜住。
3. **分帧渲染**：`forEach` 改成每帧 5~8 条（`requestAnimationFrame` 链式），首条立即渲染，其余异步补。
4. **渲染开销兜底**：消息容器加 `content-visibility: auto; contain-intrinsic-size: auto 200px;`（全项目当前 0 处使用），让离屏消息跳过布局绘制。
5. **renderer 崩溃可观测**：`WebViewClient.onRenderProcessGone` 记日志 + 提示「渲染进程内存不足，已重建」，而不是留一块黑屏。

### L4 导出侧对称提示

导出时若条数/字节超阈值，提示「本次导出 38MB，可能无法再次导入，建议只导出最近 200 条」。避免自产自爆。

## 五、推荐阈值（可后续做成设置项）

| 参数 | 建议值 | 依据 |
|---|---|---|
| 导入硬上限 | 16 MB | 超过后 decode 峰值 50MB+，中低端机易 OOM |
| 降级软上限 | 4 MB / 200 条 | 保证「能打开」的体验底线 |
| 单条消息截断 | 512 KB（落盘）/ 64 KB（首屏渲染） | 超长工具输出常占 90% 体积 |
| 首屏字节预算 | 512 KB ~ 1 MB | 一次 JSON.parse + 同步渲染可控在数百毫秒 |
| 每帧渲染条数 | 5~8 条 | 单条 markdown+高亮约 10~50ms |

## 六、实施清单（按性价比排序）

1. `SessionTransfer` 加 `querySize` / `readLimited` / `MAX_IMPORT_BYTES`；`importSessionFromUri` 前置校验（约 40 行，当天可上）
2. `importSessionFromUri` 加 `withContext(Dispatchers.IO)` + 进度遮罩（约 15 行）
3. `messagesHistoryJsonPaginated` 增加字节预算（约 15 行）
4. `chat.html` 单条渲染截断 + 「展开全文」（约 40 行）
5. `chat.html` 分帧渲染 + `content-visibility`（约 30 行）
6. 降级导入（尾部保留 + 占位提示）（约 60 行）
7. `onRenderProcessGone` 兜底（约 20 行）
8. 导出侧阈值提示（约 15 行）

前 3 项做完，卡死/黑屏症状基本消失；6、7 是体验与可观测性的补齐。

## 七、验证方法

构造超大导出文件（50 万字符级消息块）：

```python
block = "<!--@message role=user -->\n" + ("x" * 1000) + "\n\n"
open("/sdcard/big.md","w").write("<!--@session title=\"big\" -->\n" + block * 50000)
```

验收口径：
- 16MB 以上：秒拒 + 明确提示，主线程无阻塞（Logcat 无 ANR trace）
- 4MB 左右：可导入，遮罩转圈，完成 Toast，打开会话首屏正常
- 单条 5MB 的消息：首屏只渲染截断段 + 「展开全文」，点击后完整可看
- 压测：导入后连续切换/上拉 20 次，无 renderer 崩溃；崩溃时能自动恢复并留日志

## 八、取舍与风险

- **硬上限 vs 宽容导入**：直接拒绝最省事，但用户「导不进来」会投诉；推荐「默认拒绝 + 给降级通道（只导最近 N 条）」。
- **截断会丢数据**：必须留可见占位说明，并把原文件路径记进 metadata，便于日后分段重导。
- **字节预算分页**可能让一条超大消息独占一页（1 条 = 1MB），所以必须配套 L3-2 的单条截断，不能只做一半。
- **行为变更**：`readText()` 改限额读取后，正常大小文件的「导出 → 导入」闭环必须回归一遍。
