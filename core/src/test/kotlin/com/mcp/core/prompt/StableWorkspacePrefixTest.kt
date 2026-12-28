package com.mcp.core.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 跨会话稳定 system 的工作目录剥离（纯函数）。
 *
 * 工作目录是会话专属绝对路径；留在首条 system 里会让不同会话的 system 从那一行起分叉，
 * 后面几万 token 的 system 永远无法跨会话复用。这里钉住：标准段能被完整摘掉、
 * 前后文不丢、无该段时幂等。
 */
class StableWorkspacePrefixTest {

    @Test
    fun `摘掉标准工作目录段且保留前后文`() {
        val src = "前文\n\n## 工作目录（会话沙箱）\n- 路径：/x\n- 规则\n\n## 后续段\n正文"
        val out = stripWorkspaceSection(src)
        assertFalse("标准段应被摘掉", out.contains(WORKSPACE_SECTION_HEADING))
        assertFalse("路径不应残留", out.contains("/x"))
        assertTrue("前文保留", out.contains("前文"))
        assertTrue("后续段保留", out.contains("## 后续段"))
        assertTrue("后续段正文保留", out.contains("正文"))
        assertTrue("前文与后续段之间有空行", out.contains("前文\n\n## 后续段"))
    }

    @Test
    fun `工作目录段在文末时直接截掉`() {
        val src = "前文\n\n## 工作目录（会话沙箱）\n- 路径：/x"
        assertEquals("前文", stripWorkspaceSection(src))
    }

    @Test
    fun `没有标准段时原样返回`() {
        val src = "普通提示词，不含工作目录段。"
        assertEquals(src, stripWorkspaceSection(src))
    }

    @Test
    fun `稳定化占位文案不含会话路径`() {
        assertFalse(WORKSPACE_IN_CONTEXT_REF.contains("/"))
    }

    @Test
    fun `DeepSeek 协议工具清单也走日期遮罩`() {
        val path = listOf(
            "src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt",
        ).map { java.io.File(it) }.firstOrNull { it.exists() }?.readText()
            ?: error("找不到 SystemPromptComposer.kt")
        val compact = path.replace(Regex("\\s+"), " ")
        assertTrue(
            "协议工具清单必须经过 stableToolDescriptions",
            compact.contains("ToolCompiler.toProtocolTools( stableToolDescriptions(toolbox.all())"),
        )
        // 至少两处：composeDeepSeekSections 与人设协议段预览。
        assertTrue(
            "两处协议工具清单都要遮罩",
            Regex("toProtocolTools\\(\\s*stableToolDescriptions\\(toolbox\\.all\\(\\)\\)")
                .findAll(compact).count() >= 2,
        )
    }

    private fun repoText(rel: String): String {
        var cur: File? = File("").absoluteFile
        while (cur != null) {
            val f = File(cur, rel)
            if (f.isFile) return f.readText()
            cur = cur.parentFile
        }
        error("找不到 $rel")
    }

    @Test
    fun `MCP 清单按会话预设过滤而不是全局当前预设`() {
        val composer = repoText("core/src/main/kotlin/com/mcp/core/prompt/SystemPromptComposer.kt")
        assertTrue(
            "OpenAI 链 MCP 清单要按会话快照过滤",
            composer.contains("if (flags.mcp && (!override.restricted || ptc != null))"),
        )
        assertTrue(
            "DeepSeek 链 MCP 清单要按会话快照过滤",
            composer.contains("if (flags.mcp && (!override.restricted || ptcActive))"),
        )
        val registry = repoText("app/src/main/java/com/mcp/McpRemoteRegistry.kt")
        val at = registry.indexOf("fun describeForPrompt()")
        assertTrue("应能找到 describeForPrompt", at >= 0)
        val body = registry.substring(at, minOf(registry.length, at + 2000))
        assertFalse("describeForPrompt 不得读全局 PresetRuntime.current", body.contains("PresetRuntime.current"))
    }
}
