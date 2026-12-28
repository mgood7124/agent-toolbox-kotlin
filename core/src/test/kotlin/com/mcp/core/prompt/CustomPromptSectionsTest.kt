package com.mcp.core.prompt

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义人设 + 极简模式（bare）的提示词判据测试。
 *
 * 这些判据此前散在 SystemPromptComposer 的两条组包链里，且依赖 Android Context；
 * 抽成顶层纯函数后，才能在**没有 Android 运行时、也没有 Robolectric** 的 core JVM
 * 单测里把行为锁住（见 AGENTS.md §7：行为改动补测试）。
 */
class CustomPromptSectionsTest {

    private val sid = "prompt-test-sid"

    @After
    fun tearDown() {
        PresetPromptOverride.reset()
        PresetPromptOverride.setCustomPrompts(null, null, null, null, null)
        PresetPromptOverride.clearSession(sid)
    }

    @Test
    fun `系统提示词优先级 预设覆盖 大于 设置页自定义 大于 assets`() {
        var assetRead = false
        val asset = { assetRead = true; "内置模板" }
        assertEquals("预设", resolveSystemPromptText("预设", "自定义", asset))
        assertFalse("前两级命中时不应读 assets 模板", assetRead)
        assertEquals("自定义", resolveSystemPromptText(null, "自定义", asset))
        assertFalse("自定义命中时也不该读 assets", assetRead)
        assertEquals("内置模板", resolveSystemPromptText(null, null, asset))
        assertTrue(assetRead)
    }

    @Test
    fun `空白文本视为未设置 继续向下回退`() {
        assertEquals("内置模板", resolveSystemPromptText("  ", "  ", { "内置模板" }))
        assertNull(resolveSystemPromptText("  ", "", { null }))
    }

    @Test
    fun `Agent_md 优先级 设置页自定义 大于 assets`() {
        var assetRead = false
        val asset = { assetRead = true; "默认人格" }
        assertEquals("我的人设", resolveAgentSoulText("我的人设", asset))
        assertFalse("自定义命中时不应读 assets", assetRead)
        assertEquals("默认人格", resolveAgentSoulText("", asset))
        assertTrue(assetRead)
    }

    @Test
    fun `bare 预设三段全关 且与 complete restricted ptc 无关`() {
        for (complete in listOf(true, false)) {
            for (restricted in listOf(true, false)) {
                for (ptc in listOf(true, false)) {
                    val f = promptSectionFlags(true, complete, restricted, ptc)
                    assertFalse("complete=$complete restricted=$restricted ptc=$ptc", f.agentSoul)
                    assertFalse(f.skills)
                    assertFalse(f.mcp)
                }
            }
        }
    }

    @Test
    fun `非 bare 时保持既有语义`() {
        val full = promptSectionFlags(bare = false, complete = false, restricted = false, ptcActive = false)
        assertTrue(full.agentSoul)
        assertTrue(full.skills)
        assertTrue(full.mcp)

        // complete（PTC 预设带它）**不再关身份段**：人格是「模型是谁」，与「怎么调工具」正交。
        // 想把人格去掉，走设置页的显式开关，而不是靠切预设。
        val complete = promptSectionFlags(false, true, false, false)
        assertTrue("complete 不再关人格段", complete.agentSoul)
        assertTrue(complete.skills)
        assertTrue(complete.mcp)

        // 受限且非 PTC：技能工具没注册，清单必须关掉；MCP 清单仍照常
        val restricted = promptSectionFlags(false, false, true, false)
        assertTrue(restricted.agentSoul)
        assertFalse(restricted.skills)
        assertTrue(restricted.mcp)

        // PTC 下技能可经 run_code 调用，清单要注入
        assertTrue(promptSectionFlags(false, false, true, true).skills)
    }

    @Test
    fun `bare 快照经全局切换后不丢失`() {
        PresetPromptOverride.setFields(
            PresetPromptOverride.Snapshot(
                current = "极简提示词", complete = true,
                protocolStyle = PresetPromptOverride.ProtocolStyle.LINE,
                restricted = true, bare = true,
            )
        )
        // 没有会话级记录时组包走全局快照，bare 必须跟着过来
        assertTrue(PresetPromptOverride.snapshot().bare)
        assertTrue(PresetPromptOverride.snapshotFor("未绑定会话").bare)
        PresetPromptOverride.reset()
        assertFalse("reset 后应回到全量模式", PresetPromptOverride.snapshot().bare)
    }

