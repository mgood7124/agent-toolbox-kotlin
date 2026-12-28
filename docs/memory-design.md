# 记忆库（Memory）调研 + 落地设计

> 状态：**已实现**（工具页「记忆」入口 + mind_* 工具 + 向量混合召回）
> 一句话：把「跨会话沉淀的事实与偏好」做成一个本地库，UI 可管、模型可写可查、检索走 BM25 + 向量混合。

---

## 0. 结论先行

| 问题 | 结论 |
|---|---|
| 有没有现成的「分数据库」可以直接塞进来？ | **没有符合本项目约束的**。主流方案要么引入 native 依赖（sqlite-vec / ObjectBox），要么引入服务端（Mem0 / Zep），与本仓库「零数据库依赖 + 包体受限 + 无 root 可选」的约束冲突。 |
| 那用什么？ | **单文件 JSON 库 + 自研 BM25（中文按字二元分词）+ 向量池（OpenAI 兼容 `/v1/embeddings`）+ RRF 融合**。零新增依赖、零 APK 体积增长、可桌面单测。 |
| 嵌入模型放端侧还是走 API？ | **走用户自己的 OpenAI 兼容网关**。端侧嵌入模型要背 30~120MB 与 onnxruntime，而用户本来就已经配好了一个网关，`/embeddings` 大概率就在同一端点。 |
| 和「技能」什么关系？ | 并列但不重叠：**技能 = 人工编写的能力说明**（`/skill` 注入全文）；**记忆 = 会话沉淀的事实**（索引入提示词，全文按需 `mind_get`）。 |

---

## 1. 调研：现成方案逐个评估

### 1.1 嵌入式 / 存储层

| 方案 | 事实（检索所得） | 对本项目 |
|---|---|---|
| **sqlite-vec** | MIT，<200KB 的 loadable extension；**v0.1.2 起官方放出 Android 预编译库**（arm64-v8a / x86_64 / armeabi-v7a），放进 `jniLibs` 即可。 | ⚠️ 可用但**前提不成立**：本仓库**根本没有 SQLite**（`:data` 是 JSONL 事件日志，会话状态在 SharedPreferences），为一个千条量级的库引入「SQLite + 扩展加载 + 每个 ABI 一份 .so + 版本升级要重编译」不划算。等记忆破万条再考虑。 |
| **ObjectBox（HNSW 向量搜索）** | 原生向量检索、HNSW 图常驻内存；官方文档与社区反馈：**5M 条以上冷启动/内存吃紧**，且**没有内置全文索引（无 BM25）**。 | ❌ 一个纯向量库解决不了「还要关键词召回」；同时引入新的 native 依赖与 Gradle 插件。 |
| **Room + 手写余弦** | 零额外依赖 | 🔸 可用，但要背 Room 的 KSP 注解处理；且中文全文检索还是得自己写分词。收益不抵成本。 |
| **纯 JSON/JSONL + 暴力余弦** | 零依赖 | ✅ **选它**。移动端记忆规模是「千条量级」：1000 条 × 512 维 float ≈ 2MB，暴力点积在手机上 < 10ms，完全不需要索引结构。 |

> 判据来源：`sqlite-vec` 官方 Android 说明页（alexgarcia.xyz/sqlite-vec/android-ios.html）与 GitHub Releases 的平台清单；ObjectBox 向量检索的内存/无全文索引结论来自 2025 年第三方基准（Flutter on-device RAG 对比）。

### 1.2 嵌入模型

| 方案 | 体积/成本 | 结论 |
|---|---|---|
| 端侧 ONNX（bge-small-zh / MiniLM / nomic-embed） | 模型 30~120MB + onnxruntime（~10MB/A​​BI） | ❌ 与本 App「包体受限」硬约束冲突（AGENTS.md §0），且 minSdk 24 上 ORT 的兼容性要单独验。 |
| 云端 OpenAI 兼容 `/v1/embeddings` | 0 体积；按次计费，或**免费**（用户自建 Ollama / vLLM / llama.cpp 都提供该端点） | ✅ **选它**。默认复用用户已有的对话档案（baseUrl + key），也允许手填覆盖。 |
| 本地 PRoot 里跑（python + sentence-transformers） | 0 体积但需 ~500MB 依赖 | 🔸 作为将来可选路径：embedding 走 `run_bash` 也可以，但冷启动与内存都不适合「每次搜索」这种高频动作。 |

