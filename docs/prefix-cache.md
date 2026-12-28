# 上下文前缀缓存（OpenAI 兼容后端 / DeepSeek 后端共用一套）

> 本仓库的 OpenAI 兼容后端与 DeepSeek 逆向后端，**前缀缓存的命中规则是同一套**：
> 服务端按内容前缀自动缓存，客户端没有任何开关可以打开它。
> 规则部分依据 DeepSeek《上下文硬盘缓存》官方文档与 OpenAI 自动前缀缓存的公开行为；
> 实现部分逐条对应到仓库里的文件与判据。代码与本文冲突时，先看代码注释里的「为什么」，再回来改本文。

## 零、先定义：这里说的命中率是哪种

本文只说 **Prompt / Prefix Cache**（服务端按内容前缀自动复用输入 token），不涉及
请求级语义缓存，也不是 KV Cache。两种口径必须分开看：

- **总输入命中率** = `cacheHit / prompt_tokens`。看板与账本记的是这个。它包含每轮
  新增的提问 / 工具结果 / 模型新生成回放，也包含冷启动首轮，所以逐轮增长的长会话
  永远不可能到 100% —— 新 token 本来就要按全价算一次。这是**费用口径**。
- **可复用前缀命中率** = 对形状为 `append` / `same` 的请求，上一轮可复用前缀
  （按 64-token 块对齐的 `reference64`）里实际命中多少：`min(hit, reference64) / reference64`。
  这里的目标才是 **100%**；冷启动、主动换配置、历史被压缩/改写等没有可复用前缀的轮次
  不进分母。`scripts/cache_target.py` 的输出里新增了 `prefix_cache` 字段报告这一口径，
  传 `--prefix-only` 时退出码按这个 100% 目标判定（总输入 99% 仍照常输出）。
  每一轮 Token 流水也直接写 `cachePrefixReference` / `cachePrefixHit`（旧数据可从
  `cacheComparison.reference64/shortfall64` 复算），缺口会单独打一条 `CACHE` 日志。

追求 100% 的意思是：**所有可复用前缀都命中**，而不是让新 token 也变成命中。

---

## 一、两边到底哪里一样、哪里不一样

| | DeepSeek（官方 API） | OpenAI（官方 / 兼容网关） |
|---|---|---|
| 谁触发缓存 | 服务端自动，**默认开启、无参数** | 服务端自动，**默认开启、无参数** |
| 匹配单位 | 内容前缀，按**独立缓存单元**完整匹配 | 内容前缀（最长公共前缀） |
| 计费口径 | 命中部分按缓存价计费 | 命中部分按打折价计费（各家比率不同） |
| 命中数怎么看 | `usage.prompt_cache_hit_tokens` | `usage.prompt_tokens_details.cached_tokens`（部分网关平铺为顶层 `cached_tokens`） |
| 常见缓存寿命 | 几小时到几天，不用即清 | 数分钟到数小时（各网关不同） |
| 客户端能做的 | **只让前缀逐字节稳定** | **完全一样** |

> 差异只在「怎么读命中数」和「缓存活多久」。**决定命中率的那些约束两边完全相同**：
> 前缀一变，后面全废；改中间的历史，等于把缓存从改动点切断。

因此下文所有做法对两个后端**同时生效**，没有分支。

---

## 二、命中规则（先说清机制，再说代码为什么那样写）

**缓存按内容前缀匹配，不是按「会话」或「消息条数」匹配。**

一个请求的 token 序列 = `tools` + `messages`(`system` → 历史 → 末尾变化段) + 本次提问。
服务端把它与已落盘的前缀比对：

- 只认**从第一个 token 起连续相同**的那一段；
- 中途任何一处字节不同 —— 哪怕只是一个空格、一条工具描述里的时间戳 —— 其后全部视为新内容；
- 所以「改了 system 末尾一句」不是「只重算那一句」，而是「system 及其后面的一切全部失效」。

### ① 缓存单元是完整单元（DeepSeek 文档明确写出，OpenAI 官方文档虽未明说，但行为等价）

DeepSeek 文档：*每条缓存前缀是一个独立的完整单元，后续请求只有**完整**匹配它才命中*。
落盘时机有四种：**用户输入结束位置**、**模型输出结束位置**、**公共前缀检测**、**按固定 token 间隔截取**。

