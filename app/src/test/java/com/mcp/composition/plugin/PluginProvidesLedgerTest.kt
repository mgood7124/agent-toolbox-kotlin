package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * provides 编排器的**账本归属**契约。
 *
 * 这里锁的不是 RPC 细节（那些在 PluginProvidesTest 里），而是「谁持有撤销句柄」。
 * 早先它是实例字段：`activate` 一进来先 `undo = null`，于是两个插件先后启用时
 * 第二个把第一个的句柄冲掉 —— 第一个插件的后端再也撤不回来。
 * 现场症状是「插件已禁用，文件工具还指着它的沙箱目录」。
 *
 * 用源码契约测试是刻意的：真实激活要起 PRoot 解释器，单测跑不动；
 * 而这条不变量是**结构性质**（局部变量 vs 实例字段），读源码正好能锁。
 */
class PluginProvidesLedgerTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun registrar(): String {
        val t = read("app/src/main/java/com/mcp/composition/plugin/PluginProvides.kt")
        return t.substringAfter("class PluginProvidesRegistrar(")
    }

    @Test
    fun `撤销句柄必须是局部变量而不是实例字段`() {
        val body = registrar()
        // 实例字段 = 所有插件共用一份，后启用的会冲掉先启用的。
        assertTrue(
            "不应再有实例级 undo 字段（多个插件会互相覆盖）",
            !body.contains("private var undo"),
        )
        assertTrue("应按插件各自持有局部 undos", body.contains("val undos = ArrayList"))
    }

    @Test
    fun `中途失败必须回滚已装上的后端`() {
        // 「激活失败却留下副作用」比「激活失败」难查得多：
        // 插件列表显示失败，文件工具却已经被它接管。
        val body = registrar()
        assertTrue("失败回滚缺位", body.contains("catch (e: Exception) {") && body.contains("undos.reversed()"))
    }

    @Test
    fun `撤销必须逆序且每个动作互不牵连`() {
        val body = registrar()
        val undoBlock = body.substringAfter("val undo: () -> Unit = {").substringBefore("}")
        assertTrue("撤销要逆序（与 DisposableBag 语义一致）", undoBlock.contains("undos.reversed()"))
        assertTrue("单个撤销失败不能拦住其余", undoBlock.contains("runCatching"))
    }

    @Test
    fun `同一个编排器不得被并发重入`() {
        val body = registrar()
        assertTrue("缺少重入防护", body.contains("compareAndSet(false, true)"))
        assertTrue("重入必须显式失败，不能静默串台", body.contains("PluginLoadState.FAILED"))
    }

    @Test
    fun `插件管理器按插件分桶持有编排器`() {
        val pm = read("app/src/main/java/com/mcp/composition/plugin/PluginManager.kt")
        assertTrue("不应共用单个编排器实例", !pm.contains("private val providesRegistrar = "))
        assertTrue("应按插件 id 分桶", pm.contains("providesRegistrars"))
        assertTrue("激活时必须取该插件自己的那一份", pm.contains("providesRegistrarFor(id).activate("))
    }
}
