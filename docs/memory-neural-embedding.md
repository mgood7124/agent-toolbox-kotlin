# 端侧神经嵌入（真语义向量）
    
    > 状态：**已落地**（`:embed` 模块 + 三种后端 + 按需下载模型）
    > 一句话：把「能理解同义词的向量」做进 App 本机，不联网、不依赖任何网关。
    
    ## 1. 为什么要有这一层
    
    之前的向量是 `LocalHasher`（字二元 + 词干哈希）。它能解决「构建命令 / 打包命令」这类同族写法，
    但**不做同义推断**：「部署」和「上线」向量完全不沾边。
    
    要做到这一点必须有**神经嵌入模型**。而调研过的三条路里：
    
    | 路线 | 可行性 |
    |---|---|
    | 自己训/微调 | 手机端不现实 |
    | 调云 API | 用户明确反馈「供应商不提供 embeddings」，且与「本地记忆」定位冲突 |
    | **端侧推理** | ✅ 选它 |
    
    ## 2. 技术选型
    
    | 项 | 选择 | 理由 |
    |---|---|---|
    | 推理引擎 | **ONNX Runtime Android 1.19.2** | 官方 AAR 自带 arm64 native；比 LiteRT 对 BERT 系导出更成熟 |
    | 模型 | **bge-small-zh-v1.5 INT8**（Xenova 导出） | 中文效果好、体积约 24MB、512 维；`tokenizer.json` 是 WordPiece，可纯 Kotlin 解析 |
    | 分词器 | **自己实现**（`BertTokenizer`） | 官方 `tokenizers` 要 Rust native；WordPiece 规则简单且稳定 |
    | 分发 | **按需下载**（`EmbeddingModelStore`） | 包体已 120MB+；不需要语义的用户一个字节都不多下 |
    
    ### 体积账
    
    - `libonnxruntime.so` 17.6MB + `libonnxruntime4j_jni.so` 0.87MB（arm64 only，APK 从 127MB → 137MB）；
    - 模型不下进 APK：首次点「下载模型」拉 3 个文件（~24MB）到 `filesDir/embed-models/...`。
    
    ## 3. 三种后端（`MemoryPrefs.BACKEND_*`）
    
    | 后端 | 依赖 | 能力 | 何时用 |
    |---|---|---|---|
    | `local`（默认） | 无 | 同族写法 | 什么都不想配 |
    | `neural` | 下载 24MB 模型 | **同义改写** | 想要真语义 |
    | `remote` | 本机跑 Ollama 等 | 同上，模型自选 | 已有机网关 |
    
    **任何情况下都不会因此失败**：`neural` 选了但模型没下载 / 加载失败 → 自动降级到 `local` 哈希向量，
    只记一条 `MEMORY` 日志，检索照常工作。
    
    ## 4. 关键实现约束（踩过/预判的坑）
    
    1. **OrtSession 单例**：native 内存，重复创建会 OOM → `EmbeddingRuntime` 用 `Mutex` + 单例；
    2. **必须后台线程**：推理是同步 CPU 活（10~100ms/条）→ `Dispatchers.Default`；
    3. **维度靠实测**：加载后跑一次 dummy 推理拿 `dim`，因为它是池名的一部分（换维度=换池）；
    4. **下载要用临时文件 + 长度校验**：半截 ONNX 能"加载"但会算出乱码向量；
    5. **分词错是静默错**：所以 `BertTokenizerTest` 把特殊 token id、CJK 按字切、WordPiece `##` 续接、
       未知词退化、截断都钉死（6 例全绿）。
    
    ## 5. 界面
    
    记忆页「配置」弹窗改为三段式：**离线 / 端侧模型 / 本机网关**。
    选「端侧模型」时出现一行：
    - 未下载：「还没下载端侧模型（约 24MB）…」+「下载模型」按钮（带百分比进度）；
    - 已就绪：「已就绪：bge-small-zh-v1.5 (INT8)（512 维），占用 24.x MB」+「删除模型」按钮。
    
    状态行同步显示：`向量：端侧模型 bge-small-zh-v1.5 (INT8)（512 维）· 离线推理·能理解同义改写`；
    未下载时显示「暂用离线哈希向量」。
    
    ## 6. 还没验证的部分（诚实记录）
    
    - **真机推理耗时**：本环境无法跑 Android 设备上的 ONNX 会话，所以 10~100ms/条是经验值，
      第一次在低端机上跑需要实测；若过慢，可把 `threads` 调到 1 或改用 `model_quantized` 更小的导出。
    - **模型下载地址可用性**：依赖 `huggingface.co` 可达；国内网络可能需要镜像，
      将来可在 `EmbeddingModelStore` 里加镜像列表（现在只有官方源）。
    
    ## 7. 与 mem0 的关系
    
    mem0（69k⭐）用的是服务端 + LLM 抽实体 + 云端嵌入。本项目保持「照抄架构、本机重写」的原则：
    实体路（`EntityExtractor`）与三路 RRF（`fuseRank`）已经落地，
    这里补的是它那条「语义」路的**本机实现** —— 这才是真正意义上的"神经网络 + 本地库"。
    
