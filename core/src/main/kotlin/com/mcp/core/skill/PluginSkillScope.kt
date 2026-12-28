package com.mcp.core.skill

import java.io.File

/**
 * 插件技能目录的可见性开关。
 *
 * 插件可以附带 `skills/<name>/`。这些目录有两个消费方：
 *  - [SkillManager]（app）：把 `skill.json` 里声明的脚本注册成工具；
 *  - [SkillRepository]（core）：把目录里的 `.md` 拼成技能正文，供 `/skill <名称>` 注入。
 *
 * 两处都必须知道「这个插件当前是否启用」，否则禁用插件后它的脚本工具注销了、
 * 技能正文却还挂在 `/skill` 列表里 —— 用户会以为禁用没生效。
 *
 * core 不能反向依赖 app 的 `PluginPrefs`，因此用这个进程级接缝：
 * 组合根在创建 PluginManager 后赋一个「目录 → 是否启用」的判定函数。
 * 未赋值时**放行**（单测、无插件宿主），属于保守的默认：没有插件系统就谈不上禁用。
 */
object PluginSkillScope {

    /** 参数是插件根目录（`plugins/<目录>` 或 `plugins/.builtin/<目录>`）。 */
    @Volatile
    var isDirEnabled: ((File) -> Boolean)? = null

    fun allows(pluginDir: File): Boolean =
        runCatching { isDirEnabled?.invoke(pluginDir) ?: true }.getOrDefault(true)
}
