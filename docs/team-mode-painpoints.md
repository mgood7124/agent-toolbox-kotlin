# 团队模式：痛点解析 + 高效协同方案
    
    > 状态：**已实施**（5 个卡点全部落地，见 §6 实施记录）
    > 依据：本仓当前实现（`app/src/main/java/com/mcp/team/*`、`core/.../core/team/*`、`AgentOrchestrator`、`SessionToolboxes`）
    > 目标：把「团队模式」从「能用」推到「高效协同」
    
    ---
    
    ## 0. 一句话结论
    
    团队模式的**骨架是对的**（照抄 deepseek-harness：任务板 + 认领 + 依赖 + 写范围 + 完成通知），
    但**协同效率卡在 5 个地方**：
    
    | # | 痛点 | 现状 | 影响 |
    |---|---|---|---|
    | P1 | 任务板是「可选件」 | 提示词明说「小事不要上板」 | 主控多不建任务 → 板子空 → 认领/依赖/写范围全失效 |
    | P2 | 派活与建任务**不联动** | `subagent` 不自动建任务，要模型自己调 `team_task_create` | 主控忘了建 → 子 Agent 没任务可认领 → `teamBoardReport` 报「一条都没认领」 |
    | P3 | 子 Agent 结果**一次性** | 结果进「易变段」，只发一次 | 主控若那一轮没读到（压缩/切轮），结论就丢 |
    | P4 | 并发硬上限 4、空闲超时 180s | `maxConcurrentSubagents=4`、`timeoutMs=180s` | 大团队派 6 个活 → 2 个排队；长任务 3 分钟没调工具就被杀 |
    | P5 | 进度**不推**主控 | 子 Agent 的 `progress` 只写任务板文件，主控要主动 `team_task_list` 才看得见 | 主控「不知道它在干嘛」，只能轮询（提示词还禁止轮询） |
    
    ---
    
    ## 1. 现状盘点（事实）
    
    ### 1.1 工具面（团队模式补进会话桶）
    
    `SessionToolboxes.TEAM_TOOLS`：
    
    ```
    subagent, agent_workflow, list_agents, agent_status,
    send_message, interrupt_agent, wait_agent,
    team_task_create, team_task_list, team_task_get, team_task_update
    ```
    
    - 团队开关：`ChatSession.teamMode`（**默认 false**，会话级）
    - 打开后「只动两件事」：补工具面 + 系统提示词多一段 `TEAM_POLICY_TEXT`
    - 后端要求：`AgentCapability.supportsSubagent`（OpenAI 兼容后端）
    
    ### 1.2 任务板（`core/team/TeamTaskBoard` + `app/TeamTaskStore`）
    
    | 项 | 值 |
    |---|---|
    | 上限 | `MAX_TASKS = 200` |
    | 认领超时回收 | `STALE_CLAIM_MILLIS = 30min`（且负责人会话不在册才回收） |
    | 墓碑保留 | `TOMBSTONE_KEEP = 50` |
    | 存储 | `filesDir/team_tasks_<teamId>.json`（原子写） |
    | teamId | = 根会话 id（`TeamRoot.of`） |
    | 授权 | claim 谁都能；其余要求 owner 或 Lead；reassign 只有 Lead |
    | 写范围 | `writeScopes` + `pathWithinScope`，**advisory**（`TeamWriteGuard` 只提示不阻止） |
    | 状态机 | pending / in_progress / completed / deleted（**无「验收」**，verified 已下线） |
    
    ### 1.3 子 Agent 执行（`AgentOrchestrator`）
    
    | 项 | 值 |
    |---|---|
    | 并发上限 | `maxConcurrentSubagents = 4`（设置页 0–16） |
    | 并行开关 | `agent_parallel` 默认 false，但**团队模式强制并行**（`effectiveParallelFor`） |
    | 空闲超时 | `timeoutMs = 180_000`（只在「连续输出正文且未调工具」时累计） |
    | 委派深度 | `AgentDepth.maxDepth = 3`（设置页可调，硬上限 10） |
    | 共享记忆 | `sharedMemory` 12 条（**实例级**，ToolRuntime 重建即清空） |
    | 结果注入 | `AgentResultInbox` → 易变段（一次性） |
    | 完成通知 | 含 `<stop reason>` + `<team-board>` 状态报告 |
    
    ### 1.4 `agent_workflow`（DAG 编排）
    
    - 一次声明多步（`id/task/depends_on/when`），拓扑排序后**按层并行**
    - ⚠️ **宿主单次工具调用等待上限 ≈ 280s**：超时掐断 → 聚合结果全丢
    - 因此提示词明说：长活/多步改用 `subagent`（逐个交卷）
    
    ---
    
    ## 2. 痛点逐条解析
    
    ### P1 · 任务板是「可选件」→ 板子常年是空的
    
    `TEAM_POLICY_TEXT` 第一句就是：
    
    > **任务板是可选件，不是必经流程。** 小事直接 `subagent` 派出去，**不要上板**。
    
    这条本身没错（避免小事写两遍），但**没有给出「什么算小事」的判据**，
    模型于是倾向于「都不上板」—— 而 `teamBoardReport` 的实测记录写着：
    
    > 实测过三轮，其中两轮子 Agent 完全没调任务板工具，主控却以为活在进行中。
    
    **后果**：任务板的价值（认领 / 依赖 / 写范围冲突）全部落空。
    
    **建议**：
    - 在 `TEAM_POLICY_TEXT` 里给**硬判据**（例如「≥2 个队友 || 有依赖 || 会改文件 → 必须上板」）
    - 主控派 `subagent` 时，在**工具结果**里追加一句「这条活没上板」的提醒（软引导，不阻止）
    
    ### P2 · 派活与建任务不联动
    
    现状：`subagent` 工具**不**自动建任务；`team_task_create` 只有模型主动调才会建。
    （grep 确认：`TeamTaskStore.create` 唯一调用点是 `TeamTaskTools.createTool`。）
    
    **后果**：主控「派了活但没建任务」→ 子 Agent 拿不到 task id → `team_task_list` 空 →
    子 Agent 的 `TEAM_MEMBER_POLICY_TEXT` 教它「先看板、再 claim」→ 它找不到自己的活 →
    要么空转、要么直接干活（`teamBoardReport` 报「一条都没认领」）。
    
    **建议**（二选一，或都做）：
    - **A**：`subagent` 加可选参数 `task_id`；主控建了任务就传，子 Agent 的 `prompt` 里自动注入
      「你的任务是 task-N，先 claim 再干」—— 把「模型自觉」变成「协议保证」
    - **B**：`subagent` 派活时若团队开着且没有对应任务，**在工具结果里附一句**
      「建议先 `team_task_create` 再派，否则队友不知道认领哪条」
    
    ### P3 · 子 Agent 结果「一次性」进易变段
    
    `AgentResultInbox` 把结果排进会话的易变段，**只发一次**（`sentVolatileParts` 快照）。
    若那一轮主控在压缩 / 切轮 / 上下文被截断 —— 结论就丢了，
    而**历史里只有一张 `agent_notice` 卡片**（给人看），模型读不到。
    
    **建议**：
    - 结果同时落成**历史消息**（带 `source=agent_notice`），与「易变段注入」双轨
    - 或：`agent_status(task_id)` 的返回里带上完整结果（现在已有 `fullResult` 落盘），
      提示词里明确「没收到的结果用 `agent_status` 取」
    
    ### P4 · 并发 4 + 空闲 180s + workflow 280s
    
    | 限制 | 值 | 问题 |
    |---|---|---|
    | `maxConcurrentSubagents` | 4 | 大团队派 6 个活 → 2 个排队（轮询 100ms，等 `timeoutMs` 180s 就超时） |
    | `timeoutMs` | 180s | 「连续 3 分钟没调工具」就杀 —— 长思考 / 大文件分析会误杀 |
    | `agent_workflow` | 280s | 宿主掐断 → 聚合结果全丢 |
    
    **建议**：
    - 并发：团队模式下**默认放宽到 6–8**（团队是「同时推进多件事」的常态）
    - 空闲超时：与「工具执行时间」解耦（现在已解耦，但 180s 对长思考仍偏紧）→ 建议 300s 起
    - workflow：把「超时掐断」改成「**先返回 partial**」（已跑完的步骤结果先给，剩余标注 running）
    
    ### P5 · 进度不推主控
    
    子 Agent 调 `agent_progress` → `TeamProgressSync.push` → 写任务板 `progress` 字段。
    **主控要主动 `team_task_list` 才看得见**（而提示词又禁止轮询）。
    
    **建议**：
    - 进度**节流推送**给主控（例如每 30s 或每 3 条进度一条），走易变段
    - 或：在 `list_agents` 的返回里带 `progressMessage`（现在 `AgentNode` 已有，但 `list_agents` 没带）
    
    ---
    
    ## 3. 高效协同方案（按优先级）
    
    ### 阶段一：把「协议」补上（不改架构，1 天内可做）
    
    1. **`subagent` 加 `task_id` 可选参数**（P2-A）
       - 主控建任务后派活时传 `task_id`
       - 子 Agent 的 `prompt` 自动注入「你的任务是 task-N，先 `team_task_get` 拿 revision 再 claim」
    2. **`TEAM_POLICY_TEXT` 给硬判据**（P1）
       - 「≥2 个队友 / 有依赖 / 会改文件 → 必须上板」写死
    3. **`list_agents` 返回带 `progressMessage`**（P5）
       - 主控看板时一眼看到「做到哪了」
    
    ### 阶段二：把「结果」变可靠（2–3 天）
    
    4. **子 Agent 结果双轨**（P3）
       - 易变段注入（给模型）+ 历史消息（给回看）
       - `agent_status` 返回完整结果（已有 `fullResult`，接上即可）
    5. **`agent_workflow` 超时先返回 partial**（P4）
       - 已完成的步骤结果先聚合返回，剩余标 `running`
    
    ### 阶段三：把「并发」放开（需评估内存）
    
    6. **团队模式并发默认 6–8**（P4）
       - 注意：Android 内存受限（512MB Java 堆），要实测
    7. **空闲超时 180s → 300s**（P4）
    
    ---
    
    ## 4. 现状里**已经做对**的（别动）
    
    - 团队模式**强制并行**（`effectiveParallelFor` 含 `isTeamMode`）→ 不会出现「开了团队却只能一个一个派」
    - 任务板**原子写** + **墓碑清理** + **stale 回收**（30min + 人不在册）
    - 写范围**只提示不锁**（advisory）—— 加锁会引入「队友死了锁不释放」
    - 子 Agent 结果**不截断**（`MAX_INJECT_CHARS = Int.MAX_VALUE`，注释里写清了理由）
    - 团队说明放**易变段**（不污染 system 前缀缓存）
    - 子 Agent **共享同一套工具面**（不削减），深度预算单独控制
    - `ask_parent` 的 `awaiting-decision` 语义（不是「做完了」，是「球在你手里」）
    
    ---
    
    ## 5. 一句话行动清单
    
    | 优先级 | 改动 | 文件 |
    |---|---|---|
    | P0 | `subagent` 加 `task_id` + prompt 注入 | `SubagentTools.kt` / `AgentOrchestrator.kt` |
    | P0 | `TEAM_POLICY_TEXT` 给硬判据 | `SystemPromptComposer.kt` |
    | P1 | `list_agents` 带 `progressMessage` | `SubagentTools.kt` |
    | P1 | 子 Agent 结果落历史 + `agent_status` 带完整结果 | `AgentResultInbox.kt` / `ChatBridge.kt` |
    | P2 | 团队模式并发 6–8、空闲超时 300s | `AgentOrchestrator.kt` |
    | P2 | `agent_workflow` 超时返回 partial | `AgentWorkflow.kt` |
    

