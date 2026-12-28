package com.mcp.compaction

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 无状态缓冲重建的「显式分支优先」契约。
 *
 * 真机复现：前端切换选中分支（leaf=605）后，排队消息出队又走了一遍 seed，
 * 检查点还原按「历史链长度 − retained」重算切点，把链换回末尾那条支 ——
 * 请求里于是同时出现旧支正文与新支提问，日志表现为「分支链未包含最新提问」
 * 紧跟在「切换选中分支」后面。
 *
 * 没有 Robolectric 时用源码断言守住这条不变量：谁把 activeLeafId 的判据删掉，这里就红。
 */
class BranchSeedGuardTest {

    private fun bridge(): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(4).toList()
        val relatives = listOf("src/main/java/com/mcp/ChatBridge.kt", "app/src/main/java/com/mcp/ChatBridge.kt")
        for (base in bases) for (r in relatives) {
            val f = File(base, r)
            if (f.isFile) return f.readText()
        }
        error("找不到 ChatBridge.kt")
    }

    private fun seedFn(src: String): String {
        val start = src.indexOf("private fun seedOpenAIMessages(")
        assertTrue("seedOpenAIMessages 必须存在", start >= 0)
        val end = src.indexOf("// 记下「这份缓冲配的是哪套工具」", start)
        assertTrue("seed 函数的结束标记变了，请同步本测试", end > start)
        return src.substring(start, end)
    }

    @Test
    fun `显式选过分支时，检查点还原不得覆盖分支链`() {
        val fn = seedFn(bridge())
        assertTrue(
            "seed 必须识别「用户显式选了分支」",
            fn.contains("explicitLeaf")
        )
        assertTrue(
            "检查点还原必须以叶子在链上为前提",
            fn.contains("leafOnChain")
        )
        assertTrue(
            "切点计算要受 leafOnChain 守卫",
            fn.contains("if (leafOnChain && summary.isNotBlank()")
        )
    }

    @Test
    fun `越界补链仍然保留，作为无显式分支时的兜底`() {
        val fn = seedFn(bridge())
        assertTrue(
            "末条 user 不在链上时仍要补到链尾（否则模型答上一句）",
            fn.contains("分支链未包含最新提问")
        )
    }
}