## 8. 下载失败「模型文件不完整」——根因与修法

实机截图报：`下载失败：模型文件不完整，请重试下载`。

### 根因

`huggingface.co/.../resolve/main/...` **不直接返回文件**，而是 **307 → api/resolve-cache** 的跳转链：

```
$ curl -o /dev/null -w '%{http_code}' https://huggingface.co/Xenova/bge-small-zh-v1.5/resolve/main/config.json
307
```

而 `HttpURLConnection.instanceFollowRedirects` 在 Android 上**不跟随跨协议/跨主机跳转**
（JDK 实现只自动跟同协议同主机的跳转）。于是我们读到的是 307 的响应体（几十字节），
`contentLengthLong` 也来自 307，长度校验必然失败。

### 修法（不是放宽校验）

1. **手动跟随跳转**：`instanceFollowRedirects = false`，读 `Location`（相对路径用 `URL(base, loc)` 解析），
   最多 5 跳，每跳新建连接。半截模型绝不能进推理 —— 那会算出「有分数但乱码」的向量。
2. **镜像回退**：官方源失败时自动试 `hf-mirror.com`（同一份模型的只读代理，国内可达）。
   两个源都失败才报错，且错误里列出**每个源的具体原因**。
3. **错误信息带文件名与已落盘字节**：`下载 onnx/model_int8.onnx 失败：xxx（已落盘 12.3MB）`，
   这样「卡在哪、下了多少」一眼可见。

## 9. 本机网关（remote）已移除

需求明确「记忆是本地能力，不要网关」，所以：

- UI 里删掉「本机网关」按钮与整套远端字段（模型 / 维度 / Base URL / Key / 档案选择）；
- `MemoryPrefs.backend()` 把残留的 `remote" 值按 `local` 处理（否则状态行会继续说「本机网关 · xxx」而实际不发请求）；
- 运行时只保留两条：**离线哈希** 与 **端侧 ONNX 模型**。

## 10. 下载仍然失败的两处真问题（已修）

### 10.1 `HttpURLConnection` 自己加了 `Accept-Encoding: gzip`

它加，但**不替你解压**；且 `contentLengthLong` 反映的是压缩后长度 —— 与写盘的压缩字节对不上，
长度校验必然失败。修法：显式 `Accept-Encoding: identity`，并只在「原始传输」时才做长度核对，
另加「文件 ≥1KB」的下限（几百字节只可能是错误页）。

同时把读超时从 120s 提到 180s：24MB 在慢网（2Mbps）要 100 秒以上，
原来的超时会在快下完时掐断，表现也是「不完整」。

### 10.2 分词器默认小写化，与真实词表不符

真实 `tokenizer.json` 里写的是 `BertNormalizer.lowercase: false`，而我们代码默认 `true`。
小写化会让词表里的大写条目永远匹配不上，静默退化成一堆 `[UNK]` —— 向量算得出来但全错。
已改为默认 `false`，并从文件的 `normalizer.lowercase` 读取真实设置。

### 10.3 校验方式补强

- 实测确认下载链路可用：`content-range: bytes 0-1023/23903394`，完整下载 23.9MB，
  文件头是 `onnx.quantize 0.1.0`（确认拿到的是真 ONNX，不是错误页）；
- 新增 `RealVocabSmokeTest`：用**真实 21128 词**的词表跑分词，验证 `[CLS]/[SEP]` 是 101/102、
  中文按字切（「记忆库」= 3 token）、`hello` 是单 token、普通文本里不出现 `[UNK]`。
  词表路径用环境变量 `REAL_TOKENIZER` 传入，缺文件则 skip。
- `:embed` 的测试加 `org.json:json` 依赖：android.jar 里的 org.json 是桩，不引真实实现根本测不了。

### 10.4 失败提示

下载失败改成**对话框**而不是 toast（原因可能很长，且含每个源的具体错误），
并列出可执行建议：换 Wi-Fi、确认能打开 huggingface.co / hf-mirror.com、或先继续用离线模式。

## 11. 「716B 被判为错误页」——阈值不能一刀切

截图里的错误：`下载 config.json 失败：所有下载源都失败（… 下载内容过小（716B）…）`。

根因：为了挡住错误页，我加了「文件 < 1KB 视为错误页」的硬下限，**但 config.json 本身就只有 716B**。
一个常量同时管 716B 的配置、439KB 的词表、23.9MB 的模型，必然误杀合法文件。

修法：**每个文件在清单里声明自己的最小体积**（`MIN_BYTES`）：

| 文件 | 真实体积 | 下限 |
|---|---|---|
| model_int8.onnx | 23,903,394 B | 8 MB |
| tokenizer.json | 439,125 B | 64 KB |
| config.json | 716 B | 128 B |

同一张表也用于 `isReady()` 与「已存在就跳过」的判断 —— 否则 config.json 会被永远判「未就绪」，
每次点下载都重下一遍。

验证（脚本级，等价于 App 侧逻辑）：config.json 716B → OK；tokenizer.json 439125B → OK。
