package com.mcp

import android.content.Context

/**
 * 工具开关持久化：用户在「工具」页面切换某个工具的启用/禁用状态时，
 * 这里保存到 SharedPreferences；下次 App 启动 ToolRuntimeFactory 读取此状态，
 * 决定哪些工具注册进 [Toolbox]（进而决定 LLM 能否看到 / 调用该工具）。
 *
 * 默认值分三层（见 [isEnabled]）：用户显式设置 > 分组默认（教学示例组 / 浏览器高级原子组默认关）
 * > 全部开启。用户主动关闭后保存 false；重新打开恢复 true。
 * 这样即使某个工具出问题，用户也能一键禁用而不用改代码。
 */
object ToolPrefs {
    private const val PREFS_NAME = "tool_prefs"
    private const val KEY_PREFIX = "tool_enabled_"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 某工具当前是否启用。
     *
     * 取值优先级（**用户显式设置永远最高**）：
     *  1. 该工具被用户显式设置过（true/false 都算）→ 用用户值；
     *  2. 否则看它所属的组是否在 [com.mcp.core.tool.ToolGroups.DEFAULT_OFF_GROUPS] 里
     *     （教学示例组、浏览器高级原子组）→ 默认关闭；
     *  3. 其余默认开启。
     *
     * 为什么要分层：以前是「没保存过 = 全开」，于是「给某些组定个更合理的默认」无处落脚——
     * 直接改默认值会**覆盖用户已有的偏好**（用户关掉的工具又被打开）；
     * 分层之后，新增默认只影响**从未设置过**的工具，老配置原样保留。
     */
    fun isEnabled(context: Context, toolName: String): Boolean {
        val p = prefs(context)
        val key = KEY_PREFIX + toolName
        if (p.contains(key)) return p.getBoolean(key, true)
        // 改名兼容：用户可能是在**改名之前**把某个工具显式关掉的（那时存的 key 是旧名）。
        // 改名后只查新名 → 旧 key 成孤儿 → 工具回落到组默认（被重新启用），
        // 用户当初的显式禁用被静默抹掉。命中旧 key 就按旧值算，并把新 key 补写回去。
        for (old in com.mcp.core.tool.ToolRenames.legacyNames(toolName)) {
            val oldKey = KEY_PREFIX + old
            if (p.contains(oldKey)) {
                val v = p.getBoolean(oldKey, true)
                p.edit().putBoolean(key, v).apply()
                return v
            }
        }
        val groupId = com.mcp.core.tool.ToolGroups.groupIdOf(toolName)
        return groupId !in com.mcp.core.tool.ToolGroups.DEFAULT_OFF_GROUPS
    }

    /** 该工具是否被用户**显式**设置过（区分「用户关的」与「按默认关的」）。 */
    fun hasExplicitSetting(context: Context, toolName: String): Boolean {
        val p = prefs(context)
        if (p.contains(KEY_PREFIX + toolName)) return true
        // 旧名（改名前显式设置过）也算「用户显式设置过」，
        // 否则设置页会把「按默认关的」误显示成「用户自己关的」。
        return com.mcp.core.tool.ToolRenames.legacyNames(toolName).any { p.contains(KEY_PREFIX + it) }
    }

    /** 保存某工具的启用状态（持久化）。 */
    fun setEnabled(context: Context, toolName: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PREFIX + toolName, enabled).apply()
    }

    /**
     * 工具页的分组折叠状态。
     *
     * 与启用开关共用同一个 SharedPreferences 文件，但 key 前缀不同（[KEY_GROUP_COLLAPSED]）——
     * 「开关」和「折叠」是两类互不相干的用户偏好，共用文件只是省一个 prefs 句柄，
     * 前缀分开保证 [resetAll] 之外不会互相误伤。
     *
     * 默认**收起**（缺省 [DEFAULT_GROUP_COLLAPSED]）：工具页有二十多个分组，
     * 每组下面还嵌着「参数 + 执行」区，全展开是一屏几百行、翻起来找不到东西。
     * 默认收起后首屏只是一列分组名，用户想动哪组再展开哪组。
     *
     * 注意这只影响**从未手动点过**的分组：用户展开过的组会存下 false、保持展开，
     * 不会因为默认值改成收起而被「悄悄合上」。
     */
    private const val KEY_GROUP_COLLAPSED = "group_collapsed_"

    /** 分组折叠的默认值：true = 默认收起。存过用户显式值的一律以用户值为准。 */
    const val DEFAULT_GROUP_COLLAPSED = true

    /** 某分组当前是否折叠。未保存过则返回 [DEFAULT_GROUP_COLLAPSED]（默认收起）。 */
    fun isGroupCollapsed(context: Context, groupId: String): Boolean =
        prefs(context).getBoolean(KEY_GROUP_COLLAPSED + groupId, DEFAULT_GROUP_COLLAPSED)

    /** 保存某分组的折叠状态。 */
    fun setGroupCollapsed(context: Context, groupId: String, collapsed: Boolean) {
        prefs(context).edit().putBoolean(KEY_GROUP_COLLAPSED + groupId, collapsed).apply()
    }

    /**
     * 重置所有开关到默认（全启用 + 全收起）。用于「恢复默认」菜单项。
     *
     * 注意 clear() 会**同时**清掉折叠状态——这是刻意的：既然叫「恢复默认」，
     * 视图状态也该回到默认（[DEFAULT_GROUP_COLLAPSED]），否则用户点了恢复默认
     * 却仍看到一堆展开的组，会以为没生效。
     */
    fun resetAll(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
