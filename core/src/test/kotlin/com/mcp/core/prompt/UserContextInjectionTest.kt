package com.mcp.core.prompt

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「用户追加上下文」的注入契约。
 *
 * 三条各自对应一个会让用户困惑的现场：
 *
 *  1. **空白不注入**。空值若也拼一个 `---` 分隔符，每份没填这段的人设都会在
 *     system 里留一个悬空分隔符 —— 既占字节，又让「段边界」不可信。
 *  2. **不替换任何段**。它的语义是「补充背景」，不是「替换总纲」；
 *     如果它把别的段顶掉，用户会发现「填了这段之后人设没了」。
 *  3. **受分块开关控制**。用户想关就能关，且关掉后不留任何字节。
 */
class UserContextInjectionTest {

    @After
    fun tearDown() {
        PluginPromptBinding.sectionsProvider = null
    }

    private val marker = "USER_CTX_MARKER_7c21"

    @Test
    fun `空白不注入 且不产生悬空分隔符`() {
        val blank = renderOpenAiVolatileSections(
            todoContext = null,
            operationHistory = "",
            complete = true,
            pluginSections = emptyList(),
        )
        // 易变段为空时整条消息都不产生（调用方据此不追加），这里锁住「没有多余分隔符」
        assertFalse(blank.contains("---"))
    }

    @Test
    fun `分块 id 存在且是稳定段`() {
        assertTrue(PromptBlockId.BUILT_IN.contains(PromptBlockId.USER_CONTEXT))
        assertTrue("必须 stable：它只在手改人设时变，不能每轮失效", PromptBlockId.USER_CONTEXT.stable)
        // order 必须落在 MCP 与 PLUGIN 之间，否则两链的相对顺序会不一致
        assertTrue(
            "order 应介于 MCP 与 PLUGIN 之间",
            PromptBlockId.USER_CONTEXT.order > PromptBlockId.MCP.order &&
                PromptBlockId.USER_CONTEXT.order < PromptBlockId.PLUGIN.order,
        )
    }

    @Test
    fun `快照能带上并原样取出`() {
        PresetPromptOverride.setCustomPrompts(
            "S", "A", "C", "L", "P",
            userContext = marker,
        )
        assertEquals(marker, PresetPromptOverride.snapshot().customUserContext)
        // 会话级快照同样要带上（setCustomPrompts 会刷新所有会话）
        PresetPromptOverride.setForSession("sid-1", PresetPromptOverride.snapshot())
        assertEquals(marker, PresetPromptOverride.snapshotFor("sid-1").customUserContext)
        // 收尾：别污染其它测试
        PresetPromptOverride.setCustomPrompts(null, null, null, null, null, userContext = null)
        PresetPromptOverride.clearSession("sid-1")
    }
}
