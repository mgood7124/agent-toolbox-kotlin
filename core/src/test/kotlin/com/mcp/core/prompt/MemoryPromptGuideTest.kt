package com.mcp.core.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 记忆**使用规范**的契约。
 *
 * 为什么需要这份规范：记忆系统上线时，提示词里只有「以下是索引行，需要时用 mind_search」，
 * 没说「什么该记、什么时候记、什么时候该查」。结果是模型只在被用户明确要求时才写，
 * 平时既不记也不查 —— 记忆库对使用者的价值等于零。
 *
 * 这里锁四件事：
 *  1. 规范必须覆盖「该记 / 不该记 / 怎么写 / 何时查」四类判据（少一类，模型就会回到
 *     「你说记我才记」的旧行为）；
 *  2. **空库也要注入规范** —— 第一次写入发生在库还空着的时候，这是本改动最容易被
 *     后人「优化」掉的一条（把空库当无内容直接 return）；
 *  3. 索引永远排在规范之后（DeepSeek 链共处一段，顺序决定模型读到的语境）；
 *  4. 两条组包链都真的接上了它（源码断言，compose* 需要 Context，JVM 测试起不来）。
 */
class MemoryPromptGuideTest {

    @Test
    fun `规范覆盖该记_不该记_怎么写_何时查`() {
        val t = MemoryPromptGuide.TEXT
        for (kw in listOf("值得记的", "不要记的", "怎么写", "什么时候查", "先查再问")) {
            assertTrue("规范缺少「$kw」这一类判据：\n$t", t.contains(kw))
        }
        // 工具名写错等于教模型调一个不存在的工具（unknown tool），必须逐个在规范里点明。
        for (tool in listOf("mind_save", "mind_search", "mind_get", "mind_list", "mind_forget")) {
            assertTrue("规范未提到工具 $tool", t.contains(tool))
        }
    }

    @Test
    fun `空库也返回规范并说明可以开始记`() {
        val s = MemoryPromptGuide.withIndex("")
        assertTrue("空库必须仍然给出规范（否则永远不会有第一条记忆）：\n$s", s.contains("值得记的"))
        assertTrue("空库应点明「可以现在开始记」", s.contains("记忆库目前是空的"))
        assertFalse("空库不该出现索引标题", s.contains("## 长期记忆（索引）"))
    }

    @Test
    fun `索引排在规范之后`() {
        val s = MemoryPromptGuide.withIndex("m_1 · 沟通偏好 [表达] — 称呼用「你」")
        assertTrue("规范应在最前面", s.startsWith("## 长期记忆：记什么"))
        val guideAt = s.indexOf("什么时候查")
        val idxAt = s.indexOf("## 长期记忆（索引）")
        assertTrue("找不到索引标题：\n$s", idxAt > 0)
        assertTrue("索引必须排在规范之后（先讲怎么用，再给目录）", idxAt > guideAt)
        assertTrue("索引行应原样保留", s.contains("m_1 · 沟通偏好 [表达] — 称呼用「你」"))
    }

    @Test
    fun `索引段空库返回空串`() {
        // OpenAI 链的易变段靠「空串 = 不追加消息」保证前缀缓存；这里不能退化成规范。
        assertEquals("", MemoryPromptGuide.indexSection(""))
        assertEquals("", MemoryPromptGuide.indexSection("  \n\t "))
    }

    @Test
    fun `索引段有内容时带标题与取全文提示`() {
        val s = MemoryPromptGuide.indexSection("m_2 · 构建命令 [gradle] — ./gradlew assembleDebug")
        assertTrue(s.startsWith("## 长期记忆（索引）"))
        assertTrue("需要提醒用 mind_get 取全文（凭摘要推断容易答错）", s.contains("mind_get"))
        assertTrue(s.contains("m_2 · 构建命令"))
    }

    @Test
    fun `两条组包链都接上了规范（源码契约）`() {
        // composeDeepSeek / composeOpenAiSystemContent 都要 Android Context，core 的 JVM 单测
        // 起不来；但「有没有接上」是本改动唯一会静默失效的点（规范写好了、没人调用），
        // 所以退一步用源码断言守住。工作目录可能是 core/ 也可能是仓库根，两处都试。
        val src = listOf(
            "src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt",
        ).map(::File).firstOrNull { it.exists() }?.readText()
            ?: error("找不到 SystemPromptComposer.kt")

        val deepSeekBody = functionBody(src, "private fun memorySectionText(")
        assertTrue(
            "DeepSeek 身份段应使用 PromptGuide.withIndex（规范 + 索引），实际：\n$deepSeekBody",
            deepSeekBody.contains("MemoryPromptGuide.withIndex(")
        )

        val openAiBody = functionBody(src, "fun composeOpenAiSystemContent(")
        assertTrue(
            "OpenAI 链的 system 必须注入 MemoryPromptGuide.TEXT（库为空时也要有规范）",
            openAiBody.contains("MemoryPromptGuide.TEXT")
        )
        assertTrue(
            "OpenAI 链的规范段应受 MEMORY 分块开关控制",
            openAiBody.contains("blocks.isEnabled(PromptBlockId.MEMORY)")
        )
    }

    /** 从声明处截到下一个顶层/成员声明前（够用即可，不是完整解析器）。 */
    private fun functionBody(src: String, marker: String): String {
        val start = src.indexOf(marker)
        assertTrue("找不到声明：$marker", start >= 0)
        val end = listOf("\n    private fun ", "\n    fun ", "\n}")
            .map { src.indexOf(it, start + marker.length) }
            .filter { it > 0 }
            .minOrNull() ?: src.length
        return src.substring(start, end)
    }
}