→ **客户端推论（两个后端通用）**：命中点落在「上一次请求结束的地方」附近最划算。
**不要在两轮之间改写历史**（压缩重写、消息重排、给旧消息补字段）—— 改写会让后续请求
与已落盘单元**错位**，压缩点之后全部重算。这也是「工具结果就地替换成摘要」这类压缩
最贵的地方（本仓库的压缩优先剪尾部，摘要替换只在压力确实超阈值时发生，见 `ContextCompactor`）。

### ② 第一次请求不命中是必然的（文档例二的推论）

DeepSeek 文档例二：同样的 system + 同一份财报、只换最后的问题，**前两次都不命中**，
要等系统识别出公共前缀 `A` 并落盘之后，第三轮才命中。

→ **客户端推论**：
- 第一次请求不命中是**必然**，不要据此判定「前缀不稳定」；
- 只要 `A`（system + 大文档/工具定义）逐字节不变，从第三轮起就会命中 ——
  这正是把 system 段做成逐字节稳定的全部收益；
- 验证命中要看**同一份前缀的连续两轮**，单轮日志说明不了问题。

### ③ 输出仍是实时推理

缓存只作用于输入前缀，不影响 temperature 等采样参数，输出的随机性不变。
所以「命中率高」不等于「回答更稳定」，别把两件事混在一起归因。

### ④ miss 不必单独存

DeepSeek 给了 hit / miss 两个字段，但 `miss = prompt_tokens − hit`。
本仓库 `MessageEvent.Usage` 只存 `promptTokens` + `cacheReadTokens`（`-1` = 上游没报），
miss 现算即可；独立存一份会出现「hit + miss ≠ prompt_tokens」的自相矛盾读数。

---

## 三、本仓库为了命中率做了什么（两个后端共用，无分支）

按「前缀从前往后」的顺序，一处不稳定就毁掉后面全部，所以每一层都要守：

### ① system 只放稳定内容，变化段单独成消息

- 稳定段：[SystemPromptComposer.composeOpenAiSystemContent] —— system_prompt 模板 / Agent.md /
  技能清单 / MCP 清单 / PTC 协议段，全部来自 assets 或设置快照，同一会话内逐字节不变。
- 变化段（当前待办、最近操作记录、记忆索引、插件段）：渲染成**独立 system 消息**，
  由 `ChatBridge.syncVolatileSection` **追加到缓冲末尾**（整段历史之后、本轮提问之后），
  旧消息一个字节都不动。

  > ### 只发「变了的段」，变了就追加、不改写
  >
  > `renderVolatileParts` 按段名比对快照（`sentVolatileParts`），**没变的段一个字都不发**；
  > 变了的段拼成一条新 system 消息**追加在末尾**。
  >
  > 不要改成「固定在下标 1 原地替换」：那是 3b72b773 引入的版本，真机（oa-df43cc5a
  > seq 3486→3487）插件段一进来就把 msg[1] 整条换掉，命中 39936 → 9472，
  > 一轮白付 48000 token，而且上一份（记忆索引）被顶掉——「只发变化段」在替换语义下会丢内容。
  >
  > 也不要改成「每轮把整份易变段重发一遍」（harness 式的无去重追加）：那才是「之后每轮都付」。
  > 本实现是两者折中：**只追加变化的那几段**，代价当轮一次；旧副本留在历史里是必要代价。
  >
  > 契约：`app/src/test/.../ChatBridgeVolatileTailTest`。
- 为什么不能拼进 system：待办每轮都变，拼进去等于每轮把 system 换一遍，
  后面几万 token 的历史缓存全部作废；拆出来后只有末尾那条短消息是新的。
  回归：`core/src/test/.../OpenAIPrefixCacheTest`（含「源码契约」断言，防止有人把变化段塞回 system）。

### ② tools 与工具清单按名字排序

- `Toolbox` 底层是 LinkedHashMap，插入序来自 base 注册表的历史积累：技能重扫、远程 MCP
  工具上下线都会改变它。顺序一变，`tools` 数组字节变，整个请求的前缀当场失效，
  而**没有任何功能症状**。
- 判据：`stableModelTools(...)`（core/tool/StableToolset.kt）在主会话与子 Agent **共用一份**，
  内部先 `modelFacingTools` 折叠（PTC）再 `sortedBy { name }`；`ToolCompiler.toOpenAi` /
  `toProtocolTools` 也各自按名字排序，调用方传什么顺序都不影响产物。
