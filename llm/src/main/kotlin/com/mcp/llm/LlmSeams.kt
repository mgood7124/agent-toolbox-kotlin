package com.mcp.llm

import com.mcp.core.service.ServiceKey

/**
 * :llm 侧注入点的键表 —— 与 core 的 `PromptSeams` 同一套约定（见那边的 KDoc）。
 *
 * 依据：docs/plugin-refactor/README.md 阶段零第三行（「5 个手写 `var xxxProvider` 搬进同一个注册表」）、
 * 02-seams.md §6.1（键表唯一真源）、§2.2（provider 走 `provide`，不走后赋值覆盖）。
 *
 * ## 为什么这些键在 :llm 而不在 :core
 *
 * 值类型 `() -> LLMClient?` / `() -> WebAutomationDriver?` 是 :llm 自己的契约，:core 不认识；
 * 硬塞进 core 只能把类型参数退化成 `Any`（见 [ServiceKey] 类注释开头那条反例）。
 * 因此「键跟契约类型走」，靠 `llm.` 前缀保证全局唯一，靠 app 的 `ServiceWiring` 保证只有一个注册处。
 *
 * ## 为什么每个键都是「返回可空实例」的 provider
 *
 * 三个本地/网页后端都要按**用户当前配置**决定实例：模型路径换了要重建、WebView 重建后驱动要换新。
 * 装配时算一次实例等于「换了模型要重启 App」，这是原实现（手写 provider）刻意避免的，别改回去。
 *
 * ## 缺失策略（AGENTS.md §1.4）
 *
 * provider **已注册但返回 null** ＝ 用户没配置（没导模型 / 没开 Web 自动化）→ 走 Noop，
 * 返回一句可读的配置指引。
 * provider **未注册** ＝ 框架没接上 → 组合根启动时由 `Services.verify` 直接失败（见 `ServiceWiring`），
 * 不会等到用户切后端才看到「尚未就绪」。这两件事必须分得开，否则真接错线也会被 Noop 吞掉。
 */
object LlmSeams {

    /** LiteRT 本地模型客户端；返回 null 表示用户没导入模型。 */
    val LitertClient: ServiceKey<() -> LLMClient?> = ServiceKey("llm.litertClient")

    /** MNN 本地模型客户端；返回 null 表示用户没配模型目录。 */
    val MnnClient: ServiceKey<() -> LLMClient?> = ServiceKey("llm.mnnClient")

    /** Web 自动化驱动（app 层实现，内部用 WebBrowser）；返回 null 表示驱动不可用。 */
    val WebAutomationDriver: ServiceKey<() -> WebAutomationDriver?> =
        ServiceKey("llm.webAutomationDriver")

    /**
     * **插件提供**的模型客户端；返回 null 表示没有插件接管。
     *
     * 与上面三个的差别：那些是「宿主内置但可能需要外部实例」，这个是「整个模型通道由插件实现」。
     * 它的优先级最高 —— 一旦有插件接管，[LLMClientFactory] 在**任何**后端分支之前先看它。
     *
     * 为什么做成一个键而不是给 [com.mcp.core.llm.BackendType] 加枚举值：
     * 那个枚举有 200 多处 when 分支，加一个值等于到处补分支并逐个想清楚语义；
     * 而「插件模型」对上层就是 OpenAI 兼容端点，走 OPENAI 分支即可。
     */
    val PluginClient: ServiceKey<() -> LLMClient?> = ServiceKey("llm.pluginClient")

    /**
     * 本模块的全部键：组合根据此一次注册，`Services.verify` 据此校验完整性。
     *
     * **新增注入点必须同时加进来**（并在 app 的 `ServiceWiring` 里注册）——
     * app 侧单元测试 `ServiceWiringKeysTest` 锁住了「表里的键都有注册」，漏了会红。
     */
    val All: List<ServiceKey<*>> = listOf(LitertClient, MnnClient, WebAutomationDriver, PluginClient)
}