---

## 6. 实施记录（已落地）

| # | 改动 | 文件 | 说明 |
|---|---|---|---|
| P2 | `subagent` 新增 `task_id` 可选参数 | `core/.../subagent/tool/SubagentTools.kt` | 传了就把「先 team_task_get 拿 revision → claim → 干活 → complete」写进子 Agent 的 prompt |
| P2 | 团队模式未传 `task_id` 的软提醒 | 同上 | 返回串里附一句「建议先 team_task_create 再把 task_id 传给 subagent」（不阻止） |
| P2 | `SubagentToolBinding.teamModeOf` 注入口 | 同上 + `app/.../composition/ToolRuntime.kt` | core 不认识会话级开关，由 app 注入 `isTeamMode` |
| P1 | `TEAM_POLICY_TEXT` 加**硬判据** | `core/.../prompt/SystemPromptComposer.kt` | 「≥2 队友 / 有依赖 / 会改文件 / 跨轮 → 必须上板」；顺序第 2 步改成「把 task id 填进 `task_id` 参数」 |
| P1 | 队员版提示词补一句 | 同上 | 「任务正文里若写着『你的团队任务是 task-N』，那就是你的那条」 |
| P3 | `agent_status` 结算后返回 `fullResult` | `SubagentTools.kt` | 此前只说「去读 jsonl」；目录里本来就有 `fullResult`，接上即可 |
| P4 | 团队模式沿用设置的并发/空闲超时 | `app/.../agent/AgentOrchestrator.kt` | 用户明确「空闲超时、轮次上限、并发排队超时是需要的，这些都在设置里」：直接取 `agent_max_concurrent` / `agent_timeout_sec` / `agent_max_rounds`，不设团队地板/豁免 |
| P5 | `list_agents` 带 `progressMessage` | `SubagentTools.kt` + `ToolRuntime.kt` | `SubagentChildRow.progressMessage` 字段；`listChildren` 绑定从 `AgentTaskRegistry.listByParent` 取 |
| P5 | 易变段 `team_progress` | `app/.../ChatBridge.kt` | `teamProgressText(sid)` 汇总「还在跑的子 Agent 的最新一句进度」，`renderVolatileParts` 只发变化段 |

