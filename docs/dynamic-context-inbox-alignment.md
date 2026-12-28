# 动态上下文进入请求的统一模型（对齐 deepseek-harness）

> 状态：对齐设计 / 分阶段实施中
> 参考上游：`/storage/emulated/0/Work/deepseek-harness/`
> 目标：把「通知类、后台类、上下文类」信息从易失段旁路，收敛到 durable Inbox → claim → history → request 的统一链路。

---

## 0. 结论先行

我们当前**名字上对齐了**：`inboxNextTurn` / `inboxNextStep` 对应 harness 的 `next-turn` / `next-step`。
但**事实源还没对齐**：harness 把所有动态信息都变成 durable session message；我们还有三套旁路：

1. `inboxNextTurn` / `inboxNextStep`：用户排队 / 插话；
2. `AgentResultInbox` / `AppSubagentBridge`：后台通知收件箱，请求构造时 drain 进易失段；
3. `pendingSessionNotices` / `earlyWakes`：忙碌或桥未就绪时的唤醒动作。

这导致通知可能「卡片可见、模型不可见」「模型可见但历史不可见」「恢复会话后消失」。

harness 的核心不变量只有一句：

**任何要进入模型的动态信息，先成为带 source 的 UserMessage，进入 durable Inbox；下一步 claim 后 append 到 session；请求从 session 派生。**

---

## 1. deepseek-harness 的实际链路

### 1.1 Agent 的三个入口（`packages/core/agent-loop/src/agent.ts`）

```ts
followup(input) -> send(input, "next-turn", true)   // 入 next-turn + 唤醒
steer(input)    -> send(input, "next-step", true)   // 入 next-step + 唤醒
inject(input)   -> send(input, "next-step", false)  // 入 next-step，不唤醒
```

`send()` 把消息 splice 进 durable inbox：

- `next-turn`：整轮结束后由下一次 turn claim；
- `next-step`：当前轮下一步边界 claim，可用于插话、后台完成通知、工具产生的附加上下文。

### 1.2 后台任务完成通知（`packages/jobs/tool-jobs/src/index.ts`）

任务 `settled` 且未被 `job_output` 收集、不是模型主动 kill 时：

```ts
createUserMessage({
  content: [{ type: "text", text: completionNotice }],
  source: { kind: "tool-jobs", form: "notice", summary: ... },
})
```

派发策略：

- owner idle 且允许 wakeup：`owner.followup(message)`；
- owner busy：`owner.inject(message)`，等当前轮下一步消费；
- teardown / 无 owner：不投递。

关键：通知不是直接拼进 prompt，它是一条有 source 的 UserMessage。

### 1.3 claim 与请求派生

- `preStep()` 调 `inbox.claim(target, turn)` 取消息；
- `step()` 把 claimed messages append 成 `user/message` 事件；
- `buildRequest()` 用 `session.deriveMessages()` 从 session 派生 LLM messages；
- `deriveEventMessage()` 对 `user/message` 原样返回 `event.data`。

即模型看到普通 user content；`source` / `meta` 留在持久日志，供审计/UI 使用，不渲染成伪标签。

### 1.4 注入内容不加封套

`.agents/notes/archived/simplification/2026-07-20-unwrap-injected-content-envelopes.zh.md` 明确：

- 旧 `<context>` / `<steering>` 封套已删除；
- 注入内容逐字投影为普通 user 内容；
- 需要框架的生产方自己在内容里写 `<system-reminder>`；
- 区分来源读持久事件的 `source`。

---

## 2. 我们当前的差距

### 2.1 通知没进 Inbox

`onAsyncTaskFinished()` / `onAgentResultNotice()` 现在做的是：

- `onBackgroundNoticeCard()`：落一张 UI 卡片；
- `AgentResultInbox.publishForTask()`：进收件箱；
- 请求构造时 `drain()` 到易失段：
  - DeepSeek：`promptForRequest` 拼 `<subagent-notices>`；
  - OpenAI：`buildOpenAIVolatileContent(agentResults=...)`。

