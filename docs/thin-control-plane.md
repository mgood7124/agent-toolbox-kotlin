# 薄控制平面 Agent 团队（第一阶段）

> 来源：用户给的控制平面方案（1 协调 + 2–3 执行 + 1 独立评审 + 共享黑板 + 分级封驳）。
> 本文只记录**在本仓落地了什么、没做什么**，不重复方案原文。
> 依据：本仓团队模式（`docs/super-agent.md`、`docs/team-mode-painpoints.md`）。

## 1. 一句话

不新造一套团队：把已有的**团队任务板**当共享黑板，在它上面加风险等级、证据字段、
独立 Critic 评审、R3 人审入口和追加式审计事件；不引入常设的「六部」。

## 2. 角色映射

| 方案角色 | 本仓落点 | 说明 |
|---|---|---|
| Orchestrator | 根会话（团队开关打开的会话） | 只拆解 / 路由 / 合并；默认不审批，任务选 `review_mode=main` 时可审（不能审自己认领 / 产出的） |
| Worker | `subagent` 派出的子 Agent（带 task_id） | 认领任务、干完写 artifact/evidence/confidence |
| Critic / Verifier | 主控**另派**的子 Agent | 与 Worker 不同会话；工具侧校验独立性，只评审不改产物 |
| Arbiter / 人 | 团队任务页上的「通过 / 驳回」按钮 | `human` / `auto` 的 R3 只能走这里；其他任务也可由人兜底 |
| Blackboard | `TeamTaskStore` 任务快照 + `team_events_*.jsonl` | 任务字段见 §3；事件只追加 |
| 队内沟通 | `team_say` 群发（持久留档）+ `team_feed` 回看 + `send_message` 点名 | 只发给在线成员；离线/后加入的队友用 `team_feed` 补上下文 |
| Tool Gateway | 既有工具执行链 / 沙箱 / 权限门 | **未新增**：本阶段只做协议，不接管工具调用 |

## 3. 黑板字段（已实现）

任务上新增：

- `risk_level`：`r0` 低 / `r1` 普通（默认）/ `r2` 高风险（默认独立评审）/ `r3` 不可逆或责任归属（默认人审）
- `review_mode`：`auto`（按风险：R2 Critic、R3 人审）/ `main`（主控审）/ `critic`（独立 Critic 审）/
  `human`（只人审）。显式选 main/critic/human 时覆盖风险默认（低风险也审）
- `artifact` / `evidence` / `confidence`：Worker 交付必须写（R2/R3 强制；R0/R1 可选）
- `artifact_version`：每次 `complete` 提交 +1；评审记录绑定具体版本
- `artifact_author_id` / `artifact_author_name`：评审独立性按产物作者判
- `artifact_history`：最近 5 份旧版本（artifact / evidence / confidence / 作者 / 时间）；
  `team_task_get(include_history=true)` 才返回全文，列表只带数量
- 回滚：`team_task_update(action="rollback", artifact_version=N)` 把历史版本作为新版本重新提交
  （当前版本先归档进历史）；下游任务已经开始/完成时拒绝回滚
- `review`：最近一次结构化裁决（verdict / reason / severity / suggested_fix / required_evidence /
  reviewer_id / artifact_version / human）
- `review_status`：**派生字段**（`not_required` / `pending` / `awaiting_human` / `approved` / `rejected`），不单独存
- `updated_at`：最近变更时刻

事件（`team_events_<teamId>.jsonl`，追加式）：

`TaskCreated`、`ArtifactWritten`、`ReviewRequested`、`ReviewVerdict`、`ConflictRaised`、
`Escalation`、`Merged`。`PlanProposed` 预留给后续计划阶段。

## 4. 状态机

```
pending → in_progress → (R0/R1) completed
                     └→ (R2/R3) in_review → approve → completed
                                          └→ reject  → in_progress（原负责人返工）
```

规则（全部在 `:core` 的 `TeamTaskBoard`，可单测）：

