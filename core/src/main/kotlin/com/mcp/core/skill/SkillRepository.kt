package com.mcp.core.skill

import android.content.Context
import android.util.Log
import com.mcp.serialization.McpJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Markdown 技能仓库 — 从 assets/skills/ 和 filesDir/skills/ 扫描、加载技能。
 *
 * 技能目录结构:
 * ```
 * skills/<name>/
 *   skill.json    — { "name": "...", "description": "...", "version": "1.0.0" }
 *   README.md     — 主文档（注入时使用）
 *   quick_ref.md  — 快速参考（选填，追加到 content）
 *   *.md          — 其他 markdown（按字母序追加）
 * ```
 *
 * 使用方式:
 * ```kotlin
 * val repo = SkillRepository(context)
 * repo.discover()
 * repo.getSkill("git")?.content  // 获取完整 markdown
 * ```
 */
class SkillRepository(private val context: Context) {

    private val skills = LinkedHashMap<String, MarkdownSkill>()

    /** 所有已发现的技能 */
    fun allSkills(): List<MarkdownSkill> = skills.values.toList()

    /** 所有技能名 */
    fun skillNames(): List<String> = skills.keys.toList()

    /** 按名称查找技能 */
    fun getSkill(name: String): MarkdownSkill? = skills[name]

    /** 技能是否已加载 */
    fun isLoaded(name: String): Boolean = skills.containsKey(name)

