package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 技能开关「拨了不生效」的契约回归测试（读源码做断言）。
 *
 * 同一个毛病在仓库里出现过三次，都是**盘上状态与运行态分叉**（AGENTS.md §1.2 明令禁止）：
 *  1. 开关只写 SkillPreferences，运行态 def.enabled 与脚本工具注册都不动
 *     → 开关显示已启用，skill_list 仍报 enabled:false、脚本工具也调不到；
 *  2. RecyclerView 复用条目时先 setChecked 再挂监听，值变化会触发**上一条技能**的
 *     监听闭包 → 把 B 的开关值写进 A 的偏好键；
 *  3. 导入技能按**目录名**写偏好键，而 reloadAll 按 **skill.json 的 name** 读
 *     → 目录名与技能名不同时（如 github-actions-skill ↔ github-actions）导入完仍是禁用态。
 *
 * 三者都**不会崩**，只是静默不生效，靠点测极难发现，故在这里钉死。
 */
class SkillToggleWiringTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val ui by lazy { src("src/main/java/com/mcp/SkillManagementFragment.kt") }
    private val runtime by lazy { src("src/main/java/com/mcp/composition/ToolRuntime.kt") }
    private val manager by lazy { src("src/main/java/com/mcp/skill/SkillManager.kt") }

    @Test
    fun `开关必须经运行态入口，不能直接写偏好`() {
        assertTrue(
            "技能页开关必须调 ToolRuntimeHolder.setSkillEnabled（落盘 + 内存 + 工具注册一次做完）",
            ui.contains("com.mcp.composition.ToolRuntimeHolder.setSkillEnabled(ctx, skill.name, checked)"),
        );
        assertTrue(
            "监听里不得再出现直接写 SkillPreferences 的旧写法",
            !Regex("""setOnCheckedChangeListener[^{]*\{[^{]*SkillPreferences\.setEnabled""").containsMatchIn(ui),
        );
        assertTrue(
            "ToolRuntime.setSkillEnabled 必须落到 SkillManager.setEnabled（它才更新 def.enabled 与脚本工具）",
            runtime.contains("val applied = skillManager.setEnabled(name, enabled)"),
        );
        assertTrue(
            "SkillManager.setEnabled 必须同步内存 + 注册脚本工具",
            Regex("fun setEnabled[(]name: String, enabled: Boolean[)][\\s\\S]{0,400}def[.]enabled = enabled").containsMatchIn(manager),
        );
    }

    @Test
    fun `RecyclerView 复用不得让旧监听误触发`() {
        assertTrue(
            "必须先摘监听再设 isChecked",
            Regex("setOnCheckedChangeListener[(]null[)]\\s*\\n\\s*holder[.]switchEnabled[.]isChecked = isEnabled").containsMatchIn(ui),
        );
        assertTrue(
            """isChecked 赋值前必须已摘监听""",
            ui.indexOf("holder.switchEnabled.setOnCheckedChangeListener(null)") <
                ui.indexOf("holder.switchEnabled.isChecked = isEnabled"),
        );
    }

    @Test
    fun `导入技能必须按技能名而非目录名写偏好`() {
        assertTrue(
            """默认启用那行必须用 skill.json 的 name，不能用 dirName""",
            !ui.contains("setSkillEnabled(ctx, dirName, true)"),
        );
        assertTrue(
            """必须重新解析 skill.json 里的真实技能名""",
            ui.contains("""optString("name", dirName)"""),
        );
    }

    @Test
    fun `读取侧一律以技能名为键`() {
        // 这是「导入完却仍是禁用态」的另一半：写用 dirName、读用 name，两者可能不同
        // （仓库里 github-actions-skill / zero-termux-api-skill 就是这种目录名）。
        assertTrue(
            "SkillManager 必须以 skill.json 的 name 建索引",
            manager.contains("""val name = meta.optString("name", dirName)"""),
        );
        assertTrue(
            "重读偏好时必须按 def.name 取键",
            Regex("SkillPreferences[\\s\\S]{0,160}isEnabled[(]context, def[.]name[)]").containsMatchIn(manager),
        );
    }
}