- 参数层同样按名字排序：`stableToolDescriptions(...)` 递归稳定化参数 map 和嵌套
  `properties / elementProperties`。MCP 服务器返回的 `properties` 顺序不承诺稳定，
  重连/重启后若参数乱序，tools JSON 或 PTC SDK 段会字节变化、整段前缀失效；现在参数名
  顺序成为请求字节的固定部分（对象 schema 与 SDK 签名都走同一份稳定化结果）。
  `ToolCompiler` 序列化时也按参数名排序 `properties / required`，直接调用方同样得到稳定字节。
  MCP `inputSchema → ParamSpec` 转换同样按 `properties` 名排序，远端重连后从源头保持稳定。
- 日志指纹：`toolFingerprint(...)` 打 `modelTools: ... fingerprint=xxxxxxxx`，
  包含稳定化后的描述与参数 schema；连续两轮指纹相同即说明工具层贡献了稳定前缀，
  不同就该查是谁动了注册表或参数契约。
- **团队开关不动工具面**：`SessionToolboxes.build` 不读 `isTeamMode`，不补派活工具、
  不剔除 `agent_workflow`（否则拨一下开关就是 `tools` 字节变化、整段前缀失效）。
  团队说明只追加易变段；开团队前用 `missingTeamTools` 校验当前预设白名单，缺工具直接
  提示切完整模式（受限预设不会被偷偷改工具面）；`agent_workflow` 在团队模式改由执行期拒绝。
  回归：`TeamTogglePrefixStableTest`。
- 回归：`core/.../StableToolsetTest`、`tool-compiler/.../ToolOrderStabilityTest`。

### ③ 消息缓冲是增量追加，历史不被改写

无状态缓冲（`SessionState.openAIMessages`）每轮只追加 assistant / tool 结果，
历史消息对象不重建；`MessageSequenceRepair` 只在**确实非法**时才动序列（并打 W 日志），
缓存断点收敛（`convergeCacheBreakpoints`）只清非 system 上的过期标记，不动正文。

### ④ 命中情况可观测（两种口径都读）

`OpenAIClient.parseUsage` 按顺序读三处规范位置：

1. `prompt_tokens_details.cached_tokens` —— OpenAI 官方口径；
2. `prompt_cache_hit_tokens` —— DeepSeek 官方口径；
3. 顶层 `cached_tokens` —— 部分聚合网关平铺在这里。

都没有时保持 `-1`（= 上游没报），与「明确回 0」（= 真没命中）区分：
命中打 `前缀缓存命中：... cacheReadTokens=N/promptTokens=M`，
明确未命中打 `前缀缓存未命中：cacheReadTokens=0`，没报则不打。
把两者混为一谈，会把「网关不报这个字段」误判成「缓存失效」，然后去查一个不存在的问题。

---

## 四、已经纠正的一个误解：cache_control 不是缓存开关

仓库里曾有一个设置项「前缀缓存断点（OpenAI 兼容）」+ 一个 `swPromptCache` 开关，
打开后会给稳定的 system 消息带上 `cache_control: {"type":"ephemeral"}`。**已下线**，理由：

1. **那是 Anthropic 原生消息 API 的字段**。本项目的 OpenAI 兼容路径把消息序列化成
   `{"role", "content"}` 的 Chat 格式，这个键在 OpenAI Chat schema 里不存在 ——
   多数上游忽略它，个别严格实现直接 `invalid_request_error`。
2. **两个后端的缓存都是自动的**，与任何请求参数无关（见第一节表格）。
   开关打开与否，命中与否只看响应 usage，所以它什么也没控制。
3. 留着它的成本是实打实的误导：用户以为「不开就没缓存」，于是去排查一个不存在的开关；
   代码里又多出一条「断点开关 → 序列化 → 收敛」的链路要维护。

现在：`ChatMessage.cacheControl` 与 `LLMConfig.promptCacheEnabled`（默认 false）保留为
**内部扩展点**（将来若真接 Anthropic 原生协议可以直接用），设置页开关、`AuthPrefs` 的读写与
导出项一并删除。缓存命中率不因此有任何变化。

---

## 五、改动前的判断清单

新代码要进请求前缀（system 段、tools、历史消息）时，逐条问一遍：

