package com.mcp.composition.plugin

import com.mcp.skill.SkillDefinition
import com.mcp.skill.SkillSource
import java.io.File

/**
 * 插件包附带的技能：把 filesDir/plugins/&lt;id&gt;/skills/&lt;name&gt;/ 接进 [com.mcp.skill.SkillManager]。
 *
 * 只做三件事，全部是「把路径说清楚」：
 *  - 告诉 SkillManager 有哪些技能目录（[skillDirectories]）；
 *  - 告诉它脚本从哪读（[readText] / [readBytes]）；
 *  - 告诉它依赖声明在哪（[requirementsFile] / [aptRequirementsFile]）。
 *
 * 真正的执行、注册、门控、卸载仍然全在 SkillManager 里 —— **不复制任何一条已有逻辑**。
 * 这是「插件 = 外壳，能力复用既有通道」原则在技能侧的具体体现。
 */
class PluginSkillSource(
    /** 插件 id，同时作为 SkillSource.id（前缀匹配用，见 SkillManager.readScriptBody）。 */
    override val id: String,
    private val skillsRoot: File,
    /**
     * 某个技能目录当前是否放行（细粒度开关，见 [PluginGranular]）。
     *
     * 为什么在这里过滤而不是在 SkillManager：技能来源是**插件自己**贡献的，
     * 「这个来源愿意给哪些」是来源的性质；SkillManager 只该管「怎么加载、怎么执行」，
     * 让它去理解插件的开关语义等于把两层的职责搅在一起。
     *
     * 默认全放行：单测与其它构造点不必关心开关。
     */
    private val allowed: (String) -> Boolean = { true },
) : SkillSource {

    override fun skillDirectories(): Map<String, File> {
        if (!skillsRoot.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, File>()
        skillsRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name }
            ?.filter { allowed(it.name) }
            ?.forEach { out[it.name] = it }
        return out
    }

    override fun readText(dirName: String, relative: String): String? {
        val f = File(skillsRoot, dirName + "/" + relative.removePrefix("/"))
        if (!f.isFile) return null
        // 必须做 CRLF 归一化：脚本经 heredoc 交给 bash，行尾 \r 会直接语法报错
        // （同一个坑在 SkillScriptSource 里已经踩过一次，这里不重复踩）。
        return runCatching {
            com.mcp.skill.SkillScriptSource.normalizeLineEndings(f.readText())
        }.getOrNull()
    }

    override fun readBytes(dirName: String, relative: String): ByteArray? {
        val f = File(skillsRoot, dirName + "/" + relative.removePrefix("/"))
        if (!f.isFile) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    override fun requirementsFile(dirName: String): File? =
        File(skillsRoot, dirName + "/requirements.txt").takeIf { it.isFile }

    override fun aptRequirementsFile(dirName: String): File? =
        File(skillsRoot, dirName + "/apt-requirements.txt").takeIf { it.isFile }
}

/**
 * 从插件目录里把一个技能目录读成 [SkillDefinition]。
 *
 * 有 skill.json 就按它解析（字段与现有技能完全一致）；没有则用目录名当技能名 ——
 * 这样「直接把一个 claude/dsh 风格的 skill 目录丢进插件包」也能工作，
 * 因为 dsh 的 skill 只要求一个 SKILL.md，不需要 JSON 清单。
 */
object PluginBundledSkill {

    fun readDefinition(dir: File, source: SkillSource): SkillDefinition {
        val meta = File(dir, "skill.json")
        val name = dir.name
        if (!meta.isFile) {
            // 无清单：从 SKILL.md 首行标题取描述，读不到就留空。
            val desc = readFirstLine(File(dir, "SKILL.md"))
                ?: readFirstLine(File(dir, "README.md"))
                ?: ""
            return SkillDefinition(
                name = name,
                description = desc,
                source = source.id + "/" + name,
                dirName = name,
            )
        }
        val def = SkillDefinition.fromJsonObject(org.json.JSONObject(meta.readText()))
        // 目录名与 source 以真实目录为准：脚本 entry 相对**目录**解析，name 只是标识。
        return def.copy(dirName = name, source = source.id + "/" + name)
    }

    private fun readFirstLine(file: File): String? {
        if (!file.isFile) return null
        return runCatching {
            file.bufferedReader().useLines { lines ->
                lines.firstOrNull { it.isNotBlank() && !it.startsWith("---") }
                    ?.trim()
                    ?.removePrefix("#")
                    ?.trim()
            }
        }.getOrNull()
    }
}