- 需要评审的任务（`auto` 的 R2/R3，或显式选了 main/critic/human 的任务）`complete`：
  必须带 artifact + evidence + confidence（0–1），进入 `in_review`；
- 批准 / 驳回的授权：
  - `review_mode=main`：主控（团队根）可以审；但主控仍不能审自己认领 / 产出的任务；
  - `review_mode=critic` / `auto` 的 R2：团队根不行，负责人 / 产物作者不行，执行者派生的子会话也不行；
  - `review_mode=human` 或 `auto` 的 R3：模型侧一律 `TEAM_HUMAN_REQUIRED`，只有团队任务页 `human=true` 能过；
- 主控审 `main` 任务时由工具侧传 `reviewerIndependentOf` 放行（其余模式要求评审者在执行者分支之外）；
- 驳回必须结构化：reason + severity（blocker/major/minor）+ suggested_fix + required_evidence；
- 依赖按 `completed` 算：R2/R3 在 `in_review` 时，下游任务抢不动；
- Critic 用 `subagent(mode="plan")` 启动（只读、没有写文件工具），用 `team_review_verdict`
  提交裁决；plan 模式保留这个工具、剔掉 `team_task_update`，所以评审者无法改产物；
- 评审者硬校验：非 plan 只读（`reviewerReadOnly=false`）的 approve/reject 会被状态机拒绝；
  `planOnly` 随子会话描述符落盘，冷恢复时原样还原，避免只读 Critic 被恢复成可写；
- 所有写操作走 revision CAS；过期 revision 一律 `TEAM_TASK_STALE_REVISION`。

## 5. 模型侧工作流

1. 主控 `team_task_create(..., risk_level="r2")`；
2. `subagent(..., task_id=...)` 派 Worker；Worker claim → 干活 → `complete` 带三项交付；
3. 任务进入 `in_review` 时，`complete` 的工具处理会**自动派**一个 `mode="plan"` 的
   只读 Critic（auto R2 / critic 模式）；主控易变段另有「待处理评审」清单兜底。
   只有自动派失败时，主控才手动 `subagent(mode="plan", ...)` 补派；
4. Critic `team_task_get` → 读文件 / 核证据 → `team_review_verdict(verdict="approve"|"reject", expected_revision=...)`；
   （`review_mode=main` 的任务由主控自己审，不另派 Critic；`human` 由人审）
5. 驳回：Worker 按 review 的 required_evidence / suggested_fix 返工，再 `complete`；
6. `review_mode=human` 或 `auto` 的 R3：主控只提醒人在「团队任务页」点通过 / 驳回；
   心跳也会把 `in_review` 任务叫醒主控。`main` 由主控审、`critic` 由独立 Critic 审。

沟通：`team_say(message)` 持久留档到 `team_messages_<teamId>.jsonl`，并广播给**当前在线**的
同队成员（主控 / 直系父会话 + RUNNING/PENDING 子 Agent），不会唤醒历史子会话；
`team_feed` 回看最近消息（新加入/离线回来的队友能补上下文）；`send_message` 保留点名 + 冷恢复语义。
提示词要求 Worker 认领后报备、交付后交接、卡住/冲突时直接找队友；任务工具返回里带
`coordination_hint`（含下游任务与负责人，提醒点名交接）；子 Agent 启动时注入一次
「团队启动快照」（当前任务板 + 在线队友 + 最近 5 条队内消息，明确不是实时）。

成本：**不做单任务预算 / 自动降级**。子 Agent 的 token 用量由
`ChatBridge.recordSubagentUsage` 记入 TokenLedger 与会话流水；团队模式统一归到团队根（主控），
包括 `subagent` 工具（SubagentManager 接缝）的最终用量，不只是实时预览。