1. 这段文本**同一会话内会不会变**？会变 → 放变化段（`composeOpenAiVolatileSections`），别进 system。
2. 它属于**集合**吗（工具、技能、MCP 服务器）？属于 → 排序输出，别用注册/扫描顺序。
3. 里面有没有**时间戳、计数、随机 id**？有 → 渲染时遮掉（`stableToolText`），或干脆别放。
4. 会不会**每轮重建历史**？会 → 先问为什么；缓冲区是增量追加的，重建等于每轮自毁前缀。
5. 改完看日志：`modelTools: ... fingerprint=`（工具层）与 `前缀缓存命中`（上游实测）
   两个信号是否稳定；**且要连续看两轮**（第一轮本来就不命中）。

---

## 六、参考

- DeepSeek《上下文硬盘缓存》：命中规则、落盘时机、`prompt_cache_hit_tokens` / `prompt_cache_miss_tokens`。
- OpenAI Prompt Caching：自动生效，命中体现在 `prompt_tokens_details.cached_tokens`。
- 仓库内相关实现：`core/.../SystemPromptComposer.kt`、`core/.../StableToolset.kt`、
  `llm/.../OpenAIClient.kt`（parseUsage）、`app/.../ChatBridge.kt`（appendVolatileSection / modelTools）、
  `tool-compiler/.../core.kt`（toOpenAi / toProtocolTools）。

---

## ⑦ 请求构造盘点（OpenAI 兼容后端，2026-11 复核）

一次请求的三段：`system（稳定） → 历史 → 末尾变化段 → 本轮提问/附件`。
下面把**每条可能改动前缀的路径**逐条列出来，标明它现在是否安全、为什么。

| 构造点 | 做了什么 | 对前缀的影响 | 结论 |
|---|---|---|---|
| `seedOpenAIMessages` | clear + 从**选中分支链**重播 system + 历史 | 历史派生，与磁盘同源 | ✅ 只铺当前分支（`branchChainOf`），兄弟分支不进上下文 |
| `seedOpenAIMessages` 内的 `pruneToolResults` | 超长 tool 结果 >6k 字符时中间替换为 `…[已截断 N 字符]…` | 幂等：第二次跑时已 <上限，不再改写 | ✅ 不改写已剪枝部分（否则每轮 seed 都把前缀改一遍） |
| `openAIRequest` | 追加本轮提问（含图片 / 文档）→ 插话 → `relocateVolatileSection` | 只追加 | ✅ **本次修**：变化段以前停在上轮提问之前，导致「上轮之后新增的一切」每轮重算 |
| `continueOpenAI`（工具续聊） | 追加 assistant(tool_calls) + tool 结果 + 插话 + 附图 | 只追加 | ✅ 插话**不进缓冲**，只进本轮快照（否则下轮重放重复） |
| 插话气泡 `emitSteerBubbles` | 只发前端事件，不改缓冲 | 无 | ✅ **本次修**：发完清空 `steerRound`，否则提问轮与续聊轮各发一遍，界面出现两条一样的气泡 |
| 图片 `imageUrls` | seed 时从历史 data URL 还原；本轮新图**只**进本轮快照 | 历史里的图来自磁盘，逐轮一致 | ✅ |
| 附图章 `visionAttachmentMarks` | 给本轮 tool 结果正文加一个 JSON 字段 | 一次性（盖上后不再变） | ✅ 章落在本轮新增的 tool 上，历史不被中途改写 |
| 文档 `documentPaths → file_id` | 发送前上传并**替换本条消息**的 `documentFileIds` | ⚠️ 每次上传拿到新 file_id，**历史里同一份文档每轮都会变** | ⚠️ 见下 |
| 上下文压缩 | 超阈值时 LLM 摘要替换一整段历史 | 破坏前缀（但省下的更多） | ✅ 有阈值把守，不是每轮发生 |
| 压缩内 `pruneToolResults` | 同上的剪枝 | 幂等 | ✅ |
| 溢出恢复 `forceCompactForOverflow` | 激进截断 | 同上，异常路径 | ✅ |

### 那条 ⚠️：文档 file_id 每轮变

Chat Completions 的文档必须走 `file_id`（base64 塞进请求体是几十 MB 级，不现实）。
而 `/files` 每次上传都返回**新 id** —— 于是历史里那条带文档的 user 消息，
在每一轮重新上传后字节都不一样，它后面的全部内容都失去缓存。

**现已解决**（见本文 ⑧）：进程内复用 `path → file_id`（键含大小与修改时间），
服务端报失效时重新上传一次并把新 id 写回会话层。稳定的是「同一进程、文件未改、服务端没清」
的那些轮次，也就是一次会话的绝大多数轮次；缓存被服务端清掉的那一轮会重传一次，之后恢复稳定。
图片本来就不受影响（走 data URL，来自磁盘，逐轮一致）。