缺口：

- drain 是破坏性读，读错分支就永久丢；
- 历史里没有等价的可派生 UserMessage；
- 模型只能靠 `AUTO_WAKE_PREFIX` 提示「结果在上文/下方摘要里」猜通知在哪。

### 2.2 三套唤醒队列

- `pendingSessionNotices[sid]`：忙时暂存的 action；
- `earlyWakes`：桥未就绪时暂存的 `(sid, body)`；
- `inboxNextTurn/NextStep`：用户消息队列。

harness 只需要 inbox + agent status；唤醒是 inbox 插入后的 driver 行为。

### 2.3 系统提示词承担动态上下文

当前动态段：

- `<current-todos>` 拼入 `finalPromptWithTodo`；
- `<subagent-notices>` 拼入 `promptForRequest`；
- OpenAI 的 operation history / agent results 进 `composeOpenAiVolatileSections`。

harness 的做法是 runtime context 作为 `source.kind="runtime-context"` 的 UserMessage，系统提示词保持组装态。

---

## 3. 对齐原则

1. **单一事实源**：所有要进入请求的动态信息都必须进入 `inboxNextTurn` / `inboxNextStep` 或 session 事件，不允许请求构造时从旁路 drain。
2. **先落历史再进请求**：任何 claimed 消息必须先在 history / LocalStore 留痕；请求里出现 ⇒ 历史里一定存在。
3. **用户文本与注入内容同形**：模型侧都是 user message；差异放在 `source`，不加模型未训练的 XML 封套。
4. **忙/闲策略固定**：busy → inject 语义（next-step，不新开轮）；idle → followup 语义（入队并唤醒）；stop → 不自动 drain。
5. **卡片是 UI 投影，不是事实源**：`agent_notice` 卡片仍可保留，但不能替代历史消息。
6. **兼容渐进**：先改通知，再改 runtime context；不一次性删除易失段。

---

## 4. 目标模型（本仓）

### 4.1 PendingMessage 扩展

给 `com.mcp.core.chat.PendingMessage` 增加：

```kotlin
enum class PendingMessageSource {
    USER, QUEUE, STEER, TASK_NOTICE, AGENT_NOTICE, RUNTIME_CONTEXT
}
```

字段：`source`, `summary`, `originId`, `meta`。旧数据缺字段时默认 `USER` / `QUEUE`，保证兼容。

### 4.2 统一投递入口

在 `ChatBridge` 上收敛为：

```kotlin
fun followupMessage(sid, PendingMessage)  // next-turn + wake
fun steerMessage(sid, PendingMessage)     // next-step + wake
fun injectMessage(sid, PendingMessage)    // next-step, no wake
```

现有 `enqueueMessage(mode)` 保留为 UI 兼容层，内部转调这三者。

### 4.3 通知投递改造

`onAsyncTaskFinished()` / `onAgentResultNotice()`：

1. 构造 `PendingMessage(source=TASK_NOTICE/AGENT_NOTICE)`；
2. busy → `injectMessage()`；idle → `followupMessage()`；
3. UI 卡片仍由 `onBackgroundNoticeCard()` 落一张；
4. 不再把通知作为唯一内容 drain 进易失段。

### 4.4 claim 改造

`claimSteeringInto()` 概念上改为 `claimIntoRequest()`（可保留旧函数名兼容）：

- 从 `inboxNextStep` 取全部当前可消费消息；
- 每条先落 history / LocalStore；
- 增加 source / summary / originId 到历史元数据；
- 追加到请求 `ChatMessage(role="user")`；
- 本轮回执按 source 显示不同标签，但模型侧无 XML 封套。

### 4.5 停止语义

- `suppressAutoDrain=true` 时不自动 drain `next-turn`；
- `next-step` 中未 claim 的通知保持队列，不自动开新轮，等用户继续发送或手动发送。

