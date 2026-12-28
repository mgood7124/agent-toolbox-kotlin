package com.mcp.core.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ServiceRegistry] / [ServiceKey] / [DisposableBag] 的语义契约。
 *
 * 这些断言守的都是**以后一定会被人「顺手放宽」的硬语义**，依据见
 * docs/plugin-refactor/01-cordis-kernel.md §1.2 / §1.4 / §2.2：
 *  1. `provide` 同名必须抛（不许静默后写覆盖）；
 *  2. `get` 未提供返回 null（不许改成抛）；
 *  3. `DisposableBag.release()` 逆序、且单个失败不中断其余。
 *
 * 为什么值得单独写契约测试：这三条一旦被放宽，**功能上不会有任何症状** ——
 * 服务照样能取到、卸载照样「看起来执行了」，只是变成「两个 provider 抢服务时谁后写谁赢」
 * 与「卸载泄漏一半」，都要等插件热重载跑几天才看得出来。所以只能靠这里钉死。
 */
class ServiceRegistryTest {

    /** 两个不同类型的假服务：用来证明键是**按类型**区分的，不是按名字。 */
    private interface FakeFs
    private interface FakeShell

    private class FsImpl : FakeFs
    private class ShellImpl : FakeShell

    private val fsKey = ServiceKey<FakeFs>("fs")
    private val shellKey = ServiceKey<FakeShell>("shell")

    // ── ServiceRegistry ─────────────────────────────────────────────────

    @Test
    fun `同名重复 provide 抛异常`() {
        val reg = ServiceRegistry()
        reg.provide(fsKey, FsImpl())

        // 即使换成另一个键对象、只要名字相同也算重复 —— 注册表按 name 判重（见 ServiceKey 类注释）。
        val sameNameAnotherKey = ServiceKey<FakeFs>("fs")
        val thrown = runCatching { reg.provide(sameNameAnotherKey, FsImpl()) }.exceptionOrNull()

        assertTrue("重复 provide 必须抛 IllegalStateException，实际: $thrown", thrown is IllegalStateException)
        assertTrue(
            "异常消息里要带服务名，否则真机上不知道是哪个服务撞了: ${thrown?.message}",
            thrown?.message?.contains("fs") == true,
        )
        // 第二个提供方失败后，第一个实现必须原样留着（不能被写坏或摘掉）。
        assertTrue(reg.isProvided(fsKey))
    }

    @Test
    fun `get 未提供返回 null 而不是抛`() {
        val reg = ServiceRegistry()
        // 这一步是整条「缺服务不炸进程」策略的根（reflect.d.ts：返回 undefined，不抛）。
        assertNull(reg.get(fsKey))
        assertFalse(reg.isProvided(fsKey))
        assertTrue(reg.providedNames().isEmpty())
        assertEquals(0, reg.size)
    }

    @Test
    fun `provide 进去的实现 get 回来是同一个对象`() {
        val reg = ServiceRegistry()
        val impl = FsImpl()
        reg.provide(fsKey, impl)
        assertSame(impl, reg.get(fsKey))
        // 另一个服务必须仍然读不到：注册不是「表里有什么就返回什么」。
        assertNull(reg.get(shellKey))
        assertEquals(listOf("fs"), reg.providedNames())
    }

    @Test
    fun `两个服务可以同时存在`() {
        val reg = ServiceRegistry()
        reg.provide(fsKey, FsImpl())
        reg.provide(shellKey, ShellImpl())
        assertTrue(reg.get(fsKey) is FakeFs)
        assertTrue(reg.get(shellKey) is FakeShell)
        assertEquals(listOf("fs", "shell"), reg.providedNames())
    }

    @Test
    fun `provide 返回的 disposer 撤销后 get 回到 null`() {
        val reg = ServiceRegistry()
        val dispose = reg.provide(fsKey, FsImpl())
        assertTrue(reg.isProvided(fsKey))

        dispose()
        assertNull(reg.get(fsKey))
        assertEquals(0, reg.size)

        // 撤销是幂等的：卸载路径常有「正常卸载」与「异常兜底」两条，都会调它。
        dispose()
        assertNull(reg.get(fsKey))
    }

