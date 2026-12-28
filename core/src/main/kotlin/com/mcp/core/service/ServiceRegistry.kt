package com.mcp.core.service

import com.mcp.LogStore
import java.util.concurrent.ConcurrentHashMap

/**
 * 服务注册表 —— Kotlin 版的 `new Context()` 服务容器。
 *
 * 依据：docs/plugin-refactor/01-cordis-kernel.md §1.2（`ctx.provide` / `ctx.get` 的逐字承诺）
 * 与 docs/plugin-refactor/02-seams.md §2.2（Provider 用 `provide`，不是 `set`）、§6.2（可直接照抄的骨架）。
 *
 * 三条语义都照 dsh 抄，一条都不许「顺手放宽」：
 *
 *  1. **同名重复 provide 抛异常**。reflect.d.ts 原文：「Throws if the name is already provided in this
 *     scope or declared as an accessor.」三份 README 都把它写成硬约束（§2.2 引用：dsh-subprocess
 *     「每个组合由唯一一个提供方注册 `ctx.subprocess`，加载第二个提供方会快速失败」）。
 *     为什么必须硬失败：软失败（后写覆盖）会把「两个 provider 抢同一个服务」变成**静默的最后写入获胜**，
 *     表现是「插件 B 装上后插件 A 的功能悄悄失效了」，而不是一条明确的加载失败。
 *     02-seams.md §6.1 的映射表把这条列成「**必须硬失败**，否则『换后端』会变成静默后写覆盖」。
 *     需要覆盖同一个持有者的实现时，dsh 用的是另一个 API（`ctx.set`，只允许原持有者调用），
 *     而不是把 `provide` 放宽。
 *
 *  2. **`get` 未提供时返回 null，不抛**。reflect.d.ts 原文：「@returns the service value, or
 *     `undefined` when not (yet) provided.」§1.2 明确写了「读不到不抛，返回 undefined。
 *     这是『读』的失败策略，也是『缺失服务』不会炸掉进程的根因。」
 *     注意这与 cordis 的 `inject`（必须先验证再加载）是两件事：可选依赖走 `get`，
 *     必需依赖将来由插件描述符的 `depends` + 调度器兜，**不要**在 `get` 里加「缺失就抛」。
 *     不这么做会怎样：插件加载顺序是服务可用性驱动的（dsh 没有拓扑排序，见 02-seams.md §1），
 *     `get` 一定会遇到「依赖方先于提供方就绪」的瞬间，抛错等于把正常的时序问题升级成崩溃。
 *
 *  3. **`provide` 返回 disposer，撤销即注销**。reflect.d.ts：服务「is unregistered (waking dependents)
 *     when the returned disposer runs or the fiber unloads」。因此这里返回的 `() -> Unit`
 *     典型用法是直接塞进某个 [DisposableBag]：
 *     ```
 *     bag.add(registry.provide(Seams.Fs, localFs))
 *     ```
 *     这样「谁提供的、谁卸载时自动撤销」不需要任何 finally 块。
 *     disposer 重复调用是 no-op（dsh 同义），因为卸载路径常有正常 + 兜底两条。
 *
 * 第四个 API [replace] 对应 dsh 的 `ctx.set`（「Overwrite a provided service's value」，02-seams.md §2.2 的表）：
 * 「同一个持有者热切换自己的实现」和「第二个提供方来抢服务」是两件事，前者必须能用，后者必须炸。
 * 没有它，热切换只能「撤销 + 重新 provide」两步，而这两步之间服务是空的；有了它，两步变成一次事务。
 *
 * ## 本类**不是**什么
 *
 *  - 不是插件系统：不发事件、不管 PENDING 态、不做 `whenAvailable` 等待者唤醒。
 *    那些是后续阶段的事（§6.2 的 `reconcile()` 与 `whenAvailable`），本阶段只交付「能存能取能撤」。
 *  - 不做作用域隔离（`isolate` / `intercept`）：01-cordis-kernel.md §5 第 7 条判定为「不能搬」，
 *    我们每个服务只有一个实现。要按 workspace 隔离时请显式建第二个注册表实例 —— 
 *    一个实例就是一个作用域，这比在键上加 owner 前缀更难写错。
 *
 * ## 线程安全
 *
 * 底层 [ConcurrentHashMap]：读路径（[get]）无锁，注册/注销走原子的 `putIfAbsent` / `remove(k, v)`。
 * 为什么注销要按**值**删：只有在「旧实现已撤销、新实现已注册」的窗口里才可能同名不同值；
 * 用 `remove(name)` 会把那时刚注册进来的新实现一起摘掉（服务凭空消失）。
 */
class ServiceRegistry {

    /**
     * 服务实现表：键是 [ServiceKey.name]，值是实现对象。
     *
     * 用 `ConcurrentHashMap` 而不是 `HashMap` + 锁：`get` 会被模型调用链上的每一层高频读，
     * 而写入只在插件装载/卸载时发生 —— 读写比悬殊，无锁读是对的默认。
     * 类型在运行时是 `Any`（泛型擦除），类型安全由 [ServiceKey] 在编译期保证。
     */
    private val impls = ConcurrentHashMap<String, Any>()