### 1.3 「记忆」这一层的产品/架构参考

- **claude-mem**（开源，跨会话记忆）：采集 → 压缩 → 注入三段流水线；记忆条目带 **tier 标签**（`[episode]`=1.5 分、`[note]`=0.5 分），写入时打的标签在检索时**直接变成排序权重**；再叠一层时间衰减（30 天刻度）与字符预算封顶。
- **检索形态三选一**：被动注入（会话开始塞进 system）/ 渐进披露（目录打底 + 按标题取全文）/ 主动检索（模型自己调）。
- 本项目的取舍：**渐进披露 + 主动检索**。理由：被动注入在记忆变多后必然吃掉提示词预算并污染无关对话；而本 App 的模型本来就会调用工具。

### 1.4 融合算法

BM25 分数是无界正数、余弦在 [-1,1]，**直接加权求和必须归一化**，而归一化系数随查询漂移（这次 8.3、下次 0.4），调不出普适权重。故采用 **RRF（Reciprocal Rank Fusion）**：只看名次，`score = Σ 1/(k + rank)`，k=60。这是检索界对这一问题的标准答案，也免去调参。

---

## 2. 本项目的落地设计

### 2.1 分层（严格按 AGENTS.md §2.2 的依赖方向）

```
:core   core/memory/MemoryStore.kt    ← 数据模型 + BM25 + 余弦 + RRF + 文件读写（无 Android 依赖，可桌面单测）
  ↑
:app    memory/MemoryHub.kt           ← 进程级唯一读写入口（锁 + 版本号 + 变更通知）
        memory/MemoryPrefs.kt         ← 嵌入/开关配置（SharedPreferences）
        memory/MemoryEmbedding.kt     ← OpenAI 兼容 /v1/embeddings 客户端（HttpURLConnection）
        memory/MemoryMarkdown.kt      ← Markdown 导入/导出
        MemoryTools.kt                ← mind_save / mind_search / mind_list / mind_get / mind_forget / mind_stats
        MemoryManagementFragment.kt   ← 「记忆」页
```

### 2.2 数据模型（`MemoryItem`）

| 字段 | 作用 |
|---|---|
| `id` / `title` / `content` | 标识与正文（正文上限 8000 字符） |
| `tags` | 检索的**过滤维度**（`tags.containsAll`），也计入 BM25 正文 |
| `scope` | `global` / `project` / `session`，决定默认注入哪一层 |
| `source` | `manual`（界面手写）/ `tool`（模型写入）/ `import` |
| `tier` | `episode` 1.5 / `fact` 1.0 / `note` 0.5，**写入时打的标签，检索时当排序权重** |
| `pinned` | 固定：权重 ×1.5（乘在分数上，不会把 0 分抬成有分） |
| `enabled` | 停用：内容保留但不参与检索（比删除更容易反悔） |
| `vector` + `embedText` | 向量池（provider / dim / vector）与**生成它时的原文**；两者不一致即视为过期 |

### 2.3 检索链路

```
query ──┬─→ BM25（中文按**字二元**、西文按词；k1=1.2 b=0.75）──→ 名次 A
        └─→ embedding(query) ─ 失败则跳过 ─→ 余弦 top-N ────────→ 名次 B
                                                          ↓
                                        RRF 融合（k=60）→ × tier 权重 → top-K
```

三条不变量：
1. **嵌入失败不阻断任何事**：写入照样落库、检索退回纯 BM25。错误以可读中文显示在记忆页状态条。
2. **换模型 = 换池**：`provider = "embedding:<model>@<endpoint>"`，与池不符的旧向量直接跳过比较（不同模型的余弦没有意义）。
3. **零分不虚高**：`pinned` / `tier` 是**乘法**权重，无关查询不会因为「固定」而被召回。

### 2.4 注入策略（渐进披露）