    @Test
    fun `撤销后同一个名字可以重新 provide`() {
        val reg = ServiceRegistry()
        val first = reg.provide(fsKey, FsImpl())
        first()
        // 这是插件「卸载旧的 → 装载新的」的正常路径，若这里抛错，热重载永远做不成。
        reg.provide(fsKey, FsImpl())
        assertTrue(reg.isProvided(fsKey))
    }

    @Test
    fun `过期的 disposer 不会误删后来注册的同名实现`() {
        val reg = ServiceRegistry()
        val first = reg.provide(fsKey, FsImpl())
        first()
        val second = reg.provide(fsKey, FsImpl())

        // 注销按「名字 + 值」删。若按名字删，早已过期的 first 再跑一次就会把 second 摘掉，
        // 表现为「插件还在跑，但它提供的服务凭空消失」。
        first()
        assertTrue("过期的 disposer 不能摘掉新实现", reg.isProvided(fsKey))
        second()
        assertFalse(reg.isProvided(fsKey))
    }

    @Test
    fun `空名字的键被拒绝`() {
        val reg = ServiceRegistry()
        val thrown = runCatching { reg.provide(ServiceKey<FakeFs>("  "), FsImpl()) }.exceptionOrNull()
        assertTrue("空名字必须硬失败，实际: $thrown", thrown is IllegalArgumentException)
    }

    // ── ServiceKey ──────────────────────────────────────────────────────

    @Test
    fun `键打印成服务名而不是类名加哈希`() {
        // 异常消息里能直接看到名字，是「哪个服务撞了」可读的前提。
        assertEquals("fs", fsKey.toString())
        assertEquals("fs", "${fsKey}")
    }

    // ── DisposableBag ───────────────────────────────────────────────────

    @Test
    fun `release 逆序执行`() {
        val bag = DisposableBag("test")
        val order = ArrayList<String>()
        bag.add { order.add("first") }
        bag.add { order.add("second") }
        bag.add { order.add("third") }
        assertEquals(3, bag.size)

        bag.release()

        // 后登记的先释放：先拆消费者、再拆它依赖的 provider（见 DisposableBag 类注释）。
        assertEquals(listOf("third", "second", "first"), order)
        assertTrue(bag.isEmpty())
        assertEquals(0, bag.size)
    }

    @Test
    fun `单个 disposer 抛异常后其余仍然执行`() {
        val bag = DisposableBag("test")
        val order = ArrayList<String>()
        bag.add { order.add("first") }
        bag.add {
            order.add("boom")
            throw IllegalStateException("模拟释放失败")
        }
        bag.add { order.add("third") }

        val thrown = runCatching { bag.release() }.exceptionOrNull()

        // 关键：三个都跑到了，且顺序仍是逆序 —— 一个失败不能拦住其余（否则内存泄漏 + 注册项残留）。
        assertEquals(listOf("third", "boom", "first"), order)
        // 失败要被报出来（聚合异常），否则卸载失败会彻底静默。
        assertTrue("应有聚合异常，实际: $thrown", thrown is IllegalStateException)
        assertTrue("聚合异常应保留原始异常", thrown?.cause is IllegalStateException)
        // 就算抛了异常，bag 也必须已经清空 —— 否则重复 release 会把成功的那几个再跑一遍。
        assertTrue(bag.isEmpty())
    }

    @Test
    fun `多个 disposer 失败时全部尝试并挂 suppressed`() {
        val bag = DisposableBag("test")
        val ran = ArrayList<String>()
        bag.add { ran.add("a"); throw IllegalStateException("a") }
        bag.add { ran.add("b"); throw IllegalStateException("b") }

        val thrown = runCatching { bag.release() }.exceptionOrNull()
        assertEquals(listOf("b", "a"), ran)
        assertEquals("两个失败都要留下证据", 1, thrown?.suppressed?.size ?: -1)
    }

    @Test
    fun `重复 release 是 no-op`() {
        val bag = DisposableBag("test")
        var count = 0
        bag.add { count++ }
        bag.release()
        bag.release()
        assertEquals("第二次释放不能把已验证执行过的 disposer 再跑一遍", 1, count)
    }

