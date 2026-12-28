# 内存管理整治（目标：不砍功能、不做负优化）

> 目标来源：用户反馈「软件经常 OOM，内存管理提高 100 倍，不砍不负优化」。
> 这里记录**真实内存风险的审计与每项处置**，不写「100 倍」这种无法验证的口号——
> 每一项都以「峰值分配从多大降到多大 / 从无界变成有界」来验收。

## 一、审计到的主要 OOM 来源

| # | 位置 | 问题 | 量级 |
|---|---|---|---|
| 1 | `WebBrowser.injectErudaIntoHtml` | 主框架 HTML 先 `readBytes()` 整份进堆再判 8MB | 无界 → 响应体大小 |
| 2 | `WebBrowser.screenshot(fullPage=true)` | 20 屏全部保留在 `List<Bitmap>`，再开一份等大输出拼接 | ~2×207MB（1080×2400×20） |
| 3 | `WebBrowser` 截图无 OOM 可读兜底 | 位图分配失败直接崩整个工具协程 | 崩溃面 |
| 4 | `WebApiServer.downloadWorkspace` | `file.readBytes()` 整份文件进堆转给 HTTP | 文件多大就多少 |
| 5 | `WebApiServer` SSE 客户端 | 每个客户端一个**无界** `LinkedBlockingQueue<ByteArray>` | 慢连接可无限积压 |
| 6 | `ChatBridge.SessionState` | 16 个会话态按**条数**缓存，不按字节；长会话每个几十 MB | 最多 16× |
| 7 | `PersistenceCoordinator` 读日志 | `readRaw` 整串 + `split` 全文副本 + 逐行 decode | 文件大小 ×3~5 峰值 |
| 8 | `read_file` | 任意行范围/只要几行也要 `readText()` 整文件 + `lines()` + 全文哈希 | 文件大小 ×3~4 |
| 9 | `read_file` 大文件 + content_pattern/expand_blocks | 必须整读但无上限 | 无界 |
| 10 | `edit_file` / `multi_edit` | 源文件整读无上限（写入上限 10MB 在后） | 无界 |
| 11 | `diff_files` | 两个文件整读 + 无界 diff 输出 | 无界 |

> **方向约束（用户 2026-12-20 明确）**：不要用「输出上限 / 截断 / 拒绝大文件」来换内存，
> 那属于砍功能。只做**行为等价**的流式化与去重；需要随机访问全文的路径若暂无等价流式算法，
> 保留原行为并列入后续，不静默截断。

## 二、这次落地的处置（按文件）

### 浏览器 / Web 服务
- `BrowserInternals.readBounded()`：读流时即封顶；`injectErudaIntoHtml` 先看 `Content-Length`，
  分块响应边读边卡在 `MAX_ERUDA_HTML_BYTES`（8MB），超限交回 WebView 原生加载。
- 整页截图改为**逐屏取帧 → 画进输出 → 立刻 recycle**，输出受 `MAX_FULLPAGE_PIXELS`
  （8M 像素 ≈ 32MB）约束，超长页等比缩放而不丢内容；位图分配异常转为可读失败信息。
- `WebApiServer.downloadWorkspace` 用 `FileInputStream` 流式响应，不再整读。
- `WebApiServer` 静态资源/字体改把 `AssetInputStream` 直接交给 chunked 响应，不再每次请求
  `readBytes()` 把整份 JS/CSS/font 复制进堆。
- SSE `SseClient` 增加 `MAX_SSE_QUEUE_BYTES`（8MB）：慢客户端超限直接断开（重连后按历史重放），
  不再无限排队。

### 会话态缓存
- `core/.../chat/MessageMemory.kt`：ChatMessage 常驻字节估算（字符串按 UTF-16 2B/字符，宁高勿低）。
- `core/.../session/SessionMemoryBudget.kt`：纯函数「预算内保留、超预算按最久未访问淘汰、跳过受保护」。
- `SessionStateStore.evictOverBudgetIfNeeded`：以 32MB 为闲置会话态字节预算，1 秒节流；
  受保护的是当前会话、有在途流、`pendingUserInput` / 等待 root 确认 / 未发送附件的会话；
  淘汰后下次打开从 append-only 日志重建（会话态只是缓存，功能不丢）。
- 仍在 `ChatBridge.stateFor` 入口调用（条数上限 `MAX_SESSION_STATES=16` 保留）。

### 日志读取
- `PersistenceBackend.openRaw/openBackup`：文件后端提供真正的字符流，测试/内存后端默认退化为旧 `readRaw`。
- `SessionEventLog.scanStream()`：逐行扫描（16KB 缓冲，不复制整份文本），语义与 `scan()` 对齐
  （header、旧 JSON 数组、torn-tail、前导空行语义都复刻）。