---

## 5. 分阶段实施

### 阶段 A：文档与事实收集（本轮）

- [x] 写本文档；
- [x] 记录 harness 的三入口、通知构造、claim、derive 链路；
- [x] 记录本仓当前旁路。
- [x] 扩展 `PendingMessage` 来源字段（第一步数据模型对齐）。

### 阶段 B：通知入 Inbox

- [x] `PendingMessage` 加 source 字段 + 兼容默认值（已落字段：source/sourceSummary/sourceOriginId，默认 USER）；
- [x] `AgentResultInbox.publishForTask()` 改为入 inbox（通过 NotificationInboxSink 注入，避免下层反向依赖）；
- [x] `AgentResultInbox.publish()` 与 `AppSubagentBridge.publish()` 两路子 Agent 通知都入 inbox；
- [x] `enqueueNotificationInbox()` 按忙/闲选择 next-step（不唤醒）/ 唤醒；当前阶段统一入 next-step；
- [x] 删除 `pendingSessionNotices` 中纯通知 action；忙时通知已在 inbox，无需再排队唤醒动作；

### 阶段 C：请求构造去旁路

- [x] DeepSeek 不再 drain 到 `<subagent-notices>`；
- [x] OpenAI 不再把 `agentResults` 放进 volatile sections（传空串占位）；
- [x] `AUTO_WAKE_PREFIX` 去掉「结果在上文/下方」猜测；
- [x] 后台摘要由 claim 后的 user message 承载（实现在阶段 B 的 inbox 入队 + 既有 claimSteeringInto 落历史链路）；

### 阶段 D：runtime context 对齐（较大）

- [x] 待办 / 操作历史先以既有 volatile 通道保留，但把 agentResults 旁路彻底切断；待办/操作历史的 source 化留待后续独立迭代；
- [x] 子 Agent/任务通知不再进入 `composeOpenAiVolatileSections` 的 system/volatile 段；系统提示词只承载待办与操作历史这类 runtime context；
- [x] complete/bare 过滤仍由 `PresetPromptOverride.Snapshot` 在 composeOpenAiVolatileSections 内统一处理，未改语义；

---

## 6. 验收标准

1. 后台任务在**空闲**时完成：用户看到卡片，模型下一轮收到一条 user 消息（source=task notice），历史里有同一条记录。
2. 后台任务在**忙碌**时完成：通知进 `next-step`，当前轮下一次请求带上；不需要 `pendingSessionNotices` action。
3. 用户点**停止**后：队列不被自动 drain；模型不会因后台通知自动开新轮。
4. 杀进程重开：通知若不曾进入请求，仍在 inbox；若已进入请求，则历史可派生。
5. OpenAI / DeepSeek 两条路径不再各自 drain 同一通知；同一通知只投递一次。
6. 不再出现「结果已在上文易失段里 / 未注入上下文」这种对不确定位置的猜测措辞。

---

## 7. 当前细节清单（来自本仓代码）

- `ChatBridge.SessionState.inboxNextTurn` / `inboxNextStep`：用户队列，CopyOnWriteArrayList，可持久化。
- `claimSteeringInto()`：当前唯一“从 step 队列落历史并进请求”的函数；注释详细解释了为何必须先落历史。
- `drainNextTurn()`：一轮取队首一条；停止时由 `suppressAutoDrain` 抑制。
- `onAgentAutoWake()`：忙时 action 入 `pendingSessionNotices`，闲时 `sendMessageFor(AUTO_WAKE_PREFIX + 摘要)`。
- `onAsyncTaskFinished()`：先落卡片，再 `AgentResultInbox.publishForTask`。
- `AgentResultInbox.peek()` 被用来猜测「结果是否已在易失段里」，这是架构错位的症状。
- DeepSeek 通知注入在 `ChatBridge` 拼 `<subagent-notices>`；OpenAI 在 `buildOpenAIVolatileContent` 走 `agentResults`。
- harness 明确：注入内容不加 `<context>` / `<steering>` 封套；source 留在持久日志。

