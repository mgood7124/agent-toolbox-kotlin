package com.mcp.core.service

import com.mcp.LogStore

/**
 * 可逆副作用集合 —— Kotlin 版的 `ctx.effect()` 账本。
 *
 * 依据：docs/plugin-refactor/01-cordis-kernel.md §1.4 与 §2.2。
 *  - §1.4 原文：disposer「are collected and run (**in reverse order**) either when the returned disposer is
 *    called or when the fiber unloads, whichever comes first. Calling the disposer twice is a no-op.」
 *  - §2.2 原文：`ctx.provide()` / `ctx.on()` / `ctx.effect()` …… 所有注册入口只有一条通道，
 *    全部落到当前 fiber 的 effect 表；「注册即登记 disposer，卸载即逆序回放」。
 *
 * ## 为什么需要它（不这么做的后果）
 *
 * 今天插件卸载靠的是**手写清单**：谁注册了工具、谁挂了钩子、谁加了 UI 面板，
 * 全靠每个 `unregister` 自己记得住（[com.mcp.core.skill.PluginSkillScope] 那类接缝也一样）。
 * 漏一条就是内存泄漏 + 幽灵工具（插件禁用了但工具还在列表里，用户以为没生效）。
 * 01-cordis-kernel.md §5 把这条列为「**能搬（核心，最该搬）**」。
 * 换成 bag 之后，卸载路径只剩一句 `bag.release()`，加注册点时**不需要同时记得加注销**。
 *
 * ## 逆序为什么不能改成顺序
 *
 * 注册通常有依赖方向：先建对象（provider），再基于它注册消费者（listener / 工具）。
 * 逆序释放 = 先拆消费者、再拆对象，等价于「按构造的反顺序析构」；
 * 顺序释放会先拆掉 provider，仍在运行的消费者拿着半死的对象继续回调 ——
 * 症状是偶发的空指针 / 已关闭的连接，且只在卸载那一刻出现，极难复现。
 *
 * ## 单个 disposer 抛异常为什么必须吞掉继续
 *
 * 卸载是**收尾**动作。第一个 disposer 抛错就中断，剩下的全部不执行：
 * 内存泄漏 + 注册项残留，而且这次失败还会把「卸载」这个动作本身标记成失败，
 * 上层往往选择「那就别卸载了」，问题滚雪球。dsh 的语义就是全部跑完再算总账，
 * 这里照搬：每个 disposer 单独 try/catch，跑完后如果**有**失败，抛一个聚合异常
 * （`addSuppressed` 挂上全部原始异常），同时逐条写进 [LogStore] 便于真机排障。
 * 调用方可以 `runCatching { bag.release() }` 表示「我确实不关心」，也可以让异常冒泡。
 *
 * ## 线程与可重入
 *
 * 本类方法都加锁：插件卸载可能与主线程的注册并发发生。释放前先把队列**摘空**
 * 再逐个跑，这样 disposer 内部即使拿到了锁也不会看到半释放的列表。
 * 释放后再 `add` 是**硬失败**（抛 [IllegalStateException]）—— 对齐 dsh 的
 * `INACTIVE_EFFECT`：往一个已经卸载的 fiber 上挂东西，说明调用方持有过期引用，
 * 那一份 disposer 永远不会被执行（泄漏），静默接受只会把 bug 藏起来。
 *
 * @param label 诊断用标签（哪个插件 / 哪个 fiber 的 bag），只出现在日志里。
 */
class DisposableBag(private val label: String = "effects") {

    private val lock = Any()

    /** 待执行的 disposer，**按登记顺序**存放（释放时才倒着走）。 */
    private val disposers = ArrayList<() -> Unit>()

    /** 是否已经释放过。释放只生效一次，之后 [add] 被拒。 */
    private var released = false

    /** 已登记的 disposer 数量（诊断用；释放后归零）。 */
    val size: Int
        get() = synchronized(lock) { disposers.size }

    /** 是否没有任何待释放项（诊断用：用于断言「这里应该已经空了」）。 */
    fun isEmpty(): Boolean = synchronized(lock) { disposers.isEmpty() }

    /**
     * 登记一个可逆副作用。
     *
     * @param disposer 撤销动作。**不要**在它里面再 `add` 到本 bag（已释放，会抛）。
     * @throws IllegalStateException bag 已释放（说明调用方持有了过期引用）。
     */
    fun add(disposer: () -> Unit) {
        synchronized(lock) {
            check(!released) {
                "[$label] 已释放的 DisposableBag 不能再 add —— " +
                    "这份 disposer 永远不会被执行（资源泄漏）。持有者应在释放后停止使用它。"
            }
            disposers.add(disposer)
        }
    }

    /**
     * 逆序执行全部 disposer，并清空。
     *
     * 重复调用是 no-op（对齐 dsh「Calling the disposer twice is a no-op」）——
     * 卸载路径常常是「正常卸载」与「异常兜底」两条都会走到，这里必须幂等，
     * 否则第二次释放会把已经释放过的东西再放一遍（比如把已经关掉的连接再 close）。
     *
     * @throws IllegalStateException 至少有一个 disposer 抛了异常。全部 disposer 都已执行完毕，
     *         聚合异常里用 `suppressed` 挂了每一个原始异常。
     */
    fun release() {
        val pending: List<() -> Unit>
        synchronized(lock) {
            if (released) return
            released = true
            // 先摘空再执行：disposer 内部若回头访问本 bag，看到的是「已释放且空」，
            // 不会看到一半待释放项，也就不会出现「释放到一半又被塞进来」的混乱。
            pending = ArrayList(disposers)
            disposers.clear()
        }

        val failures = ArrayList<Throwable>(0)
        // reversed()：后登记的先释放。见类注释「逆序为什么不能改成顺序」。
        for (disposer in pending.reversed()) {
            try {
                disposer()
            } catch (t: Throwable) {
                // 逐个兜住：一个失败不能拦住其余（见类注释）。
                failures.add(t)
                LogStore.e("DISPOSE", "[$label] disposer 执行失败（继续释放其余）: $t")
            }
        }

        if (failures.isNotEmpty()) {
            val first = failures.first()
            val merged = IllegalStateException(
                "[$label] 释放 ${pending.size} 个 disposer 时 ${failures.size} 个失败（全部已尝试执行）",
                first,
            )
            for (extra in failures.drop(1)) merged.addSuppressed(extra)
            throw merged
        }
    }
}