- `PersistenceCoordinator` 的 load / adopt / readMeta / hasMessageEvents / .bak 恢复全部改走流式扫描。
- 后台 bash 任务日志：`BashTaskManager.getLogs` 不再 `readLines()` 整份读入再 takeLast，
  用新增的 `StreamingText.tailLines` 从文件末尾按块回读（与 readLines().takeLast 等价）。
- `analyze_log`：改为 `useLines` 流式逐行分类，只保留各类别计数与前 20 条样本；不再
  `readLines()` 全量行列表 + 四个分类列表（大日志下成倍放大）。
- 其余尾部日志读取（`tail_log`、`bash_task_status` 跨表 fallback、`async_task_logs`、
  core `AsyncTask` 的 `tailLog`）同样改用 `StreamingText.tailLines`，`tail_log` 的总行数改
  `useLines { it.count() }` 流式计数。
- 子会话目录摘要：`ChildSessionIndex.scan` 改流式逐行（`SubagentSessionStore.openReader`），
  不再把整份子会话日志 `readRaw` + `lines()` 读入内存；子会话持续追加时轮询不再反复整读。
- `PersistenceCoordinator` 的 load / adopt / readMeta / hasMessageEvents / .bak 恢复、PTC 折叠
  (`overlayPtcCalls`)、压缩检查点读取全部改走流式扫描（不再 readRaw 整串）。
- `JsonlPersistenceBackend`：write/appendLine 流式写出（不再 writeText/toByteArray 复制），
  覆写前的 `.bak` 判断改流式 scan（不再为新日志判断整读旧文件）。

### 文件工具
- `core/.../io/StreamingText.kt`：
  - `sha256Utf8` 流式复刻旧「解码再按 UTF-8 编码」的哈希（代理对跨块保留）；
  - `readWindow` 只收集请求的行窗口，不保留整份文件文本；行切分与 `String.lines()` **逐行一致**
    （含 CRLF / 孤立 CR / 结尾换行后的尾部空行；空文件保留 read_file 旧特判）；
  - `readHeadTail` 头行 + 环形尾行，不保留整份文件文本；
  - `readSplitLf` 复刻 `readText().split("\n")` 的 diff 行列表口径；
  - `StreamingLineIndex`：只存每行起始字节偏移（8B/行），按需读行，支持 content_pattern / expand_blocks
    原算法（含向上找 `{`、向下找匹配 `}`、缩进对齐、空行段落）。
- `read_file`：
  - 普通行窗口 / head_tail（文件与 SAF）全部走流式，**输出与旧整读路径逐字符一致、无任何上限**；
  - 文件与 SAF 后端的 `content_pattern` / `expand_blocks` 都改走行索引
    （SAF 用流式行索引，读行时 reopen + skip 并缓存展开读过的行），不再 `readText()` 整份文本 +
    `lines()` 全量字符串列表；不拒绝、不截断；
  - `return_format` 为 annotated / raw / lines 的字段与旧路径一致，没有截断字段。
- `edit_file` / `multi_edit`：保持原行为（不新增大小拒绝），后续再评估等价流式 edit。
- `write_file`（文件与 SAF）：旧内容超过 `EditHistory.MAX_SNAPSHOT_BYTES`（2MB，本来就不记快照）时，
  不再把旧内容整份 `readText()`；改用可重复打开的输入流做 `lineCount` / `comparePrefix` + 只取
  diff 所需窗口（≤600 行）计算与旧实现同形的 diff 输出。append 只探测末字节判断换行、
  写盘保持流式（SAF 大文件追加也不再先拼 `sep + content`）。小文件路径保持原样。
- 会话导出：`SessionMarkdown.encodeTo(Appendable)` 流式写文件（正文逐段转义写入，不再先构造整份
  Markdown String + `writeText` 的 byte[] 副本）；剪贴板只保留最后读回的那一份完整文本。
- `EditHistory.record`：先用 `Utf8.byteLength` 判断 2MB 上限（不再先 `toByteArray()` 整份复制），
  快照写盘改 `bufferedWriter`；`write_file`/`edit_file` 的大小检查同样改为不分配字节数组，
  `writeFileAtomic` / `SafManager` 写盘改 `OutputStreamWriter`（不再 `toByteArray` + `write`）。
- `diff_files`：**不截断任何输入/输出**；行列表改为流式切分（去掉 `readText()` 的全文副本），
  比较与输出内容与旧实现一致。
- `merge_files`：有 `output_path` 时逐行流式写出（不再 join 出整份字符串再 writeText）；
  无 output_path 时直接逐行写入 JSON builder（不再 join + replace 生成两份整串副本），输出同形。
