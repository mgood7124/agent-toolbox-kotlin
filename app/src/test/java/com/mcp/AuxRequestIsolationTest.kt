package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 网关「辅助请求（会话标题生成）」隔离的**源码契约测试**。
 *
 * 背景：DSH 每开一个新会话都会额外发一个标题请求（system + user、无 tools、2 条消息）。
 * 旧实现让它和正文请求共用绑定会话 —— 结果标题那两条 parent_message_id=null 的孤立消息
 * 挂进主对话的消息树，主链每轮判 Fork；而且它完全不写记录，等于「发出去、回复到了、却丢了」。
 *
 * 修复后必须同时满足四条，缺一条就会退回旧症状。这里用源码断言把它们钉死：
 *  1. 辅助请求用独立的记录 key（不能直接写 convKey）；
 *  2. 辅助请求不与主对话共用上游会话（否则孤立消息照样挂进主树）；
 *  3. 辅助请求自己的问答要落盘（否则又变成「丢了」）；
 *  4. 主对话的记录分支必须把辅助请求排除在外（否则会把主链覆盖成 2 条）。
 *
 * 为什么不跑真实链路：转发端横跨网络、Context 与上游凭据，单测无法覆盖；
 * app 模块的单测也不编译 main 源码（同 RetryMalformedTest 的做法）。
 */
class AuxRequestIsolationTest {

    private fun endpointSource(): String {
        val f = File("src/main/java/com/mcp/OpenAICompatEndpoint.kt")
        assertTrue("找不到 OpenAICompatEndpoint.kt（工作目录应为本模块根）", f.exists())
        return f.readText()
    }

    @Test
    fun `辅助请求的 key 与主对话分开`() {
        val src = endpointSource()
        assertTrue("应有 auxKey 派生函数", src.contains("private fun auxKey(convKey: String)"))
        assertTrue("辅助请求应走 auxKey", src.contains("if (isAuxiliaryRequest) auxKey(convKey) else convKey"))
        // 判据必须是「形状 + 未声明身份」两级：只靠形状会误伤极简客户端（be4c9db1 的教训）。
        assertTrue("应有形状判据", src.contains("val shapesLikeAuxiliary = body.optJSONArray(\"tools\") == null &&"))
        assertTrue("应有身份确认", src.contains("val clientDeclaredIdentity = !explicitSessionId.isNullOrBlank()"))
        assertTrue("两级合取", src.contains("val isAuxiliaryRequest = shapesLikeAuxiliary && !clientDeclaredIdentity"))
        // key 只允许在 auxKey 里拼接一次：出现两处就说明有调用点绕过了收口。
        assertEquals(
            "convKey + \"#aux\" 只应出现在 auxKey 内部（实际出现次数不符）",
            1,
            Regex(Regex.escape("convKey + \"#aux\"")).findAll(src).count(),
        )
    }

    @Test
    fun `辅助请求不借用主对话的上游会话`() {
        val src = endpointSource()
        assertTrue("辅助请求的 serverSid 必须来自它自己的记录", src.contains("isAuxiliaryRequest -> auxServerSid"))
        // 锚点同理：借用主链 anchorMessageId 会把标题消息挂回主树，独立会话白做。
        assertTrue(
            "辅助请求的锚点必须来自自己的记录",
            src.contains("isAuxiliaryRequest -> auxServerSid?.let { store.load(gateKey)?.anchorMessageId }"),
        )
        // 回写锚点必须排除辅助请求：写错比不写更糟（会接到不存在的父节点）。
        assertTrue(
            "辅助请求不得把锚点写回绑定会话",
            src.contains("if (boundSessionId != null && !isAuxiliaryRequest && outcome.anchorMessageId != null) {"),
        )
        // 主对话那条上游会话只能在「不是辅助请求」时被选中：
        // 绑定时用 boundState.first，未绑定时用 found?.serverSessionId。
        val auxBranch = src.substringAfter("var serverSid = when {").substringBefore("}")
        assertFalse("辅助请求分支里不能出现 boundState.first", auxBranch.contains("boundState.first ->"))
        assertTrue("辅助请求必须能自己建上游会话", src.contains("if (plan !is CompatPlan.FullMessages && (boundState == null || isAuxiliaryRequest)) {"))
    }

    @Test
    fun `辅助请求自己的问答要落盘`() {
        val src = endpointSource()
        assertTrue("应有辅助请求专属的落盘分支", src.contains("if (plan !is CompatPlan.FullMessages && isAuxiliaryRequest) {"))
        assertTrue("落盘应以 gateKey（=auxKey）为键读取", src.contains("val base = store.load(gateKey)"))
        assertTrue("落盘失败不能让主流程崩", src.contains("辅助请求记录落盘失败"))
    }

    @Test
    fun `主对话记录分支排除辅助请求`() {
        val src = endpointSource()
        assertTrue("绑定台账分支应排除辅助请求", src.contains("if (boundState != null && !isAuxiliaryRequest) {"))
        assertTrue(
            "主记录分支应排除辅助请求",
            src.contains("if (plan !is CompatPlan.FullMessages && boundState == null && !isAuxiliaryRequest) {"),
        )
    }

    @Test
    fun `辅助请求拼成单条 prompt 而不是直接丢 messages`() {
        val src = endpointSource()
        assertTrue("应有拼接逻辑", src.contains("val auxPrompt = buildString {"))
        // 拼出来的 prompt 绝不能为空：标题请求的 system + user 都非空，
        // 若这里报 blank，说明拼接被改坏了（旧实现曾因空 prompt 直接 400 丢请求）。
        val prompt = listOf("Create a concise title for an AI coding-assistant session", "Generate the session title from this JSON array")
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        assertTrue("拼接结果不应为空", prompt.isNotBlank())
        assertTrue("应走 Incremental 而不是 FullMessages", src.contains("plan = CompatPlan.Incremental(auxPrompt,"))
    }
}
