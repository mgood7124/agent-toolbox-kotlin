package com.mcp.core.prompt

import com.mcp.core.service.ServiceKey
import com.mcp.core.service.Services

/**
 * 提示词侧注入点的键表 —— 「谁给这段提示词供数」的唯一真源。
 *
 * 依据：docs/plugin-refactor/README.md 阶段零第三行（「5 个手写 `var xxxProvider` 搬进同一个注册表」）
 * 与 02-seams.md §6.1（键表必须是唯一真源）、§2.2（provider 走 `provide` 不走 `set`）。
 *
 * ## 为什么键表分两个模块（这里一份、:llm 一份）
 *
 * [ServiceKey] 的类型参数必须写得出来。:llm 的注入点是 `() -> LLMClient?` / `() -> WebAutomationDriver?`
 * —— 那是 :llm 自己的契约类型，:core 不认识（依赖方向 app → llm → core，见 AGENTS.md §2），
 * 硬要合成一张表只能把类型参数退化成 `Any`，等于把类型安全扔掉（见 [ServiceKey] 类注释开头那条反例）。
 *
 * 所以约定是：**键定义在契约类型所在的模块**，名字带模块前缀（`prompt.` / `llm.`）保证全局唯一；
 * 「唯一真源」由两件事共同保证 —— 每个名字只出现一次，且启动时由 app 的 `ServiceWiring`
 * 一次注册并用 [Services.verify] 校验全部已注册。
 *
 * ## 为什么值类型是 `() -> String` 而不是 `String`
 *
 * 这几段内容都是**现取**的：记忆会在会话中途被写入，远程 MCP / 插件会在运行期启停。
 * 把字符串直接塞进注册表 = 「装配时算一次」，新记的东西要重启 App 才生效 ——
 * 原实现从实例字段改成 provider 正是为了修这个滞后，别改回去。
 *
 * ## 为什么不再放回 composer 的实例字段（改造前的形态）
 *
 * `SystemPromptComposer` 有 4 个构造点（ChatBridge / AgentOrchestrator / 微信 responder / Xposed 引擎），
 * 每个都得记得赋一次值。漏一个不会编译报错、不会抛异常，表现是「某条渠道的提示词里没有记忆」，
 * 而且 grep `provider = {` 只看到三处赋值，看不出少了一处。改成键之后，注册只有一处，
 * 漏了会被启动时的 [Services.verify] 直接点名。
 */
object PromptSeams {

    /**
     * 远程 MCP 服务清单（Markdown：有哪些服务、各自暴露什么工具、端点在哪、怎么调）。
     *
     * app 侧实现是 `McpRemoteRegistry.describeForPrompt`（它自己会按预设白名单决定要不要列）。
     * 无远程服务时返回空串 —— 消费方据此跳过整段，不产生空段。
     */
    val McpContext: ServiceKey<() -> String> = ServiceKey("prompt.mcpContext")

    /**
     * 长期记忆索引行（`id · 标题 [标签] — 摘要`）。
     *
     * 取数失败**必须返回空串**，不许抛：记忆读不出来不该让整轮对话失败。
     * 这层兜底由 [MemoryIndexBinding.current] 负责，注册方（app）也自己包了 runCatching。
     */
    val MemoryIndex: ServiceKey<() -> String> = ServiceKey("prompt.memoryIndex")

    /**
     * 记忆库总开关（是否处于可写可检索状态）。
     *
     * 为什么不能靠「索引返回空串」代替：空串有两种含义 ——「库是空的」和「功能被关掉了」。
     * 前者必须注入用法规范（否则永远不会有第一条记忆），后者不能注入（`mind_*` 会回
     * `memory_disabled`，再教模型去调只会撞墙）。详见 [MemoryIndexBinding.isAvailable]。
     */
    val MemoryAvailable: ServiceKey<() -> Boolean> = ServiceKey("prompt.memoryAvailable")

    /**
     * 本模块的全部键：组合根据此一次注册，[Services.verify] 据此校验完整性。
     *
     * **新增注入点必须同时加进来**（并在 app 的 `ServiceWiring` 里注册）——
     * app 侧单元测试 `ServiceWiringKeysTest` 锁住了「表里的键都有注册」，漏了会红。
     */
    val All: List<ServiceKey<*>> = listOf(McpContext, MemoryIndex, MemoryAvailable)

    /**
     * 取一次 MCP 清单文本。未接线（组合根没注册）返回空串，与改造前 `provider == null` 逐字一致。
     *
     * 这里**不**吞异常（与记忆相反）：`describeForPrompt` 是纯内存读，抛异常说明实现真的有 bug，
     * 把它藏成空串会让「远程 MCP 写着却没进提示词」变成一个查不到原因的哑谜。
     */
    fun mcpContextText(): String = Services.get(McpContext)?.invoke().orEmpty()
}