- **用法规范**（记什么 / 不该记什么 / 怎么写 / 什么时候查）是**固定文本**，由 `MemoryPromptGuide` 提供；
  它必须**库为空也注入** —— 第一次写入恰恰发生在库还空着的时候。早先只有「有索引才拼」的索引段，
  空库时模型根本不知道有记忆库，于是永远不会有第一条；
- 系统提示词里放**索引行**：`★m_xxx · 标题 [标签] — 摘要`（最多 24 条 / 4000 字符）；
- 全文靠 `mind_get` 按 id 取；检索靠 `mind_search`；
- 走 `SystemPromptComposer.memoryIndexProvider` 注入（与 `mcpContextProvider` 同一个 provider 模式）：**每次组装提示词现取**，所以会话中途写入的记忆下一轮就可见，不用重启；
- 该段在提示词分块里是独立的 `PromptBlockId.MEMORY`，用户可在设置页单独关掉（关掉 = 规范与索引都不再注入）；
- **OpenAI 兼容后端：规范进 system，索引不进**。规范逐字节不变，放 system 不伤前缀缓存；
  索引每写一条就变一字节，放 system 会让其后的历史全部无法命中（`docs/prefix-cache.md`），
  所以仍走易变段。DeepSeek 链只有一条 prompt，两者拼成同一段。
- 记忆库总开关关掉时规范一并不注入（`mind_*` 此时全回 `memory_disabled`，教模型去调只会撞墙），
  这个信号由 `MemoryIndexBinding.availability` 提供 —— 不能用「索引为空」代替，
  因为空库与功能关闭是两件相反的事。

### 2.5 工具面（`mind_*`）

| 工具 | 用途 |
|---|---|
| `mind_save` | 写入或更新一条（标题/正文/标签/tier/是否立即嵌入）。带 `id` = 局部更新（只改传入字段）；不带 = 新建。 |
| `mind_search` | 混合检索，默认只回摘要（`with_content=true` 才给全文）。 |
| `mind_list` | 按更新时间浏览，可按标签/是否含停用过滤。 |
| `mind_get` | 按 id 取全文。 |
| `mind_forget` | 删除，或 `disable=true` 只停用。 |
| `mind_stats` | 概览：条数、已向量化数、嵌入模型/端点、**向量是否过期**。 |

> 前缀用 `mind_` 而不是 `memory_`：后者容易被理解成「内存」。分组规则与 `ToolGroups` 的 `memory` 组一一对应。

### 2.6 UI（工具页 → 记忆）

- 入口：工具页顶栏 `记忆 | 终端 | MCP | Skill`，与技能页并列（两者都是「给模型的长期上下文」）；
- 页面：总开关 / 注入开关 / 统计 / 向量状态 + 重建 + 设置；搜索框（关键词即时返回，随后补向量结果）；作用域筛选；列表卡片（固定 / 启用 / 编辑 / 删除）；
- 搬运：Markdown 导入导出。导出格式带 `<!-- mind:id=... tier=... -->` 元信息，导入既能吃自己导出的文件，也能吃手写的普通 md（按 `##` 分段）。

---

## 3. 验证计划

| 层 | 手段 |
|---|---|
| 检索逻辑 | `core/src/test/kotlin/com/mcp/core/memory/MemoryStoreTest.kt`（10 项：去重保留 id、中文二元召回、停用/标签/scope 过滤、tier 权重不虚高、余弦退化、RRF 融合、原子写不留 tmp、损坏文件读成空表） |
| 静态门 | `python3 scripts/kotlin_sanity_check.py --all`（本轮新增文件 0 HIT） |
| 编译 | `./gradlew :app:compileDebugKotlin` ✅ 通过（0 error，仅剩 1 条已修掉的多余 `!!` 告警） |
| 打包 | `./gradlew :app:assembleDebug` ✅ 通过（app-debug.apk 126MB） |
| 架构门 | `python3 scripts/architecture_check.py` ✅ 8 个模块依赖方向合规 |
| 单测 | `./gradlew :core:testDebugUnitTest` ✅ 全绿，其中 `MemoryStoreTest` 10/10 通过 |

**未在这台设备上做的验证**（诚实记录）：没有安装运行 APK 做真机点击验证（安装会覆盖用户当前在用的构建），UI 交互与嵌入端点连通性需在装包后自查。