### 顺带统一的一处口径

`tool` 消息的空输出：Chat Completions 侧此前是 `m.content ?: "(no output)"`（空串会原样发空串），
Responses 侧是 `m.content ?: ""`。现在两边都是「空串也落 `(no output)`」——
同一个工具结果在两种协议下不该让模型读出两种含义。


---

## ⑧ 文档 `file_id` 的复用（方案落地：乐观复用 + 显式失败回退）

⑦ 里那条 ⚠️ 现在有了工程解。四个候选方案的实际结论：

| 方案 | 结论 |
|---|---|
| 三、让服务端接受客户端稳定标识 | **不可行**：`CreateFileRequest` 只有 `file / purpose` 两个必填字段，没有 `client_file_id` / `external_id`；多数网关按 spec 校验，多传字段反而有被拒风险 |
| 四、纯文本内联 | **只对纯文本有效**：PDF/docx 提取会丢版式（模型读到的就不是原件），且体积不可控，不能当通用解 |
| 二、把 id 挪到消息末尾 | **不做**：文本是模型理解文档的主要通道，靠 `file_id` 增量注入的网关里，「末尾引用块 ↔ 历史占位符」的绑定不成立，宁可少赚缓存也不换正确性 |
| 一、带失效检测的复用 | **采用**（见下） |

### 落地的形状

1. [FileIdCache]（`:llm`）：进程内 `路径 → file_id` 表。
   - 键是 **路径 + 大小 + 修改时间** —— 同一路径换了内容必须重传，否则模型读旧版；
   - **不落盘**：id 只在服务端活有限时间，落盘复用会把「id 过期」变成常态错误路径。
     会话的连续多轮本来就在同一个进程里，缓存真正值钱的那一段已经吃到；
   - 不做固定 TTL：寿命是服务端的事，客户端猜数字只会换来「猜短白传 / 猜长撞过期」。
2. 上传点（`OpenAIClient.uploadDocuments`）先查缓存，命中就直接用，日志记复用次数。
3. 服务端报失效（`isStaleFileIdError`，覆盖中英文文案 + 模糊形态）→
   `refreshStaleFileIds`：清映射 → 重传 → 按路径把新 id 写回**所有**带该文档的消息 → 重试一次。
   **只给一次机会**：重传后仍报同一个错，说明问题不在过期（文件被拒 / purpose 不对 / 模型不支持），
   必须把服务端原文交给用户。
4. 新 id 写回会话层（`LLMRequest.messages[*].onStaleDocumentIds` 回调 → `ChatBridge.onStaleDocumentIds`
   → 重建无状态缓冲并以新 id 重新回填）。不写回的话下一轮又拿旧 id，每轮都换，缓存永远无法命中。
   回调挂在 **ChatMessage** 上而非 LLMRequest：结构化单测用命名参数构造 `LLMRequest`，
   给 data class 加字段会让那些调用编译失败，消息级字段对它们零影响（AGENTS.md §1.2）。
5. seed 时（`seedOpenAIMessages`）从历史正文还原文档路径（`documentPathsOf`）并用
   `cachedFileIdsFor` 查缓存 —— **命中就带 id 重播**，历史里那条消息的字节因此跨轮稳定。

### 收益边界（说清楚，别过度期待）

- 稳定的是「**同一进程内、文件未改、服务端没清**」的那些轮次 —— 也就是一次会话的绝大多数轮次；
- 首次带文档的那一轮照旧要上传（本来就要）；
- 缓存被服务端清掉的那一轮会重传一次，之后又恢复稳定（不是每轮都破前缀）。

### 顺带修的一处

`tool` 消息的空输出：Chat Completions 侧此前是 `m.content ?: "(no output)"`（空串会原样发空串），
Responses 侧是 `m.content ?: ""`。现在两边都是「空串也落 `(no output)`」——
同一个工具结果在两种协议下不该让模型读出两种含义。


---

## 九、稳定前缀判据（参照 deepseek-harness 的口径）

> 这一节回答一个问题：**「我准备注入的这段东西，到底会不会击穿缓存？」**
> 判据抄自 harness 每个注入包 README 的「KV Cache 影响」小节——它把那笔账算在每个包头上，
> 而不是散落在各处注释里让人猜。

