# 记忆库「嵌入失败 HTTP 404」——重构说明
    
    > 状态：已完成（本地/网关两条通道收敛到单一出口）
    > 关联代码：`app/.../memory/{MemoryPrefs,MemoryEmbedding,MemoryHub}.kt`、`app/.../MemoryManagementFragment.kt`、`core/.../memory/EmbeddingModelHeuristic.kt`
    
    ## 1. 现象
    
    ```
    [MEMORY] 嵌入失败: 嵌入接口 HTTP 404：(空响应)（端点 https://opencode.ai/inference/go/openai/v1/embeddings）
    ```
    
    同时记忆页状态行写着「向量：本地 · 已在设备上算好」。
    
    **显示说本地，日志在打远端 404** —— 这是整件事的入口：两者不是同一份判据。
    
    ## 2. 根因（三层叠加）
    
    | # | 问题 | 后果 |
    |---|------|------|
    | 1 | 「本地/远端」两条语义混用：既表示「向量谁算」，又在早期版本被当成「真源在哪」 | 用户以为本地就完全离线，实际代码仍在走网关 |
    | 2 | 配置迁移按**模型名启发式**做控制流：名字不像嵌入模型 ⇒ 静默把 backend 改回 local | 用户选的网关被偷偷掰成本地，状态行开始说谎 |
    | 3 | 嵌入判据散落三处：`saveEntry` 有 `isConfigured()`、`rebuild` 有自己的门、后台任务没有 | 坏配置能从侧门发出请求，404 反复出现 |
    
    ## 3. 重构后的口径（一句话版）
    
    > **事实真源永远是本地 JSON + BM25；向量只是加一路召回。**
    > **「该不该发请求」只在 `MemoryEmbedding.embed()` 一处裁决；界面显示引用同一处判据。**
    
    具体：
    
    1. `MemoryPrefs` 只负责**取值**，不做裁决。唯二例外 `remoteBroken()` / `brokenReason()` 是把「必要条件」写下来供两端共用。
    2. `MemoryEmbedding.embed()` 是唯一出口：
       - local → `LocalHasher`，永不失败、零配置；
       - remote 且缺模型名 / 端点 → **直接返回可读原因，一个请求都不发**；
       - remote 且配齐 → 正常 POST。
    3. `migrateLegacyRemote()` 改为**只做必要条件检查**：remote 但完全没端点时清残留池名，**不再改用户选的后端、不再动用户填的模型名**。
    4. `EmbeddingModelHeuristic` 降级为「排序/提示」用途，KDoc 明写禁止用于控制流。
    5. `MemoryManagementFragment` 状态行改用 `remoteBroken()`，与 `embed()` 同一判据；保存路径不再自带第二道门。
    6. `MemoryHub.save()` 的 KDoc 明确它是**唯一写入口**（界面 / mind_* 工具 / Markdown 导入 / 备份恢复都走它）。
    
    ## 4. 行为变化（用户可感知）
    
    - 网关配置不完整时：不再有 404 刷屏，状态行直接写「网关配置不完整（缺嵌入模型名）」，并说明「不会发出任何嵌入请求，记忆仍可关键词检索」。
    - 用户选的「本机网关」不会再被自动改成「本地」。
    - 本地模式状态行补了「检索以关键词为主」，不再暗示自己有神经语义能力（`LocalHasher` 是字二元/词干特征哈希，不做同义推断）。
    
    ## 5. 回归测试
    
    `core/src/test/kotlin/com/mcp/core/memory/EmbeddingConfigTest.kt`
    
    - `remoteBroken` 语义的四条边界（本地永不算坏 / 缺端点 / 缺模型名 / 配齐放行）；
    - 「非嵌入模型名不再导致后端被降级」；
    - 守卫断言：`migrateLegacyRemote` 里一旦重新出现 `putString(KEY_BACKEND`，测试失败。
    
    ## 6. 还没做（有意留白）
    
    - **外部索引 / 向量数据库**：本机千条量级的记忆用 JSON + BM25 + 512 维哈希向量足够；
      引入 SQLite FTS5 / sqlite-vec 会增加中文分词与迁移成本，收益要等条目上万再评估。
    - **端侧神经嵌入**：与 AGENTS.md §0 的包体/内存硬约束冲突，维持「远程网关可选 + 本地兜底」的现有取舍。
    
---

## 7. 照抄 mem0 的三路召回（entity linking）

### 为什么不是「直接用 mem0」

GitHub API 实测星数（2026-11）：mem0ai/mem0 **69,283⭐**（Python/Apache-2.0）、
getzep/graphiti 32,963⭐（Python）、supermemoryai/supermemory 31,675⭐（TypeScript）、
letta-ai/letta 25,505⭐（Python）；而纯 Kotlin 本地的 kormium/kromus 只有 **2⭐**。

排名高的记忆库**全是服务端项目**：要跑 Python/Node 进程、要 pip/npm、要外部向量库。
塞不进一个 Android App（无 root、包体受限、离线优先）。
因此采取的做法是：**照抄它们的架构，用 Kotlin 在本机重写**，不引入运行时不兼容的依赖。

### 抄了什么（mem0 v3 的 multi-signal retrieval）

mem0 2026 新算法把实体提升为一等公民：抽取 → 向量化 → 跨条目链接，检索时与语义、
BM25 **并行打分再 RRF 融合**。本项目落地的部分：

| mem0 的做法 | 本项目（本地化） |
|---|---|
| LLM 抽实体 | **规则抽取**（`EntityExtractor`）：标签、反引号标识、域名/仓库、@提及、英文专名、书名号短语 |
| 实体单独向量化 | 不做（省一份嵌入成本）；名字**精确匹配** + IDF 加权即可 |
| 图数据库存实体关系 | 不做；实体清单挂在条目上，链接关系查询时现算 |
| 三路 RRF 融合 | 做了：`MemoryStore.fuseRank()`，BM25 / 向量 / 实体三路并列 |

### 落地细节

- `MemoryItem.entities`：写入时抽一次并固化（抽不到就是空表，检索侧自动跳过那一路）；
- `MemoryStore.entityHits()`：查询侧用同一套抽取器，口径一致才不会「库里存的词查不到」；
- 打分 = 命中实体数 × IDF（`log(1 + (N-df+0.5)/(df+0.5))`）—— 高频实体（「代码」「我」）天然被压低；
- 文件格式升到 v2：写入时附带实体统计表，读取仍然兼容 v1（缺就现算/当空）；
- 任何一路缺失都不影响另外两路 —— 这是 RRF 的性质，也是「本地永远可用」的前提。

### 验证

`core/src/test/kotlin/com/mcp/core/memory/EntityRetrievalTest.kt`（7 例全绿）：
抽取（tool/project/person/concept）、停用词过滤、数量上限、精确名匹配排序、
查询无实体时该路不参与、三路融合保号序、实体表从条目重建。

### 还差什么（与 mem0 的差距，写清便于将来评估）

- **时间推理**：mem0 会按「当前状态 / 过去事件 / 将来计划」给带日期的条目前置；本项目只按 updatedAt 排序；
- **增量更新语义**：mem0 v3 改成 ADD-only + 累积；本项目的 `upsert` 去重保留，但没有「冲突消解」；
- **真实语义嵌入**：本地哈希向量不做同义推断，这部分目前靠标签补充。