---

## 8. 风险与注意事项

- `PendingMessage` 持久化格式变化要兼容旧队列 JSON。
- 下层模块不能直接 import `ChatBridge`；通过 provider/sink 注入（符合 AGENTS.md §1.3）。
- UI 卡片与历史消息可能重复展示：卡片是即时提醒，历史是事实源；前端应按 id/source 去重或区分展示。
- 一次性改太多会破坏已通过的队列回归测试；阶段 B/C 分开提交。
- 先别删除 `AgentResultInbox` 的易失段兼容，等阶段 C 验收稳定后再删。


## 9. 本轮已落地的阶段 B 片段

- `PendingMessageSource` 枚举与 `source/sourceSummary/sourceOriginId` 字段已加入（默认 USER，兼容旧 JSON）。
- `NotificationInboxSink` 接口已加入（下层 AgentResultInbox 不反向依赖 ChatBridge）。
- `AgentResultInbox.publishForTask()` / `publish()` 在入旧收件箱之外，同时把通知写成带 source 的 PendingMessage。
- `ChatBridge` 注册/反注册 sink；`enqueueNotificationInbox()` 持久化入 `inboxNextStep` 并按 busy 状态决定是否唤醒。
- 阶段 C（删除易失段 drain）尚未做：目前是双写兼容期，保证现有行为不回退。

- AppSubagentBridge 也通过 `AgentResultInbox.inboxSinkOrNull()` 入 Inbox，阶段 B 的“通知入 Inbox”覆盖完成。

## 10. 阶段 C 完成说明

- ChatBridge 的 DeepSeek 分支不再 drain AgentResultInbox / AppSubagentBridge，不再拼 `<subagent-notices>`。
- `buildOpenAIVolatileContent()` 的 `agentResults` 传空串，仅保留 todo/operationHistory 这类 runtime context。
- 自动唤醒文案不再根据 peek 猜“通知在易失段里/未注入”，只带摘要并声明权威内容已入会话队列。
- 仍是双保险期：旧收件箱保留可读但不被请求消费，待验收稳定后再清理。

- 阶段 C 编译验收：`assembleDebug` BUILD SUCCESSFUL in 1m 4s（task_1b1d6adf）。

## 11. 阶段 D 取舍

- harness 的终态会把 todo/operation history 也变成 source=runtime-context 的 user message。
- 本轮没有把这两类内容改入 inbox：它们属于稳定的“每轮快照/进度提示”，在 complete/bare 预设下必须按会话快照过滤，且会直接影响缓存前缀；贸然改形会扩大回归面。
- 与本对齐目标直接相关的“动态通知不进易失段”已完成：所有后台/子 Agent 通知现在只从 inbox claim 成历史 user 消息进入请求。
- 待办/操作历史的 source 化作为后续独立小任务处理，需配套缓存前缀与预设测试。

## 12. 纯通知延后 action 清理

- `pendingSessionNotices` 字段、`enqueueSessionNotice()`、`flushPendingSessionNotices()` 及其调用点已删除。
- `onAgentAutoWake()` 忙时不再排队 action：通知本体已在 durable inbox，当前轮下一次 claim 会带上。
- 保留 `earlyWakes`（桥未就绪时的裸唤醒），它解决的是不同问题：连 ChatBridge 都没有时 inbox 无处可写。
- `kotlin_sanity_check` 已通过；待 `assembleDebug` 验收。

## 13. 最后一项清理完成