### 判据：两个条件同时满足 = 稳定前缀

一段注入算「稳定」，必须**同时**满足：

1. **同一类读者的文本逐字节相同**
   （主控与其所有子 Agent 拿到的完全一样；不同读者拿到的文本不同 → 不稳定）
2. **它在会话生命周期内不变**
   （只在插件加载 / 卸载、用户改设置这类低频事件时变 → 可以算稳定；每轮/每步都变 → 不稳定）

满足两条 → 放 **system**（缓存前缀根基，最划算）。
任一条不满足 → 放 **易变段**（每轮重写的短消息，位置固定在**缓冲末尾**，即整段历史之后、本轮提问之前）。

### 本仓库现有注入逐条对照

| 注入内容 | 位置 | 读者相同？ | 生命周期内不变？ | 结论 |
|---|---|---|---|---|
| system_prompt 模板 | system | ✅ | ✅ | 稳定 |
| Agent.md（人设） | system | ✅ | ✅（改设置才变） | 稳定 |
| 技能清单 | system | ✅ | ✅（装/卸技能才变） | 稳定 |
| MCP 清单 | system | ✅ | ✅（增删服务才变） | 稳定 |
| PTC 协议段 / SDK 段 | system | ✅ | ✅（切预设才变） | 稳定 |
| 记忆使用规范 | system | ✅ | ✅ | 稳定 |
| 插件说明 | system | ✅ | ⚠️ 低频（装/卸插件） | 可接受放 system |
| **记忆索引** | 易变段 | ✅ | ❌（存/删记忆就变） | 易变段 |
| **待办清单** | 易变段 | ❌（按会话） | ❌（推进就变） | 易变段 |
| **操作记录** | 易变段 | ❌（按会话） | ❌（每轮追加） | 易变段 |
| **团队协作说明** | 易变段 | ✅ | ❌（用户随手开关） | 易变段 |
| **待验收清单** | 易变段 | ❌（按会话） | ❌（验收一条少一条） | 易变段 |
| 队友停止处置建议 | system | ✅ | ✅（固定文本，只随后端能力） | 稳定 |
| 团队协作说明（开启时） | 易变段 | ✅ | ❌（用户随手开关） | 易变段（只追加） |
| 团队协作已关闭（退役说明） | 易变段 | ✅ | 只发一次 | 易变段 |

### 三条纪律

**① 注入到 system 的东西，改动代价 = 从改动点起全部失效**

不是「只重算那一句」。所以任何「用户可能随手点」的开关，都不许进 system。

**② 易变段的顺序按「变化频率从低到高」排**

缓存按内容前缀匹配：一段变化只让它自己及其**之后**失效。
把稳定的排前面，才能让「最稳定的几段」在多数轮次里保持一致。

**③ 每段都要有预算**

见 `ChatBridge` 的 `VolatilePart.budgetChars`。
没有预算的注入，等于给「某段被写长」留了一个每轮重复付账的口子。

### 与 harness 的差异（说清楚，别假装一样）

| 维度 | harness | 本仓库 |
|---|---|---|
| 注入通道 | 段（system）+ 运行时上下文（user 消息）两类 | 只有 system + 易变段（system 角色，缓冲末尾） |
| system 更新 | **增量**：只发变化的段，没变的留在历史 | **整份重算**：system 有一点变化就整段重写 |
| 段退役 | 追加通知「此前的 X 指令不再适用」 | 无此概念（没有插件动态卸载） |
| 注入时机 | 五种（首次/每步/准入前/工具后/结算） | 两种（首次 system / 每轮易变段） |
| 变化检测 | 按内容 digest 去重，没变绝不重发 | 易变段有（内容与位置都没变就一个字节都不动），system 没有 |
| 来源标记 | 每条注入带 `{kind, form, sections}` | 易变段在日志里带段名与长度（本轮新增） |

**没抄的部分及原因**：段增量更新要引入「已提交投影」概念，等于重做提示词层；
它依赖 Cordis 的生命周期框架，硬搬只有形没有神。详见第十节的取舍说明。

---

## 十、跨会话共享稳定 system（2026-12 追加）

会话专属的**工作目录绝对路径**原本写在首条 system 的第 39 行附近。缓存按内容前缀
匹配：每个会话的 system 从那一行起就分叉，后面几万 token 的 system 永远只能在同一
会话里复用 —— 新会话的第一次请求几乎必然全价。