## 4. 后续可做（按性价比排序）

1. **自动沉淀**：会话结束时让模型把「本轮值得记住的 0-3 条」写成候选（L1），用户确认后晋升为正式记忆（claude-mem 的 candidate → commit）。
2. **时间衰减**：`score × exp(-Δt/30d)`，配合字符预算封顶，构成真正的「准遗忘」机制。
3. **配置备份接入**：`ConfigBackup` 尚未包含 `files/memory/memory.json`。
4. **规模上限兜底**：破 5000 条后切换 sqlite-vec（官方已有 Android 预编译 .so），或用 HNSW 的纯 Kotlin 实现。
5. **端侧嵌入**：若要完全离线，可加一条「本地命令行嵌入」路径（PRoot 里的 python 脚本），与云端路径并存、按 provider 分池。

---

## 6. 界面（工具页 → 记忆）

页面语言沿用本仓库既有子页（MCP 管理 / 技能管理）那一套，不另立风格：

| 元素 | 约定 | 理由 |
|---|---|---|
| 顶栏 | Toolbar + 文字「[返回]」+ 右侧「导入 / 导出」 | 本仓库不用返回箭头（易与抽屉汉堡混淆） |
| 卡片 | 16~18dp 圆角、**0 浮起**、`colorSurface` + `outlineVariant` 描边 | 与 `values/settings_styles.xml` 的 `SettingsCard` 完全同参；深色主题下不靠阴影也能画出边界 |
| 间距 | 只用 8 的倍数（8 / 12 / 16 / 18） | 避免「看着差一点」的错位 |
| 主操作 | 右下 FAB「+」 | 与「待办」页一致；顶栏塞「新建」按钮是本页面初版的问题之一 |
| 图标 | `ic_memory*` 自绘矢量（24dp，Material 风格路径） | 仅用 `app:tint` 跟主题走，深浅色自动适配 |

结构：**顶栏 → 状态卡（两个开关 + 统计 + 向量状态）→ 检索框 → 作用域 chip → 列表 → FAB**。

初版被推翻的三处（原稿与 App 语言有明显偏差）：

1. **两个开关挤在一条横排** → 中文标签被压到换行。改为卡内两行「标题 + 一句副标题 + 右侧 Switch」，与设置页的开关行同构。
2. **统计是一串 `·` 拼接** → 窄屏折成三行、分不清主次。改为「`N 条记忆` 换行 + 其余指标」，主数独占一行。
3. **「新建」在顶栏** → 与其它页的 FAB 语言不一致。改为 FAB；顶栏只留「导入 / 导出」两个低频动作。

条目卡片分三层：标题行（星标 / 标题 / 分级徽标）→ 摘要（最多 3 行）→ 底行（标签 + 元信息 + 固定 / 编辑 / 删除三个图标按钮），
「参与检索」开关单独占最底一行。操作按钮用 `ImageView` 而不是 `MaterialButton`：按钮的最小宽度与内边距会把元信息挤成省略号。
固定态用 **tint 变主色** 表达，不改文案——图标按钮换字会撑变宽度，整行跟着抖。

空态：图标 + 「还没有记忆」+ 一句引导（点 + 新建 / 让模型 `mind_save`），而不是一行裸文字——深色主题下纯文字空态几乎看不见。

### 6.1 分区（scope）已废弃 —— 为什么

第一版给了 `全局 / 项目 / 会话` 三档作用域。实机用下来这是**假维度**：

- 这个 App 里只有「会话」，没有「项目」这个实体（没有工作区、没有工程概念），
  `project` 档永远没有归属者；
- `session` 档也没有真正「跟着会话走」的能力——记忆本来就是跨会话才叫记忆；
- 结果界面上三个 chip 里只有一个有意义，模型还得为每次写入选一个它答不出理由的值。

**现在的做法**：分区字段保留在数据结构里（旧库文件要能读），但读取时一律归一成 `global`
（见 `MemoryItem.normalizeScope`）；界面与工具都去掉 `scope` 参数，筛选改由 **tags** 承担：
筛选条按库里**真实存在**的标签动态生成，多选即「同时具备这些标签」。

旧库里残留的 `project` / `session` 条目会被归一成 `global`，不会出现「筛不到也改不掉」的幽灵条目。