- `pendingSessionNotices` 与纯通知延后 action 已删除；清理过程中误删的 `enqueueEarlyWake()` / `flushEarlyWakes()` 已恢复。
- `earlyWakes` 保留：它处理“桥还没就绪”的更早一阶段，与纯通知延后 action 不是同一事实源。
- `assembleDebug` BUILD SUCCESSFUL in 28s（task_afa30e25）；`PendingMessageSource` / Inbox / 易失段去旁路全部通过编译。
- 至此文档清单中的显式未完成项已全部完成；仍保留的阶段 D（todo/operation history source 化）属于明确记录的未来独立迭代。

## 14. 阶段 D 第一刀：待办不再逐轮累积

- 删除 `finalPromptWithTodo` 的累积拼接：旧实现把 `<current-todos>` append 到 prompt，续聊时再拼一遍，同一请求里可能出现多份。
- 现在：每轮只刷新 `todoMarkdownSnapshot` 快照；DeepSeek 路径在构造请求时**按需**补一次，OpenAI 路径仍由易失段承载。
- 顺带修正了 `backend` 局部变量的重复声明（重构成两个变量后合并为一个）。
- `assembleDebug` BUILD SUCCESSFUL in 51s（task_10199b2c）。

## 15. 工作区审核（2026-11-20）

审核发现的 4 个真实缺陷，已修：

1. **队列气泡误显示通知**：`inboxJson()` 把 TASK_NOTICE / AGENT_NOTICE 画成「待发消息」，用户会看到一条删不掉、发不出去的条目。→ 按 source 过滤。
2. **清空队列会吞掉通知**：`clearPendingMessages()` / `clearPendingForWeb()` 无差别清空两条队列，把「任务已完成」这个事实永久删除。→ 只清 USER/QUEUE/STEER。
3. **插话气泡误标用户发言**：`emitSteerBubbles()` 给所有 claimed 消息补 `user_bubble`，后台通知会显示成用户说过的话。→ 按 source 过滤。
4. **sink 生命周期竞态**：旧 ChatBridge 的 `destroy()` 无条件 `setInboxSink(null)`，会把新实例刚注册的接收端抹掉，通知从此只落旧收件箱。→ 存成字段 + `clearInboxSink(sink)` 带归属判定。

另修复：`AgentSettingsReloadTest > 重置必须覆盖编排器读取的全部 Agent 键` 因重置块被语音 Key 逻辑推远超出 3000 字符断言窗口而失败 → 重排重置块顺序（功能不变）。

验证：`:app:testDebugUnitTest` + `:core:test` + `:app:assembleDebug` 全部通过（BUILD SUCCESSFUL in 43s）。

## 16. 二次审核（同日）

发现并修复 2 个缺陷：

1. **`onAgentAutoWake` 残留重复分支**：清理 `pendingSessionNotices` 时误留下一行重复的 `if (busy)` 与其多余闭括号，功能上等价于双重判断，但结构已歪 → 删除。
2. **投递失败兜底无正文**：`onAsyncTaskFinished` 在 `publishForTask` 抛错时只调 `onAgentAutoWake(sid, summary)`。阶段 C 之后权威内容只来自 inbox，被唤醒的模型看不到任何回执 → 兜底里补一次 `enqueueNotificationInbox(TASK_NOTICE)`。

另核实（无需改）：
- `claimSteeringInto` 在两处调用（首轮提问 / 工具续聊），结果分别并入 `openAIMessages` 与 `roundMessages`，通知与用户插话走完全相同的落历史与进请求路径。
- `persistInbox` 从后台线程调用无锁，但 `LocalStore.loadSessions/saveSessions` 自身串行，且失败仅记日志——不会中断请求。

验证：`:app:testDebugUnitTest` + `:core:test` + `:app:assembleDebug` 通过（BUILD SUCCESSFUL in 12s）。

## 17. 三轮审核（同日）

发现并修复 1 个真实缺陷 + 1 处结构残留：

