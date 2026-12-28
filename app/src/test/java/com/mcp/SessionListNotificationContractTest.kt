package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 会话列表删除后的 RecyclerView 通知契约（防止 mItemCount 与 rows 行数失配再次闪退）。 */
class SessionListNotificationContractTest {

    private fun src(rel: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (r in listOf(rel, "app/$rel")) {
                val f = File(base, r)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到文件：$rel")
    }

    @Test
    fun `抽屉会话列表外部变更必须先同步行数`() {
        val tabs = src("src/main/java/com/mcp/Tabs.kt")
        val main = src("src/main/java/com/mcp/MainActivity.kt")
        assertTrue("适配器要提供安全的外部通知方法", tabs.contains("internal fun notifyExternalListChanged()"))
        assertTrue("行数变化必须 notifyDataSetChanged", tabs.contains("lastNotifiedCount != fresh.size"))
        assertTrue("抽屉回调必须走安全通知", main.contains("ad.notifyExternalListChanged()"))
    }

    @Test
    fun `删除会话直接改内存列表后立即通知适配器`() {
        val tabs = src("src/main/java/com/mcp/Tabs.kt")
        assertTrue("要有直接改列表后的同步通知函数", tabs.contains("private fun notifySessionListMutation()"))
        assertTrue(
            "删除会话移除列表项后必须立即通知",
            tabs.contains("sessions.removeAll { it.id == session.id }\n                notifySessionListMutation()"),
        )
    }
}