### 6.2 弹窗：为什么第一版「不像这个 App」

第一版记忆页的三个弹窗都直接 new 了 `AlertDialog.Builder`（平台原生的那个），并用裸控件拼内容，
与 App 的 Material3 主题完全脱节：

| 症状 | 根因 | 修法 |
|---|---|---|
| 直角背景、方角按钮、按钮间距与全 App 不一致 | `androidx.appcompat.app.AlertDialog.Builder` 走平台样式，**不是** Material3 | 统一 `MaterialAlertDialogBuilder`（`MaterialDialogs` 文件头已写明这条约定） |
| 输入框没有描边、没有浮动标签 | 只放了 `TextInputEditText`，少了外层 `TextInputLayout` | 一律 `TextInputLayout` 包裹（`Widget.Material3.TextInputLayout.OutlinedBox` + `helperText`） |
| 内容贴边 / 四边留白不对称 | 手写 `padding 16dp`、上下留 0 | 复用 `dimens_dialog.xml`：四边 `24dp`（`_horizontal` / `_vertical`），字段间距 12dp |
| 一句话说明和自定义视图各一份，重复显示 | `setView()` 与 `setMessage()` 同时使用 | 说明写进 layout 顶部，去掉 `setMessage` |

现在两份弹窗布局：`dialog_memory_edit.xml`（标题 / 正文 / 标签 / 重要度）、
`dialog_memory_vector.xml`（模型 / 维度 / Base URL / Key / 档案选择卡）。
档案选择那块用 `bg_persona_lock_notice`（中性描边容器）做成可点击卡片，
而不是一行裸文字——它是个「当前选中值」，应当看起来像控件。

### 6.3 弹窗「傻瓜化」：只让用户回答三个问题

原先新建一条记忆要填五样：标题、正文、标签（逗号语法）、重要度 chip、作用域 chip。
其中三样是**内部字段**，用户每次都要为它们做一次没有信息量的决策。现在的表单：

| 用户要做的 | 替代方案 |
|---|---|
| 选**模型** | 顶部一行「润色模型：跟随当前（xxx）」，点一下可换档案；默认跟随，零配置可用 |
| 写**标题** | 可空：留空则保存时取正文首行（`deriveTitle`），或由 AI 润色时顺带给 |
| 写**正文** | 唯一必填项 |
| 选**标签** | 已有标签点选（chip）+ 输入框新建（回车或点 + 生效），不必记逗号语法 |
| 选重要度 | **删除**：一律按「事实」落库（权重 1.0，中性默认值） |
| 选作用域 | **删除**（见 §6.1） |
| —— | ✨ **AI 优化按钮**：把草稿重写成一条像样的记忆，同时补标题与标签 |

AI 优化（`memory/MemoryPolish.kt`）的边界写死为三条：

1. **只走用户自己的模型**，可指定档案；没有额外配置项，也没有第二个 key；
2. **用户写了标题就不覆盖标题**——那说明那是他自己要的说法；
3. **解析失败退回原文**，绝不把模型的话术（「好的，我来帮你优化：」）写进记忆。
   这条由 `MemoryPolishTest` 的 5 个用例钉住（围栏、寒暄、空 content、超长标题、标签归一）。

### 6.4 模型选择：两行列表 + 来源只留域名

选择器的信息密度按「用户真正要决策的东西」重排：

```
○  deepseek-flash          ← 主行：模型 id（唯一要决策的）
   深度求索 · 官方          ← 副行：来源（档案分组名，没有就裸域名）
```

- **只在副行放来源**，且来源按 `档案分组名 > 主机名（去 www.）> 未设置地址` 取；
  `https://`、路径、端口一律剥掉 —— 它们对「选哪个模型」没有决策价值，还会把一行撑成两行；
- 用 `item_model_pick.xml` 自绘两行行，不用 `setItems` 的纯文本项；
- 右侧勾选态用 `ic_memory_check`（矢量图标），**不用 emoji**：
  emoji 的字形与基线下沉随 ROM 而变，在 Material 组件里永远对不齐。
- 主行之外的「润色 / 嵌入」两个入口共用同一个 `ModelPicker`。