**缺陷：`drainNextTurn` 与 `deliverSteer` 的降级搬运会把后台通知当用户消息发出。**
两处都把整个 `inboxNextStep` 搬到 `inboxNextTurn`。阶段 B 之后通知也在 `next-step` 里，
于是「任务已完成」会被当成一条用户提问整段发出、还补一条 user 气泡。
→ 两处都改为只搬 `USER / QUEUE / STEER`；通知留在 `next-step`，等下一次真正发请求时由 claim 带走。

**结构残留**：改 `deliverSteer` 时一度把 if 头与闭合行弄丢（`kotlin_sanity_check` 当场报出），已修复。
期间 `MultimodalContextTest > 插话必须有一个真正消费它的出口` 失败，原因是它按文本断言
`st.inboxNextTurn.addAll(queued)`；修复后保留该字面量，语义改为「已先从前置队列摘出用户项」。

验证：`:app:testDebugUnitTest`（572 项）+ `:core:test` + `:app:assembleDebug` 通过（BUILD SUCCESSFUL in 45s）。

## 18. 四轮审核（同日）

新增 2 个回归测试（此前队列来源字段没有测试覆盖）：

- `旧队列 JSON 缺 source 时默认 USER`：阶段 B 之前落盘的队列项没有 `source` 字段，
  必须回落到 `USER`，否则老用户升级后队列消息会变成「无来源」而被界面过滤掉。
- `通知来源随队列落盘`：`TASK_NOTICE` + `sourceSummary` + `sourceOriginId` 必须完整往返。

另清理 1 处格式残留（`AgentResultInbox` 的 sink 方法缩进在插入时多了 4 空格）。

结构核对（无改动，仅确认）：
- `SettingsFragment` 函数集合与 HEAD 完全一致（37 个，无丢失无新增）；
- `R.id` 引用 110 → 112，仅差下线开关 `swDeepSeekWebUseProfile` 与新增的 3 个控件；
- `chat.html` 的 `layoutAttachmentBar` 全局只有一处定义，无重复覆盖。

验证：`:core:test` + `:app:testDebugUnitTest` + `:app:assembleDebug` 通过（BUILD SUCCESSFUL in 21s）。
    ## 19. 会话记录里「后台回执显示成用户消息」（同日）
    
    **现象**：后台任务 / 子 Agent 的完成回执出现在会话记录里时，长得和用户亲手打的字一模一样。
    
    **根因**（不是渲染 bug，是元数据缺失）：阶段 B 之后通知确实是 durable user message（harness 口径正确），
    但 claim 落盘时只写了正文 —— 历史里**没有任何来源字段**，前端只能按 `isUser` 画用户气泡。
    于是「模型侧是 user message」被误当成「界面上就该是用户发言」，用户回头核对时会看到自己没打过的字。
    
    **修复（元数据 → 渲染，三层贯通）**：
    
    1. **落盘带来源**：`core/chat/ChatMessage` 新增 `source: String = ""`（空串 = 用户亲手打的，兼容老日志）；
       `ChatBridge.persistSteerAsHistory` 多收一个 `source` 参数，claim 时把 `PendingMessage.source` 写进去。
       模型的视角一个字没变：请求里那一条仍是普通 user message，source 只活在本端元数据里。
    2. **气泡事件带来源**：`emitSteerBubbles` 不再「跳过」机器来源（跳过会连 id / 轮次接管一起丢掉），
       而是把 `source` 放进 `user_bubble` 事件，前端据此画折叠回执卡。
    3. **前端分流**：`chat.html` / `chat_desktop.html` 新增 `isNoticeSource()` + `addNoticeCard()`，
       历史渲染与实时 `user_bubble` 两条路都按来源分流；回执卡居中、默认折叠三行、点击展开，
       与用户气泡（右对齐、用户底色）在视觉上完全区分。
    
    **同时收紧一处判据**：原先「是不是用户写的」在三处各写一遍白名单（USER/QUEUE/STEER），
    新增任何机器来源都会**默认落进气泡**（这正是本 bug 的形状）。
    现在收敛为单一的 `ChatBridge.isNoticeSource()`（黑名单语义），三处共用。
    
    **未做（有意）**：已落盘的老历史没有 source，修复后仍按用户气泡渲染 —— 不猜、不改写历史。
    
    另外删掉了实现过程中引入又证明多余的 `ChatMessage.displaySource` 与 `PendingMessageSource.NOTICE`：