    /**
     * 注册一个服务实现。
     *
     * @return 撤销函数：调用后本实现从表里消失（重复调用无副作用）。把它丢进 [DisposableBag]。
     * @throws IllegalStateException 同名服务已被提供 —— **这是刻意的硬失败**，见类注释第 1 条。
     */
    fun <T : Any> provide(key: ServiceKey<T>, value: T): () -> Unit {
        // 空名字单独拦一次：`ServiceKey<X>("")` 不会报错，但它和其它空名字键会互相撞，
        // 撞出来的「重复 provide」异常会把矛头指向 100 行外的另一个插件，排查成本极高。
        require(key.name.isNotBlank()) { "ServiceKey 的 name 不能为空" }

        val prev = impls.putIfAbsent(key.name, value)
        // putIfAbsent 是原子的：并发同时 provide 同一名字时，只有一个能拿到 null，
        // 另一个必然看到 prev != null 并抛错 —— 不会出现「两个都以为注册成功」。
        check(prev == null) {
            "服务 '${key.name}' 已被提供（一个作用域内同名服务只能有一个实现）。" +
                "第二个提供方应当先卸载，或者在服务内部做具名注册表" +
                "（见 docs/plugin-refactor/02-seams.md §2.2）。现有实现: ${prev?.javaClass?.name}"
        }

        return {
            // 按「名字 + 值」删：只在值仍然是当初注册的那个对象时才摘除。
            // 用 remove(name) 会误删期间新注册的同名实现（见类注释末尾）。
            val removed = impls.remove(key.name, value)
            // removed=false 不是错误，只说明这次撤销是过期的（名字已经被别的实现接管，
            // 或者已经撤过一遍 —— 后者是 dsh「重复调用 disposer 是 no-op」的正常情况）。
            // 但要留一条日志：过期 disposer 频繁命中说明有人持有了旧引用，值得查。
            if (!removed && impls.containsKey(key.name)) {
                LogStore.d("SERVICE", "过期的 disposer 忽略了: '${key.name}' 已被新实现接管")
            }
        }
    }

    /**
     * 读一个服务；**未提供返回 null，不抛**（类注释第 2 条）。
     *
     * 需要「必须有」的语义时请在调用点自己决定失败策略（抛错 / 降级 / 跳过），
     * 不要把这件事塞进注册表 —— 同一个服务在不同调用点的缺失策略本来就不一样。
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: ServiceKey<T>): T? = impls[key.name] as T?

    /**
     * 原地换掉一个实现：先摘旧值、再注册新值，两步在同一段同步块里完成。
     *
     * 为什么需要它：[provide] 对同名重复是**硬失败**，这是刻意的（两个提供方抢同一服务必须炸）。
     * 但「同一个持有者热切换自己的实现」是另一回事 —— dsh 为此单开了一个 API（`ctx.set`，
     * 「Overwrite a provided service's value. Only the fiber that provided the service may set it」，
     * 见 02-seams.md §2.2 的表），语义是**覆盖而不新增注册**。Kotlin 侧没有 fiber 身份可言，
     * 于是退化成一个显式的「替换」入口，由调用方自己保证「我有权换它」。
     *
     * 为什么不能「先 provide 新的、失败了再回滚」：那样在成功路径上会先撞重复异常，再撤销旧的再重来 ——
     * 中间窗口里服务短暂为空，且回滚逻辑一旦出错就是「旧的没了、新的也没上」。先摘后注册只有一种失败模式
     * （新值注册抛错），此时服务为空，调用方可以立刻用 [provide] 补回兜底实现。
     *
     * 该名字原本没有实现时等价于一次普通 [provide]（不会因为「没得替换」而失败）。
     *
     * @return 撤销函数：只摘本次注册的新值（按名 + 值删，过期调用不会误删后来者）。
     */
    fun <T : Any> replace(key: ServiceKey<T>, value: T): () -> Unit {
        require(key.name.isNotBlank()) { "ServiceKey 的 name 不能为空" }
        synchronized(replaceLock) {
            impls.remove(key.name)
            return provide(key, value)
        }
    }

    /**
     * 串行化 [replace] 的「摘 + 注册」。
     *
     * 单看 `remove` 与 `putIfAbsent` 各自都是原子的，但**两次原子操作之间不是**：两个并发 replace 同一名字时，
     * 可能 A 摘完、B 摘空、A 注册成功、B 注册撞重复 —— B 明明是在做合法的热切换却拿到「已被提供」。
     * 一把专锁把这两步合成一次事务，代价是写入路径串行（写入只发生在切换后端时，读路径完全不受影响）。
     */
    private val replaceLock = Any()

    /**
     * 该服务当前是否已被提供（诊断 / 条件装载用，不取实现）。
     *
     * 参数是 `ServiceKey<*>` 而不是 `<T : Any>(key: ServiceKey<T>)`：调用方常有「一批键」的场景
     * （`List<ServiceKey<*>>` 做组合根完整性校验），星投影键无法回填 T，只有让这里接受 `ServiceKey<*>`
     * 才不用在调用点写 `map { it as ServiceKey<Any> }` 这种骗过编译器的强转。
     */
    fun isProvided(key: ServiceKey<*>): Boolean = impls.containsKey(key.name)

    /**
     * 当前已提供的全部服务名（排序后）。
     *
     * 只用于日志与插件详情页；**不要**拿它做业务判断 —— 判断要么用 [isProvided]，
     * 要么直接 [get]。按名字遍历再 `get` 会丢掉类型信息，等于退回字符串键。
     */
    fun providedNames(): List<String> = impls.keys.sorted()

    /** 已提供服务的数量（诊断用）。 */
    val size: Int
        get() = impls.size
}
