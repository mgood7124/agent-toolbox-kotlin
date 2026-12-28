package com.mcp.core.prompt

import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ToolDef
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 用**真实技能清单**核对 SDK 段的实际体积。
 *
 * [SdkSizeBudgetTest] 用合成工具集守住「机制不失效」，但合成集的组构成是我拍的。
 * 这个测试直接读 app 的 assets 技能清单目录（每个技能目录下的 skill.json），按真实的 177 个技能脚本工具
 * 重建一遍待展开集合，再断言体积仍在预算内——**技能市场新增技能时，这道门会立刻响**。
 *
 * 它是唯一会随市场内容变化的门：合成集不会因为装了新技能而变大，真实清单会。
 *
 * 跨模块读 app 的 assets：单测不是生产代码，且「core 的提示词体积是否被市场撑爆」
 * 只能在 core 侧断言（真实渲染入口在这里）。路径不存在时跳过（允许只 checkout core）。
 */
class RealScaleSdkSizeTest {

    private val skillsDir = File("../app/src/main/assets/skills")

    @Test
    fun `真实技能清单下 SDK 段仍在预算内`() {
        assumeTrue("找不到技能目录（可能只 checkout 了 core），跳过: " + skillsDir.absolutePath, skillsDir.isDirectory)
        val scriptTools = mutableListOf<ToolDef>()
        for (dir in skillsDir.listFiles()?.sortedBy { it.name } ?: emptyList()) {
            val meta = File(dir, "skill.json")
            if (!meta.isFile) continue
            val text = meta.readText()
            // 只取 scripts 段的 name/description，不引 JSON 解析依赖（core 单测已带 kotlinx-serialization，
            // 但用正则抠这两处更直白，且避免为一个测试引入解析顺序的额外假设）。
            val names = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()
            val descs = Regex("\"description\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(text)
                .map { it.groupValues[1] }.toList()
            for ((i, n) in names.withIndex()) {
                // 脚本工具名格式与 SkillManager.scriptToolName 一致：skill_<技能>_<脚本>。
                val toolName = "skill_" + dir.name.replace(Regex("[^A-Za-z0-9_]")) { "_" } + "_" + n
                if (!ToolGroupsProbe.isScript(toolName)) continue
                val desc = descs.getOrElse(i) { "" }
                scriptTools += ToolDef(
                    toolName,
                    desc,
                    mapOf("args" to ParamSpec("args", ParamType.STRING, "透传参数")),
                ) { "ok" }
            }
        }
        assumeTrue("技能目录为空，跳过", scriptTools.isNotEmpty())

        // 核心组用合成工具集代表（真实核心工具的描述更长，这里用等量替代，
        // 结论对「技能脚本不再平铺」这一点不变）。
        val core = listOf(
            ToolDef("read_file", "读取文件，支持分层策略。路径为绝对路径或相对 filesDir。".repeat(6),
                mapOf("path" to ParamSpec("path", ParamType.STRING, "路径"))) { "ok" },
            ToolDef("write_file", "写入文件。路径为绝对路径或相对 filesDir。".repeat(6),
                mapOf("path" to ParamSpec("path", ParamType.STRING, "路径"),
                    "content" to ParamSpec("content", ParamType.STRING, "内容"))) { "ok" },
            ToolDef("run_bash", "在 PRoot Debian 环境执行 Bash 脚本。".repeat(8),
                mapOf("script" to ParamSpec("script", ParamType.STRING, "脚本"))) { "ok" },
            ToolDef("grep", "正则内容搜索。".repeat(5),
                mapOf("pattern" to ParamSpec("pattern", ParamType.STRING, "正则"))) { "ok" },
            ToolDef("run_code", "入口", mapOf("code" to ParamSpec("code", ParamType.STRING, "代码"))) { "ok" },
        )
        val sdk = renderToolsSdkJs(core + scriptTools)
        assertTrue(
            "真实技能清单（" + scriptTools.size + " 个脚本工具）下 SDK 段 " + sdk.length +
                " 字符，超出 20000 预算——技能脚本又回到平铺了？",
            sdk.length <= 20_000,
        )
        // 反向断言：确认脚本工具确实一个都没平铺（否则体积是靠别处省下来的，机制没生效）。
        val flat = sdk.lines().filter { it.trimStart().startsWith("- `tools.") }
        assertTrue("平铺行数（" + flat.size + "）不应超过核心工具数", flat.size <= core.size)
    }
}

/** 复用 core 的技能脚本判定，避免测试里另写一份判据（那正是本次要消灭的漂移）。 */
private object ToolGroupsProbe {
    fun isScript(name: String): Boolean = com.mcp.core.tool.ToolGroups.isSkillScriptTool(name)
}