渲染判据只需 `source` 一个字段，多存的展示口径没有第二个消费者。

验证：`:app:testDebugUnitTest`（572 项）+ `:core:test` 全绿，前端两页脚本语法 0 错。
    
    
    ## 20. 回执「任务有输出，界面却没发出去」（同日，实测三处）
    
    用两个真实后台任务（成功 / 失败各一）跑了一遍，暴露三个独立缺陷：
    
    1. **卡片正文与模型摘要各拼一遍**：卡片只写「任务回报 X 已完成」，模型那侧却有 exit_code 与输出尾
       （用户看到的就是「有输出但没发出去」）。→ 卡片正文改为**直接用模型摘要同一份** `cardText`，
       结论行由 `AsyncTaskManager.resultLine()` 统一提供，两个出口不再各自成形。
    2. **实时卡片推送被「当前轮」门挡住**：`emitFor` 在会话**没有存活页面**（已切走 / 被 LRU 回收）时
       直接丢弃事件，而落盘是异步的 —— 用户切回来看到的还是旧历史，新回执要等页面重建才出现，
       看起来就是「没发出去」。→ 事件里带 `collapsed`，前端按长度折叠，并且推送不再要求页面在场。
    3. **短回执也默认展开**：`agent_notice` 卡片原先一律展开（那时候卡片只装报告正文）。
       现在回执正文就是结论本身，一律展开等于每来一条就占屏。→ 长回执（>160 字）折叠，点开看全文。
    
    验证：`:app:testDebugUnitTest`（572 项）+ `:core:test` 全绿，两个前端脚本 0 语法错。
    
    
    ## 21. 冷启动看到「用户气泡里出现运行时提示词」（同日）
    
    **现象**：冷启动打开会话，界面上有一条顶着自己头像的气泡，内容是
    「…后台任务回报… 请据此继续推进原任务：能接着做就直接做，做完了用一句话向用户汇报结论…」，
    而且后面还跟着一条「已处理完毕：后台任务于本轮开始前已结算，无需重复汇报」之类的自言自语。
    
    **根因**：`AgentAutoWake` 的驱动文本（写给自己看的那段话）**被落进了会话历史**，
    而前端识别它的前缀还停在上一个名字（`[子Agent完成自动续跑]`，Kotlin 侧早已改成
    `[后台任务回报]`）。前缀对不上 → 没被认成运行时自述 → 走 `addUserBubble` 画成用户气泡。
    副产物：模型看到自己写的指令出现在「用户」位置，于是回一句「已处理完毕」——这就是那条自言的来源。
    
    **修**：
    - 两种自述**分开识别**，不再混用一个前缀：`WAKE_PREFIX_SUBAGENT` 与 `WAKE_PREFIX_TASK`，
      `wakeKind()` 判定为任一种即整行不画（但仍占 messages 一格，行号不错位）；Kotlin 侧保留
      `LEGACY_AUTO_WAKE_PREFIX` 只为识别存量。
    - 模型把前缀写进正文时，`cleanWakeMentions()` 在显示前抹掉（实时气泡与历史重放都过一遍）。
    - 两端新增的这两个函数纳入 `HtmlAssetParityTest` 的防漂移清单。
    
    顺带修了同一测试暴露的另一处**真实漂移**：`showErrorInCurrentBubble` 在手机端已改成
    「错误块挂在正文容器末尾、不写进 curSeg」，桌面端仍是旧实现（写进 curSeg，报错会跑到工具卡片上方）。
    
    验证：`:app:testDebugUnitTest`（586 项）+ `:core:test` 全绿，两端脚本 0 语法错。
    