# 插件化落地设计（档位 D：Plugin = Skill + MCP + 声明式）

> **实施状态（2026-11）**：实际落地**没有**采用本文的 `plugin.json` v1，而是直接解析
> dsh 分发包（`package.json` + `cordis.patch.yml` + `plugins/*.json` 能力声明）。
> 真实格式、生命周期与完成度见 [`plugin-system.md`](plugin-system.md)。
> 本文保留为设计推演：§8 清单里第 4/5 项以另一条路线实现，第 1/2/3/6/7/8/9 项未做。
    
    > 前文：[`docs/harness-plugin-architecture-review.md`](harness-plugin-architecture-review.md) 的对标结论、[`docs/plugin-refactor-plan.md`](plugin-refactor-plan.md) 的档位 A（工具注册去中心化）。
    > 本文回答一个更具体的问题：**mcp 能不能做出 dsh 那样的「插件」，生态（GitHub `dsh-plugin` 话题下的第三方包）能不能收？**
    > 本文只做设计与实施清单，**不改代码**。
    
    ---
    
    ## 1. 一句话结论
    
    **能做到插件，但只能做「带插件接口的扩展包」，做不了「可任意替换内核的插件框架」；而第三方 dsh 插件——尤其是带 UI 的——基本收不了。**
    
    这句结论可以拆成三句更准确的：
    
    1. **插件格式能统一**：现有 `Skill`（脚本能力）和 `MCP 远程服务器`（工具能力）已经是两种**各自跑通的**插件形态，缺的只是一个共同的外壳 `plugin.json` 和一份统一的安装/启用/卸载/权限生命周期。
    2. **插件内容能扩展**：一个插件包可以同时贡献「工具（3 种实现方式）+ 知识 + 依赖安装 + 提示词片段」，覆盖面已经接近 dsh 插件的日常用途。
    3. **插件生态接不过来**：dsh 插件是 **TypeScript 模块，跑在 Node + Cordis 运行时里**，通过 `ctx.xxx` 注册服务、通过 `ctx.on('tools/pre-execute')` 拦截、通过 `ConversationNodeDefinition` 贡献 UI 行。我们的宿主是 **Android 单进程 Kotlin**，两者之间隔着的不是「适配层」，而是**运行时本身**。
    
    ---
    
    ## 2. 为什么 dsh 那一套不能照搬
    
    | 差异点 | dsh | mcp | 后果 |
    |---|---|---|---|
    | 插件运行载体 | Node/TS 进程内模块，`import` 即加载 | Android 进程内的 Kotlin 对象，或 PRoot 里的**外部进程** | JS 插件无法直接 `apply(ctx)`，只能退化为「通过 MCP / CLI 进程边界呼叫」 |
    | 服务注册 | `ctx.tools.register()`，卸载自动撤销（`ctx.effect`） | `Toolbox.register/unregister`（我们**已有**撤销能力，但没有生命周期绑定） | 可逆性可以做，但得自己写引用计数 |
    | 事件拦截 | `tools/pre-execute`、`tools/post-execute`、`agent/*` 等 waterfall | **没有钩子点**，工具直接进 `Toolbox.dispatch` | 「权限门禁 / 结果改写 / 埋点」这类插件**目前无处挂载** |
    | UI 贡献 | 客户端插件包 + keyed renderer，可往会话里插业务行 | UI 是资源 XML + Fragment，无插件渲染入口 | 所有「带面板的插件」全部挡在门外 |
    | 配置组装 | profile → bundle → `cordis.patch.yml` 分层叠加 | 预设 JSON（提示词层）+ ToolPrefs/ToolGroups（工具层） | 服务层组合（"用 sqlite 存会话 + 远程沙箱跑 bash"）表达不出来 |
    | 插件分发 | `package.json` 的 `dsh.bundle` 字段，npm 生态 | APK 内置 assets + SAF 目录导入 | 没有包管理器，只能手动导入目录 |
    
    **最容易误判的一点**：不要以为「我们有 Skills，就等于有 Plugins」。差异在于 dsh 的插件**能改变宿主本身的行为**（换 LLM 后端、换文件系统、换执行世界），我们的 Skill **只能新增能力，不能改变宿主**。这是结构性差异，不是工程量差异。
    
    ---
    
    ## 3. 我们已有的「准插件地基」（盘点）
    
    | 已有能力 | 位置 | 作为插件地基的成色 |
    |---|---|---|
    | 技能包：`skill.json` + `scripts[]` + 依赖声明 | `app/.../skill/SkillDefinition.kt`、`SkillManager.kt` | ★★★★ 已是完整生命周期：discover → 校验 → 注册脚本工具 → 启停 → 卸载 → 重扫 |
    | 技能脚本执行通道 | `SkillManager.registerScriptTools` → PRoot `executeBash` | ★★★★ 支持 bash/py/node/wasm、前后台、超时 |
    | 技能依赖安装 | `skill/requirements.txt`、`apt-requirements.txt`、`SkillDependencyPlan` | ★★★★ 指纹短路、逐包判断、失败可重试——**这正是插件「安装」该有的样子** |
    | 远程 MCP 工具注册/注销 | `McpRemoteRegistry`（`refresh` / `unregister` / `reregisterFromCache`） | ★★★★ 已具备「连接→拉清单→注册→断连即注销」的可逆性，是现成的最佳范式 |
    | 工具可用性三重门 | `ToolPrefs.isEnabled` ∩ `Preset.allows` ∩ `AgentCapability` | ★★★★ 插件的工具天然能复用这套门控 |
    | 能力接缝注册表 | `CapabilityRegistry`（fs / shell / subprocess） | ★★★ 只有 3 个接缝，且是 `var` 直接替换，无生命周期、无权限 |
    | 热重扫 | `ToolRuntime.rescanSkills()` → `SessionToolboxes.rebuildAll()` | ★★★★ 安装完就能生效，无需重启 |
    
    **结论：地基够了。** 我们不需要发明一套新的加载器，需要的是**把已有的两套（Skill / MCP）套同一个外壳，并补上生命周期、权限与来源管理**。
    
    ---
    
    ## 4. 目标形态：Plugin = 一个目录，四类贡献
    
    ### 4.1 包结构
    
    ```
    filesDir/plugins/<pluginId>/
      plugin.json                 # 清单（必需）
      KNOWLEDGE.md                # 给模型看的说明（可选，进提示词）
      scripts/*.sh|*.py|*.js      # 脚本工具（可选）
      requirements.txt            # pip 依赖（可选）
      apt-requirements.txt        # 系统依赖（可选）
      mcp.json                    # 外部 MCP 服务器声明（可选）
      bin/<tool>                  # 外部可执行（可选，如 Node CLI 插件）
    ```
    
    注意：`plugin.json` **不新造一套字段**，而是 `skill.json` 的超集。只要 `scripts` 段与 `SkillDefinition` 完全一致，现有 `SkillManager` 就能零改动加载——这是「先兼容、后扩展」的关键。
    
    ### 4.2 清单格式（`plugin.json` v1）
    
    ```json
    {
      "id": "excel-batch",
      "name": "Excel 批量处理",
      "version": "1.0.0",
      "minApp": "1.0.1",
      "description": "读取 xlsx、按规则筛选并导出汇总表",
      "author": "someone",
      "license": "MIT",
      "source": { "kind": "github", "url": "https://github.com/x/y" },
    
      "requires": ["python3"],
    
      "permissions": {
        "network": { "allow": false },
        "write":   { "allow": true, "roots": ["/sdcard/Download"] },
        "exec":    { "allow": "declared" }
      },
    
      "contribute": {
        "scripts": [
          { "name": "summarize", "description": "汇总", "entry": "scripts/sum.sh",
            "interpreter": "bash", "timeout": 120,
            "params": [{ "name": "dir", "type": "string", "required": true }] }
        ],
        "knowledge": "KNOWLEDGE.md",
        "mcp": "mcp.json",
        "promptSection": "插件 excel-batch 已安装：处理 Excel 时优先用 skill_excel_batch_summarize。"
      }
    }
    ```
    
    三个设计取舍，都是踩过坑之后的结论：
    
    - **`id` 而不是 `name` 作为主键**：技能现状是「目录名可以 ≠ 技能名」，历史上因此出现过「导入后开关对不上」的 bug（见 `SkillManagementFragment.importFromUri` 注释）。插件必须在清单里声明稳定 `id`，目录名只作展示。
    - **`permissions` 是声明式、默认收敛**：不声明就按最严处理（无网络、只写自己目录）。参考 `SandboxMounts` 的「默认零暴露，用户显式授权才放行」。
    - **`promptSection` 进入提示词要过 `SystemPromptComposer`**，且必须是常量文本——不接受插件动态命中什么就注入什么，否则提示词不可复现（对应 dsh 的「模型可见即已记录」纪律）。
    
    ### 4.3 三种工具实现，统一成一个 `ToolDef`
    
    | 实现 | 载体 | 已存在的代码 | 权限姿态 |
    |---|---|---|---|
    | 脚本工具 | PRoot 里的进程 | `SkillManager.registerScriptTools` | 中：受 `permissions.exec` 约束 |
    | 外部 MCP 服务器 | 独立进程 / HTTP | `McpRemoteRegistry.refresh` | 中：连接即用户显式动作 |
    | 进程内 Kotlin 工具 | 宿主 JVM | 需 `DexClassLoader`（**这次不做**） | 高：等于任意代码执行 |
    
    前两种今天就能用，第三种明确排除（见 §7）。
    
    ### 4.4 生命周期
    
    ```
    discover()     扫描 filesDir/plugins/ + assets/plugins/（assets 只读，用户目录同名覆盖）
      ↓
    validate()     id 唯一 / minApp / requires / 权限合法性 / 脚本入口存在
      ↓
    install()      按 apt-requirements → requirements 顺序装依赖（复用 SkillDependencyPlan 指纹短路）
      ↓
    enable()       注册工具到 Toolbox（受 ToolPrefs ∩ Preset.allows 过滤）→ SessionToolboxes.rebuildAll()
      ↓
    disable()      Toolbox.unregister 全部本插件工具 + 收回提示词片段
      ↓
    uninstall()    清理目录 + 清 pref 开关 + 清依赖指纹 + pruneOrphans
    ```
    
    这套状态机**基本都是现成的**，只是现在被写死在 `SkillManager` 里、且只管脚本工具。改造方式是**抽取接口而不重写实现**：
    
    ```kotlin
    interface PluginContribution {
        fun toolDefs(ctx: PluginContext): List<ToolDef>
    }
    
    interface PluginRuntime {
        val id: String
        fun install(): Result<Unit>
        fun enable(): Int          // 返回注册的工具数
        fun disable(): Int         // 返回注销的工具数
        fun uninstall(): Boolean
    }
    ```
    
    `SkillContribution` 与 `McpContribution` 各实现它，`SkillManager` / `McpRemoteRegistry` 原地改一行「实现接口」，**不改内部逻辑**。
    
    ### 4.5 加载顺序（决定行为可预测的关键）
    
    ```
    1. ToolRuntimeFactory.create()
    2. ├ SessionToolboxes 建立会话桶
    3. ├ assets 内置插件（只读、始终启用）
    4. ├ filesDir 用户插件（按 pluginId 字典序，保证确定性）
    5. ├ 每个插件：validate → (已装则)enable
    6. ├ 远程 MCP 服务器（`McpRemoteRegistry.reregisterFromCache`，不联网）
    7. └ 预设应用（`PresetRuntime.apply` 做最后一道白名单裁剪）
    ```
    
    **列表必须确定性排序**。现在的 `discoverAndLoad()` 依赖 `File.listFiles()` 的返回顺序，在 ext4 上通常稳定但它不保证——插件工具名相同时「谁覆盖谁」就成了不可复现的问题。
    
    ---
    
    ## 5. 与 dsh 的对应表：哪些能抄，哪些抄不了
    
    | dsh 机制 | 我们能不能要 | 理由 / 替代 |
    |---|---|---|
    | `ctx.tools.register()` | ✅ 已有 | `Toolbox.register/unregister` |
    | `ctx.effect` 可逆注册 | ⚠️ 建议补 | 现在靠 `rescanSkills` 全量重建；插件化后需要按插件 id 精确撤销（`McpRemoteRegistry` 的 `registeredByServer` 就是雏形） |
    | bundle / `dsh.bundle` 字段 | ✅ 已等价 | `plugin.json` = 我们的 bundle 清单 |
    | profile + patch 分层 | ❌ 不做 | Android 单 App，没有多载体（Web/Headless/SDK/ACP）需求，复杂度撑不起 |
    | `ctx.llm` 换模型后端 | ⚠️ 部分 | 已有 `LLMClientFactory` 的 3 个注入点；可以升格成插件声明的 `providers`，但**限定白名单内**（deepseek / openai-compat / litert / mnn），不允许插件自带任意 HTTP 后端 |
    | `ctx.fs` / `ctx.shell` 换执行世界 | ⚠️ 部分 | `CapabilityRegistry` 已支持 proot / native-chroot 两套；接远程沙箱可以，但必须是**宿主内置提供方**，不由插件注册 |
    | hooks（`tools/pre-execute` 等） | ✅ 建议补 | **这是插件能力的分水岭**：没有钩子，插件只能「加工具」，永远做不了「权限门禁 / 结果脱敏 / 限流」。建议在 `Toolbox.dispatch` 前插入一个 `List<ToolInterceptor>`（先只做 pre-execute，足够覆盖权限场景） |
    | 客户端插件 + keyed renderer | ❌ 不做 | Android UI 无插件渲染入口；要做等于自研一个声明式 UI 引擎，与本项目的收益极不相称 |
    | HMR（热模块替换） | ❌ 不做 | 只在 `wasm` 脚本上勉强可行（现在确实有 wasm 分支）；Dex 热替换在非 root Android 上不可行 |
    | `dsh --dump-config` 可观测性 | ✅ 建议做 | 设置页加一个「当前组合」只读视图：加载了哪些插件、各注册了哪些工具、被谁的白名单裁掉了。**这是整个方案里性价比最高的单项** |
    
    ---
    
    ## 6. 关于「收 GitHub 插件」的可行性分层
    
    GitHub `dsh-plugin` 话题下的第三方包，按「能不能搬到 Android 宿主」分四层：
    
    | 层 | 特征 | 占比（估） | 处理方式 |
    |---|---|---|---|
    | **L1 云端能力插件** | 插件只负责把请求转到别人的托管服务（如「免费模型」类），核心在服务端 | 少 | ✅ 可接：写成 `mcp.json` 指向兼容服务，或直接配 OpenAI 兼容后端 |
    | **L2 纯工具/CLI 插件** | 提供若干个命令 / 脚本能力，无 UI | 较多 | ✅ **最值得接**：把它的 CLI 打进 PRoot（`bin/`），用 `plugin.json` 声明成脚本工具 |
    | **L3 带设置面板/状态条的 UI 插件** | 需要往 dsh Web Client 里插卡片、徽章、面板 | 相当多 | ❌ 不可接：Android 侧没有对应渲染入口 |
    | **L4 改宿主行为的插件** | 换 LLM 适配器、换存储后端、改工具执行流水线 | 少数但关键 | ❌ 不可接：等于要在 Kotlin 里重写一套语义 |
    
    **估个数量级**：真正能「零改造」落到我们这儿的，大概只有 L2，也就是少数最实用的那批。剩下的不是我们做得好不好，是**宿主形态不同**。
    
    ⚠️ **一个必须点明的风险**：`dsh-plugin` 话题页里有相当比例的仓库是「插件集市 / 提示词库 / 免费额度转发」性质，不是可执行插件。把它们当插件接进宿主，会把「第三方代码的信任边界」直接放大到用户手机上。平台的 `permissions` 声明**只能约束合法插件**，对**恶意**插件无效——真正有效的只有一条：**默认不自动启用，安装即弹权限清单，用户确认后才注册工具**。这与 dsh 桌面端「桌面也是插件」的自由度不可比，那是因为桌面插件服务的是自己的电脑，而我们是把它装进用户的手机。
    
    ---
    
    ## 7. 明确不做的事
    
    1. **不做 Dex 插件**（`DexClassLoader` 加载 jar）。技术上 Android 支持，但这等于「从网上下载 APK 的一部分并执行」，沙箱、签名校验、审查成本会吃掉全部收益。
    2. **不做 profile/patch 分层**。理由见 §5，照搬会得到「配置层比功能层复杂」的结果。
    3. **不做插件 UI 贡献**。唯一例外是「一个 Markdown 详情页」——插件包里放 `docs/`，在插件详情页用现有 `MarkdownViewerDialog` 渲染，零新增渲染能力。
    4. **不自动联网安装插件**。所有安装动作必须经过 SAF 目录选择（`btnSkillAdd` 已有此交互），不做「输入 URL 自动下载」。
    
    ---
    
    ## 8. 实施清单（按依赖排序）
    
    | # | 动作 | 文件 | 风险 |
    |---|---|---|---|
    | 1 | 抽 `PluginRuntime` / `PluginContribution` 接口 | `core/.../plugin/`（新增） | 低（纯新增） |
    | 2 | `SkillManager` 实现 `PluginRuntime`（不改内部逻辑） | `app/.../skill/SkillManager.kt` | 低 |
    | 3 | `McpRemoteRegistry` 实现 `PluginRuntime` | `app/.../McpRemoteRegistry.kt` | 低 |
    | 4 | 新增 `PluginCatalog`：合并两类来源、按 id 排序、统一 validate | `app/.../composition/PluginCatalog.kt`（新增） | 中（加载顺序影响行为） |
    | 5 | `plugin.json` 解析：先尝试 `SkillDefinition.fromJson`，失败再用插件 schema | `app/.../skill/SkillDefinition.kt` 附近 | 低（兼容期两条路径） |
    | 6 | `ToolInterceptor`（pre-execute）接入 `Toolbox.dispatch` | `tool-compiler/.../core.kt` | **中高**：dispatch 是热路径，且 PTC 子调用也走它 |
    | 7 | 设置页「当前组合」只读视图 | `SettingsFragment` + 新布局 | 低 |
    | 8 | 插件详情页（`docs/` + `KNOWLEDGE.md` 渲染） | `SkillManagementFragment` 扩展 | 低 |
    | 9 | 权限清单弹窗（安装时展示 `permissions`） | `SkillManagementFragment.importFromUri` 扩展 | 低 |
    
    **第 4 步是关键验收点**：改完后必须验证「`Toolbox` 里最终注册的工具集合与改动前逐项一致（除顺序外）」。建议用一个临时测试打印 `toolbox.names()` 前后对比。
    
    **第 6 步建议单独提交**，别和插件化主线混在一起——它改的是执行热路径，出问题的表现是「所有工具莫名失败」，与插件功能无关，混在一起会污染排查范围。
    
    ---
    
    ## 9. 一句话给决策者
    
    > 插件**机制**值得做（成本约一周，复用现有 Skill + MCP，风险低，收益是「新增能力不动公共文件」）；
    > 插件**生态**不要指望接 dsh 那批 —— 那不是工程量问题，是宿主形态问题。我们要的生态，得是「为 Android 宿主写的插件」。
    
    ---
    
    *本文档与前两份文档的关系：`harness-plugin-architecture-review.md` 回答「差距在哪」，`plugin-refactor-plan.md` 回答「工具注册怎么解耦」，本篇回答「插件到底做不做得成、做到什么程度」。*
    