package com.mcp.core.service

import com.mcp.LogStore

/**
 * 进程级服务容器 —— 全 App **唯一**的 [ServiceRegistry] 实例。
 *
 * 依据：docs/plugin-refactor/README.md 阶段零第三行（「5 个手写 `var xxxProvider` 搬进同一个注册表」）
 * 与 02-seams.md §6.1（「键表必须是唯一真源」）、§6.2（一个 context 一个注册表）。
 *
 * ## 为什么必须有一个「进程级单例」这一层
 *
 * 要搬的注入点**分布在两个模块**：:core 的 `SystemPromptComposer`（MCP 清单、记忆索引）
 * 与 :llm 的 `LLMClientFactory`（LiteRT / MNN / Web 自动化）。依赖方向是
 * `app → llm → core`（见 app/build.gradle.kts、llm/build.gradle.kts），
 * 所以只有 :core 里的 object 能被**注册方（app）与两个消费方**同时看到。
 *
 * 反例（这次改造最容易踩的坑）：让 :core 和 :llm 各建一个 `ServiceRegistry()`。
 * 两个实例互不相干，app 往 A 里注册、:llm 从 B 里读 —— `get` 返回 null，
 * 于是「没注册」与「注册错地方」在现象上一模一样（后端回兜底错误），
 * 排查时却怎么 grep 都是「注册了」。这正是手写 `var` 时代的老问题换个形态重演。
 *
 * ## 和手写 `var xxxProvider` 差在哪（这才是这次改造的收益）
 *
 * - **可枚举**：`providedNames()` 能一次列出「这台设备上到底接了几个注入点」。
 *   以前只能靠 grep 全仓找 `provider = {`，加第 6 个注入点时没有任何机制提醒「你漏了注册」。
 * - **重复即失败**：两个人抢同一个服务不再是「后写覆盖」，而是 `provide` 直接抛
 *   （见 [ServiceRegistry] 类注释第 1 条）。
 * - **可撤销**：`provide` 返回 disposer，卸载路径不必再手写「记得把它置回 null」。
 *
 * ## 本对象**不是**什么
 *
 *  - 不是插件作用域：[ServiceRegistry] 的「一个实例 = 一个作用域」在这里只用来表达
 *    「进程只有一份全局服务」。插件将来要隔离自己的服务时，应当**新建**一个
 *    `ServiceRegistry()`（而不是往这里塞带 owner 前缀的名字）。
 *  - 不做缺失策略：[get] 未提供仍然返回 null（照抄 dsh 的 `ctx.get`，理由见
 *    [ServiceRegistry] 类注释第 2 条）。需要「必须有」的地方自己调 [requireProvided]，
 *    或在组合根启动时用 [verify] 一次校验 —— 两种语义本来就该由调用点决定。
 */
object Services {

    /**
     * 全局唯一的注册表实例。
     *
     * 刻意**不**暴露成公开属性：一旦能拿到实例，就会有人（很自然地）再 `get` 一次
     * 或干脆换个方式遍历它，绕过下面这几个方法的语义约束。取服务请走本对象的 API 与键。
     */
    private val registry = ServiceRegistry()

    /** 注册一个服务实现；返回撤销函数（通常丢进 [DisposableBag]）。重复注册同名服务抛错。 */
    fun <T : Any> provide(key: ServiceKey<T>, value: T): () -> Unit = registry.provide(key, value)

    /**
     * 原地换掉一个已提供的实现（热切换专用）。语义见 [ServiceRegistry.replace]：先摘旧值再注册新值，
     * 两步是一次事务，读者要么看到完整旧实现、要么看到完整新实现。名字原本没提供时等价于一次 [provide]。
     *
     * 为什么需要这一层：能力接缝（`fs` / `shell` / `subprocess`）天生是热切换的 ——
     * 切 root 模式、进出持久 shell 都在换同一个键的实现。用 [provide] 换会撞「同名重复」硬失败
     * （那条硬失败是刻意的，防两个提供方抢服务），所以「换自己的实现」必须走这条显式通道。
     *
     * 只有「我有权换它」的调用方可以用它：`CapabilityRegistry.selectBackend` / `resetShellToSelected`
     * 与 `ptc/PersistentShellRegistry`。别的模块要用某个服务请走 [provide]（注册自己）或 [get]（读取）。
     */
    fun <T : Any> replace(key: ServiceKey<T>, value: T): () -> Unit = registry.replace(key, value)

    /** 读一个服务；**未提供返回 null，不抛**（可选依赖的默认语义，见类注释末尾）。 */
    fun <T : Any> get(key: ServiceKey<T>): T? = registry.get(key)

    /** 该服务当前是否已被提供（诊断 / 条件装载用，不取实现）。 */
    fun <T : Any> isProvided(key: ServiceKey<T>): Boolean = registry.isProvided(key)

    /**
     * 读一个**必须有**的服务；未提供直接抛，且异常消息里带服务名。
     *
     * 只用于「这个东西不该缺席」的位置（例如消费方确信组合根一定会注册）。
     * 用户偏好类的可选能力（本地模型、Web 自动化）**不要**用它：
     * 「用户没配置」不该让整轮对话崩掉，那是 Noop 兜底的职责（AGENTS.md §1.4）。
     */
    fun <T : Any> requireProvided(key: ServiceKey<T>): T =
        registry.get(key) ?: throw IllegalStateException(
            "服务 '${key.name}' 未被提供：组合根漏注册，或该调用点用错了键" +
                "（键表见 docs/plugin-refactor/02-seams.md §6.1）。" +
                "当前已提供: ${registry.providedNames()}"
        )

    /**
     * 校验一批服务已全部提供；缺任何一个就抛，并把**全部**缺失项一次列出来。
     *
     * 组合根在启动时调一次（见 `ServiceWiring.ensureRegistered`）。这是「加第 6 个注入点
     * 时有机制提醒」的落点：新键加进表里但忘了注册，App 一启动就会带着完整缺失清单失败，
     * 而不是等用户切到那个后端才看到一句「尚未就绪」。
     *
     * 为什么不在 [provide] 里做（「注册时就要全齐」）：注册是按依赖顺序发生的，
     * 中间态必然缺项，那样做等于禁止增量注册。
     */
    fun verify(keys: List<ServiceKey<*>>) {
        val missing = keys.filterNot { registry.isProvided(it) }
        if (missing.isEmpty()) return
        val names = missing.joinToString("、")
        LogStore.e("SERVICE", "组合根注册不完整，缺少: $names")
        throw IllegalStateException(
            "组合根注册不完整：缺少 $names。" +
                "这通常是「加了键但忘了在 ServiceWiring.ensureRegistered 里注册」" +
                "（5 个注入点的唯一注册处，见 docs/plugin-refactor/README.md 阶段零）。"
        )
    }

    /** 当前已提供的全部服务名（排序后）。只用于日志与诊断，不要拿它做业务判断。 */
    fun providedNames(): List<String> = registry.providedNames()

    /** 已提供的服务数量（诊断用）。 */
    val size: Int get() = registry.size
}