同理，弹窗里凡是「点一下会做事」的位置一律用矢量图标（`ic_memory_ai`），
按钮本身用 `ImageButton` + 圆形 `bg_memory_ai_button`：
`MaterialButton` 的 iconOnly 形态靠 iconPadding/inset 拼居中，48dp 圆钮里偏一两像素肉眼可见；
`ImageButton` 的图标位置只由背景形状与 `scaleType` 决定，天然对称。

### 6.5 向量设置：从「四个空框」到「选一份档案」

第一版把「嵌入模型 / 维度 / Base URL / API Key」四个输入框直接摊在弹窗里。
对**已经配好 OpenAI 兼容档案**的用户，这等于让他把自己刚填过的地址和 Key 再抄一遍 ——
实机反馈是一句「我都设置好了，你还叫我输入」。

现在的默认路径只有一件事：**点一行选档案**。

| 字段 | 默认来源 | 何时需要手填 |
|---|---|---|
| 端点 | 所选档案的 `baseUrl` → 自动补 `/v1/embeddings` | 自建网关的嵌入端点在别的地址 |
| API Key | 所选档案的 key | 嵌入要走另一把 key |
| 嵌入模型 | 所选档案的 `model`（`MemoryPrefs.model` 留空即取档案） | 网关的聊天模型与嵌入模型不同名（Ollama 常见） |
| 维度 | `0` = 按接口返回自动判定 | 几乎永远不用填（填错会算出「有分数但无意义」的相似度） |

后三项收进「高级：自定义嵌入模型 / 端点」折叠区，**默认收起**；一旦检测到已有覆盖值就自动展开，
免得用户以为自己填的值被吞了。

保存即自检：保存后立刻用 `ping` 试一次嵌入，成功提示维度、失败给出原文错误，
而不是等用户第一次搜索时才发现端点不通。

---

## 7. 转向本地向量（推翻第 1 节的远端假设）

第 1 节的方案默认「用户已经有 OpenAI 兼容网关，`/v1/embeddings` 就在同一端点」。
实际使用后发现这个前提**基本不成立**：大多数对话供应商根本不提供 embeddings 端点，
于是默认路径变成了「配置 → 测试失败 → 报错」，记忆的向量召回形同虚设。

记忆是**本地**能力，向量化也应当如此。三类可选项的实际代价（调研于 2026-11）：

| 方案 | 体积 | 语义能力 | 结论 |
|---|---|---|---|
| all-MiniLM-L6-v2 INT8（ONNX/tflite） | ~22-23MB 模型 + 3~5MB ORT | 好，但中文偏弱 | 可作升级项，不进默认包 |
| bge-small-zh-v1.5 INT8 | ~24MB | 中文最好 | 同上 |
| bge-m3 / Qwen3-Embedding-0.6B | 0.5~1.2GB | 最强 | 手机端不现实 |
| **本地哈希向量（feature hashing）** | **0MB** | 弱：只吃字/词特征，不做同义推断 | **选为默认** |

落地：`core/memory/LocalHasher.kt` —— 中文字二元 + 英文词干（4 字符前缀），
64 位 FNV-1a 哈希到 512 维并 L2 归一化。纯计算、零依赖、离线、千条量级毫秒级。

它**不是**神经嵌入，这一点在界面上直说：同义改写（「部署」vs「上线」）仍要靠人工标签补，
向量通道的职责只是把「同一个词的不同写法」拉到一起。检索始终是 BM25 + 向量的 RRF 融合，
任何一路缺失都不会导致检索失败。

配置 `MemoryPrefs.backend`：`local`（默认）| `remote`（本机 Ollama / LM Studio 网关）。
换后端即换池（池名 `local-hash-v1` vs `embedding:模型@端点`），旧向量自动判为过期并提示重算。

> 后续升级路径：把 bge-small-zh-v1.5 INT8 做成「可选下载」，用户主动下载后再切到神经网络池，
> 包体默认不变。本次未实现（需要引入 ONNX Runtime 依赖与模型下载/校验流程）。

## 8. 记忆是怎么「让模型知道」的（全链路）

这是最常被问的问题：存进去了，模型凭什么知道？分三层，缺一层就白存。

