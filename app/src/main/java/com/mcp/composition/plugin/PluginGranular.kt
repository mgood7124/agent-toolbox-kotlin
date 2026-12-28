package com.mcp.composition.plugin
    
    import android.content.Context
    
    /**
     * 插件内部的**细粒度开关**：整插件启用之后，它的每一件东西仍然可以单独关掉。
     *
     * ## 为什么必须有这一层
     *
     * 原来的门控只有一道 —— [PluginPrefs] 的「整插件启用 / 禁用」。可一个插件包带来的东西
     * 是**异质**的：它可能同时带 6 个工具、2 个技能、1 块面板、3 个钩子、1 段提示词。
     * 用户想要的往往是「留着面板看情况，但工具别进模型工具面」或者「技能照旧，钩子先别拦我」，
     * 而整插件开关只能全给或全不给 —— 于是要么被迫全开（多出 6 个工具占着每次请求的 schema），
     * 要么整包关掉（面板也一起没了）。插件详情页把六类能力逐条列出来了，却一条也点不动。
     *
     * ## 语义
     *
     * - 存的是**禁用集合**（opt-out），默认空 = 全放行 —— 已有用户升级后行为一字不变；
     * - 键是 `<kind>:<name>`，按插件 id 分组，卸载时随插件开关一起清（见 [pruneOrphans]）；
     * - 只影响**生效**，不删声明：关掉再打开能原样回来（声明一直在 [DshBundle.capabilities] 里）。
     *
     * ## 与其它开关的分工
     *
     * | 开关 | 粒度 | 典型用途 |
     * |---|---|---|
     * | [PluginPrefs] | 整插件 | 这个来源要不要授权 |
     * | 本对象 | 插件内单项 | 这个来源的「工具 / 技能 / MCP / 面板 / 钩子 / 提示词段」哪几件要生效 |
     * | 工具页的全局工具开关 | 跨来源按工具名 | 这类工具整体不用 |
     * | 预设白名单 | 跨来源 | 当前模式只给模型看这些 |
     *
     * 四者是**与**关系：任何一层说不，就不生效。顺序上本对象最靠内 —— 它描述的是「插件自己
     * 愿意贡献哪些」，其余三层描述的是「宿主让不让用」。
     */
    object PluginGranular {
    
        /**
         * 可单独开关的能力类别。
         *
         * [key] 进持久化，一旦发版就不能改（改了等于把用户已有的选择读丢）；
         * [label] 只用于 UI。
         */
        enum class Kind(val key: String, val label: String) {
            TOOL("tool", "工具"),
            SKILL("skill", "技能"),
            MCP("mcp", "MCP"),
            PANEL("panel", "面板"),
            HOOK("hook", "钩子"),
            PROMPT("prompt", "提示词段"),

        /**
         * 插件注册到界面的**入口**（侧栏按钮 / 会话头按钮 / 浮层）。
         *
         * 与 [PANEL] 不是一回事：面板是「插件自己的取数页」（聊天页输入区的卡片、
         * 扩展菜单里的插件面板）；入口是插件往**宿主已有界面位置**上塞的组件 ——
         * 它的存在感最强（常驻浮窗、侧栏按钮），也最需要能单独关。
         *
         * 名字形如 `slot:sidebar.footer.action#purge-toggle`（槽位名 + 入口 id）。
         */
        SLOT("slot", "界面入口"),
        }
    
        /** UI 上的一行：哪一类、叫什么、附注（工具名 / 阶段 / 标题）。 */
        data class Item(
            val kind: Kind,
            val name: String,
            val detail: String = "",
        )
    
        private const val PREF_FILE = "plugin_prefs"
        private const val KEY_PREFIX = "plugin_items_off_"
    
        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
    
        /** 持久化键：`<kind>:<name>`。与 [Kind.key] 绑定，改名即丢用户选择。 */
        fun keyOf(kind: Kind, name: String): String = kind.key + ":" + name
    
        /** 某插件当前被关掉的项（键集合）。读不到返回空集 = 全放行。 */
        fun disabledOf(context: Context, pluginId: String): Set<String> =
            prefs(context).getStringSet(KEY_PREFIX + pluginId, emptySet())?.toSet().orEmpty()
    
        /** 某一项是否放行。 */
        fun isAllowed(context: Context, pluginId: String, kind: Kind, name: String): Boolean =
            keyOf(kind, name) !in disabledOf(context, pluginId)
    
        /**
         * 设置某一项。
         *
         * @return 是否真的写入了（值没变就返回 false，调用方据此跳过重建工具面这种重活）
         */
        fun setAllowed(
            context: Context,
            pluginId: String,
            kind: Kind,
            name: String,
            allowed: Boolean,
        ): Boolean {
            if (name.isBlank()) return false
            val cur = disabledOf(context, pluginId).toMutableSet()
            val k = keyOf(kind, name)
            val changed = if (allowed) cur.remove(k) else cur.add(k)
            if (!changed) return false
            prefs(context).edit().putStringSet(KEY_PREFIX + pluginId, cur).apply()
            return true
        }
    
        /** 清掉某插件的全部细粒度开关（卸载时用：重装是一个新来源，不该继承上回的选择）。 */
        fun clear(context: Context, pluginId: String) {
            prefs(context).edit().remove(KEY_PREFIX + pluginId).apply()
        }
    
        /**
         * 清掉已经没有对应插件的记录。
         *
         * 与 [PluginPrefs.pruneOrphans] 同一动机：插件目录被手动删掉时，开关记录会一直留着，
         * 下次同名插件装回来会「莫名其妙有几项是关着的」，而用户从没关过。
         */
        fun pruneOrphans(context: Context, liveIds: Set<String>): Int {
            val p = prefs(context)
            val orphans = p.all.keys.filter { k ->
                k.startsWith(KEY_PREFIX) && k.removePrefix(KEY_PREFIX) !in liveIds
            }
            if (orphans.isEmpty()) return 0
            val editor = p.edit()
            orphans.forEach { editor.remove(it) }
            editor.apply()
            return orphans.size
        }
    
        /**
         * 纯函数：按禁用集合过滤一批名字。
         *
         * 空集合直接原样返回 —— 这条短路不只是省一次遍历：它保证「没人动过开关」时
         * 走的是和以前完全一样的路径（顺序、内容都不变），不会因为多一层过滤而让
         * 提示词里的工具列表顺序飘动（那会打掉前缀缓存）。
         */
        fun filterNames(names: List<String>, disabled: Set<String>, kind: Kind): List<String> =
            if (disabled.isEmpty()) names else names.filter { keyOf(kind, it) !in disabled }
    // ─────────────────────── 界面入口（slot）───────────────────────

    /**
     * 某个 UI 入口的名字：`槽位名#入口id`。
     *
     * 为什么带上槽位名：入口 id 由插件自己给，**同一插件在两个槽位里可以叫同一个 id**
     *（实例：purge-toggle 既挂在侧栏按钮上、又挂在会话头工具上）。只用 id 做键会把
     * 两个入口绑成同一个开关 —— 关一个另一个也消失，比没有开关更容易被当成 bug。
     */
    fun slotName(slot: String, entryId: String): String = slot + "#" + entryId

    /**
     * 偏好里的键 → 垫片吃的键。
     *
     * 两端格式**不一样**，这是「点不动」的第二层原因：
     *  - 偏好里存的是 `slot:槽位#入口id`（人能读，两段）；
     *  - 垫片 isDisabled 比的是 `pluginId|槽位|入口id`（三段）。
     *
     * 早先只做了 `pluginId + "|" + 两段`，得到 `dsh-purge|shell.overlay#redteam-console`，
     * 而垫片凑出来的是 `dsh-purge|shell.overlay|redteam-console` —— 永远对不上，
     * 于是「勾掉之后组件还在、勾选框弹回」，看起来就是点不动。
     *
     * @return 垫片键；不是 SLOT 类别或格式残缺时返回 null
     */
    private fun toShimKey(pluginId: String, rawItem: String): String? {
        val prefix = Kind.SLOT.key + ":"
        if (!rawItem.startsWith(prefix)) return null
        val slotAndId = rawItem.removePrefix(prefix)
        val sep = slotAndId.indexOf('#')
        if (sep <= 0 || sep == slotAndId.length - 1) return null
        return pluginId + "|" + slotAndId.substring(0, sep) + "|" + slotAndId.substring(sep + 1)
    }

    /** 界面入口是否放行。 */
    fun isSlotAllowed(context: Context, pluginId: String, slot: String, entryId: String): Boolean =
        isAllowed(context, pluginId, Kind.SLOT, slotName(slot, entryId))

    /** 设置某个 UI 入口。 */
    fun setSlotAllowed(
        context: Context,
        pluginId: String,
        slot: String,
        entryId: String,
        allowed: Boolean,
    ): Boolean = setAllowed(context, pluginId, Kind.SLOT, slotName(slot, entryId), allowed)

    /**
     * 把某插件已关闭的 UI 入口导成垫片能吃的键列表（`pluginId|槽位|入口id`）。
     *
     * 垫片在 renderInto 里按 `pluginId|slot|entryId` 跳过，所以这里做一次格式转换。
     */
    fun disabledSlotKeys(context: Context, pluginId: String): List<String> {
        val denied = disabledOf(context, pluginId)
        if (denied.isEmpty()) return emptyList()
        return denied.mapNotNull { toShimKey(pluginId, it) }
    }

    /** 全部插件的已关闭入口（按插件清单过滤；保留给单测与旧调用方）。 */
    fun allDisabledSlotKeys(context: Context, pluginIds: Collection<String>): List<String> =
        pluginIds.flatMap { disabledSlotKeys(context, it) }

    /**
     * 把全部插件的已关闭 UI 入口导成垫片能吃的键（pluginId|槽位|入口id）。
     *
     * 为什么不按 enabledBundles() 过滤：写端与读端的 pluginId 口径不一样 ——
     *  - 写：垫片的 bootClient(target) 用的是模块 id（dsh-purge）；
     *  - 读：enabledBundles() 给的是包名（dsh-purge-community / @scope/name）。
     *
     * 两者不等，于是用户勾掉一个入口 → 写进 plugin_items_off_dsh-purge → 重绘时按包名查
     * → 查不到 → 全显示 → 勾选框弹回去。真机现象就是「点不动」
     *（2026-12-02，设备上 plugin_prefs.xml 里明明有三条 slot:… 记录）。
     *
     * 所以读端不看插件清单，直接扫偏好里所有 plugin_items_off_ 键：
     * 偏好本身就是权威副本，谁写的都能读到。多导出一个已卸载插件的键不会误伤 ——
     * 垫片按 pluginId|slot|entryId 精确匹配，没有那个插件就没有对应入口。
     */
    fun allDisabledSlotKeysFromPrefs(context: Context): List<String> {
        val p = prefs(context)
        val out = ArrayList<String>()
        for ((k, v) in p.all) {
            if (!k.startsWith(KEY_PREFIX)) continue
            val pluginId = k.removePrefix(KEY_PREFIX)
            if (pluginId.isBlank()) continue
            val set = (v as? Set<*>)?.filterIsInstance<String>() ?: continue
            for (item in set) {
                toShimKey(pluginId, item)?.let { out.add(it) }
            }
        }
        return out
    }
}