- `diff_files` 的 diff JSON 直接写进一个 StringBuilder（不再 List<String> + joinToString + 方括号拼接），
  并且 handler 逐字符转义写入最终 JSON（不再 `diff.replace` 生成一份整串副本）；输出同形。
- `computeDiff`（write_file / edit_file / multi_edit 共用）：不再为新旧全文各建一份 `.lines()`
  行列表，改为 `lineSequence()` 流式取 diff 窗口 + 总行数；`edit_file` 的编辑上下文也只流式取
  附近 ≤8 行，不再 `newText.lines()` 全量展开。输出同形。
- `AndroidTools` 超时分支的 partial_output 只显示前 1000 字符，改为限量读 4KB（旧实现先
  `readText()` 把超时进程输出整份进堆）。
- `search_files` 的 `content_pattern` 模式（文件与 SAF）也改用 `StreamingSearch.grep` 流式扫描，
  不再 `readLines()` 整份文件 + `allLines.joinToString` 做二进制判断；结果形状不变。
- `grep`：改为流式逐行搜索（上下文只留环形窗口），**不设上下文行数/结果条数硬上限**；
  输出与旧实现一致（`head_limit=0` 仍是不限）。
- 附件：`processAttachment` 改为流式拷贝落盘（不再先把任意大小的附件整份 `readBytes()`）；
  图片 data URL 改为流式 Base64 写出（不再同时持原图字节数组 + base64 + 拼接结果）；
  文本附件先看文件长度再决定读不读。
  图片 data URL 延迟到发送时编码（`prepareAttachment` 只校验并登记路径，选完不发的附件不再常驻
  base64）；发送后即随局部变量释放。
- 插件终端：自然退出的 `TermSession` 仍保留输出缓冲；下次 spawn 时淘汰过量的已关闭会话
  （默认最多留 16 个，活跃终端不动），避免长跑进程按终端数累积 400k 字符缓冲。
- 会话删除清理：`forgetSession` 一并清掉 `AgentResultInbox` / `AppSubagentBridge` 的该会话
  收件队列、待附图片队列、外部会话源缓存；`SubagentEventBus` / `AgentLifecycle` 退订后删除空
  监听桶，避免长期运行按会话/子会话留下空表项。
- 网络请求：DeepSeek / OpenAI 兼容相关与插件、微信、记忆、TTS 等 JSON 请求体写出改为
  `OutputStreamWriter` 流式写（不再 `toByteArray(UTF_8)` 为整份请求多复制一份字节数组）。
- `ToolResultSpill`：`utf8Length` 按 code point 直接算字节数（不再为判断大小把整串
  `toByteArray()`）；spill 写盘改 `bufferedWriter`（不再先复制等长字节数组）。

## 三、验收与限制

- `:app` / `:core` / `:data` 是 Android 库模块；当前设备没有 Android SDK（无 `android.jar`，
  网络不可用装不了），Gradle 单测与 `assembleDebug` **无法在本机执行**。
- 已跑的静态门：`python3 scripts/kotlin_sanity_check.py`（所有改动 PASS）、
  `python3 scripts/architecture_check.py`（依赖方向 PASS）。
- 纯 JVM 逻辑已用 Gradle 自带的 Kotlin 编译器做独立校验：
  `SessionMemoryBudget` 的淘汰选择、`StreamingText` 的哈希/行窗口/head_tail、
  `StreamingSearch` 的上下文窗口/计数/二进制判定、`StreamingLineIndex` 的行切分/随机读
  全部通过临时 main 断言。
- 新增测试（CI 可执行）：
  - `core/.../MessageMemoryTest.kt`
  - `core/.../SessionMemoryBudgetTest.kt`
  - `core/.../io/StreamingTextTest.kt`
  - `core/.../io/StreamingSearchTest.kt`
  - `core/.../io/StreamingLineIndexTest.kt`
  - `core/.../io/Utf8Test.kt`
  - `app/.../compaction/ToolResultSpillTest.kt`（新增 utf8Length 等价断言）
  - `data/.../SessionEventLogStreamScanTest.kt`
  - `app/.../browser/BrowserMemoryGuardTest.kt`

## 四、下一轮优先项

1. `diff_files` 的完整输出 JSON 字符串仍可能很大；评估输出等价的流式写出。
2. `edit_file` / `multi_edit` 仍整读源文件（编辑需全文匹配）；评估语义等价的流式方案。
3. 会话态缓存与 `PersistenceCoordinator` 自己的 8MB 缓存存在同一批消息对象的双份引用；
   后续可把读取缓存与 ChatBridge 的历史缓存合并口径。