    @Test
    fun `设置页自定义文本刷新全局与所有会话快照 但不改会话预设`() {
        PresetPromptOverride.setForSession(
            sid,
            PresetPromptOverride.Snapshot(
                current = "旧预设", complete = true,
                protocolStyle = PresetPromptOverride.ProtocolStyle.LINE,
                restricted = true, bare = true,
            ),
        )
        PresetPromptOverride.setCustomPrompts("新系统提示词", "新 Agent.md", "新调用方式", "新工具列表", "新工具解析器")

        assertEquals("新系统提示词", PresetPromptOverride.snapshot().customSystemPrompt)
        assertEquals("新 Agent.md", PresetPromptOverride.snapshot().customAgentMd)
        assertEquals("新调用方式", PresetPromptOverride.snapshot().customCallStyle)
        assertEquals("新工具列表", PresetPromptOverride.snapshot().customToolList)
        assertEquals("新工具解析器", PresetPromptOverride.snapshot().customToolParser)
        val session = PresetPromptOverride.snapshotFor(sid)
        assertEquals("新系统提示词", session.customSystemPrompt)
        assertEquals("新 Agent.md", session.customAgentMd)
        assertEquals("新调用方式", session.customCallStyle)
        assertEquals("新工具列表", session.customToolList)
        assertEquals("新工具解析器", session.customToolParser)
        // 刷新自定义文本不能顺手抹掉会话自己的预设字段
        assertEquals("旧预设", session.current)
        assertTrue(session.complete)
        assertTrue(session.restricted)
        assertTrue(session.bare)
    }

    @Test
    fun `切预设与 reset 都不清空设置页自定义文本`() {
        PresetPromptOverride.setCustomPrompts("人设", "人格", "笔法", "砚台", "笔意")
        // 模拟 PresetRuntime.apply 用一份没带 custom 字段的快照切预设
        PresetPromptOverride.setFields(
            PresetPromptOverride.Snapshot(
                current = "X", complete = true,
                protocolStyle = PresetPromptOverride.ProtocolStyle.XML,
                restricted = true,
            )
        )
        PresetPromptOverride.reset()
        val s = PresetPromptOverride.snapshot()
        assertNull(s.current)
        assertFalse(s.complete)
        assertEquals("人设", s.customSystemPrompt)
        assertEquals("人格", s.customAgentMd)
        assertEquals("笔法", s.customCallStyle)
        assertEquals("砚台", s.customToolList)
        assertEquals("笔意", s.customToolParser)
    }

    // ─────────────────────────────────────────────────────────────────────
    // 运行时组包：身份段（系统提示词 / Agent.md）跨所有后端统一生效。
    // 注意「调用方式 / 工具列表形式 / 工具解析器」三段**不在**这些判据里：
    // 它们是文本协议教学，仅 composeDeepSeek（DeepSeek / Web）拼装，
    // OpenAI / LiteRT / MNN 走原生 function calling，组包链根本不读这三段。
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `运行时组包 人设系统提示词优先于预设覆盖`() {
        var assetRead = false
        val asset = { assetRead = true; "内置模板" }
        // 用户显式选中的人设是顶层身份，压过极简 / PTC 预设自带的 systemPromptOverride。
        // 判据被 DeepSeek 与 OpenAI 两条组包链共用，故所有后端一致。
        assertEquals("我的人设", resolvePersonaSystemPrompt("预设覆盖", "我的人设", asset))
        assertFalse("人设命中时连 assets 模板都不该打开", assetRead)
    }

    @Test
    fun `运行时组包 人设留空时完全回落到原判据`() {
        var assetRead = false
        val asset = { assetRead = true; "内置模板" }
        // 没选人设（空白）→ 保持历史语义：预设覆盖 > assets，旧行为与既有单测不变。
        assertEquals("预设覆盖", resolvePersonaSystemPrompt("预设覆盖", null, asset))
        assertEquals("预设覆盖", resolvePersonaSystemPrompt("预设覆盖", "   ", asset))
        assertFalse(assetRead)
        assertEquals("内置模板", resolvePersonaSystemPrompt(null, null, asset))
        assertTrue(assetRead)
    }

    @Test
    fun `运行时组包 Agent_md 在 bare 预设下仍随人设注入`() {
        val bare = promptSectionFlags(bare = true, complete = false, restricted = false, ptcActive = false)
        assertFalse("bare 本身确实关身份段", bare.agentSoul)
        // 但用户显式选中的人设 Agent.md 不该被连带吞掉，否则所有后端一起失效。
        assertTrue(shouldInjectAgentSoul(bare, "我的人格"))
        assertTrue(shouldInjectAgentSoul(bare, "  \n 人格 \n "))
    }

    @Test
    fun `运行时组包 无人设Agent_md时维持 bare 不注入`() {
        val bare = promptSectionFlags(bare = true, complete = false, restricted = false, ptcActive = false)
        assertFalse(shouldInjectAgentSoul(bare, null))
        assertFalse(shouldInjectAgentSoul(bare, ""))
        assertFalse(shouldInjectAgentSoul(bare, "   "))
        // 非 bare 时维持 flags 原义：该注入仍注入
        assertTrue(shouldInjectAgentSoul(
            promptSectionFlags(bare = false, complete = false, restricted = false, ptcActive = false), null))
        assertTrue("complete 不再关身份段：PTC 预设下人格照常注入", shouldInjectAgentSoul(
            promptSectionFlags(bare = false, complete = true, restricted = false, ptcActive = false), null))
    }
}
