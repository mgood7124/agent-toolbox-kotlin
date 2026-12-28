package com.mcp.ptc

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 出站 input 不许为空（源码契约测试）。
 *
 * 现场：`HTTP 400 input: at least one message is required`。
 * 成因是「作废条目摘除」把整份历史都筛掉了（整段历史被判作废 / 首轮就重试），
 * input 变成空数组 —— 上游对空 input 没有兜底，直接 400，会话当场卡死。
 *
 * 与 RetryToolCallIdTest 同样的做法：app 单测不编译 main 源码，只能靠源码断言钉住。
 * 另外 llm 模块无法在 app 单测里直接构造（JSONObject 依赖 android 桩），
 * 所以这里只断言「兜底分支存在且位置正确」。
 */
class EmptyInputGuardTest {

    private fun responsesSource(): String {
        val f = File("../llm/src/main/kotlin/com/mcp/llm/ResponsesApi.kt")
        assertTrue("找不到 ResponsesApi.kt（工作目录应为 app/）", f.exists())
        return f.readText()
    }

    @Test
    fun `input 被摘空后必须补占位条目`() {
        val src = responsesSource()
        assertTrue(
            "摘空后必须兜底，否则上游回 400 input: at least one message is required",
            src.contains("if (filtered.isEmpty())") && src.contains("EMPTY_INPUT_PLACEHOLDER")
        )
    }

    @Test
    fun `兜底发生在配对修复之前`() {
        val src = responsesSource()
        // 顺序：先摘作废 → 空则兜底 → 再算孤儿/上提。
        // 若兜底写在最后，孤儿补 output 的逻辑仍会作用在空列表上，等于白跑。
        val filter = src.indexOf("val filtered = items.filter")
        val guard = src.indexOf("if (filtered.isEmpty())")
        val orphan = src.indexOf("val orphanCalls = callIndices.filter")
        assertTrue("兜底应在过滤之后、配对修复之前", filter in 0 until guard && guard in 0 until orphan)
    }

    @Test
    fun `占位正文要能阻止模型展开回答`() {
        val src = responsesSource()
        assertTrue("占位正文必须写明不要回应", src.contains("不要回应本条"))
    }
}
