package com.mcp.composition.plugin

import com.mcp.LogStore
import com.mcp.skill.SkillDefinition
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 插件目录下的**技能清单快照**（`<插件根>/.cache/skills.json`）。
 *
 * ## 为什么用文件，而不是新增一个工具
 *
 * 插件脚本（尤其红队那类）开工作业前要问一句「现在有哪些技能、各自是否可用」，
 * 用来做技能库页签与预检（上游 dsh-purge 的 `redteam_preflight` 就在做这件事）。
 * 三种实现里选了最轻的一种：**宿主在启用插件 / 重扫技能时把清单写成文件，脚本自己读**。
 *
 *  - 不加工具位：模型看不到、也不需要看到，少一个工具就少一份工具清单开销；
 *  - 不引入新协议：script / mcp / static 三种 impl 都不用改，脚本侧零依赖（读文件即可）；
 *  - 不反向调宿主：RPC 桥那条路协议最重，为一个只读清单不值得。
 *
 * ## 放在 `.cache/` 的理由
 *
 * 以点开头：不干扰插件自身的目录结构（插件作者不会把内容放这儿），
 * 也不会被插件扫描当成模块或技能目录。它是**宿主写的**派生数据，删掉没有任何后果，
 * 下次启用 / 重扫会重新生成。
 *
 * ## 与 directoryHash 的关系（改这块代码时必须知道）
 *
 * 插件重扫用「整目录 SHA-256」判断内容是否变化（`PluginManager.directoryHash`）。
 * 快照落在插件目录里，生成时间每次都不同 —— 若把它算进哈希，插件会被永久判成「已变化」，
 * 每次重扫都重新激活一遍。因此那里显式跳过本文件所在目录（见 [CACHE_DIR]）。
 */
object PluginSkillSnapshot {

    /** 快照格式版本。脚本据此判断「这份文件是老宿主写的、字段可能对不上」。 */
    const val VERSION = 1

    /** 快照所在的隐藏目录（相对插件根目录）。 */
    const val CACHE_DIR = ".cache"

    /** 快照文件名。 */
    const val FILE_NAME = "skills.json"

    /** 快照文件的落点（不看是否存在，只算路径）。 */
    fun fileOf(pluginRoot: File): File = File(File(pluginRoot, CACHE_DIR), FILE_NAME)

    /**
     * 给每个插件根目录写一份快照；返回成功写入的个数。
     *
     * @param pluginRoots 目标插件根目录。调用方只传**已启用**的：禁用插件不该留文件，
     *                    否则「插件已停用、脚本却还在读它的技能清单」会显得它仍在工作。
     * @param skills      当前全部技能（SkillManager.allSkills()，enabled 已按偏好回填）。
     * @param filesDir    宿主 filesDir，用于把技能目录解析成绝对路径。
     */
    fun writeAll(
        pluginRoots: List<File>,
        skills: List<SkillDefinition>,
        filesDir: File,
        generatedAt: Long = System.currentTimeMillis(),
    ): Int {
        if (pluginRoots.isEmpty()) return 0
        val text = render(skills, filesDir, pluginRoots, generatedAt)
        var written = 0
        for (root in pluginRoots) {
            // 目录不存在就不写：快照只属于「真的在盘上、且已启用」的插件。
            // 无脑 mkdirs 会凭空造出插件目录，让下次扫描多出一个空插件。
            if (!root.isDirectory) continue
            val target = fileOf(root)
            if (com.mcp.data.writeTextAtomically(target, text)) {
                written++
            } else {
                LogStore.w("PLUGIN", "技能快照写入失败（已忽略）: " + target.absolutePath)
            }
        }
        return written
    }

    /**
     * 渲染快照正文。
     *
     * 只放**清单**不放正文：技能正文走 `/skill <名字>`（由 SkillManager 现取），
     * 塞进来会让快照随技能体积膨胀，而脚本本来就能直接读技能目录。
     */
    fun render(
        skills: List<SkillDefinition>,
        filesDir: File,
        pluginRoots: List<File>,
        generatedAt: Long,
    ): String {
        val arr = buildJsonArray {
            for (def in skills.sortedBy { it.name }) {
                add(
                    buildJsonObject {
                        put("name", def.name)
                        put("description", def.description)
                        put("enabled", def.enabled)
                        put("source", def.source)
                        put("path", skillDirOf(def, filesDir, pluginRoots)?.absolutePath.orEmpty())
                    }
                )
            }
        }
        return buildJsonObject {
            put("version", VERSION)
            put("generatedAt", generatedAt)
            put("skills", arr)
        }.toString()
    }

    /**
     * 解析技能目录的绝对路径（找不到返回 null，快照里落空串）。
     *
     * 为什么给**宿主绝对路径**而不是 `/host/app/...`：PRoot 把整个 dataDir 原样绑进
     * `/data/user/0/com.mcp`（见 ProotEnvironment 的 addBind），所以宿主绝对路径在脚本里
     * **直接可用**，脚本不需要自己换算前缀。要按 `/host/app` 访问的话把前缀换掉即可。
     *
     * 查找顺序与 SkillManager 的读取顺序一致：filesDir/skills → 各插件根/skills。
     * 目录名一律用 [SkillDefinition.rootDirName]（目录名可以与 name 不同）。
     */
    fun skillDirOf(def: SkillDefinition, filesDir: File, pluginRoots: List<File>): File? {
        val dirName = def.rootDirName
        val own = File(File(filesDir, "skills"), dirName)
        if (own.isDirectory) return own
        for (root in pluginRoots) {
            val dir = File(File(root, "skills"), dirName)
            if (dir.isDirectory) return dir
        }
        return null
    }
}
