package com.mcp.core.service

/**
 * 类型化的服务键 —— Kotlin 版的 `declare module` 替身。
 *
 * 这是 docs/plugin-refactor/02-seams.md §6.1 一对一映射表里的第一行：
 * dsh 用 `interface Context { fs: FileSystem }` + declare module 做「按名字取服务、按类型用服务」；
 * Kotlin 没有声明合并（declaration merging），只能手写一张键表，所以**键必须有类型参数**。
 *
 * 为什么不能直接用 `String` 当键（例如 `registry.get("fs")`）：
 * 一旦键是字符串，`ServiceKey<FsProvider>` 与 `ServiceKey<ShellProvider>` 就退化成同一个东西，
 * 把 fs 的实现喂给 shell 的消费方也是合法的 —— 编译期没有任何保护，只能在真机上跑挂。
 * 泛型参数 [T] 把这件事挡在编译期：`provide(ShellKey, fsImpl)` 直接编译不过。
 *
 * ## 用法约定（务必遵守，理由见下）
 *
 * 全仓的服务名**只有一张表**（后续阶段的 `Seams` / `Keys` object），形如：
 * ```
 * object Seams {
 *     val Fs = ServiceKey<FsProvider>("fs")
 *     val Shell = ServiceKey<ShellProvider>("shell")
 * }
 * ```
 * 不要在其他文件里再写 `ServiceKey<FsProvider>("fs")` —— 那会造出**第二个同名键对象**。
 * 02-seams.md §6.1 的原话是「键表必须是唯一真源，别在别处再写一遍字符串」，原因有三：
 *  1. [ServiceRegistry] 内部按 [name]（不是按对象身份）判重与查找，两个同名键会互相顶掉；
 *  2. 泛型在 JVM 上**擦除**，注册表运行时只存 `Any`，`get` 的类型只是编译期的视图 —— 
 *     用 A 键存进去、用同名 B 键取出来，类型检查在运行时是兜不住的；
 *  3. 诊断输出（[ServiceRegistry.providedNames]）以名字为准，重名会让日志说不清谁是谁。
 *
 * 反过来说：**同名即同一服务**，这是刻意的设计，不是缺陷 —— 它对齐 dsh 的
 * 「一个 context 上同名服务只能有一个实现」（dsh-subprocess/README.zh.md:32 明写）。
 * 需要多份实现时不要造多个键，而应该像 dsh 那样**在服务内部做具名注册表**
 * （见 02-seams.md §2.2 末尾那四种 `registerXxx(): () -> Unit` 形态）。
 *
 * 这里不提供伴生工厂（`ServiceKey.of<...>()` 之类）：键的定义就那么几行，
 * 多一层工厂只会让「这张表在哪儿」变得更难找。
 */
class ServiceKey<T>(
    /** 服务名。注册表的作用域内唯一，也是判重依据。 */
    val name: String,
) {

    /**
     * 日志与报错里显示成服务名本身（`fs` 而不是 `com.mcp.core.service.ServiceKey@1a2b3c`）。
     * 排查「哪个服务重复注册了」时，异常消息里能直接看到名字才有用。
     */
    override fun toString(): String = name
}