**验证**：`:core:compileDebugKotlin` / `:app:compileDebugKotlin` BUILD SUCCESSFUL；
`:app:testDebugUnitTest` **1090 tests, 0 failures, 0 errors**（新增 `TeamModeCoordinationContractTest` 5 条契约）；
`:app:assembleDebug` BUILD SUCCESSFUL（APK 00:11）。

**已做（第三轮）**：P4 的 `agent_workflow` 超时返回 partial。

| # | 改动 | 文件 | 说明 |
|---|---|---|---|
| 超时收尾 | `WORKFLOW_BUDGET_MS = 240_000L` + `withTimeoutOrNull` 包住执行 | `app/.../agent/AgentWorkflow.kt` | 工作流自己有一个早于宿主 280s 掐断线的预算，到点就收尾 |
| 完成即写 | `results[step.id] = stepResult` 挪进 async 内部 | 同上 | 旧实现等 `awaitAll()` 才写 → 超时后一条都没写；现在完成一条写一条 |
| 放行取消 | `catch (e: CancellationException) { throw e }`（async 内 + runStep 内） | 同上 | 超时/外部取消不是「步骤失败」，是「还在跑」——不能写成 failed |
| 汇总加 running | `WorkflowSummary.running` + `summarize` 三态判定 | 同上 | running 不算 failed、不算 skipped、不算 ok；有 running → 整体 partial |
| 顶层字段 | `timed_out` / `running_steps` | 同上 | 超时收尾时如实告诉主控哪些步骤还没出结果 |
| 工具说明 | description 里的 280s 段落改写 | 同上 | 从「超时结果全丢」改成「到点先收尾、partial」 |
| 契约测试 | `AgentWorkflowTimeoutPartialContractTest`（6 条） | `app/src/test/java/com/mcp/agent/` | summarize 的 running 语义 + 源码契约 |

