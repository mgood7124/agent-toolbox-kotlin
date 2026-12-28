# 直接把 dsh 插件跑起来（dsh runtime）
    
    > 这份文档记录的是**已经跑通的实现**，不是设想。
    > 上游 `dsh-purge`（真实 dsh 插件）在本 App 里加载出 64 个工具，就是照这条路走的。
    
    ## 1. 为什么能跑
    
    dsh 插件是一个 ESM 模块，只导出三样东西：
    
        name / inject / apply(ctx, config)
    
    它**不依赖 dsh 宿主二进制**，只依赖 `ctx` 上那几个服务。
    所以只要给它一个「长得像 Cordis 的 ctx」，它自己就把工具注册进来了。
    
    实测通过的上游包：
    
    | 包 | 拿到的工具 |
    |---|---|
    | `@deepseek-ai/dsh-tool-working-directory` | `working_directory` |
    | `@deepseek-ai/dsh-tool-terminal` | `terminal_open/send/read/signal/close/list` |
    | `@deepseek-ai/dsh-tool-ralph` | `ralph` |
    | `dsh-purge-community` | 3 + 64（两个入口链） |
    
    ## 2. 三层结构
    
    ```
    assets/dsh/dsh_host.mjs        垫片（Node）：造 ctx、apply 插件、收发 NDJSON
    DshPluginBridge.kt             桥：起进程、按 id 配对、超时、停进程
    DshToolFactory.kt              适配：dsh 的 JSON Schema → 本地 ParamSpec
    DshRuntime.kt                  登记：垫片解包、按插件缓存、数据根、入口清单
    ```
    
    ## 3. 垫片给了插件什么
    
    ```js
    ctx = {
      tools: { register(def) },        // 真实现：收集工具
      provide(name, value),            // 真实现：发布服务
      get(name),                       // 真实现：取服务
      effect(fn),                      // 真实现：登记 disposer
      logger: { info, warn, error, ... },  // 空实现
      on(), systemPrompt: {...},       // 空实现
      // 其它一切 → 万能桩
    }
    ```
    
    **万物皆可 Proxy**：未知属性返回「可调用、可继续取属性、await 得 undefined」的桩。
    这样插件不会在 apply 里因为少一个服务就崩。
    
    ⚠️ 但要包**两层**：外层 Proxy 只兜「ctx 上没有的属性」，
    兜不住「已存在的对象上不存在的方法」。`systemPrompt` 这类必须再包一层，
    否则插件调 `ctx.systemPrompt.section()` 会直接 TypeError。
    
    ## 4. 五个必须知道的坑（都是真机踩出来的）
    
    ### 坑 1：必须经 PRoot 起进程
    Android 进程里没有 `node`，它在 Debian guest 的 `/usr/local/bin`。
    直接 `ProcessBuilder("node", ...)` 只会得到 `Cannot run program "node"`。
    用 `ProotEnvironment.startInteractive` —— **不能**用 `execute` / `startDetached`，
    那两个会接管 stdout，桥就永远读不到答复。
    
    ### 坑 2：cwd 必须在插件根
    dsh 插件用 `createRequire` 找 `@deepseek-ai/dsh-tools`，候选路径里有一条是
    `join(process.cwd(), "package.json")`。PRoot 起的进程 cwd 是 `/`，
    于是只剩「从 DSH_HOME 推」一条路，而数据根里没有 node_modules → **0 个工具**。
    
    启动命令必须写成：`cd <插件根> && exec node <垫片> <插件根> <入口链> <数据根>`
    
    ### 坑 3：请求必须串行
    readline 的 line 回调是 async，多个请求同时进来会各自 await，
    答复按「谁先跑完」写出去 —— 宿主按 id 配对，配错就把 A 工具的结果当成 B 的。
    垫片里做队列，Kotlin 侧再加一把锁（双保险）。
    
    ### 坑 4：答复里的 result 是**字符串**
    dsh 工具普遍 `return JSON.stringify({...})`。
    中间层**不要**强转成对象：转换失败会被 `runCatching` 吞掉，静默变成 `{}`，
    表现为「每个工具都返回 