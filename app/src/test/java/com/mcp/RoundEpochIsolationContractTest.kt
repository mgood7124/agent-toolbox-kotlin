package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 轮次隔离契约：同一会话里「停止旧流 → 立刻开启新一轮」时，旧流的迟到事件不能
 * 拿新一轮的台账继续收尾/续聊（真机症状：一次发送出现两个后台任务、两段重复回答）。
 */
class RoundEpochIsolationContractTest {

    private fun bridge(): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
        for (base in bases) {
            for (rel in listOf(
                "src/main/java/com/mcp/ChatBridge.kt",
                "app/src/main/java/com/mcp/ChatBridge.kt",
            )) {
                val f = File(base, rel)
                if (f.isFile) return f.readText()
            }
        }
        error("找不到 ChatBridge.kt")
    }

    @Test
    fun `旧轮流在事件分发前被整段丢弃`() {
        val src = bridge()
        val collect = src.substringAfter("stream.collect { event ->")
        assertTrue(
            "事件分发前必须校验轮次代号，旧流的思考/正文/工具调用/Done 都不能作用于新一轮",
            collect.take(700).contains("if (st.roundEpoch != myEpoch)"),
        )
        assertTrue(
            "Done 回调必须携带本流轮次代号",
            src.contains("onDone: suspend (MessageEvent.Done, Long) -> Unit"),
        )
        assertTrue("Done 回调要传 myEpoch 而不是让 handleDone 读当前状态", src.contains("onDone(event, myEpoch)"))
    }

    @Test
    fun `handleDone 按轮次代号拒绝旧轮收尾与续聊`() {
        val src = bridge()
        val done = src.substringAfter("private suspend fun handleDone(")
        assertTrue("handleDone 入口先校验轮次代号", done.take(700).contains("st.roundEpoch != myEpoch"))
        assertTrue(
            "await 工具结果后若已换代，丢弃结果且不碰新一轮状态",
            done.take(7500).contains("handleDone 续聊前轮次已被取代"),
        )
    }

    @Test
    fun `三路续聊绑定轮次并显式占用 busy`() {
        val src = bridge()
        for (fn in listOf("continueOpenAI(", "sendToolResultBatch(", "continueWebAutomation(")) {
            val block = src.substringAfter("private suspend fun $fn")
            assertTrue("$fn 入口要校验轮次代号", block.take(600).contains("st.roundEpoch != myEpoch"))
            assertTrue("$fn 起流要携带本流轮次代号", block.take(20000).contains("roundEpoch = myEpoch"))
        }
        val cont = src.substringAfter("private suspend fun continueOpenAI(").take(1800)
        assertTrue("continueOpenAI 必须显式占住会话 busy", cont.contains("st.isBusy = true"))
    }
}