```
① 落库      MemoryHub.save() → filesDir/memory/memory.json（唯一写入口）
② 索引成文本 MemoryHub.indexForPrompt() → 每行「id · 标题 [标签] — 摘要」，上限 24 行 / 4000 字符
③ 登记取用   MemoryIndexBinding.provider（进程级）← ToolRuntime 启动时登记
             ↓ 每个 SystemPromptComposer 实例构造时接上 memoryIndexProvider
④ 进提示词   DeepSeek 链：身份段里的「## 长期记忆：记什么、什么时候查」+「## 长期记忆（索引）」
             OpenAI 链：规范进 system（稳定文本）；**索引**走易变段
                        （composeOpenAiVolatileSections，放在历史之后、当前提问之前）
```

### 为什么是「索引」而不是全文

记忆库可以上百上千条，全文塞进 system 必然吃光预算，还会把无关记忆污染进每一轮对话。
索引行只给「库里有什么」，模型需要细节时自己调 `mind_search` / `mind_get` —— 渐进披露。

### 为什么 OpenAI 链放在易变段

system message 一旦有任何字节变化，它**之后**的历史全部无法复用前缀缓存；
记忆随时可能新增一条，放 system 里等于每存一条记忆就把缓存全废一次。
放在「历史之后、当前提问之前」的独立 system 消息里，代价最小。

### 开关

记忆页顶部两个开关：
- **记忆库总开关**：关掉后不再注入索引，`mind_*` 工具也拒绝写入；
- **注入到对话**：只关注入（保留记录与检索）。设置页的提示词分块里还有 `MEMORY` 一块可单独关 ——
  关掉后用法规范与索引都不再注入，模型既不会主动记也不知道库里有东西（等于只保留记忆页的手动管理）。

### 自检方法（用户可自查）

1. 记忆页存一条（如「称呼用你、先给结论」）；
2. 新开一个会话问「你记得我的称呼偏好吗」；
3. 若答不上：检查记忆页开关是否都开着、该条是否被「停用」、设置页 `MEMORY` 分块是否被关。

## 9. 真正的断点：续聊路径绕过了 openAIRequest

前面查了很久，结论是这条（用 root 读安装包 dex + 进程/日志才定位到）：

```
ChatBridge.openAIRequest()   ← 用户提问那一轮：appendVolatileSection + relocateVolatileSection
ChatBridge.continueOpenAI()  ← 工具续聊：自己拼 LLMRequest 直接 streamLLM，**绕过 openAIRequest**
ChatBridge.sendToolResultBatch() ← 另一条续聊路径，同样绕过
```

记忆索引挂在「易变段」上，而易变段只在用户提问那一轮被写入。长会话里绝大多数轮次是
**工具续聊**（一轮对话内可能连续十几次），于是：

- 易变段停留在 seed 时的旧内容（甚至是 seed 时还没写入的那一条都没有）；
- 用户看到的「记忆库里有两条」和模型看到的「一条都没有」并存。

修法：两条续聊路径在发请求前都调用 `appendVolatileSection(st, sid)`。
它自带「删旧段 + 追加新段」，追加即末尾，不需要再 relocate。

### 定位过程（留作教训）

1. `dumpsys package com.mcp` → 确认装的是 1.0.9、进程 03:57 重启过（排除「装的是旧包」）；
2. 从已安装 APK 里抽 dex → `classes9.dex` 含「长期记忆（索引）」与 `composeOpenAiVolatileSections`
   （排除「构建没带上」）；
3. 用真实 memory.json 跑全链路单测 → 索引行能正确产出（排除「数据层/渲染层」）；
4. `logcat` 里看到 `工具续聊: messages=505` 与 `DSH/RESP: 请求 .../responses`，
   而请求体里 `input` 一条 system 都没有 → 指向「续聊路径没写易变段」。

第 4 步是关键：**不要只看用户提问那一轮的请求**，要看工具续聊那一轮的。

## 10. 减少对前缀缓存的破坏（设计约束）

记忆索引是**易变段**（不进 system，放历史之后、当前提问之前）。但即使放在易变段，
它的**内部顺序与稳定性**仍然决定缓存命中率 —— 缓存按内容前缀逐字节匹配。

