# dsh 会话 / Agent 循环 / 子 Agent / 投影 —— 可落地事实报告
    
    > 供 mcp（Android / Kotlin）「一切皆插件」重构使用。
    > 证据范围：`/root/dshcap/node_modules/@deepseek-ai/` 下 `dsh-session`、`dsh-session-projection`、`dsh-session-projection-cache`、`dsh-agent-loop`、`dsh-subagent`、`dsh-subagent-spawn-in-process`、`dsh-subagent-fork-in-process`、`dsh-compaction`、`dsh-session-format*` 的 `README.zh.md` / `.d.ts`；未读 `.js` 实现体。
    > 说明：这一路原本委派给子 Agent，其中途因上游流中断（unexpected end of stream）失败，本报告由主控直接补完。覆盖范围因此比前三份窄——只抓「与插件化直接相关」的机制，不做全包逐节解剖。
    
    ---
    
    ## 0. 一页结论
    
    1. **dsh 的会话是「事件溯源的仅追加日志」，模型历史是**投影出来的**，不是存下来的。** `session.append(type, data)` 提交类型化事件，`session.deriveMessages()` 把日志投影成 `Message[]`。这条决定了「模型可见即已记录」不是纪律，而是结构必然。
    2. **投影（projection）是插件扩展点，不是内部实现。** 领域插件注册 `ProjectionDefinition`（key + schema + 初始状态 + 同步折叠 `apply(state, event)` + 可选 `wire`），客户端只读快照与变更流，两侧互不相识。
    3. **Agent 循环不是插件**，是 bundle（唯一的具体循环）；它通过事件暴露参与点（`agent/request`、`tools/*` 等），插件改行为靠挂事件而不是改循环。
    4. **子 Agent 是 seam**：服务（`ctx.subagents`）+ N 个提供方（spawn / fork / acp / codex / claude-code / sdk）+ 委派工具（`dsh-tool-subagent`），三者分开挂载，**只挂服务不会启用委派**。
    5. **压缩（compaction）是 seam + 后端**：`dsh-compaction` 只定义约定，后端 `dsh-compaction-basic` 才能真正压；README 明写「不要单独挂载它：没有后端就什么都不会压缩」。
    
    ---
    
    ## 1. 会话：仅追加日志 + 派生
    
    ### 1.1 三件套
    
    | 动作 | API（`dsh-session/README.zh.md`） |
    |---|---|
    | 创建 | `ctx.sessions.create(sessionId, { meta: { cwd } })`，绑定调用方 fiber |
    | 追加 | `session.append(type, data, opts?)` —— 先快照冻结载荷、校验无损 JSON，再通知观察者 |
    | 派生 | `session.deriveMessages()` —— 增量且带缓存 |
    
    原文关键句（同文件）：
    
    > `dsh-session` 在仅追加的会话日志中记录**每个模型可见事实**，并从该记录派生模型历史。消费方可以检查、回放、fork 和刷新会话，同时保留历史事件；压缩（compaction）会在活跃对话中隐藏被取代的条目，但不会删除它们。
    
    ### 1.2 surfaceOp：表层事件的追加/替换
    
    表层事件（`system/message` / `developer/message` / `user/message` / `assistant/message` / `tool/result`）必须带 `surfaceOp`：
    
    - 追加：`{ surfaceOp: 'append' }`
    - 替换：`{ op: 'replace', startSeq, endSeq }`，端点**包含边界**，按当前 surface 顺序解释
    
    **为什么重要**：压缩就是靠 replace 实现的——把一段旧对话替换成一条摘要，**原事件全部保留在日志里**。这是「回放能确定性重现同一份压缩后对话」的前提。
    
    ### 1.3 system/message 是 surface 的第 0 号节点
    
    原文：
    
    > `system/message` 承载渲染后的系统提示词：第一条是 surface 第 0 号节点，准入依据已准备调用的能力…**空系统节点不投影为消息**，因此清除提示词必须为所有生效的系统节点记录空内容替换，而非仅替换最新节点。
    
    这条对 Kotlin 侧的直接含义：**系统提示词也是一条会话事件，不是每轮现拼的字符串**。我们现在的 `SystemPromptComposer` 是每轮现算，没法回放「上一轮模型看到的提示词长什么样」。这是「模型可见即已记录」的缺口。
    
    ### 1.4 插件记录（plugin record）——第三方如何扩展事件类型
    
    `appendPluginRecord(session, type, data)`，名称必须是 `plugin:<owner>/<record>`，且：
    
    - 记录带 `ignorable: true`：**不认识某条记录的构建在读取时保留并跳过它**；
    - 记录**从不进入模型可见的 surface**；
    - resume 与 fork 随日志一起携带；格式迁移尽力保留。
    
    **这是「第三方能扩展事件类型」的确切机制**，也是我们最该抄的一条：`KnownEventTypes` 现在是白名单，未知类型大概率被丢弃。
    
    ---
    
    ## 2. 投影：领域注册折叠单元，客户端读快照
    
    `dsh-session-projection/README.zh.md`：
    
    > 领域为每个状态键贡献一个 `ProjectionDefinition`：一个 key、状态 schema、初始状态、同步折叠 `apply(state, event)`、可选的 `wire` 块（把状态投影为客户端视图），以及状态字段或折叠语义变化时递增的 `stateVersion`。
    
    几条硬细节：
    
    | 机制 | 说明 |
    |---|---|
    | 检查点 | `checkpoint(session)` 为每个单元产出 `(key → {ver, seq, val})`；`dsh-session-projection-cache` 持久化它，**冷读跳过全量日志加载** |
    | 水位 | 检查点用 `SessionSeqCursor`（空日志为 `-1`），回放起点用 `SessionLogOffset`；`restoreFloor` 把尾部读取锚定在最低可用水位前一个事件，**使缩短的日志可被检出** |
    | 变更通知 | live drive 保留前后两个原始 view，用 `Object.is` 判定变化；变化才通知 |
    | 版本不符 | `restore` 丢弃任何 `ver` 不匹配或声称越过存储末尾的行 |
    | host-only | 仅供 host 用的投影不暴露给客户端 |
    
    **对照我们的 `core/session/SessionProjection.kt`（127 行）**：形状接近（有折叠、有状态），缺三样——① 领域注册机制（现在是内部枚举）；② 检查点与版本号（重启后靠全量重放）；③ 变更通知的「谁关心哪个 key」。
    
    ---
    
    ## 3. Agent 循环：不是插件，是唯一的具体 bundle
    
    `dsh-agent-loop/README.zh.md`：
    
    > `dsh-agent-loop` 创建全新 agent 或恢复持久化会话，随后通过模型请求、流式响应、工具执行和持久会话历史驱动每个轮次。**只有标准的「调用模型、运行工具、重复」生命周期无法满足需求时，才应选择自定义 `Agent` 实现。**
    
    配置形态（可直接照抄的字段表）：
    
    ```yaml
    - name: '@deepseek-ai/dsh-agent-loop'
      config:
        maxParallelToolCalls: 10
        agents:
          - id: 'main'
            provider: deepseek
            model: deepseek-chat
            reasoningEffort: high
            cwd: /workspace
    ```
    
    | 字段 | 默认 | 含义 |
    |---|---|---|
    | `maxParallelToolCalls` | 10 | 每步并行安全调用数；`1` 为串行 |
    | `agents[].id` | 必填 | 稳定标签 |
    | `agents[].sessionId` | — | 确切身份：首次创建，重挂恢复 |
    | `agents[].resumeSessionId` | — | 加载持久会话而非新建；与 `sessionId` 互斥 |
    
    **Kotlin 对照**：我们没有「声明式 agent」——会话是用户在 UI 里建的，没有「启动时按配置拉起 N 个 agent」的概念。这不影响主链路，但缺了「无头模式」与「一个部署跑多个预置 agent」的能力。
    
    ---
    
    ## 4. 子 Agent：服务 + 提供方 + 工具，三件分开挂
    
    `dsh-subagent/README.zh.md`：
    
    > `dsh-subagent` 通过具名提供方委派工作，并收集受管理 activation 的结果。本地 spawn 和 fork 子级保留持久会话以接受后续消息；ACP、DSH SDK、Codex 与 Claude Code 执行一次。所有子级共享准入、取消、所有权与发现机制。
    
    最小启用配置（原文）：
    
    ```yaml
    - name: '@deepseek-ai/dsh-subagent'
    - name: '@deepseek-ai/dsh-subagent-spawn-in-process'
    - name: '@deepseek-ai/dsh-tool-subagent'
      config:
        provider: spawn
        toolName: subagent
    ```
    
    > 工具立即返回子会话 ID，后台 activation 结算后父级收到完成通知。**仅挂载服务本身不会启用委派。**
    
    这条「三件分开」是 dsh 插件化最标准的示范：
    - **服务**（约定 + 路由）：`registerProvider(provider): () => void`
    - **提供方**（实现）：spawn / fork / acp / codex / claude-code / sdk，六选 N
    - **工具**（面向模型的入口）：`toolName` 可配，**同一份实现挂两行就是两个模型可见工具**（`subagent` 与 `subagent_fork`）
    
    **Kotlin 对照**：`core/subagent/`（17 文件 / 3451 行）已经有 `SubagentRuntime.registerProvider` / `unregisterProvider` / `providerNames()`，形状是对的。缺的是「工具与提供方解耦」——我们的 `subagentTool()` 是单例，不能像 dsh 那样「一份实现、两行配置、两个工具名」。
    
    ---
    
    ## 5. 压缩：seam + 后端，单独挂载等于无效
    
    `dsh-compaction/README.zh.md` 两句最硬的话：
    
    > 不要单独挂载它：没有后端就什么都不会压缩。
    
    > 被遮蔽的内容仍保留在会话日志中，因此回放会话时能确定性能重现同一份压缩后的对话。
    
    配置分两半：`dsh-compaction`（约定）+ `dsh-compaction-basic`（后端）+ `dsh-command-compact`（按需 `/compact` 命令）。
    
    **Kotlin 对照**：`app/src/main/java/com/mcp/compaction/` 有实现，但压缩结果是「改写消息列表」而不是「追加一条 replace 事件」——所以**压缩后回放不出同一份对话**。这是与 dsh 最大的结构性差异之一。
    
    ---
    
    ## 6. 与 mcp 的差距清单
    
    | # | dsh 机制 | 我们的现状 | 判定 |
    |---|---|---|---|
    | 1 | 会话 = 仅追加事件日志，历史靠投影 | `SessionEvent` 存在，但消息列表是另存的一份 | **要换形态搬**（改造成本高，建议阶段三之后单独立项） |
    | 2 | 系统提示词是 surface 第 0 号节点 | 每轮现算，不落日志 | **能搬**（中等成本，收益是「能回放模型看到什么」） |
    | 3 | 投影单元由领域注册 | 内部枚举 + when 分支 | **能搬**（与阶段四的提示词段可扩展同源） |
    | 4 | 检查点 + 版本号 + 冷读 | 无，重启全量重放 | **能搬**（收益直接：大会话启动变快） |
    | 5 | 插件记录（`plugin:` 命名空间，ignorable） | `KnownEventTypes` 白名单，未知类型处理不明 | **必须搬**（这是「第三方能扩展」的入口） |
    | 6 | 子 Agent：服务 / 提供方 / 工具三件分开，工具名可配 | 服务与工具都有，但工具与提供方耦合，工具名不可配 | **能搬**（成本低，收益直接） |
    | 7 | 压缩 = 追加 replace 事件，原文保留 | 压缩 = 改写消息列表 | **要换形态搬**（成本高） |
    | 8 | 声明式 agent（配置里拉起 N 个） | 无 | **暂不搬**（单 App 无此需求） |
    
    ---
    
    ## 7. 对重构方案的影响
    
    一句话：**会话层不是这次重构的必做项，但它是「插件能不能扩展会话」的分水岭。**
    
    本次方案（PLAN.md）里五个阶段都不碰会话模型。建议：
    - **阶段零~四照原计划做**；
    - 会话层的三件事（插件记录、投影注册、提示词落日志）作为**独立的第六阶段**，在阶段四之后按需启动；
    - 唯一建议提前的：**插件记录（#5）**，因为它成本低（`KnownEventTypes` 加白名单 + ignorable 语义），却是「第三方插件能存自己的状态」的唯一入口。
    