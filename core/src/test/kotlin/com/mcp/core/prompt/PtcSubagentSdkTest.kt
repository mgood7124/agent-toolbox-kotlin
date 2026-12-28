package com.mcp.core.prompt

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 子 Agent 的 PTC 提示词必须**含**主链路的「程序内工具 SDK」段。
 *
 * 这是一条真事故：SDK 段缺席时，子 Agent 完全不知道 run_code 的 javascript 是
 * Rhino 同步执行，于是按 Node 习惯写 `const r = await tools.run_bash(...)`，
 * 被判「identifier is a reserved word: await」，连撞两次才改对。
 *
 * 第一条断言是源码级的：子 Agent 的系统提示词在 AgentOrchestrator 里现拼，没有可单测的
 * 函数入口；但它必须显式引用 PtcRequestContext 的 sdkSection——哪天有人图省事改回手写文案，
 * 这条立刻红。第二条断言落在真正的事实源上（renderToolsSdk 自己产出的文本）。
 */
class PtcSubagentSdkTest {

    private fun orchestratorSource(): String {
        val here = File(".").absolutePath
        val candidates = listOf(
            File(here, "app/src/main/java/com/mcp/agent/AgentOrchestrator.kt"),
            File(here, "../app/src/main/java/com/mcp/agent/AgentOrchestrator.kt"),
        )
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("找不到 AgentOrchestrator.kt（cwd=$here）")
    }

    @Test
    fun `子 Agent 的 PTC 段必须接主链路的 sdkSection`() {
        val text = orchestratorSource()
        assertTrue(
            "子 Agent 应取 PtcRequestContext.sdkSection，而不是自己再写一份 PTC 说明",
            text.contains("it.sdkSection"),
        )
        assertTrue(
            "应通过 ptcRequestContext 取（单一事实源），不能自己拼",
            text.contains("ptcRequestContext("),
        )
    }

    /**
     * SDK 段必须落在**后端分支之外**——两个后端都要拿到它。
     *
     * 这条真事故：SDK 段曾只挂在 DeepSeek 的 `else` 分支里，OpenAI 分支整段缺席。
     * OpenAI 走原生 function calling 的子 Agent 因此不知道 await 是保留字，
     * 按 Node 习惯写 `const r = await tools.write_file(...)`，被 Rhino 拒为
     * 「identifier is a reserved word: await」，连撞 4 次 run_code 才改对。
     *
     * ⚠️ 前一条断言只检查「源码里出现过 it.sdkSection」——它**测的是文本不是位置**，
     * 所以 bug 存在时测试照样绿。这里改成测位置。
     */
    @Test
    fun `SDK 段必须注入在后端分支之外`() {
        val lines = orchestratorSource().lines()
        // 后端分叉的那行、以及 else 分支闭合的那行
        val forkIdx = lines.indexOfFirst { it.contains("if (backend == BackendType.OPENAI)") }
        require(forkIdx > 0) { "没找到后端分叉点，AgentOrchestrator 结构变了？" }
        val sdkIdx = lines.indexOfFirst { it.contains("it.sdkSection") }
        require(sdkIdx > 0) { "没找到 sdkSection 注入点" }
        // else 分支的闭合：分叉点之后第一行「整行只有一个右花括号」。
        // 该分支内已只剩 append 语句（PTC 那段已被提到分支外），故首个独立 "}" 即为闭合。
        val closeIdx = lines.indexOfFirstFrom(forkIdx) { it.trim() == "}" }
        require(closeIdx > 0) { "没找到后端分支的闭合行" }
        assertTrue(
            "SDK 段必须排在后端分支闭合之后（当前 sdkIdx=$sdkIdx closeIdx=$closeIdx forkIdx=$forkIdx）——" +
                "挂在分支里等于只有 DeepSeek 能看到，OpenAI 子 Agent 会重犯 await 保留字错误",
            sdkIdx > closeIdx,
        )
    }

    private fun List<String>.indexOfFirstFrom(start: Int, pred: (String) -> Boolean): Int {
        for (i in start until size) if (pred(this[i])) return i
        return -1
    }

    @Test
    fun `sdkSection 里必须写明 javascript 不支持 await`() {
        val sdk = renderToolsSdk(emptyList())
        assertTrue("SDK 段必须明说不要写 await", sdk.contains("不要写 await"))
    }
}