运行时长：团队模式同样沿用设置页的 `agent_timeout_sec`（空闲超时 + 并发排队等待窗口）、
`agent_max_rounds`（轮次上限）、`agent_max_concurrent`（并发上限，0 = 不限）；
不设团队专属地板/豁免。成本不设上限，统一归集到主控。工具级防挂死超时仍在。
任务板也不设任务总数与文本长度上限（长生命周期的团队不会在第 200 条任务上被卡住）。
旧同步 `agent_workflow` 自带 240s 预算且受宿主 280s 工具调用上限约束，团队模式不再暴露；
团队改用 `subagent` + 任务板，其运行保护沿用上述设置（非团队路径仍保留 workflow）。

可观测：`team_metrics` 从团队事件日志汇总任务创建、产物提交、评审请求/通过/驳回、
人工裁决、冲突、升级、合并、平均评审耗时、风险分布；只是聚合，不设成本上限，成本仍记主控。

## 6. 验证

- `core/src/test/kotlin/com/mcp/core/team/TeamReviewProtocolTest.kt`
  （R2 交付要求、R0/R1 直通、自审拒绝、结构化驳回、R3 人审、review_mode 覆盖、依赖门、CAS、事件、产物历史）
- `app/src/test/java/com/mcp/team/TeamControlPlaneContractTest.kt`
  （工具字段、事件落盘、界面人审入口、提示词接线）
- `app/src/test/java/com/mcp/team/TeamRuntimeLimitsTest.kt`
  （团队子 Agent 的空闲超时/轮次/并发排队超时取设置值、任务文本不设长度上限、进度走真实 subagent 激活路径）
- `app/src/test/java/com/mcp/team/TeamAutoReviewDispatchTest.kt`
  （auto R2 / critic 进入 in_review 自动派只读 plan Critic，失败时回退手动补派）
- `core/src/test/kotlin/com/mcp/core/team/TeamMetricsTest.kt`
  （事件日志 → 协同指标；`TeamMetricsContractTest` 钉工具注册与提示词）
- `app/src/test/java/com/mcp/team/TeamArtifactRollbackTest.kt`
  （rollback 经工具传到状态机；下游忙碌时禁止回滚；提示词/工具描述接线）
- `app/src/test/java/com/mcp/team/TeamReviewerReadOnlyTest.kt`
  （裁决入口硬校验 plan 只读；planOnly 随子会话描述符持久化/恢复）
- 既有 `TeamTaskNoVerifyTest` 仍要求「没有人工验收这一档」——本次是**独立的 Critic 评审**，
  没有把已下线的常设「待验收」队列加回来。

## 7. 明确没做的（下一阶段）

| 项 | 原因 / 下一步 |
|---|---|
| 单 Agent 基线评估（20–50 个真实任务） | 需要真实任务与统计口径；本阶段先把可记录的协议铺好 |
| R1 抽检采样 | 当前 R1 直接放行；事件已能区分，下一步按比例抽 Critic |
| R1 抽检 | R2 auto / critic 已自动派 Critic；R1 仍是直接放行，抽检采样下一阶段 |
| 沟通强制校验 | `team_say` 目前是提示 + 工具结果提醒，不是硬门：模型仍可能不主动开口；下一步可按「有队友且任务有依赖/写范围重叠」强制要求先报备 |
| 动态专家池（按领域加载 Worker） | 现有子 Agent 已继承父会话全套工具；按领域裁剪/选择要等基线数据 |
| Tool Gateway 统一权限 / 沙箱 / 人确认 | 既有工具链已有权限与沙箱；不可逆操作的统一「人确认」尚未接到本协议（R3 只覆盖任务交付） |
| 指标看板 | 事件日志已落盘；成功率 / 误杀率 / 人工介入 / 成本 / 回滚率尚未聚合（不做成本限制，只做归因） |
| 多 Critic / 冲突仲裁 | 当前一次裁决 + 人审兜底；Worker 分歧的 Arbiter 规则下一阶段 |
| 幂等键（request_id） | 当前靠 revision CAS 防重复写/覆盖；真正幂等键留待工具重试策略统一做 |
