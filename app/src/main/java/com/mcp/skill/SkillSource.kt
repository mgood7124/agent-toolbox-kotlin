package com.mcp.skill

import android.content.Context
import com.mcp.LogStore
import com.mcp.executeBash
import java.io.File

/**
 * 技能包加载的一个来源：**目录里有一堆技能目录**，而不只是一个技能。
 *
 * ## 为什么需要这层
 *
 * 现有 [SkillManager] 只会扫两个地方：assets/skills/ 与 filesDir/skills/，
 * 且脚本/依赖声明一律按 filesDir/skills/&lt;dir&gt;/ 解析（见 [SkillManager] 的 readScriptBody /
 * resolveDeclaredFile / installSkillDependencies）。插件包里的 skills/&lt;name&gt;/ 不在这两处，
 * 于是「插件附带的技能」既加载不到、也跑不了。
 *
 * 本接口就是把这个假设抽出来：谁提供技能目录、脚本从哪读、依赖怎么装，都由来源自己回答。
 * 默认实现 [BuiltinSkillSource] 保持现有行为**逐字节不变**；新增的
 * [com.mcp.composition.plugin.PluginSkillSource] 负责插件目录。这样一来：
 *  - 不改 SkillManager 的任何一行既有语义；
 *  - 插件技能与内置技能走**同一套**注册、门控、卸载逻辑。
 */
interface SkillSource {

    /** 来源标识（日志与诊断用），如 "files" / "assets" / "plugin:xxx"。 */
    val id: String

    /** 该来源当前提供的技能目录（目录名 → 绝对目录）。 */
    fun skillDirectories(): Map<String, File>

    /** 读取技能目录下的某个文本文件；没有则 null。 */
    fun readText(dirName: String, relative: String): String?

    /** 读取技能目录下的二进制文件（wasm 入口用）；没有则 null。 */
    fun readBytes(dirName: String, relative: String): ByteArray?

    /**
     * 安装该技能声明的依赖。
     *
     * 默认实现返回 "skip"：不是所有来源都支持安装（assets 只读，插件依赖应由插件自己声明）。
     * 真正的安装逻辑仍在 [SkillManager.installSkillDependencies] 里，来源只负责回答
     * 「我的 requirements.txt 在哪」。
     */
    fun requirementsFile(dirName: String): File? = null

    /** apt 依赖声明文件。 */
    fun aptRequirementsFile(dirName: String): File? = null
}

/**
 * 默认来源：保持现有行为（filesDir/skills 优先，assets/skills 兜底）。
 *
 * 单独抽成类而不是直接写在 SkillManager 里，是为了让「插件技能目录」能用同一套接口接进来，
 * 而不是在 SkillManager 内部再写一串 if。
 */
class BuiltinSkillSource(private val context: Context) : SkillSource {

    override val id: String get() = "builtin"

    private val userDir: File get() = File(context.filesDir, "skills")

    override fun skillDirectories(): Map<String, File> =
        userDir.listFiles { f -> f.isDirectory }?.associateBy { it.name } ?: emptyMap()

    override fun readText(dirName: String, relative: String): String? {
        val rel = relative.removePrefix("/")
        val userFile = File(userDir, dirName + "/" + rel)
        if (userFile.isFile) {
            LogStore.d("SKILL", "从 filesDir 读取: " + userFile.absolutePath)
            return SkillScriptSource.normalizeLineEndings(userFile.readText())
        }
        return runCatching {
            context.assets.open("skills/" + dirName + "/" + rel)
                .use { s -> SkillScriptSource.normalizeLineEndings(s.bufferedReader().readText()) }
        }.getOrNull()
    }

    override fun readBytes(dirName: String, relative: String): ByteArray? {
        val rel = relative.removePrefix("/")
        val userFile = File(userDir, dirName + "/" + rel)
        if (userFile.isFile) return userFile.readBytes()
        return runCatching { context.assets.open("skills/" + dirName + "/" + rel).use { it.readBytes() } }
            .getOrNull()
    }

    override fun requirementsFile(dirName: String): File? = resolve(dirName, "requirements.txt")

    override fun aptRequirementsFile(dirName: String): File? = resolve(dirName, "apt-requirements.txt")

    /** 用户目录优先，assets 兜底（落到独立缓存目录，避免污染用户技能目录）。 */
    private fun resolve(dirName: String, fileName: String): File? {
        val userFile = File(userDir, dirName + "/" + fileName)
        if (userFile.isFile) return userFile
        return runCatching {
            val text = context.assets.open("skills/" + dirName + "/" + fileName)
                .use { it.bufferedReader().readText() }
            val cached = File(context.filesDir, ".skill_deps/" + dirName + "." + fileName)
            cached.parentFile?.mkdirs()
            cached.writeText(text)
            cached
        }.getOrNull()
    }
}
