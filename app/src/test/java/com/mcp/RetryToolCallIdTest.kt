package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 网关「格式错误重试」时 tool_call_id 归属的**源码契约测试**。
 *
 * 现场：模型第一版回复格式坏掉（例如参数里写了裸换行），网关判定可重试；
 * 但第一版的 tool_call 已经被运行器写进 `usedToolCallIds`（跨轮持久集合）。
 * 重试成功后模型给出的 id 往往还是 `call_1` —— 撞上就**被迫改名**。
 * 而客户端（LangChain / Vercel AI SDK）是靠 id 把 tool 消息与
 * `assistant.tool_calls` 对上的：改名等于对不上，下一轮直接报 tool_call_id 不存在。
 *
 * 即：**一次重试 = 一次必然的调用对不上**。修法是重试前把作废尝试占用的 id 摘掉。
 * 同 RetryMalformedTest 的做法：app 单测不编译 main 源码，只能用源码断言钉住。
 */
class RetryToolCallIdTest {

    private fun endpointSource(): String {
        val f = File("src/main/java/com/mcp/OpenAICompatEndpoint.kt")
        assertTrue("找不到 OpenAICompatEndpoint.kt", f.exists())
        return f.readText()
    }

    @Test
    fun `重试前摘掉作废尝试占用的 tool_call_id`() {
        val src = endpointSource()
        assertTrue(
            "重试分支必须回收上一版回复占用的 id，否则重试出来的 call_1 会被迫改名",
            src.contains("usedToolCallIds.removeAll(idsFromThisAttempt)")
        )
        // 顺序不能反：先记账再摘除，否则摘完就不知道哪些该还回去了。
        val record = src.indexOf("idsFromDiscardedAttempts.addAll(idsFromThisAttempt)")
        val remove = src.indexOf("usedToolCallIds.removeAll(idsFromThisAttempt)")
        assertTrue("应先记账再摘除", record in 0 until remove)
    }

    @Test
    fun `作废尝试的 id 记录在重试循环内`() {
        val src = endpointSource()
        val loop = src.indexOf("while (attempt <= 3)")
        val record = src.indexOf("idsFromDiscardedAttempts.addAll(idsFromThisAttempt)")
        assertTrue("记账必须发生在重试循环里", loop in 0 until record)
    }

    @Test
    fun `只摘本版新产生的 id，不碰历史 id`() {
        val src = endpointSource()
        // usedToolCallIds 是跨轮集合：整包 addAll 再 removeAll，会在「首轮就重试」时
        // 把历史 id 一起清掉（found == null 没有回填来源），下一轮 tool 消息就对不上调用。
        assertTrue(
            "必须按 attempt 前的快照求差集，只摘本版新增的 id",
            src.contains("val idsFromThisAttempt = usedToolCallIds - idsBeforeAttempt") &&
                src.contains("var idsBeforeAttempt: Set<String> = usedToolCallIds.toSet()")
        )
        assertTrue(
            "不得再整包摘除跨轮集合",
            !src.contains("addAll(usedToolCallIds)") &&
                !src.contains("removeAll(idsFromDiscardedAttempts)")
        )
    }

    @Test
    fun `重试回喂必须带上参数契约错误`() {
        val src = endpointSource()
        // 只说「格式不合法」时模型会去改标签写法，而真正要改的是参数内容。
        assertTrue(
            "重试提示应点名到具体参数",
            src.contains("参数不符合工具声明：") && src.contains("lastArgIssues.joinToString")
        )
        assertTrue(
            "参数类失败时措辞不能再说「无法解析出任何调用」",
            src.contains("你上一轮输出的工具调用参数不符合工具声明")
        )
    }
}
