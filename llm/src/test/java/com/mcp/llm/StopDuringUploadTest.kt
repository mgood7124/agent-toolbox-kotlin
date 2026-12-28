package com.mcp.llm

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「消息发出去了、还没上传完就点停止，停不掉」的回归测试。
 *
 * 请求体是几百 KB 的完整上下文，写入本身就是**阻塞 socket 写**；拿到响应头之后才注册
 * 「取消即断连」，那么「写 body + 等响应头」这两段完全停不下来：Job.cancel() 只把协程标记为
 * cancelled，不会打断阻塞中的线程。用户在这段点停止 → 请求照发、isBusy 迟迟不复位 →
 * 紧接着再发就是「上一条消息尚未完成」。
 *
 * 故钩子必须在 openConnection 建连瞬间、任何阻塞动作之前挂上。
 */
class StopDuringUploadTest {

    private fun src(): String {
        val candidates = listOf(
            File("src/main/kotlin/com/mcp/llm/OpenAIClient.kt"),
            File("../llm/src/main/kotlin/com/mcp/llm/OpenAIClient.kt"),
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到 OpenAIClient.kt（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val client: String by lazy { src() }

    @Test
    fun `取消即断连的钩子挂在建连瞬间`() {
        val openAt = client.indexOf("private fun openConnection(")
        assertTrue("找不到 openConnection", openAt > 0)
        // 以函数末尾的 return conn 为右界（函数体约 7KB，按固定窗口截会漏掉 outputStream 写入）。
        val openEnd = client.indexOf("return conn", openAt)
        assertTrue("找不到 openConnection 的返回", openEnd > openAt)
        val open = client.substring(openAt, openEnd)
        val hookAt = open.indexOf("onCreated?.invoke(conn)")
        assertTrue("openConnection 未在建连后立刻回调 onCreated", hookAt > 0)

        val headerAt = open.indexOf("setRequestProperty")
        // 真正写 socket 的动作抽到了 writeBody()（两条协议共用，避免 JSONObject 反复 toString）。
        // 因此这里断言「钩子早于 writeBody 调用」，并单独确认 writeBody 里确实是阻塞写。
        val writeAt = open.indexOf("writeBody(")
        assertTrue("钩子必须早于写请求体（阻塞 socket 写）", writeAt > 0 && hookAt < writeAt)
        assertTrue("钩子必须早于任何请求头设置", headerAt > 0 && hookAt < headerAt)

        val wbAt = client.indexOf("private fun writeBody(")
        assertTrue("找不到 writeBody", wbAt > 0)
        val wbBody = client.substring(wbAt, minOf(client.length, wbAt + 900))
        assertTrue("writeBody 必须真的往连接里写（阻塞 socket 写）", wbBody.contains("conn.outputStream"))
    }

    @Test
    fun `streamOnce 在建连时就注册断连`() {
        val at = client.indexOf("openConnection(request, currentUrl, useStream) { created ->")
        assertTrue("streamOnce 未通过 onCreated 注册取消钩子", at > 0)
        val window = client.substring(at, minOf(client.length, at + 600))
        assertTrue("钩子里必须断开刚建好的连接", window.contains("created.disconnect()"))
        assertTrue("只在 CancellationException 时断开", window.contains("cause is CancellationException"))
    }

    @Test
    fun `拿到响应头之后不再重复注册钩子`() {
        // 旧实现把钩子放在「拿到 conn 之后」；现在挪到建连瞬间，
        // 若这里还留着旧钩子，就是两份 handler 重复断连（无害但说明改动没搬干净）。
        val afterHeader = client.indexOf("if (conn == null) {")
        assertTrue("找不到响应头之后的收尾段", afterHeader > 0)
        val tail = client.substring(afterHeader, minOf(client.length, afterHeader + 1200))
        assertTrue(
            "响应头之后仍有第二处 invokeOnCompletion 注册（应已前移到建连时刻）",
            !tail.contains("invokeOnCompletion"),
        )
    }
}