现在 OpenAI 兼容路径把工作目录从稳定 system 里摘出来，改由易变段
`workspace_dir` 送达（`SystemPromptComposer.workspaceContext` +
`ChatBridge` 的 `VolatilePart("workspace_dir", …)`）：

- 同一预设 / 人设 / 技能 / MCP 下的稳定 system 在所有会话**逐字节相同**，
  新会话的首轮就能命中上一次会话暖好的 system 前缀（工具定义同样按名排序，一起共享）；
- 工作目录段只在会话第一轮发一次，之后不变，逐轮命中；
- 子 Agent 的身份段同样不再写起始目录（真实目录由它自己尾部的「开始目录」段给出），
  多个子 Agent 之间也共享同一份身份前缀；
- 子 Agent 的 `toolInventory` 与 PTC SDK 段统一使用按名排序并做过日期遮罩的 `stableTools`
  （不再用原始 `withAsk` 顺序或全局 `toolbox.all()`）；子 Agent 的 system 清单也不再随
  父会话桶插入序 / 工具描述构建时间抖动；
- PTC 的 `renderToolSignature`（程序内 SDK 段与 `tool_catalog` 共用）在渲染时也过
  `stableToolText`：工具描述里的日期 / 时刻与 tools 参数走同一套遮罩
  （只稳指纹不稳请求的坑，之前在这一段还留着一个口子）；
  参数描述（含对象属性的嵌套描述）同样递归遮罩，结构字段（name/type/required/enum）原样保留；
- DeepSeek 文本协议链的工具清单渲染同样过 `stableToolDescriptions`：
  其系统段按内容指纹决定是否重注入，描述里一个日期就会造成每轮重注入；
- 缓存写入等待按前缀缺口自适应：`append` / `same` 轮次若 `cacheComparison.shortfall64 > 0`，
  下一轮在静态档位（2.5 / 4 / 6s）上额外多等 1s（上限 +6s），满命中后每轮回落 0.5s
  （先连续保持 4 轮满命中才回落，避免临界点附近「加 1s / 减 0.5s」隔轮 miss；
  `core/.../session/CacheWriteGap.kt`）。该下界同样覆盖 DeepSeek 逆向的首轮提问与
  工具续聊，而不是只保护 OpenAI 缓冲重建路径。冷启动、配置变化、压缩等没有
  `shortfall64` 的轮次不参与调节，避免把必然未命中当成写盘太慢；
- 易变段**只追加变化段、不挪旧消息**；长期记忆索引与队友进度这类高频长段变化时，
  先尝试 `VolatileDelta` 行级增量（只发新增/删行），变化过大或首次出现才整段重发；
  记忆索引从有到无时追加一条清空通知，避免历史里的旧索引继续生效；
- 停止生成后的助手定稿也追加在尾部易变段**之后**（与正常 `handleDone` 同序）。
  旧实现把它插在易变段之前，让下一轮请求在该条处与上一轮已落盘前缀错位；
  旧易变段留在历史里是缓存前缀的一部分，新变化由 `rewriteVolatileInPlace` 再追加到末尾；
- 重启/重铺时的大工具结果：历史里 `SessionLogShrink` 引用还原上限抬到覆盖
  `ToolResultSpill` 的 512 KiB 内联边界（512 KiB + 包装余量）；超过边界的 spill 结果
  由 `ToolResultSpill.replayPreviewFromFile` 直接按 live 相同的头尾算法重建预览，
  不再因历史引用被截断而让 tool 消息与上一轮请求不一致；
- 工具调用轮的 `assistant(tool_calls)` reasoning 会随每批第一张工具卡写入历史，
  `seedOpenAIMessages` 重放时再作为 `reasoning_content` 发回，避免思考模式下
  seed/重启后工具调用消息丢失 reasoning 导致该消息处前缀断链；
- 正常压缩、降级截断、溢出恢复三条替换路径都会清掉 `sentVolatileParts`；
  后两条此前漏清，摘掉全部非首 system 后下一轮不会补发记忆索引 / 工作区指令。
- 用户图片附件：历史正文里追加的本机路径行也进入 live 的 OpenAI user 正文
  （此前只在 seed 重放时出现，图片消息处每轮重铺都会与上一轮不一致）；
- seed 还原用户图片时除旧 `«blob:»` 引用外，也从历史末尾的本机附件路径行重新读取
  data URL；live 与 seed 的 content + imageUrls 因此同时一致，图片消息不再断前缀；
