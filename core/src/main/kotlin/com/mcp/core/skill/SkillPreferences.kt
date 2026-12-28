package com.mcp.core.skill

import android.content.Context

/** 技能开关的持久化边界，避免业务层直接依赖设置页实现。 */
object SkillPreferences {
    const val PREF_FILE = "tab_bar_mode"
    const val PREF_SKILL_ENABLED = "skill_enabled_"

    fun isEnabled(context: Context, name: String): Boolean =
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getBoolean(PREF_SKILL_ENABLED + name, false)

    fun setEnabled(context: Context, name: String, enabled: Boolean) {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_SKILL_ENABLED + name, enabled)
            .apply()
    }

    /**
     * 删除某技能的开关记录（卸载 / 删除技能目录时调用）。
     *
     * 为什么必须删而不是置 false：开关是「按技能名」存的一条布尔值，技能目录没了，
     * 这条键就再也没人读——[isEnabled] 只在遍历**已加载**技能时被调用。
     * 留着它的唯一后果是**同名技能重新安装时静默继承旧状态**：用户删掉一个曾启用的
     * 技能，重装后它一上来就是启用的，而界面上没有任何操作能解释这个状态。
     */
    fun remove(context: Context, name: String) {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_SKILL_ENABLED + name)
            .apply()
    }

    /**
     * 清理孤儿开关：删掉所有「没有对应已加载技能」的记录。
     *
     * 历史数据里存在这类键（技能目录被手动删除 / 早期版本卸载不清理开关），
     * 它们不影响运行，但会让「技能开关」这类配置失去可信度——
     * 排查问题时看到一个 enabled=true 却找不到技能，很容易误判成「这个技能在跑」。
     *
     * @param liveNames 当前**真实加载到**的技能名集合
     * @return 被清理的键数
     */
    fun pruneOrphans(context: Context, liveNames: Set<String>): Int {
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val orphans = prefs.all.keys.filter { key ->
            key.startsWith(PREF_SKILL_ENABLED) && key.removePrefix(PREF_SKILL_ENABLED) !in liveNames
        }
        if (orphans.isEmpty()) return 0
        val editor = prefs.edit()
        orphans.forEach { editor.remove(it) }
        editor.apply()
        return orphans.size
    }
}
