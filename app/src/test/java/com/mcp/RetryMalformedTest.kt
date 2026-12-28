package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 网关「格式错误重试」的**源码契约测试**。
 *
 * 为什么不直接调 shouldRetryMalformed：app 模块的单测不编译 main 源码
 * （同 RootCommandAuthTest 的做法），internal 符号在这里不可见。
 * 重试链路又横跨网络与 Context，真跑需要设备与上游凭据。
 * 于是用源码断言把「重试必须在、且边界不能被改宽」钉死：
 * 这段逻辑此前把 502 直接甩给客户端，模型连改正的机会都没有。
 */
class RetryMalformedTest {

    private fun endpointSource(): String {
        val f = File("src/main/java/com/mcp/OpenAICompatEndpoint.kt")
        assertTrue("找不到 OpenAICompatEndpoint.kt（工作目录应为本模块根）", f.exists())
        return f.readText()
    }

    @Test
    fun `重试循环存在且上限为 3`() {
        val src = endpointSource()
        // 上限 3 次重试 = 4 轮（attempt 0..3），循环写作 attempt <= 3
        assertTrue("应有 attempt <= 3 的重试循环", src.contains("while (attempt <= 3)"))
        assertTrue("重试后应重置累积状态", src.contains("acc.reset()"))
    }

    @Test
    fun `重试提示作为 user 消息追加 而非新建对话`() {
        val src = endpointSource()
        assertTrue("重试提示应拼进原 plan", src.contains("plan.copy(userText = plan.userText + hint)"))
    }

    @Test
    fun `重试时用上一轮锚点 避免上游建兄弟分支`() {
        val src = endpointSource()
        assertTrue(
            "重试应改用 lastOutcome 的 anchor",
            src.contains("lastOutcome?.anchorMessageId"),
        )
    }

    @Test
    fun `判据覆盖五种不该重试的情形`() {
        val src = endpointSource()
        // 判据函数的各条 return false 各自对应一个坑
        assertTrue(src.contains("if (malformedCount <= 0 && parseErrorCount <= 0 &&"))
        assertTrue(src.contains("syntaxIssueCount <= 0 && argIssueCount <= 0"))
        // 有可用调用时，只有存在语法问题才继续重试（解析成功 ≠ 格式正确）
        assertTrue(src.contains("if (hasToolCalls && syntaxIssueCount <= 0 && argIssueCount <= 0) return false"))
        assertTrue(src.contains("if (outcomeError != null) return false"))
        assertTrue(src.contains("if (accumError != null) return false"))
        assertTrue(src.contains("if (started) return false"))
    }

    // 缺参调用必须回喂模型重写，不能原样下发 —— 客户端拿到 missing required property 时
    // 已无法挽回，而这本是网关该拦住的模型输出问题。
    @Test
    fun `实参不符 tools schema 也触发重试`() {
        val src = endpointSource()
        assertTrue("应校验实参", src.contains("val argIssues = validateToolCallArguments("))
        assertTrue("应把违规数传给判据", src.contains("argIssueCount = argIssues.size"))
        assertTrue("判据应含 argIssueCount", src.contains("argIssueCount: Int,"))
        assertTrue("违规应进重试提示", src.contains("lastArgIssues"))
    }

    /**
     * parseError 必须优先于 malformed。
     *
     * 真实现场：模型发的是 JSON 调用（code 值里引号没转义），正文里恰好也含 ｜｜ 字样
     * → malformed 非空 → 抢先走「工具协议格式异常」那条 502，把解析器已算好的
     * 精确错因（第 3 行第 86 列：字符串里的双引号没有转义）整条丢掉。
     * 客户端看到的文案与真实问题完全无关，模型也无从改正。
     */
    @Test
    fun `malformed 分支必须让位于 parseError`() {
        val src = endpointSource()
        assertTrue(
            "malformed 分支应额外要求 parseErrors <= 0",
            src.contains("outcome.malformedProtocol.isNotEmpty() && acc.toolCalls.isEmpty() &&") &&
                src.contains("outcome.parseErrors <= 0"),
        )
    }

    /**
     * 写坏的 JSON 调用不得提前解除 hold。
     *
     * 真实现场（16:49 日志）：parseErrors=1、malformed=0，一次重试都没有，
     * 直接 502。根因是 Done 分支无条件 holdFrames = false 并把正文发出去，
     * started 被置 true → shouldRetryMalformed 的 !started 永远不满足。
     */
    @Test
    fun `写坏的 JSON 调用不解除 hold 以便重试`() {
        val src = endpointSource()
        assertTrue("应识别写坏的 JSON 调用", src.contains("val brokenJsonCall = acc.toolCalls.isEmpty()"))
        assertTrue("不得无条件解除 hold", src.contains("if (!brokenJsonCall) holdFrames = false"))
        assertTrue("正文应一并抑制", src.contains("val bodySuppressed = acc.toolCalls.isNotEmpty() || brokenJsonCall"))
    }

    @Test
    fun `502 文案面向客户端 不再教 DSML 语法`() {
        val src = endpointSource()
        assertTrue(
            "文案应面向客户端",
            src.contains("上游模型返回的工具调用格式异常"),
        )
        assertFalse(
            "不应再向客户端输出 DSML 教学文案",
            src.contains("请严格按此格式重写该调用后重试"),
        )
    }
}