### 做对的四件事

| 措施 | 原因 |
|---|---|
| 记忆索引**不进 system message** | system 一变，其后全部历史失效。记忆随时可能新增一条，放 system 等于每存一条废一次缓存 |
| 易变段排在本轮提问**之后** | 变化的永远是最末一段，前面的 system + 历史可被下一轮完整复用 |
| 易变段**内部**按变化频率从低到高排：记忆 → 待办 → 操作记录 → 子 Agent 通知 | 一段变化只让它自己及其之后失效。把最稳定的记忆放末尾，它一变就让整段易变区重算 |
| 索引排序**确定性**：置顶 > updatedAt 倒序 > id | 顺序一抖，整段文本就变。加 id 兜底是为了同批导入（updatedAt 相同）也有确定顺序 |

### 刻意不做的事

- **不把命中计数（hitCount）放进索引行**：它会随每次检索变，等于每次检索都让缓存失效；
- **不在索引里放"最近命中的排序"**：那同样是访问即变；
- **限制条数（24 条 / 4000 字符）**：超出的不注入，而不是每轮重新挑选子集 —— 每轮换子集等于每轮换前缀。

### 已验证

`MemoryPromptInjectionTest.volatileSection_orders_stable_parts_first` 锁住段顺序：
记忆 → 待办 → 操作记录 → 子 Agent 通知，任何一次重排都会让测试失败。

## 11. complete 预设为什么曾把记忆一起关掉（已修）

### 现象

记忆库里有 2 条、`inject_into_prompt=true`，模型却完全不知道它们存在。日志：

```
DSH/MEMORY: 生成记忆索引: 总 2 条, 启用 2 条
DSH/MEMORY: 记忆段: provider=true 原始=185 有效=185   ← 段确实生成了
DSH/MEMORY: 易变段按预设整体关闭（complete/bare）      ← 但整段被丢弃
```

### 根因

`assets/presets/ptc.json` 里写着 `"complete": true`，而 `renderOpenAiVolatileSections`
开头是一刀切：

```kotlin
if (complete) return ""      // 四段全关，包括记忆索引
```

易变段共有四块，被同一个闸门控制：

| 段 | 变化频率 | 该不该被 complete 关 |
|---|---|---|
| 长期记忆（索引） | 极低：只有增删改记忆时才变 | **不该** |
| 当前待办任务 | 高：任务一推进就变 | 该 |
| 最近操作记录 | 最高：每轮工具调用都追加 | 该 |
| 子 Agent 完成通知 | 高且体积大 | 该 |

判据错位在于：`complete` 的语义是「只保留稳定前缀、不追加每轮变化的附加内容」，
而记忆索引**本身就是稳定前缀**（185 字符，往往整场会话都不变）。把它连坐关掉，
等于用一个「省 token / 保缓存」的开关，去关掉了一个最省 token、最保缓存的东西。

### 修法：complete 降级为默认值，四段各有独立开关

新增 `PromptBlockMode.VOLATILE` 与四个块：
`MEMORY_INDEX` / `VOLATILE_TODO` / `VOLATILE_OP_HISTORY` / `VOLATILE_AGENT_NOTICE`。

判定收敛到一个纯函数 `PromptBlockConfig.volatileEnabled(id, completeOrBare)`：

```
用户显式设置过（设置页写过 enabled_<ID>）→ 以用户为准
否则：MEMORY_INDEX                    → 恒为 true（不受 complete 影响）
      其余三段                        → !completeOrBare
```

顺带修掉一个隐藏问题：**易变四段此前根本不在设置页里**。
`PromptBlockId` 只有 12 块，易变段一块都没有，所以用户没有任何逐段控制手段。
现在它们作为「易变段（独立消息）」出现在提示词组成卡片里，可单独开关。

### 验证

`MemoryPromptInjectionTest`：
- `complete_preset_keeps_memory_but_drops_volatile_noise`：complete 下记忆在、其余三段不在；
- `explicit_block_switch_overrides_complete_default`：显式关记忆 / 显式开待办都压过预设默认；
- `volatileSection_respects_complete_preset`：旧断言（四段全空）已改为新语义，保留名字便于追溯。