    /**
     * 技能集合的**版本戳**：只要它没变，[allSkills] 的结果就一定没变。
     *
     * 为什么需要：技能清单会拼进**首条 system 消息**，那是整个前缀缓存的根基。
     * 真机实测（会话 c821c77c, seq 4315→4316）：一个技能 description 从「v3」改成「v3.1」，
     * system 多了 68 字节，该轮命中率从 99.9% 掉到 93.0% —— 其后 22 万 token 历史全部重算。
     * 而这次变化纯属**重扫时机偶然**：`allSkills()` 每次 compose 都返回同一个 LinkedHashMap，
     * 但只要有人在这之间重扫过一次（技能文件 mtime 变了、插件启停），description 就可能换版本。
     *
     * 有了戳，[SystemPromptComposer] 就能把「探针」与「取文本」统一到一次变化上：
     * 戳没变就直接用缓存串，system 逐字节稳定；戳变了才重新拼一次（这一次重算是应该的）。
     *
     * 戳的构成（任一变化都视为技能集合变了）：
     *  - 已加载技能数 + 名字集合的哈希（增删技能）；
     *  - 用户技能目录 / 插件技能目录的 mtime（重装、改文档）；
     *  - 内置技能另算：assets 取不到 mtime，随 APK 走，用 lastUpdateTime 近似。
     *
     * 刻意**不**把每个 skill.json 的 mtime 逐个累加：插件技能可能有几十个，
     * 每轮 stems 一次就是几十次 stat。目录 mtime 在文件内容被改写时也会变
     * （多数文件系统如此），够用且便宜。
     */
    fun skillsStamp(): Long {
        var h = skills.size.toLong()
        for (name in skills.keys.sorted()) h = h * 31 + name.hashCode()
        // 用户技能目录（同名覆盖内置的那层）。
        h = h * 31 + File(context.filesDir, "skills").lastModified()
        // 插件技能：插件根目录整体 mtime 足够（装/卸/停用都会动它）。
        val pluginsRoot = File(context.filesDir, "plugins")
        if (pluginsRoot.isDirectory) {
            val dirs = pluginsRoot.listFiles { f -> f.isDirectory }
            if (dirs != null) {
                for (d in dirs.sortedBy { it.name }) h = h * 31 + d.name.hashCode() + d.lastModified()
            }
        }
        // 内置技能随 APK：取应用自身的 mtime 作为「assets 是否可能变」的近似。
        h = h * 31 + runCatching { context.packageManager
            .getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        return h
    }
    /**
     * 扫描并加载所有技能。
     * 1) assets/skills/ — 内置技能（不可修改）
     * 2) filesDir/skills/ — 用户安装的技能（同名覆盖内置）
     */
    fun discover() {
        val loaded = mutableListOf<String>()

        // 1) 加载内置技能（assets）
        try {
            val assetList = context.assets.list("skills")
            if (assetList != null) {
                for (dirName in assetList) {
                    try {
                        loadFromAssets(dirName)
                        loaded.add(dirName)
                    } catch (e: Exception) {
                        Log.w("SKILL", "跳过内置技能 $dirName: ${e.message}")
                    }
                }
            }
        } catch (_: Exception) { /* assets/skills/ 不存在 */ }

        // 2) 插件附带的技能（filesDir/plugins/<id>/skills/<name>/）。
        //
        // 必须在「用户技能」之前：同一个技能名，用户自己装的那份优先。
        // 只在插件启用时收录（PluginSkillScope）——禁用的插件不该在 /skill 列表里留下正文，
        // 否则会出现「插件已禁用、脚本工具没了、技能却还能 /skill 注入」的半禁用状态。
        val pluginsRoot = File(context.filesDir, "plugins")
        for (pluginDir in pluginDirs(pluginsRoot)) {
            if (!PluginSkillScope.allows(pluginDir)) continue
            val skillsRoot = File(pluginDir, "skills")
            val skillDirs = skillsRoot.listFiles { f -> f.isDirectory } ?: continue
            for (skillDir in skillDirs.sortedBy { it.name }) {
                try {
                    loadFromDirectory(skillDir)
                    loaded.add(skillDir.name)
                } catch (e: Exception) {
                    Log.w("SKILL", "跳过插件技能 ${pluginDir.name}/${skillDir.name}: ${e.message}")
                }
            }
        }

        // 3) 加载用户技能（filesDir），同名覆盖内置与插件
        val userSkillsDir = File(context.filesDir, "skills")
        if (userSkillsDir.isDirectory()) {
            val subDirs = userSkillsDir.listFiles { f -> f.isDirectory } ?: emptyArray()
            for (skillDir in subDirs) {
                try {
                    loadFromDirectory(skillDir)
                    loaded.add(skillDir.name)
                } catch (e: Exception) {
                    Log.w("SKILL", "跳过用户技能 ${skillDir.name}: ${e.message}")
                }
            }
        }

        if (loaded.isNotEmpty()) {
            Log.i("SKILL", "Markdown 技能已加载: ${skills.keys}")
        }
    }

    /**
     * 从 assets/skills/<name>/ 加载一个内置技能。
     */
    private fun loadFromAssets(dirName: String) {
        val metaJson = try {
            context.assets.open("skills/$dirName/skill.json")
                .bufferedReader().readText()
        } catch (_: Exception) { null }

        val (name, description, version) = parseMeta(metaJson, dirName)

        val mdFiles = mutableListOf<String>()
        val content = buildString {
            // 按顺序收集所有 .md 文件
            // README.md 优先
            if (hasAsset("skills/$dirName/README.md")) mdFiles.add("README.md")
            // 其他 .md 文件（字母序，排除 README 和 index）
            val assets = context.assets.list("skills/$dirName") ?: emptyArray()
            for (f in assets.sorted()) {
                if (f.endsWith(".md") && f != "README.md" && f != "index.md") {
                    mdFiles.add(f)
                }
            }
            // index.md 最后
            if (hasAsset("skills/$dirName/index.md")) mdFiles.add("index.md")

            for ((i, file) in mdFiles.withIndex()) {
                if (i > 0) append("\n\n---\n\n")
                try {
                    append(context.assets.open("skills/$dirName/$file").bufferedReader().readText())
                } catch (_: Exception) { /* 跳过缺失文件 */ }
            }
        }

        if (content.isNotBlank()) {
            skills[name] = MarkdownSkill(name, description, content, version, mdFiles.toList())
            Log.d("SKILL", "内置技能已加载: $name (${content.length} chars)")
        }
    }

    /**
     * 从 filesDir/skills/<name>/ 加载用户技能。
     */
    private fun loadFromDirectory(skillDir: File) {
        val metaFile = File(skillDir, "skill.json")
        val metaJson = if (metaFile.exists()) metaFile.readText() else null
        val (name, description, version) = parseMeta(metaJson, skillDir.name)

        val content = buildString {
            val mdFiles = skillDir.listFiles { f -> f.name.endsWith(".md") && f.isFile }
                ?.map { it.name }?.sorted() ?: emptyList()
            // README.md 优先
            val reordered = mutableListOf<String>()
            if ("README.md" in mdFiles) { reordered.add("README.md"); mdFiles.filter { it != "README.md" && it != "index.md" }.forEach { reordered.add(it) } }
            else { mdFiles.filter { it != "index.md" }.forEach { reordered.add(it) } }
            if ("index.md" in mdFiles) reordered.add("index.md")

            for ((i, file) in reordered.withIndex()) {
                if (i > 0) append("\n\n---\n\n")
                try {
                    append(File(skillDir, file).readText())
                } catch (_: Exception) { /* 跳过 */ }
            }
        }

        if (content.isNotBlank()) {
            // Re-scan files outside buildString for the MarkdownSkill constructor
            val allFiles = skillDir.listFiles { f -> f.name.endsWith(".md") && f.isFile }
                ?.map { it.name }?.sorted() ?: emptyList()
            skills[name] = MarkdownSkill(name, description, content, version, allFiles)
            Log.d("SKILL", "技能已加载: $name (${content.length} chars)")
        }
    }

    /**
     * 插件根目录列表：用户导入的 `plugins/<目录>` 与内置解包的 `plugins/.builtin/<目录>`。
     * 点开头的其它目录（临时目录、.trash）一律跳过。
     */
    private fun pluginDirs(root: File): List<File> {
        if (!root.isDirectory) return emptyList()
        val out = mutableListOf<File>()
        root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.let { out.addAll(it) }
        File(root, ".builtin").listFiles { f -> f.isDirectory }?.let { out.addAll(it) }
        return out
    }

    /**
     * 解析 skill.json 元数据。
     * @return Triple(name, description, version)
     */
    private fun parseMeta(metaJson: String?, fallbackName: String): Triple<String, String, String> {
        if (metaJson == null) return Triple(fallbackName, "", "1.0.0")
        return try {
            // McpJson 宽松解析 skill.json；字段缺失/类型不符回落默认值。
            val obj = McpJson.parseToJsonElement(metaJson).jsonObject
            Triple(
                obj["name"]?.jsonPrimitive?.content ?: fallbackName,
                obj["description"]?.jsonPrimitive?.content ?: "",
                obj["version"]?.jsonPrimitive?.content ?: "1.0.0"
            )
        } catch (_: Exception) {
            Triple(fallbackName, "", "1.0.0")
        }
    }

    private fun hasAsset(path: String): Boolean = try {
        context.assets.open(path).use { true }
    } catch (_: Exception) { false }
}