**验证**：`:app:compileDebugKotlin` BUILD SUCCESSFUL；新测试 6 条全过；全量 `:app:testDebugUnitTest` **1101 tests, 2 failures** ——
2 个失败是**既有的前端漂移**（`HtmlAssetParityTest` / `PtcCallListTest`：`chat_desktop.html` 的 `renderPtcCalls` 加了 `desc` 参数，`chat.html` 没跟上），
与本次改动无关（那两个测试只读 html），且不在本任务 write_scopes 内，未动。

---

## 7. 第二轮：主动干活 / 主动找活 / 队友沟通

| # | 改动 | 文件 | 说明 |
|---|---|---|---|
| 主动找活 | RouterPulse 加 `autoSeek` 开关（默认关） | `app/.../RouterPulse.kt` | 没有待办、板子上也没活时，也允许叫醒它「看看有什么可做的」；1 小时最多一次（`SEEK_COOLDOWN_MS`） |
| 主动找活 | `buildSeekBody(objective)` | 同上 | 正文说清「这不是用户消息」「可以什么都不做」「不要为了有产出而造活」 |
| 主动找活 | 设置页开关 | `SettingsFragment.kt` + `settings_card_agent.xml` + `strings.xml` | `switchRouterAutoSeek` + 说明文案（最激进的一档，默认关） |
| 队友沟通 | `list_agents(scope="team")` | `core/.../subagent/tool/SubagentTools.kt` | 列同团队全部成员（兄弟/堂兄弟/根），带 id/label/running/做到哪了 |
| 队友沟通 | `SubagentToolBinding.teamPeers` 注入口 | 同上 + `app/.../composition/ToolRuntime.kt` | 由 app 注入（TeamRoot + ChildSessionIndex），判据与 send_message 的 sameTeam 同源 |
| 队友沟通 | 提示词「和队友沟通」一节 | `core/.../prompt/SystemPromptComposer.kt` | 队员版：先 `list_agents(scope="team")` 看队友是谁 → 发现冲突直说 / 交接成果 / 问一句比猜强 |
| 队友沟通 | 主控版补一句 | 同上 | 「队友之间可以直接说话，别都揽成自己转述」 |
| 主动干活 | 提示词「主动干活」一节 | 同上 | 收到 `[团队自动推进]` 自检 → 能推进就直接推进；卡住一句话说清；做完更新待办；别复述清单 |

**验证**：`:app:testDebugUnitTest` **1095 tests, 0 failures, 0 errors**（新增 `TeamProactiveAndPeerTalkTest` 5 条契约；`TeamTaskOwnershipTest` 断言随契约更新）；
`:app:assembleDebug` BUILD SUCCESSFUL（APK 00:48，dex 里已确认含 `autoSeek`/`teamPeers`/`buildSeekBody`/`switchRouterAutoSeek`/「和队友沟通」）。