    @Test
    fun `释放后再 add 抛异常`() {
        val bag = DisposableBag("test")
        bag.release()
        val thrown = runCatching { bag.add { } }.exceptionOrNull()
        assertTrue(
            "释放后 add 必须硬失败（对齐 dsh 的 INACTIVE_EFFECT）：静默接受等于静默泄漏，实际: $thrown",
            thrown is IllegalStateException,
        )
    }

    @Test
    fun `空 bag 释放不抛`() {
        val bag = DisposableBag("test")
        assertTrue(bag.isEmpty())
        bag.release()
        assertTrue(bag.isEmpty())
    }

    @Test
    fun `disposer 内部可以再释放另一个 bag`() {
        // 释放前先把待释放队列摘空，所以 disposer 里回头碰 bag 不会看到半释放状态。
        val outer = DisposableBag("outer")
        val inner = DisposableBag("inner")
        val order = ArrayList<String>()
        inner.add { order.add("inner") }
        outer.add { order.add("outer") }
        outer.add { inner.release() }

        outer.release()
        assertEquals(listOf("inner", "outer"), order)
        assertTrue(outer.isEmpty())
        assertTrue(inner.isEmpty())
    }

    // ── 两者配合：注册表 + bag 的典型用法 ───────────────────────────────

    // ── replace：热切换的唯一原子入口 ─────────────────────────────────

    @Test
    fun `replace 换掉已有实现且不抛重复`() {
        val reg = ServiceRegistry()
        val first = FsImpl()
        val second = FsImpl()
        reg.provide(fsKey, first)

        // provide 会撞同名硬失败，而「同一个持有者换自己的实现」是合法操作，必须走得通。
        reg.replace(fsKey, second)
        assertSame("replace 之后读到的必须是新实现", second, reg.get(fsKey))
        assertEquals("replace 是覆盖，不是新增注册", 1, reg.size)
        assertFalse(reg.isProvided(shellKey))
    }

    @Test
    fun `replace 一个没提供的名字等价于 provide`() {
        val reg = ServiceRegistry()
        val impl = FsImpl()
        reg.replace(fsKey, impl)
        assertSame("没有旧值时 replace 不该因为「没得换」而失败", impl, reg.get(fsKey))
    }

    @Test
    fun `replace 之后旧 disposer 不会误删新实现`() {
        val reg = ServiceRegistry()
        val disposeFirst = reg.provide(fsKey, FsImpl())
        val second = FsImpl()
        reg.replace(fsKey, second)

        // 这是热切换最典型的翻车点：旧持有者卸载时跑它那份（早已过期的）disposer，
        // 若按名字删就会把刚注册的新实现一起摘掉 —— 表现为「切完之后服务凭空消失」。
        disposeFirst()
        assertSame(second, reg.get(fsKey))
    }

    @Test
    fun `并发 replace 同一名字不会出现谁被顶成重复异常`() {
        val reg = ServiceRegistry()
        val threads = 8
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        try {
            for (i in 0 until threads) {
                pool.submit {
                    try {
                        repeat(50) { reg.replace(fsKey, FsImpl()) }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertEquals("并发热切换不该有任何一个撞「已被提供」：${errors.firstOrNull()}", 0, errors.size)
        assertTrue("最终必须留着一个实现", reg.isProvided(fsKey))
    }

    @Test
    fun `isProvided 接受星投影键`() {
        // 组合根完整性校验拿的是 `List<ServiceKey<*>>`，星投影键回填不了 T，
        // 所以 isProvided 必须能吃 ServiceKey<*>（否则调用点只能写骗过编译器的强转）。
        val reg = ServiceRegistry()
        reg.provide(fsKey, FsImpl())
        val keys: List<ServiceKey<*>> = listOf(fsKey, shellKey)
        assertEquals(listOf(true, false), keys.map { reg.isProvided(it) })
    }

    @Test
    fun `provide 的 disposer 塞进 bag 后一次释放全部撤销`() {
        val reg = ServiceRegistry()
        val bag = DisposableBag("plugin-test")
        bag.add(reg.provide(fsKey, FsImpl()))
        bag.add(reg.provide(shellKey, ShellImpl()))
        assertEquals(2, reg.size)

        bag.release()
        // 这就是「谁提供谁负责撤销」：插件卸载只需一句 release()，不用记得每个服务。
        assertEquals(0, reg.size)
        assertNull(reg.get(fsKey))
    }
}
