package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **团队协作说明必须走易变段（只追加），不许进稳定 system**（源码契约）。
 *
 * ## 用户的原话
 *
 * 「打开团队模式只做追加，不做稳定段更新，确保缓存命中率」
 *
 * ## 为什么必须钉住
 *
 * 团队开关是**用户随手拨**的开关。团队说明 1193 字，一旦拼进首条 stable system：
 *  - 拨一下开关 → 首条 system 逐字节变化 → 它后面几万 token 的历史前缀整段重算；
 *  - 拨回来 → 再重算一次。
 * 挂易变段时只多一条短 system 消息**追加**在缓冲末尾，前面的 system 与历史**逐字节不动**。
 *
 * 破坏了没有任何功能症状（会话照常能聊、答案照常正确），只是每拨一次开关就在为整段前缀付全价 ——
 * 和易变段的三条不变量一样，只能靠源码断言守。
 */
class TeamPolicyVolatileTest {

    private val bridge: String by lazy { read("src/main/java/com/mcp/ChatBridge.kt") }
    private val composer: String by lazy {
        read("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
    }

    private fun read(rel: String): String {
        val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(6).toList()
        for (base in bases) {
            for (r in listOf(rel, "app/$rel", "../$rel")) {
                val f = File(base, r)
                if (f.isFile) return f.readText().replace("\r\n", "\n")
            }
        }
        error("找不到文件：$rel")
    }

    private fun bodyOf(src: String, signature: String, nextMarker: String): String {
        val start = src.indexOf(signature)
        assertTrue("应能找到 $signature", start >= 0)
        val end = src.indexOf(nextMarker, start + signature.length).takeIf { it > 0 } ?: src.length
        return src.substring(start, end)
    }

    @Test
    fun `团队说明不许拼进稳定 system`() {
        val body = bodyOf(bridge, "private fun buildOpenAISystemContent(sid: String)", "\n    private fun ")
        assertFalse(
            "团队说明被 append 进 buildOpenAISystemContent = 拨开关就重算整段前缀",
            body.contains("append(com.mcp.core.prompt.TEAM_POLICY_TEXT)"),
        )
        // 队友停下处置建议是固定文本（只随后端能力），仍在稳定段。
        assertTrue("SUBAGENT_STOP_GUIDANCE 仍应在稳定 system", body.contains("SUBAGENT_STOP_GUIDANCE"))
    }

    @Test
    fun `团队说明必须是易变段的一个 part`() {
        // 易变段的 part 列表已抽到 collectVolatileParts（buildOpenAIVolatileContent 只做渲染）
        val body = bodyOf(bridge, "private fun collectVolatileParts(sid: String)", "\n    private fun buildOpenAIVolatileContent")
        assertTrue("团队说明必须以 team_policy 段名进易变段", body.contains("VolatilePart(\"team_policy\""))
        assertTrue("开着团队时注入 TEAM_POLICY_TEXT", body.contains("TEAM_POLICY_TEXT"))
        assertTrue("关掉后追加退役说明", body.contains("TEAM_POLICY_OFF_TEXT"))
        assertTrue("易变段只按开关判断，不重建 system", body.contains("isTeamMode(sid)"))
    }

    @Test
    fun `关闭后退役说明只发一次且说明不再适用`() {
        assertTrue("退役说明常量在 core 里定义", composer.contains("val TEAM_POLICY_OFF_TEXT: String"))
        // 必须真的说「不再适用」：模型才会把历史里那句「本次会话开着团队」当作作废。
        assertTrue("要明说不再适用", composer.contains("不再适用"))
    }

    @Test
    fun `稳定前缀塌缩告警不再把团队说明算成稳定段`() {
        val body = bodyOf(bridge, "private fun warnIfStablePrefixCollapsed(", "\n    private fun ")
        assertFalse(
                "团队说明在易变段，不属于稳定段，不许在塌缩段位表里",
                body.contains("\"## 团队协作\" to"),
            )
    }
}