- 仅图片、无文字的用户消息也写入历史（以图片路径行为正文）；此前空 prompt 被跳过，
  seed 重放会直接丢掉这条 user 消息及其后的全部前缀；
- 文档附件的本机路径以 `[文档：path]` 写入历史正文，seed 通过 `documentPathsOf`
  还原路径并查 `FileIdCache` 取回稳定 file_id；只写文件名时重铺后文档块消失，
  user 消息字节变化会让其后整段前缀失配；
- 自动唤醒（`[后台任务回报]`）的 user 正文不写历史，但 live 缓冲里有；现在按
  前一条历史消息 id 落进会话目录的旁路记录，seed 时原位补回；同时跳过被自动
  唤醒覆盖的 display-only 后台回执卡（所有 display-only 卡都不进 seed，因为
  live 从来没有它们），避免重启后 history 把 `[后台回执]` 插到 live 没有的位置、
  从该处断开整段前缀；
- PTC 内 `ask_user` 产生的 `ptc-ask-*` 工具卡只在历史 UI 中折叠展示，live 请求里
  用户回答已经随 `run_code` 结果返回；seed 时跳过该卡，避免重启后凭空多出一对
  `function_call` / `function_call_output` 把后面的消息全部顶开；
- OpenAI Responses 请求应带稳定的 `prompt_cache_key`（当前会话 id）：上游是多节点
  分片前缀缓存，没有稳定路由键时进程重启后的新连接可能落到没有该对话前缀的分片，
  只剩共享 system 前缀命中；该键跨进程重启保持不变，便于路由亲和。
- Chat Completions 路径同样写入 `prompt_cache_key`（会话 id）；`deepseek-harness`
  的 pi-ai 对该字段有按 provider 的发送条件，本应用面向自定义兼容网关统一发送，
  避免聊天协议一换就失去路由亲和。
- 同时带 `deepseek-harness` 同款会话亲和头：`session_id`、`x-client-request-id`
  （Chat Completions 再加 `x-session-affinity`），值同样是稳定的会话 id；
  这决定网关在进程重启/新连接后是否能把请求送回同一个上游缓存分片。
- 请求形状摘要（`CacheRequestShape`）随会话目录落盘：进程重启后的第一轮仍能
  拿到上一轮基线，继续给出 `append`/`history_changed` 与 `shortfall64` 归因，
  不再只是 `no_baseline`；也便于自适应缓存写入等待在重启后继续生效。
- `read_image` 的 `attached_tool` 标记（只写进 live 缓冲、用于 Responses 的
  tool/image 配对）也按 `tool_call_id` 落到会话旁路文件；seed 重建 tool 消息时
  补回同一标记，避免带图对话在重启后从该 tool 消息处前缀失配。
- 参数为结果信封、跨轮重复 id 等被拒工具调用也会补一张历史 tool 卡；live 续聊
  会发送 assistant(tool_calls)+tool 结果，若历史没有这张卡，重启 seed 后整段
  后续前缀都会错位。
- 直接 `ask_user` 的历史卡必须沿用原 tool_call 的 arguments/batchId/callIndex
  （以及首批的 thinking）；只写 `name=ask_user` + 空 arguments 会让重启后的
  assistant(tool_calls) 在参数处变化，整段前缀失效。
- `x-opencode-session` 只发给 OpenCode/Zen 网关；这不是通用 OpenAI 协议字段，
  普通 Responses 网关不要发送，标准缓存路由键用 `prompt_cache_key`。
- `/skill` 命令的历史正文保留原始命令供界面展示，但 seed 重放到模型缓冲时会
  按技能仓库重新展开成 live 当时发送的技能正文，避免 user 消息字节不一致。
- `modelTools(sid)` / 工具签名缓存改为按会话隔离：后台会话与其他会话并发构造请求时，
  不会再拿错工具桶（否则 tools 数组变化、PTC SDK 段与实际工具不一致，前缀从 tools 起失效）；
- MCP 清单的「极简且非 PTC 不注入」判据从进程级 `PresetRuntime.current` 挪回
  composer 的**会话预设快照**（`override.restricted` + `ptcActive`）：多会话并存时
  system 的 MCP 段不会再随当前打开的会话来回变化；
- 后文 `reinsertVolatileFromDiskSlots` 修了一处反向问题：重启后只用磁盘槽位里
  **实际存在**的段回填 `sentVolatileParts`，不再把休眠期间变化过的新内容误标成已发送。
